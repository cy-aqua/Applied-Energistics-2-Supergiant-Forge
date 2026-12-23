package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.crafting.ICraftingPlan;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.crafting.pattern.AEProcessingPattern;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagInt;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.nbt.NBTTagString;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AllocationPlanLifecycleTest {
    private static final AtomicInteger PATTERN_IDS = new AtomicInteger();

    private static AEItemKey iron;
    private static AEItemKey gold;
    private static AEItemKey coal;
    private static AEItemKey diamond;
    private static AEItemKey emerald;
    private static AEItemKey redstone;

    @BeforeAll
    static void bootstrap() {
        CraftingTestNetwork.bootstrap();
        iron = AEItemKey.of(new ItemStack(Items.IRON_INGOT));
        gold = AEItemKey.of(new ItemStack(Items.GOLD_INGOT));
        coal = AEItemKey.of(new ItemStack(Items.COAL));
        diamond = AEItemKey.of(new ItemStack(Items.DIAMOND));
        emerald = AEItemKey.of(new ItemStack(Items.EMERALD));
        redstone = AEItemKey.of(new ItemStack(Items.REDSTONE));
    }

    private static AEProcessingPattern processing(AEKey inKey, long inAmt, AEKey outKey, long outAmt) {
        var def = new ItemStack(Items.PAPER);
        var marker = new NBTTagCompound();
        marker.setInteger("alloc_lifecycle_test_id", PATTERN_IDS.incrementAndGet());
        def.setTagCompound(marker);
        AEProcessingPattern.encode(def, List.of(new GenericStack(inKey, inAmt)),
            List.of(new GenericStack(outKey, outAmt)));
        return new AEProcessingPattern(AEItemKey.of(def));
    }

    private static AllocationPlan.BoundStep boundStep(IPatternDetails pattern,
                                                      long crafts,
                                                      List<List<GenericStack>> slotInputs,
                                                      AllocationPlan.RegionKind kind) {
        return new AllocationPlan.BoundStep(
            pattern,
            crafts,
            slotInputs,
            KeyCounter.checked(),
            KeyCounter.checked(),
            KeyCounter.checked(),
            kind);
    }

    private static AllocationPlan.RegionSummary regionSummary(int id,
                                                              AllocationPlan.RegionKind kind,
                                                              List<IPatternDetails> patterns) {
        return new AllocationPlan.RegionSummary(
            id,
            kind,
            patterns,
            KeyCounter.checked(),
            new AEKey2LongMap.CheckedOpenHashMap(),
            1L);
    }

    private static CraftingPlan craftingPlan(AEKey outKey,
                                             long outAmt,
                                             Object2LongMap<IPatternDetails> patternTimes,
                                             AllocationPlan allocationPlan) {
        var plan = new CraftingPlan(
            new GenericStack(outKey, outAmt),
            64L,
            false,
            false,
            KeyCounter.checked(),
            KeyCounter.checked(),
            KeyCounter.checked(),
            0L,
            patternTimes,
            null,
            List.of(),
            null,
            new CraftingAttemptMetrics(),
            null);
        plan.recordAllocationPlan(allocationPlan);
        return plan;
    }

    @Test
    void executionTrackerAdvancesHeterogeneousBatchesAndRespectsBatchBoundaries() {
        var patternA = processing(coal, 1, iron, 1);
        var patternB = processing(iron, 1, gold, 1);
        var unknown = processing(gold, 1, diamond, 1);

        var slots1 = List.of(List.of(new GenericStack(coal, 1)));
        var slots2 = List.of(List.of(new GenericStack(redstone, 2)));

        var token = PlanVersionToken.of(5L, 101, 202L, 3L);
        var plan = AllocationPlan.builder(token)
            .addStep(boundStep(patternA, 2L, slots1, AllocationPlan.RegionKind.SUBSTITUTION_SHARED))
            .addStep(boundStep(patternB, 4L, List.of(), AllocationPlan.RegionKind.FIXED_ACYCLIC))
            .addStep(boundStep(patternA, 3L, slots2, AllocationPlan.RegionKind.SUBSTITUTION_SHARED))
            .addStep(boundStep(patternA, 1L, slots2, AllocationPlan.RegionKind.SUBSTITUTION_SHARED))
            .build();

        var tracker = plan.newExecutionTracker();
        assertFalse(tracker.isEmpty());
        assertEquals(token, tracker.versionToken());
        assertTrue(tracker.hasHeterogeneousBindings(patternA));
        assertFalse(tracker.hasHeterogeneousBindings(patternB));
        assertFalse(tracker.hasHeterogeneousBindings(unknown));

        assertEquals(slots1, tracker.currentSlotInputs(patternA));
        assertEquals(2L, tracker.currentBatchRemaining(patternA));
        assertNull(tracker.currentSlotInputs(patternB));
        assertEquals(4L, tracker.currentBatchRemaining(patternB));
        assertNull(tracker.currentSlotInputs(unknown));
        assertEquals(Long.MAX_VALUE, tracker.currentBatchRemaining(unknown));

        // Non-positive advance values are ignored.
        tracker.advance(patternA, 0L);
        tracker.advance(patternA, -5L);
        assertEquals(2L, tracker.currentBatchRemaining(patternA));

        // Advance within first batch.
        tracker.advance(patternA, 1L);
        assertEquals(slots1, tracker.currentSlotInputs(patternA));
        assertEquals(1L, tracker.currentBatchRemaining(patternA));
        assertTrue(tracker.hasHeterogeneousBindings(patternA));

        // Cross exact batch boundary into second batch; remaining batches for patternA share slots2.
        tracker.advance(patternA, 1L);
        assertEquals(slots2, tracker.currentSlotInputs(patternA));
        assertEquals(3L, tracker.currentBatchRemaining(patternA));
        assertFalse(tracker.hasHeterogeneousBindings(patternA));

        // Advance across remaining batches with excess count clamped cleanly to zero.
        tracker.advance(patternA, 10L);
        assertNull(tracker.currentSlotInputs(patternA));
        assertEquals(Long.MAX_VALUE, tracker.currentBatchRemaining(patternA));
        assertFalse(tracker.hasHeterogeneousBindings(patternA));
        assertFalse(tracker.isEmpty());

        // Exhaust patternB.
        tracker.advance(patternB, 4L);
        assertTrue(tracker.isEmpty());
        assertEquals(Long.MAX_VALUE, tracker.currentBatchRemaining(patternB));
        assertSame(AllocationPlan.EMPTY, tracker.snapshotRemaining());
    }

    @Test
    void executionTrackerAppendSnapshotAndInvalidationSemantics() {
        var patternA = processing(coal, 1, iron, 1);
        var patternB = processing(iron, 1, gold, 1);

        var slots1 = List.of(List.of(new GenericStack(coal, 1)));
        var slots2 = List.of(List.of(new GenericStack(iron, 1)));
        var slots3 = List.of(List.of(new GenericStack(redstone, 1)));

        var token1 = PlanVersionToken.of(10L, 111, 222L, 7L);
        var plan1 = AllocationPlan.builder(token1)
            .addStep(boundStep(patternA, 3L, slots1, AllocationPlan.RegionKind.SUBSTITUTION_SHARED))
            .addStep(boundStep(patternB, 2L, slots2, AllocationPlan.RegionKind.FIXED_ACYCLIC))
            .addRequiredStock(coal, 5L)
            .addBootstrapSeed(diamond, 2L)
            .build();

        var token2 = PlanVersionToken.of(10L, 333, 444L, 7L);
        var plan2 = AllocationPlan.builder(token2)
            .addStep(boundStep(patternA, 2L, slots3, AllocationPlan.RegionKind.DYNAMIC_SIMULATED))
            .addRequiredStock(coal, 4L)
            .addRequiredStock(redstone, 3L)
            .addBootstrapSeed(diamond, 5L)
            .addBootstrapSeed(emerald, 1L)
            .build();

        var tracker = AllocationPlan.EMPTY.newExecutionTracker();
        assertTrue(tracker.isEmpty());

        tracker.append(plan1);
        assertEquals(token1, tracker.versionToken());
        tracker.advance(patternA, 1L);

        tracker.append(plan2);
        assertTrue(tracker.hasHeterogeneousBindings(patternA));
        assertEquals(10L, tracker.versionToken().networkRevision());
        assertEquals(7L, tracker.versionToken().recipeVersion());
        assertNotEquals(token1.patternHash(), tracker.versionToken().patternHash());

        var snapshot = tracker.snapshotRemaining();
        assertEquals(tracker.versionToken(), snapshot.versionToken());
        assertEquals(3, snapshot.steps().size());
        assertEquals(patternA, snapshot.steps().get(0).pattern());
        assertEquals(2L, snapshot.steps().get(0).crafts());
        assertEquals(slots1, snapshot.steps().get(0).slotInputs());
        assertEquals(patternB, snapshot.steps().get(1).pattern());
        assertEquals(2L, snapshot.steps().get(1).crafts());
        assertEquals(patternA, snapshot.steps().get(2).pattern());
        assertEquals(2L, snapshot.steps().get(2).crafts());
        assertEquals(slots3, snapshot.steps().get(2).slotInputs());
        assertEquals(9L, snapshot.totalRequiredStock().get(coal));
        assertEquals(3L, snapshot.totalRequiredStock().get(redstone));
        assertEquals(5L, snapshot.bootstrapSeeds().get(diamond));
        assertEquals(1L, snapshot.bootstrapSeeds().get(emerald));

        // Appending a plan with mismatched networkRevision degrades only networkRevision to UNKNOWN_VERSION.
        var plan3 = AllocationPlan.builder(PlanVersionToken.of(11L, 555, 666L, 7L))
            .addStep(boundStep(patternB, 1L, slots2, AllocationPlan.RegionKind.FIXED_ACYCLIC))
            .build();
        tracker.append(plan3);
        assertEquals(AllocationPlan.UNKNOWN_VERSION, tracker.versionToken().networkRevision());
        assertEquals(7L, tracker.versionToken().recipeVersion());
        // Earlier snapshot stays immutable.
        assertEquals(10L, snapshot.versionToken().networkRevision());
        assertEquals(3, snapshot.steps().size());

        // invalidatePattern removes only patternA while keeping patternB and versionToken.
        var tokenBeforePatternInvalidation = tracker.versionToken();
        tracker.invalidatePattern(patternA);
        assertNull(tracker.currentSlotInputs(patternA));
        assertEquals(Long.MAX_VALUE, tracker.currentBatchRemaining(patternA));
        assertFalse(tracker.hasHeterogeneousBindings(patternA));
        assertEquals(slots2, tracker.currentSlotInputs(patternB));
        assertEquals(2L, tracker.currentBatchRemaining(patternB));
        assertEquals(tokenBeforePatternInvalidation, tracker.versionToken());

        var afterPatternInvalidation = tracker.snapshotRemaining();
        assertEquals(2, afterPatternInvalidation.steps().size());
        assertTrue(afterPatternInvalidation.bindingsFor(patternA).isEmpty());
        assertEquals(2, afterPatternInvalidation.bindingsFor(patternB).size());

        // invalidateAll clears all steps and resets token to unknown versions.
        tracker.invalidateAll();
        assertTrue(tracker.isEmpty());
        assertNull(tracker.currentSlotInputs(patternB));
        assertEquals(Long.MAX_VALUE, tracker.currentBatchRemaining(patternB));
        assertEquals(PlanVersionToken.of(AllocationPlan.UNKNOWN_VERSION, 0, 0L, AllocationPlan.UNKNOWN_VERSION),
            tracker.versionToken());
        assertSame(AllocationPlan.EMPTY, tracker.snapshotRemaining());
    }

    @Test
    void forPlanReplacePatternAndFromJointPlanPreserveAllocationLifecycle() {
        var leaf = processing(coal, 1, iron, 1);
        var root = processing(iron, 1, gold, 1);
        var placeholderBase = processing(iron, 1, emerald, 1);
        var provider = new TemporaryPseudoCraftingProvider(placeholderBase);
        var placeholder = provider.pattern();

        var token = PlanVersionToken.of(8L, 77, 88L, 4L);
        var slots = List.of(List.of(new GenericStack(iron, 1)));
        var alloc = AllocationPlan.builder(token)
            .addStep(boundStep(leaf, 1L, List.of(List.of(new GenericStack(coal, 1))), AllocationPlan.RegionKind.FIXED_ACYCLIC))
            .addStep(boundStep(root, 1L, slots, AllocationPlan.RegionKind.SUBSTITUTION_SHARED))
            .addRegion(regionSummary(0, AllocationPlan.RegionKind.SUBSTITUTION_SHARED, List.of(leaf, root)))
            .addRequiredStock(coal, 1L)
            .addBootstrapSeed(diamond, 2L)
            .build();

        var times = new Object2LongLinkedOpenHashMap<IPatternDetails>();
        times.put(leaf, 1L);
        times.put(root, 1L);
        var joint = craftingPlan(gold, 1L, times, alloc);

        assertSame(alloc, AllocationPlan.forPlan(joint));
        assertSame(AllocationPlan.EMPTY, AllocationPlan.forPlan(null));
        assertSame(AllocationPlan.EMPTY, AllocationPlan.forPlan(new CustomUnknownPlan(new GenericStack(gold, 1L))));

        var batch = BatchCraftingPlan.fromJointPlan(joint, root, List.of(new GenericStack(iron, 1L)), provider);
        var batchAlloc = AllocationPlan.forPlan(batch);
        assertSame(batch.allocationPlan(), batchAlloc);
        assertEquals(token, batchAlloc.versionToken());
        assertEquals(1L, batchAlloc.totalRequiredStock().get(coal));
        assertEquals(2L, batchAlloc.bootstrapSeeds().get(diamond));
        assertTrue(batchAlloc.bindingsFor(root).isEmpty());
        assertEquals(1, batchAlloc.bindingsFor(placeholder).size());
        assertEquals(slots, batchAlloc.preferredSlotInputs(placeholder));
        assertEquals(List.of(leaf, placeholder), batchAlloc.regions().get(0).patterns());

        // replacePattern returns original plan when target is absent.
        assertSame(batchAlloc, AllocationPlan.replacePattern(batchAlloc, root, leaf));
    }

    @Test
    void batchCraftingPlanCombineMergesSubPlansRevisionsAndHeterogeneousBindings() {
        var shared = processing(coal, 1, iron, 1);
        var other = processing(iron, 1, gold, 1);
        var slotsA = List.of(List.of(new GenericStack(coal, 1)));
        var slotsB = List.of(List.of(new GenericStack(redstone, 1)));

        var alloc1 = AllocationPlan.builder(PlanVersionToken.of(42L, 1001, 2001L, 9L))
            .addStep(boundStep(shared, 2L, slotsA, AllocationPlan.RegionKind.SUBSTITUTION_SHARED))
            .addRegion(regionSummary(7, AllocationPlan.RegionKind.SUBSTITUTION_SHARED, List.of(shared)))
            .addRequiredStock(coal, 2L)
            .addBootstrapSeed(diamond, 3L)
            .build();
        var alloc2 = AllocationPlan.builder(PlanVersionToken.of(42L, 1002, 2002L, 9L))
            .addStep(boundStep(shared, 3L, slotsB, AllocationPlan.RegionKind.SUBSTITUTION_SHARED))
            .addStep(boundStep(other, 1L, List.of(), AllocationPlan.RegionKind.FIXED_ACYCLIC))
            .addRegion(regionSummary(9, AllocationPlan.RegionKind.FIXED_ACYCLIC, List.of(shared, other)))
            .addRequiredStock(coal, 5L)
            .addRequiredStock(redstone, 3L)
            .addBootstrapSeed(diamond, 1L)
            .addBootstrapSeed(emerald, 4L)
            .build();

        var times1 = new Object2LongOpenHashMap<IPatternDetails>();
        times1.put(shared, 2L);
        var times2 = new Object2LongOpenHashMap<IPatternDetails>();
        times2.put(shared, 3L);
        times2.put(other, 1L);

        var sub1 = craftingPlan(iron, 2L, times1, alloc1);
        var sub2 = craftingPlan(gold, 1L, times2, alloc2);

        var combinedSame = BatchCraftingPlan.combine(new GenericStack(emerald, 1L), List.of(sub1, sub2), List.of());
        var combinedAlloc = combinedSame.allocationPlan();
        assertEquals(42L, combinedAlloc.versionToken().networkRevision());
        assertEquals(9L, combinedAlloc.versionToken().recipeVersion());
        // Deterministic token mixing across repeated combine calls.
        var combinedSameRepeat = BatchCraftingPlan.combine(new GenericStack(emerald, 1L), List.of(sub1, sub2), List.of());
        assertEquals(combinedAlloc.versionToken(), combinedSameRepeat.allocationPlan().versionToken());

        // Preserves heterogeneous per-batch bindings for shared pattern across sub-plans.
        assertEquals(2, combinedAlloc.bindingsFor(shared).size());
        assertEquals(slotsA, combinedAlloc.bindingsFor(shared).get(0).slotInputs());
        assertEquals(slotsB, combinedAlloc.bindingsFor(shared).get(1).slotInputs());
        assertNull(combinedAlloc.preferredSlotInputs(shared));
        assertTrue(combinedAlloc.newExecutionTracker().hasHeterogeneousBindings(shared));

        // Regions renumbered sequentially 0..N-1.
        assertEquals(2, combinedAlloc.regions().size());
        assertEquals(0, combinedAlloc.regions().get(0).regionId());
        assertEquals(1, combinedAlloc.regions().get(1).regionId());

        // Stock summed via KeyAmounts.add; seeds merged via per-key max.
        assertEquals(7L, combinedAlloc.totalRequiredStock().get(coal));
        assertEquals(3L, combinedAlloc.totalRequiredStock().get(redstone));
        assertEquals(3L, combinedAlloc.bootstrapSeeds().get(diamond));
        assertEquals(4L, combinedAlloc.bootstrapSeeds().get(emerald));

        // Mismatched revisions degrade conservatively to UNKNOWN_VERSION (-1L).
        var allocDiffRev = AllocationPlan.builder(PlanVersionToken.of(43L, 1002, 2002L, 10L))
            .addStep(boundStep(shared, 3L, slotsB, AllocationPlan.RegionKind.SUBSTITUTION_SHARED))
            .build();
        var subDiffRev = craftingPlan(gold, 1L, times2, allocDiffRev);
        var combinedDiff = BatchCraftingPlan.combine(new GenericStack(emerald, 1L), List.of(sub1, subDiffRev), List.of());
        assertEquals(AllocationPlan.UNKNOWN_VERSION, combinedDiff.allocationPlan().versionToken().networkRevision());
        assertEquals(AllocationPlan.UNKNOWN_VERSION, combinedDiff.allocationPlan().versionToken().recipeVersion());
        assertEquals(2, combinedDiff.allocationPlan().bindingsFor(shared).size());

        // Single non-empty sub-plan returns it directly; all empty returns EMPTY.
        assertSame(AllocationPlan.EMPTY, AllocationPlan.combine(List.of()));
        assertSame(AllocationPlan.EMPTY, AllocationPlan.combine(List.of(AllocationPlan.EMPTY, AllocationPlan.EMPTY)));
        assertSame(alloc1, AllocationPlan.combine(List.of(AllocationPlan.EMPTY, alloc1, AllocationPlan.EMPTY)));
    }

    @Test
    void nbtRoundTripPreservesTokenHeterogeneousStepsEmptySlotsStockSeedsAndSkipsUnmappedPatterns() {
        var patternA = processing(coal, 1, iron, 1);
        var patternB = processing(iron, 1, gold, 1);
        var unmapped = processing(gold, 1, diamond, 1);

        var slotsWithEmpty = List.of(
            List.of(new GenericStack(coal, 2)),
            List.<GenericStack>of(),
            List.of(new GenericStack(redstone, 1), new GenericStack(iron, 3)));
        var slotsAlt = List.of(List.of(new GenericStack(diamond, 1)));

        var token = PlanVersionToken.of(12L, 0x123456, 0xABCDEF0123L, 5L);
        var original = AllocationPlan.builder(token)
            .addStep(boundStep(patternA, 2L, slotsWithEmpty, AllocationPlan.RegionKind.SUBSTITUTION_SHARED))
            .addStep(boundStep(unmapped, 4L, slotsAlt, AllocationPlan.RegionKind.CYCLIC_SCC))
            .addStep(boundStep(patternA, 3L, slotsAlt, AllocationPlan.RegionKind.DYNAMIC_SIMULATED))
            .addStep(boundStep(patternB, 5L, List.of(), AllocationPlan.RegionKind.FIXED_ACYCLIC))
            .addRequiredStock(coal, 10L)
            .addRequiredStock(redstone, 4L)
            .addBootstrapSeed(emerald, 2L)
            .build();

        var savedPatterns = List.<IPatternDetails>of(patternA, patternB);
        var indexMap = new Object2IntOpenHashMap<IPatternDetails>();
        indexMap.defaultReturnValue(-1);
        indexMap.put(patternA, 0);
        indexMap.put(patternB, 1);

        NBTTagCompound tag = assertDoesNotThrow(() -> original.writeToNBT(indexMap::getInt));
        var remaining = new Object2LongOpenHashMap<IPatternDetails>();
        remaining.put(patternA, 5L);
        remaining.put(patternB, 5L);

        var restored = AllocationPlan.readFromNBT(tag, savedPatterns, remaining::getLong);
        assertFalse(restored.isEmpty());
        assertEquals(token, restored.versionToken());
        assertEquals(3, restored.steps().size());
        assertTrue(restored.bindingsFor(unmapped).isEmpty());

        assertEquals(patternA, restored.steps().get(0).pattern());
        assertEquals(2L, restored.steps().get(0).crafts());
        assertEquals(AllocationPlan.RegionKind.SUBSTITUTION_SHARED, restored.steps().get(0).regionKind());
        assertEquals(slotsWithEmpty, restored.steps().get(0).slotInputs());

        assertEquals(patternA, restored.steps().get(1).pattern());
        assertEquals(3L, restored.steps().get(1).crafts());
        assertEquals(AllocationPlan.RegionKind.DYNAMIC_SIMULATED, restored.steps().get(1).regionKind());
        assertEquals(slotsAlt, restored.steps().get(1).slotInputs());

        assertEquals(patternB, restored.steps().get(2).pattern());
        assertEquals(5L, restored.steps().get(2).crafts());
        assertEquals(AllocationPlan.RegionKind.FIXED_ACYCLIC, restored.steps().get(2).regionKind());
        assertTrue(restored.steps().get(2).slotInputs().isEmpty());

        assertEquals(10L, restored.totalRequiredStock().get(coal));
        assertEquals(4L, restored.totalRequiredStock().get(redstone));
        assertEquals(2L, restored.bootstrapSeeds().get(emerald));

        // Partial execution snapshot round-trip.
        var tracker = restored.newExecutionTracker();
        tracker.advance(patternA, 1L);
        var partialTag = tracker.snapshotRemaining().writeToNBT(indexMap::getInt);
        remaining.put(patternA, 4L);
        var restoredPartial = AllocationPlan.readFromNBT(partialTag, savedPatterns, remaining::getLong);
        assertEquals(3, restoredPartial.steps().size());
        assertEquals(1L, restoredPartial.steps().get(0).crafts());
        assertEquals(3L, restoredPartial.steps().get(1).crafts());
    }

    @Test
    void nbtReadLegacyAndMissingTokenFieldsDefaultConservatively() {
        var patternA = processing(coal, 1, iron, 1);
        var savedPatterns = List.<IPatternDetails>of(patternA);
        var remaining = new Object2LongOpenHashMap<IPatternDetails>();
        remaining.put(patternA, 2L);

        assertSame(AllocationPlan.EMPTY, AllocationPlan.readFromNBT(null, savedPatterns, remaining::getLong));
        assertSame(AllocationPlan.EMPTY,
            AllocationPlan.readFromNBT(new NBTTagCompound(), savedPatterns, remaining::getLong));

        var plan = AllocationPlan.builder(PlanVersionToken.of(3L, 44, 55L, 6L))
            .addStep(boundStep(patternA, 2L, List.of(List.of(new GenericStack(coal, 1))),
                AllocationPlan.RegionKind.FIXED_ACYCLIC))
            .build();
        var tag = plan.writeToNBT(p -> p.equals(patternA) ? 0 : -1);

        // Missing entire versionToken compound defaults version numbers to UNKNOWN_VERSION (-1L).
        var missingTokenTag = tag.copy();
        missingTokenTag.removeTag("versionToken");
        var restoredNoToken = AllocationPlan.readFromNBT(missingTokenTag, savedPatterns, remaining::getLong);
        assertEquals(1, restoredNoToken.steps().size());
        assertEquals(PlanVersionToken.of(AllocationPlan.UNKNOWN_VERSION, 0, 0L, AllocationPlan.UNKNOWN_VERSION),
            restoredNoToken.versionToken());

        // Missing individual netRev/recVer fields default those fields to UNKNOWN_VERSION (-1L).
        var partialTokenTag = tag.copy();
        partialTokenTag.getCompoundTag("versionToken").removeTag("netRev");
        partialTokenTag.getCompoundTag("versionToken").removeTag("recVer");
        var restoredPartialToken = AllocationPlan.readFromNBT(partialTokenTag, savedPatterns, remaining::getLong);
        assertEquals(1, restoredPartialToken.steps().size());
        assertEquals(AllocationPlan.UNKNOWN_VERSION, restoredPartialToken.versionToken().networkRevision());
        assertEquals(44, restoredPartialToken.versionToken().patternHash());
        assertEquals(55L, restoredPartialToken.versionToken().stockHash());
        assertEquals(AllocationPlan.UNKNOWN_VERSION, restoredPartialToken.versionToken().recipeVersion());
    }

    @Test
    void nbtReadCorruptedOrStaleDataConservativelyDiscardsToEmptyWithoutThrowing() {
        var patternA = processing(coal, 1, iron, 1);
        var savedPatterns = List.<IPatternDetails>of(patternA);
        var remaining = new Object2LongOpenHashMap<IPatternDetails>();
        remaining.put(patternA, 5L);

        var validPlan = AllocationPlan.builder(PlanVersionToken.of(1L, 2, 3L, 4L))
            .addStep(boundStep(patternA, 2L, List.of(List.of(new GenericStack(coal, 1))),
                AllocationPlan.RegionKind.SUBSTITUTION_SHARED))
            .addStep(boundStep(patternA, 3L, List.of(List.of(new GenericStack(redstone, 2))),
                AllocationPlan.RegionKind.SUBSTITUTION_SHARED))
            .addRequiredStock(coal, 2L)
            .addBootstrapSeed(diamond, 1L)
            .build();
        var baseTag = validPlan.writeToNBT(p -> p.equals(patternA) ? 0 : -1);

        // Unknown / missing schema version.
        var unknownSchema = baseTag.copy();
        unknownSchema.setInteger("v", 2);
        assertDiscardedToEmpty(unknownSchema, savedPatterns, remaining);

        var missingSchema = baseTag.copy();
        missingSchema.removeTag("v");
        assertDiscardedToEmpty(missingSchema, savedPatterns, remaining);

        // Missing required fields.
        var missingSteps = baseTag.copy();
        missingSteps.removeTag("steps");
        assertDiscardedToEmpty(missingSteps, savedPatterns, remaining);

        var missingTask = baseTag.copy();
        missingTask.getTagList("steps", 10).getCompoundTagAt(0).removeTag("task");
        assertDiscardedToEmpty(missingTask, savedPatterns, remaining);

        var missingCrafts = baseTag.copy();
        missingCrafts.getTagList("steps", 10).getCompoundTagAt(0).removeTag("crafts");
        assertDiscardedToEmpty(missingCrafts, savedPatterns, remaining);

        var missingRegionKind = baseTag.copy();
        missingRegionKind.getTagList("steps", 10).getCompoundTagAt(0).removeTag("regionKind");
        assertDiscardedToEmpty(missingRegionKind, savedPatterns, remaining);

        var missingSlots = baseTag.copy();
        missingSlots.getTagList("steps", 10).getCompoundTagAt(0).removeTag("slots");
        assertDiscardedToEmpty(missingSlots, savedPatterns, remaining);

        // Non-positive crafts.
        var zeroCrafts = baseTag.copy();
        zeroCrafts.getTagList("steps", 10).getCompoundTagAt(0).setLong("crafts", 0L);
        assertDiscardedToEmpty(zeroCrafts, savedPatterns, remaining);

        var negativeCrafts = baseTag.copy();
        negativeCrafts.getTagList("steps", 10).getCompoundTagAt(0).setLong("crafts", -2L);
        assertDiscardedToEmpty(negativeCrafts, savedPatterns, remaining);

        // Task index out of bounds.
        var negativeTask = baseTag.copy();
        negativeTask.getTagList("steps", 10).getCompoundTagAt(0).setInteger("task", -1);
        assertDiscardedToEmpty(negativeTask, savedPatterns, remaining);

        var overflowTask = baseTag.copy();
        overflowTask.getTagList("steps", 10).getCompoundTagAt(0).setInteger("task", 1);
        assertDiscardedToEmpty(overflowTask, savedPatterns, remaining);

        // Illegal regionKind.
        var badRegion = baseTag.copy();
        badRegion.getTagList("steps", 10).getCompoundTagAt(0).setString("regionKind", "NOT_A_REGION");
        assertDiscardedToEmpty(badRegion, savedPatterns, remaining);

        // Wrong tag types for versionToken / slots.
        var badTokenType = baseTag.copy();
        badTokenType.setTag("versionToken", new NBTTagString("bad"));
        assertDiscardedToEmpty(badTokenType, savedPatterns, remaining);

        var badSlotsType = baseTag.copy();
        var badList = new NBTTagList();
        badList.appendTag(new NBTTagInt(1));
        badSlotsType.getTagList("steps", 10).getCompoundTagAt(0).setTag("slots", badList);
        assertDiscardedToEmpty(badSlotsType, savedPatterns, remaining);

        // Corrupted GenericStack: empty compound, unknown key type, and amount <= 0.
        var emptyStackTag = baseTag.copy();
        var badSlotsEmpty = new NBTTagList();
        var innerEmpty = new NBTTagList();
        innerEmpty.appendTag(new NBTTagCompound());
        badSlotsEmpty.appendTag(innerEmpty);
        emptyStackTag.getTagList("steps", 10).getCompoundTagAt(0).setTag("slots", badSlotsEmpty);
        assertDiscardedToEmpty(emptyStackTag, savedPatterns, remaining);

        var unknownKeyTypeTag = baseTag.copy();
        var badSlotsUnknown = new NBTTagList();
        var innerUnknown = new NBTTagList();
        var bogusStack = new NBTTagCompound();
        bogusStack.setString(AEKey.TYPE_FIELD, "ae2:nonexistent_key_type");
        bogusStack.setLong(GenericStack.AMOUNT_FIELD, 1L);
        innerUnknown.appendTag(bogusStack);
        badSlotsUnknown.appendTag(innerUnknown);
        unknownKeyTypeTag.getTagList("steps", 10).getCompoundTagAt(0).setTag("slots", badSlotsUnknown);
        assertDiscardedToEmpty(unknownKeyTypeTag, savedPatterns, remaining);

        var nonPositiveStackAmount = baseTag.copy();
        var badSlotsZero = new NBTTagList();
        var innerZero = new NBTTagList();
        var zeroStack = GenericStack.writeTag(new GenericStack(coal, 1L));
        zeroStack.setLong(GenericStack.AMOUNT_FIELD, 0L);
        innerZero.appendTag(zeroStack);
        badSlotsZero.appendTag(innerZero);
        nonPositiveStackAmount.getTagList("steps", 10).getCompoundTagAt(0).setTag("slots", badSlotsZero);
        assertDiscardedToEmpty(nonPositiveStackAmount, savedPatterns, remaining);

        // Corrupted requiredStock entry.
        var badStock = baseTag.copy();
        var badStockList = new NBTTagList();
        var negStock = GenericStack.writeTag(new GenericStack(coal, 1L));
        negStock.setLong(GenericStack.AMOUNT_FIELD, -1L);
        badStockList.appendTag(negStock);
        badStock.setTag("requiredStock", badStockList);
        assertDiscardedToEmpty(badStock, savedPatterns, remaining);

        // Cumulative bound crafts (2 + 3 = 5) exceeding remaining tasks (4).
        var staleRemaining = new Object2LongOpenHashMap<IPatternDetails>();
        staleRemaining.put(patternA, 4L);
        assertDiscardedToEmpty(baseTag, savedPatterns, staleRemaining);
    }

    private static void assertDiscardedToEmpty(NBTTagCompound tag,
                                               List<IPatternDetails> savedPatterns,
                                               Object2LongOpenHashMap<IPatternDetails> remaining) {
        var restored = assertDoesNotThrow(() -> AllocationPlan.readFromNBT(tag, savedPatterns, remaining::getLong));
        assertSame(AllocationPlan.EMPTY, restored);
    }

    private static final class CustomUnknownPlan implements ICraftingPlan {
        private final GenericStack finalOutput;

        private CustomUnknownPlan(GenericStack finalOutput) {
            this.finalOutput = finalOutput;
        }

        @Override
        public GenericStack finalOutput() {
            return this.finalOutput;
        }

        @Override
        public long bytes() {
            return 0L;
        }

        @Override
        public boolean simulation() {
            return false;
        }

        @Override
        public boolean multiplePaths() {
            return false;
        }

        @Override
        public KeyCounter usedItems() {
            return KeyCounter.checked();
        }

        @Override
        public KeyCounter emittedItems() {
            return KeyCounter.checked();
        }

        @Override
        public KeyCounter missingItems() {
            return KeyCounter.checked();
        }

        @Override
        public long intermediateFinalOutputAmount() {
            return 0L;
        }

        @Override
        public Object2LongMap<IPatternDetails> patternTimes() {
            return new Object2LongOpenHashMap<>();
        }
    }
}
