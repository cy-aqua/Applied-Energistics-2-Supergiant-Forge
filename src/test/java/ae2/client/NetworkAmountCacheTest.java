package ae2.client;

import ae2.api.stacks.AEItemKey;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class NetworkAmountCacheTest {
    @Test
    void lateAggregateCannotOverwriteExactUntaggedResult() {
        Bootstrap.register();
        var plain = AEItemKey.of(Items.APPLE);
        NetworkAmount.clear();
        try {
            NetworkAmount.acceptAmountResult(plain, 7, false, true);
            NetworkAmount.acceptAmountResult(plain, 10, true, false);
            assertEquals(7, NetworkAmount.knownAmount(plain));
            assertFalse(NetworkAmount.knownCraftable(plain));
        } finally {
            NetworkAmount.clear();
        }
    }
}
