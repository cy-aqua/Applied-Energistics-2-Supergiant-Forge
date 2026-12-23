package ae2.crafting;

import org.jetbrains.annotations.Nullable;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Zero-overhead opt-in profiling session for quantifying crafting planning, replay, assembler selection,
 * and main-thread handoff counts/timings in offline diagnostics and regression tests.
 * <p>
 * When no session is open ({@code ACTIVE == null}, the default in production), hooks reduce to a single
 * null check with no allocations or contention.
 */
public final class CraftingReplayProfile {
    private static volatile @Nullable Session ACTIVE;

    private CraftingReplayProfile() {
    }

    public static Session open() {
        var session = new Session(ACTIVE);
        ACTIVE = session;
        return session;
    }

    static boolean isActive() {
        return ACTIVE != null;
    }

    static @Nullable Session current() {
        return ACTIVE;
    }

    public record Snapshot(long replayRunsCalls,
                           long replayOrderFreeHits,
                           long replayComponentFastHits,
                           long replayLocalComponentBatches,
                           long replayPasses,
                           long replayTaskVisits,
                           long replayWakeupSkips,
                           long replayAssemblerBatchCrafts,
                           long replayZeroNetReductions,
                           long assemblerSelectCalls,
                           long assemblerCacheHits,
                           long mainThreadHandoffs,
                           long tryAlternativesAttempts,
                           long repairPlanCalls,
                           long replayNanos,
                           long selectNanos,
                           long handoffNanos) {
    }

    public static final class Session implements AutoCloseable {
        private final @Nullable Session previous;
        final AtomicLong replayRunsCalls = new AtomicLong();
        final AtomicLong replayOrderFreeHits = new AtomicLong();
        final AtomicLong replayComponentFastHits = new AtomicLong();
        final AtomicLong replayLocalComponentBatches = new AtomicLong();
        final AtomicLong replayPasses = new AtomicLong();
        final AtomicLong replayTaskVisits = new AtomicLong();
        final AtomicLong replayWakeupSkips = new AtomicLong();
        final AtomicLong replayAssemblerBatchCrafts = new AtomicLong();
        final AtomicLong replayZeroNetReductions = new AtomicLong();
        final AtomicLong assemblerSelectCalls = new AtomicLong();
        final AtomicLong assemblerCacheHits = new AtomicLong();
        final AtomicLong mainThreadHandoffs = new AtomicLong();
        final AtomicLong tryAlternativesAttempts = new AtomicLong();
        final AtomicLong repairPlanCalls = new AtomicLong();
        final AtomicLong replayNanos = new AtomicLong();
        final AtomicLong selectNanos = new AtomicLong();
        final AtomicLong handoffNanos = new AtomicLong();

        private Session(@Nullable Session previous) {
            this.previous = previous;
        }

        public Snapshot snapshot() {
            return new Snapshot(
                replayRunsCalls.get(),
                replayOrderFreeHits.get(),
                replayComponentFastHits.get(),
                replayLocalComponentBatches.get(),
                replayPasses.get(),
                replayTaskVisits.get(),
                replayWakeupSkips.get(),
                replayAssemblerBatchCrafts.get(),
                replayZeroNetReductions.get(),
                assemblerSelectCalls.get(),
                assemblerCacheHits.get(),
                mainThreadHandoffs.get(),
                tryAlternativesAttempts.get(),
                repairPlanCalls.get(),
                replayNanos.get(),
                selectNanos.get(),
                handoffNanos.get());
        }

        public void reset() {
            replayRunsCalls.set(0L);
            replayOrderFreeHits.set(0L);
            replayComponentFastHits.set(0L);
            replayLocalComponentBatches.set(0L);
            replayPasses.set(0L);
            replayTaskVisits.set(0L);
            replayWakeupSkips.set(0L);
            replayAssemblerBatchCrafts.set(0L);
            replayZeroNetReductions.set(0L);
            assemblerSelectCalls.set(0L);
            assemblerCacheHits.set(0L);
            mainThreadHandoffs.set(0L);
            tryAlternativesAttempts.set(0L);
            repairPlanCalls.set(0L);
            replayNanos.set(0L);
            selectNanos.set(0L);
            handoffNanos.set(0L);
        }

        @Override
        public void close() {
            ACTIVE = this.previous;
        }
    }
}
