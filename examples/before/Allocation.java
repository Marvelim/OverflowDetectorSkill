public class Allocation {
    static byte[] guarded(int n) {
        return new byte[n * 2];
    }

    static byte[] clamped(int n, int m) {
        return new byte[n * 2];
    }

    static byte[] replaced(int n, int m) {
        return new byte[(n | 15) * 2];
    }

    static byte[] checked(int n) {
        return new byte[n * 2];
    }

    static boolean withinLimit(int n, int limit) {
        return n * 2 + 1 < limit;
    }
}
