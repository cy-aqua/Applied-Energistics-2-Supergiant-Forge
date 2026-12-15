package ae2.util;

import ae2.api.config.AdvancedMemoryCardStatusFilter;
import ae2.api.config.CellTerminalSearchMode;
import ae2.client.gui.cellterminal.widget.CellTerminalSearchQuery;
import ae2.client.gui.widgets.CraftingCpuSearch;
import ae2.items.tools.advancedmemorycard.AdvancedMemoryCardFilterLogic;
import ae2.items.tools.advancedmemorycard.AdvancedMemoryCardP2PEntry;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class PinyinSearchSupportTest {
    private static final String IRON = "\u94c1\u952d";

    @Test
    void serverDefaultAndAbsentOrIncompatibleClientRemainLiteral() {
        assertNull(getClient());
        assertTrue(PinyinSearchSupport.contains(IRON, IRON));
        assertFalse(PinyinSearchSupport.contains(IRON, "td"));
        assertNull(getClient());
        for (String type : List.of("missing.jec.Match", String.class.getName())) {
            var bridge = new PinyinSearchSupport(type);
            assertFalse(bridge.matches(IRON, "td"));
            assertFalse(bridge.matches(IRON, "td"));
        }
    }

    private Object getClient() {
        try {
            var field = PinyinSearchSupport.class.getDeclaredField("client");
            field.setAccessible(true);
            return field.get(null);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void literalWinsAndBrokenBridgeIsDisabled() throws Exception {
        try (var ignored = new MockPinyin()) {
            assertTrue(PinyinSearchSupport.contains("broken", "broken"));
            assertTrue(PinyinSearchSupport.contains(IRON, ""));
            assertEquals(0, MockPinyin.calls);
            assertTrue(PinyinSearchSupport.contains("me" + IRON, "metd"));
            assertFalse(PinyinSearchSupport.contains(IRON, "broken"));
            assertFalse(PinyinSearchSupport.contains(IRON, "td"));
            assertTrue(PinyinSearchSupport.contains(IRON, IRON));
            assertEquals(2, MockPinyin.calls);
        }
    }

    @Test
    void asciiTargetsSkipJecEvenOnMisses() throws Exception {
        try (var ignored = new MockPinyin()) {
            String text = "iron ingot\177";
            assertFalse(PinyinSearchSupport.contains(text, "td"));
            assertFalse(new PinyinSearchSupport.CachedText(text).contains("td"));
            assertTrue(PinyinSearchSupport.contains(text, "iron"));
            assertEquals(0, MockPinyin.calls);
        }
    }

    @Test
    void nonAsciiQueriesKeepLiteralMatchesAndSkipJecOnMisses() throws Exception {
        try (var ignored = new MockPinyin()) {
            String term = "\u7535\u8def";
            assertFalse(PinyinSearchSupport.contains(IRON, term));
            assertFalse(new PinyinSearchSupport.CachedText(IRON).contains(term));
            assertTrue(new PinyinSearchSupport.CachedText("me" + term).contains(term));
            assertEquals(0, MockPinyin.calls);
        }
    }

    @Test
    void mixedTextStillUsesJecForInitialsAndMixedQueries() throws Exception {
        try (var ignored = new MockPinyin()) {
            String text = "me\u7535\u8def";
            var cached = new PinyinSearchSupport.CachedText(text);
            for (String query : List.of("dl", "\u7535lu")) {
                assertTrue(PinyinSearchSupport.contains(text, query));
                assertTrue(cached.contains(query));
            }
            assertEquals(4, MockPinyin.calls);
        }
    }

    @Test
    void cpuPrefixesStillSelectTheCorrectField() throws Exception {
        try (var ignored = new MockPinyin()) {
            assertTrue(CraftingCpuSearch.matches("#TD", IRON, null));
            assertFalse(CraftingCpuSearch.matches("$td", IRON, null));
            assertTrue(CraftingCpuSearch.matches("$tieding", null, IRON));
            assertFalse(CraftingCpuSearch.matches("#td", null, IRON));
            assertTrue(CraftingCpuSearch.matches("td", null, IRON));
            assertFalse(CraftingCpuSearch.matches("$", IRON, IRON));
        }
    }

    @Test
    void cellSupportsPlainAndContainsButKeepsWildcardsAndEqualityLiteral() throws Exception {
        var source = new CellTerminalSearchQuery.SearchSource() {
            public CellTerminalSearchMode mode() { return CellTerminalSearchMode.MIXED; }
            public boolean supportsField(String field) { return true; }
            public List<String> getValues(String field) { return List.of(IRON); }
        };
        try (var ignored = new MockPinyin()) {
            assertTrue(CellTerminalSearchQuery.parse("$name:TD tieding").matches(source));
            assertTrue(CellTerminalSearchQuery.parse("?$name ~ td").matches(source));
            assertFalse(CellTerminalSearchQuery.parse("?$name = td").matches(source));
            assertFalse(CellTerminalSearchQuery.parse("?$name ~ td*").matches(source));
            assertTrue(CellTerminalSearchQuery.parse("?$name = " + IRON).matches(source));
        }
    }

    @Test
    void memoryCardKeepsHexFrequencyAndSearchesVisibleName() throws Exception {
        var entry = new AdvancedMemoryCardP2PEntry(1, new ResourceLocation("ae2", "test"), "test",
            null, true, (short) 10, false, false, 0, BlockPos.ORIGIN, null);
        try (var ignored = new MockPinyin()) {
            for (String term : List.of("TD", "000a", "tieding")) {
                var filter = new AdvancedMemoryCardFilterLogic.Filter(AdvancedMemoryCardStatusFilter.ANY, Set.of(), term);
                assertEquals(List.of(entry), AdvancedMemoryCardFilterLogic.filter(List.of(entry), filter, e -> IRON));
            }
        }
    }
}
