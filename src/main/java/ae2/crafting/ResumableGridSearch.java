package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import com.google.common.math.LongMath;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Iterative, pausable, and resumable complete-grid search state machine backed by an explicit frame stack and
 * LIFO rollback log. Preserves exact stock accounting across budget slices, invalidates and rolls back cleanly
 * when its {@link PlanVersionToken} changes, and distinguishes {@link Status#SOLVED}, {@link Status#UNSOLVABLE},
 * {@link Status#INCOMPLETE}, and {@link Status#CALLBACK_ERROR}.
 */
public final class ResumableGridSearch {
    public enum Status {
        SOLVED,
        UNSOLVABLE,
        INCOMPLETE,
        CALLBACK_ERROR
    }

    public record Outcome(Status status,
                          @Nullable List<List<GenericStack>> bestInputs,
                          @Nullable Object bestEvaluation,
                          @Nullable List<List<GenericStack>> firstRejectedInputs,
                          @Nullable Object firstRejectedEvaluation,
                          long bestMissing,
                          int completeChoices,
                          long stockRejections,
                          int steps,
                          boolean timeBudgetExceeded,
                          @Nullable RuntimeException callbackError) {
    }

    /**
     * Evaluator callback supplied by {@link CraftingAssemblerSimulation}. Returning {@code null} indicates a
     * rejected grid whose diagnostic payload may still be captured via {@link #lastRejectedPayload()}.
     */
    interface GridEvaluator {
        /** Evaluates a concrete complete grid. Returns an opaque evaluation object. */
        Object evaluate(List<List<GenericStack>> gridInputs);

        /** True when the opaque evaluation represents a valid grid (non-null return set). */
        boolean isAccepted(Object evaluation);

        /** Number of reusable returned inputs in an accepted evaluation. */
        long reusableCount(Object evaluation);

        /** Clears any tentative memoized evaluations when search is aborted or invalidated. */
        void clearTentativeCache();
    }

    interface StopCheck {
        boolean isCancelled();

        boolean isExpired();
    }

    private static final class Frame {
        int depth;
        int slotIndex;
        long remainingUnits;
        int optionIndex;
        long missing;
        long uncraftable;
        boolean pushedUndo;
        int undoMark;
    }

    private final AEKey2LongMap available;
    private final IPatternDetails.IInput[] inputs;
    private final List<List<GenericStack>> allOptions;
    private final @Nullable List<List<GenericStack>> declaredOptions;
    private final Integer[] order;
    private final boolean allowMissing;
    private final @Nullable List<GenericStack> craftableInputs;
    private final boolean stopOnZeroMissingNoRemainder;
    private final int maxGridChoices;
    private final int maxTotalSteps;

    private final KeyCounter[] selected;
    private final KeyCounter taken = KeyCounter.checked();

    // Explicit search stack (iterative DFS).
    private Frame[] stack = new Frame[32];
    private int stackTop = 0;

    // Explicit LIFO rollback log for (selected[slot], taken, uncraftable).
    private int[] rbSlot = new int[32];
    private AEKey[] rbKey = new AEKey[32];
    private long[] rbAmount = new long[32];
    private long[] rbPrevTaken = new long[32];
    private int rbTop = 0;

    private PlanVersionToken versionToken;
    private int phase; // 0 = declared-first (if narrowed), 1 = full pass, 2 = finished
    private List<List<GenericStack>> activeOptions;
    private boolean initialized;
    private boolean finished;
    private int totalSteps;
    private int completeChoices;
    private long stockRejections;
    private long bestMissing = Long.MAX_VALUE;
    private long bestUncraftable = Long.MAX_VALUE;
    private @Nullable Object bestEvaluation;
    private @Nullable List<List<GenericStack>> bestInputs;
    private @Nullable Object firstRejectedEvaluation;
    private @Nullable List<List<GenericStack>> firstRejectedInputs;

    ResumableGridSearch(PlanVersionToken versionToken,
                        AEKey2LongMap available,
                        IPatternDetails.IInput[] inputs,
                        List<List<GenericStack>> options,
                        Integer[] order,
                        boolean allowMissing,
                        @Nullable List<GenericStack> craftableInputs,
                        boolean declaredFirst,
                        boolean stopOnZeroMissingNoRemainder,
                        int maxGridChoices,
                        int maxTotalSteps) {
        this.versionToken = Objects.requireNonNull(versionToken, "versionToken");
        this.available = available;
        this.inputs = inputs;
        this.allOptions = options;
        this.order = order;
        this.allowMissing = allowMissing;
        this.craftableInputs = craftableInputs;
        this.stopOnZeroMissingNoRemainder = stopOnZeroMissingNoRemainder;
        this.maxGridChoices = maxGridChoices;
        this.maxTotalSteps = maxTotalSteps;
        this.selected = new KeyCounter[inputs.length];
        Arrays.setAll(this.selected, i -> KeyCounter.checked());
        this.declaredOptions = declaredFirst ? buildDeclaredOptions(inputs, options, craftableInputs) : null;
        resetForToken(versionToken);
    }

    private static @Nullable List<List<GenericStack>> buildDeclaredOptions(IPatternDetails.IInput[] inputs,
                                                                           List<List<GenericStack>> options,
                                                                           @Nullable List<GenericStack> craftableInputs) {
        var declared = new ObjectArrayList<List<GenericStack>>(inputs.length);
        boolean narrowed = false;
        for (int i = 0; i < inputs.length; i++) {
            var candidates = options.get(i);
            var remaining = new ObjectOpenHashSet<>(candidates);
            var preferred = new ObjectArrayList<GenericStack>();
            var replacement = craftableInputs == null ? null : craftableInputs.get(i);
            if (replacement != null && remaining.remove(replacement)) preferred.add(replacement);
            for (var stack : inputs[i].possibleInputs()) {
                if (remaining.remove(stack)) preferred.add(stack);
            }
            if (preferred.isEmpty()) {
                declared.add(candidates);
            } else {
                narrowed |= !remaining.isEmpty();
                declared.add(preferred);
            }
        }
        return narrowed ? declared : null;
    }

    public PlanVersionToken versionToken() {
        return this.versionToken;
    }

    public boolean isFinished() {
        return this.finished;
    }

    public boolean hasActiveState() {
        return !this.finished && (this.initialized || this.stackTop > 0 || this.rbTop > 0);
    }

    public int stackDepth() {
        return this.stackTop;
    }

    public int rollbackDepth() {
        return this.rbTop;
    }

    public int totalSteps() {
        return this.totalSteps;
    }

    public boolean isHardCapReached() {
        return this.totalSteps >= this.maxTotalSteps || this.completeChoices >= this.maxGridChoices;
    }

    /**
     * Rolls back all in-flight selections and resets the state machine to start fresh under {@code newToken}.
     */
    public void invalidateAndReset(PlanVersionToken newToken, @Nullable GridEvaluator evaluator) {
        rollbackTo(0);
        if (evaluator != null) {
            evaluator.clearTentativeCache();
        }
        resetForToken(newToken);
    }

    private void resetForToken(PlanVersionToken token) {
        this.versionToken = Objects.requireNonNull(token, "token");
        this.stackTop = 0;
        this.rbTop = 0;
        this.taken.clear();
        for (var bag : this.selected) {
            bag.clear();
        }
        this.phase = this.declaredOptions != null ? 0 : 1;
        this.activeOptions = this.phase == 0 ? this.declaredOptions : this.allOptions;
        this.initialized = false;
        this.finished = false;
        this.totalSteps = 0;
        this.completeChoices = 0;
        this.stockRejections = 0;
        this.bestMissing = Long.MAX_VALUE;
        this.bestUncraftable = Long.MAX_VALUE;
        this.bestEvaluation = null;
        this.bestInputs = null;
        this.firstRejectedEvaluation = null;
        this.firstRejectedInputs = null;
    }

    /**
     * Advances the search up to {@code sliceTimeBudgetNanos} or {@code sliceStepBudget} (whichever triggers first,
     * also bounded by {@code maxTotalSteps}, {@code maxGridChoices}, and {@code stopCheck}).
     * If {@code currentToken} differs from the token this search started on, all in-flight selections are rolled back
     * and the search restarts cleanly from the root.
     */
    Outcome resume(PlanVersionToken currentToken,
                   long sliceTimeBudgetNanos,
                   int sliceStepBudget,
                   GridEvaluator evaluator,
                   StopCheck stopCheck) {
        if (!this.versionToken.matches(currentToken)) {
            invalidateAndReset(currentToken, evaluator);
        }
        if (this.finished) {
            return terminalOutcome(false, null);
        }

        final boolean hasSliceTime = sliceTimeBudgetNanos > 0L && sliceTimeBudgetNanos < Long.MAX_VALUE;
        final long sliceDeadline = hasSliceTime ? System.nanoTime() + sliceTimeBudgetNanos : 0L;
        final int stepCap = sliceStepBudget > 0
            ? Math.min(this.maxTotalSteps, safeAddSteps(this.totalSteps, sliceStepBudget))
            : this.maxTotalSteps;

        if (!this.initialized) {
            this.initialized = true;
            pushDepthFrame(0, 0L, 0L);
        }

        boolean timeExceeded = false;
        while (true) {
            if (this.stackTop == 0) {
                if (this.phase == 0) {
                    // Transition from declared-first pass to full pass only after budget check.
                    if (stopCheck.isCancelled()) {
                        rollbackTo(0);
                        evaluator.clearTentativeCache();
                        throw new java.util.concurrent.CancellationException("Crafting calculation cancelled");
                    }
                    if (stopCheck.isExpired() || (hasSliceTime && System.nanoTime() - sliceDeadline >= 0L)) {
                        return incompleteOutcome(true);
                    }
                    this.phase = 1;
                    this.activeOptions = this.allOptions;
                    pushDepthFrame(0, 0L, 0L);
                    continue;
                }
                if (stopCheck.isCancelled()) {
                    rollbackTo(0);
                    evaluator.clearTentativeCache();
                    throw new java.util.concurrent.CancellationException("Crafting calculation cancelled");
                }
                if (stopCheck.isExpired() || (hasSliceTime && System.nanoTime() - sliceDeadline >= 0L)) {
                    return incompleteOutcome(true);
                }
                this.phase = 2;
                this.finished = true;
                return terminalOutcome(false, null);
            }

            if (this.totalSteps >= stepCap || this.completeChoices >= this.maxGridChoices) {
                return incompleteOutcome(false);
            }
            this.totalSteps++;
            if (this.totalSteps == 1 || (this.totalSteps & 63) == 0) {
                if (stopCheck.isCancelled()) {
                    rollbackTo(0);
                    evaluator.clearTentativeCache();
                    throw new java.util.concurrent.CancellationException("Crafting calculation cancelled");
                }
                if (stopCheck.isExpired() || (hasSliceTime && System.nanoTime() - sliceDeadline >= 0L)) {
                    timeExceeded = true;
                    return incompleteOutcome(true);
                }
            }

            Frame frame = this.stack[this.stackTop - 1];
            if (frame.pushedUndo) {
                rollbackTo(frame.undoMark);
                frame.pushedUndo = false;
            }

            if (frame.missing > this.bestMissing) {
                this.stackTop--;
                continue;
            }

            if (frame.depth == this.order.length) {
                this.stackTop--;
                this.completeChoices++;
                var gridInputs = snapshotSelected();
                Object evaluated;
                try {
                    evaluated = evaluator.evaluate(gridInputs);
                } catch (RuntimeException callbackError) {
                    rollbackTo(0);
                    evaluator.clearTentativeCache();
                    this.finished = true;
                    return new Outcome(Status.CALLBACK_ERROR, null, null,
                        this.firstRejectedInputs, this.firstRejectedEvaluation,
                        this.bestMissing, this.completeChoices, this.stockRejections,
                        this.totalSteps, false, callbackError);
                }
                if (!evaluator.isAccepted(evaluated)) {
                    if (this.firstRejectedEvaluation == null) {
                        this.firstRejectedEvaluation = evaluated;
                        this.firstRejectedInputs = gridInputs;
                    }
                } else {
                    long reusable = evaluator.reusableCount(evaluated);
                    if (frame.missing < this.bestMissing || this.bestEvaluation == null
                        || frame.uncraftable < this.bestUncraftable
                        || (frame.uncraftable == this.bestUncraftable
                            && reusable > evaluator.reusableCount(this.bestEvaluation))) {
                        this.bestEvaluation = evaluated;
                        this.bestInputs = gridInputs;
                        this.bestMissing = frame.missing;
                        this.bestUncraftable = frame.uncraftable;
                    }
                    // When no remainder can possibly exist for this pattern, a zero-missing, zero-uncraftable
                    // valid grid is provably globally optimal and can stop immediately once budget is checked.
                    if (this.stopOnZeroMissingNoRemainder && this.bestMissing == 0L && this.bestUncraftable == 0L
                        && reusable == 0L) {
                        if (stopCheck.isCancelled()) {
                            rollbackTo(0);
                            evaluator.clearTentativeCache();
                            throw new java.util.concurrent.CancellationException("Crafting calculation cancelled");
                        }
                        if (stopCheck.isExpired() || (hasSliceTime && System.nanoTime() - sliceDeadline >= 0L)) {
                            return incompleteOutcome(true);
                        }
                        rollbackTo(0);
                        this.stackTop = 0;
                        this.phase = 2;
                        this.finished = true;
                        return terminalOutcome(false, null);
                    }
                }
                // Check deadline right after an external callback (single callback itself is non-preemptible).
                if (stopCheck.isCancelled()) {
                    rollbackTo(0);
                    evaluator.clearTentativeCache();
                    throw new java.util.concurrent.CancellationException("Crafting calculation cancelled");
                }
                if (stopCheck.isExpired() || (hasSliceTime && System.nanoTime() - sliceDeadline >= 0L)) {
                    return incompleteOutcome(true);
                }
                continue;
            }

            if (frame.remainingUnits == 0L) {
                int nextDepth = frame.depth + 1;
                long nextMissing = frame.missing;
                long nextUncraftable = frame.uncraftable;
                this.stackTop--;
                pushDepthFrame(nextDepth, nextMissing, nextUncraftable);
                continue;
            }

            var candidates = this.activeOptions.get(frame.slotIndex);
            if (frame.optionIndex >= candidates.size()) {
                this.stackTop--;
                continue;
            }

            int optionIdx = frame.optionIndex++;
            var option = candidates.get(optionIdx);
            long count = option.amount();
            long held = this.available.getLong(option.what());
            long already = this.taken.get(option.what());
            long avail = Math.max(0L, held - already);
            long addedMissing = Math.max(0L, count - avail);
            if (addedMissing > 0L && !this.allowMissing) {
                this.stockRejections++;
                continue;
            }
            long nextUncraftable = frame.uncraftable;
            if (addedMissing > 0L) {
                var replacement = this.craftableInputs == null ? null : this.craftableInputs.get(frame.slotIndex);
                if (!option.equals(replacement)) {
                    if (!option.equals(this.inputs[frame.slotIndex].possibleInputs()[0])) {
                        continue;
                    }
                    if (replacement != null) {
                        nextUncraftable = LongMath.saturatedAdd(nextUncraftable, addedMissing);
                    }
                }
            }
            long nextMissing = LongMath.saturatedAdd(frame.missing, addedMissing);
            if (nextMissing > this.bestMissing) {
                continue;
            }

            frame.undoMark = this.rbTop;
            frame.pushedUndo = true;
            recordSelection(frame.slotIndex, option.what(), count, already);
            pushUnitFrame(frame.depth, frame.slotIndex, frame.remainingUnits - 1L, optionIdx,
                nextMissing, nextUncraftable);
        }
    }

    private void pushDepthFrame(int depth, long missing, long uncraftable) {
        if (depth == this.order.length) {
            pushUnitFrame(depth, -1, 0L, 0, missing, uncraftable);
        } else {
            int slotIndex = this.order[depth];
            pushUnitFrame(depth, slotIndex, this.inputs[slotIndex].getMultiplier(), 0, missing, uncraftable);
        }
    }

    private void pushUnitFrame(int depth, int slotIndex, long remainingUnits, int optionIndex,
                               long missing, long uncraftable) {
        if (this.stackTop == this.stack.length) {
            this.stack = Arrays.copyOf(this.stack, this.stack.length * 2);
        }
        Frame frame = this.stack[this.stackTop];
        if (frame == null) {
            frame = new Frame();
            this.stack[this.stackTop] = frame;
        }
        frame.depth = depth;
        frame.slotIndex = slotIndex;
        frame.remainingUnits = remainingUnits;
        frame.optionIndex = optionIndex;
        frame.missing = missing;
        frame.uncraftable = uncraftable;
        frame.pushedUndo = false;
        frame.undoMark = this.rbTop;
        this.stackTop++;
    }

    private void recordSelection(int slot, AEKey key, long count, long previousTaken) {
        if (this.rbTop == this.rbSlot.length) {
            int nextSize = this.rbSlot.length * 2;
            this.rbSlot = Arrays.copyOf(this.rbSlot, nextSize);
            this.rbKey = Arrays.copyOf(this.rbKey, nextSize);
            this.rbAmount = Arrays.copyOf(this.rbAmount, nextSize);
            this.rbPrevTaken = Arrays.copyOf(this.rbPrevTaken, nextSize);
        }
        this.rbSlot[this.rbTop] = slot;
        this.rbKey[this.rbTop] = key;
        this.rbAmount[this.rbTop] = count;
        this.rbPrevTaken[this.rbTop] = previousTaken;
        this.rbTop++;
        this.taken.add(key, count);
        this.selected[slot].add(key, count);
    }

    private void rollbackTo(int targetTop) {
        while (this.rbTop > targetTop) {
            this.rbTop--;
            int slot = this.rbSlot[this.rbTop];
            AEKey key = this.rbKey[this.rbTop];
            long count = this.rbAmount[this.rbTop];
            long prevTaken = this.rbPrevTaken[this.rbTop];
            this.rbKey[this.rbTop] = null;
            this.selected[slot].remove(key, count);
            if (this.selected[slot].get(key) == 0L) {
                this.selected[slot].remove(key);
            }
            if (prevTaken == 0L) {
                this.taken.remove(key);
            } else {
                this.taken.remove(key, count);
            }
        }
    }

    private List<List<GenericStack>> snapshotSelected() {
        var key = new ObjectArrayList<List<GenericStack>>(this.selected.length);
        for (var bag : this.selected) {
            var stacks = new ObjectArrayList<GenericStack>();
            for (var entry : bag) {
                if (entry.getLongValue() > 0L) {
                    stacks.add(new GenericStack(entry.getKey(), entry.getLongValue()));
                }
            }
            key.add(stacks);
        }
        return key;
    }

    private Outcome terminalOutcome(boolean timeExceeded, @Nullable RuntimeException error) {
        if (error != null) {
            return new Outcome(Status.CALLBACK_ERROR, null, null,
                this.firstRejectedInputs, this.firstRejectedEvaluation,
                this.bestMissing, this.completeChoices, this.stockRejections,
                this.totalSteps, timeExceeded, error);
        }
        if (this.bestEvaluation != null) {
            return new Outcome(Status.SOLVED, this.bestInputs, this.bestEvaluation,
                this.firstRejectedInputs, this.firstRejectedEvaluation,
                this.bestMissing, this.completeChoices, this.stockRejections,
                this.totalSteps, false, null);
        }
        return new Outcome(Status.UNSOLVABLE, null, null,
            this.firstRejectedInputs, this.firstRejectedEvaluation,
            this.bestMissing, this.completeChoices, this.stockRejections,
            this.totalSteps, false, null);
    }

    private Outcome incompleteOutcome(boolean timeExceeded) {
        // Never publish tentative best when incomplete.
        return new Outcome(Status.INCOMPLETE, null, null,
            this.firstRejectedInputs, this.firstRejectedEvaluation,
            Long.MAX_VALUE, this.completeChoices, this.stockRejections,
            this.totalSteps, timeExceeded, null);
    }

    private static int safeAddSteps(int base, int delta) {
        long sum = (long) base + (long) delta;
        return sum >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) sum;
    }
}
