package de.muffin.universalprotect;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.function.Consumer;

/**
 * The connection from this Minecraft server to the UniversalProtect dashboard service.
 *
 * Security model:
 *  - The server only ever opens outgoing HTTPS connections. Nothing listens for the dashboard.
 *  - Linking uses a one-time code that a dashboard administrator enters on the website; the access token is then
 *    handed to the server exactly once and only its hash is stored by the service.
 *  - The token is kept in a file that only the server's user can read, is bound to the configured URL (it is never sent
 *    anywhere else), and is never written to a log or shown in chat.
 *  - Redirects are not followed, plain http is refused (except for localhost), answers are size-limited.
 *  - IP addresses are never sent, chat and command text only if the owner switched it on.
 *  - Requests from the dashboard are re-checked against this server's own configuration before they run.
 */
public final class WebAgent {
    public static final int PROTOCOL = 1;
    private static final long MAX_RESPONSE = 1_000_000;
    private static final int MAX_RESULT = 1_800_000;

    public enum State { OFF, UNLINKED, PAIRING, ONLINE, RETRYING, INCOMPATIBLE }

    private static final class AuthException extends IOException {
        private static final long serialVersionUID = 1L;
        AuthException() { super("The dashboard no longer accepts this server's access token."); }
    }

    private static final class FatalException extends IOException {
        private static final long serialVersionUID = 1L;
        FatalException(String m) { super(m); }
    }

    private record Resp(int status, String body) {}

    private record Pending(String id, String body) {}

    private final WebHost host;
    private final WebStats stats;
    private final WebJobs jobs;
    private final WebMap map;
    private final HttpClient http;
    private final Object lifecycle = new Object();

    private volatile WebHost.Config cfg;
    private volatile String base;            // normalised base URL of the dashboard, null when invalid
    private volatile String token;           // access token of this server (never logged)
    private volatile String serverId;
    private volatile State state = State.OFF;
    private volatile String lastError = "";
    private volatile long lastContact;
    private volatile String latestVersion = "";
    private volatile String versionStatus = "";
    private volatile int hbSeconds = 5;
    private volatile int pollWait = 25;
    private volatile boolean helloAgain;
    private volatile long permVersion = -1;
    private volatile boolean mapWarned;
    private volatile boolean permWarned;
    private volatile boolean running;
    private volatile long generation;
    private Thread session;
    private Thread poller;
    private Thread mapper;
    private Thread pairThread;
    private volatile ExecutorService jobPool;
    private Pending pending;
    private final Set<String> seenJobs = ConcurrentHashMap.newKeySet();
    private final long startedAt = System.currentTimeMillis();

    public WebAgent(WebHost host) {
        this.host = host;
        this.cfg = host.config();
        this.stats = new WebStats(null, cfg);
        this.jobs = new WebJobs(host);
        this.map = new WebMap(host);
        this.jobs.rollback().setReporter(body -> authed("POST", "/api/agent/v1/rollback/report", body, 15));
        host.setChunkSink(map);
        RollbackEngine.MAP_TOUCH = map;
        this.stats.setChunkSink(map);
        this.http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    /** The collector the platform feeds with log entries and alerts. */
    public WebStats stats() { return stats; }

    public WebMap map() { return map; }

    /** Rollbacks started from the dashboard. */
    public WebRollback rollback() { return jobs.rollback(); }

    public State state() { return state; }

    public boolean isLinked() { return token != null; }

    // ---------- URL handling ----------

    /** Returns the cleaned base URL, or null if it is not acceptable (needs https, except for localhost). */
    static String normalizeUrl(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        try {
            URI u = new URI(s);
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
            String h = u.getHost();
            if (h == null || u.getRawUserInfo() != null || u.getRawQuery() != null || u.getRawFragment() != null) return null;
            boolean loopback = h.equalsIgnoreCase("localhost") || h.equals("127.0.0.1") || h.equals("[::1]") || h.equals("::1");
            if (!scheme.equals("https") && !(scheme.equals("http") && loopback)) return null;
            String path = u.getRawPath() == null ? "" : u.getRawPath();
            return scheme + "://" + h.toLowerCase(Locale.ROOT) + (u.getPort() > 0 ? ":" + u.getPort() : "") + path;
        } catch (java.net.URISyntaxException e) {
            return null;
        }
    }

    // ---------- lifecycle ----------

    public void start() {
        synchronized (lifecycle) {
            cfg = host.config();
            stats.configure(cfg);
            stopThreads();
            if (!cfg.enabled()) { state = State.OFF; clearPerms(); return; }
            base = normalizeUrl(cfg.url());
            if (base == null) {
                state = State.UNLINKED;
                lastError = "web.url must be an https:// address.";
                host.warn("web.url is not valid. The dashboard link needs an https:// address.");
                return;
            }
            loadToken();
            if (token == null) { state = State.UNLINKED; clearPerms(); return; }
            restorePerms();
            beginSession();
        }
    }

    /** Called after /up reload. */
    public void reload() { start(); }

    public void stop() {
        synchronized (lifecycle) {
            String t = token, b = base;
            if (t != null && b != null && running) {
                try { call("POST", "/api/agent/v1/goodbye", t, "{}", 3); } catch (Exception ignored) { /* best effort */ }
            }
            stopThreads();
            stats.clear();
            if (state != State.OFF) state = cfg.enabled() ? State.UNLINKED : State.OFF;
        }
    }

    private void stopThreads() { stopThreads(true); }

    private void stopThreads(boolean includePair) {
        running = false;
        generation++;
        for (Thread t : new Thread[]{session, poller, mapper}) if (t != null) t.interrupt();
        if (includePair && pairThread != null) pairThread.interrupt();
        session = poller = mapper = null;
        map.clear();
        if (includePair) pairThread = null;
        ExecutorService p = jobPool;
        if (p != null) p.shutdownNow();
        jobPool = null;
        pending = null;
    }

    private void beginSession() {
        running = true;
        long gen = ++generation;
        state = State.RETRYING;
        jobPool = new ThreadPoolExecutor(1, 2, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(20), r -> {
            Thread t = new Thread(r, "UniversalProtect-WebJob");
            t.setDaemon(true);
            return t;
        });
        session = new Thread(() -> sessionLoop(gen), "UniversalProtect-Web");
        session.setDaemon(true);
        poller = new Thread(() -> pollLoop(gen), "UniversalProtect-WebPoll");
        poller.setDaemon(true);
        mapper = new Thread(() -> mapLoop(gen), "UniversalProtect-WebMap");
        mapper.setDaemon(true);
        session.start();
        poller.start();
        mapper.start();
    }

    // ---------- token file ----------

    private File tokenFile() { return new File(host.dataDir(), "web-token"); }

    private void loadToken() {
        token = null;
        serverId = null;
        File f = tokenFile();
        if (!f.isFile()) return;
        try {
            Map<String, Object> m = WebJson.parseObject(Files.readString(f.toPath(), StandardCharsets.UTF_8));
            String url = WebJson.str(m, "url", "");
            String tok = WebJson.str(m, "token", "");
            if (!url.equals(base)) {
                host.info("web.url changed since this server was linked. Run /up web pair to link it to the new address.");
                return;
            }
            if (tok.length() < 20 || tok.length() > 128) return;
            token = tok;
            serverId = WebJson.str(m, "server_id", "");
        } catch (Exception e) {
            host.warn("Could not read the dashboard token file: " + e.getClass().getSimpleName());
        }
    }

    private void saveToken(String tok, String sid) throws IOException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("url", base);
        m.put("token", tok);
        m.put("server_id", sid == null ? "" : sid);
        Path target = tokenFile().toPath();
        Path tmp = target.resolveSibling("web-token.tmp");
        Files.createDirectories(target.getParent());
        Files.deleteIfExists(tmp);
        try {
            Files.createFile(tmp, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } catch (UnsupportedOperationException e) {
            Files.createFile(tmp);
            tmp.toFile().setReadable(false, false);
            tmp.toFile().setReadable(true, true);
            tmp.toFile().setWritable(false, false);
            tmp.toFile().setWritable(true, true);
        }
        Files.writeString(tmp, WebJson.write(m), StandardCharsets.UTF_8);
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
    }

    private void forgetToken() {
        token = null;
        serverId = null;
        clearPerms();
        try { Files.deleteIfExists(tokenFile().toPath()); } catch (IOException e) { host.warn("Could not delete the dashboard token file."); }
    }

    // ---------- HTTP ----------

    private Resp call(String method, String path, String bearer, String body, int timeoutSec) throws IOException, InterruptedException {
        String b = base;
        if (b == null) throw new FatalException("No valid dashboard address configured.");
        HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(b + path))
                .timeout(Duration.ofSeconds(timeoutSec))
                .header("Accept", "application/json")
                .header("User-Agent", "UniversalProtect/" + host.pluginVersion() + " (" + host.platform() + ")");
        if (bearer != null) rb.header("Authorization", "Bearer " + bearer);
        if (method.equals("POST")) {
            rb.header("Content-Type", "application/json");
            rb.POST(HttpRequest.BodyPublishers.ofString(body == null ? "{}" : body, StandardCharsets.UTF_8));
        } else {
            rb.GET();
        }
        HttpResponse<InputStream> r = http.send(rb.build(), HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = r.body()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            long total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > MAX_RESPONSE) throw new IOException("The dashboard's answer is too large.");
                out.write(buf, 0, n);
            }
            return new Resp(r.statusCode(), out.toString(StandardCharsets.UTF_8));
        }
    }

    /** Sends an authenticated request and turns every failure into a typed exception. */
    private Map<String, Object> authed(String method, String path, String body, int timeoutSec) throws IOException, InterruptedException {
        String t = token;
        if (t == null) throw new AuthException();
        Resp r = call(method, path, t, body, timeoutSec);
        return interpret(r);
    }

    private Map<String, Object> interpret(Resp r) throws IOException {
        if (r.status() == 401) throw new AuthException();
        if (r.status() >= 300 && r.status() < 400) throw new IOException("The dashboard address redirects; redirects are not followed. Check web.url.");
        Map<String, Object> m;
        try { m = r.body().isEmpty() ? new LinkedHashMap<>() : WebJson.parseObject(r.body()); }
        catch (WebJson.JsonException e) { m = new LinkedHashMap<>(); }
        if (r.status() == 400 && "unsupported_protocol".equals(WebJson.str(WebJson.obj(m, "error"), "code", WebJson.str(m, "code", "")))) {
            throw new FatalException("This plugin version is not compatible with the dashboard. Please update the plugin.");
        }
        if (r.status() >= 400) {
            Map<String, Object> e = WebJson.obj(m, "error");
            String msg = e != null ? WebJson.str(e, "message", "") : WebJson.str(m, "message", "");
            IOException ex = new IOException("The dashboard answered with HTTP " + r.status() + (msg.isEmpty() ? "" : ": " + trim(msg, 120)));
            if (r.status() >= 400 && r.status() < 500 && r.status() != 429 && r.status() != 408) ex.addSuppressed(new FatalException("client"));
            throw ex;
        }
        return m;
    }

    private static boolean isClientError(IOException e) {
        for (Throwable s : e.getSuppressed()) if (s instanceof FatalException) return true;
        return false;
    }

    private static String trim(String s, int n) {
        return s.length() > n ? s.substring(0, n) : s;
    }

    // ---------- hello / heartbeat / events ----------

    private static volatile long nudgeAt;
    private String lastRegions;

    /** Asks the running session to send the events and a fresh player list right away (after a join or a quit), at most once per second. */
    public static void nudge() { nudgeAt = System.currentTimeMillis() + 300; }

    private Map<String, Object> helloBody() {
        WebHost.Config c = cfg;
        Map<String, Object> caps = new LinkedHashMap<>();
        caps.put("positions", c.positions());
        caps.put("feed", c.feed());
        caps.put("chat", c.chat());
        caps.put("map", c.map());
        caps.put("lookup", c.lookup());
        caps.put("db_info", c.dbInfo());
        caps.put("db_maintenance", c.dbMaintenance());
        caps.put("permissions", c.permissions());
        caps.put("chat_send", c.chatSend());
        caps.put("rollback", c.rollback());
        caps.put("worldguard", host.worldGuardAvailable());
        caps.put("worldedit", host.worldEditAvailable());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("protocol", PROTOCOL);
        m.put("platform", host.platform());
        m.put("plugin_version", host.pluginVersion());
        m.put("mc_version", host.mcVersion());
        m.put("capabilities", caps);
        m.put("commands", WebCatalog.commands());
        m.put("worlds", host.worlds());
        return m;
    }

    private void hello() throws IOException, InterruptedException {
        Map<String, Object> r = authed("POST", "/api/agent/v1/hello", WebJson.write(helloBody()), 20);
        hbSeconds = (int) Math.max(2, Math.min(60, WebJson.lng(r, "heartbeat", 5)));
        pollWait = (int) Math.max(1, Math.min(30, WebJson.lng(r, "poll_wait", 25)));
        latestVersion = WebJson.str(r, "latest", "");
        versionStatus = WebJson.str(r, "status", "");
        String sid = WebJson.str(r, "server_id", "");
        if (!sid.isEmpty()) serverId = sid;
        touch();
        if ("outdated".equals(versionStatus)) host.info("A newer UniversalProtect version is available: " + latestVersion);
    }

    private void touch() {
        lastContact = System.currentTimeMillis();
        lastError = "";
        state = State.ONLINE;
    }

    private void heartbeat() throws IOException, InterruptedException {
        CompletableFuture<WebHost.Snapshot> f = new CompletableFuture<>();
        host.snapshot(f::complete);
        WebHost.Snapshot s;
        try {
            s = f.get(4, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            return; // the server thread is busy or stuck: send nothing, the dashboard will show the server as not responding
        }
        if (s == null) return;
        WebDb db = host.db();
        boolean pos = cfg.positions();
        List<Map<String, Object>> pl = new ArrayList<>();
        List<WebHost.Player> shown = new ArrayList<>();
        Set<String> hidden = cfg.hidden();
        for (WebHost.Player p : s.players()) {
            if (pl.size() >= 500) break;
            if (hidden != null && p.name() != null && hidden.contains(p.name().toLowerCase(Locale.ROOT))) continue;
            shown.add(p);
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("uuid", p.uuid());
            o.put("name", p.name());
            o.put("world", pos ? p.world() : "");
            o.put("x", pos ? p.x() : 0);
            o.put("y", pos ? p.y() : 0);
            o.put("z", pos ? p.z() : 0);
            pl.add(o);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("online", s.online());
        m.put("max", s.max());
        m.put("tps", s.tps());
        m.put("mspt", s.mspt());
        m.put("mem_used", s.memUsedMb());
        m.put("mem_max", s.memMaxMb());
        m.put("uptime", s.uptimeSec());
        m.put("queue", db == null ? 0 : db.queued());
        m.put("db_type", db == null ? "" : db.type());
        m.put("players", pl);
        Map<String, Object> answer = authed("POST", "/api/agent/v1/heartbeat", WebJson.write(m), 15);
        touch();
        if (cfg.map()) map.players(shown);
        if (cfg.permissions()) {
            long pv = WebJson.lng(answer, "perm_version", -1);
            if (pv >= 0 && pv != permVersion) pullPerms(pv);
        }
    }

    // ---------- permissions handed out in the dashboard ----------

    /** Removes everything that was granted from the dashboard (link removed, switched off or revoked). */
    private void clearPerms() {
        permVersion = -1;
        try { WebPerms.delete(host.dataDir()); } catch (RuntimeException ignored) { /* best effort */ }
        try { host.applyPermissions(Map.of()); } catch (RuntimeException ignored) { /* best effort */ }
    }

    /** Applies the stored state after a restart (only for a linked server with web.remote.permissions on). */
    private void restorePerms() {
        if (!cfg.permissions()) { clearPerms(); return; }
        Map<String, Set<String>> m = new java.util.HashMap<>();
        long v = WebPerms.load(host.dataDir(), m);
        permVersion = v;
        if (v >= 0) host.applyPermissions(m);
    }

    private void pullPerms(long announced) throws IOException, InterruptedException {
        try {
            Map<String, Object> r = authed("GET", "/api/agent/v1/permissions", null, 20);
            long version = WebJson.lng(r, "version", -1);
            if (version < 0) return;
            Map<String, Set<String>> perms = WebPerms.build(r);
            try { WebPerms.save(host.dataDir(), version, perms); } catch (IOException e) { host.warn("Could not store the permissions from the dashboard: " + e.getClass().getSimpleName()); }
            host.applyPermissions(perms);
            permVersion = version;
            host.audit("dashboard permissions applied", "version " + version + ", " + perms.size() + " players");
            Map<String, Object> ack = new LinkedHashMap<>();
            ack.put("version", version);
            ack.put("players", perms.size());
            authed("POST", "/api/agent/v1/permissions/ack", WebJson.write(ack), 15);
        } catch (IOException e) {
            if (e instanceof AuthException || e instanceof FatalException) throw e;
            if (isClientError(e)) {
                permVersion = announced;   // do not ask again until the state changes
                if (!permWarned) { permWarned = true; host.warn("The dashboard did not hand out permissions: " + e.getMessage()); }
                return;
            }
            throw e;
        }
    }

    // ---------- live map upload ----------

    private void mapLoop(long gen) {
        int failures = 0;
        while (running && gen == generation) {
            try {
                Thread.sleep(1000);
                if (state != State.ONLINE || !cfg.map()) continue;
                List<Map<String, Object>> posts = map.collect();
                for (int i = 0; i < posts.size(); i++) {
                    try {
                        authed("POST", "/api/agent/v1/map", WebJson.write(posts.get(i)), 30);
                        failures = 0;
                    } catch (IOException e) {
                        if (e instanceof AuthException || e instanceof FatalException) throw e;
                        if (isClientError(e)) {
                            if (!mapWarned) { mapWarned = true; host.warn("The dashboard did not accept map data: " + e.getMessage()); }
                            continue;   // drop this upload, the next ones may be fine
                        }
                        for (int j = i; j < posts.size(); j++) map.retry(posts.get(j));
                        throw e;
                    }
                }
            } catch (InterruptedException e) {
                return;
            } catch (AuthException e) {
                onAuthFailure(gen);
                return;
            } catch (FatalException e) {
                try { Thread.sleep(600_000); } catch (InterruptedException ie) { return; }
            } catch (IOException | RuntimeException e) {
                failures++;
                try { Thread.sleep(Math.min(60_000L, 2000L << Math.min(failures, 5))); } catch (InterruptedException ie) { return; }
            }
        }
    }

    private void flushEvents() throws IOException, InterruptedException {
        if (pending == null) {
            WebStats.Batch b = stats.drain(System.currentTimeMillis());
            if (b.isEmpty()) return;
            Map<String, Object> m = new LinkedHashMap<>();
            String id = UUID.randomUUID().toString().replace("-", "");
            m.put("batch", id);
            m.put("events", b.events());
            m.put("alerts", b.alerts());
            if (b.agg() != null) m.put("agg", b.agg());
            String body = WebJson.write(m);
            if (body.length() > 900_000) return; // cannot happen with the built-in limits; never send an oversized batch
            pending = new Pending(id, body);
        }
        try {
            authed("POST", "/api/agent/v1/events", pending.body(), 20);
            pending = null;
            touch();
        } catch (IOException e) {
            if (e instanceof AuthException || e instanceof FatalException) throw e;
            if (isClientError(e)) { pending = null; host.warn("The dashboard rejected a batch of statistics and it was dropped: " + e.getMessage()); return; }
            throw e;
        }
    }

    /** Sends the WorldGuard regions (only when they changed, or when forced after a new session). An empty list removes old ones. */
    private void uploadRegions(boolean force) throws IOException, InterruptedException {
        List<Map<String, Object>> list = host.worldGuardRegions();
        if (list == null && !force) return;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("regions", list == null ? List.of() : list);
        String body = WebJson.write(m);
        if (!force && body.equals(lastRegions)) return;
        if (body.length() > 900_000) return;
        try {
            authed("POST", "/api/agent/v1/regions", body, 20);
            lastRegions = body;
        } catch (IOException e) {
            if (e instanceof AuthException || e instanceof FatalException) throw e;
            if (isClientError(e)) { lastRegions = body; return; } // an older dashboard does not know the endpoint: do not retry
            throw e;
        }
    }

    private void sessionLoop(long gen) {
        int failures = 0;
        boolean hello = false;
        long lastHb = 0, lastEv = 0, lastWg = 0, lastNudge = 0;
        boolean wgForce = false;
        while (running && gen == generation) {
            try {
                if (!hello || helloAgain) {
                    helloAgain = false;
                    hello();
                    hello = true;
                    wgForce = true;
                }
                long now = System.currentTimeMillis();
                long na = nudgeAt;
                if (na != 0 && now >= na) {
                    nudgeAt = 0;
                    if (now - lastNudge >= 1000) { lastNudge = now; lastEv = 0; lastHb = 0; }
                }
                if (now - lastEv >= 3000) { lastEv = now; flushEvents(); }
                if (now - lastHb >= hbSeconds * 1000L) { lastHb = now; heartbeat(); }
                if (now - lastWg >= (wgForce ? 0L : 60_000L)) { lastWg = now; boolean f = wgForce; wgForce = false; uploadRegions(f); }
                failures = 0;
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            } catch (AuthException e) {
                onAuthFailure(gen);
                return;
            } catch (FatalException e) {
                state = State.INCOMPATIBLE;
                lastError = e.getMessage();
                host.warn(e.getMessage());
                try { Thread.sleep(600_000); } catch (InterruptedException ie) { return; }
            } catch (IOException | RuntimeException e) {
                failures++;
                hello = false;
                if (state != State.INCOMPATIBLE) state = State.RETRYING;
                lastError = describe(e);
                if (failures == 1 || failures % 20 == 0) host.warn("Cannot reach the dashboard (" + lastError + "). Retrying.");
                try { Thread.sleep(Math.min(120_000L, 3000L << Math.min(failures, 5))); } catch (InterruptedException ie) { return; }
            }
        }
    }

    private static String describe(Exception e) {
        String m = e.getMessage();
        if (e instanceof java.net.ConnectException) return "connection refused";
        if (e instanceof java.net.http.HttpTimeoutException) return "timeout";
        if (e instanceof javax.net.ssl.SSLException) return "TLS error";
        return m == null || m.isEmpty() ? e.getClass().getSimpleName() : trim(m, 160);
    }

    private void onAuthFailure(long gen) {
        synchronized (lifecycle) {
            if (gen != generation) return;
            host.warn("The dashboard no longer accepts this server (it was removed there). Run /up web pair to link it again.");
            stopThreads();
            forgetToken();
            state = State.UNLINKED;
            lastError = "Not linked.";
        }
    }

    // ---------- command channel ----------

    private void pollLoop(long gen) {
        int failures = 0;
        while (running && gen == generation) {
            try {
                if (state != State.ONLINE) { Thread.sleep(1000); continue; }
                Map<String, Object> r = authed("GET", "/api/agent/v1/commands?wait=" + pollWait, null, pollWait + 15);
                failures = 0;
                Object js = r.get("jobs");
                if (js instanceof List<?> l) {
                    for (Object o : l) {
                        if (o instanceof Map<?, ?> m) {
                            @SuppressWarnings("unchecked") Map<String, Object> job = (Map<String, Object>) m;
                            dispatch(job);
                        }
                    }
                }
            } catch (InterruptedException e) {
                return;
            } catch (AuthException e) {
                onAuthFailure(gen);
                return;
            } catch (IOException | RuntimeException e) {
                failures++;
                try { Thread.sleep(Math.min(30_000L, 1000L << Math.min(failures, 5))); } catch (InterruptedException ie) { return; }
            }
        }
    }

    private void dispatch(Map<String, Object> job) {
        String id = WebJson.str(job, "id", "");
        String type = WebJson.str(job, "type", "");
        if (!id.matches("[A-Za-z0-9_-]{8,64}") || type.isEmpty()) return;
        if (!seenJobs.add(id)) return;
        if (seenJobs.size() > 500) seenJobs.clear();
        long deadline = WebJson.lng(job, "deadline", 0);
        Map<String, Object> params = WebJson.obj(job, "params");
        ExecutorService pool = jobPool;
        if (pool == null) return;
        try {
            pool.execute(() -> runJob(id, type, params == null ? new LinkedHashMap<>() : params, deadline));
        } catch (RejectedExecutionException e) {
            sendResult(id, false, null, "The server is busy. Try again in a moment.");
        }
    }

    private void runJob(String id, String type, Map<String, Object> params, long deadline) {
        if (deadline > 0 && System.currentTimeMillis() > deadline) return;
        Map<String, Object> data = null;
        String error = null;
        try {
            data = jobs.run(type, params);
        } catch (WebJobs.JobException e) {
            error = e.getMessage();
        } catch (Exception e) {
            host.warn("A dashboard request (" + type + ") failed: " + e);
            error = "The server could not run this request.";
        }
        sendResult(id, error == null, data, error);
    }

    private void sendResult(String id, boolean ok, Map<String, Object> data, String error) {
        try {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ok", ok);
            if (ok) m.put("data", data); else m.put("error", error == null ? "Failed." : error);
            String body = WebJson.write(m);
            if (body.length() > MAX_RESULT) {
                m = new LinkedHashMap<>();
                m.put("ok", false);
                m.put("error", "The result is too large. Narrow the search.");
                body = WebJson.write(m);
            }
            authed("POST", "/api/agent/v1/commands/" + id + "/result", body, 20);
        } catch (AuthException e) {
            onAuthFailure(generation);
        } catch (Exception e) {
            host.warn("Could not deliver a dashboard result: " + describe(e));
        }
    }

    // ---------- pairing and commands (/up web ...) ----------

    /** Starts linking. Messages for the person who typed the command are delivered through out (from any thread). */
    public void pair(Consumer<String> out) {
        synchronized (lifecycle) {
            cfg = host.config();
            if (!cfg.enabled()) { out.accept("The dashboard link is switched off. Set web.enabled: true in config.yml, run /up reload and try again."); return; }
            base = normalizeUrl(cfg.url());
            if (base == null) { out.accept("web.url must be an https:// address."); return; }
            if (token != null) { out.accept("This server is already linked. Use /up web unlink first if you want to link it again."); return; }
            if (pairThread != null) pairThread.interrupt();
            String name = cfg.serverName() == null || cfg.serverName().isBlank() ? "Minecraft server" : cfg.serverName();
            String urlBase = base;
            Thread t = new Thread(() -> pairing(out, name, urlBase), "UniversalProtect-WebPair");
            t.setDaemon(true);
            pairThread = t;
            state = State.PAIRING;
            t.start();
        }
    }

    private void pairing(Consumer<String> out, String name, String urlBase) {
        try {
            Map<String, Object> req = new LinkedHashMap<>();
            req.put("name", name);
            req.put("platform", host.platform());
            req.put("plugin_version", host.pluginVersion());
            req.put("mc_version", host.mcVersion());
            req.put("protocol", PROTOCOL);
            Resp r = call("POST", "/api/agent/v1/pair/start", null, WebJson.write(req), 15);
            Map<String, Object> m = interpret(r);
            String code = WebJson.str(m, "code", "");
            String secret = WebJson.str(m, "poll_secret", "");
            int expires = (int) Math.max(60, Math.min(900, WebJson.lng(m, "expires_in", 600)));
            int interval = (int) Math.max(2, Math.min(10, WebJson.lng(m, "interval", 3)));
            String verify = WebJson.str(m, "verify_url", "");
            if (!code.matches("[A-Za-z0-9 -]{4,20}") || secret.length() < 20) { out.accept("The dashboard sent an unexpected answer. Check web.url."); state = State.UNLINKED; return; }
            if (!verify.startsWith(urlBase + "/")) verify = urlBase + "/#/link?code=" + code;
            out.accept("Open " + verify + " and sign in as an administrator, or enter the code " + code + " in the dashboard under 'Link a server'. The code is valid for " + (expires / 60) + " minutes.");
            long end = System.currentTimeMillis() + expires * 1000L;
            while (System.currentTimeMillis() < end) {
                Thread.sleep(interval * 1000L);
                Map<String, Object> pr = interpret(call("POST", "/api/agent/v1/pair/poll", null, WebJson.write(Map.of("poll_secret", secret)), 15));
                String st = WebJson.str(pr, "status", "");
                if (st.equals("pending")) continue;
                if (st.equals("approved")) {
                    String tok = WebJson.str(pr, "token", "");
                    String sid = WebJson.str(pr, "server_id", "");
                    if (tok.length() < 20 || tok.length() > 128 || !tok.startsWith("upa_")) { out.accept("The dashboard sent an unexpected answer."); break; }
                    synchronized (lifecycle) {
                        if (!urlBase.equals(base)) { out.accept("web.url changed while linking. Run /up web pair again."); break; }
                        saveToken(tok, sid);
                        token = tok;
                        serverId = sid;
                        stopThreads(false);
                        beginSession();
                    }
                    out.accept("Linked. This server now appears in the dashboard. Statistics are being sent.");
                    host.info("This server was linked to the dashboard.");
                    host.audit("dashboard linked", "claimed by " + trim(WebJson.str(pr, "claimed_by", "?"), 40));
                    return;
                }
                if (st.equals("expired")) { out.accept("The code expired. Run /up web pair again."); break; }
                out.accept("The link request is no longer valid. Run /up web pair again.");
                break;
            }
            if (state == State.PAIRING) state = State.UNLINKED;
        } catch (InterruptedException e) {
            // cancelled by a newer request, shutdown or reload
        } catch (IOException e) {
            out.accept("Could not link: " + describe(e));
            if (state == State.PAIRING) state = State.UNLINKED;
        } catch (RuntimeException e) {
            out.accept("Could not link: " + e.getClass().getSimpleName());
            if (state == State.PAIRING) state = State.UNLINKED;
        }
    }

    public void unlink(Consumer<String> out) {
        synchronized (lifecycle) {
            String t = token;
            if (t == null && pairThread == null) { out.accept("This server is not linked."); return; }
            if (t != null) {
                try { call("POST", "/api/agent/v1/unlink", t, "{}", 8); }
                catch (Exception e) { out.accept("Could not tell the dashboard (" + describe(e) + "). The access token was removed here; remove the server in the dashboard as well."); }
            }
            stopThreads();
            forgetToken();
            state = cfg.enabled() ? State.UNLINKED : State.OFF;
            host.audit("dashboard unlinked", "");
            out.accept("Unlinked. The access token was deleted.");
        }
    }

    public List<String> statusLines() {
        List<String> l = new ArrayList<>();
        WebHost.Config c = host.config();
        State s = state;
        String text = switch (s) {
            case OFF -> "switched off (web.enabled: false)";
            case UNLINKED -> "not linked (run /up web pair)";
            case PAIRING -> "waiting for an administrator to enter the code";
            case ONLINE -> "connected";
            case RETRYING -> "linked, but the dashboard cannot be reached right now";
            case INCOMPATIBLE -> "not compatible, update the plugin";
        };
        l.add("Dashboard: " + text);
        l.add("Address: " + (c.url() == null ? "" : c.url()));
        if (!lastError.isEmpty() && s != State.ONLINE) l.add("Last problem: " + lastError);
        if (lastContact > 0) l.add("Last contact: " + ((System.currentTimeMillis() - lastContact) / 1000) + "s ago");
        if (!versionStatus.isEmpty() && !latestVersion.isEmpty()) l.add("Version check: " + versionStatus + " (latest " + latestVersion + ")");
        l.add("Shared: positions " + onOff(c.positions()) + ", live feed " + onOff(c.feed()) + ", chat/command text " + onOff(c.chat()) + ", map " + onOff(c.map()));
        l.add("Allowed requests: lookup " + onOff(c.lookup()) + ", database info " + onOff(c.dbInfo()) + ", database maintenance " + onOff(c.dbMaintenance()) + ", permissions " + onOff(c.permissions()) + ", chat from the dashboard " + onOff(c.chatSend()) + ", rollbacks " + onOff(c.rollback()));
        return l;
    }

    private static String onOff(boolean b) { return b ? "on" : "off"; }
}
