package ae2.crafting;

import ae2.api.stacks.AEKey;

import java.math.BigInteger;

/**
 * Exact integer-ratio analysis for two-pattern bidirectional zero-net conversion cycles
 * ({@code a * X -> b * Y} and {@code c * Y -> d * X} with {@code a * c == b * d}).
 * <p>
 * Never deletes conversion edges; computes the exact minimal integer round-trip unit
 * {@code (uF, uR)} and exact peak stock required so callers can accelerate proven round-trips
 * without relaxing bootstrap seed checks or integer remainder semantics.
 */
final class ZeroNetCycleHelper {
    private ZeroNetCycleHelper() {
    }

    record PairSpec(int forwardId, int reverseId, AEKey x, AEKey y,
                    long a, long b, long c, long d,
                    long uForward, long uReverse, long peakX, long peakY) {
    }

    static PairSpec tryBuildPair(int forwardId, int reverseId,
                                 AEKey x, long a, AEKey y, long b,
                                 long c, long d) {
        if (a <= 0L || b <= 0L || c <= 0L || d <= 0L || x.equals(y)) {
            return null;
        }
        // Exact zero-net proof: (a * c) == (b * d) in arbitrary precision.
        var lhs = BigInteger.valueOf(a).multiply(BigInteger.valueOf(c));
        var rhs = BigInteger.valueOf(b).multiply(BigInteger.valueOf(d));
        if (!lhs.equals(rhs)) {
            return null;
        }
        long g = gcd(b, c);
        long uForward = c / g;
        long uReverse = b / g;
        if (uForward <= 0L || uReverse <= 0L) {
            return null;
        }
        try {
            long peakX = Math.multiplyExact(uForward, a);
            long peakY = Math.multiplyExact(uForward, b);
            long revY = Math.multiplyExact(uReverse, c);
            long revX = Math.multiplyExact(uReverse, d);
            if (peakX != revX || peakY != revY || peakX <= 0L || peakY <= 0L) {
                return null;
            }
            return new PairSpec(forwardId, reverseId, x, y, a, b, c, d, uForward, uReverse, peakX, peakY);
        } catch (ArithmeticException overflow) {
            return null;
        }
    }

    private static long gcd(long a, long b) {
        long x = a;
        long y = b;
        while (y != 0L) {
            long t = x % y;
            x = y;
            y = t;
        }
        return x;
    }
}
