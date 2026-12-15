package ae2.api.implementations.blockentities;

import net.minecraft.block.Block;
import net.minecraft.block.material.Material;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.RayTraceResult;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.util.text.TextComponentTranslation;
import net.minecraft.world.IWorldNameable;
import net.minecraft.world.World;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PatternContainerGroupResolutionTest {

    @BeforeAll
    static void bootstrap() {
        Bootstrap.register();
    }

    @Test
    void rejectsUnnamedPlaceholderStacks() {
        Item unnamedItem = new Item() {
            @Override
            public String getTranslationKey(ItemStack stack) {
                return "unnamed";
            }
        };
        assertTrue(PatternContainerGroup.isUnnamedPlaceholder(ItemStack.EMPTY));
        assertTrue(PatternContainerGroup.isUnnamedPlaceholder(new ItemStack(unnamedItem)));
        assertFalse(PatternContainerGroup.isUnnamedPlaceholder(new ItemStack(Items.DIAMOND)));
    }

    @Test
    void fallsBackToBlockGetItemWhenPickBlockReturnsEmptyLikeGtceuMachineBlock() {
        ItemStack expectedMachine = new ItemStack(Items.IRON_INGOT);
        expectedMachine.setStackDisplayName("基础电炉");

        Block gtLikeBlock = new Block(Material.IRON) {
            @Override
            public ItemStack getPickBlock(IBlockState state, RayTraceResult target, World world, BlockPos pos,
                                          EntityPlayer player) {
                return ItemStack.EMPTY;
            }

            @Override
            @SuppressWarnings("deprecation")
            public ItemStack getItem(World worldIn, BlockPos pos, IBlockState state) {
                return expectedMachine.copy();
            }
        };

        ItemStack resolved = PatternContainerGroup.resolveTargetDisplayStack(
            null, BlockPos.ORIGIN, EnumFacing.NORTH, gtLikeBlock.getDefaultState(), gtLikeBlock, null);

        assertFalse(resolved.isEmpty());
        assertEquals(Items.IRON_INGOT, resolved.getItem());
        assertEquals("基础电炉", resolved.getDisplayName());
    }

    @Test
    void machineStackPrecedesPlayerDependentPickAndGenericBlockItem() {
        var holder = new FakeMetaTileEntityHolder(new FakeMetaTileEntity(new ItemStack(Items.DIAMOND)), null);
        var block = new Block(Material.IRON) {
            boolean queried;

            @Override
            public ItemStack getPickBlock(IBlockState state, RayTraceResult hit, World world, BlockPos pos,
                                          EntityPlayer player) {
                queried = true;
                return ItemStack.EMPTY;
            }

            @Override
            public ItemStack getItem(World world, BlockPos pos, IBlockState state) {
                queried = true;
                return new ItemStack(Items.PAPER);
            }
        };
        var stack = PatternContainerGroup.resolveTargetDisplayStack(
            null, BlockPos.ORIGIN, EnumFacing.NORTH, block.getDefaultState(), block, holder);
        assertEquals(Items.DIAMOND, stack.getItem());
        assertFalse(block.queried);
    }

    @Test
    void fallsBackToMetaTileEntityStackFormWhenBlockMethodsReturnEmpty() {
        ItemStack mteStack = new ItemStack(Items.GOLD_INGOT);
        mteStack.setStackDisplayName("ME样板总成");

        Block emptyBlock = new Block(Material.IRON) {
            @Override
            public ItemStack getPickBlock(IBlockState state, RayTraceResult target, World world, BlockPos pos,
                                          EntityPlayer player) {
                return ItemStack.EMPTY;
            }

            @Override
            @SuppressWarnings("deprecation")
            public ItemStack getItem(World worldIn, BlockPos pos, IBlockState state) {
                return ItemStack.EMPTY;
            }
        };

        FakeMetaTileEntityHolder holder = new FakeMetaTileEntityHolder(new FakeMetaTileEntity(mteStack), null);
        ItemStack resolved = PatternContainerGroup.resolveTargetDisplayStack(
            null, BlockPos.ORIGIN, EnumFacing.EAST, emptyBlock.getDefaultState(), emptyBlock, holder);

        assertFalse(resolved.isEmpty());
        assertEquals(Items.GOLD_INGOT, resolved.getItem());
        assertEquals("ME样板总成", resolved.getDisplayName());
    }

    @Test
    void resolvesChineseCustomNameOverDefaultMachineStackAndFallsBackToNameableDisplayName() {
        ItemStack machineStack = new ItemStack(Items.IRON_INGOT);
        machineStack.setStackDisplayName("Basic Electric Furnace");

        FakeMetaTileEntityHolder renamedHolder = new FakeMetaTileEntityHolder(
            new FakeMetaTileEntity(machineStack), "大型化学反应釜-主线");
        ITextComponent customName = PatternContainerGroup.resolveTargetDisplayName(renamedHolder, machineStack);
        assertEquals("大型化学反应釜-主线", customName.getUnformattedText());

        FakeMetaTileEntityHolder unnamedHolder = new FakeMetaTileEntityHolder(
            new FakeMetaTileEntity(machineStack), null);
        ITextComponent stackName = PatternContainerGroup.resolveTargetDisplayName(unnamedHolder, machineStack);
        assertEquals("Basic Electric Furnace", stackName.getUnformattedText());

        ITextComponent fallbackNameable = PatternContainerGroup.resolveTargetDisplayName(unnamedHolder, ItemStack.EMPTY);
        assertEquals("gt.machine.fallback", fallbackNameable.getUnformattedText());
    }

    public static final class FakeMetaTileEntity {
        private final ItemStack stackForm;

        public FakeMetaTileEntity(ItemStack stackForm) {
            this.stackForm = stackForm;
        }

        public ItemStack getStackForm() {
            return this.stackForm.copy();
        }
    }

    public static final class FakeMetaTileEntityHolder extends TileEntity implements IWorldNameable {
        private final FakeMetaTileEntity metaTileEntity;
        private String customName;

        public FakeMetaTileEntityHolder(FakeMetaTileEntity metaTileEntity, String customName) {
            this.metaTileEntity = metaTileEntity;
            this.customName = customName;
        }

        public FakeMetaTileEntity getMetaTileEntity() {
            return this.metaTileEntity;
        }

        @Override
        public String getName() {
            return this.customName == null ? "" : this.customName;
        }

        @Override
        public boolean hasCustomName() {
            return this.customName != null && !this.customName.isEmpty();
        }

        @Override
        public ITextComponent getDisplayName() {
            return hasCustomName()
                ? new TextComponentString(this.customName)
                : new TextComponentTranslation("gt.machine.fallback");
        }
    }
}
