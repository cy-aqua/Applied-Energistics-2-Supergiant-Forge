package ae2.crafting;

import ae2.api.stacks.AEKey;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;

import java.util.Arrays;

/**
 * Dependency- and shortage-driven wakeup bitset for {@link CraftingCpuReplay}.
 * <p>
 * Tasks with standard deterministic or fuzzy-group input dependencies sleep until a positive
 * inventory delta (or exact-demand release) touches a watched key or fuzzy group, while
 * conservative/custom dynamic patterns stay always-awake so third-party recipes are never skipped.
 */
final class CraftingReplayWakeups {
    private final Object2ObjectOpenHashMap<AEKey, int[]> exactWatchers;
    private final Object2ObjectOpenHashMap<Object, int[]> groupWatchers;
    private final long[] alwaysAwake;
    private long[] current;
    private long[] next;

    CraftingReplayWakeups(int taskCount,
                          Object2ObjectOpenHashMap<AEKey, IntArrayList> exactLists,
                          Object2ObjectOpenHashMap<Object, IntArrayList> groupLists,
                          long[] alwaysAwake) {
        this.alwaysAwake = alwaysAwake;
        int words = (taskCount + 63) >>> 6;
        this.current = new long[words];
        this.next = new long[words];
        this.exactWatchers = new Object2ObjectOpenHashMap<>(exactLists.size());
        for (var entry : exactLists.object2ObjectEntrySet()) {
            this.exactWatchers.put(entry.getKey(), entry.getValue().toIntArray());
        }
        this.groupWatchers = new Object2ObjectOpenHashMap<>(groupLists.size());
        for (var entry : groupLists.object2ObjectEntrySet()) {
            this.groupWatchers.put(entry.getKey(), entry.getValue().toIntArray());
        }
        wakeAll();
    }

    boolean isAwake(int taskId) {
        int word = taskId >>> 6;
        long bit = 1L << taskId;
        return ((this.current[word] | this.alwaysAwake[word]) & bit) != 0L;
    }

    boolean isAwakeNext(int taskId) {
        int word = taskId >>> 6;
        long bit = 1L << taskId;
        return ((this.next[word] | this.alwaysAwake[word]) & bit) != 0L;
    }

    void wakeNext(int taskId) {
        this.next[taskId >>> 6] |= 1L << taskId;
    }

    void wakeAll() {
        Arrays.fill(this.current, -1L);
        Arrays.fill(this.next, -1L);
    }

    void onPositiveDelta(AEKey key, int sourceTaskId) {
        int[] exact = this.exactWatchers.get(key);
        if (exact != null) {
            wakeIds(exact, sourceTaskId);
        }
        int[] grouped = this.groupWatchers.get(key.getPrimaryKey());
        if (grouped != null) {
            wakeIds(grouped, sourceTaskId);
        }
    }

    private void wakeIds(int[] ids, int sourceTaskId) {
        for (int i = 0, n = ids.length; i < n; i++) {
            int id = ids[i];
            int word = id >>> 6;
            long bit = 1L << id;
            if (id > sourceTaskId) {
                this.current[word] |= bit;
            }
            this.next[word] |= bit;
        }
    }

    void advance() {
        long[] swap = this.current;
        this.current = this.next;
        this.next = swap;
        Arrays.fill(this.next, 0L);
    }
}
