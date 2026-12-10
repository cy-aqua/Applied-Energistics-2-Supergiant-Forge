package ae2.parts.p2p;

import ae2.api.parts.RegisterPartCapabilitiesEvent;
import ae2.api.parts.RegisterPartCapabilitiesEventInternal;
import net.minecraftforge.common.capabilities.Capability;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;

/**
 * Registers the EU tunnel's GregTech energy capability once GregTech has exposed it.
 * <p>
 * {@code GregtechCapabilities.CAPABILITY_ENERGY_CONTAINER} is filled by Forge when GregTech handles
 * its capability injection, which is later than Applied Energistics' bootstrap where the other part
 * capabilities are registered. An event listener retries on the first server ticks and unregisters
 * itself as soon as the capability is available, so the cable bus answers GregTech from then on.
 * <p>
 * The part capability registry is a map that is consulted when a capability is asked for, so a
 * registration that lands after startup is still picked up.
 */
public final class GteuP2PCapabilityRegistrar {

    private static final int MAX_ATTEMPTS = 200;

    private int attempts;
    private boolean registered;

    @SubscribeEvent
    public void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END || this.registered) {
            return;
        }
        this.attempts++;
        if (this.tryRegister() || this.attempts >= MAX_ATTEMPTS) {
            net.minecraftforge.common.MinecraftForge.EVENT_BUS.unregister(this);
        }
    }

    /** @return true when the registration went in. */
    public boolean tryRegister() {
        if (this.registered) {
            return true;
        }
        Capability<Object> capability = GteuP2PTunnelPart.resolveEnergyCapability();
        if (capability == null) {
            return false;
        }
        RegisterPartCapabilitiesEvent partEvent = new RegisterPartCapabilitiesEvent();
        partEvent.addHostType(ae2.tile.networking.TileCableBus.class);
        partEvent.register(capability,
            (part, side) -> part.getExposedApi(),
            GteuP2PTunnelPart.class);
        RegisterPartCapabilitiesEventInternal.register(partEvent);
        this.registered = true;
        return true;
    }
}
