package ae2.util;

import java.lang.reflect.Field;

/** Scoped substitute for the optional JEC entry point. */
public final class MockPinyin implements AutoCloseable {
    private final Field client;
    private final Object previous;
    static int calls;

    public MockPinyin() throws ReflectiveOperationException {
        client = PinyinSearchSupport.class.getDeclaredField("client");
        client.setAccessible(true);
        previous = client.get(null);
        client.set(null, new PinyinSearchSupport(MockPinyin.class.getName()));
        calls = 0;
    }

    public static boolean contains(String text, CharSequence query) {
        calls++;
        String term = query.toString();
        if (term.equals("broken")) {
            throw new NoClassDefFoundError("missing dictionary");
        }
        return text.contains("\u94c1\u952d") && (term.equals("td") || term.equals("tieding"))
            || text.contains("\u5316\u5b66") && term.equals("huaxue")
            || text.contains("me\u7535\u8def") && (term.equals("dl") || term.equals("\u7535lu"))
            || text.contains("me\u94c1\u952d") && term.equals("metd");
    }

    @Override
    public void close() throws IllegalAccessException {
        client.set(null, previous);
    }
}
