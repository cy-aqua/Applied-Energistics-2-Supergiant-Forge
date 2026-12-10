package ae2.parts.p2p;

import ae2.items.materials.ProgrammedCircuitCardItem;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Circuit numbers that travel with a pattern through pattern-provider P2P tunnels.
 * <p>
 * A provider that owns a programmed circuit card records its value here under the frequency of the
 * tunnel it pushes into; every output tunnel on that frequency hands the value to the machine it faces.
 * Keying by frequency means unrelated tunnel networks never see each other's circuit, which a shared
 * "last value" could not guarantee.
 */
public final class ProgrammedCircuitSharing {

    private static final Map<Short, Integer> BY_FREQUENCY = new ConcurrentHashMap<>();

    private ProgrammedCircuitSharing() {
    }

    public static void set(short frequency, int circuit) {
        if (circuit == ProgrammedCircuitCardItem.NO_CIRCUIT) {
            BY_FREQUENCY.remove(frequency);
        } else {
            BY_FREQUENCY.put(frequency, circuit);
        }
    }

    /** @return the circuit configured for that tunnel frequency, or {@code NO_CIRCUIT}. */
    public static int get(short frequency) {
        Integer circuit = BY_FREQUENCY.get(frequency);
        return circuit == null ? ProgrammedCircuitCardItem.NO_CIRCUIT : circuit;
    }

    public static void clear(short frequency) {
        BY_FREQUENCY.remove(frequency);
    }
}
