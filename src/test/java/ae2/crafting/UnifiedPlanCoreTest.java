package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.crafting.inv.NetworkCraftingSimulationState;
import ae2.crafting.pattern.AECraftingPattern;
import ae2.crafting.pattern.AEProcessingPattern;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.Ingredient;
import net.minecraft.item.crafting.ShapedRecipes;
import net.minecraft.util.NonNullList;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.fml.common.registry.ForgeRegistries;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static ae2.crafting.CraftingRemainderFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class UnifiedPlanCoreTest extends CraftingRecipeTestSupport {

    private static IPatternDetails processing(AEKey inKey, long inAmt, AEKey outKey, long outAmt) {
        var stack = new ItemStack(Items.PAPER);
        AEProcessingPattern.encode(stack, List.of(new GenericStack(inKey, inAmt)),
            List.of(new GenericStack(outKey, outAmt)));
        return new AEProcessingPattern(AEItemKey.of(stack));
    }

    @Test
    void resumableSearchPausesResumesAndInvalidatesWithRollback() {
        var f = new Fixture();
        var rule = f.rule("resumable_pause", item(Items.CARROT), true,
            new Slot[]{tool(), tool()}, CraftingRemainderFixtures::remaining);
        for (int i = 0; i < 6; i++) f.stock(damage(i), 2);
        var stock = new NetworkCraftingSimulationState(f.net.stock);

        var directSim = new CraftingAssemblerSimulation(rule.pattern, CraftingTestNetwork.world());
        var expected = directSim.select(stock, false);
        assertNotNull(expected);
        assertEquals(ResumableGridSearch.Status.SOLVED, directSim.lastSearchStatus());

        var slicedSim = new CraftingAssemblerSimulation(rule.pattern, CraftingTestNetwork.world());
        var token1 = PlanVersionToken.of(1L, System.identityHashCode(rule.pattern), 100L, 1L);
        var search = slicedSim.createResumableSearch(stock, false, null, token1);
        assertNotNull(search);

        int incompleteSlices = 0;
        ResumableGridSearch.Outcome outcome;
        while (true) {
            outcome = slicedSim.stepResumableSearch(search, token1, 0L, 8);
            if (outcome.status() == ResumableGridSearch.Status.INCOMPLETE) {
                assertNull(outcome.bestInputs(), "INCOMPLETE slice must never publish tentative bestInputs");
                assertNull(outcome.bestEvaluation(), "INCOMPLETE slice must never publish tentative bestEvaluation");
                incompleteSlices++;
                if (incompleteSlices == 2) {
                    var token2 = PlanVersionToken.of(2L, System.identityHashCode(rule.pattern), 200L, 1L);
                    outcome = slicedSim.stepResumableSearch(search, token2, 0L, 8);
                    assertEquals(token2, search.versionToken());
                    token1 = token2;
                    if (outcome.status() != ResumableGridSearch.Status.INCOMPLETE) break;
                }
            } else {
                break;
            }
        }
        assertTrue(incompleteSlices >= 2, "Expected multiple paused slices before completion");
        assertEquals(ResumableGridSearch.Status.SOLVED, outcome.status());
        var slicedResult = slicedSim.finalizeResumableOutcome(outcome);
        assertNotNull(slicedResult);
        assertEquals(expected.inputs(), slicedResult.inputs());
        assertEquals(CraftingPlanningTestSupport.amounts(expected.returned()),
            CraftingPlanningTestSupport.amounts(slicedResult.returned()));
    }

    @Test
    void searchDistinguishesAllFourStatusesAndNeverCachesIncomplete() {
        var f = new Fixture();
        var rejectRule = f.jointRule("status_unsolvable", item(Items.CARROT), new Slot[]{tool()},
            grid -> false, CraftingRemainderFixtures::remaining);
        f.stock(damage(0), 2);
        var stock = new NetworkCraftingSimulationState(f.net.stock);
        var rejectSim = new CraftingAssemblerSimulation(rejectRule.pattern, CraftingTestNetwork.world());
        assertNull(rejectSim.select(stock, false));
        assertEquals(ResumableGridSearch.Status.UNSOLVABLE, rejectSim.lastSearchStatus());

        var errRule = f.jointRule("status_error", item(Items.CARROT), new Slot[]{tool()},
            grid -> { throw new IllegalArgumentException("boom"); }, CraftingRemainderFixtures::remaining);
        var errSim = new CraftingAssemblerSimulation(errRule.pattern, CraftingTestNetwork.world());
        assertThrows(IllegalStateException.class, () -> errSim.select(stock, false));
        assertEquals(ResumableGridSearch.Status.CALLBACK_ERROR, errSim.lastSearchStatus());

        var okRule = f.jointRule("status_incomplete_then_solved", item(Items.CARROT), new Slot[]{tool(), tool()},
            grid -> true, CraftingRemainderFixtures::remaining);
        for (int i = 0; i < 6; i++) f.stock(damage(i), 2);
        var okStock = new NetworkCraftingSimulationState(f.net.stock);
        var okSim = new CraftingAssemblerSimulation(okRule.pattern, CraftingTestNetwork.world());
        okSim.setStepLimitForTest(4);
        assertNull(okSim.select(okStock, false));
        assertEquals(ResumableGridSearch.Status.INCOMPLETE, okSim.lastSearchStatus());

        okSim.setStepLimitForTest(100_000);
        assertNotNull(okSim.select(okStock, false));
        assertEquals(ResumableGridSearch.Status.SOLVED, okSim.lastSearchStatus());
    }

    @Test
    void standardRemainingItemsGateIsSoundForStandardAndCustomRecipes() {
        var id = new ResourceLocation("ae2", "unified_standard_remaining_" + UUID.randomUUID().toString().replace("-", ""));
        var ing = NonNullList.<Ingredient>withSize(1, Ingredient.fromItem(Items.APPLE));
        var stdRecipe = new ShapedRecipes("test", 1, 1, ing, new ItemStack(Items.BREAD)).setRegistryName(id);
        ForgeRegistries.RECIPES.register(stdRecipe);
        var grid = new ItemStack[9];
        Arrays.fill(grid, ItemStack.EMPTY);
        grid[0] = new ItemStack(Items.APPLE);
        var encoded = new ItemStack(Items.PAPER);
        AECraftingPattern.encode(encoded, stdRecipe, grid, new ItemStack(Items.BREAD), true, false);
        var stdPattern = new AECraftingPattern(AEItemKey.of(encoded), CraftingTestNetwork.world());
        assertTrue(stdPattern.hasStandardRemainingItems());

        var f = new Fixture();
        var customRule = f.rule("custom_remaining_gate", item(Items.CARROT), true,
            new Slot[]{exact(charge(3))}, CraftingRemainderFixtures::remaining);
        assertFalse(customRule.pattern.hasStandardRemainingItems());
    }

    @Test
    void orderFreeRequiredStockComputesExactMinimumForProducedIntermediatesAndRecordsAllocationPlan() throws Exception {
        var ore = AEItemKey.of(Items.COAL);
        var ingot = AEItemKey.of(Items.IRON_INGOT);
        var plate = AEItemKey.of(Items.GOLD_INGOT);

        var net = new CraftingTestNetwork();
        var makeIngot = processing(ore, 1, ingot, 1);
        var makePlate = processing(ingot, 1, plate, 1);
        net.addPattern(makeIngot, 0);
        net.addPattern(makePlate, 0);
        net.store(ore, 100);
        net.store(ingot, 5);

        var times = new Object2LongOpenHashMap<IPatternDetails>();
        times.put(makeIngot, 10L);
        times.put(makePlate, 10L);
        var used = KeyCounter.checked();
        used.add(ore, 10L);
        used.add(ingot, 5L);
        var plan = new CraftingPlan(new GenericStack(plate, 10L), 64L, false, false,
            used, KeyCounter.checked(), KeyCounter.checked(), 0L, times, null, List.of(), null,
            new CraftingAttemptMetrics(), null);

        var calc = net.calculation(plate, 10L);
        var req = UnifiedPlanTestFixtures.runOnWorkerThread(calc, true,
            () -> CraftingCpuReplay.requiredStock(plan, calc));
        assertNotNull(req);
        assertEquals(10L, req.get(ore), "Ore is unproduced so all 10 are required");
        assertEquals(0L, req.get(ingot), "Produced=10 covers consumed=10 in acyclic DAG so 0 initial ingot is required");
        assertFalse(plan.allocationPlan().isEmpty(), "orderFree path must populate concrete AllocationPlan");
        assertEquals(2, plan.allocationPlan().steps().size());
        assertFalse(plan.allocationPlan().regions().isEmpty());
        for (var region : plan.allocationPlan().regions()) {
            assertEquals(AllocationPlan.RegionKind.FIXED_ACYCLIC, region.kind());
        }
    }

    @Test
    void sharedSubstitutionProtectsUpstreamExactDemandAndFallsBackWithoutDeadlock() throws Exception {
        var netA = new CraftingTestNetwork();
        var c629 = CraftingTestNetwork.key("u182_c629");
        var c630 = CraftingTestNetwork.key("u182_c630");
        var subPart = CraftingTestNetwork.key("u182_subPart");
        var hatch = CraftingTestNetwork.key("u182_hatch");

        var hatchPattern = netA.pattern("hatch_sub",
            new Object[]{"u182_c629|u182_c630", 1, "u182_subPart", 1},
            new Object[]{"u182_hatch", 1});
        var upstream = netA.pattern("upstream_exact",
            new Object[]{"u182_c629", 1},
            new Object[]{"u182_subPart", 1});
        netA.store(c629, 2);
        netA.store(c630, 2);

        var timesA = new Object2LongOpenHashMap<IPatternDetails>();
        timesA.put(hatchPattern, 2L);
        timesA.put(upstream, 2L);
        var usedA = KeyCounter.checked();
        usedA.add(c629, 2L);
        usedA.add(c630, 2L);
        var planA = new CraftingPlan(new GenericStack(hatch, 2L), 64L, false, false,
            usedA, KeyCounter.checked(), KeyCounter.checked(), 0L, timesA, null, List.of(), null,
            new CraftingAttemptMetrics(), null);
        var calcA = netA.calculation(hatch, 2L);
        var allocA = UnifiedPlanTestFixtures.runOnWorkerThread(calcA, true,
            () -> CraftingCpuReplay.planJointAllocation(planA, calcA));
        assertNotNull(allocA, "Joint allocation with heuristic reservation must preserve exact upstream key and succeed");
        var preferred = allocA.preferredSlotInputs(hatchPattern);
        assertNotNull(preferred);
        assertEquals(c630, preferred.get(0).get(0).what(),
            "AllocationPlan must record concrete c630 binding for substituting slot");

        // Fallback safety: only c629 stocked (4x), c630 absent -> stall-fallback releases protection so plan succeeds.
        var netB = new CraftingTestNetwork();
        netB.addPattern(hatchPattern, 0);
        netB.addPattern(upstream, 0);
        netB.store(c629, 4);
        var usedB = KeyCounter.checked();
        usedB.add(c629, 4L);
        var planB = new CraftingPlan(new GenericStack(hatch, 2L), 64L, false, false,
            usedB, KeyCounter.checked(), KeyCounter.checked(), 0L, timesA, null, List.of(), null,
            new CraftingAttemptMetrics(), null);
        var calcB = netB.calculation(hatch, 2L);
        assertNotNull(UnifiedPlanTestFixtures.runOnWorkerThread(calcB, true,
            () -> CraftingCpuReplay.planJointAllocation(planB, calcB)),
            "Heuristic reservation must fall back cleanly and never falsely reject a feasible plan");
    }

    @Test
    void cyclicSccFastForwardsWithAssemblerPresentAndRecordsBootstrapSeeds() throws Exception {
        var f = new Fixture();
        var raw = item(Items.COAL);
        var catA = item(Items.IRON_INGOT);
        var catB = item(Items.GOLD_INGOT);
        var mid = item(Items.DIAMOND);
        var finalOut = item(Items.EMERALD);

        // 2-pattern cyclic SCC: (raw + catA -> mid + catB) and (catB -> catA)
        var step1 = new AEProcessingPattern(encodeProcessing(
            List.of(new GenericStack(raw, 1), new GenericStack(catA, 1)),
            List.of(new GenericStack(mid, 1), new GenericStack(catB, 1))));
        var step2 = processing(catB, 1, catA, 1);

        // Root assembler pattern consuming mid -> finalOut (so recordDispatchOrder == false!)
        var id = new ResourceLocation("ae2", "unified_cyclic_root_" + UUID.randomUUID().toString().replace("-", ""));
        var ing = NonNullList.<Ingredient>withSize(1, Ingredient.fromItem(Items.DIAMOND));
        var rootRecipe = new ShapedRecipes("test", 1, 1, ing, new ItemStack(Items.EMERALD)).setRegistryName(id);
        ForgeRegistries.RECIPES.register(rootRecipe);
        var grid = new ItemStack[9];
        Arrays.fill(grid, ItemStack.EMPTY);
        grid[0] = new ItemStack(Items.DIAMOND);
        var encoded = new ItemStack(Items.PAPER);
        AECraftingPattern.encode(encoded, rootRecipe, grid, new ItemStack(Items.EMERALD), false, false);
        var rootAssembler = new AECraftingPattern(AEItemKey.of(encoded), CraftingTestNetwork.world());

        f.net.addPattern(step1, 0);
        f.net.addPattern(step2, 0);
        f.net.addPattern(rootAssembler, 0);
        f.stock(raw, 5000);
        f.stock(catA, 1);

        var times = new Object2LongOpenHashMap<IPatternDetails>();
        times.put(step1, 5000L);
        times.put(step2, 5000L);
        times.put(rootAssembler, 5000L);
        var used = KeyCounter.checked();
        used.add(raw, 5000L);
        used.add(catA, 1L);
        var plan = new CraftingPlan(new GenericStack(finalOut, 5000L), 1024L, false, false,
            used, KeyCounter.checked(), KeyCounter.checked(), 0L, times, null, List.of(), null,
            new CraftingAttemptMetrics(), null);

        var calc = f.net.calculation(finalOut, 5000L);
        assertTrue(UnifiedPlanTestFixtures.runOnWorkerThread(calc, true,
            () -> CraftingCpuReplay.runs(plan, calc)),
            "Cyclic SCC with root assembler must fast-forward cleanly");
        var alloc = plan.allocationPlan();
        assertFalse(alloc.isEmpty());
        assertTrue(alloc.bootstrapSeeds().get(catA) >= 1L || alloc.bootstrapSeeds().get(catB) >= 1L,
            "AllocationPlan must record circulating bootstrap seed");
        boolean foundCyclic = false;
        for (var region : alloc.regions()) {
            if (region.kind() == AllocationPlan.RegionKind.CYCLIC_SCC) {
                foundCyclic = true;
                break;
            }
        }
        assertTrue(foundCyclic, "AllocationPlan must classify the 2-pattern loop as CYCLIC_SCC");
    }

    private static AEItemKey encodeProcessing(List<GenericStack> inputs, List<GenericStack> outputs) {
        var stack = new ItemStack(Items.PAPER);
        AEProcessingPattern.encode(stack, inputs, outputs);
        return AEItemKey.of(stack);
    }
}
