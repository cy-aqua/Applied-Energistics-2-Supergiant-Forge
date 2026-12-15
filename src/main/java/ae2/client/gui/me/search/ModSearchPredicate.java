package ae2.client.gui.me.search;

import ae2.api.stacks.AEKey;
import ae2.util.PinyinSearchSupport;
import ae2.util.Platform;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;

final class ModSearchPredicate implements Predicate<AEKey> {
    private final String term;
    // Key by the current display text so a translated or renamed mod cannot reuse a stale value.
    private final Map<String, PinyinSearchSupport.CachedText> names = new HashMap<>();

    public ModSearchPredicate(String term) {
        this.term = normalize(term);
    }

    private static String normalize(String input) {
        return input.toLowerCase(Locale.ROOT);
    }

    @Override
    public boolean test(AEKey what) {
        String modId = what.getModId();
        if (modId.contains(term)) {
            return true;
        }

        return matchesDisplayName(Platform.getModName(modId));
    }

    boolean matchesDisplayName(String modName) {
        return names.computeIfAbsent(modName, name -> new PinyinSearchSupport.CachedText(normalize(name)))
            .contains(term);
    }
}
