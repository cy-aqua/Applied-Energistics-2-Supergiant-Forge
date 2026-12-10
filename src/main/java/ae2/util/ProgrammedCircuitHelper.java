package ae2.util;

import ae2.items.materials.ProgrammedCircuitCardItem;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Hands a programmed circuit number to GregTech machines without a compile-time dependency.
 * <p>
 * Unlike GTCEu Modern (which exposes {@code IGhostCircuitConfigurable}), this GregTech keeps the
 * circuit in {@code gregtech.api.capability.impl.GhostCircuitItemStackHandler}, held inside the
 * {@code MetaTileEntity} that a {@code MetaTileEntityHolder} tile wraps. The handler is found by
 * scanning the machine's fields for its type (cached per class) and set through {@code setCircuitValue},
 * where GregTech's {@code NO_CONFIG} is -1.
 * <p>
 * Circuits also travel through pattern-provider P2P tunnels: the provider that owns a card publishes
 * its value, and a provider reached through the tunnel (which has no card of its own) consumes it.
 * The published value expires after a short window so it cannot leak into unrelated pushes.
 */
public final class ProgrammedCircuitHelper {

    private static final String HANDLER = "gregtech.api.capability.impl.GhostCircuitItemStackHandler";
    private static final String SETTER = "setCircuitValue";
    private static final long SHARE_WINDOW_NANOS = 50_000_000L;

    private static Class<?> handlerClass;
    private static boolean resolved;
    private static final Map<Class<?>, Field> HANDLER_FIELDS = new ConcurrentHashMap<>();

    private static int sharedCircuit = ProgrammedCircuitCardItem.NO_CIRCUIT;
    private static long sharedAt;

    private ProgrammedCircuitHelper() {
    }

    private static synchronized Class<?> handler() {
        if (!resolved) {
            resolved = true;
            try {
                handlerClass = Class.forName(HANDLER);
            } catch (ClassNotFoundException | LinkageError ignored) {
                handlerClass = null;
            }
        }
        return handlerClass;
    }

    public static boolean isSupported() {
        return handler() != null;
    }

    /** Publishes the circuit of a card that is about to push through a pattern-provider P2P tunnel. */
    public static void publish(int circuit) {
        sharedCircuit = circuit;
        sharedAt = System.nanoTime();
    }

    /** Takes the published circuit if it is still fresh, otherwise {@code NO_CIRCUIT}. */
    public static int takePublished() {
        int circuit = sharedCircuit;
        if (circuit == ProgrammedCircuitCardItem.NO_CIRCUIT) {
            return ProgrammedCircuitCardItem.NO_CIRCUIT;
        }
        if (System.nanoTime() - sharedAt > SHARE_WINDOW_NANOS) {
            sharedCircuit = ProgrammedCircuitCardItem.NO_CIRCUIT;
            return ProgrammedCircuitCardItem.NO_CIRCUIT;
        }
        return circuit;
    }

    public static boolean applyToNeighbours(World world, BlockPos pos, EnumFacing facing, ItemStack card) {
        if (card.isEmpty()) {
            return false;
        }
        return applyToNeighbours(world, pos, facing, ProgrammedCircuitCardItem.getCircuit(card));
    }

    public static boolean applyToNeighbours(World world, BlockPos pos, EnumFacing facing, int circuit) {
        if (world == null || world.isRemote) {
            return false;
        }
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
        Object handler = findHandler(candidate);
        if (handler == null) {
            return false;
        }
        try {
            handler().getMethod(SETTER, int.class).invoke(handler, circuit);
            return true;
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return false;
        }
    }

    public static int read(Object candidate) {
        Object handler = findHandler(candidate);
        if (handler == null) {
            return ProgrammedCircuitCardItem.NO_CIRCUIT;
        }
        try {
            Object value = handler().getMethod("getCircuitValue").invoke(handler);
            return value instanceof Integer circuit ? circuit : ProgrammedCircuitCardItem.NO_CIRCUIT;
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return ProgrammedCircuitCardItem.NO_CIRCUIT;
        }
    }

    private static Object findHandler(Object candidate) {
        if (candidate == null || handler() == null) {
            return null;
        }
        Object machine = candidate;
        if (handler().isInstance(candidate)) {
            return candidate;
        }
        if (candidate instanceof TileEntity tile) {
            Object metaTileEntity = callNoArg(tile, "getMetaTileEntity");
            if (metaTileEntity != null) {
                machine = metaTileEntity;
            }
        }
        if (handler().isInstance(machine)) {
            return machine;
        }
        Field field = HANDLER_FIELDS.computeIfAbsent(machine.getClass(), ProgrammedCircuitHelper::scanHandlerField);
        if (field == null) {
            return null;
        }
        try {
            return field.get(machine);
        } catch (IllegalAccessException | RuntimeException ignored) {
            return null;
        }
    }

    private static Field scanHandlerField(Class<?> type) {
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                if (handler().isAssignableFrom(field.getType())) {
                    field.setAccessible(true);
                    return field;
                }
            }
        }
        return null;
    }

    private static Object callNoArg(Object target, String name) {
        try {
            Method method = target.getClass().getMethod(name);
            return method.invoke(target);
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return null;
        }
    }
}
