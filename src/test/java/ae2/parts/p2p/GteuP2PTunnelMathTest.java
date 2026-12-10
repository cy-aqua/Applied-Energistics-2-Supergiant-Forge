package ae2.parts.p2p;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * Covers the loss arithmetic of the EU tunnel for the packet sizes that actually show up: a single
 * low-voltage ampere, the four ampere HV hatch from the report, and multi-tick accumulation.
 */
class GteuP2PTunnelMathTest {

    private static final long HV = 512L;
    private static final long LU = 32L;

    @Test
    void singleAmpereKeepsNinetyFivePercentOverTime() {
        // One HV ampere is 512 EU; 95% is 486 EU, which is less than one whole ampere.
        long packet = GteuP2PTunnelMath.packetEnergy(HV, 1L);
        long kept = GteuP2PTunnelMath.keptEnergy(packet);
        Assertions.assertEquals(512L, packet);
        Assertions.assertEquals(486L, kept);
        Assertions.assertEquals(0L, GteuP2PTunnelMath.packets(kept, HV), "one packet is not enough for an ampere");
    }

    @Test
    void singleAmpereIsForwardedOnTheSecondTick() {
        long kept = GteuP2PTunnelMath.keptEnergy(GteuP2PTunnelMath.packetEnergy(HV, 1L));
        long pending = GteuP2PTunnelMath.accumulate(0L, kept, HV, 8L);
        Assertions.assertEquals(486L, pending);
        Assertions.assertEquals(0L, GteuP2PTunnelMath.packets(pending, HV));

        pending = GteuP2PTunnelMath.accumulate(pending, kept, HV, 8L);
        Assertions.assertEquals(972L, pending);
        Assertions.assertEquals(1L, GteuP2PTunnelMath.packets(pending, HV), "two packets make one ampere");
    }

    @Test
    void fourAmperesKeepNinetyFivePercentInsteadOfThreeAmperes() {
        long packet = GteuP2PTunnelMath.packetEnergy(HV, 4L);
        long kept = GteuP2PTunnelMath.keptEnergy(packet);
        Assertions.assertEquals(2048L, packet);
        Assertions.assertEquals(1945L, kept, "95% of 2048 EU");
        Assertions.assertEquals(3L, GteuP2PTunnelMath.packets(kept, HV));
        // Rounding the amperes first would have kept 3 of 4 amperes (25% loss); the remainder covers it.
        Assertions.assertEquals(1L, GteuP2PTunnelMath.packets(kept - 3 * HV + HV, HV));
    }

    @Test
    void lowVoltageSingleAmpereAlsoSurvives() {
        long packet = GteuP2PTunnelMath.packetEnergy(LU, 1L);
        long kept = GteuP2PTunnelMath.keptEnergy(packet);
        Assertions.assertEquals(32L, packet);
        Assertions.assertEquals(30L, kept);
        Assertions.assertEquals(0L, GteuP2PTunnelMath.packets(kept, LU));
        long pending = GteuP2PTunnelMath.accumulate(kept, kept, LU, 8L);
        Assertions.assertEquals(1L, GteuP2PTunnelMath.packets(pending, LU));
    }

    @Test
    void pendingIsCappedAndInvalidPacketsAreIgnored() {
        long cap = 8 * HV;
        Assertions.assertEquals(cap, GteuP2PTunnelMath.accumulate(cap - 1, 10_000L, HV, 8L));
        Assertions.assertEquals(0L, GteuP2PTunnelMath.packetEnergy(0L, 4L));
        Assertions.assertEquals(0L, GteuP2PTunnelMath.packetEnergy(HV, -1L));
        Assertions.assertEquals(0L, GteuP2PTunnelMath.keptEnergy(-5L));
        Assertions.assertEquals(0L, GteuP2PTunnelMath.packets(100L, 0L));
    }
}
