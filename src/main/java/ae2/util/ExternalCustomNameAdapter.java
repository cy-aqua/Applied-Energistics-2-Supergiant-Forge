package ae2.util;

import ae2.api.util.ICustomName;
import ae2.core.AELog;
import net.minecraft.block.state.IBlockState;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.IWorldNameable;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Objects;
import java.util.Optional;

/**
 * Adapts external {@link TileEntity} machines (such as GregTech {@code MetaTileEntityHolder} blocks)
 * that implement {@link IWorldNameable} and expose a public {@code setCustomName(String)} method
 * so they can be renamed with the Quartz Cutting Knife.
 */
public final class ExternalCustomNameAdapter implements ICustomName {

    private static final ClassValue<Optional<Method>> SET_CUSTOM_NAME_METHODS = new ClassValue<>() {
        @Override
        protected Optional<Method> computeValue(Class<?> type) {
            try {
                Method method = type.getMethod("setCustomName", String.class);
                if (!Modifier.isStatic(method.getModifiers())) {
                    return Optional.of(method);
                }
            } catch (NoSuchMethodException ignored) {
            }
            return Optional.empty();
        }
    };

    private final TileEntity tile;
    private final IWorldNameable nameable;
    private final Method setCustomNameMethod;

    private ExternalCustomNameAdapter(TileEntity tile, IWorldNameable nameable, Method setCustomNameMethod) {
        this.tile = Objects.requireNonNull(tile, "tile");
        this.nameable = Objects.requireNonNull(nameable, "nameable");
        this.setCustomNameMethod = Objects.requireNonNull(setCustomNameMethod, "setCustomNameMethod");
    }

    @Nullable
    public static ICustomName of(@Nullable TileEntity tile) {
        if (tile == null) {
            return null;
        }
        if (tile instanceof ICustomName customName) {
            return customName;
        }
        if (!(tile instanceof IWorldNameable nameable)) {
            return null;
        }
        Optional<Method> setter = SET_CUSTOM_NAME_METHODS.get(tile.getClass());
        if (setter.isEmpty()) {
            return null;
        }
        return new ExternalCustomNameAdapter(tile, nameable, setter.get());
    }

    @Override
    public boolean hasCustomName() {
        return this.nameable.hasCustomName();
    }

    @Override
    @Nullable
    public String getCustomName() {
        if (!this.nameable.hasCustomName()) {
            return null;
        }
        return CustomNameUtil.normalize(this.nameable.getName());
    }

    @Override
    public void setCustomName(@Nullable String customName) {
        String normalized = CustomNameUtil.normalize(customName);
        try {
            this.setCustomNameMethod.invoke(this.tile, normalized);
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError fatal) {
                throw fatal;
            }
            AELog.warn(e, "Failed to set custom name on tile entity %s", this.tile.getClass().getName());
        }
    }

    @Override
    public void onCustomNameChanged() {
        this.tile.markDirty();
        World world = this.tile.getWorld();
        if (world != null && !world.isRemote) {
            BlockPos pos = this.tile.getPos();
            IBlockState state = world.getBlockState(pos);
            world.notifyBlockUpdate(pos, state, state, 3);
        }
    }
}
