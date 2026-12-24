package ae2.me;

import ae2.api.config.Actionable;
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
import ae2.core.AEConfig;
import ae2.me.service.CraftingService;
import ae2.me.service.EnergyService;
import ae2.me.service.PathingService;
import ae2.me.service.StorageService;
import ae2.me.service.TickManagerService;
import ae2.parts.misc.ToggleBusPart;
import ae2.util.HeightTestWorld;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.init.Bootstrap;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.WorldServer;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GridMergeEnergyReentrancyTest {
    private final List<GridNode> nodes = new ArrayList<>();
    private List<Object> savedRegistry;

    @BeforeAll
    static void bootstrap() {
        Bootstrap.register();
        AEConfig.init();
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
