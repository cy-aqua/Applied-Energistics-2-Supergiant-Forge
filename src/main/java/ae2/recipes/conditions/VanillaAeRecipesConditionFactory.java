package ae2.recipes.conditions;

import ae2.core.AEConfig;
import com.google.gson.JsonObject;
import net.minecraftforge.common.crafting.IConditionFactory;
import net.minecraftforge.common.crafting.JsonContext;

import java.util.function.BooleanSupplier;

public final class VanillaAeRecipesConditionFactory implements IConditionFactory {
    @Override
    public BooleanSupplier parse(JsonContext context, JsonObject json) {
        return () -> AEConfig.GENERAL.enableVanillaAeRecipes;
    }
}
