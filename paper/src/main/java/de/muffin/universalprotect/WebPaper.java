package de.muffin.universalprotect;

import org.bukkit.Bukkit;
import org.bukkit.ChunkSnapshot;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.permissions.PermissionAttachment;

import java.io.File;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/** Paper side of the dashboard link: reads the configuration and the server state for the shared agent. */
public final class WebPaper implements WebHost {
    private final UniversalProtect plugin;
    private volatile List<String> worldCache = List.of();
    private volatile WebDbAdapter adapter;
    private volatile DatabaseManager adapterFor;

    private volatile Map<String, Set<String>> granted = Map.of();
    private final Map<UUID, PermissionAttachment> attachments = new HashMap<>();   // server thread only
    private final ConcurrentHashMap<Material, Integer> colours = new ConcurrentHashMap<>();

    public WebPaper(UniversalProtect plugin) {
        this.plugin = plugin;
        refreshWorlds();
        Bukkit.getPluginManager().registerEvents(new Joiner(), plugin);
    }

    /** Gives players their dashboard permissions when they join and takes them away when they leave. */
    private final class Joiner implements Listener {
        @EventHandler
        public void onJoin(PlayerJoinEvent e) { refresh(e.getPlayer()); WebAgent.nudge(); }

        @EventHandler
        public void onQuit(PlayerQuitEvent e) {
            WebAgent.nudge();
            PermissionAttachment a = attachments.remove(e.getPlayer().getUniqueId());
            if (a != null) { try { e.getPlayer().removeAttachment(a); } catch (IllegalArgumentException ignored) { /* already gone */ } }
        }
    }

    private void refreshWorlds() {
        List<String> w = new ArrayList<>();
        for (World x : Bukkit.getWorlds()) w.add(x.getName());
        worldCache = List.copyOf(w);
    }

    @Override public boolean worldGuardAvailable() {
        return plugin.getConfig().getBoolean("web.share.worldguard", false) && WorldGuardBridge.installed();
    }

    @Override public boolean worldEditAvailable() { return plugin.worldEditActive(); }

    @Override public List<Map<String, Object>> worldGuardRegions() {
        if (!worldGuardAvailable()) return null;
        try {
            return Bukkit.getScheduler().callSyncMethod(plugin, () -> WorldGuardBridge.regions(3000)).get(6, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Throwable t) {
            return null; // not readable right now: the dashboard keeps the regions it has
        }
    }

    @Override public String platform() { return "paper"; }

    @Override public String pluginVersion() { return plugin.getPluginMeta().getVersion(); }

    @Override public String mcVersion() { return Bukkit.getMinecraftVersion(); }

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
        FileConfiguration c = plugin.getConfig();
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
        net.kyori.adventure.text.Component line = net.kyori.adventure.text.Component.text("[Web] " + from + ": " + text);
        try {
            Bukkit.getScheduler().runTask(plugin, () -> {
                for (org.bukkit.entity.Player p : Bukkit.getOnlinePlayers()) p.sendMessage(line);
                Bukkit.getConsoleSender().sendMessage(line);
                if (plugin.actionLogger() != null) plugin.actionLogger().logWebChat(from, text);
            });
        } catch (RuntimeException ignored) {
            // the plugin is shutting down
        }
    }

    @Override
    public void snapshot(Consumer<Snapshot> callback) {
        try {
            Bukkit.getScheduler().runTask(plugin, () -> {
                Snapshot s = null;
                try { s = collect(); } catch (Throwable ignored) { /* reported as "no snapshot" */ }
                callback.accept(s);
            });
        } catch (RuntimeException e) {
            callback.accept(null);
        }
    }

    private Snapshot collect() {
        double tps = 0, mspt = 0;
        try { double[] t = Bukkit.getTPS(); if (t != null && t.length > 0) tps = Math.min(20.0, t[0]); } catch (Throwable ignored) { }
        try { mspt = Bukkit.getAverageTickTime(); } catch (Throwable ignored) { }
        List<org.bukkit.entity.Player> online = new ArrayList<>(Bukkit.getOnlinePlayers());
        List<WebHost.Player> list = new ArrayList<>(online.size());
        for (org.bukkit.entity.Player p : online) {
            org.bukkit.Location l = p.getLocation();
            list.add(new WebHost.Player(p.getUniqueId().toString(), p.getName(), l.getWorld() == null ? "" : l.getWorld().getName(), l.getBlockX(), l.getBlockY(), l.getBlockZ()));
        }
        refreshWorlds();
        Runtime rt = Runtime.getRuntime();
        int used = (int) ((rt.totalMemory() - rt.freeMemory()) / 1048576L);
        int max = (int) (rt.maxMemory() / 1048576L);
        long uptime = ManagementFactory.getRuntimeMXBean().getUptime() / 1000L;
        return new Snapshot(online.size(), Bukkit.getMaxPlayers(), tps, mspt, used, max, uptime, list);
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
        Map<String, Set<String>> copy = new HashMap<>();
        for (Map.Entry<String, Set<String>> e : perms.entrySet()) copy.put(e.getKey(), Set.copyOf(e.getValue()));
        granted = copy;
        try {
            Bukkit.getScheduler().runTask(plugin, () -> {
                for (UUID id : new ArrayList<>(attachments.keySet())) {
                    org.bukkit.entity.Player p = Bukkit.getPlayer(id);
                    if (p == null) attachments.remove(id);
                }
                for (org.bukkit.entity.Player p : Bukkit.getOnlinePlayers()) refresh(p);
            });
        } catch (RuntimeException ignored) {
            // the plugin is shutting down
        }
    }

    private void refresh(org.bukkit.entity.Player p) {
        PermissionAttachment old = attachments.remove(p.getUniqueId());
        if (old != null) {
            try { p.removeAttachment(old); } catch (IllegalArgumentException ignored) { /* already gone */ }
        }
        Set<String> want = granted.get(p.getUniqueId().toString());
        if (want == null || want.isEmpty()) return;
        PermissionAttachment a = p.addAttachment(plugin);
        for (String node : want) a.setPermission(node, true);
        attachments.put(p.getUniqueId(), a);
    }

    // ---------- live map ----------

    @Override
    public void sampleChunks(List<ChunkRef> refs, Consumer<List<ChunkData>> done) {
        try {
            Bukkit.getScheduler().runTask(plugin, () -> {
                List<Object[]> snaps = new ArrayList<>();
                for (ChunkRef r : refs) {
                    try {
                        World w = Bukkit.getWorld(r.world());
                        if (w == null || !w.isChunkLoaded(r.cx(), r.cz())) continue;
                        ChunkSnapshot snap = w.getChunkAt(r.cx(), r.cz()).getChunkSnapshot(true, false, false);
                        snaps.add(new Object[]{r, snap, w.getEnvironment() == World.Environment.NETHER, w.getMinHeight()});
                    } catch (Throwable ignored) {
                        // a chunk that cannot be read is skipped
                    }
                }
                try {
                    Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
                        List<ChunkData> out = new ArrayList<>(snaps.size());
                        for (Object[] o : snaps) {
                            try { out.add(render((ChunkRef) o[0], (ChunkSnapshot) o[1], (Boolean) o[2], (Integer) o[3])); } catch (Throwable ignored) { /* skipped */ }
                        }
                        done.accept(out);
                    });
                } catch (RuntimeException e) {
                    done.accept(List.of());
                }
            });
        } catch (RuntimeException e) {
            done.accept(List.of());
        }
    }

    private ChunkData render(ChunkRef r, ChunkSnapshot snap, boolean roof, int minY) {
        byte[] data = new byte[1024];
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                int top = roof ? 119 : snap.getHighestBlockYAt(lx, lz);
                int y = top;
                if (roof) { while (y > minY && colour(snap.getBlockType(lx, y, lz)) != 0) y--; }   // Nether: below the bedrock roof
                // see through air and blocks without a map colour (glass, torches ...), like a vanilla map does
                Material m = snap.getBlockType(lx, y, lz);
                while (y > minY && colour(m) == 0 && !waterLike(m)) { y--; m = snap.getBlockType(lx, y, lz); }
                int surface = y;
                int depth = 0;
                while (waterLike(m) && y > minY) {
                    depth++;
                    y--;
                    m = snap.getBlockType(lx, y, lz);
                    while (y > minY && colour(m) == 0 && !waterLike(m)) { y--; m = snap.getBlockType(lx, y, lz); }
                }
                WebMap.put(data, lx, lz, colour(m), depth, surface);
            }
        }
        return new ChunkData(r.world(), r.cx(), r.cz(), data);
    }

    private static boolean waterLike(Material m) {
        return m == Material.WATER || m == Material.KELP || m == Material.KELP_PLANT || m == Material.SEAGRASS
                || m == Material.TALL_SEAGRASS || m == Material.BUBBLE_COLUMN;
    }

    private int colour(Material m) {
        Integer c = colours.get(m);
        if (c == null) { c = computeColour(m); colours.put(m, c); }
        return c;
    }

    /** The vanilla map colour of a block (0 = none). Uses Paper's BlockData#getMapColor through reflection, so a renamed method only costs accuracy. */
    private int computeColour(Material m) {
        try {
            if (m.isAir()) return 0;
            if (waterLike(m)) return 12;
            if (!m.isBlock()) return 0;
            BlockData bd = m.createBlockData();
            Object c = BlockData.class.getMethod("getMapColor").invoke(bd);
            if (c instanceof org.bukkit.Color col) {
                int rgb = (col.getRed() << 16) | (col.getGreen() << 8) | col.getBlue();
                return rgb == 0 ? 0 : MapPalette.nearest(rgb);
            }
        } catch (Throwable ignored) {
            // fall back to the name below
        }
        return fallbackColour(m);
    }

    private static int fallbackColour(Material m) {
        String n = m.name();
        if (n.contains("GRASS_BLOCK") || n.contains("MOSS")) return 1;
        if (n.contains("SAND") && !n.contains("STONE")) return 2;
        if (n.contains("LEAVES")) return 7;
        if (n.contains("LOG") || n.contains("PLANKS") || n.contains("WOOD")) return 13;
        if (n.contains("SNOW")) return 8;
        if (n.contains("ICE")) return 5;
        if (n.contains("LAVA") || n.contains("MAGMA")) return 4;
        if (n.contains("DIRT") || n.contains("PODZOL") || n.contains("MUD")) return 10;
        return 11;
    }
}
