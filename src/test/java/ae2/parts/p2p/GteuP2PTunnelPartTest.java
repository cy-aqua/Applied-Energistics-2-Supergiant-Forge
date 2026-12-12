package ae2.parts.p2p;

import ae2.api.parts.IPartItem;
import ae2.parts.p2p.fixture.PackagePrivateEnergyFixture;
import ae2.parts.p2p.fixture.PackagePrivateEnergyFixture.FakeEnergyContainer;
import net.minecraft.item.Item;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;

/**
 * Verifies that {@link GteuP2PTunnelPart} invokes GregTech {@code IEnergyContainer} through the
 * public interface rather than the runtime class, so package-private anonymous containers like
 * {@code WorkableTieredMetaTileEntity$1} accept EU packets instead of failing with
 * {@link IllegalAccessException}.
 */
class GteuP2PTunnelPartTest {

    @Test
    void packagePrivateAnonymousMachineAcceptsEnergyViaPublicInterface() throws Exception {
        var machine = PackagePrivateEnergyFixture.createSingleBlockMachine(EnumFacing.SOUTH, 2L);

        // Demonstrate the root cause: invoking on the anonymous class fails with IllegalAccessException.
        Method brokenMethod = machine.container.getClass().getMethod("acceptEnergyFromNetwork",
            EnumFacing.class, long.class, long.class);
        Assertions.assertThrows(IllegalAccessException.class,
            () -> brokenMethod.invoke(machine.container, EnumFacing.SOUTH, 486L, 1L));

        // Invoking via the public interface succeeds and delivers exact amperes with 5% voltage loss.
        Method inputsMethod = FakeEnergyContainer.class.getMethod("inputsEnergy", EnumFacing.class);
        Method acceptMethod = FakeEnergyContainer.class.getMethod("acceptEnergyFromNetwork",
            EnumFacing.class, long.class, long.class);

        long deliveredVoltage = GteuP2PTunnelMath.deliveredVoltage(512L);
        long accepted = GteuP2PTunnelPart.invokeAcceptEnergyWithMethods(
            machine.container, inputsMethod, acceptMethod, EnumFacing.SOUTH, deliveredVoltage, 4L);

        Assertions.assertEquals(2L, accepted);
        Assertions.assertEquals(EnumFacing.SOUTH, machine.lastSide);
        Assertions.assertEquals(486L, machine.lastVoltage);
        Assertions.assertEquals(2L, machine.receivedAmps);
        Assertions.assertEquals(972L, machine.receivedEu);
    }

    @Test
    void wrongSideIsRejectedBeforeAcceptEnergy() throws Exception {
        var machine = PackagePrivateEnergyFixture.createSingleBlockMachine(EnumFacing.SOUTH, 4L);
        Method inputsMethod = FakeEnergyContainer.class.getMethod("inputsEnergy", EnumFacing.class);
        Method acceptMethod = FakeEnergyContainer.class.getMethod("acceptEnergyFromNetwork",
            EnumFacing.class, long.class, long.class);

        long accepted = GteuP2PTunnelPart.invokeAcceptEnergyWithMethods(
            machine.container, inputsMethod, acceptMethod, EnumFacing.NORTH, 486L, 4L);

        Assertions.assertEquals(0L, accepted);
        Assertions.assertEquals(0L, machine.receivedAmps);
        Assertions.assertEquals(0L, machine.receivedEu);
    }

    public interface SpecContainer {
        long getOutputVoltage();

        long getInputVoltage();

        long getOutputAmperage();

        long getInputAmperage();
    }

    @Test
    void transferGuardBlocksSameTunnelReentrancyWithoutBlockingOtherTunnels() {
        Item dummy = new Item();
        IPartItem<GteuP2PTunnelPart> partItem = new IPartItem<>() {
            @Override
            public Class<GteuP2PTunnelPart> getPartClass() {
                return GteuP2PTunnelPart.class;
            }

            @Override
            public GteuP2PTunnelPart createPart() {
                return new GteuP2PTunnelPart(this);
            }

            @Override
            public Item asItem() {
                return dummy;
            }
        };

        GteuP2PTunnelPart tunnelA = new GteuP2PTunnelPart(partItem);
        GteuP2PTunnelPart tunnelB = new GteuP2PTunnelPart(partItem);

        Assertions.assertTrue(tunnelA.enterTransfer());
        try {
            // Re-entering the same tunnel breaks feedback loops.
            Assertions.assertFalse(tunnelA.enterTransfer());
            // An unrelated tunnel on the same thread is allowed to transfer.
            Assertions.assertTrue(tunnelB.enterTransfer());
            try {
                Assertions.assertFalse(tunnelB.enterTransfer());
            } finally {
                tunnelB.exitTransfer();
            }
        } finally {
            tunnelA.exitTransfer();
        }
        // After exiting, tunnelA can transfer again.
        Assertions.assertTrue(tunnelA.enterTransfer());
        tunnelA.exitTransfer();
    }

    @Test
    void readSourceSpecPrefersOutputAndFallsBackToCableInputRating() throws Exception {
        Method outV = SpecContainer.class.getMethod("getOutputVoltage");
        Method inV = SpecContainer.class.getMethod("getInputVoltage");
        Method outA = SpecContainer.class.getMethod("getOutputAmperage");
        Method inA = SpecContainer.class.getMethod("getInputAmperage");

        SpecContainer generator = new SpecContainer() {
            @Override
            public long getOutputVoltage() {
                return 512L;
            }

            @Override
            public long getInputVoltage() {
                return 0L;
            }

            @Override
            public long getOutputAmperage() {
                return 4L;
            }

            @Override
            public long getInputAmperage() {
                return 0L;
            }
        };

        // Like GTCEu EnergyNetHandler cables: getOutput*() == 0, cable rating comes from getInput*().
        SpecContainer cable = new SpecContainer() {
            @Override
            public long getOutputVoltage() {
                return 0L;
            }

            @Override
            public long getInputVoltage() {
                return 2048L;
            }

            @Override
            public long getOutputAmperage() {
                return 0L;
            }

            @Override
            public long getInputAmperage() {
                return 8L;
            }
        };

        Assertions.assertEquals(512L, GteuP2PTunnelPart.readSourceSpec(generator, outV, inV));
        Assertions.assertEquals(4L, GteuP2PTunnelPart.readSourceSpec(generator, outA, inA));
        Assertions.assertEquals(2048L, GteuP2PTunnelPart.readSourceSpec(cable, outV, inV));
        Assertions.assertEquals(8L, GteuP2PTunnelPart.readSourceSpec(cable, outA, inA));
    }

    public interface FullTestEnergyContainer {
        long acceptEnergyFromNetwork(EnumFacing side, long voltage, long amperage);

        boolean inputsEnergy(EnumFacing side);

        boolean outputsEnergy(EnumFacing side);

        long getEnergyCanBeInserted();

        long getEnergyCapacity();

        long getEnergyStored();

        long getInputVoltage();

        long getInputAmperage();

        long getOutputVoltage();

        long getOutputAmperage();
    }

    private static final class MockEnergyTarget implements FullTestEnergyContainer {
        private final EnumFacing allowedInputFace;
        private final long capacity;
        private final long stored;
        private final long inputVoltage;
        private final long inputAmperage;
        private long remainingAcceptAmps;
        long acceptCalls;
        long receivedAmps;
        long receivedEu;
        long lastVoltage;
        EnumFacing lastSide;

        private MockEnergyTarget(EnumFacing allowedInputFace,
                                 long capacity,
                                 long stored,
                                 long inputVoltage,
                                 long inputAmperage,
                                 long remainingAcceptAmps) {
            this.allowedInputFace = allowedInputFace;
            this.capacity = capacity;
            this.stored = stored;
            this.inputVoltage = inputVoltage;
            this.inputAmperage = inputAmperage;
            this.remainingAcceptAmps = remainingAcceptAmps;
        }

        @Override
        public long acceptEnergyFromNetwork(EnumFacing side, long voltage, long amperage) {
            this.acceptCalls++;
            if (!inputsEnergy(side) || voltage <= 0L || amperage <= 0L || this.remainingAcceptAmps <= 0L) {
                return 0L;
            }
            long taken = Math.min(amperage, this.remainingAcceptAmps);
            this.remainingAcceptAmps -= taken;
            this.lastSide = side;
            this.lastVoltage = voltage;
            this.receivedAmps += taken;
            this.receivedEu += voltage * taken;
            return taken;
        }

        @Override
        public boolean inputsEnergy(EnumFacing side) {
            return this.allowedInputFace != null && side == this.allowedInputFace;
        }

        @Override
        public boolean outputsEnergy(EnumFacing side) {
            return !inputsEnergy(side);
        }

        @Override
        public long getEnergyCanBeInserted() {
            return Math.max(0L, this.capacity - this.stored);
        }

        @Override
        public long getEnergyCapacity() {
            return this.capacity;
        }

        @Override
        public long getEnergyStored() {
            return this.stored;
        }

        @Override
        public long getInputVoltage() {
            return this.inputVoltage;
        }

        @Override
        public long getInputAmperage() {
            return this.inputAmperage;
        }

        @Override
        public long getOutputVoltage() {
            return 0L;
        }

        @Override
        public long getOutputAmperage() {
            return 0L;
        }
    }

    private static final class TestGteuTunnel extends GteuP2PTunnelPart {
        private final ContainerApi testApi;
        private final boolean outputMode;
        private boolean active = true;
        private List<GteuP2PTunnelPart> outputs = List.of();
        private Object adjacent;
        private EnumFacing lastQueriedTargetFace;

        private TestGteuTunnel(IPartItem<GteuP2PTunnelPart> partItem,
                               ContainerApi testApi,
                               EnumFacing side,
                               boolean outputMode) {
            super(partItem);
            this.testApi = testApi;
            this.outputMode = outputMode;
            this.setPartHostInfo(side, null, null);
        }

        @Override
        ContainerApi getContainerApi() {
            return this.testApi;
        }

        @Override
        public boolean isOutput() {
            return this.outputMode;
        }

        @Override
        public boolean isActive() {
            return this.active;
        }

        @Override
        public List<GteuP2PTunnelPart> getOutputs() {
            return this.outputs;
        }

        @Override
        Object resolveAdjacentContainer(EnumFacing targetFace) {
            this.lastQueriedTargetFace = targetFace;
            return this.adjacent;
        }
    }

    private static IPartItem<GteuP2PTunnelPart> createDummyPartItem() {
        Item dummy = new Item();
        return new IPartItem<>() {
            @Override
            public Class<GteuP2PTunnelPart> getPartClass() {
                return GteuP2PTunnelPart.class;
            }

            @Override
            public GteuP2PTunnelPart createPart() {
                return new GteuP2PTunnelPart(this);
            }

            @Override
            public Item asItem() {
                return dummy;
            }
        };
    }

    @Test
    void downstreamWithInputsEnergyFalseIsExcludedFromAggregation() throws Exception {
        var api = GteuP2PTunnelPart.ContainerApi.fromInterface(FullTestEnergyContainer.class);
        var partItem = createDummyPartItem();

        TestGteuTunnel input = new TestGteuTunnel(partItem, api, EnumFacing.WEST, false);
        TestGteuTunnel outputRejected = new TestGteuTunnel(partItem, api, EnumFacing.EAST, true);
        TestGteuTunnel outputAccepted = new TestGteuTunnel(partItem, api, EnumFacing.NORTH, true);

        // outputRejected faces EAST -> queries targetFace WEST, but target only accepts on UP (inputsEnergy(WEST)==false).
        MockEnergyTarget rejectedTarget = new MockEnergyTarget(
            EnumFacing.UP, 200_000L, 50_000L, 8192L, 16L, 16L);
        // outputAccepted faces NORTH -> queries targetFace SOUTH, and target accepts on SOUTH.
        MockEnergyTarget acceptedTarget = new MockEnergyTarget(
            EnumFacing.SOUTH, 10_000L, 7_500L, 512L, 2L, 2L);

        outputRejected.adjacent = rejectedTarget;
        outputAccepted.adjacent = acceptedTarget;
        input.outputs = List.of(outputRejected, outputAccepted);

        Assertions.assertEquals(2_500L, input.getNetworkCanBeInserted());
        Assertions.assertEquals(10_000L, input.getNetworkCapacity());
        Assertions.assertEquals(7_500L, input.getNetworkStored());
        Assertions.assertEquals(512L, input.getReportedInputVoltage());
        Assertions.assertEquals(2L, input.getReportedInputAmperage());
        Assertions.assertEquals(EnumFacing.WEST, outputRejected.lastQueriedTargetFace);
        Assertions.assertEquals(EnumFacing.SOUTH, outputAccepted.lastQueriedTargetFace);

        // Also verify through the exposed dynamic proxy.
        FullTestEnergyContainer exposed = (FullTestEnergyContainer) input.getExposedApi();
        Assertions.assertNotNull(exposed);
        Assertions.assertEquals(2_500L, exposed.getEnergyCanBeInserted());
        Assertions.assertEquals(512L, exposed.getInputVoltage());
        Assertions.assertEquals(2L, exposed.getInputAmperage());

        // When no downstream target accepts EU on the connected face, all reported values drop to 0.
        input.outputs = List.of(outputRejected);
        Assertions.assertEquals(0L, input.getNetworkCanBeInserted());
        Assertions.assertEquals(0L, input.getReportedInputVoltage());
        Assertions.assertEquals(0L, input.getReportedInputAmperage());
    }

    @Test
    void multiOutputRoutingSkipsFullTargetAndChargesUpstreamExactAmperesWithFivePercentLoss() throws Exception {
        var api = GteuP2PTunnelPart.ContainerApi.fromInterface(FullTestEnergyContainer.class);
        var partItem = createDummyPartItem();

        TestGteuTunnel input = new TestGteuTunnel(partItem, api, EnumFacing.WEST, false);
        TestGteuTunnel output1Full = new TestGteuTunnel(partItem, api, EnumFacing.EAST, true);
        TestGteuTunnel output2Accepting = new TestGteuTunnel(partItem, api, EnumFacing.SOUTH, true);

        // Output #1 accepts input on WEST, but its buffer is full (0A accepted).
        MockEnergyTarget fullTarget = new MockEnergyTarget(
            EnumFacing.WEST, 10_000L, 10_000L, 512L, 4L, 0L);
        // Output #2 accepts input on NORTH, and can take up to 3A.
        MockEnergyTarget acceptingTarget = new MockEnergyTarget(
            EnumFacing.NORTH, 10_000L, 0L, 512L, 4L, 3L);

        output1Full.adjacent = fullTarget;
        output2Accepting.adjacent = acceptingTarget;
        input.outputs = List.of(output1Full, output2Accepting);

        FullTestEnergyContainer inputProxy = (FullTestEnergyContainer) input.getExposedApi();
        Assertions.assertNotNull(inputProxy);

        // Offer 512V x 4A: Output #1 refuses, Output #2 accepts 3A at 486V (5% loss); upstream charged 3A.
        long chargedAmps = inputProxy.acceptEnergyFromNetwork(EnumFacing.WEST, 512L, 4L);
        Assertions.assertEquals(3L, chargedAmps);
        Assertions.assertEquals(0L, fullTarget.receivedAmps);
        Assertions.assertEquals(0L, fullTarget.receivedEu);
        Assertions.assertEquals(3L, acceptingTarget.receivedAmps);
        Assertions.assertEquals(486L, acceptingTarget.lastVoltage);
        Assertions.assertEquals(EnumFacing.NORTH, acceptingTarget.lastSide);
        Assertions.assertEquals(3L * 486L, acceptingTarget.receivedEu);
    }

    @Test
    void cascadingTunnelsAToBTransferEnergyAndSelfLoopBreaksSafely() throws Exception {
        var api = GteuP2PTunnelPart.ContainerApi.fromInterface(FullTestEnergyContainer.class);
        var partItem = createDummyPartItem();

        // Tunnel A: input -> outputA (facing EAST -> targetFace WEST)
        TestGteuTunnel tunnelAIn = new TestGteuTunnel(partItem, api, EnumFacing.WEST, false);
        TestGteuTunnel tunnelAOut = new TestGteuTunnel(partItem, api, EnumFacing.EAST, true);
        tunnelAIn.outputs = List.of(tunnelAOut);

        // Tunnel B: input (mounted on WEST to receive from tunnelAOut's EAST) -> [outputB1(full), outputB2(accepts 2A)]
        TestGteuTunnel tunnelBIn = new TestGteuTunnel(partItem, api, EnumFacing.WEST, false);
        TestGteuTunnel tunnelBOut1 = new TestGteuTunnel(partItem, api, EnumFacing.NORTH, true);
        TestGteuTunnel tunnelBOut2 = new TestGteuTunnel(partItem, api, EnumFacing.SOUTH, true);
        tunnelBIn.outputs = List.of(tunnelBOut1, tunnelBOut2);

        MockEnergyTarget fullTarget = new MockEnergyTarget(
            EnumFacing.SOUTH, 50_000L, 50_000L, 2048L, 4L, 0L);
        MockEnergyTarget acceptingTarget = new MockEnergyTarget(
            EnumFacing.NORTH, 50_000L, 0L, 2048L, 4L, 2L);

        tunnelBOut1.adjacent = fullTarget;
        tunnelBOut2.adjacent = acceptingTarget;
        // Connect Tunnel A's output directly into Tunnel B's real dynamic proxy.
        tunnelAOut.adjacent = tunnelBIn.getExposedApi();

        long expectedHopAVoltage = GteuP2PTunnelMath.deliveredVoltage(2048L);
        long expectedHopBVoltage = GteuP2PTunnelMath.deliveredVoltage(expectedHopAVoltage);
        Assertions.assertEquals(1945L, expectedHopAVoltage);
        Assertions.assertEquals(1847L, expectedHopBVoltage);

        long chargedAmps = tunnelAIn.acceptEnergy(2048L, 4L);
        Assertions.assertEquals(2L, chargedAmps);
        Assertions.assertEquals(0L, fullTarget.receivedAmps);
        Assertions.assertEquals(2L, acceptingTarget.receivedAmps);
        Assertions.assertEquals(expectedHopBVoltage, acceptingTarget.lastVoltage);
        Assertions.assertEquals(2L * expectedHopBVoltage, acceptingTarget.receivedEu);

        // Self-feedback loop A -> A must break cleanly via per-tunnel re-entrancy guard without throwing.
        tunnelAOut.adjacent = tunnelAIn.getExposedApi();
        Assertions.assertEquals(0L, tunnelAIn.acceptEnergy(2048L, 4L));

        // After the loop exits, tunnelAIn is clean and usable again.
        MockEnergyTarget directTarget = new MockEnergyTarget(
            EnumFacing.WEST, 50_000L, 0L, 2048L, 4L, 1L);
        tunnelAOut.adjacent = directTarget;
        Assertions.assertEquals(1L, tunnelAIn.acceptEnergy(2048L, 4L));
        Assertions.assertEquals(1L, directTarget.receivedAmps);
        Assertions.assertEquals(expectedHopAVoltage, directTarget.lastVoltage);
    }

    @Test
    void constructionWithNullCapabilityDoesNotThrowAndNeighborNotificationIsSafe() {
        var partItem = createDummyPartItem();
        GteuP2PTunnelPart tunnel = new GteuP2PTunnelPart(partItem);

        // Without GregTech on the test classpath, capability and container class resolve to null.
        Assertions.assertNull(GteuP2PTunnelPart.resolveEnergyCapability());
        Assertions.assertNull(tunnel.getExposedApi());
        Assertions.assertDoesNotThrow(() -> tunnel.onNeighborChanged(null, BlockPos.ORIGIN, BlockPos.ORIGIN.east()));
        Assertions.assertDoesNotThrow(() -> GteuP2PTunnelPart.notifyComparatorChange(null, BlockPos.ORIGIN));
        Assertions.assertDoesNotThrow(tunnel::onTunnelNetworkChange);
    }
}
