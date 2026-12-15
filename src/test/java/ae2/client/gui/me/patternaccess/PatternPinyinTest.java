package ae2.client.gui.me.patternaccess;

import ae2.api.implementations.blockentities.PatternContainerGroup;
import ae2.util.MockPinyin;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.util.text.TextComponentString;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PatternPinyinTest {
    @Test
    @SuppressWarnings("unchecked")
    void groupAndCachedInputOutputFiltersCombine() throws Exception {
        Bootstrap.register();
        var support = new PatternAccessDisplaySupport(9, () -> null, "test");
        var group = new PatternContainerGroup(null, new TextComponentString("\u5316\u5b66"), List.of());
        var slots = new Int2ObjectOpenHashMap<ItemStack>();
        slots.put(0, new ItemStack(Items.PAPER));
        slots.put(1, new ItemStack(Items.BOOK));
        support.postFullUpdate(1, 0, false, false, false, group, 2, slots);
        // Supply decoded search text without creating a world or registering pattern decoders.
        var cache = PatternAccessDisplaySupport.class.getDeclaredField("patternSearchText");
        cache.setAccessible(true);
        var data = Class.forName(PatternAccessDisplaySupport.class.getName() + "$PatternSearchData")
            .getDeclaredConstructor(String.class, String.class);
        data.setAccessible(true);
        ((Map<ItemStack, Object>) cache.get(support)).put(slots.get(0), data.newInstance("\u94c1\u952d", "\u5316\u5b66"));
        ((Map<ItemStack, Object>) cache.get(support)).put(slots.get(1), data.newInstance("water", "steam"));
        try (var ignored = new MockPinyin()) {
            support.refreshList("", "TD", "");
            var entry = support.getGroupEntries(group).iterator().next();
            assertTrue(entry.isSlotMatched(0));
            assertFalse(entry.isSlotMatched(1));
            support.refreshList("", "", "steam");
            assertFalse(entry.isSlotMatched(0));
            assertTrue(entry.isSlotMatched(1));
            support.refreshList("huaxue", "TD", "huaxue");
            assertEquals(2, support.rows().size());
            support.refreshList("huaxue", "huaxue", "td");
            assertTrue(support.rows().isEmpty());
        }
    }
}
