package de.muffin.universalprotect;

import com.sk89q.worldedit.EditSession;
import com.sk89q.worldedit.WorldEdit;
import com.sk89q.worldedit.WorldEditException;
import com.sk89q.worldedit.event.extent.EditSessionEvent;
import com.sk89q.worldedit.extension.platform.Actor;
import com.sk89q.worldedit.extent.AbstractDelegateExtent;
import com.sk89q.worldedit.extent.Extent;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.util.eventbus.Subscribe;
import com.sk89q.worldedit.world.World;
import com.sk89q.worldedit.world.block.BlockStateHolder;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Logs the block changes of WorldEdit and FastAsyncWorldEdit. Only loaded when WorldEdit is installed (always created inside a
 * try/catch Throwable). Changes are read before they are applied (old state) and reported after WorldEdit accepted them.
 * Block entity contents (chests, signs) are not part of the log entry, as with every other WorldEdit-independent change.
 */
public final class WorldEditHook {
    private final WorldEditSink sink;
    private final int maxBlocks;

    private WorldEditHook(WorldEditSink sink, int maxBlocks) {
        this.sink = sink;
        this.maxBlocks = maxBlocks;
    }

    public static WorldEditHook install(WorldEditSink sink, int maxBlocks) {
        WorldEditHook h = new WorldEditHook(sink, Math.max(1000, maxBlocks));
        WorldEdit.getInstance().getEventBus().register(h);
        return h;
    }

    public static void uninstall(Object hook) {
        if (hook instanceof WorldEditHook h) {
            try { WorldEdit.getInstance().getEventBus().unregister(h); } catch (Throwable ignored) { /* WorldEdit is shutting down */ }
        }
    }

    @Subscribe
    public void onEdit(EditSessionEvent event) {
        try {
            if (event.getStage() != EditSession.Stage.BEFORE_CHANGE) return;
            World world = event.getWorld();
            if (world == null) return;
            Actor actor = event.getActor();
            String name = actor == null ? "#worldedit" : actor.getName();
            String uuid = actor != null && actor.isPlayer() ? actor.getUniqueId().toString() : null;
            if (name == null || name.isBlank()) name = "#worldedit";
            event.setExtent(new LogExtent(event.getExtent(), name, uuid, ids(world)));
        } catch (Throwable t) {
            // never break an edit because of the log
        }
    }

    private static String[] ids(World world) {
        String id = null;
        try { id = (String) World.class.getMethod("getId").invoke(world); } catch (Throwable ignored) { /* older WorldEdit */ }
        return new String[]{id, world.getName()};
    }

    private final class LogExtent extends AbstractDelegateExtent {
        private final String name;
        private final String uuid;
        private final String[] worlds;
        private final AtomicInteger left = new AtomicInteger(maxBlocks);
        private volatile boolean warned;

        LogExtent(Extent extent, String name, String uuid, String[] worlds) {
            super(extent);
            this.name = name;
            this.uuid = uuid;
            this.worlds = worlds;
        }

        @Override
        public <T extends BlockStateHolder<T>> boolean setBlock(BlockVector3 pos, T block) throws WorldEditException {
            String before = null;
            if (left.get() > 0) {
                try { before = getExtent().getBlock(pos).getAsString(); } catch (Throwable ignored) { /* not readable: not logged */ }
            }
            boolean changed = super.setBlock(pos, block);
            if (changed && before != null) {
                try {
                    String after = block.getAsString();
                    if (!before.equals(after) && left.decrementAndGet() >= 0) {
                        sink.change(name, uuid, worlds, pos.getBlockX(), pos.getBlockY(), pos.getBlockZ(), before, after);
                    }
                } catch (Throwable ignored) { /* never break an edit because of the log */ }
            } else if (left.get() <= 0 && !warned) {
                warned = true;
                try { sink.limit(name, maxBlocks); } catch (Throwable ignored) { /* log only */ }
            }
            return changed;
        }
    }
}
