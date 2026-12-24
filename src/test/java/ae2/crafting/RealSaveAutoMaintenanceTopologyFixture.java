package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEFluidKey;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.crafting.pattern.AECraftingPattern;
import ae2.crafting.pattern.AEProcessingPattern;
import net.minecraft.init.Items;
import net.minecraft.inventory.InventoryCrafting;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.Ingredient;
import net.minecraft.item.crafting.ShapedRecipes;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.NonNullList;
import net.minecraft.world.World;
import net.minecraftforge.fluids.Fluid;
import net.minecraftforge.fluids.FluidRegistry;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.fml.common.registry.ForgeRegistries;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Offline reconstruction of the real-save Auto Maintenance Hatch ({@code gregtech:mte@11482}) topology.
 * <p>
 * Provenance: 离线重建自实档拓扑
 * <ul>
 *   <li>Source save: {@code D:\mc\GTLite-fork\.minecraft\versions\GTLite-AE2S-1.2.0\saves\world}</li>
 *   <li>Login MCA vicinity: {@code (-144,65,-2570)} (95 crafting + 146 processing patterns, 4 ME drives, 332 keys)</li>
 *   <li>Root pattern location: {@code (-146,*,-2560)} {@code gregtech:mte@11482} (79-key exact closure, 51 producible)</li>
 * </ul>
 * Faithfully retains:
 * <ol>
 *   <li>Root {@code mte11482} native {@link AECraftingPattern} with {@code canSubstitute=false};</li>
 *   <li>Substitutable LV machine hull {@code lvHull986} ({@code canSubstitute=true}) needing {@code 2*N - 1} crafts
 *       ({@code 1999} at {@code N=1000});</li>
 *   <li>Dual-producer {@code cable_double:100} (triggers {@code GraphBuilder} alternatives/{@code local} unit) plus
 *       second cable class {@code cable_double:200}, each requiring {@code 12*N} ({@code 12000} at {@code N=1000});</li>
 *   <li>Bidirectional zero-net rubber cycle {@code 2304 mB <-> 16 plate1068} ({@code 144 mB/plate}) with initial stock
 *       {@code 720 mB + 543 plate1068} ({@code 548} plate-equivalents);</li>
 *   <li>51 producible nodes and 28 unproducible raw leaves (79-key exact closure) plus distractor NBT variants.</li>
 * </ol>
 */
final class RealSaveAutoMaintenanceTopologyFixture {
    static final String PROVENANCE_NOTE = "离线重建自实档拓扑";
    static final String SOURCE_SAVE_PATH = "D:\\mc\\GTLite-fork\\.minecraft\\versions\\GTLite-AE2S-1.2.0\\saves\\world";
    static final String SOURCE_LOGIN_POS = "(-144,65,-2570)";
    static final String SOURCE_ROOT_PATTERN_POS = "(-146,*,-2560)";
    static final String SOURCE_ROOT_ID = "gregtech:mte@11482";
    static final int SOURCE_CLOSURE_TOTAL_KEYS = 79;
    static final int SOURCE_CLOSURE_PRODUCIBLE_KEYS = 51;
    static final long RUBBER_FLUID_PER_PLATE_MB = 144L;
    static final long RUBBER_BATCH_FLUID_MB = 2_304L;
    static final long RUBBER_BATCH_PLATES = 16L;
    static final long INITIAL_RUBBER_FLUID_MB = 720L;
    static final long INITIAL_RUBBER_PLATES = 543L;
    static final long INITIAL_RUBBER_EQUIVALENT_PLATES = 548L;
    static final long INITIAL_LV_HULL_STOCK = 1L;
    static final int DEFAULT_DISTRACTOR_VARIANTS = 64;

    private static final AtomicInteger RECIPE_IDS = new AtomicInteger();
    private static final AtomicInteger DEF_IDS = new AtomicInteger();

    final CraftingTestNetwork net;
    final boolean rootCanSubstitute;
    final boolean lvHullCanSubstitute;
    final Map<String, AEKey> keys = new LinkedHashMap<>();
    final Map<String, IPatternDetails> patterns = new LinkedHashMap<>();
    final Map<AEKey, Long> initialRawStock = new LinkedHashMap<>();

    // Key handles
    final AEItemKey mte11482;
    final AEItemKey lvHull986;
    final AEItemKey hvCircuitMain;
    final AEItemKey hvCircuitAlt;
    final AEItemKey wroughtIronPlate;
    final AEItemKey wroughtIronPlateAlt;
    final AEItemKey cableDouble100;
    final AEItemKey cableDouble200;
    final AEItemKey plate1068;
    final AEFluidKey rubberFluid;

    // Pattern handles
    final AECraftingPattern mte11482Pattern;
    final AECraftingPattern lvHull986Pattern;
    final AECraftingPattern hvRobotArmPattern;
    final AECraftingPattern lvMachineCasingPattern;
    final AEProcessingPattern hvCircuitMainPattern;
    final AEProcessingPattern wroughtIronPlatePattern;
    final AEProcessingPattern cableDouble100FromPlatePattern;
    final AEProcessingPattern cableDouble100FromFluidPattern;
    final AEProcessingPattern cableDouble200Pattern;
    final AEProcessingPattern solidifyRubberPattern;
    final AEProcessingPattern meltRubberPattern;

    private RealSaveAutoMaintenanceTopologyFixture(boolean rootCanSubstitute,
                                                   boolean lvHullCanSubstitute,
                                                   int distractorPaperVariants,
                                                   boolean seedDefaultStock) {
        this.net = new CraftingTestNetwork();
        this.rootCanSubstitute = rootCanSubstitute;
        this.lvHullCanSubstitute = lvHullCanSubstitute;

        // Core keys (51 producible + 28 raw leaves = 79 exact closure keys; plus 2 optional substitute-only variants)
        this.mte11482 = item("mte", "11482_auto_maintenance");
        this.lvHull986 = item("mte", "986_lv_hull");
        this.hvCircuitMain = item("circuit", "hv_main");
        this.hvCircuitAlt = item("circuit", "hv_alt");
        this.wroughtIronPlate = item("plate", "wrought_iron");
        this.wroughtIronPlateAlt = item("plate", "wrought_iron_alt");
        this.cableDouble100 = item("cable", "double_100");
        this.cableDouble200 = item("cable", "double_200");
        this.plate1068 = item("plate", "1068_rubber");
        this.rubberFluid = fluid(FluidRegistry.LAVA, "rubber");

        // Remaining producible intermediates
        var hvMaintenanceChassis = item("part", "hv_maintenance_chassis");
        var hvRobotArm = item("part", "hv_robot_arm");
        var hvConveyor = item("part", "hv_conveyor");
        var hvSensor = item("part", "hv_sensor");
        var hvEmitter = item("part", "hv_emitter");
        var hvFieldGen = item("part", "hv_field_gen");
        var lvMachineCasing = item("casing", "lv_machine_casing");
        var hvMotor = item("part", "hv_motor");
        var hvPiston = item("part", "hv_piston");
        var mvCircuit = item("circuit", "mv_circuit");
        var lvCircuit = item("circuit", "lv_circuit");
        var hvCoil = item("part", "hv_coil");
        var rubberSheetThick = item("part", "rubber_sheet_thick");
        var enderEyeLens = item("lens", "ender_eye");
        var quartzLens = item("lens", "quartz");
        var quantumStarCore = item("core", "quantum_star");
        var cableLvTin = item("cable", "lv_tin");
        var wireDouble100 = item("wire", "double_100");
        var wireDouble200 = item("wire", "double_200");
        var wireLvTin = item("wire", "lv_tin");
        var silverWireDouble = item("wire", "silver_double");
        var circuitBoardMv = item("board", "mv");
        var circuitBoardLv = item("board", "lv");
        var phenolicBoard = item("board", "phenolic");
        var coatedBoard = item("board", "coated");
        var smdCapacitor = item("smd", "capacitor");
        var smdTransistor = item("smd", "transistor");
        var smdResistor = item("smd", "resistor");
        var resistorLv = item("comp", "resistor_lv");
        var diodeLv = item("comp", "diode_lv");
        var fineGoldWire = item("wire", "fine_gold");
        var copperWireFine = item("wire", "fine_copper");
        var steelPlate = item("plate", "steel");
        var stainlessPlate = item("plate", "stainless");
        var stainlessRod = item("rod", "stainless");
        var stainlessGear = item("gear", "stainless");
        var hvScrew = item("screw", "hv_stainless");
        var steelRod = item("rod", "steel");
        var magneticSteelRod = item("rod", "magnetic_steel");
        var electrumRod = item("rod", "electrum");
        var fineTinWire = item("wire", "fine_tin");
        var fineElectrumWire = item("wire", "fine_electrum");
        var polyethyleneFoil = item("foil", "polyethylene");

        // 28 raw leaves
        var steelIngot = rawItem("steel_ingot");
        var wroughtIronIngot = rawItem("wrought_iron_ingot");
        var stainlessIngot = rawItem("stainless_ingot");
        var goldIngot = rawItem("gold_ingot");
        var electrumIngot = rawItem("electrum_ingot");
        var tinIngot = rawItem("tin_ingot");
        var silverIngot = rawItem("silver_ingot");
        var copperIngot = rawItem("copper_ingot");
        var chromeIngot = rawItem("chrome_ingot");
        var redstoneDust = rawItem("redstone_dust");
        var solderingAlloyFluid = rawFluid("soldering_alloy");
        var polyethyleneFluid = rawFluid("polyethylene");
        var glueFluid = rawFluid("glue");
        var siliconeDust = rawItem("silicone_dust");
        var enderPearlDust = rawItem("ender_pearl_dust");
        var blazePowderDust = rawItem("blaze_powder_dust");
        var certusQuartzPlate = rawItem("certus_quartz_plate");
        var glassTube = rawItem("glass_tube");
        var netherStarDust = rawItem("nether_star_dust");
        var goldFoil = rawItem("gold_foil");
        var silverFoil = rawItem("silver_foil");
        var copperFoil = rawItem("copper_foil");
        var woodPulp = rawItem("wood_pulp");
        var woodPlank = rawItem("wood_plank");
        var resinSticky = rawItem("resin_sticky");
        var tantalumFoil = rawItem("tantalum_foil");
        var siliconWafer = rawItem("silicon_wafer");
        var carbonDust = rawItem("carbon_dust");

        // 4 native AECraftingPatterns (mixed assembly + processing)
        this.mte11482Pattern = addAssembler("mte11482", mte11482, rootCanSubstitute,
            new AEItemKey[]{hvCircuitMain, hvRobotArm, hvCircuitMain,
                lvHull986, hvMaintenanceChassis, hvConveyor,
                hvSensor, hvFieldGen, hvEmitter},
            Map.of(0, new AEItemKey[]{hvCircuitMain, hvCircuitAlt},
                2, new AEItemKey[]{hvCircuitMain, hvCircuitAlt}));

        this.lvHull986Pattern = addAssembler("lvHull986", lvHull986, lvHullCanSubstitute,
            new AEItemKey[]{wroughtIronPlate, steelPlate, wroughtIronPlate,
                cableLvTin, lvMachineCasing, cableLvTin,
                null, null, null},
            Map.of(0, new AEItemKey[]{wroughtIronPlate, wroughtIronPlateAlt},
                2, new AEItemKey[]{wroughtIronPlate, wroughtIronPlateAlt}));

        this.hvRobotArmPattern = addAssembler("hvRobotArm", hvRobotArm, false,
            new AEItemKey[]{cableDouble100, cableDouble100, cableDouble100,
                hvMotor, hvPiston, hvMotor,
                stainlessRod, mvCircuit, stainlessRod},
            Map.of());

        this.lvMachineCasingPattern = addAssembler("lvMachineCasing", lvMachineCasing, false,
            new AEItemKey[]{steelPlate, steelPlate, steelPlate,
                steelPlate, null, steelPlate,
                steelPlate, steelPlate, steelPlate},
            Map.of());

        // Tier 1 & 2 processing chains
        addProc("hvMaintenanceChassis", 0, gs(hvMaintenanceChassis, 1),
            gs(lvHull986, 1), gs(stainlessPlate, 4), gs(hvScrew, 4), gs(cableDouble200, 2));
        addProc("hvConveyor", 0, gs(hvConveyor, 1),
            gs(cableDouble100, 3), gs(hvMotor, 2), gs(rubberSheetThick, 2), gs(stainlessGear, 2));
        addProc("hvSensor", 0, gs(hvSensor, 1),
            gs(cableDouble100, 2), gs(stainlessRod, 2), gs(enderEyeLens, 1), gs(mvCircuit, 1));
        addProc("hvEmitter", 0, gs(hvEmitter, 1),
            gs(cableDouble100, 2), gs(electrumRod, 4), gs(quartzLens, 1), gs(mvCircuit, 1));
        addProc("hvFieldGen", 0, gs(hvFieldGen, 1),
            gs(cableDouble100, 2), gs(quantumStarCore, 1), gs(hvCoil, 2), gs(mvCircuit, 1));
        this.hvCircuitMainPattern = addProc("hvCircuitMain", 0, gs(hvCircuitMain, 1),
            gs(mvCircuit, 2), gs(smdCapacitor, 4), gs(smdTransistor, 4), gs(cableDouble200, 2), gs(solderingAlloyFluid, 144));
        addProc("hvMotor", 0, gs(hvMotor, 1),
            gs(cableDouble200, 1), gs(hvCoil, 2), gs(magneticSteelRod, 1), gs(stainlessRod, 2));
        addProc("hvPiston", 0, gs(hvPiston, 1),
            gs(cableDouble200, 2), gs(stainlessPlate, 3), gs(stainlessRod, 2), gs(stainlessGear, 1));
        addProc("mvCircuit", 0, gs(mvCircuit, 1),
            gs(lvCircuit, 2), gs(circuitBoardMv, 1), gs(smdResistor, 4), gs(fineGoldWire, 4));
        addProc("lvCircuit", 0, gs(lvCircuit, 1),
            gs(circuitBoardLv, 1), gs(resistorLv, 2), gs(diodeLv, 2), gs(copperWireFine, 4));
        addProc("hvCoil", 0, gs(hvCoil, 1), gs(silverWireDouble, 4), gs(steelRod, 1));
        addProc("rubberSheetThick", 0, gs(rubberSheetThick, 1), gs(siliconeDust, 2), gs(polyethyleneFluid, 144));
        addProc("enderEyeLens", 0, gs(enderEyeLens, 1), gs(enderPearlDust, 2), gs(blazePowderDust, 1));
        addProc("quartzLens", 0, gs(quartzLens, 1), gs(certusQuartzPlate, 1), gs(glassTube, 1));
        addProc("quantumStarCore", 0, gs(quantumStarCore, 1), gs(netherStarDust, 1), gs(chromeIngot, 2), gs(goldFoil, 4));

        // Tier 3: Dual-recipe cable_double:100, second cable class cable_double:200, & zero-net 2304 mB <-> 16 plate cycle
        this.cableDouble100FromPlatePattern = addProc("cableDouble100_plate", 10, gs(cableDouble100, 1),
            gs(wireDouble100, 1), gs(plate1068, 1));
        this.cableDouble100FromFluidPattern = addProc("cableDouble100_fluid", 5, gs(cableDouble100, 1),
            gs(wireDouble100, 1), gs(rubberFluid, RUBBER_FLUID_PER_PLATE_MB));
        this.cableDouble200Pattern = addProc("cableDouble200", 10, gs(cableDouble200, 1),
            gs(wireDouble200, 1), gs(plate1068, 1));
        addProc("cableLvTin", 0, gs(cableLvTin, 1), gs(wireLvTin, 1), gs(polyethyleneFoil, 1));
        this.solidifyRubberPattern = addProc("solidifyRubber", 0, gs(plate1068, RUBBER_BATCH_PLATES),
            gs(rubberFluid, RUBBER_BATCH_FLUID_MB));
        this.meltRubberPattern = addProc("meltRubber", 0, gs(rubberFluid, RUBBER_BATCH_FLUID_MB),
            gs(plate1068, RUBBER_BATCH_PLATES));
        addProc("wireDouble100", 0, gs(wireDouble100, 1), gs(goldIngot, 1));
        addProc("wireDouble200", 0, gs(wireDouble200, 1), gs(electrumIngot, 1));
        addProc("wireLvTin", 0, gs(wireLvTin, 2), gs(tinIngot, 1));
        addProc("silverWireDouble", 0, gs(silverWireDouble, 1), gs(silverIngot, 1));

        // Tier 4 & 5: Boards, SMDs, wires, plates, rods, gears, screws, foils
        addProc("circuitBoardMv", 0, gs(circuitBoardMv, 1), gs(phenolicBoard, 1), gs(silverFoil, 4));
        addProc("circuitBoardLv", 0, gs(circuitBoardLv, 1), gs(coatedBoard, 1), gs(copperFoil, 4));
        addProc("phenolicBoard", 0, gs(phenolicBoard, 2), gs(woodPulp, 2), gs(glueFluid, 100));
        addProc("coatedBoard", 0, gs(coatedBoard, 2), gs(woodPlank, 1), gs(resinSticky, 1));
        addProc("smdCapacitor", 0, gs(smdCapacitor, 8), gs(tantalumFoil, 2), gs(polyethyleneFluid, 72));
        addProc("smdTransistor", 0, gs(smdTransistor, 8), gs(siliconWafer, 1), gs(fineTinWire, 8));
        addProc("smdResistor", 0, gs(smdResistor, 16), gs(carbonDust, 1), gs(fineElectrumWire, 4));
        addProc("resistorLv", 0, gs(resistorLv, 2), gs(carbonDust, 1), gs(copperWireFine, 2));
        addProc("diodeLv", 0, gs(diodeLv, 2), gs(siliconWafer, 1), gs(glassTube, 1), gs(fineTinWire, 2));
        addProc("fineGoldWire", 0, gs(fineGoldWire, 8), gs(goldIngot, 1));
        addProc("copperWireFine", 0, gs(copperWireFine, 8), gs(copperIngot, 1));
        addProc("steelPlate", 0, gs(steelPlate, 1), gs(steelIngot, 1));
        this.wroughtIronPlatePattern = addProc("wroughtIronPlate", 0, gs(wroughtIronPlate, 1), gs(wroughtIronIngot, 1));
        addProc("stainlessPlate", 0, gs(stainlessPlate, 1), gs(stainlessIngot, 1));
        addProc("stainlessRod", 0, gs(stainlessRod, 2), gs(stainlessIngot, 1));
        addProc("stainlessGear", 0, gs(stainlessGear, 1), gs(stainlessPlate, 4));
        addProc("hvScrew", 0, gs(hvScrew, 2), gs(stainlessRod, 1));
        addProc("steelRod", 0, gs(steelRod, 2), gs(steelIngot, 1));
        addProc("magneticSteelRod", 0, gs(magneticSteelRod, 1), gs(steelRod, 1), gs(redstoneDust, 2));
        addProc("electrumRod", 0, gs(electrumRod, 2), gs(electrumIngot, 1));
        addProc("fineTinWire", 0, gs(fineTinWire, 8), gs(tinIngot, 1));
        addProc("fineElectrumWire", 0, gs(fineElectrumWire, 8), gs(electrumIngot, 1));
        addProc("polyethyleneFoil", 0, gs(polyethyleneFoil, 4), gs(polyethyleneFluid, 72));

        if (seedDefaultStock) {
            seedRealSaveStock(distractorPaperVariants);
        } else if (distractorPaperVariants > 0) {
            storeDistractorPaperVariants(distractorPaperVariants);
        }
    }

    static RealSaveAutoMaintenanceTopologyFixture createDefault() {
        return new RealSaveAutoMaintenanceTopologyFixture(false, true, DEFAULT_DISTRACTOR_VARIANTS, true);
    }

    static RealSaveAutoMaintenanceTopologyFixture create(boolean rootCanSubstitute,
                                                         boolean lvHullCanSubstitute,
                                                         int distractorPaperVariants,
                                                         boolean seedDefaultStock) {
        return new RealSaveAutoMaintenanceTopologyFixture(
            rootCanSubstitute, lvHullCanSubstitute, distractorPaperVariants, seedDefaultStock);
    }

    private void seedRealSaveStock(int distractorPaperVariants) {
        net.store(lvHull986, INITIAL_LV_HULL_STOCK);
        net.store(rubberFluid, INITIAL_RUBBER_FLUID_MB);
        net.store(plate1068, INITIAL_RUBBER_PLATES);

        Object[][] rawStocks = {
            {"raw:steel_ingot", 512L}, {"raw:wrought_iron_ingot", 256L}, {"raw:stainless_ingot", 320L},
            {"raw:gold_ingot", 256L}, {"raw:electrum_ingot", 192L}, {"raw:tin_ingot", 256L},
            {"raw:silver_ingot", 384L}, {"raw:copper_ingot", 512L}, {"raw:chrome_ingot", 64L},
            {"raw:redstone_dust", 512L}, {"raw:soldering_alloy", 4_320L}, {"raw:polyethylene", 5_760L},
            {"raw:glue", 4_000L}, {"raw:silicone_dust", 128L}, {"raw:ender_pearl_dust", 64L},
            {"raw:blaze_powder_dust", 64L}, {"raw:certus_quartz_plate", 64L}, {"raw:glass_tube", 256L},
            {"raw:nether_star_dust", 16L}, {"raw:gold_foil", 128L}, {"raw:silver_foil", 256L},
            {"raw:copper_foil", 512L}, {"raw:wood_pulp", 256L}, {"raw:wood_plank", 256L},
            {"raw:resin_sticky", 128L}, {"raw:tantalum_foil", 64L}, {"raw:silicon_wafer", 256L},
            {"raw:carbon_dust", 256L}
        };
        for (int i = 0; i < rawStocks.length; i++) {
            var key = keys.get((String) rawStocks[i][0]);
            long amount = (Long) rawStocks[i][1];
            net.store(key, amount);
            initialRawStock.put(key, amount);
        }
        storeDistractorPaperVariants(distractorPaperVariants);
    }

    void storeDistractorPaperVariants(int count) {
        for (int i = 0; i < count; i++) {
            net.store(paperKey("distractor", "drive_item_" + i), 32L + (i % 17));
        }
    }

    /**
     * Exact algebraic raw-leaf demand for {@code scale} Auto Maintenance Hatches assuming default stock
     * ({@code INITIAL_LV_HULL_STOCK = 1} pre-stocked LV hull and no substitute overrides).
     */
    Map<AEKey, Long> expectedRawLeafDemands(long scale, long prestockedLvHulls) {
        long hullsToCraft = Math.max(0L, 2L * scale - prestockedLvHulls);
        long wireLvTinCrafts = (2L * hullsToCraft + 1L) / 2L;
        long polyFoilCrafts = (2L * hullsToCraft + 3L) / 4L;
        var out = new LinkedHashMap<AEKey, Long>();
        out.put(keys.get("raw:steel_ingot"), 9L * hullsToCraft + 7L * scale);
        out.put(keys.get("raw:wrought_iron_ingot"), 2L * hullsToCraft);
        out.put(keys.get("raw:stainless_ingot"), 27L * scale);
        out.put(keys.get("raw:gold_ingot"), 16L * scale);
        out.put(keys.get("raw:electrum_ingot"), 15L * scale);
        out.put(keys.get("raw:tin_ingot"), wireLvTinCrafts + 5L * scale);
        out.put(keys.get("raw:silver_ingot"), 40L * scale);
        out.put(keys.get("raw:copper_ingot"), 12L * scale);
        out.put(keys.get("raw:chrome_ingot"), 2L * scale);
        out.put(keys.get("raw:redstone_dust"), 8L * scale);
        out.put(keys.get("raw:soldering_alloy"), 288L * scale);
        out.put(keys.get("raw:polyethylene"), 288L * scale + 72L * scale + 72L * polyFoilCrafts);
        out.put(keys.get("raw:glue"), 400L * scale);
        out.put(keys.get("raw:silicone_dust"), 4L * scale);
        out.put(keys.get("raw:ender_pearl_dust"), 2L * scale);
        out.put(keys.get("raw:blaze_powder_dust"), 1L * scale);
        out.put(keys.get("raw:certus_quartz_plate"), 1L * scale);
        out.put(keys.get("raw:glass_tube"), 17L * scale);
        out.put(keys.get("raw:nether_star_dust"), 1L * scale);
        out.put(keys.get("raw:gold_foil"), 4L * scale);
        out.put(keys.get("raw:silver_foil"), 32L * scale);
        out.put(keys.get("raw:copper_foil"), 64L * scale);
        out.put(keys.get("raw:wood_pulp"), 8L * scale);
        out.put(keys.get("raw:wood_plank"), 8L * scale);
        out.put(keys.get("raw:resin_sticky"), 8L * scale);
        out.put(keys.get("raw:tantalum_foil"), 2L * scale);
        out.put(keys.get("raw:silicon_wafer"), 17L * scale);
        out.put(keys.get("raw:carbon_dust"), 18L * scale);
        return Collections.unmodifiableMap(out);
    }

    /**
     * Seeds exact sufficient raw materials (and optional rubber plates) for {@code scale} hatches
     * with {@code prestockedLvHulls} LV hulls; used by toggle/execution tests.
     */
    void storeExactRawMaterialsFor(long scale, long prestockedLvHulls, boolean includeWroughtIron) {
        if (prestockedLvHulls > 0L) {
            net.store(lvHull986, prestockedLvHulls);
        }
        var demands = expectedRawLeafDemands(scale, prestockedLvHulls);
        var wroughtRaw = keys.get("raw:wrought_iron_ingot");
        for (var entry : demands.entrySet()) {
            if (!includeWroughtIron && entry.getKey().equals(wroughtRaw)) {
                continue;
            }
            net.store(entry.getKey(), entry.getValue());
        }
        net.store(plate1068, 24L * scale);
    }

    long expectedRubberPlateDemand(long scale) {
        return 24L * scale;
    }

    List<IPatternDetails> allPatterns() {
        return List.copyOf(patterns.values());
    }

    AEKey key(String id) {
        var found = keys.get(id);
        if (found == null) {
            throw new IllegalArgumentException("Unknown fixture key: " + id);
        }
        return found;
    }

    static AEItemKey paperKey(String category, String id) {
        var stack = new ItemStack(Items.PAPER);
        var tag = new NBTTagCompound();
        tag.setString("realsave_cat", category);
        tag.setString("realsave_id", id);
        stack.setTagCompound(tag);
        return AEItemKey.of(stack);
    }

    static AEFluidKey fluidKey(Fluid base, String id) {
        var stack = new FluidStack(base, 1);
        var tag = new NBTTagCompound();
        tag.setString("realsave_fluid", id);
        stack.tag = tag;
        return AEFluidKey.of(stack);
    }

    static Ingredient exactNbtIngredient(AEItemKey... allowed) {
        var stacks = new ItemStack[allowed.length];
        for (int i = 0; i < allowed.length; i++) {
            stacks[i] = allowed[i].toStack();
        }
        return new Ingredient(stacks) {
            @Override
            public boolean apply(@Nullable ItemStack input) {
                if (input == null || input.isEmpty()) {
                    return false;
                }
                var actual = AEItemKey.of(input);
                for (int i = 0; i < allowed.length; i++) {
                    if (allowed[i].equals(actual)) {
                        return true;
                    }
                }
                return false;
            }
        };
    }

    static AEProcessingPattern makeProcessing(List<GenericStack> inputs, List<GenericStack> outputs) {
        var def = new ItemStack(Items.PAPER);
        var marker = new NBTTagCompound();
        marker.setInteger("realsave_proc_def", DEF_IDS.incrementAndGet());
        def.setTagCompound(marker);
        AEProcessingPattern.encode(def, inputs, outputs);
        return new AEProcessingPattern(AEItemKey.of(def));
    }

    static AECraftingPattern makeShapedAssembler(String name,
                                                 AEItemKey output,
                                                 boolean canSubstitute,
                                                 AEItemKey[] gridSlots,
                                                 Map<Integer, AEItemKey[]> slotAlternatives,
                                                 @Nullable Predicate<InventoryCrafting> customMatcher,
                                                 @Nullable Function<InventoryCrafting, NonNullList<ItemStack>> customRemainders) {
        var encodedSlots = new ItemStack[9];
        Arrays.fill(encodedSlots, ItemStack.EMPTY);
        var ingredients = NonNullList.withSize(9, Ingredient.EMPTY);
        for (int i = 0; i < 9; i++) {
            var slotKey = i < gridSlots.length ? gridSlots[i] : null;
            if (slotKey == null) {
                continue;
            }
            encodedSlots[i] = slotKey.toStack();
            var alts = slotAlternatives.get(i);
            ingredients.set(i, alts != null ? exactNbtIngredient(alts) : exactNbtIngredient(slotKey));
        }
        ShapedRecipes recipe;
        if (customMatcher == null && customRemainders == null) {
            recipe = new ShapedRecipes("", 3, 3, ingredients, output.toStack());
        } else {
            recipe = new ShapedRecipes("", 3, 3, ingredients, output.toStack()) {
                @Override
                public boolean matches(InventoryCrafting grid, World world) {
                    return customMatcher != null ? customMatcher.test(grid) : super.matches(grid, world);
                }

                @Override
                public NonNullList<ItemStack> getRemainingItems(InventoryCrafting grid) {
                    return customRemainders != null ? customRemainders.apply(grid) : super.getRemainingItems(grid);
                }
            };
        }
        recipe.setRegistryName("ae2_realsave_test", name + "_" + RECIPE_IDS.incrementAndGet());
        ForgeRegistries.RECIPES.register(recipe);
        var def = new ItemStack(Items.PAPER);
        var marker = new NBTTagCompound();
        marker.setInteger("realsave_craft_def", DEF_IDS.incrementAndGet());
        def.setTagCompound(marker);
        AECraftingPattern.encode(def, recipe, encodedSlots, output.toStack(), canSubstitute, false);
        return new AECraftingPattern(AEItemKey.of(def), CraftingTestNetwork.world());
    }

    private AEItemKey item(String category, String id) {
        var key = paperKey(category, id);
        keys.put(category + ":" + id, key);
        return key;
    }

    private AEItemKey rawItem(String id) {
        var key = paperKey("raw", id);
        keys.put("raw:" + id, key);
        return key;
    }

    private AEFluidKey fluid(Fluid base, String id) {
        var key = fluidKey(base, id);
        keys.put("fluid:" + id, key);
        return key;
    }

    private AEFluidKey rawFluid(String id) {
        var key = fluidKey(FluidRegistry.WATER, id);
        keys.put("raw:" + id, key);
        return key;
    }

    private static GenericStack gs(AEKey what, long amount) {
        return new GenericStack(what, amount);
    }

    private AEProcessingPattern addProc(String name, int priority, GenericStack output, GenericStack... inputs) {
        var inputList = new ArrayList<GenericStack>(inputs.length);
        for (int i = 0; i < inputs.length; i++) {
            inputList.add(inputs[i]);
        }
        var pattern = net.addPattern(makeProcessing(inputList, List.of(output)), priority);
        patterns.put(name, pattern);
        return pattern;
    }

    private AECraftingPattern addAssembler(String name,
                                           AEItemKey output,
                                           boolean canSubstitute,
                                           AEItemKey[] slots,
                                           Map<Integer, AEItemKey[]> slotAlternatives) {
        var pattern = net.addPattern(
            makeShapedAssembler(name, output, canSubstitute, slots, slotAlternatives, null, null), 0);
        patterns.put(name, pattern);
        return pattern;
    }
}
