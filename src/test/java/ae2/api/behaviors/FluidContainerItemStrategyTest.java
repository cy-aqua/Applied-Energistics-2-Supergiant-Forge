package ae2.api.behaviors;
import ae2.api.config.Actionable;
import ae2.api.stacks.AEFluidKey;
import net.minecraft.init.Bootstrap;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.EnumFacing;
import net.minecraftforge.common.capabilities.*;
import net.minecraftforge.fluids.*;
import net.minecraftforge.fluids.capability.*;
import net.minecraftforge.fluids.capability.templates.FluidHandlerItemStack;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class FluidContainerItemStrategyTest {
 Capability<IFluidHandlerItem> previous;
 @org.junit.jupiter.api.BeforeEach void installCapability() throws Exception {
  previous = CapabilityFluidHandler.FLUID_HANDLER_ITEM_CAPABILITY;
  if (previous == null) {
   var ctor = Capability.class.getDeclaredConstructor(String.class, Capability.IStorage.class, java.util.concurrent.Callable.class);
   ctor.setAccessible(true);
   var storage = new Capability.IStorage<IFluidHandlerItem>() {
    public net.minecraft.nbt.NBTBase writeNBT(Capability<IFluidHandlerItem> cap,IFluidHandlerItem value,EnumFacing side){return new NBTTagCompound();}
    public void readNBT(Capability<IFluidHandlerItem> cap,IFluidHandlerItem value,EnumFacing side,net.minecraft.nbt.NBTBase data){}
   };
   CapabilityFluidHandler.FLUID_HANDLER_ITEM_CAPABILITY = (Capability<IFluidHandlerItem>) ctor.newInstance("testFluidHandler",storage,(java.util.concurrent.Callable<IFluidHandlerItem>) () -> null);
  }
 }
 @org.junit.jupiter.api.AfterEach void restoreCapability() { CapabilityFluidHandler.FLUID_HANDLER_ITEM_CAPABILITY=previous; }

 static class Cell extends Item {
  @Override public ICapabilityProvider initCapabilities(ItemStack stack, NBTTagCompound nbt) {
   return new FluidHandlerItemStack(stack, 1000) {
    @Override public int fill(FluidStack fluid, boolean actual) {
     // Representative handler whose simulated path disagrees with execution.
     return actual ? super.fill(fluid, true) : 0;
    }
   };
  }
 }
 static class Context implements FluidContainerItemStrategy.Context {
  ItemStack stack, result = ItemStack.EMPTY;
  Context(ItemStack stack) { this.stack=stack; }
  public ItemStack getStack(){return stack;}
  public void setStack(ItemStack stack){this.stack=stack;}
  public void addOverflow(ItemStack stack){result=stack;}
 }
 @Test void probeUsesDisposableExecutionAndConservesTaggedFluid() {
  Bootstrap.register();
  var nativeFluid = new Fluid("offline_tagged_fluid", new net.minecraft.util.ResourceLocation("test:still"), new net.minecraft.util.ResourceLocation("test:flow"));
  FluidRegistry.registerFluid(nativeFluid);
  assertNull(nativeFluid.getBlock());
  var fluid = new FluidStack(nativeFluid, 1);
  fluid.tag = new NBTTagCompound(); fluid.tag.setString("native", "preserved");
  var key = AEFluidKey.of(fluid);
  var item = new Cell().setRegistryName("ae2_test", "cell");
  var ctx = new Context(new ItemStack(item, 2));
  assertTrue(ae2.util.GenericContainerHelper.canFillContainer(ctx.stack,key,1000));
  assertFalse(ae2.util.GenericContainerHelper.canFillContainer(ctx.stack,key,1001));
  var bucketPolicy = new net.minecraftforge.fluids.capability.wrappers.FluidBucketWrapper(new ItemStack(net.minecraft.init.Items.BUCKET)) { @Override public FluidStack getFluid() { return null; } };
  assertEquals(0,bucketPolicy.fill(key.toStack(1000),true));
  var strategy = new FluidContainerItemStrategy();
  assertEquals(1000, strategy.insert(ctx,key,Long.MAX_VALUE,Actionable.SIMULATE));
  assertEquals(2,ctx.stack.getCount()); assertTrue(ctx.result.isEmpty());
  assertEquals(1000,strategy.insert(ctx,key,1000,Actionable.MODULATE));
  assertEquals(1,ctx.stack.getCount());
  var content = FluidUtil.getFluidContained(ctx.result);
  assertNotNull(content); assertEquals(1000,content.amount); assertTrue(key.matches(content));
  var filled = new Context(ctx.result);
  assertEquals(0,strategy.extract(filled,AEFluidKey.of(FluidRegistry.WATER),1000,Actionable.MODULATE));
  assertEquals(1000,strategy.extract(filled,key,1000,Actionable.MODULATE));
  assertNull(FluidUtil.getFluidContained(filled.result));
  assertEquals(0,strategy.insert(ctx,key,0,Actionable.MODULATE));
 }
}

