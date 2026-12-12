package ae2.parts.p2p;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * Covers the ampere accounting of the EU tunnel across the cases the report called out: one and four
 * amperes at a high and a low voltage, one output and none, and a machine that only takes part of the
 * packet. The losses may never be charged before something was delivered, and several outputs may never
 * multiply one packet.
 */
class GteuP2PTunnelMathTest {

    private static final long HV = 512L;
    private static final long LV = 32L;

    @Test
    void oneAmpereAtHighVoltageIsNotRoundedAway() {
        Assertions.assertEquals(1L, GteuP2PTunnelMath.forwardedAmperes(1L));
        Assertions.assertEquals(512L, GteuP2PTunnelMath.packetEnergy(HV, 1L));
    }

    @Test
    void fourAmperesAtHighVoltageForwardThreeAndKeepsTheDebt() {
        long arrived = 4L;
        long forwarded = GteuP2PTunnelMath.forwardedAmperes(arrived);
        Assertions.assertEquals(3L, forwarded);
        Assertions.assertEquals(2048L, GteuP2PTunnelMath.packetEnergy(HV, arrived));
        // The kept ampere may only be charged after three were actually delivered.
        Assertions.assertEquals(1L, GteuP2PTunnelMath.efficiencyDebt(3L, arrived));
    }

    @Test
    void oneAmpereAtLowVoltageBehavesTheSameWay() {
        Assertions.assertEquals(1L, GteuP2PTunnelMath.forwardedAmperes(1L));
        Assertions.assertEquals(32L, GteuP2PTunnelMath.packetEnergy(LV, 1L));
        Assertions.assertEquals(0L, GteuP2PTunnelMath.efficiencyDebt(1L, 1L), "one ampere has no spare to charge");
    }

    @Test
    void nothingIsChargedWhenNothingWasDelivered() {
        Assertions.assertEquals(0L, GteuP2PTunnelMath.chargeableAmperes(0L, 4L));
        Assertions.assertEquals(0L, GteuP2PTunnelMath.efficiencyDebt(0L, 4L));
    }

    @Test
    void partialDeliveryOnlyChargesWhatWasAccepted() {
        // Three of four amperes accepted: charge three, and at most the one ampere kept.
        Assertions.assertEquals(3L, GteuP2PTunnelMath.chargeableAmperes(3L, 4L));
        Assertions.assertEquals(1L, GteuP2PTunnelMath.efficiencyDebt(3L, 4L));
    }

    @Test
    void severalOutputsCannotMultiplyOnePacket() {
        long arrived = 4L;
        long perOutput = GteuP2PTunnelMath.forwardedAmperes(arrived);
        long totalDelivered = perOutput * 3;
        // Even if three outputs each accepted the forwarded amperes, the upstream charge stays capped.
        Assertions.assertEquals(4L, GteuP2PTunnelMath.chargeableAmperes(totalDelivered, arrived));
    }

    @Test
    void noOutputMeansNoTransfer() {
        Assertions.assertEquals(0L, GteuP2PTunnelMath.forwardedAmperes(0L));
        Assertions.assertEquals(0L, GteuP2PTunnelMath.packetEnergy(HV, 0L));
        Assertions.assertEquals(0L, GteuP2PTunnelMath.chargeableAmperes(0L, 0L));
    }

    @Test
    void invalidPacketsAreIgnored() {
        Assertions.assertEquals(0L, GteuP2PTunnelMath.packetEnergy(0L, 4L));
        Assertions.assertEquals(0L, GteuP2PTunnelMath.packetEnergy(HV, -1L));
        Assertions.assertEquals(0L, GteuP2PTunnelMath.keptEnergy(-5L));
        Assertions.assertEquals(0L, GteuP2PTunnelMath.packets(100L, 0L));
    }
}
