package ae2.container.implementations;

import ae2.api.util.ICustomName;
import ae2.container.guisync.DataSynchronization;
import ae2.container.guisync.GuiSync;
import ae2.util.ExternalCustomNameAdapter;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.world.IWorldNameable;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ContainerRenamerSyncTest {

    @Test
    void renamerHasNoFinalGuiSyncFields() {
        for (Field field : ContainerRenamer.class.getDeclaredFields()) {
            if (field.isAnnotationPresent(GuiSync.class)) {
                assertFalse(Modifier.isFinal(field.getModifiers()),
                    "ContainerRenamer @GuiSync field must not be final: " + field.getName());
            }
        }
    }

    @Test
    void dataSynchronizationSupportsChineseInitialNameAndReadyFlag() {
        RenamerSyncStub server = new RenamerSyncStub("合金冶炼炉·1号", true);
        RenamerSyncStub client = new RenamerSyncStub("", false);

        DataSynchronization serverSync = new DataSynchronization(server);
        DataSynchronization clientSync = new DataSynchronization(client);
        ByteBuf buffer = Unpooled.buffer();
        try {
            serverSync.writeFull(buffer);
            clientSync.readUpdate(buffer);
        } finally {
            buffer.release();
        }

        assertEquals("合金冶炼炉·1号", client.initialName);
        assertTrue(client.initialNameReady);
    }

    @Test
    void externalCustomNameAdapterSupportsGtStyleTileEntities() {
        GtLikeTile tile = new GtLikeTile();
        ICustomName adapter = ExternalCustomNameAdapter.of(tile);
        assertNotNull(adapter);
        assertFalse(adapter.hasCustomName());
        assertNull(adapter.getCustomName());

        adapter.setCustomNameFromRenamer("ME样板总成-中文名");
        assertTrue(adapter.hasCustomName());
        assertEquals("ME样板总成-中文名", adapter.getCustomName());
        assertEquals("ME样板总成-中文名", tile.getName());
        assertTrue(tile.dirtyCount > 0);

        adapter.setCustomNameFromRenamer("");
        assertFalse(adapter.hasCustomName());
        assertNull(adapter.getCustomName());

        DirectCustomNameTile direct = new DirectCustomNameTile();
        assertSame(direct, ExternalCustomNameAdapter.of(direct));

        assertNull(ExternalCustomNameAdapter.of(new TileEntity() {}));
    }

    private static final class RenamerSyncStub {
        @GuiSync(1)
        private String initialName;
        @GuiSync(2)
        private boolean initialNameReady;

        private RenamerSyncStub(String initialName, boolean initialNameReady) {
            this.initialName = initialName;
            this.initialNameReady = initialNameReady;
        }
    }

    public static final class GtLikeTile extends TileEntity implements IWorldNameable {
        @Nullable
        private String customName;
        private int dirtyCount;

        public void setCustomName(@Nullable String name) {
            this.customName = name;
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
            return new TextComponentString(getName());
        }

        @Override
        public void markDirty() {
            this.dirtyCount++;
        }
    }

    private static final class DirectCustomNameTile extends TileEntity implements ICustomName {
        @Nullable
        private String name;

        @Override
        public boolean hasCustomName() {
            return this.name != null;
        }

        @Override
        public @Nullable String getCustomName() {
            return this.name;
        }

        @Override
        public void setCustomName(@Nullable String customName) {
            this.name = customName;
        }
    }
}
