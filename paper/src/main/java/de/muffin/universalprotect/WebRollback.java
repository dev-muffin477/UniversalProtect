package de.muffin.universalprotect;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Rollbacks and restores on behalf of the dashboard: checks every parameter again, keeps the runs that are active, and reports
 * their progress back. The actual work is done by the platform's rollback engine (the same code that runs /up rollback);
 * this class never touches the world itself.
 */
public final class WebRollback {

    /** What the rollback engine of the platform offers to the dashboard. */
    public interface Port {
        /** Computes what a rollback would change, without changing anything. Blocks; call it off the server thread. */
        Map<String, Object> preview(Query q, boolean restore, int max) throws Exception;

        /** Plans and runs the rollback in the background. Everything that happens afterwards is reported through the run. */
        void start(Query q, boolean restore, int max, Run run);
    }

    /** Sends one progress report to the dashboard (a JSON object). */
    public interface Reporter { void send(String json) throws Exception; }

    /** The most changes one run may contain, whatever the dashboard asks for. */
    public static final int MAX_CHANGES = 200_000;
    private static final int MAX_ACTIVE = 2;
    private static final long KEEP_DONE_MS = 30 * 60_000L;
    private static final long KEEP_UNREPORTED_MS = 24 * 3_600_000L;

    /** One run: what the dashboard may steer (pause, resume, cancel) and what the engine reports. */
    public static final class Run {
        private final String id;
        private final String actor;
        private final boolean restore;
        private final Set<String> skipKeys;
        private final Set<String> skipKinds;
        private volatile String state = "planning";
        private volatile boolean paused;
        private volatile boolean cancelled;
        private volatile boolean dirty = true;
        private volatile boolean terminal;
        private volatile boolean reported;
        private volatile int total;
        private volatile int processed;
        private volatile int skipped;
        private volatile int failed;
        private volatile long startedAt;
        private volatile long finishedAt;
        private volatile long lastSent;
        private volatile int sendFailures;
        private volatile String error = "";
        private volatile List<String> errors = List.of();
        private volatile Map<String, Object> result;
        /** The number of steps of the plan that are done (set by the engine, used to flag exactly those log entries). */
        public volatile int opsDone;

        Run(String id, String actor, boolean restore, Set<String> skipKeys, Set<String> skipKinds) {
            this.id = id;
            this.actor = actor;
            this.restore = restore;
            this.skipKeys = skipKeys;
            this.skipKinds = skipKinds;
        }

        public String id() { return id; }

        /** The dashboard account that started the run (already reduced to safe characters). */
        public String actor() { return actor; }

        public boolean restore() { return restore; }

        public boolean cancelled() { return cancelled; }

        public boolean paused() { return paused; }

        public boolean skipsKey(String key) { return !skipKeys.isEmpty() && skipKeys.contains(key); }

        public boolean skipsKind(String kind) { return !skipKinds.isEmpty() && skipKinds.contains(kind); }

        public boolean hasSkips() { return !skipKeys.isEmpty() || !skipKinds.isEmpty(); }

        public boolean finished() { return terminal; }

        /** Planning is over, the changes begin. */
        public void begin(int totalChanges) {
            if (terminal) return;
            total = Math.max(0, totalChanges);
            if (startedAt == 0) startedAt = System.currentTimeMillis();
            state = paused ? "paused" : "running";
            dirty = true;
        }

        /** Called from the server thread, cheap. */
        public void progress(int processedChanges, int skippedChanges, int failedChanges) {
            if (terminal) return;
            processed = Math.max(0, processedChanges);
            skipped = Math.max(0, skippedChanges);
            failed = Math.max(0, failedChanges);
            String s = paused ? "paused" : "running";
            if (!s.equals(state) && (state.equals("running") || state.equals("paused"))) state = s;
            dirty = true;
        }

        /** The final state. Later calls do nothing. */
        public void finish(String finalState, String errorText, List<String> errorList, Map<String, Object> resultData) {
            if (terminal) return;
            state = finalState;
            error = errorText == null ? "" : errorText;
            errors = errorList == null ? List.of() : errorList;
            result = resultData;
            finishedAt = System.currentTimeMillis();
            terminal = true;
            dirty = true;
        }

        Map<String, Object> report() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("run_id", id);
            m.put("state", state);
            m.put("total", total);
            m.put("processed", processed);
            m.put("skipped", skipped);
            m.put("failed", failed);
            long from = startedAt;
            long to = terminal ? finishedAt : System.currentTimeMillis();
            double secs = from > 0 ? Math.max(0.001, (to - from) / 1000.0) : 0;
            m.put("speed", secs > 0 ? Math.round(processed / secs * 10.0) / 10.0 : 0.0);
            if (!errors.isEmpty()) m.put("errors", errors);
            if (!error.isEmpty()) m.put("error", error);
            if (terminal && result != null) m.put("result", result);
            return m;
        }
    }

    private final WebHost host;
    private final Map<String, Run> runs = new ConcurrentHashMap<>();
    private volatile Reporter reporter;
    private ScheduledExecutorService loop;

    public WebRollback(WebHost host) { this.host = host; }

    public void setReporter(Reporter r) { this.reporter = r; }

    // ---------- requests from the dashboard ----------

    public Map<String, Object> run(String type, WebHost.Config c, Map<String, Object> p) throws Exception {
        switch (type) {
            case "rb_control":
                return control(p);
            case "rb_status":
                return status(p);
            case "rb_preview":
            case "rb_start":
                if (!c.rollback()) throw new WebJobs.JobException("Rollbacks from the dashboard are switched off in the server's configuration (web.remote.rollback).");
                if (host.db() == null) throw new WebJobs.JobException("The server's log database is not available.");
                WebRollback.Port port = host.rollbackPort();
                if (port == null) throw new WebJobs.JobException("This server cannot run rollbacks from the dashboard.");
                return "rb_preview".equals(type) ? preview(port, p) : start(port, p);
            default:
                throw new WebJobs.JobException("Unknown request type.");
        }
    }

    private Map<String, Object> preview(Port port, Map<String, Object> p) throws Exception {
        Query q = queryOf(p);
        boolean restore = bool(p, "restore");
        int max = maxOf(p);
        Map<String, Object> res = port.preview(q, restore, max);
        host.audit("dashboard rollback preview", describe(p, restore, max));
        return res;
    }

    private Map<String, Object> start(Port port, Map<String, Object> p) throws Exception {
        String id = WebJson.str(p, "run_id", "");
        if (!id.matches("[0-9a-f]{16}")) throw new WebJobs.JobException("The request has no valid run ID.");
        Run known = runs.get(id);
        if (known != null) return accepted();
        int active = 0;
        for (Run r : runs.values()) if (!r.terminal) active++;
        if (active >= MAX_ACTIVE) throw new WebJobs.JobException("Too many rollbacks are running on this server. Wait until one has finished.");
        Query q = queryOf(p);
        boolean restore = bool(p, "restore");
        int max = maxOf(p);
        Map<String, Object> skip = WebJson.obj(p, "skip");
        Set<String> keys = new LinkedHashSet<>();
        Set<String> kinds = new LinkedHashSet<>();
        if (skip != null) {
            for (String k : WebJson.strings(skip, "keys")) if (keys.size() < 5000 && k != null && k.length() <= 160) keys.add(k);
            for (String k : WebJson.strings(skip, "kinds")) if (kinds.size() < 40 && k != null && k.length() <= 80) kinds.add(k);
        }
        String actor = actorName(WebJson.str(p, "actor", ""));
        Run run = new Run(id, actor, restore, keys, kinds);
        if (runs.putIfAbsent(id, run) != null) return accepted();
        ensureLoop();
        host.audit("dashboard rollback start", "run " + id + " by " + actor + ": " + describe(p, restore, max));
        try {
            port.start(q, restore, max, run);
        } catch (RuntimeException e) {
            run.finish("failed", "The server could not start the run.", null, null);
            throw new WebJobs.JobException("The server could not start the run.");
        }
        return accepted();
    }

    private static Map<String, Object> accepted() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("accepted", true);
        return m;
    }

    private Map<String, Object> control(Map<String, Object> p) throws WebJobs.JobException {
        Run r = runs.get(WebJson.str(p, "run_id", ""));
        if (r == null) throw new WebJobs.JobException("This server does not know that run any more.");
        String action = WebJson.str(p, "action", "");
        if (r.terminal) throw new WebJobs.JobException("The run is already over.");
        switch (action) {
            case "pause":
                r.paused = true;
                break;
            case "resume":
                r.paused = false;
                break;
            case "cancel":
                r.cancelled = true;
                r.paused = false;
                break;
            default:
                throw new WebJobs.JobException("Choose pause, resume or cancel.");
        }
        r.dirty = true;
        host.audit("dashboard rollback " + action, "run " + r.id + " by " + r.actor);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        return m;
    }

    private Map<String, Object> status(Map<String, Object> p) {
        Run r = runs.get(WebJson.str(p, "run_id", ""));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("known", r != null);
        if (r != null) {
            m.put("state", r.state);
            m.put("report", r.report());
        }
        return m;
    }

    /** Takes over a run that was interrupted by a restart and is resumed from the journal. Returns null if the dashboard link is not allowed to report it. */
    public Run adopt(String id, String actor, boolean restore, int total) {
        WebHost.Config c = host.config();
        if (c == null || !c.enabled() || !c.rollback() || id == null || !id.matches("[0-9a-f]{16}")) return null;
        Run run = new Run(id, actorName(actor), restore, Set.of(), Set.of());
        Run old = runs.putIfAbsent(id, run);
        if (old != null) return null;
        ensureLoop();
        run.begin(total);
        host.audit("dashboard rollback resumed", "run " + id + " by " + run.actor + " after a restart");
        return run;
    }

    // ---------- reporting ----------

    private synchronized void ensureLoop() {
        if (loop != null) return;
        loop = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "UniversalProtect-WebRollback");
            t.setDaemon(true);
            return t;
        });
        loop.scheduleWithFixedDelay(this::tick, 2, 2, TimeUnit.SECONDS);
    }

    /** Called when a run reaches its final state: the report goes out at once, not at the next tick. */
    public void flush() {
        ScheduledExecutorService l = loop;
        if (l != null) {
            try { l.execute(this::tick); } catch (RuntimeException ignored) { /* shutting down */ }
        }
    }

    private void tick() {
        try {
            long now = System.currentTimeMillis();
            for (Run r : runs.values()) {
                if (r.terminal) {
                    if (!r.reported) {
                        send(r);
                        if (now - r.finishedAt > KEEP_UNREPORTED_MS) runs.remove(r.id);
                    } else if (now - r.finishedAt > KEEP_DONE_MS) {
                        runs.remove(r.id);
                    }
                } else if (r.dirty && now - r.lastSent >= 1500L || now - r.lastSent >= 15_000L) {
                    send(r);
                }
            }
        } catch (RuntimeException ignored) {
            // reporting must never break anything
        }
    }

    private void send(Run r) {
        Reporter rep = reporter;
        if (rep == null) return;
        r.dirty = false;
        try {
            rep.send(WebJson.write(r.report()));
            r.lastSent = System.currentTimeMillis();
            r.sendFailures = 0;
            if (r.terminal) r.reported = true;
        } catch (Exception e) {
            r.dirty = true;
            if (r.terminal && ++r.sendFailures >= 40) r.reported = true;
        }
    }

    /** Stops the reporting thread (the plugin is shutting down). Runs that are still going finish in the game, the dashboard asks for their state later. */
    public synchronized void stop() {
        if (loop != null) { loop.shutdownNow(); loop = null; }
    }

    // ---------- parameters ----------

    private static boolean bool(Map<String, Object> m, String k) {
        Object v = m.get(k);
        if (v instanceof Boolean b) return b;
        return v instanceof String s && s.equalsIgnoreCase("true");
    }

    private static int maxOf(Map<String, Object> p) {
        int max = WebJson.integer(p, "max", 50_000);
        return Math.max(1, Math.min(MAX_CHANGES, max));
    }

    /** Letters, digits, underscore, dot and dash, at most 32: the name goes into the journal and the audit log. */
    static String actorName(String in) {
        StringBuilder sb = new StringBuilder();
        if (in != null) for (int i = 0; i < in.length() && sb.length() < 32; i++) {
            char ch = in.charAt(i);
            if ((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9') || ch == '_' || ch == '.' || ch == '-') sb.append(ch);
        }
        return sb.length() == 0 ? "dashboard" : sb.toString();
    }

    private static List<String> list(Map<String, Object> p, String key, int count, int len) {
        List<String> out = new ArrayList<>();
        for (String s : WebJson.strings(p, key)) {
            if (s == null) continue;
            String t = s.strip();
            if (t.length() > len) t = t.substring(0, len);
            if (!t.isEmpty() && out.size() < count) out.add(t);
        }
        return out;
    }

    private static int clamp(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }

    /** Builds the engine's query from the dashboard's parameters. Every value is checked here, whatever the web service sent. */
    static Query queryOf(Map<String, Object> p) throws WebJobs.JobException {
        Query q = new Query();
        q.users = list(p, "users", 20, 40);
        q.excludeUsers = list(p, "xusers", 20, 40);
        String acts = WebJson.str(p, "actions", "");
        if (!acts.isBlank()) {
            Set<String> a = WebJobs.actionsFor(acts);
            a.retainAll(Actions.ROLLBACKABLE);
            if (a.isEmpty()) throw new WebJobs.JobException("Choose at least one kind of change that can be rolled back.");
            q.actions = a;
            q.rawAction = acts.length() > 120 ? acts.substring(0, 120) : acts;
        }
        q.since = Math.max(0, WebJson.lng(p, "since", 0));
        q.until = Math.max(0, WebJson.lng(p, "until", 0));
        q.worlds = list(p, "worlds", 10, 64);
        q.include = list(p, "include", 20, 64);
        q.exclude = list(p, "exclude", 20, 64);
        Map<String, Object> box = WebJson.obj(p, "box");
        if (box != null) {
            int x1 = clamp(WebJson.integer(box, "x1", 0), -30_000_000, 30_000_000), x2 = clamp(WebJson.integer(box, "x2", 0), -30_000_000, 30_000_000);
            int z1 = clamp(WebJson.integer(box, "z1", 0), -30_000_000, 30_000_000), z2 = clamp(WebJson.integer(box, "z2", 0), -30_000_000, 30_000_000);
            q.box = new int[]{Math.min(x1, x2), Math.min(z1, z2), Math.max(x1, x2), Math.max(z1, z2)};
        }
        int radius = WebJson.integer(p, "radius", -1);
        if (radius > 0) {
            if (q.worlds.isEmpty()) throw new WebJobs.JobException("A radius needs a world.");
            q.radius = clamp(radius, 1, 1000);
            q.x = clamp(WebJson.integer(p, "x", 0), -30_000_000, 30_000_000);
            q.y = clamp(WebJson.integer(p, "y", 0), -2048, 4096);
            q.z = clamp(WebJson.integer(p, "z", 0), -30_000_000, 30_000_000);
        }
        if (q.users.isEmpty() && q.since == 0 && q.box == null && q.radius < 0 && q.worlds.isEmpty() && q.include.isEmpty()) {
            throw new WebJobs.JobException("Narrow the rollback down with a player, a time range, a world or an area.");
        }
        return q;
    }

    private static String describe(Map<String, Object> p, boolean restore, int max) {
        StringBuilder sb = new StringBuilder(restore ? "restore" : "rollback");
        List<String> users = list(p, "users", 5, 40);
        if (!users.isEmpty()) sb.append(" players ").append(String.join(",", users));
        List<String> worlds = list(p, "worlds", 3, 64);
        if (!worlds.isEmpty()) sb.append(" in ").append(String.join(",", worlds));
        if (WebJson.obj(p, "box") != null) sb.append(" area");
        if (WebJson.integer(p, "radius", -1) > 0) sb.append(" radius ").append(WebJson.integer(p, "radius", -1));
        long since = WebJson.lng(p, "since", 0);
        if (since > 0) sb.append(" since ").append(java.time.Instant.ofEpochMilli(since));
        sb.append(" max ").append(max);
        String s = sb.toString();
        return s.length() > 300 ? s.substring(0, 300) : s;
    }
}
