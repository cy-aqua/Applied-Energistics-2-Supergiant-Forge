package ae2.client.gui.me.search;

import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.client.gui.me.requester.GuiRequesterTerm;
import ae2.util.MockPinyin;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PinyinPredicateTest {
    @Test
    void searchSyntaxAndRequesterKeyUseLocalizedNames() throws Exception {
        Bootstrap.register();
        var key = AEItemKey.of(new ItemStack(Items.IRON_INGOT).setStackDisplayName("ME\u94c1\u952d"));
        try (var ignored = new MockPinyin()) {
            assertTrue(new ModSearchPredicate("HUAXUE").matchesDisplayName("\u5316\u5b66"));
            var search = new AEKeySearch();
            search.setSearchString("nonexistent|METD @minecraft &iron");
            assertTrue(search.matches(key));
            search.setSearchString("tieding @minecraft");
            assertTrue(search.matches(key));
            search.setSearchString("td &td");
            assertFalse(search.matches(key));
            assertTrue(new TooltipsSearchPredicate("hua xue", new HashMap<>(Map.of(key, "\u5316\u5b66"))).test(key));
            var requester = GuiRequesterTerm.class.getDeclaredMethod("keyMatchesSearchQuery", AEKey.class, String.class);
            requester.setAccessible(true);
            assertTrue((boolean) requester.invoke(null, key, "td"));
            assertFalse((boolean) requester.invoke(null, null, "td"));
        }
    }
}
