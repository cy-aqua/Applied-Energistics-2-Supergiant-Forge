package ae2.recipes.conditions;

import ae2.core.AEConfig;
import ae2.recipes.handlers.FurnaceRecipeRegistry;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraftforge.common.config.Config;
import net.minecraftforge.common.crafting.JsonContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VanillaAeRecipesIsolationTest {
    private static final Path RECIPES_ROOT = Paths.get("src/main/resources/assets/ae2/recipes");
    private static final String CONDITION_TYPE = "ae2:vanilla_ae_recipes_enabled";

    private static final Pattern HIDDEN_ITEM_OR_OREDICT = Pattern.compile(
        "ae2:(inscriber|charger|crystal_fixer|crystal_assembler"
            + "|calculation_processor_press|engineering_processor_press|logic_processor_press|silicon_press|name_press|concurrent_processor_press"
            + "|printed_calculation_processor|printed_engineering_processor|printed_logic_processor|printed_silicon|concurrent_processor_print"
            + "|entro_[a-z_]+|charged_certus_quartz_crystal|sky_dust|silicon|not_so_mysterious_cube|machine_frame)\\b"
            + "|\"(?:ingotInfusedEntro|ingotEntro|gemEntro|crystalEntro|dustEntro|blockEntro|dustSkyStone|itemSilicon|crystalChargedCertusQuartz)\""
    );

    @AfterEach
    void restoreDefaultConfig() {
        AEConfig.GENERAL.enableVanillaAeRecipes = true;
    }

    @Test
    void configDefaultsToTrueAndRequiresRestart() throws Exception {
        AEConfig.General fresh = new AEConfig.General();
        assertTrue(fresh.enableVanillaAeRecipes, "enableVanillaAeRecipes must default to true");

        Field field = AEConfig.General.class.getDeclaredField("enableVanillaAeRecipes");
        assertNotNull(field.getAnnotation(Config.RequiresMcRestart.class),
            "enableVanillaAeRecipes must be annotated with @Config.RequiresMcRestart");
        Config.Name name = field.getAnnotation(Config.Name.class);
        assertNotNull(name);
        assertEquals("enableVanillaAeRecipes", name.value());
    }

    @Test
    void conditionFactoryTracksConfigInBothModes() {
        VanillaAeRecipesConditionFactory factory = new VanillaAeRecipesConditionFactory();
        JsonContext context = new JsonContext("ae2");
        JsonObject conditionJson = new JsonObject();
        conditionJson.addProperty("type", CONDITION_TYPE);

        AEConfig.GENERAL.enableVanillaAeRecipes = true;
        BooleanSupplier supplierWhenTrue = factory.parse(context, conditionJson);
        assertTrue(supplierWhenTrue.getAsBoolean());

        AEConfig.GENERAL.enableVanillaAeRecipes = false;
        BooleanSupplier supplierWhenFalse = factory.parse(context, conditionJson);
        assertFalse(supplierWhenFalse.getAsBoolean());
        // Supplier evaluates dynamically against current config value
        assertFalse(supplierWhenTrue.getAsBoolean());
    }

    @Test
    void factoriesJsonRegistersVanillaAeConditionFactory() throws Exception {
        String text = Files.readString(RECIPES_ROOT.resolve("_factories.json"), StandardCharsets.UTF_8);
        JsonObject root = new JsonParser().parse(text).getAsJsonObject();
        assertTrue(root.has("conditions"), "_factories.json must declare conditions");
        JsonObject conditions = root.getAsJsonObject("conditions");
        assertTrue(conditions.has("vanilla_ae_recipes_enabled"),
            "_factories.json must register vanilla_ae_recipes_enabled condition");
        assertEquals(
            VanillaAeRecipesConditionFactory.class.getName(),
            conditions.get("vanilla_ae_recipes_enabled").getAsString()
        );
    }

    @Test
    void furnaceRegistrySkipsLoadingWhenDisabled() {
        AEConfig.GENERAL.enableVanillaAeRecipes = false;
        // Must return immediately without touching Forge Loader or GameRegistry
        FurnaceRecipeRegistry.register();
    }

    @Test
    void allRecipeJsonsParseAndRespectABIsolationInBothModes() throws Exception {
        List<Path> jsonFiles = collectJsonFiles(RECIPES_ROOT);
        VanillaAeRecipesConditionFactory factory = new VanillaAeRecipesConditionFactory();
        JsonContext context = new JsonContext("ae2");
        JsonParser parser = new JsonParser();

        Map<String, JsonObject> recipes = new HashMap<>();
        int totalRecipes = 0;
        int gatedCount = 0;
        int alwaysOnCount = 0;

        for (Path file : jsonFiles) {
            String rel = RECIPES_ROOT.relativize(file).toString().replace('\\', '/');
            if (rel.startsWith("_")) {
                continue;
            }
            totalRecipes++;
            String content = Files.readString(file, StandardCharsets.UTF_8);
            JsonElement parsed = parser.parse(content);
            assertTrue(parsed.isJsonObject(), "Recipe JSON must be an object: " + rel);
            JsonObject obj = parsed.getAsJsonObject();
            recipes.put(rel, obj);

            boolean hasVanillaCondition = hasVanillaCondition(obj);
            if (hasVanillaCondition) {
                gatedCount++;
            } else {
                alwaysOnCount++;
                assertFalse(
                    HIDDEN_ITEM_OR_OREDICT.matcher(content).find(),
                    "Always-on recipe must not reference or output hidden vanilla AE items: " + rel
                );
            }
        }

        assertEquals(543, totalRecipes, "Expected all 543 recipe JSON files to be scanned");
        assertEquals(137, gatedCount, "Expected 137 A-class gated recipe JSON files");
        assertEquals(406, alwaysOnCount, "Expected 406 B-class / always-on recipe JSON files");

        // Verify A-class machine folders and non-entangled transforms are all gated
        Set<String> bClassTransforms = new HashSet<>();
        bClassTransforms.add("transform/entangled_singularity.json");
        bClassTransforms.add("transform/entangled_singularity_from_pearl.json");

        for (Map.Entry<String, JsonObject> entry : recipes.entrySet()) {
            String rel = entry.getKey();
            JsonObject obj = entry.getValue();

            if (rel.startsWith("inscriber/") || rel.startsWith("charger/")
                || rel.startsWith("crystal_assembler/") || rel.startsWith("crystal_fixer/")) {
                assertTrue(hasVanillaCondition(obj), "A-class machine recipe must be gated: " + rel);
                assertActiveOnlyWhenEnabled(rel, obj, factory, context);
            } else if (rel.startsWith("transform/")) {
                if (bClassTransforms.contains(rel)) {
                    assertFalse(hasVanillaCondition(obj), "Quantum entangled singularity transform must stay always-on: " + rel);
                    assertAlwaysActive(rel, obj, factory, context);
                } else {
                    assertTrue(hasVanillaCondition(obj), "Non-entangled transform must be gated: " + rel);
                    assertActiveOnlyWhenEnabled(rel, obj, factory, context);
                }
            } else if (rel.startsWith("cell_upgrade/")
                || rel.startsWith("crafting_unit_upgrade/")
                || rel.startsWith("entropy/")
                || rel.startsWith("matter_cannon/")
                || rel.equals("add_item_upgrade.json")
                || rel.equals("remove_item_upgrade.json")
                || rel.equals("network/wireless_universal_terminal.json")
                || rel.startsWith("network/cables/")) {
                assertFalse(hasVanillaCondition(obj), "B-class utility/mechanism recipe must stay always-on: " + rel);
                assertAlwaysActive(rel, obj, factory, context);
            }
        }

        // Key B-class block <-> part 1:1 conversions must stay always-on
        String[] alwaysOnConversions = {
            "network/blocks/interfaces_interface_alt.json",
            "network/blocks/interfaces_interface_part.json",
            "network/blocks/pattern_providers_interface_alt.json",
            "network/blocks/pattern_providers_interface_part.json",
            "network/blocks/energy_energy_acceptor_alt.json",
            "network/parts/energy_acceptor.json"
        };
        for (String rel : alwaysOnConversions) {
            JsonObject obj = recipes.get(rel);
            assertNotNull(obj, "Missing conversion recipe: " + rel);
            assertFalse(hasVanillaCondition(obj), "Block<->Part 1:1 conversion must stay always-on: " + rel);
            assertAlwaysActive(rel, obj, factory, context);
        }

        // Key A-class vanilla tech-tree crafting recipes must be gated
        String[] gatedTechTreeRecipes = {
            "network/parts/dense_beam_former.json",
            "network/blocks/inscribers.json",
            "network/blocks/crystal_processing_charger.json",
            "network/blocks/crystal_assembler.json",
            "network/blocks/machine_frame.json",
            "network/blocks/interfaces_interface.json",
            "network/blocks/pattern_providers_interface.json",
            "network/blocks/energy_energy_acceptor.json",
            "network/blocks/energy_energy_cell.json",
            "network/blocks/controller.json",
            "network/crafting/patterns_blank.json",
            "network/crafting/molecular_assembler.json",
            "network/crafting/1k_cpu_crafting_storage.json",
            "network/crafting/256k_cpu_crafting_storage.json",
            "network/crafting/cpu_4x_crafting_accelerator.json",
            "network/cells/item_cell_housing.json",
            "network/cells/fluid_cell_housing.json",
            "network/cells/item_storage_components_cell_1k_part.json",
            "network/cells/item_storage_components_cell_256k_part.json",
            "network/cells/item_storage_cell_1k.json",
            "network/cells/fluid_storage_cell_1k.json",
            "network/cells/spatial_storage_cell_2_cubed.json",
            "materials/formationcore.json",
            "materials/annihilationcore.json",
            "materials/concurrent_processor_print.json",
            "decorative/quartz_block.json",
            "tools/misctools_charged_staff.json"
        };
        for (String rel : gatedTechTreeRecipes) {
            JsonObject obj = recipes.get(rel);
            assertNotNull(obj, "Missing gated tech-tree recipe: " + rel);
            assertTrue(hasVanillaCondition(obj), "Tech-tree recipe must be gated: " + rel);
            assertActiveOnlyWhenEnabled(rel, obj, factory, context);
        }
    }

    private static boolean hasVanillaCondition(JsonObject recipe) {
        if (!recipe.has("conditions")) {
            return false;
        }
        JsonArray conditions = recipe.getAsJsonArray("conditions");
        for (JsonElement elem : conditions) {
            if (elem.isJsonObject()) {
                JsonObject cond = elem.getAsJsonObject();
                if (cond.has("type") && CONDITION_TYPE.equals(cond.get("type").getAsString())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean evaluateConditions(JsonObject recipe, VanillaAeRecipesConditionFactory factory, JsonContext ctx) {
        if (!recipe.has("conditions")) {
            return true;
        }
        JsonArray conditions = recipe.getAsJsonArray("conditions");
        for (JsonElement elem : conditions) {
            JsonObject cond = elem.getAsJsonObject();
            String type = cond.get("type").getAsString();
            assertEquals(CONDITION_TYPE, type, "Unexpected condition type: " + type);
            if (!factory.parse(ctx, cond).getAsBoolean()) {
                return false;
            }
        }
        return true;
    }

    private static void assertActiveOnlyWhenEnabled(String rel, JsonObject obj,
                                                    VanillaAeRecipesConditionFactory factory, JsonContext ctx) {
        AEConfig.GENERAL.enableVanillaAeRecipes = true;
        assertTrue(evaluateConditions(obj, factory, ctx), "Recipe should be active when enabled: " + rel);
        AEConfig.GENERAL.enableVanillaAeRecipes = false;
        assertFalse(evaluateConditions(obj, factory, ctx), "Recipe should be disabled when switch is false: " + rel);
    }

    private static void assertAlwaysActive(String rel, JsonObject obj,
                                           VanillaAeRecipesConditionFactory factory, JsonContext ctx) {
        AEConfig.GENERAL.enableVanillaAeRecipes = true;
        assertTrue(evaluateConditions(obj, factory, ctx), "B-class recipe should be active when enabled: " + rel);
        AEConfig.GENERAL.enableVanillaAeRecipes = false;
        assertTrue(evaluateConditions(obj, factory, ctx), "B-class recipe must stay active when disabled: " + rel);
    }

    private static List<Path> collectJsonFiles(Path root) throws IOException {
        List<Path> result = new ArrayList<>();
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (file.getFileName().toString().endsWith(".json")) {
                    result.add(file);
                }
                return FileVisitResult.CONTINUE;
            }
        });
        Collections.sort(result);
        return result;
    }
}
