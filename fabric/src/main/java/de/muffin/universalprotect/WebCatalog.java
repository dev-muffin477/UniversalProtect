package de.muffin.universalprotect;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Documentation of all /up commands, sent to the dashboard so it can show an always up-to-date command reference.
 * It is plain data and identical on Paper and Fabric. The harness test compares the names against the real command
 * handler so nothing can be forgotten.
 */
public final class WebCatalog {
    private WebCatalog() {}

    static final String USE = "universalprotect.use";
    static final String ADMIN = "universalprotect.admin";
    static final String WEB = "universalprotect.web";
    static final String ROLLBACK = "universalprotect.rollback";
    static final String ALERTS = "universalprotect.alerts";
    static final String INVESTIGATE = "universalprotect.investigate";
    static final String AUDIT = "universalprotect.audit";
    static final String MANAGE = "universalprotect.manage";
    static final String PURGE = "universalprotect.purge";

    private static final String[][] NO_ARGS = {};

    private static Map<String, Object> cmd(String name, String usage, String description, String permission, String category,
                                           String[][] args, String[] examples, boolean consoleOnly) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("usage", usage);
        m.put("description", description);
        m.put("permission", permission);
        m.put("category", category);
        List<Map<String, Object>> a = new ArrayList<>();
        for (String[] x : args) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("name", x[0]);
            o.put("description", x[1]);
            o.put("optional", x.length > 2 && x[2].equals("optional"));
            a.add(o);
        }
        m.put("args", a);
        m.put("examples", List.of(examples));
        m.put("console_only", consoleOnly);
        return m;
    }

    private static final String[][] FILTER_ARGS = {
            {"u:<players>", "Only these players (comma separated). Entities can be written as #name.", "optional"},
            {"t:<time>", "How far back to look, e.g. 30m, 2h, 1d, 1w or 1d12h.", "optional"},
            {"r:<radius|#world|#global>", "A radius around you, a whole world (#world_nether) or everything (#global).", "optional"},
            {"a:<actions>", "Action types, e.g. block, +block, -block, container, inventory, item, kill, spawn, chat, command, sign, session, username.", "optional"},
            {"i:<text>", "Only entries that contain this (a block, item or entity name).", "optional"},
            {"e:<text>", "Leave out entries that contain this.", "optional"},
            {"f:<text>", "Text filter, only together with a:chat, a:command or a:sign.", "optional"},
            {"p:<page>", "Result page.", "optional"},
    };

    /** The command documentation. Order is the order shown in the dashboard. */
    public static List<Map<String, Object>> commands() {
        List<Map<String, Object>> l = new ArrayList<>();
        l.add(cmd("help", "/up help", "Shows the commands you are allowed to use.", USE, "Basics",
                NO_ARGS, new String[]{"/up help"}, false));
        l.add(cmd("status", "/up status", "Shows the plugin version, the database engine and whether logging is running.", USE, "Basics",
                NO_ARGS, new String[]{"/up status"}, false));
        l.add(cmd("stats", "/up stats", "Shows how many rows the database holds, its size, and the storage used by each log type.", USE, "Basics",
                NO_ARGS, new String[]{"/up stats"}, false));
        l.add(cmd("inspect", "/up inspect", "Turns the block inspector on or off. Left-click a block for its history, right-click for the history of the placed position.", USE, "Lookup",
                NO_ARGS, new String[]{"/up inspect", "/up i"}, false));
        l.add(cmd("lookup", "/up lookup <parameters>", "Searches the log. Combine any of the parameters. Add #count for a total only, #summary for a summary or #verbose for details.", USE, "Lookup",
                FILTER_ARGS, new String[]{"/up lookup u:Steve t:1d a:+block r:20", "/up l a:chat f:grief t:3h r:#global", "/up lookup u:Alex a:container i:diamond t:2d"}, false));
        l.add(cmd("near", "/up near", "Looks up everything within 5 blocks of you.", USE, "Lookup",
                new String[][]{{"r:<radius>", "Another radius.", "optional"}, {"t:<time>", "How far back to look.", "optional"}}, new String[]{"/up near", "/up near r:10 t:1h"}, false));
        l.add(cmd("page", "/up page [number[:lines]]", "Shows another page of your last lookup.", USE, "Lookup",
                new String[][]{{"number", "Page number. Without it the next page is shown.", "optional"}, {"lines", "Lines per page, appended with a colon.", "optional"}},
                new String[]{"/up page", "/up page 3", "/up page 2:20"}, false));
        l.add(cmd("rollback", "/up rollback <parameters>", "Undoes changes of players or entities. A time (t:) is required. Use #preview first to see the result before it is applied.", ROLLBACK, "Rollback",
                new String[][]{{"t:<time>", "How far back to roll back (required)."}, {"u:<players>", "Whose changes to undo.", "optional"}, {"r:<radius|#world|#global>", "Area. From the console an area is required.", "optional"},
                        {"a:<actions>", "Only these action types.", "optional"}, {"i:<text>", "Only this block or item.", "optional"}, {"e:<text>", "Leave this out.", "optional"},
                        {"#preview", "Show the result first; confirm with /up apply.", "optional"}, {"#command", "Also roll back changes made by commands such as /fill.", "optional"}},
                new String[]{"/up rollback u:Steve t:2h r:30 #preview", "/up rb u:Steve t:1d r:#global"}, false));
        l.add(cmd("restore", "/up restore <parameters>", "Re-applies changes that were rolled back. Takes the same parameters as rollback.", ROLLBACK, "Rollback",
                new String[][]{{"t:<time>", "How far back (required)."}, {"u:<players>", "Whose changes.", "optional"}, {"r:<radius|#world|#global>", "Area.", "optional"}, {"#preview", "Show the result first.", "optional"}},
                new String[]{"/up restore u:Steve t:2h r:30"}, false));
        l.add(cmd("apply", "/up apply", "Applies the rollback or restore that you previewed with #preview.", ROLLBACK, "Rollback",
                NO_ARGS, new String[]{"/up apply"}, false));
        l.add(cmd("cancel", "/up cancel", "Discards the previewed rollback or restore.", ROLLBACK, "Rollback",
                NO_ARGS, new String[]{"/up cancel"}, false));
        l.add(cmd("undo", "/up undo", "Reverts your last rollback or restore.", ROLLBACK, "Rollback",
                NO_ARGS, new String[]{"/up undo"}, false));
        l.add(cmd("purge", "/up purge t:<time> [parameters] [#optimize]", "Deletes log entries older than the given time. At least 24 hours must remain. Use #optimize to shrink the database file afterwards.", PURGE, "Maintenance",
                new String[][]{{"t:<time>", "Delete entries older than this (1d or more)."}, {"r:<radius|#world>", "Limit to an area.", "optional"}, {"i:<text>", "Limit to a block, item or entity.", "optional"},
                        {"a:<actions>", "Limit to action types.", "optional"}, {"#optimize", "Optimize the database afterwards. On its own it only optimizes.", "optional"}},
                new String[]{"/up purge t:30d", "/up purge t:60d #optimize", "/up purge #optimize"}, false));
        l.add(cmd("clear", "/up clear <category> [t:<time>]", "Deletes a whole log type to save space (for example blocks, chat or containers). You have to confirm with /up clear confirm.", PURGE, "Maintenance",
                new String[][]{{"category", "The log type to delete."}, {"t:<time>", "Only entries older than this (1d or more).", "optional"}, {"confirm | cancel", "Confirms or cancels the pending request.", "optional"}},
                new String[]{"/up clear chat t:30d", "/up clear confirm"}, false));
        l.add(cmd("compact", "/up compact t:<time> [#dry]", "Summarises old block rows per player, chunk and day. The last 7 days always stay in full detail.", PURGE, "Maintenance",
                new String[][]{{"t:<time>", "Summarise entries older than this (7d or more)."}, {"#dry", "Only show what would happen.", "optional"}},
                new String[]{"/up compact t:30d #dry", "/up compact t:30d"}, false));
        l.add(cmd("migrate-db", "/up migrate-db <sqlite|mysql|duckdb|clickhouse> [--full-validation]", "Moves the log to another database engine while the server is running.", ADMIN, "Maintenance",
                new String[][]{{"type", "The target database engine."}, {"--full-validation", "Compare every row after copying.", "optional"}},
                new String[]{"/up migrate-db mysql", "/up migrate-db duckdb --full-validation"}, true));
        l.add(cmd("import-coreprotect", "/up import-coreprotect sqlite|mysql ...", "Imports a CoreProtect database into UniversalProtect.", ADMIN, "Maintenance",
                new String[][]{{"sqlite|mysql", "The CoreProtect database type."}, {"connection details", "A file path for sqlite or host, database and credentials for mysql.", "optional"}},
                new String[]{"/up import-coreprotect sqlite plugins/CoreProtect/database.db"}, true));
        l.add(cmd("investigate", "/up investigate [r:<radius>] [t:<time>]", "Incident report for the area around you: suspects, links between them and a timeline.", INVESTIGATE, "Investigation",
                new String[][]{{"r:<radius>", "Radius around you (default 15).", "optional"}, {"t:<time>", "How far back (default 2h).", "optional"}},
                new String[]{"/up investigate", "/up inv r:30 t:6h"}, false));
        l.add(cmd("timeline", "/up timeline <player|#entity> [t:<time>] [a:<actions>] [p:<page>]", "Shows everything a player or entity did in order.", INVESTIGATE, "Investigation",
                new String[][]{{"player|#entity", "Who to show."}, {"t:<time>", "How far back (default 24h).", "optional"}, {"a:<actions>", "Only these action types.", "optional"}, {"p:<page>", "Result page.", "optional"}},
                new String[]{"/up timeline Steve", "/up tl Steve t:6h a:block"}, false));
        l.add(cmd("audit", "/up audit [t:<time>] [u:<staff>]", "Shows what staff members did with the plugin: rollbacks, purges, setting changes and lookups of other players.", AUDIT, "Investigation",
                new String[][]{{"t:<time>", "How far back (default 7d).", "optional"}, {"u:<staff>", "Only this staff member.", "optional"}},
                new String[]{"/up audit", "/up audit t:30d u:Alex"}, false));
        l.add(cmd("alerts", "/up alerts", "Turns in-game ore and anomaly alerts on or off for you.", ALERTS, "Admin",
                NO_ARGS, new String[]{"/up alerts"}, false));
        l.add(cmd("reload", "/up reload", "Reloads the configuration, the per-world files and the blacklist.", MANAGE, "Admin",
                NO_ARGS, new String[]{"/up reload"}, false));
        l.add(cmd("consumer", "/up consumer", "Pauses or resumes logging.", MANAGE, "Admin",
                NO_ARGS, new String[]{"/up consumer"}, false));
        l.add(cmd("web", "/up web <pair|status|unlink>", "Connects this server to the UniversalProtect dashboard. pair prints a code that a dashboard administrator enters on the website.", WEB, "Dashboard",
                new String[][]{{"pair", "Starts linking and shows a one-time code."}, {"status", "Shows whether the link works and what is shared."}, {"unlink", "Removes the link and the stored access token."}},
                new String[]{"/up web pair", "/up web status", "/up web unlink"}, false));
        return l;
    }

    /** Names only, for the consistency check against the real command handler. */
    public static List<String> names() {
        List<String> out = new ArrayList<>();
        for (Map<String, Object> c : commands()) out.add((String) c.get("name"));
        return out;
    }
}
