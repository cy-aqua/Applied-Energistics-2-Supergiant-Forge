package ae2.parts.p2p;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * Covers the EU point-to-point tunnel's fixed 5% voltage-loss and ampere accounting across
 * GregTech tiers (ULV..MAX), single/multi-ampere packets, refusals, and multi-output sharing.
 */
class GteuP2PTunnelMathTest {

    private static final long LV = 32L;
    private static final long MV = 128L;
    private static final long HV = 512L;
    private static final long IV = 8192L;
    private static final long MAX = Integer.MAX_VALUE;

    @Test
    void fixedFivePercentLossAcrossAllTiers() {
        Assertions.assertEquals(1L, GteuP2PTunnelMath.deliveredVoltage(1L));
        Assertions.assertEquals(7L, GteuP2PTunnelMath.deliveredVoltage(8L));
        Assertions.assertEquals(30L, GteuP2PTunnelMath.deliveredVoltage(LV));
        Assertions.assertEquals(121L, GteuP2PTunnelMath.deliveredVoltage(MV));
        Assertions.assertEquals(486L, GteuP2PTunnelMath.deliveredVoltage(HV));
        Assertions.assertEquals(7782L, GteuP2PTunnelMath.deliveredVoltage(IV));
        long maxDelivered = GteuP2PTunnelMath.deliveredVoltage(MAX);
        Assertions.assertEquals(2040109464L, maxDelivered);
        // Overflow-safe even at Long.MAX_VALUE.
        Assertions.assertTrue(GteuP2PTunnelMath.deliveredVoltage(Long.MAX_VALUE) > 0L);
    }

    @Test
    void oneAmpereAndFourAmperesPreserveExactFivePercentLoss() {
        long deliveredHv = GteuP2PTunnelMath.deliveredVoltage(HV);
        Assertions.assertEquals(486L, GteuP2PTunnelMath.packetEnergy(deliveredHv, 1L));
        Assertions.assertEquals(1944L, GteuP2PTunnelMath.packetEnergy(deliveredHv, 4L));
        Assertions.assertEquals(1L, GteuP2PTunnelMath.chargeableAmperes(1L, 1L));
        Assertions.assertEquals(4L, GteuP2PTunnelMath.chargeableAmperes(4L, 4L));
    }

    @Test
    void nothingIsChargedWhenDownstreamRefuses() {
        Assertions.assertEquals(0L, GteuP2PTunnelMath.chargeableAmperes(0L, 1L));
        Assertions.assertEquals(0L, GteuP2PTunnelMath.chargeableAmperes(0L, 4L));
    }

    @Test
    void partialDeliveryAndMultiOutputCapToOfferedAmperes() {
        Assertions.assertEquals(3L, GteuP2PTunnelMath.chargeableAmperes(3L, 4L));
        Assertions.assertEquals(4L, GteuP2PTunnelMath.chargeableAmperes(12L, 4L));
    }

    @Test
    void fairShareDistributesAcrossOutputs() {
        Assertions.assertEquals(1L, GteuP2PTunnelMath.fairShareAmperes(1L, 3));
        Assertions.assertEquals(2L, GteuP2PTunnelMath.fairShareAmperes(4L, 2));
        Assertions.assertEquals(4L, GteuP2PTunnelMath.fairShareAmperes(16L, 4));
        Assertions.assertEquals(0L, GteuP2PTunnelMath.fairShareAmperes(0L, 2));
        Assertions.assertEquals(0L, GteuP2PTunnelMath.fairShareAmperes(4L, 0));
    }

    @Test
    void invalidPacketsAreIgnored() {
        Assertions.assertEquals(0L, GteuP2PTunnelMath.deliveredVoltage(0L));
        Assertions.assertEquals(0L, GteuP2PTunnelMath.deliveredVoltage(-512L));
        Assertions.assertEquals(0L, GteuP2PTunnelMath.packetEnergy(0L, 4L));
        Assertions.assertEquals(0L, GteuP2PTunnelMath.packetEnergy(HV, -1L));
        Assertions.assertEquals(0L, GteuP2PTunnelMath.chargeableAmperes(-1L, 4L));
    }
}
