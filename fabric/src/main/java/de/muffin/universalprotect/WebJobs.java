package de.muffin.universalprotect;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Answers the requests that the dashboard sends to the server (log lookup, insights, database information and maintenance).
 * The plugin checks every parameter again and every switch of the "web.remote" configuration itself, so a faulty or
 * hostile web service can never do more than the server owner allowed.
 */
public final class WebJobs {

    /** An error whose text is safe to show in the dashboard. */
    public static final class JobException extends Exception {
        private static final long serialVersionUID = 1L;
        public JobException(String message) { super(message); }
    }

    private static final int SCAN_LIMIT = 50_000;
    private static final long DAY = 86_400_000L;
    private static final Set<String> TEXT_ACTIONS = Set.of(Actions.CHAT, Actions.COMMAND, Actions.SIGN);

    private final WebHost host;
    private final WebRollback rollback;

    public WebJobs(WebHost host) {
        this.host = host;
        this.rollback = new WebRollback(host);
    }

    /** Rollbacks on behalf of the dashboard (their progress reports are sent through the agent). */
    public WebRollback rollback() { return rollback; }

    public Map<String, Object> run(String type, Map<String, Object> params) throws Exception {
        WebHost.Config c = host.config();
        if ("chat_send".equals(type)) return chatSend(c, params);
        if (type.startsWith("rb_")) return rollback.run(type, c, params);
        WebDb db = host.db();
        if (db == null) throw new JobException("The server's log database is not available.");
        switch (type) {
            case "lookup":
                if (!c.lookup()) throw new JobException("Lookups are switched off in the server's configuration.");
                return lookup(db, c, params);
            case "player_insight":
                if (!c.lookup()) throw new JobException("Lookups are switched off in the server's configuration.");
                return playerInsight(db, c, params);
            case "player_profile":
                if (!c.lookup()) throw new JobException("Lookups are switched off in the server's configuration.");
                return playerProfile(db, c, params);
            case "region_insight":
                if (!c.lookup()) throw new JobException("Lookups are switched off in the server's configuration.");
                return regionInsight(db, c, params);
            case "db_info":
                if (!c.dbInfo()) throw new JobException("Database information is switched off in the server's configuration.");
                return dbInfo(db, c);
            case "db_maintenance":
                if (!c.dbMaintenance()) throw new JobException("Database maintenance is switched off in the server's configuration.");
                return maintenance(db, params);
            default:
                throw new JobException("Unknown request type.");
        }
    }

    // ---------- writing to the game chat from the dashboard ----------

    private static final Object CHAT_LOCK = new Object();
    private static final java.util.ArrayDeque<Long> CHAT_TIMES = new java.util.ArrayDeque<>();
    private static final int CHAT_MAX = 256;

    /** Keeps only printable text: no section signs (colour codes), no control or format characters, spaces collapsed, at most max characters. */
    static String chatClean(String in, int max) {
        if (in == null) return "";
        StringBuilder sb = new StringBuilder();
        boolean space = false;
        int i = 0, n = 0;
        while (i < in.length() && n < max) {
            int cp = in.codePointAt(i);
            i += Character.charCount(cp);
            int type = Character.getType(cp);
            if (cp == '\t' || cp == '\n' || cp == '\r' || type == Character.SPACE_SEPARATOR || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR) {
                space = sb.length() > 0;
                continue;
            }
            if (cp == '\u00a7' || type == Character.CONTROL || type == Character.FORMAT || type == Character.SURROGATE
                    || type == Character.PRIVATE_USE || type == Character.UNASSIGNED) continue;
            if (space) { sb.append(' '); space = false; n++; if (n >= max) break; }
            sb.appendCodePoint(cp);
            n++;
        }
        return sb.toString().strip();
    }

    /** The name shown in the game: letters, digits, underscore, dot and dash only. */
    static String chatName(String in) {
        StringBuilder sb = new StringBuilder();
        if (in != null) for (int i = 0; i < in.length() && sb.length() < 32; i++) {
            char ch = in.charAt(i);
            if ((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9') || ch == '_' || ch == '.' || ch == '-') sb.append(ch);
        }
        return sb.length() == 0 ? "dashboard" : sb.toString();
    }

    private Map<String, Object> chatSend(WebHost.Config c, Map<String, Object> params) throws JobException {
        if (!c.chatSend()) throw new JobException("Writing to the game chat from the dashboard is switched off in the server's configuration (web.remote.chat-send).");
        String text = chatClean(WebJson.str(params, "text", ""), CHAT_MAX);
        if (text.isEmpty()) throw new JobException("The message is empty.");
        String from = chatName(WebJson.str(params, "from", ""));
        long now = System.currentTimeMillis();
        synchronized (CHAT_LOCK) {
            while (!CHAT_TIMES.isEmpty() && now - CHAT_TIMES.peekFirst() > 60_000L) CHAT_TIMES.pollFirst();
            if (CHAT_TIMES.size() >= 15 || (!CHAT_TIMES.isEmpty() && now - CHAT_TIMES.peekLast() < 400L)) throw new JobException("Too many messages. Wait a moment and try again.");
            CHAT_TIMES.addLast(now);
        }
        host.chatBroadcast(from, text);
        host.audit("dashboard chat", from + ": " + text);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sent", true);
        return out;
    }

    // ---------- helpers ----------

    private static String trimTo(String s, int max) {
        if (s == null) return "";
        s = s.strip();
        return s.length() > max ? s.substring(0, max) : s;
    }

    private static List<String> cleanList(List<String> in, int count, int len) {
        List<String> out = new ArrayList<>();
        for (String s : in) {
            String t = trimTo(s, len);
            if (!t.isEmpty() && out.size() < count) out.add(t);
        }
        return out;
    }

    /** Dashboard kind names to the plugin's action names. */
    static Set<String> actionsFor(String kinds) {
        Set<String> out = new LinkedHashSet<>();
        if (kinds == null || kinds.isBlank()) return out;
        for (String raw : kinds.split(",")) {
            switch (raw.trim().toLowerCase(java.util.Locale.ROOT)) {
                case "break": out.add(Actions.BROKE); break;
                case "place": out.add(Actions.PLACED); break;
                case "container": out.addAll(Actions.CONTAINER); break;
                case "item": out.addAll(Actions.ITEM_ALL); out.addAll(Actions.INVENTORY); break;
                case "kill": out.add(Actions.KILL); break;
                case "death": out.add(Actions.DEATH); break;
                case "spawn": out.add(Actions.SPAWN); break;
                case "chat": out.add(Actions.CHAT); break;
                case "command": out.add(Actions.COMMAND); break;
                case "sign": out.add(Actions.SIGN); break;
                case "use": out.add(Actions.USE); out.add(Actions.FRAME); break;
                case "join": out.add(Actions.JOIN); break;
                case "quit": out.add(Actions.QUIT); break;
                case "teleport": out.add(Actions.TELEPORT); break;
                default: break;
            }
        }
        return out;
    }

    /** Condition that keeps chat, command and sign text out of the dashboard unless the owner allowed it. */
    private static String textGuard(WebHost.Config c) {
        return c.chat() ? null : "action NOT IN ('chat','command','sign')";
    }

    private static String and(String a, String b) {
        if (a == null || a.isEmpty()) return b;
        if (b == null || b.isEmpty()) return a;
        return a + " AND " + b;
    }

    private static Map<String, Object> rowOf(LogRow r, boolean text) {
        String kind = WebStats.kindOf(r.action());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("t", r.time());
        m.put("k", kind == null ? String.valueOf(r.action()) : kind);
        m.put("p", r.player() == null ? "" : r.player());
        m.put("u", r.uuid() == null ? "" : r.uuid());
        m.put("w", r.world() == null ? "" : r.world());
        m.put("x", r.x());
        m.put("y", r.y());
        m.put("z", r.z());
        m.put("d", kind == null ? WebStats.describe(r.action(), r.data(), r.amount(), "other", false)
                : WebStats.describe(r.action(), r.data(), r.amount(), kind, text));
        return m;
    }

    private static final class BoxSql {
        String sql;
        final List<Object> args = new ArrayList<>();
    }

    private static BoxSql boxOf(Map<String, Object> box) throws JobException {
        if (box == null) return null;
        int x1 = WebJson.integer(box, "x1", 0), x2 = WebJson.integer(box, "x2", 0);
        int z1 = WebJson.integer(box, "z1", 0), z2 = WebJson.integer(box, "z2", 0);
        BoxSql b = new BoxSql();
        b.sql = "x BETWEEN ? AND ? AND z BETWEEN ? AND ?";
        b.args.add(Math.min(x1, x2));
        b.args.add(Math.max(x1, x2));
        b.args.add(Math.min(z1, z2));
        b.args.add(Math.max(z1, z2));
        return b;
    }

    // ---------- lookup ----------

    private Map<String, Object> lookup(WebDb db, WebHost.Config c, Map<String, Object> p) throws Exception {
        Query q = new Query();
        q.users = cleanList(WebJson.strings(p, "users"), 10, 40);
        String acts = WebJson.str(p, "actions", "");
        if (!acts.isBlank()) {
            Set<String> a = actionsFor(acts);
            q.actions = a.isEmpty() ? Set.of("__none__") : a;
            if (!c.chat()) {
                Set<String> filtered = new LinkedHashSet<>(q.actions);
                filtered.removeAll(TEXT_ACTIONS);
                q.actions = filtered.isEmpty() ? Set.of("__none__") : filtered;
            }
        }
        q.since = Math.max(0, WebJson.lng(p, "since", 0));
        q.until = Math.max(0, WebJson.lng(p, "until", 0));
        String world = trimTo(WebJson.str(p, "world", ""), 64);
        if (!world.isEmpty()) q.worlds = List.of(world);
        q.include = cleanList(WebJson.strings(p, "include"), 10, 64);
        q.exclude = cleanList(WebJson.strings(p, "exclude"), 10, 64);
        int lines = Math.max(1, Math.min(100, WebJson.integer(p, "lines", 25)));
        int page = Math.max(1, Math.min(100_000, WebJson.integer(p, "page", 1)));
        long offset = (long) (page - 1) * lines;
        if (offset > 200_000) throw new JobException("This page is too far down. Narrow the search with a time range or filters instead.");
        BoxSql box = boxOf(WebJson.obj(p, "box"));
        String extra = and(textGuard(c), box == null ? null : box.sql);
        List<Object> args = box == null ? List.of() : box.args;
        long total = db.count(q, extra, args);
        List<LogRow> rows = total == 0 ? List.of() : db.select(q, lines, offset, extra, args);
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (LogRow r : rows) out.add(rowOf(r, c.chat()));
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("rows", out);
        res.put("total", total);
        res.put("page", page);
        res.put("pages", Math.max(1, (total + lines - 1) / lines));
        return res;
    }

    // ---------- insights ----------

    private static final class Insight {
        final Map<String, Long> kinds = new LinkedHashMap<>();
        final long[] hours = new long[24];
        final Map<Long, Long> days = new java.util.TreeMap<>();
        final Map<String, long[]> players = new HashMap<>();
        final Map<String, String> playerNames = new HashMap<>();
        final Map<String, Long> blocks = new HashMap<>();
        final Map<String, Long> worlds = new HashMap<>();
        long scanned;
    }

    private static List<Map<String, Object>> top(Map<String, Long> m, String keyName, int n) {
        List<Map.Entry<String, Long>> es = new ArrayList<>(m.entrySet());
        es.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < Math.min(n, es.size()); i++) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put(keyName, es.get(i).getKey());
            o.put("n", es.get(i).getValue());
            out.add(o);
        }
        return out;
    }

    private Map<String, Object> insight(WebDb db, WebHost.Config c, Query q, String extra, List<Object> args, boolean withPlayers) throws Exception {
        extra = and(textGuard(c), extra);
        long total = db.count(q, extra, args);
        Insight in = new Insight();
        ZoneId zone = ZoneId.systemDefault();
        if (total > 0) {
            db.scan(q, extra, args, SCAN_LIMIT, s -> {
                String kind = WebStats.kindOf(s.action());
                if (kind == null) return;
                in.scanned++;
                in.kinds.merge(kind, 1L, Long::sum);
                ZonedDateTime z = Instant.ofEpochMilli(s.time()).atZone(zone);
                in.hours[z.getHour()]++;
                in.days.merge(z.toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli(), 1L, Long::sum);
                if (s.world() != null && !s.world().isEmpty()) in.worlds.merge(s.world(), 1L, Long::sum);
                if (withPlayers && s.uuid() != null && !s.uuid().isEmpty()) {
                    in.players.computeIfAbsent(s.uuid(), k -> new long[1])[0]++;
                    if (s.player() != null) in.playerNames.putIfAbsent(s.uuid(), s.player());
                }
                if ((kind.equals("break") || kind.equals("place") || kind.equals("container") || kind.equals("item")) && in.blocks.size() < 5000) {
                    String d = WebStats.describe(s.action(), s.data(), 1, kind, false);
                    int cut = d.indexOf(" (");
                    if (cut > 0) d = d.substring(0, cut);
                    if (!d.isEmpty()) in.blocks.merge(d, 1L, Long::sum);
                }
            });
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("total", total);
        res.put("scanned", in.scanned);
        res.put("by_kind", in.kinds);
        res.put("hours", in.hours);
        List<Map<String, Object>> perDay = new ArrayList<>();
        for (Map.Entry<Long, Long> e : in.days.entrySet()) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("day", e.getKey());
            d.put("n", e.getValue());
            perDay.add(d);
        }
        res.put("per_day", perDay);
        List<Map<String, Object>> pl = new ArrayList<>();
        if (withPlayers) {
            List<Map.Entry<String, long[]>> es = new ArrayList<>(in.players.entrySet());
            es.sort((a, b) -> Long.compare(b.getValue()[0], a.getValue()[0]));
            for (int i = 0; i < Math.min(10, es.size()); i++) {
                Map<String, Object> o = new LinkedHashMap<>();
                o.put("p", in.playerNames.getOrDefault(es.get(i).getKey(), ""));
                o.put("u", es.get(i).getKey());
                o.put("n", es.get(i).getValue()[0]);
                pl.add(o);
            }
        }
        res.put("players", pl);
        res.put("top_blocks", top(in.blocks, "d", 10));
        res.put("worlds", top(in.worlds, "w", 10));
        List<Map<String, Object>> recent = new ArrayList<>();
        if (total > 0) for (LogRow r : db.select(q, 40, 0, extra, args)) recent.add(rowOf(r, c.chat()));
        res.put("recent", recent);
        return res;
    }

    private Map<String, Object> playerInsight(WebDb db, WebHost.Config c, Map<String, Object> p) throws Exception {
        String uuid = WebJson.str(p, "uuid", "").toLowerCase(java.util.Locale.ROOT);
        if (!uuid.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) throw new JobException("A valid player is required.");
        int days = Math.max(1, Math.min(90, WebJson.integer(p, "days", 30)));
        Query q = new Query();
        q.since = System.currentTimeMillis() - days * DAY;
        List<Object> args = new ArrayList<>();
        String clause = db.playerClause(uuid, args);
        return insight(db, c, q, clause, args, false);
    }

    private Map<String, Object> regionInsight(WebDb db, WebHost.Config c, Map<String, Object> p) throws Exception {
        String world = trimTo(WebJson.str(p, "world", ""), 64);
        if (world.isEmpty()) throw new JobException("A world and an area are required.");
        BoxSql box = boxOf(WebJson.obj(p, "box"));
        if (box == null) throw new JobException("A world and an area are required.");
        int days = Math.max(1, Math.min(30, WebJson.integer(p, "days", 7)));
        Query q = new Query();
        q.since = System.currentTimeMillis() - days * DAY;
        q.worlds = List.of(world);
        return insight(db, c, q, box.sql, box.args, true);
    }

    // ---------- player profile (materials and containers) ----------

    private static final int PROFILE_PAGE = 5000;
    private static final int PROFILE_PAGES = 4;

    private Map<String, Object> playerProfile(WebDb db, WebHost.Config c, Map<String, Object> p) throws Exception {
        String uuid = WebJson.str(p, "uuid", "").toLowerCase(java.util.Locale.ROOT);
        if (!uuid.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) throw new JobException("A valid player is required.");
        int days = Math.max(1, Math.min(90, WebJson.integer(p, "days", 30)));
        long since = System.currentTimeMillis() - days * DAY;
        List<Object> args = new ArrayList<>();
        String clause = db.playerClause(uuid, args);

        Query mq = new Query();
        mq.since = since;
        mq.actions = new LinkedHashSet<>(List.of(Actions.BROKE, Actions.PLACED));
        Map<String, long[]> mats = new HashMap<>();
        db.scan(mq, clause, args, SCAN_LIMIT, s -> {
            boolean broke = Actions.BROKE.equals(s.action());
            String d = WebStats.describe(s.action(), s.data(), 1, broke ? "break" : "place", false);
            if (d.isEmpty()) return;
            long[] a = mats.get(d);
            if (a == null) {
                if (mats.size() >= 3000) return;
                a = new long[]{0, 0, Long.MAX_VALUE, 0};
                mats.put(d, a);
            }
            a[broke ? 0 : 1]++;
            a[2] = Math.min(a[2], s.time());
            a[3] = Math.max(a[3], s.time());
        });
        List<Map.Entry<String, long[]>> ml = new ArrayList<>(mats.entrySet());
        ml.sort((a, b) -> Long.compare(b.getValue()[0] + b.getValue()[1], a.getValue()[0] + a.getValue()[1]));
        List<Map<String, Object>> materials = new ArrayList<>();
        for (int i = 0; i < Math.min(200, ml.size()); i++) {
            long[] a = ml.get(i).getValue();
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("d", ml.get(i).getKey());
            o.put("broke", a[0]);
            o.put("placed", a[1]);
            o.put("first", a[2] == Long.MAX_VALUE ? 0 : a[2]);
            o.put("last", a[3]);
            materials.add(o);
        }

        Query cq = new Query();
        cq.since = since;
        cq.actions = new LinkedHashSet<>(List.of(Actions.PUT, Actions.TAKE));
        Map<String, long[]> spots = new HashMap<>();
        Map<String, String[]> where = new HashMap<>();
        Map<String, Map<String, Long>> items = new HashMap<>();
        boolean more = false;
        for (int page = 0; page < PROFILE_PAGES; page++) {
            List<LogRow> rows = db.select(cq, PROFILE_PAGE, (long) page * PROFILE_PAGE, clause, args);
            for (LogRow r : rows) {
                if (r.world() == null) continue;
                String key = r.world() + "|" + r.x() + "|" + r.y() + "|" + r.z();
                long[] a = spots.get(key);
                if (a == null) {
                    if (spots.size() >= 4000) continue;
                    a = new long[3];
                    spots.put(key, a);
                    where.put(key, new String[]{r.world(), String.valueOf(r.x()), String.valueOf(r.y()), String.valueOf(r.z())});
                }
                long n = Math.max(1, r.amount());
                a[Actions.TAKE.equals(r.action()) ? 0 : 1] += n;
                a[2] = Math.max(a[2], r.time());
                String item = r.data() == null ? "" : (r.data().startsWith("minecraft:") ? r.data().substring(10) : r.data());
                if (!item.isEmpty()) items.computeIfAbsent(key, k -> new HashMap<>()).merge(item.length() > 60 ? item.substring(0, 60) : item, n, Long::sum);
            }
            if (rows.size() < PROFILE_PAGE) break;
            if (page == PROFILE_PAGES - 1) more = true;
        }
        List<Map.Entry<String, long[]>> sl = new ArrayList<>(spots.entrySet());
        sl.sort((a, b) -> Long.compare(b.getValue()[0] + b.getValue()[1], a.getValue()[0] + a.getValue()[1]));
        List<Map<String, Object>> containers = new ArrayList<>();
        for (int i = 0; i < Math.min(20, sl.size()); i++) {
            String key = sl.get(i).getKey();
            long[] a = sl.get(i).getValue();
            String[] w = where.get(key);
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("w", w[0]);
            o.put("x", Integer.parseInt(w[1]));
            o.put("y", Integer.parseInt(w[2]));
            o.put("z", Integer.parseInt(w[3]));
            String top = "";
            long best = -1;
            Map<String, Long> im = items.get(key);
            if (im != null) for (Map.Entry<String, Long> e : im.entrySet()) if (e.getValue() > best) { best = e.getValue(); top = e.getKey(); }
            o.put("d", top);
            o.put("taken", a[0]);
            o.put("put", a[1]);
            o.put("last", a[2]);
            Query oq = new Query();
            oq.since = since;
            oq.actions = cq.actions;
            oq.worlds = List.of(w[0]);
            oq.radius = 0;
            oq.x = Integer.parseInt(w[1]);
            oq.y = Integer.parseInt(w[2]);
            oq.z = Integer.parseInt(w[3]);
            List<Object> oargs = new ArrayList<>();
            String oc = db.playerClause(uuid, oargs);
            Map<String, Long> others = new HashMap<>();
            for (LogRow r : db.select(oq, 300, 0, "NOT " + oc, oargs)) {
                String name = r.player() == null || r.player().isEmpty() ? "?" : r.player();
                others.merge(name, 1L, Long::sum);
            }
            o.put("others", top(others, "p", 5));
            containers.add(o);
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("days", days);
        res.put("materials", materials);
        res.put("containers", containers);
        res.put("truncated", more || mats.size() >= 3000 || spots.size() >= 4000);
        return res;
    }

    // ---------- database ----------

    private Map<String, Object> dbInfo(WebDb db, WebHost.Config c) throws Exception {
        WebDb.DbInfo i = db.info();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", i.type());
        m.put("version", i.version());
        m.put("size_bytes", i.sizeBytes());
        m.put("rows", i.rows());
        m.put("oldest", i.oldest());
        m.put("newest", i.newest());
        m.put("queue", i.queue());
        m.put("retention_days", c.retentionDays());
        m.put("location", i.location());
        List<Map<String, Object>> tables = new ArrayList<>();
        tables.add(Map.of("name", "logs", "rows", i.rows()));
        tables.add(Map.of("name", "up_names", "rows", i.nameRows()));
        m.put("tables", tables);
        return m;
    }

    private Map<String, Object> maintenance(WebDb db, Map<String, Object> p) throws Exception {
        if (db.busy()) throw new JobException("A database migration is running. Try again afterwards.");
        String op = WebJson.str(p, "op", "");
        Map<String, Object> m = new LinkedHashMap<>();
        if (op.equals("purge")) {
            int days = WebJson.integer(p, "days", 0);
            if (days < 7 || days > 3650) throw new JobException("Purge keeps at least 7 days. Enter between 7 and 3650 days.");
            long deleted = db.purge(System.currentTimeMillis() - days * DAY);
            host.info("Dashboard purge removed " + deleted + " rows older than " + days + " days.");
            host.audit("dashboard purge", "older than " + days + "d, " + deleted + " rows");
            m.put("op", "purge");
            m.put("deleted", deleted);
        } else if (op.equals("optimize")) {
            WebDb.Optimized o = db.optimize();
            host.info("Dashboard optimized the database.");
            host.audit("dashboard optimize", "database optimized");
            m.put("op", "optimize");
            m.put("size_before", o.sizeBefore());
            m.put("size_after", o.sizeAfter());
        } else {
            throw new JobException("The operation must be purge or optimize.");
        }
        return m;
    }
}
