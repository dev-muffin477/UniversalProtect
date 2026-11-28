package de.muffin.universalprotect;

import java.io.File;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** Everything the dashboard link needs from the platform (Paper or Fabric). Implemented once per platform. */
public interface WebHost {

    /** Configuration of the dashboard link (the "web:" block of config.yml). hidden = lower-case names that are never shown or counted. */
    record Config(boolean enabled, String url, String serverName,
                  boolean positions, boolean feed, boolean chat,
                  boolean lookup, boolean dbInfo, boolean dbMaintenance, int retentionDays,
                  Set<String> hidden, boolean map, boolean permissions, boolean chatSend, boolean rollback) {}

    record Player(String uuid, String name, String world, int x, int y, int z) {}

    /** State of the running server, collected on the server thread. */
    record Snapshot(int online, int max, double tps, double mspt, int memUsedMb, int memMaxMb, long uptimeSec, List<Player> players) {}

    /** A chunk the live map should (re)read. */
    record ChunkRef(String world, int cx, int cz) {}

    /** The surface of one chunk: 256 columns of 4 bytes (colour id, water depth, height as unsigned 16 bit, big endian; height = y + 2048). */
    record ChunkData(String world, int cx, int cz, byte[] data) {}

    /** Receives the information that a chunk changed or was loaded (called from any thread, must be cheap). */
    interface ChunkSink { void dirty(String world, int cx, int cz, boolean edit); }

    String platform();            // "paper" or "fabric"
    String pluginVersion();
    String mcVersion();
    File dataDir();
    void info(String message);
    void warn(String message);

    /** Writes an entry to the plugin's staff audit log (who did what), may be called from any thread. */
    void audit(String what, String details);

    Config config();

    /** Collects the snapshot on the server thread and then hands it to the callback (which may run on any thread). */
    void snapshot(Consumer<Snapshot> callback);

    /** Loaded worlds, cached (callable from any thread). */
    List<String> worlds();

    /** The database, or null while it is unavailable. */
    WebDb db();

    /** Lets the platform report loaded chunks to the map (optional). */
    default void setChunkSink(ChunkSink sink) {}

    /** Reads the surface of the given chunks (only chunks that are loaded). The callback may run on any thread. Optional. */
    default void sampleChunks(List<ChunkRef> refs, Consumer<List<ChunkData>> done) { done.accept(List.of()); }

    /** Applies the permissions granted from the dashboard: lower-case player UUID to a set of universalprotect.* nodes. An empty map removes everything. */
    default void applyPermissions(Map<String, Set<String>> perms) {}

    /** WorldGuard is installed and its regions may be shared with the dashboard (web.share.worldguard). */
    default boolean worldGuardAvailable() { return false; }

    /** WorldEdit (or FastAsyncWorldEdit) is installed and its block changes are logged. */
    default boolean worldEditAvailable() { return false; }

    /** The WorldGuard regions as maps (w, n, k, x1, y1, z1, x2, y2, z2, p); null if WorldGuard is not available. May block for a moment. */
    default List<Map<String, Object>> worldGuardRegions() { return null; }

    /** Shows a message from the dashboard in the game chat as plain text (never parsed as formatting). May be called from any thread. */
    default void chatBroadcast(String from, String text) {}

    /** The rollback engine as the dashboard may use it, or null if the platform cannot offer it. */
    default WebRollback.Port rollbackPort() { return null; }
}
