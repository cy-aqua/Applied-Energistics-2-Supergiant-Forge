package ae2.integration.modules.bogosorter;

import net.minecraft.item.ItemStack;
import java.util.Comparator;

/** BogoSort's Cleanroom integration is unavailable in the Forge distribution. */
public final class InventoryBogoSortModule {
    private InventoryBogoSortModule() {}
    public static boolean isLoaded() { return false; }
    public static Comparator<ItemStack> getComparator() { return null; }
    public static void init() {}
}
