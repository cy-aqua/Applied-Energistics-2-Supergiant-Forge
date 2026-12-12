package ae2.parts.p2p;

import ae2.parts.p2p.fixture.PackagePrivateEnergyFixture;
import ae2.parts.p2p.fixture.PackagePrivateEnergyFixture.FakeEnergyContainer;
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
}
