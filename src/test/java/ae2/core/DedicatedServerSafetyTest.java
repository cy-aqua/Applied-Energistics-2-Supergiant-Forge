package ae2.core;

import ae2.api.storage.cells.IBasicCellItem;
import ae2.client.gui.Icon;
import ae2.core.gui.PatternContainerGuiReturnContext;
import ae2.core.network.clientbound.MockExplosionPacket;
import ae2.core.network.serverbound.SwitchGuisPacket;
import ae2.items.misc.GenericResourcePackageItem;
import ae2.me.cluster.implementations.CraftingCPUCluster;
import ae2.tile.crafting.TileMolecularAssembler;
import io.netty.buffer.Unpooled;
import net.minecraft.client.Minecraft;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.init.Bootstrap;
import net.minecraft.inventory.Container;
import net.minecraft.inventory.IContainerListener;
import net.minecraft.inventory.IInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.util.NonNullList;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.tree.MethodInsnNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class DedicatedServerSafetyTest {
    @Test
    void tinyTntPacketStripsClientHandlerAndWritesServerCoordinates() throws NoSuchMethodException {
        var handler = MockExplosionPacket.class.getDeclaredMethod("handleClient", Minecraft.class);
        assertEquals(Side.CLIENT, handler.getAnnotation(SideOnly.class).value());
        var buffer = Unpooled.buffer();
        try {
            new MockExplosionPacket(-1.25, 64.5, 3.75).toBytes(buffer);
            assertEquals(-1.25, buffer.readDouble());
            assertEquals(64.5, buffer.readDouble());
            assertEquals(3.75, buffer.readDouble());
            assertFalse(buffer.isReadable());
        } finally {
            buffer.release();
        }
    }

    @Test
    void restoresListenerOnceAndResendsInventory() {
        Bootstrap.register();
        var container = new Container() {
            @Override public boolean canInteractWith(EntityPlayer player) { return true; }
            @Override public void removeListener(IContainerListener listener) { fail("Client-only method"); }
        };
        var listener = new IContainerListener() {
            int snapshots;
            public void sendAllContents(Container source, NonNullList<ItemStack> contents) { snapshots++; }
            public void sendSlotContents(Container source, int slot, ItemStack stack) {}
            public void sendWindowProperty(Container source, int id, int value) {}
            public void sendAllWindowProperties(Container source, IInventory inventory) {}
        };
        PatternContainerGuiReturnContext.rebindRestoredContainerListener(container, listener);
        PatternContainerGuiReturnContext.rebindRestoredContainerListener(container, listener);
        assertEquals(2, listener.snapshots);
        assertEquals(1, container.listeners.size());
        assertSame(listener, container.listeners.get(0));
    }

    @Test
    void displayNamesSurviveSideStripping() throws IOException, NoSuchMethodException {
        assertFalse(classBytes(IBasicCellItem.class).contains("getLocal"));
        assertFalse(classBytes(GenericResourcePackageItem.class).contains("net/minecraft/client/resources/I18n"));
        assertNull(GenericResourcePackageItem.class.getDeclaredMethod("getItemStackDisplayName", ItemStack.class)
            .getAnnotation(SideOnly.class));
    }

    @Test
    void bothReturnPathsAvoidClientOnlyRemoval() throws IOException {
        assertFalse(classBytes(PatternContainerGuiReturnContext.class).contains("removeListener"));
        assertFalse(classBytes(SwitchGuisPacket.class).contains("removeListener"));
    }

    @Test
    void renderingIsClientOnlyButCpuIconMetadataIsShared() throws ReflectiveOperationException {
        assertEquals(Side.CLIENT, TileMolecularAssembler.class.getDeclaredField("animationStatus")
            .getAnnotation(SideOnly.class).value());
        for (var method : TileMolecularAssembler.class.getDeclaredMethods()) {
            if (method.getName().endsWith("AnimationStatus")) {
                assertEquals(Side.CLIENT, method.getAnnotation(SideOnly.class).value());
            }
        }
        assertEquals(Side.CLIENT, Icon.class.getMethod("getBlitter").getAnnotation(SideOnly.class).value());
        for (String name : new String[]{"getFocusedCpuListBackgroundIcon", "getUnfocusedCpuListBackgroundIcon"}) {
            var method = CraftingCPUCluster.class.getMethod(name);
            assertNull(method.getAnnotation(SideOnly.class));
            assertEquals(Icon.class, method.getReturnType());
        }
    }

    // Match ASCII constant-pool references without loading client dependencies.
    private static String classBytes(Class<?> owner) throws IOException {
        try (var input = owner.getResourceAsStream(owner.getSimpleName() + ".class")) {
            assertNotNull(input);
            return new String(input.readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }
}
