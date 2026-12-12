package ae2.parts.p2p;



/**
 * Recognises GregTech's energy capability while the pack may not have GregTech installed at all.
 * <p>
 * The capability object is resolved reflectively because Supergiant must not depend on GregTech, and
 * the comparison is by identity: {@link Capability} instances are singletons registered by Forge, so a
 * different capability of the same type must not be answered for.
 */
public final class GtEnergyCapabilityMatch {

    private GtEnergyCapabilityMatch() {
    }

    /**
     * @param requested the capability asked for on the cable bus, may be null
     * @param gtEnergy GregTech's energy capability, or null when GregTech is absent
     * @return true only when both are the same, non-null capability
     */
    public static boolean matches(Object requested, Object gtEnergy) {
        return requested != null && gtEnergy != null && requested == gtEnergy;
    }
}