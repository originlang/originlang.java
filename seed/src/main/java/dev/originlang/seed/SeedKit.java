package dev.originlang.seed;

/** OriginLang Seed — 零依赖的最小种子骨架库。 */
public final class SeedKit {
    public static final String VERSION = "0.1.0";

    private SeedKit() {}

    public static String echo(String text) {
        return text;
    }
}
