package ae2.crafting;

import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.crafting.ICraftingPlan;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.crafting.inv.NetworkCraftingSimulationState;
import ae2.crafting.pattern.AECraftingPattern;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import net.minecraft.init.Items;
import net.minecraft.inventory.InventoryCrafting;
import net.minecraft.item.ItemStack;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.World;
import net.minecraftforge.common.crafting.CraftingHelper;
import net.minecraftforge.fml.common.registry.ForgeRegistries;
import net.minecraftforge.oredict.ShapedOreRecipe;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.reflect.Proxy;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static ae2.crafting.CraftingRemainderFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
public class CraftingCallbackBoundaryTest extends CraftingRecipeTestSupport {
    private final Thread tick = Thread.currentThread();
    private final Set<String> calls = new HashSet<>();
    private Runnable onRead = () -> {};
    private Runnable onValidate = () -> {};

    private void check(String name) {
        if (Thread.currentThread() != tick) {
            var trace = new StringBuilder(name).append(" on ").append(Thread.currentThread().getName());
            for (var frame : Thread.currentThread().getStackTrace()) {
                if (frame.getClassName().startsWith("ae2.")) {
                    trace.append("\n  at ").append(frame);
                }
            }
            assertSame(tick, Thread.currentThread(), trace.toString());
        }
        calls.add(name);
    }

    private IAssemblerPattern foreign(AECraftingPattern nativePattern) {
        var original = nativePattern.getInputs()[0];
        var input = (IPatternDetails.IInput) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[]{IPatternDetails.IInput.class}, (proxy, method, args) -> {
                check(method.getName());
                if (method.getName().equals("isValid")) {
                    onValidate.run();
                    return true;
                }
                return method.invoke(original, args);
            });
        return (IAssemblerPattern) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[]{IAssemblerPattern.class}, (proxy, method, args) -> {
                if (method.getName().equals("equals")) return proxy == args[0];
                if (method.getName().equals("hashCode")) return System.identityHashCode(proxy);
                if (method.getName().equals("toString")) return "foreign assembler";
                check(method.getName());
                if (method.getName().equals("getInputs")) {
                    onRead.run();
                    return new IPatternDetails.IInput[]{input};
                }
                return method.invoke(nativePattern, args);
            });
    }

    // Exercise the actual monitor, cancellation and error propagation without running unrelated planner stages.
    @SuppressWarnings("unchecked")
    private static <T> T worker(CraftingCalculation job, boolean pump, Callable<T> action) throws Exception {
        var field = CraftingCalculation.class.getDeclaredField("ACTIVE_CALCULATION");
        field.setAccessible(true);
        var active = (ThreadLocal<CraftingCalculation>) field.get(null);
        var task = new FutureTask<>(() -> {
            active.set(job);
            try {
                return action.call();
            } finally {
                active.remove();
            }
        });
        var thread = new Thread(task, "callback-boundary-worker");
        thread.setDaemon(true);
        thread.start();
        try {
            while (pump && !task.isDone() && job.simulateFor(5000)) {
                if (Thread.interrupted()) throw new InterruptedException();
            }
            return task.get(3, TimeUnit.SECONDS);
        } finally {
            if (!task.isDone()) job.cancel();
            thread.join(1000);
            assertFalse(thread.isAlive());
        }
    }

    private static AECraftingPattern pattern(Fixture f) {
        f.stock(charge(3), 1);
        return f.rule("callback", item(Items.CARROT), false, new Slot[]{exact(charge(3))},
            CraftingRemainderFixtures::remaining).pattern;
    }

    @Test
    void foreignColdAndWarmSelectHandOffBeforeReadingDescriptors() throws Exception {
        var f = new Fixture();
        var sim = new CraftingAssemblerSimulation(foreign(pattern(f)), CraftingTestNetwork.world());
        var job = f.net.calculation(item(Items.CARROT), 1);
        var inv = new NetworkCraftingSimulationState(f.net.stock);
        var cold = worker(job, true, () -> sim.select(inv, false));
        assertNotNull(cold);
        assertTrue(calls.containsAll(List.of("getInputs", "possibleInputs", "getMultiplier", "isValid")), calls.toString());
        calls.clear();
        assertSame(cold, worker(job, true, () -> sim.select(inv, false)));
        assertTrue(calls.containsAll(List.of("getInputs", "possibleInputs", "getMultiplier")));
        assertEquals(1, cold.consumed().get(charge(3)));
    }

    @Test
    void nativeWarmSelectNeedsNoTick() throws Exception {
        var f = new Fixture();
        var sim = new CraftingAssemblerSimulation(pattern(f), CraftingTestNetwork.world());
        var job = f.net.calculation(item(Items.CARROT), 1);
        var inv = new NetworkCraftingSimulationState(f.net.stock);
        var cold = worker(job, true, () -> sim.select(inv, false));
        assertNotNull(cold);
        assertSame(cold, worker(job, false, () -> sim.select(inv, false)));
    }

    @Test
    void callbackFailureAndCancellationReachWorker() throws Exception {
        var f = new Fixture();
        var sim = new CraftingAssemblerSimulation(foreign(pattern(f)), CraftingTestNetwork.world());
        var job = f.net.calculation(item(Items.CARROT), 1);
        var inv = new NetworkCraftingSimulationState(f.net.stock);
        var failure = new IllegalStateException("descriptor");
        onRead = () -> { throw failure; };
        assertSame(failure, assertThrows(ExecutionException.class,
            () -> worker(job, true, () -> sim.select(inv, false))).getCause());
        onRead = job::cancel;
        assertInstanceOf(CancellationException.class, assertThrows(ExecutionException.class,
            () -> worker(job, true, () -> sim.select(inv, false))).getCause());
        assertEquals(1, inv.extract(charge(3), 1, ae2.api.config.Actionable.SIMULATE));
    }

    @Test
    void replayOneTemplateStillValidatesDifferentNbtOnTick() throws Exception {
        var f = new Fixture();
        var nativePattern = pattern(f);
        var pattern = foreign(nativePattern);
        var job = f.net.calculation(item(Items.CARROT), 1);
        var input = pattern.getInputs()[0];
        assertEquals(1, input.possibleInputs().length);
        var stock = KeyCounter.checked();
        stock.add(charge(4), 1);
        var times = new Object2LongOpenHashMap<IPatternDetails>();
        times.put(pattern, 1L);
        var plan = (ICraftingPlan) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[]{ICraftingPlan.class}, (proxy, method, args) -> switch (method.getName()) {
                case "finalOutput" -> new GenericStack(item(Items.CARROT), 1);
                case "patternTimes" -> times;
                case "usedItems" -> stock;
                case "emittedItems", "missingItems" -> KeyCounter.checked();
                default -> throw new AssertionError(method);
            });
        var ctor = CraftingCpuReplay.class.getDeclaredConstructor(CraftingCalculation.class, ICraftingPlan.class, KeyCounter.class);
        ctor.setAccessible(true);
        var candidates = CraftingCpuReplay.class.getDeclaredMethod("candidates", IPatternDetails.IInput.class);
        candidates.setAccessible(true);
        calls.clear();
        var replay = worker(job, true, () -> ctor.newInstance(job, plan, KeyCounter.checked()));
        assertTrue(calls.containsAll(List.of("getInputs", "possibleInputs", "getMultiplier")), calls.toString());
        calls.clear();
        var failure = new IllegalStateException("validation");
        onValidate = () -> { throw failure; };
        var thrown = assertThrows(ExecutionException.class,
            () -> worker(job, true, () -> candidates.invoke(replay, input)));
        assertSame(failure, thrown.getCause().getCause());
        onValidate = () -> {};
        calls.clear();
        var cold = worker(job, true, () -> candidates.invoke(replay, input));
        assertEquals(List.of(new GenericStack(charge(3), 1), new GenericStack(charge(4), 1)), cold);
        assertTrue(calls.contains("isValid"));
        calls.clear();
        assertSame(cold, worker(job, false, () -> candidates.invoke(replay, input)));
        assertTrue(calls.isEmpty());

        // An exact native descriptor is safe even on the first lookup, with no tick pumping.
        times.clear();
        times.put(nativePattern, 1L);
        var exactReplay = worker(job, true, () -> ctor.newInstance(job, plan, KeyCounter.checked()));
        assertEquals(List.of(new GenericStack(charge(3), 1)),
            worker(job, false, () -> candidates.invoke(exactReplay, nativePattern.getInputs()[0])));
    }

    @Test
    void replayRunsForeignSingleTemplateAndFailureDiagnosticsStayOnTick() throws Exception {
        var f = new Fixture();
        var rule = f.rule("callback_runs", item(Items.CARROT), true,
            new Slot[]{variant(charge(3), key -> key.getItem() == Items.PAPER, Items.PAPER)},
            CraftingRemainderFixtures::remaining);
        var originalInput = rule.pattern.getInputs()[0];
        var singleTemplate = new GenericStack[]{originalInput.possibleInputs()[0]};
        var foreignInput = (IPatternDetails.IInput) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[]{IPatternDetails.IInput.class}, (proxy, method, args) -> {
                check(method.getName());
                if (method.getName().equals("possibleInputs")) return singleTemplate;
                if (method.getName().equals("isValid")) return true;
                return method.invoke(originalInput, args);
            });
        var pattern = (IAssemblerPattern) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[]{IAssemblerPattern.class}, (proxy, method, args) -> {
                if (method.getName().equals("equals")) return proxy == args[0];
                if (method.getName().equals("hashCode")) return System.identityHashCode(proxy);
                if (method.getName().equals("toString")) return "foreign single-template assembler";
                check(method.getName());
                if (method.getName().equals("getInputs")) return new IPatternDetails.IInput[]{foreignInput};
                if (method.getName().equals("canSubstitute")) return false;
                return method.invoke(rule.pattern, args);
            });
        assertEquals(1, pattern.getInputs()[0].possibleInputs().length);
        var job = f.net.calculation(item(Items.CARROT), 1);
        var stock = KeyCounter.checked();
        stock.add(charge(4), 1);
        var times = new Object2LongOpenHashMap<IPatternDetails>();
        times.put(pattern, 1L);
        var plan = (ICraftingPlan) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[]{ICraftingPlan.class}, (proxy, method, args) -> switch (method.getName()) {
                case "finalOutput" -> new GenericStack(item(Items.CARROT), 1);
                case "patternTimes" -> times;
                case "usedItems" -> stock;
                case "emittedItems", "missingItems" -> KeyCounter.checked();
                default -> throw new AssertionError(method);
            });
        calls.clear();
        assertTrue(worker(job, true, () -> CraftingCpuReplay.runs(plan, job)));
        assertTrue(calls.containsAll(List.of("getInputs", "possibleInputs", "getMultiplier", "isValid",
            "getOutputs", "canSubstitute", "canSubstituteFluids", "fillCraftingGrid", "assemble",
            "getRemainingItems")), calls.toString());

        // Failure diagnostics on a foreign assembler must also stay off the worker thread.
        var sim = new CraftingAssemblerSimulation(pattern, CraftingTestNetwork.world());
        var empty = new NetworkCraftingSimulationState(KeyCounter.checked());
        calls.clear();
        var failure = worker(job, true, () -> {
            assertNull(sim.select(empty, false));
            return sim.selectionFailure(item(Items.CARROT), 1, "foreign-empty");
        });
        assertNotNull(failure);
        assertTrue(calls.containsAll(List.of("getDefinition", "getPrimaryOutput", "getInputs",
            "possibleInputs", "getMultiplier")), calls.toString());
    }

    @Test
    void fullCalculationWithForeignNonSubstitutingAssemblerStaysOnTick() {
        var f = new Fixture();
        var rule = f.rule("full_calc_fixed", item(Items.CARROT), false,
            new Slot[]{exact(charge(3))}, CraftingRemainderFixtures::remaining);
        var pattern = foreign(rule.pattern);
        var net = new CraftingTestNetwork();
        net.addPattern(pattern, 0);
        net.store(charge(3), 2);
        calls.clear();
        var plan = net.plan(item(Items.CARROT), 2);
        assertTrue(plan.missingItems().isEmpty(), plan.missingItems().toString());
        assertEquals(2L, plan.patternTimes().getLong(pattern));
        assertEquals(2L, plan.usedItems().get(charge(3)));
        assertTrue(calls.containsAll(List.of("getDefinition", "getInputs", "possibleInputs", "getMultiplier",
            "getOutputs", "canSubstitute", "canSubstituteFluids", "fillCraftingGrid", "assemble",
            "getRemainingItems")), calls.toString());
    }

    @Test
    void fullCalculationWithForeignSubstitutingAndClosureAssemblerStaysOnTick() {
        var f = new Fixture();
        var rule = f.rule("full_calc_sub", item(Items.CARROT), true,
            new Slot[]{variant(charge(3), key -> key.getItem() == Items.PAPER, Items.PAPER)},
            CraftingRemainderFixtures::remaining);
        var originalInput = rule.pattern.getInputs()[0];
        var singleTemplate = new GenericStack[]{originalInput.possibleInputs()[0]};
        var foreignInput = (IPatternDetails.IInput) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[]{IPatternDetails.IInput.class}, (proxy, method, args) -> {
                check(method.getName());
                if (method.getName().equals("possibleInputs")) return singleTemplate;
                if (method.getName().equals("isValid")) return true;
                return method.invoke(originalInput, args);
            });
        var pattern = (IAssemblerPattern) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[]{IAssemblerPattern.class}, (proxy, method, args) -> {
                if (method.getName().equals("equals")) return proxy == args[0];
                if (method.getName().equals("hashCode")) return System.identityHashCode(proxy);
                if (method.getName().equals("toString")) return "foreign substituting single-template assembler";
                check(method.getName());
                if (method.getName().equals("getInputs")) return new IPatternDetails.IInput[]{foreignInput};
                return method.invoke(rule.pattern, args);
            });
        var net = new CraftingTestNetwork();
        net.addPattern(pattern, 0);
        // Also provide a craftable fuzzy substitute (charge(5) from apple) to exercise closure + findCraftedStack + tree construction.
        var makeCharge5 = f.rule("make_charge5", charge(5), false,
            new Slot[]{exact(item(Items.APPLE))}, CraftingRemainderFixtures::remaining);
        net.addPattern(makeCharge5.pattern, 0);

        // Case 1: stock has different NBT variant charge(4).
        net.store(charge(4), 1);
        calls.clear();
        var stockPlan = net.plan(item(Items.CARROT), 1);
        assertTrue(stockPlan.missingItems().isEmpty(), stockPlan.missingItems().toString());
        assertEquals(1L, stockPlan.patternTimes().getLong(pattern));
        assertEquals(1L, stockPlan.usedItems().get(charge(4)));
        assertTrue(calls.containsAll(List.of("getInputs", "possibleInputs", "getMultiplier", "isValid",
            "getOutputs", "canSubstitute", "fillCraftingGrid", "assemble")), calls.toString());

        // Case 2: no charge in stock, only apple -> must discover craftable substitute charge(5) via closure & tree.
        net.stock.clear();
        net.store(item(Items.APPLE), 1);
        calls.clear();
        var craftedSubPlan = net.plan(item(Items.CARROT), 1);
        assertTrue(craftedSubPlan.missingItems().isEmpty(), craftedSubPlan.missingItems().toString());
        assertEquals(1L, craftedSubPlan.patternTimes().getLong(pattern));
        assertEquals(1L, craftedSubPlan.usedItems().get(item(Items.APPLE)));
        assertTrue(calls.containsAll(List.of("getDefinition", "getInputs", "possibleInputs", "getMultiplier",
            "isValid", "getOutputs", "canSubstitute", "fillCraftingGrid", "assemble")), calls.toString());
    }

    @Test
    void batchCalculationWithForeignAssemblerStaysOnTick() throws Exception {
        var f = new Fixture();
        var rule = f.rule("batch_calc_fixed", item(Items.CARROT), false,
            new Slot[]{exact(charge(3))}, CraftingRemainderFixtures::remaining);
        var pattern = foreign(rule.pattern);
        var net = new CraftingTestNetwork();
        net.addPattern(pattern, 0);
        net.store(charge(3), 2);
        var target = new GenericStack(item(Items.CARROT), 2);
        var provider = new TemporaryPseudoCraftingProvider(List.of(target), List.of(new GenericStack(item(Items.APPLE), 1)));

        calls.clear();
        var batchPlan = net.planBatch(List.of(target), provider);
        assertTrue(batchPlan.missingItems().isEmpty(), batchPlan.missingItems().toString());
        assertEquals(2L, batchPlan.patternTimes().getLong(pattern));
        assertEquals(2L, batchPlan.usedItems().get(charge(3)));
        assertTrue(calls.containsAll(List.of("getDefinition", "getInputs", "possibleInputs", "getMultiplier",
            "getOutputs", "canSubstitute", "canSubstituteFluids", "fillCraftingGrid", "assemble",
            "getRemainingItems")), calls.toString());

        // BatchCraftingPlan.combine() must also route foreign pattern descriptor reads off the worker thread.
        var subPlan = net.plan(item(Items.CARROT), 2);
        var job = net.calculation(item(Items.CARROT), 2);
        calls.clear();
        var combined = worker(job, true, () -> BatchCraftingPlan.combine(
            new GenericStack(item(Items.APPLE), 1), List.of(subPlan), List.of(provider)));
        assertEquals(2L, combined.patternTimes().getLong(pattern));
        assertTrue(calls.containsAll(List.of("getPrimaryOutput", "getOutputs")), calls.toString());
    }

    public static class OptionalType {}

    public static class OptionalRecipe extends ShapedOreRecipe {
        public int checks;

        public OptionalRecipe(ResourceLocation group, ItemStack out, CraftingHelper.ShapedPrimer primer) {
            super(group, out, primer);
        }

        public OptionalType optional() {
            return null;
        }

        @Override
        public boolean matches(InventoryCrafting inv, World world) {
            checks++;
            return super.matches(inv, world);
        }
    }

    @Test
    void unresolvedMethodSignatureFallsBackToActualGridMatch() throws Exception {
        var name = OptionalRecipe.class.getName();
        var absent = OptionalType.class.getName();
        var loader = new ClassLoader(getClass().getClassLoader()) {
            @Override
            protected Class<?> loadClass(String type, boolean resolve) throws ClassNotFoundException {
                if (type.equals(absent)) throw new ClassNotFoundException(type);
                if (!type.equals(name)) return super.loadClass(type, resolve);
                var loaded = findLoadedClass(type);
                if (loaded != null) return loaded;
                try (var in = getResourceAsStream(type.replace('.', '/') + ".class")) {
                    var bytes = in.readAllBytes();
                    return defineClass(type, bytes, 0, bytes.length);
                } catch (java.io.IOException e) {
                    throw new ClassNotFoundException(type, e);
                }
            }
        };
        var type = loader.loadClass(name);
        assertThrows(NoClassDefFoundError.class, type::getDeclaredMethods);
        var id = new ResourceLocation("ae2_perf_test", "optional_signature");
        var dye = new ItemStack(Items.DYE, 1, 1);
        var out = new ItemStack(Items.CARROT);
        var recipe = (ShapedOreRecipe) type.getConstructor(ResourceLocation.class, ItemStack.class,
            CraftingHelper.ShapedPrimer.class).newInstance(id, out, CraftingHelper.parseShaped("A", 'A', dye));
        recipe.setRegistryName(id);
        ForgeRegistries.RECIPES.register(recipe);
        var slots = new ItemStack[9];
        java.util.Arrays.fill(slots, ItemStack.EMPTY);
        slots[0] = dye;
        var def = new ItemStack(Items.PAPER);
        AECraftingPattern.encode(def, recipe, slots, out, true, false);
        var world = CraftingTestNetwork.world();
        var pattern = new AECraftingPattern(AEItemKey.of(def), world);
        var wrong = AEItemKey.of(new ItemStack(Items.DYE, 1, 15));
        assertTrue(pattern.isInputCandidate(pattern.getInputs()[0], wrong));
        var checks = type.getField("checks");
        int before = checks.getInt(recipe);
        assertFalse(pattern.isItemValid(0, wrong, world));
        assertTrue(checks.getInt(recipe) > before);
    }
}
