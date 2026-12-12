package ae2.parts.p2p;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * The cable bus may only answer the GregTech energy capability itself.
 * <p>
 * Plain objects stand in for the capabilities because Forge only fills its capability fields while the
 * game starts; the check is an identity comparison, which is what it has to prove.
 */
class GtEnergyCapabilityMatchTest {

    private static final Object ENERGY = new Object();
    private static final Object ITEMS = new Object();

    @Test
    void nullRequestNeverMatches() {
        Assertions.assertFalse(GtEnergyCapabilityMatch.matches(null, ENERGY));
        Assertions.assertFalse(GtEnergyCapabilityMatch.matches(ENERGY, null));
        Assertions.assertFalse(GtEnergyCapabilityMatch.matches(null, null));
    }

    @Test
    void anotherCapabilityDoesNotMatch() {
        Assertions.assertFalse(GtEnergyCapabilityMatch.matches(ENERGY, ITEMS));
        Assertions.assertFalse(GtEnergyCapabilityMatch.matches(ITEMS, ENERGY));
    }

    @Test
    void theGregTechEnergyCapabilityMatches() {
        Assertions.assertTrue(GtEnergyCapabilityMatch.matches(ENERGY, ENERGY));
    }
}