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
import ae2.core.AELog;
import ae2.core.AppEng;
import ae2.items.parts.PartModels;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.world.World;
import net.minecraftforge.common.capabilities.Capability;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * GregTech EU (GTEU) point-to-point tunnel.
 * <p>
 * GregTech's energy capability is not on this mod's compile classpath, so the capability instance and
 * the {@code IEnergyContainer} contract are handled reflectively: the tunnel exposes a dynamic proxy
 * that implements GregTech's interface, and invokes downstream containers strictly through the public
 * {@code gregtech.api.capability.IEnergyContainer} interface methods so package-private anonymous
 * machine containers (such as {@code WorkableTieredMetaTileEntity$1}) are never blocked by
 * {@link IllegalAccessException}.
 * <p>
 * An input tunnel accepts EU packets in amperes from the adjacent GregTech network, applies a fixed
 * 5% voltage loss, distributes the amperes round-robin across active output tunnels on the same
 * frequency, and returns the exact number of amperes accepted downstream.
 */
public class GteuP2PTunnelPart extends CapabilityP2PTunnelPart<GteuP2PTunnelPart, Object> {

    private static final String ENERGY_CONTAINER = "gregtech.api.capability.IEnergyContainer";
    private static final String GT_CAPABILITIES = "gregtech.api.capability.GregtechCapabilities";
    private static final String CAPABILITY_FIELD = "CAPABILITY_ENERGY_CONTAINER";

    /** Supports all GregTech voltage tiers up to MAX (2,147,483,647 EU/t). */
    private static final long MAX_VOLTAGE = Integer.MAX_VALUE;
    /** Supports 1A, 2A, 4A, 16A, and 64A hatches/transformers without capping. */
    private static final long MAX_AMPERAGE = 64L;
    /** Cap reported capacity/headroom to prevent Long overflow when GT sums EnergyContainerList. */
    private static final long SAFE_REPORTED_ENERGY_CAP = 1L << 50;

    private static final boolean DEBUG_LOGGING = Boolean.getBoolean("ae2.gteuP2pDebug");
    private static final long DEBUG_LOG_INTERVAL_MS = 5000L;

    /** Guards against a tunnel chain that feeds itself through cables or mirrors. */
    private static final ThreadLocal<Boolean> TRANSFERRING = ThreadLocal.withInitial(() -> Boolean.FALSE);
    private static final AtomicBoolean LOGGED_REFLECTION_FAILURE = new AtomicBoolean(false);

    private static volatile Class<?> cachedContainerClass;
    private static volatile Capability<Object> cachedCapability;
    private static volatile Method acceptEnergyMethod;
    private static volatile Method inputsEnergyMethod;
    private static volatile Method energyCanBeInsertedMethod;
    private static volatile Method energyCapacityMethod;
    private static volatile Method energyStoredMethod;

    private static final P2PModels MODELS = new P2PModels(AppEng.makeId("part/p2p/p2p_tunnel_gteu"),
        AppEng.makeId("part/p2p_tunnel_energy"));

    private int nextOutputIndex;
    private long lastDebugLogMs;

    static {
        resolveEnergyContainerClass();
        resolveEnergyCapability();
    }

    public GteuP2PTunnelPart(IPartItem<?> partItem) {
        super(partItem, resolveEnergyCapability());
        this.inputHandler = createHandler(true);
        this.outputHandler = createHandler(false);
        this.emptyHandler = createEmptyHandler();
    }

    public static boolean isAvailable() {
        return resolveEnergyContainerClass() != null && resolveEnergyCapability() != null;
    }

    /**
     * Resolves GregTech's {@code IEnergyContainer} interface and caches its public interface methods.
     * Invoking via the public interface avoids {@link IllegalAccessException} on package-private
     * implementations like {@code WorkableTieredMetaTileEntity$1}.
     */
    static Class<?> resolveEnergyContainerClass() {
        Class<?> containerClass = cachedContainerClass;
        if (containerClass != null) {
            return containerClass;
        }
        try {
            containerClass = Class.forName(ENERGY_CONTAINER);
            acceptEnergyMethod = containerClass.getMethod("acceptEnergyFromNetwork",
                EnumFacing.class, long.class, long.class);
            inputsEnergyMethod = containerClass.getMethod("inputsEnergy", EnumFacing.class);
            energyCanBeInsertedMethod = containerClass.getMethod("getEnergyCanBeInserted");
            energyCapacityMethod = containerClass.getMethod("getEnergyCapacity");
            energyStoredMethod = containerClass.getMethod("getEnergyStored");
            cachedContainerClass = containerClass;
            return containerClass;
        } catch (ReflectiveOperationException | LinkageError ignored) {
            return null;
        }
    }

    /**
     * Resolves GregTech's energy capability on demand.
     * <p>
     * Forge fills {@code GregtechCapabilities.CAPABILITY_ENERGY_CONTAINER} during GregTech capability
     * injection, which can happen after this class is first loaded; caching only once non-null keeps
     * runtime lookups fast while never sticking at null.
     */
    public static Capability<Object> resolveEnergyCapability() {
        Capability<Object> cached = cachedCapability;
        if (cached != null) {
            return cached;
        }
        try {
            Class<?> capabilities = Class.forName(GT_CAPABILITIES);
            Object value = capabilities.getField(CAPABILITY_FIELD).get(null);
            if (value instanceof Capability<?> capability) {
                @SuppressWarnings("unchecked")
                Capability<Object> typed = (Capability<Object>) capability;
                cachedCapability = typed;
                return typed;
            }
        } catch (ReflectiveOperationException | LinkageError ignored) {
            // GregTech is not installed, or its capabilities are not ready yet.
        }
        return null;
    }

    /**
     * The GregTech energy capability this part answers on, so the part capability registry can expose
     * it on the cable bus.
     */
    public static Capability<Object> energyCapability() {
        return resolveEnergyCapability();
    }

    @PartModels
    public static List<IPartModel> getModels() {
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

    @Override
    public Object getExposedApi() {
        if (isOutput()) {
            if (this.outputHandler == null) {
                this.outputHandler = createHandler(false);
            }
            return this.outputHandler;
        }
        if (this.inputHandler == null) {
            this.inputHandler = createHandler(true);
        }
        return this.inputHandler;
    }

    private Object createController() {
        Class<?> containerClass = resolveEnergyContainerClass();
        if (containerClass == null) {
            return null;
        }
        InvocationHandler handler = new EnergyHandler(this);
        return Proxy.newProxyInstance(containerClass.getClassLoader(),
            new Class<?>[] { containerClass }, handler);
    }

    private Object createHandler(boolean inputSide) {
        return createController();
    }

    private Object createEmptyHandler() {
        return createController();
    }

    /**
     * Routes {@code IEnergyContainer} calls made by GregTech machines and cables into the tunnel network.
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
                    EnumFacing side = args != null && args.length > 0 && args[0] instanceof EnumFacing f ? f : null;
                    long voltage = args != null && args.length > 1 && args[1] instanceof Long value ? value : 0L;
                    long amperage = args != null && args.length > 2 && args[2] instanceof Long value ? value : 0L;
                    if (!this.part.matchesTunnelSide(side)) {
                        return 0L;
                    }
                    return this.part.acceptEnergy(voltage, amperage);
                }
                case "getEnergyCanBeInserted":
                    return this.part.getNetworkCanBeInserted();
                case "getEnergyCapacity":
                    return this.part.getNetworkCapacity();
                case "getEnergyStored":
                    return this.part.getNetworkStored();
                case "getInputAmperage":
                    return this.part.isInputTunnel() ? MAX_AMPERAGE : 0L;
                case "getInputVoltage":
                    return this.part.isInputTunnel() ? MAX_VOLTAGE : 0L;
                case "getOutputAmperage":
                    return !this.part.isInputTunnel() ? MAX_AMPERAGE : 0L;
                case "getOutputVoltage":
                    return !this.part.isInputTunnel() ? MAX_VOLTAGE : 0L;
                case "inputsEnergy": {
                    EnumFacing side = args != null && args.length > 0 && args[0] instanceof EnumFacing f ? f : null;
                    // Do not gate connection on isActive(): GT cables probe inputsEnergy during chunk load
                    // before the AE2 grid finishes booting, and would stay permanently disconnected if false.
                    return this.part.isInputTunnel() && this.part.matchesTunnelSide(side);
                }
                case "outputsEnergy": {
                    EnumFacing side = args != null && args.length > 0 && args[0] instanceof EnumFacing f ? f : null;
                    return !this.part.isInputTunnel() && this.part.matchesTunnelSide(side);
                }
                case "changeEnergy":
                case "removeEnergy":
                case "addEnergy":
                    // A carrier, not a battery: the tunnel never buffers energy internally.
                    return 0L;
                case "isOneProbeHidden":
                    return false;
                case "toString":
                    return "GteuP2PTunnel[" + this.part.getFrequency() + ",output=" + this.part.isOutput() + "]";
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

    private boolean matchesTunnelSide(EnumFacing side) {
        EnumFacing partSide = this.getSide();
        return side == null || partSide == null || side == partSide;
    }

    long acceptEnergy(long voltage, long amperage) {
        if (voltage <= 0L || amperage <= 0L || !this.isInputTunnel() || !this.isActive()) {
            return 0L;
        }
        // Break a chain that feeds itself: a tunnel reached again while already transferring answers 0.
        if (Boolean.TRUE.equals(TRANSFERRING.get())) {
            return 0L;
        }
        TRANSFERRING.set(Boolean.TRUE);
        try {
            List<GteuP2PTunnelPart> activeOutputs = this.collectActiveOutputs();
            if (activeOutputs.isEmpty()) {
                return 0L;
            }

            long deliveredVoltage = GteuP2PTunnelMath.deliveredVoltage(voltage);
            if (deliveredVoltage <= 0L) {
                return 0L;
            }

            int count = activeOutputs.size();
            int startIndex = Math.floorMod(this.nextOutputIndex, count);
            long remaining = amperage;
            long totalAccepted = 0L;

            while (remaining > 0L) {
                long acceptedThisPass = 0L;
                long share = GteuP2PTunnelMath.fairShareAmperes(remaining, count);
                for (int i = 0; i < count && remaining > 0L; i++) {
                    GteuP2PTunnelPart output = activeOutputs.get((startIndex + i) % count);
                    long offer = Math.min(remaining, share);
                    long accepted = output.pushToNeighbour(deliveredVoltage, offer);
                    if (accepted > 0L) {
                        long clamped = Math.min(accepted, offer);
                        remaining -= clamped;
                        acceptedThisPass += clamped;
                        totalAccepted += clamped;
                    }
                }
                if (acceptedThisPass <= 0L) {
                    break;
                }
            }

            if (totalAccepted > 0L) {
                this.nextOutputIndex = (startIndex + 1) % count;
            }

            long charged = GteuP2PTunnelMath.chargeableAmperes(totalAccepted, amperage);
            if (DEBUG_LOGGING) {
                this.debugLog("acceptEnergy freq=" + this.getFrequency()
                    + " in=" + voltage + "Vx" + amperage + "A deliveredV=" + deliveredVoltage
                    + " outputs=" + count + " acceptedA=" + charged);
            }
            return charged;
        } finally {
            TRANSFERRING.set(Boolean.FALSE);
        }
    }

    private List<GteuP2PTunnelPart> collectActiveOutputs() {
        List<GteuP2PTunnelPart> outputs = this.getOutputs();
        if (outputs == null || outputs.isEmpty()) {
            return List.of();
        }
        List<GteuP2PTunnelPart> active = new ArrayList<>(outputs.size());
        for (GteuP2PTunnelPart output : outputs) {
            if (output != null && output != this && output.isActive()) {
                active.add(output);
            }
        }
        return active;
    }

    /**
     * Offers a GregTech energy packet to the adjacent tile's {@code IEnergyContainer} and returns
     * the amperes it accepted.
     */
    private long pushToNeighbour(long voltage, long amperage) {
        if (voltage <= 0L || amperage <= 0L) {
            return 0L;
        }
        EnumFacing side = this.getSide();
        World world = this.getLevel();
        TileEntity host = this.getTileEntity();
        if (side == null || world == null || host == null) {
            return 0L;
        }
        EnumFacing targetFace = side.getOpposite();
        Object container = findContainer(world.getTileEntity(host.getPos().offset(side)), targetFace);
        if (container == null) {
            return 0L;
        }
        return invokeAcceptEnergy(container, targetFace, voltage, amperage);
    }

    /**
     * Invokes {@code IEnergyContainer.inputsEnergy} and {@code acceptEnergyFromNetwork} through the
     * public interface methods. Package-private for unit tests.
     */
    static long invokeAcceptEnergy(Object container, EnumFacing facing, long voltage, long amperage) {
        if (container == null || voltage <= 0L || amperage <= 0L) {
            return 0L;
        }
        Class<?> containerClass = resolveEnergyContainerClass();
        Method accept = acceptEnergyMethod;
        Method inputs = inputsEnergyMethod;
        if (containerClass == null || accept == null || !containerClass.isInstance(container)) {
            return 0L;
        }
        return invokeAcceptEnergyWithMethods(container, inputs, accept, facing, voltage, amperage);
    }

    static long invokeAcceptEnergyWithMethods(Object container, Method inputsMethod, Method acceptMethod,
                                              EnumFacing facing, long voltage, long amperage) {
        if (container == null || acceptMethod == null || voltage <= 0L || amperage <= 0L) {
            return 0L;
        }
        try {
            if (inputsMethod != null) {
                Object acceptsSide = inputsMethod.invoke(container, facing);
                if (acceptsSide instanceof Boolean flag && !flag) {
                    return 0L;
                }
            }
            Object result = acceptMethod.invoke(container, facing, voltage, amperage);
            if (result instanceof Long accepted && accepted > 0L) {
                return Math.min(accepted, amperage);
            }
            return 0L;
        } catch (ReflectiveOperationException | RuntimeException failure) {
            if (LOGGED_REFLECTION_FAILURE.compareAndSet(false, true) || DEBUG_LOGGING) {
                AELog.warn(failure, "[GteuP2P] Failed to push EU packet to container %s",
                    container.getClass().getName());
            }
            return 0L;
        }
    }

    /** Finds a valid GregTech {@code IEnergyContainer} on the neighbouring tile's facing side. */
    private static Object findContainer(TileEntity tile, EnumFacing facing) {
        if (tile == null) {
            return null;
        }
        Class<?> containerClass = resolveEnergyContainerClass();
        Capability<Object> capability = resolveEnergyCapability();
        if (containerClass == null || capability == null) {
            return null;
        }
        Object direct = tile.getCapability(capability, facing);
        if (direct != null && containerClass.isInstance(direct)) {
            return direct;
        }
        return null;
    }

    long getNetworkCanBeInserted() {
        if (!this.isInputTunnel() || !this.isActive() || Boolean.TRUE.equals(TRANSFERRING.get())) {
            return 0L;
        }
        TRANSFERRING.set(Boolean.TRUE);
        try {
            return this.sumDownstreamLong(energyCanBeInsertedMethod);
        } finally {
            TRANSFERRING.set(Boolean.FALSE);
        }
    }

    long getNetworkCapacity() {
        if (!this.isInputTunnel() || !this.isActive() || Boolean.TRUE.equals(TRANSFERRING.get())) {
            return 0L;
        }
        TRANSFERRING.set(Boolean.TRUE);
        try {
            return this.sumDownstreamLong(energyCapacityMethod);
        } finally {
            TRANSFERRING.set(Boolean.FALSE);
        }
    }

    long getNetworkStored() {
        if (!this.isInputTunnel() || !this.isActive() || Boolean.TRUE.equals(TRANSFERRING.get())) {
            return 0L;
        }
        TRANSFERRING.set(Boolean.TRUE);
        try {
            return this.sumDownstreamLong(energyStoredMethod);
        } finally {
            TRANSFERRING.set(Boolean.FALSE);
        }
    }

    private long sumDownstreamLong(Method metricMethod) {
        if (metricMethod == null) {
            return 0L;
        }
        long total = 0L;
        for (GteuP2PTunnelPart output : this.collectActiveOutputs()) {
            EnumFacing side = output.getSide();
            World world = output.getLevel();
            TileEntity host = output.getTileEntity();
            if (side == null || world == null || host == null) {
                continue;
            }
            Object container = findContainer(world.getTileEntity(host.getPos().offset(side)), side.getOpposite());
            if (container == null) {
                continue;
            }
            try {
                Object value = metricMethod.invoke(container);
                if (value instanceof Long amount && amount > 0L) {
                    if (amount >= SAFE_REPORTED_ENERGY_CAP - total) {
                        return SAFE_REPORTED_ENERGY_CAP;
                    }
                    total += amount;
                }
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // Ignore misbehaving downstream containers during capacity inspection.
            }
        }
        return total;
    }

    private void debugLog(String message) {
        long now = System.currentTimeMillis();
        if (now - this.lastDebugLogMs >= DEBUG_LOG_INTERVAL_MS) {
            this.lastDebugLogMs = now;
            AELog.info("[GteuP2P] %s", message);
        }
    }
}
