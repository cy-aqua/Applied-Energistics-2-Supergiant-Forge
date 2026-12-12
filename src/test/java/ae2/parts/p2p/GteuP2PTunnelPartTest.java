package ae2.parts.p2p;

import ae2.api.parts.IPartItem;
import ae2.parts.p2p.fixture.PackagePrivateEnergyFixture;
import ae2.parts.p2p.fixture.PackagePrivateEnergyFixture.FakeEnergyContainer;
import net.minecraft.item.Item;
import net.minecraft.util.EnumFacing;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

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
}
