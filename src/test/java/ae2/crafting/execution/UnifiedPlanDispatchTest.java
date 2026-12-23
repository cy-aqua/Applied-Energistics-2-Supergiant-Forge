package ae2.crafting.execution;

import ae2.api.config.Actionable;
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
import ae2.crafting.CraftingLink;
import ae2.crafting.CraftingPlan;
import ae2.crafting.PlanVersionToken;
import ae2.crafting.inv.ListCraftingInventory;
import ae2.me.cluster.implementations.CraftingCPUCluster;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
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

    private static IPatternDetails twoOptionPattern(AEItemKey def, AEKey opt0, AEKey opt1, AEKey out) {
        var input = new IPatternDetails.IInput() {
            private final GenericStack[] opts = new GenericStack[]{
                new GenericStack(opt0, 1L), new GenericStack(opt1, 1L)
            };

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
                return candidate.equals(opt0) || candidate.equals(opt1);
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

    @Test
    void dispatchHonorsAllocationPlanBindingFallsBackOnDriftAndConservesOnRejectionAndException() {
        var circuit629 = taggedPaper("disp_629");
        var circuit630 = taggedPaper("disp_630");
        var out = AEItemKey.of(Items.COMPASS);
        var pattern = twoOptionPattern(taggedPaper("disp_def"), circuit629, circuit630, out);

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
