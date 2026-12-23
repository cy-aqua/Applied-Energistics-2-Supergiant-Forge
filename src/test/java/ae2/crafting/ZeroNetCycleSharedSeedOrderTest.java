package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.crafting.ICraftingProvider;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.crafting.execution.CraftingCpuTestDriver;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraftforge.fluids.FluidRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;

import static ae2.crafting.RealSaveAutoMaintenanceTopologyFixture.fluidKey;
import static ae2.crafting.RealSaveAutoMaintenanceTopologyFixture.makeProcessing;
import static ae2.crafting.RealSaveAutoMaintenanceTopologyFixture.makeShapedAssembler;
import static ae2.crafting.RealSaveAutoMaintenanceTopologyFixture.paperKey;
import static ae2.crafting.UnifiedPlanTestFixtures.runOnWorkerThread;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real-CPU-chain counterexample and soundness suite for zero-net conversion cycle acceleration
 * under shared seeds, multiple outside cyclic claims, and missing dispatch-order certificates
 * (when mixed with native {@link ae2.api.crafting.IAssemblerPattern}s).
 */
@Timeout(30)
class ZeroNetCycleSharedSeedOrderTest extends CraftingRecipeTestSupport {

    /**
     * Counterexample 1:
     * Mixed assembler + asymmetric zero-net conversion pair (F: 1152 X -> 8 Y, R: 16 Y -> 2304 X; uF=2, uR=1,
     * peakX=2304 > a=1152) + non-cyclic exact consumer E (1152 X -> outE) sharing the single 2304 X seed.
     * Because assembler A makes needsDispatchOrder=false (no dispatchOrder certificate), the real CPU protects
     * X from E only up to a=1152 (one craft of F), not peakX=2304. When E is visited before F, E drains 1152 X,
     * leaving only 1152 X -> F crafts once (8 Y < 16 Y) -> permanent CPU deadlock (not recoverable wait).
     */
    @Test
    void asymmetricZeroNetPairWithSharedSeedAndExactConsumerMustNotReportFalseFeasible() throws Exception {
        var x = fluidKey(FluidRegistry.LAVA, "cx1_x");
        var y = paperKey("cx1", "y");
        var outE = paperKey("cx1", "out_e");
        var frame = paperKey("cx1", "frame");
        var finished = paperKey("cx1", "finished");

        var net = new CraftingTestNetwork();
        var f = net.addPattern(makeProcessing(List.of(new GenericStack(x, 1152L)), List.of(new GenericStack(y, 8L))), 0);
        var r = net.addPattern(makeProcessing(List.of(new GenericStack(y, 16L)), List.of(new GenericStack(x, 2304L))), 0);
        var asm = net.addPattern(makeShapedAssembler("cx1_asm", finished, false,
            new AEItemKey[]{outE, frame, null, null, null, null, null, null, null},
            Map.of(), null, null), 0);

        // Pick an exact consumer E whose Object2LongOpenHashMap iteration slot precedes F, reproducing the real CPU order.
        IPatternDetails eBeforeF = null;
        Object2LongOpenHashMap<IPatternDetails> counts = null;
        for (int salt = 0; salt < 64; salt++) {
            var candidateE = makeProcessing(List.of(new GenericStack(x, 1152L)), List.of(new GenericStack(outE, 1L)));
            var probe = new Object2LongOpenHashMap<IPatternDetails>();
            probe.put(candidateE, 1L);
            probe.put(f, 2L);
            probe.put(r, 1L);
            probe.put(asm, 1L);
            var order = new ObjectArrayList<>(probe.keySet());
            if (order.indexOf(candidateE) < order.indexOf(f)) {
                eBeforeF = net.addPattern(candidateE, 0);
                counts = probe;
                break;
            }
        }
        assertTrue(eBeforeF != null && counts != null, "failed to find map order with E before F");

        var used = KeyCounter.checked();
        used.add(x, 2304L);
        used.add(frame, 1L);
        var plan = new CraftingPlan(new GenericStack(finished, 1L), 0L, false, false,
            used, KeyCounter.checked(), KeyCounter.checked(), 0L, counts, null, List.of(), null,
            new CraftingAttemptMetrics(), net.calculation(finished, 1L));

        var calc = net.calculation(finished, 1L);
        CraftingReplayProfile.Snapshot snap;
        boolean replayRuns;
        try (var prof = CraftingReplayProfile.open()) {
            replayRuns = runOnWorkerThread(calc, true, () -> CraftingCpuReplay.runs(plan, calc));
            snap = prof.snapshot();
        }

        // Run the EXACT same plan on the real CraftingCpuTestDriver with async machine delivery.
        var cpuResult = driveRealCpu(plan, List.of(eBeforeF, f, r, asm));
        System.out.printf("CX1(E-before-F, X=2304): replayRuns=%s zeroNet=%d dispatchOrderEmpty=%s | realCpu=%s remaining=%d inFlight=%d%n",
            replayRuns, snap.replayZeroNetReductions(), plan.dispatchOrder().isEmpty(),
            cpuResult.outcome(), cpuResult.remainingTasks(), cpuResult.inFlightDeliveries());

        // Real CPU permanently deadlocks (not recoverable wait, because inFlightDeliveries == 0 while remaining > 0).
        assertEquals(CpuOutcome.PERMANENT_STALL, cpuResult.outcome(),
            "real CPU must expose permanent stall when E consumes 1152 X before F");
        assertEquals(0, cpuResult.inFlightDeliveries());
        assertTrue(cpuResult.remainingTasks() > 0L);

        // Replay MUST agree with real CPU: no false-feasible certificate!
        assertFalse(replayRuns,
            "CraftingCpuReplay.runs() must NOT return true (false feasible) when real CPU permanently stalls");
    }

    /**
     * Counterexample 2:
     * Mixed assembler + zero-net pair (F: 1152 X -> 8 Y, R: 16 Y -> 2304 X) + TWO outside cyclic shrinking
     * patterns S1 (1152 X -> 576 X + out1, 2 crafts) and S2 (1152 X -> 576 X + out2, 2 crafts) sharing X
     * in the same Tarjan SCC. reservedOutside() returns only the first claim (1152), missing the second (1152),
     * while S1 and S2 have zero seed reservation against F on the real CPU. With X = 3456, S1+S2 drain 2304 X
     * before F, leaving 1152 X < peakX(2304) -> real CPU permanently deadlocks.
     */
    @Test
    void zeroNetPairWithMultipleSameSccCyclicConsumersMustNotReportFalseFeasible() throws Exception {
        var x = fluidKey(FluidRegistry.LAVA, "cx2_x");
        var y = paperKey("cx2", "y");
        var out1 = paperKey("cx2", "out1");
        var out2 = paperKey("cx2", "out2");
        var finished = paperKey("cx2", "finished");

        var net = new CraftingTestNetwork();
        var f = net.addPattern(makeProcessing(List.of(new GenericStack(x, 1152L)), List.of(new GenericStack(y, 8L))), 0);
        var r = net.addPattern(makeProcessing(List.of(new GenericStack(y, 16L)), List.of(new GenericStack(x, 2304L))), 0);
        var asm = net.addPattern(makeShapedAssembler("cx2_asm", finished, false,
            new AEItemKey[]{out1, out2, null, null, null, null, null, null, null},
            Map.of(), null, null), 0);

        // Find S1, S2 whose map slots both precede F so real CPU runs S1 and S2 before F.
        IPatternDetails s1 = null;
        IPatternDetails s2 = null;
        Object2LongOpenHashMap<IPatternDetails> counts = null;
        for (int a = 0; a < 64 && s1 == null; a++) {
            var cand1 = makeProcessing(List.of(new GenericStack(x, 1152L)),
                List.of(new GenericStack(out1, 1L), new GenericStack(x, 576L)));
            for (int b = 0; b < 64; b++) {
                var cand2 = makeProcessing(List.of(new GenericStack(x, 1152L)),
                    List.of(new GenericStack(out2, 1L), new GenericStack(x, 576L)));
                var probe = new Object2LongOpenHashMap<IPatternDetails>();
                probe.put(cand1, 2L);
                probe.put(cand2, 2L);
                probe.put(f, 2L);
                probe.put(r, 1L);
                probe.put(asm, 1L);
                var order = new ObjectArrayList<>(probe.keySet());
                int idxF = order.indexOf(f);
                if (order.indexOf(cand1) < idxF && order.indexOf(cand2) < idxF) {
                    s1 = net.addPattern(cand1, 0);
                    s2 = net.addPattern(cand2, 0);
                    counts = probe;
                    break;
                }
            }
        }
        assertTrue(s1 != null && s2 != null && counts != null, "failed to find map order with S1,S2 before F");

        var used = KeyCounter.checked();
        used.add(x, 3456L); // S1 net -1152, S2 net -1152 -> only 1152 left for F/R (needs peakX=2304)
        var plan = new CraftingPlan(new GenericStack(finished, 1L), 0L, false, false,
            used, KeyCounter.checked(), KeyCounter.checked(), 0L, counts, null, List.of(), null,
            new CraftingAttemptMetrics(), net.calculation(finished, 1L));

        var calc = net.calculation(finished, 1L);
        CraftingReplayProfile.Snapshot snap;
        boolean replayRuns;
        try (var prof = CraftingReplayProfile.open()) {
            replayRuns = runOnWorkerThread(calc, true, () -> CraftingCpuReplay.runs(plan, calc));
            snap = prof.snapshot();
        }

        var cpuResult = driveRealCpu(plan, List.of(s1, s2, f, r, asm));
        System.out.printf("CX2(S1,S2-before-F, X=3456): replayRuns=%s zeroNet=%d dispatchOrderEmpty=%s | realCpu=%s remaining=%d inFlight=%d%n",
            replayRuns, snap.replayZeroNetReductions(), plan.dispatchOrder().isEmpty(),
            cpuResult.outcome(), cpuResult.remainingTasks(), cpuResult.inFlightDeliveries());

        assertEquals(CpuOutcome.PERMANENT_STALL, cpuResult.outcome(),
            "real CPU must stall when S1+S2 drain 2304 X before F in the same SCC");
        assertFalse(replayRuns,
            "CraftingCpuReplay.runs() must NOT return true (false feasible) when same-SCC siblings drain X");
    }

    /**
     * Positive control & recoverable-wait distinction:
     * 1) Isolated 2-pattern SCC with uF=1, uR=1 (2304 X <-> 16 Y) + exact consumer E (2304 X -> outE) + assembler A
     *    with unique seed X=2304: CraftingSeedReservations.protect reserves full a=peakX=2304 from E while F>0,
     *    so E enters recoverable wait during async machine flight and finishes cleanly after F/R complete;
     *    replay accelerates in O(1) without losing soundness.
     * 2) Asymmetric uF=2, uR=1 with sufficient surplus X=3456 (1152 for E + 2304 peakX): both replay acceleration
     *    and real CPU complete cleanly even when E runs before F.
     * 3) Truly missing seed (X=720, Y=15): both replay and real CPU report infeasible/stall.
     */
    @Test
    void isolatedUnitPairAndSurplusSucceedOnRealCpuWhileUnseededFails() throws Exception {
        var x = fluidKey(FluidRegistry.LAVA, "ctrl_x");
        var y = paperKey("ctrl", "y");
        var outE = paperKey("ctrl", "out_e");
        var frame = paperKey("ctrl", "frame");
        var finished = paperKey("ctrl", "finished");

        // 1) Isolated uF=1, uR=1 (2304 <-> 16) + E before F + assembler, unique seed X=2304 -> recoverable wait then complete!
        var net1 = new CraftingTestNetwork();
        var f1 = net1.addPattern(makeProcessing(List.of(new GenericStack(x, 2304L)), List.of(new GenericStack(y, 16L))), 0);
        var r1 = net1.addPattern(makeProcessing(List.of(new GenericStack(y, 16L)), List.of(new GenericStack(x, 2304L))), 0);
        var asm1 = net1.addPattern(makeShapedAssembler("ctrl1_asm", finished, false,
            new AEItemKey[]{outE, frame, null, null, null, null, null, null, null},
            Map.of(), null, null), 0);
        IPatternDetails e1 = null;
        Object2LongOpenHashMap<IPatternDetails> counts1 = null;
        for (int salt = 0; salt < 64; salt++) {
            var candE = makeProcessing(List.of(new GenericStack(x, 2304L)), List.of(new GenericStack(outE, 1L)));
            var probe = new Object2LongOpenHashMap<IPatternDetails>();
            probe.put(candE, 1L);
            probe.put(f1, 20L);
            probe.put(r1, 20L);
            probe.put(asm1, 1L);
            var order = new ObjectArrayList<>(probe.keySet());
            if (order.indexOf(candE) < order.indexOf(f1)) {
                e1 = net1.addPattern(candE, 0);
                counts1 = probe;
                break;
            }
        }
        assertTrue(e1 != null && counts1 != null);
        var used1 = KeyCounter.checked();
        used1.add(x, 2304L);
        used1.add(frame, 1L);
        var plan1 = new CraftingPlan(new GenericStack(finished, 1L), 0L, false, false,
            used1, KeyCounter.checked(), KeyCounter.checked(), 0L, counts1, null, List.of(), null,
            new CraftingAttemptMetrics(), net1.calculation(finished, 1L));
        var calc1 = net1.calculation(finished, 1L);
        CraftingReplayProfile.Snapshot snap1;
        boolean runs1;
        try (var prof = CraftingReplayProfile.open()) {
            runs1 = runOnWorkerThread(calc1, true, () -> CraftingCpuReplay.runs(plan1, calc1));
            snap1 = prof.snapshot();
        }
        var cpu1 = driveRealCpu(plan1, List.of(e1, f1, r1, asm1), 2);
        System.out.printf("CTRL1(isolated u=1,1 E-before-F, X=2304): replayRuns=%s zeroNet=%d passes=%d | realCpu=%s recoveredWaits=%d%n",
            runs1, snap1.replayZeroNetReductions(), snap1.replayPasses(), cpu1.outcome(), cpu1.recoverableWaitTicks());
        assertTrue(runs1);
        assertTrue(snap1.replayZeroNetReductions() >= 1L, "isolated uF=1,uR=1 pair must still accelerate in O(1)");
        assertTrue(snap1.replayPasses() <= 4L);
        assertEquals(CpuOutcome.COMPLETED, cpu1.outcome());
        assertTrue(cpu1.recoverableWaitTicks() > 0, "async in-flight machine cycles must exercise recoverable wait");

        // 2) Asymmetric uF=2, uR=1 with surplus X=3456 (covers E's 1152 + peakX 2304):
        //    asm2 consumes outE + y so CraftingSeedReservations keeps asm2 waiting until all 50 cycles of (f2,r2)
        //    finish (heldY never exceeds r2's 16-claim until r2==0), proving full real-CPU completion even if E runs first.
        var net2 = new CraftingTestNetwork();
        var f2 = net2.addPattern(makeProcessing(List.of(new GenericStack(x, 1152L)), List.of(new GenericStack(y, 8L))), 0);
        var r2 = net2.addPattern(makeProcessing(List.of(new GenericStack(y, 16L)), List.of(new GenericStack(x, 2304L))), 0);
        var e2 = net2.addPattern(makeProcessing(List.of(new GenericStack(x, 1152L)), List.of(new GenericStack(outE, 1L))), 0);
        var asm2 = net2.addPattern(makeShapedAssembler("ctrl2_asm", finished, false,
            new AEItemKey[]{outE, y, null, null, null, null, null, null, null},
            Map.of(), null, null), 0);
        var counts2 = new Object2LongOpenHashMap<IPatternDetails>();
        counts2.put(e2, 1L);
        counts2.put(f2, 101L); // 50 round-trips (100) + 1 tail craft -> net -1152 X, +8 Y (last craft unlocks asm2)
        counts2.put(r2, 50L);
        counts2.put(asm2, 1L);
        var used2 = KeyCounter.checked();
        used2.add(x, 3456L); // 1152 for E + 2304 for (f2, r2)
        var plan2 = new CraftingPlan(new GenericStack(finished, 1L), 0L, false, false,
            used2, KeyCounter.checked(), KeyCounter.checked(), 0L, counts2, null, List.of(), null,
            new CraftingAttemptMetrics(), net2.calculation(finished, 1L));
        var calc2 = net2.calculation(finished, 1L);
        CraftingReplayProfile.Snapshot snap2;
        boolean runs2;
        try (var prof = CraftingReplayProfile.open()) {
            runs2 = runOnWorkerThread(calc2, true, () -> CraftingCpuReplay.runs(plan2, calc2));
            snap2 = prof.snapshot();
        }
        var cpu2 = driveRealCpu(plan2, List.of(e2, f2, r2, asm2));
        System.out.printf("CTRL2(asymmetric u=2,1 with surplus X=3456): replayRuns=%s zeroNet=%d passes=%d | realCpu=%s remaining=%d%n",
            runs2, snap2.replayZeroNetReductions(), snap2.replayPasses(), cpu2.outcome(), cpu2.remainingTasks());
        assertTrue(runs2);
        assertTrue(snap2.replayZeroNetReductions() >= 1L);
        assertEquals(CpuOutcome.COMPLETED, cpu2.outcome());

        // 3) Truly missing seed (X=720, Y=15) -> both replay and real CPU fail immediately
        var used3 = KeyCounter.checked();
        used3.add(x, 720L);
        used3.add(y, 15L);
        used3.add(frame, 1L);
        var plan3 = new CraftingPlan(new GenericStack(finished, 1L), 0L, false, false,
            used3, KeyCounter.checked(), KeyCounter.checked(), 0L, counts1, null, List.of(), null,
            new CraftingAttemptMetrics(), net1.calculation(finished, 1L));
        var calc3 = net1.calculation(finished, 1L);
        boolean runs3 = runOnWorkerThread(calc3, true, () -> CraftingCpuReplay.runs(plan3, calc3));
        var cpu3 = driveRealCpu(plan3, List.of(e1, f1, r1, asm1));
        System.out.printf("CTRL3(unseeded X=720, Y=15): replayRuns=%s | realCpu=%s remaining=%d%n",
            runs3, cpu3.outcome(), cpu3.remainingTasks());
        assertFalse(runs3);
        assertEquals(CpuOutcome.PERMANENT_STALL, cpu3.outcome());
    }

    private enum CpuOutcome {
        COMPLETED,
        PERMANENT_STALL,
        TICK_LIMIT
    }

    private record CpuRunResult(CpuOutcome outcome, long remainingTasks, int inFlightDeliveries, int recoverableWaitTicks) {
    }

    private static CpuRunResult driveRealCpu(CraftingPlan plan, List<IPatternDetails> patterns) {
        return driveRealCpu(plan, patterns, 1);
    }

    /**
     * Drives {@link CraftingCpuTestDriver} with configurable async delivery delay so we cleanly separate
     * recoverable waiting (in-flight machine outputs pending) from permanent deadlock (0 pushed and 0 in-flight).
     */
    private static CpuRunResult driveRealCpu(CraftingPlan plan, List<IPatternDetails> patterns, int deliveryDelayTicks) {
        var cpu = new CraftingCpuTestDriver(plan, CraftingTestNetwork.world());
        plan.usedItems().forEach(cpu::stock);
        record PendingDelivery(int readyTick, List<GenericStack> outputs) {
        }
        var inFlight = new ArrayDeque<PendingDelivery>();
        final int[] currentTick = {0};
        var provider = new ICraftingProvider() {
            @Override
            public List<IPatternDetails> getAvailablePatterns() {
                return patterns;
            }

            @Override
            public boolean pushPattern(IPatternDetails patternDetails, KeyCounter[] inputHolder, int multiplier) {
                var outs = new ObjectArrayList<GenericStack>(patternDetails.getOutputs().size());
                for (var out : patternDetails.getOutputs()) {
                    outs.add(new GenericStack(out.what(), out.amount() * multiplier));
                }
                inFlight.addLast(new PendingDelivery(currentTick[0] + deliveryDelayTicks, outs));
                return true;
            }

            @Override
            public boolean isBusy() {
                return false;
            }
        };

        int recoverableWaits = 0;
        for (int tick = 0; tick < 5_000; tick++) {
            currentTick[0] = tick;
            while (!inFlight.isEmpty() && inFlight.peekFirst().readyTick() <= tick) {
                var batch = inFlight.removeFirst().outputs();
                for (int i = 0, n = batch.size(); i < n; i++) {
                    var stack = batch.get(i);
                    cpu.deliver(stack.what(), stack.amount());
                }
            }
            int pushed = cpu.run(provider, 1);
            if (cpu.remaining() == 0L && inFlight.isEmpty()) {
                return new CpuRunResult(CpuOutcome.COMPLETED, 0L, 0, recoverableWaits);
            }
            if (pushed == 0) {
                if (inFlight.isEmpty()) {
                    return new CpuRunResult(CpuOutcome.PERMANENT_STALL, cpu.remaining(), 0, recoverableWaits);
                }
                recoverableWaits++;
            }
        }
        return new CpuRunResult(CpuOutcome.TICK_LIMIT, cpu.remaining(), inFlight.size(), recoverableWaits);
    }
}
