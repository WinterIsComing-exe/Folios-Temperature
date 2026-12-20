package com.foliostemperature;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.item.ItemStack;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.event.config.ModConfigEvent;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.common.ModConfigSpec;
import net.neoforged.neoforge.common.NeoForge;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.List;

@Mod(FoliosTemperature.MODID)
public class FoliosTemperature {
    public static final String MODID = "foliostemperature";
    public static final String PROTOCOL_VERSION = "9";
    public static final Logger LOGGER = LoggerFactory.getLogger("FoliosTemperature");

    public static final ResourceLocation REFRESHED_SPEED_ID =
            ResourceLocation.fromNamespaceAndPath(MODID, "refreshed_speed");
    public static final ResourceLocation BREAK_SPEED_ID =
            ResourceLocation.fromNamespaceAndPath(MODID, "break_speed_mod");
    public static final ResourceLocation ATTACK_SPEED_ID =
            ResourceLocation.fromNamespaceAndPath(MODID, "attack_speed_mod");

    public FoliosTemperature(IEventBus modEventBus, ModContainer modContainer) {
        TemperatureCompat.init();
        TemperatureData.ATTACHMENT_TYPES.register(modEventBus);
        modContainer.registerConfig(ModConfig.Type.COMMON, TemperatureConfig.COMMON_SPEC);
        modContainer.registerConfig(ModConfig.Type.CLIENT, TemperatureConfig.CLIENT_SPEC);
        modEventBus.addListener(TemperatureData::registerPayloads);
        modEventBus.addListener(this::onConfigLoad);
        modEventBus.addListener(this::onConfigReload);
        NeoForge.EVENT_BUS.register(TemperatureEffects.TemperatureEvents.class);
        NeoForge.EVENT_BUS.register(TemperatureEffects.TemperatureCommands.class);
        if (FMLEnvironment.dist.isClient()) {
            TemperatureHud.registerClientHooks(modContainer);
        }
    }

    private void onConfigLoad(ModConfigEvent.Loading event) {
        if (event.getConfig().getSpec() == TemperatureConfig.COMMON_SPEC) {
            TemperatureCatalog.reloadOverrides();
        }
    }

    private void onConfigReload(ModConfigEvent.Reloading event) {
        if (event.getConfig().getSpec() == TemperatureConfig.COMMON_SPEC) {
            TemperatureCatalog.reloadOverrides();
        }
    }

    // ==================== ENUMS & SHARED TYPES ====================

    public enum WhisperMode { ALL, IMPORTANT_ONLY, OFF }
    public enum HudMode { FULL, MINIMAL, HIDDEN }

    public enum HudAnchor {
        HOTBAR_RIGHT,
        HOTBAR_LEFT,
        TOP_LEFT,
        TOP_RIGHT,
        BOTTOM_LEFT,
        BOTTOM_RIGHT
    }

    public enum HudChipStyle {
        SMART,
        ICONS_ONLY,
        FULL_TEXT,
        COMPACT
    }

    public enum BalancePreset {
        COZY(0.75, 0.82, 0.65, 1.25, 20),
        BALANCED(1.00, 1.00, 1.00, 1.00, 15),
        HARSH(1.30, 1.22, 1.35, 0.80, 10);

        public final double speedScale;
        public final double heatCurveScale;
        public final double damageScale;
        public final double comfortScale;
        public final int rampSeconds;

        BalancePreset(double speedScale, double heatCurveScale, double damageScale,
                      double comfortScale, int rampSeconds) {
            this.speedScale = speedScale;
            this.heatCurveScale = heatCurveScale;
            this.damageScale = damageScale;
            this.comfortScale = comfortScale;
            this.rampSeconds = rampSeconds;
        }
    }

    public enum ShelterKind {
        OPEN,
        TREE_SHADE,
        OVERHANG,
        LARGE_HALL,
        CAVE,
        INDOORS
    }

    public enum ItemTempTag {
        NONE,
        WARMING,
        COOLING,
        SPICY,
        ALCOHOL,
        INSULATED,
        HEAT_TRAPPING,
        NETHER_WARD,
        SUN_SHADE,
        POCKET_WARMER,
        COOL_PACK,
        SOUL_COOL,
        DIVING_GEAR,
        FROST_GEAR,
        HEAT_GEAR
    }

    /**
     * Clinically grounded core body temperature stages:
     * - Shivering peaks in SHIVERING/FREEZING, falters in HYPOTHERMIA, STOPS below 31.2C.
     * - Classic Heatstroke (>= 40.8C) exhibits anhidrosis (sweating stops; dry flushed heat).
     */
    public enum TemperatureState {
        CRITICAL_HYPOTHERMIA("critical_hypothermia", Double.NEGATIVE_INFINITY, 29.5, 0xEBFBFF, true),
        SEVERE_HYPOTHERMIA("severe_hypothermia", 29.5, 31.2, 0x7ED4FF, true),
        HYPOTHERMIA("hypothermia", 31.2, 32.8, 0x3A9DFF, false),
        FREEZING("freezing", 32.8, 34.0, 0x2078FF, false),
        SHIVERING("shivering", 34.0, 35.0, 0x2B92F0, false),
        COLD("cold", 35.0, 35.6, 0x1FB0E0, false),
        CHILLY("chilly", 35.6, 36.1, 0x16C4B4, false),
        COOL("cool", 36.1, 36.5, 0x22CF92, false),
        BALANCED("balanced", 36.5, 37.4, 0x32D15A, false),
        WARM("warm", 37.4, 37.8, 0xA8DB3E, false),
        VERY_WARM("very_warm", 37.8, 38.4, 0xF5CE2E, false),
        HOT("hot", 38.4, 39.2, 0xFF9624, false),
        SWEATING("sweating", 39.2, 40.0, 0xFF6B1A, false),
        HEAT_EXHAUSTION("heat_exhaustion", 40.0, 40.8, 0xEB3B2D, false),
        HEATSTROKE("heatstroke", 40.8, 41.6, 0xD91E2A, true),
        CRITICAL_HYPERTHERMIA("critical_hyperthermia", 41.6, Double.POSITIVE_INFINITY, 0xFF3352, true);

        public static final double MIN_DISPLAY_C = 28.5;
        public static final double NEUTRAL_C = 37.0;
        public static final double MAX_DISPLAY_C = 42.4;

        private final String id;
        private final double minInclusive;
        private final double maxExclusive;
        private final int colorRgb;
        private final boolean dangerPulse;

        TemperatureState(String id, double minInclusive, double maxExclusive, int colorRgb, boolean dangerPulse) {
            this.id = id;
            this.minInclusive = minInclusive;
            this.maxExclusive = maxExclusive;
            this.colorRgb = colorRgb;
            this.dangerPulse = dangerPulse;
        }

        public String getId() { return id; }
        public String getTranslationKey() { return "foliostemperature.stage." + id; }
        public String getHudTranslationKey() { return "foliostemperature.hud." + id; }
        public int getColorRgb() { return colorRgb; }
        public boolean isDangerPulse() { return dangerPulse; }
        public boolean isComfortable() { return this == COOL || this == BALANCED || this == WARM; }
        public boolean isColdStress() { return ordinal() <= SHIVERING.ordinal(); }
        public boolean isHeatStress() { return ordinal() >= SWEATING.ordinal(); }

        /** Real hypothermia stops active shivering below ~31.2C core temperature. */
        public boolean isActivelyShivering() {
            return this == SHIVERING || this == FREEZING || this == HYPOTHERMIA;
        }

        /** Classic dry heatstroke stops sweating (>= 40.8C). */
        public boolean isAnhidrotic() {
            return this == HEATSTROKE || this == CRITICAL_HYPERTHERMIA;
        }

        public static TemperatureState fromCelsius(double c) {
            if (!Double.isFinite(c)) return BALANCED;
            for (TemperatureState s : values()) {
                if (c >= s.minInclusive && c < s.maxExclusive) return s;
            }
            return c < NEUTRAL_C ? CRITICAL_HYPOTHERMIA : CRITICAL_HYPERTHERMIA;
        }

        public static double toFahrenheit(double c) {
            return c * 1.8 + 32.0;
        }

        public static int lerpRgb(int c1, int c2, double t) {
            double f = Mth.clamp(t, 0.0, 1.0);
            int r = (int) Math.round(((c1 >> 16) & 0xFF) + (((c2 >> 16) & 0xFF) - ((c1 >> 16) & 0xFF)) * f);
            int g = (int) Math.round(((c1 >> 8) & 0xFF) + (((c2 >> 8) & 0xFF) - ((c1 >> 8) & 0xFF)) * f);
            int b = (int) Math.round((c1 & 0xFF) + ((c2 & 0xFF) - (c1 & 0xFF)) * f);
            return (r << 16) | (g << 8) | b;
        }
    }

    public static ItemTempTag classifyItemTag(ItemStack stack) {
        return TemperatureCatalog.classifyItemTag(stack);
    }

    // ==================== CONFIG ====================

    public static final class TemperatureConfig {
        public static final ModConfigSpec COMMON_SPEC;
        public static final Common COMMON;
        public static final ModConfigSpec CLIENT_SPEC;
        public static final Client CLIENT;

        static {
            ModConfigSpec.Builder cb = new ModConfigSpec.Builder();
            COMMON = new Common(cb);
            COMMON_SPEC = cb.build();
            ModConfigSpec.Builder cl = new ModConfigSpec.Builder();
            CLIENT = new Client(cl);
            CLIENT_SPEC = cl.build();
        }

        public static final class Common {
            public final ModConfigSpec.BooleanValue enableMod;
            public final ModConfigSpec.EnumValue<BalancePreset> balancePreset;
            public final ModConfigSpec.IntValue gracePeriodSeconds;
            public final ModConfigSpec.IntValue corpseRunGraceSeconds;
            public final ModConfigSpec.DoubleValue tempChangeSpeedMultiplier;

            public final ModConfigSpec.DoubleValue seasonStrength;
            public final ModConfigSpec.DoubleValue shelterStrength;
            public final ModConfigSpec.DoubleValue wetnessStrength;
            public final ModConfigSpec.DoubleValue blockHeatStrength;
            public final ModConfigSpec.DoubleValue roomHeatStrength;
            public final ModConfigSpec.DoubleValue heatCurveStrength;
            public final ModConfigSpec.BooleanValue enableWallOcclusion;
            public final ModConfigSpec.BooleanValue enableFloorConduction;
            public final ModConfigSpec.BooleanValue enableThermalLag;
            public final ModConfigSpec.BooleanValue enableStackEffect;
            public final ModConfigSpec.BooleanValue enableFrostHollows;
            public final ModConfigSpec.BooleanValue enableWeatherFronts;
            public final ModConfigSpec.BooleanValue enableSauna;

            public final ModConfigSpec.BooleanValue enableArmorInsulation;
            public final ModConfigSpec.BooleanValue enableMetalSunHeat;
            public final ModConfigSpec.BooleanValue enableDyedAlbedo;
            public final ModConfigSpec.BooleanValue enableEnchantmentSynergy;
            public final ModConfigSpec.BooleanValue enableAcclimatization;
            public final ModConfigSpec.DoubleValue acclimationSpeedMultiplier;
            public final ModConfigSpec.BooleanValue enableThermalShock;

            public final ModConfigSpec.BooleanValue enablePunishments;
            public final ModConfigSpec.BooleanValue enableAdrenaline;
            public final ModConfigSpec.BooleanValue enableExertionHeat;
            public final ModConfigSpec.BooleanValue enableComfortRewards;
            public final ModConfigSpec.BooleanValue enableComfortRested;
            public final ModConfigSpec.BooleanValue enableComfortStreaks;
            public final ModConfigSpec.BooleanValue enableStuffyPenalties;
            public final ModConfigSpec.BooleanValue enableAlcoholEffects;
            public final ModConfigSpec.BooleanValue enableFunGimmicks;
            public final ModConfigSpec.BooleanValue enableHeatstrokeNausea;
            public final ModConfigSpec.BooleanValue enablePeriodicDamage;
            public final ModConfigSpec.DoubleValue damageAmount;
            public final ModConfigSpec.IntValue damageIntervalTicks;

            public final ModConfigSpec.BooleanValue enableParticles;
            public final ModConfigSpec.BooleanValue enableDangerSound;
            public final ModConfigSpec.BooleanValue enableDangerToast;
            public final ModConfigSpec.BooleanValue enableFlavorAlerts;
            public final ModConfigSpec.BooleanValue enableFirstTimeTips;
            public final ModConfigSpec.BooleanValue enableDeathTips;

            public final ModConfigSpec.BooleanValue enableSereneSeasonsCompat;
            public final ModConfigSpec.BooleanValue enableThirstCompat;
            public final ModConfigSpec.BooleanValue enableCreateCompat;
            public final ModConfigSpec.BooleanValue enableCuriosCompat;

            public final ModConfigSpec.ConfigValue<List<? extends String>> extraHeatBlocks;
            public final ModConfigSpec.ConfigValue<List<? extends String>> extraMildHeatBlocks;
            public final ModConfigSpec.ConfigValue<List<? extends String>> extraColdBlocks;
            public final ModConfigSpec.ConfigValue<List<? extends String>> extraWarmingItems;
            public final ModConfigSpec.ConfigValue<List<? extends String>> extraCoolingItems;
            public final ModConfigSpec.ConfigValue<List<? extends String>> extraSpicyItems;
            public final ModConfigSpec.ConfigValue<List<? extends String>> extraAlcoholItems;

            Common(ModConfigSpec.Builder b) {
                b.push("general");
                enableMod = b.comment("Master toggle for Folio's Temperature.").define("enableMod", true);
                balancePreset = b.comment("Global difficulty preset: COZY, BALANCED, or HARSH.")
                        .defineEnum("balancePreset", BalancePreset.BALANCED);
                gracePeriodSeconds = b.comment("Grace seconds on first join (clears immediately on lava/fire/powder snow).")
                        .defineInRange("gracePeriodSeconds", 20, 0, 300);
                corpseRunGraceSeconds = b.comment("Grace seconds on death respawn (Corpse run buffer; clears on direct hazard).")
                        .defineInRange("corpseRunGraceSeconds", 20, 0, 300);
                tempChangeSpeedMultiplier = b.comment("Global multiplier for thermal shift speed.")
                        .defineInRange("tempChangeSpeedMultiplier", 1.0, 0.1, 5.0);
                b.pop();

                b.push("environment");
                seasonStrength = b.comment("Multiplier for Serene Seasons impact.").defineInRange("seasonStrength", 1.0, 0.0, 3.0);
                shelterStrength = b.comment("Multiplier for shelter and trapped room air insulation.").defineInRange("shelterStrength", 1.0, 0.0, 2.0);
                wetnessStrength = b.comment("Multiplier for rain/water and evaporative wind chill.").defineInRange("wetnessStrength", 1.0, 0.0, 2.0);
                blockHeatStrength = b.comment("Multiplier for radiant heat/cold from fires, soul flames, stoves, furnaces, lava, Create fans/burners, and ice.")
                        .defineInRange("blockHeatStrength", 1.0, 0.0, 3.0);
                roomHeatStrength = b.comment("Multiplier for convective indoor room wattage buildup and trapped stuffiness heat.")
                        .defineInRange("roomHeatStrength", 1.0, 0.0, 3.0);
                heatCurveStrength = b.comment("Multiplier for heat stress above the 25C comfort threshold.")
                        .defineInRange("heatCurveStrength", 1.0, 0.5, 2.0);
                enableWallOcclusion = b.comment("Solid walls attenuate radiant heat/cold smoothly (slabs/stairs partially pass).")
                        .define("enableWallOcclusion", true);
                enableFloorConduction = b.comment("Ice/stone/metal/mud floors conduct cold or desert heat; wool/wood/hay/straw rugs/bison_fur insulate.")
                        .define("enableFloorConduction", true);
                enableThermalLag = b.comment("Thick stone/brick/terracotta rooms buffer daytime heat and release warmth gently at night.")
                        .define("enableThermalLag", true);
                enableStackEffect = b.comment("Warm air rises inside rooms; high roof vents dump excess heat faster than low doors.")
                        .define("enableStackEffect", true);
                enableFrostHollows = b.comment("Calm deep terrain depressions trap denser cold air on clear nights.")
                        .define("enableFrostHollows", true);
                enableWeatherFronts = b.comment("Gentle world-seed multi-day weather fronts (+/-3C heatwaves and cold snaps).")
                        .define("enableWeatherFronts", true);
                enableSauna = b.comment("Enclosed rooms with water/cauldron + heat or heating cask act as Steam Saunas (no smoke stuffiness).")
                        .define("enableSauna", true);
                b.pop();

                b.push("adaptation");
                enableArmorInsulation = b.comment("Leather/fur insulates cold & powder snow; Netherite resists Nether heat; Create diving & Alex's Mobs gear synergies.")
                        .define("enableArmorInsulation", true);
                enableMetalSunHeat = b.comment("Iron/Gold/Chain/Netherite/Copper diving armor traps extra heat in blazing midday sun (Diamond & Cardboard excluded).")
                        .define("enableMetalSunHeat", true);
                enableDyedAlbedo = b.comment("White dyed leather reflects slight desert sun glare; black absorbs slightly more sun warmth.")
                        .define("enableDyedAlbedo", true);
                enableEnchantmentSynergy = b.comment("Fire Protection cools heat/Nether stress; Frost Walker softens ice/snow floors; Respiration cushions deep dives & peaks.")
                        .define("enableEnchantmentSynergy", true);
                enableAcclimatization = b.comment("Gradually adapt tolerance to cold or hot climates over days of exposure.")
                        .define("enableAcclimatization", true);
                acclimationSpeedMultiplier = b.comment("Speed multiplier for acclimatization adaptation.")
                        .defineInRange("acclimationSpeedMultiplier", 1.0, 0.0, 5.0);
                enableThermalShock = b.comment("Sudden extreme dimension jumps or icy plunges trigger brief thermal shock.")
                        .define("enableThermalShock", true);
                b.pop();

                b.push("gameplay");
                enablePunishments = b.comment("Enable 3-stage soft escalation friction and natural regen slowdown.").define("enablePunishments", true);
                enableAdrenaline = b.comment("Active mob/player combat grants brief Adrenaline that suppresses mild cold stiff fingers.")
                        .define("enableAdrenaline", true);
                enableExertionHeat = b.comment("Sprinting, mining, combat swings, and Dolphin's Grace add mild metabolic warmth.")
                        .define("enableExertionHeat", true);
                enableComfortRewards = b.comment("Enable Hearth, Rainy/Snowy/Storm Hearth, Home Hearth, Hot Springs, Fresh Air, Second Wind, and Refreshed bonuses.")
                        .define("enableComfortRewards", true);
                enableComfortRested = b.comment("Enable Valheim-style 11-category home Comfort charging a portable Rested buff (3-12+ min).")
                        .define("enableComfortRested", true);
                enableComfortStreaks = b.comment("Staying Balanced steadily for 60s+ grants Thriving hunger grace.")
                        .define("enableComfortStreaks", true);
                enableStuffyPenalties = b.comment("Small (<160 vol) unvented stuffy rooms trap extra heat and pause Hearth regen until vented.")
                        .define("enableStuffyPenalties", true);
                enableAlcoholEffects = b.comment("Alcohol creates brief false warmth while increasing cold heat loss.")
                        .define("enableAlcoholEffects", true);
                enableFunGimmicks = b.comment("Enable shake-off water, cauldron dips, warming hands, marshmallows, Wind Charge cool, Snow Golem AC, wet sponge, and snowballs.")
                        .define("enableFunGimmicks", true);
                enableHeatstrokeNausea = b.comment("Enable mild nausea wobble during Heatstroke (off by default).")
                        .define("enableHeatstrokeNausea", false);
                enablePeriodicDamage = b.comment("Enable periodic damage at Critical Cold or Critical Heat.")
                        .define("enablePeriodicDamage", true);
                damageAmount = b.comment("Damage per pulse in HP (2.0 = 1 heart).").defineInRange("damageAmount", 1.5, 0.5, 10.0);
                damageIntervalTicks = b.comment("Ticks between damage pulses (20 = 1s).").defineInRange("damageIntervalTicks", 80, 20, 600);
                b.pop();

                b.push("feedback");
                enableParticles = b.comment("Show breath vapor, drying steam, droplets, smoke, ice sparks, and sweat.").define("enableParticles", true);
                enableDangerSound = b.comment("Play quiet event-edge sound cues for danger, fire warmth, Rested, sauna, and splashes.").define("enableDangerSound", true);
                enableDangerToast = b.comment("Show critical danger warning whisper.").define("enableDangerToast", true);
                enableFlavorAlerts = b.comment("Show short ambient whispers above the HUD.").define("enableFlavorAlerts", true);
                enableFirstTimeTips = b.comment("Show one-time actionable survival tips on first cold/heat stress and first deep dive.")
                        .define("enableFirstTimeTips", true);
                enableDeathTips = b.comment("Show one helpful tip after dying to hypothermia or hyperthermia.")
                        .define("enableDeathTips", true);
                b.pop();

                b.push("compatibility");
                enableSereneSeasonsCompat = b.comment("Soft compatibility with Serene Seasons / Plus.").define("enableSereneSeasonsCompat", true);
                enableThirstCompat = b.comment("Soft compatibility with Thirst Was Taken.").define("enableThirstCompat", true);
                enableCreateCompat = b.comment("Soft compatibility with Create Blaze Burners, Steam Engines, Diving Suits, Cardboard, and blowing Encased Fans.")
                        .define("enableCreateCompat", true);
                enableCuriosCompat = b.comment("Soft compatibility with Curios API (tiered belt-mounted lanterns; Soul cools, regular warms).")
                        .define("enableCuriosCompat", true);
                b.pop();

                b.push("overrides");
                extraHeatBlocks = b.comment("Extra strong heat block IDs, e.g. [\"somemod:brazier\"].")
                        .defineListAllowEmpty("extraHeatBlocks", Collections::emptyList, o -> o instanceof String);
                extraMildHeatBlocks = b.comment("Extra mild heat block IDs (torches/radiators), e.g. [\"somemod:oil_lamp\"].")
                        .defineListAllowEmpty("extraMildHeatBlocks", Collections::emptyList, o -> o instanceof String);
                extraColdBlocks = b.comment("Extra cold block IDs, e.g. [\"somemod:cryo_block\"].")
                        .defineListAllowEmpty("extraColdBlocks", Collections::emptyList, o -> o instanceof String);
                extraWarmingItems = b.comment("Extra warming edible/drinkable item IDs.")
                        .defineListAllowEmpty("extraWarmingItems", Collections::emptyList, o -> o instanceof String);
                extraCoolingItems = b.comment("Extra cooling edible/drinkable item IDs.")
                        .defineListAllowEmpty("extraCoolingItems", Collections::emptyList, o -> o instanceof String);
                extraSpicyItems = b.comment("Extra spicy edible/drinkable item IDs (2-stage warm then sweat).")
                        .defineListAllowEmpty("extraSpicyItems", Collections::emptyList, o -> o instanceof String);
                extraAlcoholItems = b.comment("Extra alcohol drink item IDs.")
                        .defineListAllowEmpty("extraAlcoholItems", Collections::emptyList, o -> o instanceof String);
                b.pop();
            }
        }

        public static final class Client {
            public final ModConfigSpec.BooleanValue hudEnabled;
            public final ModConfigSpec.EnumValue<HudMode> hudMode;
            public final ModConfigSpec.EnumValue<HudAnchor> hudAnchor;
            public final ModConfigSpec.EnumValue<HudChipStyle> hudChipStyle;
            public final ModConfigSpec.EnumValue<WhisperMode> whisperMode;
            public final ModConfigSpec.BooleanValue enableEasterEggs;
            public final ModConfigSpec.BooleanValue enableHudHoverTooltips;
            public final ModConfigSpec.IntValue hudXOffset;
            public final ModConfigSpec.IntValue hudYOffset;
            public final ModConfigSpec.BooleanValue showCelsius;
            public final ModConfigSpec.BooleanValue showFahrenheit;
            public final ModConfigSpec.BooleanValue alwaysShowStageName;
            public final ModConfigSpec.BooleanValue showScenarioTag;
            public final ModConfigSpec.BooleanValue showBuffBadges;
            public final ModConfigSpec.BooleanValue showTrendArrow;
            public final ModConfigSpec.BooleanValue showTargetPip;
            public final ModConfigSpec.BooleanValue fadeWhenBalanced;
            public final ModConfigSpec.BooleanValue enableAvatarExpressions;
            public final ModConfigSpec.BooleanValue enableExtremeHudBlink;
            public final ModConfigSpec.BooleanValue enableWetnessChip;
            public final ModConfigSpec.BooleanValue enableExactDrainMetrics;
            public final ModConfigSpec.BooleanValue enableItemTooltips;

            Client(ModConfigSpec.Builder b) {
                b.push("hud");
                hudEnabled = b.comment("Render the temperature HUD.").define("hudEnabled", true);
                hudMode = b.comment("HUD density: FULL, MINIMAL (avatar+bars+temp), or HIDDEN.")
                        .defineEnum("hudMode", HudMode.FULL);
                hudAnchor = b.comment("Screen anchor position for the HUD (helps avoid hotbar-right mod conflicts).")
                        .defineEnum("hudAnchor", HudAnchor.HOTBAR_RIGHT);
                hudChipStyle = b.comment("Status chip layout: SMART (top chips + compact icon pills), ICONS_ONLY, FULL_TEXT, or COMPACT (+N).")
                        .defineEnum("hudChipStyle", HudChipStyle.SMART);
                whisperMode = b.comment("Whisper verbosity: ALL, IMPORTANT_ONLY, or OFF.")
                        .defineEnum("whisperMode", WhisperMode.ALL);
                enableEasterEggs = b.comment("Allow rare movie/game/anime/meme whisper easter eggs (never replaces critical danger alerts).")
                        .define("enableEasterEggs", true);
                enableHudHoverTooltips = b.comment("Show detailed chip/bar tooltips when hovering the HUD while Chat is open.")
                        .define("enableHudHoverTooltips", true);
                hudXOffset = b.comment("Horizontal pixel offset from anchor.").defineInRange("hudXOffset", 0, -500, 500);
                hudYOffset = b.comment("Vertical pixel offset from anchor.").defineInRange("hudYOffset", 0, -500, 500);
                showCelsius = b.comment("Show temperature readout beside the bars.").define("showCelsius", true);
                showFahrenheit = b.comment("Display temperature readout in Fahrenheit instead of Celsius (server physics remains Celsius).")
                        .define("showFahrenheit", false);
                alwaysShowStageName = b.comment("Always show the stage name instead of the live scenario.").define("alwaysShowStageName", false);
                showScenarioTag = b.comment("Show live scenario tag beneath the temperature readout.").define("showScenarioTag", true);
                showBuffBadges = b.comment("Show compact silhouette status chips above the HUD.").define("showBuffBadges", true);
                showTrendArrow = b.comment("Show direction arrow beside readout when shifting noticeably (>= 0.025C/s).").define("showTrendArrow", true);
                showTargetPip = b.comment("Show target drift tick inside the active bar.").define("showTargetPip", true);
                fadeWhenBalanced = b.comment("Slightly soften HUD opacity when Balanced and steady.").define("fadeWhenBalanced", false);
                enableAvatarExpressions = b.comment("Show frost, sweat/anhidrosis, breath, flame, steam, bubbles, wind streaks, and glow cues on the Avatar.")
                        .define("enableAvatarExpressions", true);
                enableExtremeHudBlink = b.comment("Blink HUD frame and warning icon in extreme cold/heat (no fullscreen vignette).")
                        .define("enableExtremeHudBlink", true);
                enableWetnessChip = b.comment("Show wetness percentage while damp outside water.").define("enableWetnessChip", true);
                enableExactDrainMetrics = b.comment("Show exact hunger drain interval (adjusted for cold adaptation) on chips.").define("enableExactDrainMetrics", true);
                enableItemTooltips = b.comment("Show thermal tags on warming/cooling/spicy/insulated/diving/soul items.").define("enableItemTooltips", true);
                b.pop();
            }
        }
    }
}
