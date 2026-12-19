package ae2.api.implementations.blockentities;

import ae2.api.parts.IPart;
import ae2.api.parts.IPartHost;
import ae2.api.stacks.AEItemKey;
import ae2.core.AELog;
import ae2.core.localization.GuiText;
import ae2.helpers.patternprovider.PatternProviderTargets;
import ae2.parts.AEBasePart;
import ae2.text.TextComponentItemStack;
import ae2.text.TextComponents;
import ae2.util.ListIteration;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectList;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.network.PacketBuffer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.RayTraceResult;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.util.text.TextComponentTranslation;
import net.minecraft.world.IWorldNameable;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

public record PatternContainerGroup(
    @Nullable AEItemKey icon,
    ITextComponent name,
    List<ITextComponent> tooltip) {

    private static final PatternContainerGroup NOTHING = new PatternContainerGroup(null,
        GuiText.Nothing.text(), Collections.emptyList());
    private static final int MAX_TOOLTIP_LINES = 256;
    private static final Set<Block> PICK_BLOCK_FAILURES = new ReferenceOpenHashSet<>();
    private static final Set<Block> GET_ITEM_FAILURES = new ReferenceOpenHashSet<>();
    private static final ClassValue<Optional<Method>> GET_META_TILE_ENTITY_METHODS = new ClassValue<>() {
        @Override
        protected Optional<Method> computeValue(Class<?> type) {
            try {
                Method method = type.getMethod("getMetaTileEntity");
                if (method.getReturnType() != void.class) {
                    return Optional.of(method);
                }
            } catch (NoSuchMethodException ignored) {
            }
            return Optional.empty();
        }
    };
    private static final ClassValue<Optional<Method>> GET_STACK_FORM_METHODS = new ClassValue<>() {
        @Override
        protected Optional<Method> computeValue(Class<?> type) {
            try {
                Method method = type.getMethod("getStackForm");
                if (ItemStack.class.isAssignableFrom(method.getReturnType())) {
                    return Optional.of(method);
                }
            } catch (NoSuchMethodException ignored) {
            }
            return Optional.empty();
        }
    };

    public PatternContainerGroup {
        if (name == null) {
            name = icon != null ? icon.getDisplayName() : GuiText.Nothing.text();
        }
        tooltip = tooltip != null ? tooltip : Collections.emptyList();
    }

    public static PatternContainerGroup nothing() {
        return NOTHING;
    }

    public static PatternContainerGroup readFromPacket(PacketBuffer buffer) {
        AEItemKey icon = buffer.readBoolean() ? AEItemKey.fromPacket(buffer) : null;
        ITextComponent name = TextComponents.readFromPacket(buffer);
        int lineCount = buffer.readVarInt();
        if (lineCount < 0 || lineCount > MAX_TOOLTIP_LINES) {
            throw new IllegalArgumentException("Invalid pattern container tooltip line count: " + lineCount);
        }
        ObjectList<ITextComponent> lines = new ObjectArrayList<>(lineCount);
        for (int i = 0; i < lineCount; i++) {
            ITextComponent line = TextComponents.readFromPacket(buffer);
            if (line != null) {
                lines.add(line);
            }
        }
        return new PatternContainerGroup(icon, name, lines);
    }

    @Nullable
    public static PatternContainerGroup fromMachine(World level, BlockPos pos, EnumFacing side) {
        ICraftingMachine craftingMachine = ICraftingMachine.of(level, pos, side);
        if (craftingMachine != null) {
            return craftingMachine.getCraftingMachineInfo();
        }

        TileEntity target = level.getTileEntity(pos);
        if (target == null) {
            return null;
        }

        if (!PatternProviderTargets.hasTarget(level, pos, side)) {
            return null;
        }

        AEItemKey icon;
        ITextComponent name;
        List<ITextComponent> tooltip = Collections.emptyList();

        if (target instanceof IPartHost partHost) {
            IPart part = partHost.getPart(side);
            if (part == null) {
                return null;
            }

            icon = AEItemKey.of(part.getPartItem().asItem());
            if (icon == null) {
                return null;
            }

            if (part instanceof AEBasePart aePart) {
                name = TextComponentItemStack.of(aePart.getPartItem().asItemStack());
            } else if (part instanceof IWorldNameable nameable) {
                ITextComponent partName = nameable.getDisplayName();
                name = partName != null ? partName : icon.getDisplayName();
            } else {
                name = icon.getDisplayName();
            }
        } else {
            ItemStack targetItem = getTargetDisplayStack(level, pos, side, target);
            icon = AEItemKey.of(targetItem);
            name = resolveTargetDisplayName(target, targetItem);
        }

        return new PatternContainerGroup(icon, name, tooltip);
    }

    static ITextComponent resolveTargetDisplayName(TileEntity target, ItemStack targetItem) {
        if (target instanceof IWorldNameable nameable && nameable.hasCustomName()) {
            ITextComponent customDisplayName = nameable.getDisplayName();
            if (isUsableDisplayName(customDisplayName)) {
                return customDisplayName;
            }
        }
        if (isUsableDisplayStack(targetItem)) {
            return TextComponentItemStack.of(targetItem);
        }
        if (target instanceof IWorldNameable nameable) {
            ITextComponent displayName = nameable.getDisplayName();
            if (isUsableDisplayName(displayName)) {
                return displayName;
            }
        }
        Block block = target.getBlockType();
        if (block != null) {
            return new TextComponentTranslation(block.getTranslationKey() + ".name");
        }
        return GuiText.Nothing.text();
    }

    static boolean isUnnamedPlaceholder(@Nullable ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return true;
        }
        String translationKey = stack.getTranslationKey();
        if (isUnnamedText(translationKey)) {
            return true;
        }
        String displayName = stack.getDisplayName();
        return isUnnamedText(displayName);
    }

    private static boolean isUsableDisplayStack(@Nullable ItemStack stack) {
        return stack != null && !stack.isEmpty() && !isUnnamedPlaceholder(stack);
    }

    private static boolean isUsableDisplayName(@Nullable ITextComponent component) {
        if (component == null) {
            return false;
        }
        String text = component.getUnformattedText();
        return text != null && !text.trim().isEmpty() && !isUnnamedText(text);
    }

    private static boolean isUnnamedText(@Nullable String text) {
        if (text == null) {
            return true;
        }
        String trimmed = text.trim();
        return trimmed.isEmpty()
            || "unnamed".equals(trimmed)
            || "unnamed.name".equals(trimmed)
            || "tile.unnamed".equals(trimmed)
            || "tile.unnamed.name".equals(trimmed)
            || "item.unnamed".equals(trimmed)
            || "item.unnamed.name".equals(trimmed);
    }

    private static ItemStack getTargetDisplayStack(World level, BlockPos pos, EnumFacing side,
                                                   @Nullable TileEntity target) {
        IBlockState state = level.getBlockState(pos);
        Block block = state.getBlock();
        return resolveTargetDisplayStack(level, pos, side, state, block, target);
    }

    static ItemStack resolveTargetDisplayStack(World level, BlockPos pos, EnumFacing side,
                                               IBlockState state, Block block, @Nullable TileEntity target) {
        // GT's pick handler dereferences the player. Directory scans have no player.
        boolean machine = target != null && GET_META_TILE_ENTITY_METHODS.get(target.getClass()).isPresent();
        if (machine) {
            ItemStack stack = getMetaTileEntityStackForm(target);
            if (isUsableDisplayStack(stack)) {
                return stack;
            }
        }
        if (!machine && !"gregtech:mte".equals(String.valueOf(block.getRegistryName()))) {
            ItemStack picked = pickTarget(level, pos, side, state, block);
            if (!picked.isEmpty()) {
                return picked;
            }
        }

        return getBlockItem(level, pos, state, block);
    }

    private static ItemStack pickTarget(World level, BlockPos pos, EnumFacing side, IBlockState state, Block block) {
        try {
            RayTraceResult hit = getTargetHit(level, pos, side);
            if (hit == null || !pos.equals(hit.getBlockPos())) {
                hit = new RayTraceResult(
                    new Vec3d(pos.getX() + 0.5D, pos.getY() + 0.5D, pos.getZ() + 0.5D),
                    side,
                    pos);
            }
            ItemStack picked = block.getPickBlock(state, hit, level, pos, null);
            if (isUsableDisplayStack(picked)) {
                return picked;
            }
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError fatal) {
                throw fatal;
            }
            if (PICK_BLOCK_FAILURES.add(block)) {
                AELog.warn(e, "Failed to get pick block stack for pattern provider target %s at %s", block, pos);
            }
        }

        return ItemStack.EMPTY;
    }

    private static ItemStack getBlockItem(World level, BlockPos pos, IBlockState state, Block block) {
        try {
            @SuppressWarnings("deprecation")
            ItemStack blockItem = block.getItem(level, pos, state);
            if (isUsableDisplayStack(blockItem)) {
                return blockItem;
            }
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError fatal) {
                throw fatal;
            }
            if (GET_ITEM_FAILURES.add(block)) {
                AELog.warn(e, "Failed to get item stack for pattern provider target %s at %s", block, pos);
            }
        }

        Item item = Item.getItemFromBlock(block);
        int i = 0;
        if (item.getHasSubtypes()) {
            i = block.getMetaFromState(state);
        }
        ItemStack fallback = new ItemStack(item, 1, i);
        return isUsableDisplayStack(fallback) ? fallback : ItemStack.EMPTY;
    }

    static ItemStack getMetaTileEntityStackForm(@Nullable Object target) {
        if (target == null) {
            return ItemStack.EMPTY;
        }
        Optional<Method> getMetaTileEntity = GET_META_TILE_ENTITY_METHODS.get(target.getClass());
        if (getMetaTileEntity.isEmpty()) {
            return ItemStack.EMPTY;
        }
        try {
            Object metaTileEntity = getMetaTileEntity.get().invoke(target);
            if (metaTileEntity == null) {
                return ItemStack.EMPTY;
            }
            Optional<Method> getStackForm = GET_STACK_FORM_METHODS.get(metaTileEntity.getClass());
            if (getStackForm.isEmpty()) {
                return ItemStack.EMPTY;
            }
            Object result = getStackForm.get().invoke(metaTileEntity);
            return result instanceof ItemStack stack ? stack : ItemStack.EMPTY;
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError fatal) {
                throw fatal;
            }
            return ItemStack.EMPTY;
        }
    }

    @Nullable
    private static RayTraceResult getTargetHit(World level, BlockPos pos, EnumFacing targetSide) {
        EnumFacing providerToTarget = targetSide.getOpposite();
        Vec3d from = new Vec3d(
            pos.getX() + 0.5D - providerToTarget.getXOffset() * 0.499D,
            pos.getY() + 0.5D - providerToTarget.getYOffset() * 0.499D,
            pos.getZ() + 0.5D - providerToTarget.getZOffset() * 0.499D);
        Vec3d to = from.add(
            providerToTarget.getXOffset(),
            providerToTarget.getYOffset(),
            providerToTarget.getZOffset());
        return level.rayTraceBlocks(from, to, true);
    }

    private static String componentKey(ITextComponent component) {
        return TextComponents.componentKey(component);
    }

    private static boolean sameName(ITextComponent left, ITextComponent right) {
        if (left == right) return true;
        // Simple names serialize to a single JSON string. Preserve the full wire identity for styled text.
        if (left.getClass() == TextComponentString.class && right.getClass() == TextComponentString.class
            && left.getSiblings().isEmpty() && right.getSiblings().isEmpty()
            && left.getStyle().isEmpty() && right.getStyle().isEmpty()) {
            return left.getUnformattedComponentText().equals(right.getUnformattedComponentText());
        }
        return Objects.equals(componentKey(left), componentKey(right));
    }

    private static List<String> componentListKey(List<ITextComponent> components) {
        if (components.isEmpty()) return List.of();
        var result = new ObjectArrayList<String>(components.size());
        ListIteration.forEach(components, component -> result.add(componentKey(component)));
        return result;
    }

    public void writeToPacket(PacketBuffer buffer) {
        buffer.writeBoolean(this.icon != null);
        if (this.icon != null) {
            this.icon.writeToPacket(buffer);
        }
        TextComponents.writeToPacket(buffer, this.name);
        buffer.writeVarInt(this.tooltip.size());
        ListIteration.forEach(this.tooltip, component -> TextComponents.writeToPacket(buffer, component));
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof PatternContainerGroup(
            AEItemKey icon1, ITextComponent name1, List<ITextComponent> tooltip1
        ))) {
            return false;
        }
        return Objects.equals(this.icon, icon1)
            && sameName(this.name, name1)
            && (this.tooltip == tooltip1 || componentListKey(this.tooltip).equals(componentListKey(tooltip1)));
    }

    @Override
    public int hashCode() {
        return Objects.hash(this.icon, componentKey(this.name), componentListKey(this.tooltip));
    }
}
