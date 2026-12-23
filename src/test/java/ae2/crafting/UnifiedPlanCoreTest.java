package ae2.crafting;

import ae2.api.crafting.IAssemblerPattern;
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

    @Test
    void productionPlanningPausesAndResumesAcrossSimulateForSlicesAndCleansUpOnCancel() throws Exception {
        var f = new Fixture();
        var out = item(Items.GOLDEN_APPLE);

        // Build a 4-slot substituting recipe with multiple candidates per slot and a deliberate slow custom matches()
        // so that a 200us planning slice quantum forces genuine multi-slice suspension and resumption.
        var variants = new AEItemKey[4];
        for (int i = 0; i < variants.length; i++) {
            var s = new ItemStack(Items.PAPER);
            var tag = new net.minecraft.nbt.NBTTagCompound();
            tag.setString("k", "slice_v" + i);
            s.setTagCompound(tag);
            variants[i] = AEItemKey.of(s);
            f.stock(variants[i], 4);
        }
        var targetKey = variants[3];
        var id = new ResourceLocation("ae2", "unified_slice_resume_" + UUID.randomUUID().toString().replace("-", ""));
        var stacks = new ItemStack[variants.length];
        for (int i = 0; i < variants.length; i++) stacks[i] = variants[i].toStack();
        var ingredients = NonNullList.withSize(4, Ingredient.fromStacks(stacks));
        var slowRecipe = new ShapedRecipes("test", 2, 2, ingredients, out.toStack()) {
            @Override
            public boolean matches(net.minecraft.inventory.InventoryCrafting inv, net.minecraft.world.World world) {
                long until = System.nanoTime() + 120_000L;
                while (System.nanoTime() < until) {
                    Thread.onSpinWait();
                }
                int[] gridSlots = {0, 1, 3, 4};
                for (int slotIdx : gridSlots) {
                    var stack = inv.getStackInSlot(slotIdx);
                    if (stack.isEmpty() || !targetKey.matches(stack)) return false;
                }
                return true;
            }
        }.setRegistryName(id);
        ForgeRegistries.RECIPES.register(slowRecipe);
        var grid = new ItemStack[9];
        Arrays.fill(grid, ItemStack.EMPTY);
        grid[0] = variants[0].toStack();
        grid[1] = variants[0].toStack();
        grid[3] = variants[0].toStack();
        grid[4] = variants[0].toStack();
        var encoded = new ItemStack(Items.PAPER);
        AECraftingPattern.encode(encoded, slowRecipe, grid, out.toStack(), true, false);
        var pattern = new AECraftingPattern(AEItemKey.of(encoded), CraftingTestNetwork.world());
        f.net.addPattern(pattern, 0);

        CraftingAssemblerSimulation.setPlanningSliceQuantumNanosForTest(250_000L);
        CraftingAssemblerSimulation.setSelectionTimeBudgetNanosForTest(5_000_000_000L);
        try {
            var calc = f.net.calculation(out, 1L);
            var worker = new java.util.concurrent.FutureTask<>(calc::run);
            var thread = new Thread(worker, "unified-slice-resume-test");
            thread.start();
            int ticks = 0;
            while (!worker.isDone() && ticks < 2000) {
                calc.simulateFor(500);
                ticks++;
            }
            var plan = worker.get(10, java.util.concurrent.TimeUnit.SECONDS);
            assertFalse(plan.simulation(), "Resumable multi-slice planning must solve cleanly");
            assertEquals(1L, plan.patternTimes().getLong(pattern));
            var sim = calc.assemblerSimulation(pattern);
            assertTrue(sim.planningSlicePauseCount() > 0L,
                "Expected real simulateFor slices to pause ResumableGridSearch at least once");
            assertTrue(sim.planningSliceResumeCount() > 0L,
                "Expected real simulateFor slices to resume ResumableGridSearch from saved stack");
            assertEquals(0, sim.suspendedPlanningSearchCount(),
                "Completed calculation must clean up all suspended searches");
            assertEquals(PlanVersionToken.UNKNOWN_VERSION, AllocationPlan.forPlan(plan).versionToken().recipeVersion(),
                "Custom matches() recipe must conservatively carry UNKNOWN_VERSION rather than a constant");

            // Cancellation mid-search must also roll back and clear all suspended searches.
            var cancelCalc = f.net.calculation(out, 1L);
            var cancelFuture = new java.util.concurrent.FutureTask<>(cancelCalc::run);
            var cancelThread = new Thread(cancelFuture, "unified-slice-cancel-test");
            cancelThread.start();
            cancelCalc.simulateFor(500);
            cancelCalc.cancel();
            try {
                cancelFuture.get(5, java.util.concurrent.TimeUnit.SECONDS);
            } catch (java.util.concurrent.ExecutionException | java.util.concurrent.CancellationException ignored) {
                // expected on cancellation
            }
            assertEquals(0, cancelCalc.assemblerSimulation(pattern).suspendedPlanningSearchCount(),
                "Cancelled calculation must clean up all suspended searches");
        } finally {
            CraftingAssemblerSimulation.setPlanningSliceQuantumNanosForTest(-1L);
            CraftingAssemblerSimulation.setSelectionTimeBudgetNanosForTest(-1L);
        }
    }

    @Test
    void recipeGenerationBumpTriggersRealRecomputeAndUnknownRecipesStayConservative() throws Exception {
        var net = new CraftingTestNetwork();
        var a = CraftingTestNetwork.key("ver_a");
        var b = CraftingTestNetwork.key("ver_b");
        var out = CraftingTestNetwork.key("ver_out");
        var p = net.pattern("ver_p", CraftingTestNetwork.of("ver_a", 1, "ver_b", 1),
            CraftingTestNetwork.of("ver_out", 1));
        net.store(a, 4);
        net.store(b, 4);

        long genBefore = RecipeVersionTracker.currentGeneration();
        assertTrue(genBefore >= 1L, "RecipeVersionTracker generation must start positive, never hardcoded 0");
        assertEquals(genBefore, RecipeVersionTracker.versionForPattern(p));

        var plan = net.plan(out, 2);
        assertFalse(plan.simulation());
        var allocPlan = AllocationPlan.forPlan(plan);
        assertEquals(genBefore, allocPlan.versionToken().recipeVersion(),
            "Deterministic processing plan must carry real positive recipe generation");
        assertTrue(allocPlan.versionToken().isFullyVerifiable());

        // Bumping recipe generation invalidates prior token under isStructureValidAgainst / isValidAgainst
        long genAfter = RecipeVersionTracker.bumpRecipeVersion();
        assertTrue(genAfter > genBefore);
        var liveToken = PlanVersionToken.forPlan(plan.patternTimes(), plan.usedItems(),
            allocPlan.versionToken().networkRevision(), genAfter);
        assertFalse(allocPlan.versionToken().isStructureValidAgainst(liveToken));
        assertFalse(allocPlan.versionToken().isValidAgainst(liveToken));

        // Unknown/foreign assembler pattern conservatively receives UNKNOWN_VERSION (-1L)
        var foreign = new IAssemblerPattern() {
            public AEItemKey getDefinition() { return p.getDefinition(); }
            public IPatternDetails.IInput[] getInputs() { return p.getInputs(); }
            public List<GenericStack> getOutputs() { return p.getOutputs(); }
            public boolean canSubstitute() { return true; }
            public boolean canSubstituteFluids() { return false; }
            public boolean isSlotEnabled(int slot) { return slot == 0; }
            public boolean isItemValid(int slot, AEItemKey key, net.minecraft.world.World world) { return false; }
            public void fillCraftingGrid(KeyCounter[] table, IAssemblerPattern.CraftingGridAccessor grid) {}
            public ItemStack assemble(net.minecraft.inventory.InventoryCrafting grid, net.minecraft.world.World world) {
                return ItemStack.EMPTY;
            }
        };
        assertEquals(PlanVersionToken.UNKNOWN_VERSION, RecipeVersionTracker.versionForPattern(foreign));
        var foreignTransition = RecipeTransition.describe(foreign, null, true, 1L);
        assertTrue(foreignTransition.isUnknownConservative());
        assertEquals(PlanVersionToken.UNKNOWN_VERSION, foreignTransition.versionToken().recipeVersion());
        assertFalse(foreignTransition.versionToken().isFullyVerifiable());
    }

    @Test
    void productionJointSubstitutionProtectsUnproducedExactInputAndRecordsHeterogeneousBatches() {
        // Case 1: subPattern (a|b -> mid) feeds exactPattern (a + mid -> out) with stock {a=1, b=1}.
        // Production planning + CraftingSeedReservations.ExactClaims must protect 'a' so subPattern takes 'b'.
        var net = new CraftingTestNetwork();
        var sub = net.pattern("joint_sub", CraftingTestNetwork.of("joint_a|joint_b", 1),
            CraftingTestNetwork.of("joint_mid", 1));
        var exact = net.pattern("joint_exact", CraftingTestNetwork.of("joint_a", 1, "joint_mid", 1),
            CraftingTestNetwork.of("joint_out", 1));
        net.store("joint_a", 1);
        net.store("joint_b", 1);
        var plan = net.plan("joint_out", 1);
        assertFalse(plan.simulation(),
            "Production planner must solve shared-stock substitution cleanly; used="
                + CraftingPlanningTestSupport.amounts(plan.usedItems())
                + " missing=" + CraftingPlanningTestSupport.amounts(plan.missingItems())
                + " times=" + plan.patternTimes());
        assertNull(CraftingTestNetwork.replay(plan), "Plan must replay cleanly without deadlock");
        var subBindings = AllocationPlan.forPlan(plan).bindingsFor(sub);
        assertEquals(1, subBindings.size());
        assertEquals(CraftingTestNetwork.key("joint_b"), subBindings.get(0).slotInputs().get(0).get(0).what(),
            "Sub pattern must be bound to joint_b, preserving joint_a for exact consumer");

        // Case 2: Fallback when only joint_a is in stock (joint_a=2, joint_b=0) must STILL succeed.
        var fallbackNet = new CraftingTestNetwork();
        fallbackNet.pattern("joint_sub", CraftingTestNetwork.of("joint_a|joint_b", 1),
            CraftingTestNetwork.of("joint_mid", 1));
        fallbackNet.pattern("joint_exact", CraftingTestNetwork.of("joint_a", 1, "joint_mid", 1),
            CraftingTestNetwork.of("joint_out", 1));
        fallbackNet.store("joint_a", 2);
        var fallbackPlan = fallbackNet.plan("joint_out", 1);
        assertFalse(fallbackPlan.simulation(), "Must never drop feasible solution when only primary key exists");
        assertNull(CraftingTestNetwork.replay(fallbackPlan));

        // Case 3: Heterogeneous per-batch bindings for the SAME pattern (2x alt_a then 2x alt_b).
        var heteroNet = new CraftingTestNetwork();
        var heteroPattern = heteroNet.pattern("hetero_p",
            CraftingTestNetwork.of("het_a|het_b", 1), CraftingTestNetwork.of("het_out", 1));
        heteroNet.store("het_a", 2);
        heteroNet.store("het_b", 2);
        var heteroPlan = heteroNet.plan("het_out", 4);
        assertFalse(heteroPlan.simulation());
        assertNull(CraftingTestNetwork.replay(heteroPlan));
        var heteroSteps = AllocationPlan.forPlan(heteroPlan).bindingsFor(heteroPattern);
        assertEquals(2, heteroSteps.size(),
            "Same pattern consuming 2x het_a then 2x het_b must record 2 ordered heterogeneous BoundSteps");
        assertEquals(2L, heteroSteps.get(0).crafts());
        assertEquals(CraftingTestNetwork.key("het_a"), heteroSteps.get(0).slotInputs().get(0).get(0).what());
        assertEquals(2L, heteroSteps.get(1).crafts());
        assertEquals(CraftingTestNetwork.key("het_b"), heteroSteps.get(1).slotInputs().get(0).get(0).what());
    }

    private static AEItemKey encodeProcessing(List<GenericStack> inputs, List<GenericStack> outputs) {
        var stack = new ItemStack(Items.PAPER);
        AEProcessingPattern.encode(stack, inputs, outputs);
        return AEItemKey.of(stack);
    }
}
