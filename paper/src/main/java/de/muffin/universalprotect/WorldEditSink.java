package de.muffin.universalprotect;

/** Receives the block changes of WorldEdit edits. Free of any WorldEdit type, so it can be loaded without WorldEdit. */
public interface WorldEditSink {
    /** One changed block. worldIds are the names under which WorldEdit knows the world (first match wins). Any thread. */
    void change(String name, String uuid, String[] worldIds, int x, int y, int z, String oldState, String newState);

    /** An edit was larger than the limit; the rest of it is not logged. Any thread. */
    void limit(String name, int max);
}
