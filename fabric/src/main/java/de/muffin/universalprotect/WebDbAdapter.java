package de.muffin.universalprotect;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Gives the dashboard read access to the log through the plugin's own database thread. Staff audit entries are never exposed. */
public final class WebDbAdapter implements WebDb {
    private static final String NOT_AUDIT = "type <> 'audit'";

    private final UniversalProtect plugin;
    private final DatabaseManager db;

    public WebDbAdapter(UniversalProtect plugin, DatabaseManager db) {
        this.plugin = plugin;
        this.db = db;
    }

    private <T> T run(Callable<T> task, long seconds) throws Exception {
        return db.executor().submit(task).get(seconds, TimeUnit.SECONDS);
    }

    private static String withoutAudit(String extra) {
        return extra == null || extra.isBlank() ? NOT_AUDIT : "(" + extra + ") AND " + NOT_AUDIT;
    }

    @Override public String type() { return db.type().id(); }

    @Override
    public String playerClause(String uuid, List<Object> args) {
        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>(db.namesOf(uuid));
        String cur = db.currentName(uuid);
        if (cur != null) names.add(cur);
        StringBuilder sb = new StringBuilder("(uuid = ?");
        args.add(uuid);
        int n = 0;
        for (String name : names) {
            if (n++ >= 20) break;
            sb.append(n == 1 ? " OR player_name IN (?" : ",?");
            args.add(name);
        }
        if (n > 0) sb.append(")");
        return sb.append(")").toString();
    }

    @Override public String nameOf(String uuid) { return db.currentName(uuid); }

    @Override public boolean busy() { return db.isMigrating(); }

    @Override public int queued() { return db.pending().size(); }

    @Override
    public List<LogRow> select(Query q, long limit, long offset, String extra, List<Object> args) throws Exception {
        return run(() -> db.selectRows(q, false, limit, offset, withoutAudit(extra), args), 60);
    }

    @Override
    public long count(Query q, String extra, List<Object> args) throws Exception {
        return run(() -> {
            List<Object> a = new ArrayList<>();
            String where = db.buildWhere(q, a) + " AND " + withoutAudit(extra);
            if (args != null) a.addAll(args);
            try (PreparedStatement ps = db.connection().prepareStatement("SELECT COUNT(*) FROM logs WHERE " + where)) {
                for (int i = 0; i < a.size(); i++) ps.setObject(i + 1, a.get(i));
                try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getLong(1) : 0L; }
            }
        }, 60);
    }

    @Override
    public void scan(Query q, String extra, List<Object> args, long limit, Consumer<Slim> sink) throws Exception {
        run(() -> {
            List<Object> a = new ArrayList<>();
            String where = db.buildWhere(q, a) + " AND " + withoutAudit(extra);
            if (args != null) a.addAll(args);
            String sql = "SELECT time_millis, player_name, uuid, action, data, world FROM logs WHERE " + where
                    + " ORDER BY time_millis DESC LIMIT ?";
            a.add(limit);
            try (PreparedStatement ps = db.connection().prepareStatement(sql)) {
                for (int i = 0; i < a.size(); i++) ps.setObject(i + 1, a.get(i));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) sink.accept(new Slim(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6)));
                }
            }
            return null;
        }, 90);
    }

    private long scalar(Connection c, String sql) {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : 0L;
        } catch (SQLException e) {
            return 0L;
        }
    }

    @Override
    public DbInfo info() throws Exception {
        return run(() -> {
            db.flush();
            Connection c = db.connection();
            long rows = scalar(c, "SELECT COUNT(*) FROM logs");
            long oldest = 0, newest = 0;
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT MIN(time_millis), MAX(time_millis) FROM logs")) {
                if (rs.next()) { oldest = rs.getLong(1); newest = rs.getLong(2); }
            }
            long names = scalar(c, "SELECT COUNT(*) FROM up_names");
            String version;
            try { version = c.getMetaData().getDatabaseProductName() + " " + c.getMetaData().getDatabaseProductVersion(); }
            catch (SQLException e) { version = db.type().id(); }
            long size = db.type().fileSize(plugin);
            String where = size < 0 ? "remote server" : "local file";
            return new DbInfo(db.type().id(), version, size, rows, oldest, newest, db.pending().size(), names, where);
        }, 60);
    }

    @Override
    public long purge(long beforeMillis) throws Exception {
        if (db.isMigrating()) throw new IllegalStateException("A database migration is running.");
        return run(() -> {
            Query q = new Query();
            q.until = beforeMillis;
            return db.purgeNow(q);
        }, 600);
    }

    @Override
    public Optimized optimize() throws Exception {
        if (db.isMigrating()) throw new IllegalStateException("A database migration is running.");
        return run(() -> {
            db.flush();
            long before = db.type().fileSize(plugin);
            db.type().optimize(db.connection());
            long after = db.type().fileSize(plugin);
            return new Optimized(before, after);
        }, 600);
    }
}
