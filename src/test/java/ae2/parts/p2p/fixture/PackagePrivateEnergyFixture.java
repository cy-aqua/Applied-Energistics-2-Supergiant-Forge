package ae2.parts.p2p.fixture;

import net.minecraft.util.EnumFacing;

/**
 * Simulates GregTech single-block machines ({@code WorkableTieredMetaTileEntity$1}) whose
 * {@code IEnergyContainer} implementation is a non-public anonymous/inner class in another package.
 */
public final class PackagePrivateEnergyFixture {

    public interface FakeEnergyContainer {
        boolean inputsEnergy(EnumFacing side);

        long acceptEnergyFromNetwork(EnumFacing side, long voltage, long amperage);
    }

    public static final class RecordedContainer {
        public final FakeEnergyContainer container;
        public long receivedEu;
        public long receivedAmps;
        public long lastVoltage;
        public EnumFacing lastSide;

        private RecordedContainer(FakeEnergyContainer container) {
            this.container = container;
        }
    }

    private PackagePrivateEnergyFixture() {
    }

    public static RecordedContainer createSingleBlockMachine(EnumFacing allowedSide, long maxAmps) {
        final RecordedContainer[] holder = new RecordedContainer[1];
        // Anonymous class inside a different package — calling getClass().getMethod(...).invoke()
        // from ae2.parts.p2p throws IllegalAccessException, matching WorkableTieredMetaTileEntity$1.
        FakeEnergyContainer anonymous = new FakeEnergyContainer() {
            @Override
            public boolean inputsEnergy(EnumFacing side) {
                return allowedSide == null || side == allowedSide;
            }

            @Override
            public long acceptEnergyFromNetwork(EnumFacing side, long voltage, long amperage) {
                if (!inputsEnergy(side) || voltage <= 0L || amperage <= 0L) {
                    return 0L;
                }
                long taken = Math.min(amperage, maxAmps);
                holder[0].lastSide = side;
                holder[0].lastVoltage = voltage;
                holder[0].receivedAmps += taken;
                holder[0].receivedEu += voltage * taken;
                return taken;
            }
        };
        holder[0] = new RecordedContainer(anonymous);
        return holder[0];
    }
}
