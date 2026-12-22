package soc;

import java.math.BigInteger;

/**
 * Exact mathematical integer interval [lo, hi] over Z U {-inf, +inf}.
 * Uses BigInteger bounds for finite values so intermediate arithmetic never wraps.
 */
public final class Interval {

    public static final BigInteger INT_MIN = BigInteger.valueOf(Integer.MIN_VALUE);
    public static final BigInteger INT_MAX = BigInteger.valueOf(Integer.MAX_VALUE);

    public static final Interval BOT = new Interval(null, null, true);
    public static final Interval TOP = new Interval(null, null, false);
    public static final Interval INT_RANGE = of(Integer.MIN_VALUE, Integer.MAX_VALUE);
    public static final Interval NON_NEG_INT = of(0, Integer.MAX_VALUE);
    public static final Interval BYTE_RANGE = of(Byte.MIN_VALUE, Byte.MAX_VALUE);
    public static final Interval SHORT_RANGE = of(Short.MIN_VALUE, Short.MAX_VALUE);
    public static final Interval CHAR_RANGE = of(Character.MIN_VALUE, Character.MAX_VALUE);
    public static final Interval BOOL_RANGE = of(0, 1);

    // null lo means -inf; null hi means +inf
    public final BigInteger lo;
    public final BigInteger hi;
    public final boolean isBottom;

    private Interval(BigInteger lo, BigInteger hi, boolean isBottom) {
        this.lo = lo;
        this.hi = hi;
        this.isBottom = isBottom;
    }

    public static Interval of(long v) {
        BigInteger b = BigInteger.valueOf(v);
        return new Interval(b, b, false);
    }

    public static Interval of(long lo, long hi) {
        if (lo > hi) {
            return BOT;
        }
        return new Interval(BigInteger.valueOf(lo), BigInteger.valueOf(hi), false);
    }

    public static Interval of(BigInteger lo, BigInteger hi) {
        if (lo != null && hi != null && lo.compareTo(hi) > 0) {
            return BOT;
        }
        return new Interval(lo, hi, false);
    }

    public boolean isConst() {
        return !isBottom && lo != null && hi != null && lo.equals(hi);
    }

    public boolean fitsInt32() {
        return isBottom || (lo != null && hi != null && lo.compareTo(INT_MIN) >= 0 && hi.compareTo(INT_MAX) <= 0);
    }

    /**
     * Soundly models 32-bit signed int storage after a JVM int operation:
     * if exact mathematical result fits in 32-bit int, keep exact interval;
     * otherwise wraparound occurred so the stored int can be anywhere in INT_RANGE.
     */
    public Interval wrapToInt32() {
        if (isBottom) {
            return BOT;
        }
        if (fitsInt32()) {
            return this;
        }
        return INT_RANGE;
    }

    public Interval join(Interval o) {
        if (this.isBottom) return o;
        if (o.isBottom) return this;
        BigInteger nLo = (this.lo == null || o.lo == null) ? null : this.lo.min(o.lo);
        BigInteger nHi = (this.hi == null || o.hi == null) ? null : this.hi.max(o.hi);
        return of(nLo, nHi);
    }

    public Interval meet(Interval o) {
        if (this.isBottom || o.isBottom) return BOT;
        BigInteger nLo = (this.lo == null) ? o.lo : (o.lo == null ? this.lo : this.lo.max(o.lo));
        BigInteger nHi = (this.hi == null) ? o.hi : (o.hi == null ? this.hi : this.hi.min(o.hi));
        return of(nLo, nHi);
    }

    public Interval widen(Interval next) {
        if (this.isBottom) return next;
        if (next.isBottom) return this;
        BigInteger nLo = (next.lo == null || (this.lo != null && next.lo.compareTo(this.lo) < 0))
                ? null : this.lo;
        BigInteger nHi = (next.hi == null || (this.hi != null && next.hi.compareTo(this.hi) > 0))
                ? null : this.hi;
        return of(nLo, nHi);
    }

    public Interval narrow(Interval next) {
        if (this.isBottom || next.isBottom) return BOT;
        BigInteger nLo = (this.lo == null) ? next.lo : this.lo;
        BigInteger nHi = (this.hi == null) ? next.hi : this.hi;
        return of(nLo, nHi);
    }

    public Interval neg() {
        if (isBottom) return BOT;
        BigInteger nLo = (hi == null) ? null : hi.negate();
        BigInteger nHi = (lo == null) ? null : lo.negate();
        return of(nLo, nHi);
    }

    public Interval add(Interval o) {
        if (isBottom || o.isBottom) return BOT;
        BigInteger nLo = (lo == null || o.lo == null) ? null : lo.add(o.lo);
        BigInteger nHi = (hi == null || o.hi == null) ? null : hi.add(o.hi);
        return of(nLo, nHi);
    }

    public Interval sub(Interval o) {
        return add(o.neg());
    }

    public Interval mul(Interval o) {
        if (isBottom || o.isBottom) return BOT;
        if ((isConst() && lo.signum() == 0) || (o.isConst() && o.lo.signum() == 0)) {
            return of(0);
        }
        if (lo == null || hi == null || o.lo == null || o.hi == null) {
            return TOP;
        }
        BigInteger p1 = lo.multiply(o.lo);
        BigInteger p2 = lo.multiply(o.hi);
        BigInteger p3 = hi.multiply(o.lo);
        BigInteger p4 = hi.multiply(o.hi);
        BigInteger nLo = p1.min(p2).min(p3).min(p4);
        BigInteger nHi = p1.max(p2).max(p3).max(p4);
        return of(nLo, nHi);
    }

    public Interval div(Interval o) {
        if (isBottom || o.isBottom) return BOT;
        if (o.isConst() && o.lo.signum() == 0) return BOT;
        if (lo == null || hi == null || o.lo == null || o.hi == null) {
            return INT_RANGE;
        }
        if (o.lo.signum() <= 0 && o.hi.signum() >= 0) {
            // Divisor spans zero -> conservative bound by max(|lo|, |hi|)
            BigInteger m = lo.abs().max(hi.abs());
            return of(m.negate(), m);
        }
        BigInteger p1 = lo.divide(o.lo);
        BigInteger p2 = lo.divide(o.hi);
        BigInteger p3 = hi.divide(o.lo);
        BigInteger p4 = hi.divide(o.hi);
        return of(p1.min(p2).min(p3).min(p4), p1.max(p2).max(p3).max(p4));
    }

    public Interval rem(Interval o) {
        if (isBottom || o.isBottom) return BOT;
        if (o.isConst() && o.lo.signum() == 0) return BOT;
        if (o.lo == null || o.hi == null) {
            return INT_RANGE;
        }
        BigInteger maxAbs = o.lo.abs().max(o.hi.abs()).subtract(BigInteger.ONE);
        if (maxAbs.signum() < 0) return of(0);
        BigInteger rLo = (lo != null && lo.signum() >= 0) ? BigInteger.ZERO : maxAbs.negate();
        BigInteger rHi = (hi != null && hi.signum() <= 0) ? BigInteger.ZERO : maxAbs;
        return of(rLo, rHi);
    }

    /**
     * Exact mathematical value of a << (b & 31) before 32-bit truncation.
     */
    public Interval shlExact(Interval b) {
        if (isBottom || b.isBottom) return BOT;
        int minShift;
        int maxShift;
        if (b.isConst()) {
            int s = b.lo.intValue() & 31;
            minShift = s;
            maxShift = s;
        } else if (b.lo != null && b.hi != null
                && b.lo.compareTo(BigInteger.ZERO) >= 0
                && b.hi.compareTo(BigInteger.valueOf(31)) <= 0) {
            minShift = b.lo.intValue();
            maxShift = b.hi.intValue();
        } else {
            minShift = 0;
            maxShift = 31;
        }
        Interval factor = of(1L << minShift, 1L << maxShift);
        return this.mul(factor);
    }

    public Interval shr(Interval b) {
        if (isBottom || b.isBottom) return BOT;
        if (lo == null || hi == null) return INT_RANGE;
        int minShift = 0;
        int maxShift = 31;
        if (b.isConst()) {
            minShift = maxShift = b.lo.intValue() & 31;
        } else if (b.lo != null && b.hi != null
                && b.lo.compareTo(BigInteger.ZERO) >= 0
                && b.hi.compareTo(BigInteger.valueOf(31)) <= 0) {
            minShift = b.lo.intValue();
            maxShift = b.hi.intValue();
        }
        BigInteger c1 = lo.shiftRight(minShift);
        BigInteger c2 = lo.shiftRight(maxShift);
        BigInteger c3 = hi.shiftRight(minShift);
        BigInteger c4 = hi.shiftRight(maxShift);
        return of(c1.min(c2).min(c3).min(c4), c1.max(c2).max(c3).max(c4));
    }

    public Interval ushr(Interval b) {
        if (isBottom || b.isBottom) return BOT;
        if (b.isConst()) {
            int s = b.lo.intValue() & 31;
            if (s == 0) return this.wrapToInt32();
            if (lo != null && hi != null && lo.signum() >= 0) {
                return of(lo.shiftRight(s), hi.shiftRight(s));
            }
            return of(0, (int) (0xFFFFFFFFL >>> s));
        }
        if (b.lo != null && b.hi != null
                && b.lo.compareTo(BigInteger.ONE) >= 0
                && b.hi.compareTo(BigInteger.valueOf(31)) <= 0) {
            return of(0, (int) (0xFFFFFFFFL >>> b.lo.intValue()));
        }
        if (lo != null && lo.signum() >= 0) {
            return NON_NEG_INT;
        }
        return INT_RANGE;
    }

    public Interval bitwiseAnd(Interval o) {
        if (isBottom || o.isBottom) return BOT;
        if (this.isConst() && o.isConst()) {
            return of(this.lo.intValue() & o.lo.intValue());
        }
        BigInteger nLo = INT_MIN;
        BigInteger nHi = INT_MAX;
        if (o.isConst() && o.lo.signum() >= 0) {
            nLo = BigInteger.ZERO;
            nHi = nHi.min(o.lo);
        }
        if (this.isConst() && this.lo.signum() >= 0) {
            nLo = BigInteger.ZERO;
            nHi = nHi.min(this.lo);
        }
        if (this.lo != null && this.lo.signum() >= 0 && this.hi != null) {
            nLo = BigInteger.ZERO;
            nHi = nHi.min(this.hi);
        }
        if (o.lo != null && o.lo.signum() >= 0 && o.hi != null) {
            nLo = BigInteger.ZERO;
            nHi = nHi.min(o.hi);
        }
        return of(nLo, nHi);
    }

    public Interval bitwiseOr(Interval o) {
        if (isBottom || o.isBottom) return BOT;
        if (this.isConst() && o.isConst()) {
            return of(this.lo.intValue() | o.lo.intValue());
        }
        if (this.lo != null && this.lo.signum() >= 0 && o.lo != null && o.lo.signum() >= 0) {
            return NON_NEG_INT;
        }
        return INT_RANGE;
    }

    public Interval bitwiseXor(Interval o) {
        if (isBottom || o.isBottom) return BOT;
        if (this.isConst() && o.isConst()) {
            return of(this.lo.intValue() ^ o.lo.intValue());
        }
        if (this.lo != null && this.lo.signum() >= 0 && o.lo != null && o.lo.signum() >= 0) {
            return NON_NEG_INT;
        }
        return INT_RANGE;
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) return true;
        if (!(obj instanceof Interval o)) return false;
        if (isBottom != o.isBottom) return false;
        if (isBottom) return true;
        return java.util.Objects.equals(lo, o.lo) && java.util.Objects.equals(hi, o.hi);
    }

    @Override
    public int hashCode() {
        return isBottom ? 0 : java.util.Objects.hash(lo, hi);
    }

    @Override
    public String toString() {
        if (isBottom) return "⊥";
        String l = (lo == null) ? "-∞" : lo.toString();
        String h = (hi == null) ? "+∞" : hi.toString();
        return "[" + l + ", " + h + "]";
    }
}
