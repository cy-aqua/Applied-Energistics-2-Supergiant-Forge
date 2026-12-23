package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.crafting.ICraftingPlan;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.crafting.pattern.AECraftingPattern;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import net.minecraft.init.Items;
import net.minecraft.inventory.InventoryCrafting;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.Ingredient;
import net.minecraft.item.crafting.ShapedRecipes;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.NonNullList;
import net.minecraftforge.fluids.FluidRegistry;
import net.minecraftforge.fml.common.registry.ForgeRegistries;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static ae2.crafting.CraftingRemainderFixtures.damage;
import static ae2.crafting.CraftingTestNetwork.crafts;
import static ae2.crafting.RealSaveAutoMaintenanceTopologyFixture.INITIAL_LV_HULL_STOCK;
import static ae2.crafting.RealSaveAutoMaintenanceTopologyFixture.INITIAL_RUBBER_FLUID_MB;
import static ae2.crafting.RealSaveAutoMaintenanceTopologyFixture.INITIAL_RUBBER_PLATES;
import static ae2.crafting.RealSaveAutoMaintenanceTopologyFixture.RUBBER_BATCH_FLUID_MB;
import static ae2.crafting.RealSaveAutoMaintenanceTopologyFixture.RUBBER_BATCH_PLATES;
import static ae2.crafting.RealSaveAutoMaintenanceTopologyFixture.fluidKey;
import static ae2.crafting.RealSaveAutoMaintenanceTopologyFixture.makeProcessing;
import static ae2.crafting.RealSaveAutoMaintenanceTopologyFixture.makeShapedAssembler;
import static ae2.crafting.RealSaveAutoMaintenanceTopologyFixture.paperKey;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reproduces and guards against the real-save 1000x gregtech:mte repair-plan / CraftingCpuReplay pause
 * amplification (GTShapedOreRecipe getRemainingItems override + >256 fuzzy-group distractors +
 * bidirectional rubber SCC + lacking() assembler deficit & per-craft restart), while verifying ledger
 * conservation, dynamic-callback conservatism, and cooperative slice/budget integrity.
 */
@Timeout(60)
class ReplayPauseAmplificationRegressionTest extends CraftingRecipeTestSupport {

    private static final AtomicInteger GT_RECIPE_IDS = new AtomicInteger();

    /**
     * Mimics GregTech's {@code GTShapedOreRecipe}: inherits standard shaped ingredient matching
     * ({@code hasStandardIngredientMatching() == true}) while overriding {@code getRemainingItems}
     * ({@code hasStandardRemainingItems() == false}).
     */
    private static final class GtLikeShapedRecipe extends ShapedRecipes {
        GtLikeShapedRecipe(NonNullList<Ingredient> ingredients, ItemStack output) {
            super("", 3, 3, ingredients, output);
        }

        @Override
        public NonNullList<ItemStack> getRemainingItems(InventoryCrafting grid) {
            return NonNullList.withSize(grid.getSizeInventory(), ItemStack.EMPTY);
        }
    }

    private static final class MetricsListener implements CraftingPerformanceListener {
        final AtomicLong computeNanos = new AtomicLong();
        final AtomicLong repairNanos = new AtomicLong();
        final AtomicLong workerPausedNanos = new AtomicLong();
        final AtomicLong workerPauses = new AtomicLong();
        final AtomicLong localUnits = new AtomicLong();
        final AtomicLong nativeUnits = new AtomicLong();
        final AtomicLong sccUnits = new AtomicLong();
        final AtomicLong totalNanos = new AtomicLong();

        @Override
        public boolean isEnabled() {
            return true;
        }

        @Override
        public void stage(String name, long nanos) {
            switch (name) {
                case "compute-plan" -> computeNanos.addAndGet(nanos);
                case "repair-plan" -> repairNanos.addAndGet(nanos);
                case "worker-paused" -> workerPausedNanos.addAndGet(nanos);
                default -> {
                }
            }
        }

        @Override
        public void count(String name, long amount) {
            switch (name) {
                case "workerPauses" -> workerPauses.addAndGet(amount);
                case "localUnits" -> localUnits.set(amount);
                case "nativeUnits" -> nativeUnits.set(amount);
                case "sccUnits" -> sccUnits.set(amount);
                default -> {
                }
            }
        }

        @Override
        public void finish(long nanos, CraftingCalculation calculation) {
            totalNanos.set(nanos);
        }
    }

    private record SliceRunResult(ICraftingPlan plan,
                                  MetricsListener metrics,
                                  CraftingReplayProfile.Snapshot profile,
                                  int ticks,
                                  long maxMainSliceNanos,
                                  long totalMainSliceNanos) {
    }

    private static SliceRunResult runTickSliced(CraftingTestNetwork net, AEKey target, long amount,
                                                int sliceMicros, int tickGapMs) throws Exception {
        var listener = new MetricsListener();
        var calc = net.calculation(target, amount, listener);
        var exec = Executors.newSingleThreadExecutor(r -> new Thread(r, "ae2-replay-pause-test-worker"));
        long maxSlice = 0L;
        long totalSlice = 0L;
        int ticks = 0;
        CraftingReplayProfile.Snapshot snap;
        ICraftingPlan plan;
        try (var prof = CraftingReplayProfile.open()) {
            var future = exec.submit(calc::run);
            while (!future.isDone()) {
                long t0 = System.nanoTime();
                boolean needsMore = calc.simulateFor(sliceMicros);
                long dt = System.nanoTime() - t0;
                totalSlice += dt;
                if (dt > maxSlice) {
                    maxSlice = dt;
                }
                ticks++;
                if (!needsMore) {
                    break;
                }
                if (tickGapMs > 0 && !future.isDone()) {
                    Thread.sleep(tickGapMs);
                }
            }
            try {
                plan = future.get(5, TimeUnit.SECONDS);
            } catch (ExecutionException e) {
                if (e.getCause() instanceof Exception ex) throw ex;
                throw new RuntimeException(e.getCause());
            }
            snap = prof.snapshot();
        } finally {
            exec.shutdownNow();
        }
        return new SliceRunResult(plan, listener, snap, ticks, maxSlice, totalSlice);
    }

    private static AECraftingPattern makeGtLikeAssembler(String name,
                                                         AEItemKey output,
                                                         boolean canSubstitute,
                                                         AEItemKey[] slots,
                                                         Map<Integer, AEItemKey[]> slotAlts) {
        var encodedSlots = new ItemStack[9];
        Arrays.fill(encodedSlots, ItemStack.EMPTY);
        var ingredients = NonNullList.withSize(9, Ingredient.EMPTY);
        for (int i = 0; i < 9; i++) {
            var slotKey = i < slots.length ? slots[i] : null;
            if (slotKey == null) continue;
            encodedSlots[i] = slotKey.toStack();
            var alts = slotAlts.get(i);
            ingredients.set(i, alts != null
                ? RealSaveAutoMaintenanceTopologyFixture.exactNbtIngredient(alts)
                : RealSaveAutoMaintenanceTopologyFixture.exactNbtIngredient(slotKey));
        }
        var recipe = new GtLikeShapedRecipe(ingredients, output.toStack());
        recipe.setRegistryName("ae2_gtlike_test", name + "_" + GT_RECIPE_IDS.incrementAndGet());
        ForgeRegistries.RECIPES.register(recipe);
        var def = new ItemStack(Items.PAPER);
        var tag = new NBTTagCompound();
        tag.setInteger("gtlike_def", GT_RECIPE_IDS.incrementAndGet());
        def.setTagCompound(tag);
        AECraftingPattern.encode(def, recipe, encodedSlots, output.toStack(), canSubstitute, false);
        var pattern = new AECraftingPattern(AEItemKey.of(def), CraftingTestNetwork.world());
        assertTrue(pattern.hasStandardIngredientMatching(), name + " must keep standard ingredient matching");
        assertFalse(pattern.hasStandardRemainingItems(), name + " must simulate GTShapedOreRecipe getRemainingItems override");
        return pattern;
    }

    private static RealSaveAutoMaintenanceTopologyFixture createGtRealSaveFixture(boolean includeActiveSub,
                                                                                  int extraDistractors,
                                                                                  boolean fluidCableFirst) {
        var fixture = RealSaveAutoMaintenanceTopologyFixture.createDefault();
        replaceWithGtRemainingOverride(fixture, "mte11482", fixture.mte11482Pattern, fixture.mte11482,
            false,
            new AEItemKey[]{fixture.hvCircuitMain, (AEItemKey) fixture.key("part:hv_robot_arm"), fixture.hvCircuitMain,
                fixture.lvHull986, (AEItemKey) fixture.key("part:hv_maintenance_chassis"),
                (AEItemKey) fixture.key("part:hv_conveyor"),
                (AEItemKey) fixture.key("part:hv_sensor"), (AEItemKey) fixture.key("part:hv_field_gen"),
                (AEItemKey) fixture.key("part:hv_emitter")},
            Map.of(0, new AEItemKey[]{fixture.hvCircuitMain, fixture.hvCircuitAlt},
                2, new AEItemKey[]{fixture.hvCircuitMain, fixture.hvCircuitAlt}));

        replaceWithGtRemainingOverride(fixture, "lvHull986", fixture.lvHull986Pattern, fixture.lvHull986,
            true,
            new AEItemKey[]{fixture.wroughtIronPlate, (AEItemKey) fixture.key("plate:steel"), fixture.wroughtIronPlate,
                (AEItemKey) fixture.key("cable:lv_tin"), (AEItemKey) fixture.key("casing:lv_machine_casing"),
                (AEItemKey) fixture.key("cable:lv_tin"),
                null, null, null},
            Map.of(0, new AEItemKey[]{fixture.wroughtIronPlate, fixture.wroughtIronPlateAlt},
                2, new AEItemKey[]{fixture.wroughtIronPlate, fixture.wroughtIronPlateAlt}));

        replaceWithGtRemainingOverride(fixture, "hvRobotArm", fixture.hvRobotArmPattern,
            (AEItemKey) fixture.key("part:hv_robot_arm"),
            false,
            new AEItemKey[]{fixture.cableDouble100, fixture.cableDouble100, fixture.cableDouble100,
                (AEItemKey) fixture.key("part:hv_motor"), (AEItemKey) fixture.key("part:hv_piston"),
                (AEItemKey) fixture.key("part:hv_motor"),
                (AEItemKey) fixture.key("rod:stainless"), (AEItemKey) fixture.key("circuit:mv_circuit"),
                (AEItemKey) fixture.key("rod:stainless")},
            Map.of());

        replaceWithGtRemainingOverride(fixture, "lvMachineCasing", fixture.lvMachineCasingPattern,
            (AEItemKey) fixture.key("casing:lv_machine_casing"),
            false,
            new AEItemKey[]{(AEItemKey) fixture.key("plate:steel"), (AEItemKey) fixture.key("plate:steel"),
                (AEItemKey) fixture.key("plate:steel"),
                (AEItemKey) fixture.key("plate:steel"), null, (AEItemKey) fixture.key("plate:steel"),
                (AEItemKey) fixture.key("plate:steel"), (AEItemKey) fixture.key("plate:steel"),
                (AEItemKey) fixture.key("plate:steel")},
            Map.of());

        if (fluidCableFirst) {
            fixture.net.priority(fixture.cableDouble100FromFluidPattern, 15);
            fixture.net.priority(fixture.cableDouble100FromPlatePattern, 10);
        }
        if (includeActiveSub) {
            fixture.net.store(fixture.wroughtIronPlateAlt, 200L);
        }
        if (extraDistractors > 0) {
            for (int i = 0; i < extraDistractors; i++) {
                fixture.net.store(paperKey("gt_meta_plate_distractor", "plate_" + i), 16L);
            }
        }
        return fixture;
    }

    private static void replaceWithGtRemainingOverride(RealSaveAutoMaintenanceTopologyFixture fixture,
                                                       String name,
                                                       IPatternDetails oldPattern,
                                                       AEItemKey output,
                                                       boolean canSubstitute,
                                                       AEItemKey[] slots,
                                                       Map<Integer, AEItemKey[]> slotAlts) {
        fixture.net.removePattern(oldPattern);
        var replacement = makeGtLikeAssembler("gt_" + name, output, canSubstitute, slots, slotAlts);
        fixture.net.addPattern(replacement, 0);
        fixture.patterns.put(name, replacement);
    }

    @Test
    void gtRealSaveTopology1000xRepairAndPausesStayBoundedAndConserveLedger() throws Exception {
        // Warm up with a standard-recipe reference plan at the same 1000x scenario to compare ledgers exactly.
        var refFixture = RealSaveAutoMaintenanceTopologyFixture.createDefault();
        refFixture.net.priority(refFixture.cableDouble100FromFluidPattern, 15);
        refFixture.net.priority(refFixture.cableDouble100FromPlatePattern, 10);
        refFixture.net.store(refFixture.wroughtIronPlateAlt, 200L);
        var refRes = runTickSliced(refFixture.net, refFixture.mte11482, 1_000L, 5_000, 0);

        // Case A: GTShapedOreRecipe + fluid cable first + active substitute + 300 distractors (>256 valid cache)
        var fixtureA = createGtRealSaveFixture(true, 300, true);
        var resA = runTickSliced(fixtureA.net, fixtureA.mte11482, 1_000L, 5_000, 0);
        printResult("CaseA_GT_FluidFirst_Sub_300Distractors_1000x", resA);

        // Case B: GTShapedOreRecipe + plate cable first + active substitute + 300 distractors
        var fixtureB = createGtRealSaveFixture(true, 300, false);
        var resB = runTickSliced(fixtureB.net, fixtureB.mte11482, 1_000L, 5_000, 0);
        printResult("CaseB_GT_PlateFirst_Sub_300Distractors_1000x", resB);

        // Topology & ledger conservation: GT recipe override must produce the exact same used/missing ledger as standard
        assertEquals(2L, resA.metrics().localUnits.get());
        assertEquals(49L, resA.metrics().nativeUnits.get());
        assertEquals(1L, resA.metrics().sccUnits.get());
        assertEquals(new GenericStack(fixtureA.mte11482, 1_000L), resA.plan().finalOutput());
        assertEquals(amounts(refRes.plan().usedItems()), amounts(resA.plan().usedItems()),
            "GTShapedOreRecipe usedItems ledger must match standard baseline");
        assertEquals(amounts(refRes.plan().missingItems()), amounts(resA.plan().missingItems()),
            "GTShapedOreRecipe missingItems ledger must match standard baseline");
        assertEquals(INITIAL_LV_HULL_STOCK, resA.plan().usedItems().get(fixtureA.lvHull986));
        assertEquals(200L, resA.plan().usedItems().get(fixtureA.wroughtIronPlateAlt));
        assertEquals(INITIAL_RUBBER_PLATES, resA.plan().usedItems().get(fixtureA.plate1068));
        assertTrue(resA.plan().usedItems().get(fixtureA.rubberFluid) <= INITIAL_RUBBER_FLUID_MB);

        // Anti-regression bounds on replay amplification and handoffs
        assertTrue(resA.profile().replayAssemblerBatchCrafts() >= 5_000L,
            "zero-remainder GTShapedOreRecipe must activate multi-task assembler batching");
        assertTrue(resA.profile().replayPasses() < 64L,
            "CaseA replayPasses regressed: " + resA.profile().replayPasses());
        assertTrue(resA.profile().replayTaskVisits() < 1_000L,
            "CaseA replayTaskVisits regressed: " + resA.profile().replayTaskVisits());
        assertTrue(resA.profile().mainThreadHandoffs() < 100L,
            "CaseA mainThreadHandoffs regressed: " + resA.profile().mainThreadHandoffs());
        assertTrue(resB.profile().replayPasses() < 64L,
            "CaseB replayPasses regressed: " + resB.profile().replayPasses());
        assertTrue(resB.profile().replayTaskVisits() < 1_000L,
            "CaseB replayTaskVisits regressed: " + resB.profile().replayTaskVisits());
    }

    @Test
    void lackingOnMixedGtAssemblerAndSubstitutableShortageResolvesInConstantAttempts() throws Exception {
        // 1. Non-substituting GT assembler + processing short by 1000 crafts: O(1) exact deficit, 0 replay passes
        var net1 = new CraftingTestNetwork();
        var rawA = paperKey("lack_gt_exact", "raw_a");
        var midB = paperKey("lack_gt_exact", "mid_b");
        var outC = paperKey("lack_gt_exact", "out_c");
        var proc = net1.addPattern(makeProcessing(
            List.of(new GenericStack(rawA, 1L)), List.of(new GenericStack(midB, 1L))), 0);
        var asm = net1.addPattern(makeGtLikeAssembler("lack_gt_exact_asm", outC, false,
            new AEItemKey[]{midB, null, null, null, null, null, null, null, null}, Map.of()), 0);
        var counts1 = new Object2LongOpenHashMap<IPatternDetails>();
        counts1.put(proc, 1_000L);
        counts1.put(asm, 1_000L);
        var calc1 = net1.calculation(outC, 1_000L);
        var shortPlan1 = new CraftingPlan(new GenericStack(outC, 1_000L), 0L, true, false,
            KeyCounter.checked(), KeyCounter.checked(), KeyCounter.checked(), 0L, counts1, null, List.of(), null,
            new CraftingAttemptMetrics(), calc1);
        CraftingReplayProfile.Snapshot snap1;
        KeyCounter lacked1;
        try (var prof = CraftingReplayProfile.open()) {
            lacked1 = UnifiedPlanTestFixtures.runOnWorkerThread(calc1, true,
                () -> CraftingCpuReplay.lacking(shortPlan1, calc1));
            snap1 = prof.snapshot();
        }
        assertEquals(Map.of(rawA, 1_000L), amounts(lacked1),
            "lacking() must compute exact 1000 rawA without per-craft over-reporting midB");
        assertEquals(0L, snap1.replayPasses(), "order-free fixed GT assembler plan should resolve without replay passes");

        // 2. Substituting GT assembler (2000 crafts) + bidirectional zero-net rubber SCC + 300 distractors
        //    + 200 alt stock (covers 100 crafts), short by 1900 crafts (3800 primary plates)
        var net2 = new CraftingTestNetwork();
        var platePrimary = paperKey("lack_gt_sub", "wrought_plate");
        var plateAlt = paperKey("lack_gt_sub", "wrought_plate_alt");
        var steelPlate = paperKey("lack_gt_sub", "steel_plate");
        var hullOut = paperKey("lack_gt_sub", "lv_hull");
        var rubberFluid = fluidKey(FluidRegistry.LAVA, "lack_gt_sub_rubber");
        var rubberPlate = paperKey("lack_gt_sub", "rubber_plate");
        var solidify = net2.addPattern(makeProcessing(
            List.of(new GenericStack(rubberFluid, RUBBER_BATCH_FLUID_MB)),
            List.of(new GenericStack(rubberPlate, RUBBER_BATCH_PLATES))), 0);
        var melt = net2.addPattern(makeProcessing(
            List.of(new GenericStack(rubberPlate, RUBBER_BATCH_PLATES)),
            List.of(new GenericStack(rubberFluid, RUBBER_BATCH_FLUID_MB))), 0);
        var subAsm = net2.addPattern(makeGtLikeAssembler("lack_gt_sub_hull", hullOut, true,
            new AEItemKey[]{platePrimary, steelPlate, platePrimary, null, null, null, null, null, null},
            Map.of(0, new AEItemKey[]{platePrimary, plateAlt}, 2, new AEItemKey[]{platePrimary, plateAlt})), 0);

        var used2 = KeyCounter.checked();
        used2.add(plateAlt, 200L);
        used2.add(steelPlate, 2_000L);
        used2.add(rubberFluid, RUBBER_BATCH_FLUID_MB);
        // Add 300 same-primary-key distractors into used items to force keysByGroup > 256 in replay itself
        for (int i = 0; i < 300; i++) {
            used2.add(paperKey("lack_gt_sub_dist", "d_" + i), 1L);
        }
        var counts2 = new Object2LongOpenHashMap<IPatternDetails>();
        counts2.put(solidify, 200L);
        counts2.put(melt, 200L);
        counts2.put(subAsm, 2_000L);
        var calc2 = net2.calculation(hullOut, 2_000L);
        var shortPlan2 = new CraftingPlan(new GenericStack(hullOut, 2_000L), 0L, true, false,
            used2, KeyCounter.checked(), KeyCounter.checked(), 0L, counts2, null, List.of(), null,
            new CraftingAttemptMetrics(), calc2);
        long t0 = System.nanoTime();
        CraftingReplayProfile.Snapshot snap2;
        KeyCounter lacked2;
        try (var prof = CraftingReplayProfile.open()) {
            lacked2 = UnifiedPlanTestFixtures.runOnWorkerThread(calc2, true,
                () -> CraftingCpuReplay.lacking(shortPlan2, calc2));
            snap2 = prof.snapshot();
        }
        long dt2Ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        System.out.printf("CaseD_Lacking_SubGT_ZeroNetSCC_300Distractors_2000x: wallMs=%d passes=%d visits=%d handoffs=%d lacked=%s%n",
            dt2Ms, snap2.replayPasses(), snap2.replayTaskVisits(), snap2.mainThreadHandoffs(), amounts(lacked2));

        assertEquals(Map.of(platePrimary, 3_800L), amounts(lacked2),
            "substituting GT assembler with 200 alt stock must report exact 3800 primary plates lacking");
        assertTrue(snap2.replayPasses() < 32L, "substituting GT lacking() passes regressed: " + snap2.replayPasses());
        assertTrue(snap2.mainThreadHandoffs() < 20L,
            "substituting GT lacking() with 300 distractors must not thrash valid cache; handoffs="
                + snap2.mainThreadHandoffs());
    }

    @Test
    void cyclicSeedBoundaryAndZeroNetCompactorFillRemainExact() throws Exception {
        // 1. Seeded vs unseeded 1-seed cycle in lacking(): must NEVER scale cyclic seed by task.remaining (500)
        var seedA = paperKey("lack_seed", "seed_a");
        var midB = paperKey("lack_seed", "mid_b");
        var fuel = paperKey("lack_seed", "fuel");
        var product = paperKey("lack_seed", "product");
        var net = new CraftingTestNetwork();
        var s1 = net.addPattern(makeProcessing(
            List.of(new GenericStack(seedA, 1L), new GenericStack(fuel, 1L)),
            List.of(new GenericStack(midB, 1L))), 0);
        var s2 = net.addPattern(makeProcessing(
            List.of(new GenericStack(midB, 1L)),
            List.of(new GenericStack(product, 1L), new GenericStack(seedA, 1L))), 0);
        var counts = new Object2LongOpenHashMap<IPatternDetails>();
        counts.put(s1, 500L);
        counts.put(s2, 500L);
        var used = KeyCounter.checked();
        used.add(fuel, 500L);
        var calc = net.calculation(product, 500L);
        var unseededPlan = new CraftingPlan(new GenericStack(product, 500L), 0L, true, false,
            used, KeyCounter.checked(), KeyCounter.checked(), 0L, counts, null, List.of(), null,
            new CraftingAttemptMetrics(), calc);
        var lacked = UnifiedPlanTestFixtures.runOnWorkerThread(calc, true,
            () -> CraftingCpuReplay.lacking(unseededPlan, calc));
        assertEquals(1L, lacked.get(seedA),
            "cyclic bootstrap seed shortage must stay exactly 1, never scaled to 500");

        // 2. Bidirectional zero-net SCC in CraftingPlanCompactor.fill() must exit early instead of 1M steps
        var fluid = fluidKey(FluidRegistry.LAVA, "compactor_scc_rubber");
        var plate = paperKey("compactor_scc", "rubber_plate");
        var cable = paperKey("compactor_scc", "cable");
        var cNet = new CraftingTestNetwork();
        var solidify = cNet.addPattern(makeProcessing(
            List.of(new GenericStack(fluid, RUBBER_BATCH_FLUID_MB)),
            List.of(new GenericStack(plate, RUBBER_BATCH_PLATES))), 0);
        var melt = cNet.addPattern(makeProcessing(
            List.of(new GenericStack(plate, RUBBER_BATCH_PLATES)),
            List.of(new GenericStack(fluid, RUBBER_BATCH_FLUID_MB))), 0);
        var makeCable = cNet.addPattern(makeProcessing(
            List.of(new GenericStack(plate, 1L)),
            List.of(new GenericStack(cable, 1L))), 0);
        cNet.store(plate, INITIAL_RUBBER_PLATES);
        cNet.store(fluid, INITIAL_RUBBER_FLUID_MB);
        var cCounts = new Object2LongOpenHashMap<IPatternDetails>();
        cCounts.put(makeCable, 24_000L);
        cCounts.put(solidify, 1L);
        cCounts.put(melt, 1L);
        var cUsed = KeyCounter.checked();
        cUsed.add(plate, INITIAL_RUBBER_PLATES);
        cUsed.add(fluid, INITIAL_RUBBER_FLUID_MB);
        var cMissing = KeyCounter.checked();
        cMissing.add(plate, 24_000L - INITIAL_RUBBER_PLATES);
        var cCalc = cNet.calculation(cable, 24_000L);
        var sccPlan = new CraftingPlan(new GenericStack(cable, 24_000L), 0L, true, false,
            cUsed, KeyCounter.checked(), cMissing, 0L, cCounts, null, List.of(), null,
            new CraftingAttemptMetrics(), cCalc);
        long t0 = System.nanoTime();
        var repaired = UnifiedPlanTestFixtures.runOnWorkerThread(cCalc, true,
            () -> CraftingPlanCompactor.repair(sccPlan, cCalc));
        long dtMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        assertTrue(dtMs < 1_000L, "bidirectional zero-net SCC compactor repair must terminate quickly, took " + dtMs + "ms");
        assertNull(CraftingTestNetwork.replay(repaired), "repaired bidirectional SCC plan must replay cleanly");
    }

    @Test
    void unknownDynamicCallbacksAndStatefulToolWearStayConservative() {
        var raw = paperKey("cons_wear", "raw");
        var ingot = paperKey("cons_wear", "ingot");
        var plate = paperKey("cons_wear", "plate");
        var gear = paperKey("cons_wear", "gear");
        var remCallbacks = new AtomicInteger();

        var net = new CraftingTestNetwork();
        net.addPattern(makeProcessing(
            List.of(new GenericStack(raw, 1L)), List.of(new GenericStack(ingot, 1L))), 0);
        var wearPattern = net.addPattern(makeShapedAssembler(
            "cons_wear_tool", plate, true,
            new AEItemKey[]{damage(0), ingot, null, null, null, null, null, null, null},
            Map.of(0, new AEItemKey[]{damage(0), damage(1)}),
            null,
            grid -> {
                remCallbacks.incrementAndGet();
                var res = NonNullList.withSize(grid.getSizeInventory(), ItemStack.EMPTY);
                var tool = grid.getStackInSlot(0);
                if (!tool.isEmpty() && tool.getItem() == Items.WOODEN_PICKAXE) {
                    int next = tool.getItemDamage() + 1;
                    if (next < 2) {
                        res.set(0, damage(next).toStack());
                    }
                }
                return res;
            }), 0);
        net.addPattern(makeProcessing(
            List.of(new GenericStack(plate, 1L)), List.of(new GenericStack(gear, 1L))), 0);

        assertFalse(wearPattern.hasStandardRemainingItems());
        assertEquals(PlanVersionToken.UNKNOWN_VERSION, RecipeVersionTracker.versionForPattern(wearPattern));

        net.store(raw, 10L);
        net.store(damage(0), 1L);
        var plan2 = net.plan(gear, 2L);
        complete(net, plan2, gear, 2L);
        assertEquals(1L, plan2.usedItems().get(damage(0)));
        assertTrue(remCallbacks.get() > 0);

        var plan3 = net.plan(gear, 3L);
        assertTrue(plan3.simulation(), "2-use tool for 3 crafts must stay conservative and report 1 missing tool");
        assertEquals(1L, plan3.usedItems().get(damage(0)));
        assertEquals(1L, plan3.missingItems().get(damage(0)));
    }

    private static void printResult(String label, SliceRunResult r) {
        long repairNs = r.metrics().repairNanos.get();
        long pausedNs = r.metrics().workerPausedNanos.get();
        long activeTotalNs = Math.max(0L, r.metrics().totalNanos.get() - pausedNs);
        var s = r.profile();
        System.out.printf(
            "%s: computeMs=%.2f repairMs=%.2f totalMs=%.2f workerPausedMs=%.2f activeTotalMs=%.2f "
                + "workerPauses=%d ticks=%d maxMainSliceMs=%.2f totalMainSliceMs=%.2f "
                + "local=%d native=%d scc=%d runs=%d orderFree=%d localBatch=%d asmBatch=%d "
                + "passes=%d visits=%d skips=%d selectCalls=%d asmCache=%d handoffs=%d handoffMs=%.2f%n",
            label,
            r.metrics().computeNanos.get() / 1_000_000.0,
            repairNs / 1_000_000.0,
            r.metrics().totalNanos.get() / 1_000_000.0,
            pausedNs / 1_000_000.0,
            activeTotalNs / 1_000_000.0,
            r.metrics().workerPauses.get(),
            r.ticks(),
            r.maxMainSliceNanos() / 1_000_000.0,
            r.totalMainSliceNanos() / 1_000_000.0,
            r.metrics().localUnits.get(),
            r.metrics().nativeUnits.get(),
            r.metrics().sccUnits.get(),
            s.replayRunsCalls(),
            s.replayOrderFreeHits(),
            s.replayLocalComponentBatches(),
            s.replayAssemblerBatchCrafts(),
            s.replayPasses(),
            s.replayTaskVisits(),
            s.replayWakeupSkips(),
            s.assemblerSelectCalls(),
            s.assemblerCacheHits(),
            s.mainThreadHandoffs(),
            s.handoffNanos() / 1_000_000.0);
    }
}
