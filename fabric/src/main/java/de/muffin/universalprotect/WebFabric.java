package de.muffin.universalprotect;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.io.File;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** Fabric side of the dashboard link: reads the configuration and the server state for the shared agent. */
public final class WebFabric implements WebHost {
    /** Added to config.yml of existing installations that do not have a "web:" section yet. */
    static final String DEFAULT_BLOCK = """

            # Link to the UniversalProtect dashboard (see the wiki). Nothing is sent until the server is linked with /up web pair.
            web:
              enabled: false            # only connects after /up web pair; nothing is sent before that
              # The web dashboard is still being tested and is only available by invitation. There is no public address yet.
              # Enter the https:// address of a dashboard you were invited to. Empty = no link.
              url: ""
              server-name: ""          # name shown in the dashboard when you link this server
              share:
                positions: false        # player positions and chunk activity (live map, heatmap)
                feed: false             # live activity feed (block, container, kill, join ... events)
                chat: false            # chat, command and sign text; off = only that something was said
                map: false              # terrain around players for the live map (surface colours only)
              remote:
                lookup: false           # administrators of the dashboard may search this server's log
                db-info: false          # show size and row counts of the log database
                db-maintenance: false  # let dashboard owners purge or optimize the database
                permissions: false     # apply the permission groups handed out in the dashboard (off = never)
                chat-send: false       # let dashboard admins write into the game chat (shown as [Web] name)
                rollback: false        # let dashboard admins preview and run rollbacks and restores (every run is audited, at most 200000 changes per run)
                rollback: false        # let dashboard admins preview and run rollbacks and restores (every run is audited, at most 200000 changes per run)
              hidden-players: []       # names that are never shown or counted (for example vanished staff)
            """;

    private final UniversalProtect plugin;
    private volatile WebDbAdapter adapter;
    private volatile DatabaseManager adapterFor;
    private volatile List<String> worldCache = List.of();

    public WebFabric(UniversalProtect plugin) {
        this.plugin = plugin;
        worldCache = List.copyOf(Mc.worldKeys());
    }

    /** Appends the web section to an existing config.yml once, without touching anything else in the file. */
    public static void ensureConfigBlock(File cfgFile) {
        try {
            if (!cfgFile.isFile()) return;
            String text = Files.readString(cfgFile.toPath(), StandardCharsets.UTF_8);
            for (String line : text.split("\n", -1)) if (line.startsWith("web:")) return;
            Files.writeString(cfgFile.toPath(), text + (text.endsWith("\n") ? "" : "\n") + DEFAULT_BLOCK, StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            // the in-code defaults still apply (the link stays off)
        }
    }

    @Override public String platform() { return "fabric"; }

    @Override public String pluginVersion() { return plugin.version(); }

    @Override
    public String mcVersion() {
        try {
            return net.fabricmc.loader.api.FabricLoader.getInstance().getModContainer("minecraft")
                    .map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse("");
        } catch (Throwable t) {
            return "";
        }
    }

    @Override public File dataDir() { return plugin.getDataFolder(); }

    @Override public void info(String message) { plugin.getLogger().info("[Dashboard] " + message); }

    @Override public void warn(String message) { plugin.getLogger().warning("[Dashboard] " + message); }

    @Override
    public void audit(String what, String details) {
        try {
            if (plugin.audit() != null) plugin.audit().record("Dashboard", null, "", 0, 0, 0, what, details);
        } catch (RuntimeException ignored) {
            // auditing must never break a dashboard request
        }
    }

    @Override
    public WebRollback.Port rollbackPort() { return plugin.rollback(); }

    @Override
    public Config config() {
        Cfg c = plugin.config();
        Set<String> hidden = new HashSet<>();
        for (String n : c.getStringList("web.hidden-players")) if (n != null && !n.isBlank()) hidden.add(n.trim().toLowerCase(Locale.ROOT));
        return new Config(c.getBoolean("web.enabled", false), c.getString("web.url", ""),
                c.getString("web.server-name", ""),
                c.getBoolean("web.share.positions", false), c.getBoolean("web.share.feed", false), c.getBoolean("web.share.chat", false),
                c.getBoolean("web.remote.lookup", false), c.getBoolean("web.remote.db-info", false), c.getBoolean("web.remote.db-maintenance", false),
                plugin.settings().autoPurgeDays(), hidden,
                c.getBoolean("web.share.map", false), c.getBoolean("web.remote.permissions", false), c.getBoolean("web.remote.chat-send", false), c.getBoolean("web.remote.rollback", false));
    }

    @Override
    public void chatBroadcast(String from, String text) {
        String line = "[Web] " + from + ": " + text;
        Sched.main(() -> {
            net.minecraft.network.chat.Component component = net.minecraft.network.chat.Component.literal(line);
            for (ServerPlayer p : Mc.players()) p.sendSystemMessage(component);
            plugin.getLogger().info(line);
            if (plugin.hooks() != null) plugin.hooks().logWebChat(from, text);
        });
    }

    @Override
    public void snapshot(Consumer<Snapshot> callback) {
        Sched.main(() -> {
            Snapshot s = null;
            try { s = collect(); } catch (Throwable ignored) { /* reported as "no snapshot" */ }
            callback.accept(s);
        });
    }

    /** Average milliseconds per tick, via reflection because the method name differs between Minecraft versions. */
    private static double mspt(MinecraftServer server) {
        for (String name : new String[]{"getAverageTickTimeNanos", "getAverageTickTime"}) {
            try {
                Method m = server.getClass().getMethod(name);
                double v = ((Number) m.invoke(server)).doubleValue();
                return name.endsWith("Nanos") ? v / 1_000_000.0 : v;
            } catch (NoSuchMethodException ignored) {
                // try the next name
            } catch (Throwable t) {
                return 0;
            }
        }
        return 0;
    }

    private Snapshot collect() {
        MinecraftServer server = Mc.serverOrNull();
        if (server == null) return null;
        double mspt = mspt(server);
        double tps = mspt <= 0 ? 0 : Math.min(20.0, 1000.0 / Math.max(50.0, mspt));
        List<WebHost.Player> list = new ArrayList<>();
        for (ServerPlayer p : Mc.players()) {
            var pos = p.blockPosition();
            list.add(new WebHost.Player(p.getUUID().toString(), Mc.name(p), Mc.key(p.level()), pos.getX(), pos.getY(), pos.getZ()));
        }
        worldCache = List.copyOf(Mc.worldKeys());
        Runtime rt = Runtime.getRuntime();
        int used = (int) ((rt.totalMemory() - rt.freeMemory()) / 1048576L);
        int max = (int) (rt.maxMemory() / 1048576L);
        long uptime = ManagementFactory.getRuntimeMXBean().getUptime() / 1000L;
        return new Snapshot(list.size(), server.getMaxPlayers(), tps, mspt, used, max, uptime, list);
    }

    @Override public List<String> worlds() { return worldCache; }

    @Override
    public WebDb db() {
        DatabaseManager db = plugin.db();
        if (db == null) return null;
        if (adapter == null || adapterFor != db) {
            adapter = new WebDbAdapter(plugin, db);
            adapterFor = db;
        }
        return adapter;
    }

    // ---------- permissions from the dashboard ----------

    @Override
    public void applyPermissions(Map<String, Set<String>> perms) {
        WebPerms.set(perms);   // Perm.has asks WebPerms, so nothing else is needed
    }

    // ---------- live map ----------

    /**
     * Reads the surface of loaded chunks. Everything goes through reflection with Mojang names, so a renamed method in a new
     * Minecraft version switches the map off with one warning instead of breaking the build or the server.
     */
    private static final class Surface {
        Method chunkSource, chunkNow, height, blockState, mapColor, fluidState, fluidIs, minY;
        Object surfaceType, waterTag;
        Field colourId;
        boolean ready, failed;

        private static Method find(Class<?> c, int params, String... names) {
            for (String n : names)
                for (Method m : c.getMethods())
                    if (m.getName().equals(n) && m.getParameterCount() == params && !Modifier.isStatic(m.getModifiers())) return m;
            return null;
        }

        void resolve(Object level) throws Exception {
            chunkSource = find(level.getClass(), 0, "getChunkSource");
            Object src = chunkSource.invoke(level);
            chunkNow = find(src.getClass(), 2, "getChunkNow");
            minY = find(level.getClass(), 0, "getMinY", "getMinBuildHeight");
            Class<?> types = Class.forName("net.minecraft.world.level.levelgen.Heightmap$Types");
            surfaceType = types.getField("WORLD_SURFACE").get(null);
            waterTag = Class.forName("net.minecraft.tags.FluidTags").getField("WATER").get(null);
            Class<?> chunkClass = Class.forName("net.minecraft.world.level.chunk.LevelChunk");
            height = find(chunkClass, 3, "getHeight");
            blockState = find(chunkClass, 1, "getBlockState");
            Class<?> stateClass = Class.forName("net.minecraft.world.level.block.state.BlockState");
            mapColor = find(stateClass, 2, "getMapColor");
            fluidState = find(stateClass, 0, "getFluidState");
            Class<?> fluidClass = Class.forName("net.minecraft.world.level.material.FluidState");
            for (Method m : fluidClass.getMethods())
                if (m.getName().equals("is") && m.getParameterCount() == 1 && m.getParameterTypes()[0].getSimpleName().equals("TagKey")) fluidIs = m;
            colourId = Class.forName("net.minecraft.world.level.material.MapColor").getField("id");
            if (chunkNow == null || height == null || blockState == null || mapColor == null || fluidState == null || fluidIs == null) throw new NoSuchMethodException("map API");
            ready = true;
        }
    }

    private final Surface surface = new Surface();
    private boolean mapWarned;

    @Override
    public void sampleChunks(List<ChunkRef> refs, Consumer<List<ChunkData>> done) {
        Sched.main(() -> {
            List<ChunkData> out = new ArrayList<>();
            try {
                for (ChunkRef r : refs) {
                    var level = Mc.level(r.world());
                    if (level == null) continue;
                    if (!surface.ready && !surface.failed) surface.resolve(level);
                    if (!surface.ready) break;
                    ChunkData d = read(level, r);
                    if (d != null) out.add(d);
                }
            } catch (Throwable t) {
                surface.failed = true;
                if (!mapWarned) { mapWarned = true; warn("The live map is not available on this Minecraft version (" + t.getClass().getSimpleName() + "). Everything else keeps working."); }
            }
            done.accept(out);
        });
    }

    private ChunkData read(Object level, ChunkRef r) throws Exception {
        Surface s = surface;
        Object chunk = s.chunkNow.invoke(s.chunkSource.invoke(level), r.cx(), r.cz());
        if (chunk == null) return null;
        int minY = s.minY == null ? -64 : ((Number) s.minY.invoke(level)).intValue();
        boolean roof = WebMap.hasRoof(r.world());
        byte[] data = new byte[1024];
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                int wx = (r.cx() << 4) + lx, wz = (r.cz() << 4) + lz;
                int top = roof ? 119 : ((Number) s.height.invoke(chunk, s.surfaceType, lx, lz)).intValue() - 1;
                int y = top, depth = 0, colour = 0;
                int surfaceY = top;
                boolean seenWater = false;
                boolean inRoof = roof;
                while (y > minY) {
                    Object state = s.blockState.invoke(chunk, new net.minecraft.core.BlockPos(wx, y, wz));
                    boolean water = (Boolean) s.fluidIs.invoke(s.fluidState.invoke(state), s.waterTag);
                    if (water) {
                        if (!seenWater) { seenWater = true; surfaceY = y; }
                        depth++;
                        y--;
                        continue;
                    }
                    Object mc = s.mapColor.invoke(state, level, new net.minecraft.core.BlockPos(wx, y, wz));
                    colour = mc == null ? 0 : s.colourId.getInt(mc);
                    if (inRoof) {   // Nether: go through the bedrock roof first, the surface is below the first open space
                        if (colour != 0) { colour = 0; y--; continue; }
                        inRoof = false;
                        surfaceY = y;
                    }
                    if (colour != 0) { if (!seenWater) surfaceY = y; break; }
                    y--;   // air, glass, torches ... have no colour: look further down
                }
                if (depth > 0 && colour == 0) colour = 12;
                WebMap.put(data, lx, lz, colour, depth, surfaceY);
            }
        }
        return new ChunkData(r.world(), r.cx(), r.cz(), data);
    }
}
