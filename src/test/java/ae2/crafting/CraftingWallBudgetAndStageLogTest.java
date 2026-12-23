package ae2.crafting;

import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.IGridNode;
import ae2.api.networking.crafting.CalculationStrategy;
import ae2.api.networking.crafting.ICraftingPlan;
import ae2.api.networking.crafting.ICraftingSimulationRequester;
import ae2.api.networking.security.IActionSource;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.core.AEConfig;
import ae2.core.AELog;
import ae2.core.localization.PlayerMessages;
import ae2.hooks.ticking.TickHandler;
import net.minecraft.init.Items;
import net.minecraft.inventory.InventoryCrafting;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.world.World;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.IFMLSidedHandler;
import net.minecraftforge.fml.relauncher.Side;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.message.Message;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(15)
class CraftingWallBudgetAndStageLogTest extends CraftingRecipeTestSupport {
    private int previousLimitSeconds;
    private boolean previousPerfLog;

    @BeforeEach
    void saveWallBudgetAndLogConfig() {
        this.previousLimitSeconds = AEConfig.CRAFTING.craftingCalculationLimitSeconds;
        this.previousPerfLog = AEConfig.DEBUG.craftingPerformanceLog;
    }

    @AfterEach
    void restoreWallBudgetAndLogConfig() {
        AEConfig.CRAFTING.craftingCalculationLimitSeconds = this.previousLimitSeconds;
        AEConfig.DEBUG.craftingPerformanceLog = this.previousPerfLog;
    }

    @Test
    void integratedServerPhysicalClientUsesDefaultAndConfiguredWallBudget() throws Exception {
        withPhysicalSide(Side.CLIENT, () -> {
            assertEquals(Side.CLIENT, FMLCommonHandler.instance().getSide());
            assertEquals(30, new AEConfig.Crafting().craftingCalculationLimitSeconds);

            AEConfig.CRAFTING.craftingCalculationLimitSeconds = 30;
            assertEquals(TimeUnit.SECONDS.toNanos(30), AEConfig.instance().getCraftingCalculationLimitNanos(),
                "integrated server on physical client must enforce the default 30s wall budget");

            AEConfig.CRAFTING.craftingCalculationLimitSeconds = 12;
            assertEquals(TimeUnit.SECONDS.toNanos(12), AEConfig.instance().getCraftingCalculationLimitNanos(),
                "integrated server on physical client must honor configured limit seconds");

            AEConfig.CRAFTING.craftingCalculationLimitSeconds = 30;
            var net = new CraftingTestNetwork();
            var observedRemainingWall = new AtomicLong(-1L);
            var inputs = new IPatternDetails.IInput[]{net.input(1, "budget_in")};
            var outputs = List.of(new GenericStack(AEItemKey.of(Items.CARROT), 1));
            net.addPattern(new IPatternDetails() {
                @Override
                public AEItemKey getDefinition() {
                    return AEItemKey.of(Items.PAPER);
                }

                @Override
                public IInput[] getInputs() {
                    var active = CraftingCalculation.activeCalculation();
                    if (active != null) {
                        observedRemainingWall.compareAndSet(-1L, active.remainingWallNanos());
                    }
                    return inputs;
                }

                @Override
                public List<GenericStack> getOutputs() {
                    return outputs;
                }
            }, 0);
            net.store("budget_in", 4);

            var plan = net.plan(AEItemKey.of(Items.CARROT), 2);
            assertNotNull(plan);
            assertEquals(2L, plan.finalOutput().amount());
            assertTrue(plan.missingItems().isEmpty());

            long remaining = observedRemainingWall.get();
            assertTrue(remaining > 0L && remaining <= TimeUnit.SECONDS.toNanos(30),
                "expected active wall budget in (0, 30s] on physical client, got " + remaining);
        });
    }

    @Test
    void integratedServerPhysicalClientEnforcesConfiguredTimeoutAndLogsStages() throws Exception {
        withPhysicalSide(Side.CLIENT, () -> {
            AEConfig.CRAFTING.craftingCalculationLimitSeconds = 1;
            AEConfig.DEBUG.craftingPerformanceLog = true;

            try (var logs = new CapturedLogs()) {
                var net = new CraftingTestNetwork();
                var callbacks = new AtomicInteger();
                var inputs = new IAssemblerPattern.IInput[]{net.input(1, "slow_a", "slow_b")};
                net.addPattern(new IAssemblerPattern() {
                    @Override
                    public AEItemKey getDefinition() {
                        return AEItemKey.of(Items.PAPER);
                    }

                    @Override
                    public IInput[] getInputs() {
                        return inputs;
                    }

                    @Override
                    public List<GenericStack> getOutputs() {
                        return List.of(new GenericStack(AEItemKey.of(Items.CARROT), 1));
                    }

                    @Override
                    public boolean canSubstitute() {
                        return true;
                    }

                    @Override
                    public boolean canSubstituteFluids() {
                        return false;
                    }

                    @Override
                    public boolean isSlotEnabled(int slot) {
                        return slot == 0;
                    }

                    @Override
                    public boolean isItemValid(int slot, AEItemKey key, World world) {
                        return slot == 0;
                    }

                    @Override
                    public void fillCraftingGrid(KeyCounter[] table, CraftingGridAccessor grid) {
                        grid.set(0, new ItemStack(Items.APPLE));
                    }

                    @Override
                    public ItemStack assemble(InventoryCrafting grid, World world) {
                        callbacks.incrementAndGet();
                        try {
                            Thread.sleep(1100);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return new ItemStack(Items.CARROT);
                    }
                }, 0);
                net.store("slow_a", 10);

                var failure = assertThrows(CraftingCalculationFailure.class,
                    () -> net.plan(AEItemKey.of(Items.CARROT), 1));
                assertEquals(PlayerMessages.CraftingTooLong, failure.getMessageKey());
                assertTrue(callbacks.get() >= 1);

                long calcId = findLastCalculationId(logs.perfLines(), "stage=submit event=start");
                var calcLines = logs.stageLinesFor(calcId);
                assertTrue(containsStage(calcLines, "submit", "start", null), "missing submit start: " + calcLines);
                assertTrue(containsStage(calcLines, "submit", "end", "ok"), "missing submit end: " + calcLines);
                assertTrue(containsStage(calcLines, "run", "start", null), "missing run start: " + calcLines);
                assertTrue(containsStage(calcLines, "compute", "start", null), "missing compute start: " + calcLines);
                assertTrue(containsStage(calcLines, "compute", "end", "timeout"),
                    "missing compute timeout end: " + calcLines);
                assertTrue(containsStage(calcLines, "run", "end", "timeout"),
                    "missing run timeout end: " + calcLines);
                assertStageFields(calcLines, calcId, "minecraft:carrot", 1L);
            }
        });
    }

    @Test
    void zeroSecondsExplicitlyDisablesWallBudgetOnIntegratedAndDedicatedServer() throws Exception {
        AEConfig.CRAFTING.craftingCalculationLimitSeconds = 0;

        withPhysicalSide(Side.CLIENT, () -> {
            assertEquals(0L, AEConfig.instance().getCraftingCalculationLimitNanos());
            var net = new CraftingTestNetwork();
            var observedRemainingWall = new AtomicLong(-1L);
            var observedExceeded = new AtomicBoolean(true);
            var inputs = new IPatternDetails.IInput[]{net.input(1, "nolimit_in")};
            var outputs = List.of(new GenericStack(AEItemKey.of(Items.CARROT), 1));
            net.addPattern(new IPatternDetails() {
                @Override
                public AEItemKey getDefinition() {
                    return AEItemKey.of(Items.PAPER);
                }

                @Override
                public IInput[] getInputs() {
                    var active = CraftingCalculation.activeCalculation();
                    if (active != null) {
                        observedRemainingWall.compareAndSet(-1L, active.remainingWallNanos());
                        observedExceeded.set(active.isTimeLimitExceeded());
                    }
                    return inputs;
                }

                @Override
                public List<GenericStack> getOutputs() {
                    return outputs;
                }
            }, 0);
            net.store("nolimit_in", 4);

            var plan = net.plan(AEItemKey.of(Items.CARROT), 1);
            assertNotNull(plan);
            assertEquals(1L, plan.finalOutput().amount());
            assertTrue(plan.missingItems().isEmpty());
            assertEquals(Long.MAX_VALUE, observedRemainingWall.get(),
                "0 seconds must disable wall budget on integrated server");
            assertFalse(observedExceeded.get());
        });

        withPhysicalSide(Side.SERVER, () -> assertEquals(0L, AEConfig.instance().getCraftingCalculationLimitNanos()));
    }

    @Test
    void stageLogDefaultOffRemainsQuiet() throws Exception {
        assertFalse(new AEConfig.Debug().craftingPerformanceLog, "craftingPerformanceLog must default to false");
        AEConfig.DEBUG.craftingPerformanceLog = false;

        try (var logs = new CapturedLogs()) {
            var net = new CraftingTestNetwork();
            net.pattern("quiet_make", CraftingTestNetwork.of("quiet_in", 1), CraftingTestNetwork.of("quiet_out", 1));
            net.store("quiet_in", 8);

            var plan = net.plan("quiet_out", 4);
            assertNotNull(plan);
            assertEquals(4L, plan.finalOutput().amount());
            assertTrue(logs.perfLines().isEmpty(),
                "expected no crafting performance logs when switch is off, got " + logs.perfLines());
        }
    }

    @Test
    void stageLogEmitsAllStagesImmediatelyWithoutWaitingForFinishAndOmitsRawNbt() throws Exception {
        AEConfig.DEBUG.craftingPerformanceLog = true;

        try (var logs = new CapturedLogs()) {
            var net = new CraftingTestNetwork();
            var taggedStack = new ItemStack(Items.DIAMOND_SWORD);
            var tag = new NBTTagCompound();
            tag.setString("secret_save_payload", "DO_NOT_DUMP_NBT");
            taggedStack.setTagCompound(tag);
            var targetKey = AEItemKey.of(taggedStack);

            var armed = new AtomicBoolean(true);
            var computeEntered = new CountDownLatch(1);
            var allowComputeFinish = new CountDownLatch(1);
            var inputs = new IPatternDetails.IInput[]{net.input(1, "stage_in")};
            var outputs = List.of(new GenericStack(targetKey, 1));
            net.addPattern(new IPatternDetails() {
                @Override
                public AEItemKey getDefinition() {
                    return AEItemKey.of(Items.PAPER);
                }

                @Override
                public IInput[] getInputs() {
                    if (CraftingCalculation.isCalculationThread() && armed.compareAndSet(true, false)) {
                        computeEntered.countDown();
                        try {
                            allowComputeFinish.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    return inputs;
                }

                @Override
                public List<GenericStack> getOutputs() {
                    return outputs;
                }
            }, 0);
            net.store("stage_in", 10);

            var simulateCraftingJobs = TickHandler.class.getDeclaredMethod("simulateCraftingJobs", World.class);
            simulateCraftingJobs.setAccessible(true);

            Future<ICraftingPlan> future = net.grid().getCraftingService().beginCraftingCalculation(
                CraftingTestNetwork.world(), requesterFor(net), targetKey, 3L,
                CalculationStrategy.REPORT_MISSING_ITEMS);
            try {
                long enterDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!computeEntered.await(5, TimeUnit.MILLISECONDS)) {
                    assertTrue(System.nanoTime() < enterDeadline, "worker did not enter compute stage in time");
                    simulateCraftingJobs.invoke(TickHandler.instance(), CraftingTestNetwork.world());
                }

                assertFalse(future.isDone(), "calculation must still be running before release");
                long calcId = findLastCalculationId(logs.perfLines(), "stage=submit event=start");
                var midRunLines = logs.stageLinesFor(calcId);
                assertTrue(containsStage(midRunLines, "submit", "start", null),
                    "submit start must be logged immediately: " + midRunLines);
                assertTrue(containsStage(midRunLines, "submit", "end", "ok"),
                    "submit end must be logged immediately: " + midRunLines);
                assertTrue(containsStage(midRunLines, "run", "start", null),
                    "run start must be logged immediately before finish(): " + midRunLines);
                assertTrue(containsStage(midRunLines, "compute", "start", null),
                    "compute start must be logged immediately before finish(): " + midRunLines);
                assertFalse(containsStage(midRunLines, "publish", "start", null),
                    "publish must not be logged while compute is still blocked: " + midRunLines);
                assertFalse(containsStage(midRunLines, "run", "end", null),
                    "run end must not be logged while compute is still blocked: " + midRunLines);

                allowComputeFinish.countDown();
                long finishDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!future.isDone()) {
                    assertTrue(System.nanoTime() < finishDeadline, "calculation did not finish after release");
                    simulateCraftingJobs.invoke(TickHandler.instance(), CraftingTestNetwork.world());
                    Thread.onSpinWait();
                }

                var plan = future.get(2, TimeUnit.SECONDS);
                assertNotNull(plan);
                assertEquals(3L, plan.finalOutput().amount());
                assertTrue(plan.missingItems().isEmpty());

                var allLines = logs.stageLinesFor(calcId);
                int submitStart = indexOfStage(allLines, "submit", "start", null);
                int submitEnd = indexOfStage(allLines, "submit", "end", "ok");
                int runStart = indexOfStage(allLines, "run", "start", null);
                int computeStart = indexOfStage(allLines, "compute", "start", null);
                int computeEnd = indexOfStage(allLines, "compute", "end", "ok");
                int repairStart = indexOfStage(allLines, "repair", "start", null);
                int repairEnd = indexOfStage(allLines, "repair", "end", "ok");
                int publishStart = indexOfStage(allLines, "publish", "start", null);
                int publishEnd = indexOfStage(allLines, "publish", "end", "ok");
                int runEnd = indexOfStage(allLines, "run", "end", "ok");

                assertTrue(submitStart >= 0 && submitEnd > submitStart, "submit start/end missing: " + allLines);
                assertTrue(runStart > submitStart, "run start must follow submit start: " + allLines);
                assertTrue(computeStart > runStart && computeEnd > computeStart,
                    "compute start/end out of order: " + allLines);
                assertTrue(repairStart > computeEnd && repairEnd > repairStart,
                    "repair start/end out of order: " + allLines);
                assertTrue(publishStart > repairEnd && publishEnd > publishStart,
                    "publish start/end out of order: " + allLines);
                assertTrue(runEnd > publishEnd, "run end must follow publish end: " + allLines);

                assertStageFields(allLines, calcId, "minecraft:diamond_sword", 3L);
                for (String line : logs.perfLines()) {
                    assertFalse(line.contains("secret_save_payload"), "raw NBT key leaked into log: " + line);
                    assertFalse(line.contains("DO_NOT_DUMP_NBT"), "raw NBT value leaked into log: " + line);
                }
            } finally {
                allowComputeFinish.countDown();
                future.cancel(true);
            }
        }
    }

    @Test
    void stageLogTracesCancellationAndExceptionPaths() throws Exception {
        AEConfig.DEBUG.craftingPerformanceLog = true;

        try (var logs = new CapturedLogs()) {
            // 1) Cancellation mid-compute
            var cancelNet = new CraftingTestNetwork();
            var armed = new AtomicBoolean(true);
            var computeEntered = new CountDownLatch(1);
            var cancelIssued = new CountDownLatch(1);
            var cancelInputs = new IPatternDetails.IInput[]{cancelNet.input(1, "cancel_in")};
            var cancelOutputs = List.of(new GenericStack(AEItemKey.of(Items.CARROT), 1));
            cancelNet.addPattern(new IPatternDetails() {
                @Override
                public AEItemKey getDefinition() {
                    return AEItemKey.of(Items.PAPER);
                }

                @Override
                public IInput[] getInputs() {
                    if (CraftingCalculation.isCalculationThread() && armed.compareAndSet(true, false)) {
                        computeEntered.countDown();
                        try {
                            cancelIssued.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        if (Thread.currentThread().isInterrupted()) {
                            throw new CancellationException("cancelled in test");
                        }
                    }
                    return cancelInputs;
                }

                @Override
                public List<GenericStack> getOutputs() {
                    return cancelOutputs;
                }
            }, 0);
            cancelNet.store("cancel_in", 4);

            var job = cancelNet.calculation(AEItemKey.of(Items.CARROT), 1);
            long cancelCalcId = job.getCalculationId();
            var executor = Executors.newSingleThreadExecutor();
            try {
                var worker = executor.submit(job::run);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!computeEntered.await(5, TimeUnit.MILLISECONDS)) {
                    assertTrue(System.nanoTime() < deadline, "cancelled worker did not enter compute");
                    job.simulateFor(5_000);
                }
                job.cancel();
                cancelIssued.countDown();
                assertThrows(ExecutionException.class, () -> worker.get(2, TimeUnit.SECONDS));
            } finally {
                cancelIssued.countDown();
                job.cancel();
                executor.shutdownNow();
                assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
            }

            var cancelLines = logs.stageLinesFor(cancelCalcId);
            assertTrue(containsStage(cancelLines, "run", "start", null), "missing cancel run start: " + cancelLines);
            assertTrue(containsStage(cancelLines, "compute", "start", null),
                "missing cancel compute start: " + cancelLines);
            assertTrue(containsStage(cancelLines, "compute", "end", "cancelled"),
                "missing cancel compute end: " + cancelLines);
            assertTrue(containsStage(cancelLines, "run", "end", "cancelled"),
                "missing cancel run end: " + cancelLines);
            assertStageFields(cancelLines, cancelCalcId, "minecraft:carrot", 1L);

            // 2) Exception thrown mid-compute through CraftingService
            var errorNet = new CraftingTestNetwork();
            var errorOutputs = List.of(new GenericStack(AEItemKey.of(Items.APPLE), 1));
            errorNet.addPattern(new IPatternDetails() {
                @Override
                public AEItemKey getDefinition() {
                    return AEItemKey.of(Items.PAPER);
                }

                @Override
                public IInput[] getInputs() {
                    if (CraftingCalculation.isCalculationThread()) {
                        throw new IllegalStateException("synthetic pattern failure");
                    }
                    return new IInput[0];
                }

                @Override
                public List<GenericStack> getOutputs() {
                    return errorOutputs;
                }
            }, 0);

            var thrown = assertThrows(RuntimeException.class, () -> errorNet.plan(AEItemKey.of(Items.APPLE), 2));
            assertTrue(thrown.getCause() instanceof IllegalStateException,
                "expected IllegalStateException cause, got " + thrown.getCause());

            long errorCalcId = findLastCalculationId(logs.perfLines(), "stage=submit event=start");
            var errorLines = logs.stageLinesFor(errorCalcId);
            assertTrue(containsStage(errorLines, "submit", "start", null), "missing error submit start: " + errorLines);
            assertTrue(containsStage(errorLines, "submit", "end", "ok"), "missing error submit end: " + errorLines);
            assertTrue(containsStage(errorLines, "run", "start", null), "missing error run start: " + errorLines);
            assertTrue(containsStage(errorLines, "compute", "start", null),
                "missing error compute start: " + errorLines);
            assertTrue(containsStage(errorLines, "compute", "end", "error:IllegalStateException"),
                "missing error compute end: " + errorLines);
            assertTrue(containsStage(errorLines, "run", "end", "error:IllegalStateException"),
                "missing error run end: " + errorLines);
            assertStageFields(errorLines, errorCalcId, "minecraft:apple", 2L);
        }
    }

    private static ICraftingSimulationRequester requesterFor(CraftingTestNetwork net) {
        var grid = net.grid();
        var node = (IGridNode) Proxy.newProxyInstance(
            IGridNode.class.getClassLoader(),
            new Class<?>[]{IGridNode.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "grid" -> grid;
                case "equals" -> proxy == args[0];
                case "hashCode" -> System.identityHashCode(proxy);
                case "toString" -> "TestGridNode";
                default -> null;
            });
        return new ICraftingSimulationRequester() {
            @Override
            public @Nullable IActionSource getActionSource() {
                return null;
            }

            @Override
            public IGridNode getGridNode() {
                return node;
            }
        };
    }

    private static void withPhysicalSide(Side side, ThrowingRunnable action) throws Exception {
        var field = FMLCommonHandler.class.getDeclaredField("sidedDelegate");
        field.setAccessible(true);
        var previous = field.get(FMLCommonHandler.instance());
        var delegate = Proxy.newProxyInstance(
            IFMLSidedHandler.class.getClassLoader(),
            new Class<?>[]{IFMLSidedHandler.class},
            (proxy, method, args) -> method.getName().equals("getSide") ? side : null);
        field.set(FMLCommonHandler.instance(), delegate);
        try {
            action.run();
        } finally {
            field.set(FMLCommonHandler.instance(), previous);
        }
    }

    private static long findLastCalculationId(List<String> lines, String requiredFragment) {
        for (int i = lines.size() - 1; i >= 0; i--) {
            String line = lines.get(i);
            if (!line.contains(requiredFragment)) {
                continue;
            }
            int idx = line.indexOf("calculationId=");
            if (idx < 0) {
                continue;
            }
            int start = idx + "calculationId=".length();
            int end = line.indexOf(' ', start);
            String token = end < 0 ? line.substring(start) : line.substring(start, end);
            return Long.parseLong(token);
        }
        throw new AssertionError("No stage log matching [" + requiredFragment + "] in " + lines);
    }

    private static boolean containsStage(List<String> lines, String stage, String event, @Nullable String outcome) {
        return indexOfStage(lines, stage, event, outcome) >= 0;
    }

    private static int indexOfStage(List<String> lines, String stage, String event, @Nullable String outcome) {
        String stageToken = "stage=" + stage + " event=" + event;
        String outcomeToken = outcome == null ? null : "outcome=" + outcome + " ";
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.contains(stageToken) && (outcomeToken == null || line.contains(outcomeToken))) {
                return i;
            }
        }
        return -1;
    }

    private static void assertStageFields(List<String> lines, long calcId, String expectedTargetFragment,
                                          long expectedAmount) {
        assertFalse(lines.isEmpty(), "expected non-empty stage logs for calculationId=" + calcId);
        for (String line : lines) {
            assertTrue(line.contains("calculationId=" + calcId + " "), "missing calculationId: " + line);
            assertTrue(line.contains("target=") && line.contains(expectedTargetFragment),
                "missing target [" + expectedTargetFragment + "]: " + line);
            assertTrue(line.contains("amount=" + expectedAmount + " "), "missing amount: " + line);
            assertTrue(line.contains("thread="), "missing thread: " + line);
            assertTrue(line.contains("elapsedMs=") && line.contains("elapsedUs="),
                "missing cumulative wall elapsed time: " + line);
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static final class CapturedLogs implements AutoCloseable {
        private static final AtomicInteger APPENDER_IDS = new AtomicInteger();

        private final List<String> messages = new CopyOnWriteArrayList<>();
        private final Logger serverLogger;
        private final Logger clientLogger;
        private final Level previousServerLevel;
        private final Level previousClientLevel;
        private final Object appender;
        private final Method removeAppender;
        private final Method setLevel;

        private CapturedLogs() {
            try {
                assertTrue(AELog.isLogEnabled());
                this.serverLogger = LogManager.getFormatterLogger("AE2:S");
                this.clientLogger = LogManager.getFormatterLogger("AE2:C");
                this.previousServerLevel = this.serverLogger.getLevel();
                this.previousClientLevel = this.clientLogger.getLevel();

                Class<?> coreLoggerClass = Class.forName("org.apache.logging.log4j.core.Logger");
                Class<?> appenderClass = Class.forName("org.apache.logging.log4j.core.Appender");
                Class<?> logEventClass = Class.forName("org.apache.logging.log4j.core.LogEvent");
                Class<?> stateClass = Class.forName("org.apache.logging.log4j.core.LifeCycle$State");
                Class<?> configuratorClass = Class.forName("org.apache.logging.log4j.core.config.Configurator");

                assertTrue(coreLoggerClass.isInstance(this.serverLogger), "expected Log4j2 core Logger for AE2:S");
                assertTrue(coreLoggerClass.isInstance(this.clientLogger), "expected Log4j2 core Logger for AE2:C");

                Object startedState = null;
                for (Object constant : stateClass.getEnumConstants()) {
                    if ("STARTED".equals(constant.toString())) {
                        startedState = constant;
                        break;
                    }
                }
                final Object finalStartedState = startedState;
                final Method getMessage = logEventClass.getMethod("getMessage");
                final String appenderName = "ae2-wall-budget-stage-log-capture-" + APPENDER_IDS.incrementAndGet();

                this.appender = Proxy.newProxyInstance(
                    appenderClass.getClassLoader(),
                    new Class<?>[]{appenderClass},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getName" -> appenderName;
                        case "isStarted" -> true;
                        case "isStopped" -> false;
                        case "ignoreExceptions" -> true;
                        case "getState" -> finalStartedState;
                        case "stop" -> method.getReturnType() == boolean.class ? true : null;
                        case "append" -> {
                            Object message = getMessage.invoke(args[0]);
                            if (message instanceof Message logMessage) {
                                String formatted = logMessage.getFormattedMessage();
                                if (formatted != null) {
                                    this.messages.add(formatted);
                                }
                            }
                            yield null;
                        }
                        case "equals" -> proxy == args[0];
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "toString" -> appenderName;
                        default -> null;
                    });

                Method addAppender = coreLoggerClass.getMethod("addAppender", appenderClass);
                this.removeAppender = coreLoggerClass.getMethod("removeAppender", appenderClass);
                this.setLevel = configuratorClass.getMethod("setLevel", String.class, Level.class);

                addAppender.invoke(this.serverLogger, this.appender);
                addAppender.invoke(this.clientLogger, this.appender);
                this.setLevel.invoke(null, "AE2:S", Level.INFO);
                this.setLevel.invoke(null, "AE2:C", Level.INFO);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Failed to attach test log capture", e);
            }
        }

        List<String> perfLines() {
            var result = new ArrayList<String>();
            for (String msg : this.messages) {
                if (msg.contains("[AE2 Crafting Performance]")) {
                    result.add(msg);
                }
            }
            return result;
        }

        List<String> stageLinesFor(long calculationId) {
            String marker = "calculationId=" + calculationId + " ";
            var result = new ArrayList<String>();
            for (String msg : this.messages) {
                if (msg.contains("[AE2 Crafting Performance]") && msg.contains(marker)) {
                    result.add(msg);
                }
            }
            return result;
        }

        @Override
        public void close() {
            try {
                this.removeAppender.invoke(this.serverLogger, this.appender);
                this.removeAppender.invoke(this.clientLogger, this.appender);
                if (this.previousServerLevel != null) {
                    this.setLevel.invoke(null, "AE2:S", this.previousServerLevel);
                }
                if (this.previousClientLevel != null) {
                    this.setLevel.invoke(null, "AE2:C", this.previousClientLevel);
                }
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Failed to detach test log capture", e);
            }
        }
    }
}
