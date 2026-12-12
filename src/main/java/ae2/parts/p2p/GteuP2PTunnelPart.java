/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2013 - 2017, AlgorithmX2, All rights reserved.
 *
 * Applied Energistics 2 is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Applied Energistics 2 is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Applied Energistics 2.  If not, see <http://www.gnu.org/licenses/lgpl>.
 */

package ae2.parts.p2p;

import ae2.api.parts.IPartItem;
import ae2.api.parts.IPartModel;
import ae2.core.AppEng;
import ae2.items.parts.PartModels;
import net.minecraftforge.common.capabilities.Capability;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * GregTech EU (GTEU) point-to-point tunnel.
 * <p>
 * GregTech's energy capability is not on this mod's compile classpath, so the capability instance and
 * the {@code IEnergyContainer} contract are handled reflectively: the tunnel exposes a dynamic proxy
 * that implements GregTech's interface, which means machines on both ends see an ordinary EU
 * container while the actual transfer runs through the P2P frequency.
 * <p>
 * An input tunnel accepts EU from the machine facing it and splits the packet across every output
 * tunnel on the same frequency; each output pushes that EU into the adjacent machine.
 */
public class GteuP2PTunnelPart extends CapabilityP2PTunnelPart<GteuP2PTunnelPart, Object> {

    private static final String ENERGY_CONTAINER = "gregtech.api.capability.IEnergyContainer";
    private static final String GT_CAPABILITIES = "gregtech.api.capability.GregtechCapabilities";
    private static final String CAPABILITY_FIELD = "CAPABILITY_ENERGY_CONTAINER";
    /** GregTech moves EU as voltage * amperage, and the tunnel keeps 5% of what it carries. */
    private static final double TRANSFER_EFFICIENCY = 0.95;
    private static final long MAX_PENDING_PACKETS = 8L;
    private static final long DEFAULT_VOLTAGE = 8192L;
    private static final long DEFAULT_AMPERAGE = 4L;
    /** Guards against a tunnel chain that feeds itself through GT wrenches and mirrors. */
    private static final ThreadLocal<Boolean> TRANSFERRING = ThreadLocal.withInitial(() -> Boolean.FALSE);

    /** EU carried over between ticks so the 5% loss can be taken on the energy, not on whole amperes. */
    private long pendingEu;

    private static final Class<?> ENERGY_CONTAINER_CLASS;
    private static final Capability<Object> ENERGY_CAPABILITY;
    private static final P2PModels MODELS = new P2PModels(AppEng.makeId("part/p2p/p2p_tunnel_gteu"),
        AppEng.makeId("part/p2p_tunnel_energy"));

    static {
        Class<?> containerClass = null;
        Capability<Object> capability = null;
        try {
            containerClass = Class.forName(ENERGY_CONTAINER);
            var field = Class.forName(GT_CAPABILITIES).getField(CAPABILITY_FIELD);
            Object value = field.get(null);
            if (value instanceof Capability<?> found) {
                @SuppressWarnings("unchecked")
                Capability<Object> cast = (Capability<Object>) found;
                capability = cast;
            }
        } catch (ReflectiveOperationException | LinkageError ignored) {
            containerClass = null;
            capability = null;
        }
        ENERGY_CONTAINER_CLASS = containerClass;
        ENERGY_CAPABILITY = capability;
    }

    public GteuP2PTunnelPart(IPartItem<?> partItem) {
        super(partItem, resolveEnergyCapability());
        this.inputHandler = createHandler(true);
        this.outputHandler = createHandler(false);
        this.emptyHandler = createEmptyHandler();
    }

    public static boolean isAvailable() {
        return resolveEnergyCapability() != null;
    }

    /**
     * Resolves GregTech's energy capability on demand.
     * <p>
     * Forge fills {@code GregtechCapabilities.CAPABILITY_ENERGY_CONTAINER} when GregTech handles its
     * capability injection, which can happen after this class is first initialised; a value cached in
     * the static initializer would then stay null for the whole session and the cable bus would keep
     * answering null to GregTech.
     */
    public static Capability<Object> resolveEnergyCapability() {
        if (ENERGY_CAPABILITY != null) {
            return ENERGY_CAPABILITY;
        }
        try {
            Class<?> capabilities = Class.forName(GT_CAPABILITIES);
            Object value = capabilities.getField(CAPABILITY_FIELD).get(null);
            if (value instanceof Capability<?> capability) {
                @SuppressWarnings("unchecked")
                Capability<Object> typed = (Capability<Object>) capability;
                return typed;
            }
        } catch (ReflectiveOperationException | LinkageError ignored) {
            // GregTech is not installed, or its capabilities are not ready yet.
        }
        return null;
    }

    /**
     * The GregTech energy capability this part answers on, so the part capability registry can expose
     * it on the cable bus. Supergiant has no compile-time GregTech dependency, hence the reflection.
     */
    public static Capability<Object> energyCapability() {
        return ENERGY_CAPABILITY;
    }

    @PartModels
    public static java.util.List<IPartModel> getModels() {
        return MODELS.getModels();
    }

    @Override
    public IPartModel getStaticModels() {
        return MODELS.getModel(this.isPowered(), this.isActive());
    }

    @Override
    protected float getPowerDrainPerTick() {
        return 2.0f;
    }

    private Object createController() {
        if (ENERGY_CONTAINER_CLASS == null) {
            return null;
        }
        InvocationHandler handler = new EnergyHandler(this);
        return Proxy.newProxyInstance(ENERGY_CONTAINER_CLASS.getClassLoader(),
            new Class<?>[] { ENERGY_CONTAINER_CLASS }, handler);
    }

    private Object createHandler(boolean inputSide) {
        // Both sides proxy the same interface; the difference is which way the energy travels.
        return createController();
    }

    private Object createEmptyHandler() {
        return createController();
    }

    /**
     * Routes {@code IEnergyContainer} calls made by GregTech machines into the tunnel network.
     */
    private static final class EnergyHandler implements InvocationHandler {

        private final GteuP2PTunnelPart part;

        private EnergyHandler(GteuP2PTunnelPart part) {
            this.part = part;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            switch (method.getName()) {
                case "acceptEnergyFromNetwork": {
                    // GTCEu signature: (side, voltage, amperage); the packet size is voltage * amperage.
                    long voltage = args != null && args.length > 1 && args[1] instanceof Long value ? value : 0L;
                    long amperage = args != null && args.length > 2 && args[2] instanceof Long value ? value : 0L;
                    return this.part.acceptEnergy(voltage, amperage);
                }
                case "getEnergyCanBeInserted":
                    return Long.MAX_VALUE;
                case "getEnergyCapacity":
                    return this.part.getNetworkCapacity();
                case "getEnergyStored":
                    return this.part.getNetworkStored();
                case "getInputAmperage":
                    return DEFAULT_AMPERAGE;
                case "getInputVoltage":
                    return DEFAULT_VOLTAGE;
                case "getOutputAmperage":
                    return DEFAULT_AMPERAGE;
                case "getOutputVoltage":
                    return DEFAULT_VOLTAGE;
                case "inputsEnergy":
                    return this.part.isInputTunnel();
                case "outputsEnergy":
                    return !this.part.isInputTunnel();
                case "changeEnergy": {
                    // A carrier, not a battery: the tunnel never stores energy to hand back.
                    return 0L;
                }
                case "removeEnergy": {
                    long amount = args != null && args.length > 0 && args[0] instanceof Long value ? value : 0L;
                    return this.part.removeEnergy(amount);
                }
                case "addEnergy": {
                    return 0L;
                }
                case "toString":
                    return "GteuP2PTunnel[" + this.part.getFrequency() + "]";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == (args == null ? null : args[0]);
                default:
                    return defaultValue(method);
            }
        }

        private static Object defaultValue(Method method) {
            Class<?> type = method.getReturnType();
            if (type == boolean.class) {
                return false;
            }
            if (type == long.class) {
                return 0L;
            }
            if (type == int.class) {
                return 0;
            }
            if (type == double.class) {
                return 0.0d;
            }
            if (type == float.class) {
                return 0.0f;
            }
            return null;
        }
    }

    /** True when this tunnel feeds the network (an input tunnel is the one that is not an output). */
    private boolean isInputTunnel() {
        return !this.isOutput();
    }

    long acceptEnergy(long voltage, long amperage) {
        // Break a chain that feeds itself: a tunnel reached again while it is already moving energy
        // answers nothing instead of recursing until the server thread runs out of stack.
        if (Boolean.TRUE.equals(TRANSFERRING.get())) {
            return 0;
        }
        TRANSFERRING.set(Boolean.TRUE);
        try {
            if (voltage <= 0 || amperage <= 0) {
                return 0;
            }
            if (!this.isInputTunnel()) {
                // Output tunnels only hand energy to the machine in front of them.
                return this.pushToNeighbour(voltage, amperage);
            }
    
            java.util.List<GteuP2PTunnelPart> outputs = this.getOutputs();
            if (outputs.isEmpty()) {
                return 0;
            }
    
            // GregTech moves EU in voltage x amperage packets and a machine only takes whole amperes at the
            // voltage it is fed, so a flat 5% taken per packet would either be lost entirely (486 of 512 EU
            // is not one whole ampere) or swallowed by rounding up. The loss is kept as a remainder instead:
            // 95% of every arriving packet is accumulated and forwarded as whole ampere packets, so the
            // average carried energy is exactly 95% of the input.
            long packetEu = GteuP2PTunnelMath.packetEnergy(voltage, amperage);
            long keptEu = GteuP2PTunnelMath.keptEnergy(packetEu);
            this.pendingEu = GteuP2PTunnelMath.accumulate(this.pendingEu, keptEu, voltage, MAX_PENDING_PACKETS);
    
            long movedEu = 0;
            while (this.pendingEu >= voltage) {
                long movedThisRound = 0;
                for (GteuP2PTunnelPart output : outputs) {
                    movedThisRound += output.pushToNeighbour(voltage, 1L);
                }
                if (movedThisRound <= 0) {
                    break;
                }
                this.pendingEu -= voltage;
                movedEu += movedThisRound;
            }
            return Math.min(movedEu, packetEu);
        } finally {
            TRANSFERRING.set(Boolean.FALSE);
        }
    }

    long removeEnergy(long amount) {
        if (amount <= 0 || this.isInputTunnel()) {
            return 0;
        }
        return this.pushToNeighbour(amount, 1L);
    }

    /**
     * Offers one GregTech packet to the machine in front of this tunnel and answers with the EU it took.
     * <p>
     * The container is looked up on the neighbouring tile and, when the tile is a GregTech
     * {@code MetaTileEntityHolder}, on the meta tile entity behind it as well: cables, energy hatches,
     * dynamo hatches, multiblock parts and ordinary single-block machines all expose
     * {@code GregtechCapabilities.CAPABILITY_ENERGY_CONTAINER}, just on different objects.
     */
    private long pushToNeighbour(long voltage, long amperage) {
        if (voltage <= 0 || amperage <= 0) {
            return 0;
        }
        net.minecraft.util.EnumFacing side = this.getSide();
        if (side == null) {
            return 0;
        }
        net.minecraft.util.EnumFacing facing = side.getOpposite();
        net.minecraft.world.World world = this.getLevel();
        net.minecraft.tileentity.TileEntity host = this.getTileEntity();
        if (world == null || host == null) {
            return 0;
        }

        Object container = findContainer(world.getTileEntity(host.getPos().offset(side)), facing);
        if (container == null) {
            return 0;
        }
        try {
            Method accept = container.getClass().getMethod("acceptEnergyFromNetwork",
                net.minecraft.util.EnumFacing.class, long.class, long.class);
            Object result = accept.invoke(container, facing, voltage, amperage);
            // GregTech answers with the energy it accepted, in EU.
            return result instanceof Long accepted ? Math.max(0L, accepted) : 0L;
        } catch (ReflectiveOperationException ignored) {
            return 0;
        }
    }

    /** Finds a GregTech energy container on the tile itself or on its meta tile entity. */
    private static Object findContainer(net.minecraft.tileentity.TileEntity tile,
                                        net.minecraft.util.EnumFacing facing) {
        if (tile == null) {
            return null;
        }
        Capability<Object> capability = resolveEnergyCapability();
        if (capability == null) {
            return null;
        }
        Object direct = tile.getCapability(capability, facing);
        if (direct == null) {
            direct = tile.getCapability(capability, null);
        }
        if (direct != null) {
            return direct;
        }
        try {
            Method getter = tile.getClass().getMethod("getMetaTileEntity");
            Object machine = getter.invoke(tile);
            if (machine != null) {
                return machine;
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // Not a GregTech holder tile.
        }
        return null;
    }
    long getNetworkCapacity() {
        long total = 0;
        for (GteuP2PTunnelPart output : this.getOutputs()) {
            total += 8192L;
            total += output.getNetworkStored();
        }
        return total;
    }

    long getNetworkStored() {
        return 0;
    }
}
