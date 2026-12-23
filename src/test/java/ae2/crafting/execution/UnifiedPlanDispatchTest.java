package ae2.crafting.execution;

import ae2.api.config.Actionable;
import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.crafting.CraftingJobOptions;
import ae2.api.networking.crafting.ICraftingProvider;
import ae2.api.networking.energy.IEnergyService;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.core.AEConfig;
import ae2.crafting.AllocationPlan;
import ae2.crafting.CraftingAttemptMetrics;
import ae2.crafting.CraftingDispatchOrder;
import ae2.crafting.CraftingLink;
import ae2.crafting.CraftingPlan;
import ae2.crafting.PlanVersionToken;
import ae2.crafting.inv.ListCraftingInventory;
import ae2.me.cluster.implementations.CraftingCPUCluster;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.inventory.InventoryCrafting;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.IFMLSidedHandler;
import net.minecraftforge.fml.relauncher.Side;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class UnifiedPlanDispatchTest {
    private static Object previousSide;

    @BeforeAll
    static void bootstrap() throws Exception {
        var side = FMLCommonHandler.class.getDeclaredField("sidedDelegate");
        side.setAccessible(true);
        previousSide = side.get(FMLCommonHandler.instance());
        if (previousSide == null) {
            side.set(FMLCommonHandler.instance(), Proxy.newProxyInstance(
                IFMLSidedHandler.class.getClassLoader(), new Class<?>[]{IFMLSidedHandler.class},
                (p, m, a) -> m.getName().equals("getSide") ? Side.SERVER : null));
        }
        Bootstrap.register();
        AEConfig.init();
    }

    @AfterAll
    static void cleanup() throws Exception {
        var side = FMLCommonHandler.class.getDeclaredField("sidedDelegate");
        side.setAccessible(true);
        side.set(FMLCommonHandler.instance(), previousSide);
    }

    private static AEItemKey taggedPaper(String tag) {
        var stack = new ItemStack(Items.PAPER);
        var nbt = new NBTTagCompound();
        nbt.setString("variant", tag);
        stack.setTagCompound(nbt);
        return AEItemKey.of(stack);
    }

    private static IPatternDetails pattern(AEItemKey def, AEKey out, AEKey... options) {
        var input = new IPatternDetails.IInput() {
            private final GenericStack[] opts = new GenericStack[options.length];
            {
                for (int i = 0; i < options.length; i++) opts[i] = new GenericStack(options[i], 1L);
            }

            @Override
            public GenericStack[] possibleInputs() {
                return opts;
            }

            @Override
            public long getMultiplier() {
                return 1L;
            }

            @Override
            public boolean isValid(AEKey candidate, World level) {
                for (var option : options) if (candidate.equals(option)) return true;
                return false;
            }

            @Override
            public @Nullable AEKey getRemainingKey(AEKey template) {
                return null;
            }
        };
        var inputs = new IPatternDetails.IInput[]{input};
        var outputs = List.of(new GenericStack(out, 1L));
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
        };
    }

    private enum DispatchMode { DIRECT, ORDERED, UNORDERED, SPLIT }

    @ParameterizedTest
    @EnumSource(DispatchMode.class)
    void acyclicAssemblerLeavesExactInputForProcessing(DispatchMode mode) throws Exception {
        var exact = taggedPaper("exact");
        var alternate = taggedPaper("alternate");
        var out = AEItemKey.of(Items.COMPASS);
        var recipe = pattern(taggedPaper("assembler"), out, exact, alternate);
        var assembler = new IAssemblerPattern() {
            public AEItemKey getDefinition() { return recipe.getDefinition(); }
            public IInput[] getInputs() { return recipe.getInputs(); }
            public List<GenericStack> getOutputs() { return recipe.getOutputs(); }
            public boolean canSubstitute() { return true; }
            public boolean canSubstituteFluids() { return false; }
            public boolean isSlotEnabled(int slot) { return slot == 0; }
            public boolean isItemValid(int slot, AEItemKey key, World world) {
                return slot == 0 && getInputs()[0].isValid(key, world);
            }
            public void fillCraftingGrid(KeyCounter[] table, CraftingGridAccessor grid) {
                grid.set(0, table[0].getFirstKey(AEItemKey.class).toStack());
            }
            public ItemStack assemble(InventoryCrafting grid, World world) { return out.toStack(); }
        };
        var processing = pattern(taggedPaper("processing"), AEItemKey.of(Items.CLOCK), exact);
        var times = new Object2LongOpenHashMap<IPatternDetails>();
        times.put(assembler, 1L);
        times.put(processing, 1L);
        var plan = new CraftingPlan(new GenericStack(out, 1L), 64L, false, false,
            KeyCounter.checked(), KeyCounter.checked(), KeyCounter.checked(), 0L, times, null, List.of(), null,
            new CraftingAttemptMetrics(), null);
        if (mode != DispatchMode.DIRECT) {
            var first = new CraftingDispatchOrder.Step(assembler, 1);
            var second = new CraftingDispatchOrder.Step(processing, 1);
            var batches = mode == DispatchMode.SPLIT
                ? List.of(new CraftingDispatchOrder.Batch(List.of(first), 1, true),
                    new CraftingDispatchOrder.Batch(List.of(second), 1, false))
                : List.of(new CraftingDispatchOrder.Batch(List.of(first, second), 1, mode == DispatchMode.ORDERED));
            var record = CraftingPlan.class.getDeclaredMethod("recordDispatchOrder", List.class);
            record.setAccessible(true);
            record.invoke(plan, batches);
        }
        // Even a stale allocation preferring the exact key must respect live reservations.
        setAllocationPlan(plan, AllocationPlan.builder(PlanVersionToken.EMPTY)
            .addStep(new AllocationPlan.BoundStep(assembler, 1L, List.of(List.of(new GenericStack(exact, 1))),
                KeyCounter.checked(), KeyCounter.checked(), KeyCounter.checked(),
                AllocationPlan.RegionKind.SUBSTITUTION_SHARED)).build());
        var cluster = new CraftingCPUCluster(BlockPos.ORIGIN, BlockPos.ORIGIN);
        var logic = cluster.craftingLogic;
        var link = new CraftingLink(CraftingCpuHelper.generateLinkData(UUID.randomUUID(), true, false), cluster);
        setJob(logic, new ExecutingCraftingJob(plan, k -> {}, link, null, new KeyCounter(), CraftingJobOptions.DEFAULT));
        logic.getInventory().insert(exact, 1, Actionable.MODULATE);
        logic.getInventory().insert(alternate, 1, Actionable.MODULATE);
        var energy = (IEnergyService) Proxy.newProxyInstance(
            IEnergyService.class.getClassLoader(), new Class<?>[]{IEnergyService.class},
            (p, m, args) -> "extractAEPower".equals(m.getName()) ? args[0] : null);
        var provider = new ICraftingProvider() {
            public List<IPatternDetails> getAvailablePatterns() { return List.of(assembler, processing); }
            public boolean isBusy() { return false; }
            public boolean pushPattern(IPatternDetails p, KeyCounter[] inputs, int mult) {
                assertEquals(1L, inputs[0].get(p == assembler ? alternate : exact));
                return true;
            }
        };
        CraftingCpuLogic.setDispatchTimeBudgetNanosForTest(0);
        try {
            assertEquals(1, logic.executeCraftingWithProviderLookup(1, energy, null,
                p -> p == assembler ? List.of(provider) : List.of()));
            assertEquals(1L, logic.getStored(exact));
            assertEquals(0L, logic.getStored(alternate));
            assertEquals(1, logic.executeCraftingWithProviderLookup(1, energy, null,
                p -> p == processing ? List.of(provider) : List.of()));
            assertEquals(0L, logic.getStored(exact));
        } finally {
            CraftingCpuLogic.setDispatchTimeBudgetNanosForTest(-1);
        }
    }

    @Test
    void dispatchHonorsAllocationPlanBindingFallsBackOnDriftAndConservesOnRejectionAndException() {
        var circuit629 = taggedPaper("disp_629");
        var circuit630 = taggedPaper("disp_630");
        var out = AEItemKey.of(Items.COMPASS);
        var pattern = pattern(taggedPaper("disp_def"), out, circuit629, circuit630);

        var alloc = AllocationPlan.builder(PlanVersionToken.EMPTY)
            .addStep(new AllocationPlan.BoundStep(
                pattern, 2L,
                List.of(List.of(new GenericStack(circuit630, 1L))),
                KeyCounter.checked(), KeyCounter.checked(), KeyCounter.checked(),
                AllocationPlan.RegionKind.SUBSTITUTION_SHARED))
            .build();

        // 1. Live extraction honors bound circuit630 over declared circuit629
        var inv = new ListCraftingInventory(k -> {});
        inv.insert(circuit629, 5L, Actionable.MODULATE);
        inv.insert(circuit630, 5L, Actionable.MODULATE);
        var extracted = CraftingCpuHelper.extractPatternInputs(pattern, inv, null,
            new KeyCounter(), new KeyCounter(), 1, alloc.preferredSlotInputs(pattern));
        assertNotNull(extracted);
        assertEquals(1L, extracted[0].get(circuit630), "Dispatch must honor AllocationPlan bound key");
        assertEquals(0L, extracted[0].get(circuit629));
        assertEquals(4L, inv.extract(circuit630, 10L, Actionable.SIMULATE));
        assertEquals(5L, inv.extract(circuit629, 10L, Actionable.SIMULATE));

        // 2. Stock drift (no circuit630 left) falls back cleanly to circuit629
        var driftInv = new ListCraftingInventory(k -> {});
        driftInv.insert(circuit629, 3L, Actionable.MODULATE);
        var fallback = CraftingCpuHelper.extractPatternInputs(pattern, driftInv, null,
            new KeyCounter(), new KeyCounter(), 1, alloc.preferredSlotInputs(pattern));
        assertNotNull(fallback);
        assertEquals(1L, fallback[0].get(circuit629), "Stock drift must fall back to remaining valid candidate");

        // 3. CraftingCpuLogic pushPattern honors binding, conserves on rejection, and conserves on exception
        var times = new Object2LongOpenHashMap<IPatternDetails>();
        times.put(pattern, 2L);
        var plan = new CraftingPlan(new GenericStack(out, 2L), 64L, false, false,
            KeyCounter.checked(), KeyCounter.checked(), KeyCounter.checked(), 0L, times, null, List.of(), null,
            new CraftingAttemptMetrics(), null);
        setAllocationPlan(plan, alloc);

        var cluster = new CraftingCPUCluster(BlockPos.ORIGIN, BlockPos.ORIGIN);
        var logic = cluster.craftingLogic;
        var link = new CraftingLink(CraftingCpuHelper.generateLinkData(UUID.randomUUID(), true, false), cluster);
        var job = new ExecutingCraftingJob(plan, k -> {}, link, null, new KeyCounter(), CraftingJobOptions.DEFAULT);
        setJob(logic, job);
        logic.getInventory().insert(circuit629, 3L, Actionable.MODULATE);
        logic.getInventory().insert(circuit630, 3L, Actionable.MODULATE);

        var energy = (IEnergyService) Proxy.newProxyInstance(
            IEnergyService.class.getClassLoader(), new Class<?>[]{IEnergyService.class},
            (p, m, args) -> "extractAEPower".equals(m.getName()) ? args[0] : null);

        var rejectProvider = new ICraftingProvider() {
            public List<IPatternDetails> getAvailablePatterns() { return List.of(pattern); }
            public boolean isBusy() { return false; }
            public boolean pushPattern(IPatternDetails p, KeyCounter[] inputs, int mult) { return false; }
        };
        assertEquals(0, logic.executeCraftingWithProviderLookup(1, energy, null, p -> List.of(rejectProvider)));
        assertEquals(3L, logic.getStored(circuit629), "Rejection must conserve circuit629");
        assertEquals(3L, logic.getStored(circuit630), "Rejection must conserve circuit630");

        var throwingProvider = new ICraftingProvider() {
            public List<IPatternDetails> getAvailablePatterns() { return List.of(pattern); }
            public boolean isBusy() { return false; }
            public boolean pushPattern(IPatternDetails p, KeyCounter[] inputs, int mult) {
                throw new IllegalStateException("provider crash");
            }
        };
        assertThrows(IllegalStateException.class, () -> logic.executeCraftingWithProviderLookup(1, energy, null,
            p -> List.of(throwingProvider)));
        assertEquals(3L, logic.getStored(circuit629), "Exception must conserve circuit629");
        assertEquals(3L, logic.getStored(circuit630), "Exception must conserve circuit630");

        var acceptingProvider = new ICraftingProvider() {
            KeyCounter[] received;
            public List<IPatternDetails> getAvailablePatterns() { return List.of(pattern); }
            public boolean isBusy() { return false; }
            public boolean pushPattern(IPatternDetails p, KeyCounter[] inputs, int mult) {
                received = inputs;
                return true;
            }
        };
        assertEquals(1, logic.executeCraftingWithProviderLookup(1, energy, null, p -> List.of(acceptingProvider)));
        assertNotNull(acceptingProvider.received);
        assertEquals(1L, acceptingProvider.received[0].get(circuit630), "Accepted push must receive bound circuit630");
        assertEquals(3L, logic.getStored(circuit629));
        assertEquals(2L, logic.getStored(circuit630));
    }

    @Test
    void dispatchHonorsHeterogeneousBatchBoundariesPersistsAcrossNbtAndInvalidatesOnRecipeVersionBump() throws Exception {
        var cA = AEItemKey.of(Items.IRON_INGOT);
        var cB = AEItemKey.of(Items.GOLD_INGOT);
        var out = AEItemKey.of(Items.COMPASS);
        var p = pattern(taggedPaper("het_batch_def"), out, cA, cB);

        long liveGen = ae2.crafting.RecipeVersionTracker.currentGeneration();
        var token = PlanVersionToken.of(0L, 42, 0L, liveGen);
        var alloc = AllocationPlan.builder(token)
            .addStep(new AllocationPlan.BoundStep(p, 2L, List.of(List.of(new GenericStack(cA, 1))),
                KeyCounter.checked(), KeyCounter.checked(), KeyCounter.checked(),
                AllocationPlan.RegionKind.SUBSTITUTION_SHARED))
            .addStep(new AllocationPlan.BoundStep(p, 2L, List.of(List.of(new GenericStack(cB, 1))),
                KeyCounter.checked(), KeyCounter.checked(), KeyCounter.checked(),
                AllocationPlan.RegionKind.SUBSTITUTION_SHARED))
            .build();

        var times = new Object2LongOpenHashMap<IPatternDetails>();
        times.put(p, 4L);
        var plan = new CraftingPlan(new GenericStack(out, 4L), 64L, false, false,
            KeyCounter.checked(), KeyCounter.checked(), KeyCounter.checked(), 0L, times, null, List.of(), null,
            new CraftingAttemptMetrics(), null);
        setAllocationPlan(plan, alloc);

        var cluster = new CraftingCPUCluster(BlockPos.ORIGIN, BlockPos.ORIGIN);
        var logic = cluster.craftingLogic;
        var link = new CraftingLink(CraftingCpuHelper.generateLinkData(UUID.randomUUID(), true, false), cluster);
        var job = new ExecutingCraftingJob(plan, k -> {}, link, null, new KeyCounter(), CraftingJobOptions.DEFAULT);
        setJob(logic, job);
        logic.getInventory().insert(cA, 4L, Actionable.MODULATE);
        logic.getInventory().insert(cB, 4L, Actionable.MODULATE);

        var energy = (IEnergyService) Proxy.newProxyInstance(
            IEnergyService.class.getClassLoader(), new Class<?>[]{IEnergyService.class},
            (pr, m, args) -> "extractAEPower".equals(m.getName()) ? args[0] : null);
        var receivedBatches = new java.util.ArrayList<KeyCounter[]>();
        var receivedMults = new java.util.ArrayList<Integer>();
        var mergingProvider = new ICraftingProvider() {
            public List<IPatternDetails> getAvailablePatterns() { return List.of(p); }
            public boolean isBusy() { return false; }
            public boolean canMergePatternPush(IPatternDetails details) { return true; }
            public int getMaxPatternPushMultiplier(IPatternDetails details, int max) { return max; }
            public boolean pushPattern(IPatternDetails details, KeyCounter[] inputs, int mult) {
                receivedBatches.add(inputs);
                receivedMults.add(mult);
                return true;
            }
        };

        // 1. First push must respect heterogeneous batch boundary (2x cA, NOT 4x merged) and must NOT self-invalidate.
        assertEquals(2, logic.executeCraftingWithProviderLookup(2, energy, null, d -> List.of(mergingProvider)));
        assertEquals(1, receivedMults.size());
        assertEquals(2, receivedMults.get(0));
        assertEquals(2L, receivedBatches.get(0)[0].get(cA));
        assertFalse(job.areBindingsInvalidated(), "Normal job consumption must NOT cause self-induced invalidation");

        // 2. Remaining snapshot must retain only batch 2 (2x cB) for NBT persistence.
        var remainingSnapshot = job.allocationPlan();
        assertEquals(1, remainingSnapshot.bindingsFor(p).size());
        assertEquals(2L, remainingSnapshot.bindingsFor(p).get(0).crafts());
        assertEquals(cB, remainingSnapshot.bindingsFor(p).get(0).slotInputs().get(0).get(0).what());

        // 3. Second push uses cB x2 under the same live recipe generation.
        assertEquals(2, logic.executeCraftingWithProviderLookup(2, energy, null, d -> List.of(mergingProvider)));
        assertEquals(2, receivedMults.size());
        assertEquals(2L, receivedBatches.get(1)[0].get(cB));

        // 4. Bumping global recipe generation invalidates stale bindings on dispatch without losing items.
        var stalePlan = new CraftingPlan(new GenericStack(out, 2L), 64L, false, false,
            KeyCounter.checked(), KeyCounter.checked(), KeyCounter.checked(), 0L,
            new Object2LongOpenHashMap<>(java.util.Map.of(p, 2L)), null, List.of(), null,
            new CraftingAttemptMetrics(), null);
        setAllocationPlan(stalePlan, AllocationPlan.builder(PlanVersionToken.of(0L, 42, 0L, liveGen))
            .addStep(new AllocationPlan.BoundStep(p, 2L, List.of(List.of(new GenericStack(cB, 1))),
                KeyCounter.checked(), KeyCounter.checked(), KeyCounter.checked(),
                AllocationPlan.RegionKind.SUBSTITUTION_SHARED))
            .build());
        var cluster2 = new CraftingCPUCluster(BlockPos.ORIGIN, BlockPos.ORIGIN);
        var logic2 = cluster2.craftingLogic;
        var link2 = new CraftingLink(CraftingCpuHelper.generateLinkData(UUID.randomUUID(), true, false), cluster2);
        var job2 = new ExecutingCraftingJob(stalePlan, k -> {}, link2, null, new KeyCounter(), CraftingJobOptions.DEFAULT);
        setJob(logic2, job2);
        logic2.getInventory().insert(cA, 2L, Actionable.MODULATE);
        logic2.getInventory().insert(cB, 2L, Actionable.MODULATE);

        ae2.crafting.RecipeVersionTracker.bumpRecipeVersion();
        receivedBatches.clear();
        assertEquals(1, logic2.executeCraftingWithProviderLookup(1, energy, null, d -> List.of(mergingProvider)));
        assertTrue(job2.areBindingsInvalidated(), "Bumping recipe generation must invalidate stale bindings on dispatch");
        assertEquals(1L, receivedBatches.get(0)[0].get(cA),
            "After invalidation, dispatch must fall back to default live extraction (cA) and conserve items");
        assertEquals(1L, logic2.getStored(cA));
        assertEquals(2L, logic2.getStored(cB));
    }

    @Test
    void dispatchPausesAndResumesResumableGridSearchAcrossTicksWithoutSelfInvalidationFromDisjointTasks()
        throws Exception {
        // Two tasks in one CPU job:
        // 1) A substituting assembler with damage-sorted variants (deterministic order: damage 0..5, only damage 5 valid)
        //    whose assemble() deliberately pauses so tick 1 exhausts the 1ms budget before reaching damage 5.
        // 2) An unrelated processing task consuming disjoint material between ticks.
        var variants = new AEItemKey[6];
        for (int i = 0; i < variants.length; i++) {
            variants[i] = AEItemKey.of(new ItemStack(Items.IRON_PICKAXE, 1, i));
        }
        var targetVariant = variants[variants.length - 1];
        var disjointIn = AEItemKey.of(Items.COAL);
        var disjointOut = AEItemKey.of(Items.CLOCK);
        var asmOut = AEItemKey.of(Items.COMPASS);
        var recipe = pattern(taggedPaper("disp_res_asm"), asmOut, (AEKey[]) variants);
        var slowAssembler = new IAssemblerPattern() {
            public AEItemKey getDefinition() { return recipe.getDefinition(); }
            public IInput[] getInputs() { return recipe.getInputs(); }
            public List<GenericStack> getOutputs() { return recipe.getOutputs(); }
            public boolean canSubstitute() { return true; }
            public boolean canSubstituteFluids() { return false; }
            public boolean isSlotEnabled(int slot) { return slot == 0; }
            public boolean isItemValid(int slot, AEItemKey key, World world) {
                return slot == 0 && getInputs()[0].isValid(key, world);
            }
            public void fillCraftingGrid(KeyCounter[] table, CraftingGridAccessor grid) {
                grid.set(0, table[0].getFirstKey(AEItemKey.class).toStack());
            }
            public ItemStack assemble(InventoryCrafting grid, World world) {
                long until = System.nanoTime() + 4_000_000L;
                while (System.nanoTime() < until) Thread.onSpinWait();
                var stack = grid.getStackInSlot(0);
                return targetVariant.matches(stack) ? asmOut.toStack() : ItemStack.EMPTY;
            }
        };
        var disjointProc = pattern(taggedPaper("disp_disjoint_proc"), disjointOut, disjointIn);

        var times = new Object2LongOpenHashMap<IPatternDetails>();
        times.put(slowAssembler, 1L);
        times.put(disjointProc, 1L);
        var plan = new CraftingPlan(new GenericStack(asmOut, 1L), 64L, false, false,
            KeyCounter.checked(), KeyCounter.checked(), KeyCounter.checked(), 0L, times, null, List.of(), null,
            new CraftingAttemptMetrics(), null);

        var cluster = new CraftingCPUCluster(BlockPos.ORIGIN, BlockPos.ORIGIN);
        var logic = cluster.craftingLogic;
        var link = new CraftingLink(CraftingCpuHelper.generateLinkData(UUID.randomUUID(), true, false), cluster);
        var job = new ExecutingCraftingJob(plan, k -> {}, link, null, new KeyCounter(), CraftingJobOptions.DEFAULT);
        setJob(logic, job);
        for (var v : variants) {
            logic.getInventory().insert(v, 1L, Actionable.MODULATE);
        }
        logic.getInventory().insert(disjointIn, 1L, Actionable.MODULATE);

        var energy = (IEnergyService) Proxy.newProxyInstance(
            IEnergyService.class.getClassLoader(), new Class<?>[]{IEnergyService.class},
            (pr, m, args) -> "extractAEPower".equals(m.getName()) ? args[0] : null);
        var pushed = new java.util.ArrayList<IPatternDetails>();
        var provider = new ICraftingProvider() {
            public List<IPatternDetails> getAvailablePatterns() { return List.of(slowAssembler, disjointProc); }
            public boolean isBusy() { return false; }
            public boolean pushPattern(IPatternDetails details, KeyCounter[] inputs, int mult) {
                pushed.add(details);
                return true;
            }
        };

        // Tick 1: 5ms dispatch budget lets extractInputs enter ResumableGridSearch cleanly and pause mid-search.
        CraftingCpuLogic.setDispatchTimeBudgetNanosForTest(5_000_000L);
        try {
            assertEquals(0, logic.executeCraftingWithProviderLookup(1, energy, null,
                d -> d == slowAssembler ? List.of(provider) : List.of()));
            assertTrue(job.dispatchSearchSession().suspendedCount() > 0L,
                "Tick 1 must suspend ResumableGridSearch into ExecutingCraftingJob session");
            assertEquals(1, job.dispatchSearchSession().activeSuspendedCount());
            for (var v : variants) {
                assertEquals(1L, logic.getStored(v));
            }

            // Intermediate tick: disjoint task consumes disjointIn (unrelated to slowAssembler).
            CraftingCpuLogic.setDispatchTimeBudgetNanosForTest(15_000_000L);
            assertEquals(1, logic.executeCraftingWithProviderLookup(1, energy, null,
                d -> d == disjointProc ? List.of(provider) : List.of()));
            assertEquals(0L, logic.getStored(disjointIn));
            assertEquals(0L, job.dispatchSearchSession().invalidatedCount(),
                "Consuming disjoint task inputs must NOT invalidate slowAssembler's suspended search");

            // Subsequent ticks: resume slowAssembler from saved stack until SOLVED.
            CraftingCpuLogic.setDispatchTimeBudgetNanosForTest(40_000_000L);
            int done = 0;
            for (int tick = 0; tick < 10 && done == 0; tick++) {
                done = logic.executeCraftingWithProviderLookup(1, energy, null,
                    d -> d == slowAssembler ? List.of(provider) : List.of());
            }
            assertEquals(1, done, "Resumed dispatch search must solve and push slowAssembler");
            assertTrue(job.dispatchSearchSession().resumedCount() > 0L,
                "Must resume persisted ResumableGridSearch across ticks");
            assertEquals(0L, job.dispatchSearchSession().invalidatedCount(),
                "Relevant stock did not change so search must resume without restarting");
            assertEquals(0, job.dispatchSearchSession().activeSuspendedCount(),
                "Solved dispatch must clear suspended search entry");
            assertEquals(0L, logic.getStored(targetVariant));
            assertEquals(1L, logic.getStored(variants[0]));
        } finally {
            CraftingCpuLogic.setDispatchTimeBudgetNanosForTest(-1L);
        }
    }

    private static void setAllocationPlan(CraftingPlan plan, AllocationPlan alloc) {
        try {
            var method = CraftingPlan.class.getDeclaredMethod("recordAllocationPlan", AllocationPlan.class);
            method.setAccessible(true);
            method.invoke(plan, alloc);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static void setJob(CraftingCpuLogic logic, ExecutingCraftingJob job) {
        try {
            var field = CraftingCpuLogic.class.getDeclaredField("job");
            field.setAccessible(true);
            field.set(logic, job);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}
