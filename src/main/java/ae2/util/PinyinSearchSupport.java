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
        if (text.contains(term)) {
            return true;
        }
        var bridge = client;
        return bridge != null && bridge.matches(text, term);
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
