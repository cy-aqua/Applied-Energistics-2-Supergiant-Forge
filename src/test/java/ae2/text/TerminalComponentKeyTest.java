package ae2.text;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.util.text.TextFormatting;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class TerminalComponentKeyTest {
 @Test void customComponentWithUnsetStyleCanBeGroupedAndHasStableIdentity() {
  Bootstrap.register();
  var a = TextComponentItemStack.of(new ItemStack(Items.IRON_INGOT));
  var b = a.createCopy();
  assertEquals(TextComponents.componentKey(a), TextComponents.componentKey(b));
  assertEquals(a.hashCode(), b.hashCode());
  var before = TextComponents.componentKey(a);
  a.getStyle().setColor(TextFormatting.RED);
  assertNotEquals(before, TextComponents.componentKey(a));
  a.appendSibling(new TextComponentString("suffix"));
  a.appendSibling(TextComponentItemStack.of(new ItemStack(Items.DIAMOND)));
  assertDoesNotThrow(a::hashCode);
  assertNotEquals(TextComponents.componentKey(b), TextComponents.componentKey(a));
  assertNotEquals(TextComponents.componentKey(a), TextComponents.componentKey(TextComponentItemStack.of(new ItemStack(Items.GOLD_INGOT))));
 }
}
