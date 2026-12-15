package ae2.util;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/** Optional fallback for normalized, human-readable search terms. */
public final class PinyinSearchSupport {
    // Only AppEngClient installs a bridge. Shared filters on dedicated servers stay literal.
    private static volatile PinyinSearchSupport client;

    private final String matchClass;
    private volatile boolean resolved;
    private volatile MethodHandle matcher;

    PinyinSearchSupport(String matchClass) {
        this.matchClass = matchClass;
    }

    public static void enableClient() {
        client = new PinyinSearchSupport("me.towdium.jecharacters.util.Match");
    }

    public static boolean contains(String text, String term) {
        return contains(text, term, null);
    }

    private static boolean contains(String text, String term, CachedText cached) {
        if (text.contains(term)) {
            return true;
        }
        var bridge = client;
        return bridge != null && hasAscii(term)
            && (cached == null ? hasNonAscii(text) : cached.nonAscii)
            && bridge.matches(text, term);
    }

    // Keep the full ASCII range for mixed queries and all non-ASCII targets for custom dictionaries.
    private static boolean hasAscii(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) <= 0x7f) return true;
        }
        return false;
    }

    private static boolean hasNonAscii(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) > 0x7f) return true;
        }
        return false;
    }

    /** Reuse the character scan for normalized text that already has a cache lifetime. */
    public static final class CachedText {
        private final String text;
        private final boolean nonAscii;

        public CachedText(String text) {
            this.text = text;
            this.nonAscii = hasNonAscii(text);
        }

        public boolean contains(String term) {
            return PinyinSearchSupport.contains(text, term, this);
        }
    }

    private synchronized void resolve() {
        if (resolved) {
            return;
        }
        try {
            var type = Class.forName(matchClass, false, PinyinSearchSupport.class.getClassLoader());
            matcher = MethodHandles.publicLookup().findStatic(type, "contains",
                MethodType.methodType(boolean.class, String.class, CharSequence.class));
        } catch (ReflectiveOperationException | LinkageError | RuntimeException ignored) {
            // JEC may be absent or expose a different API. Cache that result too.
        }
        resolved = true;
    }

    boolean matches(String text, String term) {
        if (!resolved) {
            resolve();
        }
        var handle = matcher;
        if (handle == null) {
            return false;
        }
        try {
            return (boolean) handle.invokeExact(text, (CharSequence) term);
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable ignored) {
            // Avoid repeated failures in large inventories, including missing transitive dependencies.
            matcher = null;
            return false;
        }
    }
}
