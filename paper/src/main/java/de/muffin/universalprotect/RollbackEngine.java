package de.muffin.universalprotect;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.Container;
import org.bukkit.block.data.BlockData;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;

import java.sql.SQLException;
import java.util.*;

public final class RollbackEngine implements WebRollback.Port {
    private static final String AIR = "minecraft:air";
    private static final int PREVIEW_TOP = 8;
    private static final int RECON_MAX = 300;
    private static final int PREVIEW_TOP_VERBOSE = 30;

    private record Pos(int x, int y, int z) {}

    private sealed interface Op permits BlockOp, ContainerOp, EntityOp, InvOp, ReconOp, DropOp {}

    private record BlockOp(String world, int x, int y, int z, String data, String extra, String facing) implements Op {
        boolean frame() { return FrameState.isFrame(data) || facing != null; }
    }

    private record ContainerOp(String world, int x, int y, int z, String item, int amount, boolean add) implements Op {}

    private record EntityOp(String world, int x, int y, int z, boolean spawn, String type, String data, String uuid) implements Op {}

    private record InvOp(String uuid, String player, String item, int amount, boolean add) implements Op {}

    /** A PUT into another container by a player who had picked up items of a broken container. */
    private record PutRef(long id, String world, int x, int y, int z, String item, int[] left) {}

    private record Pickup(long id, String uuid, String player, String item, int amount, List<PutRef> puts, boolean handled) {}

    /** Keeps a restored container from duplicating items that were dropped, picked up or moved after it was broken. */
    private record ReconOp(String world, int x, int y, int z, String data, String extra, List<Pickup> pickups,
                           String breakerUuid, String breaker, long time) implements Op {}

    /** Block items of broken blocks that must leave the world again: dropped items and pickups of the breaker. */
    private record DropOp(String world, String uuid, String player, String data, int count, List<int[]> cells, List<Pickup> pickups) implements Op {}

    private static final class Plan {
        final boolean restore;
        final Query query;
        final Map<String, Map<Pos, BlockOp>> blocks = new LinkedHashMap<>();
        final List<ContainerOp> containers = new ArrayList<>();
        final List<EntityOp> entities = new ArrayList<>();
        final List<InvOp> inventories = new ArrayList<>();
        final List<Op> recon = new ArrayList<>();
        final List<Long> rowIds = new ArrayList<>();
        // only filled for runs and previews of the dashboard (web = true)
        boolean web, truncated;
        final List<Object> rowRefs = new ArrayList<>();
        final Map<String, String> expected = new HashMap<>();
        final Map<String, String> who = new HashMap<>();
        final Map<String, Integer> byPlayer = new HashMap<>();
        final Map<String, Object[]> multi = new LinkedHashMap<>();
        int rows, blockRows, containerRows, entityRows, inventoryRows;

        Plan(boolean restore, Query query) { this.restore = restore; this.query = query; }

        int size() {
            int n = containers.size() + entities.size() + inventories.size() + recon.size();
            for (Map<Pos, BlockOp> m : blocks.values()) n += m.size();
            return n;
        }

        List<ContainerOp> early() {
            List<ContainerOp> out = new ArrayList<>();
            for (ContainerOp c : containers) {
                if (c.add()) continue;
                Map<Pos, BlockOp> m = blocks.get(c.world());
                BlockOp b = m == null ? null : m.get(new Pos(c.x(), c.y(), c.z()));
                if (b != null && AIR.equals(b.data())) out.add(c);
            }
            return out;
        }

        int prefix() { return recon.size() + early().size(); }

        List<Op> flatten() {
            List<Op> all = new ArrayList<>(size());
            all.addAll(recon);
            List<ContainerOp> early = early();
            all.addAll(early);
            Set<ContainerOp> earlySet = Collections.newSetFromMap(new IdentityHashMap<>());
            earlySet.addAll(early);
            for (Map<Pos, BlockOp> m : blocks.values()) all.addAll(m.values());
            for (ContainerOp c : containers) if (!earlySet.contains(c)) all.add(c);
            all.addAll(entities);
            all.addAll(inventories);
            return all;
        }
    }

    private static final class Stats {
        int blockTotal, blockChanged, blockUnchanged, blockFailed, frames, worldMissing;
        final Map<String, Integer> transitions = new HashMap<>();
        final Map<String, Integer> perWorld = new TreeMap<>();
        int[] min, max;
        final Map<String, int[]> containerItems = new TreeMap<>();
        final Set<String> containerSpots = new HashSet<>();
        int containerDone, containerSkipped;
        final Map<String, int[]> entityTypes = new TreeMap<>();
        int entitySkipped;
        final Map<String, int[]> invPlayers = new TreeMap<>();
        int invDone, invOffline;
        int reconGround, reconInv, reconMoved, reconQueued, reconMissed;
        final List<Object[]> previewBlocks = new ArrayList<>();
        long millis;

        void bounds(int x, int y, int z) {
            if (min == null) { min = new int[]{x, y, z}; max = new int[]{x, y, z}; return; }
            min[0] = Math.min(min[0], x); min[1] = Math.min(min[1], y); min[2] = Math.min(min[2], z);
            max[0] = Math.max(max[0], x); max[1] = Math.max(max[1], y); max[2] = Math.max(max[2], z);
        }
    }

    private record Pending(Plan plan, List<Object[]> shown, BukkitTask expiry) {}

    private record UndoState(Plan inverse, List<Long> flagIds, boolean flagValue) {}

    private final UniversalProtect plugin;
    private final DatabaseManager db;
    private final Map<UUID, Pending> pending = new HashMap<>();
    private final Map<UUID, UndoState> undo = new HashMap<>();

    public RollbackEngine(UniversalProtect plugin, DatabaseManager db) {
        this.plugin = plugin;
        this.db = db;
    }

    public void start(CommandSender sender, Query q, boolean restore) {
        db.submit(() -> {
            try {
                db.flushNow();
                Plan plan = buildPlan(q, restore);
                if (plan.rows == 0 || plan.size() == 0) {
                    Msg.err(sender, "Nothing to " + (restore ? "restore" : "roll back") + ": no matching log entries.");
                    return;
                }
                boolean preview = q.hasTag("preview");
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (preview) runDry(sender, plan);
                    else runReal(sender, plan, restore ? "Restore" : "Rollback", true);
                });
            } catch (Exception e) {
                plugin.getLogger().warning("Rollback/Restore failed: " + e.getMessage());
                e.printStackTrace();
                Msg.err(sender, "Action failed, see console.");
            }
        });
    }

    public void apply(CommandSender sender) {
        Pending p = pending.remove(DatabaseManager.keyOf(sender));
        if (p == null) { Msg.err(sender, "No pending preview. Use /up rollback ... #preview first."); return; }
        p.expiry().cancel();
        revertPreview(sender, p.shown());
        runReal(sender, p.plan(), p.plan().restore ? "Restore" : "Rollback", true);
    }

    public void cancel(CommandSender sender) {
        Pending p = pending.remove(DatabaseManager.keyOf(sender));
        if (p == null) { Msg.err(sender, "No pending preview."); return; }
        p.expiry().cancel();
        revertPreview(sender, p.shown());
        Msg.ok(sender, "Preview cancelled.");
    }

    public void undo(CommandSender sender) {
        UndoState u = undo.remove(DatabaseManager.keyOf(sender));
        if (u == null || u.inverse().size() == 0) { Msg.err(sender, "No pending actions to undo."); return; }
        runUndo(sender, u);
    }

    private Plan buildPlan(Query q, boolean restore) throws SQLException { return buildPlan(q, restore, 0); }

    /** limit > 0: a plan for the dashboard with at most that many log entries (the newest first for a rollback), plus what the dashboard needs to show. */
    private Plan buildPlan(Query q, boolean restore, int limit) throws SQLException {
        Set<String> acts = new LinkedHashSet<>();
        if (q.actions == null) acts.addAll(Actions.ROLLBACKABLE);
        else for (String a : q.actions) if (Actions.ROLLBACKABLE.contains(a)) acts.add(a);
        Plan plan = new Plan(restore, q);
        if (acts.isEmpty()) return plan;

        Query rq = q.copy();
        rq.actions = acts;
        plan.web = limit > 0;
        List<LogRow> rows = db.selectRows(rq, restore, limit > 0 ? limit + 1L : 0L, 0,
                "(action IN ('" + Actions.PLACED + "','" + Actions.BROKE + "') OR rolled_back = ?)", List.of(restore ? 1 : 0));
        if (limit > 0 && rows.size() > limit) { rows = new ArrayList<>(rows.subList(0, limit)); plan.truncated = true; }

        List<Object[]> reconCandidates = new ArrayList<>();
        Map<String, DropGroup> dropGroups = new LinkedHashMap<>();
        for (LogRow r : rows) {
            boolean used = false;
            Object ref = null;
            String a = r.action();
            switch (a) {
                case Actions.PLACED, Actions.BROKE -> {
                    String target, extra = null;
                    if (restore) {
                        target = Actions.BROKE.equals(a) ? AIR : r.data();
                    } else {
                        target = r.oldData() != null ? r.oldData() : AIR;
                        extra = r.oldExtra();
                    }
                    if (target == null) break;
                    String facing = FrameState.facingOf(r.data());
                    if (facing == null) facing = FrameState.facingOf(r.oldData());
                    BlockOp op = new BlockOp(r.world(), r.x(), r.y(), r.z(), target, extra, facing);
                    plan.blocks.computeIfAbsent(r.world(), k -> new LinkedHashMap<>()).put(new Pos(r.x(), r.y(), r.z()), op);
                    plan.blockRows++;
                    if (plan.web) {
                        String bk = bkey(r.world(), r.x(), r.y(), r.z());
                        ref = bk;
                        boolean broke = Actions.BROKE.equals(a);
                        String now = restore ? (broke ? r.data() : (r.oldData() != null ? r.oldData() : AIR)) : (broke ? AIR : r.data());
                        if (now != null) plan.expected.putIfAbsent(bk, baseId(now));
                        String pn = r.player() == null ? "" : r.player();
                        String prev = plan.who.putIfAbsent(bk, pn);
                        if (prev != null && !prev.equals(pn) && plan.multi.size() < 5000) plan.multi.putIfAbsent(bk, new Object[]{r.world(), r.x(), r.y(), r.z(), prev + ", " + pn});
                    }
                    if (!restore && Actions.BROKE.equals(a) && extra != null && extra.startsWith("inv:") && reconCandidates.size() < RECON_MAX
                            && plugin.settings().reconcileContainers()) {
                        reconCandidates.add(new Object[]{r, target, extra});
                    }
                    if (!restore && Actions.BROKE.equals(a) && r.uuid() != null && r.data() != null
                            && plugin.settings().reconcileBlocks()
                            && System.currentTimeMillis() - r.time() <= plugin.settings().reconcileWindowMs()) {
                        int br = r.data().indexOf('[');
                        String bid = br < 0 ? r.data() : r.data().substring(0, br);
                        DropGroup g = dropGroups.computeIfAbsent(r.world() + "|" + r.uuid() + "|" + bid,
                                k -> new DropGroup(r.world(), r.uuid(), r.player(), bid, r.time()));
                        g.count++;
                        g.max = Math.max(g.max, r.time());
                        if (g.cells.size() < 400) g.cells.add(new int[]{r.x(), r.y(), r.z()});
                    }
                    used = true;
                }
                case Actions.PUT, Actions.TAKE -> {
                    if (r.oldExtra() == null) break;
                    boolean put = Actions.PUT.equals(a);
                    ContainerOp cop = new ContainerOp(r.world(), r.x(), r.y(), r.z(), r.oldExtra(), Math.max(1, r.amount()), restore == put);
                    plan.containers.add(cop);
                    ref = cop;
                    plan.containerRows++;
                    used = true;
                }
                case Actions.INV_ADD, Actions.INV_REMOVE -> {
                    if (r.oldExtra() == null || r.uuid() == null) break;
                    boolean added = Actions.INV_ADD.equals(a);
                    InvOp iop = new InvOp(r.uuid(), r.player(), r.oldExtra(), Math.max(1, r.amount()), restore == added);
                    plan.inventories.add(iop);
                    ref = iop;
                    plan.inventoryRows++;
                    used = true;
                }
                case Actions.KILL, Actions.SPAWN -> {
                    boolean kill = Actions.KILL.equals(a);
                    boolean respawn = restore != kill;
                    if (respawn && r.oldExtra() == null) break;
                    if (!respawn && r.meta() == null) break;
                    String type = r.data() == null ? "?" : r.data().split(":")[0].toLowerCase(Locale.ROOT);
                    EntityOp eop = new EntityOp(r.world(), r.x(), r.y(), r.z(), respawn, type, r.oldExtra(), r.meta());
                    plan.entities.add(eop);
                    ref = eop;
                    plan.entityRows++;
                    used = true;
                }
                default -> {  }
            }
            if (used) {
                plan.rowIds.add(r.id());
                plan.rows++;
                if (plan.web) {
                    plan.rowRefs.add(ref);
                    plan.byPlayer.merge(r.player() == null || r.player().isEmpty() ? "?" : r.player(), 1, Integer::sum);
                }
            }
        }
        Set<Long> planned = new HashSet<>(plan.rowIds);
        Set<Long> reconUsed = new HashSet<>();
        Map<Long, PutRef> putCache = new HashMap<>();
        for (Object[] c : reconCandidates) {
            plan.recon.add(reconFor((LogRow) c[0], (String) c[1], (String) c[2], reconUsed, planned, putCache));
        }
        buildDrops(plan, dropGroups, planned);
        return plan;
    }

    private static final class DropGroup {
        final String world, uuid, player, base;
        final List<int[]> cells = new ArrayList<>();
        int count;
        long min, max;

        DropGroup(String world, String uuid, String player, String base, long time) {
            this.world = world; this.uuid = uuid; this.player = player; this.base = base; this.min = time; this.max = time;
        }
    }

    /** Block items that players picked up after breaking blocks, so a rollback does not leave them in the inventory. */
    private void buildDrops(Plan plan, Map<String, DropGroup> groups, Set<Long> planned) throws SQLException {
        if (groups.isEmpty()) return;
        final long window = 5L * 60_000L;
        Map<String, long[]> span = new HashMap<>();
        for (DropGroup g : groups.values()) {
            long[] s = span.computeIfAbsent(g.uuid, k -> new long[]{g.min, g.max});
            s[0] = Math.min(s[0], g.min);
            s[1] = Math.max(s[1], g.max);
        }
        Map<String, List<LogRow>> picks = new HashMap<>();
        for (Map.Entry<String, long[]> e : span.entrySet()) {
            Query pq = new Query();
            pq.type = "inventory";
            pq.actions = Set.of(Actions.INV_ADD);
            pq.since = e.getValue()[0];
            pq.until = e.getValue()[1] + window;
            picks.put(e.getKey(), db.selectRows(pq, true, 20000, 0, "meta = ? AND uuid = ? AND rolled_back = 0",
                    List.<Object>of("pickup", e.getKey())));
        }
        int made = 0;
        for (DropGroup g : groups.values()) {
            if (made++ >= RECON_MAX) break;
            List<Pickup> list = new ArrayList<>();
            for (LogRow p : picks.getOrDefault(g.uuid, List.of())) {
                if (p.oldExtra() == null || p.time() < g.min || p.time() > g.max + window) continue;
                list.add(new Pickup(p.id(), p.uuid(), p.player(), p.oldExtra(), Math.max(1, p.amount()), List.of(), planned.contains(p.id())));
            }
            plan.recon.add(new DropOp(g.world, g.uuid, g.player, g.base, g.count, g.cells, list));
        }
    }

    private PendingReclaim reclaimStore;

    private synchronized PendingReclaim reclaim() {
        if (reclaimStore == null) reclaimStore = new PendingReclaim(plugin.getDataFolder());
        return reclaimStore;
    }

    private static boolean same(ItemStack a, ItemStack b) { return a.isSimilar(b); }

    private static int takeFrom(Player pl, ItemStack proto, int n) {
        PlayerInventory inv = pl.getInventory();
        ItemStack rm = proto.clone();
        rm.setAmount(n);
        int left = 0;
        for (ItemStack s : inv.removeItem(rm).values()) left += s.getAmount();
        if (left > 0) {
            ItemStack[] armor = inv.getArmorContents();
            boolean changed = false;
            for (int i = 0; i < armor.length && left > 0; i++) {
                ItemStack a = armor[i];
                if (a == null || !a.isSimilar(proto)) continue;
                int t = Math.min(left, a.getAmount());
                left -= t;
                if (t >= a.getAmount()) armor[i] = null; else a.setAmount(a.getAmount() - t);
                changed = true;
            }
            if (changed) inv.setArmorContents(armor);
        }
        if (left > 0) {
            ItemStack off = inv.getItemInOffHand();
            if (off != null && off.isSimilar(proto)) {
                int t = Math.min(left, off.getAmount());
                left -= t;
                if (t >= off.getAmount()) inv.setItemInOffHand(null);
                else { off.setAmount(off.getAmount() - t); inv.setItemInOffHand(off); }
            }
        }
        return n - left;
    }

    public void applyPending(Player p) {
        try {
            for (PendingReclaim.Entry e : reclaim().take(p.getUniqueId().toString())) {
                ItemStack proto = ItemSerializer.decode(e.item());
                if (proto == null) continue;
                int removed = takeFrom(p, proto, e.amount());
                plugin.getLogger().info("[Reclaim] Took back " + removed + " of " + e.amount() + " x "
                        + proto.getType().name().toLowerCase(Locale.ROOT) + " from " + p.getName() + " (container rollback while the player was offline).");
            }
        } catch (Exception ex) {
            plugin.getLogger().warning("[Reclaim] Failed for " + p.getName() + ": " + ex.getMessage());
        }
    }

    private ReconOp reconFor(LogRow r, String data, String extra, Set<Long> used, Set<Long> planned, Map<Long, PutRef> putCache) throws SQLException {
        long until = r.time() + plugin.settings().reconcileWindowMs();
        Query pq = new Query();
        pq.type = "inventory";
        pq.actions = Set.of(Actions.INV_ADD);
        pq.worlds = List.of(r.world());
        pq.x = r.x(); pq.y = r.y(); pq.z = r.z();
        pq.radius = plugin.settings().reconcileRadius();
        pq.since = r.time();
        pq.until = until;
        Map<String, List<PutRef>> putsBy = new HashMap<>();
        List<Pickup> list = new ArrayList<>();
        for (LogRow p : db.selectRows(pq, true, 0, 0, "meta = ? AND rolled_back = 0", List.<Object>of("pickup"))) {
            if (p.oldExtra() == null || p.uuid() == null || !used.add(p.id())) continue;
            List<PutRef> puts = putsBy.get(p.uuid());
            if (puts == null) {
                puts = new ArrayList<>();
                Query cq = new Query();
                cq.type = "container";
                cq.actions = Set.of(Actions.PUT);
                cq.since = r.time();
                cq.until = until;
                for (LogRow c : db.selectRows(cq, true, 0, 0, "uuid = ? AND rolled_back = 0", List.<Object>of(p.uuid()))) {
                    if (c.oldExtra() == null || planned.contains(c.id())) continue;
                    PutRef ref = putCache.get(c.id());
                    if (ref == null) {
                        ref = new PutRef(c.id(), c.world(), c.x(), c.y(), c.z(), c.oldExtra(), new int[]{Math.max(1, c.amount())});
                        putCache.put(c.id(), ref);
                    }
                    puts.add(ref);
                }
                putsBy.put(p.uuid(), puts);
            }
            list.add(new Pickup(p.id(), p.uuid(), p.player(), p.oldExtra(), Math.max(1, p.amount()), puts, planned.contains(p.id())));
        }
        return new ReconOp(r.world(), r.x(), r.y(), r.z(), data, extra, list, r.uuid(), r.player(), r.time());
    }

    private void step(Op op, Stats st, boolean dry, Plan inverse) {
        switch (op) {
            case BlockOp b -> stepBlock(b, st, dry, inverse);
            case ContainerOp c -> stepContainer(c, st, dry, inverse);
            case EntityOp e -> stepEntity(e, st, dry, inverse);
            case InvOp i -> stepInventory(i, st, dry, inverse);
            case ReconOp r -> stepRecon(r, st, dry, inverse);
            case DropOp d -> stepDrop(d, st, dry, inverse);
        }
    }

    /** Set by the web agent: the live map is told which chunks a rollback changed. */
    static volatile WebMap MAP_TOUCH;

    private static void touch(String world, int x, int z) {
        WebMap m = MAP_TOUCH;
        if (m != null) m.touched(world, x >> 4, z >> 4);
    }

    /** Safety net: a restored container must hold at least the logged items; if not, restore once more and warn. */
    private void verifyContainer(Block block, BlockOp op) {
        try {
            if (!(block.getState() instanceof Container)) return;
            int want = 0;
            for (ItemStack s : BlockExtras.items(op.extra())) if (s != null) want += s.getAmount();
            if (want <= 0 || countItems(block) >= want) return;
            BlockExtras.apply(block, op.extra());
            int have = countItems(block);
            if (have < want) plugin.getLogger().warning("Rollback: container at " + op.x() + "," + op.y() + "," + op.z()
                    + " holds only " + have + " of " + want + " logged items.");
        } catch (Exception ignored) {
        }
    }

    private static int countItems(Block b) {
        if (!(b.getState() instanceof Container c)) return 0;
        int n = 0;
        for (ItemStack s : c.getInventory().getContents()) if (s != null) n += s.getAmount();
        return n;
    }

    private void stepBlock(BlockOp op, Stats st, boolean dry, Plan inverse) {
        World w = DatabaseManager.world(op.world());
        if (w == null) { st.worldMissing++; return; }
        st.blockTotal++;
        try {
            if (op.frame()) { stepFrame(op, w, st, dry, inverse); return; }
            Block block = w.getBlockAt(op.x(), op.y(), op.z());
            BlockData cur = block.getBlockData();
            BlockData target = Bukkit.createBlockData(op.data());
            if (cur.equals(target) && op.extra() == null) { st.blockUnchanged++; return; }

            st.blockChanged++;
            st.transitions.merge(Msg.cleanBlock(cur.getAsString()) + " → " + Msg.cleanBlock(op.data()), 1, Integer::sum);
            st.perWorld.merge(op.world(), 1, Integer::sum);
            st.bounds(op.x(), op.y(), op.z());
            if (dry) {
                if (st.previewBlocks.size() < plugin.settings().previewMaxBlocks()) {
                    st.previewBlocks.add(new Object[]{op.world(), op.x(), op.y(), op.z(), target});
                }
                return;
            }
            inverse.blocks.computeIfAbsent(op.world(), k -> new LinkedHashMap<>()).put(new Pos(op.x(), op.y(), op.z()),
                    new BlockOp(op.world(), op.x(), op.y(), op.z(), cur.getAsString(), BlockExtras.capture(block.getState()), null));
            block.setBlockData(target, false);
            if (op.extra() != null) BlockExtras.apply(block, op.extra());
            if (op.extra() != null) verifyContainer(block, op); // UP-SOURCE
            touch(op.world(), op.x(), op.z());
        } catch (Exception ex) {
            st.blockFailed++;
            if (!dry) plugin.getLogger().warning("Could not apply block at " + op.x() + "," + op.y() + "," + op.z() + ": " + ex.getMessage());
        }
    }

    private void stepFrame(BlockOp op, World w, Stats st, boolean dry, Plan inverse) {
        String wantFacing = FrameState.facingOf(op.data()) != null ? FrameState.facingOf(op.data()) : op.facing();
        ItemFrame existing = FrameState.find(w, op.x(), op.y(), op.z(), wantFacing);
        String cur = existing == null ? AIR : FrameState.encode(existing);
        if (cur.equals(op.data())) { st.blockUnchanged++; return; }
        st.blockChanged++;
        st.frames++;
        st.transitions.merge((FrameState.isFrame(cur) ? FrameState.describe(cur) : "air") + " → "
                + (FrameState.isFrame(op.data()) ? FrameState.describe(op.data()) : "air"), 1, Integer::sum);
        st.perWorld.merge(op.world(), 1, Integer::sum);
        st.bounds(op.x(), op.y(), op.z());
        if (dry) return;
        inverse.blocks.computeIfAbsent(op.world(), k -> new LinkedHashMap<>()).put(new Pos(op.x(), op.y(), op.z()),
                new BlockOp(op.world(), op.x(), op.y(), op.z(), cur, null, existing == null ? wantFacing : FrameState.facingOf(cur)));
        FrameState.apply(w, op.x(), op.y(), op.z(), op.data(), wantFacing);
        touch(op.world(), op.x(), op.z());
    }

    private void stepContainer(ContainerOp op, Stats st, boolean dry, Plan inverse) {
        World w = DatabaseManager.world(op.world());
        List<ItemStack> stacks = w == null ? List.of() : ItemSerializer.expand(op.item(), op.amount());
        if (stacks.isEmpty()) { st.containerSkipped++; return; }
        Block b = w.getBlockAt(op.x(), op.y(), op.z());
        if (!(b.getState() instanceof Container c)) { st.containerSkipped++; return; }
        String mat = stacks.get(0).getType().name().toLowerCase(Locale.ROOT);
        st.containerItems.computeIfAbsent(mat, k -> new int[2])[op.add() ? 0 : 1] += op.amount();
        st.containerSpots.add(op.world() + ":" + op.x() + ":" + op.y() + ":" + op.z());
        if (dry) return;
        Inventory inv = c.getInventory();
        ItemStack[] arr = stacks.toArray(new ItemStack[0]);
        if (op.add()) {
            Map<Integer, ItemStack> left = inv.addItem(arr);
            for (ItemStack rest : left.values()) w.dropItemNaturally(b.getLocation().add(0.5, 1.0, 0.5), rest);
        } else {
            inv.removeItem(arr);
        }
        st.containerDone++;
        inverse.containers.add(new ContainerOp(op.world(), op.x(), op.y(), op.z(), op.item(), op.amount(), !op.add()));
    }

    private void stepEntity(EntityOp op, Stats st, boolean dry, Plan inverse) {
        World w = DatabaseManager.world(op.world());
        if (w == null) { st.entitySkipped++; return; }
        int[] counts = st.entityTypes.computeIfAbsent(op.type(), k -> new int[2]);
        if (op.spawn()) {
            if (op.data() == null) { st.entitySkipped++; return; }
            counts[0]++;
            if (dry) return;
            Entity e = EntitySerializer.respawn(w, op.x() + 0.5, op.y(), op.z() + 0.5, op.data());
            if (e == null) { counts[0]--; st.entitySkipped++; return; }
            inverse.entities.add(new EntityOp(op.world(), op.x(), op.y(), op.z(), false, op.type(), null, e.getUniqueId().toString()));
        } else {
            if (op.uuid() == null) { st.entitySkipped++; return; }
            try {
                w.getChunkAt(op.x() >> 4, op.z() >> 4);
                Entity e = Bukkit.getEntity(UUID.fromString(op.uuid()));
                if (e == null || e instanceof Player) { st.entitySkipped++; return; }
                counts[1]++;
                if (dry) return;
                String ser = EntitySerializer.serialize(e);
                e.remove();
                if (ser != null) inverse.entities.add(new EntityOp(op.world(), op.x(), op.y(), op.z(), true, op.type(), ser, null));
            } catch (IllegalArgumentException ex) {
                st.entitySkipped++;
            }
        }
    }

    private void stepInventory(InvOp op, Stats st, boolean dry, Plan inverse) {
        Player p;
        try { p = Bukkit.getPlayer(UUID.fromString(op.uuid())); } catch (IllegalArgumentException ex) { p = null; }
        List<ItemStack> stacks = p == null ? List.of() : ItemSerializer.expand(op.item(), op.amount());
        if (stacks.isEmpty()) { st.invOffline++; return; }
        st.invPlayers.computeIfAbsent(p.getName(), k -> new int[2])[op.add() ? 0 : 1] += op.amount();
        if (dry) return;
        ItemStack[] arr = stacks.toArray(new ItemStack[0]);
        if (op.add()) {
            Map<Integer, ItemStack> left = p.getInventory().addItem(arr);
            for (ItemStack rest : left.values()) p.getWorld().dropItemNaturally(p.getLocation(), rest);
        } else {
            p.getInventory().removeItem(arr);
        }
        st.invDone++;
        inverse.inventories.add(new InvOp(op.uuid(), op.player(), op.item(), op.amount(), !op.add()));
    }

    private int moveBack(List<PutRef> puts, ItemStack proto, int need, Stats st, Plan inverse) {
        int got = 0;
        for (PutRef pr : puts) {
            if (need <= 0) break;
            if (pr.left()[0] <= 0) continue;
            ItemStack pp = ItemSerializer.decode(pr.item());
            if (pp == null || !same(pp, proto)) continue;
            int n2 = Math.min(need, pr.left()[0]);
            int before = st.containerDone;
            stepContainer(new ContainerOp(pr.world(), pr.x(), pr.y(), pr.z(), pr.item(), n2, false), st, false, inverse);
            if (st.containerDone > before) {
                pr.left()[0] -= n2;
                need -= n2;
                got += n2;
                st.reconMoved += n2;
            }
        }
        return got;
    }

    private void stepRecon(ReconOp op, Stats st, boolean dry, Plan inverse) {
        if (dry) return;
        World w = DatabaseManager.world(op.world());
        if (w == null) return;
        List<ItemStack> want = new ArrayList<>();
        List<Integer> counts = new ArrayList<>();
        for (ItemStack s : BlockExtras.items(op.extra())) {
            int i = 0;
            while (i < want.size() && !same(want.get(i), s)) i++;
            if (i == want.size()) { want.add(s.clone()); counts.add(s.getAmount()); }
            else counts.set(i, counts.get(i) + s.getAmount());
        }
        if (want.isEmpty()) return;
        int radius = plugin.settings().reconcileRadius();
        Location center = new Location(w, op.x() + 0.5, op.y() + 0.5, op.z() + 0.5);
        for (Entity e : w.getNearbyEntities(center, radius, radius, radius)) {
            if (!(e instanceof Item item)) continue;
            ItemStack stack = item.getItemStack();
            for (int i = 0; i < want.size(); i++) {
                if (counts.get(i) <= 0 || !same(want.get(i), stack)) continue;
                int take = Math.min(counts.get(i), stack.getAmount());
                counts.set(i, counts.get(i) - take);
                st.reconGround += take;
                if (take >= stack.getAmount()) item.remove();
                else { ItemStack rest = stack.clone(); rest.setAmount(stack.getAmount() - take); item.setItemStack(rest); }
                break;
            }
        }
        Set<Integer> picked = new HashSet<>();
        for (Pickup p : op.pickups()) {
            ItemStack proto = ItemSerializer.decode(p.item());
            if (proto == null) continue;
            int i = 0;
            while (i < want.size() && !same(want.get(i), proto)) i++;
            if (i == want.size()) continue;
            picked.add(i);
            if (counts.get(i) <= 0) continue;
            int n = Math.min(counts.get(i), p.amount());
            counts.set(i, counts.get(i) - n);
            if (p.handled()) continue;
            Player pl;
            try { pl = Bukkit.getPlayer(UUID.fromString(p.uuid())); } catch (IllegalArgumentException ex) { pl = null; }
            int need = n;
            if (pl != null) {
                int removed = takeFrom(pl, proto, n);
                if (removed > 0) {
                    st.reconInv += removed;
                    inverse.inventories.add(new InvOp(p.uuid(), p.player(), p.item(), removed, true));
                }
                need = n - removed;
                if (need > 0) need -= moveBack(p.puts(), proto, need, st, inverse);
                if (need > 0) st.reconMissed += need;
            } else {
                need -= moveBack(p.puts(), proto, need, st, inverse);
                if (need > 0) { reclaim().add(p.uuid(), p.player(), p.item(), need); st.reconQueued += need; }
            }
        }
        if (plugin.settings().reconcileBreaker() && op.breakerUuid() != null
                && System.currentTimeMillis() - op.time() <= plugin.settings().reconcileWindowMs()) {
            Player bp;
            try { bp = Bukkit.getPlayer(UUID.fromString(op.breakerUuid())); } catch (IllegalArgumentException ex) { bp = null; }
            if (bp != null) {
                for (int i = 0; i < want.size(); i++) {
                    int n = counts.get(i);
                    if (n <= 0 || picked.contains(i)) continue;
                    int removed = takeFrom(bp, want.get(i), n);
                    counts.set(i, n - removed);
                    if (removed > 0) {
                        st.reconInv += removed;
                        inverse.inventories.add(new InvOp(op.breakerUuid(), op.breaker(), ItemSerializer.encodeProto(want.get(i)), removed, true));
                    }
                }
            }
        }
    }

    private static ItemStack blockItem(String id) {
        try {
            Material m = Bukkit.createBlockData(id).getMaterial();
            if (m.isAir() || !m.isItem()) return null;
            return new ItemStack(m);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private void stepDrop(DropOp op, Stats st, boolean dry, Plan inverse) {
        if (dry) return;
        World w = DatabaseManager.world(op.world());
        if (w == null) return;
        ItemStack proto = blockItem(op.data());
        if (proto == null) return;
        int left = op.count();
        for (int[] c : op.cells()) {
            if (left <= 0) break;
            Location center = new Location(w, c[0] + 0.5, c[1] + 0.5, c[2] + 0.5);
            for (Entity e : w.getNearbyEntities(center, 2, 2, 2)) {
                if (left <= 0) break;
                if (!(e instanceof Item item)) continue;
                ItemStack stack = item.getItemStack();
                if (!same(proto, stack)) continue;
                int take = Math.min(left, stack.getAmount());
                left -= take;
                st.reconGround += take;
                if (take >= stack.getAmount()) item.remove();
                else { ItemStack rest = stack.clone(); rest.setAmount(stack.getAmount() - take); item.setItemStack(rest); }
            }
        }
        for (Pickup p : op.pickups()) {
            if (left <= 0) break;
            ItemStack pp = ItemSerializer.decode(p.item());
            if (pp == null || !same(pp, proto)) continue;
            int n = Math.min(left, p.amount());
            left -= n;
            if (p.handled()) continue;
            Player pl;
            try { pl = Bukkit.getPlayer(UUID.fromString(p.uuid())); } catch (IllegalArgumentException ex) { pl = null; }
            if (pl != null) {
                int removed = takeFrom(pl, proto, n);
                if (removed > 0) {
                    st.reconInv += removed;
                    inverse.inventories.add(new InvOp(p.uuid(), p.player(), p.item(), removed, true));
                }
                if (n - removed > 0) st.reconMissed += n - removed;
            } else {
                reclaim().add(p.uuid(), p.player(), p.item(), n);
                st.reconQueued += n;
            }
        }
    }

    private interface Done { void finish(Stats st, Plan inverse); }

    private void drive(Plan plan, boolean dry, Done done) { drive(plan, dry, -1L, 0, done); }

    private void drive(Plan plan, boolean dry, long jid, int resumeFrom, Done done) {
        List<Op> ops = plan.flatten();
        int blockCount = 0;
        for (Map<Pos, BlockOp> m : plan.blocks.values()) blockCount += m.size();
        final int prefixEnd = plan.prefix();
        final int blocksEnd = blockCount + prefixEnd;
        Stats st = new Stats();
        Plan inverse = dry ? null : new Plan(!plan.restore, plan.query);
        long budget = plugin.settings().rollbackBudgetMs() * 1_000_000L;
        long started = System.currentTimeMillis();
        new BukkitRunnable() {
            int index = resumeFrom > 0 ? (blocksEnd == prefixEnd ? resumeFrom : prefixEnd) : 0;
            int tick = 0;
            @Override public void run() {
                long end = System.nanoTime() + budget;
                while (index < ops.size() && System.nanoTime() < end) {
                    try { step(ops.get(index), st, dry, inverse); }
                    catch (Exception ex) { plugin.getLogger().warning("Rollback step failed: " + ex.getMessage()); }
                    index++;
                    if (index == blocksEnd && resumeFrom > blocksEnd) index = resumeFrom;
                }
                if (jid >= 0 && ++tick % 10 == 0) plugin.journal().progress(jid, index);
                if (index >= ops.size()) {
                    this.cancel();
                    st.millis = System.currentTimeMillis() - started;
                    done.finish(st, inverse);
                }
            }
        }.runTaskTimer(plugin, 0L, 1L);
    }

    private void runReal(CommandSender sender, Plan plan, String label, boolean storeUndo) {
        boolean silent = plan.query != null && plan.query.hasTag("silent");
        if (!silent && plan.size() > 5000) Msg.info(sender, label + " started: " + plan.size() + " changes. This may take a moment...");
        long jid = plugin.journal().begin(sender.getName(), plan.restore, plan.query, plan.size());
        drive(plan, false, jid, 0, (st, inverse) -> {
            if (storeUndo && inverse.size() > 0) undo.put(DatabaseManager.keyOf(sender), new UndoState(inverse, plan.rowIds, plan.restore));
            db.markRolledBack(plan.rowIds, !plan.restore);
            plugin.journal().finish(jid);
            report(sender, label, plan, st, false);
        });
    }

    private void runUndo(CommandSender sender, UndoState u) {
        Plan inv = u.inverse();
        drive(inv, false, (st, ignored) -> {
            db.markRolledBack(u.flagIds(), !u.flagValue());
            report(sender, "Undo", inv, st, false);
        });
    }

    private void runDry(CommandSender sender, Plan plan) {
        drive(plan, true, (st, ignored) -> {
            UUID key = DatabaseManager.keyOf(sender);
            Pending old = pending.remove(key);
            if (old != null) { old.expiry().cancel(); revertPreview(sender, old.shown()); }

            List<Object[]> shown = new ArrayList<>();
            if (sender instanceof Player player) {
                for (Object[] pb : st.previewBlocks) {
                    World w = DatabaseManager.world((String) pb[0]);
                    if (w == null) continue;
                    player.sendBlockChange(new Location(w, (int) pb[1], (int) pb[2], (int) pb[3]), (BlockData) pb[4]);
                    shown.add(new Object[]{pb[0], pb[1], pb[2], pb[3]});
                }
            }
            BukkitTask expiry = Bukkit.getScheduler().runTaskLater(plugin, () -> {
                Pending p = pending.remove(key);
                if (p != null) { revertPreview(sender, p.shown()); Msg.info(sender, "Preview expired."); }
            }, plugin.settings().previewTimeoutMs() / 50L);
            pending.put(key, new Pending(plan, shown, expiry));
            printPreview(sender, plan, st, shown.size());
        });
    }

    private void revertPreview(CommandSender sender, List<Object[]> shown) {
        if (!(sender instanceof Player player) || shown.isEmpty()) return;
        for (Object[] s : shown) {
            World w = DatabaseManager.world((String) s[0]);
            int x = (int) s[1], y = (int) s[2], z = (int) s[3];
            if (w == null || !w.isChunkLoaded(x >> 4, z >> 4)) continue;
            Location l = new Location(w, x, y, z);
            player.sendBlockChange(l, w.getBlockAt(x, y, z).getBlockData());
        }
    }

    private static String describeScope(Query q) {
        List<String> parts = new ArrayList<>();
        parts.add("users=" + (q.users.isEmpty() ? "all" : String.join(",", q.users)));
        parts.add("time=" + (q.since > 0 ? Msg.ago(System.currentTimeMillis() - q.since) + " back" : "all"));
        if (q.radius >= 0) parts.add("radius=" + q.radius + " @ " + q.x + "/" + q.y + "/" + q.z);
        parts.add("world=" + (q.worlds.isEmpty() ? "all" : String.join(",", q.worlds)));
        parts.add("actions=" + (q.rawAction == null ? "all" : q.rawAction));
        if (!q.include.isEmpty()) parts.add("include=" + String.join(",", q.include));
        if (!q.exclude.isEmpty()) parts.add("exclude=" + String.join(",", q.exclude));
        return String.join(", ", parts);
    }

    private static List<Map.Entry<String, Integer>> top(Map<String, Integer> m, int n) {
        List<Map.Entry<String, Integer>> l = new ArrayList<>(m.entrySet());
        l.removeIf(e -> e.getValue() <= 0);
        l.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        return l.size() > n ? l.subList(0, n) : l;
    }

    private void printPreview(CommandSender to, Plan plan, Stats st, int shownBlocks) {
        List<String> L = new ArrayList<>();
        String pageTitle = "";
        String pageExtra = null;
        Query q = plan.query;
        boolean verbose = q != null && q.hasTag("verbose");
        boolean silent = q != null && q.hasTag("silent");
        String what = plan.restore ? "Restore" : "Rollback";
        if (silent) {
            Msg.send(to, "<green>" + what + " preview:</green> <white>" + st.blockChanged + "</white> blocks, <white>" + st.containerSpots.size()
                    + "</white> containers, <white>" + st.entityTypes.size() + "</white> entity types. "
                    + "<click:run_command:'/up apply'><green>[Apply]</green></click> <click:run_command:'/up cancel'><red>[Cancel]</red></click>");
            return;
        }
        pageTitle = what + " Preview";
        L.add(" <gray>Nothing has been changed yet. This is what would happen:</gray>");
        L.add("");
        if (q != null) L.add(Pager.kv("Scope", Msg.esc(describeScope(q))));
        L.add(Pager.kv("Log entries", plan.rows + " <gray>(blocks " + plan.blockRows + ", containers " + plan.containerRows
                + ", entities " + plan.entityRows + ", inventories " + plan.inventoryRows + ")</gray>"));

        int topN = verbose ? PREVIEW_TOP_VERBOSE : PREVIEW_TOP;
        if (st.blockTotal > 0 || st.blockFailed > 0) {
            L.add("");
            L.add(" <green><bold>Blocks</bold></green> <gray>(" + st.blockTotal + " positions)</gray>");
            L.add("   <white>" + st.blockChanged + "</white> <gray>would change</gray><dark_gray>,</dark_gray> <white>" + st.blockUnchanged
                    + "</white> <gray>already correct</gray>" + (st.frames > 0 ? "<dark_gray>,</dark_gray> <white>" + st.frames + "</white> <gray>item frames</gray>" : "")
                    + (st.blockFailed > 0 ? "<dark_gray>,</dark_gray> <red>" + st.blockFailed + " invalid</red>" : ""));
            for (Map.Entry<String, Integer> e : top(st.transitions, topN)) {
                L.add("   <dark_gray>•</dark_gray> <white>" + Msg.esc(e.getKey()) + "</white> <green>×" + e.getValue() + "</green>");
            }
            if (st.transitions.size() > topN) L.add("   <dark_gray>… and " + (st.transitions.size() - topN) + " more kinds</dark_gray>");
            if (st.min != null) {
                L.add("   <gray>Area:</gray> <white>" + st.min[0] + " " + st.min[1] + " " + st.min[2] + "</white> <gray>to</gray> <white>"
                        + st.max[0] + " " + st.max[1] + " " + st.max[2] + "</white>");
            }
            if (verbose) for (Map.Entry<String, Integer> e : st.perWorld.entrySet()) {
                L.add("   <gray>World</gray> <white>" + Msg.esc(e.getKey()) + "</white><dark_gray>:</dark_gray> <green>" + e.getValue() + "</green>");
            }
            if (shownBlocks > 0) L.add("   <gray>Showing <white>" + shownBlocks + "</white> blocks client-side for " + plugin.settings().previewTimeoutMs() / 1000 + "s.</gray>");
        }
        if (!st.containerItems.isEmpty()) {
            L.add("");
            L.add(" <green><bold>Containers</bold></green> <gray>(" + st.containerSpots.size() + " containers)</gray>");
            int shown = 0;
            for (Map.Entry<String, int[]> e : st.containerItems.entrySet()) {
                if (shown++ >= topN) { L.add("   <dark_gray>… and " + (st.containerItems.size() - topN) + " more item types</dark_gray>"); break; }
                L.add("   <dark_gray>•</dark_gray> <white>" + Msg.esc(e.getKey()) + "</white> "
                        + (e.getValue()[0] > 0 ? "<green>+" + e.getValue()[0] + "</green> " : "")
                        + (e.getValue()[1] > 0 ? "<red>-" + e.getValue()[1] + "</red>" : ""));
            }
            if (st.containerSkipped > 0) L.add("   <gray>Skipped (container missing/unloaded):</gray> <white>" + st.containerSkipped + "</white>");
        }
        if (!st.entityTypes.isEmpty()) {
            L.add("");
            L.add(" <green><bold>Entities</bold></green>");
            for (Map.Entry<String, int[]> e : st.entityTypes.entrySet()) {
                L.add("   <dark_gray>•</dark_gray> <white>" + Msg.esc(e.getKey()) + "</white> "
                        + (e.getValue()[0] > 0 ? "<green>respawn ×" + e.getValue()[0] + "</green> " : "")
                        + (e.getValue()[1] > 0 ? "<red>remove ×" + e.getValue()[1] + "</red>" : ""));
            }
            if (st.entitySkipped > 0) L.add("   <gray>Skipped (not found/unloaded):</gray> <white>" + st.entitySkipped + "</white>");
        }
        if (!st.invPlayers.isEmpty() || st.invOffline > 0) {
            L.add("");
            L.add(" <green><bold>Inventories</bold></green>");
            for (Map.Entry<String, int[]> e : st.invPlayers.entrySet()) {
                L.add("   <dark_gray>•</dark_gray> <white>" + Msg.esc(e.getKey()) + "</white> "
                        + (e.getValue()[0] > 0 ? "<green>+" + e.getValue()[0] + " items</green> " : "")
                        + (e.getValue()[1] > 0 ? "<red>-" + e.getValue()[1] + " items</red>" : ""));
            }
            if (st.invOffline > 0) L.add("   <gray>Skipped (player offline):</gray> <white>" + st.invOffline + "</white>");
        }
        if (st.worldMissing > 0) L.add(" <gray>Skipped (world not loaded):</gray> <white>" + st.worldMissing + "</white>");
        L.add("");
        pageExtra = " <click:run_command:'/up apply'><hover:show_text:'Perform this " + what.toLowerCase(Locale.ROOT) + "'><green><bold>[Apply]</bold></green></hover></click>   "
                + "<click:run_command:'/up cancel'><hover:show_text:'Discard the preview'><red><bold>[Cancel]</bold></red></hover></click>"
                + "   <gray>or /up apply, /up cancel</gray>";
        sendPaged(to, pageTitle, L, pageExtra);
    }

    private void report(CommandSender to, String label, Plan plan, Stats st, boolean preview) {
        List<String> L = new ArrayList<>();
        String pageTitle = "";
        String pageExtra = null;
        Query q = plan.query;
        boolean silent = q != null && q.hasTag("silent");
        boolean verbose = q != null && q.hasTag("verbose");
        double secs = st.millis / 1000.0;
        int total = st.blockChanged + st.containerDone + st.invDone;
        for (int[] c : st.entityTypes.values()) total += c[0] + c[1];
        if (silent) {
            Msg.ok(to, label + " complete: <white>" + total + "</white> changes in " + String.format(Locale.ROOT, "%.2fs", secs) + ".");
            return;
        }
        pageTitle = label + " complete";
        if (st.blockTotal > 0) {
            L.add(Pager.kv("Blocks", st.blockChanged + " changed <gray>(" + st.blockUnchanged + " already correct"
                    + (st.blockFailed > 0 ? ", " + st.blockFailed + " failed" : "") + ")</gray>"));
        }
        if (st.containerDone + st.containerSkipped > 0) {
            L.add(Pager.kv("Containers", st.containerDone + " transactions <gray>(" + st.containerSkipped + " skipped)</gray>"));
        }
        if (!st.entityTypes.isEmpty()) {
            int respawn = 0, removed = 0;
            for (int[] c : st.entityTypes.values()) { respawn += c[0]; removed += c[1]; }
            L.add(Pager.kv("Entities", respawn + " restored, " + removed + " removed <gray>(" + st.entitySkipped + " skipped)</gray>"));
        }
        if (st.reconGround + st.reconInv + st.reconMoved + st.reconQueued + st.reconMissed > 0) {
            L.add(Pager.kv("Duplicates prevented", st.reconGround + " dropped items removed, " + st.reconInv + " taken from players, "
                    + st.reconMoved + " taken from other containers <gray>(" + st.reconQueued + " queued for offline players, "
                    + st.reconMissed + " not found)</gray>"));
        }
        if (st.invDone + st.invOffline > 0) {
            L.add(Pager.kv("Inventories", st.invDone + " changes <gray>(" + st.invOffline + " skipped, player offline)</gray>"));
        }
        if (st.worldMissing > 0) L.add(Pager.kv("Skipped", st.worldMissing + " <gray>(world not loaded)</gray>"));
        if (verbose) {
            for (Map.Entry<String, Integer> e : top(st.transitions, PREVIEW_TOP_VERBOSE)) {
                L.add("   <dark_gray>•</dark_gray> <white>" + Msg.esc(e.getKey()) + "</white> <green>×" + e.getValue() + "</green>");
            }
        }
        L.add(Pager.kv("Time", String.format(Locale.ROOT, "%.2fs", secs)));
        if (!"Undo".equals(label) && !label.startsWith("Recovered")) pageExtra = " <gray>Revert with</gray> <click:run_command:'/up undo'><green>/up undo</green></click>";
        sendPaged(to, pageTitle, L, pageExtra);
    }

    public void resumePending() {
        db.submit(() -> {
            List<RollbackJournal.Entry> list;
            try { list = plugin.journal().pending(); } catch (Exception e) { return; }
            for (RollbackJournal.Entry en : list) {
                try {
                    Query q = en.query();
                    q.until = en.started();
                    Set<String> tags = new LinkedHashSet<>(q.tags);
                    tags.remove("silent");
                    tags.remove("preview");
                    q.tags = tags;
                    plugin.getLogger().warning("[Recovery] Unfinished " + (en.restore() ? "restore" : "rollback") + " by " + en.actor() + " found - resuming.");
                    Plan plan = buildPlan(q, en.restore(), en.actor() != null && en.actor().startsWith("web:") ? WebRollback.MAX_CHANGES : 0);
                    if (plan.rows == 0 || plan.size() == 0) { plugin.journal().finish(en.id()); continue; }
                    int from = en.done();
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        CommandSender console = Bukkit.getConsoleSender();
                        if (webResume(plan, en, from)) return;
                        drive(plan, false, en.id(), from, (st, inverse) -> {
                            db.markRolledBack(plan.rowIds, !plan.restore);
                            plugin.journal().finish(en.id());
                            report(console, "Recovered " + (en.restore() ? "restore" : "rollback"), plan, st, false);
                        });
                    });
                } catch (Exception e) {
                    plugin.getLogger().warning("[Recovery] Could not resume: " + e.getMessage());
                }
            }
        });
    }

    private static void sendPaged(CommandSender to, String title, List<String> lines, String extra) {
        Investigator.Out out = new Investigator.Out() {
            @Override public void raw(String mini) { Msg.raw(to, mini); }
            @Override public void err(String text) { Msg.err(to, Msg.esc(text)); }
            @Override public String key() { return DatabaseManager.keyOf(to).toString(); }
        };
        Pager.send(out, title, List.of(), lines, 1, extra);
    }

    // ---------- dashboard (web) ----------

    private static final String WORLD_MISSING = "\u0000world";
    private static final int WEB_CONFLICT_SCAN = 3000;
    private static final int WEB_CONFLICTS = 200;
    private static final int WEB_SAMPLE = 20;

    private static String baseId(String s) {
        if (s == null) return null;
        int i = s.indexOf('[');
        return i < 0 ? s : s.substring(0, i);
    }

    /** The world as it appears in conflict keys: no colon and no bar (the dashboard splits keys at colons), at most 64 characters. */
    private static String wk(String world) {
        if (world == null) return "";
        String w = world.replace(':', '/').replace('|', '_');
        return w.length() > 64 ? w.substring(0, 64) : w;
    }

    /** Identifies one block position in conflicts and skips: world:x:y:z. */
    private static String bkey(String world, int x, int y, int z) { return wk(world) + ":" + x + ":" + y + ":" + z; }

    private WebRollback webRollback() {
        WebAgent w = plugin.web();
        return w == null ? null : w.rollback();
    }

    private void onMain(Runnable r) {
        try { Bukkit.getScheduler().runTask(plugin, r); } catch (RuntimeException ignored) { /* shutting down */ }
    }

    /** Calls tick every server tick until it returns true. */
    private void tickLoop(java.util.function.BooleanSupplier tick) {
        new BukkitRunnable() {
            @Override public void run() {
                if (tick.getAsBoolean()) this.cancel();
            }
        }.runTaskTimer(plugin, 0L, 1L);
    }

    /** The block that is there now WITHOUT loading anything: null if its chunk is not loaded, WORLD_MISSING if the world is not. Server thread only. */
    private String loadedBlock(String world, int x, int y, int z) {
        World w = DatabaseManager.world(world);
        if (w == null) return WORLD_MISSING;
        if (!w.isChunkLoaded(x >> 4, z >> 4)) return null;
        return baseId(w.getBlockAt(x, y, z).getBlockData().getAsString());
    }

    /** The block that is there now; this loads the chunk, just as the rollback itself does when it changes the block. */
    private String currentBlock(String world, int x, int y, int z) {
        World w = DatabaseManager.world(world);
        return w == null ? null : baseId(w.getBlockAt(x, y, z).getBlockData().getAsString());
    }

    /** Dashboard preview: what a rollback would change. Nothing is changed and no chunk is loaded. Blocks, so call it off the server thread. */
    @Override
    public Map<String, Object> preview(Query q, boolean restore, int max) throws Exception {
        Plan plan = db.call(() -> { db.flushNow(); return buildPlan(q, restore, max); });
        int blocks = 0;
        Set<String> chunkSet = new HashSet<>();
        Map<String, Integer> perWorld = new TreeMap<>();
        List<Object[]> checks = new ArrayList<>();
        List<Map<String, Object>> sample = new ArrayList<>();
        for (Map.Entry<String, Map<Pos, BlockOp>> e : plan.blocks.entrySet()) {
            String w = e.getKey();
            blocks += e.getValue().size();
            perWorld.merge(w, e.getValue().size(), Integer::sum);
            for (Map.Entry<Pos, BlockOp> b : e.getValue().entrySet()) {
                Pos pos = b.getKey();
                chunkSet.add(w + "|" + (pos.x() >> 4) + "|" + (pos.z() >> 4));
                String key = bkey(w, pos.x(), pos.y(), pos.z());
                if (sample.size() < WEB_SAMPLE) {
                    Map<String, Object> s = new LinkedHashMap<>();
                    s.put("w", w); s.put("x", pos.x()); s.put("y", pos.y()); s.put("z", pos.z());
                    s.put("from", plan.expected.getOrDefault(key, "?"));
                    s.put("to", baseId(b.getValue().data()));
                    s.put("by", plan.who.getOrDefault(key, ""));
                    sample.add(s);
                }
                if (checks.size() < WEB_CONFLICT_SCAN) checks.add(new Object[]{w, pos.x(), pos.y(), pos.z(), key});
            }
        }
        for (ContainerOp c : plan.containers) {
            perWorld.merge(c.world(), 1, Integer::sum);
            chunkSet.add(c.world() + "|" + (c.x() >> 4) + "|" + (c.z() >> 4));
        }
        for (EntityOp en : plan.entities) {
            perWorld.merge(en.world(), 1, Integer::sum);
            chunkSet.add(en.world() + "|" + (en.x() >> 4) + "|" + (en.z() >> 4));
        }

        List<Map<String, Object>> conflicts = new ArrayList<>();
        for (Map.Entry<String, Object[]> m : plan.multi.entrySet()) {
            if (conflicts.size() >= WEB_CONFLICTS / 2) break;
            Object[] v = m.getValue();
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("key", m.getKey()); c.put("kind", "multiple_players"); c.put("world", v[0]);
            c.put("x", v[1]); c.put("y", v[2]); c.put("z", v[3]); c.put("expected", ""); c.put("found", ""); c.put("by", v[4]);
            conflicts.add(c);
        }
        List<Map<String, Object>> found = new ArrayList<>();
        int[] counts = new int[2]; // checked, not loaded
        boolean verified = true;
        if (!checks.isEmpty() || !perWorld.isEmpty()) {
            java.util.concurrent.CompletableFuture<Object> done = new java.util.concurrent.CompletableFuture<>();
            Set<String> worldNames = new LinkedHashSet<>(perWorld.keySet());
            onMain(() -> {
                try {
                    for (String w : worldNames) {
                        if (WORLD_MISSING.equals(loadedBlock(w, 0, 0, 0))) {
                            Map<String, Object> c = new LinkedHashMap<>();
                            c.put("key", "world:" + wk(w)); c.put("kind", "world:" + wk(w)); c.put("world", w);
                            c.put("x", 0); c.put("y", 0); c.put("z", 0); c.put("expected", ""); c.put("found", ""); c.put("by", "");
                            found.add(c);
                        }
                    }
                    for (Object[] ck : checks) {
                        counts[0]++;
                        String w = (String) ck[0];
                        String cur = loadedBlock(w, (int) ck[1], (int) ck[2], (int) ck[3]);
                        if (cur == null) { counts[1]++; continue; }
                        if (WORLD_MISSING.equals(cur)) continue;
                        String exp = plan.expected.get((String) ck[4]);
                        if (exp != null && !exp.equals(cur) && found.size() + conflicts.size() < WEB_CONFLICTS) {
                            Map<String, Object> c = new LinkedHashMap<>();
                            c.put("key", ck[4]); c.put("kind", "block"); c.put("world", w);
                            c.put("x", ck[1]); c.put("y", ck[2]); c.put("z", ck[3]);
                            c.put("expected", exp); c.put("found", baseId(cur)); c.put("by", plan.who.getOrDefault((String) ck[4], ""));
                            found.add(c);
                        }
                    }
                    done.complete(null);
                } catch (Throwable t) {
                    done.completeExceptionally(t);
                }
            });
            try {
                done.get(20, java.util.concurrent.TimeUnit.SECONDS);
                conflicts.addAll(found);
            } catch (Exception e) {
                verified = false;
            }
        }

        int total = plan.size();
        List<Map.Entry<String, Integer>> pl = new ArrayList<>(plan.byPlayer.entrySet());
        pl.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        List<Map<String, Object>> players = new ArrayList<>();
        for (int i = 0; i < Math.min(20, pl.size()); i++) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("p", pl.get(i).getKey()); o.put("n", pl.get(i).getValue());
            players.add(o);
        }
        List<Map<String, Object>> worlds = new ArrayList<>();
        for (Map.Entry<String, Integer> e : perWorld.entrySet()) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("w", e.getKey()); o.put("n", e.getValue());
            worlds.add(o);
        }
        Map<String, Object> by = new LinkedHashMap<>();
        by.put("blocks", blocks);
        by.put("containers", plan.containers.size());
        by.put("entities", plan.entities.size());
        long perSecond = Math.max(1L, plugin.settings().rollbackBudgetMs()) * 200L;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total);
        out.put("chunks", chunkSet.size());
        out.put("est_seconds", total == 0 ? 0 : Math.max(1L, total / perSecond));
        out.put("truncated", plan.truncated);
        out.put("by", by);
        out.put("players", players);
        out.put("worlds", worlds);
        out.put("sample", sample);
        out.put("conflicts", conflicts);
        out.put("conflicts_checked", verified ? counts[0] : 0);
        out.put("conflicts_unloaded", verified ? counts[1] : 0);
        return out;
    }

    /** Dashboard run: plans in the background (database thread), then works through the plan on the server thread like /up rollback does. */
    @Override
    public void start(Query q, boolean restore, int max, WebRollback.Run run) {
        db.submit(() -> {
            try {
                db.flushNow();
                Plan plan = buildPlan(q, restore, max);
                if (run.cancelled()) {
                    run.finish("cancelled", "", List.of(), null);
                    flushWeb();
                    return;
                }
                int planned = plan.size();
                if (plan.rows == 0 || planned == 0) {
                    run.begin(0);
                    Map<String, Object> res = new LinkedHashMap<>();
                    res.put("note", "No matching log entries.");
                    run.finish("done", "", List.of(), res);
                    flushWeb();
                    return;
                }
                int preSkipped = applySkips(plan, run);
                run.begin(planned);
                onMain(() -> {
                    long jid = plugin.journal().begin("web:" + run.id() + ":" + run.actor(), plan.restore, plan.query, plan.size());
                    webRun(plan, run, planned, preSkipped, jid, 0);
                });
            } catch (Exception e) {
                plugin.getLogger().warning("Dashboard rollback failed: " + e.getMessage());
                run.finish("failed", "The server could not plan the run (see the server log).", List.of(), null);
                flushWeb();
            }
        });
    }

    private void flushWeb() {
        WebRollback wr = webRollback();
        if (wr != null) wr.flush();
    }

    /** Removes what the dashboard user chose to skip (single blocks, whole worlds). Returns how many changes were removed. */
    private int applySkips(Plan plan, WebRollback.Run run) {
        if (!run.hasSkips()) return 0;
        int before = plan.size();
        for (Iterator<Map.Entry<String, Map<Pos, BlockOp>>> it = plan.blocks.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, Map<Pos, BlockOp>> e = it.next();
            String w = e.getKey();
            String wkey = "world:" + wk(w);
            if (run.skipsKind(wkey) || run.skipsKey(wkey)) { it.remove(); continue; }
            boolean multi = run.skipsKind("multiple_players");
            e.getValue().entrySet().removeIf(b -> {
                String key = bkey(w, b.getKey().x(), b.getKey().y(), b.getKey().z());
                return run.skipsKey(key) || (multi && plan.multi.containsKey(key));
            });
            if (e.getValue().isEmpty()) it.remove();
        }
        plan.containers.removeIf(c -> run.skipsKind("world:" + wk(c.world())) || run.skipsKey("world:" + wk(c.world())));
        plan.entities.removeIf(en -> run.skipsKind("world:" + wk(en.world())) || run.skipsKey("world:" + wk(en.world())));
        return Math.max(0, before - plan.size());
    }

    private boolean webConflict(Plan plan, BlockOp b) {
        String exp = plan.expected.get(bkey(b.world(), b.x(), b.y(), b.z()));
        if (exp == null) return false;
        String cur = currentBlock(b.world(), b.x(), b.y(), b.z());
        return cur != null && !exp.equals(cur);
    }

    private static int webSkipped(Stats st, int preSkipped, int runtimeSkipped) {
        return preSkipped + runtimeSkipped + st.blockUnchanged + st.containerSkipped + st.entitySkipped + st.worldMissing;
    }

    /** The log entries whose change was really made (the first opsDone steps of the plan). Only these get flagged as rolled back. */
    private List<Long> doneRows(Plan plan, List<Op> ops, int opsDone) {
        int n = Math.min(opsDone, ops.size());
        if (plan.rowRefs.size() != plan.rowIds.size()) return n >= ops.size() ? plan.rowIds : List.of();
        Set<Object> done = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<String> doneKeys = new HashSet<>();
        for (int i = 0; i < n; i++) {
            Op o = ops.get(i);
            done.add(o);
            if (o instanceof BlockOp b) doneKeys.add(bkey(b.world(), b.x(), b.y(), b.z()));
        }
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < plan.rowIds.size(); i++) {
            Object ref = plan.rowRefs.get(i);
            boolean ok = ref instanceof String k ? doneKeys.contains(k) : done.contains(ref);
            if (ok) ids.add(plan.rowIds.get(i));
        }
        return ids;
    }

    private void webRun(Plan plan, WebRollback.Run run, int total, int preSkipped, long jid, int resumeFrom) {
        List<Op> ops = plan.flatten();
        int blockCount = 0;
        for (Map<Pos, BlockOp> m : plan.blocks.values()) blockCount += m.size();
        int prefixEnd = plan.prefix();
        int blocksEnd = blockCount + prefixEnd;
        Stats st = new Stats();
        Plan inverse = new Plan(!plan.restore, plan.query);
        long budget = Math.max(1L, plugin.settings().rollbackBudgetMs()) * 1_000_000L;
        long started = System.currentTimeMillis();
        boolean skipConflicts = run.skipsKind("block");
        int[] index = {resumeFrom > 0 ? (blocksEnd == prefixEnd ? resumeFrom : prefixEnd) : 0};
        int[] tick = {0};
        int[] skippedNow = {0};
        tickLoop(() -> {
            try {
                if (run.cancelled()) {
                    webFinish(plan, ops, run, st, index[0], preSkipped, skippedNow[0], jid, started, true);
                    return true;
                }
                if (run.paused()) {
                    run.progress(preSkipped + index[0], webSkipped(st, preSkipped, skippedNow[0]), st.blockFailed);
                    return false;
                }
                long end = System.nanoTime() + budget;
                while (index[0] < ops.size() && System.nanoTime() < end) {
                    Op op = ops.get(index[0]);
                    try {
                        if (skipConflicts && op instanceof BlockOp b && !b.frame() && webConflict(plan, b)) skippedNow[0]++;
                        else step(op, st, false, inverse);
                    } catch (Exception ex) {
                        plugin.getLogger().warning("Rollback step failed: " + ex.getMessage());
                    }
                    index[0]++;
                    if (index[0] == blocksEnd && resumeFrom > blocksEnd) index[0] = resumeFrom;
                }
                if (jid >= 0 && ++tick[0] % 10 == 0) plugin.journal().progress(jid, index[0]);
                if (index[0] >= ops.size()) {
                    webFinish(plan, ops, run, st, index[0], preSkipped, skippedNow[0], jid, started, false);
                    return true;
                }
                run.progress(preSkipped + index[0], webSkipped(st, preSkipped, skippedNow[0]), st.blockFailed);
                return false;
            } catch (RuntimeException ex) {
                plugin.getLogger().warning("Dashboard rollback stopped: " + ex);
                try { webFinish(plan, ops, run, st, index[0], preSkipped, skippedNow[0], jid, started, true); } catch (RuntimeException ignored) { /* reported below */ }
                run.finish("failed", "The run stopped because of an error (see the server log).", List.of(), null);
                flushWeb();
                return true;
            }
        });
    }

    private void webFinish(Plan plan, List<Op> ops, WebRollback.Run run, Stats st, int opsDone, int preSkipped, int skippedNow, long jid, long started, boolean cancelled) {
        int done = Math.min(opsDone, ops.size());
        run.opsDone = done;
        db.markRolledBack(doneRows(plan, ops, done), !plan.restore);
        plugin.journal().finish(jid);
        st.millis = System.currentTimeMillis() - started;
        List<String> errors = new ArrayList<>();
        if (st.blockFailed > 0) errors.add(st.blockFailed + " blocks could not be changed (see the server log).");
        if (st.worldMissing > 0) errors.add(st.worldMissing + " changes were skipped because their world is not loaded.");
        Map<String, int[]> chunks = new HashMap<>();
        for (int i = 0; i < done; i++) {
            if (ops.get(i) instanceof BlockOp b) {
                int[] c = chunks.computeIfAbsent(b.world() + "|" + (b.x() >> 4) + "|" + (b.z() >> 4), k -> new int[1]);
                c[0]++;
            }
            if (chunks.size() > 20_000) break;
        }
        List<Map.Entry<String, int[]>> cl = new ArrayList<>(chunks.entrySet());
        cl.sort((a, b) -> Integer.compare(b.getValue()[0], a.getValue()[0]));
        List<Map<String, Object>> chunkList = new ArrayList<>();
        for (int i = 0; i < Math.min(2000, cl.size()); i++) {
            String[] p = cl.get(i).getKey().split("\\|");
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("w", p[0]); o.put("cx", Integer.parseInt(p[1])); o.put("cz", Integer.parseInt(p[2])); o.put("n", cl.get(i).getValue()[0]);
            chunkList.add(o);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("blocks_changed", st.blockChanged);
        result.put("blocks_unchanged", st.blockUnchanged);
        result.put("blocks_failed", st.blockFailed);
        result.put("containers", st.containerDone);
        result.put("inventories", st.invDone);
        result.put("conflicts_skipped", skippedNow);
        result.put("seconds", Math.round(st.millis / 100.0) / 10.0);
        result.put("chunks", chunkList);
        run.progress(preSkipped + done, webSkipped(st, preSkipped, skippedNow), st.blockFailed);
        run.finish(cancelled && done < ops.size() ? "cancelled" : "done", "", errors, result);
        flushWeb();
        plugin.getLogger().info("[Dashboard] " + (plan.restore ? "Restore" : "Rollback") + " " + run.id() + " by " + run.actor() + " "
                + (cancelled && done < ops.size() ? "cancelled" : "finished") + ": " + done + " of " + ops.size() + " steps, "
                + st.blockChanged + " blocks changed.");
    }

    /** A run that the journal found unfinished after a restart and that the dashboard started: it reports to the dashboard again. */
    private boolean webResume(Plan plan, RollbackJournal.Entry en, int from) {
        String actor = en.actor();
        if (actor == null || !actor.startsWith("web:")) return false;
        String[] parts = actor.split(":", 3);
        if (parts.length < 3) return false;
        WebRollback wr = webRollback();
        if (wr == null) return false;
        WebRollback.Run run = wr.adopt(parts[1], parts[2], plan.restore, plan.size());
        if (run == null) return false;
        webRun(plan, run, plan.size(), 0, en.id(), from);
        return true;
    }
    public void startSilent(Query q, boolean restore) {
        Set<String> tags = new LinkedHashSet<>(q.tags);
        tags.add("silent");
        Query c = q.copy();
        c.tags = tags;
        start(Bukkit.getConsoleSender(), c, restore);
    }
}
