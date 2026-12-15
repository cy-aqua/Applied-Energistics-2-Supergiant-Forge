package ae2.client.gui.me.search;

import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.client.gui.me.requester.GuiRequesterTerm;
import ae2.util.MockPinyin;
import ae2.util.PinyinSearchSupport.CachedText;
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
            var mod = new ModSearchPredicate("HUAXUE");
            assertTrue(mod.matchesDisplayName("\u5316\u5b66"));
            assertFalse(mod.matchesDisplayName("Chemistry"));
            assertTrue(mod.matchesDisplayName("\u5316\u5b66"));
            var search = new AEKeySearch();
            search.setSearchString("nonexistent|METD @minecraft &iron");
            assertTrue(search.matches(key));
            search.setSearchString("tieding @minecraft");
            assertTrue(search.matches(key));
            search.setSearchString("td &td");
            assertFalse(search.matches(key));
            var cache = new HashMap<AEKey, CachedText>(Map.of(key, new CachedText("\u5316\u5b66")));
            assertTrue(new TooltipsSearchPredicate("hua xue", cache).test(key));
            assertFalse(new TooltipsSearchPredicate("td", cache).test(key));
            var requester = GuiRequesterTerm.class.getDeclaredMethod("keyMatchesSearchQuery", AEKey.class, String.class);
            requester.setAccessible(true);
            assertTrue((boolean) requester.invoke(null, key, "td"));
            assertFalse((boolean) requester.invoke(null, null, "td"));
        }
    }
}
