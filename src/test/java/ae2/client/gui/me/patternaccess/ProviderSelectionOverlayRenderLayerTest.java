package ae2.client.gui.me.patternaccess;

import ae2.api.stacks.AEItemKey;
import ae2.client.gui.GuiRenderLayers;
import ae2.container.me.patternencode.ProviderDirectoryPage;
import ae2.core.network.clientbound.ProviderDirectoryPagePacket;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProviderSelectionOverlayRenderLayerTest {

    @BeforeAll
    static void bootstrap() {
        Bootstrap.register();
    }

    @Test
    void overlayClearsDepthBufferBeforeResettingGuiState() {
        List<String> steps = new ArrayList<>();
        GuiRenderLayers.prepareFloatingOverlayDepthLayer(
            () -> steps.add("clear-depth"),
            () -> steps.add("restore-gui-state"));

        assertEquals(List.of("clear-depth", "restore-gui-state"), steps);
        assertTrue(GuiRenderLayers.FLOATING_WINDOW > GuiRenderLayers.REPOSITORY_ITEM);
        assertTrue(GuiRenderLayers.TOOLTIP > GuiRenderLayers.FLOATING_WINDOW);
    }

    @Test
    void clientPageCachePreservesChineseNamesAndFallsBackWhenServerSentUnnamed() {
        ItemStack iconStack = new ItemStack(Items.DIAMOND);
        AEItemKey icon = AEItemKey.of(iconStack);

        ProviderDirectoryPage.Entry chineseEntry = new ProviderDirectoryPage.Entry(
            1L, icon, "电解产线1号", 9, 0, List.of(), true, false, 0, 0L, -1);
        assertEquals("电解产线1号", ProviderDirectoryPageCache.resolveClientDisplayName(chineseEntry));

        ProviderDirectoryPage.Entry unnamedEntry = new ProviderDirectoryPage.Entry(
            2L, icon, "unnamed.name", 7, 0, List.of(), true, false, 0, 0L, -1);
        String resolved = ProviderDirectoryPageCache.resolveClientDisplayName(unnamedEntry);
        assertFalse(resolved.equals("unnamed.name"));
        assertFalse(resolved.isEmpty());
    }

    @Test
    void directoryPagePacketPreservesChineseUtf8ProviderNames() {
        ItemStack iconStack = new ItemStack(Items.EMERALD);
        AEItemKey icon = AEItemKey.of(iconStack);
        String chineseName = "高压电炉·主产线（中文）";

        ProviderDirectoryPage page = new ProviderDirectoryPage(
            3, 1L, 5L, 0, 1,
            List.of(new ProviderDirectoryPage.Entry(
                42L, icon, chineseName, 18, 0, List.of(), true, false, 0, 0L, -1)));

        ProviderDirectoryPagePacket outgoing = new ProviderDirectoryPagePacket(page);
        ProviderDirectoryPagePacket incoming = new ProviderDirectoryPagePacket();
        ByteBuf buffer = Unpooled.buffer();
        try {
            outgoing.toBytes(buffer);
            incoming.fromBytes(buffer);
        } finally {
            buffer.release();
        }

        assertFalse(incoming.isMalformed());
        assertNotNull(incoming.page());
        assertEquals(1, incoming.page().entries().size());
        assertEquals(chineseName, incoming.page().entries().get(0).providerName());
    }
}
