package ae2.me;

import ae2.api.config.Actionable;
import ae2.api.config.RedstoneMode;
import ae2.api.config.Settings;
import ae2.api.networking.GridFlags;
import ae2.api.networking.GridHelper;
import ae2.api.networking.GridServices;
import ae2.api.networking.IGrid;
import ae2.api.networking.IGridNode;
import ae2.api.networking.IGridNodeListener;
import ae2.api.networking.IGridNodeService;
import ae2.api.networking.IGridService;
import ae2.api.networking.IGridServiceProvider;
import ae2.api.networking.IStackWatcher;
import ae2.api.networking.crafting.ICraftingService;
import ae2.api.networking.crafting.ICraftingWatcherNode;
import ae2.api.networking.energy.IEnergyService;
import ae2.api.networking.energy.IEnergyWatcher;
import ae2.api.networking.energy.IEnergyWatcherNode;
import ae2.api.networking.pathing.IPathingService;
import ae2.api.networking.storage.IStorageService;
import ae2.api.networking.ticking.ITickManager;
import ae2.api.parts.IPartHost;
import ae2.api.parts.IPartItem;
import ae2.api.stacks.AEKey;
import ae2.api.util.AEColor;
import ae2.core.AEConfig;
import ae2.core.definitions.AEBlocks;
import ae2.core.definitions.AEParts;
import ae2.me.helpers.GridServiceContainer;
import ae2.me.service.CraftingService;
import ae2.me.service.EnergyService;
import ae2.me.service.PathingService;
import ae2.me.service.StorageService;
import ae2.me.service.TickManagerService;
import ae2.parts.automation.StorageLevelEmitterPart;
import ae2.parts.misc.ToggleBusPart;
import ae2.tile.networking.TileCableBus;
import ae2.tile.networking.TileEnergyCell;
import ae2.util.HeightTestWorld;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.EnumSkyBlock;
import net.minecraft.world.World;
import net.minecraft.world.WorldProviderSurface;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraftforge.fml.common.Loader;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GridMergeEnergyReentrancyTest {
    private static AutoCloseable bootstrapHandle;
    private static Object previousNamedMods;

    private final List<GridNode> nodes = new ArrayList<>();
    private final List<Runnable> teardownCallbacks = new ArrayList<>();
    private List<Object> savedRegistry;

    @BeforeAll
    static void bootstrap() throws Exception {
        var mods = Loader.class.getDeclaredField("namedMods");
        mods.setAccessible(true);
        previousNamedMods = mods.get(Loader.instance());
        if (previousNamedMods == null) {
            mods.set(Loader.instance(), Collections.emptyMap());
        }
        bootstrapHandle = HeightTestWorld.bootstrap();
    }

    @AfterAll
    static void teardownBootstrap() throws Exception {
        var mods = Loader.class.getDeclaredField("namedMods");
        mods.setAccessible(true);
        mods.set(Loader.instance(), previousNamedMods);
        if (bootstrapHandle != null) {
            bootstrapHandle.close();
        }
    }

    @SuppressWarnings("unchecked")
    @BeforeEach
    void snapshotRegistry() throws Exception {
        var registry = registryList();
        this.savedRegistry = new ArrayList<>(registry);
        registry.clear();
    }

    @AfterEach
    void restoreState() throws Exception {
        for (int i = teardownCallbacks.size() - 1; i >= 0; i--) {
            teardownCallbacks.get(i).run();
        }
        teardownCallbacks.clear();
        for (int i = nodes.size() - 1; i >= 0; i--) {
            nodes.get(i).destroy();
        }
        nodes.clear();
        var registry = registryList();
        registry.clear();
        registry.addAll(this.savedRegistry);
    }

    /**
     * Reproduces crash-2026-12-24_16.20.14-server.txt with zero nodes in localStorage:
     * When a brand-new single-node Grid is created for a node whose early service callback
     * (running before EnergyService.addNode) reentrantly merges it into another grid,
     * Grid.remove must not call EnergyService.removeNode on the unadded node.
     */
    @Test
    void reentrantMergeOutOfFreshGridBeforeEnergyServiceAddNodeDoesNotCrash() {
        GridServices.register(ITickManager.class, TickManagerService.class);
        GridServices.register(IPathingService.class, PathingService.class);
        GridServices.register(EarlyCallbackService.class, EarlyCallbackService.class);
        GridServices.register(IEnergyService.class, EnergyService.class);

        double perNode = AEConfig.instance().getGridEnergyStoragePerNode();
        var outerA = readyNode();
        var outerB = readyNode();
        GridHelper.createConnection(outerA, outerB);
        var outerGrid = outerA.getInternalGrid();
        assertEquals(0, outerGrid.getEnergyService().injectPower(25, Actionable.MODULATE));

        // Unattached node with saved buffered energy that triggers a merge before EnergyService.addNode runs
        var emitter = new GridNode(null, new Object(), (owner, n) -> {
        }, EnumSet.noneOf(GridFlags.class));
        nodes.add(emitter);
        var savedContainer = new NBTTagCompound();
        var savedNodeTag = new NBTTagCompound();
        savedNodeTag.setDouble("e", 15.0);
        savedContainer.setTag("gn", savedNodeTag);
        emitter.loadFromNBT("gn", savedContainer);

        var fired = new AtomicBoolean();
        emitter.addService(EarlyCallbackHook.class, () -> {
            if (fired.compareAndSet(false, true)) {
                GridHelper.createConnection(emitter, outerA);
            }
        });

        emitter.markReady();

        assertTrue(fired.get());
        assertSame(outerGrid, emitter.getMyGrid());
        assertEquals(3, outerGrid.size());
        assertEquals(3 * perNode, outerGrid.getEnergyService().getMaxStoredPower(), 1e-6);
        assertEquals(40.0, outerGrid.getEnergyService().getStoredPower(), 1e-4);
        assertTrue(emitter.hasConnection(outerA));
    }

    /**
     * Reproduces reentrant merge during GridConnection.create where an early service callback
     * merges the half-registered node and its neighbors into a larger third grid, disposing
     * the outer merge target grid mid-propagation.
     */
    @Test
    void reentrantMergeBeforeEnergyServiceAddNodeDoesNotUnderflowGridEnergyStorage() {
        GridServices.register(ITickManager.class, TickManagerService.class);
        GridServices.register(IPathingService.class, PathingService.class);
        GridServices.register(EarlyCallbackService.class, EarlyCallbackService.class);
        GridServices.register(IEnergyService.class, EnergyService.class);

        var cellNode = readyNode();
        var emitterNode = readyNode();
        var toggleMainNode = readyNode();
        var toggleOuterNode = readyNode();
        var bigA = readyNode();
        var bigB = readyNode();
        var bigC = readyNode();

        // Outer network on toggle bus outer side (4 nodes, larger than target cell grid)
        GridHelper.createConnection(toggleOuterNode, bigA);
        GridHelper.createConnection(bigA, bigB);
        GridHelper.createConnection(bigB, bigC);

        // Inner network with level emitter + toggle bus main node (2 nodes)
        GridHelper.createConnection(emitterNode, toggleMainNode);

        // Give the cell grid 1 node and inject known energy into both grids
        var cellGrid = cellNode.getInternalGrid();
        var outerGrid = toggleOuterNode.getInternalGrid();
        double perNode = AEConfig.instance().getGridEnergyStoragePerNode();
        assertEquals(0, cellGrid.getEnergyService().injectPower(10, Actionable.MODULATE));
        assertEquals(0, outerGrid.getEnergyService().injectPower(40, Actionable.MODULATE));
        assertEquals(0, emitterNode.getInternalGrid().getEnergyService().injectPower(20, Actionable.MODULATE));

        // When emitterNode enters cellGrid (which is being merged from cellNode -> emitterNode),
        // EarlyCallbackService fires before EnergyService.addNode(emitterNode) and closes the toggle bus.
        var fired = new AtomicBoolean();
        emitterNode.addService(EarlyCallbackHook.class, () -> {
            if (emitterNode.getMyGrid() == cellGrid && fired.compareAndSet(false, true)) {
                GridHelper.createConnection(toggleMainNode, toggleOuterNode);
            }
        });

        // Connect cellNode (size 1) and emitterNode (size 2 -> wait, make cellGrid bigger than emitter's grid so cellGrid wins outer merge)
        var cellExtraA = readyNode();
        var cellExtraB = readyNode();
        GridHelper.createConnection(cellNode, cellExtraA);
        GridHelper.createConnection(cellExtraA, cellExtraB);

        // Now cellGrid has 3 nodes, emitterGrid has 2 nodes, outerGrid has 4 nodes.
        // Outer merge picks cellGrid (3 >= 2) and propagates cellGrid into emitterNode -> EarlyCallbackService
        // fires before EnergyService.addNode(emitterNode) -> toggle bus connects toggleMainNode to outerGrid (4 > 3),
        // pulling emitterNode + cellGrid into outerGrid!
        GridHelper.createConnection(cellNode, emitterNode);

        assertTrue(fired.get(), "Expected early service callback to trigger reentrant merge");
        var merged = cellNode.getMyGrid();
        assertNotNull(merged);
        assertSame(merged, emitterNode.getMyGrid());
        assertSame(merged, toggleMainNode.getMyGrid());
        assertSame(merged, toggleOuterNode.getMyGrid());
        assertSame(merged, bigA.getMyGrid());
        assertSame(merged, bigB.getMyGrid());
        assertSame(merged, bigC.getMyGrid());
        assertSame(merged, cellExtraA.getMyGrid());
        assertSame(merged, cellExtraB.getMyGrid());
        assertEquals(9, merged.size());
        assertEquals(9 * perNode, merged.getEnergyService().getMaxStoredPower(), 1e-6);
        assertEquals(70.0, merged.getEnergyService().getStoredPower(), 1e-4);
        assertTrue(cellNode.hasConnection(emitterNode));
        assertTrue(emitterNode.hasConnection(cellNode));
    }

    /**
     * Reproduces crash-2026-12-24_18.07.53-server.txt:
     * 1) If a service fails during Grid.add (e.g. swallowed by CableBusContainer.addToWorld),
     *    the node must be rolled back cleanly so GridEnergyStorage.nodeCount stays aligned with Grid.machines.
     * 2) During EnergyService.onServerEndTick -> publicPowerState -> Grid.notifyAllNodes(POWER),
     *    a level emitter updating its neighbor ToggleBusPart to merge the ticking grid into a better grid
     *    must cleanly remove all nodes from the ticking grid without throwing.
     */
    @Test
    void powerStateNotificationMergeAndFailedAddRollbackKeepEnergyStorageSynchronized() throws Exception {
        GridServices.register(ITickManager.class, TickManagerService.class);
        GridServices.register(IPathingService.class, PathingService.class);
        GridServices.register(IEnergyService.class, EnergyService.class);
        GridServices.register(IStorageService.class, StorageService.class);
        GridServices.register(ICraftingService.class, CraftingService.class);
        GridServices.register(FailingLateService.class, FailingLateService.class);

        double perNode = AEConfig.instance().getGridEnergyStoragePerNode();

        // First verify rollback when a late service throws during Grid.add
        var base = readyNode();
        var failing = readyNode();
        failing.addService(FailingHook.class, () -> {
            throw new IllegalStateException("simulated late service add failure");
        });
        var baseGrid = base.getInternalGrid();
        assertThrows(IllegalStateException.class, () -> failing.setGrid(baseGrid));
        assertEquals(1, baseGrid.size());
        assertEquals(perNode, baseGrid.getEnergyService().getMaxStoredPower(), 1e-6);
        assertFalse(baseGrid.getNodes().iterator().next() == failing);

        // Now set up the publicPowerState -> notifyAllNodes(POWER) -> LevelEmitter -> ToggleBus -> mergeGrids scenario
        var toggleMain = readyNode();
        var toggleOuter = readyNode();
        var outerA = readyNode();
        var outerB = readyNode();
        var outerC = readyNode();
        GridHelper.createConnection(toggleOuter, outerA);
        GridHelper.createConnection(outerA, outerB);
        GridHelper.createConnection(outerB, outerC);

        var mergedByPower = new AtomicBoolean();
        var emitter = new GridNode(null, new Object(), new IGridNodeListener<>() {
            @Override
            public void onSaveChanges(Object owner, IGridNode node) {
            }

            @Override
            public void onStateChanged(Object owner, IGridNode node, State state) {
                if (state == State.POWER && node.isPowered() && mergedByPower.compareAndSet(false, true)) {
                    // Simulates AbstractLevelEmitterPart.updateState -> ToggleBusPart.onNeighborChanged -> createConnection
                    GridHelper.createConnection(toggleMain, toggleOuter);
                }
            }
        }, EnumSet.noneOf(GridFlags.class));
        nodes.add(emitter);
        emitter.markReady();

        GridHelper.createConnection(base, emitter);
        GridHelper.createConnection(emitter, toggleMain);

        var tickingGrid = base.getInternalGrid();
        var outerGrid = toggleOuter.getInternalGrid();
        assertEquals(3, tickingGrid.size());
        assertEquals(3 * perNode, tickingGrid.getEnergyService().getMaxStoredPower(), 1e-6);
        assertEquals(0, tickingGrid.getEnergyService().injectPower(30, Actionable.MODULATE));
        assertEquals(0, outerGrid.getEnergyService().injectPower(40, Actionable.MODULATE));

        // Power the larger outerGrid first so it has equal priority (1) and larger size (4 > 3),
        // matching crash-2026-12-24_18.07.53 where the ticking grid is merged OUT into the outer grid.
        ((EnergyService) outerGrid.getEnergyService()).onServerEndTick();
        assertTrue(outerGrid.getEnergyService().isNetworkPowered());

        // Trigger EnergyService.onServerEndTick -> publicPowerState(true) -> Grid.notifyAllNodes(POWER)
        ((EnergyService) tickingGrid.getEnergyService()).onServerEndTick();

        assertTrue(mergedByPower.get(), "Expected power notification to trigger toggle bus merge");
        var finalGrid = base.getMyGrid();
        assertSame(outerGrid, finalGrid);
        assertSame(finalGrid, emitter.getMyGrid());
        assertSame(finalGrid, toggleMain.getMyGrid());
        assertSame(finalGrid, toggleOuter.getMyGrid());
        assertEquals(7, finalGrid.size());
        assertEquals(7 * perNode, finalGrid.getEnergyService().getMaxStoredPower(), 1e-6);
        assertTrue(tickingGrid.isEmpty());
    }

    /**
     * Tests real CraftingService.addNode -> ICraftingWatcherNode.updateWatcher reentrancy
     * and IEnergyWatcherNode.updateWatcher reentrancy during mergeGrids.
     */
    @Test
    void craftingAndEnergyWatcherCallbacksDuringMergeReconcileAllNodesIntoOneGrid() {
        GridServices.register(ITickManager.class, TickManagerService.class);
        GridServices.register(IPathingService.class, PathingService.class);
        GridServices.register(IEnergyService.class, EnergyService.class);
        GridServices.register(IStorageService.class, StorageService.class);
        GridServices.register(ICraftingService.class, CraftingService.class);

        double perNode = AEConfig.instance().getGridEnergyStoragePerNode();

        var cellA = readyNode();
        var cellB = readyNode();
        var cellC = readyNode();
        GridHelper.createConnection(cellA, cellB);
        GridHelper.createConnection(cellB, cellC);
        var cellGrid = cellA.getInternalGrid();

        var outer1 = readyNode();
        var outer2 = readyNode();
        var outer3 = readyNode();
        var outer4 = readyNode();
        var outer5 = readyNode();
        GridHelper.createConnection(outer1, outer2);
        GridHelper.createConnection(outer2, outer3);
        GridHelper.createConnection(outer3, outer4);
        GridHelper.createConnection(outer4, outer5);

        var emitter = readyNode();
        var toggleInner = readyNode();
        var straggler = readyNode();
        GridHelper.createConnection(emitter, toggleInner);
        GridHelper.createConnection(emitter, straggler);

        var reentered = new AtomicBoolean();
        emitter.addService(ICraftingWatcherNode.class, new ICraftingWatcherNode() {
            @Override
            public void updateWatcher(IStackWatcher newWatcher) {
                if (emitter.getMyGrid() == cellGrid && reentered.compareAndSet(false, true)) {
                    GridHelper.createConnection(toggleInner, outer1);
                }
            }

            @Override
            public void onRequestChange(AEKey what) {
            }

            @Override
            public void onCraftableChange(AEKey what) {
            }
        });
        emitter.addService(IEnergyWatcherNode.class, new IEnergyWatcherNode() {
            @Override
            public void updateWatcher(IEnergyWatcher newWatcher) {
                newWatcher.add(10);
            }

            @Override
            public void onThresholdPass(IEnergyService energyGrid) {
            }
        });

        // Merge cellGrid (size 3) with emitter's grid (size 3); cellGrid wins tie, starts propagating into emitter,
        // whose CraftingWatcher callback connects toggleInner to outer1 (size 5), pulling components into outerGrid!
        GridHelper.createConnection(cellA, emitter);

        assertTrue(reentered.get());
        var surviving = cellA.getMyGrid();
        assertNotNull(surviving);
        assertFalse(surviving.isEmpty());
        for (var node : nodes) {
            assertSame(surviving, node.getMyGrid(), "Every connected node must share the single reconciled grid");
        }
        assertEquals(nodes.size(), surviving.size());
        assertEquals(nodes.size() * perNode, surviving.getEnergyService().getMaxStoredPower(), 1e-6);
    }

    /**
     * Verifies ToggleBusPart handles reentrant onNeighborChanged flips during createConnection / destroy
     * and bounds 0-tick feedback oscillations without crashing or leaving state inverted.
     */
    @Test
    void toggleBusPartHandlesReentrantRedstoneFlipsAndOscillationSafely() throws Exception {
        GridServices.register(ITickManager.class, TickManagerService.class);
        GridServices.register(IPathingService.class, PathingService.class);
        GridServices.register(IEnergyService.class, EnergyService.class);

        var redstone = new AtomicBoolean(false);
        var host = (IPartHost) Proxy.newProxyInstance(
            IPartHost.class.getClassLoader(),
            new Class<?>[]{IPartHost.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "hasRedstone" -> redstone.get();
                case "markForUpdate", "markForSave" -> null;
                default -> null;
            });

        @SuppressWarnings("unchecked")
        var item = (IPartItem<ToggleBusPart>) Proxy.newProxyInstance(
            IPartItem.class.getClassLoader(),
            new Class<?>[]{IPartItem.class},
            (proxy, method, args) -> null);

        var serverWorld = HeightTestWorld.allocate(WorldServer.class);
        var tile = new TileEntity() {};
        tile.setWorld(serverWorld);
        var toggleBus = new ToggleBusPart(item);
        toggleBus.setPartHostInfo(net.minecraft.util.EnumFacing.NORTH, host, tile);

        var flipOnConnect = new AtomicBoolean(false);
        var flipOnDisconnect = new AtomicBoolean(false);
        var mainNode = new GridNode(null, new Object(), new IGridNodeListener<>() {
            @Override
            public void onSaveChanges(Object owner, IGridNode node) {
            }

            @Override
            public void onGridChanged(Object owner, IGridNode node) {
                if (flipOnConnect.compareAndSet(true, false)) {
                    // Redstone turns back OFF mid-createConnection!
                    redstone.set(false);
                    toggleBus.onNeighborChanged(null, null, null);
                } else if (flipOnDisconnect.compareAndSet(true, false)) {
                    // Redstone turns back ON mid-destroy!
                    redstone.set(true);
                    toggleBus.onNeighborChanged(null, null, null);
                }
            }
        }, EnumSet.noneOf(GridFlags.class));
        nodes.add(mainNode);
        mainNode.markReady();
        var outerNode = readyNode();
        var outerPeer = readyNode();
        GridHelper.createConnection(outerNode, outerPeer);

        installManagedNode(toggleBus.getMainNode(), mainNode);
        installManagedNode(getOuterManagedNode(toggleBus), outerNode);

        // Flip redstone ON; outerGrid (size 2) wins so mainNode migrates and fires onGridChanged mid-createConnection,
        // flipping redstone OFF! ToggleBusPart must converge to disconnected.
        flipOnConnect.set(true);
        redstone.set(true);
        toggleBus.onNeighborChanged(null, null, null);
        assertFalse(flipOnConnect.get(), "Expected reentrant redstone flip during createConnection");
        assertFalse(mainNode.hasConnection(outerNode), "Toggle bus must disconnect when redstone turned off mid-connect");
        assertFalse(outerNode.hasConnection(mainNode));

        // Now connect cleanly, then turn OFF and reentrantly flip back ON during destroy().
        redstone.set(true);
        toggleBus.onNeighborChanged(null, null, null);
        assertTrue(mainNode.hasConnection(outerNode));
        flipOnDisconnect.set(true);
        redstone.set(false);
        toggleBus.onNeighborChanged(null, null, null);
        assertFalse(flipOnDisconnect.get(), "Expected reentrant redstone flip during destroy");
        assertTrue(mainNode.hasConnection(outerNode), "Toggle bus must reconnect when redstone turned on mid-disconnect");

        // Disconnect cleanly before testing bounded oscillation.
        redstone.set(false);
        toggleBus.onNeighborChanged(null, null, null);
        assertFalse(mainNode.hasConnection(outerNode));

        // Now test bounded oscillation: every grid change flips redstone!
        var oscillating = new AtomicBoolean(false);
        var flips = new AtomicInteger();
        var oscillator = new GridNode(null, new Object(), new IGridNodeListener<>() {
            @Override
            public void onSaveChanges(Object owner, IGridNode node) {
            }

            @Override
            public void onGridChanged(Object owner, IGridNode node) {
                if (oscillating.get()) {
                    flips.incrementAndGet();
                    redstone.set(!redstone.get());
                    toggleBus.onNeighborChanged(null, null, null);
                }
            }
        }, EnumSet.noneOf(GridFlags.class));
        nodes.add(oscillator);
        oscillator.markReady();
        GridHelper.createConnection(mainNode, oscillator);
        var outerPeer2 = readyNode();
        GridHelper.createConnection(outerPeer, outerPeer2);

        oscillating.set(true);
        redstone.set(true);
        toggleBus.onNeighborChanged(null, null, null);
        oscillating.set(false);
        assertTrue(flips.get() > 0 && flips.get() <= 8, "Oscillation must terminate cleanly, got flips=" + flips.get());
    }

    /**
     * Verifies reentrant callbacks during mergeGrids that already create the same connection or destroy an endpoint
     * do not leave duplicate connections, dangling connections, or energy count drift.
     */
    @Test
    void mergeGridsHandlesReentrantDuplicateConnectAndEndpointDestroy() {
        GridServices.register(ITickManager.class, TickManagerService.class);
        GridServices.register(IPathingService.class, PathingService.class);
        GridServices.register(IEnergyService.class, EnergyService.class);

        double perNode = AEConfig.instance().getGridEnergyStoragePerNode();

        // Case 1: callback during mergeGrids already connects a and b
        var a1 = readyNode();
        var a1Extra = readyNode();
        GridHelper.createConnection(a1, a1Extra);
        var armReconnect = new AtomicBoolean(false);
        var reconnected = new AtomicBoolean(false);
        var b1 = new GridNode(null, new Object(), new IGridNodeListener<>() {
            @Override
            public void onSaveChanges(Object owner, IGridNode node) {
            }

            @Override
            public void onGridChanged(Object owner, IGridNode node) {
                if (armReconnect.compareAndSet(true, false)) {
                    reconnected.set(true);
                    GridHelper.createConnection(a1, node);
                }
            }
        }, EnumSet.noneOf(GridFlags.class));
        nodes.add(b1);
        b1.markReady();
        armReconnect.set(true);
        var conn = GridHelper.createConnection(a1, b1);
        assertTrue(reconnected.get());
        assertNotNull(conn);
        assertTrue(a1.hasConnection(b1));
        assertTrue(b1.hasConnection(a1));
        assertSame(a1.getMyGrid(), b1.getMyGrid());
        assertEquals(3 * perNode, a1.getMyGrid().getEnergyService().getMaxStoredPower(), 1e-6);

        // Case 2: callback during mergeGrids destroys endpoint b2
        var a2 = readyNode();
        var a2Extra = readyNode();
        GridHelper.createConnection(a2, a2Extra);
        var armDestroy = new AtomicBoolean(false);
        var destroyed = new AtomicBoolean(false);
        var b2 = new GridNode(null, new Object(), new IGridNodeListener<>() {
            @Override
            public void onSaveChanges(Object owner, IGridNode node) {
            }

            @Override
            public void onGridChanged(Object owner, IGridNode node) {
                if (armDestroy.compareAndSet(true, false)) {
                    destroyed.set(true);
                    ((GridNode) node).destroy();
                }
            }
        }, EnumSet.noneOf(GridFlags.class));
        nodes.add(b2);
        b2.markReady();
        armDestroy.set(true);
        GridHelper.createConnection(a2, b2);
        assertTrue(destroyed.get());
        assertFalse(a2.hasConnection(b2));
        assertFalse(b2.hasConnection(a2));
        assertEquals(2, a2.getMyGrid().size());
        assertEquals(2 * perNode, a2.getMyGrid().getEnergyService().getMaxStoredPower(), 1e-6);
    }

    /**
     * Verifies nested beginVisit calls do not corrupt the outer visitor's visited tracking.
     */
    @Test
    void nestedBeginVisitDoesNotRevisitOuterNodes() {
        GridServices.register(ITickManager.class, TickManagerService.class);
        GridServices.register(IPathingService.class, PathingService.class);
        GridServices.register(IEnergyService.class, EnergyService.class);

        var a = readyNode();
        var b = readyNode();
        var c = readyNode();
        GridHelper.createConnection(a, b);
        GridHelper.createConnection(b, c);
        GridHelper.createConnection(c, a);

        var outerSeen = new ReferenceOpenHashSet<IGridNode>();
        var nestedDone = new AtomicBoolean();
        a.beginVisit(node -> {
            assertTrue(outerSeen.add(node), "Outer beginVisit must not revisit " + node);
            if (node == b && nestedDone.compareAndSet(false, true)) {
                c.beginVisit(inner -> true);
            }
            return true;
        });
        assertEquals(3, outerSeen.size());
    }

    /**
     * End-to-end integration test covering the exact real call chain from crash-2026-12-24_16.20.14-server.txt:
     * TileEnergyCell.onReady -> InWorldGridNode.findInWorldConnections -> GridConnection.mergeGrids -> Grid.add
     * -> StorageService/CraftingService.addNode -> StorageLevelEmitterPart.updateWatcher -> updateReportingValue
     * -> AbstractLevelEmitterPart.updateState -> Platform.notifyBlocksOfNeighbors -> World.notifyNeighborsOfStateChange
     * -> CableBusBlock.neighborChanged -> TileCableBus.onNeighborChanged -> CableBusContainer.onNeighborChanged
     * -> ToggleBusPart.onNeighborChanged -> ToggleBusPart.updateInternalState -> GridHelper.createConnection
     * -> GridConnection.mergeGrids -> Grid.remove -> EnergyService.removeNode -> GridEnergyStorage.removeNode.
     *
     * Tested both in normal InitGridServices registration order and with CraftingService ordered ahead of
     * EnergyService on the target grid (matching the hash-order trigger in the crash report).
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void realTileEnergyCellOnReadyWithStorageLevelEmitterAndToggleBusReentersMergeCleanly(
        boolean craftingBeforeEnergyOnCellGrid) throws Exception {
        GridServices.register(ITickManager.class, TickManagerService.class);
        GridServices.register(IPathingService.class, PathingService.class);
        GridServices.register(IEnergyService.class, EnergyService.class);
        GridServices.register(IStorageService.class, StorageService.class);
        GridServices.register(ICraftingService.class, CraftingService.class);

        double perNode = AEConfig.instance().getGridEnergyStoragePerNode();
        var world = newInMemoryGridWorld();

        // 1) Larger powered outer network on the EAST side of the toggle bus (12 cables + toggleBus.outerNode = 13 nodes)
        TileCableBus outerCable = null;
        for (int x = 54; x <= 65; x++) {
            outerCable = placeCableBus(world, new BlockPos(x, 68, 44));
        }

        // 2) Toggle bus at (53,68,44): center cable + ToggleBusPart on EAST connecting to (54,68,44)
        var togglePos = new BlockPos(53, 68, 44);
        var toggleTile = placeCableBusWithPart(world, togglePos, AEParts.TOGGLE_BUS.item(), EnumFacing.EAST);
        var toggleBus = (ToggleBusPart) toggleTile.getPart(EnumFacing.EAST);
        assertNotNull(toggleBus);

        // 3) Bridge cables on Z=43 connecting emitter cable (52,68,44) to toggle bus center cable (53,68,44)
        placeCableBus(world, new BlockPos(52, 68, 43));
        placeCableBus(world, new BlockPos(53, 68, 43));

        // 4) Real StorageLevelEmitterPart at (52,68,44) facing EAST directly into togglePos (53,68,44)
        var emitterPos = new BlockPos(52, 68, 44);
        var emitterTile = placeCableBusWithPart(world, emitterPos, AEParts.LEVEL_EMITTER.item(), EnumFacing.EAST);
        var emitter = (StorageLevelEmitterPart) emitterTile.getPart(EnumFacing.EAST);
        assertNotNull(emitter);
        emitter.getConfigManager().putSetting(Settings.REDSTONE_EMITTER, RedstoneMode.LOW_SIGNAL);
        emitter.setReportingValue(10);

        // 5) Powered cell-side network on the WEST side of TileEnergyCell (8 cables at x=43..50)
        TileCableBus cellSideCable = null;
        for (int x = 43; x <= 50; x++) {
            cellSideCable = placeCableBus(world, new BlockPos(x, 68, 44));
        }

        var outerGrid = (Grid) outerCable.getGridNode(null).grid();
        var emitterGrid = (Grid) emitter.getMainNode().getGrid();
        var cellSideGrid = (Grid) cellSideCable.getGridNode(null).grid();
        assertNotNull(outerGrid);
        assertNotNull(emitterGrid);
        assertNotNull(cellSideGrid);
        assertEquals(13, outerGrid.size());
        assertEquals(6, emitterGrid.size());
        assertEquals(8, cellSideGrid.size());

        // Power both outerGrid (size 13) and cellSideGrid (size 8), leaving emitterGrid unpowered
        assertEquals(0, outerGrid.getEnergyService().injectPower(120, Actionable.MODULATE));
        ((EnergyService) outerGrid.getEnergyService()).onServerEndTick();
        assertTrue(outerGrid.getEnergyService().isNetworkPowered());

        assertEquals(0, cellSideGrid.getEnergyService().injectPower(80, Actionable.MODULATE));
        ((EnergyService) cellSideGrid.getEnergyService()).onServerEndTick();
        assertTrue(cellSideGrid.getEnergyService().isNetworkPowered());

        assertFalse(emitterGrid.getEnergyService().isNetworkPowered());
        assertEquals(0, emitter.isProvidingWeakPower());
        var toggleMain = (GridNode) toggleBus.getMainNode().getNode();
        var toggleOuter = (GridNode) toggleBus.getExternalFacingNode();
        assertNotNull(toggleMain);
        assertNotNull(toggleOuter);
        assertFalse(toggleMain.hasConnection(toggleOuter));

        if (craftingBeforeEnergyOnCellGrid) {
            // Reorder cellSideGrid's orderedServices so CraftingService runs before EnergyService,
            // exercising the exact crash-2026-12-24_16.20.14 stack order.
            reorderGridServiceFirst(cellSideGrid, ICraftingService.class);
        }

        // 6) Place real TileEnergyCell at (51,68,44) between cellSideGrid (WEST) and emitterGrid (EAST), then ready it!
        var cellPos = new BlockPos(51, 68, 44);
        var energyCell = new TileEnergyCell();
        energyCell.setWorld(world);
        energyCell.setPos(cellPos);
        world.place(cellPos, AEBlocks.ENERGY_CELL.block().getDefaultState(), energyCell);
        teardownCallbacks.add(energyCell::onChunkUnloaded);

        world.clearCapturedStacks();
        world.captureRedstoneStacks = true;
        energyCell.onReady();
        world.captureRedstoneStacks = false;

        // Verify the real crash-2026-12-24_16.20.14 production call chain actually ran!
        String expectedServiceMethod = craftingBeforeEnergyOnCellGrid
            ? "ae2.me.service.CraftingService.addNode"
            : "ae2.me.service.StorageService.addNode";
        assertTrue(world.hasStackContaining(
            "ae2.tile.networking.TileEnergyCell.onReady",
            "ae2.me.InWorldGridNode.findInWorldConnections",
            "ae2.me.GridConnection.mergeGrids",
            expectedServiceMethod,
            "ae2.parts.automation.StorageLevelEmitterPart.updateReportingValue",
            "ae2.parts.automation.AbstractLevelEmitterPart.updateState",
            "ae2.util.Platform.notifyBlocksOfNeighbors",
            "ae2.block.networking.CableBusBlock.neighborChanged",
            "ae2.parts.misc.ToggleBusPart.onNeighborChanged"),
            "Expected real TileEnergyCell.onReady -> LevelEmitter -> ToggleBus neighbor chain; captured: "
                + world.formatCapturedStacks());

        // Verify emitter output, toggle bus closure, single surviving grid, and exact energy capacity accounting
        assertEquals(15, emitter.isProvidingWeakPower());
        assertTrue(toggleMain.hasConnection(toggleOuter), "ToggleBusPart must close when adjacent level emitter turns on");
        assertTrue(toggleOuter.hasConnection(toggleMain));

        var surviving = (Grid) energyCell.getMainNode().getGrid();
        assertSame(outerGrid, surviving);
        assertSame(surviving, emitter.getMainNode().getGrid());
        assertSame(surviving, toggleMain.getMyGrid());
        assertSame(surviving, toggleOuter.getMyGrid());
        assertSame(surviving, cellSideCable.getGridNode(null).grid());
        assertTrue(cellSideGrid.isEmpty());
        assertTrue(emitterGrid.isEmpty());
        assertEquals(28, surviving.size());
        assertEquals(28 * perNode + energyCell.getAEMaxPower(), surviving.getEnergyService().getMaxStoredPower(), 1e-6);
    }

    /**
     * End-to-end integration test covering the exact real call chain from crash-2026-12-24_18.07.53-server.txt:
     * EnergyService.onServerEndTick -> EnergyService.publicPowerState -> Grid.notifyAllNodes(POWER)
     * -> AEBasePart$NodeListener.onStateChanged -> AbstractLevelEmitterPart.onMainNodeStateChanged
     * -> AbstractLevelEmitterPart.updateState -> Platform.notifyBlocksOfNeighbors -> World.notifyNeighborsOfStateChange
     * -> CableBusBlock.neighborChanged -> TileCableBus.onNeighborChanged -> CableBusContainer.onNeighborChanged
     * -> ToggleBusPart.onNeighborChanged -> ToggleBusPart.updateInternalState -> GridHelper.createConnection
     * -> GridConnection.mergeGrids -> Grid.remove -> EnergyService.removeNode -> GridEnergyStorage.removeNode.
     */
    @Test
    void realPublicPowerStateNotifyAllNodesWithStorageLevelEmitterAndToggleBusMergesCleanly() throws Exception {
        GridServices.register(ITickManager.class, TickManagerService.class);
        GridServices.register(IPathingService.class, PathingService.class);
        GridServices.register(IEnergyService.class, EnergyService.class);
        GridServices.register(IStorageService.class, StorageService.class);
        GridServices.register(ICraftingService.class, CraftingService.class);

        double perNode = AEConfig.instance().getGridEnergyStoragePerNode();
        var world = newInMemoryGridWorld();

        // 1) Larger powered outer network on the EAST side of the toggle bus (8 cables + toggleBus.outerNode = 9 nodes)
        TileCableBus outerCable = null;
        for (int x = 54; x <= 61; x++) {
            outerCable = placeCableBus(world, new BlockPos(x, 71, 44));
        }

        // 2) Toggle bus at (53,71,44): center cable + ToggleBusPart on EAST connecting to (54,71,44)
        var togglePos = new BlockPos(53, 71, 44);
        var toggleTile = placeCableBusWithPart(world, togglePos, AEParts.TOGGLE_BUS.item(), EnumFacing.EAST);
        var toggleBus = (ToggleBusPart) toggleTile.getPart(EnumFacing.EAST);
        assertNotNull(toggleBus);

        // 3) Bridge cables on Z=43 connecting emitter cable (52,71,44) to toggle bus center cable (53,71,44)
        placeCableBus(world, new BlockPos(52, 71, 43));
        placeCableBus(world, new BlockPos(53, 71, 43));

        // 4) Real StorageLevelEmitterPart at (52,71,44) facing EAST directly into togglePos (53,71,44)
        var emitterPos = new BlockPos(52, 71, 44);
        var emitterTile = placeCableBusWithPart(world, emitterPos, AEParts.LEVEL_EMITTER.item(), EnumFacing.EAST);
        var emitter = (StorageLevelEmitterPart) emitterTile.getPart(EnumFacing.EAST);
        assertNotNull(emitter);
        emitter.getConfigManager().putSetting(Settings.REDSTONE_EMITTER, RedstoneMode.LOW_SIGNAL);
        emitter.setReportingValue(10);

        var outerGrid = (Grid) outerCable.getGridNode(null).grid();
        var tickingGrid = (Grid) emitter.getMainNode().getGrid();
        assertNotNull(outerGrid);
        assertNotNull(tickingGrid);
        assertEquals(9, outerGrid.size());
        assertEquals(6, tickingGrid.size());

        // Power outerGrid first so it has equal priority (1) and larger size (9 > 6)
        assertEquals(0, outerGrid.getEnergyService().injectPower(80, Actionable.MODULATE));
        ((EnergyService) outerGrid.getEnergyService()).onServerEndTick();
        assertTrue(outerGrid.getEnergyService().isNetworkPowered());

        // Mark tickingGrid booted (as on a live server) and give it enough energy so onServerEndTick publishes POWER=true
        markGridBooted(tickingGrid);
        assertEquals(0, tickingGrid.getEnergyService().injectPower(60, Actionable.MODULATE));
        assertFalse(tickingGrid.getEnergyService().isNetworkPowered());
        assertEquals(0, emitter.isProvidingWeakPower());

        var toggleMain = (GridNode) toggleBus.getMainNode().getNode();
        var toggleOuter = (GridNode) toggleBus.getExternalFacingNode();
        assertNotNull(toggleMain);
        assertNotNull(toggleOuter);
        assertFalse(toggleMain.hasConnection(toggleOuter));

        world.clearCapturedStacks();
        world.captureRedstoneStacks = true;
        ((EnergyService) tickingGrid.getEnergyService()).onServerEndTick();
        world.captureRedstoneStacks = false;

        // Verify the real crash-2026-12-24_18.07.53 production call chain actually ran!
        assertTrue(world.hasStackContaining(
            "ae2.me.service.EnergyService.onServerEndTick",
            "ae2.me.service.EnergyService.publicPowerState",
            "ae2.me.Grid.notifyAllNodes",
            "ae2.parts.automation.AbstractLevelEmitterPart.onMainNodeStateChanged",
            "ae2.parts.automation.AbstractLevelEmitterPart.updateState",
            "ae2.util.Platform.notifyBlocksOfNeighbors",
            "ae2.block.networking.CableBusBlock.neighborChanged",
            "ae2.tile.networking.TileCableBus.onNeighborChanged",
            "ae2.parts.CableBusContainer.onNeighborChanged",
            "ae2.parts.misc.ToggleBusPart.onNeighborChanged"),
            "Expected real publicPowerState -> notifyAllNodes -> LevelEmitter -> ToggleBus chain; captured: "
                + world.formatCapturedStacks());

        assertEquals(15, emitter.isProvidingWeakPower());
        assertTrue(toggleMain.hasConnection(toggleOuter));
        assertTrue(toggleOuter.hasConnection(toggleMain));
        assertTrue(tickingGrid.isEmpty());

        var surviving = (Grid) emitter.getMainNode().getGrid();
        assertSame(outerGrid, surviving);
        assertSame(surviving, toggleMain.getMyGrid());
        assertSame(surviving, toggleOuter.getMyGrid());
        assertEquals(15, surviving.size());
        assertEquals(15 * perNode, surviving.getEnergyService().getMaxStoredPower(), 1e-6);
    }

    private TileCableBus placeCableBus(InMemoryGridWorld world, BlockPos pos) {
        return placeCableBusWithPart(world, pos, null, null);
    }

    private <T extends ae2.api.parts.IPart> TileCableBus placeCableBusWithPart(
        InMemoryGridWorld world, BlockPos pos, @Nullable IPartItem<T> sidePartItem, @Nullable EnumFacing side) {
        var tile = new TileCableBus();
        tile.setWorld(world);
        tile.setPos(pos);
        world.place(pos, AEBlocks.CABLE_BUS.block().getDefaultState(), tile);
        assertNotNull(tile.addPart(AEParts.COVERED_CABLE.item(AEColor.TRANSPARENT), null, null));
        if (sidePartItem != null && side != null) {
            assertNotNull(tile.addPart(sidePartItem, side, null));
        }
        tile.onReady();
        teardownCallbacks.add(() -> tile.getCableBus().removeFromWorld());
        return tile;
    }

    private static void markGridBooted(Grid grid) throws Exception {
        var pathing = grid.getPathingService();
        Field bootingField = PathingService.class.getDeclaredField("booting");
        bootingField.setAccessible(true);
        bootingField.setBoolean(pathing, false);
    }

    private static void reorderGridServiceFirst(Grid grid, Class<? extends IGridService> firstService) throws Exception {
        Field servicesField = Grid.class.getDeclaredField("services");
        servicesField.setAccessible(true);
        var container = (GridServiceContainer) servicesField.get(grid);
        var target = container.services().get(firstService);
        assertNotNull(target);
        var ordered = container.orderedServices();
        int index = -1;
        for (int i = 0; i < ordered.length; i++) {
            if (ordered[i] == target) {
                index = i;
                break;
            }
        }
        assertTrue(index >= 0);
        for (int i = index; i > 0; i--) {
            ordered[i] = ordered[i - 1];
        }
        ordered[0] = target;
    }

    private static InMemoryGridWorld newInMemoryGridWorld() throws Exception {
        var world = HeightTestWorld.allocate(InMemoryGridWorld.class);
        Field randField = World.class.getDeclaredField("rand");
        randField.setAccessible(true);
        randField.set(world, new Random(0L));
        Field providerField = World.class.getDeclaredField("provider");
        providerField.setAccessible(true);
        providerField.set(world, new WorldProviderSurface());
        world.states = new HashMap<>();
        world.tiles = new HashMap<>();
        world.capturedStacks = new ArrayList<>();
        world.stubChunk = HeightTestWorld.allocate(StubChunk.class);
        return world;
    }

    private GridNode readyNode() {
        var node = new GridNode(null, new Object(), (owner, n) -> {
        }, EnumSet.noneOf(GridFlags.class));
        nodes.add(node);
        node.markReady();
        return node;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> registryList() throws Exception {
        Field field = GridServices.class.getDeclaredField("registry");
        field.setAccessible(true);
        return (List<Object>) field.get(null);
    }

    private static ManagedGridNode getOuterManagedNode(ToggleBusPart part) throws Exception {
        Field field = ToggleBusPart.class.getDeclaredField("outerNode");
        field.setAccessible(true);
        return (ManagedGridNode) field.get(part);
    }

    private static void installManagedNode(Object managed, GridNode node) throws Exception {
        Field initField = ManagedGridNode.class.getDeclaredField("initData");
        initField.setAccessible(true);
        initField.set(managed, null);
        Field nodeField = ManagedGridNode.class.getDeclaredField("node");
        nodeField.setAccessible(true);
        nodeField.set(managed, node);
    }

    private static final class StubChunk extends Chunk {
        private StubChunk() {
            super(null, 0, 0);
        }

        @Override
        public void markDirty() {
        }
    }

    private static final class InMemoryGridWorld extends WorldServer {
        Map<BlockPos, IBlockState> states;
        Map<BlockPos, TileEntity> tiles;
        List<StackTraceElement[]> capturedStacks;
        StubChunk stubChunk;
        boolean captureRedstoneStacks;

        private InMemoryGridWorld() {
            super(null, null, null, 0, null);
        }

        void place(BlockPos pos, IBlockState state, TileEntity tile) {
            this.states.put(pos.toImmutable(), state);
            if (tile != null) {
                this.tiles.put(pos.toImmutable(), tile);
            }
        }

        void clearCapturedStacks() {
            this.capturedStacks.clear();
        }

        boolean hasStackContaining(String... requiredFrames) {
            for (int i = 0; i < this.capturedStacks.size(); i++) {
                var stack = this.capturedStacks.get(i);
                boolean allFound = true;
                for (int j = 0; j < requiredFrames.length; j++) {
                    String required = requiredFrames[j];
                    boolean found = false;
                    for (int k = 0; k < stack.length; k++) {
                        String full = stack[k].getClassName() + "." + stack[k].getMethodName();
                        if (full.equals(required)) {
                            found = true;
                            break;
                        }
                    }
                    if (!found) {
                        allFound = false;
                        break;
                    }
                }
                if (allFound) {
                    return true;
                }
            }
            return false;
        }

        String formatCapturedStacks() {
            var sb = new StringBuilder();
            for (int i = 0; i < this.capturedStacks.size(); i++) {
                sb.append("\n--- Stack #").append(i).append(" ---\n");
                var stack = this.capturedStacks.get(i);
                for (int k = 0; k < stack.length && k < 35; k++) {
                    sb.append("  ").append(stack[k].getClassName()).append('.').append(stack[k].getMethodName()).append('\n');
                }
            }
            return sb.toString();
        }

        @Override
        protected @NotNull IChunkProvider createChunkProvider() {
            return null;
        }

        @Override
        protected boolean isChunkLoaded(int x, int z, boolean allowEmpty) {
            return true;
        }

        @Override
        public boolean isBlockLoaded(@NotNull BlockPos pos) {
            return true;
        }

        @Override
        public @NotNull Chunk getChunk(int chunkX, int chunkZ) {
            return this.stubChunk;
        }

        @Override
        public @NotNull IBlockState getBlockState(@NotNull BlockPos pos) {
            return this.states.getOrDefault(pos, Blocks.AIR.getDefaultState());
        }

        @Override
        public @Nullable TileEntity getTileEntity(@NotNull BlockPos pos) {
            return this.tiles.get(pos);
        }

        @Override
        public int getRedstonePowerFromNeighbors(@NotNull BlockPos pos) {
            if (this.captureRedstoneStacks) {
                this.capturedStacks.add(Thread.currentThread().getStackTrace());
            }
            return super.getRedstonePowerFromNeighbors(pos);
        }

        @Override
        public boolean checkLightFor(@NotNull EnumSkyBlock lightType, @NotNull BlockPos pos) {
            return false;
        }

        @Override
        public void notifyBlockUpdate(@NotNull BlockPos pos, @NotNull IBlockState oldState,
                                      @NotNull IBlockState newState, int flags) {
        }

        @Override
        public void markBlockRangeForRenderUpdate(@NotNull BlockPos rangeMin, @NotNull BlockPos rangeMax) {
        }

        @Override
        public void markChunkDirty(@NotNull BlockPos pos, @NotNull TileEntity unusedTileEntity) {
        }

        @Override
        public void updateComparatorOutputLevel(@NotNull BlockPos pos, @NotNull Block blockIn) {
        }

        @Override
        public void scheduleUpdate(@NotNull BlockPos pos, @NotNull Block blockIn, int delay) {
        }
    }

    interface EarlyCallbackHook extends IGridNodeService {
        void onAdded();
    }

    public static final class EarlyCallbackService implements IGridService, IGridServiceProvider {
        public EarlyCallbackService(IGrid grid) {
        }

        @Override
        public void addNode(IGridNode gridNode, @Nullable NBTTagCompound savedData) {
            var hook = gridNode.getService(EarlyCallbackHook.class);
            if (hook != null) {
                hook.onAdded();
            }
        }
    }

    interface FailingHook extends IGridNodeService {
        void onAdded();
    }

    public static final class FailingLateService implements IGridService, IGridServiceProvider {
        public FailingLateService(IGrid grid) {
        }

        @Override
        public void addNode(IGridNode gridNode, @Nullable NBTTagCompound savedData) {
            var hook = gridNode.getService(FailingHook.class);
            if (hook != null) {
                hook.onAdded();
            }
        }
    }
}
