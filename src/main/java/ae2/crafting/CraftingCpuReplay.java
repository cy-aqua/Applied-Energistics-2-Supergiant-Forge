package ae2.crafting;

import ae2.api.config.Actionable;
import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.crafting.ICraftingPlan;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.AmountOverflowException;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyAmounts;
import ae2.api.stacks.KeyCounter;
import ae2.core.localization.PlayerMessages;
import ae2.crafting.inv.ICraftingInventory;
import ae2.crafting.pattern.AECraftingPattern;
import ae2.helpers.patternprovider.PseudoPatternDetails;
import ae2.util.CollectionLoops;

import com.google.common.math.LongMath;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMaps;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import it.unimi.dsi.fastutil.objects.Reference2IntMap;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.ObjLongConsumer;
import java.util.function.Supplier;

/**
 * Replays a plan the way a crafting CPU runs it. The CPU starts with the used, emitted and missing items of the plan
 * and visits its tasks in turn, in the order of {@link ae2.crafting.execution.ExecutingCraftingJob#tasks}, pushing one
 * craft per visit whose inputs it holds, see {@link ae2.crafting.execution.CraftingCpuLogic}. Like
 * {@link ae2.crafting.execution.CraftingCpuHelper#extractPatternInputs}, an input takes its possible stacks, and the keys
 * of their fuzzy groups the input accepts, in order until it has enough.
 */
final class CraftingCpuReplay {
    private static final int MAX_PASSES = 1_000_000;
    private static final int WINDOW_SIZE = 64;
    private static final int MAX_SHORTAGE_ATTEMPTS = 1024;

    private final World level;
    private final CraftingCalculation calculation;
    private final AEKey2LongMap inventory = new AEKey2LongMap.CheckedOpenHashMap();
    // Capture the CPU map's final order once. Repeated passes only need the remaining tasks in that order.
    private final ObjectArrayList<Task> tasks;
    // Task storage only shrinks after construction, so its backing array remains stable.
    private final Object[] taskElements;
    private final Task[] indexedTasks;
    private final Reference2IntOpenHashMap<IPatternDetails> patternIds = new Reference2IntOpenHashMap<>();
    private final WindowGroup[] windowTaskGroups;
    private final WindowCounts.Builder countScratch;
    private final Reference2ObjectOpenHashMap<IPatternDetails.IInput, ObjectArrayList<GenericStack>> candidates =
        new Reference2ObjectOpenHashMap<>();
    private final CraftingSeedReservations seeds;
    private final Map<IPatternDetails, KeyCounter> remainderAllocations = new Object2ObjectOpenHashMap<>();
    // Every key the replay can hold, by fuzzy group, and the candidates of each input among them
    private final Object2ObjectOpenHashMap<Object, ObjectArrayList<AEKey>> keysByGroup = new Object2ObjectOpenHashMap<>();
    private final KeyCounter required = KeyCounter.checked();
    private final KeyCounter passRequired = KeyCounter.checked();
    private final List<CraftingDispatchOrder.Batch> dispatchOrder = new ObjectArrayList<>();
    private final ObjectArrayList<ReplayPass> recentPasses = new ObjectArrayList<>();
    private int activeWindowTasks;
    private final ObjectArrayList<CraftingDispatchOrder.Step> groupSteps = new ObjectArrayList<>();
    private int nextPassId;
    private final CraftingFlow.Index flowIndex = new CraftingFlow.Index();
    private final CraftingFlow.Builder flowScratch = new CraftingFlow.Builder(flowIndex);
    private final Map<IPatternDetails, Task> allTasks;
    private AEKey2LongMap passDelta;
    @SuppressWarnings("MismatchedQueryAndUpdateOfCollection")
    private AEKey2LongMap passTaken;
    // A Taken value is consumed before the next takeOnce call. Reuse its maps across replay passes.
    private AEKey2LongMap takenKeys;
    private AEKey2LongMap takenContainers;
    private Taken taken;
    private AEKey2LongMap passReserve;
    private AEKey2LongMap batchDelta;
    private Object2ObjectOpenHashMap<IPatternDetails, KeyCounter> inputAllocations;
    private boolean independentCycleBatches;
    private AEKey2LongMap initialInventory;
    private boolean passLimitReached;
    private int maximumPasses = MAX_PASSES;
    private boolean staticComponent;
    private ObjectArrayList<CraftingDispatchOrder.Step> passOrder;
    private boolean recordDispatchOrder;
    private boolean completed;
    private boolean conservative;
    private boolean exactCertificate = true;
    private Object2ObjectMap<ObjectOpenHashSet<IPatternDetails>, WindowGroup> windowComponents = new Object2ObjectOpenHashMap<>();
    private @Nullable ObjectOpenHashSet<AEKey> contestedKeys;
    private @Nullable ObjectOpenHashSet<AEKey> substitutedKeys;
    private @Nullable ObjectOpenHashSet<AEKey> nonPrimarySubstitutedKeys;
    private @Nullable ObjectOpenHashSet<Object> contestedFuzzyGroups;
    private @Nullable Object2IntOpenHashMap<AEKey> consumerCounts;
    private @Nullable ObjectOpenHashSet<AEKey> producedKeys;
    private @Nullable ObjectOpenHashSet<AEKey> dynamicConsumedKeys;
    private @Nullable Object2ObjectOpenHashMap<AEKey, ObjectArrayList<Task>> cyclicConsumersByKey;
    private @Nullable Object2ObjectOpenHashMap<AEKey, ObjectArrayList<Task>> substitutingConsumersByKey;
    private @Nullable ObjectOpenHashSet<AEKey> upstreamOfCycleOrSubKeys;
    private @Nullable Object2IntOpenHashMap<AEKey> substitutingConsumerCounts;
    private @Nullable AEKey2LongMap remainingExactDemand;
    private @Nullable AEKey2LongMap allExactDemand;
    private boolean useHeuristicProtection;
    private boolean recordRequiredStockMode;
    private boolean hasAnySubstituting;
    private int keysByGroupVersion;
    private int initialKeysByGroupVersion;
    private @Nullable CraftingReplayWakeups wakeups;
    private @Nullable ObjectArrayList<ZeroNetCycleHelper.PairSpec> zeroNetPairs;

    // Identity matters: neither a single template nor a third-party equality implementation proves safety.
    private final Set<IPatternDetails.IInput> exactInputs = new ReferenceOpenHashSet<>();

    static <T> T read(IPatternDetails pattern, Supplier<T> getter) {
        return CraftingCalculation.readPatternDescriptor(pattern, getter);
    }

    static IPatternDetails.IInput[] replayInputs(IPatternDetails pattern) {
        return CraftingCalculation.patternInputs(pattern);
    }

    private CraftingCpuReplay(CraftingCalculation calculation, ICraftingPlan plan, KeyCounter extra) {
        this.calculation = calculation;
        this.level = calculation.getLevel();
        ObjLongConsumer<AEKey> addToInventory = this.inventory::addTo;
        plan.usedItems().forEach(addToInventory);
        plan.emittedItems().forEach(addToInventory);
        plan.missingItems().forEach(addToInventory);
        extra.forEach(addToInventory);
        // Keep the same default capacity and insertion sequence as ExecutingCraftingJob.tasks.
        var taskMap = new Object2ObjectOpenHashMap<IPatternDetails, Task>();
        for (var iterator = Object2LongMaps.fastIterator(plan.patternTimes()); iterator.hasNext(); ) {
            var entry = iterator.next();
            taskMap.put(entry.getKey(), new Task(entry.getKey(), entry.getLongValue()));
        }
        this.allTasks = taskMap;
        this.tasks = new ObjectArrayList<>(taskMap.values());
        this.taskElements = this.tasks.elements();
        this.indexedTasks = this.tasks.toArray(Task[]::new);
        this.patternIds.defaultReturnValue(-1);
        for (int i = 0; i < this.indexedTasks.length; i++) {
            this.indexedTasks[i].id = i;
            this.patternIds.put(this.indexedTasks[i].pattern, i);
        }
        this.windowTaskGroups = new WindowGroup[this.indexedTasks.length];
        this.countScratch = new WindowCounts.Builder(this.indexedTasks.length);
        this.seeds = new CraftingSeedReservations(taskMap.keySet(), pattern -> taskMap.get(pattern).remaining);
        for (var key : this.inventory.keySet()) {
            index(key);
        }
        ObjectArrayList<IPatternDetails.IInput> remainderInputs = null;
        ObjectArrayList<AEKey> remainderKeys = null;
        boolean batchRemainders = CraftingCalculation.isCalculationThread();
        for (int i = 0, iLimit = this.tasks.size(); i < iLimit; i++) {
            var task = ((Task) this.taskElements[i]);
            for (int outputIndex = 0, outputIndexLimit = task.outputCount; outputIndex < outputIndexLimit; outputIndex++) {
                var output = ((GenericStack) task.outputs[outputIndex]);
                index(output.what());
            }
            boolean deferNonDefault = batchRemainders && task.pattern instanceof IAssemblerPattern assembler
                && read(assembler, assembler::canSubstitute);
            for (var input : task.inputs) {
                if (!(task.pattern instanceof IAssemblerPattern)
                    || task.pattern.getClass() == AECraftingPattern.class
                        && ((AECraftingPattern) task.pattern).exactCandidate(input) != null) {
                    this.exactInputs.add(input);
                }
                var possibleInputs = input.possibleInputs();
                for (int p = 0; p < possibleInputs.length; p++) {
                    var possible = possibleInputs[p];
                    index(possible.what());
                    if (deferNonDefault && p > 0) {
                        if (remainderInputs == null) {
                            remainderInputs = new ObjectArrayList<>();
                            remainderKeys = new ObjectArrayList<>();
                        }
                        remainderInputs.add(input);
                        remainderKeys.add(possible.what());
                    } else {
                        var container = input.getRemainingKey(possible.what());
                        if (container != null) {
                            index(container);
                        }
                    }
                }
            }
        }
        if (remainderInputs != null) {
            var inputsBatch = remainderInputs;
            var keysBatch = remainderKeys;
            var foundContainers = CraftingCalculation.runOnMainThread(() -> {
                ObjectArrayList<AEKey> containers = null;
                for (int i = 0, n = inputsBatch.size(); i < n; i++) {
                    var container = inputsBatch.get(i).getRemainingKey(keysBatch.get(i));
                    if (container != null) {
                        if (containers == null) containers = new ObjectArrayList<>();
                        containers.add(container);
                    }
                }
                return containers;
            });
            if (foundContainers != null) {
                for (int i = 0, n = foundContainers.size(); i < n; i++) {
                    index(foundContainers.get(i));
                }
            }
        }
        this.recordDispatchOrder = needsDispatchOrder(plan.finalOutput().what());
    }

    /**
     * Joint shared-inventory substitution solver with heuristic upstream exact-demand protection and
     * guaranteed stall-fallback. Used to derive conflict-free concrete {@link AllocationPlan} bindings
     * without weakening {@link #runs(ICraftingPlan, CraftingCalculation)}'s faithful CPU-order verification.
     */
    static @Nullable AllocationPlan planJointAllocation(ICraftingPlan plan, CraftingCalculation calculation)
        throws InterruptedException {
        calculation.handlePausing();
        var replay = new CraftingCpuReplay(calculation, plan, KeyCounter.checked());
        replay.recordDispatchOrder = false;
        replay.useHeuristicProtection = true;
        replay.completed = replay.run(false);
        if (!replay.completed || !replay.coversOutput(plan)) {
            return null;
        }
        if (plan instanceof CraftingPlan concrete) {
            replay.recordAllocations(concrete);
            return concrete.allocationPlan();
        }
        return AllocationPlan.EMPTY;
    }

    /**
     * Populates a lightweight {@link AllocationPlan} for proven fast-path native acyclic plans that bypass
     * iterative CPU replay, ensuring every completed plan carries a real {@link PlanVersionToken} and
     * {@link RecipeTransition}-classified fixed steps.
     */
    static void recordFastPathAllocationPlan(CraftingPlan plan, CraftingCalculation calculation) {
        if (!plan.allocationPlan().isEmpty()) {
            return;
        }
        long netRev = calculation.getNetworkRevision();
        long planRecipeVersion = RecipeVersionTracker.versionForPlan(plan.patternTimes());
        var token = PlanVersionToken.forPlan(plan.patternTimes(), plan.usedItems(), netRev, planRecipeVersion);
        var builder = AllocationPlan.builder(token);
        int regionId = 0;
        for (var it = Object2LongMaps.fastIterator(plan.patternTimes()); it.hasNext(); ) {
            var entry = it.next();
            var pattern = entry.getKey();
            long total = entry.getLongValue();
            if (total <= 0L) continue;
            var transition = RecipeTransition.describe(pattern, null, true, netRev,
                RecipeVersionTracker.versionForPattern(pattern));
            var kind = transition.canBatch() ? AllocationPlan.RegionKind.FIXED_ACYCLIC
                : AllocationPlan.RegionKind.DYNAMIC_SIMULATED;
            var inputs = replayInputs(pattern);
            var slots = new ObjectArrayList<List<GenericStack>>(inputs.length);
            var consumed = new KeyCounter();
            for (var input : inputs) {
                var possible = input.possibleInputs();
                if (possible.length == 0) {
                    slots.add(List.of());
                } else {
                    var first = possible[0];
                    long perCraft = LongMath.saturatedMultiply(first.amount(), input.getMultiplier());
                    slots.add(List.of(new GenericStack(first.what(), perCraft)));
                    addCounterSaturated(consumed, first.what(), perCraft, total);
                }
            }
            var produced = new KeyCounter();
            for (var out : read(pattern, pattern::getOutputs)) {
                addCounterSaturated(produced, out.what(), out.amount(), total);
            }
            var regionDelta = new AEKey2LongMap.OpenHashMap();
            consumed.forEach((k, amt) -> regionDelta.addTo(k, -amt));
            produced.forEach(regionDelta::addTo);
            var regionReq = KeyCounter.checked();
            for (var dit = Object2LongMaps.fastIterator(regionDelta); dit.hasNext(); ) {
                var de = dit.next();
                if (de.getLongValue() < 0L) {
                    regionReq.add(de.getKey(), -de.getLongValue());
                }
            }
            builder.addStep(new AllocationPlan.BoundStep(pattern, total, slots, consumed, produced,
                KeyCounter.checked(), kind));
            builder.addRegion(new AllocationPlan.RegionSummary(regionId++, kind, List.of(pattern),
                regionReq, regionDelta, kind == AllocationPlan.RegionKind.FIXED_ACYCLIC ? total : 1L));
        }
        plan.usedItems().forEach(builder::addRequiredStock);
        plan.recordAllocationPlan(builder.build());
    }

    private static void addCounterSaturated(KeyCounter target, AEKey key, long perCraft, long crafts) {
        if (perCraft <= 0L || crafts <= 0L) return;
        long add = LongMath.saturatedMultiply(perCraft, crafts);
        target.set(key, LongMath.saturatedAdd(target.get(key), add));
    }

    private boolean hasAnySubstitutingTask() {
        for (int i = 0, n = this.tasks.size(); i < n; i++) {
            if (((Task) this.taskElements[i]).substituting) return true;
        }
        return false;
    }

    /**
     * @return whether the CPU runs every craft of the plan and ends up with the requested output
     */
    static boolean runs(ICraftingPlan plan, CraftingCalculation calculation) throws InterruptedException {
        var prof = CraftingReplayProfile.current();
        long start = prof != null ? System.nanoTime() : 0L;
        if (prof != null) prof.replayRunsCalls.incrementAndGet();
        try {
            return runsInternal(plan, calculation, prof);
        } finally {
            if (prof != null) prof.replayNanos.addAndGet(System.nanoTime() - start);
        }
    }

    private static boolean runsInternal(ICraftingPlan plan, CraftingCalculation calculation,
                                        @Nullable CraftingReplayProfile.Session prof) throws InterruptedException {
        calculation.handlePausing();
        var deficits = materialDeficits(plan);
        if (deficits != null && !deficits.isEmpty()) return false;
        var order = CraftingDispatchOrder.forPlan(plan);
        if (!order.isEmpty()) return CraftingOrderReplay.requiredStock(plan, order, calculation) != null;
        var cache = calculation.executionCache();
        if (cache != null && plan instanceof CraftingPlan concrete && cache.apply(concrete, calculation)) return true;
        var replay = new CraftingCpuReplay(calculation, plan, KeyCounter.checked());
        if (replay.orderFree()) {
            if (prof != null) prof.replayOrderFreeHits.incrementAndGet();
            if (!replay.balances(plan)) return false;
            replay.recordAllocations(plan);
            return true;
        }
        replay = execute(plan, calculation, KeyCounter.checked(), false);
        boolean runs = replay.completed && replay.coversOutput(plan);
        if (!runs && replay.hasAnySubstitutingTask()) {
            var joint = new CraftingCpuReplay(calculation, plan, KeyCounter.checked());
            joint.recordDispatchOrder = true;
            joint.useHeuristicProtection = true;
            joint.completed = joint.run(false);
            if (joint.completed && joint.coversOutput(plan) && !joint.dispatchOrder.isEmpty()
                && CraftingOrderReplay.requiredStock(plan, joint.dispatchOrder, calculation) != null) {
                joint.exactCertificate = true;
                replay = joint;
                runs = true;
            }
        }
        if (runs) {
            replay.recordAllocations(plan);
            if (cache != null && plan instanceof CraftingPlan concrete) cache.remember(concrete, calculation);
        }
        return runs;
    }

    /**
     * Initial stock actually needed by the interleaved schedule, or null if the plan does not run.
     */
    static @Nullable KeyCounter requiredStock(ICraftingPlan plan, CraftingCalculation calculation)
        throws InterruptedException {
        calculation.handlePausing();
        var order = CraftingDispatchOrder.forPlan(plan);
        if (!order.isEmpty()) return CraftingOrderReplay.requiredStock(plan, order, calculation);
        var fast = new CraftingCpuReplay(calculation, plan, KeyCounter.checked());
        if (fast.orderFree()) {
            boolean[] needsReplay = new boolean[1];
            var fastRequired = fast.orderFreeRequiredStock(plan, needsReplay);
            if (!needsReplay[0]) {
                if (fastRequired == null) return null;
                fast.initialInventory = new AEKey2LongMap.CheckedOpenHashMap();
                fast.recordAllocations(plan);
                return fastRequired;
            }
        }
        var replay = execute(plan, calculation, KeyCounter.checked(), true);
        if (!replay.completed || !replay.coversOutput(plan)) return null;
        replay.recordAllocations(plan);
        return replay.required;
    }

    /**
     * Native graph balance proves material feasibility, but fixed assembler recipes still need their callbacks.
     */
    static boolean validatesNativeRecipes(ICraftingPlan plan, CraftingCalculation calculation) throws InterruptedException {
        for (var pattern : plan.patternTimes().keySet()) {
            // A secondary output can close a resource cycle absent from the primary-output graph.
            if (read(pattern, pattern::getOutputs).size() != 1) return false;
            if (pattern instanceof IAssemblerPattern assembler) {
                calculation.handlePausing();
                if (!calculation.assemblerSimulation(assembler).hasFixedResultWithoutRemainders()) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * The items the CPU would have to be given on top of the plan to run it, found by running the plan and, whenever
     * no craft can run, adding everything the stuck crafts lack. Failure to validate reports the specific reason.
     */
    static KeyCounter lacking(ICraftingPlan plan, CraftingCalculation calculation) throws InterruptedException {
        var extra = KeyCounter.checked();
        var fast = new CraftingCpuReplay(calculation, plan, KeyCounter.checked());
        if (fast.orderFree()) {
            var exactDeficits = fast.orderFreeLacking(plan);
            if (exactDeficits != null) {
                if (exactDeficits.isEmpty()) {
                    fast.recordAllocations(plan);
                    return exactDeficits;
                }
                if (!fast.hasAnySubstitutingAssembler()) {
                    fast.recordAllocations(plan);
                    return exactDeficits;
                }
                extra.addAll(exactDeficits);
            }
        }
        if (extra.isEmpty()) {
            var deficits = optimisticMaterialDeficits(plan, calculation);
            if (deficits != null) extra.addAll(deficits);
        }
        for (int attempt = 0; attempt < MAX_SHORTAGE_ATTEMPTS; attempt++) {
            calculation.handlePausing();
            var replay = execute(plan, calculation, extra, false);
            if (replay.completed) {
                var output = plan.finalOutput();
                long shortOfOutput = output.amount() - replay.inventory.getLong(output.what());
                if (shortOfOutput <= 0) {
                    replay.recordAllocations(plan);
                    return extra;
                }
                // Crafts may take some of the output given to them as well, so check again
                extra.add(output.what(), shortOfOutput);
                continue;
            }
            if (replay.passLimitReached) {
                throw CraftingCalculationFailure.withDetails(PlayerMessages.CraftingReplayLimit,
                    plan.finalOutput().what().getDisplayName().createCopy(), Long.toString(plan.finalOutput().amount()),
                    Integer.toString(MAX_PASSES));
            }
            var shortages = replay.shortages();
            if (shortages.isEmpty()) {
                var pending = CollectionLoops.findFirst(replay.tasks, task -> task.remaining > 0).orElseThrow();
                throw CraftingCalculationFailure.withDetails(PlayerMessages.CraftingRecipeStalled,
                    plan.finalOutput().what().getDisplayName().createCopy(), Long.toString(plan.finalOutput().amount()),
                    read(pending.pattern, pending.pattern::getPrimaryOutput).what().getDisplayName().createCopy(), Long.toString(pending.remaining));
            }
            extra.addAll(shortages);
        }
        throw CraftingCalculationFailure.withDetails(PlayerMessages.CraftingShortageResolutionLimit,
            plan.finalOutput().what().getDisplayName().createCopy(), Long.toString(plan.finalOutput().amount()),
            Integer.toString(MAX_SHORTAGE_ATTEMPTS));
    }

    private boolean hasAnySubstitutingAssembler() {
        for (int i = 0, n = this.tasks.size(); i < n; i++) {
            var pattern = ((Task) this.taskElements[i]).pattern;
            if (pattern instanceof IAssemblerPattern assembler
                && (read(assembler, assembler::canSubstitute) || read(assembler, assembler::canSubstituteFluids))) {
                return true;
            }
        }
        return false;
    }

    private @Nullable KeyCounter orderFreeLacking(ICraftingPlan plan) {
        var balance = new MaterialBalance(this.tasks.size() + this.inventory.size());
        this.inventory.forEachEntry(balance::supply);
        for (int i = 0, iLimit = this.tasks.size(); i < iLimit; i++) {
            var task = (Task) this.taskElements[i];
            long times = task.remaining;
            if (times <= 0L) continue;
            for (var input : task.inputs) {
                var possible = input.possibleInputs();
                if (possible.length == 0) continue;
                var first = possible[0];
                balance.add(first.what(), first.amount(), input.getMultiplier(), -times);
            }
            for (int o = 0, oLimit = task.outputCount; o < oLimit; o++) {
                var output = (GenericStack) task.outputs[o];
                balance.add(output.what(), output.amount(), 1L, times);
            }
        }
        var finalOutput = plan.finalOutput();
        balance.add(finalOutput.what(), finalOutput.amount(), 1L, -1L);
        return balance.deficits();
    }

    /**
     * Optimistic material-balance lower bound for {@link #lacking(ICraftingPlan, CraftingCalculation)},
     * extending {@link #materialDeficits(ICraftingPlan, KeyCounter)} to cover native {@link AECraftingPattern}s
     * without ever overestimating deficits on substituting slots or foreign dynamic patterns.
     */
    private static @Nullable KeyCounter optimisticMaterialDeficits(ICraftingPlan plan, CraftingCalculation calculation) {
        var balance = new MaterialBalance(plan.patternTimes().size() + plan.usedItems().size());
        plan.usedItems().forEach(balance::supply);
        plan.missingItems().forEach(balance::supply);
        plan.emittedItems().forEach(balance::supply);
        for (var iterator = Object2LongMaps.fastIterator(plan.patternTimes()); iterator.hasNext(); ) {
            var entry = iterator.next();
            var pattern = entry.getKey();
            long times = entry.getLongValue();
            if (times <= 0L) continue;
            if (PseudoPatternDetails.isPseudo(pattern)) return null;
            if (pattern instanceof IAssemblerPattern) {
                if (pattern.getClass() != AECraftingPattern.class) return null;
                var nativePattern = (AECraftingPattern) pattern;
                if (nativePattern.canSubstituteFluids() && nativePattern.hasFluidSubstitutedInput()) return null;
                var remainders = calculation.assemblerSimulation(nativePattern).defaultRemainders();
                if (remainders == null) return null;
                if (!nativePattern.canSubstitute()) {
                    for (var input : replayInputs(pattern)) {
                        var options = input.possibleInputs();
                        if (options.length != 1) return null;
                        var first = options[0];
                        balance.add(first.what(), first.amount(), input.getMultiplier(), -times);
                    }
                    for (var rem : remainders) {
                        balance.add(rem.getKey(), rem.getLongValue(), 1L, times);
                    }
                } else {
                    if (!remainders.isEmpty() || !nativePattern.hasStandardIngredientMatching()) return null;
                    // Substituting slots may consume alternatives; omit their inputs to preserve a strict lower bound.
                }
                CollectionLoops.forEach(read(pattern, pattern::getOutputs),
                    output -> balance.add(output.what(), output.amount(), 1L, times));
                continue;
            }
            for (var input : replayInputs(pattern)) {
                var options = input.possibleInputs();
                long multiplier = input.getMultiplier();
                if (options.length != 1) {
                    var possibleReturns = new ObjectOpenHashSet<AEKey>();
                    for (var option : options) {
                        var returned = input.getRemainingKey(option.what());
                        if (returned != null && possibleReturns.add(returned)) balance.add(returned, 1, multiplier, times);
                    }
                    continue;
                }
                var first = options[0];
                balance.add(first.what(), first.amount(), multiplier, -times);
                var remaining = input.getRemainingKey(first.what());
                if (remaining != null) balance.add(remaining, 1, multiplier, times);
            }
            CollectionLoops.forEach(read(pattern, pattern::getOutputs),
                output -> balance.add(output.what(), output.amount(), 1L, times));
        }
        balance.add(plan.finalOutput().what(), plan.finalOutput().amount(), 1L, -1L);
        return balance.deficits();
    }

    static @Nullable KeyCounter materialDeficits(ICraftingPlan plan) {
        return materialDeficits(plan, plan.missingItems());
    }

    /** Optimistic balance for a fixed task list, allowing at most the indicated missing supplies. */
    static @Nullable KeyCounter materialDeficits(ICraftingPlan plan, KeyCounter missing) {
        var balance = new MaterialBalance(plan.patternTimes().size() + plan.usedItems().size());
        plan.usedItems().forEach(balance::supply);
        missing.forEach(balance::supply);
        plan.emittedItems().forEach(balance::supply);
        for (var iterator = Object2LongMaps.fastIterator(plan.patternTimes()); iterator.hasNext(); ) {
            var entry = iterator.next();
            var pattern = entry.getKey();
            if (pattern instanceof IAssemblerPattern || PseudoPatternDetails.isPseudo(pattern)) return null;
            long times = entry.getLongValue();
            for (var input : replayInputs(pattern)) {
                var options = input.possibleInputs();
                long multiplier = input.getMultiplier();
                if (options.length != 1) {
                    // Ignore its consumption for this optimistic bound. Fixed siblings still expose
                    // unavoidable deficits even when another slot accepts substitutes.
                    var possibleReturns = new ObjectOpenHashSet<AEKey>();
                    for (var option : options) {
                        var returned = input.getRemainingKey(option.what());
                        if (returned != null && possibleReturns.add(returned)) balance.add(returned, 1, multiplier, times);
                    }
                    continue;
                }
                var first = options[0];
                balance.add(first.what(), first.amount(), multiplier, -times);
                var remaining = input.getRemainingKey(first.what());
                if (remaining != null) balance.add(remaining, 1, multiplier, times);
            }
            CollectionLoops.forEach(read(pattern, pattern::getOutputs), output -> balance.add(output.what(), output.amount(), 1, times));
        }
        balance.add(plan.finalOutput().what(), plan.finalOutput().amount(), 1, -1);
        return balance.deficits();
    }

    /** Intermediate products and sums may exceed long even when the final balance fits. */
    private static final class MaterialBalance {
        private final AEKey2LongMap balance;
        private Object2ObjectOpenHashMap<AEKey, BigInteger> overflow;

        MaterialBalance(int expected) {
            balance = new AEKey2LongMap.CheckedOpenHashMap(expected);
        }

        void supply(AEKey key, long amount) {
            add(key, amount, 1, 1);
        }

        void add(AEKey key, long amount, long multiplier, long times) {
            try {
                balance.addTo(key, Math.multiplyExact(Math.multiplyExact(amount, multiplier), times));
            } catch (ArithmeticException tooLarge) {
                // Checked addTo leaves the old sum intact. Accumulate only the term that did not fit.
                if (overflow == null) overflow = new Object2ObjectOpenHashMap<>();
                var term = BigInteger.valueOf(amount).multiply(BigInteger.valueOf(multiplier)).multiply(BigInteger.valueOf(times));
                overflow.merge(key, term, BigInteger::add);
            }
        }

        KeyCounter deficits() {
            var result = KeyCounter.checked();
            if (overflow != null) {
                for (var it = Object2ObjectMaps.fastIterator(overflow); it.hasNext(); ) {
                    var entry = it.next();
                    var key = entry.getKey();
                    var net = entry.getValue().add(BigInteger.valueOf(balance.removeLong(key)));
                    if (net.signum() < 0) {
                        if (net.negate().bitLength() > 63) throw new AmountOverflowException(key, net.negate());
                        result.add(key, net.negate().longValue());
                    }
                }
            }
            balance.forEachEntry((key, net) -> {
                if (net < 0) result.add(key, KeyAmounts.subtract(key, 0, net));
            });
            return result;
        }
    }

    private static void addEncodedInputs(Task task, KeyCounter consumed, long crafts) {
        if (crafts <= 0) return;
        for (var input : task.inputs) {
            var possible = input.possibleInputs();
            if (possible.length == 0) continue;
            consumed.add(possible[0].what(), KeyAmounts.multiply(possible[0].what(), crafts,
                KeyAmounts.multiply(possible[0].what(), input.getMultiplier(), possible[0].amount())));
        }
    }

    /*
     * Each pass visits every task once and pushes one craft of it if its inputs are there. A pass the CPU just ran the
     * same way twice runs the same way again as long as what it takes stays there and no idle task gets what it waits
     * for, so it is repeated at once that often: a catalyst or container passed between crafts costs a few passes, not
     * one per craft.
     */
    private static CraftingCpuReplay execute(ICraftingPlan plan, CraftingCalculation calculation,
                                             KeyCounter extra, boolean required) throws InterruptedException {
        if (!required && plan instanceof CraftingPlan concrete && staticProcessingPlan(plan)) {
            var candidate = new CraftingCpuReplay(calculation, plan, extra);
            try {
                if (candidate.runComponents(concrete)) {
                    var prof = CraftingReplayProfile.current();
                    if (prof != null) prof.replayComponentFastHits.incrementAndGet();
                    candidate.completed = true;
                    return candidate;
                }
            } catch (ArithmeticException unsuitableComponentOrder) {
                // Retry using the general replay when the component shortcut overflows.
            }
        }
        var replay = new CraftingCpuReplay(calculation, plan, extra);
        replay.recordDispatchOrder = CollectionLoops.noneMatch(plan.patternTimes().keySet(), pattern -> pattern instanceof IAssemblerPattern || PseudoPatternDetails.isPseudo(pattern));
        replay.completed = replay.run(required);
        if (!replay.exactCertificate && replay.recordDispatchOrder) {
            var fair = new CraftingCpuReplay(calculation, plan, extra);
            fair.conservative = true;
            fair.recordDispatchOrder = false;
            fair.completed = fair.run(required);
            return fair;
        }
        return replay;
    }

    private static boolean staticProcessingPlan(ICraftingPlan plan) {
        for (var iterator = Object2LongMaps.fastIterator(plan.patternTimes()); iterator.hasNext(); ) {
            var pattern = iterator.next().getKey();
            if (!read(pattern, pattern::supportsStaticExecution) || pattern instanceof IAssemblerPattern || PseudoPatternDetails.isPseudo(pattern))
                return false;
            for (var input : replayInputs(pattern)) {
                var options = input.possibleInputs();
                if (options.length != 1 || options[0].amount() <= 0 || input.getMultiplier() <= 0
                    || input.getRemainingKey(options[0].what()) != null) return false;
            }
            if (CollectionLoops.anyMatch(read(pattern, pattern::getOutputs), output -> output.amount() <= 0)) return false;
        }
        return true;
    }

    private static boolean conflicts(IPatternDetails pattern, ObjectOpenHashSet<AEKey> inputs, ObjectOpenHashSet<AEKey> outputs) {
        for (var input : replayInputs(pattern)) if (outputs.contains(input.possibleInputs()[0].what())) return true;
        return CollectionLoops.anyMatch(read(pattern, pattern::getOutputs), output -> inputs.contains(output.what()));
    }

    private CraftingFlow flow(IPatternDetails pattern) {
        return flow(this.allTasks.get(pattern));
    }

    private CraftingFlow flow(Task task) {
        if (task.flow != null) return task.flow;
        var p = task.pattern;
        var structure = read(p, () -> this.calculation.patternStructure(p));
        if (structure != null) return task.flow = CraftingFlow.of(this.flowIndex, structure.delta, structure.inputs);
        var delta = new AEKey2LongMap.CheckedOpenHashMap();
        var peak = KeyCounter.checked();
        for (var input : replayInputs(p)) {
            var first = input.possibleInputs()[0];
            long amount = KeyAmounts.multiply(first.what(), first.amount(), input.getMultiplier());
            peak.add(first.what(), amount);
            delta.addTo(first.what(), -amount);
            var returned = input.getRemainingKey(first.what());
            if (returned != null) delta.addTo(returned, input.getMultiplier());
        }
        CollectionLoops.forEach(read(p, p::getOutputs), output -> delta.addTo(output.what(), output.amount()));
        return task.flow = CraftingFlow.of(this.flowIndex, delta, peak);
    }

    /**
     * A window of length 2^level is identified by its last pass and the exact task group.
     * The group owns the cache, so changing membership can never reuse a stale proof.
     */
    private WindowSummary summarizeWindow(int end, int level, WindowGroup group) {
        var pass = recentPasses.get(end);
        int slot = group.slot(pass.id, level);
        if (group.ends[slot] == pass) return group.cache[slot];
        WindowSummary summary;
        if (level == 0) {
            summary = summarizePass(pass, group);
        } else {
            var left = summarizeWindow(end - (1 << (level - 1)), level - 1, group);
            var right = summarizeWindow(end, level - 1, group);
            var previous = group.last[level];
            if (left == WindowSummary.EMPTY) summary = right;
            else if (right == WindowSummary.EMPTY) summary = left;
            else if (previous != null && previous.left == left && previous.right == right) summary = previous;
            else {
                CraftingFlow combined = null;
                if (left.flow != null && right.flow != null) {
                    try {
                        combined = CraftingFlow.append(flowIndex, left.flow, right.flow, 1);
                    } catch (AmountOverflowException unusableUnfilteredWindow) {
                        // A filtered sequence may still fit. Keep its steps for the exact retry.
                    }
                }
                summary = new WindowSummary(WindowCounts.merge(left.counts, right.counts), combined, left, right, null);
            }
        }
        group.ends[slot] = pass;
        group.cache[slot] = summary;
        if (summary != WindowSummary.EMPTY) group.last[level] = summary;
        return summary;
    }

    private WindowSummary summarizePass(ReplayPass pass, WindowGroup group) {
        groupSteps.clear();
        Object[] passElements = pass.steps.elements();
        for (int i = 0; i < pass.patterns.length; i++) {
            if (windowTaskGroups[pass.patterns[i]] == group) groupSteps.add((CraftingDispatchOrder.Step) passElements[i]);
        }
        int size = groupSteps.size();
        if (size == 0) return WindowSummary.EMPTY;
        var previous = group.last[0];
        Object[] elements = groupSteps.elements();
        // Task.step interns each (task, count). Identity checks include both count and order.
        if (previous != null && previous.steps.size() == size) {
            Object[] prior = previous.steps.elements();
            int i = 0;
            while (i < size && prior[i] == elements[i]) i++;
            if (i == size) return previous;
        }
        countScratch.clear();
        flowScratch.clear();
        boolean valid = true;
        for (int i = 0; i < size; i++) {
            var step = (CraftingDispatchOrder.Step) elements[i];
            int id = patternIds.getInt(step.pattern());
            countScratch.add(id, step.crafts());
            if (valid) {
                try {
                    flowScratch.append(flow(indexedTasks[id]), step.crafts());
                } catch (AmountOverflowException unusableUnfilteredWindow) {
                    valid = false;
                }
            }
        }
        var steps = size == pass.patterns.length ? pass.steps : new ObjectArrayList<>(groupSteps);
        return new WindowSummary(countScratch.freeze(), valid ? flowScratch.freeze() : null, null, null, steps);
    }

    /**
     * Repeat a feasible exact sequence; finished transient tasks must not disable unrelated cycles.
     */
    private boolean repeatWindow(long @Nullable [] indexedInventory) {
        boolean progressed = false;
        Object[] passElements = recentPasses.elements();
        int passCount = recentPasses.size();
        countScratch.clear();
        boolean changed = false;
        for (int i = 0; i < passCount; i++) {
            for (int id : ((ReplayPass) passElements[i]).patterns) {
                if (indexedTasks[id].remaining > 0) {
                    countScratch.touch(id);
                    changed |= windowTaskGroups[id] == null;
                }
            }
        }
        // A newly active id or a smaller set invalidates the partition. Preserve first occurrence
        // order separately because it can change even when all group memberships stay the same.
        int[] activeIds = countScratch.touched;
        int activeCount = countScratch.size;
        if (changed || activeCount != activeWindowTasks) {
            activeWindowTasks = activeCount;
            Arrays.fill(windowTaskGroups, null);
            var active = new ObjectArrayList<IPatternDetails>(activeCount);
            for (int i = 0; i < activeCount; i++) active.add(indexedTasks[activeIds[i]].pattern);
            var windowSeeds = new CraftingSeedReservations(active, pattern -> allTasks.get(pattern).remaining);
            var members = new Object2ObjectOpenHashMap<Object, ObjectOpenHashSet<IPatternDetails>>();
            Object[] elements = active.elements();
            for (int i = 0; i < activeCount; i++) {
                var pattern = (IPatternDetails) elements[i];
                Object group = windowSeeds.isCyclicPattern(pattern) ? Integer.valueOf(windowSeeds.componentId(pattern)) : pattern;
                members.computeIfAbsent(group, ignored -> new ObjectOpenHashSet<>()).add(pattern);
            }
            var nextComponents = new Object2ObjectOpenHashMap<ObjectOpenHashSet<IPatternDetails>, WindowGroup>();
            for (var iterator = Object2ObjectMaps.fastIterator(members); iterator.hasNext(); ) {
                var groupMembers = iterator.next().getValue();
                var group = this.windowComponents.get(groupMembers);
                if (group == null) group = new WindowGroup();
                nextComponents.put(groupMembers, group);
                for (var pattern : groupMembers) {
                    this.windowTaskGroups[this.patternIds.getInt(pattern)] = group;
                }
            }
            this.windowComponents = nextComponents;
        }
        // SCC membership changes only with the active set. A shifted history can change first
        // appearances without changing that set; keep the summaries and reproduce the original
        // component visitation order separately.
        var orderedGroups = new Object2ObjectOpenHashMap<IPatternDetails, WindowGroup>();
        for (int i = 0; i < activeCount; i++) {
            int id = activeIds[i];
            orderedGroups.put(indexedTasks[id].pattern, windowTaskGroups[id]);
        }
        var components = new ObjectLinkedOpenHashSet<WindowGroup>();
        for (var iterator = Object2ObjectMaps.fastIterator(orderedGroups); iterator.hasNext(); )
            components.add(iterator.next().getValue());
        for (var component : components) {
            windowLength:
            for (int length = Integer.highestOneBit(passCount); length > 0; length /= 2) {
                var summary = summarizeWindow(passCount - 1, Integer.numberOfTrailingZeros(length), component);
                WindowCounts counts = summary.counts;
                boolean filtered = false;
                for (int i = 0; i < counts.ids.length; i++) {
                    if (this.indexedTasks[counts.ids[i]].remaining < counts.amounts[i]) {
                        filtered = true;
                        break;
                    }
                }
                if (filtered) {
                    this.countScratch.clear();
                    for (int i = 0; i < counts.ids.length; i++)
                        if (this.indexedTasks[counts.ids[i]].remaining >= counts.amounts[i])
                            this.countScratch.add(counts.ids[i], counts.amounts[i]);
                    counts = this.countScratch.freeze();
                }
                if (counts.ids.length == 0) continue;
                var combined = summary.flow;
                ObjectArrayList<CraftingDispatchOrder.Step> steps = null;
                if (filtered || combined == null) {
                    this.flowScratch.clear();
                    steps = new ObjectArrayList<>();
                    for (int i = passCount - length; i < passCount; i++) {
                        var pass = (ReplayPass) passElements[i];
                        Object[] stepElements = pass.steps.elements();
                        for (int stepIndex = 0, stepCount = pass.steps.size(); stepIndex < stepCount; stepIndex++) {
                            var step = (CraftingDispatchOrder.Step) stepElements[stepIndex];
                            int id = pass.patterns[stepIndex];
                            if (!counts.contains(id)) continue;
                            try {
                                this.flowScratch.append(flow(this.indexedTasks[id]), step.crafts());
                            } catch (AmountOverflowException unusableFilteredWindow) {
                                continue windowLength;
                            }
                            steps.add(step);
                        }
                    }
                    combined = this.flowScratch.freeze();
                }
                var delta = combined.delta;
                var peak = combined.peak;
                Object[] materials = this.flowIndex.keys.elements();
                long repeats = Long.MAX_VALUE;
                for (int i = 0; i < counts.ids.length; i++)
                    repeats = Math.min(repeats, this.indexedTasks[counts.ids[i]].remaining / counts.amounts[i]);
                for (int i = 0; i < combined.keys.length; i++) {
                    var key = (AEKey) materials[combined.keys[i]];
                    long held = indexedInventory == null ? this.inventory.getLong(key) : indexedInventory[combined.keys[i]];
                    if (held < peak[i]) {
                        repeats = 0;
                        break;
                    }
                    long change = delta[i];
                    long room = Long.MAX_VALUE - held;
                    if (combined.rise[i] > room) {
                        repeats = 0;
                        break;
                    }
                    if (change > 0) {
                        if (!this.recordDispatchOrder && !isOutputUncontestedForSubstitution(key)) {
                            repeats = 0;
                            break;
                        }
                        repeats = Math.min(repeats, (room - combined.rise[i]) / change + 1);
                    }
                    if (change < 0) {
                        long guarded = seeds.reservedOutside(this.patternIds, counts.ids, key);
                        if (!this.recordDispatchOrder) {
                            if ((this.substitutedKeys != null && this.substitutedKeys.contains(key))
                                || (this.contestedFuzzyGroups != null && this.contestedFuzzyGroups.contains(key.getPrimaryKey()))) {
                                repeats = 0;
                                break;
                            }
                            var demandSource = this.allExactDemand != null ? this.allExactDemand : this.remainingExactDemand;
                            if (demandSource != null) {
                                long externalDemand = demandSource.getLong(key);
                                for (int cIdx = 0; cIdx < counts.ids.length; cIdx++) {
                                    var ct = this.indexedTasks[counts.ids[cIdx]];
                                    if (ct.ownExactUnitDemand != null && ct.remaining > 0) {
                                        long own = LongMath.saturatedMultiply(ct.ownExactUnitDemand.getLong(key), ct.remaining);
                                        externalDemand = Math.max(0L, externalDemand - own);
                                    }
                                }
                                guarded = LongMath.saturatedAdd(guarded, externalDemand);
                            }
                        }
                        repeats = Math.min(repeats, Math.max(0, held - peak[i] - guarded) / -change + 1);
                    }
                }
                if (repeats <= 1 || repeats == Long.MAX_VALUE) continue;
                if (this.recordDispatchOrder) {
                    if (steps == null) {
                        steps = new ObjectArrayList<>();
                        summary.appendSteps(steps);
                    }
                    addDispatchBatch(new CraftingDispatchOrder.Batch(steps, repeats, true));
                }
                if (this.initialInventory != null) for (int i = 0; i < combined.keys.length; i++) {
                    if (peak[i] <= 0) continue;
                    var key = (AEKey) materials[combined.keys[i]];
                    long loss = delta[i] < 0 ? KeyAmounts.subtract(key, 0, delta[i]) : 0;
                    require(key, KeyAmounts.add(key, peak[i], KeyAmounts.multiply(key, loss, repeats - 1)));
                }
                for (int i = 0; i < counts.ids.length; i++) {
                    var task = this.indexedTasks[counts.ids[i]];
                    long crafts = Math.multiplyExact(counts.amounts[i], repeats);
                    task.remaining -= crafts;
                    consumeExactDemand(task, crafts);
                    repeatRemainders(task, crafts);
                    if (task.consumed != null) addEncodedInputs(task, task.consumed, crafts);
                    recordBoundBatch(task, task.lastBoundSlotInputs, crafts, null, null, null,
                        null, task.lastReturns, null);
                }
                for (int i = 0; i < combined.keys.length; i++) {
                    int id = combined.keys[i];
                    var key = (AEKey) materials[id];
                    long change = KeyAmounts.multiply(key, delta[i], repeats);
                    if (indexedInventory == null) this.inventory.addTo(key, change);
                    else indexedInventory[id] = KeyAmounts.add(key, indexedInventory[id], change);
                }
                progressed = true;
                break;
            }
        }
        return progressed;
    }

    private void addDispatchBatch(CraftingDispatchOrder.Batch batch) {
        if (!this.dispatchOrder.isEmpty()) {
            var last = this.dispatchOrder.getLast();
            if (last.ordered() == batch.ordered() && last.steps().equals(batch.steps())) {
                this.dispatchOrder.set(this.dispatchOrder.size() - 1,
                    new CraftingDispatchOrder.Batch(last.steps(), Math.addExact(last.repetitions(), batch.repetitions()), last.ordered()));
                return;
            }
        }
        this.dispatchOrder.add(batch);
    }

    private long reserved(Task task, AEKey key) {
        return this.recordDispatchOrder ? this.seeds.reservedForPlanning(task.pattern, key)
            : this.seeds.reserved(task.pattern, key);
    }

    private boolean needsDispatchOrder(AEKey finalOutput) {
        if (!this.seeds.hasMultiPatternCycles()) return false;
        for (int i = 0, taskCount = this.tasks.size(); i < taskCount; i++) {
            var task = (Task) this.taskElements[i];
            if (task.pattern instanceof IAssemblerPattern || PseudoPatternDetails.isPseudo(task.pattern)) return false;
            var consumed = BigInteger.ZERO;
            var produced = BigInteger.ZERO;
            for (var input : task.inputs) {
                var possible = input.possibleInputs();
                if (possible.length != 1 || candidates(input).size() != 1
                    || input.getRemainingKey(possible[0].what()) != null || possible[0].what().equals(finalOutput))
                    return false;
                consumed = consumed.add(BigInteger.valueOf(possible[0].amount()).multiply(BigInteger.valueOf(input.getMultiplier())));
            }
            for (int outputIndex = 0; outputIndex < task.outputCount; outputIndex++)
                produced = produced.add(BigInteger.valueOf(((GenericStack) task.outputs[outputIndex]).amount()));
            if (produced.compareTo(consumed) > 0) return false;
        }
        return true;
    }

    private boolean coversOutput(ICraftingPlan plan) {
        var output = plan.finalOutput();
        return this.inventory.getLong(output.what()) >= output.amount();
    }

    private void recordAllocations(ICraftingPlan plan) {
        if (plan instanceof CraftingPlan concrete) {
            concrete.recordDispatchOrder(this.exactCertificate ? this.dispatchOrder : List.of());
            concrete.recordInputAllocations(this.inputAllocations == null ? Map.of() : this.inputAllocations);
            concrete.recordRemainderAllocations(this.remainderAllocations);
            if (this.initialInventory != null) concrete.recordRequiredItems(this.required);
            concrete.recordAllocationPlan(buildAllocationPlan(concrete));
        }
    }

    private RecipeTransition transitionOf(Task task) {
        if (task.transition != null) {
            return task.transition;
        }
        var rem = this.remainderAllocations.get(task.pattern);
        boolean fixedAssembler = !(task.pattern instanceof IAssemblerPattern)
            || task.lastAssemblerResult != null
            || (task.pattern.getClass() == AECraftingPattern.class && task.demand != null);
        long recipeVersion = RecipeVersionTracker.versionForPattern(task.pattern);
        var described = RecipeTransition.describe(task.pattern, rem, fixedAssembler,
            this.calculation.getNetworkRevision(), recipeVersion);
        task.transition = described;
        return described;
    }

    private AllocationPlan buildAllocationPlan(CraftingPlan plan) {
        long planRecipeVersion = RecipeVersionTracker.versionForPlan(plan.patternTimes());
        var token = PlanVersionToken.forPlan(plan.patternTimes(), plan.usedItems(),
            this.calculation.getNetworkRevision(), planRecipeVersion);
        var builder = AllocationPlan.builder(token);
        var groups = this.seeds.producerOrder();
        Object[] groupElements = groups.elements();
        for (int g = 0, groupCount = groups.size(); g < groupCount; g++) {
            @SuppressWarnings("unchecked") var group = (ObjectArrayList<IPatternDetails>) groupElements[g];
            int groupSize = group.size();
            if (groupSize == 0) continue;
            var firstPattern = group.get(0);
            var firstTask = this.allTasks.get(firstPattern);
            AllocationPlan.RegionKind kind;
            if (groupSize > 1 || this.seeds.isCyclicPattern(firstPattern)) {
                kind = AllocationPlan.RegionKind.CYCLIC_SCC;
            } else if (firstTask != null) {
                var transition = transitionOf(firstTask);
                if (transition.isUnknownConservative()) {
                    kind = AllocationPlan.RegionKind.DYNAMIC_SIMULATED;
                } else if (transition.canBatch() && !firstTask.substituting) {
                    kind = AllocationPlan.RegionKind.FIXED_ACYCLIC;
                } else if (firstTask.substituting) {
                    kind = AllocationPlan.RegionKind.SUBSTITUTION_SHARED;
                } else {
                    kind = AllocationPlan.RegionKind.DYNAMIC_SIMULATED;
                }
            } else {
                kind = AllocationPlan.RegionKind.FIXED_ACYCLIC;
            }
            var regionPatterns = new ObjectArrayList<IPatternDetails>(groupSize);
            var regionRequired = KeyCounter.checked();
            var regionDelta = new AEKey2LongMap.OpenHashMap();
            for (int i = 0; i < groupSize; i++) {
                var pattern = group.get(i);
                var task = this.allTasks.get(pattern);
                if (task == null || task.total <= 0) continue;
                regionPatterns.add(pattern);
                if (task.boundBatches != null && !task.boundBatches.isEmpty()) {
                    long boundSum = 0L;
                    for (int b = 0, bCount = task.boundBatches.size(); b < bCount; b++) {
                        boundSum = LongMath.saturatedAdd(boundSum, task.boundBatches.get(b).crafts);
                    }
                    if (boundSum == task.total) {
                        for (int b = 0, bCount = task.boundBatches.size(); b < bCount; b++) {
                            var batch = task.boundBatches.get(b);
                            if (batch.crafts <= 0L) continue;
                            var produced = new KeyCounter();
                            for (int o = 0; o < task.outputCount; o++) {
                                var out = (GenericStack) task.outputs[o];
                                addCounterSaturated(produced, out.what(), out.amount(), batch.crafts);
                            }
                            builder.addStep(new AllocationPlan.BoundStep(pattern, batch.crafts, batch.slotInputs,
                                batch.consumed, produced, batch.returned, kind));
                            batch.consumed.forEach((k, amt) -> regionDelta.addTo(k, -amt));
                            produced.forEach(regionDelta::addTo);
                            batch.returned.forEach(regionDelta::addTo);
                        }
                        continue;
                    }
                }
                List<List<GenericStack>> slotInputs;
                if (task.lastAssemblerResult != null) {
                    slotInputs = task.lastAssemblerResult.inputs();
                } else if (task.lastBoundSlotInputs != null) {
                    slotInputs = task.lastBoundSlotInputs;
                } else {
                    slotInputs = defaultSlotInputs(task);
                }
                var consumed = KeyCounter.checked();
                if (task.consumed != null) {
                    consumed.addAll(task.consumed);
                } else if (task.lastAssemblerResult != null) {
                    task.lastAssemblerResult.consumed().forEach((k, amt) ->
                        consumed.add(k, LongMath.saturatedMultiply(amt, task.total)));
                } else {
                    addEncodedInputsSaturated(task, consumed, task.total);
                }
                var produced = KeyCounter.checked();
                for (int o = 0; o < task.outputCount; o++) {
                    var out = (GenericStack) task.outputs[o];
                    produced.add(out.what(), LongMath.saturatedMultiply(out.amount(), task.total));
                }
                var returned = KeyCounter.checked();
                var rem = this.remainderAllocations.get(pattern);
                if (rem != null) {
                    returned.addAll(rem);
                }
                builder.addStep(new AllocationPlan.BoundStep(pattern, task.total, slotInputs,
                    consumed, produced, returned, kind));
                consumed.forEach((k, amt) -> regionDelta.addTo(k, -amt));
                produced.forEach(regionDelta::addTo);
                returned.forEach(regionDelta::addTo);
            }
            for (var it = Object2LongMaps.fastIterator(regionDelta); it.hasNext(); ) {
                var e = it.next();
                if (e.getLongValue() < 0L) {
                    regionRequired.add(e.getKey(), -e.getLongValue());
                }
            }
            long safeRepeats = kind == AllocationPlan.RegionKind.FIXED_ACYCLIC && groupSize == 1 && firstTask != null
                ? firstTask.total : 1L;
            builder.addRegion(new AllocationPlan.RegionSummary(g, kind, regionPatterns,
                regionRequired, regionDelta, safeRepeats));
        }
        if (!this.required.isEmpty()) {
            this.required.forEach(builder::addRequiredStock);
        } else {
            plan.usedItems().forEach(builder::addRequiredStock);
        }
        if (this.seeds.hasCycles()) {
            var seedCounter = KeyCounter.checked();
            this.seeds.collectBootstrapSeeds(seedCounter);
            seedCounter.forEach(builder::addBootstrapSeed);
        }
        return builder.build();
    }

    private static void recordBoundBatch(Task task, @Nullable List<List<GenericStack>> slotInputs, long crafts,
                                         @Nullable AEKey2LongMap unitConsumedMap,
                                         @Nullable KeyCounter unitConsumedCounter,
                                         @Nullable KeyCounter totalConsumedCounter,
                                         @Nullable AEKey2LongMap unitReturnedMap,
                                         @Nullable KeyCounter unitReturnedCounter,
                                         @Nullable KeyCounter totalReturnedCounter) {
        if (crafts <= 0L) return;
        List<List<GenericStack>> resolvedSlots = slotInputs != null ? slotInputs : defaultSlotInputs(task);
        if (task.boundBatches == null) {
            task.boundBatches = new ObjectArrayList<>(2);
        }
        Task.BoundBatch target;
        if (!task.boundBatches.isEmpty()) {
            var tail = task.boundBatches.get(task.boundBatches.size() - 1);
            if (tail.slotInputs.equals(resolvedSlots)) {
                target = tail;
            } else {
                target = new Task.BoundBatch(resolvedSlots);
                task.boundBatches.add(target);
            }
        } else {
            target = new Task.BoundBatch(resolvedSlots);
            task.boundBatches.add(target);
        }
        target.crafts = LongMath.saturatedAdd(target.crafts, crafts);
        if (totalConsumedCounter != null) {
            totalConsumedCounter.forEach((k, amt) -> addCounterSaturated(target.consumed, k, amt, 1L));
        } else if (unitConsumedMap != null) {
            unitConsumedMap.forEachEntry((k, amt) -> addCounterSaturated(target.consumed, k, amt, crafts));
        } else if (unitConsumedCounter != null) {
            unitConsumedCounter.forEach((k, amt) -> addCounterSaturated(target.consumed, k, amt, crafts));
        } else {
            for (var input : task.inputs) {
                var possible = input.possibleInputs();
                if (possible.length == 0) continue;
                long perCraft = LongMath.saturatedMultiply(input.getMultiplier(), possible[0].amount());
                addCounterSaturated(target.consumed, possible[0].what(), perCraft, crafts);
            }
        }
        if (totalReturnedCounter != null) {
            totalReturnedCounter.forEach((k, amt) -> addCounterSaturated(target.returned, k, amt, 1L));
        } else if (unitReturnedMap != null) {
            unitReturnedMap.forEachEntry((k, amt) -> addCounterSaturated(target.returned, k, amt, crafts));
        } else if (unitReturnedCounter != null) {
            unitReturnedCounter.forEach((k, amt) -> addCounterSaturated(target.returned, k, amt, crafts));
        }
    }

    private static List<List<GenericStack>> defaultSlotInputs(Task task) {
        var slots = new ObjectArrayList<List<GenericStack>>(task.inputs.length);
        for (var input : task.inputs) {
            var possible = input.possibleInputs();
            if (possible.length == 0) {
                slots.add(List.of());
            } else {
                var first = possible[0];
                slots.add(List.of(new GenericStack(first.what(),
                    LongMath.saturatedMultiply(first.amount(), input.getMultiplier()))));
            }
        }
        return slots;
    }

    private static void addEncodedInputsSaturated(Task task, KeyCounter consumed, long crafts) {
        if (crafts <= 0L) return;
        for (var input : task.inputs) {
            var possible = input.possibleInputs();
            if (possible.length == 0) continue;
            long perCraft = LongMath.saturatedMultiply(input.getMultiplier(), possible[0].amount());
            consumed.add(possible[0].what(), LongMath.saturatedMultiply(perCraft, crafts));
        }
    }

    private void index(AEKey key) {
        var group = this.keysByGroup.computeIfAbsent(key.getPrimaryKey(), g -> new ObjectArrayList<>(1));
        if (!group.contains(key)) {
            group.add(key);
            this.candidates.clear();
            this.keysByGroupVersion++;
        }
    }

    private boolean balances(ICraftingPlan plan) {
        // This is the terminal totals-only path; the replay is discarded after returning the result.
        var balance = this.inventory;
        for (int i = 0, iLimit = this.tasks.size(); i < iLimit; i++) {
            var task = ((Task) this.taskElements[i]);
            long times = task.remaining;
            for (var input : task.inputs) {
                var possible = input.possibleInputs();
                if (possible.length == 0) continue;
                balance.addTo(possible[0].what(), -KeyAmounts.multiply(possible[0].what(),
                    KeyAmounts.multiply(possible[0].what(), possible[0].amount(), input.getMultiplier()), times));
            }
            for (int outputIndex = 0, outputIndexLimit = task.outputCount; outputIndex < outputIndexLimit; outputIndex++) {
                var output = ((GenericStack) task.outputs[outputIndex]);
                balance.addTo(output.what(), KeyAmounts.multiply(output.what(), output.amount(), times));
            }
        }
        var values = balance.values().iterator();
        while (values.hasNext()) {
            if (values.nextLong() < 0) return false;
        }
        var output = plan.finalOutput();
        return balance.getLong(output.what()) >= output.amount();
    }

    private @Nullable KeyCounter orderFreeRequiredStock(ICraftingPlan plan, boolean[] needsReplay) {
        // Under orderFree() (acyclic, deterministic single input per slot, zero remainders),
        // the peak stock drawn from initialInventory equals the net totals unless some key has
        // simultaneously initial > 0, produced > 0, consumed > 0, and finalBalance > 0 (where task order matters).
        var consumed = new AEKey2LongMap.CheckedOpenHashMap();
        var produced = new AEKey2LongMap.CheckedOpenHashMap();
        try {
            for (int i = 0, iLimit = this.tasks.size(); i < iLimit; i++) {
                var task = ((Task) this.taskElements[i]);
                long times = task.remaining;
                if (times <= 0) continue;
                for (var input : task.inputs) {
                    var possible = input.possibleInputs();
                    if (possible.length == 0) continue;
                    var key = possible[0].what();
                    long amt = KeyAmounts.multiply(key,
                        KeyAmounts.multiply(key, possible[0].amount(), input.getMultiplier()), times);
                    consumed.addTo(key, amt);
                }
                for (int o = 0, oLimit = task.outputCount; o < oLimit; o++) {
                    var output = ((GenericStack) task.outputs[o]);
                    produced.addTo(output.what(), KeyAmounts.multiply(output.what(), output.amount(), times));
                }
            }
            var finalBalance = new AEKey2LongMap.CheckedOpenHashMap();
            this.inventory.forEachEntry(finalBalance::addTo);
            produced.forEachEntry(finalBalance::addTo);
            for (var it = Object2LongMaps.fastIterator(consumed); it.hasNext(); ) {
                var entry = it.next();
                finalBalance.addTo(entry.getKey(), -entry.getLongValue());
            }
            var values = finalBalance.values().iterator();
            while (values.hasNext()) {
                if (values.nextLong() < 0) return null;
            }
            var finalOutput = plan.finalOutput();
            if (finalBalance.getLong(finalOutput.what()) < finalOutput.amount()) return null;

            // Under orderFree() (acyclic DAG, fixed single input per slot, zero remainders, verified
            // fixed assembler results), running producers before consumers guarantees every produced
            // unit is available before its consumer needs it. Thus the exact minimum initial stock for
            // each key k is min(init(k), max(0, (consumed(k) + finalNeed(k)) - produced(k))).
            var finalKey = finalOutput.what();
            for (var it = Object2LongMaps.fastIterator(this.inventory); it.hasNext(); ) {
                var entry = it.next();
                var key = entry.getKey();
                long init = entry.getLongValue();
                if (init <= 0L) continue;
                long c = consumed.getLong(key);
                long need = key.equals(finalKey) ? KeyAmounts.add(key, c, finalOutput.amount()) : c;
                if (need <= 0L) continue;
                long p = produced.getLong(key);
                long req = need > p ? need - p : 0L;
                if (req > 0L) {
                    this.required.set(key, Math.min(init, req));
                }
            }
            return this.required;
        } catch (AmountOverflowException overflow) {
            needsReplay[0] = true;
            return null;
        }
    }

    private Object2ObjectOpenHashMap<Object, ObjectArrayList<AEKey>> buildReachableByGroup() {
        var reachable = new ObjectOpenHashSet<AEKey>();
        this.inventory.forEachEntry((key, amount) -> {
            if (amount > 0) reachable.add(key);
        });
        for (int i = 0, iLimit = this.tasks.size(); i < iLimit; i++) {
            var task = ((Task) this.taskElements[i]);
            if (task.remaining <= 0) continue;
            for (int o = 0, oLimit = task.outputCount; o < oLimit; o++) {
                var output = ((GenericStack) task.outputs[o]);
                if (output.amount() > 0) reachable.add(output.what());
            }
        }
        var byGroup = new Object2ObjectOpenHashMap<Object, ObjectArrayList<AEKey>>();
        for (var key : reachable) {
            byGroup.computeIfAbsent(key.getPrimaryKey(), ignored -> new ObjectArrayList<>(1)).add(key);
        }
        return byGroup;
    }

    /*
     * Without a cycle among the crafts, inputs with a choice of stacks, or containers, no craft can keep another from
     * ever running: every key is made by crafts that do not wait for its consumers, and what one consumer takes is not
     * what another needs instead. Whether the plan runs then only depends on its totals.
     */
    private boolean orderFree() {
        if (this.seeds.hasCycles()) return false;
        ObjectArrayList<AECraftingPattern> substitutingAssemblers = null;
        ObjectArrayList<IAssemblerPattern> fixedAssemblers = null;
        for (int i = 0, iLimit = this.tasks.size(); i < iLimit; i++) {
            var task = ((Task) this.taskElements[i]);
            var pattern = task.pattern;
            var transition = transitionOf(task);
            if (transition.isUnknownConservative()) return false;
            if (pattern instanceof IAssemblerPattern assembler) {
                boolean hasFluidSub = read(assembler, assembler::canSubstituteFluids)
                    && (pattern.getClass() != AECraftingPattern.class
                        || ((AECraftingPattern) pattern).hasFluidSubstitutedInput());
                if (hasFluidSub) return false;
                if (read(assembler, assembler::canSubstitute)) {
                    if (pattern.getClass() != AECraftingPattern.class) return false;
                    for (var input : task.inputs) {
                        var possible = input.possibleInputs();
                        if (possible.length == 0 || possible[0].amount() <= 0 || input.getMultiplier() <= 0) return false;
                    }
                    if (substitutingAssemblers == null) substitutingAssemblers = new ObjectArrayList<>(2);
                    substitutingAssemblers.add((AECraftingPattern) pattern);
                    continue;
                }
                for (var input : task.inputs) {
                    var possible = input.possibleInputs();
                    if (possible.length > 1 || candidates(input).size() > 1) return false;
                    if (possible.length == 1 && input.getRemainingKey(possible[0].what()) != null) return false;
                }
                if (fixedAssemblers == null) fixedAssemblers = new ObjectArrayList<>(2);
                fixedAssemblers.add(assembler);
                continue;
            }
            for (var input : task.inputs) {
                var possible = input.possibleInputs();
                if (possible.length > 1 || candidates(input).size() > 1) return false;
                if (possible.length == 1 && input.getRemainingKey(possible[0].what()) != null) return false;
            }
        }
        if (substitutingAssemblers == null && fixedAssemblers == null) return true;
        // Fixed encoded inputs do not guarantee that the recipe still matches or has no recipe-specific
        // remainders. Verify all assemblers in a single main-thread batch so worker-side handoffs stay O(1).
        final var subList = substitutingAssemblers;
        final var fixList = fixedAssemblers;
        final var reachableByGroup = subList == null ? null : buildReachableByGroup();
        java.util.function.Supplier<Boolean> verify = () -> {
            if (subList != null) {
                for (int i = 0, n = subList.size(); i < n; i++) {
                    var nativePattern = subList.get(i);
                    for (var input : nativePattern.getInputs()) {
                        var possible = input.possibleInputs();
                        var primary = possible[0].what();
                        var checkedGroups = new ObjectOpenHashSet<Object>(2);
                        for (int p = 0; p < possible.length; p++) {
                            var groupKey = possible[p].what().getPrimaryKey();
                            if (!checkedGroups.add(groupKey)) continue;
                            var group = reachableByGroup.get(groupKey);
                            if (group == null) continue;
                            for (int k = 0, gSize = group.size(); k < gSize; k++) {
                                var key = group.get(k);
                                if (!key.equals(primary) && nativePattern.isInputCandidate(input, key)) {
                                    return Boolean.FALSE;
                                }
                            }
                        }
                    }
                    if (!this.calculation.assemblerSimulation(nativePattern).hasValidDefaultWithoutRemainders()) {
                        return Boolean.FALSE;
                    }
                }
            }
            if (fixList != null) {
                for (int i = 0, n = fixList.size(); i < n; i++) {
                    if (!this.calculation.assemblerSimulation(fixList.get(i)).hasFixedResultWithoutRemainders()) {
                        return Boolean.FALSE;
                    }
                }
            }
            return Boolean.TRUE;
        };
        return CraftingCalculation.isCalculationThread()
            ? Boolean.TRUE.equals(CraftingCalculation.runOnMainThread(verify))
            : Boolean.TRUE.equals(verify.get());
    }

    /**
     * Transactional trial: failure discards this replay, without inventing supplies or changing recipe counts.
     */
    private boolean runComponents(CraftingPlan plan) throws InterruptedException {
        for (int i = 0, size = this.tasks.size(); i < size; i++) {
            var task = (Task) this.taskElements[i];
            for (var input : task.inputs) if (candidates(input).size() != 1) return false;
        }
        this.recordDispatchOrder = true;
        var groups = this.seeds.producerOrder();
        Object[] groupElements = groups.elements();
        var parallel = new ObjectArrayList<CraftingDispatchOrder.Step>();
        var parallelInputs = new ObjectOpenHashSet<AEKey>();
        var parallelOutputs = new ObjectOpenHashSet<AEKey>();
        for (int g = 0, size = groups.size(); g < size; g++) {
            calculation.handlePausing();
            @SuppressWarnings("unchecked") var group = (ObjectArrayList<IPatternDetails>) groupElements[g];
            int groupSize = group.size();
            Object[] patterns = group.elements();
            if (groupSize == 1) {
                var task = this.allTasks.get((IPatternDetails) patterns[0]);
                long crafts = task.remaining;
                if (crafts <= 0) continue;
                var unit = flow(task.pattern);
                var complete = CraftingFlow.append(this.flowIndex, CraftingFlow.EMPTY, unit, crafts);
                Object[] materials = this.flowIndex.keys.elements();
                boolean cyclic = this.seeds.isCyclicPattern(task.pattern);
                if (!parallel.isEmpty() && (cyclic || conflicts(task.pattern, parallelInputs, parallelOutputs))) {
                    this.dispatchOrder.add(new CraftingDispatchOrder.Batch(parallel, 1, false));
                    parallel.clear();
                    parallelInputs.clear();
                    parallelOutputs.clear();
                }
                for (int k = 0; k < complete.keys.length; k++) {
                    var key = (AEKey) materials[complete.keys[k]];
                    long held = this.inventory.getLong(key);
                    if (held < complete.peak[k] || complete.rise[k] > Long.MAX_VALUE - held) return false;
                }
                for (int k = 0; k < complete.keys.length; k++)
                    this.inventory.addTo((AEKey) materials[complete.keys[k]], complete.delta[k]);
                var step = new CraftingDispatchOrder.Step(task.pattern, crafts);
                if (cyclic) this.dispatchOrder.add(new CraftingDispatchOrder.Batch(List.of(step), 1, true));
                else {
                    parallel.add(step);
                    for (var input : task.inputs) parallelInputs.add(input.possibleInputs()[0].what());
                    CollectionLoops.forEach(read(task.pattern, task.pattern::getOutputs), output -> parallelOutputs.add(output.what()));
                }
                task.remaining = 0;
            } else {
                if (!parallel.isEmpty()) {
                    this.dispatchOrder.add(new CraftingDispatchOrder.Batch(parallel, 1, false));
                    parallel.clear();
                    parallelInputs.clear();
                    parallelOutputs.clear();
                }
                var supplied = KeyCounter.checked();
                this.inventory.forEachEntry(supplied::add);
                var counts = new Object2LongOpenHashMap<IPatternDetails>();
                for (int i = 0; i < groupSize; i++) {
                    var pattern = (IPatternDetails) patterns[i];
                    counts.put(pattern, this.allTasks.get(pattern).remaining);
                }
                var subPlan = new CraftingPlan(new GenericStack(plan.finalOutput().what(), 0), 0, false, false,
                    supplied, KeyCounter.checked(), KeyCounter.checked(), 0, counts, null, List.of(), null,
                    new CraftingAttemptMetrics(), calculation);
                var replay = new CraftingCpuReplay(calculation, subPlan, KeyCounter.checked());
                replay.recordDispatchOrder = true;
                replay.maximumPasses = 16_384;
                replay.staticComponent = true;
                if (!replay.run(false) || !replay.exactCertificate) return false;
                this.inventory.clear();
                this.inventory.putAll(replay.inventory);
                this.dispatchOrder.addAll(replay.dispatchOrder);
                for (int i = 0; i < groupSize; i++) this.allTasks.get((IPatternDetails) patterns[i]).remaining = 0;
            }
        }
        if (!parallel.isEmpty()) this.dispatchOrder.add(new CraftingDispatchOrder.Batch(parallel, 1, false));
        return true;
    }

    /**
     * Exact fixed-input SCC replay. Hot visits use material ids, while the established window proof is reused.
     */
    private boolean runStaticComponent() throws InterruptedException {
        int component = -1;
        for (var task : this.indexedTasks) {
            int id = this.seeds.componentId(task.pattern);
            if (id < 0 || component >= 0 && id != component) return false;
            component = id;
            flow(task);
        }
        int materialCount = this.flowIndex.keys.size();
        Object[] materials = this.flowIndex.keys.elements();
        long[] held = new long[materialCount];
        for (int i = 0; i < materialCount; i++) held[i] = this.inventory.getLong(materials[i]);
        var wakeups = new StaticWakeups(materialCount);
        int remainingTasks = this.indexedTasks.length;
        for (int pass = 0; pass < this.maximumPasses; pass++) {
            if (remainingTasks == 0) {
                storeStaticInventory(materials, held);
                return true;
            }
            this.passOrder = new ObjectArrayList<>();
            for (int i = wakeups.takeAfter(-1); i >= 0; i = wakeups.takeAfter(i)) {
                this.calculation.handlePausing();
                var task = this.indexedTasks[i];
                if (task.remaining == 0) continue;
                var unit = task.flow;
                boolean runnable = true, nonConsuming = true;
                for (int k = 0; k < unit.keys.length; k++) {
                    int id = unit.keys[k];
                    if (held[id] < unit.peak[k] || unit.rise[k] > Long.MAX_VALUE - held[id]) {
                        runnable = false;
                        break;
                    }
                    nonConsuming &= unit.delta[k] >= 0;
                }
                if (!runnable) continue;
                long crafts = nonConsuming ? task.remaining : 1;
                if (crafts > 1) for (int k = 0; k < unit.keys.length; k++) {
                    if (unit.delta[k] <= 0) continue;
                    long room = Long.MAX_VALUE - held[unit.keys[k]] - unit.rise[k];
                    crafts = Math.min(crafts, room / unit.delta[k] + 1);
                }
                for (int k = 0; k < unit.keys.length; k++) {
                    var key = (AEKey) materials[unit.keys[k]];
                    held[unit.keys[k]] = KeyAmounts.add(key, held[unit.keys[k]], KeyAmounts.multiply(key, unit.delta[k], crafts));
                    if (unit.delta[k] != 0) wakeups.changed(unit.keys[k], i);
                }
                task.remaining -= crafts;
                if (task.remaining == 0) remainingTasks--;
                else wakeups.next(i);
                this.passOrder.add(task.step(crafts));
            }
            if (this.passOrder.isEmpty()) return false;
            addDispatchBatch(new CraftingDispatchOrder.Batch(this.passOrder, 1, true));
            this.recentPasses.add(new ReplayPass(nextPassId++, this.passOrder, this.patternIds));
            if (this.recentPasses.size() > WINDOW_SIZE) this.recentPasses.removeFirst();
            if ((pass & 7) == 7) {
                repeatWindow(held);
                // Re-anchor eligibility once after the compound event, retaining the numeric inventory.
                remainingTasks = wakeups.reset();
            } else {
                wakeups.advance();
            }
        }
        return false;
    }

    private void storeStaticInventory(Object[] materials, long[] held) {
        for (int i = 0; i < held.length; i++) this.inventory.put((AEKey) materials[i], held[i]);
    }

    private boolean hasExactCyclicProcessingTasks() {
        if (!this.seeds.hasCycles()) return false;
        boolean hasAssembler = false;
        boolean hasCyclicProcessing = false;
        for (int i = 0, n = this.tasks.size(); i < n; i++) {
            var task = (Task) this.taskElements[i];
            if (task.pattern instanceof IAssemblerPattern) {
                hasAssembler = true;
                continue;
            }
            if (PseudoPatternDetails.isPseudo(task.pattern)) continue;
            if (this.seeds.isCyclicPattern(task.pattern)) hasCyclicProcessing = true;
        }
        return hasAssembler && hasCyclicProcessing;
    }

    private boolean run(boolean recordRequiredStock) throws InterruptedException {
        if (this.staticComponent && !recordRequiredStock) return runStaticComponent();
        this.recordRequiredStockMode = recordRequiredStock;
        this.independentCycleBatches = !this.conservative;
        boolean captureWindow = this.recordDispatchOrder || hasExactCyclicProcessingTasks();
        initSubstitutionCoordination();
        // Stock trimming is for assembler remainders. Ordinary processing plans do not need a second inventory
        // or a per-craft peak counter, including large legacy trees with processing cycles.
        if (recordRequiredStock || CollectionLoops.anyMatch(this.tasks, task -> task.pattern instanceof IAssemblerPattern)) {
            this.initialInventory = new AEKey2LongMap.CheckedOpenHashMap();
            this.initialInventory.putAll(this.inventory);
        }
        // Totals-only validation never needs replay scratch state.
        this.passDelta = new AEKey2LongMap.CheckedOpenHashMap(this.tasks.size());
        this.passTaken = new AEKey2LongMap.CheckedOpenHashMap(this.tasks.size());
        this.passReserve = new AEKey2LongMap.CheckedOpenHashMap();
        this.batchDelta = new AEKey2LongMap.CheckedOpenHashMap();
        this.takenKeys = new AEKey2LongMap.CheckedOpenHashMap(4);
        this.takenContainers = new AEKey2LongMap.CheckedOpenHashMap(1);
        this.taken = new Taken(this.takenKeys, this.takenContainers);
        this.initialKeysByGroupVersion = this.keysByGroupVersion;
        if (!this.conservative && this.tasks.size() >= 4) {
            this.wakeups = buildWakeups();
        }
        var crafted = new ObjectArrayList<Task>(this.tasks.size());
        var previousCrafted = new ObjectArrayList<Task>(this.tasks.size());
        var previousDelta = new AEKey2LongMap.CheckedOpenHashMap(this.tasks.size());
        var idle = new ObjectArrayList<Task>();
        var deferredSubstituting = this.useHeuristicProtection ? new ObjectArrayList<Task>() : null;
        var prof = CraftingReplayProfile.current();
        for (int pass = 0; pass < this.maximumPasses; pass++) {
            if (prof != null) prof.replayPasses.incrementAndGet();
            if (this.recordDispatchOrder || captureWindow) this.passOrder = new ObjectArrayList<>();
            crafted.clear();
            idle.clear();
            if (deferredSubstituting != null) deferredSubstituting.clear();
            this.passDelta.clear();
            this.passTaken.clear();
            this.passReserve.clear();
            this.passRequired.clear();
            boolean exact = true;
            boolean passCyclicExact = true;
            boolean skippedAny = false;
            boolean zeroNetProgressed = false;
            if (!this.conservative && this.zeroNetPairs != null && !this.zeroNetPairs.isEmpty()) {
                zeroNetProgressed = tryAccelerateZeroNetPairs(crafted, prof);
                if (zeroNetProgressed) {
                    exact = false;
                    passCyclicExact = false;
                }
            }
            if (this.wakeups != null && this.keysByGroupVersion != this.initialKeysByGroupVersion) {
                this.initialKeysByGroupVersion = this.keysByGroupVersion;
                this.wakeups.wakeAll();
            }
            for (int taskIndex = 0, taskCount = this.tasks.size(); taskIndex < taskCount; taskIndex++) {
                this.calculation.handlePausing();
                var task = ((Task) this.taskElements[taskIndex]);
                if (task.remaining <= 0) continue;
                if (this.wakeups != null && !this.wakeups.isAwake(task.id)) {
                    skippedAny = true;
                    if (prof != null) prof.replayWakeupSkips.incrementAndGet();
                    idle.add(task);
                    continue;
                }
                if (prof != null) prof.replayTaskVisits.incrementAndGet();
                var taken = takeOnce(task, this.useHeuristicProtection);
                if (taken == null) {
                    if (deferredSubstituting != null && task.substituting
                        && this.remainingExactDemand != null && !this.remainingExactDemand.isEmpty()) {
                        deferredSubstituting.add(task);
                    }
                    recordIdle(task, idle);
                    continue;
                }
                boolean[] exactFlags = new boolean[]{exact, passCyclicExact};
                executeCraftedStep(task, taken, taskCount, captureWindow, crafted, exactFlags);
                exact = exactFlags[0];
                passCyclicExact = exactFlags[1];
                if (this.wakeups != null) {
                    if (task.remaining > 0) this.wakeups.wakeNext(task.id);
                    else if (this.seeds.isCyclicPattern(task.pattern)) this.wakeups.wakeAll();
                }
            }
            // Heuristic upstream exact-demand protection must NEVER cause a feasible plan to stall:
            // if no task made progress this pass, immediately retry deferred substituting tasks unprotected.
            if (deferredSubstituting != null && crafted.isEmpty() && !deferredSubstituting.isEmpty()) {
                int taskCount = this.tasks.size();
                for (int d = 0, dSize = deferredSubstituting.size(); d < dSize; d++) {
                    this.calculation.handlePausing();
                    var task = deferredSubstituting.get(d);
                    if (task.remaining <= 0) continue;
                    var taken = takeOnce(task, false);
                    if (taken == null) continue;
                    idle.remove(task);
                    boolean[] exactFlags = new boolean[]{false, passCyclicExact};
                    executeCraftedStep(task, taken, taskCount, captureWindow, crafted, exactFlags);
                    exact = false;
                    passCyclicExact = exactFlags[1];
                    if (this.wakeups != null) {
                        if (task.remaining > 0) this.wakeups.wakeNext(task.id);
                        else if (this.seeds.isCyclicPattern(task.pattern)) this.wakeups.wakeAll();
                    }
                }
            }
            if (crafted.isEmpty()) {
                if (skippedAny && this.wakeups != null) {
                    // Fail-safe: never report a stall if any remaining task slept during this pass.
                    this.wakeups.wakeAll();
                    previousCrafted.clear();
                    previousDelta.clear();
                    continue;
                }
                return idle.isEmpty();
            }
            if (this.recordDispatchOrder && !this.passOrder.isEmpty()) {
                addDispatchBatch(new CraftingDispatchOrder.Batch(this.passOrder, 1, true));
            }
            if (exact && !zeroNetProgressed && crafted.equals(previousCrafted) && this.passDelta.equals(previousDelta)) {
                repeatPass(crafted, idle);
            }
            if (captureWindow && (this.recordDispatchOrder ? this.exactCertificate : passCyclicExact)
                && !this.passOrder.isEmpty()) {
                var cyclicSteps = new ObjectArrayList<CraftingDispatchOrder.Step>();
                Object[] stepElements = this.passOrder.elements();
                for (int stepIndex = 0, stepCount = this.passOrder.size(); stepIndex < stepCount; stepIndex++) {
                    var step = (CraftingDispatchOrder.Step) stepElements[stepIndex];
                    if (this.seeds.isCyclicPattern(step.pattern())) cyclicSteps.add(step);
                }
                if (!cyclicSteps.isEmpty() || this.recordDispatchOrder) {
                    this.recentPasses.add(new ReplayPass(nextPassId++, cyclicSteps, this.patternIds));
                    if (this.recentPasses.size() > WINDOW_SIZE) this.recentPasses.removeFirst();
                    if ((pass & 7) == 7 && repeatWindow(null) && this.wakeups != null) {
                        this.wakeups.wakeAll();
                    }
                }
            } else this.recentPasses.clear();
            previousCrafted.clear();
            previousCrafted.addAll(crafted);
            previousDelta.clear();
            previousDelta.putAll(this.passDelta);
            int remaining = 0;
            for (int i = 0, iLimit = this.tasks.size(); i < iLimit; i++) {
                var task = ((Task) this.taskElements[i]);
                if (task.remaining > 0) this.tasks.set(remaining++, task);
            }
            this.tasks.size(remaining);
            if (this.wakeups != null) {
                this.wakeups.advance();
            }
        }
        this.passLimitReached = true;
        return false;
    }

    private void recordIdle(Task task, ObjectArrayList<Task> idle) {
        if (task.idlePrefix == null) task.idlePrefix = new AEKey2LongMap.CheckedOpenHashMap();
        task.idlePrefix.clear();
        for (var input : task.inputs) {
            var options = candidates(input);
            Object[] optionElements = options.elements();
            for (int optionIndex = 0, optionCount = options.size(); optionIndex < optionCount; optionIndex++) {
                var option = (GenericStack) optionElements[optionIndex];
                task.idlePrefix.put(option.what(), this.passDelta.getLong(option.what()));
            }
        }
        idle.add(task);
    }

    private void executeCraftedStep(Task task, Taken taken, int taskCount, boolean captureWindow,
                                    ObjectArrayList<Task> crafted, boolean[] exactFlags) {
        apply(task, taken);
        boolean stepExactNonAssembler = taken.exact && task.lastAssemblerResult == null;
        this.exactCertificate &= stepExactNonAssembler;
        if (this.seeds.isCyclicPattern(task.pattern)) {
            exactFlags[1] &= stepExactNonAssembler;
        }
        long before = task.remaining;
        task.remaining--;
        consumeExactDemand(task, 1L);
        crafted.add(task);
        boolean sameGrid = task.lastAssemblerResult == null ? taken.exact
            : task.previousAssemblerResult != null
            && task.lastAssemblerResult.inputs().equals(task.previousAssemblerResult.inputs());
        task.previousAssemblerResult = task.lastAssemblerResult;
        boolean batched = repeatIndependentCycle(task, taken);
        if (!batched && task.lastAssemblerResult != null && task.remaining > 0 && taskCount > 1) {
            batched = repeatSafeAssemblerBatch(task, taken);
        }
        exactFlags[0] &= sameGrid && !batched;
        if (this.recordDispatchOrder) {
            this.passOrder.add(task.step(before - task.remaining));
        } else if (captureWindow && stepExactNonAssembler && this.seeds.isCyclicPattern(task.pattern)) {
            this.passOrder.add(task.step(before - task.remaining));
        }
        if (taskCount == 1 && task.lastAssemblerResult != null) {
            var next = task.remaining > 0 ? task.assemblerSimulation.select(view(task), false) : null;
            if (next != null) {
                var batch = CraftingAssemblerBatch.plan(task.assemblerSimulation, next, view(task), task.remaining);
                if (task.consumed == null) {
                    task.consumed = KeyCounter.checked();
                    addEncodedInputs(task, task.consumed, task.total - task.remaining);
                    if (this.inputAllocations == null) this.inputAllocations = new Object2ObjectOpenHashMap<>();
                    this.inputAllocations.put(task.pattern, task.consumed);
                }
                task.consumed.addAll(batch.consumed);
                batch.peak.forEach(this::require);
                batch.delta.forEach((key, amount) -> {
                    index(key);
                    this.inventory.addTo(key, amount);
                    if (amount > 0L && this.wakeups != null) this.wakeups.onPositiveDelta(key, task.id);
                });
                if (!batch.returned.isEmpty())
                    this.remainderAllocations.computeIfAbsent(task.pattern, p -> KeyCounter.checked())
                                             .addAll(batch.returned);
                recordBoundBatch(task, next.inputs(), batch.crafts, null, null, batch.consumed,
                    null, null, batch.returned);
                task.remaining -= batch.crafts;
                consumeExactDemand(task, batch.crafts);
                var prof = CraftingReplayProfile.current();
                if (prof != null && batch.crafts > 0L) prof.replayAssemblerBatchCrafts.addAndGet(batch.crafts);
                exactFlags[0] = false;
            }
        }
    }

    /**
     * Classifies substituting vs fixed-exact tasks, computes exact upstream demand for heuristic protection,
     * and identifies contested keys so uncontested acyclic processing tasks can safely batch even when an
     * assembler pattern is present in the plan.
     */
    private void initSubstitutionCoordination() {
        var consumerCounts = new Object2IntOpenHashMap<AEKey>();
        ObjectArrayList<Task> nativeSubTasks = null;
        ObjectOpenHashSet<AEKey> batchableConsumedKeys = null;
        boolean hasAnySubstituting = false;

        for (int i = 0, n = this.tasks.size(); i < n; i++) {
            var task = (Task) this.taskElements[i];
            boolean isSub = false;
            if (task.pattern instanceof IAssemblerPattern assembler) {
                boolean sub = read(assembler, assembler::canSubstitute);
                boolean fluidSub = read(assembler, assembler::canSubstituteFluids)
                    && (task.pattern.getClass() != AECraftingPattern.class
                        || ((AECraftingPattern) task.pattern).hasFluidSubstitutedInput());
                isSub = sub || fluidSub;
                if (!isSub) {
                    for (var input : task.inputs) {
                        if (input.possibleInputs().length > 1) {
                            isSub = true;
                            break;
                        }
                    }
                }
            } else {
                for (var input : task.inputs) {
                    if (input.possibleInputs().length > 1 || candidates(input).size() > 1) {
                        isSub = true;
                        break;
                    }
                }
            }
            task.substituting = isSub;
            hasAnySubstituting |= isSub;

            var taskKeys = new ObjectOpenHashSet<AEKey>();
            if (!isSub && (!(task.pattern instanceof IAssemblerPattern)
                || (task.pattern.getClass() == AECraftingPattern.class && task.demand != null))) {
                var unitDemand = new AEKey2LongMap.OpenHashMap();
                boolean validExact = true;
                for (var input : task.inputs) {
                    var possible = input.possibleInputs();
                    if (possible.length == 0) continue;
                    var first = possible[0];
                    if (first.amount() <= 0L || input.getMultiplier() <= 0L) {
                        validExact = false;
                        break;
                    }
                    long perCraft = LongMath.saturatedMultiply(first.amount(), input.getMultiplier());
                    unitDemand.put(first.what(), LongMath.saturatedAdd(unitDemand.getLong(first.what()), perCraft));
                    taskKeys.add(first.what());
                }
                if (validExact && !unitDemand.isEmpty()) {
                    task.ownExactUnitDemand = unitDemand;
                    if (!this.recordDispatchOrder && !(task.pattern instanceof IAssemblerPattern)
                        && !this.seeds.isCyclicPattern(task.pattern)) {
                        if (batchableConsumedKeys == null) batchableConsumedKeys = new ObjectOpenHashSet<>();
                        batchableConsumedKeys.addAll(taskKeys);
                        for (int o = 0; o < task.outputCount; o++) {
                            batchableConsumedKeys.add(((GenericStack) task.outputs[o]).what());
                        }
                    }
                }
            } else {
                for (var input : task.inputs) {
                    if (task.pattern instanceof IAssemblerPattern) {
                        for (var possible : input.possibleInputs()) {
                            taskKeys.add(possible.what());
                        }
                    } else {
                        var opts = candidates(input);
                        for (int j = 0, m = opts.size(); j < m; j++) {
                            taskKeys.add(opts.get(j).what());
                        }
                    }
                }
                if (isSub && !(task.pattern instanceof IAssemblerPattern)) {
                    if (this.substitutedKeys == null) this.substitutedKeys = new ObjectOpenHashSet<>();
                    if (this.substitutingConsumersByKey == null) this.substitutingConsumersByKey = new Object2ObjectOpenHashMap<>();
                    if (this.substitutingConsumerCounts == null) this.substitutingConsumerCounts = new Object2IntOpenHashMap<>();
                    for (var input : task.inputs) {
                        var opts = candidates(input);
                        if (opts.size() <= 1 && input.possibleInputs().length <= 1) continue;
                        var primary = input.possibleInputs().length > 0 ? input.possibleInputs()[0].what() : null;
                        for (int j = 0, m = opts.size(); j < m; j++) {
                            var k = opts.get(j).what();
                            this.substitutedKeys.add(k);
                            this.substitutingConsumersByKey.computeIfAbsent(k, ignored -> new ObjectArrayList<>(2)).add(task);
                            this.substitutingConsumerCounts.addTo(k, 1);
                            if (primary != null && !k.equals(primary)) {
                                if (this.nonPrimarySubstitutedKeys == null) this.nonPrimarySubstitutedKeys = new ObjectOpenHashSet<>();
                                this.nonPrimarySubstitutedKeys.add(k);
                            }
                        }
                    }
                }
                if (isSub && task.pattern instanceof IAssemblerPattern) {
                    if (task.pattern.getClass() == AECraftingPattern.class) {
                        if (nativeSubTasks == null) nativeSubTasks = new ObjectArrayList<>(2);
                        nativeSubTasks.add(task);
                    } else {
                        if (this.substitutedKeys == null) this.substitutedKeys = new ObjectOpenHashSet<>();
                        if (this.substitutingConsumersByKey == null) this.substitutingConsumersByKey = new Object2ObjectOpenHashMap<>();
                        if (this.substitutingConsumerCounts == null) this.substitutingConsumerCounts = new Object2IntOpenHashMap<>();
                        if (this.contestedFuzzyGroups == null) this.contestedFuzzyGroups = new ObjectOpenHashSet<>();
                        for (var key : taskKeys) {
                            this.substitutedKeys.add(key);
                            this.substitutingConsumersByKey.computeIfAbsent(key, ignored -> new ObjectArrayList<>(2)).add(task);
                            this.substitutingConsumerCounts.addTo(key, 1);
                        }
                        for (var input : task.inputs) {
                            for (var possible : input.possibleInputs()) {
                                this.contestedFuzzyGroups.add(possible.what().getPrimaryKey());
                            }
                        }
                    }
                }
            }
            for (int o = 0; o < task.outputCount; o++) {
                if (this.producedKeys == null) this.producedKeys = new ObjectOpenHashSet<>();
                this.producedKeys.add(((GenericStack) task.outputs[o]).what());
            }
            if (this.seeds.isCyclicPattern(task.pattern)) {
                if (this.cyclicConsumersByKey == null) this.cyclicConsumersByKey = new Object2ObjectOpenHashMap<>();
                for (var key : taskKeys) {
                    this.cyclicConsumersByKey.computeIfAbsent(key, ignored -> new ObjectArrayList<>(2)).add(task);
                }
            }
            if (task.pattern instanceof IAssemblerPattern) {
                boolean dynamicKeys;
                if (task.pattern.getClass() != AECraftingPattern.class) {
                    dynamicKeys = true;
                } else {
                    var nativePattern = (AECraftingPattern) task.pattern;
                    // Standard matching recipes whose getRemainingItems override (e.g. GTShapedOreRecipe) produces
                    // zero default remainders do not introduce dynamic remainder contention on fixed grids;
                    // substituting recipes with non-standard remainders are checked for damageable/container candidates
                    // inside the batched nativeSubTasks probe below.
                    dynamicKeys = !nativePattern.hasStandardIngredientMatching()
                        || (!nativePattern.hasStandardRemainingItems() && this.seeds.hasDefaultRemainders(task.pattern));
                }
                if (dynamicKeys) {
                    if (this.dynamicConsumedKeys == null) this.dynamicConsumedKeys = new ObjectOpenHashSet<>();
                    this.dynamicConsumedKeys.addAll(taskKeys);
                }
            }
            for (var key : taskKeys) {
                consumerCounts.addTo(key, 1);
            }
        }
        this.consumerCounts = consumerCounts;
        this.hasAnySubstituting = hasAnySubstituting;

        var exactTotals = new AEKey2LongMap.OpenHashMap();
        for (int i = 0, n = this.tasks.size(); i < n; i++) {
            var task = (Task) this.taskElements[i];
            if (task.ownExactUnitDemand == null || task.remaining <= 0L) continue;
            for (var it = Object2LongMaps.fastIterator(task.ownExactUnitDemand); it.hasNext(); ) {
                var e = it.next();
                long totalNeed = LongMath.saturatedMultiply(e.getLongValue(), task.remaining);
                exactTotals.put(e.getKey(), LongMath.saturatedAdd(exactTotals.getLong(e.getKey()), totalNeed));
            }
        }
        if (!exactTotals.isEmpty()) {
            this.allExactDemand = exactTotals;
            if (this.useHeuristicProtection && hasAnySubstituting) {
                this.remainingExactDemand = new AEKey2LongMap.OpenHashMap();
                this.remainingExactDemand.putAll(exactTotals);
            }
        }

        if (!this.recordDispatchOrder) {
            for (var it = consumerCounts.object2IntEntrySet().fastIterator(); it.hasNext(); ) {
                var e = it.next();
                if (e.getIntValue() > 1) {
                    if (this.contestedKeys == null) this.contestedKeys = new ObjectOpenHashSet<>();
                    this.contestedKeys.add(e.getKey());
                }
            }
            if (nativeSubTasks != null) {
                // Single batched main-thread probe: identify ONLY slots of native AECraftingPatterns that
                // genuinely have >= 2 reachable valid candidates in keysByGroup, warm assemblerSimulation.valid,
                // pre-populate replay candidates without per-slot handoffs, and detect any damageable/container
                // candidate on non-standard getRemainingItems recipes.
                final var subTasks = nativeSubTasks;
                Supplier<NativeSubProbeResult> probe = () -> {
                    ObjectArrayList<NativeSubSlotMatch> matches = null;
                    ObjectOpenHashSet<AEKey> extraDynamic = null;
                    var precomputedCandidates = new Reference2ObjectOpenHashMap<IPatternDetails.IInput, ObjectArrayList<GenericStack>>();
                    for (int t = 0, tSize = subTasks.size(); t < tSize; t++) {
                        var subTask = subTasks.get(t);
                        var nativePattern = (AECraftingPattern) subTask.pattern;
                        var sim = this.calculation.assemblerSimulation(nativePattern);
                        boolean checkNonStandardRem = !nativePattern.hasStandardRemainingItems()
                            && !this.seeds.hasDefaultRemainders(nativePattern);
                        boolean taskHasPotentialRem = false;
                        for (var input : nativePattern.getInputs()) {
                            if (nativePattern.exactCandidate(input) != null) continue;
                            var possible = input.possibleInputs();
                            if (possible.length == 0) continue;
                            var primary = possible[0].what();
                            var valid = new ObjectOpenHashSet<AEKey>(4);
                            var checkedGroups = new ObjectOpenHashSet<Object>(2);
                            var candList = new ObjectArrayList<GenericStack>(possible.length);
                            for (var p : possible) {
                                candList.add(p);
                                var g = p.what().getPrimaryKey();
                                boolean firstGroup = checkedGroups.add(g);
                                var list = this.keysByGroup.get(g);
                                if (list == null) continue;
                                for (int k = 0, kSize = list.size(); k < kSize; k++) {
                                    var candidateKey = list.get(k);
                                    boolean accepted = nativePattern.isInputCandidate(input, candidateKey);
                                    if (firstGroup) {
                                        sim.cacheInputValidity(input, candidateKey, accepted);
                                        if (accepted) {
                                            valid.add(candidateKey);
                                            if (checkNonStandardRem && !taskHasPotentialRem
                                                && candidateKey instanceof ae2.api.stacks.AEItemKey itemKey
                                                && (itemKey.getItem().isDamageable()
                                                    || itemKey.getItem().hasContainerItem(itemKey.toStack()))) {
                                                taskHasPotentialRem = true;
                                            }
                                        }
                                    }
                                    if (!candidateKey.equals(p.what()) && accepted
                                        && input.isValid(candidateKey, this.level)) {
                                        candList.add(new GenericStack(candidateKey, p.amount()));
                                    }
                                }
                            }
                            precomputedCandidates.put(input, candList);
                            if (valid.size() > 1) {
                                if (matches == null) matches = new ObjectArrayList<>(4);
                                matches.add(new NativeSubSlotMatch(subTask, primary, valid));
                            }
                        }
                        if (taskHasPotentialRem) {
                            if (extraDynamic == null) extraDynamic = new ObjectOpenHashSet<>();
                            for (var input : subTask.inputs) {
                                for (var possible : input.possibleInputs()) {
                                    extraDynamic.add(possible.what());
                                }
                            }
                        }
                    }
                    return new NativeSubProbeResult(matches, extraDynamic, precomputedCandidates);
                };
                var probeResult = CraftingCalculation.isCalculationThread()
                    ? CraftingCalculation.runOnMainThread(probe)
                    : probe.get();
                if (probeResult != null) {
                    if (!probeResult.candidates().isEmpty()) {
                        this.candidates.putAll(probeResult.candidates());
                    }
                    if (probeResult.extraDynamicKeys() != null && !probeResult.extraDynamicKeys().isEmpty()) {
                        if (this.dynamicConsumedKeys == null) this.dynamicConsumedKeys = new ObjectOpenHashSet<>();
                        this.dynamicConsumedKeys.addAll(probeResult.extraDynamicKeys());
                    }
                    var matches = probeResult.matches();
                    if (matches != null && !matches.isEmpty()) {
                        if (this.substitutedKeys == null) this.substitutedKeys = new ObjectOpenHashSet<>();
                        if (this.substitutingConsumersByKey == null) this.substitutingConsumersByKey = new Object2ObjectOpenHashMap<>();
                        if (this.substitutingConsumerCounts == null) this.substitutingConsumerCounts = new Object2IntOpenHashMap<>();
                        for (int i = 0, n = matches.size(); i < n; i++) {
                            var m = matches.get(i);
                            for (var k : m.validKeys()) {
                                this.substitutedKeys.add(k);
                                var list = this.substitutingConsumersByKey.computeIfAbsent(k, ignored -> new ObjectArrayList<>(2));
                                if (!list.contains(m.task())) {
                                    list.add(m.task());
                                    this.substitutingConsumerCounts.addTo(k, 1);
                                }
                                if (!k.equals(m.primary())) {
                                    if (this.nonPrimarySubstitutedKeys == null) this.nonPrimarySubstitutedKeys = new ObjectOpenHashSet<>();
                                    this.nonPrimarySubstitutedKeys.add(k);
                                }
                            }
                        }
                    }
                }
            }
        }
        initUpstreamOfSubAndZeroNetPairs();
    }

    private record NativeSubSlotMatch(Task task, AEKey primary, ObjectOpenHashSet<AEKey> validKeys) {
    }

    private record NativeSubProbeResult(@Nullable ObjectArrayList<NativeSubSlotMatch> matches,
                                        @Nullable ObjectOpenHashSet<AEKey> extraDynamicKeys,
                                        Reference2ObjectOpenHashMap<IPatternDetails.IInput, ObjectArrayList<GenericStack>> candidates) {
    }

    private void initUpstreamOfSubAndZeroNetPairs() {
        if (this.hasAnySubstituting) {
            var producersByKey = new Object2ObjectOpenHashMap<AEKey, ObjectArrayList<Task>>();
            for (int i = 0, n = this.tasks.size(); i < n; i++) {
                var t = (Task) this.taskElements[i];
                for (int o = 0; o < t.outputCount; o++) {
                    producersByKey.computeIfAbsent(((GenericStack) t.outputs[o]).what(),
                        ignored -> new ObjectArrayList<>(1)).add(t);
                }
            }
            var queue = new ObjectArrayList<AEKey>();
            var visited = new ObjectOpenHashSet<AEKey>();
            if (this.substitutedKeys != null) {
                for (var k : this.substitutedKeys) {
                    if (visited.add(k)) queue.add(k);
                }
            }
            for (int q = 0; q < queue.size(); q++) {
                var k = queue.get(q);
                var producers = producersByKey.get(k);
                if (producers == null) continue;
                for (int p = 0, pSize = producers.size(); p < pSize; p++) {
                    var prod = producers.get(p);
                    if (prod.ownExactUnitDemand == null) continue;
                    for (var it = Object2LongMaps.fastIterator(prod.ownExactUnitDemand); it.hasNext(); ) {
                        var inKey = it.next().getKey();
                        if (visited.add(inKey)) queue.add(inKey);
                    }
                }
            }
            if (!visited.isEmpty()) {
                this.upstreamOfCycleOrSubKeys = visited;
            }
        }
        if (this.seeds.hasMultiPatternCycles()) {
            detectZeroNetPairs();
        }
    }

    private void detectZeroNetPairs() {
        var componentSizes = new it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap();
        for (int i = 0, n = this.tasks.size(); i < n; i++) {
            var t = (Task) this.taskElements[i];
            if (!this.seeds.isCyclicPattern(t.pattern)) continue;
            componentSizes.addTo(this.seeds.componentId(t.pattern), 1);
        }
        var singleEdge = new ObjectArrayList<Task>();
        var singleInKey = new ObjectArrayList<AEKey>();
        var singleInAmt = new it.unimi.dsi.fastutil.longs.LongArrayList();
        var singleOutKey = new ObjectArrayList<AEKey>();
        var singleOutAmt = new it.unimi.dsi.fastutil.longs.LongArrayList();
        for (int i = 0, n = this.tasks.size(); i < n; i++) {
            var t = (Task) this.taskElements[i];
            if (!this.seeds.isCyclicPattern(t.pattern) || this.seeds.isSinglePatternCycle(t.pattern)) continue;
            // Only isolated 2-pattern SCCs have no same-SCC sibling that could bypass CraftingSeedReservations
            // and drain X/Y ahead of the pair on the real CPU. Larger SCCs fall back conservatively.
            if (componentSizes.get(this.seeds.componentId(t.pattern)) != 2) continue;
            if (t.pattern instanceof IAssemblerPattern || PseudoPatternDetails.isPseudo(t.pattern) || t.substituting) continue;
            if (t.outputCount != 1 || t.inputs.length != 1) continue;
            var transition = transitionOf(t);
            if (!transition.canBatch() || transition.isUnknownConservative()) continue;
            var in = t.inputs[0];
            var possible = in.possibleInputs();
            if (possible.length != 1 || candidates(in).size() != 1) continue;
            var inKey = possible[0].what();
            if (in.getRemainingKey(inKey) != null) continue;
            long inAmt = KeyAmounts.multiply(inKey, possible[0].amount(), in.getMultiplier());
            var out = (GenericStack) t.outputs[0];
            if (inAmt <= 0L || out.amount() <= 0L || inKey.equals(out.what())) continue;
            singleEdge.add(t);
            singleInKey.add(inKey);
            singleInAmt.add(inAmt);
            singleOutKey.add(out.what());
            singleOutAmt.add(out.amount());
        }
        int m = singleEdge.size();
        if (m < 2) return;
        var used = new boolean[m];
        for (int i = 0; i < m; i++) {
            if (used[i]) continue;
            var f = singleEdge.get(i);
            var x = singleInKey.get(i);
            long a = singleInAmt.getLong(i);
            var y = singleOutKey.get(i);
            long b = singleOutAmt.getLong(i);
            for (int j = i + 1; j < m; j++) {
                if (used[j]) continue;
                var r = singleEdge.get(j);
                if (this.seeds.componentId(f.pattern) != this.seeds.componentId(r.pattern)) continue;
                if (!singleInKey.get(j).equals(y) || !singleOutKey.get(j).equals(x)) continue;
                var spec = ZeroNetCycleHelper.tryBuildPair(f.id, r.id, x, a, y, b,
                    singleInAmt.getLong(j), singleOutAmt.getLong(j));
                if (spec != null) {
                    if (this.zeroNetPairs == null) this.zeroNetPairs = new ObjectArrayList<>(2);
                    this.zeroNetPairs.add(spec);
                    used[i] = true;
                    used[j] = true;
                    break;
                }
            }
        }
    }

    private void consumeExactDemand(Task task, long crafts) {
        if (task.ownExactUnitDemand == null || crafts <= 0L) return;
        if (this.allExactDemand != null) {
            decrementDemandMap(this.allExactDemand, task.ownExactUnitDemand, crafts, false, task.id);
        }
        if (this.remainingExactDemand != null) {
            decrementDemandMap(this.remainingExactDemand, task.ownExactUnitDemand, crafts, true, task.id);
        }
    }

    private void decrementDemandMap(AEKey2LongMap map, AEKey2LongMap unitDemand, long crafts,
                                    boolean wakeOnChange, int sourceTaskId) {
        for (var it = Object2LongMaps.fastIterator(unitDemand); it.hasNext(); ) {
            var e = it.next();
            var key = e.getKey();
            long cur = map.getLong(key);
            if (cur <= 0L) continue;
            long sub = LongMath.saturatedMultiply(e.getLongValue(), crafts);
            long next = cur > sub ? cur - sub : 0L;
            if (next == 0L) map.removeLong(key);
            else map.put(key, next);
            if (wakeOnChange && this.wakeups != null) {
                this.wakeups.onPositiveDelta(key, sourceTaskId);
            }
        }
    }

    private long protectedExactDemandFor(Task task, AEKey key) {
        return otherDemandInMap(this.remainingExactDemand, task, key);
    }

    private long otherExactDemandFor(Task task, AEKey key) {
        return otherDemandInMap(this.allExactDemand, task, key);
    }

    private static long otherDemandInMap(@Nullable AEKey2LongMap map, Task task, AEKey key) {
        if (map == null) return 0L;
        long total = map.getLong(key);
        if (total <= 0L) return 0L;
        if (task.ownExactUnitDemand != null && task.remaining > 0L) {
            long own = LongMath.saturatedMultiply(task.ownExactUnitDemand.getLong(key), task.remaining);
            total = total > own ? total - own : 0L;
        }
        return total;
    }

    private boolean hasActiveCyclicConsumer(AEKey key, Task exclude) {
        if (this.cyclicConsumersByKey == null) return false;
        var list = this.cyclicConsumersByKey.get(key);
        if (list == null) return false;
        for (int i = 0, n = list.size(); i < n; i++) {
            var t = list.get(i);
            if (t != exclude && t.remaining > 0L) return true;
        }
        return false;
    }

    private boolean hasActiveSubstitutingConsumer(AEKey key, @Nullable Task exclude) {
        if (this.substitutedKeys == null || !this.substitutedKeys.contains(key)) return false;
        if (this.substitutingConsumersByKey == null) return true;
        var list = this.substitutingConsumersByKey.get(key);
        if (list == null) return true; // Matched via fuzzy probe for a native substituting task.
        for (int i = 0, n = list.size(); i < n; i++) {
            var t = list.get(i);
            if (t != exclude && t.remaining > 0L) return true;
        }
        return false;
    }

    private boolean hasOtherRemainingInCycle(Task task) {
        if (!this.seeds.isCyclicPattern(task.pattern)) return false;
        int cid = this.seeds.componentId(task.pattern);
        for (int i = 0, n = this.tasks.size(); i < n; i++) {
            var other = (Task) this.taskElements[i];
            if (other != task && other.remaining > 0L && this.seeds.componentId(other.pattern) == cid) {
                return true;
            }
        }
        return false;
    }

    private boolean isKeyUncontested(Task task, AEKey key) {
        if (this.hasAnySubstituting && this.keysByGroupVersion != this.initialKeysByGroupVersion) return false;
        if (reserved(task, key) > 0L) return false;
        if (hasActiveCyclicConsumer(key, task)) return false;
        if (this.dynamicConsumedKeys != null && this.dynamicConsumedKeys.contains(key)) return false;
        if (hasActiveSubstitutingConsumer(key, task.substituting ? task : null)) return false;
        return this.contestedFuzzyGroups == null || !this.contestedFuzzyGroups.contains(key.getPrimaryKey());
    }

    private long batchAvailableForKey(Task task, AEKey key) {
        long available = this.inventory.getLong(key) - reserved(task, key);
        if (available <= 0L) return 0L;
        boolean mustProtectOthers = task.substituting
            || (this.contestedKeys != null && this.contestedKeys.contains(key)
                && this.producedKeys != null && this.producedKeys.contains(key)
                && (this.recordRequiredStockMode
                    || (this.upstreamOfCycleOrSubKeys != null && this.upstreamOfCycleOrSubKeys.contains(key))));
        if (mustProtectOthers) {
            available -= otherExactDemandFor(task, key);
        }
        return Math.max(0L, available);
    }

    private boolean isOutputUncontestedForSubstitution(AEKey key) {
        if (this.hasAnySubstituting && this.keysByGroupVersion != this.initialKeysByGroupVersion) return false;
        if (this.contestedFuzzyGroups != null && this.contestedFuzzyGroups.contains(key.getPrimaryKey())) return false;
        if (!hasActiveSubstitutingConsumer(key, null)) return true;
        // A primary candidate whose sole consumer in the plan is a single substituting task can safely be
        // batched ahead: no other consumer can be starved, and producing the #1 preferred candidate preserves priority.
        return (this.nonPrimarySubstitutedKeys == null || !this.nonPrimarySubstitutedKeys.contains(key))
            && this.consumerCounts != null && this.consumerCounts.getInt(key) == 1;
    }

    /**
     * A component containing just this recipe cannot wait on another member to return its seed. The same holds for
     * a recipe that returns every input itself, even if other recipes share its catalyst. Finish its available
     * sequential crafts in one arithmetic step; consumers outside the component already preserve its seed. This
     * avoids billions of alternating grow/consume passes, without allocating a schedule or assuming instant CPU IO.
     */
    private boolean repeatIndependentCycle(Task task, Taken taken) {
        if (!this.independentCycleBatches || !taken.exact || task.remaining <= 0 || task.pattern instanceof IAssemblerPattern)
            return false;
        var transition = transitionOf(task);
        if (transition.isUnknownConservative()) return false;
        if (!this.seeds.isCyclicPattern(task.pattern) && task.substituting) return false;
        for (var input : task.inputs) {
            if (candidates(input).size() != 1) return false;
        }
        var delta = this.batchDelta;
        delta.clear();
        taken.keys.forEachEntry((key, amount) -> delta.addTo(key, -amount));
        taken.containers.forEachEntry(delta::addTo);
        for (int outputIndex = 0; outputIndex < task.outputCount; outputIndex++) {
            var output = (GenericStack) task.outputs[outputIndex];
            delta.addTo(output.what(), output.amount());
        }
        boolean acyclicLocalBatch = false;
        if (!this.seeds.isSinglePatternCycle(task.pattern)) {
            boolean stillInActiveCycle = this.seeds.isCyclicPattern(task.pattern) && hasOtherRemainingInCycle(task);
            if (stillInActiveCycle) {
                // No net consumption means batching cannot deprive a sibling of any input. Recipes that consume
                // fuel or transform circulating materials still require the original interleaved validation.
                for (long change : delta.values()) if (change < 0) return false;
            } else if (!this.recordDispatchOrder) {
                // Acyclic (or cycle-tail) fixed processing tasks can safely batch when inputs do not contend
                // with active cycles, substituting slots, or dynamic recipes, and outputs do not feed a
                // substituting slot. Shared acyclic intermediates respect external exact demand when required.
                for (var it = Object2LongMaps.fastIterator(delta); it.hasNext(); ) {
                    var e = it.next();
                    long ch = e.getLongValue();
                    if (ch < 0L && !isKeyUncontested(task, e.getKey())) return false;
                    if (ch > 0L && !isOutputUncontestedForSubstitution(e.getKey())) return false;
                }
                acyclicLocalBatch = true;
            } else if (this.seeds.isCyclicPattern(task.pattern)) {
                for (long change : delta.values()) if (change < 0) return false;
            }
        }
        long repeats = task.remaining;
        for (var iterator = Object2LongMaps.fastIterator(taken.keys); iterator.hasNext(); ) {
            var entry = iterator.next();
            var key = entry.getKey();
            long available = acyclicLocalBatch ? batchAvailableForKey(task, key)
                : this.inventory.getLong(key) - reserved(task, key);
            long required = entry.getLongValue();
            if (available < required) return false;
            long loss = -delta.getLong(key);
            if (loss > 0) repeats = Math.min(repeats, (available - required) / loss + 1);
        }
        for (var iterator = Object2LongMaps.fastIterator(delta); iterator.hasNext(); ) {
            var entry = iterator.next();
            long gain = entry.getLongValue();
            if (gain <= 0L) continue;
            long room = Long.MAX_VALUE - this.inventory.getLong(entry.getKey());
            repeats = Math.min(repeats, room / gain);
        }
        if (repeats <= 0) return false;
        for (var iterator = Object2LongMaps.fastIterator(taken.keys); iterator.hasNext(); ) {
            var entry = iterator.next();
            long need = KeyAmounts.add(entry.getKey(), entry.getLongValue(),
                KeyAmounts.multiply(entry.getKey(), Math.max(0, -delta.getLong(entry.getKey())), repeats - 1));
            require(entry.getKey(), need);
        }
        for (var iterator = Object2LongMaps.fastIterator(delta); iterator.hasNext(); ) {
            var entry = iterator.next();
            long change = KeyAmounts.multiply(entry.getKey(), entry.getLongValue(), repeats);
            this.inventory.addTo(entry.getKey(), change);
            this.passDelta.addTo(entry.getKey(), change);
            if (change > 0L && this.wakeups != null) this.wakeups.onPositiveDelta(entry.getKey(), task.id);
        }
        task.remaining -= repeats;
        consumeExactDemand(task, repeats);
        repeatRemainders(task, repeats);
        if (task.consumed != null) addEncodedInputs(task, task.consumed, repeats);
        recordBoundBatch(task, task.lastBoundSlotInputs, repeats, taken.keys, null, null,
            taken.containers, null, null);
        if (acyclicLocalBatch) {
            var prof = CraftingReplayProfile.current();
            if (prof != null) prof.replayLocalComponentBatches.incrementAndGet();
        }
        return true;
    }

    /**
     * Multi-task safe batching for acyclic native {@link AECraftingPattern}s with standard ingredient matching
     * and zero returned items on the already live-validated grid {@code task.lastAssemblerResult}.
     * Custom third-party or custom-{@code matches()} {@link IAssemblerPattern}s and remainder-returning grids
     * stay strictly on conservative step-by-step replay.
     */
    private boolean repeatSafeAssemblerBatch(Task task, Taken taken) {
        if (!this.independentCycleBatches || this.recordDispatchOrder || task.remaining <= 0L) return false;
        if (this.seeds.isCyclicPattern(task.pattern)) return false;
        if (task.pattern.getClass() != AECraftingPattern.class) return false;
        var nativePattern = (AECraftingPattern) task.pattern;
        if (!nativePattern.hasStandardIngredientMatching()) return false;
        var res = task.lastAssemblerResult;
        if (res == null || !res.returned().isEmpty()) return false;
        if (task.substituting && !taken.exact && hasRemainingProducerForPrimaryInputs(task)) return false;

        var delta = this.batchDelta;
        delta.clear();
        res.consumed().forEach((k, amt) -> delta.addTo(k, -amt));
        for (int o = 0; o < task.outputCount; o++) {
            var out = (GenericStack) task.outputs[o];
            delta.addTo(out.what(), out.amount());
        }
        for (var it = Object2LongMaps.fastIterator(delta); it.hasNext(); ) {
            var e = it.next();
            var k = e.getKey();
            long ch = e.getLongValue();
            if (ch < 0L) {
                if (!isKeyUncontested(task, k)) return false;
                if (task.substituting && this.substitutingConsumerCounts != null
                    && this.substitutingConsumerCounts.getInt(k) > 1) {
                    return false;
                }
            } else if (ch > 0L && !isOutputUncontestedForSubstitution(k)) {
                return false;
            }
        }
        long repeats = task.remaining;
        for (var entry : res.consumed()) {
            var key = entry.getKey();
            long required = entry.getLongValue();
            long available = batchAvailableForKey(task, key);
            if (available < required) return false;
            long loss = -delta.getLong(key);
            if (loss > 0L) {
                repeats = Math.min(repeats, (available - required) / loss + 1L);
            }
        }
        for (var it = Object2LongMaps.fastIterator(delta); it.hasNext(); ) {
            var e = it.next();
            long gain = e.getLongValue();
            if (gain <= 0L) continue;
            long room = Long.MAX_VALUE - this.inventory.getLong(e.getKey());
            repeats = Math.min(repeats, room / gain);
        }
        if (repeats <= 0L) return false;
        for (var entry : res.consumed()) {
            var key = entry.getKey();
            long need = KeyAmounts.add(key, entry.getLongValue(),
                KeyAmounts.multiply(key, Math.max(0L, -delta.getLong(key)), repeats - 1L));
            require(key, need);
        }
        for (var it = Object2LongMaps.fastIterator(delta); it.hasNext(); ) {
            var e = it.next();
            long change = KeyAmounts.multiply(e.getKey(), e.getLongValue(), repeats);
            this.inventory.addTo(e.getKey(), change);
            this.passDelta.addTo(e.getKey(), change);
            if (change > 0L && this.wakeups != null) this.wakeups.onPositiveDelta(e.getKey(), task.id);
        }
        if (task.consumed != null) {
            for (var entry : res.consumed()) {
                task.consumed.add(entry.getKey(), KeyAmounts.multiply(entry.getKey(), entry.getLongValue(), repeats));
            }
        }
        recordBoundBatch(task, res.inputs(), repeats, null, res.consumed(), null, null, null, null);
        task.remaining -= repeats;
        consumeExactDemand(task, repeats);
        var prof = CraftingReplayProfile.current();
        if (prof != null) prof.replayAssemblerBatchCrafts.addAndGet(repeats);
        return true;
    }

    private boolean hasRemainingProducerForPrimaryInputs(Task task) {
        for (var input : task.inputs) {
            var possible = input.possibleInputs();
            if (possible.length == 0) continue;
            var primary = possible[0].what();
            for (int i = 0, n = this.tasks.size(); i < n; i++) {
                var other = (Task) this.taskElements[i];
                if (other == task || other.remaining <= 0L) continue;
                for (int o = 0; o < other.outputCount; o++) {
                    if (((GenericStack) other.outputs[o]).what().equals(primary)) return true;
                }
            }
        }
        return false;
    }

    /**
     * Accelerates proven two-pattern bidirectional zero-net conversion cycles without deleting conversion edges.
     * Requires an available bootstrap seed covering one exact minimal integer round-trip {@code (uF, uR)}.
     */
    private boolean tryAccelerateZeroNetPairs(ObjectArrayList<Task> crafted,
                                              @Nullable CraftingReplayProfile.Session prof) {
        boolean any = false;
        var pairs = this.zeroNetPairs;
        if (pairs == null) return false;
        for (int i = 0, n = pairs.size(); i < n; i++) {
            var p = pairs.get(i);
            var f = this.indexedTasks[p.forwardId()];
            var r = this.indexedTasks[p.reverseId()];
            if (f.remaining < p.uForward() || r.remaining < p.uReverse()) continue;
            if (!isOutputUncontestedForSubstitution(p.x()) || !isOutputUncontestedForSubstitution(p.y())) continue;
            if (hasActiveSubstitutingConsumer(p.x(), null) || hasActiveSubstitutingConsumer(p.y(), null)) continue;
            if (this.dynamicConsumedKeys != null
                && (this.dynamicConsumedKeys.contains(p.x()) || this.dynamicConsumedKeys.contains(p.y()))) continue;
            int[] pairIds = p.forwardId() < p.reverseId()
                ? new int[]{p.forwardId(), p.reverseId()} : new int[]{p.reverseId(), p.forwardId()};
            long heldX = this.inventory.getLong(p.x());
            long heldY = this.inventory.getLong(p.y());
            long guardX = this.seeds.reservedOutside(this.patternIds, pairIds, p.x());
            long guardY = this.seeds.reservedOutside(this.patternIds, pairIds, p.y());
            long availX = Math.max(0L, heldX - guardX);
            long availY = Math.max(0L, heldY - guardY);
            // When no CPU dispatchOrder certificate is emitted (e.g. mixed assembler plans), the real CPU enforces
            // only CraftingSeedReservations.protect() (reserving 1 craft = a of X while f>0, and c of Y while r>0).
            // For asymmetric round-trips (uF > 1 or uR > 1), an outside consumer can drain X/Y down to a/c before
            // the pair completes a round-trip unless surplus covers all outside demand as well.
            long outsideDemandX = this.recordDispatchOrder ? 0L : outsideTotalDemandForPair(f, r, p.x());
            long outsideDemandY = this.recordDispatchOrder ? 0L : outsideTotalDemandForPair(f, r, p.y());
            boolean xSafeForStartX = this.recordDispatchOrder || p.uForward() == 1L
                || (outsideDemandX != Long.MAX_VALUE && availX - outsideDemandX >= p.peakX());
            boolean ySafeForStartX = this.recordDispatchOrder || p.uReverse() == 1L
                || (outsideDemandY != Long.MAX_VALUE && availY >= outsideDemandY);
            boolean ySafeForStartY = this.recordDispatchOrder || p.uReverse() == 1L
                || (outsideDemandY != Long.MAX_VALUE && availY - outsideDemandY >= p.peakY());
            boolean xSafeForStartY = this.recordDispatchOrder || p.uForward() == 1L
                || (outsideDemandX != Long.MAX_VALUE && availX >= outsideDemandX);
            // Bootstrap seed proof: must hold at least one full minimal round-trip peak on X or Y with overflow headroom
            // and real-CPU order safety.
            boolean startX = xSafeForStartX && ySafeForStartX
                && availX >= p.peakX() && p.peakY() <= Long.MAX_VALUE - heldY;
            boolean startY = !startX && ySafeForStartY && xSafeForStartY
                && availY >= p.peakY() && p.peakX() <= Long.MAX_VALUE - heldX;
            if (!startX && !startY) continue;
            long cycles = Math.min(f.remaining / p.uForward(), r.remaining / p.uReverse());
            if (cycles <= 0L) continue;
            long fCrafts = Math.multiplyExact(cycles, p.uForward());
            long rCrafts = Math.multiplyExact(cycles, p.uReverse());
            if (startX) {
                require(p.x(), p.peakX());
            } else {
                require(p.y(), p.peakY());
            }
            f.remaining -= fCrafts;
            r.remaining -= rCrafts;
            consumeExactDemand(f, fCrafts);
            consumeExactDemand(r, rCrafts);
            if (f.consumed != null) addEncodedInputs(f, f.consumed, fCrafts);
            if (r.consumed != null) addEncodedInputs(r, r.consumed, rCrafts);
            recordBoundBatch(f, f.lastBoundSlotInputs, fCrafts, null, null, null, null, null, null);
            recordBoundBatch(r, r.lastBoundSlotInputs, rCrafts, null, null, null, null, null, null);
            if (this.recordDispatchOrder) {
                var steps = startX
                    ? List.of(f.step(p.uForward()), r.step(p.uReverse()))
                    : List.of(r.step(p.uReverse()), f.step(p.uForward()));
                addDispatchBatch(new CraftingDispatchOrder.Batch(steps, cycles, true));
            }
            crafted.add(f);
            crafted.add(r);
            if (this.wakeups != null && (f.remaining == 0L || r.remaining == 0L)) {
                this.wakeups.wakeAll();
            }
            if (prof != null) prof.replayZeroNetReductions.incrementAndGet();
            any = true;
        }
        return any;
    }

    /**
     * Exact total remaining demand of all tasks outside {@code (f, r)} on {@code key}.
     * Returns {@link Long#MAX_VALUE} conservatively if any outside active task lacks exact unit demand
     * and can consume {@code key}.
     */
    private long outsideTotalDemandForPair(Task f, Task r, AEKey key) {
        long total = 0L;
        for (int i = 0, n = this.tasks.size(); i < n; i++) {
            var t = (Task) this.taskElements[i];
            if (t == f || t == r || t.remaining <= 0L) continue;
            if (t.ownExactUnitDemand != null) {
                long unit = t.ownExactUnitDemand.getLong(key);
                if (unit > 0L) {
                    total = LongMath.saturatedAdd(total, LongMath.saturatedMultiply(unit, t.remaining));
                }
                continue;
            }
            for (var input : t.inputs) {
                for (var possible : input.possibleInputs()) {
                    if (possible.what().equals(key) || possible.what().getPrimaryKey().equals(key.getPrimaryKey())) {
                        return Long.MAX_VALUE;
                    }
                }
            }
        }
        return total;
    }

    private CraftingReplayWakeups buildWakeups() {
        int count = this.indexedTasks.length;
        var exactLists = new Object2ObjectOpenHashMap<AEKey, IntArrayList>();
        var groupLists = new Object2ObjectOpenHashMap<Object, IntArrayList>();
        long[] alwaysAwake = new long[(count + 63) >>> 6];
        for (int i = 0; i < count; i++) {
            var task = this.indexedTasks[i];
            var transition = transitionOf(task);
            boolean customOrDynamic = transition.isUnknownConservative()
                || (task.pattern instanceof IAssemblerPattern
                    && (task.pattern.getClass() != AECraftingPattern.class
                        || ((AECraftingPattern) task.pattern).hasFluidSubstitutedInput()));
            if (customOrDynamic) {
                alwaysAwake[i >>> 6] |= 1L << i;
                continue;
            }
            var seenExact = new ObjectOpenHashSet<AEKey>(4);
            var seenGroups = task.substituting ? new ObjectOpenHashSet<Object>(4) : null;
            for (var input : task.inputs) {
                if (task.pattern instanceof IAssemblerPattern) {
                    for (var possible : input.possibleInputs()) {
                        var k = possible.what();
                        if (seenExact.add(k)) {
                            exactLists.computeIfAbsent(k, ignored -> new IntArrayList(2)).add(i);
                        }
                        if (seenGroups != null && seenGroups.add(k.getPrimaryKey())) {
                            groupLists.computeIfAbsent(k.getPrimaryKey(), ignored -> new IntArrayList(2)).add(i);
                        }
                    }
                } else {
                    var opts = candidates(input);
                    for (int j = 0, m = opts.size(); j < m; j++) {
                        var k = opts.get(j).what();
                        if (seenExact.add(k)) {
                            exactLists.computeIfAbsent(k, ignored -> new IntArrayList(2)).add(i);
                        }
                        if (seenGroups != null && seenGroups.add(k.getPrimaryKey())) {
                            groupLists.computeIfAbsent(k.getPrimaryKey(), ignored -> new IntArrayList(2)).add(i);
                        }
                    }
                }
            }
        }
        return new CraftingReplayWakeups(count, exactLists, groupLists, alwaysAwake);
    }

    private void repeatPass(ObjectArrayList<Task> crafted, ObjectArrayList<Task> idle) {
        Object[] craftedElements = crafted.elements();
        Object[] idleElements = idle.elements();
        int craftedCount = crafted.size();
        int idleCount = idle.size();
        // A task visited before the crafts that made its inputs waits for the next pass, which then runs differently
        for (int patternIndex = 0; patternIndex < idleCount; patternIndex++) {
            var task = ((Task) idleElements[patternIndex]);
            if (this.wakeups != null && !this.wakeups.isAwakeNext(task.id)) {
                continue;
            }
            if (this.useHeuristicProtection && task.substituting
                && this.remainingExactDemand != null && !this.remainingExactDemand.isEmpty()) {
                return;
            }
            if (takeOnce(task, this.useHeuristicProtection) != null) {
                return;
            }
        }
        long repeats = Long.MAX_VALUE;
        for (int patternIndex = 0; patternIndex < craftedCount; patternIndex++) {
            repeats = Math.min(repeats, ((Task) craftedElements[patternIndex]).remaining);
        }
        for (var iterator = Object2LongMaps.fastIterator(this.passDelta); iterator.hasNext(); ) {
            var entry = iterator.next();
            long delta = entry.getLongValue();
            if (delta >= 0) continue;
            // Every repeat starts with at least what the pass took, so each of its crafts finds its inputs
            long spare = LongMath.saturatedSubtract(LongMath.saturatedSubtract(this.inventory.getLong(entry.getKey()),
                this.passRequired.get(entry.getKey())), this.passReserve.getLong(entry.getKey()));
            repeats = Math.min(repeats, spare < 0 ? 0 : spare / -delta);
        }
        // An idle task must stay idle: stop before any of its short inputs could be covered
        for (int patternIndex = 0; patternIndex < idleCount; patternIndex++) {
            var task = ((Task) idleElements[patternIndex]);
            long enabledAfter = 0;
            boolean canEnable = true;
            for (var input : task.inputs) {
                var possible = input.possibleInputs();
                if (possible.length == 0) continue;
                long held = 0;
                long gained = 0;
                boolean fractionalGain = false;
                var options = candidates(input);
                Object[] optionElements = options.elements();
                for (int candidateIndex = 0, candidateIndexLimit = options.size(); candidateIndex < candidateIndexLimit; candidateIndex++) {
                    var candidate = (GenericStack) optionElements[candidateIndex];
                    long atVisit = LongMath.saturatedAdd(this.inventory.getLong(candidate.what()),
                        task.idlePrefix == null ? 0 : task.idlePrefix.getLong(candidate.what()));
                    held = LongMath.saturatedAdd(held, Math.max(0, LongMath.saturatedSubtract(atVisit,
                        reserved(task, candidate.what()))) / candidate.amount());
                    long gain = Math.max(0, this.passDelta.getLong(candidate.what()));
                    fractionalGain |= gain % candidate.amount() != 0;
                    gained = LongMath.saturatedAdd(gained, gain / candidate.amount());
                }
                long need = input.getMultiplier();
                if (held < need) {
                    if (fractionalGain) {
                        enabledAfter = Math.max(enabledAfter, 1);
                        continue;
                    }
                    if (gained <= 0) {
                        canEnable = false;
                        break;
                    }
                    long deficit = need - held;
                    enabledAfter = Math.max(enabledAfter, deficit / gained + (deficit % gained == 0 ? 0 : 1));
                }
            }
            if (canEnable) repeats = Math.clamp(enabledAfter - 1, 0, repeats);
        }
        if (repeats <= 0 || repeats == Long.MAX_VALUE) {
            return;
        }
        if (this.recordDispatchOrder) addDispatchBatch(new CraftingDispatchOrder.Batch(this.passOrder, repeats, true));
        for (var entry : this.passRequired) {
            long need = KeyAmounts.add(entry.getKey(), entry.getLongValue(),
                KeyAmounts.multiply(entry.getKey(), Math.max(0, -this.passDelta.getLong(entry.getKey())), repeats - 1));
            require(entry.getKey(), need);
        }
        for (int patternIndex = 0; patternIndex < craftedCount; patternIndex++) {
            var task = ((Task) craftedElements[patternIndex]);
            task.remaining -= repeats;
            consumeExactDemand(task, repeats);
            repeatRemainders(task, repeats);
            if (task.consumed != null) {
                if (task.lastAssemblerResult != null) {
                    for (var input : task.lastAssemblerResult.consumed()) {
                        task.consumed.add(input.getKey(), KeyAmounts.multiply(input.getKey(), input.getLongValue(), repeats));
                    }
                } else {
                    addEncodedInputs(task, task.consumed, repeats);
                }
            }
            recordBoundBatch(task,
                task.lastAssemblerResult != null ? task.lastAssemblerResult.inputs() : task.lastBoundSlotInputs,
                repeats,
                null,
                task.lastAssemblerResult != null ? task.lastAssemblerResult.consumed() : null,
                null,
                null,
                task.lastReturns,
                null);
        }
        for (var iterator = Object2LongMaps.fastIterator(this.passDelta); iterator.hasNext(); ) {
            var entry = iterator.next();
            long delta = KeyAmounts.multiply(entry.getKey(), entry.getLongValue(), repeats);
            this.inventory.addTo(entry.getKey(), delta);
            if (delta > 0L && this.wakeups != null) this.wakeups.onPositiveDelta(entry.getKey(), Integer.MAX_VALUE);
        }
    }

    private void apply(Task task, Taken taken) {
        if (!taken.containers.isEmpty()) {
            var returned = this.remainderAllocations.computeIfAbsent(task.pattern, p -> KeyCounter.checked());
            taken.containers.forEachEntry(returned::add);
            if (task.lastReturns == null) task.lastReturns = KeyCounter.checked();
            task.lastReturns.clear();
            taken.containers.forEachEntry(task.lastReturns::add);
        } else if (task.lastReturns != null) task.lastReturns.clear();
        // Store only deviations from encoded inputs, aggregated per recipe/key. Fixed-input plans need no trace,
        // and repeated passes add a count rather than one allocation record per craft.
        if (!taken.exact && task.consumed == null) {
            task.consumed = KeyCounter.checked();
            addEncodedInputs(task, task.consumed, task.total - task.remaining);
            if (this.inputAllocations == null) this.inputAllocations = new Object2ObjectOpenHashMap<>();
            this.inputAllocations.put(task.pattern, task.consumed);
        }
        taken.keys.forEachEntry((key, amount) -> {
            if (task.consumed != null) task.consumed.add(key, amount);
            this.passReserve.put(key, Math.max(this.passReserve.getLong(key), reserved(task, key)));
            applyTaken(key, amount);
        });
        taken.containers.forEachEntry((key, amount) -> {
            applyContainer(key, amount);
            if (amount > 0L && this.wakeups != null) this.wakeups.onPositiveDelta(key, task.id);
        });
        for (int i = 0, iLimit = task.outputCount; i < iLimit; i++) {
            var output = ((GenericStack) task.outputs[i]);
            this.inventory.addTo(output.what(), output.amount());
            this.passDelta.addTo(output.what(), output.amount());
            if (output.amount() > 0L && this.wakeups != null) this.wakeups.onPositiveDelta(output.what(), task.id);
        }
        recordBoundBatch(task,
            task.lastAssemblerResult != null ? task.lastAssemblerResult.inputs() : task.lastBoundSlotInputs,
            1L, taken.keys, null, null, taken.containers, null, null);
    }

    private void repeatRemainders(Task task, long repeats) {
        if (task.lastReturns == null || task.lastReturns.isEmpty()) return;
        var returned = this.remainderAllocations.get(task.pattern);
        task.lastReturns.forEach((key, count) -> returned.add(key, KeyAmounts.multiply(key, count, repeats)));
    }

    private void applyTaken(AEKey key, long amount) {
        require(key, amount);
        this.passRequired.set(key, Math.max(this.passRequired.get(key),
            KeyAmounts.subtract(key, amount, this.passDelta.getLong(key))));
        this.inventory.addTo(key, -amount);
        this.passDelta.addTo(key, -amount);
        this.passTaken.addTo(key, amount);
    }

    private void require(AEKey key, long amount) {
        if (this.initialInventory == null) return;
        long fromInitial = KeyAmounts.add(key, amount,
            KeyAmounts.subtract(key, this.initialInventory.getLong(key), this.inventory.getLong(key)));
        this.required.set(key, Math.max(this.required.get(key), fromInitial));
    }

    private void applyContainer(AEKey key, long amount) {
        index(key);
        this.inventory.addTo(key, amount);
        this.passDelta.addTo(key, amount);
    }

    // One replay task, one decoded pattern. Only an exact stock failure has a complete
    // dependency set. Do not memoize a rejected grid, a callback failure or a search limit.
    static final class ExactDemand {
        private final IPatternDetails.IInput[] slots;
        private final GenericStack[] templates;
        private final KeyCounter needed = KeyCounter.checked();

        private ExactDemand(IPatternDetails.IInput[] inputs) {
            slots = inputs.clone();
            templates = new GenericStack[inputs.length];
        }

        static @Nullable ExactDemand capture(AECraftingPattern pattern) {
            if (pattern.getClass() != AECraftingPattern.class) return null;
            var demand = new ExactDemand(pattern.getInputs());
            for (int i = 0; i < demand.slots.length; i++) {
                var input = demand.slots[i];
                var stack = pattern.exactCandidate(input);
                if (stack == null || stack.amount() <= 0 || input.getMultiplier() <= 0) return null;
                demand.templates[i] = stack;
                long units = input.getMultiplier();
                if (stack.amount() > (Long.MAX_VALUE - demand.needed.get(stack.what())) / units) return null;
                demand.needed.add(stack.what(), stack.amount() * units);
            }
            return demand;
        }

        boolean insufficient(AECraftingPattern pattern, ICraftingInventory stock) {
            var current = pattern.getInputs();
            if (current.length != slots.length) return false;
            for (int i = 0; i < slots.length; i++) {
                if (current[i] != slots[i] || pattern.exactCandidate(current[i]) != templates[i]) return false;
            }
            // Re-prove against current net stock, including cycle reservations, on every visit.
            // No generation counter or stale partial missing set can suppress a newly feasible craft.
            for (var e : needed) {
                long n = e.getLongValue();
                if (stock.extract(e.getKey(), n, Actionable.SIMULATE) < n) return true;
            }
            return false;
        }
    }

    // What one craft takes from the current inventory, or null when it cannot run
    private @Nullable Taken takeOnce(Task task, boolean protectExactDemand) {
        boolean applyHeuristic = protectExactDemand && task.substituting
            && this.remainingExactDemand != null && !this.remainingExactDemand.isEmpty();
        var pattern = task.pattern;
        if (pattern instanceof IAssemblerPattern assembler && CraftingCalculation.isCalculationThread()) {
            var stockView = applyHeuristic ? protectedView(task) : view(task);
            if (task.assemblerSimulation != null && task.demand != null
                && task.demand.insufficient((AECraftingPattern) pattern, stockView)) return null;
            if (task.assemblerSimulation == null)
                task.assemblerSimulation = this.calculation.assemblerSimulation(assembler);
        }
        var keys = this.takenKeys;
        var containers = this.takenContainers;
        keys.clear();
        containers.clear();
        if (pattern instanceof IAssemblerPattern assembler) {
            if (task.assemblerSimulation == null)
                task.assemblerSimulation = this.calculation.assemblerSimulation(assembler);
            var stockView = applyHeuristic ? protectedView(task) : view(task);
            var result = task.assemblerSimulation.select(stockView, false);
            if (result == null) return null;
            task.lastAssemblerResult = result;
            result.consumed().forEach(keys::addTo);
            result.returned().forEach(containers::addTo);
            boolean exact = true;
            for (int i = 0, iLimit = result.inputs().size(); i < iLimit; i++) {
                for (var stack : result.inputs().get(i)) {
                    if (!stack.what().equals(task.inputs[i].possibleInputs()[0].what())) exact = false;
                }
            }
            this.taken.exact = exact;
            return this.taken;
        }
        var inputs = task.inputs;
        boolean exact = true;
        boolean captureBindings = task.substituting || task.lastBoundSlotInputs == null;
        ObjectArrayList<List<GenericStack>> boundSlots = captureBindings
            ? new ObjectArrayList<>(inputs.length) : null;
        for (IPatternDetails.IInput input : inputs) {
            if (input.possibleInputs().length == 0) {
                if (boundSlots != null) boundSlots.add(List.of());
                continue;
            }
            // Counted in templates, each one stack of its candidate, see CraftingCpuHelper#extractPatternInputs
            long need = input.getMultiplier();
            var first = input.possibleInputs()[0].what();
            var options = candidates(input);
            Object[] optionElements = options.elements();
            ObjectArrayList<GenericStack> slotBag = boundSlots != null ? new ObjectArrayList<>(1) : null;
            for (int candidateIndex = 0, candidateIndexLimit = options.size(); candidateIndex < candidateIndexLimit; candidateIndex++) {
                var candidate = (GenericStack) optionElements[candidateIndex];
                long per = candidate.amount();
                long protectedNeed = applyHeuristic ? protectedExactDemandFor(task, candidate.what()) : 0L;
                long available = this.inventory.getLong(candidate.what()) - keys.getLong(candidate.what())
                    - reserved(task, candidate.what()) - protectedNeed;
                long templates = Math.min(Math.max(0, available) / per, need);
                if (templates <= 0) continue;
                if (!candidate.what().equals(first) || templates < need) {
                    exact = false;
                }
                long takenAmount = templates * per;
                keys.addTo(candidate.what(), takenAmount);
                if (slotBag != null) slotBag.add(new GenericStack(candidate.what(), takenAmount));
                var container = input.getRemainingKey(candidate.what());
                if (container != null) {
                    containers.addTo(container, templates);
                }
                need -= templates;
                if (need <= 0) break;
            }
            if (need > 0) {
                return null;
            }
            if (boundSlots != null) boundSlots.add(slotBag);
        }
        if (boundSlots != null) {
            task.lastBoundSlotInputs = boundSlots;
        }
        this.taken.exact = exact;
        return this.taken;
    }

    private ICraftingInventory view(Task task) {
        if (task.view == null) task.view = new CraftingAssemblerSimulation.IndexedInventory() {
            public void insert(AEKey key, long amount, Actionable mode) {
                throw new UnsupportedOperationException();
            }

            public long extract(AEKey key, long amount, Actionable mode) {
                if (mode != Actionable.SIMULATE) throw new UnsupportedOperationException();
                return Math.clamp(inventory.getLong(key) - reserved(task, key), 0, amount);
            }

            public Iterable<AEKey> findFuzzyTemplates(AEKey key) {
                var group = keysByGroup.get(key.getPrimaryKey());
                return group == null ? List.of() : group;
            }
        };
        return task.view;
    }

    private ICraftingInventory protectedView(Task task) {
        if (task.protectedView == null) task.protectedView = new CraftingAssemblerSimulation.IndexedInventory() {
            public void insert(AEKey key, long amount, Actionable mode) {
                throw new UnsupportedOperationException();
            }

            public long extract(AEKey key, long amount, Actionable mode) {
                if (mode != Actionable.SIMULATE) throw new UnsupportedOperationException();
                long blocked = LongMath.saturatedAdd(reserved(task, key), protectedExactDemandFor(task, key));
                return Math.clamp(inventory.getLong(key) - blocked, 0, amount);
            }

            public Iterable<AEKey> findFuzzyTemplates(AEKey key) {
                var group = keysByGroup.get(key.getPrimaryKey());
                return group == null ? List.of() : group;
            }
        };
        return task.protectedView;
    }

    // What each planned craft that cannot run lacks, scaling unproduced acyclic zero-remainder leaf shortages
    // across task.remaining so lacking() resolves bulk deficits in O(1) replay attempts while keeping cycles,
    // intermediates, and remainder/tool chains strictly single-craft safe.
    private KeyCounter shortages() {
        var result = KeyCounter.checked();
        var producedByRemaining = new ObjectOpenHashSet<AEKey>();
        var producedGroupsByRemaining = new ObjectOpenHashSet<Object>();
        for (int i = 0, iLimit = this.tasks.size(); i < iLimit; i++) {
            var t = (Task) this.taskElements[i];
            if (t.remaining <= 0L) continue;
            for (int o = 0; o < t.outputCount; o++) {
                var k = ((GenericStack) t.outputs[o]).what();
                producedByRemaining.add(k);
                producedGroupsByRemaining.add(k.getPrimaryKey());
            }
            if (t.pattern instanceof IAssemblerPattern) {
                var rems = this.remainderAllocations.get(t.pattern);
                if (rems != null) {
                    for (var k : rems.keySet()) {
                        producedByRemaining.add(k);
                        producedGroupsByRemaining.add(k.getPrimaryKey());
                    }
                }
            } else {
                for (var in : t.inputs) {
                    for (var p : in.possibleInputs()) {
                        var rem = in.getRemainingKey(p.what());
                        if (rem != null) {
                            producedByRemaining.add(rem);
                            producedGroupsByRemaining.add(rem.getPrimaryKey());
                        }
                    }
                }
            }
        }
        var claimedForScale = new AEKey2LongMap.OpenHashMap();
        var reserved = this.takenKeys;
        for (int i = 0, iLimit = this.tasks.size(); i < iLimit; i++) {
            var task = ((Task) this.taskElements[i]);
            if (task.remaining <= 0) continue;
            boolean taskAcyclic = task.remaining > 1L && !this.seeds.isCyclicPattern(task.pattern);
            if (task.assemblerSimulation != null) {
                var choice = task.assemblerSimulation.select(view(task), true);
                if (choice != null) {
                    boolean canScaleTask = taskAcyclic
                        && choice.returned().isEmpty()
                        && !this.seeds.hasDefaultRemainders(task.pattern)
                        && task.pattern.getClass() == AECraftingPattern.class
                        && ((AECraftingPattern) task.pattern).hasStandardIngredientMatching();
                    choice.consumed().forEach((key, amount) -> {
                        long oneCraftShortage = amount - view(task).extract(key, amount, Actionable.SIMULATE);
                        if (oneCraftShortage <= 0L) return;
                        if (canScaleTask && canScaleLeafShortage(task, key, producedByRemaining, producedGroupsByRemaining)) {
                            long held = view(task).extract(key, Long.MAX_VALUE, Actionable.SIMULATE);
                            long avail = Math.max(0L, held - claimedForScale.getLong(key));
                            long totalNeed = KeyAmounts.multiply(key, amount, task.remaining);
                            long usedAvail = Math.min(totalNeed, avail);
                            if (usedAvail > 0L) claimedForScale.addTo(key, usedAvail);
                            long scaled = totalNeed - usedAvail;
                            if (scaled > 0L) {
                                result.add(key, scaled);
                                return;
                            }
                        }
                        result.add(key, oneCraftShortage);
                    });
                    continue;
                }
            }
            reserved.clear();
            var unitDeficitPerKey = taskAcyclic ? new AEKey2LongMap.OpenHashMap() : null;
            for (var input : task.inputs) {
                var possible = input.possibleInputs();
                if (possible.length == 0) continue;
                long need = input.getMultiplier();
                var options = candidates(input);
                Object[] optionElements = options.elements();
                for (int candidateIndex = 0, candidateIndexLimit = options.size(); candidateIndex < candidateIndexLimit; candidateIndex++) {
                    var candidate = (GenericStack) optionElements[candidateIndex];
                    long available = this.inventory.getLong(candidate.what()) - reserved.getLong(candidate.what())
                        - reserved(task, candidate.what());
                    long templates = Math.min(Math.max(0, available) / candidate.amount(), need);
                    if (templates > 0) {
                        reserved.addTo(candidate.what(), templates * candidate.amount());
                        need -= templates;
                    }
                    if (need <= 0) break;
                }
                if (need > 0) {
                    var first = possible[0];
                    long singleLack = KeyAmounts.multiply(first.what(), need, first.amount());
                    if (unitDeficitPerKey != null && input.getRemainingKey(first.what()) == null
                        && !(task.pattern instanceof IAssemblerPattern)
                        && canScaleLeafShortage(task, first.what(), producedByRemaining, producedGroupsByRemaining)) {
                        long fullPerCraft = KeyAmounts.multiply(first.what(), input.getMultiplier(), first.amount());
                        unitDeficitPerKey.addTo(first.what(), fullPerCraft);
                    } else {
                        result.add(first.what(), singleLack);
                    }
                }
            }
            if (unitDeficitPerKey != null && !unitDeficitPerKey.isEmpty()) {
                for (var it = Object2LongMaps.fastIterator(unitDeficitPerKey); it.hasNext(); ) {
                    var e = it.next();
                    var key = e.getKey();
                    long perCraft = e.getLongValue();
                    long held = Math.max(0L, this.inventory.getLong(key) - reserved(task, key));
                    long avail = Math.max(0L, held - claimedForScale.getLong(key));
                    long totalNeed = KeyAmounts.multiply(key, perCraft, task.remaining);
                    long usedAvail = Math.min(totalNeed, avail);
                    if (usedAvail > 0L) claimedForScale.addTo(key, usedAvail);
                    long scaled = totalNeed - usedAvail;
                    if (scaled > 0L) result.add(key, scaled);
                }
            }
        }
        return result;
    }

    private boolean canScaleLeafShortage(Task task, AEKey key,
                                         ObjectOpenHashSet<AEKey> producedByRemaining,
                                         ObjectOpenHashSet<Object> producedGroupsByRemaining) {
        if (this.seeds.hasSeed(key) || producedByRemaining.contains(key)) {
            return false;
        }
        if (task.substituting) {
            if (task.pattern.getClass() == AECraftingPattern.class || !(task.pattern instanceof IAssemblerPattern)) {
                boolean matchedAnySlot = false;
                for (var input : task.inputs) {
                    var opts = this.candidates.get(input);
                    if (opts == null) {
                        // Fall back conservatively to fuzzy group if slot candidates were not precomputed.
                        return canScaleFuzzyGroup(key, producedGroupsByRemaining);
                    }
                    boolean containsKey = false;
                    for (int i = 0, n = opts.size(); i < n; i++) {
                        if (opts.get(i).what().equals(key)) {
                            containsKey = true;
                            break;
                        }
                    }
                    if (!containsKey) continue;
                    matchedAnySlot = true;
                    for (int i = 0, n = opts.size(); i < n; i++) {
                        var other = opts.get(i).what();
                        if (producedByRemaining.contains(other)) return false;
                        if (!other.equals(key) && this.inventory.getLong(other) > 0L) return false;
                    }
                }
                if (matchedAnySlot) return true;
            }
            return canScaleFuzzyGroup(key, producedGroupsByRemaining);
        }
        return true;
    }

    private boolean canScaleFuzzyGroup(AEKey key, ObjectOpenHashSet<Object> producedGroupsByRemaining) {
        var groupKey = key.getPrimaryKey();
        if (producedGroupsByRemaining.contains(groupKey)) return false;
        var group = this.keysByGroup.get(groupKey);
        if (group != null) {
            for (int i = 0, n = group.size(); i < n; i++) {
                var other = group.get(i);
                if (!other.equals(key) && this.inventory.getLong(other) > 0L) {
                    return false;
                }
            }
        }
        return true;
    }

    // The possible stacks of an input in order, each followed by the other keys of its fuzzy group it accepts
    private ObjectArrayList<GenericStack> candidates(IPatternDetails.IInput input) {
        var result = this.candidates.get(input);
        if (result == null) {
            if (CraftingCalculation.isCalculationThread() && !this.exactInputs.contains(input)) {
                result = CraftingCalculation.runOnMainThread(() -> computeCandidates(input));
            } else {
                result = computeCandidates(input);
            }
            this.candidates.put(input, result);
        }
        return result;
    }

    private ObjectArrayList<GenericStack> computeCandidates(IPatternDetails.IInput input) {
        var list = new ObjectArrayList<GenericStack>(input.possibleInputs().length);
        for (var possible : input.possibleInputs()) {
            list.add(possible);
            var group = this.keysByGroup.get(possible.what().getPrimaryKey());
            if (group == null) continue;
            Object[] groupElements = group.elements();
            for (int keyIndex = 0, keyIndexLimit = group.size(); keyIndex < keyIndexLimit; keyIndex++) {
                var key = (AEKey) groupElements[keyIndex];
                if (!key.equals(possible.what()) && input.isValid(key, this.level)) {
                    list.add(new GenericStack(key, possible.amount()));
                }
            }
        }
        return list;
    }

    private static final class WindowGroup {
        // At most 64 leaf passes, 32 disjoint pairs, 16 groups of four, and so on.
        // A shifted window can evict a slot, but reuse always requires the identical end pass.
        final ReplayPass[] ends = new ReplayPass[2 * WINDOW_SIZE - 1];
        final WindowSummary[] cache = new WindowSummary[ends.length];
        final WindowSummary[] last = new WindowSummary[Integer.numberOfTrailingZeros(WINDOW_SIZE) + 1];

        int slot(int id, int level) {
            int mask = (WINDOW_SIZE >> level) - 1;
            return mask + ((id >>> level) & mask);
        }
    }

    private static final class ReplayPass {
        final ObjectArrayList<CraftingDispatchOrder.Step> steps;
        final int id;
        final int[] patterns;

        ReplayPass(int id, ObjectArrayList<CraftingDispatchOrder.Step> steps, Reference2IntMap<IPatternDetails> ids) {
            this.id = id;
            this.steps = steps;
            int size = steps.size();
            patterns = new int[size];
            Object[] elements = steps.elements();
            for (int i = 0; i < size; i++)
                patterns[i] = ids.getInt(((CraftingDispatchOrder.Step) elements[i]).pattern());
        }
    }

    private record WindowSummary(WindowCounts counts, @Nullable CraftingFlow flow,
                                 @Nullable WindowSummary left, @Nullable WindowSummary right,
                                 @Nullable ObjectArrayList<CraftingDispatchOrder.Step> steps) {
        private static final WindowSummary EMPTY = new WindowSummary(
            new WindowCounts(new int[0], new long[0]), CraftingFlow.EMPTY, null, null, null);

        void appendSteps(ObjectArrayList<CraftingDispatchOrder.Step> target) {
            if (steps != null) target.addAll(steps);
            else {
                left.appendSteps(target);
                right.appendSteps(target);
            }
        }
    }

    private record WindowCounts(int[] ids, long[] amounts) {
        static WindowCounts merge(WindowCounts a, WindowCounts b) {
            if (Arrays.equals(a.ids, b.ids)) {
                long[] counts = new long[a.ids.length];
                for (int i = 0; i < counts.length; i++) counts[i] = Math.addExact(a.amounts[i], b.amounts[i]);
                return new WindowCounts(a.ids, counts);
            }
            int x = 0, y = 0, size = 0;
            while (x < a.ids.length || y < b.ids.length) {
                if (y == b.ids.length || x < a.ids.length && a.ids[x] < b.ids[y]) x++;
                else if (x == a.ids.length || b.ids[y] < a.ids[x]) y++;
                else {
                    x++;
                    y++;
                }
                size++;
            }
            int[] ids = new int[size];
            long[] amounts = new long[size];
            x = y = 0;
            for (int i = 0; i < size; i++) {
                int id = y == b.ids.length ? a.ids[x] : x == a.ids.length ? b.ids[y] : Math.min(a.ids[x], b.ids[y]);
                long left = x < a.ids.length && a.ids[x] == id ? a.amounts[x++] : 0;
                long right = y < b.ids.length && b.ids[y] == id ? b.amounts[y++] : 0;
                ids[i] = id;
                amounts[i] = Math.addExact(left, right);
            }
            return new WindowCounts(ids, amounts);
        }

        boolean contains(int id) {
            return Arrays.binarySearch(ids, id) >= 0;
        }

        static final class Builder {
            final long[] values;
            final int[] stamps, touched;
            int epoch = 1, size;

            Builder(int size) {
                values = new long[size];
                stamps = new int[size];
                touched = new int[size];
            }

            void clear() {
                size = 0;
                if (++epoch == 0) {
                    Arrays.fill(stamps, 0);
                    epoch = 1;
                }
            }

            void touch(int id) {
                if (stamps[id] != epoch) {
                    stamps[id] = epoch;
                    touched[size++] = id;
                    values[id] = 0;
                }
            }

            void add(int id, long amount) {
                touch(id);
                values[id] = Math.addExact(values[id], amount);
            }

            WindowCounts freeze() {
                int[] ids = Arrays.copyOf(touched, size);
                Arrays.sort(ids);
                long[] amounts = new long[size];
                for (int i = 0; i < size; i++) amounts[i] = values[ids[i]];
                return new WindowCounts(ids, amounts);
            }
        }
    }

    /**
     * What one craft takes. Exact when every input took its first possible stack alone, so the next craft takes the
     * same as long as that stack lasts; otherwise an input that moved on to a later stack may come back to an earlier
     * one as soon as a craft makes it.
     */
    private static final class Taken {
        final AEKey2LongMap keys;
        final AEKey2LongMap containers;
        boolean exact;

        Taken(AEKey2LongMap keys, AEKey2LongMap containers) {
            this.keys = keys;
            this.containers = containers;
        }
    }

    private static final class Task {
        int id;
        final IPatternDetails pattern;
        final IPatternDetails.IInput[] inputs;
        final Object[] outputs;
        final int outputCount;
        final long total;
        private final CraftingDispatchOrder.Step singleStep;
        CraftingFlow flow;
        long remaining;
        KeyCounter consumed;
        KeyCounter lastReturns;
        CraftingAssemblerSimulation assemblerSimulation;
        final @Nullable ExactDemand demand;
        CraftingAssemblerSimulation.Result lastAssemblerResult;
        CraftingAssemblerSimulation.Result previousAssemblerResult;
        ICraftingInventory view;
        @Nullable ICraftingInventory protectedView;
        boolean substituting;
        @Nullable AEKey2LongMap ownExactUnitDemand;
        @Nullable List<List<GenericStack>> lastBoundSlotInputs;
        @Nullable RecipeTransition transition;
        @Nullable ObjectArrayList<BoundBatch> boundBatches;
        AEKey2LongMap idlePrefix;
        private Long2ObjectOpenHashMap<CraftingDispatchOrder.Step> batchSteps;

        private static final class BoundBatch {
            final List<List<GenericStack>> slotInputs;
            long crafts;
            final KeyCounter consumed = new KeyCounter();
            final KeyCounter returned = new KeyCounter();

            BoundBatch(List<List<GenericStack>> slotInputs) {
                this.slotInputs = slotInputs;
            }
        }
        Task(IPatternDetails pattern, long remaining) {
            this.pattern = pattern;
            this.singleStep = new CraftingDispatchOrder.Step(pattern, 1);
            this.inputs = replayInputs(pattern);
            this.demand = pattern instanceof AECraftingPattern nativePattern ? ExactDemand.capture(nativePattern) : null;
            var outputs = read(pattern, pattern::getOutputs);
            if (outputs instanceof ObjectArrayList<?> list) {
                this.outputs = list.elements();
                this.outputCount = list.size();
            } else {
                this.outputs = outputs.toArray();
                this.outputCount = this.outputs.length;
            }
            this.remaining = remaining;
            this.total = remaining;
        }

        CraftingDispatchOrder.Step step(long crafts) {
            if (crafts == 1) return singleStep;
            if (batchSteps == null) batchSteps = new Long2ObjectOpenHashMap<>();
            var step = batchSteps.get(crafts);
            if (step == null) {
                step = new CraftingDispatchOrder.Step(pattern, crafts);
                batchSteps.put(crafts, step);
            }
            return step;
        }
    }

    /**
     * Resource events preserve the original ascending task order and one visit per task in each pass.
     */
    private final class StaticWakeups {
        private final int[][] watchers;
        private long[] current, following;

        StaticWakeups(int materials) {
            var lists = new IntArrayList[materials];
            for (int i = 0; i < indexedTasks.length; i++) {
                for (int key : indexedTasks[i].flow.keys) {
                    if (lists[key] == null) lists[key] = new IntArrayList();
                    lists[key].add(i);
                }
            }
            watchers = new int[materials][];
            for (int i = 0; i < materials; i++) watchers[i] = lists[i] == null ? new int[0] : lists[i].toIntArray();
            current = new long[(indexedTasks.length + 63) >>> 6];
            following = new long[current.length];
            reset();
        }

        int reset() {
            Arrays.fill(current, 0);
            Arrays.fill(following, 0);
            int remaining = 0;
            for (int i = 0; i < indexedTasks.length; i++) {
                if (indexedTasks[i].remaining == 0) continue;
                current[i >>> 6] |= 1L << i;
                remaining++;
            }
            return remaining;
        }

        int takeAfter(int previous) {
            int first = previous + 1, word = first >>> 6;
            if (word >= current.length) return -1;
            long bits = current[word] & (-1L << first);
            while (bits == 0) {
                if (++word == current.length) return -1;
                bits = current[word];
            }
            int id = (word << 6) + Long.numberOfTrailingZeros(bits);
            current[word] &= ~(1L << id);
            return id;
        }

        void changed(int material, int cursor) {
            for (int task : watchers[material])
                if (indexedTasks[task].remaining > 0) {
                    if (task > cursor) current[task >>> 6] |= 1L << task;
                    else next(task);
                }
        }

        void next(int task) {
            following[task >>> 6] |= 1L << task;
        }

        void advance() {
            var old = current;
            current = following;
            following = old;
            Arrays.fill(following, 0);
        }
    }
}
