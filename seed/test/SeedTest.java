package dev.originlang.seed;

/** 零依赖测试入口：javac 编译后直接 java 运行。 */
public final class SeedTest {
    private static int failures = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            System.err.println("FAIL: " + msg);
            failures++;
        }
    }

    public static void main(String[] args) {
        check("0.1.0".equals(SeedKit.VERSION), "version");
        check("originlang".equals(SeedKit.echo("originlang")), "echo");
        if (failures == 0) {
            System.out.println("Java seed: OK");
        } else {
            System.exit(1);
        }
    }
}
