package ae2.parts.p2p;

/**
 * The energy arithmetic of the EU point-to-point tunnel, kept free of Minecraft types so it can be
 * tested directly.
 * <p>
 * GregTech hands energy over in packets of {@code voltage * amperage} and only accepts whole amperes
 * at a given voltage. Taking the fixed 5% loss per packet and rounding the result to amperes throws the
 * energy away (486 of 512 EU is not one whole ampere), so the loss is accumulated instead and the
 * tunnel forwards whole packets while keeping the remainder for the following ticks.
 */
public final class GteuP2PTunnelMath {

    /** Fixed overhead of the tunnel, as a fraction of the energy that goes through it. */
    public static final double EFFICIENCY = 0.95;

    private GteuP2PTunnelMath() {
    }

    /** Energy of one packet. */
    public static long packetEnergy(long voltage, long amperage) {
        if (voltage <= 0 || amperage <= 0) {
            return 0;
        }
        return voltage * amperage;
    }

    /** The 95% of a packet the tunnel keeps, rounded down to whole EU. */
    public static long keptEnergy(long packetEnergy) {
        if (packetEnergy <= 0) {
            return 0;
        }
        return (long) Math.floor(packetEnergy * EFFICIENCY);
    }

    /**
     * Adds the kept energy to what is already pending and answers the new pending amount, capped so a
     * machine that refuses to accept cannot grow the buffer without bound.
     */
    public static long accumulate(long pending, long kept, long voltage, long maxPackets) {
        long cap = Math.max(voltage, voltage * Math.max(1L, maxPackets));
        return Math.min(Math.max(0L, pending) + Math.max(0L, kept), cap);
    }

    /** How many whole ampere packets of {@code voltage} can be sent from the pending energy. */
    public static long packets(long pending, long voltage) {
        if (pending <= 0 || voltage <= 0) {
            return 0;
        }
        return pending / voltage;
    }
}
