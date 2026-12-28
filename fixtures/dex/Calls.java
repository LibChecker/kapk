package dev.kapk.fixture;

public final class Calls {
    private final String key;

    public Calls(String key) { this.key = key; }
    public String key() { return this.key; }
    public static String used(String text) { return text; }
    public static String used(long number) { return "unused overload"; }
    public static String invoke() { return used("marker"); }
    public static int[] array() { return new int[] {0x0071001a, 0x001b0077, 6, 8, 10, 12, 14, 16, 18}; }
    public static int dense(int x) {
        switch (x) {
            case 0: return 7;
            case 1: return 9;
            case 2: return 33;
            case 3: return 8;
            default: return -1;
        }
    }
    public static int sparse(int x) {
        switch (x) {
            case -100000: return 1;
            case 42000: return 2;
            case 1000000: return 3;
            default: return 0;
        }
    }
    public static native void noCode();
}

final class StringOnly {
    static String value() { return "split-marker"; }
}

final class CallOnly {
    static String value(String input) { return Calls.used(input); }
}

final class Both {
    static String marker() { return "split-marker"; }
    static String call(String input) { return Calls.used(input); }
}
