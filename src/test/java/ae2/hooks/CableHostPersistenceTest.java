package ae2.hooks;

import ae2.api.networking.IManagedGridNode;
import ae2.api.util.AEColor;
import ae2.core.definitions.AEBlocks;
import ae2.core.definitions.AEParts;
import ae2.items.parts.PartItem;
import ae2.me.GridNode;
import ae2.me.ManagedGridNode;
import ae2.parts.storagebus.StorageBusPart;
import ae2.tile.grid.AENetworkedInvTile;
import ae2.tile.networking.TileCableBus;
import ae2.tile.networking.TileWirelessAccessPoint;
import ae2.util.HeightTestWorld;
import ae2.util.inv.AppEngInternalInventory;
import io.netty.buffer.Unpooled;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.network.PacketBuffer;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraftforge.fml.common.Loader;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Collections;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class CableHostPersistenceTest {
    private static AutoCloseable bootstrap;
    private static Object previousMods;

    @BeforeAll
    static void setup() throws Exception {
        var mods = Loader.class.getDeclaredField("namedMods");
        mods.setAccessible(true);
        previousMods = mods.get(Loader.instance());
        if (previousMods == null) {
            mods.set(Loader.instance(), Collections.emptyMap());
        }
        bootstrap = HeightTestWorld.bootstrap();
    }

    @AfterAll
    static void teardown() throws Exception {
        var mods = Loader.class.getDeclaredField("namedMods");
        mods.setAccessible(true);
        mods.set(Loader.instance(), previousMods);
        bootstrap.close();
    }

    private static void set(Class<?> owner, Object target, String name, Object value) throws Exception {
        var field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    // TickHandler destroys the raw node directly, leaving it referenced by the managed wrapper.
    private static void attachDestroyedNode(IManagedGridNode managed) throws Exception {
        var raw = new GridNode(null, managed, (owner, node) -> {}, Set.of());
        set(ManagedGridNode.class, managed, "initData", null);
        set(ManagedGridNode.class, managed, "node", raw);
        raw.destroy();
        assertThrows(IllegalStateException.class, raw::grid);
    }

    @Test
    void sidePartAndCenterSurviveShutdownSaveAndNeighborCallback() throws Exception {
        var host = new TileCableBus();
        host.setWorld(WrenchDismantleDropTest.newTestWorld());
        var cable = host.addPart(AEParts.COVERED_CABLE.item(AEColor.BLUE), null, null);
        var bus = host.addPart(AEParts.STORAGE_BUS.item(), EnumFacing.NORTH, null);
        assertNotNull(cable);
        assertNotNull(bus);
        attachDestroyedNode(cable.getMainNode());
        attachDestroyedNode(bus.getMainNode());
        bus.onNeighborChanged(host.getWorld(), host.getPos(), host.getPos().north());
        assertFalse(bus.getMainNode().isReady());
        assertNull(bus.getMainNode().getGrid());
        bus.getMainNode().ifPresent((grid, node) -> fail("Destroyed grid callback"));

        var packet = new PacketBuffer(Unpooled.buffer());
        try {
            cable.writeToStream(packet);
            cable.readFromStream(packet);
            assertEquals(0, packet.readableBytes());
        } finally {
            packet.release();
        }
        var tag = new NBTTagCompound();
        host.saveAdditional(tag);
        assertEquals("ae2:blue_covered_cable", tag.getCompoundTag("cable").getString("id"));
        assertEquals("ae2:storage_bus", tag.getCompoundTag("north").getString("id"));
        assertTrue(tag.getCompoundTag("north").hasKey("priority"));
    }

    @Test
    void brokenVisualWriterCannotDiscardAuthoritativePartData() {
        var item = new PartItem<>(StorageBusPart.class, definition -> new StorageBusPart(definition) {
            @Override
            public void writeVisualStateToNBT(NBTTagCompound data) {
                data.setBoolean("partial", true);
                throw new IllegalStateException("test visual failure");
            }
        });
        item.setRegistryName("ae2", "test_storage_bus");
        var host = new TileCableBus();
        assertNotNull(host.addPart(item, EnumFacing.WEST, null));
        var tag = new NBTTagCompound();
        host.saveAdditional(tag);
        var west = tag.getCompoundTag("west");
        assertEquals("ae2:test_storage_bus", west.getString("id"));
        assertTrue(west.hasKey("priority"));
        assertFalse(west.hasKey("visual"));
    }

    @Test
    void accessPointStillSavesInventoryWithDestroyedNode() throws Exception {
        // Bypass the booster filter constructor, which requires Forge runtime enum injection.
        var accessPoint = HeightTestWorld.allocate(TileWirelessAccessPoint.class);
        set(AENetworkedInvTile.class, accessPoint, "mainNode",
            new ManagedGridNode(accessPoint, (owner, node) -> {}));
        var inventory = new AppEngInternalInventory(accessPoint, 1);
        var items = new NBTTagList();
        items.appendTag(new ItemStack(Items.PAPER, 3).writeToNBT(new NBTTagCompound()));
        var input = new NBTTagCompound();
        input.setTag("inv", items);
        inventory.readFromNBT(input, "inv");
        set(TileWirelessAccessPoint.class, accessPoint, "inv", inventory);
        accessPoint.setOrientation(EnumFacing.NORTH, EnumFacing.UP);
        attachDestroyedNode(accessPoint.getMainNode());
        var tag = new NBTTagCompound();
        accessPoint.saveAdditional(tag);
        assertFalse(tag.hasKey("visual"));
        assertEquals(3, tag.getTagList("inv", 10).getCompoundTagAt(0).getByte("Count"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void emptyOrUnreadableHostSurvivesFirstTick(boolean invalidPart) throws Exception {
        var world = WrenchDismantleDropTest.newTestWorld();
        var host = new TileCableBus();
        host.setWorld(world);
        world.place(BlockPos.ORIGIN, AEBlocks.CABLE_BUS.block().getDefaultState(), host);
        if (invalidPart) {
            var part = new NBTTagCompound();
            part.setString("id", "ae2:missing_cable");
            var data = new NBTTagCompound();
            data.setTag("cable", part);
            host.loadTag(data);
        }
        assertTrue(host.isEmpty());
        host.onReady();
        assertSame(host, world.getTileEntity(BlockPos.ORIGIN));
        assertSame(AEBlocks.CABLE_BUS.block(), world.getBlockState(BlockPos.ORIGIN).getBlock());
        assertTrue(host.getCableBus().isInWorld());
    }
}
