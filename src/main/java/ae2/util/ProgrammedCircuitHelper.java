package ae2.util;

import ae2.items.materials.ProgrammedCircuitCardItem;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

/**
 * Hands a programmed circuit number to GregTech machines without a compile-time dependency.
 * <p>
 * GregTech CE Unofficial machines are wrapped in a {@code MetaTileEntityHolder} tile; the object that
 * implements {@code IGhostCircuitConfigurable} is the holder's {@code getMetaTileEntity()}. Both are
 * probed so busses, hatches and plain machines all work, and a machine without the interface is
 * skipped silently.
 */
public final class ProgrammedCircuitHelper {

    private static final String CONFIGURABLE = "gregtech.api.capability.IGhostCircuitConfigurable";
    private static final String SETTER = "setGhostCircuitConfig";
    private static final String GETTER = "getGhostCircuitConfig";

    private static Class<?> configurableClass;
    private static boolean resolved;

    private ProgrammedCircuitHelper() {
    }

    private static synchronized Class<?> configurable() {
        if (!resolved) {
            resolved = true;
            try {
                configurableClass = Class.forName(CONFIGURABLE);
            } catch (ClassNotFoundException | LinkageError ignored) {
                configurableClass = null;
            }
        }
        return configurableClass;
    }

    public static boolean isSupported() {
        return configurable() != null;
    }

    /** @return true when the circuit was written to something at that position. */
    public static boolean applyToNeighbours(World world, BlockPos pos, EnumFacing facing, ItemStack card) {
        if (world == null || world.isRemote || card.isEmpty()) {
            return false;
        }
        int circuit = ProgrammedCircuitCardItem.getCircuit(card);
        boolean applied = false;
        for (EnumFacing side : EnumFacing.values()) {
            if (facing != null && side == facing) {
                continue;
            }
            applied |= apply(world.getTileEntity(pos.offset(side)), circuit);
        }
        return applied;
    }

    public static boolean apply(Object candidate, int circuit) {
        Object target = unwrap(candidate);
        if (target == null) {
            return false;
        }
        try {
            configurable().getMethod(SETTER, int.class).invoke(target, circuit);
            return true;
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return false;
        }
    }

    public static int read(Object candidate) {
        Object target = unwrap(candidate);
        if (target == null) {
            return -1;
        }
        try {
            Object value = configurable().getMethod(GETTER).invoke(target);
            return value instanceof Integer circuit ? circuit : -1;
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return -1;
        }
    }

    private static Object unwrap(Object candidate) {
        if (candidate == null || configurable() == null) {
            return null;
        }
        if (configurable().isInstance(candidate)) {
            return candidate;
        }
        if (candidate instanceof TileEntity tile) {
            try {
                Object machine = tile.getClass().getMethod("getMetaTileEntity").invoke(tile);
                if (machine != null && configurable().isInstance(machine)) {
                    return machine;
                }
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // Not a GregTech holder tile.
            }
        }
        return null;
    }
}
