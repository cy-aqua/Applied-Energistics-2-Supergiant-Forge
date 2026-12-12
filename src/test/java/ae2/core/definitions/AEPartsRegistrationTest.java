package ae2.core.definitions;

import ae2.api.ids.AEPartIds;
import ae2.api.util.AEColor;
import ae2.core.AEConfig;
import net.minecraft.init.Bootstrap;
import net.minecraft.item.Item;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.event.RegistryEvent;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.IFMLSidedHandler;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.registries.IForgeRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AEPartsRegistrationTest {
    private static Object previousSide;

    @BeforeAll
    static void bootstrap() throws Exception {
        var side = FMLCommonHandler.class.getDeclaredField("sidedDelegate");
        side.setAccessible(true);
        previousSide = side.get(FMLCommonHandler.instance());
        if (previousSide == null) {
            side.set(FMLCommonHandler.instance(), Proxy.newProxyInstance(IFMLSidedHandler.class.getClassLoader(),
                new Class<?>[]{IFMLSidedHandler.class}, (p, m, a) -> m.getName().equals("getSide") ? Side.SERVER : null));
        }
        Bootstrap.register();
        AEConfig.init();
    }

    @AfterAll
    static void cleanup() throws Exception {
        var side = FMLCommonHandler.class.getDeclaredField("sidedDelegate");
        side.setAccessible(true);
        side.set(FMLCommonHandler.instance(), previousSide);
    }

    @SuppressWarnings("unchecked")
    private static RegistryEvent.Register<Item> capturingEvent(List<Item> registered) {
        IForgeRegistry<Item> registry = (IForgeRegistry<Item>) Proxy.newProxyInstance(
            IForgeRegistry.class.getClassLoader(),
            new Class<?>[]{IForgeRegistry.class},
            (proxy, method, args) -> {
                if ("register".equals(method.getName()) && args != null && args.length == 1) {
                    registered.add((Item) args[0]);
                }
                return null;
            });
        return new RegistryEvent.Register<>(new ResourceLocation("minecraft", "items"), registry);
    }

    @Test
    void nonNullPartsStripsNullDefinitions() {
        ItemDefinition<?>[] filtered = AEParts.nonNullParts(
            AEParts.ME_P2P_TUNNEL,
            null,
            AEParts.GTEU_P2P_TUNNEL,
            null
        );

        assertEquals(2, filtered.length);
        assertEquals(AEParts.ME_P2P_TUNNEL, filtered[0]);
        assertEquals(AEParts.GTEU_P2P_TUNNEL, filtered[1]);
    }

    @Test
    void registerPartsSkipsNullEntries() {
        List<Item> registered = new ArrayList<>();
        RegistryEvent.Register<Item> event = capturingEvent(registered);

        AEParts.registerParts(event, new ItemDefinition<?>[]{
            AEParts.ME_P2P_TUNNEL,
            null,
            AEParts.GTEU_P2P_TUNNEL
        });

        assertEquals(List.of(AEParts.ME_P2P_TUNNEL.item(), AEParts.GTEU_P2P_TUNNEL.item()), registered);
    }

    @Test
    void allAndRegisterSucceedWithoutIc2() {
        assertNull(AEParts.IC2_P2P_TUNNEL);

        ItemDefinition<?>[] all = AEParts.all();
        assertTrue(all.length > 0);
        for (ItemDefinition<?> definition : all) {
            assertNotNull(definition);
            assertNotNull(definition.item());
            assertFalse(AEPartIds.IC2_P2P_TUNNEL.equals(definition.id()));
        }

        List<Item> registered = new ArrayList<>();
        AEParts.register(capturingEvent(registered));

        int expectedCount = all.length + AEParts.COLORED_PARTS.size() * AEColor.VALUES.length;
        assertEquals(expectedCount, registered.size());
        for (Item item : registered) {
            assertNotNull(item);
            assertFalse(AEPartIds.IC2_P2P_TUNNEL.equals(item.getRegistryName()));
        }
        assertTrue(registered.contains(AEParts.GTEU_P2P_TUNNEL.item()));
    }
}
