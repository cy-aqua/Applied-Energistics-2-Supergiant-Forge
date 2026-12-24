package ae2.crafting;

import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.core.localization.PlayerMessages;
import ae2.crafting.inv.NetworkCraftingSimulationState;
import ae2.crafting.pattern.AECraftingPattern;
import ae2.crafting.pattern.AEProcessingPattern;
import net.minecraft.init.Items;
import net.minecraft.inventory.InventoryCrafting;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.IRecipe;
import net.minecraft.item.crafting.Ingredient;
import net.minecraft.util.NonNullList;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.World;
import net.minecraftforge.common.crafting.CraftingHelper;
import net.minecraftforge.fml.common.registry.ForgeRegistries;
import net.minecraftforge.oredict.ShapedOreRecipe;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static ae2.crafting.CraftingRemainderFixtures.Fixture;
import static ae2.crafting.CraftingRemainderFixtures.Slot;
import static ae2.crafting.CraftingRemainderFixtures.damage;
import static ae2.crafting.CraftingRemainderFixtures.item;
import static ae2.crafting.CraftingRemainderFixtures.remaining;
import static ae2.crafting.CraftingRemainderFixtures.tool;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(15)
class CraftingPerfAndBudgetTest extends CraftingRecipeTestSupport {
    private static final AtomicInteger IDS = new AtomicInteger();

    private static ItemStack metaStack(Item item, int meta) {
        return new ItemStack(item, 1, meta);
    }

    private static AEProcessingPattern processing(AEItemKey out, long outAmt, Object... inputs) {
        var inStacks = new java.util.ArrayList<GenericStack>();
        for (int i = 0; i < inputs.length; i += 2) {
            inStacks.add(new GenericStack((AEItemKey) inputs[i], ((Number) inputs[i + 1]).longValue()));
        }
        var def = new ItemStack(Items.PAPER);
        AEProcessingPattern.encode(def, inStacks, List.of(new GenericStack(out, outAmt)));
        return new AEProcessingPattern(AEItemKey.of(def));
    }

    private static final class SubclassShapedOreRecipe extends ShapedOreRecipe {
        SubclassShapedOreRecipe(ResourceLocation group, ItemStack result, CraftingHelper.ShapedPrimer primer) {
            super(group, result, primer);
        }

        @Override
        public NonNullList<ItemStack> getRemainingItems(InventoryCrafting inv) {
            return super.getRemainingItems(inv);
        }
    }

    private static final class CustomMatchShapedOreRecipe extends ShapedOreRecipe {
        CustomMatchShapedOreRecipe(ResourceLocation group, ItemStack result, CraftingHelper.ShapedPrimer primer) {
            super(group, result, primer);
        }

        @Override
        public boolean matches(InventoryCrafting inv, World world) {
            return super.matches(inv, world);
        }
    }

    @Test
    void coldAndWarmGraphReuseKeepExactSteelCountWithSubstitutableAssemblerAndAlternativeProducers() {
        var net = new CraftingTestNetwork();
        var id = IDS.incrementAndGet();
        var iron = AEItemKey.of(Items.IRON_INGOT);
        var steel = AEItemKey.of(Items.GOLD_INGOT);
        var rod = AEItemKey.of(metaStack(Items.DYE, 1));
        var magRod = AEItemKey.of(metaStack(Items.DYE, 2));
        var rotor = AEItemKey.of(Items.CLAY_BALL);
        var bolt = AEItemKey.of(Items.FLINT);
        var screw = AEItemKey.of(Items.FEATHER);
        var motor = AEItemKey.of(metaStack(Items.COAL, 0));
        var pump = AEItemKey.of(metaStack(Items.COAL, 1));
        var tower = AEItemKey.of(Items.NETHER_STAR);

        net.store(iron, 1_000_000L);
        net.addPattern(processing(steel, 1, iron, 1), 0);
        // Two alternative producers for rod (like GregTech Steel Rod Extruder + Lathe)
        net.addPattern(processing(rod, 2, steel, 1), 10);
        net.addPattern(processing(rod, 1, steel, 1), 5);
        net.addPattern(processing(magRod, 1, rod, 1), 0);
        net.addPattern(processing(rotor, 1, steel, 4), 0);
        net.addPattern(processing(bolt, 8, steel, 1), 0);
        net.addPattern(processing(screw, 1, bolt, 1), 0);

        // Motor is a 3x3 crafting pattern (canSubstitute=false, canSubstituteFluids=true)
        var motorPrimer = CraftingHelper.parseShaped("M  ", "   ", "   ", 'M', magRod.toStack());
        var motorRecipe = new SubclassShapedOreRecipe(new ResourceLocation("ae2_perf_test", "motor_" + id),
            motor.toStack(), motorPrimer);
        motorRecipe.setRegistryName("ae2_perf_test", "motor_" + id);
        ForgeRegistries.RECIPES.register(motorRecipe);
        var motorSlots = new ItemStack[9];
        Arrays.fill(motorSlots, ItemStack.EMPTY);
        motorSlots[0] = magRod.toStack();
        var motorDef = new ItemStack(Items.PAPER);
        AECraftingPattern.encode(motorDef, motorRecipe, motorSlots, motor.toStack(), false, true);
        net.addPattern(new AECraftingPattern(AEItemKey.of(motorDef), CraftingTestNetwork.world()), 0);

        // Pump shares primary item (Items.COAL) with Motor, consuming Rotor, Screw, Motor
        net.addPattern(processing(pump, 1, rotor, 1, screw, 1, motor, 1), 0);

        // Tower is a substitutable crafting pattern consuming 2 Pumps
        var towerPrimer = CraftingHelper.parseShaped("P P", "   ", "   ", 'P', pump.toStack());
        var towerRecipe = new SubclassShapedOreRecipe(new ResourceLocation("ae2_perf_test", "tower_" + id),
            tower.toStack(), towerPrimer);
        towerRecipe.setRegistryName("ae2_perf_test", "tower_" + id);
        ForgeRegistries.RECIPES.register(towerRecipe);
        var towerSlots = new ItemStack[9];
        Arrays.fill(towerSlots, ItemStack.EMPTY);
        towerSlots[0] = pump.toStack();
        towerSlots[2] = pump.toStack();
        var towerDef = new ItemStack(Items.PAPER);
        AECraftingPattern.encode(towerDef, towerRecipe, towerSlots, tower.toStack(), true, false);
        net.addPattern(new AECraftingPattern(AEItemKey.of(towerDef), CraftingTestNetwork.world()), 0);

        // Cold plan (builds graph + discovers boundaries)
        var cold = net.plan(tower, 1);
        // Warm plan (reuses cached graph with added boundary edges)
        var warm = net.plan(tower, 1);
        // Scaled warm plan x100
        var warm100 = net.plan(tower, 100);

        // Exact steel needed for 1 tower: 2*4 (rotors) + 1 (8 bolts) + 1 (2 rods) = 10
        assertEquals(10L, cold.usedItems().get(iron), "cold tower x1 must consume exactly 10 iron");
        assertEquals(10L, warm.usedItems().get(iron), "warm tower x1 must match cold (10 iron, not 11)");
        assertEquals(cold.bytes(), warm.bytes(), "cold and warm plan bytes must match");
        assertEquals(cold.patternTimes(), warm.patternTimes(), "cold and warm pattern times must match");
        // Exact steel needed for 100 towers: 200*4 + 25 + 100 = 925 (not 1025)
        assertEquals(925L, warm100.usedItems().get(iron), "warm tower x100 must consume exactly 925 iron");
    }

    @Test
    void standardShapedOreSubclassFiltersUnrelatedFuzzyVariantsWhileCustomMatchKeepsFallback() {
        var id = IDS.incrementAndGet();
        var wantA = AEItemKey.of(metaStack(Items.DYE, 1));
        var wantB = AEItemKey.of(metaStack(Items.DYE, 2));
        var unrelated = AEItemKey.of(metaStack(Items.DYE, 15));
        var out = AEItemKey.of(Items.CARROT);

        var primer = CraftingHelper.parseShaped("ABA", "BBB", "ABA",
            'A', wantA.toStack(), 'B', wantB.toStack());
        var stdSub = new SubclassShapedOreRecipe(new ResourceLocation("ae2_perf_test", "std_" + id),
            out.toStack(), primer);
        stdSub.setRegistryName("ae2_perf_test", "std_" + id);
        ForgeRegistries.RECIPES.register(stdSub);
        var customSub = new CustomMatchShapedOreRecipe(new ResourceLocation("ae2_perf_test", "cust_" + id),
            out.toStack(), primer);
        customSub.setRegistryName("ae2_perf_test", "cust_" + id);
        ForgeRegistries.RECIPES.register(customSub);

        var slots = new ItemStack[]{
            wantA.toStack(), wantB.toStack(), wantA.toStack(),
            wantB.toStack(), wantB.toStack(), wantB.toStack(),
            wantA.toStack(), wantB.toStack(), wantA.toStack()
        };
        var stdDef = new ItemStack(Items.PAPER);
        AECraftingPattern.encode(stdDef, stdSub, slots, out.toStack(), true, false);
        var stdPattern = new AECraftingPattern(AEItemKey.of(stdDef), CraftingTestNetwork.world());

        var custDef = new ItemStack(Items.PAPER);
        AECraftingPattern.encode(custDef, customSub, slots, out.toStack(), true, false);
        var custPattern = new AECraftingPattern(AEItemKey.of(custDef), CraftingTestNetwork.world());

        // Tight 3x3 standard subclass rejects unrelated metadata AND wrong-slot metadata!
        assertTrue(stdPattern.isInputCandidate(stdPattern.getInputs()[0], wantA));
        assertFalse(stdPattern.isInputCandidate(stdPattern.getInputs()[0], wantB), "slot 0 only accepts A");
        assertFalse(stdPattern.isInputCandidate(stdPattern.getInputs()[0], unrelated), "unrelated dye rejected");
        assertTrue(stdPattern.isInputCandidate(stdPattern.getInputs()[1], wantB));
        assertFalse(stdPattern.isInputCandidate(stdPattern.getInputs()[1], wantA), "slot 1 only accepts B");
        assertFalse(stdPattern.hasFluidSubstitutedInput(), "item-only pattern has no fluid-substituted input");

        // Item-only pattern encoded with canSubstituteFluids=true still reports hasFluidSubstitutedInput() == false
        var fluidFlagDef = new ItemStack(Items.PAPER);
        AECraftingPattern.encode(fluidFlagDef, stdSub, slots, out.toStack(), false, true);
        var fluidFlagPattern = new AECraftingPattern(AEItemKey.of(fluidFlagDef), CraftingTestNetwork.world());
        assertTrue(fluidFlagPattern.canSubstituteFluids());
        assertFalse(fluidFlagPattern.hasFluidSubstitutedInput(),
            "canSubstituteFluids flag without fluid bucket inputs must not trigger fluid-substitution overhead");

        // Subclass overriding matches() keeps conservative fallback
        assertTrue(custPattern.isInputCandidate(custPattern.getInputs()[0], unrelated));
    }

    @Test
    void selectionTimeBudgetStopsPathologicalSearchPromptlyWithExplicitDiagnostic() {
        var f = new Fixture();
        var callbacks = new AtomicInteger();
        var rule = f.jointRule("slow_budget", item(Items.CARROT), new Slot[]{tool(), tool(), tool()},
            grid -> {
                callbacks.incrementAndGet();
                long end = System.nanoTime() + 100_000L;
                while (System.nanoTime() < end) Thread.onSpinWait();
                return false;
            }, CraftingRemainderFixtures::remaining);
        for (int v = 1; v <= 10; v++) f.stock(damage(v), 3);
        var sim = new CraftingAssemblerSimulation(rule.pattern, CraftingTestNetwork.world());
        CraftingAssemblerSimulation.setSelectionTimeBudgetNanosForTest(2_000_000L);
        try {
            long start = System.nanoTime();
            assertNull(sim.select(new NetworkCraftingSimulationState(f.net.stock), false));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(elapsedMs < 200, "selection must abort promptly on time budget, took " + elapsedMs + "ms");
            var failure = sim.selectionFailure(rule.output.what(), 1, "budget-test");
            assertEquals(PlayerMessages.CraftingGridSearchLimit, failure.getDiagnosticReason());
            assertTrue(failure.getMessage().contains("timeBudgetExceeded=true"));
            assertTrue(callbacks.get() < 1000, "must stop well before 1000 combinations");
        } finally {
            CraftingAssemblerSimulation.setSelectionTimeBudgetNanosForTest(-1L);
        }
    }

    @Test
    void calculationWallDeadlineFailsPromptlyEvenWhenSpentInMainThreadCallbacks() throws Exception {
        var net = new CraftingTestNetwork();
        var callbacks = new AtomicInteger();
        var inputs = new IAssemblerPattern.IInput[]{net.input(1, "wall_a", "wall_b")};
        net.addPattern(new IAssemblerPattern() {
            public AEItemKey getDefinition() { return AEItemKey.of(Items.PAPER); }
            public IInput[] getInputs() { return inputs; }
            public List<GenericStack> getOutputs() { return List.of(new GenericStack(AEItemKey.of(Items.CARROT), 1)); }
            public boolean canSubstitute() { return true; }
            public boolean canSubstituteFluids() { return false; }
            public boolean isSlotEnabled(int slot) { return slot == 0; }
            public boolean isItemValid(int slot, AEItemKey key, World world) { return slot == 0; }
            public void fillCraftingGrid(KeyCounter[] table, CraftingGridAccessor grid) {
                grid.set(0, new ItemStack(Items.APPLE));
            }
            public ItemStack assemble(InventoryCrafting grid, World world) {
                callbacks.incrementAndGet();
                try {
                    Thread.sleep(25);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return new ItemStack(Items.CARROT);
            }
        }, 0);
        net.store("wall_a", 10);
        var job = net.calculation(AEItemKey.of(Items.CARROT), 1);
        job.setTimeLimitNanosForTest(15_000_000L);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var worker = executor.submit(job::run);
            long start = System.nanoTime();
            while (!worker.isDone()) {
                job.simulateFor(5_000);
                if (System.nanoTime() - start > TimeUnit.SECONDS.toNanos(5)) break;
            }
            var ex = assertThrows(ExecutionException.class, () -> worker.get(2, TimeUnit.SECONDS));
            assertTrue(ex.getCause() instanceof CraftingCalculationFailure,
                "expected CraftingCalculationFailure, got " + ex.getCause());
            assertEquals(PlayerMessages.CraftingTooLong,
                ((CraftingCalculationFailure) ex.getCause()).getMessageKey());
            assertTrue(callbacks.get() >= 1);
        } finally {
            job.cancel();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void simulateForBoundsMainThreadWaitWhenWorkerIsNotParked() throws Exception {
        var net = new CraftingTestNetwork();
        var job = net.calculation(AEItemKey.of(Items.CARROT), 1);
        long start = System.nanoTime();
        // No worker thread calls handlePausing/finish: simulateFor must still yield cleanly within hard ceiling.
        assertTrue(job.simulateFor(1_000));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(elapsedMs < 200, "simulateFor must bound main-thread wait, took " + elapsedMs + "ms");
        job.cancel();
        assertFalse(job.simulateFor(1_000));
    }

    @Test
    void simulateForTimeoutFollowedByWorkerHandlePausingDoesNotDoubleStopStopwatch() throws Exception {
        var net = new CraftingTestNetwork();
        var busyEntered = new CountDownLatch(1);
        var sliceTimedOut = new CountDownLatch(1);
        // Pattern whose input check blocks the worker for >25ms without calling handlePausing,
        // forcing simulateFor(1_000) to hit its hard wait ceiling and stop the stopwatch first.
        net.addPattern(new IPatternDetails() {
            private final IInput[] inputs = new IInput[]{net.input(1, "race_in")};
            private final List<GenericStack> outputs = List.of(new GenericStack(AEItemKey.of(Items.CARROT), 1));
            public AEItemKey getDefinition() { return AEItemKey.of(Items.PAPER); }
            public IInput[] getInputs() {
                busyEntered.countDown();
                try {
                    sliceTimedOut.await(500, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return inputs;
            }
            public List<GenericStack> getOutputs() { return outputs; }
        }, 0);
        net.store("race_in", 10);
        var job = net.calculation(AEItemKey.of(Items.CARROT), 1);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var worker = executor.submit(job::run);
            // First slice wakes the worker so it enters getInputs() and blocks; simulateFor hits 20ms hard cap.
            while (!busyEntered.await(5, TimeUnit.MILLISECONDS) && !worker.isDone()) {
                job.simulateFor(1_000);
            }
            assertTrue(job.simulateFor(1_000), "slice must time out and stop watch while worker is busy");
            sliceTimedOut.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!worker.isDone() && System.nanoTime() < deadline) {
                job.simulateFor(5_000);
            }
            var plan = worker.get(2, TimeUnit.SECONDS);
            assertNotNull(plan);
            assertEquals(1, plan.finalOutput().amount());
            assertTrue(plan.missingItems().isEmpty());
        } finally {
            sliceTimedOut.countDown();
            job.cancel();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
