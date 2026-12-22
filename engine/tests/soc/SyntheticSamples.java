package soc;

import java.nio.ByteBuffer;

/**
 * Synthetic Java methods exercising Stage 1 interval pruning, Stage 2 QF_BV
 * precision, Java shift masking, negative underflow, non-SSA reassignment,
 * and incomplete-patch bypasses.
 */
public final class SyntheticSamples {

    // 1. Safe (Stage 1): byte + short fits easily in int32
    public static byte[] safePrimitiveAdd(byte a, short b) {
        int sz = a + b;
        if (sz < 0) throw new IllegalArgumentException();
        return new byte[sz];
    }

    // 2. Safe (Stage 1): bitmask bounds operand to [0, 255]
    public static byte[] safeBitmaskShift(int x) {
        int masked = x & 0xff;
        return new byte[masked << 4];
    }

    // 3. Safe (Stage 1): bounded loop with narrowing
    public static byte[] safeLoopBound() {
        int sum = 0;
        for (int i = 0; i < 100; i++) {
            int sz = i * 4;
            sum = sz;
        }
        return new byte[sum];
    }

    // 4. Safe (Stage 2 UNSAT): sound * 2 wraparound guard
    public static byte[] safeMul2Guard(short[] input) {
        if (input.length * 2 < input.length) {
            throw new IllegalArgumentException();
        }
        return new byte[input.length * 2];
    }

    // 5. Buggy (Stage 2 SAT): bypassable * 4 wraparound guard
    public static byte[] buggyMul4GuardBypass(int[] input) {
        if (input.length * 4 < input.length) {
            throw new IllegalArgumentException();
        }
        return new byte[input.length * 4];
    }

    // 6. Buggy (Stage 2 SAT): left-shift overflow into ByteBuffer.allocate
    public static ByteBuffer buggyLeftShift(int n) {
        if (n < 0) throw new IllegalArgumentException();
        return ByteBuffer.allocate(n << 3);
    }

    // 7. Buggy (Stage 2 SAT): negative underflow in bounds check
    public static boolean buggyNegativeUnderflow(int a, int b, int limit) {
        if (a >= 0 || b >= 0) return false;
        return (a + b) <= limit;
    }

    // 8. Buggy (Stage 2 SAT): non-SSA reassignment invalidates earlier guard
    public static byte[] buggyReassignedAfterGuard(int n, int m) {
        if (n < 0 || n > 100) {
            throw new IllegalArgumentException();
        }
        n = m; // Earlier guard constrained old n, NOT reassigned n!
        return new byte[n * 4];
    }

    public static class BoundBase {
        public int getBound() {
            return 10;
        }
    }

    public static class BoundSub extends BoundBase {
        public int dynamicVal;

        @Override
        public int getBound() {
            return dynamicVal;
        }
    }

    // 9. Buggy (Stage 2 SAT): CHA must see BoundSub.getBound() override and not prune using BoundBase's [10, 10]
    public static byte[] buggyVirtualOverrideReturn(BoundBase b) {
        int n = b.getBound();
        return new byte[n * 4];
    }

    private static void mayThrowHelper(int x) {
        if (x < 0) {
            throw new IllegalStateException();
        }
    }

    // 10. Buggy (Stage 2 SAT): overflow inside catch block must be reachable via exception CFG edge
    public static byte[] buggyOverflowInCatchBlock(int x, int n) {
        try {
            mayThrowHelper(x);
            return new byte[1];
        } catch (RuntimeException e) {
            return new byte[n * 4];
        }
    }

    private static void swallowThrowHelper() {
        try {
            throw new IllegalStateException();
        } catch (IllegalStateException e) {
            return;
        }
    }

    // 11. Buggy (Stage 2 SAT): helper catching its own throw is NOT alwaysThrows, so branch does not exit
    public static byte[] buggyTryCatchNotAlwaysThrows(int n) {
        if (n < 0 || n > 100) {
            swallowThrowHelper();
        }
        return new byte[n * 4];
    }

    private static int hop3() { return 100; }
    private static int hop2() { return hop3() + 1; }
    private static int hop1() { return hop2() + 1; }

    // 12. Safe (Stage 1): 3-hop return-interval summary converges via descending fixpoint
    public static byte[] safeMultiHopReturnSummary() {
        int n = hop1();
        return new byte[n * 4];
    }
}
