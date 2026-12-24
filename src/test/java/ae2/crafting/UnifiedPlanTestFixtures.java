package ae2.crafting;

import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.crafting.ICraftingPlan;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.crafting.pattern.AECraftingPattern;
import ae2.crafting.pattern.AEProcessingPattern;
import net.minecraft.init.Items;
import net.minecraft.inventory.InventoryCrafting;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.Ingredient;
import net.minecraft.item.crafting.ShapedRecipes;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.NonNullList;
import net.minecraft.world.World;
import net.minecraftforge.fml.common.registry.ForgeRegistries;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Predicate;

import static ae2.crafting.CraftingPlanningTestSupport.amounts;
import static ae2.crafting.CraftingRemainderFixtures.Fixture;
import static ae2.crafting.CraftingRemainderFixtures.Rule;
import static ae2.crafting.CraftingRemainderFixtures.Slot;
import static ae2.crafting.CraftingRemainderFixtures.at;
import static ae2.crafting.CraftingRemainderFixtures.charge;
import static ae2.crafting.CraftingRemainderFixtures.damage;
import static ae2.crafting.CraftingRemainderFixtures.exact;
import static ae2.crafting.CraftingRemainderFixtures.item;
import static ae2.crafting.CraftingRemainderFixtures.remaining;
import static ae2.crafting.CraftingRemainderFixtures.tool;
import static ae2.crafting.CraftingRemainderFixtures.variant;
import static ae2.crafting.CraftingTestNetwork.key;
import static ae2.crafting.CraftingTestNetwork.of;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reusable structured scenario fixtures and small-scale exhaustive semantic oracle for unified planning,
 * transition classification, version-token validation, and conservation checks.
 */
final class UnifiedPlanTestFixtures {
    private static final AtomicInteger RECIPE_IDS = new AtomicInteger();
    private static final AtomicInteger DEFINITION_IDS = new AtomicInteger();

    private UnifiedPlanTestFixtures() {
    }

    static AEItemKey paperVariant(String kind, String variant) {
        var stack = new ItemStack(Items.PAPER);
        var tag = new NBTTagCompound();
        tag.setString("unified_kind", kind);
        tag.setString("unified_variant", variant);
        stack.setTagCompound(tag);
        return AEItemKey.of(stack);
    }

    private static Ingredient exactNbtIngredient(AEItemKey... allowed) {
        var stacks = new ItemStack[allowed.length];
        for (int i = 0; i < allowed.length; i++) {
            stacks[i] = allowed[i].toStack();
        }
        return new Ingredient(stacks) {
            @Override
            public boolean apply(@Nullable ItemStack input) {
                if (input == null || input.isEmpty()) {
                    return false;
                }
                var actual = AEItemKey.of(input);
                for (int i = 0; i < allowed.length; i++) {
                    if (allowed[i].equals(actual)) {
                        return true;
                    }
                }
                return false;
            }
        };
    }

    static AEProcessingPattern processingPattern(List<GenericStack> inputs, List<GenericStack> outputs) {
        var def = new ItemStack(Items.PAPER);
        var marker = new NBTTagCompound();
        marker.setInteger("unified_proc_def", DEFINITION_IDS.incrementAndGet());
        def.setTagCompound(marker);
        AEProcessingPattern.encode(def, inputs, outputs);
        return new AEProcessingPattern(AEItemKey.of(def));
    }

    static AECraftingPattern shapedAssemblerPattern(String name,
                                                    AEItemKey output,
                                                    int outputCount,
                                                    boolean canSubstitute,
                                                    boolean canSubstituteFluids,
                                                    ItemStack[] encodedSlots,
                                                    NonNullList<Ingredient> ingredients,
                                                    @Nullable Predicate<InventoryCrafting> matcher,
                                                    @Nullable Function<InventoryCrafting, NonNullList<ItemStack>> remainders) {
        ShapedRecipes recipe;
        if (matcher == null && remainders == null) {
            recipe = new ShapedRecipes("", 3, 3, ingredients, output.toStack(outputCount));
        } else {
            recipe = new ShapedRecipes("", 3, 3, ingredients, output.toStack(outputCount)) {
                @Override
                public boolean matches(InventoryCrafting grid, World world) {
                    if (matcher != null) {
                        return matcher.test(grid);
                    }
                    return super.matches(grid, world);
                }

                @Override
                public NonNullList<ItemStack> getRemainingItems(InventoryCrafting grid) {
                    if (remainders != null) {
                        return remainders.apply(grid);
                    }
                    return super.getRemainingItems(grid);
                }
            };
        }
        recipe.setRegistryName("ae2_unified_test", name + "_" + RECIPE_IDS.incrementAndGet());
        ForgeRegistries.RECIPES.register(recipe);
        var def = new ItemStack(Items.PAPER);
        var marker = new NBTTagCompound();
        marker.setInteger("unified_craft_def", DEFINITION_IDS.incrementAndGet());
        def.setTagCompound(marker);
        AECraftingPattern.encode(def, recipe, encodedSlots, output.toStack(outputCount),
            canSubstitute, canSubstituteFluids);
        return new AECraftingPattern(AEItemKey.of(def), CraftingTestNetwork.world());
    }

    static IAssemblerPattern foreignAssemblerProxy(AECraftingPattern delegate,
                                                   Thread expectedTickThread,
                                                   Set<String> recordedCalls) {
        var rawInputs = delegate.getInputs();
        var wrappedInputs = new IPatternDetails.IInput[rawInputs.length];
        for (int i = 0; i < rawInputs.length; i++) {
            var original = rawInputs[i];
            wrappedInputs[i] = (IPatternDetails.IInput) Proxy.newProxyInstance(
                UnifiedPlanTestFixtures.class.getClassLoader(),
                new Class<?>[]{IPatternDetails.IInput.class},
                (proxy, method, args) -> {
                    assertTickThread(expectedTickThread, method.getName(), recordedCalls);
                    return method.invoke(original, args);
                });
        }
        return (IAssemblerPattern) Proxy.newProxyInstance(
            UnifiedPlanTestFixtures.class.getClassLoader(),
            new Class<?>[]{IAssemblerPattern.class},
            (proxy, method, args) -> {
                String name = method.getName();
                if (name.equals("equals")) {
                    return proxy == args[0];
                }
                if (name.equals("hashCode")) {
                    return System.identityHashCode(proxy);
                }
                if (name.equals("toString")) {
                    return "foreign-assembler-proxy";
                }
                assertTickThread(expectedTickThread, name, recordedCalls);
                if (name.equals("getInputs")) {
                    return wrappedInputs;
                }
                return method.invoke(delegate, args);
            });
    }

    private static void assertTickThread(Thread expectedTickThread, String methodName, Set<String> recordedCalls) {
        if (Thread.currentThread() != expectedTickThread) {
            var details = new StringBuilder(methodName).append(" called on worker thread ")
                .append(Thread.currentThread().getName());
            for (var frame : Thread.currentThread().getStackTrace()) {
                if (frame.getClassName().startsWith("ae2.")) {
                    details.append("\n  at ").append(frame);
                }
            }
            assertSame(expectedTickThread, Thread.currentThread(), details.toString());
        }
        recordedCalls.add(methodName);
    }

    @SuppressWarnings("unchecked")
    static <T> T runOnWorkerThread(CraftingCalculation job, boolean pumpMainThread, Callable<T> action) throws Exception {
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
        var thread = new Thread(task, "unified-plan-worker");
        thread.setDaemon(true);
        thread.start();
        try {
            while (pumpMainThread && !task.isDone() && job.simulateFor(5000)) {
                if (Thread.interrupted()) {
                    throw new InterruptedException();
                }
            }
            return task.get(5, TimeUnit.SECONDS);
        } finally {
            if (!task.isDone()) {
                job.cancel();
            }
            thread.join(2000);
            assertFalse(thread.isAlive(), "worker thread failed to stop");
        }
    }

    /**
     * Shared raw material with multiple competing consumers, multi-producer branching,
     * and chlorine-style dual substitution inputs.
     */
    record SharedChlorineScenario(CraftingTestNetwork net,
                                  CraftingTestNetwork.TestPattern chlorinePrimaryProducer,
                                  CraftingTestNetwork.TestPattern chlorineBackupProducer,
                                  CraftingTestNetwork.TestPattern pvcPattern,
                                  CraftingTestNetwork.TestPattern epichlorPattern,
                                  CraftingTestNetwork.TestPattern polymerPattern,
                                  List<IPatternDetails> allPatterns) {
    }

    static SharedChlorineScenario sharedResourceAndChlorineSubstitution() {
        var net = new CraftingTestNetwork();
        var clPrimary = net.pattern("cl_electrolysis", 10, of("brine", 2), of("chlorine_a", 1));
        var clBackup = net.pattern("cl_salt_crack", 5, of("rock_salt", 1), of("chlorine_b", 1));
        var pvc = net.pattern("make_pvc", 0, of("brine", 1, "chlorine_a|chlorine_b", 1), of("pvc", 1));
        var epichlor = net.pattern("make_epichlor", 0, of("chlorine_a|chlorine_b", 1, "catalyst_a|catalyst_b", 1),
            of("epichlor", 1));
        var polymer = net.pattern("make_polymer", 0, of("pvc", 1, "epichlor", 1), of("polymer", 1));
        return new SharedChlorineScenario(
            net,
            clPrimary,
            clBackup,
            pvc,
            epichlor,
            polymer,
            List.of(clPrimary, clBackup, pvc, epichlor, polymer));
    }

    /**
     * Auto-maintenance hatch topology:
     * - Multiple intermediates share {@link Items#PAPER} as their {@code primaryKey} with distinct NBT tags.
     * - Same-tier ore-dict self-containment: {@code circuitHv} accepts {@code circuitHvMain}, its own upstream
     *   intermediate {@code circuitHvUpstream}, and sibling {@code circuitHvAlt}.
     * - Toggleable {@code canSubstitute} on the hatch crafting pattern plus distractor paper NBT stock.
     */
    record AutoMaintenanceHatchScenario(CraftingTestNetwork net,
                                        AEItemKey steel,
                                        AEItemKey copper,
                                        AEItemKey silicon,
                                        AEItemKey tin,
                                        AEItemKey lead,
                                        AEItemKey solder,
                                        AEItemKey circuitHvUpstream,
                                        AEItemKey circuitHvMain,
                                        AEItemKey circuitHvAlt,
                                        AEItemKey hvCasing,
                                        AEItemKey hvRobotArm,
                                        AEItemKey hvSensor,
                                        AEItemKey autoMaintenanceHatch,
                                        AEProcessingPattern solderPattern,
                                        AEProcessingPattern circuitHvUpstreamPattern,
                                        AEProcessingPattern circuitHvMainPattern,
                                        AEProcessingPattern casingPattern,
                                        AEProcessingPattern robotArmPattern,
                                        AEProcessingPattern sensorPattern,
                                        AECraftingPattern hatchPattern) {
        void storeDistractorPaperVariants(int count) {
            for (int i = 0; i < count; i++) {
                net.store(paperVariant("distractor", "item_" + i), 32L + i);
            }
        }

        void storeRawMaterialsForScale(long scale) {
            net.store(steel, scale * 10L);
            net.store(copper, scale * 6L);
            net.store(silicon, scale * 6L);
            net.store(tin, scale * 2L);
            net.store(lead, scale * 2L);
        }
    }

    static AutoMaintenanceHatchScenario autoMaintenanceHatch(boolean canSubstitute, int distractorPaperVariants) {
        var net = new CraftingTestNetwork();
        var steel = AEItemKey.of(Items.IRON_INGOT);
        var copper = AEItemKey.of(Items.GOLD_INGOT);
        var silicon = AEItemKey.of(Items.QUARTZ);
        var tin = AEItemKey.of(Items.CLAY_BALL);
        var lead = AEItemKey.of(Items.FLINT);

        // Shared Items.PAPER primaryKey with distinct NBT variants (including circuitHv self-containment)
        var solder = paperVariant("alloy", "solder");
        var circuitHvUpstream = paperVariant("circuit_hv", "upstream_processor");
        var circuitHvMain = paperVariant("circuit_hv", "main_assembly");
        var circuitHvAlt = paperVariant("circuit_hv", "alt_assembly");
        var hvCasing = paperVariant("hull", "hv_casing");
        var hvRobotArm = paperVariant("component", "hv_robot_arm");
        var hvSensor = paperVariant("component", "hv_sensor");
        var hatch = paperVariant("hatch", "auto_maintenance");

        var solderPattern = net.addPattern(processingPattern(
            List.of(new GenericStack(tin, 1), new GenericStack(lead, 1)),
            List.of(new GenericStack(solder, 2))), 0);
        var circuitUpstreamPattern = net.addPattern(processingPattern(
            List.of(new GenericStack(silicon, 2), new GenericStack(copper, 1)),
            List.of(new GenericStack(circuitHvUpstream, 1))), 0);
        // Same-tier ore-dict self-containment: circuitHvMain is crafted from circuitHvUpstream + solder
        var circuitMainPattern = net.addPattern(processingPattern(
            List.of(new GenericStack(circuitHvUpstream, 1), new GenericStack(solder, 1)),
            List.of(new GenericStack(circuitHvMain, 1))), 0);
        var casingPattern = net.addPattern(processingPattern(
            List.of(new GenericStack(steel, 4)),
            List.of(new GenericStack(hvCasing, 1))), 0);
        var armPattern = net.addPattern(processingPattern(
            List.of(new GenericStack(steel, 2), new GenericStack(copper, 2)),
            List.of(new GenericStack(hvRobotArm, 1))), 0);
        var sensorPattern = net.addPattern(processingPattern(
            List.of(new GenericStack(steel, 1), new GenericStack(silicon, 1)),
            List.of(new GenericStack(hvSensor, 1))), 0);

        var encodedSlots = new ItemStack[9];
        Arrays.fill(encodedSlots, ItemStack.EMPTY);
        encodedSlots[0] = circuitHvMain.toStack();
        encodedSlots[1] = hvCasing.toStack();
        encodedSlots[2] = hvRobotArm.toStack();
        encodedSlots[4] = hvSensor.toStack();

        var ingredients = NonNullList.withSize(9, Ingredient.EMPTY);
        ingredients.set(0, exactNbtIngredient(circuitHvMain, circuitHvUpstream, circuitHvAlt));
        ingredients.set(1, exactNbtIngredient(hvCasing));
        ingredients.set(2, exactNbtIngredient(hvRobotArm));
        ingredients.set(4, exactNbtIngredient(hvSensor));

        var hatchPattern = net.addPattern(shapedAssemblerPattern(
            "auto_maint_" + (canSubstitute ? "sub" : "exact"),
            hatch,
            1,
            canSubstitute,
            false,
            encodedSlots,
            ingredients,
            null,
            null), 0);

        var scenario = new AutoMaintenanceHatchScenario(
            net,
            steel,
            copper,
            silicon,
            tin,
            lead,
            solder,
            circuitHvUpstream,
            circuitHvMain,
            circuitHvAlt,
            hvCasing,
            hvRobotArm,
            hvSensor,
            hatch,
            solderPattern,
            circuitUpstreamPattern,
            circuitMainPattern,
            casingPattern,
            armPattern,
            sensorPattern,
            hatchPattern);
        scenario.storeDistractorPaperVariants(distractorPaperVariants);
        return scenario;
    }

    /**
     * Small cyclic SCC ({@code loop_a <-> loop_b}) with input substitution ({@code flux_a|flux_b})
     * and net-positive self-amplification requiring a bootstrap seed.
     */
    record CyclicSccSeedScenario(CraftingTestNetwork net,
                                 CraftingTestNetwork.TestPattern step1,
                                 CraftingTestNetwork.TestPattern step2,
                                 CraftingTestNetwork.TestPattern consume,
                                 List<IPatternDetails> allPatterns) {
    }

    static CyclicSccSeedScenario cyclicSccWithSubstitution() {
        var net = new CraftingTestNetwork();
        var step1 = net.pattern("scc_step1", 0, of("loop_a", 1, "flux_a|flux_b", 1), of("loop_b", 1));
        var step2 = net.pattern("scc_step2", 0, of("loop_b", 1, "fuel", 1), of("loop_a", 2));
        var consume = net.pattern("scc_consume", 0, of("loop_a", 1), of("scc_product", 1));
        return new CyclicSccSeedScenario(net, step1, step2, consume, List.of(step1, step2, consume));
    }

    /**
     * Whole-grid fixture combining durable tool wear, container return, and dynamic NBT charge decay.
     */
    record ToolContainerDynamicNbtScenario(Fixture fixture,
                                           AEItemKey ingot,
                                           AEItemKey plate,
                                           AEItemKey filledCanister,
                                           AEItemKey emptyCanister,
                                           AEItemKey reagent,
                                           AEItemKey core,
                                           AEItemKey device,
                                           Rule hammerPlate,
                                           Rule extractReagent,
                                           Rule energizeCore,
                                           Rule assembleDevice) {
    }

    static ToolContainerDynamicNbtScenario toolContainerAndDynamicNbt() {
        var fixture = new Fixture();
        var ingot = item(Items.IRON_INGOT);
        var plate = item(Items.GOLD_INGOT);
        var filledCanister = item(Items.SLIME_BALL);
        var emptyCanister = item(Items.GLASS_BOTTLE);
        var reagent = item(Items.SUGAR);
        var core = item(Items.REDSTONE);
        var device = item(Items.EMERALD);

        // Durable tool: damage 0 -> 1 -> 2 -> breaks on 3rd use
        var hammerPlate = fixture.rule("hammer_plate", plate, true,
            new Slot[]{tool(), exact(ingot)},
            grid -> {
                var toolStack = grid.getStackInSlot(0);
                int nextDamage = toolStack.getItemDamage() + 1;
                return nextDamage >= 3 ? remaining(grid) : at(grid, 0, damage(nextDamage));
            });

        // Container return: filled canister -> empty canister
        var extractReagent = fixture.rule("extract_reagent", reagent, false,
            new Slot[]{exact(filledCanister)},
            grid -> at(grid, 0, emptyCanister));

        // Dynamic NBT mutation: charge(n) -> charge(n - 1) while n > 1, else consumed
        var chargeSlot = variant(charge(2), key -> {
            if (key.getItem() != Items.PAPER) {
                return false;
            }
            var tag = key.getReadOnlyStack().getTagCompound();
            return tag != null && "charge_cell".equals(tag.getString("tool")) && tag.getInteger("charge") > 0;
        }, Items.PAPER);
        var energizeCore = fixture.rule("energize_core", core, true,
            new Slot[]{chargeSlot, exact(ingot)},
            grid -> {
                var cell = grid.getStackInSlot(0);
                int currentCharge = cell.hasTagCompound() ? cell.getTagCompound().getInteger("charge") : 0;
                return currentCharge > 1 ? at(grid, 0, charge(currentCharge - 1)) : remaining(grid);
            });

        // Final assembly consuming all three intermediates
        var assembleDevice = fixture.rule("assemble_device", device, false,
            new Slot[]{exact(plate), exact(reagent), exact(core)},
            CraftingRemainderFixtures::remaining);

        return new ToolContainerDynamicNbtScenario(
            fixture,
            ingot,
            plate,
            filledCanister,
            emptyCanister,
            reagent,
            core,
            device,
            hammerPlate,
            extractReagent,
            energizeCore,
            assembleDevice);
    }

    /**
     * Independent small-scale BFS semantic oracle over pattern transitions.
     * Never uses AE2's planner, replay engine, or reservation logic.
     */
    static final class ExhaustiveOracle {
        private ExhaustiveOracle() {
        }

        static boolean isReachable(Map<AEKey, Long> initialStock,
                                   List<IPatternDetails> patterns,
                                   AEKey target,
                                   long requested,
                                   int maxDepth,
                                   int maxStates) {
            var startStock = normalizePositive(initialStock);
            var queue = new ArrayDeque<ReachState>();
            var visited = new HashSet<Map<AEKey, Long>>();
            queue.addLast(new ReachState(startStock, 0));

            while (!queue.isEmpty()) {
                var current = queue.removeFirst();
                if (!visited.add(current.inventory)) {
                    continue;
                }
                assertTrue(visited.size() <= maxStates,
                    "exhaustive oracle exceeded state budget " + maxStates);
                if (current.inventory.getOrDefault(target, 0L) >= requested) {
                    return true;
                }
                if (current.depth >= maxDepth) {
                    continue;
                }
                for (int pIdx = 0, pSize = patterns.size(); pIdx < pSize; pIdx++) {
                    var pattern = patterns.get(pIdx);
                    var inputs = pattern.getInputs();
                    var nextStates = new ArrayList<Map<AEKey, Long>>();
                    expandOneCraft(pattern, inputs, 0, new HashMap<>(current.inventory),
                        new HashMap<>(), new HashMap<>(), nextStates);
                    for (int nIdx = 0, nSize = nextStates.size(); nIdx < nSize; nIdx++) {
                        queue.addLast(new ReachState(nextStates.get(nIdx), current.depth + 1));
                    }
                }
            }
            return false;
        }

        /**
         * Verifies that a concrete plan can be executed step-by-step from supplied materials,
         * keeping every intermediate inventory non-negative, conserving all materials without
         * loss or duplication, and matching {@link CraftingTestNetwork#replay(ICraftingPlan)}.
         */
        static void assertPlanExecutableAndConserved(ICraftingPlan plan,
                                                     Map<AEKey, Long> initialStock,
                                                     int maxStates) {
            assertFalse(plan.simulation(), "expected executable non-simulation plan");
            assertTrue(plan.missingItems().isEmpty(), "expected no missing items");
            for (var entry : amounts(plan.usedItems()).entrySet()) {
                long available = initialStock.getOrDefault(entry.getKey(), 0L);
                assertTrue(entry.getValue() <= available,
                    "plan used more than stock for " + entry.getKey() + ": used=" + entry.getValue()
                        + ", stock=" + available);
            }

            assertNull(CraftingTestNetwork.replay(plan), "CraftingTestNetwork.replay rejected plan");

            var supplied = new KeyCounter();
            supplied.addAll(plan.usedItems());
            supplied.addAll(plan.emittedItems());
            supplied.addAll(plan.missingItems());
            var startStock = normalizePositive(amounts(supplied));

            var orderedPatterns = new ArrayList<IPatternDetails>();
            var initialPending = new ArrayList<Long>();
            for (var entry : plan.patternTimes().object2LongEntrySet()) {
                if (entry.getLongValue() > 0L) {
                    orderedPatterns.add(entry.getKey());
                    initialPending.add(entry.getLongValue());
                }
            }

            var queue = new ArrayDeque<PlanExecState>();
            var visited = new HashSet<PlanExecSignature>();
            queue.addLast(new PlanExecState(
                startStock,
                List.copyOf(initialPending),
                Map.of(),
                Map.of(),
                Map.of()));

            while (!queue.isEmpty()) {
                var state = queue.removeFirst();
                var sig = new PlanExecSignature(state.inventory, state.pending);
                if (!visited.add(sig)) {
                    continue;
                }
                assertTrue(visited.size() <= maxStates,
                    "plan execution oracle exceeded state budget " + maxStates);

                assertAllNonNegative(state.inventory);
                assertConservation(startStock, state.inventory, state.totalConsumed,
                    state.totalProduced, state.totalRemainders);

                if (allZero(state.pending)) {
                    long producedFinal = state.inventory.getOrDefault(plan.finalOutput().what(), 0L);
                    if (producedFinal >= plan.finalOutput().amount()) {
                        return;
                    }
                    continue;
                }

                for (int i = 0, size = orderedPatterns.size(); i < size; i++) {
                    long left = state.pending.get(i);
                    if (left <= 0L) {
                        continue;
                    }
                    var pattern = orderedPatterns.get(i);
                    var transitions = new ArrayList<StepOutcome>();
                    expandOneCraftWithLedger(pattern, pattern.getInputs(), 0,
                        new HashMap<>(state.inventory), new HashMap<>(), new HashMap<>(), transitions);
                    for (int t = 0, tSize = transitions.size(); t < tSize; t++) {
                        var outcome = transitions.get(t);
                        var nextPending = new ArrayList<>(state.pending);
                        nextPending.set(i, left - 1L);
                        queue.addLast(new PlanExecState(
                            outcome.nextInventory,
                            List.copyOf(nextPending),
                            mergeCounts(state.totalConsumed, outcome.consumed),
                            mergeCounts(state.totalProduced, outcome.produced),
                            mergeCounts(state.totalRemainders, outcome.remainders)));
                    }
                }
            }
            throw new AssertionError("no valid non-negative conserved execution sequence found for plan: "
                + plan.patternTimes());
        }

        private static void expandOneCraft(IPatternDetails pattern,
                                           IPatternDetails.IInput[] inputs,
                                           int slotIndex,
                                           Map<AEKey, Long> workingInventory,
                                           Map<AEKey, Long> taken,
                                           Map<AEKey, Long> remainders,
                                           List<Map<AEKey, Long>> out) {
            if (slotIndex == inputs.length) {
                var next = new HashMap<>(workingInventory);
                for (var rem : remainders.entrySet()) {
                    adjust(next, rem.getKey(), rem.getValue());
                }
                for (var produced : pattern.getOutputs()) {
                    adjust(next, produced.what(), produced.amount());
                }
                out.add(Map.copyOf(next));
                return;
            }
            var input = inputs[slotIndex];
            long multiplier = input.getMultiplier();
            var possible = input.possibleInputs();
            for (int i = 0; i < possible.length; i++) {
                var option = possible[i];
                long needed = option.amount() * multiplier;
                long available = workingInventory.getOrDefault(option.what(), 0L);
                if (available < needed) {
                    continue;
                }
                adjust(workingInventory, option.what(), -needed);
                adjust(taken, option.what(), needed);
                var remainingKey = input.getRemainingKey(option.what());
                if (remainingKey != null) {
                    adjust(remainders, remainingKey, multiplier);
                }
                expandOneCraft(pattern, inputs, slotIndex + 1, workingInventory, taken, remainders, out);
                if (remainingKey != null) {
                    adjust(remainders, remainingKey, -multiplier);
                }
                adjust(taken, option.what(), -needed);
                adjust(workingInventory, option.what(), needed);
            }
        }

        private static void expandOneCraftWithLedger(IPatternDetails pattern,
                                                     IPatternDetails.IInput[] inputs,
                                                     int slotIndex,
                                                     Map<AEKey, Long> workingInventory,
                                                     Map<AEKey, Long> taken,
                                                     Map<AEKey, Long> remainders,
                                                     List<StepOutcome> out) {
            if (slotIndex == inputs.length) {
                var next = new HashMap<>(workingInventory);
                var produced = new HashMap<AEKey, Long>();
                for (var rem : remainders.entrySet()) {
                    adjust(next, rem.getKey(), rem.getValue());
                }
                for (var output : pattern.getOutputs()) {
                    adjust(next, output.what(), output.amount());
                    adjust(produced, output.what(), output.amount());
                }
                out.add(new StepOutcome(
                    Map.copyOf(next),
                    Map.copyOf(taken),
                    Map.copyOf(produced),
                    Map.copyOf(remainders)));
                return;
            }
            var input = inputs[slotIndex];
            long multiplier = input.getMultiplier();
            var possible = input.possibleInputs();
            for (int i = 0; i < possible.length; i++) {
                var option = possible[i];
                long needed = option.amount() * multiplier;
                long available = workingInventory.getOrDefault(option.what(), 0L);
                if (available < needed) {
                    continue;
                }
                adjust(workingInventory, option.what(), -needed);
                adjust(taken, option.what(), needed);
                var remainingKey = input.getRemainingKey(option.what());
                if (remainingKey != null) {
                    adjust(remainders, remainingKey, multiplier);
                }
                expandOneCraftWithLedger(pattern, inputs, slotIndex + 1, workingInventory, taken, remainders, out);
                if (remainingKey != null) {
                    adjust(remainders, remainingKey, -multiplier);
                }
                adjust(taken, option.what(), -needed);
                adjust(workingInventory, option.what(), needed);
            }
        }

        private static void assertAllNonNegative(Map<AEKey, Long> inventory) {
            for (var entry : inventory.entrySet()) {
                assertTrue(entry.getValue() >= 0L,
                    "negative intermediate stock for " + entry.getKey() + ": " + entry.getValue());
            }
        }

        private static void assertConservation(Map<AEKey, Long> start,
                                               Map<AEKey, Long> current,
                                               Map<AEKey, Long> consumed,
                                               Map<AEKey, Long> produced,
                                               Map<AEKey, Long> remainders) {
            var allKeys = new HashSet<AEKey>();
            allKeys.addAll(start.keySet());
            allKeys.addAll(current.keySet());
            allKeys.addAll(consumed.keySet());
            allKeys.addAll(produced.keySet());
            allKeys.addAll(remainders.keySet());
            for (var key : allKeys) {
                long lhs = current.getOrDefault(key, 0L) + consumed.getOrDefault(key, 0L);
                long rhs = start.getOrDefault(key, 0L) + produced.getOrDefault(key, 0L)
                    + remainders.getOrDefault(key, 0L);
                assertEquals(rhs, lhs, "material conservation violated for " + key);
            }
        }

        private static boolean allZero(List<Long> values) {
            for (int i = 0, size = values.size(); i < size; i++) {
                if (values.get(i) != 0L) {
                    return false;
                }
            }
            return true;
        }

        private static Map<AEKey, Long> normalizePositive(Map<AEKey, Long> source) {
            var copy = new HashMap<AEKey, Long>();
            for (var entry : source.entrySet()) {
                if (entry.getValue() > 0L) {
                    copy.put(entry.getKey(), entry.getValue());
                }
            }
            return Map.copyOf(copy);
        }

        private static Map<AEKey, Long> mergeCounts(Map<AEKey, Long> base, Map<AEKey, Long> delta) {
            var result = new HashMap<>(base);
            for (var entry : delta.entrySet()) {
                adjust(result, entry.getKey(), entry.getValue());
            }
            return Map.copyOf(result);
        }

        private static void adjust(Map<AEKey, Long> map, AEKey key, long delta) {
            long next = map.getOrDefault(key, 0L) + delta;
            if (next == 0L) {
                map.remove(key);
            } else {
                map.put(key, next);
            }
        }

        private record ReachState(Map<AEKey, Long> inventory, int depth) {
        }

        private record StepOutcome(Map<AEKey, Long> nextInventory,
                                   Map<AEKey, Long> consumed,
                                   Map<AEKey, Long> produced,
                                   Map<AEKey, Long> remainders) {
        }

        private record PlanExecState(Map<AEKey, Long> inventory,
                                     List<Long> pending,
                                     Map<AEKey, Long> totalConsumed,
                                     Map<AEKey, Long> totalProduced,
                                     Map<AEKey, Long> totalRemainders) {
        }

        private record PlanExecSignature(Map<AEKey, Long> inventory, List<Long> pending) {
        }
    }
}
