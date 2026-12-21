package ae2.parts.storagebus;

import ae2.api.networking.GridFlags;
import ae2.api.networking.ticking.TickRateModulation;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.KeyCounter;
import ae2.api.storage.IStorageProvider;
import ae2.api.storage.MEStorage;
import ae2.api.storage.MEStorageChangeListener;
import ae2.api.storage.MEStorageMonitor;
import ae2.hooks.ticking.TickHandler;
import ae2.items.parts.PartItem;
import ae2.me.GridNode;
import ae2.me.service.StorageService;
import ae2.me.storage.NetworkStorage;
import ae2.test.EmptyGrid;
import ae2.util.prioritylist.PrecisePriorityList;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.util.text.TextComponentString;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.EnumSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;

class StorageBusMonitorTest {
    private static StorageBusPart.StorageBusInventory interfaceBus(StorageService target, AEKey filter) {
        // An unconfigured InterfaceLogic exposes the storage service inventory directly.
        var bus = new StorageBusPart.StorageBusInventory(target.getInventory());
        bus.setExtractFiltering(true, true);
        if (filter != null) {
            var keys = KeyCounter.saturating();
            keys.add(filter, 1);
            bus.setPartitionList(new PrecisePriorityList(keys));
            bus.setReadPartitionFiltering(true);
        }
        return bus;
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void reciprocalInterfacesSeeRemoteStockExactlyOnce(boolean filtered, boolean readAFirst) {
        var apple = AEItemKey.of(Items.APPLE);
        var carrot = AEItemKey.of(Items.CARROT);
        var stick = AEItemKey.of(Items.STICK);
        var a = new StorageService(new EmptyGrid());
        var b = new StorageService(new EmptyGrid());
        var localA = new TestSource(apple);
        var localB = new TestSource(carrot);
        localA.amount = 64;
        localB.amount = 1000;
        var toB = interfaceBus(b, filtered ? carrot : null);
        var toA = interfaceBus(a, filtered ? apple : null);
        a.addGlobalStorageProvider(mounts -> {
            mounts.mount(localA, 0);
            mounts.mount(new TestSource(stick), 0);
            mounts.mount(toB, 0);
        });
        b.addGlobalStorageProvider(mounts -> {
            mounts.mount(localB, 0);
            mounts.mount(new TestSource(stick), 0);
            mounts.mount(toA, 0);
        });
        (readAFirst ? a : b).getCachedInventory();
        for (var grid : new StorageService[]{a, b}) {
            assertEquals(64, grid.getCachedInventory().get(apple));
            assertEquals(1000, grid.getCachedInventory().get(carrot));
            assertEquals(filtered ? 1 : 2, grid.getCachedInventory().get(stick));
        }
        assertEquals(0, toA.getAvailableStacks().get(carrot));
        assertEquals(0, toB.getAvailableStacks().get(apple));
        localA.amount = 60;
        localA.listener.onStackChange(apple, -4);
        localB.amount = 0;
        b.invalidateCache();
        for (int i = 0; i < 5; i++) {
            a.onServerEndTick();
            b.onServerEndTick();
        }
        int scans = localA.scans + localB.scans;
        for (var grid : new StorageService[]{a, b}) {
            grid.onServerEndTick();
            assertEquals(60, grid.getCachedInventory().get(apple));
            assertEquals(0, grid.getCachedInventory().get(carrot));
        }
        assertEquals(scans, localA.scans + localB.scans);
    }

    @Test
    void reciprocalBusSeesChangesBeforeTargetFirstRebuildAndCountsSharedKeysOncePerGrid() {
        var apple = AEItemKey.of(Items.APPLE);
        var a = new StorageService(new EmptyGrid());
        var b = new StorageService(new EmptyGrid());
        var localB = new TestSource(apple);
        a.addGlobalStorageProvider(mounts -> {
            mounts.mount(new TestSource(apple), 0);
            mounts.mount(interfaceBus(b, null), 0);
        });
        b.addGlobalStorageProvider(mounts -> {
            mounts.mount(localB, 0);
            mounts.mount(interfaceBus(a, null), 0);
        });
        assertEquals(2, a.getCachedInventory().get(apple));
        localB.amount = 4;
        localB.listener.onStackChange(apple, 3);
        assertEquals(5, b.getCachedInventory().get(apple));
        assertEquals(5, a.getCachedInventory().get(apple));
    }

    @Test
    void nestedChangeBeforeFirstRebuildWakesReciprocalReader() {
        checkNestedReciprocalChange(false);
    }

    @Test
    void nestedDeltaAfterFirstRebuildWakesReciprocalReader() {
        checkNestedReciprocalChange(true);
    }

    private void checkNestedReciprocalChange(boolean initializeTarget) {
        var apple = AEItemKey.of(Items.APPLE);
        var carrot = AEItemKey.of(Items.CARROT);
        var a = new StorageService(new EmptyGrid());
        var b = new StorageService(new EmptyGrid());
        var localA = new TestSource(apple);
        var localB = new TestSource(carrot);
        a.addGlobalStorageProvider(mounts -> {
            mounts.mount(localA, 0);
            mounts.mount(interfaceBus(b, carrot), 0);
        });
        // Register before the return bus so B sees the nested mutation before any reflected invalidation.
        a.getInventory().addListener(new MEStorageChangeListener() {
            public boolean isValid(Object token) {
                return true;
            }

            public void onStackChange(AEKey what, long delta) {
                if (what.equals(apple)) {
                    localB.amount = 7;
                    localB.listener.onStackChange(carrot, 6);
                }
            }

            public void onListUpdate() {
            }
        }, null);
        b.addGlobalStorageProvider(mounts -> {
            mounts.mount(localB, 0);
            mounts.mount(interfaceBus(a, apple), 0);
        });
        assertEquals(1, a.getCachedInventory().get(carrot));
        if (initializeTarget) b.getCachedInventory();

        // A.postChange -> B.applyMonitorDelta -> B.invalidateCache/postListUpdate before
        // B's first rebuild, or B.postChange once initialized. A is still dispatching.
        localA.amount = 2;
        localA.listener.onStackChange(apple, 1);
        var tick = new TickEvent.ServerTickEvent(TickEvent.Phase.END);
        TickHandler.instance().onServerEndTick(tick);
        assertEquals(7, a.getCachedInventory().get(carrot));
        assertEquals(7, b.getCachedInventory().get(carrot));
        for (int i = 0; i < 5; i++) {
            a.onServerEndTick();
            b.onServerEndTick();
            TickHandler.instance().onServerEndTick(tick);
        }
        int scans = localA.scans + localB.scans;
        a.onServerEndTick();
        b.onServerEndTick();
        TickHandler.instance().onServerEndTick(tick);
        assertEquals(scans, localA.scans + localB.scans);
    }

    @Test
    void busyInterfaceReadRetriesAfterTraversalWithoutLatchingEmpty() {
        var key = AEItemKey.of(Items.APPLE);
        var target = new StorageService(new EmptyGrid());
        var parent = new StorageService(new EmptyGrid());
        var bus = interfaceBus(target, null);
        parent.addGlobalStorageProvider(mounts -> mounts.mount(bus, 0));
        target.addGlobalStorageProvider(mounts -> mounts.mount(new TestSource(key) {
            @Override
            public void getAvailableStacks(KeyCounter out) {
                parent.getCachedInventory();
                super.getAvailableStacks(out);
            }
        }, 0));
        assertEquals(1, target.getCachedInventory().get(key));
        TickHandler.instance().onServerEndTick(new TickEvent.ServerTickEvent(TickEvent.Phase.END));
        assertEquals(1, parent.getCachedInventory().get(key));
    }

    @BeforeAll
    static void bootstrap() {
        Bootstrap.register();
    }

    private static @NotNull StorageService createChild(AtomicInteger scans, AEItemKey key, AtomicInteger amount) {
        var child = new StorageService(new EmptyGrid());
        child.addGlobalStorageProvider(mounts -> mounts.mount(new MEStorageMonitor() {
            public void getAvailableStacks(KeyCounter out) {
                scans.incrementAndGet();
                out.add(key, amount.get());
            }

            public ITextComponent getDescription() {
                return new TextComponentString("test");
            }

            public void addListener(MEStorageChangeListener listener, Object token) {
            }

            public void removeListener(MEStorageChangeListener listener) {
            }
        }, 0));
        return child;
    }

    @Test
    void pollingOnlyPublishesActualChangesIncludingTheLastRemoval() {
        var key = AEItemKey.of(Items.APPLE);
        var amount = new AtomicInteger(10);
        var target = new MEStorage() {
            public void getAvailableStacks(KeyCounter out) {
                if (amount.get() > 0) out.add(key, amount.get());
            }

            public ITextComponent getDescription() {
                return new TextComponentString("test");
            }
        };
        var bus = new StorageBusPart.StorageBusInventory(target);
        var changes = new AtomicInteger();
        var balance = new AtomicInteger();
        bus.addListener(new MEStorageChangeListener() {
            public boolean isValid(Object token) {
                return true;
            }

            public void onStackChange(AEKey what, long delta) {
                assertEquals(key, what);
                changes.incrementAndGet();
                balance.addAndGet(Math.toIntExact(delta));
            }

            public void onListUpdate() {
                throw new AssertionError("Unexpected full refresh");
            }
        }, null);
        assertEquals(10, bus.getAvailableStacks().get(key));
        assertSame(TickRateModulation.SLOWER, bus.onTick());
        assertEquals(0, changes.get());
        amount.set(17);
        assertSame(TickRateModulation.URGENT, bus.onTick());
        assertEquals(7, balance.get());
        amount.set(0);
        assertSame(TickRateModulation.URGENT, bus.onTick());
        assertEquals(-10, balance.get());
        assertSame(TickRateModulation.SLOWER, bus.onTick());
        assertEquals(2, changes.get());
    }

    @Test
    void overflowIsRejectedAndWrongThreadInvalidationReachesASleepingBus() throws InterruptedException {
        var key = AEItemKey.of(Items.APPLE);
        var source = new TestSource(key);
        var bus = new StorageBusPart.StorageBusInventory(source);
        var parent = new StorageService(new EmptyGrid());
        parent.addGlobalStorageProvider(mounts -> mounts.mount(bus, 0));
        assertEquals(1, parent.getCachedInventory().get(key));
        source.listener.onStackChange(key, Long.MAX_VALUE);
        assertEquals(1, parent.getCachedInventory().get(key));
        assertEquals(2, source.scans);

        var notificationThread = new AtomicReference<Thread>();
        var notifications = new AtomicInteger();
        parent.getInventory().addListener(new MEStorageChangeListener() {
            public boolean isValid(Object token) {
                return true;
            }

            public void onStackChange(AEKey what, long delta) {
            }

            public void onListUpdate() {
                notificationThread.set(Thread.currentThread());
                notifications.incrementAndGet();
            }
        }, null);
        var wrongThread = new Thread(() -> {
            source.amount = 8;
            source.listener.onStackChange(key, 7);
            source.listener.onListUpdate();
        });
        wrongThread.start();
        wrongThread.join();
        assertEquals(0, notifications.get());
        assertEquals(2, source.scans);
        TickHandler.instance().onServerEndTick(
            new TickEvent.ServerTickEvent(
                TickEvent.Phase.END));
        assertEquals(1, notifications.get());
        assertSame(Thread.currentThread(), notificationThread.get());
        assertEquals(8, parent.getCachedInventory().get(key));
        assertEquals(3, source.scans);
    }

    @Test
    void queuedOldDelegateCallbackDoesNotInvalidateReplacement() throws InterruptedException {
        var key = AEItemKey.of(Items.APPLE);
        var old = new TestSource(key);
        var replacement = new TestSource(key);
        var bus = new StorageBusPart.StorageBusInventory(old);
        var parent = new StorageService(new EmptyGrid());
        parent.addGlobalStorageProvider(mounts -> mounts.mount(bus, 0));
        assertEquals(1, parent.getCachedInventory().get(key));
        var worker = new Thread(old.listener::onListUpdate);
        worker.start();
        worker.join();
        bus.setDelegate(replacement);
        assertEquals(1, parent.getCachedInventory().get(key));
        TickHandler.instance().onServerEndTick(
            new TickEvent.ServerTickEvent(
                TickEvent.Phase.END));
        assertEquals(1, parent.getCachedInventory().get(key));
        assertEquals(1, replacement.scans);
    }

    @Test
    void offlineTickDoesNotEvenResolveTheTarget() {
        var partItem = new PartItem<>(StorageBusPart.class, StorageBusPart::new);
        var targetReads = new AtomicInteger();
        var bus = new StorageBusPart(partItem) {
            @Override
            protected void updateTarget(boolean forceFullUpdate) {
                targetReads.incrementAndGet();
            }
        };
        var node = new GridNode(null, bus, (ignoredParameter1, ignoredParameter2) -> {
        },
            EnumSet.noneOf(GridFlags.class));
        for (int i = 0; i < 20; i++) {
            assertEquals(TickRateModulation.SLEEP, bus.tickingRequest(node, 1));
        }
        assertEquals(0, targetReads.get());
    }

    @Test
    void busBindingIsLazyAndParentFirstSubnetRefreshDoesNotInvalidateParentScan() {
        var key = AEItemKey.of(Items.APPLE);
        var scans = new AtomicInteger();
        var amount = new AtomicInteger(10);
        var child = createChild(scans, key, amount);
        var bus = new StorageBusPart.StorageBusInventory(child.getInventory());
        var parent = new StorageService(new EmptyGrid());
        IStorageProvider provider = mounts -> mounts.mount(bus, 0);
        parent.addGlobalStorageProvider(provider);
        assertEquals(0, scans.get());
        assertEquals(10, parent.getCachedInventory().get(key));
        amount.set(20);
        child.invalidateCache();
        assertEquals(20, parent.getCachedInventory().get(key));
        parent.onServerEndTick();
        assertEquals(2, scans.get());
        parent.removeGlobalStorageProvider(provider);
        assertFalse(((NetworkStorage) child.getInventory()).hasListeners());
    }

    @Test
    void detachedBusRefreshesBeforeAStandaloneReadAndReplacementStaysLazy() {
        var key = AEItemKey.of(Items.APPLE);
        var amount = new AtomicInteger(10);
        var scans = new AtomicInteger();
        var sourceListener = new AtomicReference<MEStorageChangeListener>();
        var target = new MEStorageMonitor() {
            public void getAvailableStacks(KeyCounter out) {
                scans.incrementAndGet();
                out.add(key, amount.get());
            }

            public ITextComponent getDescription() {
                return new TextComponentString("test");
            }

            public void addListener(MEStorageChangeListener listener, Object token) {
                sourceListener.set(listener);
            }

            public void removeListener(MEStorageChangeListener listener) {
                sourceListener.set(null);
            }
        };
        var listener = new MEStorageChangeListener() {
            public boolean isValid(Object token) {
                return true;
            }

            public void onStackChange(AEKey what, long delta) {
            }

            public void onListUpdate() {
            }
        };
        var bus = new StorageBusPart.StorageBusInventory(target);
        bus.addListener(listener, listener);
        assertEquals(10, bus.getAvailableStacks().get(key));
        var oldSourceListener = sourceListener.get();
        bus.removeListener(listener);
        amount.set(20);
        assertEquals(20, bus.getAvailableStacks().get(key));
        assertEquals(2, scans.get());
        bus.setDelegate(target);
        assertEquals(2, scans.get());
        assertEquals(20, bus.getAvailableStacks().get(key));
        assertEquals(3, scans.get());
        bus.addListener(listener, listener);
        assertEquals(20, bus.getAvailableStacks().get(key));
        oldSourceListener.onStackChange(key, 100);
        oldSourceListener.onListUpdate();
        assertEquals(20, bus.getAvailableStacks().get(key));
        assertEquals(4, scans.get());
    }

    private static class TestSource implements MEStorageMonitor {
        private final AEKey key;
        private MEStorageChangeListener listener;
        private long amount = 1;
        private int scans;

        private TestSource(AEKey key) {
            this.key = key;
        }

        public void addListener(MEStorageChangeListener listener, Object token) {
            this.listener = listener;
        }

        public void removeListener(MEStorageChangeListener listener) {
            this.listener = null;
        }

        public void getAvailableStacks(KeyCounter out) {
            this.scans++;
            out.add(this.key, this.amount);
        }

        public ITextComponent getDescription() {
            return new TextComponentString("test");
        }
    }
}
