package de.muffin.universalprotect;

import java.util.List;
import java.util.function.Consumer;

/** Read access and maintenance on the plugin's own log database, as needed by the dashboard. */
public interface WebDb {

    /** The columns the insights need, without the potentially large old_data and old_extra. */
    record Slim(long time, String player, String uuid, String action, String data, String world) {}

    record DbInfo(String type, String version, long sizeBytes, long rows, long oldest, long newest, int queue, long nameRows, String location) {}

    record Optimized(long sizeBefore, long sizeAfter) {}

    String type();

    /** A SQL condition (with bound arguments) that matches everything logged for this player, by uuid or any known name. */
    String playerClause(String uuid, List<Object> args);

    /** The player's current name, or null. */
    String nameOf(String uuid);

    boolean busy();

    int queued();

    /** Newest first, with an optional extra SQL condition (always parameterised) and its arguments. */
    List<LogRow> select(Query q, long limit, long offset, String extra, List<Object> args) throws Exception;

    long count(Query q, String extra, List<Object> args) throws Exception;

    /** Streams the newest rows that match, at most limit of them, in a memory-friendly slim form. */
    void scan(Query q, String extra, List<Object> args, long limit, Consumer<Slim> sink) throws Exception;

    DbInfo info() throws Exception;

    /** Deletes log entries older than the given time; returns how many. */
    long purge(long beforeMillis) throws Exception;

    Optimized optimize() throws Exception;
}
