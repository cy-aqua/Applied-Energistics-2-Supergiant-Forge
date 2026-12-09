package ae2.util;

import ae2.api.stacks.GenericStack;
import net.minecraft.item.ItemBlock;
import net.minecraft.item.ItemStack;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.fluids.FluidUtil;
import net.minecraftforge.fluids.IFluidBlock;
import org.jetbrains.annotations.Nullable;

/**
 * Allows generalized extraction from item-based containers such as buckets or tanks.
 */
public final class GenericContainerHelper {
    private GenericContainerHelper() {
    }

    /** Probe the actual Forge bucket policy, including registered mod fluids without world blocks. */
    public static boolean canFillEmptyBucket(ae2.api.stacks.AEFluidKey key) {
        return canFillContainer(new ItemStack(net.minecraft.init.Items.BUCKET), key, 1000);
    }

    public static boolean canFillContainer(ItemStack container, ae2.api.stacks.AEFluidKey key, int amount) {
        if (key == null || amount <= 0 || container.isEmpty()) { return false; }
        var copy = container.copy();
        copy.setCount(1);
        var handler = FluidUtil.getFluidHandler(copy);
        if (handler == null || handler.fill(key.toStack(amount), true) != amount) {
            return false;
        }
        var result = FluidUtil.getFluidContained(handler.getContainer());
        return result != null && result.amount == amount && key.matches(result);
    }

    @Nullable
    public static GenericStack getContainedFluidStack(ItemStack stack) {
        if (stack.isEmpty()) {
            return null;
        }

        final FluidStack content;

        if (stack.getItem() instanceof ItemBlock b && b.getBlock() instanceof IFluidBlock f) {
            content = new FluidStack(f.getFluid(), 1000);
        } else {
            content = FluidUtil.getFluidContained(stack);
        }

        return content != null ? GenericStack.fromFluidStack(content) : null;
    }
}
