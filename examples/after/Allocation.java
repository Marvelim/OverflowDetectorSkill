public class Allocation {
    static byte[] guarded(int n) {
        if (n < 0 || n > Integer.MAX_VALUE / 2) throw new IllegalArgumentException();
        return new byte[n * 2];
    }

    static byte[] clamped(int n, int m) {
        if (m > 0) return new byte[(m & 15) * 3];
        return new byte[Math.max(n * 2, 0)];
    }

    static byte[] replaced(int n, int m) {
        return new byte[(m & 15) * 2];
    }

    static byte[] checked(int n) {
        return new byte[Math.multiplyExact(n, 2)];
    }

    static boolean withinLimit(int n, int limit) {
        return n * 2 + 1 < limit;
    }

    static byte[] raster(int width, int height) {
        return new byte[width * height];
    }
}
