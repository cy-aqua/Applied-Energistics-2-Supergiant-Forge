package ae2.client.gui.me.common;
import ae2.api.stacks.*;
import net.minecraft.init.Bootstrap;
import net.minecraftforge.fluids.FluidRegistry;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class StackSizeRendererLayoutTest {
 @Test void alignsLabelsAtBothScalesAndFormatsLongFluidAmounts() {
  Bootstrap.register();
  for (boolean large : new boolean[]{false,true}) {
   var shortLabel=StackSizeRenderer.labelLayout(20,30,6,large);
   var longLabel=StackSizeRenderer.labelLayout(20,30,30,large);
   assertEquals(shortLabel.y(),longLabel.y());
   assertEquals(24,shortLabel.x()-longLabel.x(),1);
   assertTrue(longLabel.scale()>0 && longLabel.scale()<1);
  }
  var fluid=AEFluidKey.of(FluidRegistry.WATER);
  assertEquals(1000,fluid.getAmountPerUnit());
  assertFalse(fluid.formatAmount(Long.MAX_VALUE,AmountFormat.SLOT).isBlank());
  assertTrue(fluid.formatAmount(1000,AmountFormat.FULL).contains("1"));
 }
}
