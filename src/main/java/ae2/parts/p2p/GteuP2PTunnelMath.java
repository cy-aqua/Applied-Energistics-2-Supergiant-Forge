package ae2.parts.p2p;

/**
 * The energy arithmetic of the EU point-to-point tunnel, free of Minecraft types.
 * <p>
 * GregTech moves energy as amperes at a voltage and answers {@code acceptEnergyFromNetwork} with the
 * amperes it actually took (never EU). To apply a fixed 5% overall EU loss cleanly across 1A, 4A,
 * 16A, and multi-output networks without ever creating free energy on refused pushes or dropping
 * single-ampere packets to zero, the tunnel reduces the forwarded packet voltage by 5% (just like
 * GregTech's own cable loss model) and charges the upstream network for the exact number of amperes
 * accepted downstream.
 */
public final class GteuP2PTunnelMath {

    /** Share of the carried energy that reaches the downstream machine (5% fixed loss). */
    public static final double EFFICIENCY = 0.95;
    public static final long EFFICIENCY_NUMERATOR = 95L;
    public static final long EFFICIENCY_DENOMINATOR = 100L;

    private GteuP2PTunnelMath() {
    }

    /**
     * Computes the packet voltage delivered downstream after the fixed 5% tunnel loss.
     * <p>
     * Uses overflow-safe integer math so every GregTech tier from ULV to MAX works accurately. Any
     * positive input voltage delivers at least 1 EU/amp so low-voltage packets never collapse to zero.
     */
    public static long deliveredVoltage(long voltage) {
        if (voltage <= 0L) {
            return 0L;
        }
        long quotient = voltage / EFFICIENCY_DENOMINATOR;
        long remainder = voltage % EFFICIENCY_DENOMINATOR;
        long delivered = quotient * EFFICIENCY_NUMERATOR + (remainder * EFFICIENCY_NUMERATOR) / EFFICIENCY_DENOMINATOR;
        return Math.max(1L, delivered);
    }

    /**
     * Amperes to take from the upstream container: what was delivered downstream, capped by the
     * amperes offered so multiple outputs can never multiply a packet.
     */
    public static long chargeableAmperes(long deliveredAmperes, long offeredAmperes) {
        if (deliveredAmperes <= 0L || offeredAmperes <= 0L) {
            return 0L;
        }
        return Math.min(deliveredAmperes, offeredAmperes);
    }

    /** Energy of a packet, in EU, saturating instead of overflowing. */
    public static long packetEnergy(long voltage, long amperes) {
        if (voltage <= 0L || amperes <= 0L) {
            return 0L;
        }
        if (voltage > Long.MAX_VALUE / amperes) {
            return Long.MAX_VALUE;
        }
        return voltage * amperes;
    }

    /** Computes an equal first-pass ampere share for {@code outputCount} outputs, at least 1A each. */
    public static long fairShareAmperes(long remainingAmperes, int outputCount) {
        if (remainingAmperes <= 0L || outputCount <= 0) {
            return 0L;
        }
        return Math.max(1L, remainingAmperes / outputCount);
    }
}
