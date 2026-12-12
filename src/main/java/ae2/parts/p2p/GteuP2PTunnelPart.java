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

import ae2.api.networking.IGridNodeListener;
import ae2.api.parts.IPartItem;
import ae2.api.parts.IPartModel;
import ae2.core.AELog;
import ae2.core.AppEng;
import ae2.items.parts.PartModels;
import ae2.parts.CableBusContainer;
import ae2.util.Platform;
import net.minecraft.block.state.IBlockState;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraftforge.common.capabilities.Capability;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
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

    /** Guards against a tunnel feeding back into itself while allowing unrelated tunnels on the same thread. */
    private static final ThreadLocal<Set<GteuP2PTunnelPart>> ACTIVE_TUNNELS = ThreadLocal
        .withInitial(() -> Collections.newSetFromMap(new IdentityHashMap<>()));
    /** Prevents re-entrant comparator update loops when neighbouring cable buses or GT pipes react. */
    private static final ThreadLocal<Set<WorldPosKey>> ACTIVE_COMPARATOR_UPDATES = ThreadLocal
        .withInitial(HashSet::new);
    private static final AtomicBoolean LOGGED_REFLECTION_FAILURE = new AtomicBoolean(false);

    private static volatile ContainerApi cachedContainerApi;
    private static volatile Capability<Object> cachedCapability;

    private static final P2PModels MODELS = new P2PModels(AppEng.makeId("part/p2p/p2p_tunnel_gteu"),
        AppEng.makeId("part/p2p_tunnel_energy"));

    private int nextOutputIndex;
    private long lastDebugLogMs;

    static {
        resolveContainerApi();
        resolveEnergyCapability();
    }

    public GteuP2PTunnelPart(IPartItem<?> partItem) {
        super(partItem, GteuP2PTunnelPart::resolveEnergyCapability);
        this.inputHandler = createHandler(true);
        this.outputHandler = createHandler(false);
        this.emptyHandler = createEmptyHandler();
    }

    public static boolean isAvailable() {
        return resolveEnergyContainerClass() != null && resolveEnergyCapability() != null;
    }

    /**
     * Caches public interface methods of {@code gregtech.api.capability.IEnergyContainer} (or a test
     * equivalent) so calls never reflect on package-private machine subclasses.
     */
    static final class ContainerApi {
        final Class<?> containerClass;
        final Method acceptEnergy;
        final Method inputsEnergy;
        final Method energyCanBeInserted;
        final Method energyCapacity;
        final Method energyStored;
        final Method inputVoltage;
        final Method inputAmperage;
        final Method outputVoltage;
        final Method outputAmperage;

        private ContainerApi(Class<?> containerClass,
                             Method acceptEnergy,
                             Method inputsEnergy,
                             Method energyCanBeInserted,
                             Method energyCapacity,
                             Method energyStored,
                             Method inputVoltage,
                             Method inputAmperage,
                             Method outputVoltage,
                             Method outputAmperage) {
            this.containerClass = containerClass;
            this.acceptEnergy = acceptEnergy;
            this.inputsEnergy = inputsEnergy;
            this.energyCanBeInserted = energyCanBeInserted;
            this.energyCapacity = energyCapacity;
            this.energyStored = energyStored;
            this.inputVoltage = inputVoltage;
            this.inputAmperage = inputAmperage;
            this.outputVoltage = outputVoltage;
            this.outputAmperage = outputAmperage;
        }

        static ContainerApi fromInterface(Class<?> containerClass) throws NoSuchMethodException {
            return new ContainerApi(
                containerClass,
                containerClass.getMethod("acceptEnergyFromNetwork", EnumFacing.class, long.class, long.class),
                containerClass.getMethod("inputsEnergy", EnumFacing.class),
                containerClass.getMethod("getEnergyCanBeInserted"),
                containerClass.getMethod("getEnergyCapacity"),
                containerClass.getMethod("getEnergyStored"),
                containerClass.getMethod("getInputVoltage"),
                containerClass.getMethod("getInputAmperage"),
                containerClass.getMethod("getOutputVoltage"),
                containerClass.getMethod("getOutputAmperage"));
        }
    }

    private static final class WorldPosKey {
        private final World world;
        private final BlockPos pos;

        private WorldPosKey(World world, BlockPos pos) {
            this.world = world;
            this.pos = pos;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof WorldPosKey that)) {
                return false;
            }
            return this.world == that.world && this.pos.equals(that.pos);
        }

        @Override
        public int hashCode() {
            return 31 * System.identityHashCode(this.world) + this.pos.hashCode();
        }
    }

    /**
     * Notifies adjacent GregTech pipes via {@link World#updateComparatorOutputLevel} so
     * {@code BlockPipe.observedNeighborChange} triggers {@code PipeNet.onNeighbourUpdate} and
     * clears stale {@code EnergyNet.NET_DATA} routing caches.
     */
    public static void notifyComparatorChange(@Nullable World world, @Nullable BlockPos pos) {
        if (world == null || world.isRemote || pos == null || !world.isBlockLoaded(pos)
            || CableBusContainer.isLoading()) {
            return;
        }
        BlockPos immutablePos = pos.toImmutable();
        WorldPosKey key = new WorldPosKey(world, immutablePos);
        Set<WorldPosKey> active = ACTIVE_COMPARATOR_UPDATES.get();
        if (!active.add(key)) {
            return;
        }
        try {
            IBlockState state = world.getBlockState(immutablePos);
            if (state != null && state.getBlock() != null) {
                world.updateComparatorOutputLevel(immutablePos, state.getBlock());
            }
        } finally {
            active.remove(key);
        }
    }

    /**
     * Resolves GregTech's {@code IEnergyContainer} interface and caches its public interface methods.
     * Invoking via the public interface avoids {@link IllegalAccessException} on package-private
     * implementations like {@code WorkableTieredMetaTileEntity$1}.
     */
    static ContainerApi resolveContainerApi() {
        ContainerApi api = cachedContainerApi;
        if (api != null) {
            return api;
        }
        try {
            Class<?> containerClass = Class.forName(ENERGY_CONTAINER);
            api = ContainerApi.fromInterface(containerClass);
            cachedContainerApi = api;
            return api;
        } catch (ReflectiveOperationException | LinkageError ignored) {
            return null;
        }
    }

    static Class<?> resolveEnergyContainerClass() {
        ContainerApi api = resolveContainerApi();
        return api != null ? api.containerClass : null;
    }

    /** Package-private seam for unit tests without GregTech on the test classpath. */
    ContainerApi getContainerApi() {
        return resolveContainerApi();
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

    @Override
    protected void onMainNodeStateChanged(IGridNodeListener.State reason) {
        super.onMainNodeStateChanged(reason);
        this.notifyTunnelNeighbors();
    }

    @Override
    public void onTunnelNetworkChange() {
        this.notifyTunnelNeighbors();
        if (this.getHost() != null) {
            this.getHost().markForUpdate();
        }
    }

    @Override
    protected void forwardCapabilityInvalidation() {
        super.forwardCapabilityInvalidation();
        TileEntity self = this.getTileEntity();
        if (self == null || self.getWorld() == null || self.getWorld().isRemote) {
            return;
        }
        if (this.isOutput()) {
            GteuP2PTunnelPart input = this.getInput();
            if (input != null && input.getTileEntity() != null) {
                notifyComparatorChange(input.getTileEntity().getWorld(), input.getTileEntity().getPos());
            }
        } else {
            for (GteuP2PTunnelPart output : this.getOutputs()) {
                if (output != null && output.getTileEntity() != null) {
                    notifyComparatorChange(output.getTileEntity().getWorld(), output.getTileEntity().getPos());
                }
            }
        }
    }

    private void notifyTunnelNeighbors() {
        TileEntity host = this.getTileEntity();
        if (host == null) {
            return;
        }
        World world = host.getWorld();
        BlockPos pos = host.getPos();
        if (world == null || world.isRemote || pos == null || !world.isBlockLoaded(pos)
            || CableBusContainer.isLoading()) {
            return;
        }
        Platform.notifyBlocksOfNeighbors(world, pos);
        notifyComparatorChange(world, pos);
    }

    private Object createController() {
        ContainerApi api = this.getContainerApi();
        if (api == null || api.containerClass == null) {
            return null;
        }
        InvocationHandler handler = new EnergyHandler(this);
        return Proxy.newProxyInstance(api.containerClass.getClassLoader(),
            new Class<?>[] { api.containerClass }, handler);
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
                        if (DEBUG_LOGGING) {
                            this.part.debugLog("acceptEnergy skip reason=sideMismatch freq="
                                + this.part.getFrequency() + " expected=" + this.part.getSide() + " actual=" + side);
                        }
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
                    return this.part.getReportedInputAmperage();
                case "getInputVoltage":
                    return this.part.getReportedInputVoltage();
                case "getOutputAmperage":
                    return this.part.getReportedOutputAmperage();
                case "getOutputVoltage":
                    return this.part.getReportedOutputVoltage();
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

    /** Enters per-tunnel re-entrancy tracking; returns {@code false} if this tunnel is already on the call stack. */
    boolean enterTransfer() {
        return ACTIVE_TUNNELS.get().add(this);
    }

    /** Leaves per-tunnel re-entrancy tracking for this tunnel. */
    void exitTransfer() {
        ACTIVE_TUNNELS.get().remove(this);
    }

    long acceptEnergy(long voltage, long amperage) {
        if (voltage <= 0L || amperage <= 0L) {
            if (DEBUG_LOGGING) {
                this.debugLog("acceptEnergy skip reason=nonPositivePacket freq=" + this.getFrequency()
                    + " in=" + voltage + "Vx" + amperage + "A");
            }
            return 0L;
        }
        if (!this.isInputTunnel()) {
            if (DEBUG_LOGGING) {
                this.debugLog("acceptEnergy skip reason=notInput freq=" + this.getFrequency()
                    + " in=" + voltage + "Vx" + amperage + "A");
            }
            return 0L;
        }
        if (!this.isActive()) {
            if (DEBUG_LOGGING) {
                this.debugLog("acceptEnergy skip reason=inactive freq=" + this.getFrequency()
                    + " powered=" + this.isPowered() + " missingChannel=" + this.isMissingChannel()
                    + " in=" + voltage + "Vx" + amperage + "A");
            }
            return 0L;
        }
        // Break a chain that feeds back into this same tunnel while still allowing independent tunnels
        // (or chained distinct tunnels A -> B) to transfer on the same thread.
        if (!this.enterTransfer()) {
            if (DEBUG_LOGGING) {
                this.debugLog("acceptEnergy skip reason=reentrant freq=" + this.getFrequency()
                    + " in=" + voltage + "Vx" + amperage + "A");
            }
            return 0L;
        }
        try {
            List<GteuP2PTunnelPart> activeOutputs = this.collectActiveOutputs();
            if (activeOutputs.isEmpty()) {
                if (DEBUG_LOGGING) {
                    this.debugLog("acceptEnergy skip reason=noActiveOutputs freq=" + this.getFrequency()
                        + " in=" + voltage + "Vx" + amperage + "A");
                }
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
            this.exitTransfer();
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
    long pushToNeighbour(long voltage, long amperage) {
        if (voltage <= 0L || amperage <= 0L) {
            return 0L;
        }
        EnumFacing side = this.getSide();
        if (side == null) {
            if (DEBUG_LOGGING) {
                this.debugLog("pushToNeighbour skip reason=noSide freq=" + this.getFrequency());
            }
            return 0L;
        }
        EnumFacing targetFace = side.getOpposite();
        Object container = this.resolveAdjacentContainer(targetFace);
        if (container == null) {
            if (DEBUG_LOGGING) {
                TileEntity host = this.getTileEntity();
                this.debugLog("pushToNeighbour skip reason=findContainerNull freq=" + this.getFrequency()
                    + " side=" + side + " targetFace=" + targetFace
                    + " targetPos=" + (host != null && host.getPos() != null ? host.getPos().offset(side) : "null"));
            }
            return 0L;
        }
        ContainerApi api = this.getContainerApi();
        if (api == null || !api.containerClass.isInstance(container)) {
            if (DEBUG_LOGGING) {
                this.debugLog("pushToNeighbour skip reason=invalidContainer freq=" + this.getFrequency()
                    + " side=" + side + " targetFace=" + targetFace
                    + " container=" + container.getClass().getName());
            }
            return 0L;
        }
        if (!acceptsEnergyInput(container, api.inputsEnergy, targetFace)) {
            if (DEBUG_LOGGING) {
                this.debugLog("pushToNeighbour skip reason=inputsEnergyFalse freq=" + this.getFrequency()
                    + " side=" + side + " targetFace=" + targetFace
                    + " container=" + container.getClass().getName());
            }
            return 0L;
        }
        return invokeAcceptEnergyOnly(container, api.acceptEnergy, targetFace, voltage, amperage);
    }

    /** Package-private seam so unit tests can provide an adjacent container without a Minecraft World. */
    Object resolveAdjacentContainer(EnumFacing targetFace) {
        EnumFacing side = this.getSide();
        TileEntity host = this.getTileEntity();
        if (side == null || host == null) {
            return null;
        }
        World world = host.getWorld();
        if (world == null || host.getPos() == null) {
            return null;
        }
        return findContainer(world.getTileEntity(host.getPos().offset(side)), targetFace);
    }

    /**
     * Invokes {@code IEnergyContainer.inputsEnergy} and {@code acceptEnergyFromNetwork} through the
     * public interface methods. Package-private for unit tests.
     */
    static long invokeAcceptEnergy(Object container, EnumFacing facing, long voltage, long amperage) {
        if (container == null || voltage <= 0L || amperage <= 0L) {
            return 0L;
        }
        ContainerApi api = resolveContainerApi();
        if (api == null || api.acceptEnergy == null || !api.containerClass.isInstance(container)) {
            return 0L;
        }
        return invokeAcceptEnergyWithMethods(container, api.inputsEnergy, api.acceptEnergy, facing, voltage, amperage);
    }

    static long invokeAcceptEnergyWithMethods(Object container, Method inputsMethod, Method acceptMethod,
                                              EnumFacing facing, long voltage, long amperage) {
        if (container == null || acceptMethod == null || voltage <= 0L || amperage <= 0L) {
            return 0L;
        }
        if (!acceptsEnergyInput(container, inputsMethod, facing)) {
            return 0L;
        }
        return invokeAcceptEnergyOnly(container, acceptMethod, facing, voltage, amperage);
    }

    static boolean acceptsEnergyInput(Object container, Method inputsMethod, EnumFacing facing) {
        if (container == null) {
            return false;
        }
        if (inputsMethod == null) {
            return true;
        }
        try {
            Object acceptsSide = inputsMethod.invoke(container, facing);
            return !(acceptsSide instanceof Boolean flag) || flag;
        } catch (ReflectiveOperationException | RuntimeException failure) {
            if (LOGGED_REFLECTION_FAILURE.compareAndSet(false, true) || DEBUG_LOGGING) {
                AELog.warn(failure, "[GteuP2P] Failed to query inputsEnergy on container %s",
                    container.getClass().getName());
            }
            return false;
        }
    }

    private static long invokeAcceptEnergyOnly(Object container, Method acceptMethod,
                                               EnumFacing facing, long voltage, long amperage) {
        if (container == null || acceptMethod == null || voltage <= 0L || amperage <= 0L) {
            return 0L;
        }
        try {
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
        if (!this.isInputTunnel() || !this.isActive() || !this.enterTransfer()) {
            return 0L;
        }
        try {
            ContainerApi api = this.getContainerApi();
            return api == null ? 0L : this.sumDownstreamLong(api, api.energyCanBeInserted, SAFE_REPORTED_ENERGY_CAP);
        } finally {
            this.exitTransfer();
        }
    }

    long getNetworkCapacity() {
        if (!this.isInputTunnel() || !this.isActive() || !this.enterTransfer()) {
            return 0L;
        }
        try {
            ContainerApi api = this.getContainerApi();
            return api == null ? 0L : this.sumDownstreamLong(api, api.energyCapacity, SAFE_REPORTED_ENERGY_CAP);
        } finally {
            this.exitTransfer();
        }
    }

    long getNetworkStored() {
        if (!this.isInputTunnel() || !this.isActive() || !this.enterTransfer()) {
            return 0L;
        }
        try {
            ContainerApi api = this.getContainerApi();
            return api == null ? 0L : this.sumDownstreamLong(api, api.energyStored, SAFE_REPORTED_ENERGY_CAP);
        } finally {
            this.exitTransfer();
        }
    }

    /**
     * Reports the maximum input voltage accepted by active downstream targets, avoiding a hardcoded
     * {@code Integer.MAX_VALUE} declaration when inspecting or aggregating containers.
     */
    long getReportedInputVoltage() {
        if (!this.isInputTunnel() || !this.isActive() || !this.enterTransfer()) {
            return 0L;
        }
        try {
            ContainerApi api = this.getContainerApi();
            if (api == null) {
                return 0L;
            }
            long maxVoltage = 0L;
            for (GteuP2PTunnelPart output : this.collectActiveOutputs()) {
                Object container = adjacentAcceptingContainer(output, api);
                long value = invokeLongMethod(container, api.inputVoltage);
                if (value > maxVoltage) {
                    maxVoltage = Math.min(value, MAX_VOLTAGE);
                }
            }
            return maxVoltage;
        } finally {
            this.exitTransfer();
        }
    }

    /** Reports the summed input amperage of active downstream targets, capped to {@link #MAX_AMPERAGE}. */
    long getReportedInputAmperage() {
        if (!this.isInputTunnel() || !this.isActive() || !this.enterTransfer()) {
            return 0L;
        }
        try {
            ContainerApi api = this.getContainerApi();
            return api == null ? 0L : this.sumDownstreamLong(api, api.inputAmperage, MAX_AMPERAGE);
        } finally {
            this.exitTransfer();
        }
    }

    /**
     * Reports the delivered output voltage (after the 5% tunnel loss) based on the active upstream
     * input tunnel's connected source or cable rating.
     */
    long getReportedOutputVoltage() {
        if (this.isInputTunnel() || !this.isActive() || !this.enterTransfer()) {
            return 0L;
        }
        try {
            ContainerApi api = this.getContainerApi();
            if (api == null) {
                return 0L;
            }
            long maxSourceVoltage = 0L;
            for (GteuP2PTunnelPart input : this.collectActiveInputs()) {
                Object container = adjacentContainer(input);
                long value = readSourceSpec(container, api.outputVoltage, api.inputVoltage);
                if (value > maxSourceVoltage) {
                    maxSourceVoltage = Math.min(value, MAX_VOLTAGE);
                }
            }
            return maxSourceVoltage > 0L ? GteuP2PTunnelMath.deliveredVoltage(maxSourceVoltage) : 0L;
        } finally {
            this.exitTransfer();
        }
    }

    /** Reports the upstream source/cable amperage available on this output tunnel, capped to {@link #MAX_AMPERAGE}. */
    long getReportedOutputAmperage() {
        if (this.isInputTunnel() || !this.isActive() || !this.enterTransfer()) {
            return 0L;
        }
        try {
            ContainerApi api = this.getContainerApi();
            if (api == null) {
                return 0L;
            }
            long totalAmps = 0L;
            for (GteuP2PTunnelPart input : this.collectActiveInputs()) {
                Object container = adjacentContainer(input);
                long value = readSourceSpec(container, api.outputAmperage, api.inputAmperage);
                if (value > 0L) {
                    if (value >= MAX_AMPERAGE - totalAmps) {
                        return MAX_AMPERAGE;
                    }
                    totalAmps += value;
                }
            }
            return totalAmps;
        } finally {
            this.exitTransfer();
        }
    }

    private List<GteuP2PTunnelPart> collectActiveInputs() {
        List<GteuP2PTunnelPart> inputs = this.getInputs();
        if (inputs == null || inputs.isEmpty()) {
            GteuP2PTunnelPart single = this.getInput();
            if (single != null && single != this && single.isActive()) {
                return List.of(single);
            }
            return List.of();
        }
        List<GteuP2PTunnelPart> active = new ArrayList<>(inputs.size());
        for (GteuP2PTunnelPart input : inputs) {
            if (input != null && input != this && input.isActive()) {
                active.add(input);
            }
        }
        return active;
    }

    private static Object adjacentContainer(GteuP2PTunnelPart part) {
        if (part == null) {
            return null;
        }
        EnumFacing side = part.getSide();
        if (side == null) {
            return null;
        }
        return part.resolveAdjacentContainer(side.getOpposite());
    }

    private static Object adjacentAcceptingContainer(GteuP2PTunnelPart output, ContainerApi api) {
        if (output == null || api == null) {
            return null;
        }
        EnumFacing side = output.getSide();
        if (side == null) {
            return null;
        }
        EnumFacing targetFace = side.getOpposite();
        Object container = output.resolveAdjacentContainer(targetFace);
        if (container == null || !api.containerClass.isInstance(container)) {
            return null;
        }
        if (!acceptsEnergyInput(container, api.inputsEnergy, targetFace)) {
            return null;
        }
        return container;
    }

    /**
     * Reads a source container's primary output spec, falling back to its input spec for GregTech
     * {@code EnergyNetHandler} cables which only report cable voltage/amperage via {@code getInput*()}.
     */
    static long readSourceSpec(Object container, Method primaryMethod, Method fallbackMethod) {
        long primary = invokeLongMethod(container, primaryMethod);
        if (primary > 0L) {
            return primary;
        }
        return invokeLongMethod(container, fallbackMethod);
    }

    static long invokeLongMethod(Object container, Method metricMethod) {
        if (container == null || metricMethod == null) {
            return 0L;
        }
        try {
            Object value = metricMethod.invoke(container);
            return value instanceof Long amount && amount > 0L ? amount : 0L;
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return 0L;
        }
    }

    private long sumDownstreamLong(ContainerApi api, Method metricMethod, long cap) {
        if (api == null || metricMethod == null) {
            return 0L;
        }
        long total = 0L;
        for (GteuP2PTunnelPart output : this.collectActiveOutputs()) {
            Object container = adjacentAcceptingContainer(output, api);
            long amount = invokeLongMethod(container, metricMethod);
            if (amount > 0L) {
                if (amount >= cap - total) {
                    return cap;
                }
                total += amount;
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
