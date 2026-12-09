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

    private static final Class<?> ENERGY_CONTAINER_CLASS;
    private static final Capability<Object> ENERGY_CAPABILITY;
    private static final P2PModels MODELS = new P2PModels(AppEng.makeId("part/p2p/p2p_tunnel_eu"),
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
        super(partItem, ENERGY_CAPABILITY);
        this.inputHandler = createHandler(true);
        this.outputHandler = createHandler(false);
        this.emptyHandler = createEmptyHandler();
    }

    public static boolean isAvailable() {
        return ENERGY_CAPABILITY != null && ENERGY_CONTAINER_CLASS != null;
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
                    long amount = args != null && args.length > 1 && args[1] instanceof Long value ? value : 0L;
                    long voltage = args != null && args.length > 2 && args[2] instanceof Long value ? value : 0L;
                    return this.part.acceptEnergy(amount, voltage);
                }
                case "getEnergyCanBeInserted":
                    return Long.MAX_VALUE;
                case "getEnergyCapacity":
                    return this.part.getNetworkCapacity();
                case "getEnergyStored":
                    return this.part.getNetworkStored();
                case "getInputAmperage":
                    return 1L;
                case "getInputVoltage":
                    return 32L;
                case "getOutputAmperage":
                    return 1L;
                case "getOutputVoltage":
                    return 32L;
                case "inputsEnergy":
                    return true;
                case "outputsEnergy":
                    return true;
                case "changeEnergy": {
                    long delta = args != null && args.length > 0 && args[0] instanceof Long value ? value : 0L;
                    return delta > 0 ? this.part.acceptEnergy(delta, 32L) : 0L;
                }
                case "removeEnergy": {
                    long amount = args != null && args.length > 0 && args[0] instanceof Long value ? value : 0L;
                    return this.part.removeEnergy(amount);
                }
                case "addEnergy": {
                    long amount = args != null && args.length > 0 && args[0] instanceof Long value ? value : 0L;
                    return this.part.acceptEnergy(amount, 32L);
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

    /** True when this tunnel feeds the network (no input tunnel above it). */
    private boolean isInputTunnel() {
        return this.getInput() == null;
    }

    long acceptEnergy(long amount, long voltage) {
        if (amount <= 0) {
            return 0;
        }
        if (!this.isInputTunnel()) {
            // Output tunnels only hand energy to the machine in front of them.
            return this.pushToNeighbour(amount, voltage);
        }

        java.util.List<GteuP2PTunnelPart> outputs = this.getOutputs();
        if (outputs.isEmpty()) {
            return 0;
        }

        long perOutput = amount / outputs.size();
        long overflow = amount % outputs.size();
        long accepted = 0;
        for (int i = 0; i < outputs.size(); i++) {
            long share = perOutput + (i == 0 ? overflow : 0);
            if (share <= 0) {
                continue;
            }
            accepted += outputs.get(i).pushToNeighbour(share, voltage);
        }
        if (accepted > 0) {
            this.deductEnergyCost(accepted);
        }
        return accepted;
    }

    long removeEnergy(long amount) {
        if (amount <= 0) {
            return 0;
        }
        if (this.isInputTunnel()) {
            return 0;
        }
        return this.pushToNeighbour(amount, 32L);
    }

    private long pushToNeighbour(long amount, long voltage) {
        var guard = this.getAdjacentCapability();
        try {
            Object target = guard.get();
            if (target == null) {
                return 0;
            }
            Method accept = ENERGY_CONTAINER_CLASS.getMethod("acceptEnergyFromNetwork",
                net.minecraft.util.EnumFacing.class, long.class, long.class);
            net.minecraft.util.EnumFacing side = this.getSide();
            if (side == null) {
                return 0;
            }
            Object result = accept.invoke(target, side.getOpposite(), amount, voltage);
            return result instanceof Long value ? value : 0L;
        } catch (ReflectiveOperationException ignored) {
            return 0;
        } finally {
            guard.close();
        }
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
