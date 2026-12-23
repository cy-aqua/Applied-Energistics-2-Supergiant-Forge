package ae2.crafting;

import ae2.api.config.Actionable;
import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyAmounts;
import ae2.api.stacks.KeyCounter;
import ae2.container.ContainerConstants;
import ae2.core.localization.PlayerMessages;
import ae2.crafting.execution.CraftingCpuHelper;
import ae2.crafting.inv.ICraftingInventory;
import ae2.crafting.pattern.AECraftingPattern;
import ae2.util.CollectionLoops;
import com.google.common.math.LongMath;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.inventory.InventoryCrafting;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.IntSupplier;

/**
 * Complete-grid allocation and deterministic state transitions. Caches belong to one calculation, never a world.
 */
public final class CraftingAssemblerSimulation {
    // A positive exact extraction is also enumerable in these inventories. External adapters
    // may hide keys from fuzzy enumeration even when extract(SIMULATE) would succeed.
    interface IndexedInventory extends ICraftingInventory {}

    private static final int CACHE_SIZE = 256;
    // GregTech-style meta items (e.g. meta_plate, mte, cable) can have hundreds of variants in one fuzzy group
    // across up to 9 slots; keep per-calculation input-validity cache large enough to avoid LRU thrashing.
    private static final int VALID_CACHE_SIZE = 16_384;
    private static final int MAX_GRID_CHOICES = 65_536;
    // Bound internal nodes as well as leaves. A branch can reject every candidate before its first grid.
    private static final int MAX_SEARCH_STEPS = 4_194_304;
    private int stepLimit = MAX_SEARCH_STEPS;

    void setStepLimitForTest(int limit) {
        stepLimit = limit;
    }

    // The CPU probes several multipliers before extraction. They share one absolute tick deadline.
    // A truncated probe must not be interpreted as a smaller, feasible multiplier.
    private static final ThreadLocal<DispatchWindow> DISPATCH = new ThreadLocal<>();

    /**
     * Per-job resumable dispatch search state preserved across server ticks when a complex substituting
     * assembler pattern exceeds a single tick's dispatch budget. Explicitly rolled back and cleared on
     * job completion, cancellation, merge, or relevant stock/version drift.
     */
    public static final class DispatchSearchSession {
        private static final class SuspendedEntry {
            final CraftingAssemblerSimulation simulation;
            final ResumableGridSearch search;
            final int multiplier;
            final Selection selection;

            SuspendedEntry(CraftingAssemblerSimulation simulation, ResumableGridSearch search,
                           int multiplier, Selection selection) {
                this.simulation = simulation;
                this.search = search;
                this.multiplier = multiplier;
                this.selection = selection;
            }
        }

        private final Map<IAssemblerPattern, SuspendedEntry> suspended = new Reference2ObjectOpenHashMap<>(0);
        private long suspendedCount;
        private long resumedCount;
        private long invalidatedCount;

        public void clear(@Nullable IPatternDetails pattern) {
            if (pattern instanceof IAssemblerPattern assembler) {
                var removed = this.suspended.remove(assembler);
                if (removed != null) {
                    removed.search.invalidateAndReset(PlanVersionToken.EMPTY, removed.simulation.gridEvaluator());
                }
            }
        }

        public void clearAll() {
            if (this.suspended.isEmpty()) return;
            for (var entry : this.suspended.values()) {
                entry.search.invalidateAndReset(PlanVersionToken.EMPTY, entry.simulation.gridEvaluator());
            }
            this.suspended.clear();
        }

        public int activeSuspendedCount() {
            return this.suspended.size();
        }

        public long suspendedCount() {
            return this.suspendedCount;
        }

        public long resumedCount() {
            return this.resumedCount;
        }

        public long invalidatedCount() {
            return this.invalidatedCount;
        }
    }

    private static final class DispatchWindow {
        final long deadline;
        final @Nullable DispatchSearchSession session;
        final long networkRevision;
        boolean deferred;

        DispatchWindow(long deadline, @Nullable DispatchSearchSession session, long networkRevision) {
            this.deadline = deadline;
            this.session = session;
            this.networkRevision = networkRevision;
        }

        boolean expired() {
            return deferred || System.nanoTime() - deadline >= 0;
        }
    }

    public static int duringDispatch(long deadline, IntSupplier work) {
        return duringDispatch(deadline, null, 0L, work);
    }

    public static int duringDispatch(long deadline, @Nullable DispatchSearchSession session,
                                     long networkRevision, IntSupplier work) {
        var previous = DISPATCH.get();
        if (previous != null && previous.deadline - deadline <= 0
            && previous.session == session && previous.networkRevision == networkRevision) {
            return work.getAsInt();
        }
        DISPATCH.set(new DispatchWindow(deadline, session, networkRevision));
        try {
            return work.getAsInt();
        } finally {
            if (previous == null) DISPATCH.remove();
            else DISPATCH.set(previous);
        }
    }

    private static final long DEFAULT_CALC_SELECTION_TIME_BUDGET_NANOS = 250_000_000L;
    private static final long DEFAULT_STANDALONE_SELECTION_TIME_BUDGET_NANOS = 2_000_000_000L;
    private static final long MIN_PLANNING_SLICE_NANOS = 250_000L;
    private static final Object CACHE_MISS = new Object();
    private static final Object SLICE_PAUSED = new Object();
    private static volatile long selectionTimeBudgetOverrideNanos = -1L;
    private static volatile long planningSliceQuantumOverrideNanos = -1L;
    private final IAssemblerPattern pattern;
    private final World level;
    private final @Nullable CraftingCalculation ownerCalculation;
    private final Map<List<List<GenericStack>>, Evaluation> results = boundedCache(CACHE_SIZE);
    private final Map<Validity, Boolean> valid = boundedCache(VALID_CACHE_SIZE);
    private final Map<Selection, SelectionOutcome> selections = boundedCache(CACHE_SIZE);
    private final Map<Selection, ResumableGridSearch> suspendedPlanningSearches = new Object2ObjectLinkedOpenHashMap<>(0);
    private long planningSlicePauseCount;
    private long planningSliceResumeCount;
    private long planningInvalidationCount;
    private @Nullable SelectionFailure lastFailure;
    private @Nullable ResumableGridSearch.Status lastSearchStatus;
    private @Nullable Grid scratch;
    private boolean defaultEvaluated;
    private @Nullable Evaluation defaultEvaluation;
    private @Nullable AECraftingPattern.AssemblyFailure assemblyFailure;
    private final Consumer<AECraftingPattern.AssemblyFailure> assemblyDiagnostics = failure -> assemblyFailure = failure;

    CraftingAssemblerSimulation(IAssemblerPattern pattern, World level) {
        this(pattern, level, null);
    }

    CraftingAssemblerSimulation(IAssemblerPattern pattern, World level, @Nullable CraftingCalculation ownerCalculation) {
        this.pattern = pattern;
        this.level = level;
        this.ownerCalculation = ownerCalculation;
    }

    static void setSelectionTimeBudgetNanosForTest(long budgetNanos) {
        selectionTimeBudgetOverrideNanos = budgetNanos;
    }

    static void setPlanningSliceQuantumNanosForTest(long quantumNanos) {
        planningSliceQuantumOverrideNanos = quantumNanos;
    }

    void clearSuspendedSearches() {
        if (!this.suspendedPlanningSearches.isEmpty()) {
            var evaluator = gridEvaluator();
            for (var search : this.suspendedPlanningSearches.values()) {
                search.invalidateAndReset(PlanVersionToken.EMPTY, evaluator);
            }
            this.suspendedPlanningSearches.clear();
        }
    }

    int suspendedPlanningSearchCount() {
        return this.suspendedPlanningSearches.size();
    }

    long planningSlicePauseCount() {
        return this.planningSlicePauseCount;
    }

    long planningSliceResumeCount() {
        return this.planningSliceResumeCount;
    }

    long planningInvalidationCount() {
        return this.planningInvalidationCount;
    }

    private long resolveSelectionTimeBudgetNanos() {
        long override = selectionTimeBudgetOverrideNanos;
        if (override >= 0L) return override;
        return ownerCalculation != null
            ? DEFAULT_CALC_SELECTION_TIME_BUDGET_NANOS
            : DEFAULT_STANDALONE_SELECTION_TIME_BUDGET_NANOS;
    }

    /**
     * CPU execution bridge; mutable simulation state and selected results stay inside the crafting package.
     */
    public static KeyCounter @Nullable [] extractInputs(IAssemblerPattern assembler, ICraftingInventory source,
                                                        World level, KeyCounter outputs, KeyCounter containers,
                                                        int multiplier) {
        return extractInputs(assembler, source, level, outputs, containers, multiplier, null);
    }

    /**
     * CPU execution bridge honoring bound slot inputs from an {@link AllocationPlan} when still valid in live stock,
     * falling back to full grid search on stock drift or recipe rejection.
     */
    public static KeyCounter @Nullable [] extractInputs(IAssemblerPattern assembler, ICraftingInventory source,
                                                        World level, KeyCounter outputs, KeyCounter containers,
                                                        int multiplier,
                                                        @Nullable List<List<GenericStack>> preferredSlotInputs) {
        if (multiplier <= 0) return null;
        var window = DISPATCH.get();
        if (window != null && window.expired()) return null;
        var session = window != null ? window.session : null;
        var suspended = session != null ? session.suspended.get(assembler) : null;
        var simulation = suspended != null && suspended.multiplier == multiplier
            ? suspended.simulation
            : new CraftingAssemblerSimulation(assembler, level);
        // A provider receives per-slot bags, not a sequence of grids. Keep a merged push homogeneous so
        // independently draining those bags cannot recombine two valid grids into an invalid one.
        var scaled = new ICraftingInventory() {
            public void insert(AEKey key, long amount, Actionable mode) {
                throw new UnsupportedOperationException();
            }

            public long extract(AEKey key, long amount, Actionable mode) {
                if (mode != Actionable.SIMULATE) throw new UnsupportedOperationException();
                return Math.min(amount, source.extract(key, Long.MAX_VALUE, Actionable.SIMULATE) / multiplier);
            }

            public Iterable<AEKey> findFuzzyTemplates(AEKey key) {
                return source.findFuzzyTemplates(key);
            }
        };
        Result choice = null;
        if (preferredSlotInputs != null && suspended == null) {
            choice = simulation.tryEvaluatePreferred(scaled, preferredSlotInputs, window);
        }
        if (choice == null && (window == null || !window.expired())) {
            choice = simulation.selectForDispatch(scaled, multiplier, window);
        }
        if (choice == null || window != null && window.expired()) return null;
        if (session != null) {
            session.clear(assembler);
        }
        var table = new KeyCounter[assembler.getInputs().length];
        for (int i = 0; i < table.length; i++) {
            table[i] = KeyCounter.checked();
            for (var stack : choice.inputs().get(i)) {
                long amount = KeyAmounts.multiply(stack.what(), stack.amount(), multiplier);
                long extracted = source.extract(stack.what(), amount, Actionable.MODULATE);
                table[i].add(stack.what(), extracted);
                if (extracted != amount) {
                    CraftingCpuHelper.reinjectPatternInputs(source, table);
                    return null;
                }
            }
        }
        choice.returned().forEach((key, amount) -> containers.add(key, KeyAmounts.multiply(key, amount, multiplier)));
        for (var output : assembler.getOutputs())
            outputs.add(output.what(),
                KeyAmounts.multiply(output.what(), output.amount(), multiplier));
        return table;
    }

    private @Nullable Result tryEvaluatePreferred(ICraftingInventory scaled,
                                                  List<List<GenericStack>> preferredSlotInputs,
                                                  @Nullable DispatchWindow window) {
        var inputs = pattern.getInputs();
        if (preferredSlotInputs.size() != inputs.length) return null;
        var needed = KeyCounter.checked();
        for (int i = 0; i < inputs.length; i++) {
            var bag = preferredSlotInputs.get(i);
            if (bag == null || bag.isEmpty()) return null;
            for (int j = 0, m = bag.size(); j < m; j++) {
                var stack = bag.get(j);
                if (stack == null || stack.amount() <= 0L) return null;
                if (!accepts(inputs[i], stack.what())) return null;
                needed.add(stack.what(), stack.amount());
            }
        }
        for (var entry : needed) {
            if (scaled.extract(entry.getKey(), entry.getLongValue(), Actionable.SIMULATE) < entry.getLongValue()) {
                return null;
            }
        }
        var evaluated = evaluate(preferredSlotInputs);
        if (window != null && window.expired()) {
            results.clear();
            window.deferred = true;
            return null;
        }
        return evaluated.returned() == null ? null : result(preferredSlotInputs, evaluated);
    }

    @Nullable ResumableGridSearch.Status lastSearchStatus() {
        return lastSearchStatus;
    }

    private boolean canEarlyStopWithoutRemainders(List<List<GenericStack>> choices) {
        if (pattern.getClass() != AECraftingPattern.class) return false;
        var nativePattern = (AECraftingPattern) pattern;
        if (!nativePattern.hasStandardIngredientMatching() || !nativePattern.hasStandardRemainingItems()) return false;
        for (int i = 0, n = choices.size(); i < n; i++) {
            var slotChoices = choices.get(i);
            for (int j = 0, m = slotChoices.size(); j < m; j++) {
                var key = slotChoices.get(j).what();
                if (!(key instanceof AEItemKey item)) return false;
                if (item.getItem().hasContainerItem(item.toStack())) return false;
            }
        }
        return true;
    }

    private static long hashAvailable(AEKey2LongMap available) {
        long xor = 0L;
        long sum = 0L;
        int count = 0;
        for (var iter = Object2LongMaps.fastIterator(available); iter.hasNext(); ) {
            var entry = iter.next();
            long amt = entry.getLongValue();
            if (amt <= 0L) continue;
            long h = mix64(((long) entry.getKey().hashCode() << 32) ^ (amt * 0x9E3779B97F4A7C15L));
            xor ^= h;
            sum += h;
            count++;
        }
        return mix64(xor ^ Long.rotateLeft(sum, 17) ^ ((long) count * 0xBF58476D1CE4E5B9L));
    }

    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    private ResumableGridSearch.GridEvaluator gridEvaluator() {
        return new ResumableGridSearch.GridEvaluator() {
            @Override
            public Object evaluate(List<List<GenericStack>> gridInputs) {
                return CraftingAssemblerSimulation.this.evaluate(gridInputs);
            }

            @Override
            public boolean isAccepted(Object evaluation) {
                return ((Evaluation) evaluation).returned() != null;
            }

            @Override
            public long reusableCount(Object evaluation) {
                return ((Evaluation) evaluation).reusable();
            }

            @Override
            public void clearTentativeCache() {
                results.clear();
            }
        };
    }

    /**
     * Package-private resumable search builder so callers and tests can pause/resume across slices
     * and validate {@link PlanVersionToken} invalidation and rollback directly.
     */
    @Nullable ResumableGridSearch createResumableSearch(ICraftingInventory inventory, boolean allowMissing,
                                                        @Nullable List<GenericStack> craftableInputs,
                                                        PlanVersionToken token) {
        var inputs = pattern.getInputs();
        long capacity = 0;
        for (var input : inputs) {
            long largest = 0;
            for (var possible : input.possibleInputs()) largest = Math.max(largest, possible.amount());
            capacity = LongMath.saturatedAdd(capacity, LongMath.saturatedMultiply(largest, input.getMultiplier()));
        }
        var available = new AEKey2LongMap.OpenHashMap();
        var choices = new ObjectArrayList<List<GenericStack>>(inputs.length);
        long combinations = 1;
        for (int slot = 0, inputCount = inputs.length; slot < inputCount; slot++) {
            var input = inputs[slot];
            var options = new ObjectArrayList<GenericStack>();
            var seen = new ObjectOpenHashSet<GenericStack>();
            var declared = input.possibleInputs();
            for (int p = 0; p < declared.length; p++) {
                var possible = declared[p];
                if (p > 0 && possible.equals(declared[0])) continue;
                for (var key : inventory.findFuzzyTemplates(possible.what())) {
                    if (!available.containsKey(key)) {
                        available.put(key, inventory.extract(key, capacity, Actionable.SIMULATE));
                    }
                    if (available.getLong(key) < possible.amount()) continue;
                    var option = new GenericStack(key, possible.amount());
                    if (seen.add(option) && accepts(input, key)) options.add(option);
                }
            }
            if (options.size() > 1) {
                options.sort(Comparator.comparingInt(o -> o.what() instanceof AEItemKey item && item.getItem().isDamageable()
                    ? item.getFuzzySearchValue() : 0));
            }
            if (allowMissing && declared.length > 0) {
                var first = declared[0];
                var replacement = craftableInputs == null ? null : craftableInputs.get(slot);
                if (replacement != null) {
                    if (!available.containsKey(replacement.what())) {
                        available.put(replacement.what(), inventory.extract(replacement.what(), capacity, Actionable.SIMULATE));
                    }
                    if (!options.contains(replacement)) options.add(replacement);
                }
                if (!available.containsKey(first.what())) {
                    available.put(first.what(), inventory.extract(first.what(), capacity, Actionable.SIMULATE));
                }
                if (!options.contains(first)) options.add(first);
            }
            if (options.isEmpty()) return null;
            choices.add(options);
            if (combinations <= MAX_GRID_CHOICES) combinations *= options.size();
        }
        var order = new Integer[inputs.length];
        for (int i = 0; i < order.length; i++) order[i] = i;
        Arrays.sort(order, Comparator.comparingInt(i -> choices.get(i).size()));
        return new ResumableGridSearch(token, available, inputs, choices, order, allowMissing, craftableInputs,
            combinations > MAX_GRID_CHOICES && pattern instanceof AECraftingPattern,
            canEarlyStopWithoutRemainders(choices), MAX_GRID_CHOICES, stepLimit);
    }

    ResumableGridSearch.Outcome stepResumableSearch(ResumableGridSearch search, PlanVersionToken currentToken,
                                                    long sliceTimeBudgetNanos, int sliceStepBudget) {
        var calc = this.ownerCalculation;
        var dispatch = calc == null ? DISPATCH.get() : null;
        ResumableGridSearch.StopCheck stopCheck = new ResumableGridSearch.StopCheck() {
            @Override
            public boolean isCancelled() {
                return calc != null && calc.isCancelledForSearch();
            }

            @Override
            public boolean isExpired() {
                return (calc != null && calc.isTimeLimitExceeded()) || (dispatch != null && dispatch.expired());
            }
        };
        var outcome = search.resume(currentToken, sliceTimeBudgetNanos, sliceStepBudget, gridEvaluator(), stopCheck);
        this.lastSearchStatus = outcome.status();
        return outcome;
    }

    @Nullable Result finalizeResumableOutcome(ResumableGridSearch.Outcome outcome) {
        if (outcome.status() != ResumableGridSearch.Status.SOLVED || outcome.bestInputs() == null
            || outcome.bestEvaluation() == null) {
            return null;
        }
        return result(outcome.bestInputs(), (Evaluation) outcome.bestEvaluation());
    }

    private static <K, V> Map<K, V> boundedCache(int maxSize) {
        return new Object2ObjectLinkedOpenHashMap<>(0) {
            @Override
            public V put(K key, V value) {
                V previous = putAndMoveToLast(key, value);
                if (size() > maxSize) removeFirst();
                return previous;
            }
        };
    }

    void cacheInputValidity(IPatternDetails.IInput input, AEKey key, boolean accepted) {
        this.valid.put(new Validity(input, key), accepted);
    }

    @Nullable Result select(ICraftingInventory inventory, boolean allowMissing) {
        return select(inventory, allowMissing, null);
    }

    static boolean isIndexedInventory(ICraftingInventory inventory) {
        if (inventory instanceof IndexedInventory
            || inventory.getClass() == ae2.crafting.inv.NetworkCraftingSimulationState.class) {
            return true;
        }
        if (inventory.getClass() == ae2.crafting.inv.ChildCraftingSimulationState.class) {
            return ((ae2.crafting.inv.ChildCraftingSimulationState) inventory).isNetworkBacked();
        }
        return false;
    }

    @Nullable Result select(ICraftingInventory inventory, boolean allowMissing,
                            @Nullable List<GenericStack> craftableInputs) {
        var prof = CraftingReplayProfile.current();
        long selectStart = prof != null ? System.nanoTime() : 0L;
        if (prof != null) prof.assemblerSelectCalls.incrementAndGet();
        try {
            if (CraftingCalculation.isCalculationThread()) {
                // Even reading a third-party input descriptor may execute world-dependent code.
                if (pattern.getClass() == AECraftingPattern.class && isIndexedInventory(inventory)) {
                    var probe = trySelectCached(inventory, allowMissing, craftableInputs);
                    if (probe != CACHE_MISS) {
                        if (prof != null) prof.assemblerCacheHits.incrementAndGet();
                        if (probe instanceof Result result) return result;
                        if (probe instanceof SelectionFailure failure) {
                            lastFailure = failure;
                            return null;
                        }
                        return null;
                    }
                }
                var calc = this.ownerCalculation;
                if (calc != null) {
                    return selectAcrossPlanningSlices(calc, inventory, allowMissing, craftableInputs);
                }
                return CraftingCalculation.runOnMainThread(() -> selectOnMainThread(inventory, allowMissing, craftableInputs));
            }
            return selectOnMainThread(inventory, allowMissing, craftableInputs);
        } finally {
            if (prof != null) prof.selectNanos.addAndGet(System.nanoTime() - selectStart);
        }
    }

    private @Nullable Result selectAcrossPlanningSlices(CraftingCalculation calc, ICraftingInventory inventory,
                                                        boolean allowMissing,
                                                        @Nullable List<GenericStack> craftableInputs) {
        long selectionStart = System.nanoTime();
        long totalSelectionBudget = resolveSelectionTimeBudgetNanos();
        long quantumOverride = planningSliceQuantumOverrideNanos;
        while (true) {
            if (calc.isCancelledForSearch()) {
                clearSuspendedSearches();
                throw new java.util.concurrent.CancellationException("Crafting calculation cancelled");
            }
            long elapsed = System.nanoTime() - selectionStart;
            long remainingSelection = totalSelectionBudget > 0L
                ? Math.max(0L, totalSelectionBudget - elapsed)
                : Long.MAX_VALUE;
            long calcWallRem = calc.remainingWallNanos();
            long effectiveRemaining = Math.min(remainingSelection, calcWallRem);
            if (effectiveRemaining <= 0L || calc.isTimeLimitExceeded()) {
                clearSuspendedSearches();
                throw calc.selectionLimitExceeded();
            }
            boolean hasSlice = quantumOverride > 0L || calc.hasActiveTimeSlice();
            long sliceBudget;
            if (quantumOverride > 0L) {
                sliceBudget = Math.min(effectiveRemaining, quantumOverride);
            } else if (calc.hasActiveTimeSlice()) {
                sliceBudget = Math.min(effectiveRemaining, Math.max(MIN_PLANNING_SLICE_NANOS, calc.remainingSliceNanos()));
            } else {
                sliceBudget = effectiveRemaining;
            }
            boolean canPause = hasSlice && sliceBudget < effectiveRemaining;
            final long stepBudget = sliceBudget;
            final boolean allowPause = canPause;
            Object stepResult = CraftingCalculation.runOnMainThread(
                () -> stepPlanningSelectionOnMainThread(calc, inventory, allowMissing, craftableInputs,
                    stepBudget, allowPause));
            if (stepResult == SLICE_PAUSED) {
                this.planningSlicePauseCount++;
                try {
                    if (calc.hasActiveTimeSlice()) {
                        calc.yieldTimeSlice();
                    } else {
                        calc.handlePausing();
                    }
                } catch (InterruptedException interrupted) {
                    clearSuspendedSearches();
                    Thread.currentThread().interrupt();
                    throw new java.util.concurrent.CancellationException("Crafting calculation cancelled");
                }
                continue;
            }
            if (stepResult instanceof Result res) return res;
            return null;
        }
    }

    private @Nullable Result selectForDispatch(ICraftingInventory inventory, int multiplier,
                                               @Nullable DispatchWindow window) {
        if (window == null || window.session == null) {
            return selectOnMainThread(inventory, false, null);
        }
        return stepDispatchSelectionOnMainThread(inventory, multiplier, window);
    }

    /**
     * Read-only worker-thread probe against calculation-local inventories and already validated caches.
     * Never invokes IRecipe, World, or pattern callbacks; returns CACHE_MISS whenever a main-thread callback is required.
     */
    private Object trySelectCached(ICraftingInventory inventory, boolean allowMissing,
                                   @Nullable List<GenericStack> craftableInputs) {
        var inputs = pattern.getInputs();
        long capacity = 0;
        for (var input : inputs) {
            long largest = 0;
            for (var possible : input.possibleInputs()) largest = Math.max(largest, possible.amount());
            capacity = LongMath.saturatedAdd(capacity, LongMath.saturatedMultiply(largest, input.getMultiplier()));
        }
        var available = new AEKey2LongMap.OpenHashMap();
        var choices = new ObjectArrayList<List<GenericStack>>(inputs.length);
        for (int slot = 0, inputCount = inputs.length; slot < inputCount; slot++) {
            var input = inputs[slot];
            var options = new ObjectArrayList<GenericStack>();
            var seen = new ObjectOpenHashSet<GenericStack>();
            int templatesSeen = 0, understockedTemplates = 0, invalidTemplates = 0;
            var declared = input.possibleInputs();
            var exact = pattern instanceof AECraftingPattern nativePattern
                ? nativePattern.exactCandidate(input) : null;
            if (exact != null) {
                var key = exact.what();
                if (!available.containsKey(key)) {
                    available.put(key, inventory.extract(key, capacity, Actionable.SIMULATE));
                }
                if (available.getLong(key) >= exact.amount()) options.add(exact);
                else understockedTemplates++;
            } else for (int p = 0; p < declared.length; p++) {
                var possible = declared[p];
                if (p > 0 && possible.equals(declared[0])) continue;
                for (var key : inventory.findFuzzyTemplates(possible.what())) {
                    templatesSeen++;
                    if (!available.containsKey(key)) {
                        available.put(key, inventory.extract(key, capacity, Actionable.SIMULATE));
                    }
                    if (available.getLong(key) < possible.amount()) {
                        understockedTemplates++;
                        continue;
                    }
                    var option = new GenericStack(key, possible.amount());
                    if (seen.add(option)) {
                        var accepted = valid.get(new Validity(input, key));
                        if (accepted == null) return CACHE_MISS;
                        if (accepted) options.add(option);
                        else invalidTemplates++;
                    }
                }
            }
            if (options.size() > 1) {
                options.sort(Comparator.comparingInt(o -> o.what() instanceof AEItemKey item && item.getItem().isDamageable()
                    ? item.getFuzzySearchValue() : 0));
            }
            if (allowMissing && declared.length > 0) {
                var first = declared[0];
                var replacement = craftableInputs == null ? null : craftableInputs.get(slot);
                if (replacement != null) {
                    if (!available.containsKey(replacement.what())) {
                        available.put(replacement.what(), inventory.extract(replacement.what(), capacity, Actionable.SIMULATE));
                    }
                    if (!options.contains(replacement)) options.add(replacement);
                }
                if (!available.containsKey(first.what())) {
                    available.put(first.what(), inventory.extract(first.what(), capacity, Actionable.SIMULATE));
                }
                if (!options.contains(first)) options.add(first);
            }
            if (options.isEmpty()) {
                return new SelectionFailure(PlayerMessages.CraftingNoInputCandidate, slot, allowMissing,
                    available, null, null, 0, 0, templatesSeen, understockedTemplates, invalidTemplates, false, 0);
            }
            choices.add(options);
        }
        // Retain only the accepted candidate keys and the quantities this grid can spend.
        // Keeping rejected fuzzy variants out of 'available' ensures unrelated items consumed by other tasks
        // never pollute the selection key or falsely invalidate a suspended ResumableGridSearch.
        var relevant = new AEKey2LongMap.OpenHashMap();
        for (int i = 0; i < inputs.length; i++) {
            for (var option : choices.get(i)) {
                var key = option.what();
                long cap = LongMath.saturatedMultiply(inputs[i].getMultiplier(), option.amount());
                relevant.put(key, Math.min(available.getLong(key), LongMath.saturatedAdd(relevant.getLong(key), cap)));
            }
        }
        available = relevant;
        var cachedSelection = selections.get(new Selection(choices, available, allowMissing, craftableInputs));
        return cachedSelection == null ? CACHE_MISS : cachedSelection;
    }

    private record PreparedSelection(IPatternDetails.IInput[] inputs,
                                     AEKey2LongMap available,
                                     List<List<GenericStack>> choices,
                                     long combinations,
                                     Selection selection) {
    }

    private @Nullable PreparedSelection prepareSelectionOnMainThread(ICraftingInventory inventory,
                                                                     boolean allowMissing,
                                                                     @Nullable List<GenericStack> craftableInputs) {
        lastFailure = null;
        var inputs = pattern.getInputs();
        long capacity = 0;
        for (var input : inputs) {
            long largest = 0;
            for (var possible : input.possibleInputs()) largest = Math.max(largest, possible.amount());
            capacity = LongMath.saturatedAdd(capacity, LongMath.saturatedMultiply(largest, input.getMultiplier()));
        }
        var available = new AEKey2LongMap.OpenHashMap();
        var choices = new ObjectArrayList<List<GenericStack>>(inputs.length);
        long combinations = 1;
        for (int slot = 0, inputCount = inputs.length; slot < inputCount; slot++) {
            var input = inputs[slot];
            var options = new ObjectArrayList<GenericStack>();
            var seen = new ObjectOpenHashSet<GenericStack>();
            int templatesSeen = 0, understockedTemplates = 0, invalidTemplates = 0;
            var declared = input.possibleInputs();
            var exact = pattern instanceof AECraftingPattern nativePattern
                ? nativePattern.exactCandidate(input) : null;
            if (exact != null && isIndexedInventory(inventory)) {
                var key = exact.what();
                if (!available.containsKey(key)) {
                    available.put(key, inventory.extract(key, capacity, Actionable.SIMULATE));
                }
                if (available.getLong(key) >= exact.amount()) options.add(exact);
                else understockedTemplates++;
            } else for (int p = 0; p < declared.length; p++) {
                var possible = declared[p];
                if (p > 0 && possible.equals(declared[0])) continue;
                for (var key : inventory.findFuzzyTemplates(possible.what())) {
                    templatesSeen++;
                    if (!available.containsKey(key)) {
                        available.put(key, inventory.extract(key, capacity, Actionable.SIMULATE));
                    }
                    if (available.getLong(key) < possible.amount()) {
                        understockedTemplates++;
                        continue;
                    }
                    var option = new GenericStack(key, possible.amount());
                    if (seen.add(option)) {
                        if (accepts(input, key)) options.add(option);
                        else invalidTemplates++;
                    }
                }
            }
            if (options.size() > 1) {
                options.sort(Comparator.comparingInt(o -> o.what() instanceof AEItemKey item && item.getItem().isDamageable()
                    ? item.getFuzzySearchValue() : 0));
            }
            if (allowMissing && declared.length > 0) {
                var first = declared[0];
                var replacement = craftableInputs == null ? null : craftableInputs.get(slot);
                if (replacement != null) {
                    if (!available.containsKey(replacement.what())) {
                        available.put(replacement.what(), inventory.extract(replacement.what(), capacity, Actionable.SIMULATE));
                    }
                    if (!options.contains(replacement)) options.add(replacement);
                }
                if (!available.containsKey(first.what())) {
                    available.put(first.what(), inventory.extract(first.what(), capacity, Actionable.SIMULATE));
                }
                if (!options.contains(first)) options.add(first);
            }
            if (options.isEmpty()) {
                lastFailure = new SelectionFailure(PlayerMessages.CraftingNoInputCandidate, slot, allowMissing,
                    available, null, null, 0, 0, templatesSeen, understockedTemplates, invalidTemplates, false, 0);
                return null;
            }
            choices.add(options);
            if (combinations <= MAX_GRID_CHOICES) combinations *= options.size();
        }
        // Only simultaneous input capacity matters to a grid choice. Larger stock counts may change between
        // crafts without changing this search. New variants, depleted inputs and missing-item mode remain in the key.
        // Retain ordered alternatives and only the quantities this grid can spend. Rebuild after
        // enumeration so a newly eligible variant changes the key. Never share across simulations.
        // Retain only the accepted candidate keys and the quantities this grid can spend.
        // Keeping rejected fuzzy variants out of 'available' ensures unrelated items consumed by other tasks
        // never pollute the selection key or falsely invalidate a suspended ResumableGridSearch.
        var relevant = new AEKey2LongMap.OpenHashMap();
        for (int i = 0; i < inputs.length; i++) {
            for (var option : choices.get(i)) {
                var key = option.what();
                long cap = LongMath.saturatedMultiply(inputs[i].getMultiplier(), option.amount());
                relevant.put(key, Math.min(available.getLong(key), LongMath.saturatedAdd(relevant.getLong(key), cap)));
            }
        }
        available = relevant;
        return new PreparedSelection(inputs, available, choices, combinations,
            new Selection(choices, available, allowMissing, craftableInputs));
    }

    private ResumableGridSearch newGridSearch(PreparedSelection prepared, PlanVersionToken token,
                                              boolean allowMissing, @Nullable List<GenericStack> craftableInputs) {
        var inputs = prepared.inputs();
        var choices = prepared.choices();
        var order = new Integer[inputs.length];
        for (int i = 0; i < order.length; i++) order[i] = i;
        Arrays.sort(order, Comparator.comparingInt(i -> choices.get(i).size()));
        return new ResumableGridSearch(token, prepared.available(), inputs, choices, order, allowMissing,
            craftableInputs, prepared.combinations() > MAX_GRID_CHOICES && pattern instanceof AECraftingPattern,
            canEarlyStopWithoutRemainders(choices), MAX_GRID_CHOICES, stepLimit);
    }

    private @Nullable Object stepPlanningSelectionOnMainThread(CraftingCalculation calc,
                                                               ICraftingInventory inventory,
                                                               boolean allowMissing,
                                                               @Nullable List<GenericStack> craftableInputs,
                                                               long sliceBudgetNanos,
                                                               boolean canPause) {
        var prepared = prepareSelectionOnMainThread(inventory, allowMissing, craftableInputs);
        if (prepared == null) return null;
        var cachedSelection = selections.get(prepared.selection());
        if (cachedSelection instanceof Result result) return result;
        if (cachedSelection instanceof SelectionFailure failure) {
            lastFailure = failure;
            return null;
        }
        var liveToken = PlanVersionToken.of(calc.getNetworkRevision(),
            System.identityHashCode(pattern), hashAvailable(prepared.available()),
            RecipeVersionTracker.currentGeneration());
        var search = this.suspendedPlanningSearches.get(prepared.selection());
        if (search == null) {
            if (!this.suspendedPlanningSearches.isEmpty()) {
                // Relevant stock/options changed while another search was suspended: roll it back cleanly.
                this.planningInvalidationCount++;
                clearSuspendedSearches();
            }
            search = newGridSearch(prepared, liveToken, allowMissing, craftableInputs);
        } else {
            if (!search.versionToken().matches(liveToken)) {
                this.planningInvalidationCount++;
            } else {
                this.planningSliceResumeCount++;
            }
        }
        var stopCheck = new ResumableGridSearch.StopCheck() {
            @Override
            public boolean isCancelled() {
                return calc.isCancelledForSearch();
            }

            @Override
            public boolean isExpired() {
                return calc.isTimeLimitExceeded();
            }
        };
        var outcome = search.resume(liveToken, sliceBudgetNanos, 0, gridEvaluator(), stopCheck);
        this.lastSearchStatus = outcome.status();
        if (outcome.status() == ResumableGridSearch.Status.CALLBACK_ERROR) {
            this.suspendedPlanningSearches.remove(prepared.selection());
            results.clear();
            throw outcome.callbackError();
        }
        if (outcome.status() == ResumableGridSearch.Status.INCOMPLETE) {
            if (canPause && outcome.timeBudgetExceeded() && !search.isHardCapReached()
                && !calc.isCancelledForSearch() && !calc.isTimeLimitExceeded()) {
                this.suspendedPlanningSearches.put(prepared.selection(), search);
                return SLICE_PAUSED;
            }
            this.suspendedPlanningSearches.remove(prepared.selection());
            search.invalidateAndReset(PlanVersionToken.EMPTY, gridEvaluator());
            results.clear();
            throw calc.selectionLimitExceeded();
        }
        this.suspendedPlanningSearches.remove(prepared.selection());
        return finalizeTerminalSelection(prepared, allowMissing, outcome);
    }

    private @Nullable Result stepDispatchSelectionOnMainThread(ICraftingInventory inventory,
                                                               int multiplier,
                                                               DispatchWindow window) {
        var session = window.session;
        var prepared = prepareSelectionOnMainThread(inventory, false, null);
        if (prepared == null) {
            if (session != null) session.clear(pattern);
            return null;
        }
        var cachedSelection = selections.get(prepared.selection());
        if (cachedSelection instanceof Result result) {
            if (session != null) session.clear(pattern);
            return result;
        }
        if (cachedSelection instanceof SelectionFailure failure) {
            lastFailure = failure;
            if (session != null) session.clear(pattern);
            return null;
        }
        var liveToken = PlanVersionToken.of(window.networkRevision,
            System.identityHashCode(pattern), hashAvailable(prepared.available()),
            RecipeVersionTracker.currentGeneration());
        ResumableGridSearch search;
        var existing = session != null ? session.suspended.get(pattern) : null;
        if (existing != null && existing.multiplier == multiplier && existing.selection.equals(prepared.selection())) {
            search = existing.search;
            if (!search.versionToken().matches(liveToken)) {
                session.invalidatedCount++;
            } else {
                session.resumedCount++;
            }
        } else {
            if (existing != null && session != null) {
                session.invalidatedCount++;
                session.clear(pattern);
            }
            search = newGridSearch(prepared, liveToken, false, null);
        }
        long remainingBudget = Math.max(1L, window.deadline - System.nanoTime());
        var stopCheck = new ResumableGridSearch.StopCheck() {
            @Override
            public boolean isCancelled() {
                return false;
            }

            @Override
            public boolean isExpired() {
                return window.expired();
            }
        };
        var outcome = search.resume(liveToken, remainingBudget, 0, gridEvaluator(), stopCheck);
        this.lastSearchStatus = outcome.status();
        if (outcome.status() == ResumableGridSearch.Status.CALLBACK_ERROR) {
            if (session != null) session.clear(pattern);
            results.clear();
            window.deferred = true;
            throw outcome.callbackError();
        }
        if (outcome.status() == ResumableGridSearch.Status.INCOMPLETE) {
            window.deferred = true;
            if (session != null && !search.isHardCapReached()) {
                session.suspended.put(pattern,
                    new DispatchSearchSession.SuspendedEntry(this, search, multiplier, prepared.selection()));
                session.suspendedCount++;
            } else {
                if (session != null) session.clear(pattern);
                search.invalidateAndReset(PlanVersionToken.EMPTY, gridEvaluator());
                results.clear();
            }
            lastFailure = new SelectionFailure(PlayerMessages.CraftingGridSearchLimit, -1, false, prepared.available(),
                outcome.firstRejectedInputs(), (Evaluation) outcome.firstRejectedEvaluation(),
                outcome.completeChoices(), outcome.stockRejections(), 0, 0, 0,
                outcome.timeBudgetExceeded(), outcome.steps());
            return null;
        }
        if (session != null) session.clear(pattern);
        return finalizeTerminalSelection(prepared, false, outcome);
    }

    private Result selectOnMainThread(ICraftingInventory inventory, boolean allowMissing, List<GenericStack> craftableInputs) {
        var prepared = prepareSelectionOnMainThread(inventory, allowMissing, craftableInputs);
        if (prepared == null) return null;
        var cachedSelection = selections.get(prepared.selection());
        if (cachedSelection instanceof Result result) return result;
        if (cachedSelection instanceof SelectionFailure failure) {
            lastFailure = failure;
            return null;
        }
        long budgetNanos = resolveSelectionTimeBudgetNanos();
        var calc = this.ownerCalculation;
        if (calc != null) {
            long calcRem = calc.remainingWallNanos();
            if (calcRem <= 0L || calc.isTimeLimitExceeded()) {
                throw calc.selectionLimitExceeded();
            }
            budgetNanos = budgetNanos > 0L ? Math.min(budgetNanos, calcRem) : calcRem;
        }
        var dispatch = calc == null ? DISPATCH.get() : null;
        long netRev = calc != null ? calc.getNetworkRevision() : (dispatch != null ? dispatch.networkRevision : 0L);
        var liveToken = PlanVersionToken.of(netRev,
            System.identityHashCode(pattern), hashAvailable(prepared.available()),
            RecipeVersionTracker.currentGeneration());
        var search = newGridSearch(prepared, liveToken, allowMissing, craftableInputs);
        var stopCheck = new ResumableGridSearch.StopCheck() {
            @Override
            public boolean isCancelled() {
                return calc != null && calc.isCancelledForSearch();
            }

            @Override
            public boolean isExpired() {
                return (calc != null && calc.isTimeLimitExceeded()) || (dispatch != null && dispatch.expired());
            }
        };
        var outcome = search.resume(liveToken, budgetNanos, 0, gridEvaluator(), stopCheck);
        this.lastSearchStatus = outcome.status();
        if (outcome.status() == ResumableGridSearch.Status.CALLBACK_ERROR) {
            results.clear();
            if (dispatch != null) dispatch.deferred = true;
            throw outcome.callbackError();
        }
        if (outcome.status() == ResumableGridSearch.Status.INCOMPLETE) {
            results.clear();
            if (dispatch != null) dispatch.deferred = true;
            if (calc != null) {
                throw calc.selectionLimitExceeded();
            }
            lastFailure = new SelectionFailure(PlayerMessages.CraftingGridSearchLimit, -1, allowMissing, prepared.available(),
                outcome.firstRejectedInputs(), (Evaluation) outcome.firstRejectedEvaluation(),
                outcome.completeChoices(), outcome.stockRejections(), 0, 0, 0,
                outcome.timeBudgetExceeded(), outcome.steps());
            return null;
        }
        return finalizeTerminalSelection(prepared, allowMissing, outcome);
    }

    private @Nullable Result finalizeTerminalSelection(PreparedSelection prepared, boolean allowMissing,
                                                       ResumableGridSearch.Outcome outcome) {
        if (outcome.status() == ResumableGridSearch.Status.UNSOLVABLE || outcome.bestEvaluation() == null
            || outcome.bestInputs() == null) {
            var rejected = (Evaluation) outcome.firstRejectedEvaluation();
            var reason = rejected == null ? PlayerMessages.CraftingGridInsufficientStock
                : (rejected.assemblyFailure() == null ? PlayerMessages.CraftingGridOutputMismatch
                    : rejected.assemblyFailure().reason());
            lastFailure = new SelectionFailure(reason, -1, allowMissing, prepared.available(),
                outcome.firstRejectedInputs(), rejected, outcome.completeChoices(), outcome.stockRejections(),
                0, 0, 0, outcome.timeBudgetExceeded(), outcome.steps());
            selections.put(prepared.selection(), lastFailure);
            return null;
        }
        var bestEval = (Evaluation) outcome.bestEvaluation();
        var bestInputs = outcome.bestInputs();
        var result = result(bestInputs, bestEval);
        results.put(bestInputs, bestEval);
        selections.put(prepared.selection(), result);
        if (allowMissing && outcome.bestMissing() == 0L) {
            selections.put(new Selection(prepared.choices(), prepared.available(), false, null), result);
        }
        return result;
    }

    private boolean accepts(IPatternDetails.IInput input, AEKey key) {
        var probe = new Validity(input, key);
        var cached = valid.get(probe);
        if (cached != null) return cached;
        boolean accepted;
        try {
            accepted = pattern instanceof AECraftingPattern nativePattern
                ? nativePattern.isInputCandidate(input, key) : input.isValid(key, level);
        } catch (RuntimeException failure) {
            throw new IllegalStateException("Assembler callback failed: stage=validateInput, candidate=" + key.toTag()
                + ", " + describePattern(), failure);
        }
        valid.put(probe, accepted);
        return accepted;
    }

    boolean acceptsReplacement(AEKey seed, AEKey returned) {
        if (CraftingCalculation.isCalculationThread()) {
            return CraftingCalculation.runOnMainThread(() -> acceptsReplacement(seed, returned));
        }
        for (var input : pattern.getInputs()) {
            if (CollectionLoops.anyMatch(input.possibleInputs(), p -> p.what().equals(seed)) && accepts(input, returned))
                return true;
        }
        return false;
    }

    long defaultRemainderAmount(AEKey key) {
        var remainders = defaultRemainders();
        return remainders == null ? 0 : remainders.get(key);
    }

    @Nullable KeyCounter defaultRemainders() {
        if (defaultEvaluated) return defaultEvaluation == null ? null : defaultEvaluation.returned;
        if (CraftingCalculation.isCalculationThread()) {
            return CraftingCalculation.runOnMainThread(this::defaultRemainders);
        }
        var inputs = pattern.getInputs();
        var selected = new ObjectArrayList<List<GenericStack>>(inputs.length);
        for (var input : inputs) {
            var possible = input.possibleInputs();
            if (possible.length == 0) {
                defaultEvaluated = true;
                return null;
            }
            var bag = new ObjectArrayList<GenericStack>(1);
            bag.add(new GenericStack(possible[0].what(),
                KeyAmounts.multiply(possible[0].what(), possible[0].amount(), input.getMultiplier())));
            selected.add(bag);
        }
        defaultEvaluation = evaluate(selected);
        defaultEvaluated = true;
        return defaultEvaluation.returned;
    }

    boolean hasFixedResultWithoutRemainders() {
        if (CraftingCalculation.isCalculationThread() && pattern.getClass() != AECraftingPattern.class) {
            return CraftingCalculation.runOnMainThread(this::hasFixedResultWithoutRemainders);
        }
        for (var input : pattern.getInputs()) {
            if (input.possibleInputs().length > 1) return false;
        }
        return hasValidDefaultWithoutRemainders();
    }

    boolean hasValidDefaultWithoutRemainders() {
        var returned = defaultRemainders();
        return returned != null && returned.isEmpty();
    }

    private Evaluation evaluate(List<List<GenericStack>> inputs) {
        var cached = results.get(inputs);
        if (cached != null) return cached;
        if (scratch == null) scratch = new Grid(inputs.size());
        var evaluated = evaluateUncached(inputs, scratch);
        results.put(inputs, evaluated);
        return evaluated;
    }

    private Evaluation evaluateUncached(List<List<GenericStack>> inputs, Grid scratch) {
        // The adapter may consume its input table or write only occupied grid slots. Reset both before reuse.
        // No scratch counter or ItemStack is retained in an evaluation or a selected result.
        scratch.fill(inputs);
        var grid = scratch.inventory;
        String stage = "fillCraftingGrid";
        try {
            pattern.fillCraftingGrid(scratch.table, grid::setInventorySlotContents);
            stage = "assemble";
            assemblyFailure = null;
            // Subclasses may override assemble; their callback must keep its original virtual dispatch.
            var actual = GenericStack.fromItemStack(pattern.getClass() == AECraftingPattern.class
                ? ((AECraftingPattern) pattern).assemble(grid, level, assemblyDiagnostics) : pattern.assemble(grid, level));
            if (!pattern.getPrimaryOutput().equals(actual)) {
                var observedGrid = assemblyFailure == null ? new GenericStack[grid.getSizeInventory()] : assemblyFailure.grid();
                if (assemblyFailure == null)
                    for (int slot = 0, size = observedGrid.length; slot < size; slot++)
                        observedGrid[slot] = GenericStack.fromItemStack(grid.getStackInSlot(slot));
                return new Evaluation(null, 0, assemblyFailure == null ? actual : assemblyFailure.actualOutput(),
                    observedGrid, assemblyFailure);
            }
            stage = "getRemainingItems";
            var returns = KeyCounter.checked();
            for (var remaining : pattern.getRemainingItems(grid)) {
                var stack = GenericStack.fromItemStack(remaining);
                if (stack != null) returns.add(stack.what(), stack.amount());
            }
            long reusable = 0;
            stage = "validateRemainder";
            for (var returned : returns) {
                for (var input : pattern.getInputs()) {
                    if (accepts(input, returned.getKey())) {
                        reusable = LongMath.saturatedAdd(reusable, returned.getLongValue());
                        break;
                    }
                }
            }
            return new Evaluation(returns, reusable, null, null, null);
        } catch (RuntimeException failure) {
            throw new IllegalStateException("Assembler callback failed: stage=" + stage + ", " + describePattern()
                + ", selectedInputs=" + describeInputs(inputs), failure);
        }
    }

    CraftBranchFailure selectionFailure(AEKey what, long amount, String stage) {
        var failure = java.util.Objects.requireNonNull(lastFailure, "select must fail before reporting its failure");
        var reported = CraftBranchFailure.diagnosed(what, amount, failure.reason(),
            "stage=" + stage + ", " + describePattern() + ", " + failure.describe());
        if (failure.rejected() != null && failure.rejected().assemblyFailure() != null) {
            var cause = failure.rejected().assemblyFailure().cause();
            if (cause != null) reported.initCause(cause);
        }
        return reported;
    }

    String describePattern() {
        if (CraftingCalculation.isCalculationThread() && pattern.getClass() != AECraftingPattern.class) {
            return CraftingCalculation.runOnMainThread(this::describePattern);
        }
        var detail = new StringBuilder("patternClass=").append(pattern.getClass().getName())
            .append(", definition=").append(pattern.getDefinition().toTag())
            .append(", expectedOutput=").append(describeStack(pattern.getPrimaryOutput())).append(", declaredInputs=[");
        var inputs = pattern.getInputs();
        for (int slot = 0, size = inputs.length; slot < size; slot++) {
            detail.append(slot).append(" multiplier=").append(inputs[slot].getMultiplier()).append(" options=[");
            for (var option : inputs[slot].possibleInputs()) detail.append(describeStack(option)).append(';');
            detail.append("];");
        }
        return detail.append(']').toString();
    }

    private static String describeStack(@Nullable GenericStack stack) {
        return stack == null ? "EMPTY" : stack.what().toTag() + " x " + stack.amount();
    }

    private static String describeInputs(List<List<GenericStack>> inputs) {
        var result = new StringBuilder("[");
        int[] slot = {0};
        CollectionLoops.forEach(inputs, bag -> {
            result.append(" slot ").append(slot[0]++).append('=');
            CollectionLoops.forEach(bag, stack -> result.append(describeStack(stack)).append(';'));
        });
        return result.append(']').toString();
    }

    private record SelectionFailure(PlayerMessages reason, int slot, boolean allowMissing, AEKey2LongMap available,
                                    @Nullable List<List<GenericStack>> rejectedInputs, @Nullable Evaluation rejected,
                                    int evaluatedGrids, long stockRejections, int templatesSeen, int understockedTemplates,
                                    int invalidTemplates, boolean timeBudgetExceeded, int steps) implements SelectionOutcome {
        String describe() {
            var detail = new StringBuilder("allowMissing=").append(allowMissing).append(", inputSlot=").append(slot)
                .append(", evaluatedGrids=").append(evaluatedGrids).append(", gridLimit=").append(MAX_GRID_CHOICES)
                .append(", searchSteps=").append(steps)
                .append(", timeBudgetExceeded=").append(timeBudgetExceeded)
                .append(", stockRejectedBranches=").append(stockRejections).append(", observedStock=[");
            available.forEachEntry((key, amount) -> detail.append(key.toTag()).append('=').append(amount).append(';'));
            detail.append(']');
            if (slot >= 0) detail.append(", templatesSeen=").append(templatesSeen)
                .append(", understockedTemplates=").append(understockedTemplates)
                .append(", invalidTemplates=").append(invalidTemplates);
            if (rejected != null) {
                detail.append(", firstRejectedInputs=").append(describeInputs(rejectedInputs))
                    .append(", actualOutput=").append(describeStack(rejected.actualOutput()))
                    .append(", observedGrid=[");
                var grid = rejected.observedGrid();
                for (int i = 0, size = grid.length; i < size; i++)
                    detail.append(i).append('=').append(describeStack(grid[i])).append(';');
                detail.append(']');
                var nativeFailure = rejected.assemblyFailure();
                if (nativeFailure != null) detail.append(", nativeRejection=").append(nativeFailure.reason().getTranslationKey())
                    .append(", recipeId=").append(nativeFailure.recipeId()).append(", recipeClass=").append(nativeFailure.recipeClass())
                    .append(", gridWidth=").append(nativeFailure.width()).append(", gridHeight=").append(nativeFailure.height());
            }
            return detail.toString();
        }
    }

    private Result result(List<List<GenericStack>> inputs, Evaluation evaluated) {
        // Only the selected grid needs full material accounting. Candidate evaluations retain their returns alone.
        var consumed = KeyCounter.checked();
        for (var bag : inputs) {
            for (var stack : bag) consumed.add(stack.what(), stack.amount());
        }
        var output = KeyCounter.checked();
        output.addAll(evaluated.returned);
        for (var stack : pattern.getOutputs()) output.add(stack.what(), stack.amount());
        return new Result(inputs, consumed, evaluated.returned, output);
    }

    /**
     * Required stock before this same complete grid can execute a sequential batch.
     */
    long required(Result result, AEKey key, long crafts) {
        if (result.returned.isEmpty()) {
            long in = result.consumed.get(key);
            return KeyAmounts.add(key, in, KeyAmounts.multiply(key, Math.max(0, in - result.output.get(key)), crafts - 1));
        }
        if (CraftingCalculation.isCalculationThread()) {
            return CraftingCalculation.runOnMainThread(() -> required(result, key, crafts));
        }
        long in = result.consumed.get(key);
        for (var input : pattern.getInputs()) {
            if (CollectionLoops.noneMatch(input.possibleInputs(), p -> p.what().getPrimaryKey() == key.getPrimaryKey()))
                continue;
            for (var returned : result.returned) {
                if (!returned.getKey().equals(key) && (accepts(input, returned.getKey())
                    || returned.getKey().getPrimaryKey() == key.getPrimaryKey())) return in;
            }
        }
        return KeyAmounts.add(key, in, KeyAmounts.multiply(key, Math.max(0, in - result.output.get(key)), crafts - 1));
    }

    // Borrowed, read-only material accounts. The simulator never changes a published result.
    record Result(List<List<GenericStack>> inputs, KeyCounter consumed, KeyCounter returned, KeyCounter output)
        implements SelectionOutcome {
        long batchSize(ICraftingInventory inventory, long limit) {
            for (var entry : consumed) {
                long held = inventory.extract(entry.getKey(), Long.MAX_VALUE, Actionable.SIMULATE);
                if (held < entry.getLongValue()) return 0;
                long loss = entry.getLongValue() - output.get(entry.getKey());
                if (loss > 0) limit = Math.min(limit, (held - entry.getLongValue()) / loss + 1);
            }
            return limit;
        }
    }

    private record Validity(IPatternDetails.IInput input, AEKey key) {
    }

    private record Evaluation(@Nullable KeyCounter returned, long reusable, @Nullable GenericStack actualOutput,
                              GenericStack @Nullable [] observedGrid, @Nullable AECraftingPattern.AssemblyFailure assemblyFailure) {
    }

    private static final class Grid {
        private final KeyCounter[] table;
        private final InventoryCrafting inventory = new InventoryCrafting(ContainerConstants.EMPTY_CONTAINER, 3, 3);

        private Grid(int inputs) {
            table = new KeyCounter[inputs];
            Arrays.setAll(table, i -> KeyCounter.checked());
        }

        private void fill(List<List<GenericStack>> inputs) {
            inventory.clear();
            for (int i = 0; i < table.length; i++) {
                table[i].clear();
                for (var stack : inputs.get(i)) table[i].add(stack.what(), stack.amount());
            }
        }
    }

    private record Selection(List<List<GenericStack>> choices, AEKey2LongMap available, boolean allowMissing,
                             @Nullable List<GenericStack> craftableInputs) {
    }

    private sealed interface SelectionOutcome permits Result, SelectionFailure {
    }
}
