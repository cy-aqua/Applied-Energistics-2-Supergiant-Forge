package ae2.crafting;

import ae2.api.config.Actionable;
import ae2.api.stacks.KeyCounter;
import ae2.core.localization.PlayerMessages;
import ae2.crafting.inv.NetworkCraftingSimulationState;
import net.minecraft.init.Items;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

import static ae2.crafting.CraftingRemainderFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class CraftingSearchBudgetTest extends CraftingRecipeTestSupport {
    @Test
    void stockRejectedPrefixesStopAt64WithoutAnyGrid() {
        var f = new Fixture();
        var slots = new Slot[9];
        Arrays.fill(slots, tool());
        var rule = f.rule("prefix", item(Items.CARROT), true, slots, CraftingRemainderFixtures::remaining);
        for (int i = 0; i < 8; i++) f.stock(damage(i), 1);
        var sim = new CraftingAssemblerSimulation(rule.pattern, CraftingTestNetwork.world());
        var stock = new NetworkCraftingSimulationState(f.net.stock);
        for (int limit : new int[]{63, 64, 65}) {
            sim.setStepLimitForTest(limit);
            assertNull(sim.select(stock, false));
            var failure = sim.selectionFailure(rule.output.what(), 1, "prefix");
            assertEquals(PlayerMessages.CraftingGridSearchLimit, failure.getDiagnosticReason());
            assertTrue(failure.getMessage().contains("evaluatedGrids=0"));
            assertTrue(failure.getMessage().contains("searchSteps=" + limit + ","));
        }
        var job = f.net.calculation(rule.output.what(), 1);
        var owned = job.assemblerSimulation(rule.pattern);
        owned.setStepLimitForTest(64);
        assertThrows(CraftingCalculationFailure.class, () -> owned.select(stock, false));
        for (int i = 0; i < 8; i++) assertEquals(1, stock.extract(damage(i), 1, Actionable.SIMULATE));
    }

    @Test
    void declaredWinnerDoesNotSurviveExhaustionInExpandedSearchOrPopulateEitherMode() {
        var f = new Fixture();
        var calls = new AtomicInteger();
        var rule = f.jointRule("tentative", item(Items.CARROT), new Slot[]{tool(), tool(), tool(), tool()},
            grid -> { calls.incrementAndGet(); return true; }, CraftingRemainderFixtures::remaining);
        for (int i = 0; i < 17; i++) f.stock(damage(i), 4);
        var stock = new NetworkCraftingSimulationState(f.net.stock);
        var sim = new CraftingAssemblerSimulation(rule.pattern, CraftingTestNetwork.world());
        sim.setStepLimitForTest(24);
        for (boolean missing : new boolean[]{true, false, true}) {
            calls.set(0);
            assertNull(sim.select(stock, missing));
            assertTrue(calls.get() > 0);
            var failure = sim.selectionFailure(rule.output.what(), 1, "expanded");
            assertEquals(PlayerMessages.CraftingGridSearchLimit, failure.getDiagnosticReason());
            assertTrue(failure.getMessage().contains("searchSteps=24,"));
        }
    }

    @Test
    void cancellationIsPolledAtStep64EvenWithAnEarlyWinner() {
        var f = new Fixture();
        var calls = new AtomicInteger();
        var owner = new CraftingCalculation[1];
        var rule = f.jointRule("cancel", item(Items.CARROT), new Slot[]{tool()}, grid -> {
            if (owner[0] != null && calls.incrementAndGet() == 1) owner[0].cancel();
            return true;
        }, CraftingRemainderFixtures::remaining);
        for (int i = 0; i < 32; i++) f.stock(damage(i), 1);
        var stock = new NetworkCraftingSimulationState(f.net.stock);
        owner[0] = f.net.calculation(rule.output.what(), 1);
        var sim = owner[0].assemblerSimulation(rule.pattern);
        assertThrows(CancellationException.class, () -> sim.select(stock, false));
        // ResumableGridSearch polls cancellation both every 64 steps and immediately after each callback.
        assertEquals(1, calls.get());
    }

    @Test
    void dispatchChecksAfterSlowFinalCallbackBeforeExtractionAndRetriesNextTick() {
        var f = new Fixture();
        var slow = new boolean[1];
        var rule = f.jointRule("dispatch", item(Items.CARROT), new Slot[]{tool()}, grid -> {
            if (slow[0]) {
                long end = System.nanoTime() + 20_000_000;
                while (System.nanoTime() < end) Thread.onSpinWait();
                slow[0] = false;
            }
            return true;
        }, CraftingRemainderFixtures::remaining);
        f.stock(damage(0), 1);
        var stock = new NetworkCraftingSimulationState(f.net.stock);
        var out = new KeyCounter();
        var returns = new KeyCounter();
        java.util.function.IntSupplier push = () -> CraftingAssemblerSimulation.extractInputs(rule.pattern, stock,
            CraftingTestNetwork.world(), out, returns, 1) == null ? 0 : 1;
        slow[0] = true;
        assertEquals(0, CraftingAssemblerSimulation.duringDispatch(System.nanoTime() + 10_000_000, push));
        assertFalse(slow[0]);
        assertEquals(1, stock.extract(damage(0), 1, Actionable.SIMULATE));
        assertTrue(out.isEmpty() && returns.isEmpty());
        assertThrows(IllegalStateException.class, () -> CraftingAssemblerSimulation.duringDispatch(
            System.nanoTime() - 1, () -> { throw new IllegalStateException(); }));
        assertEquals(1, CraftingAssemblerSimulation.duringDispatch(System.nanoTime() + 500_000_000, push));
        assertEquals(0, stock.extract(damage(0), 1, Actionable.SIMULATE));
        assertEquals(1, out.get(rule.output.what()));
    }
}
