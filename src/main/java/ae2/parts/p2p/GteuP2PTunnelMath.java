package ae2.parts.p2p;

/**
 * The energy arithmetic of the EU point-to-point tunnel, free of Minecraft types.
 * <p>
 * GregTech moves energy as amperes at a voltage and answers {@code acceptEnergyFromNetwork} with the
 * amperes it actually took, so the tunnel counts in amperes of the upstream packet. The five percent it
 * keeps may only be charged once an ampere has really been delivered, which is what stops a machine that
 * refuses the push from being paid for with energy that was never made, and what keeps a single ampere
 * from being rounded away.
 */
public final class GteuP2PTunnelMath {

    /** Share of the carried energy that reaches the machine. */
    public static final double EFFICIENCY = 0.95;

    private GteuP2PTunnelMath() {
    }

    /**
     * Amperes that may be forwarded when {@code amperes} arrive from the upstream container.
     * <p>
     * One ampere is kept rather than cut to zero, and the missing part of it is accounted by
     * {@link #efficiencyDebt(long, long)} once it has really been delivered.
     */
    public static long forwardedAmperes(long amperes) {
        if (amperes <= 0) {
            return 0;
        }
        long forwarded = (long) Math.floor(amperes * EFFICIENCY);
        return forwarded == 0 ? 1 : forwarded;
    }

    /** Energy of a packet, in EU. */
    public static long packetEnergy(long voltage, long amperes) {
        if (voltage <= 0 || amperes <= 0) {
            return 0;
        }
        return voltage * amperes;
    }

    /**
     * Amperes to take from the upstream container: what was forwarded and accepted, and never more, so
     * several outputs cannot turn one packet into several.
     */
    public static long chargeableAmperes(long deliveredAmperes, long offeredAmperes) {
        if (deliveredAmperes <= 0 || offeredAmperes <= 0) {
            return 0;
        }
        return Math.min(deliveredAmperes, offeredAmperes);
    }

    /**
     * Amperes the tunnel may charge above what it forwarded, out of the 5% it kept, once amperes have
     * really been delivered downstream. Nothing is recorded for a refused push.
     */
    public static long efficiencyDebt(long deliveredAmperes, long arrivedAmperes) {
        if (deliveredAmperes <= 0 || arrivedAmperes <= 0) {
            return 0;
        }
        long kept = Math.max(0L, arrivedAmperes - forwardedAmperes(arrivedAmperes));
        return Math.min(kept, deliveredAmperes);
    }

    /** Energy of one packet in EU, kept for the older call sites. */
    public static long keptEnergy(long packetEnergy) {
        if (packetEnergy <= 0) {
            return 0;
        }
        return (long) Math.floor(packetEnergy * EFFICIENCY);
    }

    /** Adds kept energy to the pending amount, capped so a refusing machine cannot grow it. */
    public static long accumulate(long pending, long kept, long voltage, long maxPackets) {
        long cap = Math.max(voltage, voltage * Math.max(1L, maxPackets));
        return Math.min(Math.max(0L, pending) + Math.max(0L, kept), cap);
    }

    /** How many whole ampere packets of {@code voltage} fit in {@code pending}. */
    public static long packets(long pending, long voltage) {
        if (pending <= 0 || voltage <= 0) {
            return 0;
        }
        return pending / voltage;
    }
}
