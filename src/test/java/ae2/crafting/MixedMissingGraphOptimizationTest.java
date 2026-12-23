package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.crafting.ICraftingPlan;
import ae2.api.networking.crafting.ICraftingProvider;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.crafting.execution.CraftingCpuTestDriver;
import ae2.crafting.graph.GraphBuilder;
import ae2.util.CollectionLoops;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.util.NonNullList;
import net.minecraft.world.World;
import net.minecraftforge.fluids.FluidRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static ae2.crafting.CraftingRemainderFixtures.damage;
import static ae2.crafting.CraftingTestNetwork.crafts;
import static ae2.crafting.RealSaveAutoMaintenanceTopologyFixture.INITIAL_LV_HULL_STOCK;
import static ae2.crafting.RealSaveAutoMaintenanceTopologyFixture.INITIAL_RUBBER_EQUIVALENT_PLATES;
import static ae2.crafting.RealSaveAutoMaintenanceTopologyFixture.INITIAL_RUBBER_FLUID_MB;
import static ae2.crafting.RealSaveAutoMaintenanceTopologyFixture.INITIAL_RUBBER_PLATES;
import static ae2.crafting.RealSaveAutoMaintenanceTopologyFixture.PROVENANCE_NOTE;
import static ae2.crafting.RealSaveAutoMaintenanceTopologyFixture.RUBBER_BATCH_FLUID_MB;
import static ae2.crafting.RealSaveAutoMaintenanceTopologyFixture.RUBBER_BATCH_PLATES;
import static ae2.crafting.RealSaveAutoMaintenanceTopologyFixture.RUBBER_FLUID_PER_PLATE_MB;
import static ae2.crafting.RealSaveAutoMaintenanceTopologyFixture.SOURCE_CLOSURE_PRODUCIBLE_KEYS;
import static ae2.crafting.RealSaveAutoMaintenanceTopologyFixture.SOURCE_CLOSURE_TOTAL_KEYS;
import static ae2.crafting.RealSaveAutoMaintenanceTopologyFixture.SOURCE_ROOT_ID;
import static ae2.crafting.RealSaveAutoMaintenanceTopologyFixture.fluidKey;
import static ae2.crafting.RealSaveAutoMaintenanceTopologyFixture.makeProcessing;
import static ae2.crafting.RealSaveAutoMaintenanceTopologyFixture.makeShapedAssembler;
import static ae2.crafting.RealSaveAutoMaintenanceTopologyFixture.paperKey;
import static ae2.crafting.UnifiedPlanTestFixtures.ExhaustiveOracle;
import static ae2.crafting.UnifiedPlanTestFixtures.runOnWorkerThread;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression and profiling suite for mixed missing-item crafting topologies.
 * Provenance: 离线重建自实档拓扑 ({@link RealSaveAutoMaintenanceTopologyFixture}).
 */
@Timeout(60)
class MixedMissingGraphOptimizationTest extends CraftingRecipeTestSupport {

    @Test
    void realSaveTopologyStructureMatchesOfflineReconstructionContract() throws Exception {
        var fixture = RealSaveAutoMaintenanceTopologyFixture.createDefault();
        assertEquals("离线重建自实档拓扑", PROVENANCE_NOTE);
        assertEquals("gregtech:mte@11482", SOURCE_ROOT_ID);
        assertFalse(fixture.mte11482Pattern.canSubstitute(), "root mte11482 must be canSubstitute=false");
        assertTrue(fixture.lvHull986Pattern.canSubstitute(), "lvHull986 must be canSubstitute=true");
        assertEquals(INITIAL_LV_HULL_STOCK, fixture.net.stock.get(fixture.lvHull986));
        assertEquals(INITIAL_RUBBER_FLUID_MB, fixture.net.stock.get(fixture.rubberFluid));
        assertEquals(INITIAL_RUBBER_PLATES, fixture.net.stock.get(fixture.plate1068));
        assertEquals(INITIAL_RUBBER_EQUIVALENT_PLATES,
            INITIAL_RUBBER_PLATES + INITIAL_RUBBER_FLUID_MB / RUBBER_FLUID_PER_PLATE_MB);

        var calc = fixture.net.calculation(fixture.mte11482, 1L);
        var graph = runOnWorkerThread(calc, true, () -> new GraphBuilder(calc).buildGraph(fixture.mte11482, 1L));
        assertEquals(SOURCE_CLOSURE_PRODUCIBLE_KEYS, graph.getPatternNodeCount(),
            "offline reconstruction must retain 51 producible nodes");
        // 79 exact closure keys + 1 declared substitute variant (wroughtIronPlateAlt on substitutable lvHull986) = 80
        assertEquals(SOURCE_CLOSURE_TOTAL_KEYS + 1, graph.getClosureNodes().size(),
            "offline reconstruction must retain 79 exact closure keys (+1 declared lvHull986 substitute)");
        assertTrue(graph.hasAlternatives(), "dual cable_double:100 recipes must mark GraphBuilder alternatives");

        var cableNode = graph.getNodeFor(fixture.cableDouble100);
        assertNotNull(cableNode);
        assertTrue(cableNode.isLocalUnit(), "dual-producer cable_double:100 must be marked localUnit");
        assertEquals(2, cableNode.getPatternCandidates().size());

        var lvHullNode = graph.getNodeFor(fixture.lvHull986);
        assertNotNull(lvHullNode);
        assertTrue(lvHullNode.isLocalUnit(), "substitutable lvHull986 assembler must be marked localUnit");

        var topology = graph.getTopology();
        var plateNode = graph.getNodeFor(fixture.plate1068);
        var fluidNode = graph.getNodeFor(fixture.rubberFluid);
        assertNotNull(plateNode);
        assertNotNull(fluidNode);
        assertTrue(topology.isCyclic(plateNode) && topology.isCyclic(fluidNode),
            "2304 mB <-> 16 plate1068 must form a cyclic SCC");
        assertEquals(topology.getComponentId(plateNode), topology.getComponentId(fluidNode));
    }

    @Test
    void realSaveMixedMissingScaleProfile1And1kAnd10k() {
        long[] scales = {1L, 1_000L, 10_000L};
        var snapshots = new CraftingReplayProfile.Snapshot[scales.length];
        var wallMs = new double[scales.length];

        System.out.println("=== [离线重建自实档拓扑] mte11482 Mixed Missing Graph Profile (1 / 1k / 10k) ===");
        System.out.println("scale | wallMs | replayMs | selectMs | handoffMs | runs | orderFree | compFast | localBatch"
            + " | passes | taskVisits | wakeupSkips | asmBatch | zeroNet | selectCalls | asmCache | handoffs"
            + " | tryAlt | repairs | lvHullCrafts | missingKeys");

        for (int i = 0; i < scales.length; i++) {
            long scale = scales[i];
            var fixture = RealSaveAutoMaintenanceTopologyFixture.createDefault();
            ICraftingPlan plan;
            CraftingReplayProfile.Snapshot snap;
            long startNanos = System.nanoTime();
            try (var prof = CraftingReplayProfile.open()) {
                plan = fixture.net.plan(fixture.mte11482, scale);
                snap = prof.snapshot();
            }
            wallMs[i] = (System.nanoTime() - startNanos) / 1_000_000.0;
            snapshots[i] = snap;

            assertEquals(new GenericStack(fixture.mte11482, scale), plan.finalOutput());
            assertEquals(scale, crafts(plan, fixture.mte11482Pattern));
            long expectedLvHulls = 2L * scale - INITIAL_LV_HULL_STOCK;
            assertEquals(expectedLvHulls, crafts(plan, fixture.lvHull986Pattern),
                "lvHull986 craft count mismatch at scale=" + scale);
            long cable100Crafts = crafts(plan, fixture.cableDouble100FromPlatePattern)
                + crafts(plan, fixture.cableDouble100FromFluidPattern);
            assertEquals(12L * scale, cable100Crafts, "cable_double:100 demand mismatch at scale=" + scale);
            assertEquals(12L * scale, crafts(plan, fixture.cableDouble200Pattern),
                "cable_double:200 demand mismatch at scale=" + scale);

            withinStock(fixture.net, plan);
            assertRealSaveMaterialLedger(fixture, plan, scale);
            assertAllocationPlanConsistent(plan);

            if (scale == 1L) {
                complete(fixture.net, plan, fixture.mte11482, 1L);
                assertNull(CraftingTestNetwork.replay(plan), "scale=1 plan must replay cleanly");
            } else {
                assertTrue(plan.simulation(), "scale=" + scale + " must be a missing-items simulation plan");
                assertFalse(plan.missingItems().isEmpty(), "scale=" + scale + " must report real shortages");
            }

            System.out.printf(
                "%5d | %6.2f | %8.2f | %8.2f | %9.2f | %4d | %9d | %8d | %10d | %6d | %10d | %11d | %8d | %7d"
                    + " | %11d | %8d | %8d | %6d | %7d | %12d | %11d | rubber(uP=%d,mP=%d,uF=%d,mF=%d)%n",
                scale, wallMs[i],
                snap.replayNanos() / 1_000_000.0,
                snap.selectNanos() / 1_000_000.0,
                snap.handoffNanos() / 1_000_000.0,
                snap.replayRunsCalls(), snap.replayOrderFreeHits(), snap.replayComponentFastHits(),
                snap.replayLocalComponentBatches(), snap.replayPasses(), snap.replayTaskVisits(),
                snap.replayWakeupSkips(), snap.replayAssemblerBatchCrafts(), snap.replayZeroNetReductions(),
                snap.assemblerSelectCalls(), snap.assemblerCacheHits(), snap.mainThreadHandoffs(),
                snap.tryAlternativesAttempts(), snap.repairPlanCalls(),
                expectedLvHulls, amounts(plan.missingItems()).size(),
                plan.usedItems().get(fixture.plate1068), plan.missingItems().get(fixture.plate1068),
                plan.usedItems().get(fixture.rubberFluid), plan.missingItems().get(fixture.rubberFluid));
        }

        // Anti-regression sublinear scaling bounds (1k -> 10k must stay far below linear per-item stepping)
        var snap1k = snapshots[1];
        var snap10k = snapshots[2];
        assertTrue(snap1k.replayPasses() < 5_000L, "1k replayPasses regressed: " + snap1k.replayPasses());
        assertTrue(snap10k.replayPasses() < 15_000L, "10k replayPasses regressed: " + snap10k.replayPasses());
        assertTrue(snap10k.replayPasses() <= Math.max(256L, snap1k.replayPasses() * 4L),
            "replayPasses scaled near-linearly from 1k=" + snap1k.replayPasses() + " to 10k=" + snap10k.replayPasses());

        assertTrue(snap1k.replayTaskVisits() < 200_000L, "1k replayTaskVisits regressed: " + snap1k.replayTaskVisits());
        assertTrue(snap10k.replayTaskVisits() < 600_000L, "10k replayTaskVisits regressed: " + snap10k.replayTaskVisits());
        assertTrue(snap10k.replayTaskVisits() <= Math.max(4_096L, snap1k.replayTaskVisits() * 4L),
            "replayTaskVisits scaled near-linearly from 1k=" + snap1k.replayTaskVisits()
                + " to 10k=" + snap10k.replayTaskVisits());

        assertTrue(snap1k.mainThreadHandoffs() < 2_000L,
            "1k mainThreadHandoffs regressed: " + snap1k.mainThreadHandoffs());
        assertTrue(snap10k.mainThreadHandoffs() < 4_000L,
            "10k mainThreadHandoffs regressed: " + snap10k.mainThreadHandoffs());
        assertTrue(snap10k.mainThreadHandoffs() <= Math.max(128L, snap1k.mainThreadHandoffs() * 4L),
            "mainThreadHandoffs scaled near-linearly from 1k=" + snap1k.mainThreadHandoffs()
                + " to 10k=" + snap10k.mainThreadHandoffs());
    }

    @Test
    void realSaveMixedWithActiveSubstituteAndZeroNetCycleForcesReplaySublinear1kAnd10k() throws Exception {
        long[] scales = {1_000L, 10_000L};
        var snapshots = new CraftingReplayProfile.Snapshot[scales.length];
        System.out.println("=== [离线重建自实档拓扑+活跃替代变体] mte11482 Forced-Replay Profile (1k / 10k) ===");
        System.out.println("scale | wallMs | replayMs | runs | orderFree | localBatch | passes | taskVisits | wakeupSkips | asmBatch | selectCalls | asmCache | handoffs | altUsed");
        for (int i = 0; i < scales.length; i++) {
            long scale = scales[i];
            var fixture = RealSaveAutoMaintenanceTopologyFixture.createDefault();
            // Seed 200 wroughtIronPlateAlt so lvHull986 genuinely has >= 2 active candidates and bypasses orderFree()
            fixture.net.store(fixture.wroughtIronPlateAlt, 200L);
            ICraftingPlan plan;
            CraftingReplayProfile.Snapshot snap;
            long startNanos = System.nanoTime();
            try (var prof = CraftingReplayProfile.open()) {
                plan = fixture.net.plan(fixture.mte11482, scale);
                snap = prof.snapshot();
            }
            double wallMs = (System.nanoTime() - startNanos) / 1_000_000.0;
            snapshots[i] = snap;
            assertEquals(new GenericStack(fixture.mte11482, scale), plan.finalOutput());
            assertTrue(plan.usedItems().get(fixture.wroughtIronPlateAlt) > 0L,
                "active wroughtIronPlateAlt must be consumed by substitutable lvHull986");
            assertAllocationPlanConsistent(plan);
            System.out.printf(
                "%5d | %6.2f | %8.2f | %4d | %9d | %10d | %6d | %10d | %11d | %8d | %11d | %8d | %8d | %7d%n",
                scale, wallMs, snap.replayNanos() / 1_000_000.0,
                snap.replayRunsCalls(), snap.replayOrderFreeHits(), snap.replayLocalComponentBatches(),
                snap.replayPasses(), snap.replayTaskVisits(), snap.replayWakeupSkips(),
                snap.replayAssemblerBatchCrafts(), snap.assemblerSelectCalls(), snap.assemblerCacheHits(),
                snap.mainThreadHandoffs(), plan.usedItems().get(fixture.wroughtIronPlateAlt));
        }
        // Forced-replay mixed graph with active substitution must stay sublinear and activate local + assembler batching
        assertEquals(0L, snapshots[0].replayOrderFreeHits(), "active substitute must bypass orderFree and enter replay");
        assertTrue(snapshots[0].replayLocalComponentBatches() > 0L, "local acyclic batching must fire in forced replay");
        assertTrue(snapshots[0].replayAssemblerBatchCrafts() > 1_000L, "multi-task assembler batching must fire");
        assertTrue(snapshots[0].replayPasses() < 500L, "forced-replay 1k passes regressed: " + snapshots[0].replayPasses());
        assertTrue(snapshots[1].replayPasses() < 500L, "forced-replay 10k passes regressed: " + snapshots[1].replayPasses());
        assertTrue(snapshots[1].replayPasses() <= Math.max(64L, snapshots[0].replayPasses() * 2L),
            "forced-replay passes must stay O(1) from 1k=" + snapshots[0].replayPasses()
                + " to 10k=" + snapshots[1].replayPasses());

        // Also directly exercise ZeroNetCycleHelper acceleration on a 5000-cycle 2304 mB <-> 16 plate mixed plan
        var fluid = fluidKey(FluidRegistry.LAVA, "zeronet_direct");
        var plate = paperKey("zeronet_direct", "plate");
        var frame = paperKey("zeronet_direct", "frame");
        var finished = paperKey("zeronet_direct", "finished");
        var zNet = new CraftingTestNetwork();
        var fwd = zNet.addPattern(makeProcessing(
            List.of(new GenericStack(fluid, RUBBER_BATCH_FLUID_MB)),
            List.of(new GenericStack(plate, RUBBER_BATCH_PLATES))), 0);
        var rev = zNet.addPattern(makeProcessing(
            List.of(new GenericStack(plate, RUBBER_BATCH_PLATES)),
            List.of(new GenericStack(fluid, RUBBER_BATCH_FLUID_MB))), 0);
        var zAsm = zNet.addPattern(makeShapedAssembler("zeronet_asm", finished, false,
            new AEItemKey[]{plate, frame, null, null, null, null, null, null, null},
            Map.of(), null, null), 0);
        var counts = new Object2LongOpenHashMap<IPatternDetails>();
        counts.put(fwd, 5_000L);
        counts.put(rev, 5_000L);
        counts.put(zAsm, 1L);
        var used = KeyCounter.checked();
        used.add(fluid, RUBBER_BATCH_FLUID_MB);
        used.add(plate, 1L);
        used.add(frame, 1L);
        var syntheticPlan = new CraftingPlan(new GenericStack(finished, 1L), 0L, false, false,
            used, KeyCounter.checked(), KeyCounter.checked(), 0L, counts, null, List.of(), null,
            new CraftingAttemptMetrics(), zNet.calculation(finished, 1L));
        var zCalc = zNet.calculation(finished, 1L);
        CraftingReplayProfile.Snapshot zSnap;
        boolean zRuns;
        try (var prof = CraftingReplayProfile.open()) {
            zRuns = runOnWorkerThread(zCalc, true, () -> CraftingCpuReplay.runs(syntheticPlan, zCalc));
            zSnap = prof.snapshot();
        }
        assertTrue(zRuns, "seeded 5000-cycle zero-net conversion mixed plan must run");
        assertTrue(zSnap.replayZeroNetReductions() >= 1L, "zero-net cycle accelerator must trigger");
        assertTrue(zSnap.replayPasses() <= 4L, "5000-cycle zero-net mixed plan should finish in O(1) passes, got " + zSnap.replayPasses());

        // Zero bootstrap seed must NEVER be accelerated and must fail cleanly
        var unseededUsed = KeyCounter.checked();
        unseededUsed.add(fluid, 720L);
        unseededUsed.add(plate, 15L);
        unseededUsed.add(frame, 1L);
        var unseededPlan = new CraftingPlan(new GenericStack(finished, 1L), 0L, false, false,
            unseededUsed, KeyCounter.checked(), KeyCounter.checked(), 0L, counts, null, List.of(), null,
            new CraftingAttemptMetrics(), zNet.calculation(finished, 1L));
        var unseededCalc = zNet.calculation(finished, 1L);
        assertFalse(runOnWorkerThread(unseededCalc, true, () -> CraftingCpuReplay.runs(unseededPlan, unseededCalc)),
            "unseeded zero-net cycle (< 2304 mB and < 16 plates) must remain infeasible");
    }

    @Test
    void substitutionToggleContrastsRootNonSubstitutableAndLvHullSubstitutable() {
        // 1. Root mte11482: canSubstitute=false vs canSubstitute=true with sibling hvCircuitAlt in stock
        var rootExact = RealSaveAutoMaintenanceTopologyFixture.create(false, true, 24, false);
        rootExact.storeExactRawMaterialsFor(2L, 0L, true);
        rootExact.net.store(rootExact.hvCircuitAlt, 8L);
        var rootExactPlan = rootExact.net.plan(rootExact.mte11482, 2L);
        complete(rootExact.net, rootExactPlan, rootExact.mte11482, 2L);
        assertEquals(0L, rootExactPlan.usedItems().get(rootExact.hvCircuitAlt),
            "root canSubstitute=false must not substitute hvCircuitAlt");
        assertEquals(4L, crafts(rootExactPlan, rootExact.hvCircuitMainPattern));
        assertAllocationPlanConsistent(rootExactPlan);

        var rootSub = RealSaveAutoMaintenanceTopologyFixture.create(true, true, 24, false);
        rootSub.storeExactRawMaterialsFor(2L, 0L, true);
        rootSub.net.store(rootSub.hvCircuitAlt, 4L);
        var rootSubPlan = rootSub.net.plan(rootSub.mte11482, 2L);
        complete(rootSub.net, rootSubPlan, rootSub.mte11482, 2L);
        assertEquals(4L, rootSubPlan.usedItems().get(rootSub.hvCircuitAlt),
            "root canSubstitute=true should reuse hvCircuitAlt directly");
        assertEquals(0L, crafts(rootSubPlan, rootSub.hvCircuitMainPattern));
        assertAllocationPlanConsistent(rootSubPlan);

        // 2. LV Hull 986: canSubstitute=true vs canSubstitute=false with wroughtIronPlateAlt in stock
        var hullSub = RealSaveAutoMaintenanceTopologyFixture.create(false, true, 24, false);
        hullSub.storeExactRawMaterialsFor(2L, 0L, false);
        hullSub.net.store(hullSub.wroughtIronPlateAlt, 8L); // 4 LV hulls * 2 wrought iron plates = 8
        var hullSubPlan = hullSub.net.plan(hullSub.mte11482, 2L);
        complete(hullSub.net, hullSubPlan, hullSub.mte11482, 2L);
        assertEquals(8L, hullSubPlan.usedItems().get(hullSub.wroughtIronPlateAlt),
            "lvHull986 canSubstitute=true must consume wroughtIronPlateAlt");
        assertEquals(0L, crafts(hullSubPlan, hullSub.wroughtIronPlatePattern));
        assertEquals(4L, crafts(hullSubPlan, hullSub.lvHull986Pattern));
        assertNull(CraftingTestNetwork.replay(hullSubPlan));
        assertAllocationPlanConsistent(hullSubPlan);

        var hullExact = RealSaveAutoMaintenanceTopologyFixture.create(false, false, 24, false);
        hullExact.storeExactRawMaterialsFor(2L, 0L, false);
        hullExact.net.store(hullExact.wroughtIronPlateAlt, 8L);
        var hullExactPlan = hullExact.net.plan(hullExact.mte11482, 2L);
        assertTrue(hullExactPlan.simulation(), "lvHull986 canSubstitute=false must reject substitute-only stock");
        assertEquals(0L, hullExactPlan.usedItems().get(hullExact.wroughtIronPlateAlt));
        assertEquals(8L, crafts(hullExactPlan, hullExact.wroughtIronPlatePattern));
        assertEquals(8L, hullExactPlan.missingItems().get(hullExact.key("raw:wrought_iron_ingot")));
        assertAllocationPlanConsistent(hullExactPlan);
    }

    @Test
    void bidirectionalZeroNetRubberCyclePreservesEdgesIntegerBatchesAndSeedBoundaries() {
        var fluid = fluidKey(FluidRegistry.LAVA, "rubber_cycle_test");
        var plate = paperKey("rubber_cycle_test", "plate1068");

        // 1. Forward direction (2304 mB -> 16 plates) and reverse direction (16 plates -> 2304 mB) both feasible
        var forwardNet = new CraftingTestNetwork();
        var solidifyFwd = forwardNet.addPattern(makeProcessing(
            List.of(new GenericStack(fluid, RUBBER_BATCH_FLUID_MB)),
            List.of(new GenericStack(plate, RUBBER_BATCH_PLATES))), 0);
        var meltFwd = forwardNet.addPattern(makeProcessing(
            List.of(new GenericStack(plate, RUBBER_BATCH_PLATES)),
            List.of(new GenericStack(fluid, RUBBER_BATCH_FLUID_MB))), 0);
        forwardNet.store(fluid, RUBBER_BATCH_FLUID_MB);
        var fwdPlan = forwardNet.plan(plate, RUBBER_BATCH_PLATES);
        complete(forwardNet, fwdPlan, plate, RUBBER_BATCH_PLATES);
        assertEquals(1L, crafts(fwdPlan, solidifyFwd));
        assertEquals(0L, crafts(fwdPlan, meltFwd));
        assertEquals(RUBBER_BATCH_FLUID_MB, fwdPlan.usedItems().get(fluid));
        assertNull(CraftingTestNetwork.replay(fwdPlan));

        var reverseNet = new CraftingTestNetwork();
        var solidifyRev = reverseNet.addPattern(makeProcessing(
            List.of(new GenericStack(fluid, RUBBER_BATCH_FLUID_MB)),
            List.of(new GenericStack(plate, RUBBER_BATCH_PLATES))), 0);
        var meltRev = reverseNet.addPattern(makeProcessing(
            List.of(new GenericStack(plate, RUBBER_BATCH_PLATES)),
            List.of(new GenericStack(fluid, RUBBER_BATCH_FLUID_MB))), 0);
        reverseNet.store(plate, RUBBER_BATCH_PLATES);
        var revPlan = reverseNet.plan(fluid, RUBBER_BATCH_FLUID_MB);
        complete(reverseNet, revPlan, fluid, RUBBER_BATCH_FLUID_MB);
        assertEquals(1L, crafts(revPlan, meltRev));
        assertEquals(0L, crafts(revPlan, solidifyRev));
        assertEquals(RUBBER_BATCH_PLATES, revPlan.usedItems().get(plate));
        assertNull(CraftingTestNetwork.replay(revPlan));

        // 2. Unit-rate 144 mB <-> 1 plate: 720 mB = 5 plates exact, 200 mB = 1 plate + 56 mB preserved
        var unitNet = new CraftingTestNetwork();
        var solidifyUnit = unitNet.addPattern(makeProcessing(
            List.of(new GenericStack(fluid, RUBBER_FLUID_PER_PLATE_MB)),
            List.of(new GenericStack(plate, 1L))), 0);
        unitNet.addPattern(makeProcessing(
            List.of(new GenericStack(plate, 1L)),
            List.of(new GenericStack(fluid, RUBBER_FLUID_PER_PLATE_MB))), 0);
        unitNet.store(fluid, INITIAL_RUBBER_FLUID_MB); // 720 mB
        var unit720Plan = unitNet.plan(plate, 5L);
        complete(unitNet, unit720Plan, plate, 5L);
        assertEquals(5L, crafts(unit720Plan, solidifyUnit));
        assertEquals(INITIAL_RUBBER_FLUID_MB, unit720Plan.usedItems().get(fluid));

        unitNet.stock.set(fluid, 200L);
        var unit200One = unitNet.plan(plate, 1L);
        complete(unitNet, unit200One, plate, 1L);
        assertEquals(1L, crafts(unit200One, solidifyUnit));
        assertEquals(RUBBER_FLUID_PER_PLATE_MB, unit200One.usedItems().get(fluid),
            "56 mB remainder must not be swallowed");

        var unit200Two = unitNet.plan(plate, 2L);
        assertTrue(unit200Two.simulation());
        long unit200TwoCrafts = crafts(unit200Two, solidifyUnit);
        if (unit200TwoCrafts == 1L) {
            assertEquals(RUBBER_FLUID_PER_PLATE_MB, unit200Two.usedItems().get(fluid),
                "56 mB remainder must be preserved untouched when zero-net batch cannot cover 2nd plate");
            assertEquals(1L, unit200Two.missingItems().get(plate));
        } else {
            assertEquals(2L, unit200TwoCrafts);
            assertEquals(200L, unit200Two.usedItems().get(fluid));
            assertEquals(88L, unit200Two.missingItems().get(fluid), "200 + 88 must equal 2 * 144 = 288 mB");
        }

        // 3. Non-divisible remainders (200 mB / 720 mB / 2504 mB / 720 mB + 543 plates) under 2304 mB <-> 16 plate
        var remNet = new CraftingTestNetwork();
        var solidifyRem = remNet.addPattern(makeProcessing(
            List.of(new GenericStack(fluid, RUBBER_BATCH_FLUID_MB)),
            List.of(new GenericStack(plate, RUBBER_BATCH_PLATES))), 0);
        remNet.addPattern(makeProcessing(
            List.of(new GenericStack(plate, RUBBER_BATCH_PLATES)),
            List.of(new GenericStack(fluid, RUBBER_BATCH_FLUID_MB))), 0);

        remNet.stock.set(fluid, INITIAL_RUBBER_FLUID_MB); // 720 mB < 2304 mB
        var rem720 = remNet.plan(plate, 5L);
        assertTrue(rem720.simulation(), "720 mB cannot fulfill a 2304 mB batch without shortage");
        long rem720Crafts = crafts(rem720, solidifyRem);
        if (rem720Crafts == 0L) {
            assertEquals(0L, rem720.usedItems().get(fluid), "sub-batch 720 mB fluid preserved untouched");
            assertEquals(5L, rem720.missingItems().get(plate));
        } else {
            assertEquals(1L, rem720Crafts);
            assertEquals(720L, rem720.usedItems().get(fluid));
            assertEquals(RUBBER_BATCH_FLUID_MB - 720L, rem720.missingItems().get(fluid));
        }

        remNet.stock.set(fluid, 200L);
        var rem200 = remNet.plan(plate, 1L);
        assertTrue(rem200.simulation());
        long rem200Crafts = crafts(rem200, solidifyRem);
        if (rem200Crafts == 0L) {
            assertEquals(0L, rem200.usedItems().get(fluid), "sub-batch 200 mB fluid preserved untouched");
            assertEquals(1L, rem200.missingItems().get(plate));
        } else {
            assertEquals(1L, rem200Crafts);
            assertEquals(200L, rem200.usedItems().get(fluid));
            assertEquals(RUBBER_BATCH_FLUID_MB - 200L, rem200.missingItems().get(fluid));
        }

        remNet.stock.set(fluid, RUBBER_BATCH_FLUID_MB + 200L); // 2504 mB
        var rem2504Exact = remNet.plan(plate, 16L);
        complete(remNet, rem2504Exact, plate, 16L);
        assertEquals(RUBBER_BATCH_FLUID_MB, rem2504Exact.usedItems().get(fluid),
            "200 mB remainder must stay intact");

        var rem2504Over = remNet.plan(plate, 17L);
        assertTrue(rem2504Over.simulation());
        long rem2504Crafts = crafts(rem2504Over, solidifyRem);
        if (rem2504Crafts == 1L) {
            assertEquals(RUBBER_BATCH_FLUID_MB, rem2504Over.usedItems().get(fluid),
                "1 batch uses 2304 mB and preserves the 200 mB remainder");
            assertEquals(1L, rem2504Over.missingItems().get(plate),
                "remaining 1 plate reported directly without fabricating a second zero-net batch");
        } else {
            assertEquals(2L, rem2504Crafts);
            assertEquals(RUBBER_BATCH_FLUID_MB + 200L, rem2504Over.usedItems().get(fluid));
            assertEquals(2L * RUBBER_BATCH_FLUID_MB - (RUBBER_BATCH_FLUID_MB + 200L),
                rem2504Over.missingItems().get(fluid));
        }

        // When plate1068 is consumed by a downstream recipe (as in real-save cables), all 543 plates are used first
        var cable = paperKey("rubber_cycle_test", "cable_out");
        var makeCable = remNet.addPattern(makeProcessing(
            List.of(new GenericStack(plate, 1L)),
            List.of(new GenericStack(cable, 1L))), 0);
        remNet.stock.set(fluid, INITIAL_RUBBER_FLUID_MB);
        remNet.stock.set(plate, INITIAL_RUBBER_PLATES);
        var realSaveRubberPlan = remNet.plan(cable, 560L); // 560 - 543 = 17 plates remaining
        assertTrue(realSaveRubberPlan.simulation());
        assertEquals(560L, crafts(realSaveRubberPlan, makeCable));
        assertEquals(INITIAL_RUBBER_PLATES, realSaveRubberPlan.usedItems().get(plate));
        long rsCrafts = crafts(realSaveRubberPlan, solidifyRem);
        if (rsCrafts == 0L) {
            assertEquals(0L, realSaveRubberPlan.usedItems().get(fluid));
            assertEquals(17L, realSaveRubberPlan.missingItems().get(plate));
        } else {
            assertEquals(2L, rsCrafts);
            assertEquals(INITIAL_RUBBER_FLUID_MB, realSaveRubberPlan.usedItems().get(fluid));
            assertEquals(2L * RUBBER_BATCH_FLUID_MB - INITIAL_RUBBER_FLUID_MB,
                realSaveRubberPlan.missingItems().get(fluid));
        }

        // 4. Bootstrap seed boundary in mixed cycle + native assembler (0 seed infeasible vs 1 seed feasible)
        var seedA = paperKey("seed_cycle", "seed_a");
        var midB = paperKey("seed_cycle", "mid_b");
        var fuel = paperKey("seed_cycle", "fuel");
        var product = paperKey("seed_cycle", "product");
        var casing = paperKey("seed_cycle", "casing");
        var device = paperKey("seed_cycle", "device");

        long[][] seedCases = {
            // {seedA, fuel, casing, requested, expectedFeasible(1/0)}
            {0L, 4L, 4L, 4L, 0L},
            {1L, 4L, 4L, 4L, 1L},
            {1L, 3L, 4L, 4L, 0L}
        };
        for (int i = 0; i < seedCases.length; i++) {
            long[] row = seedCases[i];
            var net = new CraftingTestNetwork();
            var s1 = net.addPattern(makeProcessing(
                List.of(new GenericStack(seedA, 1L), new GenericStack(fuel, 1L)),
                List.of(new GenericStack(midB, 1L))), 0);
            var s2 = net.addPattern(makeProcessing(
                List.of(new GenericStack(midB, 1L)),
                List.of(new GenericStack(product, 1L), new GenericStack(seedA, 1L))), 0);
            var asm = net.addPattern(makeShapedAssembler("seed_device_" + i, device, false,
                new AEItemKey[]{product, casing, null, null, null, null, null, null, null},
                Map.of(), null, null), 0);
            if (row[0] > 0L) net.store(seedA, row[0]);
            if (row[1] > 0L) net.store(fuel, row[1]);
            if (row[2] > 0L) net.store(casing, row[2]);

            var stockMap = amounts(net.stock);
            boolean oracleFeasible = ExhaustiveOracle.isReachable(
                stockMap, List.of(s1, s2, asm), device, row[3], 16, 20_000);
            assertEquals(row[4] == 1L, oracleFeasible, "oracle seed case " + i);

            var plan = net.plan(device, row[3]);
            boolean plannerFeasible = !plan.simulation() && plan.missingItems().isEmpty();
            assertEquals(oracleFeasible, plannerFeasible,
                "planner seed boundary mismatch at case " + i + ", missing=" + amounts(plan.missingItems())
                    + ", used=" + amounts(plan.usedItems()) + ", sim=" + plan.simulation());
            if (oracleFeasible) {
                complete(net, plan, device, row[3]);
                ExhaustiveOracle.assertPlanExecutableAndConserved(plan, stockMap, 20_000);
                assertEquals(1L, plan.usedItems().get(seedA));
            }
        }

        // Larger batch with exact 1 seed must fast-forward cleanly without exceeding fuel/seed bounds
        var largeSeedNet = new CraftingTestNetwork();
        largeSeedNet.addPattern(makeProcessing(
            List.of(new GenericStack(seedA, 1L), new GenericStack(fuel, 1L)),
            List.of(new GenericStack(midB, 1L))), 0);
        largeSeedNet.addPattern(makeProcessing(
            List.of(new GenericStack(midB, 1L)),
            List.of(new GenericStack(product, 1L), new GenericStack(seedA, 1L))), 0);
        largeSeedNet.addPattern(makeShapedAssembler("seed_device_large", device, false,
            new AEItemKey[]{product, casing, null, null, null, null, null, null, null},
            Map.of(), null, null), 0);
        largeSeedNet.store(seedA, 1L);
        largeSeedNet.store(fuel, 200L);
        largeSeedNet.store(casing, 200L);
        var largeSeedPlan = largeSeedNet.plan(device, 200L);
        complete(largeSeedNet, largeSeedPlan, device, 200L);
        assertEquals(1L, largeSeedPlan.usedItems().get(seedA));
        assertNull(CraftingTestNetwork.replay(largeSeedPlan));
        assertAllocationPlanConsistent(largeSeedPlan);
    }

    @Test
    void sharedStockContentionAndPrefixRequiredStockMatchSmallScaleExhaustiveOracle() throws Exception {
        // Mixed graph: shared raw ore -> {sharedA, plate}, substitutable consumer (sharedA|sharedB -> midSub),
        // exact consumer (sharedA + midSub -> midExact), plus native AECraftingPattern (midExact + plate -> finalOut)
        var rawOre = paperKey("contention", "raw_ore");
        var sharedA = paperKey("contention", "shared_a");
        var sharedB = paperKey("contention", "shared_b");
        var midSub = paperKey("contention", "mid_sub");
        var midExact = paperKey("contention", "mid_exact");
        var plate = paperKey("contention", "plate");
        var finalOut = paperKey("contention", "final_out");

        long[][] cases = {
            // {rawOre, sharedA, sharedB, plate, requested}
            {1L, 1L, 1L, 0L, 1L}, // feasible: sharedB->midSub, sharedA->midExact, rawOre->plate
            {0L, 1L, 1L, 1L, 1L}, // feasible: stock covers exact + sub + plate
            {0L, 1L, 0L, 1L, 1L}, // infeasible: sharedA cannot feed both sub and exact
            {2L, 1L, 0L, 1L, 1L}, // feasible: rawOre(2)->sharedA, total 2 sharedA
            {2L, 1L, 0L, 0L, 1L}, // infeasible: rawOre(2) cannot make both sharedA(2) and plate(1)
            {3L, 1L, 0L, 0L, 1L}, // feasible: rawOre(2)->sharedA + rawOre(1)->plate
            {2L, 2L, 2L, 0L, 2L}, // feasible: 2*sharedB->midSub, 2*sharedA->midExact, 2*rawOre->2*plate
            {3L, 1L, 2L, 0L, 2L}  // infeasible: need 2 plate(2 ore) + 1 more sharedA(2 ore) = 4 ore > 3
        };

        for (int idx = 0; idx < cases.length; idx++) {
            long[] c = cases[idx];
            var net = new CraftingTestNetwork();
            var makeSharedA = net.addPattern(makeProcessing(
                List.of(new GenericStack(rawOre, 2L)),
                List.of(new GenericStack(sharedA, 1L))), 0);
            var makePlate = net.addPattern(makeProcessing(
                List.of(new GenericStack(rawOre, 1L)),
                List.of(new GenericStack(plate, 1L))), 0);
            var subPattern = net.addPattern(substitutingInputPattern(
                "cont_sub_" + idx, midSub, sharedA, sharedB), 0);
            var exactProc = net.addPattern(makeProcessing(
                List.of(new GenericStack(sharedA, 1L), new GenericStack(midSub, 1L)),
                List.of(new GenericStack(midExact, 1L))), 0);
            var rootAssembler = net.addPattern(makeShapedAssembler("cont_root_" + idx, finalOut, false,
                new AEItemKey[]{midExact, plate, null, null, null, null, null, null, null},
                Map.of(), null, null), 0);

            if (c[0] > 0L) net.store(rawOre, c[0]);
            if (c[1] > 0L) net.store(sharedA, c[1]);
            if (c[2] > 0L) net.store(sharedB, c[2]);
            if (c[3] > 0L) net.store(plate, c[3]);

            var initialStock = amounts(net.stock);
            var allPatterns = List.<IPatternDetails>of(makeSharedA, makePlate, subPattern, exactProc, rootAssembler);
            boolean oracleFeasible = ExhaustiveOracle.isReachable(
                initialStock, allPatterns, finalOut, c[4], 14, 30_000);

            var plan = net.plan(finalOut, c[4]);
            boolean plannerFeasible = !plan.simulation() && plan.missingItems().isEmpty();
            assertEquals(oracleFeasible, plannerFeasible,
                "shared contention case " + idx + " mismatch vs exhaustive oracle; stock=" + initialStock);
            assertAllocationPlanConsistent(plan);

            if (oracleFeasible) {
                complete(net, plan, finalOut, c[4]);
                ExhaustiveOracle.assertPlanExecutableAndConserved(plan, initialStock, 30_000);
                var calc = net.calculation(finalOut, c[4]);
                var prefixRequired = runOnWorkerThread(calc, true, () -> CraftingCpuReplay.requiredStock(plan, calc));
                assertNotNull(prefixRequired, "prefix requiredStock must succeed for feasible mixed plan");
                for (var reqEntry : amounts(prefixRequired).entrySet()) {
                    long available = initialStock.getOrDefault(reqEntry.getKey(), 0L);
                    assertTrue(reqEntry.getValue() <= available,
                        "prefix requiredStock exceeded initial stock for " + reqEntry.getKey());
                }
            }
        }
    }

    @Test
    void customDynamicRecipeFallsBackConservativelyInMixedGraph() {
        // 1. Custom matches() override inside a mixed processing + assembler graph
        var raw = paperKey("dyn_match", "raw");
        var keyA = paperKey("dyn_match", "key_a");
        var keyB = paperKey("dyn_match", "key_b");
        var keyC = paperKey("dyn_match", "key_c");
        var keyD = paperKey("dyn_match", "key_d");
        var core = paperKey("dyn_match", "core");
        var finalOut = paperKey("dyn_match", "final_out");

        var matchCallbacks = new AtomicInteger();
        var net1 = new CraftingTestNetwork();
        net1.addPattern(makeProcessing(List.of(new GenericStack(raw, 1L)), List.of(new GenericStack(keyA, 1L))), 0);
        // Custom matches(): rejects simultaneous (keyB, keyD) combination
        var customMatchPattern = net1.addPattern(makeShapedAssembler(
            "custom_matches_mixed", core, true,
            new AEItemKey[]{keyA, keyC, null, null, null, null, null, null, null},
            Map.of(0, new AEItemKey[]{keyA, keyB}, 1, new AEItemKey[]{keyC, keyD}),
            grid -> {
                matchCallbacks.incrementAndGet();
                var s0 = AEItemKey.of(grid.getStackInSlot(0));
                var s1 = AEItemKey.of(grid.getStackInSlot(1));
                boolean ok0 = keyA.equals(s0) || keyB.equals(s0);
                boolean ok1 = keyC.equals(s1) || keyD.equals(s1);
                return ok0 && ok1 && !(keyB.equals(s0) && keyD.equals(s1));
            },
            null), 0);
        net1.addPattern(makeShapedAssembler(
            "custom_matches_root", finalOut, false,
            new AEItemKey[]{core, null, null, null, null, null, null, null, null},
            Map.of(), null, null), 0);

        assertFalse(customMatchPattern.hasStandardIngredientMatching());
        assertEquals(PlanVersionToken.UNKNOWN_VERSION, RecipeVersionTracker.versionForPattern(customMatchPattern));
        var matchTransition = RecipeTransition.describe(
            customMatchPattern, null, true, 1L, RecipeVersionTracker.versionForPattern(customMatchPattern));
        assertFalse(matchTransition.canBatch(), "custom matches() recipe must not classify as FIXED_BATCHABLE");

        // Forbidden pair (keyB, keyD) only: planner must conservatively refuse a submit-capable zero-missing plan
        net1.store(keyB, 1L);
        net1.store(keyD, 1L);
        try {
            var forbiddenPlan = net1.plan(finalOut, 1L);
            assertTrue(forbiddenPlan.simulation() || !forbiddenPlan.missingItems().isEmpty(),
                "forbidden custom matches() pair must not produce a complete plan");
        } catch (CraftingCalculationFailure expected) {
            // Explicit rejection is also a valid conservative outcome
        }

        // Valid mixed stock: (raw->keyA, keyD) + (keyB, keyC) for 2 crafts
        net1.store(raw, 1L);
        net1.store(keyC, 1L);
        matchCallbacks.set(0);
        var validMatchPlan = net1.plan(finalOut, 2L);
        complete(net1, validMatchPlan, finalOut, 2L);
        assertEquals(2L, crafts(validMatchPlan, customMatchPattern));
        assertTrue(matchCallbacks.get() > 0, "custom matches() callback must be invoked live");
        assertEquals(PlanVersionToken.UNKNOWN_VERSION,
            AllocationPlan.forPlan(validMatchPlan).versionToken().recipeVersion(),
            "mixed plan with custom matches() must conservatively carry UNKNOWN_VERSION");

        // 2. Custom getRemainingItems() override (stateful tool wear: 2 uses) in mixed processing + assembler graph
        var ingot = paperKey("dyn_rem", "ingot");
        var plate = paperKey("dyn_rem", "plate");
        var gear = paperKey("dyn_rem", "gear");
        var remCallbacks = new AtomicInteger();

        var net2 = new CraftingTestNetwork();
        var makeIngot = net2.addPattern(makeProcessing(
            List.of(new GenericStack(raw, 1L)), List.of(new GenericStack(ingot, 1L))), 0);
        var wearPattern = net2.addPattern(makeShapedAssembler(
            "custom_rem_wear", plate, true,
            new AEItemKey[]{damage(0), ingot, null, null, null, null, null, null, null},
            Map.of(0, new AEItemKey[]{damage(0), damage(1)}),
            null,
            grid -> {
                remCallbacks.incrementAndGet();
                var res = NonNullList.withSize(grid.getSizeInventory(), ItemStack.EMPTY);
                var toolStack = grid.getStackInSlot(0);
                if (!toolStack.isEmpty() && toolStack.getItem() == Items.WOODEN_PICKAXE) {
                    int nextDamage = toolStack.getItemDamage() + 1;
                    if (nextDamage < 2) {
                        res.set(0, damage(nextDamage).toStack());
                    }
                }
                return res;
            }), 0);
        net2.addPattern(makeProcessing(
            List.of(new GenericStack(plate, 1L)), List.of(new GenericStack(gear, 1L))), 0);

        assertFalse(wearPattern.hasStandardRemainingItems());
        assertEquals(PlanVersionToken.UNKNOWN_VERSION, RecipeVersionTracker.versionForPattern(wearPattern));
        var remTransition = RecipeTransition.describe(
            wearPattern, null, true, 1L, RecipeVersionTracker.versionForPattern(wearPattern));
        assertFalse(remTransition.canBatch(), "custom getRemainingItems() recipe must not batch as fixed");

        // 1 fresh tool (2 uses) for 2 gears: feasible
        net2.store(raw, 3L);
        net2.store(damage(0), 1L);
        remCallbacks.set(0);
        var feasibleWear = net2.plan(gear, 2L);
        complete(net2, feasibleWear, gear, 2L);
        assertEquals(2L, crafts(feasibleWear, makeIngot));
        assertEquals(2L, crafts(feasibleWear, wearPattern));
        assertEquals(1L, feasibleWear.usedItems().get(damage(0)));
        assertTrue(remCallbacks.get() > 0, "custom getRemainingItems() callback must be invoked");
        assertEquals(PlanVersionToken.UNKNOWN_VERSION,
            AllocationPlan.forPlan(feasibleWear).versionToken().recipeVersion());

        // 1 fresh tool (2 uses) for 3 gears: must detect exact 1 missing tool (must NOT fixed-batch to 0 missing!)
        var shortWear = net2.plan(gear, 3L);
        assertTrue(shortWear.simulation(), "3 crafts with 2-use tool must report missing tool");
        assertEquals(1L, shortWear.usedItems().get(damage(0)));
        assertEquals(1L, shortWear.missingItems().get(damage(0)));
    }

    @Test
    void versionTokenAndAllocationPlanBindingStayConsistentAcrossMixedMissingAndResumedExecution() throws Exception {
        // 1. Mixed missing real-save topology: version token checks & generation invalidation
        var fixture = RealSaveAutoMaintenanceTopologyFixture.createDefault();
        var plan1 = fixture.net.plan(fixture.mte11482, 1L);
        complete(fixture.net, plan1, fixture.mte11482, 1L);
        assertAllocationPlanConsistent(plan1);

        var alloc1 = AllocationPlan.forPlan(plan1);
        long recipeGenBefore = RecipeVersionTracker.currentGeneration();
        var token1 = PlanVersionToken.forPlan(plan1.patternTimes(), fixture.net.stock, 1L, recipeGenBefore);
        assertTrue(token1.isFullyVerifiable());
        if (!alloc1.isEmpty()) {
            assertTrue(alloc1.versionToken().recipeVersion() > 0L,
                "standard native real-save patterns must carry positive recipeVersion");
        }

        // Stock mutation invalidates matches() while keeping structural compatibility
        fixture.net.store(fixture.key("raw:steel_ingot"), 1L);
        var tokenAfterStock = PlanVersionToken.forPlan(plan1.patternTimes(), fixture.net.stock, 1L, recipeGenBefore);
        assertFalse(token1.matches(tokenAfterStock));
        assertTrue(token1.isCompatibleStructure(tokenAfterStock));

        // Recipe version bump invalidates structural validity
        long recipeGenAfter = RecipeVersionTracker.bumpRecipeVersion();
        assertTrue(recipeGenAfter > recipeGenBefore);
        var tokenAfterBump = PlanVersionToken.forPlan(plan1.patternTimes(), fixture.net.stock, 1L, recipeGenAfter);
        assertFalse(token1.isStructureValidAgainst(tokenAfterBump));
        assertFalse(token1.isValidAgainst(tokenAfterBump));

        // Mixed missing plan at 1k also keeps non-null AllocationPlan and consistent token
        var missingFixture = RealSaveAutoMaintenanceTopologyFixture.createDefault();
        var plan1k = missingFixture.net.plan(missingFixture.mte11482, 1_000L);
        assertTrue(plan1k.simulation());
        assertAllocationPlanConsistent(plan1k);

        // 2. Resumed execution (saveAndRestore + merge continuation) & AllocationPlan NBT round-trip
        var execFixture = RealSaveAutoMaintenanceTopologyFixture.create(false, true, 16, false);
        execFixture.storeExactRawMaterialsFor(2L, 0L, false);
        execFixture.net.store(execFixture.wroughtIronPlateAlt, 4L); // 2 LV hulls via alt
        execFixture.net.store(execFixture.key("raw:wrought_iron_ingot"), 4L); // 2 LV hulls via exact

        var execPlan = execFixture.net.plan(execFixture.mte11482, 2L);
        complete(execFixture.net, execPlan, execFixture.mte11482, 2L);
        assertNull(CraftingTestNetwork.replay(execPlan));
        assertAllocationPlanConsistent(execPlan);

        var execAlloc = AllocationPlan.forPlan(execPlan);
        var savedPatterns = new ObjectArrayList<IPatternDetails>(execPlan.patternTimes().keySet());
        var patternIndex = new Object2IntOpenHashMap<IPatternDetails>();
        patternIndex.defaultReturnValue(-1);
        for (int i = 0; i < savedPatterns.size(); i++) {
            patternIndex.put(savedPatterns.get(i), i);
        }
        if (!execAlloc.isEmpty()) {
            var remainingMap = new Object2LongOpenHashMap<IPatternDetails>(execPlan.patternTimes());
            var nbt = execAlloc.writeToNBT(patternIndex::getInt);
            var restored = AllocationPlan.readFromNBT(nbt, savedPatterns, remainingMap::getLong);
            assertEquals(execAlloc.versionToken(), restored.versionToken());
            assertEquals(execAlloc.steps().size(), restored.steps().size());
            assertEquals(amounts(execAlloc.totalRequiredStock()), amounts(restored.totalRequiredStock()));
            assertEquals(amounts(execAlloc.bootstrapSeeds()), amounts(restored.bootstrapSeeds()));
        }

        // Drive real CPU execution with mid-job saveAndRestore() and verify full completion & conservation
        var cpu = new CraftingCpuTestDriver(execPlan, CraftingTestNetwork.world());
        execPlan.usedItems().forEach(cpu::stock);
        var pending = new ObjectArrayList<GenericStack>();
        var provider = new ICraftingProvider() {
            @Override
            public List<? extends IPatternDetails> getAvailablePatterns() {
                return execFixture.allPatterns();
            }

            @Override
            public boolean pushPattern(IPatternDetails patternDetails, KeyCounter[] inputHolder, int multiplier) {
                if (multiplier <= 0) {
                    return false;
                }
                CollectionLoops.forEach(patternDetails.getOutputs(),
                    out -> pending.add(new GenericStack(out.what(), out.amount() * multiplier)));
                return true;
            }

            @Override
            public boolean isBusy() {
                return false;
            }
        };

        boolean restoredOnce = false;
        for (int tick = 0; tick < 5000 && (cpu.remaining() > 0L || !pending.isEmpty()); tick++) {
            cpu.run(provider, 4);
            if (!restoredOnce && tick >= 5 && cpu.remaining() > 0L) {
                cpu.saveAndRestore();
                restoredOnce = true;
            }
            for (int i = 0, size = pending.size(); i < size; i++) {
                var delivery = pending.get(i);
                cpu.deliver(delivery.what(), delivery.amount());
            }
            pending.clear();
        }
        assertTrue(restoredOnce, "expected mid-job saveAndRestore() during real-save topology execution");
        assertEquals(0L, cpu.remaining(), "CPU must finish all planned tasks after resume");
        assertEquals(2L, cpu.stored(execFixture.mte11482), "CPU must produce exact requested 2x mte11482");
        assertEquals(0L, cpu.pending(execFixture.mte11482));
    }

    private static void assertRealSaveMaterialLedger(RealSaveAutoMaintenanceTopologyFixture fixture,
                                                     ICraftingPlan plan,
                                                     long scale) {
        var rawDemands = fixture.expectedRawLeafDemands(scale, INITIAL_LV_HULL_STOCK);
        for (var entry : rawDemands.entrySet()) {
            var key = entry.getKey();
            long demand = entry.getValue();
            long stock = fixture.initialRawStock.getOrDefault(key, 0L);
            long expectedUsed = Math.min(demand, stock);
            long expectedMissing = Math.max(0L, demand - stock);
            assertEquals(expectedUsed, plan.usedItems().get(key),
                "raw used mismatch for " + key + " at scale=" + scale);
            assertEquals(expectedMissing, plan.missingItems().get(key),
                "raw missing mismatch for " + key + " at scale=" + scale);
        }

        // Rubber bidirectional 2304 mB <-> 16 plate1068 conservation check (144 mB/plate)
        long rubberDemandPlates = fixture.expectedRubberPlateDemand(scale);
        long rubberDemandMb = rubberDemandPlates * RUBBER_FLUID_PER_PLATE_MB;
        long usedPlates = plan.usedItems().get(fixture.plate1068);
        long missingPlates = plan.missingItems().get(fixture.plate1068);
        long usedFluid = plan.usedItems().get(fixture.rubberFluid);
        long missingFluid = plan.missingItems().get(fixture.rubberFluid);

        if (rubberDemandPlates <= INITIAL_RUBBER_PLATES) {
            assertEquals(rubberDemandPlates, usedPlates, "scale=" + scale + " rubber plates used");
            assertEquals(0L, missingPlates);
            assertEquals(0L, usedFluid);
            assertEquals(0L, missingFluid);
        } else {
            assertEquals(INITIAL_RUBBER_PLATES, usedPlates, "all 543 initial rubber plates must be used");
            assertTrue(usedFluid == 0L || usedFluid == INITIAL_RUBBER_FLUID_MB,
                "initial 720 mB fluid (< 2304 mB batch) must either be fully used or preserved intact, got " + usedFluid);
            long suppliedMb = usedFluid + missingFluid + RUBBER_FLUID_PER_PLATE_MB * (usedPlates + missingPlates);
            assertTrue(suppliedMb >= rubberDemandMb,
                "rubber supplied mB-eq " + suppliedMb + " < demand " + rubberDemandMb);
            assertTrue(suppliedMb - rubberDemandMb < RUBBER_BATCH_FLUID_MB,
                "rubber rounding excess " + (suppliedMb - rubberDemandMb) + " >= one 2304 mB batch");
        }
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
            for (var entry : stepTotals.entrySet()) {
                assertTrue(plan.patternTimes().getLong(entry.getKey()) >= entry.getValue(),
                    "AllocationPlan crafts exceed plan patternTimes for " + entry.getKey());
            }
        }
    }

    private static IPatternDetails substitutingInputPattern(String name, AEItemKey output, AEItemKey... options) {
        var def = paperKey("sub_pat_def", name);
        var possible = new GenericStack[options.length];
        for (int i = 0; i < options.length; i++) {
            possible[i] = new GenericStack(options[i], 1L);
        }
        var input = new IPatternDetails.IInput() {
            @Override
            public GenericStack[] possibleInputs() {
                return possible;
            }

            @Override
            public long getMultiplier() {
                return 1L;
            }

            @Override
            public boolean isValid(AEKey input, World level) {
                for (int i = 0; i < possible.length; i++) {
                    if (possible[i].what().equals(input)) {
                        return true;
                    }
                }
                return false;
            }

            @Override
            public AEKey getRemainingKey(AEKey template) {
                return null;
            }
        };
        var inputs = new IPatternDetails.IInput[]{input};
        var outputs = List.of(new GenericStack(output, 1L));
        return new IPatternDetails() {
            @Override
            public AEItemKey getDefinition() {
                return def;
            }

            @Override
            public IInput[] getInputs() {
                return inputs;
            }

            @Override
            public List<GenericStack> getOutputs() {
                return outputs;
            }

            @Override
            public String toString() {
                return name;
            }
        };
    }
}
