package de.muffin.universalprotect;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Permissions that an owner of the dashboard handed out to players. Only the nodes of this plugin can ever be granted,
 * every value is checked again here, and nothing is applied unless web.remote.permissions is switched on in config.yml.
 */
public final class WebPerms {
    private WebPerms() {}

    public static final List<String> NODES = List.of(
            "universalprotect.use", "universalprotect.rollback", "universalprotect.alerts", "universalprotect.investigate",
            "universalprotect.audit", "universalprotect.manage", "universalprotect.purge", "universalprotect.admin",
            "universalprotect.web", "universalprotect.networking");

    /** What "universalprotect.admin" includes (the same as the children in plugin.yml). */
    private static final Set<String> ADMIN_IMPLIES = Set.of("universalprotect.use", "universalprotect.rollback", "universalprotect.alerts",
            "universalprotect.investigate", "universalprotect.audit", "universalprotect.manage", "universalprotect.purge");

    private static final Pattern UUID_RE = Pattern.compile("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");

    /** Granted nodes including everything they imply, for platforms that check permissions themselves (Fabric). */
    private static volatile Map<String, Set<String>> expanded = Map.of();

    /** Replaces the state (used by platforms without their own permission attachments). */
    public static void set(Map<String, Set<String>> raw) {
        Map<String, Set<String>> m = new HashMap<>();
        for (Map.Entry<String, Set<String>> e : raw.entrySet()) {
            Set<String> s = new HashSet<>(e.getValue());
            if (s.contains("universalprotect.admin")) s.addAll(ADMIN_IMPLIES);
            for (String n : ADMIN_IMPLIES) if (s.contains(n)) { s.add("universalprotect.use"); break; }
            if (!s.isEmpty()) m.put(e.getKey().toLowerCase(Locale.ROOT), s);
        }
        expanded = Map.copyOf(m);
    }

    /** True if the dashboard granted this node to the player. */
    public static boolean has(String uuid, String node) {
        if (uuid == null || node == null) return false;
        Set<String> s = expanded.get(uuid.toLowerCase(Locale.ROOT));
        return s != null && s.contains(node);
    }

    static boolean validUuid(String u) { return u != null && UUID_RE.matcher(u).matches(); }

    /** Turns the answer of GET /api/agent/v1/permissions into uuid -> nodes. Unknown nodes and malformed ids are dropped. */
    @SuppressWarnings("unchecked")
    static Map<String, Set<String>> build(Map<String, Object> root) {
        Map<String, Set<String>> groups = new HashMap<>();
        Object g = root.get("groups");
        if (g instanceof List<?> gl) {
            for (Object o : gl) {
                if (!(o instanceof Map<?, ?> gm)) continue;
                Object name = gm.get("name");
                Object perms = gm.get("perms");
                if (!(name instanceof String) || !(perms instanceof List<?> pl)) continue;
                Set<String> set = new HashSet<>();
                for (Object p : pl) if (p instanceof String ps && NODES.contains(ps)) set.add(ps);
                groups.put((String) name, set);
            }
        }
        Map<String, Set<String>> out = new LinkedHashMap<>();
        Object m = root.get("members");
        if (m instanceof List<?> ml) {
            for (Object o : ml) {
                if (!(o instanceof Map<?, ?> mm)) continue;
                Object uuid = mm.get("uuid");
                Object gs = mm.get("groups");
                if (!(uuid instanceof String u) || !(gs instanceof List<?> gl2)) continue;
                String id = u.toLowerCase(Locale.ROOT);
                if (!validUuid(id)) continue;
                Set<String> nodes = new HashSet<>();
                for (Object gn : gl2) {
                    if (gn instanceof String gname && groups.containsKey(gname)) nodes.addAll(groups.get(gname));
                }
                if (!nodes.isEmpty() && out.size() < 5000) out.put(id, nodes);
            }
        }
        return out;
    }

    // ---------- persistence: the state survives a restart, but only for a server that is still linked ----------

    private static File file(File dir) { return new File(dir, "web-perms.json"); }

    static void save(File dir, long version, Map<String, Set<String>> perms) throws IOException {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("version", version);
        Map<String, Object> p = new LinkedHashMap<>();
        for (Map.Entry<String, Set<String>> e : perms.entrySet()) { List<String> l = new ArrayList<>(e.getValue()); java.util.Collections.sort(l); p.put(e.getKey(), l); }
        root.put("perms", p);
        Path target = file(dir).toPath();
        Path tmp = target.resolveSibling("web-perms.json.tmp");
        Files.writeString(tmp, WebJson.write(root), StandardCharsets.UTF_8);
        try { Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------")); } catch (UnsupportedOperationException | IOException ignored) { /* not a POSIX file system */ }
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
    }

    /** The stored version, or -1; fills perms with the stored state. */
    @SuppressWarnings("unchecked")
    static long load(File dir, Map<String, Set<String>> perms) {
        File f = file(dir);
        if (!f.isFile() || f.length() > 4_000_000) return -1;
        try {
            Map<String, Object> root = WebJson.parseObject(Files.readString(f.toPath(), StandardCharsets.UTF_8));
            Object p = root.get("perms");
            if (p instanceof Map<?, ?> pm) {
                for (Map.Entry<?, ?> e : pm.entrySet()) {
                    if (!(e.getKey() instanceof String k) || !validUuid(k) || !(e.getValue() instanceof List<?> l)) continue;
                    Set<String> set = new HashSet<>();
                    for (Object o : l) if (o instanceof String s && NODES.contains(s)) set.add(s);
                    if (!set.isEmpty()) perms.put(k, set);
                }
            }
            return WebJson.lng(root, "version", -1);
        } catch (IOException | RuntimeException e) {
            return -1;
        }
    }

    static void delete(File dir) {
        try { Files.deleteIfExists(file(dir).toPath()); } catch (IOException ignored) { /* best effort */ }
    }
}
