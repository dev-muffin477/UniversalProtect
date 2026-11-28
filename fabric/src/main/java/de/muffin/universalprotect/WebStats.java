package de.muffin.universalprotect;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/**
 * Collects what happens on the server (counts, a sample of events, chunk heat, alerts) until the agent sends it.
 * Nothing here talks to the network, and everything is bounded, so a busy server cannot make it grow without limit.
 */
public final class WebStats {
    static final int MAX_EVENTS = 400;
    static final int MAX_ALERTS = 50;
    private static final int MAX_IMPORTANT = 300;
    private static final int MAX_BULK = 100;
    private static final int MAX_PLAYERS = 300;
    private static final int MAX_HEAT = 600;
    private static final int MAX_DATA = 200;
    private static final int MAX_TEXT = 256;   // chat, command and sign text (a chat message has at most 256 characters)

    /** What one send contains. */
    public record Batch(List<Map<String, Object>> events, List<Map<String, Object>> alerts, Map<String, Object> agg) {
        public boolean isEmpty() { return events.isEmpty() && alerts.isEmpty() && agg == null; }
    }

    private static final class PlayerAgg {
        String name;
        final Map<String, Long> counts = new HashMap<>();
    }

    private final Object lock = new Object();
    private final Function<String, String> uuidOf;
    private volatile WebHost.Config cfg;
    private volatile WebHost.ChunkSink sink;

    private final ArrayDeque<Map<String, Object>> important = new ArrayDeque<>();
    private final ArrayDeque<Map<String, Object>> bulk = new ArrayDeque<>();
    private final List<Map<String, Object>> alerts = new ArrayList<>();
    private final Map<String, Long> counts = new LinkedHashMap<>();
    private final Map<String, PlayerAgg> players = new HashMap<>();
    private final Map<String, long[]> heat = new HashMap<>();

    public WebStats(Function<String, String> uuidOf, WebHost.Config cfg) {
        this.uuidOf = uuidOf == null ? n -> null : uuidOf;
        this.cfg = cfg;
    }

    public void configure(WebHost.Config cfg) { this.cfg = cfg; }

    /** Tells the live map about edited chunks. */
    public void setChunkSink(WebHost.ChunkSink sink) { this.sink = sink; }

    /** The dashboard's name for what happened, or null for entries the dashboard does not show. */
    static String kindOf(String action) {
        if (action == null) return null;
        switch (action) {
            case Actions.PLACED: return "place";
            case Actions.BROKE: return "break";
            case Actions.PUT:
            case Actions.TAKE: return "container";
            case Actions.SIGN: return "sign";
            case Actions.USE:
            case Actions.FRAME: return "use";
            case Actions.KILL: return "kill";
            case Actions.SPAWN: return "spawn";
            case Actions.DEATH: return "death";
            case Actions.CHAT: return "chat";
            case Actions.COMMAND: return "command";
            case Actions.JOIN: return "join";
            case Actions.QUIT: return "quit";
            case Actions.TELEPORT: return "teleport";
            default:
                if (Actions.ITEM_ALL.contains(action) || Actions.INVENTORY.contains(action)) return "item";
                return null;
        }
    }

    /** The key in the aggregate counters. */
    static String countKey(String kind) {
        switch (kind) {
            case "join": case "quit": case "break": case "place": case "container": case "kill": case "death":
            case "chat": case "command": case "item":
                return kind;
            default:
                return "other";
        }
    }

    private static boolean isImportant(String kind) {
        return !(kind.equals("break") || kind.equals("place") || kind.equals("item") || kind.equals("use") || kind.equals("spawn"));
    }

    private static String shorten(String s, int max) {
        if (s == null) return "";
        return s.length() > max ? s.substring(0, max) : s;
    }

    static String describe(String action, String data, int amount, String kind, boolean text) {
        String d = data == null ? "" : data;
        switch (kind) {
            case "break": case "place": {
                String id = Actions.blockId(d);
                return shorten(id.startsWith("minecraft:") ? id.substring(10) : id, MAX_DATA);
            }
            case "chat": case "command": case "sign":
                return text ? shorten(d, MAX_TEXT) : "";
            case "container": case "item": {
                String id = d.startsWith("minecraft:") ? d.substring(10) : d;
                String s = id + (amount > 1 ? " x" + amount : "");
                return shorten(s + (action == null ? "" : " (" + action + ")"), MAX_DATA);
            }
            case "join": case "quit": case "teleport":
                return "";
            default:
                return shorten(d, MAX_DATA);
        }
    }

    /** Called for every entry that is written to the log. Cheap, thread-safe, never throws. */
    public void observe(LogEntry e) {
        try {
            if (e == null || "audit".equals(e.type())) return;
            String kind = kindOf(e.action());
            if (kind == null) return;
            WebHost.Config c = cfg;
            if (c == null || !c.enabled()) return;
            String name = e.player() == null ? "" : e.player();
            if (!name.isEmpty() && c.hidden() != null && c.hidden().contains(lower(name))) return;
            String uuid = e.uuid();
            if ((uuid == null || uuid.isEmpty()) && !name.isEmpty()) uuid = uuidOf.apply(name);
            String ck = countKey(kind);
            boolean text = c.chat();
            Map<String, Object> ev = null;
            if (c.feed()) {
                ev = new LinkedHashMap<>();
                ev.put("t", e.time());
                ev.put("k", kind);
                ev.put("p", name);
                ev.put("u", uuid == null ? "" : uuid);
                ev.put("w", e.world() == null ? "" : e.world());
                ev.put("x", e.x());
                ev.put("y", e.y());
                ev.put("z", e.z());
                ev.put("d", describe(e.action(), e.data(), e.amount(), kind, text));
            }
            WebHost.ChunkSink cs = sink;
            if (cs != null && c.map() && (kind.equals("break") || kind.equals("place")) && e.world() != null && !e.world().isEmpty()) cs.dirty(e.world(), e.x() >> 4, e.z() >> 4, true);
            synchronized (lock) {
                counts.merge(ck, 1L, Long::sum);
                if (uuid != null && !uuid.isEmpty()) {
                    PlayerAgg pa = players.get(uuid);
                    if (pa == null && players.size() < MAX_PLAYERS) { pa = new PlayerAgg(); players.put(uuid, pa); }
                    if (pa != null) {
                        if (!name.isEmpty()) pa.name = name;
                        pa.counts.merge(ck, 1L, Long::sum);
                    }
                }
                if (c.positions() && e.world() != null && !e.world().isEmpty() && heatKind(kind)) {
                    String hk = e.world() + "\u0000" + (e.x() >> 4) + "\u0000" + (e.z() >> 4);
                    long[] cell = heat.get(hk);
                    if (cell == null && heat.size() < MAX_HEAT) { cell = new long[3]; heat.put(hk, cell); }
                    if (cell != null) cell[kind.equals("break") ? 0 : kind.equals("place") ? 1 : 2]++;
                }
                if (ev != null) {
                    ArrayDeque<Map<String, Object>> q = isImportant(kind) ? important : bulk;
                    int cap = isImportant(kind) ? MAX_IMPORTANT : MAX_BULK;
                    if (q.size() >= cap) q.pollFirst();
                    q.addLast(ev);
                }
            }
        } catch (RuntimeException ignored) {
            // statistics must never disturb logging
        }
    }

    private static boolean heatKind(String kind) {
        switch (kind) {
            case "break": case "place": case "container": case "kill": case "death": case "use": case "spawn": case "item": case "sign":
                return true;
            default:
                return false;
        }
    }

    public void alert(long time, int level, String rule, String label, String summary, String player, String world, int x, int y, int z) {
        WebHost.Config c = cfg;
        if (c == null || !c.enabled()) return;
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("t", time);
        a.put("lvl", Math.max(1, Math.min(3, level)));
        a.put("rule", shorten(rule, 40));
        a.put("label", shorten(label, 80));
        a.put("summary", shorten(summary, 300));
        a.put("p", player == null ? "" : player);
        a.put("w", world == null ? "" : world);
        a.put("x", x);
        a.put("y", y);
        a.put("z", z);
        synchronized (lock) {
            if (alerts.size() >= MAX_ALERTS) alerts.remove(0);
            alerts.add(a);
        }
    }

    /** Takes everything collected so far (and starts over), or an empty batch. */
    public Batch drain(long now) {
        List<Map<String, Object>> evs;
        List<Map<String, Object>> als;
        Map<String, Long> cn;
        Map<String, PlayerAgg> pl;
        Map<String, long[]> ht;
        synchronized (lock) {
            evs = new ArrayList<>(important.size() + bulk.size());
            evs.addAll(important);
            evs.addAll(bulk);
            important.clear();
            bulk.clear();
            als = new ArrayList<>(alerts);
            alerts.clear();
            cn = new LinkedHashMap<>(counts);
            counts.clear();
            pl = new HashMap<>(players);
            players.clear();
            ht = new HashMap<>(heat);
            heat.clear();
        }
        evs.sort((a, b) -> Long.compare((Long) a.get("t"), (Long) b.get("t")));
        if (evs.size() > MAX_EVENTS) evs = new ArrayList<>(evs.subList(evs.size() - MAX_EVENTS, evs.size()));
        Map<String, Object> agg = null;
        if (!cn.isEmpty()) {
            agg = new LinkedHashMap<>();
            agg.put("t", now);
            agg.put("c", cn);
            List<Map<String, Object>> pls = new ArrayList<>();
            for (Map.Entry<String, PlayerAgg> en : pl.entrySet()) {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("u", en.getKey());
                p.put("n", en.getValue().name == null ? "" : en.getValue().name);
                p.put("c", en.getValue().counts);
                pls.add(p);
            }
            agg.put("players", pls);
            List<Map<String, Object>> cells = new ArrayList<>();
            for (Map.Entry<String, long[]> en : ht.entrySet()) {
                String[] k = en.getKey().split("\u0000");
                if (k.length != 3) continue;
                Map<String, Object> h = new LinkedHashMap<>();
                h.put("w", k[0]);
                h.put("cx", Integer.parseInt(k[1]));
                h.put("cz", Integer.parseInt(k[2]));
                h.put("b", en.getValue()[0]);
                h.put("p", en.getValue()[1]);
                h.put("o", en.getValue()[2]);
                cells.add(h);
            }
            agg.put("heat", cells);
        }
        return new Batch(evs, als, agg);
    }

    /** Drops everything that was collected (used when the link is switched off). */
    public void clear() {
        synchronized (lock) {
            important.clear();
            bulk.clear();
            alerts.clear();
            counts.clear();
            players.clear();
            heat.clear();
        }
    }

    static String lower(String s) { return s == null ? "" : s.toLowerCase(Locale.ROOT); }
}
