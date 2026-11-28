package de.muffin.universalprotect;

import org.bukkit.Bukkit;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Reads the WorldGuard regions through reflection (WorldGuard is optional and not a build dependency). Main thread only. */
final class WorldGuardBridge {
    private WorldGuardBridge() {}

    static boolean installed() {
        return Bukkit.getPluginManager().getPlugin("WorldGuard") != null;
    }

    private static Object call(Object target, String type, String method) throws Exception {
        Method m = Class.forName(type).getMethod(method);
        return m.invoke(target);
    }

    /** Name and bounding box of every loaded region (the global region is skipped). At most max entries. */
    static List<Map<String, Object>> regions(int max) throws Exception {
        Object wg = Class.forName("com.sk89q.worldguard.WorldGuard").getMethod("getInstance").invoke(null);
        Object platform = call(wg, "com.sk89q.worldguard.WorldGuard", "getPlatform");
        Object container = call(platform, "com.sk89q.worldguard.internal.platform.WorldGuardPlatform", "getRegionContainer");
        Collection<?> managers = (Collection<?>) call(container, "com.sk89q.worldguard.protection.regions.RegionContainer", "getLoaded");
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object manager : managers) {
            String world = (String) call(manager, "com.sk89q.worldguard.protection.managers.RegionManager", "getName");
            Map<?, ?> regions = (Map<?, ?>) call(manager, "com.sk89q.worldguard.protection.managers.RegionManager", "getRegions");
            for (Object region : regions.values()) {
                if (out.size() >= max) return out;
                String rc = "com.sk89q.worldguard.protection.regions.ProtectedRegion";
                String type = String.valueOf(call(region, rc, "getType"));
                String kind;
                if (type.equals("CUBOID")) kind = "cuboid";
                else if (type.equals("POLYGON")) kind = "poly";
                else continue; // the global region has no area
                Object lo = call(region, rc, "getMinimumPoint");
                Object hi = call(region, rc, "getMaximumPoint");
                String bv = "com.sk89q.worldedit.math.BlockVector3";
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("w", world);
                m.put("n", (String) call(region, rc, "getId"));
                m.put("k", kind);
                m.put("x1", ((Number) call(lo, bv, "getBlockX")).intValue());
                m.put("y1", ((Number) call(lo, bv, "getBlockY")).intValue());
                m.put("z1", ((Number) call(lo, bv, "getBlockZ")).intValue());
                m.put("x2", ((Number) call(hi, bv, "getBlockX")).intValue());
                m.put("y2", ((Number) call(hi, bv, "getBlockY")).intValue());
                m.put("z2", ((Number) call(hi, bv, "getBlockZ")).intValue());
                m.put("p", ((Number) call(region, rc, "getPriority")).intValue());
                out.add(m);
            }
        }
        return out;
    }
}
