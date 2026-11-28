package de.muffin.universalprotect;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.zip.Deflater;

/**
 * Collects which chunks the live map has to read and packs them for upload. A chunk is read when a player is close to it,
 * and again shortly after blocks in it were placed or broken. Reading is rate limited, so a busy server is never slowed down.
 */
public final class WebMap implements WebHost.ChunkSink {
    static final int RADIUS = 8;           // chunks around every player
    static final int BATCH = 12;           // chunks read per second at most
    static final int POST_MAX = 150;       // chunks per upload
    static final long REFRESH_MS = 10 * 60_000L;   // a quiet chunk is read again after this long
    static final long EDIT_DELAY_MS = 15_000L;     // wait for a burst of edits to finish
    private static final int MAX_TRACKED = 60_000;

    private record Key(String world, int x, int z) {}

    private final WebHost host;
    private final ConcurrentHashMap<Key, Long> due = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Key, Long> sent = new ConcurrentHashMap<>();

    public WebMap(WebHost host) { this.host = host; }

    @Override
    public void dirty(String world, int cx, int cz, boolean edit) {
        if (world == null || world.isEmpty() || world.length() > 128) return;
        long now = System.currentTimeMillis();
        Key k = new Key(world, cx, cz);
        if (!edit) {
            Long last = sent.get(k);
            if (last != null && now - last < REFRESH_MS) return;
        }
        if (due.size() >= MAX_TRACKED && !due.containsKey(k)) return;
        long at = edit ? now + EDIT_DELAY_MS : now;
        due.merge(k, at, Math::min);
    }

    /** A rollback or restore changed blocks in this chunk: read it again soon, even if nobody is nearby and even if it was sent recently. */
    public void touched(String world, int cx, int cz) {
        if (world == null || world.isEmpty() || world.length() > 128) return;
        Key k = new Key(world, cx, cz);
        if (due.size() >= MAX_TRACKED && !due.containsKey(k)) return;
        due.merge(k, System.currentTimeMillis() + 2_000L, Math::min);
    }

    /** Called with the current player positions: the area around them has to be on the map. */
    public void players(List<WebHost.Player> players) {
        for (WebHost.Player p : players) {
            if (p.world() == null || p.world().isEmpty()) continue;
            int pcx = p.x() >> 4, pcz = p.z() >> 4;
            for (int dx = -RADIUS; dx <= RADIUS; dx++)
                for (int dz = -RADIUS; dz <= RADIUS; dz++) dirty(p.world(), pcx + dx, pcz + dz, false);
        }
    }

    public int pending() { return due.size(); }

    public void clear() { due.clear(); sent.clear(); }

    /** Reads the next few chunks that are due. Returns the encoded uploads (one per world), possibly empty. */
    public List<Map<String, Object>> collect() {
        long now = System.currentTimeMillis();
        List<WebHost.ChunkRef> refs = new ArrayList<>();
        for (Map.Entry<Key, Long> e : due.entrySet()) {
            if (e.getValue() > now) continue;
            refs.add(new WebHost.ChunkRef(e.getKey().world(), e.getKey().x(), e.getKey().z()));
            if (refs.size() >= BATCH) break;
        }
        if (refs.isEmpty()) return List.of();
        for (WebHost.ChunkRef r : refs) due.remove(new Key(r.world(), r.cx(), r.cz()));
        CompletableFuture<List<WebHost.ChunkData>> f = new CompletableFuture<>();
        try {
            host.sampleChunks(refs, f::complete);
        } catch (RuntimeException e) {
            return List.of();
        }
        List<WebHost.ChunkData> data;
        try {
            data = f.get(8, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of();
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            return List.of();
        }
        if (data == null || data.isEmpty()) return List.of();
        if (sent.size() > MAX_TRACKED * 2) sent.clear();
        Map<String, List<Map<String, Object>>> byWorld = new LinkedHashMap<>();
        for (WebHost.ChunkData d : data) {
            if (d.data() == null || d.data().length != 1024) continue;
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("x", d.cx());
            c.put("z", d.cz());
            c.put("d", Base64.getEncoder().encodeToString(deflate(d.data())));
            byWorld.computeIfAbsent(d.world(), w -> new ArrayList<>()).add(c);
            sent.put(new Key(d.world(), d.cx(), d.cz()), now);
        }
        List<Map<String, Object>> posts = new ArrayList<>();
        for (Map.Entry<String, List<Map<String, Object>>> e : byWorld.entrySet()) {
            List<Map<String, Object>> all = e.getValue();
            for (int i = 0; i < all.size(); i += POST_MAX) {
                Map<String, Object> post = new LinkedHashMap<>();
                post.put("w", e.getKey());
                post.put("chunks", new ArrayList<>(all.subList(i, Math.min(all.size(), i + POST_MAX))));
                posts.add(post);
            }
        }
        return posts;
    }

    /** Puts a chunk back in the queue (an upload failed). */
    public void retry(Map<String, Object> post) {
        Object w = post.get("w");
        Object cs = post.get("chunks");
        if (!(w instanceof String ws) || !(cs instanceof List<?> l)) return;
        for (Object o : l) {
            if (o instanceof Map<?, ?> m && m.get("x") instanceof Number x && m.get("z") instanceof Number z) {
                sent.remove(new Key(ws, x.intValue(), z.intValue()));
                dirty(ws, x.intValue(), z.intValue(), false);
            }
        }
    }

    static byte[] deflate(byte[] in) {
        Deflater d = new Deflater(6);
        try {
            d.setInput(in);
            d.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream(in.length / 2 + 32);
            byte[] buf = new byte[1024];
            while (!d.finished()) out.write(buf, 0, d.deflate(buf));
            return out.toByteArray();
        } finally {
            d.end();
        }
    }

    /** Writes one column of the 1024 byte chunk format. */
    public static void put(byte[] data, int lx, int lz, int colour, int waterDepth, int y) {
        int i = ((lz & 15) * 16 + (lx & 15)) * 4;
        int h = Math.max(0, Math.min(65535, y + 2048));
        data[i] = (byte) colour;
        data[i + 1] = (byte) Math.max(0, Math.min(255, waterDepth));
        data[i + 2] = (byte) (h >> 8);
        data[i + 3] = (byte) h;
    }

    /** True for worlds with a bedrock roof, where the surface is searched below it. */
    public static boolean hasRoof(String world) {
        return world != null && world.toLowerCase(Locale.ROOT).contains("nether");
    }
}
