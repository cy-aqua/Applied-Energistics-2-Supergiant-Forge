package ae2.parts.automation;

import ae2.util.prioritylist.DefaultPriorityList;
import net.minecraft.init.Bootstrap;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ExportBusBudgetTest {
    @Test
    void failedCandidateLeavesLastOperationForNextCandidateOrCrafting() {
        Bootstrap.register();
        var context = new StackTransferContextImpl(null, null, null, 1, DefaultPriorityList.INSTANCE);
        ExportBusPart.chargeTransfer(context, 0, 1000);
        assertEquals(1, context.getOperationsRemaining());
        ExportBusPart.chargeTransfer(context, 50, 1000);
        assertEquals(0, context.getOperationsRemaining());
    }
}
