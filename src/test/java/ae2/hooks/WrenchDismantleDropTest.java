package ae2.hooks;

import ae2.api.parts.IFacadePart;
import ae2.api.parts.IPartHost;
import ae2.api.parts.IPartItem;
import ae2.api.upgrades.Upgrades;
import ae2.api.util.AEColor;
import ae2.block.AEBaseTileBlock;
import ae2.core.AEConfig;
import ae2.core.definitions.AEBlocks;
import ae2.core.definitions.AEParts;
import ae2.items.tools.quartz.QuartzWrenchItem;
import ae2.parts.CableBusContainer;
import ae2.parts.crafting.PatternProviderPart;
import ae2.tile.AEBaseTile;
import ae2.tile.crafting.TilePatternProvider;
import ae2.tile.networking.TileCableBus;
import ae2.tile.storage.TileIOPort;
import ae2.tile.storage.TileMEChest;
import ae2.util.Platform;
import ae2.util.SettingsFrom;
import net.minecraft.block.Block;
import net.minecraft.block.material.Material;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.Entity;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.entity.player.PlayerCapabilities;
import net.minecraft.init.Blocks;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.item.Item;
import net.minecraft.item.ItemBlock;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumActionResult;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.EnumHand;
import net.minecraft.util.SoundCategory;
import net.minecraft.util.SoundEvent;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import net.minecraft.world.WorldProviderSurface;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.IFMLSidedHandler;
import net.minecraftforge.fml.common.Loader;
import net.minecraftforge.fml.common.registry.ForgeRegistries;
import net.minecraftforge.fml.relauncher.Side;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WrenchDismantleDropTest {
    private static final BlockPos POS = new BlockPos(4, 64, 4);
    private static Object previousSide;
    private static Object previousNamedMods;
    private static QuartzWrenchItem wrenchItem;
    private static Item testCardA;
    private static Item testCardB;
    private static Item testSpeedCard;
    private static Item testViewCell;

    @BeforeAll
    static void bootstrap() throws Exception {
        var side = FMLCommonHandler.class.getDeclaredField("sidedDelegate");
        side.setAccessible(true);
        previousSide = side.get(FMLCommonHandler.instance());
        if (previousSide == null) {
            side.set(FMLCommonHandler.instance(), Proxy.newProxyInstance(
                IFMLSidedHandler.class.getClassLoader(),
                new Class<?>[]{IFMLSidedHandler.class},
                (p, m, a) -> m.getName().equals("getSide") ? Side.SERVER : null));
        }
        var namedMods = Loader.class.getDeclaredField("namedMods");
        namedMods.setAccessible(true);
        previousNamedMods = namedMods.get(Loader.instance());
        if (previousNamedMods == null) {
            namedMods.set(Loader.instance(), Collections.emptyMap());
        }
        Bootstrap.register();
        AEConfig.init();
        registerBlockAndItem(AEBlocks.PATTERN_PROVIDER.block(), AEBlocks.PATTERN_PROVIDER.item());
        registerBlockAndItem(AEBlocks.IO_PORT.block(), AEBlocks.IO_PORT.item());
        registerBlockAndItem(AEBlocks.ME_CHEST.block(), AEBlocks.ME_CHEST.item());
        wrenchItem = new QuartzWrenchItem();
        testCardA = Items.PAPER;
        testCardB = Items.FEATHER;
        testSpeedCard = Items.SUGAR;
        testViewCell = Items.MAP;
        Upgrades.add(testCardA, AEBlocks.PATTERN_PROVIDER.item(), 4);
        Upgrades.add(testCardB, AEBlocks.PATTERN_PROVIDER.item(), 1);
        Upgrades.add(testCardA, AEParts.PATTERN_PROVIDER.item(), 4);
        Upgrades.add(testCardB, AEParts.PATTERN_PROVIDER.item(), 1);
        Upgrades.add(testSpeedCard, AEBlocks.IO_PORT.item(), 3);
    }

    @AfterAll
    static void cleanup() throws Exception {
        var side = FMLCommonHandler.class.getDeclaredField("sidedDelegate");
        side.setAccessible(true);
        side.set(FMLCommonHandler.instance(), previousSide);
        var namedMods = Loader.class.getDeclaredField("namedMods");
        namedMods.setAccessible(true);
        namedMods.set(Loader.instance(), previousNamedMods);
    }

    @Test
    void patternProviderBlockWrenchReturnsUpgradeCardsAndPreservesCustomName() throws Exception {
        var world = newTestWorld();
        var block = AEBlocks.PATTERN_PROVIDER.block();
        var tile = new TilePatternProvider();
        tile.setWorld(world);
        tile.setPos(POS);
        tile.setCustomName("Alloy Smelter Provider");
        putSlotQuietly(tile.getLogic().getUpgrades(), 0, new ItemStack(testCardA));
        putSlotQuietly(tile.getLogic().getUpgrades(), 1, new ItemStack(testCardB));
        world.place(POS, block.getDefaultState(), tile);

        var player = newTestPlayer(world, new ItemStack(wrenchItem), true, false);
        var result = WrenchHook.onPlayerUseBlock(player, world, EnumHand.MAIN_HAND, POS, EnumFacing.UP,
            new Vec3d(0.5, 0.5, 0.5));

        assertEquals(EnumActionResult.SUCCESS, result);
        assertEquals(Blocks.AIR, world.getBlockState(POS).getBlock());
        assertTrue(world.spawnedItems.isEmpty(), "Expected all drops in player inventory, not on ground");
        assertEquals(1, countInInventory(player.inventory, testCardA));
        assertEquals(1, countInInventory(player.inventory, testCardB));
        assertTrue(tile.getLogic().getUpgrades().isEmpty());

        ItemStack providerStack = findInInventory(player.inventory, AEBlocks.PATTERN_PROVIDER.item());
        assertFalse(providerStack.isEmpty());
        assertNotNull(providerStack.getTagCompound());

        var restored = new TilePatternProvider();
        restored.importSettings(SettingsFrom.DISMANTLE_ITEM, providerStack.getTagCompound(), player);
        assertEquals("Alloy Smelter Provider", restored.getCustomName());
    }

    @Test
    void patternProviderPartDropsUpgradeCardsAndClearsCleanly() throws Exception {
        var world = newTestWorld();
        var hostTile = new TileCableBus();
        hostTile.setWorld(world);
        hostTile.setPos(POS);

        var part = new PatternProviderPart((IPartItem<?>) AEParts.PATTERN_PROVIDER.item());
        part.setPartHostInfo(EnumFacing.NORTH, hostTile, hostTile);
        putSlotQuietly(part.getLogic().getUpgrades(), 0, new ItemStack(testCardA));
        putSlotQuietly(part.getLogic().getUpgrades(), 1, new ItemStack(testCardB));
        // Occupy an expanded pattern slot to verify clearContent clears patterns and upgrades cleanly.
        putSlotQuietly(part.getLogic().getPatternInv(), 10, new ItemStack(Items.BOOK));

        List<ItemStack> drops = new ArrayList<>();
        part.addAdditionalDrops(drops, true);
        part.clearContent();

        assertEquals(1, countInList(drops, testCardA));
        assertEquals(1, countInList(drops, testCardB));
        assertEquals(1, countInList(drops, Items.BOOK));
        assertTrue(part.getLogic().getUpgrades().isEmpty());
        assertTrue(part.getLogic().getPatternInv().isEmpty());
    }

    @Test
    void tileCableBusDelegatesAdditionalDropsAndClearContentRespectingDropFlag() throws Exception {
        var world = newTestWorld();
        var cableTile = new TileCableBus();
        cableTile.setWorld(world);
        cableTile.setPos(POS);

        var providerPart = cableTile.addPart(AEParts.PATTERN_PROVIDER.item(), EnumFacing.NORTH, null);
        assertNotNull(providerPart);
        putSlotQuietly(providerPart.getLogic().getUpgrades(), 0, new ItemStack(testCardB));
        putSlotQuietly(providerPart.getLogic().getPatternInv(), 0, new ItemStack(Items.BOOK));

        List<ItemStack> survivalDrops = new ArrayList<>();
        cableTile.addAdditionalDrops(survivalDrops);
        assertEquals(1, countInList(survivalDrops, testCardB));
        assertEquals(1, countInList(survivalDrops, Items.BOOK));

        cableTile.disableDrops();
        List<ItemStack> creativeDrops = new ArrayList<>();
        cableTile.addAdditionalDrops(creativeDrops);
        assertTrue(creativeDrops.isEmpty(), "Creative break with disabled drops must not emit part contents");

        cableTile.clearContent();
        assertTrue(providerPart.getLogic().getUpgrades().isEmpty());
        assertTrue(providerPart.getLogic().getPatternInv().isEmpty());
    }

    @Test
    void tileMEChestDropsAndClearsViewCellsOnWrenchDismantle() throws Exception {
        var world = newTestWorld();
        var block = AEBlocks.ME_CHEST.block();
        var tile = new TileMEChest();
        tile.setWorld(world);
        tile.setPos(POS);
        tile.getViewCellStorage().setItemDirect(0, new ItemStack(testViewCell));
        tile.getViewCellStorage().setItemDirect(2, new ItemStack(testViewCell));
        tile.setCell(new ItemStack(Items.DIAMOND));
        world.place(POS, block.getDefaultState(), tile);

        var player = newTestPlayer(world, new ItemStack(wrenchItem), true, false);
        var result = WrenchHook.onPlayerUseBlock(player, world, EnumHand.MAIN_HAND, POS, EnumFacing.UP,
            new Vec3d(0.5, 0.5, 0.5));

        assertEquals(EnumActionResult.SUCCESS, result);
        assertTrue(world.spawnedItems.isEmpty());
        assertEquals(2, countInInventory(player.inventory, testViewCell));
        assertEquals(1, countInInventory(player.inventory, Items.DIAMOND));
        assertTrue(tile.getViewCellStorage().isEmpty());
    }

    @Test
    void tileIOPortDoesNotDuplicateCellsBetweenDropsAndDismantleNbt() throws Exception {
        var world = newTestWorld();
        var block = AEBlocks.IO_PORT.block();
        var tile = new TileIOPort();
        tile.setWorld(world);
        tile.setPos(POS);
        tile.setCustomName("Cell Drainer");
        tile.getInternalInventory().setItemDirect(0, new ItemStack(Items.EMERALD));
        tile.getInternalInventory().setItemDirect(6, new ItemStack(Items.GOLD_INGOT));
        tile.getUpgrades().setItemDirect(0, new ItemStack(testSpeedCard));
        world.place(POS, block.getDefaultState(), tile);

        var player = newTestPlayer(world, new ItemStack(wrenchItem), true, false);
        var result = WrenchHook.onPlayerUseBlock(player, world, EnumHand.MAIN_HAND, POS, EnumFacing.UP,
            new Vec3d(0.5, 0.5, 0.5));

        assertEquals(EnumActionResult.SUCCESS, result);
        assertTrue(world.spawnedItems.isEmpty());
        assertEquals(1, countInInventory(player.inventory, Items.EMERALD));
        assertEquals(1, countInInventory(player.inventory, Items.GOLD_INGOT));
        assertEquals(1, countInInventory(player.inventory, testSpeedCard));

        ItemStack ioPortStack = findInInventory(player.inventory, AEBlocks.IO_PORT.item());
        assertFalse(ioPortStack.isEmpty());
        NBTTagCompound tag = ioPortStack.getTagCompound();
        assertNotNull(tag);
        assertFalse(tag.hasKey("inputCells"), "IO Port dismantle NBT must not serialize inputCells");
        assertFalse(tag.hasKey("outputCells"), "IO Port dismantle NBT must not serialize outputCells");

        var replaced = new TileIOPort();
        replaced.importSettings(SettingsFrom.DISMANTLE_ITEM, tag, player);
        assertEquals("Cell Drainer", replaced.getCustomName());
        assertTrue(replaced.getInternalInventory().isEmpty(), "Re-placing dismantled IO Port must not duplicate cells");
    }

    @Test
    void wrenchDisassembleRunsBreakBlockBeforeRemovingTileAndRoutesClusterDropsToPlayer() throws Exception {
        var world = newTestWorld();
        var clusterBlock = new ClusterTeardownTestBlock();
        var clusterTile = new ClusterTeardownTestTile();
        clusterTile.setWorld(world);
        clusterTile.setPos(POS);
        world.place(POS, clusterBlock.getDefaultState(), clusterTile);

        var player = newTestPlayer(world, new ItemStack(wrenchItem), true, false);
        var result = WrenchHook.onPlayerUseBlock(player, world, EnumHand.MAIN_HAND, POS, EnumFacing.UP,
            new Vec3d(0.5, 0.5, 0.5));

        assertEquals(EnumActionResult.SUCCESS, result);
        assertTrue(clusterTile.clusterBrokenWithLiveTile,
            "breakBlock() must see a live TileEntity before removeTileEntity() runs");
        assertNull(world.getTileEntity(POS), "TileEntity must be removed after breakBlock() finishes");
        assertTrue(world.spawnedItems.isEmpty(), "Cluster teardown drops should go to player inventory when space exists");
        assertEquals(3, countInInventory(player.inventory, Items.IRON_INGOT));
        assertEquals(1, countInInventory(player.inventory, Items.REDSTONE));
    }

    @Test
    void giveOrDropDropsSpawnsWhenPlayerNullAndFallsBackToWorldWhenInventoryFull() throws Exception {
        var world = newTestWorld();
        Platform.giveOrDropDrops(null, world, POS, List.of(new ItemStack(Items.APPLE, 4)));
        assertEquals(1, world.spawnedItems.size());
        assertEquals(Items.APPLE, world.spawnedItems.get(0).getItem());
        assertEquals(4, world.spawnedItems.get(0).getCount());

        world.spawnedItems.clear();
        var creative = newTestPlayer(world, ItemStack.EMPTY, false, true);
        Platform.giveOrDropDrops(creative, world, POS, List.of(new ItemStack(Items.APPLE, 2)));
        assertTrue(world.spawnedItems.isEmpty());
        assertEquals(0, countInInventory(creative.inventory, Items.APPLE));

        var fullPlayer = newTestPlayer(world, ItemStack.EMPTY, false, false);
        for (int i = 0; i < fullPlayer.inventory.mainInventory.size(); i++) {
            fullPlayer.inventory.mainInventory.set(i, new ItemStack(Items.STICK, 64));
        }
        Platform.giveOrDropDrops(fullPlayer, world, POS, List.of(new ItemStack(Items.DIAMOND, 2)));
        assertEquals(1, world.spawnedItems.size());
        assertEquals(Items.DIAMOND, world.spawnedItems.get(0).getItem());
        assertEquals(2, world.spawnedItems.get(0).getCount());
    }

    @Test
    void cableBusWrenchRoutesDetachedFacadesToPlayerInventory() throws Exception {
        var world = newTestWorld();
        var cableTile = new TileCableBus();
        cableTile.setWorld(world);
        cableTile.setPos(POS);
        world.place(POS, AEBlocks.CABLE_BUS.block().getDefaultState(), cableTile);

        var cablePart = cableTile.addPart(AEParts.GLASS_CABLE.item(AEColor.TRANSPARENT), null, null);
        assertNotNull(cablePart);
        IFacadePart facade = (IFacadePart) Proxy.newProxyInstance(
            IFacadePart.class.getClassLoader(),
            new Class<?>[]{IFacadePart.class},
            (p, m, a) -> switch (m.getName()) {
                case "getSide" -> EnumFacing.UP;
                case "getItemStack" -> new ItemStack(Items.BRICK);
                case "getBlockState" -> Blocks.BRICK_BLOCK.getDefaultState();
                case "isEmpty" -> false;
                default -> null;
            });
        assertTrue(cableTile.getFacadeContainer().addFacade(facade));

        var player = newTestPlayer(world, new ItemStack(wrenchItem), true, false);
        CableBusContainer container = cableTile.getCableBus();
        boolean wrenched = container.onWrenched(player, new Vec3d(0.5, 0.5, 0.5));

        assertTrue(wrenched);
        assertTrue(world.spawnedItems.isEmpty(), "Detached facade must go to player inventory instead of dropping");
        assertEquals(1, countInInventory(player.inventory, Items.BRICK));
        assertEquals(1, countInInventory(player.inventory, AEParts.GLASS_CABLE.item(AEColor.TRANSPARENT)));
    }

    private static void registerBlockAndItem(Block block, Item item) {
        if (!ForgeRegistries.BLOCKS.containsValue(block)) {
            ForgeRegistries.BLOCKS.register(block);
        }
        if (!ForgeRegistries.ITEMS.containsValue(item)) {
            ForgeRegistries.ITEMS.register(item);
        }
    }

    private static int countInInventory(InventoryPlayer inventory, Item item) {
        int total = 0;
        for (int i = 0; i < inventory.getSizeInventory(); i++) {
            ItemStack stack = inventory.getStackInSlot(i);
            if (!stack.isEmpty() && stack.getItem() == item) {
                total += stack.getCount();
            }
        }
        return total;
    }

    private static ItemStack findInInventory(InventoryPlayer inventory, Item item) {
        for (int i = 0; i < inventory.getSizeInventory(); i++) {
            ItemStack stack = inventory.getStackInSlot(i);
            if (!stack.isEmpty() && stack.getItem() == item) {
                return stack;
            }
        }
        return ItemStack.EMPTY;
    }

    private static int countInList(List<ItemStack> stacks, Item item) {
        int total = 0;
        for (ItemStack stack : stacks) {
            if (!stack.isEmpty() && stack.getItem() == item) {
                total += stack.getCount();
            }
        }
        return total;
    }

    @SuppressWarnings("unchecked")
    private static void putSlotQuietly(Object appEngInv, int slot, ItemStack stack) throws Exception {
        var stacksField = ae2.util.inv.AppEngInternalInventory.class.getDeclaredField("stacks");
        stacksField.setAccessible(true);
        ((net.minecraft.util.NonNullList<ItemStack>) stacksField.get(appEngInv)).set(slot, stack);
    }

    private static TestWorld newTestWorld() throws Exception {
        var world = allocate(TestWorld.class);
        var unsafe = unsafe();
        unsafe.putObject(world, unsafe.objectFieldOffset(World.class.getField("rand")), new Random(0L));
        unsafe.putObject(world, unsafe.objectFieldOffset(World.class.getField("provider")), new WorldProviderSurface());
        world.states = new HashMap<>();
        world.tiles = new HashMap<>();
        world.spawnedItems = new ArrayList<>();
        return world;
    }

    private static TestPlayer newTestPlayer(TestWorld world, ItemStack held, boolean sneaking, boolean creative)
        throws Exception {
        var player = allocate(TestPlayer.class);
        player.world = world;
        player.held = held;
        player.sneaking = sneaking;
        player.capabilities = new PlayerCapabilities();
        player.capabilities.isCreativeMode = creative;
        player.capabilities.allowEdit = true;
        player.inventory = new InventoryPlayer(player);
        return player;
    }

    private static Unsafe unsafe() throws Exception {
        var field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return (Unsafe) field.get(null);
    }

    @SuppressWarnings("unchecked")
    private static <T> T allocate(Class<T> type) throws Exception {
        return (T) unsafe().allocateInstance(type);
    }

    private static final class ClusterTeardownTestBlock extends AEBaseTileBlock<ClusterTeardownTestTile> {
        ClusterTeardownTestBlock() {
            super(Material.IRON);
            setTileEntity(ClusterTeardownTestTile.class);
        }

        @Override
        public void breakBlock(@NotNull World world, @NotNull BlockPos pos, @NotNull IBlockState state) {
            ClusterTeardownTestTile tile = getTileEntity(world, pos);
            if (tile != null) {
                tile.breakClusterOnTest();
            }
            super.breakBlock(world, pos, state);
        }
    }

    public static final class ClusterTeardownTestTile extends AEBaseTile {
        boolean clusterBrokenWithLiveTile;
        boolean additionalDropped;

        void breakClusterOnTest() {
            this.clusterBrokenWithLiveTile = true;
            Platform.spawnDrops(this.world, this.pos, List.of(new ItemStack(Items.IRON_INGOT, 3)));
        }

        @Override
        public void addAdditionalDrops(List<ItemStack> drops) {
            if (!this.additionalDropped) {
                drops.add(new ItemStack(Items.REDSTONE, 1));
            }
        }

        @Override
        public void clearContent() {
            this.additionalDropped = true;
        }
    }

    private static class TestPlayer extends EntityPlayer {
        ItemStack held = ItemStack.EMPTY;
        boolean sneaking;

        TestPlayer() {
            super(null, null);
        }

        @Override
        public @NotNull ItemStack getHeldItem(@NotNull EnumHand hand) {
            return hand == EnumHand.MAIN_HAND ? this.held : ItemStack.EMPTY;
        }

        @Override
        public boolean isSneaking() {
            return this.sneaking;
        }

        @Override
        public boolean isSpectator() {
            return false;
        }

        @Override
        public boolean isCreative() {
            return this.capabilities != null && this.capabilities.isCreativeMode;
        }
    }

    private static class TestWorld extends World {
        Map<BlockPos, IBlockState> states;
        Map<BlockPos, TileEntity> tiles;
        List<ItemStack> spawnedItems;

        TestWorld() {
            super(null, null, null, null, false);
        }

        void place(BlockPos pos, IBlockState state, TileEntity tile) {
            this.states.put(pos.toImmutable(), state);
            if (tile != null) {
                this.tiles.put(pos.toImmutable(), tile);
            }
        }

        @Override
        protected @NotNull IChunkProvider createChunkProvider() {
            return null;
        }

        @Override
        protected boolean isChunkLoaded(int x, int z, boolean allowEmpty) {
            return true;
        }

        @Override
        public boolean isBlockLoaded(@NotNull BlockPos pos) {
            return true;
        }

        @Override
        public @NotNull IBlockState getBlockState(@NotNull BlockPos pos) {
            return this.states.getOrDefault(pos, Blocks.AIR.getDefaultState());
        }

        @Override
        public @Nullable TileEntity getTileEntity(@NotNull BlockPos pos) {
            return this.tiles.get(pos);
        }

        @Override
        public void removeTileEntity(@NotNull BlockPos pos) {
            TileEntity removed = this.tiles.remove(pos);
            if (removed != null) {
                removed.invalidate();
            }
        }

        @Override
        public boolean setBlockToAir(@NotNull BlockPos pos) {
            return setBlockState(pos, Blocks.AIR.getDefaultState(), 3);
        }

        @Override
        public boolean setBlockState(@NotNull BlockPos pos, @NotNull IBlockState newState, int flags) {
            IBlockState oldState = getBlockState(pos);
            Block oldBlock = oldState.getBlock();
            Block newBlock = newState.getBlock();
            this.states.put(pos.toImmutable(), newState);
            if (oldBlock != newBlock && !this.isRemote) {
                oldBlock.breakBlock(this, pos, oldState);
            }
            return true;
        }

        @Override
        public boolean spawnEntity(@NotNull Entity entityIn) {
            if (entityIn instanceof EntityItem item) {
                this.spawnedItems.add(item.getItem().copy());
            }
            return true;
        }

        @Override
        public void playSound(@Nullable EntityPlayer player, @NotNull BlockPos pos, @NotNull SoundEvent soundIn,
                              @NotNull SoundCategory category, float volume, float pitch) {
        }

        @Override
        public void notifyNeighborsOfStateChange(@NotNull BlockPos pos, @NotNull Block blockType, boolean updateObservers) {
        }

        @Override
        public boolean checkLightFor(@NotNull net.minecraft.world.EnumSkyBlock lightType, @NotNull BlockPos pos) {
            return false;
        }

        @Override
        public void notifyBlockUpdate(@NotNull BlockPos pos, @NotNull IBlockState oldState,
                                      @NotNull IBlockState newState, int flags) {
        }

        @Override
        public void markChunkDirty(@NotNull BlockPos pos, @NotNull TileEntity unusedTileEntity) {
        }
    }
}
