package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.crafting.ICraftingPlan;
import ae2.api.networking.crafting.ICraftingProvider;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.crafting.execution.CraftingCpuTestDriver;
import ae2.crafting.pattern.AECraftingPattern;
import ae2.helpers.patternprovider.PseudoPatternDetails;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.Ingredient;
import net.minecraft.item.crafting.ShapedRecipes;
import net.minecraft.util.NonNullList;
import net.minecraftforge.fml.common.registry.ForgeRegistries;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static ae2.crafting.CraftingRemainderFixtures.at;
import static ae2.crafting.CraftingRemainderFixtures.charge;
import static ae2.crafting.CraftingRemainderFixtures.damage;
import static ae2.crafting.CraftingRemainderFixtures.exact;
import static ae2.crafting.CraftingRemainderFixtures.item;
import static ae2.crafting.CraftingTestNetwork.crafts;
import static ae2.crafting.CraftingTestNetwork.key;
import static ae2.crafting.CraftingTestNetwork.of;
import static ae2.crafting.UnifiedPlanTestFixtures.ExhaustiveOracle;
import static ae2.crafting.UnifiedPlanTestFixtures.autoMaintenanceHatch;
import static ae2.crafting.UnifiedPlanTestFixtures.cyclicSccWithSubstitution;
import static ae2.crafting.UnifiedPlanTestFixtures.foreignAssemblerProxy;
import static ae2.crafting.UnifiedPlanTestFixtures.processingPattern;
import static ae2.crafting.UnifiedPlanTestFixtures.runOnWorkerThread;
import static ae2.crafting.UnifiedPlanTestFixtures.shapedAssemblerPattern;
import static ae2.crafting.UnifiedPlanTestFixtures.sharedResourceAndChlorineSubstitution;
import static ae2.crafting.UnifiedPlanTestFixtures.toolContainerAndDynamicNbt;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(30)
class UnifiedPlanSemanticOracleTest extends CraftingRecipeTestSupport {
    private static final AtomicInteger FLUID_RECIPE_IDS = new AtomicInteger();

    @Test
    void fixedProcessingAndNativeAssemblerPatternsClassifyAsFixedBatchable() {
        var iron = item(Items.IRON_INGOT);
        var coal = item(Items.COAL);
        var gold = item(Items.GOLD_INGOT);

        var proc = processingPattern(
            List.of(new GenericStack(iron, 2), new GenericStack(coal, 1)),
            List.of(new GenericStack(gold, 1)));
        var procTransition = RecipeTransition.describe(proc, null, true, 12L, 4L);

        assertEquals(RecipeTransition.Batchability.FIXED_BATCHABLE, procTransition.batchability());
        assertEquals("fixed-processing", procTransition.batchabilityReason());
        assertTrue(procTransition.canBatch());
        assertEquals(2, procTransition.slots().size());
        assertEquals(2L, procTransition.defaultConsumed().get(iron));
        assertEquals(1L, procTransition.defaultConsumed().get(coal));
        assertEquals(1L, procTransition.defaultOutputs().get(gold));
        assertTrue(procTransition.defaultRemainders().isEmpty());
        assertEquals(-2L, procTransition.netDelta().getLong(iron));
        assertEquals(-1L, procTransition.netDelta().getLong(coal));
        assertEquals(1L, procTransition.netDelta().getLong(gold));
        assertEquals(12L, procTransition.versionToken().networkRevision());
        assertEquals(4L, procTransition.versionToken().recipeVersion());
        assertThrows(UnsupportedOperationException.class, () -> procTransition.netDelta().addTo(iron, 1L));

        // Defensive counter copies: mutating returned counters must not alter transition state
        var consumedCopy = procTransition.defaultConsumed();
        consumedCopy.add(iron, 99L);
        assertEquals(2L, procTransition.defaultConsumed().get(iron));

        // Native AECraftingPattern without substitution, remainders, or fluid-substituted input
        var slots = new ItemStack[9];
        Arrays.fill(slots, ItemStack.EMPTY);
        slots[0] = iron.toStack();
        var ingredients = NonNullList.withSize(9, Ingredient.EMPTY);
        ingredients.set(0, Ingredient.fromStacks(iron.toStack()));
        var fixedAssembler = shapedAssemblerPattern(
            "fixed_native", gold, 1, false, false, slots, ingredients, null, null);

        var fixedTransition = RecipeTransition.describe(fixedAssembler, null, true, 12L, 4L);
        assertEquals(RecipeTransition.Batchability.FIXED_BATCHABLE, fixedTransition.batchability());
        assertEquals("fixed-native-assembler", fixedTransition.batchabilityReason());
        assertTrue(fixedTransition.canBatch());

        // canSubstituteFluids=true without an actual fluid-substituted slot remains fixed-native-assembler
        var fluidFlagNoFluidAssembler = shapedAssemblerPattern(
            "fixed_native_fluid_flag_unused", gold, 1, false, true, slots, ingredients, null, null);
        assertFalse(fluidFlagNoFluidAssembler.hasFluidSubstitutedInput());
        var fluidUnusedTransition = RecipeTransition.describe(fluidFlagNoFluidAssembler, null, true, 12L, 4L);
        assertEquals(RecipeTransition.Batchability.FIXED_BATCHABLE, fluidUnusedTransition.batchability());
        assertEquals("fixed-native-assembler", fluidUnusedTransition.batchabilityReason());

        // Unverified assembler result must downgrade to DYNAMIC_SIMULATE
        var unverified = RecipeTransition.describe(fixedAssembler, null, false, 12L, 4L);
        assertEquals(RecipeTransition.Batchability.DYNAMIC_SIMULATE, unverified.batchability());
        assertEquals("unverified-assembler-result", unverified.batchabilityReason());
        assertFalse(unverified.canBatch());
    }

    @Test
    void substitutableContainerToolFluidAndPseudoPatternsClassifyAsDynamicSimulate() {
        var net = new CraftingTestNetwork();
        var subProc = net.pattern("sub_proc", of("cl_a|cl_b", 2), of("hcl", 1));
        var subProcTransition = RecipeTransition.describe(subProc, null, true, 1L, 1L);
        assertEquals(RecipeTransition.Batchability.DYNAMIC_SIMULATE, subProcTransition.batchability());
        assertEquals("multi-or-invalid-candidate", subProcTransition.batchabilityReason());
        assertFalse(subProcTransition.canBatch());
        assertTrue(subProcTransition.slots().get(0).allowsSubstitution());

        net.container("filled_can", "empty_can");
        var containerProc = net.pattern("container_proc", of("filled_can", 1), of("acid", 1));
        var containerTransition = RecipeTransition.describe(containerProc, null, true, 1L, 1L);
        assertEquals(RecipeTransition.Batchability.DYNAMIC_SIMULATE, containerTransition.batchability());
        assertEquals("has-remainders", containerTransition.batchabilityReason());
        assertEquals(1L, containerTransition.defaultRemainders().get(key("empty_can")));
        assertEquals(1L, containerTransition.netDelta().getLong(key("empty_can")));
        assertEquals(-1L, containerTransition.netDelta().getLong(key("filled_can")));
        assertEquals(1L, containerTransition.netDelta().getLong(key("acid")));

        // Substitutable native assembler
        var iron = item(Items.IRON_INGOT);
        var gold = item(Items.GOLD_INGOT);
        var slots = new ItemStack[9];
        Arrays.fill(slots, ItemStack.EMPTY);
        slots[0] = iron.toStack();
        var ingredients = NonNullList.withSize(9, Ingredient.EMPTY);
        ingredients.set(0, Ingredient.fromStacks(iron.toStack(), gold.toStack()));
        var subAssembler = shapedAssemblerPattern(
            "sub_assembler", item(Items.CARROT), 1, true, false, slots, ingredients, null, null);
        var subAssemblerTransition = RecipeTransition.describe(subAssembler, null, true, 1L, 1L);
        assertEquals(RecipeTransition.Batchability.DYNAMIC_SIMULATE, subAssemblerTransition.batchability());
        assertEquals("substitutable-assembler", subAssemblerTransition.batchabilityReason());

        // Tool / assembler remainder pattern (both via recipe remainder and explicit defaultAssemblerRemainders)
        var toolFixture = new CraftingRemainderFixtures.Fixture();
        var toolRule = toolFixture.rule("tool_only", item(Items.CARROT), false,
            new CraftingRemainderFixtures.Slot[]{exact(damage(0)), exact(iron)},
            grid -> at(grid, 0, damage(1)));
        var toolRemainders = KeyCounter.checked();
        toolRemainders.add(damage(1), 1L);
        var toolTransition = RecipeTransition.describe(toolRule.pattern, toolRemainders, true, 1L, 1L);
        assertEquals(RecipeTransition.Batchability.DYNAMIC_SIMULATE, toolTransition.batchability());
        assertEquals("has-remainders", toolTransition.batchabilityReason());
        assertEquals(1L, toolTransition.defaultRemainders().get(damage(1)));
        assertEquals(1L, toolTransition.netDelta().getLong(damage(1)));
        assertEquals(-1L, toolTransition.netDelta().getLong(damage(0)));

        // Fluid-substituted native assembler
        var fluidRecipe = new ShapedRecipes("", 1, 1,
            NonNullList.from(Ingredient.EMPTY, Ingredient.fromItems(Items.WATER_BUCKET)),
            new ItemStack(Items.CARROT));
        fluidRecipe.setRegistryName("ae2_unified_test", "fluid_sub_" + FLUID_RECIPE_IDS.incrementAndGet());
        ForgeRegistries.RECIPES.register(fluidRecipe);
        var fluidSlots = new ItemStack[9];
        Arrays.fill(fluidSlots, ItemStack.EMPTY);
        fluidSlots[0] = new ItemStack(Items.WATER_BUCKET);
        var fluidDef = new ItemStack(Items.PAPER);
        AECraftingPattern.encode(fluidDef, fluidRecipe, fluidSlots, new ItemStack(Items.CARROT), false, true);
        var fluidPattern = new AECraftingPattern(AEItemKey.of(fluidDef), CraftingTestNetwork.world());
        assertTrue(fluidPattern.hasFluidSubstitutedInput());
        var fluidTransition = RecipeTransition.describe(fluidPattern, null, true, 1L, 1L);
        assertEquals(RecipeTransition.Batchability.DYNAMIC_SIMULATE, fluidTransition.batchability());
        assertEquals("fluid-substitutable-assembler", fluidTransition.batchabilityReason());

        // Pseudo pattern wrapping AEProcessingPattern
        var rawProc = processingPattern(
            List.of(new GenericStack(iron, 1)),
            List.of(new GenericStack(gold, 1)));
        var pseudo = PseudoPatternDetails.wrap(rawProc);
        assertTrue(PseudoPatternDetails.isPseudo(pseudo));
        var pseudoTransition = RecipeTransition.describe(pseudo, null, true, 1L, 1L);
        assertEquals(RecipeTransition.Batchability.DYNAMIC_SIMULATE, pseudoTransition.batchability());
        assertEquals("pseudo-pattern", pseudoTransition.batchabilityReason());
        assertFalse(pseudoTransition.canBatch());
    }

    @Test
    void foreignAssemblerProxyClassifiesAsUnknownConservativeAndNeverReadsOnWorkerThread() throws Exception {
        var fixture = new CraftingRemainderFixtures.Fixture();
        var inputKey = charge(3);
        var outputKey = item(Items.CARROT);
        fixture.stock(inputKey, 4L);
        var nativePattern = fixture.rule("foreign_delegate", outputKey, false,
            new CraftingRemainderFixtures.Slot[]{exact(inputKey)},
            CraftingRemainderFixtures::remaining).pattern;

        var tickThread = Thread.currentThread();
        var calls = new HashSet<String>();
        var foreign = foreignAssemblerProxy(nativePattern, tickThread, calls);
        assertFalse(CraftingCalculation.isNativePatternDescriptor(foreign));

        var job = fixture.net.calculation(outputKey, 1L);
        var transition = runOnWorkerThread(job, true,
            () -> RecipeTransition.describe(foreign, null, true, 19L, 7L));

        assertEquals(RecipeTransition.Batchability.UNKNOWN_CONSERVATIVE, transition.batchability());
        assertEquals("foreign-assembler-conservative", transition.batchabilityReason());
        assertFalse(transition.canBatch());
        assertEquals(19L, transition.versionToken().networkRevision());
        assertEquals(7L, transition.versionToken().recipeVersion());
        assertTrue(calls.containsAll(List.of(
            "getInputs", "getOutputs", "getDefinition", "canSubstitute", "canSubstituteFluids",
            "possibleInputs", "getMultiplier")),
            "expected foreign descriptor reads on tick thread, saw: " + calls);

        calls.clear();
        var token = runOnWorkerThread(job, true,
            () -> PlanVersionToken.forPattern(foreign, fixture.net.stock, 19L, 7L));
        assertTrue(transition.versionToken().isCompatibleStructure(token));
        assertTrue(calls.containsAll(List.of("getInputs", "getOutputs", "getDefinition")),
            "expected PlanVersionToken descriptor reads on tick thread, saw: " + calls);
    }

    @Test
    void planVersionTokenHashStockIsOrderIndependentAndInvalidatesOnVersionChanges() {
        var stockForward = KeyCounter.checked();
        stockForward.add(key("alpha"), 5L);
        stockForward.add(key("beta"), 13L);
        stockForward.add(key("gamma"), 29L);

        var stockReverse = KeyCounter.checked();
        stockReverse.add(key("gamma"), 29L);
        stockReverse.add(key("beta"), 13L);
        stockReverse.add(key("alpha"), 5L);

        assertEquals(PlanVersionToken.hashStock(stockForward), PlanVersionToken.hashStock(stockReverse));

        // Zero-count entry must not alter the stock hash
        stockReverse.add(key("transient"), 7L);
        stockReverse.remove(key("transient"), 7L);
        assertEquals(PlanVersionToken.hashStock(stockForward), PlanVersionToken.hashStock(stockReverse));
        assertEquals(0L, PlanVersionToken.hashStock(null));
        assertEquals(0L, PlanVersionToken.hashStock(KeyCounter.checked()));

        var net = new CraftingTestNetwork();
        var p1 = net.pattern("p1", of("alpha", 1), of("mid", 1));
        var p2 = net.pattern("p2", of("mid", 1), of("out", 1));

        var mapForward = new Object2LongOpenHashMap<IPatternDetails>();
        mapForward.put(p1, 3L);
        mapForward.put(p2, 2L);
        var mapReverse = new Object2LongOpenHashMap<IPatternDetails>();
        mapReverse.put(p2, 2L);
        mapReverse.put(p1, 3L);

        var token1 = PlanVersionToken.forPlan(mapForward, stockForward, 10L, 1L);
        var token2 = PlanVersionToken.forPlan(mapReverse, stockReverse, 10L, 1L);
        assertTrue(token1.matches(token2));
        assertEquals(token1, token2);
        assertEquals(token1.hashCode(), token2.hashCode());

        // Stock mutation invalidates matches() while keeping structure compatible
        stockReverse.add(key("alpha"), 1L);
        var stockChanged = PlanVersionToken.forPlan(mapReverse, stockReverse, 10L, 1L);
        assertNotEquals(token1.stockHash(), stockChanged.stockHash());
        assertFalse(token1.matches(stockChanged));
        assertTrue(token1.isCompatibleStructure(stockChanged));

        // Network revision, recipe version, and pattern craft-count changes invalidate structure
        var netRevChanged = PlanVersionToken.forPlan(mapForward, stockForward, 11L, 1L);
        var recipeVerChanged = PlanVersionToken.forPlan(mapForward, stockForward, 10L, 2L);
        mapForward.put(p2, 3L);
        var countChanged = PlanVersionToken.forPlan(mapForward, stockForward, 10L, 1L);

        assertFalse(token1.matches(netRevChanged));
        assertFalse(token1.isCompatibleStructure(netRevChanged));
        assertFalse(token1.matches(recipeVerChanged));
        assertFalse(token1.isCompatibleStructure(recipeVerChanged));
        assertFalse(token1.matches(countChanged));
        assertFalse(token1.isCompatibleStructure(countChanged));

        // AllocationPlan builder and compatibility contract
        assertTrue(AllocationPlan.EMPTY.isEmpty());
        var consumed = KeyCounter.checked();
        consumed.add(key("alpha"), 3L);
        var produced = KeyCounter.checked();
        produced.add(key("mid"), 3L);
        var regionDelta = new AEKey2LongMap.CheckedOpenHashMap();
        regionDelta.put(key("alpha"), -3L);
        regionDelta.put(key("mid"), 3L);
        var slotBinding = List.of(List.of(new GenericStack(key("alpha"), 1L)));

        var alloc = AllocationPlan.builder(token1)
            .addStep(new AllocationPlan.BoundStep(
                p1, 3L, slotBinding, consumed, produced, KeyCounter.checked(),
                AllocationPlan.RegionKind.FIXED_ACYCLIC))
            .addRegion(new AllocationPlan.RegionSummary(
                0, AllocationPlan.RegionKind.FIXED_ACYCLIC, List.of(p1),
                consumed, regionDelta, 3L))
            .addRequiredStock(key("alpha"), 3L)
            .addBootstrapSeed(key("seed"), 1L)
            .build();

        assertFalse(alloc.isEmpty());
        assertTrue(alloc.isCompatibleWith(token2));
        assertFalse(alloc.isCompatibleWith(stockChanged));
        assertFalse(alloc.isCompatibleWith(netRevChanged));
        assertEquals(1, alloc.bindingsFor(p1).size());
        assertEquals(slotBinding, alloc.preferredSlotInputs(p1));
        assertEquals(3L, alloc.totalRequiredStock().get(key("alpha")));
        assertEquals(1L, alloc.bootstrapSeeds().get(key("seed")));
    }

    @Test
    void sharedResourceMultiConsumerAndChlorineDualSubstitutionMatchExhaustiveOracle() {
        long[][] stockCases = {
            // {brine, rock_salt, chlorine_a, chlorine_b, catalyst_a, catalyst_b, requested}
            {3, 1, 0, 0, 1, 0, 1}, // exact feasible: 1 brine for pvc, 2 brine -> cl_a, 1 rock_salt -> cl_b
            {2, 1, 0, 0, 1, 0, 1}, // infeasible: brine too tight for both pvc and electrolysis
            {1, 2, 0, 0, 0, 1, 1}, // feasible via backup salt cracking + catalyst_b
            {2, 2, 1, 1, 1, 1, 2}, // feasible for 2 polymers using mixed chlorine and catalyst substitutes
            {2, 1, 1, 0, 2, 0, 2}, // infeasible: only 3 chlorine-equivalents total for 4 needed
            {4, 2, 0, 0, 1, 1, 2}, // infeasible: 2 brine for 2 pvc leaves 2 brine -> 1 cl_a + 2 rock_salt -> 2 cl_b (3 < 4 cl)
            {6, 2, 0, 0, 1, 1, 2}  // feasible: 2 brine for 2 pvc + 4 brine -> 2 cl_a + 2 rock_salt -> 2 cl_b = 4 cl
        };

        for (int idx = 0; idx < stockCases.length; idx++) {
            long[] c = stockCases[idx];
            var scenario = sharedResourceAndChlorineSubstitution();
            var net = scenario.net();
            net.store("brine", c[0]);
            net.store("rock_salt", c[1]);
            net.store("chlorine_a", c[2]);
            net.store("chlorine_b", c[3]);
            net.store("catalyst_a", c[4]);
            net.store("catalyst_b", c[5]);
            long requested = c[6];

            var initialStock = amounts(net.stock);
            boolean oracleFeasible = ExhaustiveOracle.isReachable(
                initialStock, scenario.allPatterns(), key("polymer"), requested, 12, 20_000);

            var plan = net.plan("polymer", requested);
            boolean plannerFeasible = !plan.simulation() && plan.missingItems().isEmpty();
            assertEquals(oracleFeasible, plannerFeasible,
                "case " + idx + " feasibility mismatch vs exhaustive oracle; stock=" + initialStock);
            assertAllocationPlanConsistent(plan);

            if (oracleFeasible) {
                complete(net, plan, "polymer", requested);
                ExhaustiveOracle.assertPlanExecutableAndConserved(plan, initialStock, 20_000);
            }
        }
    }

    @Test
    void autoMaintenanceHatchTopologySupportsOreDictSelfContainmentAnd1k10kScaling() {
        // 1. Compare canSubstitute=false vs canSubstitute=true with circuitHvAlt and circuitHvUpstream in stock
        var exactScenario = autoMaintenanceHatch(false, 16);
        exactScenario.storeRawMaterialsForScale(20L);
        exactScenario.net().store(exactScenario.circuitHvAlt(), 4L);
        exactScenario.net().store(exactScenario.circuitHvUpstream(), 4L);

        var exactPlan = exactScenario.net().plan(exactScenario.autoMaintenanceHatch(), 4L);
        complete(exactScenario.net(), exactPlan, exactScenario.autoMaintenanceHatch(), 4L);
        assertEquals(0L, exactPlan.usedItems().get(exactScenario.circuitHvAlt()),
            "canSubstitute=false must not substitute sibling circuitHvAlt");
        assertEquals(4L, crafts(exactPlan, exactScenario.circuitHvMainPattern()),
            "canSubstitute=false must upgrade upstream circuitHv into exact circuitHvMain");
        assertEquals(2L, exactPlan.usedItems().get(exactScenario.tin()));
        assertEquals(2L, exactPlan.usedItems().get(exactScenario.lead()));
        assertAllocationPlanConsistent(exactPlan);

        var subScenario = autoMaintenanceHatch(true, 16);
        subScenario.storeRawMaterialsForScale(20L);
        subScenario.net().store(subScenario.circuitHvAlt(), 2L);
        subScenario.net().store(subScenario.circuitHvUpstream(), 2L);

        var subPlan = subScenario.net().plan(subScenario.autoMaintenanceHatch(), 4L);
        complete(subScenario.net(), subPlan, subScenario.autoMaintenanceHatch(), 4L);
        assertEquals(0L, crafts(subPlan, subScenario.circuitHvMainPattern()),
            "canSubstitute=true must reuse circuitHvAlt and circuitHvUpstream directly without upgrading");
        assertEquals(2L, subPlan.usedItems().get(subScenario.circuitHvAlt()));
        assertEquals(2L, subPlan.usedItems().get(subScenario.circuitHvUpstream()));
        assertEquals(0L, subPlan.usedItems().get(subScenario.tin()));
        assertEquals(0L, subPlan.usedItems().get(subScenario.lead()));
        assertAllocationPlanConsistent(subPlan);

        // 2. Scale verification at 1k and 10k with distractor Items.PAPER NBT variants
        long[] scales = {1_000L, 10_000L};
        for (long scale : scales) {
            var exactScale = autoMaintenanceHatch(false, 32);
            exactScale.storeRawMaterialsForScale(scale);
            var exactScalePlan = exactScale.net().plan(exactScale.autoMaintenanceHatch(), scale);
            complete(exactScale.net(), exactScalePlan, exactScale.autoMaintenanceHatch(), scale);
            assertEquals(scale, crafts(exactScalePlan, exactScale.hatchPattern()));
            assertEquals(scale, crafts(exactScalePlan, exactScale.casingPattern()));
            assertEquals(scale, crafts(exactScalePlan, exactScale.robotArmPattern()));
            assertEquals(scale, crafts(exactScalePlan, exactScale.sensorPattern()));
            assertEquals(scale, crafts(exactScalePlan, exactScale.circuitHvMainPattern()));
            assertEquals(scale, crafts(exactScalePlan, exactScale.circuitHvUpstreamPattern()));
            assertEquals(scale / 2L, crafts(exactScalePlan, exactScale.solderPattern()));
            assertEquals(7L * scale, exactScalePlan.usedItems().get(exactScale.steel()));
            assertEquals(3L * scale, exactScalePlan.usedItems().get(exactScale.copper()));
            assertEquals(3L * scale, exactScalePlan.usedItems().get(exactScale.silicon()));
            assertEquals(scale / 2L, exactScalePlan.usedItems().get(exactScale.tin()));
            assertEquals(scale / 2L, exactScalePlan.usedItems().get(exactScale.lead()));
            assertAllocationPlanConsistent(exactScalePlan);

            var subScale = autoMaintenanceHatch(true, 32);
            subScale.storeRawMaterialsForScale(scale);
            var subScalePlan = subScale.net().plan(subScale.autoMaintenanceHatch(), scale);
            complete(subScale.net(), subScalePlan, subScale.autoMaintenanceHatch(), scale);
            assertEquals(scale, crafts(subScalePlan, subScale.hatchPattern()));
            assertEquals(scale, crafts(subScalePlan, subScale.casingPattern()));
            assertEquals(scale, crafts(subScalePlan, subScale.robotArmPattern()));
            assertEquals(scale, crafts(subScalePlan, subScale.sensorPattern()));
            assertEquals(scale, crafts(subScalePlan, subScale.circuitHvUpstreamPattern()));
            assertEquals(7L * scale, subScalePlan.usedItems().get(subScale.steel()));
            assertEquals(3L * scale, subScalePlan.usedItems().get(subScale.copper()));
            assertEquals(3L * scale, subScalePlan.usedItems().get(subScale.silicon()));
            assertAllocationPlanConsistent(subScalePlan);
        }
    }

    @Test
    void cyclicSccWithSubstitutionMatchesSeedBoundariesAndExhaustiveOracle() {
        // 1. Missing bootstrap seed: infeasible
        var noSeed = cyclicSccWithSubstitution();
        noSeed.net().store("flux_a", 5L);
        noSeed.net().store("flux_b", 5L);
        noSeed.net().store("fuel", 10L);
        var noSeedStock = amounts(noSeed.net().stock);
        assertFalse(ExhaustiveOracle.isReachable(
            noSeedStock, noSeed.allPatterns(), key("scc_product"), 2L, 10, 10_000));
        var noSeedPlan = noSeed.net().plan("scc_product", 2L);
        assertTrue(noSeedPlan.simulation() || !noSeedPlan.missingItems().isEmpty(),
            "missing bootstrap seed must not produce a complete plan");

        // 2. Exact minimal seed (loop_a=1, flux_a=1, flux_b=1, fuel=2 -> request 3)
        var exactSeed = cyclicSccWithSubstitution();
        exactSeed.net().store("loop_a", 1L);
        exactSeed.net().store("flux_a", 1L);
        exactSeed.net().store("flux_b", 1L);
        exactSeed.net().store("fuel", 2L);
        var exactSeedStock = amounts(exactSeed.net().stock);
        assertTrue(ExhaustiveOracle.isReachable(
            exactSeedStock, exactSeed.allPatterns(), key("scc_product"), 3L, 12, 20_000));
        var exactSeedPlan = exactSeed.net().plan("scc_product", 3L);
        complete(exactSeed.net(), exactSeedPlan, "scc_product", 3L);
        ExhaustiveOracle.assertPlanExecutableAndConserved(exactSeedPlan, exactSeedStock, 20_000);
        assertEquals(2L, crafts(exactSeedPlan, exactSeed.step1()));
        assertEquals(2L, crafts(exactSeedPlan, exactSeed.step2()));
        assertEquals(3L, crafts(exactSeedPlan, exactSeed.consume()));
        assertAllocationPlanConsistent(exactSeedPlan);

        // 3. One fuel short with exact seed: infeasible
        var shortFuel = cyclicSccWithSubstitution();
        shortFuel.net().store("loop_a", 1L);
        shortFuel.net().store("flux_a", 1L);
        shortFuel.net().store("flux_b", 1L);
        shortFuel.net().store("fuel", 1L);
        assertFalse(ExhaustiveOracle.isReachable(
            amounts(shortFuel.net().stock), shortFuel.allPatterns(), key("scc_product"), 3L, 12, 20_000));
        var shortFuelPlan = shortFuel.net().plan("scc_product", 3L);
        assertTrue(shortFuelPlan.simulation() || !shortFuelPlan.missingItems().isEmpty());

        // 4. Abundant seeds: safe fast-forward at larger targets (40 and 200)
        long[] largeRequests = {40L, 200L};
        for (long targetAmount : largeRequests) {
            var abundant = cyclicSccWithSubstitution();
            abundant.net().store("loop_a", 16L);
            abundant.net().store("flux_a", 120L);
            abundant.net().store("flux_b", 120L);
            abundant.net().store("fuel", 240L);
            var plan = abundant.net().plan("scc_product", targetAmount);
            complete(abundant.net(), plan, "scc_product", targetAmount);
            assertNull(CraftingTestNetwork.replay(plan), "abundant-seed SCC plan must replay cleanly");
            assertEquals(targetAmount, crafts(plan, abundant.consume()));
            assertEquals(targetAmount - 16L, crafts(plan, abundant.step1()));
            assertEquals(targetAmount - 16L, crafts(plan, abundant.step2()));
            assertAllocationPlanConsistent(plan);
        }
    }

    @Test
    void durableToolContainerAndDynamicNbtMatchExhaustiveWholeGridOracle() {
        // Case A: exact boundary for 2 devices (damage(1) has 2 uses left, charge(2) has 2 uses left)
        var exactCase = toolContainerAndDynamicNbt();
        exactCase.fixture().stock(damage(1), 1L);
        exactCase.fixture().stock(exactCase.filledCanister(), 2L);
        exactCase.fixture().stock(charge(2), 1L);
        exactCase.fixture().stock(exactCase.ingot(), 4L);

        assertTrue(exactCase.fixture().reachableExhaustively(
            exactCase.fixture().net.stock, exactCase.device(), 2L));
        var exactPlan = exactCase.fixture().net.plan(exactCase.device(), 2L);
        complete(exactCase.fixture().net, exactPlan, exactCase.device(), 2L);
        exactCase.fixture().assertExecutable(exactPlan);
        assertAllocationPlanConsistent(exactPlan);

        // Case B: tool durability 1 short (damage(2) has only 1 use left for 2 requested devices)
        var shortTool = toolContainerAndDynamicNbt();
        shortTool.fixture().stock(damage(2), 1L);
        shortTool.fixture().stock(shortTool.filledCanister(), 2L);
        shortTool.fixture().stock(charge(2), 1L);
        shortTool.fixture().stock(shortTool.ingot(), 4L);

        assertFalse(shortTool.fixture().reachableExhaustively(
            shortTool.fixture().net.stock, shortTool.device(), 2L));
        var shortToolPlan = shortTool.fixture().net.plan(shortTool.device(), 2L);
        assertTrue(shortToolPlan.simulation() || !shortToolPlan.missingItems().isEmpty());

        // Case C: dynamic NBT charge 1 short (charge(1) has only 1 use left for 2 requested devices)
        var shortCharge = toolContainerAndDynamicNbt();
        shortCharge.fixture().stock(damage(1), 1L);
        shortCharge.fixture().stock(shortCharge.filledCanister(), 2L);
        shortCharge.fixture().stock(charge(1), 1L);
        shortCharge.fixture().stock(shortCharge.ingot(), 4L);

        assertFalse(shortCharge.fixture().reachableExhaustively(
            shortCharge.fixture().net.stock, shortCharge.device(), 2L));
        var shortChargePlan = shortCharge.fixture().net.plan(shortCharge.device(), 2L);
        assertTrue(shortChargePlan.simulation() || !shortChargePlan.missingItems().isEmpty());
    }

    @Test
    void versionInvalidationCancelRestoreProviderRejectionAndPartialReceiptConserveMaterials() throws Exception {
        var net = new CraftingTestNetwork();
        var iron = item(Items.IRON_INGOT);
        var plate = item(Items.GOLD_INGOT);
        var gem = item(Items.EMERALD);

        var makePlate = net.addPattern(processingPattern(
            List.of(new GenericStack(iron, 2)),
            List.of(new GenericStack(plate, 1))), 0);
        var makeGem = net.addPattern(processingPattern(
            List.of(new GenericStack(plate, 1)),
            List.of(new GenericStack(gem, 1))), 0);
        net.store(iron, 8L);

        var plan = net.plan(gem, 4L);
        complete(net, plan, gem, 4L);
        assertAllocationPlanConsistent(plan);

        // 1. Version token compatibility and invalidation on state changes
        var baseToken = PlanVersionToken.forPlan(plan.patternTimes(), net.stock, 1L, 1L);
        var alloc = AllocationPlan.builder(baseToken)
            .addRequiredStock(iron, 8L)
            .build();
        assertTrue(alloc.isCompatibleWith(PlanVersionToken.forPlan(plan.patternTimes(), net.stock, 1L, 1L)));
        net.store(iron, 1L);
        var afterStockChange = PlanVersionToken.forPlan(plan.patternTimes(), net.stock, 1L, 1L);
        assertFalse(alloc.isCompatibleWith(afterStockChange));
        assertTrue(baseToken.isCompatibleStructure(afterStockChange));
        assertFalse(baseToken.isCompatibleStructure(
            PlanVersionToken.forPlan(plan.patternTimes(), net.stock, 2L, 1L)));

        // 2. Calculation cancellation contract
        var cancellable = net.calculation(gem, 4L);
        assertFalse(cancellable.isCancelledForSearch());
        cancellable.cancel();
        assertTrue(cancellable.isCancelledForSearch());

        // 3. CPU execution: provider rejection, mid-job save/restore, partial receipt & over-delivery conservation
        var cpu = new CraftingCpuTestDriver(plan, CraftingTestNetwork.world());
        plan.usedItems().forEach(cpu::stock);
        assertEquals(8L, cpu.stored(iron));

        var provider = new RejectingAndCountingProvider(List.of(makePlate, makeGem), 2);
        // First 2 push attempts are rejected; inventory must stay intact (no swallowed iron)
        assertEquals(0, cpu.run(provider, 1));
        assertEquals(8L, cpu.stored(iron));
        assertEquals(0L, cpu.pending(plate));
        assertEquals(0, cpu.run(provider, 1));
        assertEquals(8L, cpu.stored(iron));
        assertEquals(0L, cpu.pending(plate));

        // Push 2 plate crafts (4 iron -> 2 pending plates), then save and restore CPU state
        assertEquals(1, cpu.run(provider, 1));
        assertEquals(1, cpu.run(provider, 1));
        assertEquals(4L, cpu.stored(iron));
        assertEquals(2L, cpu.pending(plate));
        assertEquals(2L, provider.acceptedCrafts(makePlate));

        cpu.saveAndRestore();
        assertEquals(4L, cpu.stored(iron));
        assertEquals(2L, cpu.pending(plate));
        assertEquals(6L, cpu.remaining());

        // Partial delivery of 1 plate, then push remaining 2 plate crafts and deliver remaining 3 plates (with over-delivery)
        assertEquals(1L, cpu.deliver(plate, 1L));
        assertEquals(1L, cpu.stored(plate));
        assertEquals(1L, cpu.pending(plate));

        // Drive all remaining plate crafts (budget=2 pushes the 2 remaining plate crafts or gem craft)
        int safety = 0;
        long totalDeliveredGems = 0L;
        while (cpu.remaining() > 0 && safety++ < 32) {
            cpu.run(provider, 1);
            long pendingPlates = cpu.pending(plate);
            if (pendingPlates > 0L) {
                long accepted = cpu.deliver(plate, 1L);
                assertEquals(1L, accepted);
            }
            long pendingGems = cpu.pending(gem);
            if (pendingGems > 0L) {
                // Attempt over-delivery; CPU must clamp to exact pending amount
                long accepted = cpu.deliver(gem, pendingGems + 5L);
                assertEquals(pendingGems, accepted);
                totalDeliveredGems += accepted;
            }
        }
        // Drain any remaining pending outputs after tasks hit 0
        while (cpu.pending(gem) > 0L && safety++ < 64) {
            long pendingGems = cpu.pending(gem);
            long accepted = cpu.deliver(gem, pendingGems + 5L);
            assertEquals(pendingGems, accepted);
            totalDeliveredGems += accepted;
        }

        assertEquals(0L, cpu.remaining());
        assertEquals(0L, cpu.stored(iron));
        assertEquals(0L, cpu.stored(plate));
        assertEquals(0L, cpu.pending(plate));
        assertEquals(0L, cpu.pending(gem));
        assertEquals(4L, totalDeliveredGems);
        assertEquals(4L, cpu.stored(gem));
        assertEquals(4L, provider.acceptedCrafts(makePlate));
        assertEquals(4L, provider.acceptedCrafts(makeGem));
        // Completed job rejects any further over-delivery
        assertEquals(0L, cpu.deliver(gem, 1L));
    }

    private static void assertAllocationPlanConsistent(ICraftingPlan plan) {
        if (!(plan instanceof CraftingPlan concrete)) {
            return;
        }
        var alloc = concrete.allocationPlan();
        assertNotNull(alloc, "CraftingPlan.allocationPlan() must never be null");
        assertNotNull(alloc.versionToken(), "AllocationPlan.versionToken() must never be null");
        if (!alloc.isEmpty()) {
            assertTrue(alloc.isCompatibleWith(alloc.versionToken()));
            var stepTotals = new HashMap<IPatternDetails, Long>();
            for (var step : alloc.steps()) {
                assertTrue(step.crafts() > 0L, "BoundStep must have positive crafts");
                stepTotals.merge(step.pattern(), step.crafts(), Long::sum);
            }
            if (!stepTotals.isEmpty()) {
                for (var entry : stepTotals.entrySet()) {
                    assertTrue(plan.patternTimes().getLong(entry.getKey()) >= entry.getValue(),
                        "AllocationPlan crafts exceed plan patternTimes for " + entry.getKey());
                }
            }
        }
    }

    private static final class RejectingAndCountingProvider implements ICraftingProvider {
        private final List<IPatternDetails> patterns;
        private final Map<IPatternDetails, Long> accepted = new HashMap<>();
        private int rejectionsRemaining;

        RejectingAndCountingProvider(List<IPatternDetails> patterns, int initialRejections) {
            this.patterns = patterns;
            this.rejectionsRemaining = initialRejections;
        }

        @Override
        public List<? extends IPatternDetails> getAvailablePatterns() {
            return this.patterns;
        }

        @Override
        public boolean pushPattern(IPatternDetails patternDetails, KeyCounter[] inputHolder, int multiplier) {
            if (this.rejectionsRemaining > 0) {
                this.rejectionsRemaining--;
                return false;
            }
            if (multiplier <= 0) {
                return false;
            }
            this.accepted.merge(patternDetails, (long) multiplier, Long::sum);
            return true;
        }

        @Override
        public boolean isBusy() {
            return false;
        }

        long acceptedCrafts(IPatternDetails pattern) {
            return this.accepted.getOrDefault(pattern, 0L);
        }
    }
}
