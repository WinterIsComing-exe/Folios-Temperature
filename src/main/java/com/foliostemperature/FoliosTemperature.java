package com.foliostemperature;

import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BiomeTags;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.TagKey;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.projectile.Snowball;
import net.minecraft.world.entity.projectile.ThrownPotion;
import net.minecraft.world.entity.vehicle.Boat;
import net.minecraft.world.food.FoodData;
import net.minecraft.world.item.ArmorItem;
import net.minecraft.world.item.ArmorMaterials;
import net.minecraft.world.item.BannerItem;
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.DyeItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.PotionItem;
import net.minecraft.world.item.UseAnim;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BrewingStandBlock;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.LayeredCauldronBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.attachment.AttachmentType;
import net.neoforged.neoforge.common.ModConfigSpec;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.entity.ProjectileImpactEvent;
import net.neoforged.neoforge.event.entity.living.LivingDeathEvent;
import net.neoforged.neoforge.event.entity.living.LivingEntityUseItemEvent;
import net.neoforged.neoforge.event.entity.living.LivingHealEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.entity.player.PlayerWakeUpEvent;
import net.neoforged.neoforge.event.tick.PlayerTickEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;
import net.neoforged.neoforge.registries.DeferredRegister;
import net.neoforged.neoforge.registries.NeoForgeRegistries;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

@Mod(FoliosTemperature.MODID)
public class FoliosTemperature {
    public static final String MODID = "foliostemperature";
    public static final Logger LOGGER = LoggerFactory.getLogger("FoliosTemperature");

    public static final ResourceLocation REFRESHED_SPEED_ID =
            ResourceLocation.fromNamespaceAndPath(MODID, "refreshed_speed");

    public FoliosTemperature(IEventBus modEventBus, ModContainer modContainer) {
        TemperatureData.ATTACHMENT_TYPES.register(modEventBus);
        modContainer.registerConfig(ModConfig.Type.COMMON, TemperatureConfig.COMMON_SPEC);
        modContainer.registerConfig(ModConfig.Type.CLIENT, TemperatureConfig.CLIENT_SPEC);
        modEventBus.addListener(TemperatureData::registerPayloads);
        NeoForge.EVENT_BUS.register(TemperatureEvents.class);
        NeoForge.EVENT_BUS.register(TemperatureCommands.class);
        if (FMLEnvironment.dist.isClient()) {
            TemperatureHud.registerClientHooks(modContainer);
        }
        TemperatureCompat.init();
    }

    // ==================== 1. CONFIG ====================
    public enum WhisperMode { ALL, IMPORTANT_ONLY, OFF }
    public enum HudMode { FULL, MINIMAL, HIDDEN }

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
            public final ModConfigSpec.IntValue gracePeriodSeconds;
            public final ModConfigSpec.IntValue corpseRunGraceSeconds;
            public final ModConfigSpec.DoubleValue tempChangeSpeedMultiplier;

            public final ModConfigSpec.DoubleValue seasonStrength;
            public final ModConfigSpec.DoubleValue shelterStrength;
            public final ModConfigSpec.DoubleValue wetnessStrength;
            public final ModConfigSpec.DoubleValue blockHeatStrength;
            public final ModConfigSpec.BooleanValue enableWallOcclusion;

            public final ModConfigSpec.BooleanValue enableArmorInsulation;
            public final ModConfigSpec.BooleanValue enableMetalSunHeat;
            public final ModConfigSpec.BooleanValue enableEnchantmentSynergy;
            public final ModConfigSpec.BooleanValue enableAcclimatization;
            public final ModConfigSpec.DoubleValue acclimationSpeedMultiplier;
            public final ModConfigSpec.BooleanValue enableThermalShock;

            public final ModConfigSpec.BooleanValue enablePunishments;
            public final ModConfigSpec.BooleanValue enableComfortRewards;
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
            public final ModConfigSpec.BooleanValue enableDeathTips;

            public final ModConfigSpec.BooleanValue enableSereneSeasonsCompat;
            public final ModConfigSpec.BooleanValue enableThirstCompat;
            public final ModConfigSpec.BooleanValue enableCreateCompat;
            public final ModConfigSpec.BooleanValue enableCuriosCompat;

            Common(ModConfigSpec.Builder b) {
                b.push("general");
                enableMod = b.comment("Master toggle for Folio's Temperature.").define("enableMod", true);
                gracePeriodSeconds = b.comment("Grace seconds on first join.")
                        .defineInRange("gracePeriodSeconds", 30, 0, 300);
                corpseRunGraceSeconds = b.comment("Grace seconds on real death respawn (supports Corpse mod runs).")
                        .defineInRange("corpseRunGraceSeconds", 60, 0, 300);
                tempChangeSpeedMultiplier = b.comment("Global multiplier for thermal shift speed.")
                        .defineInRange("tempChangeSpeedMultiplier", 1.0, 0.1, 5.0);
                b.pop();

                b.push("environment");
                seasonStrength = b.comment("Multiplier for Serene Seasons impact.").defineInRange("seasonStrength", 1.0, 0.0, 3.0);
                shelterStrength = b.comment("Multiplier for shelter and trapped room air insulation.").defineInRange("shelterStrength", 1.0, 0.0, 2.0);
                wetnessStrength = b.comment("Multiplier for rain/water and evaporative wind chill.").defineInRange("wetnessStrength", 1.0, 0.0, 2.0);
                blockHeatStrength = b.comment("Multiplier for campfires, stoves, furnaces, lava, Create fans/burners, and ice.").defineInRange("blockHeatStrength", 1.0, 0.0, 3.0);
                enableWallOcclusion = b.comment("Solid walls attenuate radiant heat/cold from nearby blocks.").define("enableWallOcclusion", true);
                b.pop();

                b.push("adaptation");
                enableArmorInsulation = b.comment("Leather/fur insulates cold & blocks powder snow; Netherite resists Nether heat; Alex's Mobs biome gear synergies.").define("enableArmorInsulation", true);
                enableMetalSunHeat = b.comment("Iron/Gold/Netherite armor traps slight extra heat only in open blazing midday sun (Diamond excluded).").define("enableMetalSunHeat", true);
                enableEnchantmentSynergy = b.comment("Fire Protection cools ambient heat/Nether stress; Frost Walker softens ice chill; Respiration softens high-peak air.").define("enableEnchantmentSynergy", true);
                enableAcclimatization = b.comment("Gradually adapt tolerance to snow/winter or desert/summer over days of real exposure.").define("enableAcclimatization", true);
                acclimationSpeedMultiplier = b.comment("Speed multiplier for acclimatization adaptation.")
                        .defineInRange("acclimationSpeedMultiplier", 1.0, 0.0, 5.0);
                enableThermalShock = b.comment("Sudden extreme dimension jumps or icy-water plunges trigger brief thermal shock.").define("enableThermalShock", true);
                b.pop();

                b.push("gameplay");
                enablePunishments = b.comment("Enable graduated thermal effects and collapse regen slowdown.").define("enablePunishments", true);
                enableComfortRewards = b.comment("Enable Hearth, Rainy/Snowy Hearth, Home Hearth, Hot Springs, Fresh Air, and Refreshed bonuses.").define("enableComfortRewards", true);
                enableComfortStreaks = b.comment("Staying Balanced steadily for 60s+ grants Thriving hunger grace.").define("enableComfortStreaks", true);
                enableStuffyPenalties = b.comment("Very stuffy unvented rooms pause Hearth regen until vented by a chimney, trapdoor, or suction fan.").define("enableStuffyPenalties", true);
                enableAlcoholEffects = b.comment("Alcohol creates brief false warmth while increasing cold heat loss.").define("enableAlcoholEffects", true);
                enableFunGimmicks = b.comment("Enable shake-off water, cauldron rinse, warming hands, bed warmth, spicy food, shared fire, hot springs, and snowball cooling.").define("enableFunGimmicks", true);
                enableHeatstrokeNausea = b.comment("Enable mild nausea wobble during Heatstroke (off by default).").define("enableHeatstrokeNausea", false);
                enablePeriodicDamage = b.comment("Enable periodic damage at Critical Cold or Critical Heat.").define("enablePeriodicDamage", true);
                damageAmount = b.comment("Damage per pulse in HP (2.0 = 1 heart).").defineInRange("damageAmount", 1.5, 0.5, 10.0);
                damageIntervalTicks = b.comment("Ticks between damage pulses (20 = 1s).").defineInRange("damageIntervalTicks", 80, 20, 600);
                b.pop();

                b.push("feedback");
                enableParticles = b.comment("Show breath vapor, drying steam, droplets, smoke, and sweat.").define("enableParticles", true);
                enableDangerSound = b.comment("Play quiet sound cues for danger, fire warmth, and splashes.").define("enableDangerSound", true);
                enableDangerToast = b.comment("Show critical danger warning whisper.").define("enableDangerToast", true);
                enableFlavorAlerts = b.comment("Show scenario whispers above the HUD.").define("enableFlavorAlerts", true);
                enableDeathTips = b.comment("Show one helpful tip after dying to hypothermia or heatstroke.").define("enableDeathTips", true);
                b.pop();

                b.push("compatibility");
                enableSereneSeasonsCompat = b.comment("Soft compatibility with Serene Seasons / Plus.").define("enableSereneSeasonsCompat", true);
                enableThirstCompat = b.comment("Soft compatibility with Thirst Was Taken.").define("enableThirstCompat", true);
                enableCreateCompat = b.comment("Soft compatibility with Create Blaze Burners and Encased Fans (blowing + suction venting).").define("enableCreateCompat", true);
                enableCuriosCompat = b.comment("Soft compatibility with Curios API (tiered belt-mounted Traveler's Lantern warmth).").define("enableCuriosCompat", true);
                b.pop();
            }
        }

        public static final class Client {
            public final ModConfigSpec.BooleanValue hudEnabled;
            public final ModConfigSpec.EnumValue<HudMode> hudMode;
            public final ModConfigSpec.EnumValue<WhisperMode> whisperMode;
            public final ModConfigSpec.IntValue hudXOffset;
            public final ModConfigSpec.IntValue hudYOffset;
            public final ModConfigSpec.BooleanValue showCelsius;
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
                hudEnabled = b.comment("Render the temperature HUD beside the hotbar.").define("hudEnabled", true);
                hudMode = b.comment("HUD density: FULL, MINIMAL (avatar+bars+C), or HIDDEN.").defineEnum("hudMode", HudMode.FULL);
                whisperMode = b.comment("Whisper verbosity: ALL, IMPORTANT_ONLY, or OFF.").defineEnum("whisperMode", WhisperMode.ALL);
                hudXOffset = b.comment("Horizontal pixel offset from right of hotbar.").defineInRange("hudXOffset", 0, -500, 500);
                hudYOffset = b.comment("Vertical pixel offset.").defineInRange("hudYOffset", 0, -500, 500);
                showCelsius = b.comment("Show Celsius readout beside the bars.").define("showCelsius", true);
                alwaysShowStageName = b.comment("Always show the stage name instead of the live scenario.").define("alwaysShowStageName", false);
                showScenarioTag = b.comment("Show live scenario tag beneath Celsius.").define("showScenarioTag", true);
                showBuffBadges = b.comment("Show compact icon + metric status chips above the HUD.").define("showBuffBadges", true);
                showTrendArrow = b.comment("Show arrow beside Celsius only during significant shifts.").define("showTrendArrow", true);
                showTargetPip = b.comment("Show subtle target drift tick inside the active bar.").define("showTargetPip", true);
                fadeWhenBalanced = b.comment("Slightly soften HUD opacity when comfortably Balanced and steady.").define("fadeWhenBalanced", false);
                enableAvatarExpressions = b.comment("Show frost, sweat, breath, flame, steam, rain, and sparkle cues on the Avatar.").define("enableAvatarExpressions", true);
                enableExtremeHudBlink = b.comment("Blink the HUD frame and warning dot in extreme cold/heat (replaces fullscreen vignette).").define("enableExtremeHudBlink", true);
                enableWetnessChip = b.comment("Show wetness percentage chip while damp outside water.").define("enableWetnessChip", true);
                enableExactDrainMetrics = b.comment("Show exact hunger drain interval (adjusted for cold adaptation) on chips.").define("enableExactDrainMetrics", true);
                enableItemTooltips = b.comment("Show short thermal tags on warming/cooling/spicy/insulated items.").define("enableItemTooltips", true);
                b.pop();
            }
        }
    }

    // ==================== 2. STAGES & GRADIENT ====================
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
        public static final double MAX_DISPLAY_C = 42.2;

        private final String id;
        private final double minInclusive, maxExclusive;
        private final int colorRgb;
        private final boolean dangerPulse;

        TemperatureState(String id, double minInclusive, double maxExclusive, int colorRgb, boolean dangerPulse) {
            this.id = id;
            this.minInclusive = minInclusive;
            this.maxExclusive = maxExclusive;
            this.colorRgb = colorRgb;
            this.dangerPulse = dangerPulse;
        }

        public String getTranslationKey() { return "foliostemperature.stage." + id; }
        public String getHudTranslationKey() { return "foliostemperature.hud." + id; }
        public int getColorRgb() { return colorRgb; }
        public boolean isDangerPulse() { return dangerPulse; }
        public boolean isComfortable() { return this == COOL || this == BALANCED || this == WARM; }

        public static TemperatureState fromCelsius(double c) {
            if (!Double.isFinite(c)) return BALANCED;
            for (TemperatureState s : values()) {
                if (c >= s.minInclusive && c < s.maxExclusive) return s;
            }
            return c < NEUTRAL_C ? CRITICAL_HYPOTHERMIA : CRITICAL_HYPERTHERMIA;
        }

        public static int lerpRgb(int c1, int c2, double t) {
            double f = Mth.clamp(t, 0.0, 1.0);
            int r = (int) Math.round(((c1 >> 16) & 0xFF) + (((c2 >> 16) & 0xFF) - ((c1 >> 16) & 0xFF)) * f);
            int g = (int) Math.round(((c1 >> 8) & 0xFF) + (((c2 >> 8) & 0xFF) - ((c1 >> 8) & 0xFF)) * f);
            int b = (int) Math.round((c1 & 0xFF) + ((c2 & 0xFF) - (c1 & 0xFF)) * f);
            return (r << 16) | (g << 8) | b;
        }
    }

    public enum ShelterKind {
        OPEN, TREE_SHADE, OVERHANG, CAVE, INDOORS
    }

    // ==================== 3. SHARED ITEM CLASSIFICATION (PHYSICS + TOOLTIPS) ====================
    public enum ItemTempTag {
        NONE, WARMING, COOLING, SPICY, ALCOHOL, INSULATED, HEAT_TRAPPING, NETHER_WARD,
        POCKET_WARMER, COOL_PACK, FROST_GEAR, HEAT_GEAR
    }

    public static ItemTempTag classifyItemTag(ItemStack stack) {
        if (stack.isEmpty()) return ItemTempTag.NONE;
        Item item = stack.getItem();

        if (item == Items.TORCH || item == Items.LANTERN || item == Items.SOUL_LANTERN || item == Items.LAVA_BUCKET) {
            return ItemTempTag.POCKET_WARMER;
        }
        if (item == Items.SNOWBALL || item == Items.ICE || item == Items.PACKED_ICE
                || item == Items.BLUE_ICE || item == Items.POWDER_SNOW_BUCKET) {
            return ItemTempTag.COOL_PACK;
        }

        String id = BuiltInRegistries.ITEM.getKey(item).toString().toLowerCase(Locale.ROOT);
        List<String> t = tokenize(id);

        if (item instanceof ArmorItem armor) {
            if (id.contains("froststalker_helmet")) return ItemTempTag.FROST_GEAR;
            if (id.contains("crocodile_chestplate") || id.contains("roadrunner_boots")) return ItemTempTag.HEAT_GEAR;
            if (armor.getMaterial().is(ArmorMaterials.NETHERITE)) return ItemTempTag.NETHER_WARD;
            if (isInsulatingArmor(armor, t)) return ItemTempTag.INSULATED;
            if (isSunHeatingMetalArmor(armor)) return ItemTempTag.HEAT_TRAPPING;
            return ItemTempTag.NONE;
        }

        // Exclude non-heat light sources like sea_lantern / redstone_torch
        if (!stack.has(DataComponents.FOOD) && hasAnyToken(t, "lantern", "torch")
                && !id.contains("sea_lantern") && !id.contains("redstone_torch") && !id.contains("jack_o_lantern")) {
            return ItemTempTag.POCKET_WARMER;
        }

        if (item instanceof PotionItem) {
            PotionContents contents = stack.get(DataComponents.POTION_CONTENTS);
            if (contents != null) {
                if (contents.is(Potions.FIRE_RESISTANCE) || contents.is(Potions.LONG_FIRE_RESISTANCE)) {
                    return ItemTempTag.NONE;
                }
                if (contents.is(Potions.WATER)) return ItemTempTag.COOLING;
            }
        }

        if (item == Items.MILK_BUCKET) return ItemTempTag.NONE;

        // Strictly gate food/drink classification to actually edible/drinkable items!
        // Prevents seeds, empty tankards, blocks, and Display Delight decor from getting fake food tags.
        UseAnim anim = stack.getUseAnimation();
        boolean edibleOrDrinkable = stack.has(DataComponents.FOOD)
                || anim == UseAnim.EAT || anim == UseAnim.DRINK;
        if (!edibleOrDrinkable) return ItemTempTag.NONE;

        // Order matters: check non-alcoholic icy/hot/spicy explicitly before Brewin' And Chewin' mug catch-all!
        if (isIcyFood(t, id)) return ItemTempTag.COOLING;
        if (isSpicyFood(t)) return ItemTempTag.SPICY;
        if (isHotDrinkOrStew(stack, t)) return ItemTempTag.WARMING;
        if (isAlcoholDrink(t, id)) return ItemTempTag.ALCOHOL;
        if (isColdDrinkOrFruit(stack, t)) return ItemTempTag.COOLING;
        return ItemTempTag.NONE;
    }

    private static boolean isInsulatingArmor(ArmorItem armor, List<String> t) {
        if (armor.getMaterial().is(ArmorMaterials.LEATHER)) return true;
        return hasAnyToken(t, "wool", "fur", "parka", "coat", "scarf", "pelt", "fleece", "knit", "winter", "thermal", "cloak");
    }

    /** True conductive metals that heat up in open blazing midday sun (Diamond intentionally excluded). */
    private static boolean isSunHeatingMetalArmor(ArmorItem armor) {
        return armor.getMaterial().is(ArmorMaterials.IRON)
                || armor.getMaterial().is(ArmorMaterials.GOLD)
                || armor.getMaterial().is(ArmorMaterials.NETHERITE);
    }

    private static boolean isIcyFood(List<String> t, String id) {
        // Fixed operator precedence: root_beer and ginger_beer are NOT ice cream!
        if (hasAdjacentTokens(t, "root", "beer") || hasAdjacentTokens(t, "ginger", "beer")) {
            return false;
        }
        return hasAnyToken(t, "iced", "popsicle", "sorbet", "slush", "slushie", "smoothie",
                "milkshake", "sherbet", "gelato", "snowcone")
                || hasAdjacentTokens(t, "ice", "cream")
                || id.endsWith(":ice");
    }

    private static boolean isAlcoholDrink(List<String> t, String id) {
        if (hasAdjacentTokens(t, "root", "beer") || hasAdjacentTokens(t, "ginger", "beer")) return false;
        if (hasAdjacentTokens(t, "hard", "cider")) return true;
        if (hasAnyToken(t, "vodka", "mead", "rum", "stout", "grog", "whiskey", "brandy",
                "wine", "sake", "suigei", "ale", "liquor", "gin", "beer", "booze",
                "bourbon", "tequila", "absinthe", "moonshine")) {
            return true;
        }
        return hasAdjacentTokens(t, "bloody", "mary")
                || hasAdjacentTokens(t, "pale", "jane")
                || hasAdjacentTokens(t, "dread", "nog")
                || hasAdjacentTokens(t, "withering", "dross")
                || (id.contains("brewinandchewin") && hasAnyToken(t, "tankard", "mug"));
    }

    private static boolean isSpicyFood(List<String> t) {
        return hasAnyToken(t, "chili", "chilli", "curry", "spicy", "jalapeno", "habanero",
                "salsa", "wasabi", "sriracha", "tabasco", "cayenne", "kimchi", "fiery", "inferno")
                || (hasAnyToken(t, "pepper") && !hasAnyToken(t, "bell"))
                || hasAdjacentTokens(t, "hot", "sauce");
    }

    private static boolean isHotDrinkOrStew(ItemStack stack, List<String> t) {
        if (hasAnyToken(t, "tea", "cocoa", "coffee", "espresso", "latte", "matcha", "chai", "mocha", "broth", "tisane")) {
            return true;
        }
        if (hasAdjacentTokens(t, "hot", "chocolate") || hasAdjacentTokens(t, "builders", "tea")
                || hasAdjacentTokens(t, "fiery", "fondue")) {
            return true;
        }
        return stack.is(TemperatureCalculator.WARMING_FOODS)
                || stack.is(Items.MUSHROOM_STEW) || stack.is(Items.RABBIT_STEW)
                || stack.is(Items.BEETROOT_SOUP) || stack.is(Items.SUSPICIOUS_STEW)
                || hasAnyToken(t, "soup", "stew", "ramen", "porridge", "oatmeal", "noodle", "noodles",
                "pho", "udon", "goulash", "chowder", "bisque", "dumpling", "dumplings", "congee", "fondue", "miso");
    }

    private static boolean isColdDrinkOrFruit(ItemStack stack, List<String> t) {
        if (hasAdjacentTokens(t, "hard", "cider")) return false;
        return stack.is(TemperatureCalculator.COOLING_FOODS)
                || stack.is(Items.MELON_SLICE)
                || hasAnyToken(t, "juice", "water", "lemonade", "soda", "cola", "cider", "squash",
                "tonic", "kombucha", "grenadine", "melon", "coconut");
    }

    // ==================== 4. PLAYER DATA, DFU-SAFE CODEC & NETWORK ====================
    public static final class TemperatureData {
        public static final DeferredRegister<AttachmentType<?>> ATTACHMENT_TYPES =
                DeferredRegister.create(NeoForgeRegistries.ATTACHMENT_TYPES, MODID);

        /** Reliable server-side map so death tips survive .copyOnDeath() Codec serialization. */
        public static final Map<UUID, Integer> PENDING_DEATH_TIPS = new ConcurrentHashMap<>();

        public static final Supplier<AttachmentType<PlayerTempData>> PLAYER_TEMP =
                ATTACHMENT_TYPES.register("player_temp",
                        () -> AttachmentType.builder(PlayerTempData::new)
                                .serialize(PlayerTempData.CODEC)
                                .copyOnDeath()
                                .build());

        public static PlayerTempData get(ServerPlayer player) { return player.getData(PLAYER_TEMP); }

        public static void syncToClient(ServerPlayer player, PlayerTempData data) {
            data.lastSyncTick = player.tickCount;
            data.lastSyncedTemp = data.bodyTemp;
            data.lastSyncedScenario = data.scenarioTag;
            data.lastSyncedEffect = data.effectHintKey;
            data.lastSyncedEnvBadge = data.envBadgeId;
            data.lastSyncedComfort = data.comfortTicks > 0 ? data.comfortType : 0;
            data.lastSyncedFoodKind = data.foodBuffTicks > 0 ? data.foodBuffKind : 0;
            data.lastSyncedAcclim = data.acclimation;
            data.lastSyncedShock = data.shockTicks > 0 ? data.shockSign : 0;
            data.lastSyncedArmorStatus = data.armorStatus;
            data.lastSyncedFreshAir = data.freshAirTicks > 0;
            data.lastSyncedAlcohol = data.alcoholTicks > 0;
            data.lastSyncedRain = data.cachedInRain;
            data.lastSyncedSnow = data.cachedInSnow;
            data.lastSyncedStreak = data.comfortStreakActive;
            data.lastSyncedBurning = data.cachedBurningNow;
            data.lastSyncedHotSpring = data.cachedInHotSpring;
            data.lastSyncedInSwim = data.cachedInSwim;
            data.lastSyncedHomeHearth = data.cachedHomeHearth;
            data.lastSyncedHuddle = data.cachedHuddleActive;
            data.lastSyncedSuctionVent = data.cachedFanSuctionVent;

            boolean enabled = TemperatureConfig.COMMON.enableMod.get();
            int stuffyPct = Mth.clamp((int) Math.round(data.indoorHeatBuildup * 100.0), 0, 100);
            boolean fireRes = player.hasEffect(MobEffects.FIRE_RESISTANCE);
            boolean conduit = player.hasEffect(MobEffects.CONDUIT_POWER);
            double coldDrainFactor = data.acclimation < -0.2 ? (1.0 + data.acclimation * 0.25) : 1.0;

            PacketDistributor.sendToPlayer(player, new TempSyncPayload(
                    enabled, data.bodyTemp, data.targetTemp, data.wetness, data.ratePerSec,
                    Math.max(0, data.graceTicks), data.lastSyncedComfort, Math.max(0, data.comfortTicks),
                    Math.max(1, data.comfortMaxTicks), Math.max(0, data.bedWarmthTicks),
                    data.lastSyncedFoodKind, Math.max(0, data.foodBuffTicks), Math.max(1, data.foodBuffMaxTicks),
                    stuffyPct, data.envBadgeId, fireRes, conduit, data.scenarioTag, data.effectHintKey,
                    data.acclimation, Math.max(0, data.shockTicks), data.shockSign,
                    data.comfortStreakActive, Math.max(0, data.alcoholTicks), data.armorStatus,
                    Math.max(0, data.freshAirTicks), data.cachedInRain, data.cachedInSnow,
                    TemperatureCompat.isThirstActive(), TemperatureConfig.COMMON.enablePeriodicDamage.get(),
                    data.cachedBurningNow, data.cachedInHotSpring, data.cachedInSwim,
                    data.cachedHomeHearth, data.cachedHuddleActive, data.cachedFanSuctionVent,
                    coldDrainFactor));
        }

        public static void sendWhisper(ServerPlayer player, String fullKey, int rgb, boolean priority) {
            PacketDistributor.sendToPlayer(player, new TempWhisperPayload(fullKey, rgb, priority));
        }

        public static void registerPayloads(RegisterPayloadHandlersEvent event) {
            PayloadRegistrar r = event.registrar("7");
            r.playToClient(TempSyncPayload.TYPE, TempSyncPayload.STREAM_CODEC, TemperatureData::handleSync);
            r.playToClient(TempWhisperPayload.TYPE, TempWhisperPayload.STREAM_CODEC, TemperatureData::handleWhisper);
        }

        private static void handleSync(TempSyncPayload p, IPayloadContext ctx) {
            ctx.enqueueWork(() -> ClientCache.update(p));
        }

        private static void handleWhisper(TempWhisperPayload p, IPayloadContext ctx) {
            ctx.enqueueWork(() -> ClientCache.pushWhisper(p.langKey(), p.colorRgb(), p.priority()));
        }

        public record SaveCore(
                double bodyTemp, double wetness, int graceTicks, boolean initialized,
                int foodBuffKind, double foodBuffTemp, int foodBuffTicks, int foodBuffMaxTicks,
                int spicyPhase2Ticks, int comfortType, int comfortTicks, int comfortMaxTicks,
                int mealTicks
        ) {
            public static final Codec<SaveCore> CODEC = RecordCodecBuilder.create(i -> i.group(
                    Codec.DOUBLE.optionalFieldOf("bodyTemp", TemperatureState.NEUTRAL_C).forGetter(SaveCore::bodyTemp),
                    Codec.DOUBLE.optionalFieldOf("wetness", 0.0).forGetter(SaveCore::wetness),
                    Codec.INT.optionalFieldOf("graceTicks", -1).forGetter(SaveCore::graceTicks),
                    Codec.BOOL.optionalFieldOf("initialized", false).forGetter(SaveCore::initialized),
                    Codec.INT.optionalFieldOf("foodBuffKind", 0).forGetter(SaveCore::foodBuffKind),
                    Codec.DOUBLE.optionalFieldOf("foodBuffTemp", 0.0).forGetter(SaveCore::foodBuffTemp),
                    Codec.INT.optionalFieldOf("foodBuffTicks", 0).forGetter(SaveCore::foodBuffTicks),
                    Codec.INT.optionalFieldOf("foodBuffMaxTicks", 500).forGetter(SaveCore::foodBuffMaxTicks),
                    Codec.INT.optionalFieldOf("spicyPhase2Ticks", 0).forGetter(SaveCore::spicyPhase2Ticks),
                    Codec.INT.optionalFieldOf("comfortType", 0).forGetter(SaveCore::comfortType),
                    Codec.INT.optionalFieldOf("comfortTicks", 0).forGetter(SaveCore::comfortTicks),
                    Codec.INT.optionalFieldOf("comfortMaxTicks", 500).forGetter(SaveCore::comfortMaxTicks),
                    Codec.INT.optionalFieldOf("mealTicks", 0).forGetter(SaveCore::mealTicks)
            ).apply(i, SaveCore::new));
        }

        public record SaveExt(
                int bedWarmthTicks, double roomTempOffset, double indoorHeatBuildup,
                double acclimation, double recentAmbientAvg, int comfortStreakTicks,
                int alcoholTicks, int shockTicks, int shockSign,
                boolean hadColdStress, boolean hadHeatStress,
                int lastAlertTier, int damageTimer, boolean graceEndedAnnounced
        ) {
            public static final Codec<SaveExt> CODEC = RecordCodecBuilder.create(i -> i.group(
                    Codec.INT.optionalFieldOf("bedWarmthTicks", 0).forGetter(SaveExt::bedWarmthTicks),
                    Codec.DOUBLE.optionalFieldOf("roomTempOffset", 0.0).forGetter(SaveExt::roomTempOffset),
                    Codec.DOUBLE.optionalFieldOf("indoorHeatBuildup", 0.0).forGetter(SaveExt::indoorHeatBuildup),
                    Codec.DOUBLE.optionalFieldOf("acclimation", 0.0).forGetter(SaveExt::acclimation),
                    Codec.DOUBLE.optionalFieldOf("recentAmbientAvg", 18.0).forGetter(SaveExt::recentAmbientAvg),
                    Codec.INT.optionalFieldOf("comfortStreakTicks", 0).forGetter(SaveExt::comfortStreakTicks),
                    Codec.INT.optionalFieldOf("alcoholTicks", 0).forGetter(SaveExt::alcoholTicks),
                    Codec.INT.optionalFieldOf("shockTicks", 0).forGetter(SaveExt::shockTicks),
                    Codec.INT.optionalFieldOf("shockSign", 0).forGetter(SaveExt::shockSign),
                    Codec.BOOL.optionalFieldOf("hadColdStress", false).forGetter(SaveExt::hadColdStress),
                    Codec.BOOL.optionalFieldOf("hadHeatStress", false).forGetter(SaveExt::hadHeatStress),
                    Codec.INT.optionalFieldOf("lastAlertTier", 0).forGetter(SaveExt::lastAlertTier),
                    Codec.INT.optionalFieldOf("damageTimer", 0).forGetter(SaveExt::damageTimer),
                    Codec.BOOL.optionalFieldOf("graceEndedAnnounced", false).forGetter(SaveExt::graceEndedAnnounced)
            ).apply(i, SaveExt::new));
        }

        public static final class PlayerTempData {
            public static final Codec<PlayerTempData> CODEC = RecordCodecBuilder.create(i -> i.group(
                    SaveCore.CODEC.optionalFieldOf("core",
                            new SaveCore(TemperatureState.NEUTRAL_C, 0.0, -1, false, 0, 0.0, 0, 500, 0, 0, 0, 500, 0))
                            .forGetter(PlayerTempData::toSaveCore),
                    SaveExt.CODEC.optionalFieldOf("ext",
                            new SaveExt(0, 0.0, 0.0, 0.0, 18.0, 0, 0, 0, 0, false, false, 0, 0, false))
                            .forGetter(PlayerTempData::toSaveExt)
            ).apply(i, PlayerTempData::new));

            public double bodyTemp, targetTemp, wetness, ratePerSec, foodBuffTemp;
            public int graceTicks, foodBuffTicks, foodBuffMaxTicks = 500, comfortTicks, comfortType, comfortMaxTicks = 500;
            public int mealTicks; // Separate mild solid-meal warmth so cooked steak never deletes Cool Drink!
            public boolean initialized;

            public double acclimation, recentAmbientAvg = 18.0;
            public int comfortStreakTicks, alcoholTicks, shockTicks, shockSign, freshAirTicks;
            public int suppressThirstDrinkTicks, lastRescanTick = -100, lastSyncTick = -100;
            public boolean comfortStreakActive, wasStuffy, corpseRunGrace;

            // Spatial caches (staggered every 10 ticks + throttled invalidation on interact/teleport)
            public BlockPos lastScanPos;
            public ShelterKind shelterKind = ShelterKind.OPEN;
            public double cachedShelter, cachedOpenSides = 1.0, cachedVentilation = 1.0;
            public double cachedOpeningLeak, cachedGlassRoof;
            public boolean cachedHasShade, cachedHasRoof, cachedOpenDoor, cachedHasDoorOrGlass;
            public boolean cachedInRain, cachedInSnow, cachedChimneyFlue, cachedHomeHearth;
            public boolean cachedOnBisonFur, cachedInSableShip;
            public boolean cachedBurningNow, cachedInHotSpring, cachedInSwim, cachedHuddleActive;
            public int cachedNearbyPlayers;
            public int postRainCoolTicks;

            // Strictly separated heat, cold & Create fan caches
            public double cachedCampfireProx, cachedSoulCampfireProx, cachedStoveProx;
            public double cachedLavaProx, cachedOpenFireProx, cachedMagmaProx;
            public double cachedCampfireHeat, cachedLavaHeat, cachedFireHeat, cachedMagmaHeat, cachedMildHeat, cachedColdHeat;
            public double cachedFanHeat, cachedFanWind;
            public int cachedFanKind; // 0 none, 1 hot, 2 water-cool, 3 ice, 4 wind
            public boolean cachedFanSuctionVent;
            public boolean cachedFurnace, cachedBlastFurnace, cachedSmoker, cachedBrewing, cachedCandle;
            public boolean cachedBlazeBurner, cachedHeatingCask, cachedIceCrate;

            // Armor & enchantment snapshot
            public double armorColdBonus, armorMetalSunHeat, armorNetherShield, armorWindBlock;
            public double enchantHeatShield, enchantColdComfort, alexGearShift;
            public boolean hasInsulatedBoots, hasRoadrunnerBoots;
            public int armorStatus; // 0 none, 1 cold-insul, 2 metal-sun, 3 nether-ward, 4 frost-gear, 5 heat-gear

            // Trapped room air & daily-life biology state
            public double roomTempOffset, indoorHeatBuildup, lastWindFactor;
            public boolean wasInWater, wasInHotSpring, wasOnFire, wasOnGround = true, wasCrouching, wasRaining;
            public int postSwimTicks, bedWarmthTicks, spicyPhase2Ticks, warmingHandsTicks;
            public int shakeCount, shakeWindowTicks, foodBuffKind;
            public int loginTicks, globalWhisperCd, lastSeasonBucket = 99;
            public int lastAlertTier, damageTimer, envBadgeId;
            public double prevThirstVal = -1.0;
            public boolean hadColdStress, hadHeatStress, graceEndedAnnounced;
            public boolean prevShivering, prevSweating;

            public String scenarioTag = "", scenarioOverride = "", effectHintKey = "";
            public int scenarioOverrideTicks;

            public double lastSyncedTemp = TemperatureState.NEUTRAL_C, lastSyncedAcclim;
            public String lastSyncedScenario = "", lastSyncedEffect = "";
            public int lastSyncedEnvBadge, lastSyncedComfort, lastSyncedFoodKind, lastSyncedShock, lastSyncedArmorStatus;
            public boolean lastSyncedFreshAir, lastSyncedAlcohol, lastSyncedRain, lastSyncedSnow, lastSyncedStreak;
            public boolean lastSyncedBurning, lastSyncedHotSpring, lastSyncedInSwim, lastSyncedHomeHearth;
            public boolean lastSyncedHuddle, lastSyncedSuctionVent;

            public final Map<String, Integer> flavorCooldowns = new HashMap<>();
            public final Deque<String> recentFlavors = new ArrayDeque<>();

            // Detailed °C debug snapshot
            public double dbgBiome, dbgSeason, dbgTime, dbgAltitude, dbgWetnessEffect, dbgActivity;
            public double dbgBlockNet, dbgArmorEffect, dbgEnchantEffect, dbgAcclimEffect, dbgFanEffect, dbgAmbient = 20.0;
            public double dbgRoomAir, dbgLeakPull;

            public PlayerTempData() {
                this.bodyTemp = TemperatureState.NEUTRAL_C;
                this.targetTemp = TemperatureState.NEUTRAL_C;
                this.graceTicks = -1;
                this.lastSyncedTemp = this.bodyTemp;
            }

            public PlayerTempData(SaveCore c, SaveExt e) {
                this.bodyTemp = Double.isFinite(c.bodyTemp()) ? Mth.clamp(c.bodyTemp(), 25.0, 45.0) : TemperatureState.NEUTRAL_C;
                this.targetTemp = this.bodyTemp;
                this.wetness = Double.isFinite(c.wetness()) ? Mth.clamp(c.wetness(), 0.0, 1.0) : 0.0;
                this.graceTicks = c.graceTicks();
                this.initialized = c.initialized();
                this.foodBuffKind = c.foodBuffKind();
                this.foodBuffTemp = Double.isFinite(c.foodBuffTemp()) ? c.foodBuffTemp() : 0.0;
                this.foodBuffTicks = Math.max(0, c.foodBuffTicks());
                this.foodBuffMaxTicks = Math.max(1, c.foodBuffMaxTicks());
                this.spicyPhase2Ticks = Math.max(0, c.spicyPhase2Ticks());
                this.comfortType = c.comfortType();
                this.comfortTicks = Math.max(0, c.comfortTicks());
                this.comfortMaxTicks = Math.max(1, c.comfortMaxTicks());
                this.mealTicks = Math.max(0, c.mealTicks());

                this.bedWarmthTicks = Math.max(0, e.bedWarmthTicks());
                this.roomTempOffset = Double.isFinite(e.roomTempOffset()) ? Mth.clamp(e.roomTempOffset(), -7.5, 6.5) : 0.0;
                this.indoorHeatBuildup = Double.isFinite(e.indoorHeatBuildup()) ? Mth.clamp(e.indoorHeatBuildup(), 0.0, 1.0) : 0.0;
                this.acclimation = Double.isFinite(e.acclimation()) ? Mth.clamp(e.acclimation(), -1.0, 1.0) : 0.0;
                this.recentAmbientAvg = Double.isFinite(e.recentAmbientAvg()) ? Mth.clamp(e.recentAmbientAvg(), -30.0, 60.0) : 18.0;
                this.comfortStreakTicks = Math.max(0, e.comfortStreakTicks());
                this.alcoholTicks = Math.max(0, e.alcoholTicks());
                this.shockTicks = Math.max(0, e.shockTicks());
                this.shockSign = Mth.clamp(e.shockSign(), -1, 1);
                this.hadColdStress = e.hadColdStress();
                this.hadHeatStress = e.hadHeatStress();
                this.lastAlertTier = Mth.clamp(e.lastAlertTier(), -1, 1);
                this.damageTimer = Math.max(0, e.damageTimer());
                this.graceEndedAnnounced = e.graceEndedAnnounced();
                this.lastSyncedTemp = this.bodyTemp;
                this.wasStuffy = this.indoorHeatBuildup > 0.72;
            }

            private SaveCore toSaveCore() {
                return new SaveCore(bodyTemp, wetness, graceTicks, initialized,
                        foodBuffKind, foodBuffTemp, foodBuffTicks, foodBuffMaxTicks,
                        spicyPhase2Ticks, comfortType, comfortTicks, comfortMaxTicks, mealTicks);
            }

            private SaveExt toSaveExt() {
                return new SaveExt(bedWarmthTicks, roomTempOffset, indoorHeatBuildup,
                        acclimation, recentAmbientAvg, comfortStreakTicks,
                        alcoholTicks, shockTicks, shockSign,
                        hadColdStress, hadHeatStress, lastAlertTier, damageTimer, graceEndedAnnounced);
            }

            public void setComfort(int type, int ticks) {
                this.comfortType = type;
                this.comfortTicks = Math.max(this.comfortTicks, ticks);
                this.comfortMaxTicks = Math.max(this.comfortMaxTicks, this.comfortTicks);
            }

            public void setFoodBuff(int kind, double tempDelta, int ticks) {
                this.foodBuffKind = kind;
                this.foodBuffTemp = tempDelta;
                this.foodBuffTicks = ticks;
                this.foodBuffMaxTicks = Math.max(1, ticks);
            }

            public void setScenarioMoment(String tag, int ticks) {
                this.scenarioOverride = tag;
                this.scenarioOverrideTicks = ticks;
                this.scenarioTag = tag;
            }

            public void recordRecentFlavor(String key) {
                recentFlavors.remove(key);
                recentFlavors.addLast(key);
                while (recentFlavors.size() > 10) recentFlavors.removeFirst();
            }

            public void tickTimers() {
                loginTicks++;
                if (globalWhisperCd > 0) globalWhisperCd--;
                if (scenarioOverrideTicks > 0) scenarioOverrideTicks--;
                if (postSwimTicks > 0) postSwimTicks--;
                if (postRainCoolTicks > 0) postRainCoolTicks--;
                if (bedWarmthTicks > 0) bedWarmthTicks--;
                if (alcoholTicks > 0) alcoholTicks--;
                if (mealTicks > 0) mealTicks--;
                if (shockTicks > 0) {
                    shockTicks--;
                    if (shockTicks == 0) shockSign = 0;
                }
                if (freshAirTicks > 0) freshAirTicks--;
                if (suppressThirstDrinkTicks > 0) suppressThirstDrinkTicks--;
                if (shakeWindowTicks > 0) {
                    shakeWindowTicks--;
                    if (shakeWindowTicks == 0) shakeCount = 0;
                }
                if (!flavorCooldowns.isEmpty()) {
                    Iterator<Map.Entry<String, Integer>> it = flavorCooldowns.entrySet().iterator();
                    while (it.hasNext()) {
                        Map.Entry<String, Integer> e = it.next();
                        int v = e.getValue() - 1;
                        if (v <= 0) it.remove();
                        else e.setValue(v);
                    }
                }
            }

            public void clearSpatialRuntime() {
                lastScanPos = null;
                roomTempOffset = 0.0;
                indoorHeatBuildup = 0.0;
                wasInWater = false;
                wasInHotSpring = false;
                wasOnFire = false;
                wasStuffy = false;
                postSwimTicks = 0;
                warmingHandsTicks = 0;
                shakeCount = 0;
                shakeWindowTicks = 0;
                cachedInRain = false;
                cachedInSnow = false;
                cachedChimneyFlue = false;
                cachedHomeHearth = false;
                cachedOnBisonFur = false;
                cachedInSableShip = false;
                cachedBurningNow = false;
                cachedInHotSpring = false;
                cachedInSwim = false;
                cachedHuddleActive = false;
                cachedFanKind = 0;
                cachedFanHeat = 0.0;
                cachedFanWind = 0.0;
                cachedFanSuctionVent = false;
            }

            public void resetVolatileOnDeath() {
                bodyTemp = TemperatureState.NEUTRAL_C;
                targetTemp = TemperatureState.NEUTRAL_C;
                wetness = 0.0;
                foodBuffTemp = 0.0;
                foodBuffTicks = 0;
                foodBuffMaxTicks = 500;
                foodBuffKind = 0;
                mealTicks = 0;
                spicyPhase2Ticks = 0;
                comfortTicks = 0;
                comfortType = 0;
                comfortMaxTicks = 500;
                comfortStreakTicks = 0;
                comfortStreakActive = false;
                bedWarmthTicks = 0;
                alcoholTicks = 0;
                shockTicks = 0;
                shockSign = 0;
                freshAirTicks = 0;
                acclimation *= 0.25;
                prevShivering = false;
                prevSweating = false;
                damageTimer = 0;
                lastAlertTier = 0;
                prevThirstVal = -1.0;
                hadColdStress = false;
                hadHeatStress = false;
                graceEndedAnnounced = false;
                globalWhisperCd = 0;
                flavorCooldowns.clear();
                recentFlavors.clear();
                scenarioOverride = "";
                scenarioOverrideTicks = 0;
                scenarioTag = "";
                effectHintKey = "";
                envBadgeId = 0;
                clearSpatialRuntime();
                graceTicks = TemperatureConfig.COMMON.corpseRunGraceSeconds.get() * 20;
                corpseRunGrace = true;
            }
        }

        public record TempSyncPayload(
                boolean modEnabled, double bodyTemp, double targetTemp, double wetness, double ratePerSec,
                int graceTicks, int comfortType, int comfortTicks, int comfortMaxTicks,
                int bedWarmthTicks, int foodBuffKind, int foodBuffTicks, int foodBuffMaxTicks,
                int stuffyLevel, int envBadgeId, boolean fireResActive, boolean conduitActive,
                String scenarioTag, String effectHintKey,
                double acclimation, int shockTicks, int shockSign,
                boolean comfortStreakActive, int alcoholTicks, int armorStatus,
                int freshAirTicks, boolean inRain, boolean inSnow,
                boolean thirstLoaded, boolean periodicDamageEnabled,
                boolean burningNow, boolean inHotSpring, boolean inSwim,
                boolean homeHearth, boolean huddleActive, boolean suctionVented,
                double coldDrainFactor
        ) implements CustomPacketPayload {
            public static final Type<TempSyncPayload> TYPE =
                    new Type<>(ResourceLocation.fromNamespaceAndPath(MODID, "temp_sync"));
            public static final StreamCodec<FriendlyByteBuf, TempSyncPayload> STREAM_CODEC = StreamCodec.of(
                    (b, p) -> {
                        b.writeBoolean(p.modEnabled());
                        b.writeDouble(p.bodyTemp());
                        b.writeDouble(p.targetTemp());
                        b.writeDouble(p.wetness());
                        b.writeDouble(p.ratePerSec());
                        b.writeVarInt(p.graceTicks());
                        b.writeVarInt(p.comfortType());
                        b.writeVarInt(p.comfortTicks());
                        b.writeVarInt(p.comfortMaxTicks());
                        b.writeVarInt(p.bedWarmthTicks());
                        b.writeVarInt(p.foodBuffKind());
                        b.writeVarInt(p.foodBuffTicks());
                        b.writeVarInt(p.foodBuffMaxTicks());
                        b.writeVarInt(p.stuffyLevel());
                        b.writeVarInt(p.envBadgeId());
                        b.writeBoolean(p.fireResActive());
                        b.writeBoolean(p.conduitActive());
                        b.writeUtf(p.scenarioTag() == null ? "" : p.scenarioTag(), 48);
                        b.writeUtf(p.effectHintKey() == null ? "" : p.effectHintKey(), 64);
                        b.writeDouble(p.acclimation());
                        b.writeVarInt(p.shockTicks());
                        b.writeVarInt(p.shockSign());
                        b.writeBoolean(p.comfortStreakActive());
                        b.writeVarInt(p.alcoholTicks());
                        b.writeVarInt(p.armorStatus());
                        b.writeVarInt(p.freshAirTicks());
                        b.writeBoolean(p.inRain());
                        b.writeBoolean(p.inSnow());
                        b.writeBoolean(p.thirstLoaded());
                        b.writeBoolean(p.periodicDamageEnabled());
                        b.writeBoolean(p.burningNow());
                        b.writeBoolean(p.inHotSpring());
                        b.writeBoolean(p.inSwim());
                        b.writeBoolean(p.homeHearth());
                        b.writeBoolean(p.huddleActive());
                        b.writeBoolean(p.suctionVented());
                        b.writeDouble(p.coldDrainFactor());
                    },
                    b -> new TempSyncPayload(
                            b.readBoolean(), b.readDouble(), b.readDouble(), b.readDouble(), b.readDouble(),
                            b.readVarInt(), b.readVarInt(), b.readVarInt(), b.readVarInt(),
                            b.readVarInt(), b.readVarInt(), b.readVarInt(), b.readVarInt(),
                            b.readVarInt(), b.readVarInt(), b.readBoolean(), b.readBoolean(),
                            b.readUtf(48), b.readUtf(64),
                            b.readDouble(), b.readVarInt(), b.readVarInt(),
                            b.readBoolean(), b.readVarInt(), b.readVarInt(),
                            b.readVarInt(), b.readBoolean(), b.readBoolean(),
                            b.readBoolean(), b.readBoolean(),
                            b.readBoolean(), b.readBoolean(), b.readBoolean(),
                            b.readBoolean(), b.readBoolean(), b.readBoolean(),
                            b.readDouble())
            );
            @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
        }

        public record TempWhisperPayload(String langKey, int colorRgb, boolean priority) implements CustomPacketPayload {
            public static final Type<TempWhisperPayload> TYPE =
                    new Type<>(ResourceLocation.fromNamespaceAndPath(MODID, "temp_whisper"));
            public static final StreamCodec<FriendlyByteBuf, TempWhisperPayload> STREAM_CODEC = StreamCodec.of(
                    (b, p) -> {
                        b.writeUtf(p.langKey(), 96);
                        b.writeInt(p.colorRgb());
                        b.writeBoolean(p.priority());
                    },
                    b -> new TempWhisperPayload(b.readUtf(96), b.readInt(), b.readBoolean())
            );
            @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
        }

        public static final class ClientCache {
            public static volatile boolean serverModEnabled = true;
            public static volatile double serverBodyTemp = TemperatureState.NEUTRAL_C;
            public static volatile double serverTargetTemp = TemperatureState.NEUTRAL_C;
            public static volatile double wetness = 0.0;
            public static volatile double ratePerSec = 0.0;
            public static volatile int graceTicks = 0;
            public static volatile int comfortType = 0;
            public static volatile int comfortTicks = 0;
            public static volatile int comfortMaxTicks = 500;
            public static volatile int bedWarmthTicks = 0;
            public static volatile int foodBuffKind = 0;
            public static volatile int foodBuffTicks = 0;
            public static volatile int foodBuffMaxTicks = 500;
            public static volatile int stuffyLevel = 0;
            public static volatile int envBadgeId = 0;
            public static volatile boolean fireResActive = false;
            public static volatile boolean conduitActive = false;
            public static volatile String scenarioTag = "";
            public static volatile String effectHintKey = "";
            public static volatile double acclimation = 0.0;
            public static volatile int shockTicks = 0;
            public static volatile int shockSign = 0;
            public static volatile boolean comfortStreakActive = false;
            public static volatile int alcoholTicks = 0;
            public static volatile int armorStatus = 0;
            public static volatile int freshAirTicks = 0;
            public static volatile boolean inRain = false;
            public static volatile boolean inSnow = false;
            public static volatile boolean thirstLoaded = false;
            public static volatile boolean periodicDamageEnabled = true;
            public static volatile boolean burningNow = false;
            public static volatile boolean inHotSpring = false;
            public static volatile boolean inSwim = false;
            public static volatile boolean homeHearth = false;
            public static volatile boolean huddleActive = false;
            public static volatile boolean suctionVented = false;
            public static volatile double coldDrainFactor = 1.0;

            public static volatile String whisperKey = "";
            public static volatile int whisperColorRgb = 0xD2DCE8;
            public static volatile long whisperSeq = 0L;
            public static volatile boolean whisperPriority = false;
            public static volatile long lastUpdateNanos = 0L;
            public static volatile boolean received = false;

            public static void update(TempSyncPayload p) {
                serverModEnabled = p.modEnabled();
                serverBodyTemp = p.bodyTemp();
                serverTargetTemp = p.targetTemp();
                wetness = p.wetness();
                ratePerSec = p.ratePerSec();
                graceTicks = p.graceTicks();
                comfortType = p.comfortType();
                comfortTicks = p.comfortTicks();
                comfortMaxTicks = Math.max(1, p.comfortMaxTicks());
                bedWarmthTicks = p.bedWarmthTicks();
                foodBuffKind = p.foodBuffKind();
                foodBuffTicks = p.foodBuffTicks();
                foodBuffMaxTicks = Math.max(1, p.foodBuffMaxTicks());
                stuffyLevel = p.stuffyLevel();
                envBadgeId = p.envBadgeId();
                fireResActive = p.fireResActive();
                conduitActive = p.conduitActive();
                scenarioTag = p.scenarioTag() == null ? "" : p.scenarioTag();
                effectHintKey = p.effectHintKey() == null ? "" : p.effectHintKey();
                acclimation = p.acclimation();
                shockTicks = p.shockTicks();
                shockSign = p.shockSign();
                comfortStreakActive = p.comfortStreakActive();
                alcoholTicks = p.alcoholTicks();
                armorStatus = p.armorStatus();
                freshAirTicks = p.freshAirTicks();
                inRain = p.inRain();
                inSnow = p.inSnow();
                thirstLoaded = p.thirstLoaded();
                periodicDamageEnabled = p.periodicDamageEnabled();
                burningNow = p.burningNow();
                inHotSpring = p.inHotSpring();
                inSwim = p.inSwim();
                homeHearth = p.homeHearth();
                huddleActive = p.huddleActive();
                suctionVented = p.suctionVented();
                coldDrainFactor = p.coldDrainFactor();
                lastUpdateNanos = System.nanoTime();
                received = true;
            }

            public static void pushWhisper(String key, int rgb, boolean priority) {
                whisperKey = key == null ? "" : key;
                whisperColorRgb = rgb;
                whisperPriority = priority;
                whisperSeq++;
            }

            public static void reset() {
                serverModEnabled = true;
                serverBodyTemp = TemperatureState.NEUTRAL_C;
                serverTargetTemp = TemperatureState.NEUTRAL_C;
                wetness = 0.0;
                ratePerSec = 0.0;
                graceTicks = 0;
                comfortType = 0;
                comfortTicks = 0;
                comfortMaxTicks = 500;
                bedWarmthTicks = 0;
                foodBuffKind = 0;
                foodBuffTicks = 0;
                foodBuffMaxTicks = 500;
                stuffyLevel = 0;
                envBadgeId = 0;
                fireResActive = false;
                conduitActive = false;
                scenarioTag = "";
                effectHintKey = "";
                acclimation = 0.0;
                shockTicks = 0;
                shockSign = 0;
                comfortStreakActive = false;
                alcoholTicks = 0;
                armorStatus = 0;
                freshAirTicks = 0;
                inRain = false;
                inSnow = false;
                thirstLoaded = false;
                periodicDamageEnabled = true;
                burningNow = false;
                inHotSpring = false;
                inSwim = false;
                homeHearth = false;
                huddleActive = false;
                suctionVented = false;
                coldDrainFactor = 1.0;
                whisperKey = "";
                whisperColorRgb = 0xD2DCE8;
                whisperSeq = 0L;
                whisperPriority = false;
                lastUpdateNanos = 0L;
                received = false;
            }
        }
    }

    // ==================== 5. THERMAL PHYSICS & WORLDGEN ENGINE ====================
    public static final class TemperatureCalculator {
        public static final TagKey<Block> HEAT_SOURCES = BlockTags.create(ResourceLocation.fromNamespaceAndPath(MODID, "heat_sources"));
        public static final TagKey<Block> MILD_HEAT_SOURCES = BlockTags.create(ResourceLocation.fromNamespaceAndPath(MODID, "mild_heat_sources"));
        public static final TagKey<Block> COLD_SOURCES = BlockTags.create(ResourceLocation.fromNamespaceAndPath(MODID, "cold_sources"));
        public static final TagKey<Item> WARMING_FOODS = TagKey.create(Registries.ITEM, ResourceLocation.fromNamespaceAndPath(MODID, "warming_foods"));
        public static final TagKey<Item> COOLING_FOODS = TagKey.create(Registries.ITEM, ResourceLocation.fromNamespaceAndPath(MODID, "cooling_foods"));

        private static final TagKey<Biome> C_IS_HOT = TagKey.create(Registries.BIOME, ResourceLocation.fromNamespaceAndPath("c", "is_hot"));
        private static final TagKey<Biome> C_IS_COLD = TagKey.create(Registries.BIOME, ResourceLocation.fromNamespaceAndPath("c", "is_cold"));
        private static final TagKey<Biome> C_IS_SNOWY = TagKey.create(Registries.BIOME, ResourceLocation.fromNamespaceAndPath("c", "is_snowy"));
        private static final TagKey<Biome> C_IS_ICY = TagKey.create(Registries.BIOME, ResourceLocation.fromNamespaceAndPath("c", "is_icy"));
        private static final TagKey<Biome> C_IS_DESERT = TagKey.create(Registries.BIOME, ResourceLocation.fromNamespaceAndPath("c", "is_desert"));
        private static final TagKey<Biome> C_IS_SAVANNA = TagKey.create(Registries.BIOME, ResourceLocation.fromNamespaceAndPath("c", "is_savanna"));
        private static final TagKey<Biome> C_IS_BADLANDS = TagKey.create(Registries.BIOME, ResourceLocation.fromNamespaceAndPath("c", "is_badlands"));
        private static final TagKey<Biome> C_IS_SWAMP = TagKey.create(Registries.BIOME, ResourceLocation.fromNamespaceAndPath("c", "is_swamp"));
        private static final TagKey<Block> C_GLASS_BLOCKS = BlockTags.create(ResourceLocation.fromNamespaceAndPath("c", "glass_blocks"));
        private static final TagKey<Block> C_GLASS_PANES = BlockTags.create(ResourceLocation.fromNamespaceAndPath("c", "glass_panes"));
        private static final TagKey<Block> C_ORES = BlockTags.create(ResourceLocation.fromNamespaceAndPath("c", "ores"));

        // Zero-GC block thermal classification cache (cleared never needed — Block singletons are immutable).
        private static final IdentityHashMap<Block, Byte> BLOCK_KIND_CACHE = new IdentityHashMap<>();
        private static final byte BK_INERT = 0;
        private static final byte BK_LAVA = 1;
        private static final byte BK_CAMPFIRE = 2;
        private static final byte BK_FIRE = 3;
        private static final byte BK_MAGMA = 4;
        private static final byte BK_BURNT_HOT = 5;
        private static final byte BK_BLAZE_BURNER = 6;
        private static final byte BK_HEATING_CASK = 7;
        private static final byte BK_ICE_CRATE = 8;
        private static final byte BK_COOKING_POT = 9;
        private static final byte BK_STOVE = 10;
        private static final byte BK_FURNACE = 11;
        private static final byte BK_BREWING = 12;
        private static final byte BK_CANDLE = 13;
        private static final byte BK_MILD_TORCH = 14;
        private static final byte BK_COLD_BLOCK = 15;
        private static final byte BK_COZY_DECOR = 16; // bookshelf, wool, carpet, bison_fur
        private static final byte BK_HEAT_TAG = 17;
        private static final byte BK_MILD_TAG = 18;
        private static final byte BK_COLD_TAG = 19;
        private static final byte BK_BED = 20;

        private static byte classifyBlock(Block b, BlockState state) {
            Byte cached = BLOCK_KIND_CACHE.get(b);
            if (cached != null) return cached;
            byte kind = computeBlockKind(b, state);
            BLOCK_KIND_CACHE.put(b, kind);
            return kind;
        }

        private static byte computeBlockKind(Block b, BlockState state) {
            if (b == Blocks.LAVA || b == Blocks.LAVA_CAULDRON) return BK_LAVA;
            if (b instanceof CampfireBlock) return BK_CAMPFIRE;
            if (b == Blocks.FIRE || b == Blocks.SOUL_FIRE) return BK_FIRE;
            if (b == Blocks.MAGMA_BLOCK) return BK_MAGMA;
            if (b == Blocks.FURNACE || b == Blocks.BLAST_FURNACE || b == Blocks.SMOKER) return BK_FURNACE;
            if (b == Blocks.BREWING_STAND) return BK_BREWING;
            if (state.is(BlockTags.CANDLES)) return BK_CANDLE;
            if (b == Blocks.TORCH || b == Blocks.WALL_TORCH || b == Blocks.LANTERN
                    || b == Blocks.SOUL_LANTERN || b == Blocks.JACK_O_LANTERN) return BK_MILD_TORCH;
            if (b == Blocks.ICE || b == Blocks.PACKED_ICE || b == Blocks.BLUE_ICE
                    || b == Blocks.POWDER_SNOW || b == Blocks.SNOW_BLOCK) return BK_COLD_BLOCK;
            if (state.is(BlockTags.BEDS)) return BK_BED;
            if (b == Blocks.BOOKSHELF || state.is(BlockTags.WOOL) || state.is(BlockTags.WOOL_CARPETS)) return BK_COZY_DECOR;

            ResourceLocation key = BuiltInRegistries.BLOCK.getKey(b);
            String ns = key.getNamespace();
            String path = key.getPath();

            // Burnt mod: ONLY active glowing/smouldering blocks — NOT cooled ash/charcoal!
            if (ns.equals("burnt") && (path.contains("smolder") || path.contains("smoulder")
                    || path.contains("ember") || path.contains("blaze") || path.contains("fire_barrel"))) {
                return BK_BURNT_HOT;
            }
            if (path.contains("blaze_burner")) return BK_BLAZE_BURNER;
            if (path.contains("heating_cask")) return BK_HEATING_CASK;
            if (path.contains("ice_crate")) return BK_ICE_CRATE;
            if (path.contains("cooking_pot")) return BK_COOKING_POT;
            if (path.contains("stove")) return BK_STOVE;
            if (path.contains("bison_fur")) return BK_COZY_DECOR;
            if (state.is(HEAT_SOURCES)) return BK_HEAT_TAG;
            if (state.is(MILD_HEAT_SOURCES)) return BK_MILD_TAG;
            if (state.is(COLD_SOURCES)) return BK_COLD_TAG;
            return BK_INERT;
        }

        private static final int[][] WALL_DIRS = {
                {1, 0, 6}, {-1, 0, 6}, {0, 1, 6}, {0, -1, 6},
                {1, 1, 4}, {1, -1, 4}, {-1, 1, 4}, {-1, -1, 4}
        };

        public static void tickPlayer(ServerPlayer player, TemperatureData.PlayerTempData data) {
            ServerLevel level = player.serverLevel();
            BlockPos pos = player.blockPosition();
            data.tickTimers();

            if (data.graceTicks < 0) data.graceTicks = TemperatureConfig.COMMON.gracePeriodSeconds.get() * 20;

            boolean inVessel = isRidingDryVessel(player);
            boolean inWater = !inVessel && (player.isInWaterOrBubble() || player.isEyeInFluid(FluidTags.WATER));

            // Clear trapped room warmth/stuffiness on same-dimension teleports (>24 blocks jump)
            if (data.lastScanPos != null && pos.distSqr(data.lastScanPos) > 576.0) {
                data.clearSpatialRuntime();
            }

            boolean needsScan = data.lastScanPos == null
                    || pos.distSqr(data.lastScanPos) > 100.0
                    || (player.tickCount + player.getId()) % 10 == 0;
            if (needsScan) {
                data.lastScanPos = pos.immutable();
                data.cachedInSableShip = TemperatureCompat.isInsideSableSubLevel(level, pos);
                updateShelterAndShade(level, pos, inWater, data);
                updateNearbyBlocks(level, pos, data);
                if (TemperatureCompat.isCreateEnabled()) {
                    updateCreateFans(level, pos, data);
                } else {
                    data.cachedFanKind = 0;
                    data.cachedFanHeat = 0.0;
                    data.cachedFanWind = 0.0;
                    data.cachedFanSuctionVent = false;
                }
                data.cachedNearbyPlayers = level.getEntitiesOfClass(ServerPlayer.class, new AABB(pos).inflate(6.0),
                        p -> p != player && !p.isSpectator()).size();

                // Check if standing on cozy Bison Fur block/carpet
                BlockState floor = level.getBlockState(pos.below());
                BlockState feet = level.getBlockState(pos);
                String floorId = BuiltInRegistries.BLOCK.getKey(floor.getBlock()).getPath();
                String feetId = BuiltInRegistries.BLOCK.getKey(feet.getBlock()).getPath();
                data.cachedOnBisonFur = floorId.contains("bison_fur") || feetId.contains("bison_fur");
            }

            // Per-tick armor + enchantment evaluation (instant feedback when swapping gear!)
            updateArmorAndEnchantments(player, level, data);

            double dt = 0.05;
            boolean gimmicks = TemperatureConfig.COMMON.enableFunGimmicks.get();
            boolean crouching = player.isShiftKeyDown();
            boolean onGround = player.onGround();

            // 1. Shake off water gimmick
            if (gimmicks && !inWater && !player.onClimbable() && !level.isRainingAt(pos.above()) && data.wetness > 0.24) {
                boolean hopped = !onGround && data.wasOnGround && player.getDeltaMovement().y > 0.22;
                boolean crouchTap = crouching && !data.wasCrouching && onGround;
                if (hopped || crouchTap) {
                    data.shakeCount++;
                    data.shakeWindowTicks = 34;
                    if (data.shakeCount >= 3) {
                        data.shakeCount = 0;
                        data.shakeWindowTicks = 0;
                        data.wetness = Math.max(0.0, data.wetness - 0.30);
                        data.setScenarioMoment("Shake Off Water", 60);
                        if (TemperatureConfig.COMMON.enableParticles.get()) {
                            level.sendParticles(ParticleTypes.SPLASH, player.getX(), player.getY() + 0.9, player.getZ(), 10, 0.35, 0.25, 0.35, 0.08);
                        }
                        if (TemperatureConfig.COMMON.enableDangerSound.get()) {
                            level.playSound(null, pos, SoundEvents.PLAYER_SPLASH, SoundSource.PLAYERS, 0.18f, 1.45f);
                        }
                        TemperatureEffects.whisper(player, data, "shake_off_water", 0x9BD4F5, 900, false);
                    }
                }
            }
            data.wasOnGround = onGround;
            data.wasCrouching = crouching;

            // 2. Biome & Worldgen Classification
            Holder<Biome> biomeHolder = level.getBiome(pos);
            Biome biome = biomeHolder.value();
            float rawBiomeTemp = biome.getBaseTemperature();
            float downfall = Mth.clamp(biome.getModifiedClimateSettings().downfall(), 0.0f, 1.0f);
            String biomePath = biomeHolder.unwrapKey().map(k -> k.location().getPath()).orElse("").toLowerCase(Locale.ROOT);
            List<String> bTokens = tokenize(biomePath);

            boolean isNether = level.dimension() == Level.NETHER;
            boolean isEnd = level.dimension() == Level.END;

            // Open carts & open ship decks GET WET in rain/snow unless sheltered under a roof!
            boolean globalRaining = !isNether && !isEnd && level.isRaining();
            boolean isStorm = globalRaining && level.isThundering();
            Biome.Precipitation prec = (!isNether && !isEnd) ? biome.getPrecipitationAt(pos) : Biome.Precipitation.NONE;
            boolean localRaining = globalRaining && prec == Biome.Precipitation.RAIN;
            boolean localSnowing = globalRaining && prec == Biome.Precipitation.SNOW;
            boolean inRain = localRaining && level.isRainingAt(pos.above()) && !data.cachedHasRoof;
            boolean inSnow = localSnowing && data.shelterKind == ShelterKind.OPEN;
            data.cachedInRain = inRain;
            data.cachedInSnow = inSnow;

            if (localRaining && data.shelterKind == ShelterKind.OPEN) {
                data.postRainCoolTicks = 2400; // 2 min cool damp earth after rain stops
            }

            boolean isDesert = false, isColdDesert = false, isBadlands = false, isSnowyBadlands = false;
            boolean isSavanna = false, isJungle = false, isSwamp = false, isVolcanic = false, isHotSprings = false;
            boolean isGlacial = false, isOasis = false, isDeepDark = false, isLushCave = false, isDripstone = false;
            boolean isSpecialCave = false, isMushroom = false, isCherry = false, isAcacia = false;
            boolean isOceanOrRiver = biomeHolder.is(BiomeTags.IS_OCEAN) || biomeHolder.is(BiomeTags.IS_RIVER);
            boolean isBeach = hasAnyToken(bTokens, "beach", "shore", "dunes");
            boolean isSoulNether = false, isWarpedNether = false, isCrimsonNether = false, isBasaltNether = false;
            boolean isInfernoNether = false, isVisceralNether = false, isCrystalNether = false;
            boolean isEndSulfur = false, isEndLush = false, isEndCrystal = false, isEndSmall = false, isEndHighlands = false, isEndChorus = false;

            double ambientC;
            if (isNether) {
                if (hasAnyToken(bTokens, "soul", "withered", "abyss", "bone", "toxic")) {
                    ambientC = 33.0; isSoulNether = true;
                } else if (hasAnyToken(bTokens, "warped", "weeping", "overgrown")) {
                    ambientC = 37.5; isWarpedNether = true;
                } else if (hasAnyToken(bTokens, "visceral", "flesh", "blood")) {
                    ambientC = 43.5; isVisceralNether = true;
                } else if (hasAnyToken(bTokens, "crimson", "undergrowth")) {
                    ambientC = 43.0; isCrimsonNether = true;
                } else if (hasAnyToken(bTokens, "crystalline", "crystal", "quartz")) {
                    ambientC = 42.5; isCrystalNether = true;
                } else if (hasAnyToken(bTokens, "inferno", "erupting", "magma", "blaze", "brimstone", "hell")) {
                    ambientC = 48.0; isInfernoNether = true;
                } else if (hasAnyToken(bTokens, "basalt", "volcanic", "ash", "caldera")) {
                    ambientC = 46.5; isBasaltNether = true;
                } else {
                    ambientC = 44.0;
                }
            } else if (isEnd) {
                if (hasAnyToken(bTokens, "sulfur", "sulphur", "geyser", "thermal")) {
                    ambientC = 6.5; isEndSulfur = true;
                } else if (hasAnyToken(bTokens, "lush", "amber", "blossom", "oasis", "garden", "umbrella", "reef", "wilds")) {
                    ambientC = 1.0; isEndLush = true;
                } else if (hasAnyToken(bTokens, "crystal", "frost", "ice", "star", "astral", "shadow", "corruption")) {
                    ambientC = -14.0; isEndCrystal = true;
                } else if (hasAnyToken(bTokens, "small", "barrens", "void", "outer", "flats")) {
                    ambientC = -12.5; isEndSmall = true;
                } else if (hasAnyToken(bTokens, "highlands")) {
                    ambientC = -9.5; isEndHighlands = true;
                } else if (hasAnyToken(bTokens, "chorus", "megalith", "mushroom")) {
                    ambientC = -6.5; isEndChorus = true;
                } else {
                    ambientC = -8.0;
                }
            } else {
                if (hasAnyToken(bTokens, "hot") && hasAnyToken(bTokens, "springs")
                        || hasAnyToken(bTokens, "yellowstone", "thermal", "geyser")) {
                    ambientC = 22.5; isHotSprings = true;
                    if (hasAnyToken(bTokens, "caves", "cave")) isSpecialCave = true;
                } else if (hasAnyToken(bTokens, "frostfire")) {
                    ambientC = -6.5; isGlacial = true; isSpecialCave = true;
                } else if (hasAnyToken(bTokens, "mantle")) {
                    ambientC = 34.0; isVolcanic = true; isSpecialCave = true;
                } else if (hasAnyToken(bTokens, "oasis")) {
                    ambientC = 26.0; isOasis = true;
                } else if (hasAnyToken(bTokens, "cold") && hasAnyToken(bTokens, "desert")) {
                    ambientC = 2.0; isColdDesert = true;
                } else if (hasAnyToken(bTokens, "snowy") && (hasAnyToken(bTokens, "badlands") || hasAnyToken(bTokens, "mesa"))) {
                    ambientC = 1.5; isSnowyBadlands = true;
                } else if (hasAnyToken(bTokens, "glacial", "siberian", "tundra", "permafrost", "muskeg")
                        || (hasAnyToken(bTokens, "ice") && hasAnyToken(bTokens, "marsh"))
                        || hasAnyToken(bTokens, "wintry")) {
                    ambientC = hasAnyToken(bTokens, "glacial") ? -8.0 : -5.5;
                    isGlacial = true;
                } else if (hasAnyToken(bTokens, "volcanic", "volcano", "caldera", "obsidian")) {
                    ambientC = 31.5; isVolcanic = true;
                } else if (hasAnyToken(bTokens, "deep") && hasAnyToken(bTokens, "dark")) {
                    ambientC = 7.5; isDeepDark = true; isSpecialCave = true;
                } else if (hasAnyToken(bTokens, "lush") && hasAnyToken(bTokens, "caves")
                        || (hasAnyToken(bTokens, "underground") && hasAnyToken(bTokens, "jungle"))) {
                    ambientC = 19.5; isLushCave = true; isSpecialCave = true;
                } else if (hasAnyToken(bTokens, "dripstone")) {
                    ambientC = 12.5; isDripstone = true; isSpecialCave = true;
                } else if (biomeHolder.is(C_IS_DESERT) || hasAnyToken(bTokens, "desert", "sands", "dunes")) {
                    ambientC = 31.0; isDesert = true;
                } else if (biomeHolder.is(BiomeTags.IS_BADLANDS) || biomeHolder.is(C_IS_BADLANDS)
                        || hasAnyToken(bTokens, "badlands", "mesa", "canyon", "bryce")) {
                    ambientC = 29.0; isBadlands = true;
                } else if (biomeHolder.is(BiomeTags.IS_SAVANNA) || biomeHolder.is(C_IS_SAVANNA)
                        || hasAnyToken(bTokens, "savanna", "shrubland", "brushland", "scrubland", "steppe", "dryland")) {
                    ambientC = 25.5; isSavanna = true; isAcacia = hasAnyToken(bTokens, "savanna");
                } else if (biomeHolder.is(BiomeTags.IS_JUNGLE) || hasAnyToken(bTokens, "jungle", "rainforest", "tropical")) {
                    ambientC = 26.5; isJungle = true;
                } else if (biomeHolder.is(C_IS_SWAMP) || hasAnyToken(bTokens, "swamp", "mangrove", "bayou", "bog", "marsh", "mire", "wetland")) {
                    ambientC = 21.0; isSwamp = true;
                } else if (hasAnyToken(bTokens, "mushroom", "fungal")) {
                    ambientC = 18.5; isMushroom = true;
                } else if (hasAnyToken(bTokens, "cherry", "sakura", "lavender", "mystic", "origin")) {
                    ambientC = hasAnyToken(bTokens, "snowy") ? -1.5 : 17.0;
                    isCherry = hasAnyToken(bTokens, "cherry", "sakura");
                } else if (hasAnyToken(bTokens, "alpine", "crag", "summit", "peaks") && rawBiomeTemp < 0.35f) {
                    ambientC = 4.5;
                } else {
                    ambientC = 9.0 + Mth.clamp(rawBiomeTemp, -0.7f, 1.3f) * 13.5;
                    if (biomeHolder.is(C_IS_SNOWY) || biomeHolder.is(C_IS_ICY)
                            || hasAnyToken(bTokens, "snow", "snowy", "frozen", "ice", "icy")) {
                        ambientC = Math.min(ambientC, -4.5);
                    }
                    if (biomeHolder.is(C_IS_COLD)) ambientC -= 4.0;
                    if (biomeHolder.is(C_IS_HOT) && !isSavanna) ambientC += 2.5;
                    if (isOceanOrRiver && rawBiomeTemp >= 0.4f) ambientC = Math.min(ambientC, 17.5);
                }
            }
            data.dbgBiome = ambientC;

            // Detect Hot Springs / Bathhouse water!
            boolean heatedBath = inWater && (isHotSprings || data.cachedMagmaProx > 0.30
                    || (data.cachedCampfireProx > 0.35 && data.shelterKind != ShelterKind.OPEN)
                    || data.cachedLavaProx > 0.35);
            data.cachedInHotSpring = heatedBath;
            data.cachedInSwim = inWater;

            // 3. Serene Seasons continuous sub-season offset
            double seasonOffset = (!isNether && !isEnd) ? TemperatureCompat.getSeasonAmbientOffset(level, rawBiomeTemp) : 0.0;
            data.dbgSeason = seasonOffset;
            if (!isNether && !isEnd && data.loginTicks > 200) {
                int sBucket = seasonOffset <= -5.0 ? -1 : (seasonOffset >= 4.0 ? 1 : 0);
                if (data.lastSeasonBucket != 99 && sBucket != data.lastSeasonBucket) {
                    if (sBucket == -1) TemperatureEffects.whisper(player, data, "season_chill", 0x9BD4FF, 6000, false);
                    else if (sBucket == 1) TemperatureEffects.whisper(player, data, "season_warmth", 0xF0C26C, 6000, false);
                }
                data.lastSeasonBucket = sBucket;
            }

            // 4. Solar radiation, sunroom glass, post-rain cooling & hat shade
            long dayTick = Math.floorMod(level.getDayTime(), 24000L);
            double timeOffset = 0.0, sunWave = 0.0;
            double dryness = (isJungle || isSwamp || isLushCave) ? 0.12 : (1.0 - downfall);
            ItemStack headItem = player.getItemBySlot(EquipmentSlot.HEAD);
            boolean hasHelmet = !headItem.isEmpty();
            boolean hasLeatherCap = hasHelmet && headItem.getItem() instanceof ArmorItem ai && ai.getMaterial().is(ArmorMaterials.LEATHER);
            if (!isNether && !isEnd && level.dimensionType().hasSkyLight()) {
                sunWave = Math.sin((dayTick / 24000.0) * Math.PI * 2.0);
                if (sunWave > 0) {
                    double maxSun = 3.5 + dryness * 4.5;
                    if (globalRaining) maxSun *= 0.2;
                    if (data.cachedHasShade) maxSun *= 0.28;
                    if (hasLeatherCap) maxSun -= 2.1;
                    else if (hasHelmet) maxSun -= 1.0;
                    timeOffset = sunWave * Math.max(0.0, maxSun);
                    if (data.cachedGlassRoof > 0.25 && !globalRaining) {
                        timeOffset += sunWave * 2.6 * data.cachedGlassRoof;
                        if (sunWave > 0.45 && ambientC < 24.0) {
                            TemperatureEffects.whisper(player, data, "sunroom_glass", 0xF4DA88, 2400, false);
                        }
                    }
                    if (hasHelmet && sunWave > 0.55 && !data.cachedHasRoof && ambientC > 25.0) {
                        TemperatureEffects.whisper(player, data, "sun_hat_shade", 0xE6D89C, 3000, false);
                    }
                } else {
                    timeOffset = sunWave * (4.5 + dryness * 6.5);
                }
                if (!globalRaining && data.postRainCoolTicks > 0 && data.shelterKind == ShelterKind.OPEN) {
                    timeOffset -= 1.2 * Mth.clamp(data.postRainCoolTicks / 2400.0, 0.0, 1.0);
                }
            }
            data.dbgTime = timeOffset;

            // 5. Altitude & caves
            double altOffset = 0.0;
            int y = pos.getY();
            if (!isNether && !isEnd) {
                if (y > 100) altOffset = Math.max(-10.0, -(y - 100) * 0.045);
                else if (y < 52 && (data.shelterKind == ShelterKind.CAVE || data.shelterKind == ShelterKind.INDOORS) && !isSpecialCave) {
                    double caveDepth = Mth.clamp((52.0 - y) / 36.0, 0.0, 1.0);
                    double outside = ambientC + seasonOffset + timeOffset;
                    double caveRock = y < -30 ? 20.0 : 15.0;
                    altOffset = (caveRock - outside) * caveDepth * 0.45;
                }
            }
            data.dbgAltitude = altOffset;

            // 6. Realistic Wind Estimate (ships, airships, open ocean, altitude, Create fan)
            double windFactor;
            if (isEnd) {
                windFactor = (data.shelterKind == ShelterKind.INDOORS ? 0.05 : (isEndSmall ? 0.95 : 0.45));
            } else if (isNether) {
                windFactor = (isSoulNether && data.shelterKind != ShelterKind.INDOORS) ? 0.55 : (isBasaltNether ? 0.35 : 0.12);
            } else {
                windFactor = data.cachedOpenSides * (data.cachedHasRoof ? 0.20 : 0.72);
                if (y > 95) windFactor += Mth.clamp((y - 95) / 80.0, 0.0, 0.55);
                if ((localRaining || localSnowing) && data.shelterKind == ShelterKind.OPEN) windFactor += isStorm ? 0.55 : 0.25;
                if (isOceanOrRiver || isBeach) windFactor += 0.22;
                if (inVessel && player.getVehicle() != null && player.getVehicle().getDeltaMovement().horizontalDistanceSqr() > 0.01) {
                    windFactor += 0.40;
                }
                if (player.isFallFlying()) windFactor += 1.0;
                // Sable/Aeronautics open-deck airship breeze vs enclosed cabin
                if (data.cachedInSableShip && data.shelterKind != ShelterKind.INDOORS) {
                    windFactor += 0.35;
                }
            }
            windFactor = Math.max(0.0, windFactor - data.armorWindBlock * (1.0 - data.cachedShelter));
            windFactor += data.cachedFanWind;
            data.lastWindFactor = Mth.clamp(windFactor, 0.0, 1.8);

            if (localRaining && !data.wasRaining && data.shelterKind == ShelterKind.OPEN && data.loginTicks > 100) {
                TemperatureEffects.whisper(player, data, "first_rain_drops", 0x9ACBF0, 2400, false);
            }
            data.wasRaining = localRaining;

            // 7. Water Entry, Hot Springs, Fire Flash-Evaporation & Nether Drying
            double outdoorAmbient = ambientC + seasonOffset + timeOffset + altOffset;
            boolean currentlyOnFire = player.isOnFire();
            data.cachedBurningNow = currentlyOnFire || player.isInLava() || data.cachedLavaProx > 0.60;

            // Thermal Shock restricted to genuine harsh jumps (dimension/biome extreme or icy plunge)
            if (TemperatureConfig.COMMON.enableThermalShock.get() && data.graceTicks == 0 && data.loginTicks > 120) {
                double jump = outdoorAmbient - data.recentAmbientAvg;
                if (Math.abs(jump) >= 22.0 && data.shelterKind == ShelterKind.OPEN && data.shockTicks < 100) {
                    data.shockTicks = 600;
                    data.shockSign = jump < 0 ? -1 : 1;
                    String shockKey = jump < 0 ? "thermal_shock_cold"
                            : (data.acclimation < -0.25 ? "thermal_shock_hot_adapted" : "thermal_shock_hot");
                    TemperatureEffects.whisper(player, data, shockKey,
                            jump < 0 ? 0x74C8FF : 0xFF8C42, 1800, false);
                }
            }
            if (data.loginTicks <= 40) {
                data.recentAmbientAvg = outdoorAmbient;
            } else {
                data.recentAmbientAvg += (outdoorAmbient - data.recentAmbientAvg) * 0.0006;
            }

            if (inWater) {
                if (!data.wasInWater) {
                    if (currentlyOnFire || data.wasOnFire) {
                        data.bodyTemp = Math.max(37.2, data.bodyTemp - 0.30);
                        data.setScenarioMoment("Extinguished!", 70);
                        if (TemperatureConfig.COMMON.enableParticles.get()) {
                            level.sendParticles(ParticleTypes.CLOUD, player.getX(), player.getY() + 1.0, player.getZ(), 10, 0.35, 0.3, 0.35, 0.04);
                        }
                        if (TemperatureConfig.COMMON.enableDangerSound.get()) {
                            level.playSound(null, pos, SoundEvents.FIRE_EXTINGUISH, SoundSource.PLAYERS, 0.30f, 1.1f);
                        }
                        TemperatureEffects.whisper(player, data, "extinguished_steam", 0xD8ECF8, 900, false);
                    } else if (heatedBath) {
                        TemperatureEffects.whisper(player, data, "hot_spring_bath", 0xF5CFA0, 1800, false);
                    } else if (gimmicks && data.bodyTemp >= 38.6) {
                        data.bodyTemp = Math.max(37.4, data.bodyTemp - 0.45);
                        data.setComfort(2, 480);
                        data.setScenarioMoment("Instant Relief", 80);
                        if (TemperatureConfig.COMMON.enableParticles.get()) {
                            level.sendParticles(ParticleTypes.CLOUD, player.getX(), player.getY() + 1.0, player.getZ(), 8, 0.35, 0.25, 0.35, 0.03);
                        }
                        if (TemperatureConfig.COMMON.enableDangerSound.get()) {
                            level.playSound(null, pos, SoundEvents.FIRE_EXTINGUISH, SoundSource.PLAYERS, 0.22f, 1.3f);
                        }
                        TemperatureEffects.whisper(player, data, "instant_relief", 0x6BE8D8, 1200, false);
                    } else if (gimmicks && outdoorAmbient < 8.0 && data.bodyTemp >= 36.2) {
                        data.bodyTemp = Math.max(34.5, data.bodyTemp - 0.35);
                        data.setScenarioMoment("Cold Shock!", 80);
                        if (TemperatureConfig.COMMON.enableParticles.get()) {
                            level.sendParticles(ParticleTypes.SNOWFLAKE, player.getX(), player.getY() + 1.2, player.getZ(), 6, 0.3, 0.2, 0.3, 0.02);
                        }
                        if (TemperatureConfig.COMMON.enableDangerSound.get()) {
                            level.playSound(null, pos, SoundEvents.PLAYER_HURT_FREEZE, SoundSource.PLAYERS, 0.22f, 1.15f);
                        }
                        TemperatureEffects.whisper(player, data, "cold_shock", 0x78CCFF, 1200, false);
                    } else if (ambientC < 0.0) {
                        TemperatureEffects.whisper(player, data, "icy_swim", 0x8CD6FF, 1800, false);
                    } else if (outdoorAmbient < 12.0) {
                        TemperatureEffects.whisper(player, data, "cold_swim", 0x78B8F0, 1800, false);
                    }
                }
                if (heatedBath && TemperatureConfig.COMMON.enableParticles.get() && player.tickCount % 18 == 0) {
                    level.sendParticles(ParticleTypes.CLOUD, player.getX(), player.getY() + 0.85, player.getZ(), 1, 0.35, 0.15, 0.35, 0.015);
                }
                data.wasInWater = true;
                data.wasInHotSpring = heatedBath;
                data.postSwimTicks = 0;
                data.wetness = Math.min(1.0, data.wetness + 0.55 * dt);
            } else {
                if (data.wasInWater) {
                    data.wasInWater = false;
                    if (data.wasInHotSpring && gimmicks) {
                        data.setComfort(1, 500);
                        data.setScenarioMoment("Steamed & Relaxed", 90);
                        TemperatureEffects.whisper(player, data, "steamed_relaxed", 0xF5D4A0, 1600, false);
                    } else if (data.wetness > 0.22) {
                        data.postSwimTicks = 300;
                        if (gimmicks && data.lastWindFactor > 0.30 && data.cachedCampfireProx < 0.2) {
                            if (outdoorAmbient < 14.0) TemperatureEffects.whisper(player, data, "post_swim_chill", 0x7AC8F2, 1200, false);
                            else if (isBeach) TemperatureEffects.whisper(player, data, "beach_breeze", 0x8AD4F0, 1200, false);
                            else TemperatureEffects.whisperVariant(player, data, "post_swim_wind", "post_swim_wind_2", 0x7AC8F2, 1200);
                        }
                    }
                    data.wasInHotSpring = false;
                }
                if (currentlyOnFire || player.isInLava()) {
                    if (data.wetness > 0.15 && TemperatureConfig.COMMON.enableParticles.get()) {
                        level.sendParticles(ParticleTypes.CLOUD, player.getX(), player.getY() + 1.0, player.getZ(), 4, 0.25, 0.25, 0.25, 0.03);
                    }
                    data.wetness = Math.max(0.0, data.wetness - 0.85 * dt);
                } else if (inRain) {
                    data.wetness = Math.min(1.0, data.wetness + 0.12 * dt);
                    if (isStorm) TemperatureEffects.whisper(player, data, "soaked_storm", 0x7BAEE0, 2000, false);
                    else if (outdoorAmbient < 14.0) TemperatureEffects.whisper(player, data, "chilled_rain", 0x84C2EE, 2000, false);
                    else TemperatureEffects.whisper(player, data, "warm_rain_walk", 0x9ED8E8, 2200, false);
                } else {
                    if (inSnow) {
                        data.wetness = Math.min(0.45, data.wetness + 0.02 * dt);
                        TemperatureEffects.whisper(player, data, isStorm ? "blizzard_walk" : "falling_snow", 0xBCE0FF, 2200, false);
                    }
                    double sunDry = (!data.cachedHasShade && !globalRaining && sunWave > 0.2 && !data.cachedHasRoof) ? 0.018 : 0.0;
                    double totalHeatDry = data.cachedCampfireHeat + data.cachedLavaHeat + data.cachedFireHeat + data.cachedMildHeat;
                    double netherEvap = isNether ? 0.22 : (isDesert && sunWave > 0.3 ? 0.04 : 0.0);
                    double homeHearthDry = data.cachedHomeHearth ? 0.020 : 0.0;
                    double drySpeed = 0.018 + sunDry + netherEvap + homeHearthDry
                            + totalHeatDry * 0.022 + data.cachedShelter * 0.010 + data.lastWindFactor * 0.012;
                    if (isNether && data.wetness > 0.25) {
                        TemperatureEffects.whisper(player, data, "nether_steam_dry", 0xE8D8C8, 1200, false);
                        if (TemperatureConfig.COMMON.enableParticles.get() && player.tickCount % 12 == 0) {
                            level.sendParticles(ParticleTypes.CLOUD, player.getX(), player.getY() + 0.9, player.getZ(), 1, 0.25, 0.25, 0.25, 0.02);
                        }
                    }
                    data.wetness = Math.max(0.0, data.wetness - drySpeed * dt);
                    if (sunDry > 0.0 && data.wetness > 0.25 && outdoorAmbient > 18.0) {
                        TemperatureEffects.whisper(player, data, "sun_drying", 0xE8D998, 2400, false);
                    }
                }
            }

            // 8. Trapped Room Air, Chimney Flue, Suction Fan Venting & Doorway Leakage
            boolean enclosed = (data.shelterKind == ShelterKind.INDOORS || data.shelterKind == ShelterKind.CAVE);
            boolean hasDomesticHeat = data.cachedCampfireProx > 0.15 || data.cachedSoulCampfireProx > 0.15
                    || data.cachedStoveProx > 0.15 || data.cachedFurnace || data.cachedSmoker
                    || data.cachedBlastFurnace || data.cachedBlazeBurner || data.cachedHeatingCask;
            double shelter = Mth.clamp(data.cachedShelter * TemperatureConfig.COMMON.shelterStrength.get(), 0.0, 0.88);
            double shelteredBase = isNether
                    ? Mth.lerp(shelter * 0.58, outdoorAmbient, 30.0)
                    : (isEnd ? Mth.lerp(shelter * 0.72, outdoorAmbient, 17.5)
                    : Mth.lerp(shelter * 0.68, outdoorAmbient, 20.5));

            double leakPull = 0.0;
            if (!enclosed) {
                if (data.shelterKind == ShelterKind.OPEN || data.shelterKind == ShelterKind.TREE_SHADE) {
                    data.roomTempOffset = 0.0;
                    data.indoorHeatBuildup = 0.0;
                    data.wasStuffy = false;
                } else {
                    data.roomTempOffset *= Math.pow(0.90, dt * 20.0);
                    data.indoorHeatBuildup = Math.max(0.0, data.indoorHeatBuildup - 0.35 * dt);
                }
            } else {
                double seal = 1.0 - Mth.clamp(data.cachedOpeningLeak, 0.0, 1.0);
                double effectiveVent = Mth.clamp(data.cachedVentilation
                        + (data.cachedChimneyFlue ? 0.55 : 0.0)
                        + (data.cachedFanSuctionVent ? 0.65 : 0.0), 0.0, 1.0);
                double trapFactor = Mth.clamp(1.0 - effectiveVent, 0.0, 1.0);

                if (hasDomesticHeat) {
                    double soulDamp = (data.cachedSoulCampfireProx > 0.15 && data.cachedCampfireProx < 0.15) ? 0.55 : 1.0;
                    double targetBuildup = (data.cachedChimneyFlue || data.cachedFanSuctionVent)
                            ? 0.18 * soulDamp
                            : Mth.clamp((0.24 + trapFactor * 0.76) * soulDamp, 0.0, 1.0);
                    data.indoorHeatBuildup += (targetBuildup - data.indoorHeatBuildup) * (0.045 * dt);
                    double targetRoom = 6.2 * (0.42 + seal * 0.58) * soulDamp;
                    data.roomTempOffset += (targetRoom - data.roomTempOffset) * ((0.035 + (1.0 - seal) * 0.04) * dt);

                    if (data.wasStuffy && effectiveVent >= 0.62) {
                        data.wasStuffy = false;
                        data.indoorHeatBuildup *= 0.45;
                        data.freshAirTicks = 160;
                        if (TemperatureConfig.COMMON.enableComfortRewards.get()) {
                            player.addEffect(new MobEffectInstance(MobEffects.DIG_SPEED, 120, 0, true, false, true));
                        }
                        TemperatureEffects.whisper(player, data,
                                data.cachedFanSuctionVent ? "create_fan_suction_vent" : "fresh_air_vented",
                                0x9BE8E0, 1600, false);
                    }
                    if (data.indoorHeatBuildup > 0.72) data.wasStuffy = true;

                    if (gimmicks && trapFactor > 0.55 && data.indoorHeatBuildup > 0.72) {
                        TemperatureEffects.whisper(player, data, data.indoorHeatBuildup > 0.86 ? "needs_vent" : "stuffy_hearth", 0xE8B968, 2200, false);
                        if (TemperatureConfig.COMMON.enableParticles.get() && player.tickCount % 38 == 0) {
                            level.sendParticles(ParticleTypes.CAMPFIRE_COSY_SMOKE, player.getX(), player.getEyeY() + 0.9, player.getZ(), 1, 0.5, 0.1, 0.5, 0.006);
                        }
                    } else if (data.cachedChimneyFlue) {
                        TemperatureEffects.whisper(player, data, "chimney_vented", 0xE6D8C0, 3600, false);
                    } else if (effectiveVent > 0.72) {
                        TemperatureEffects.whisper(player, data, "vented_hearth", 0xD8E2D0, 3200, false);
                    }
                } else {
                    data.indoorHeatBuildup = Math.max(0.0, data.indoorHeatBuildup - (0.06 + effectiveVent * 0.12) * dt);
                    if (data.indoorHeatBuildup < 0.45) data.wasStuffy = false;
                    if (outdoorAmbient < 8.0) {
                        double coldGoal = Mth.clamp((outdoorAmbient - 15.0) * 0.38, -7.5, -1.0);
                        double rate = (0.014 + data.cachedOpeningLeak * 0.085) * dt;
                        data.roomTempOffset += (coldGoal - data.roomTempOffset) * rate;
                        if (data.roomTempOffset < -2.2 && seal > 0.65) {
                            TemperatureEffects.whisper(player, data, "trapped_chill", 0x9AC8EA, 3200, false);
                        } else if (data.roomTempOffset > 1.2 && seal > 0.65) {
                            TemperatureEffects.whisper(player, data, "trapped_warmth", 0xF0CA82, 3200, false);
                        }
                    } else if (outdoorAmbient > 28.0) {
                        double coolGoal = Mth.clamp((22.0 - outdoorAmbient) * 0.55, -6.5, -1.0);
                        double rate = (0.025 + data.cachedOpeningLeak * 0.06) * dt;
                        data.roomTempOffset += (coolGoal - data.roomTempOffset) * rate;
                        if (data.roomTempOffset < -2.0 && seal > 0.65) {
                            TemperatureEffects.whisper(player, data, "cool_indoors", 0x9BDCD4, 3400, false);
                        }
                    } else {
                        data.roomTempOffset += (0.0 - data.roomTempOffset) * (0.04 * dt);
                    }
                }
                data.roomTempOffset = Mth.clamp(data.roomTempOffset, -7.5, 6.5);

                if (data.cachedOpeningLeak > 0.15) {
                    double roomAir = shelteredBase + data.roomTempOffset;
                    double airDelta = outdoorAmbient - roomAir;
                    leakPull = airDelta * data.cachedOpeningLeak * 0.44;
                    if (airDelta < -2.5) {
                        String key = data.cachedOpenDoor ? "open_door_draft" : (data.roomTempOffset > 1.0 ? "warm_escape" : "cold_leak");
                        TemperatureEffects.whisper(player, data, key, 0x9ACCEB, 2200, false);
                    } else if (airDelta > 2.5) {
                        TemperatureEffects.whisper(player, data, "hot_draft", 0xF0B274, 2200, false);
                    }
                }
            }
            data.dbgRoomAir = shelteredBase + data.roomTempOffset;
            data.dbgLeakPull = leakPull;
            double shelteredAmbient = shelteredBase + data.roomTempOffset + leakPull;

            // 9. Realistic Acclimatization Drift
            if (TemperatureConfig.COMMON.enableAcclimatization.get()) {
                double speedMult = TemperatureConfig.COMMON.acclimationSpeedMultiplier.get();
                boolean realExposure = !enclosed || isNether || isEnd || (data.roomTempOffset < -2.0 || data.roomTempOffset > 3.0);
                if (realExposure && speedMult > 0.0) {
                    if (outdoorAmbient < 6.0) {
                        double str = Mth.clamp((6.0 - outdoorAmbient) / 14.0, 0.35, 1.5);
                        data.acclimation = Math.max(-1.0, data.acclimation - 0.000012 * str * speedMult);
                    } else if (outdoorAmbient > 27.5) {
                        double str = Mth.clamp((outdoorAmbient - 27.5) / 14.0, 0.35, 1.5);
                        data.acclimation = Math.min(1.0, data.acclimation + 0.000012 * str * speedMult);
                    } else {
                        data.acclimation += (0.0 - data.acclimation) * (0.0000025 * speedMult);
                    }
                } else {
                    data.acclimation += (0.0 - data.acclimation) * (0.0000018 * speedMult);
                }
                data.acclimation = Mth.clamp(data.acclimation, -1.0, 1.0);
            } else {
                data.acclimation = 0.0;
            }

            // 10. Wetness + Evaporative Wind Chill (Hot Springs override cold water chill!)
            double wetnessEffect = 0.0;
            if (data.wetness > 0.01) {
                double wetScale = data.wetness * TemperatureConfig.COMMON.wetnessStrength.get();
                if (heatedBath) {
                    wetnessEffect = +7.5; // warm thermal spring / bathhouse!
                } else if (inWater) {
                    wetnessEffect = (isOceanOrRiver && ambientC < 5.0 ? -15.0 : -11.0) * wetScale;
                } else {
                    double windBoost = 0.55 + data.lastWindFactor * 0.72;
                    if (shelteredAmbient < 24.5) wetnessEffect = -8.2 * wetScale * windBoost * (1.0 - shelter * 0.52);
                    else if (shelteredAmbient > 27.5) {
                        double evapStrength = (0.55 + dryness * 0.65) * (0.75 + data.lastWindFactor * 0.55);
                        wetnessEffect = -10.5 * wetScale * evapStrength;
                        if (isDesert && data.wetness > 0.25) TemperatureEffects.whisper(player, data, "desert_evap", 0x8CDCE0, 2400, false);
                    } else if (data.postSwimTicks > 0 || data.lastWindFactor > 0.35) {
                        wetnessEffect = -4.8 * wetScale * windBoost;
                    }
                }
            }
            data.dbgWetnessEffect = wetnessEffect;

            // 11. Hearth, Home Hearth & Multiplayer Huddle
            boolean hasRealCampfire = data.cachedCampfireProx > 0.18 || data.cachedSoulCampfireProx > 0.18;
            boolean hasDomesticWarmth = hasRealCampfire || data.cachedStoveProx > 0.18
                    || data.cachedFurnace || data.cachedSmoker || data.cachedBlazeBurner || data.cachedHeatingCask;
            boolean rainyHearth = data.shelterKind == ShelterKind.INDOORS && hasDomesticWarmth && localRaining && !inWater;
            boolean snowyHearth = data.shelterKind == ShelterKind.INDOORS && hasDomesticWarmth && localSnowing && !inWater;
            boolean huddle = hasRealCampfire && data.cachedNearbyPlayers > 0 && !inWater;
            data.cachedHuddleActive = huddle;

            boolean stillOrCrouch = crouching || player.getDeltaMovement().horizontalDistanceSqr() < 0.002;
            boolean warmingHandsNow = gimmicks && (data.cachedCampfireProx > 0.42 || data.cachedSoulCampfireProx > 0.42 || data.cachedStoveProx > 0.42)
                    && !inWater && stillOrCrouch;

            if (warmingHandsNow) {
                data.warmingHandsTicks++;
                if (data.warmingHandsTicks == 50) {
                    int bonus = data.cachedNearbyPlayers > 0 ? 220 : 0;
                    data.setComfort(1, 600 + bonus);
                    if (data.cachedSoulCampfireProx > data.cachedCampfireProx) {
                        TemperatureEffects.whisper(player, data, "soul_flame", 0x82D8F2, 1500, false);
                    } else {
                        TemperatureEffects.whisperVariant(player, data, "warming_hands", "warming_hands_2", 0xF0AC56, 1500);
                    }
                    if (TemperatureConfig.COMMON.enableDangerSound.get()) {
                        level.playSound(null, pos, SoundEvents.CAMPFIRE_CRACKLE, SoundSource.BLOCKS, 0.30f, 1.0f);
                    }
                }
                if (huddle) {
                    TemperatureEffects.whisper(player, data, "shared_campfire", 0xF5BE74, 3000, false);
                }
            } else {
                data.warmingHandsTicks = 0;
            }

            if (data.cachedHomeHearth && TemperatureConfig.COMMON.enableComfortRewards.get()) {
                if (data.comfortType == 0 || data.comfortTicks < 100) data.setComfort(3, 420);
                TemperatureEffects.whisper(player, data, "home_hearth", 0xF5C87A, 3200, false);
            } else if (rainyHearth && TemperatureConfig.COMMON.enableComfortRewards.get()) {
                if (data.comfortType == 0 || data.comfortTicks < 100) data.setComfort(3, 380);
                TemperatureEffects.whisper(player, data, "rainy_hearth", 0xF0BE6E, 2600, false);
            } else if (snowyHearth && TemperatureConfig.COMMON.enableComfortRewards.get()) {
                if (data.comfortType == 0 || data.comfortTicks < 100) data.setComfort(4, 380);
                TemperatureEffects.whisper(player, data, "snowy_hearth", 0xD2EAFF, 2600, false);
            }
            if (data.shelterKind == ShelterKind.INDOORS && data.cachedNearbyPlayers > 0 && (localRaining || localSnowing || outdoorAmbient < 6.0)) {
                TemperatureEffects.whisper(player, data, "shared_shelter", 0xD8C6A0, 3200, false);
            }

            // Alcohol detection from Brewin' And Chewin' Tipsy effect
            if (TemperatureConfig.COMMON.enableAlcoholEffects.get() && TemperatureCompat.hasTipsyEffect(player) && data.alcoholTicks < 40) {
                data.alcoholTicks = 120;
            }

            // 12. Contextual whispers
            contextualWhispers(player, data, isNether, isEnd, isDesert, isColdDesert, isBadlands, isSnowyBadlands,
                    isSavanna, isJungle, isSwamp, isVolcanic, isHotSprings, isGlacial, isOasis, isMushroom, isCherry, isAcacia,
                    isDeepDark, isLushCave, isDripstone, isSoulNether, isWarpedNether, isCrimsonNether, isBasaltNether,
                    isInfernoNether, isVisceralNether, isCrystalNether, isEndSulfur, isEndLush, isEndCrystal, isEndSmall,
                    isEndHighlands, isEndChorus, localRaining, localSnowing, isStorm, inWater, sunWave, dayTick,
                    outdoorAmbient, y, stillOrCrouch, hasRealCampfire);

            // 13. Activity, Held Items, Tiered Curios Belt Lantern & Block/Fan Sums
            double activityOffset = (player.isSprinting() ? 2.5 : 0.0) + (player.swinging ? 1.2 : 0.0);
            if (player.isSprinting() && outdoorAmbient < 8.0 && data.bodyTemp < 36.2) {
                TemperatureEffects.whisper(player, data, "exercise_warmth", 0xE6C68C, 2600, false);
            }
            if (!inWater && data.lastWindFactor > 0.85 && !data.cachedHasRoof && shelteredAmbient < 18.0) {
                activityOffset -= 1.8 * (data.lastWindFactor - 0.75);
            }
            if (player.isFallFlying()) {
                activityOffset += (shelteredAmbient < 25.0 ? -4.2 : -3.0);
                TemperatureEffects.whisper(player, data, "elytra_wind", 0xA8D4F5, 2200, false);
            }
            if (stillOrCrouch && (data.cachedHasShade || inVessel) && shelteredAmbient > 26.0) {
                activityOffset -= 1.4;
                TemperatureEffects.whisper(player, data, "rest_in_shade", 0x9CD4BE, 2600, false);
            }

            // Muted belt lantern in scorching deserts/Nether/underwater so it doesn't cook you!
            double curiosWarmth = (inWater || isNether || outdoorAmbient > 29.0)
                    ? 0.0 : TemperatureCompat.getCuriosWarmthBonus(player);
            double heldNet = Mth.clamp(
                    getHeldWarmth(player.getMainHandItem())
                            + getHeldWarmth(player.getOffhandItem()) * 0.7
                            + curiosWarmth,
                    -2.5, 2.8);
            if (heldNet <= -1.2 && data.bodyTemp > 37.3) {
                TemperatureEffects.whisper(player, data, "ice_pack", 0x98DCFF, 2000, false);
            } else if (curiosWarmth > 0.5 && (outdoorAmbient < 12.0 || y < 48)) {
                TemperatureEffects.whisper(player, data, "belt_lantern_warm", 0xF2CA7E, 2600, false);
            } else if (heldNet >= 1.2 && (outdoorAmbient < 13.0 || y < 48)) {
                boolean hasLava = player.getMainHandItem().is(Items.LAVA_BUCKET) || player.getOffhandItem().is(Items.LAVA_BUCKET);
                TemperatureEffects.whisper(player, data, hasLava ? "lava_bucket_warm" : (y < 48 ? "torch_cave" : "lantern_pocket"), 0xF2C278, 2200, false);
            }
            activityOffset += heldNet;
            data.dbgActivity = activityOffset;

            double strongHeat = Math.min(26.0, data.cachedLavaHeat + data.cachedFireHeat + data.cachedCampfireHeat + data.cachedMagmaHeat);
            double mildHeat = Math.min(4.8, data.cachedMildHeat);
            double blockNet = (strongHeat + mildHeat - Math.min(9.5, data.cachedColdHeat)) * TemperatureConfig.COMMON.blockHeatStrength.get();
            if (warmingHandsNow) blockNet += 2.2 + (huddle ? 1.0 : 0.0);
            else if (huddle && outdoorAmbient < 12.0) blockNet += 0.5;
            if (data.cachedOnBisonFur && data.shelterKind == ShelterKind.INDOORS && shelteredAmbient < 18.0) {
                blockNet += 1.2;
            }
            data.dbgBlockNet = blockNet;

            double fanEffect = data.cachedFanHeat;
            data.dbgFanEffect = fanEffect;

            // Armor material insulation + Alex's Mobs gear + Enchantment synergies
            double armorEffect = 0.0;
            double enchantEffect = 0.0;
            data.armorStatus = 0;
            if (TemperatureConfig.COMMON.enableArmorInsulation.get()) {
                double baseAir = shelteredAmbient + wetnessEffect + blockNet + fanEffect;
                if (baseAir < 18.0 && data.armorColdBonus > 0.05) {
                    double applied = Math.min(data.armorColdBonus, 18.0 - baseAir);
                    armorEffect += applied;
                    if (applied >= 1.0) data.armorStatus = 1;
                }
                if (TemperatureConfig.COMMON.enableMetalSunHeat.get()
                        && data.armorMetalSunHeat > 0.05
                        && !isNether && !isEnd && !globalRaining
                        && !data.cachedHasShade && !data.cachedHasRoof
                        && sunWave > 0.35 && outdoorAmbient > 26.0) {
                    double applied = data.armorMetalSunHeat * sunWave;
                    armorEffect += applied;
                    data.armorStatus = 2;
                    TemperatureEffects.whisper(player, data, "metal_sun_heat", 0xF0A862, 3000, false);
                }
                if (data.armorNetherShield > 0.05 && (isNether || data.cachedLavaProx > 0.30)) {
                    armorEffect -= data.armorNetherShield;
                    data.armorStatus = 3;
                }
                if (Math.abs(data.alexGearShift) > 0.1) {
                    double shift = computeAlexGearEffect(data, baseAir, isDesert, isBadlands, isSwamp, inSnow, isGlacial);
                    armorEffect += shift;
                    if (shift <= -0.8) data.armorStatus = (data.hasRoadrunnerBoots && (isDesert || isBadlands)) ? 5 : 4;
                }
            }
            data.dbgArmorEffect = armorEffect;

            if (TemperatureConfig.COMMON.enableEnchantmentSynergy.get()) {
                double preEnchAir = shelteredAmbient + wetnessEffect + blockNet + fanEffect + armorEffect;
                if (data.enchantHeatShield > 0.05 && (isNether || preEnchAir > 26.5 || data.cachedLavaProx > 0.25)) {
                    enchantEffect -= Math.min(data.enchantHeatShield, Math.max(0.0, preEnchAir - 22.0));
                }
                if (data.enchantColdComfort > 0.05 && preEnchAir < 16.0) {
                    enchantEffect += Math.min(data.enchantColdComfort, 16.0 - preEnchAir);
                }
            }
            data.dbgEnchantEffect = enchantEffect;

            // Acclimatization felt tolerance shift
            double acclimEffect = 0.0;
            double roughAir = shelteredAmbient + wetnessEffect + activityOffset + blockNet + fanEffect + armorEffect + enchantEffect;
            if (TemperatureConfig.COMMON.enableAcclimatization.get() && Math.abs(data.acclimation) > 0.05) {
                if (data.acclimation < 0 && roughAir < 16.0) {
                    acclimEffect = Math.min(-data.acclimation * 3.8, 16.0 - roughAir);
                } else if (data.acclimation > 0 && roughAir > 27.0) {
                    acclimEffect = -Math.min(data.acclimation * 3.8, roughAir - 27.0);
                }
            }
            data.dbgAcclimEffect = acclimEffect;

            // Alcohol vasodilation
            double alcoholFeel = 0.0;
            if (data.alcoholTicks > 0 && TemperatureConfig.COMMON.enableAlcoholEffects.get()) {
                alcoholFeel = 0.75;
                if (roughAir < 8.0) {
                    alcoholFeel -= 1.8;
                    TemperatureEffects.whisper(player, data, "alcohol_cold_loss", 0xE89B78, 1800, false);
                }
            }

            // Hazards (Leather boots block powder snow trap!)
            double hazardOffset = 0.0, hazardSpeed = 1.0;
            boolean directHazardTouch = player.isInLava() || currentlyOnFire || (player.isInPowderSnow && !data.hasInsulatedBoots);
            if (player.isInLava()) { hazardOffset += 30.0; hazardSpeed = 12.0; }
            else if (currentlyOnFire) { hazardOffset += 18.0; hazardSpeed = 5.0; }
            if (player.isInPowderSnow) {
                if (data.hasInsulatedBoots) {
                    hazardOffset -= 2.5;
                    TemperatureEffects.whisper(player, data, "leather_boots_snow", 0xB8E0F8, 2400, false);
                } else {
                    hazardOffset -= 18.0;
                    hazardSpeed = 4.0;
                }
            }
            // Cancel corpse-run grace early only if player walks directly into lethal lava/fire/powder snow
            if (data.corpseRunGrace && directHazardTouch) {
                data.corpseRunGrace = false;
                data.graceTicks = 0;
            }

            double perceivedAmbient = roughAir + acclimEffect + alcoholFeel + hazardOffset;
            data.dbgAmbient = perceivedAmbient;

            if (data.cachedLavaProx > 0.35 && perceivedAmbient < 24.0) {
                perceivedAmbient = Mth.lerp(Mth.clamp((data.cachedLavaProx - 0.35) / 0.45, 0.0, 1.0), perceivedAmbient, 30.0);
            }

            double rawTarget;
            if (perceivedAmbient >= 16.0 && perceivedAmbient <= 27.0) {
                rawTarget = Mth.lerp((perceivedAmbient - 16.0) / 11.0, 36.65, 37.35);
            } else if (perceivedAmbient < 16.0) {
                rawTarget = 36.65 - Math.pow((16.0 - perceivedAmbient) / 4.0, 1.24);
            } else {
                rawTarget = 37.35 + Math.pow((perceivedAmbient - 27.0) / 5.2, 1.18);
            }
            double armorStab = Mth.clamp(data.armorColdBonus * 0.015, 0.0, 0.12);
            double targetCore = Mth.lerp(armorStab, rawTarget, TemperatureState.NEUTRAL_C);
            targetCore += Math.sin(((dayTick - 3000L) / 24000.0) * Math.PI * 2.0) * 0.25;

            double thirstRatio = TemperatureCompat.pollThirstRatioAndDrinkCheck(player, data, inRain);
            boolean starving = player.getFoodData().getFoodLevel() <= 4;
            boolean dehydrated = thirstRatio < 0.30;

            boolean directHazard = hazardSpeed > 1.1 || data.cachedLavaProx > 0.45 || (inWater && !heatedBath && ambientC < 0.0) || isNether;
            if (!directHazard) targetCore = Mth.clamp(targetCore, starving ? 32.8 : 33.8, dehydrated ? 40.7 : 39.7);
            if (inWater && player.hasEffect(MobEffects.CONDUIT_POWER)) {
                targetCore = Mth.clamp(targetCore, 36.2, 37.6);
                TemperatureEffects.whisper(player, data, "conduit_steady", 0x76E4E8, 3600, false);
            }

            // Drink/Spicy buffers + separate mild Hearty Meal warmth
            if (data.mealTicks > 0) targetCore += 0.55;
            if (data.foodBuffTicks > 0) {
                data.foodBuffTicks--;
                targetCore += data.foodBuffTemp;
                if (data.foodBuffTicks == 0) {
                    if (data.spicyPhase2Ticks > 0) {
                        data.setFoodBuff(5, -0.95, data.spicyPhase2Ticks);
                        data.spicyPhase2Ticks = 0;
                        data.setScenarioMoment("Spicy Sweat", 70);
                        TemperatureEffects.whisper(player, data, "spicy_sweat", 0x7CD8E8, 900, false);
                    } else {
                        data.foodBuffTemp = 0.0;
                        data.foodBuffKind = 0;
                    }
                }
            }
            if (data.bedWarmthTicks > 0 && targetCore < 36.8) targetCore = Mth.lerp(0.65, targetCore, 37.0);
            if (heatedBath && targetCore < 37.0) targetCore = Mth.lerp(0.45, targetCore, 37.1);
            if (data.comfortTicks > 0) {
                data.comfortTicks--;
                if (data.comfortType == 1 && targetCore < 36.5) targetCore += 0.7;
                else if (data.comfortType == 2 && targetCore > 37.4) targetCore -= 1.25;
                else if ((data.comfortType == 3 || data.comfortType == 4) && (targetCore < 36.5 || targetCore > 37.6)) {
                    targetCore = Mth.lerp(0.35, targetCore, 37.0);
                }
            } else {
                data.comfortType = 0;
            }

            targetCore = Mth.clamp(targetCore, 27.5, 43.2);
            if (player.hasEffect(MobEffects.FIRE_RESISTANCE) && targetCore > 38.8) targetCore = 38.8;
            data.targetTemp = targetCore;

            // 14. Thermal inertia & adaptation modifiers
            double diff = targetCore - data.bodyTemp;
            double baseRate = (data.bodyTemp >= 36.0 && data.bodyTemp <= 37.8)
                    ? 0.065 + Math.min(0.08, Math.abs(diff) * 0.02)
                    : 0.045 + Math.min(0.07, Math.abs(diff) * 0.015);
            if (!directHazard) {
                if (diff < 0 && data.bodyTemp < 35.6 && !starving) baseRate *= (data.bodyTemp < 34.2 ? 0.22 : 0.42);
                else if (diff > 0 && data.bodyTemp > 38.3 && !dehydrated) baseRate *= (data.bodyTemp > 39.5 ? 0.22 : 0.42);
            }
            if ((data.bodyTemp < 36.2 && diff > 0) || (data.bodyTemp > 37.8 && diff < 0)) baseRate *= 1.55;
            if (warmingHandsNow && diff > 0) baseRate *= (huddle ? 1.65 : 1.35);
            if (inWater && !heatedBath && diff < 0) baseRate *= 2.0;

            if (TemperatureConfig.COMMON.enableAcclimatization.get()) {
                if (data.acclimation < -0.25 && diff > 0 && perceivedAmbient > 27.0) {
                    baseRate *= 1.0 + (-data.acclimation * 0.35);
                } else if (data.acclimation > 0.25 && diff < 0 && perceivedAmbient < 16.0) {
                    baseRate *= 1.0 + (data.acclimation * 0.35);
                }
            }
            if (data.shockTicks > 0 && ((data.shockSign < 0 && diff < 0) || (data.shockSign > 0 && diff > 0))) {
                baseRate *= 1.35;
            }
            if (data.alcoholTicks > 0 && diff < 0 && perceivedAmbient < 8.0) {
                baseRate *= 1.35;
            }
            baseRate *= hazardSpeed * TemperatureConfig.COMMON.tempChangeSpeedMultiplier.get();

            if (data.graceTicks > 0) {
                data.graceTicks--;
                if (hazardSpeed <= 1.1) baseRate *= (data.corpseRunGrace ? 0.20 : 0.35);
                if (data.graceTicks == 0) {
                    data.corpseRunGrace = false;
                    if (!data.graceEndedAnnounced) {
                        data.graceEndedAnnounced = true;
                        TemperatureEffects.whisper(player, data, "grace_period_end", 0xC8D4E0, 6000, false);
                    }
                }
            }

            double maxStep = baseRate * dt;
            if (player.hasEffect(MobEffects.FIRE_RESISTANCE) && data.bodyTemp > 38.8 && diff < 0) {
                maxStep = Math.max(maxStep, 0.90 * dt);
            }
            double oldTemp = data.bodyTemp;
            double nextTemp = Math.abs(diff) <= maxStep ? targetCore : data.bodyTemp + Math.signum(diff) * maxStep;
            if (!Double.isFinite(nextTemp)) nextTemp = TemperatureState.NEUTRAL_C;
            data.bodyTemp = nextTemp;
            data.ratePerSec = (data.bodyTemp - oldTemp) / dt;

            double sweatThreshold = (data.acclimation > 0.35) ? 38.85 : 39.2;
            boolean shivNow = data.bodyTemp < 35.0;
            boolean sweatNow = data.bodyTemp >= sweatThreshold;
            if (shivNow && !data.prevShivering) TemperatureEffects.whisper(player, data, "shivering_start", 0x7BC4FF, 1600, false);
            if (sweatNow && !data.prevSweating) TemperatureEffects.whisper(player, data, "sweating_start", 0xF09B54, 1600, false);
            data.prevShivering = shivNow;
            data.prevSweating = sweatNow;

            if (data.bodyTemp < 35.8) data.hadColdStress = true;
            if (data.bodyTemp > 38.2) data.hadHeatStress = true;

            if (TemperatureConfig.COMMON.enableComfortStreaks.get()
                    && data.graceTicks == 0
                    && data.bodyTemp >= 36.5 && data.bodyTemp <= 37.4) {
                data.comfortStreakTicks = Math.min(2400, data.comfortStreakTicks + 1);
                if (data.comfortStreakTicks >= 1200 && !data.comfortStreakActive) {
                    data.comfortStreakActive = true;
                    TemperatureEffects.whisper(player, data, "comfort_streak", 0x8CE8A8, 3600, false);
                }
            } else {
                data.comfortStreakTicks = Math.max(0, data.comfortStreakTicks - 4);
                if (data.comfortStreakTicks == 0) data.comfortStreakActive = false;
            }

            if (TemperatureConfig.COMMON.enableComfortRewards.get()) {
                if (data.hadColdStress && data.bodyTemp >= 36.1) {
                    data.hadColdStress = false;
                    if (hasDomesticWarmth) {
                        data.setComfort(1, 560);
                        TemperatureEffects.whisperVariant(player, data, "hearth_warmth", "hearth_warmth_2", 0xF0AE5A, 1500);
                    } else {
                        TemperatureEffects.whisper(player, data, "recovering_cold", 0xB8E0C0, 1800, false);
                    }
                } else if (data.hadHeatStress && data.bodyTemp <= 37.8) {
                    data.hadHeatStress = false;
                    if (data.cachedHasShade || data.wetness > 0.2) {
                        data.setComfort(2, 520);
                        TemperatureEffects.whisper(player, data, "refreshed", 0x62E6D2, 1500, false);
                    } else {
                        TemperatureEffects.whisper(player, data, "recovering_heat", 0xA8DFD8, 1800, false);
                    }
                }
            }

            if (gimmicks && !inWater && data.wetness > 0.28
                    && (data.cachedCampfireProx > 0.30 || data.cachedLavaProx > 0.30 || data.cachedOpenFireProx > 0.30 || data.cachedStoveProx > 0.30)) {
                TemperatureEffects.whisper(player, data, "drying_fire", 0xD8E8F5, 1400, false);
            }

            boolean holdingFishingRod = player.getMainHandItem().is(Items.FISHING_ROD)
                    || player.getOffhandItem().is(Items.FISHING_ROD);

            data.scenarioTag = resolveScenario(player, data, inWater, heatedBath, inRain, inSnow, localRaining, localSnowing, isStorm,
                    isNether, isEnd, isDesert, isColdDesert, isBadlands, isSnowyBadlands, isSavanna, isJungle, isSwamp,
                    isVolcanic, isHotSprings, isGlacial, isOasis, isCherry, isAcacia, isOceanOrRiver, isBeach,
                    isDeepDark, isLushCave, isDripstone, isSoulNether, isWarpedNether, isCrimsonNether, isBasaltNether,
                    isEndSmall, isEndSulfur, isEndLush, dayTick, sunWave, ambientC, outdoorAmbient, dryness, y,
                    heldNet, rainyHearth, snowyHearth, warmingHandsNow, hasRealCampfire, leakPull, huddle, holdingFishingRod);

            data.envBadgeId = computeEnvBadgeId(data, inWater, isNether, isEnd);
            data.effectHintKey = computeEffectHintKey(player, data, TemperatureState.fromCelsius(data.bodyTemp));
            data.wasOnFire = currentlyOnFire;

            // Breath vapor, sweat & steam particles
            if (TemperatureConfig.COMMON.enableParticles.get()) {
                boolean coldAirBreath = outdoorAmbient < 5.0 && data.shelterKind != ShelterKind.INDOORS && !inWater && !isNether;
                boolean activelyWarming = data.targetTemp >= 36.2 && data.ratePerSec > 0.02;
                boolean activelyCooling = data.targetTemp <= 37.8 && data.ratePerSec < -0.02;
                if ((data.bodyTemp < 34.8 || coldAirBreath) && !activelyWarming && player.tickCount % 36 == 0) {
                    Vec3 look = player.getLookAngle();
                    level.sendParticles(ParticleTypes.CLOUD, player.getX() + look.x * 0.35,
                            player.getEyeY() - 0.12, player.getZ() + look.z * 0.35, 1, 0.04, 0.02, 0.04, 0.008);
                } else if (data.bodyTemp >= sweatThreshold && !activelyCooling && player.tickCount % 28 == 0) {
                    level.sendParticles(ParticleTypes.FALLING_WATER, player.getX(),
                            player.getEyeY() - 0.05, player.getZ(), 1, 0.18, 0.05, 0.18, 0.01);
                } else if (data.wetness > 0.25 && !inWater
                        && (data.cachedCampfireProx > 0.30 || data.cachedLavaProx > 0.30 || data.cachedStoveProx > 0.30)
                        && player.tickCount % 16 == 0) {
                    level.sendParticles(ParticleTypes.CLOUD, player.getX(),
                            player.getY() + 0.9, player.getZ(), 1, 0.22, 0.25, 0.22, 0.015);
                }
            }
        }

        private static double computeAlexGearEffect(TemperatureData.PlayerTempData data, double baseAir,
                                                    boolean isDesert, boolean isBadlands, boolean isSwamp,
                                                    boolean inSnow, boolean isGlacial) {
            double shift = 0.0;
            if (data.alexGearShift < 0) { // froststalker_helmet: cools in heat, slight chill in snow
                if (baseAir > 24.0) shift -= 1.5;
                else if (inSnow || isGlacial || baseAir < 2.0) shift -= 0.8;
            }
            if (data.hasRoadrunnerBoots && (isDesert || isBadlands)) shift -= 1.2;
            if (data.alexGearShift >= 1.0 && (isDesert || isSwamp || isBadlands || baseAir > 25.0)) shift -= 1.5;
            return shift;
        }

        private static int getEnchantLevelSafe(ServerLevel level, ItemStack stack, ResourceKey<Enchantment> key) {
            try {
                Optional<Holder.Reference<Enchantment>> holder = level.registryAccess()
                        .registryOrThrow(Registries.ENCHANTMENT).getHolder(key);
                return holder.map(stack::getEnchantmentLevel).orElse(0);
            } catch (Throwable ignored) {
                return 0;
            }
        }

        private static void updateArmorAndEnchantments(ServerPlayer player, ServerLevel level, TemperatureData.PlayerTempData data) {
            double cold = 0.0, metal = 0.0, netherShield = 0.0, windBlock = 0.0;
            double alexMarker = 0.0;
            int fireProtSum = 0, frostWalkerLvl = 0, respirationLvl = 0;
            boolean leatherBoots = false, roadrunnerBoots = false;

            EquipmentSlot[] slots = {EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET};
            double[] weights = {0.9, 1.4, 1.1, 0.8};
            for (int i = 0; i < slots.length; i++) {
                ItemStack st = player.getItemBySlot(slots[i]);
                if (st.isEmpty()) continue;

                fireProtSum += getEnchantLevelSafe(level, st, Enchantments.FIRE_PROTECTION);
                if (slots[i] == EquipmentSlot.FEET) {
                    frostWalkerLvl = Math.max(frostWalkerLvl, getEnchantLevelSafe(level, st, Enchantments.FROST_WALKER));
                }
                if (slots[i] == EquipmentSlot.HEAD) {
                    respirationLvl = Math.max(respirationLvl, getEnchantLevelSafe(level, st, Enchantments.RESPIRATION));
                }

                if (!(st.getItem() instanceof ArmorItem armor)) continue;
                String id = BuiltInRegistries.ITEM.getKey(armor).toString().toLowerCase(Locale.ROOT);
                List<String> t = tokenize(id);
                double w = weights[i];

                if (id.contains("froststalker_helmet")) {
                    alexMarker -= 1.0;
                    continue;
                }
                if (id.contains("crocodile_chestplate")) {
                    alexMarker += 1.5;
                    windBlock += 0.06 * w;
                    continue;
                }
                if (id.contains("roadrunner_boots")) {
                    roadrunnerBoots = true;
                    alexMarker += 0.5;
                    continue;
                }

                if (isInsulatingArmor(armor, t)) {
                    cold += 1.1 * w;
                    windBlock += 0.08 * w;
                    if (slots[i] == EquipmentSlot.FEET) leatherBoots = true;
                } else if (armor.getMaterial().is(ArmorMaterials.NETHERITE)) {
                    cold += 0.20 * w;
                    windBlock += 0.10 * w;
                    metal += 0.45 * w;
                    netherShield += 0.65 * w;
                } else if (armor.getMaterial().is(ArmorMaterials.IRON)) {
                    windBlock += 0.09 * w;
                    metal += 0.42 * w;
                } else if (armor.getMaterial().is(ArmorMaterials.GOLD)) {
                    windBlock += 0.06 * w;
                    metal += 0.30 * w;
                }
                // Diamond intentionally omitted from sun-heating metals!
            }
            data.armorColdBonus = cold;
            data.armorMetalSunHeat = metal;
            data.armorNetherShield = netherShield;
            data.armorWindBlock = Mth.clamp(windBlock, 0.0, 0.50);
            data.hasInsulatedBoots = leatherBoots;
            data.hasRoadrunnerBoots = roadrunnerBoots;
            data.alexGearShift = alexMarker;
            data.enchantHeatShield = Math.min(3.5, fireProtSum * 0.25); // up to Fire Prot IV x 4 = -3.5°C ambient heat
            data.enchantColdComfort = Math.min(1.8, frostWalkerLvl * 0.6) + Math.min(1.2, respirationLvl * 0.4);
        }

        private static int computeEnvBadgeId(TemperatureData.PlayerTempData data, boolean inWater, boolean isNether, boolean isEnd) {
            if (data.cachedLavaProx > 0.25 || data.cachedOpenFireProx > 0.30) return 1;
            if (inWater || data.wetness > 0.30) return 2;
            if (data.shelterKind == ShelterKind.TREE_SHADE) return 4;
            if (data.shelterKind == ShelterKind.CAVE) return 5;
            if (data.shelterKind == ShelterKind.INDOORS) return 6;
            if (isNether) return 7;
            if (isEnd) return 8;
            if (data.lastWindFactor > 0.85) return 3;
            return 0;
        }

        private static String computeEffectHintKey(ServerPlayer player, TemperatureData.PlayerTempData data, TemperatureState state) {
            if (state == TemperatureState.CRITICAL_HYPOTHERMIA || state == TemperatureState.SEVERE_HYPOTHERMIA
                    || state == TemperatureState.HEATSTROKE || state == TemperatureState.CRITICAL_HYPERTHERMIA) {
                return "foliostemperature.effect.collapse";
            }
            if (state.ordinal() <= TemperatureState.HYPOTHERMIA.ordinal()) return "foliostemperature.effect.cold_slow";
            if (state.ordinal() >= TemperatureState.HEAT_EXHAUSTION.ordinal()) return "foliostemperature.effect.heat_weak";
            if (state.ordinal() >= TemperatureState.SWEATING.ordinal()) return "foliostemperature.effect.sweat";
            if (state.ordinal() <= TemperatureState.SHIVERING.ordinal()) return "foliostemperature.effect.shiver";
            if (player.hasEffect(MobEffects.FIRE_RESISTANCE) && data.bodyTemp >= 37.6) return "foliostemperature.effect.shield";
            if (data.indoorHeatBuildup > 0.72) return "foliostemperature.effect.stuffy";
            if (data.comfortStreakActive) return "foliostemperature.effect.thriving";
            if (data.comfortTicks > 0) {
                if (data.comfortType == 1) return "foliostemperature.effect.hearth";
                if (data.comfortType == 2) return "foliostemperature.effect.fresh";
                if (data.comfortType == 3 || data.comfortType == 4) return "foliostemperature.effect.cozy";
            }
            if (data.bedWarmthTicks > 0) return "foliostemperature.effect.rested";
            return "";
        }

        private static void contextualWhispers(ServerPlayer player, TemperatureData.PlayerTempData data,
                                               boolean isNether, boolean isEnd, boolean isDesert, boolean isColdDesert,
                                               boolean isBadlands, boolean isSnowyBadlands, boolean isSavanna, boolean isJungle,
                                               boolean isSwamp, boolean isVolcanic, boolean isHotSprings, boolean isGlacial,
                                               boolean isOasis, boolean isMushroom, boolean isCherry, boolean isAcacia,
                                               boolean isDeepDark, boolean isLushCave, boolean isDripstone,
                                               boolean isSoulNether, boolean isWarpedNether, boolean isCrimsonNether,
                                               boolean isBasaltNether, boolean isInfernoNether, boolean isVisceralNether,
                                               boolean isCrystalNether, boolean isEndSulfur, boolean isEndLush,
                                               boolean isEndCrystal, boolean isEndSmall, boolean isEndHighlands, boolean isEndChorus,
                                               boolean localRaining, boolean localSnowing, boolean isStorm, boolean inWater,
                                               double sunWave, long dayTick, double outdoorAmbient, int y, boolean still,
                                               boolean hasRealCampfire) {
            if (data.loginTicks < 160 || inWater) return;
            if (player.hasEffect(MobEffects.FIRE_RESISTANCE) && data.bodyTemp >= 38.2) {
                TemperatureEffects.whisper(player, data, "fire_res_shield", 0xF2C84B, 3000, false);
            }
            if (data.cachedFanKind == 1) {
                TemperatureEffects.whisper(player, data, "create_fan_hot", 0xFF9844, 2400, false);
            } else if (data.cachedFanKind == 3) {
                TemperatureEffects.whisper(player, data, "create_fan_ice", 0x8CE0FF, 2400, false);
            } else if (data.cachedFanKind == 2) {
                TemperatureEffects.whisper(player, data, "create_fan_mist", 0x7ADCF0, 2400, false);
            }
            if (data.cachedLavaProx > 0.25) {
                if (data.cachedLavaProx > 0.65) TemperatureEffects.whisper(player, data, "lava_scorch", 0xFF6832, 1600, false);
                else TemperatureEffects.whisperVariant(player, data, "lava_heat", "lava_heat_2", 0xFF9638, 2200);
                return;
            }
            if (data.cachedOpenFireProx > 0.28) {
                TemperatureEffects.whisper(player, data, data.shelterKind == ShelterKind.TREE_SHADE ? "wildfire_heat" : "open_flame", 0xFF8838, 2200, false);
                return;
            }
            if (data.cachedMagmaProx > 0.35) {
                TemperatureEffects.whisper(player, data, "magma_heat", 0xF09B54, 2800, false);
            }
            if (hasRealCampfire && data.shelterKind != ShelterKind.INDOORS) {
                if (outdoorAmbient < 3.0) TemperatureEffects.whisper(player, data, "campfire_snow", 0xF0BA78, 2800, false);
                else if (dayTick >= 13000L && dayTick <= 23000L) TemperatureEffects.whisper(player, data, "campfire_night", 0xF0AE64, 2800, false);
                else if (data.lastWindFactor > 0.55) TemperatureEffects.whisper(player, data, "campfire_wind", 0xE8BA84, 2800, false);
            }
            if (data.cachedBlazeBurner) {
                TemperatureEffects.whisper(player, data, "blaze_burner_heat", 0xFF9A3C, 3000, false);
            } else if (data.cachedHeatingCask) {
                TemperatureEffects.whisper(player, data, "heating_cask", 0xF0B272, 3000, false);
            } else if (data.cachedMildHeat > 1.0) {
                if (data.cachedStoveProx > 0.2) TemperatureEffects.whisper(player, data, "kitchen_stove", 0xF0BE74, 3000, false);
                else if (data.cachedBlastFurnace) TemperatureEffects.whisper(player, data, "blast_furnace_heat", 0xEE9648, 3000, false);
                else if (data.cachedSmoker) TemperatureEffects.whisper(player, data, "smoker_aroma", 0xE6B87A, 3000, false);
                else if (data.cachedFurnace) TemperatureEffects.whisper(player, data, "furnace_glow", 0xE8AE68, 3000, false);
                else if (data.cachedBrewing) TemperatureEffects.whisper(player, data, "brewing_warmth", 0xD8B4E8, 3200, false);
                else if (data.cachedCandle) TemperatureEffects.whisper(player, data, "candle_glow", 0xF2CE84, 3400, false);
            }
            if (data.cachedIceCrate) {
                TemperatureEffects.whisper(player, data, "ice_crate_cool", 0x8CE2FF, 3200, false);
            }
            if (data.shelterKind == ShelterKind.TREE_SHADE) {
                if (isCherry) TemperatureEffects.whisper(player, data, "cherry_shade", 0xF5C8DC, 3200, false);
                else if (isAcacia) TemperatureEffects.whisper(player, data, "acacia_shade", 0xDCE09A, 3200, false);
                else TemperatureEffects.whisperVariant(player, data, "tree_shade", "tree_shade_2", 0xA8DFB0, 3200);
                return;
            }
            if (data.shelterKind == ShelterKind.OVERHANG) {
                TemperatureEffects.whisper(player, data, "cliff_overhang", 0xB8C6D4, 3400, false);
                return;
            }
            if (data.shelterKind == ShelterKind.INDOORS) {
                if (isEnd) TemperatureEffects.whisper(player, data, "end_shelter", 0xCFA8F2, 3400, false);
                else if (isNether) TemperatureEffects.whisper(player, data, "nether_hub_safe", 0xE6AE7E, 3600, false);
                else if (isStorm) TemperatureEffects.whisper(player, data, "thunder_shelter", 0xB8C6DA, 2800, false);
                else if (localRaining) TemperatureEffects.whisper(player, data, "sheltered_storm", 0xA8C8DE, 2800, false);
                else if (outdoorAmbient < 2.0) TemperatureEffects.whisper(player, data, "sheltered_cold", 0xB8D8C2, 3000, false);
                else if (outdoorAmbient > 31.0) TemperatureEffects.whisper(player, data, "sheltered_heat", 0xB8DFD2, 3000, false);
                else if (data.wetness > 0.25) TemperatureEffects.whisper(player, data, "damp_indoors", 0x9AC4DC, 2400, false);
                else if (data.cachedVentilation > 0.78 && outdoorAmbient < 12.0) TemperatureEffects.whisper(player, data, "drafty_room", 0xB0C4D8, 3000, false);
                return;
            }
            if (data.shelterKind == ShelterKind.CAVE && !isNether && !isEnd) {
                if (isDeepDark) TemperatureEffects.whisper(player, data, "deep_dark_chill", 0x82B8D8, 3600, false);
                else if (isLushCave) TemperatureEffects.whisper(player, data, "lush_humidity", 0x9AD8B4, 3400, false);
                else if (isDripstone) TemperatureEffects.whisper(player, data, "dripstone_damp", 0xB2C2CE, 3400, false);
                else if (y < -22) TemperatureEffects.whisper(player, data, "deep_rock_warmth", 0xC8C2B8, 3400, false);
                else if (outdoorAmbient > 24.0) TemperatureEffects.whisper(player, data, "cave_cool", 0x9AC6D4, 3400, false);
                return;
            }
            if (isNether) {
                if (isInfernoNether) TemperatureEffects.whisper(player, data, "nether_inferno", 0xFF6832, 3200, false);
                else if (isBasaltNether) TemperatureEffects.whisper(player, data, "nether_basalt", 0xEE8A52, 3400, false);
                else if (isVisceralNether) TemperatureEffects.whisper(player, data, "nether_visceral", 0xE67872, 3400, false);
                else if (isCrimsonNether) TemperatureEffects.whisper(player, data, "nether_crimson", 0xE86C6C, 3400, false);
                else if (isCrystalNether) TemperatureEffects.whisper(player, data, "nether_crystal", 0xF5B88E, 3400, false);
                else if (isWarpedNether) TemperatureEffects.whisper(player, data, "nether_warped", 0x72DEC8, 3400, false);
                else if (isSoulNether) TemperatureEffects.whisper(player, data, "nether_soul_draft", 0x86D4F5, 3400, false);
                else TemperatureEffects.whisper(player, data, "nether_heat", 0xEE7848, 3600, false);
                return;
            }
            if (isEnd) {
                if (isEndSulfur) TemperatureEffects.whisper(player, data, "end_sulfur_vent", 0xE6D684, 3400, false);
                else if (isEndLush) TemperatureEffects.whisper(player, data, "end_lush", 0xC8B8EE, 3400, false);
                else if (isEndCrystal) TemperatureEffects.whisper(player, data, "end_crystal", 0xB8DCFF, 3400, false);
                else if (isEndSmall) TemperatureEffects.whisper(player, data, "end_island_gust", 0xC8A8EE, 3400, false);
                else if (isEndHighlands) TemperatureEffects.whisper(player, data, "end_highlands", 0xCFAEF2, 3400, false);
                else if (isEndChorus) TemperatureEffects.whisper(player, data, "end_chorus", 0xCFA8EA, 3400, false);
                else TemperatureEffects.whisper(player, data, "end_void_chill", 0xC4A8EE, 3600, false);
                return;
            }
            if (y > 125 && !data.cachedHasRoof) {
                TemperatureEffects.whisper(player, data, (localSnowing && outdoorAmbient < 4.0) ? "blizzard_walk" : "mountain_thin_air", 0xB8D4E8, 3200, false);
                return;
            }
            if (!localRaining && !localSnowing) {
                if (isHotSprings) TemperatureEffects.whisper(player, data, "hot_springs", 0xD8ECF5, 3600, false);
                else if (isVolcanic) TemperatureEffects.whisper(player, data, "volcanic_biome", 0xEE9252, 3600, false);
                else if (isGlacial) TemperatureEffects.whisper(player, data, outdoorAmbient < -3.0 ? "glacial_chasm" : "tundra_wind", 0xA8DCFF, 3600, false);
                else if (isOasis) TemperatureEffects.whisper(player, data, "desert_oasis", 0xA8DFB8, 3600, false);
                else if (isColdDesert) TemperatureEffects.whisper(player, data, "cold_desert", 0xB8D4E6, 3600, false);
                else if (isSnowyBadlands) TemperatureEffects.whisper(player, data, "snowy_badlands", 0xCFE0EE, 3600, false);
                else if (isMushroom) TemperatureEffects.whisper(player, data, "mushroom_mild", 0xD4C2DC, 3800, false);
                else if (isSwamp) TemperatureEffects.whisper(player, data, "swamp_humid", 0xA6CEAC, 3600, false);
                else if (dayTick < 1500L && outdoorAmbient < 4.0) TemperatureEffects.whisper(player, data, "snowy_morning", 0xCFE8FF, 3600, false);
                else if (dayTick < 1800L && outdoorAmbient < 13.0) TemperatureEffects.whisper(player, data, "crisp_dawn", 0xC8D8EA, 3600, false);
                else if (dayTick >= 5500L && dayTick <= 7200L && !data.cachedHasShade && outdoorAmbient > 25.0) TemperatureEffects.whisper(player, data, "noon_sun_peak", 0xF2CE74, 3600, false);
                else if (isDesert && dayTick >= 12200L && dayTick <= 13800L) TemperatureEffects.whisper(player, data, "desert_sunset", 0xE8B484, 3600, false);
                else if (dayTick >= 16500L && dayTick <= 19500L && outdoorAmbient < 10.0) TemperatureEffects.whisper(player, data, "moonlit_chill", 0xA8C0E8, 3600, false);
                else if (dayTick < 2200L && isJungle) TemperatureEffects.whisper(player, data, "morning_fog_chill", 0xB4D4C8, 3600, false);
                else if (isDesert && sunWave > 0.3) TemperatureEffects.whisper(player, data, "desert_dry_heat", 0xF0C070, 3600, false);
                else if (isBadlands && sunWave > 0.2) TemperatureEffects.whisper(player, data, "badlands_glare", 0xEEAA6C, 3600, false);
                else if (isSavanna && sunWave > 0.1) TemperatureEffects.whisper(player, data, "savanna_breeze", 0xE8CE82, 3600, false);
                else if (isJungle && outdoorAmbient > 24.0) TemperatureEffects.whisper(player, data, "jungle_muggy", 0x9CD4A8, 3600, false);
                else if (data.lastWindFactor > 0.85 && still && outdoorAmbient < 14.0) TemperatureEffects.whisper(player, data, "windy_gust", 0xB0CAE0, 2800, false);
                else if (data.lastWindFactor > 0.55 && outdoorAmbient > 26.0) TemperatureEffects.whisper(player, data, "dry_breeze", 0xD8E2C8, 2800, false);
            }
        }

        private static String resolveScenario(ServerPlayer player, TemperatureData.PlayerTempData data,
                                              boolean inWater, boolean heatedBath, boolean inRain, boolean inSnow,
                                              boolean localRaining, boolean localSnowing, boolean isStorm,
                                              boolean isNether, boolean isEnd, boolean isDesert, boolean isColdDesert,
                                              boolean isBadlands, boolean isSnowyBadlands, boolean isSavanna, boolean isJungle,
                                              boolean isSwamp, boolean isVolcanic, boolean isHotSprings, boolean isGlacial, boolean isOasis,
                                              boolean isCherry, boolean isAcacia, boolean isOceanOrRiver, boolean isBeach,
                                              boolean isDeepDark, boolean isLushCave, boolean isDripstone,
                                              boolean isSoulNether, boolean isWarpedNether, boolean isCrimsonNether, boolean isBasaltNether,
                                              boolean isEndSmall, boolean isEndSulfur, boolean isEndLush,
                                              long dayTick, double sunWave, double ambientC, double outdoorAmbient, double dryness, int y,
                                              double heldNet, boolean rainyHearth, boolean snowyHearth, boolean warmingHandsNow,
                                              boolean hasRealCampfire, double leakPull, boolean huddle, boolean holdingFishingRod) {
            if (data.scenarioOverrideTicks > 0 && !data.scenarioOverride.isEmpty()) return data.scenarioOverride;
            if (player.isInLava()) return "In Lava";
            if (player.isOnFire()) return "On Fire";
            if (player.isInPowderSnow) return data.hasInsulatedBoots ? "Snow Boots" : "Powder Snow";
            if (data.cachedLavaProx > 0.60) return "Scorching Lava";
            if (data.cachedLavaProx > 0.25) return "Near Lava";
            if (data.cachedOpenFireProx > 0.28) return data.shelterKind == ShelterKind.TREE_SHADE ? "Wildfire Heat" : "Open Flame";
            if (data.cachedFanKind == 1) return "Blaze Fan";
            if (data.cachedFanKind == 3) return "Ice Fan";
            if (data.cachedFanKind == 2) return "Water Fan";
            if (data.cachedFanSuctionVent) return "Fan Exhaust";
            if (heatedBath) return isHotSprings ? "Hot Spring" : "Warm Bath";
            if (inWater) {
                if (ambientC < 0.0) return "Icy Swim";
                if (outdoorAmbient < 12.0) return "Cold Swim";
                if (outdoorAmbient > 29.0) return "Refreshing Swim";
                return data.bodyTemp > 38.0 ? "Cooling Dip" : "Swimming";
            }
            if (warmingHandsNow) {
                if (data.cachedSoulCampfireProx > data.cachedCampfireProx) return "Soul Flame";
                return huddle ? "Campfire Huddle" : "Warming Hands";
            }
            if (data.cachedHomeHearth) return "Home Hearth";
            if (rainyHearth) return data.indoorHeatBuildup > 0.72 ? "Warm Rainy Cabin" : "Rainy Hearth";
            if (snowyHearth) return data.indoorHeatBuildup > 0.72 ? "Warm Snowy Cabin" : "Snowy Hearth";
            if (data.wetness > 0.18) {
                if (isNether || hasRealCampfire || data.cachedStoveProx > 0.25) return "Steam Drying";
                if (inRain) return isStorm ? "Soaked in Storm" : (outdoorAmbient < 14.0 ? "Chilled by Rain" : "Warm Rain Walk");
                if (data.shelterKind != ShelterKind.INDOORS && data.shelterKind != ShelterKind.CAVE) {
                    if (data.postSwimTicks > 0 && data.lastWindFactor > 0.30) return outdoorAmbient < 15.0 ? "Post-Swim Chill" : "Post-Swim Breeze";
                    if (data.lastWindFactor > 0.48) return outdoorAmbient < 13.0 ? "Wet Wind Chill" : (dryness > 0.55 ? "Evap Breeze" : "Breezy & Damp");
                    if (sunWave > 0.25 && !data.cachedHasShade && !localRaining && !localSnowing) return "Sun-Drying";
                    return isBeach ? "Beach Breeze" : "Air-Drying";
                }
                return "Damp Indoors";
            }
            if ((data.shelterKind == ShelterKind.INDOORS || data.shelterKind == ShelterKind.CAVE) && data.cachedOpeningLeak > 0.18) {
                if (leakPull < -1.2) return data.cachedOpenDoor ? "Open Door Draft" : (data.roomTempOffset > 1.0 ? "Warm Escape" : "Cold Leak");
                if (leakPull > 1.2) return "Hot Draft";
            }
            if (data.shelterKind == ShelterKind.INDOORS && (hasRealCampfire || data.cachedStoveProx > 0.18 || data.cachedBlazeBurner || data.cachedHeatingCask)) {
                if (data.cachedChimneyFlue) return "Chimney Hearth";
                if (data.cachedVentilation < 0.40) return data.indoorHeatBuildup > 0.78 ? "Stuffy Hearth" : (data.indoorHeatBuildup > 0.50 ? "Needs Vent" : "Trapped Warmth");
                if (data.cachedVentilation > 0.72) return "Vented Hearth";
                return outdoorAmbient < 10.0 ? "Cozy Cabin" : "Hearth Room";
            }
            if (hasRealCampfire) {
                if (huddle) return "Campfire Huddle";
                if (outdoorAmbient < 4.0) return "Campfire in Snow";
                if (dayTick >= 13000L && dayTick <= 23000L) return "Campfire Night";
                if (data.lastWindFactor > 0.60) return "Campfire Breeze";
                return data.cachedSoulCampfireProx > data.cachedCampfireProx ? "Soul Campfire" : "By Campfire";
            }
            if (data.cachedBlazeBurner) return "Blaze Burner";
            if (data.cachedHeatingCask) return "Heating Cask";
            if (data.cachedMagmaProx > 0.35) return "Magma Heat";
            if (data.cachedMildHeat > 1.2) {
                return data.cachedStoveProx > 0.18 ? "Kitchen Stove"
                        : (data.cachedBlastFurnace ? "Blast Furnace" : (data.cachedSmoker ? "Smoker Glow"
                        : (data.cachedFurnace ? "Furnace Glow" : (data.cachedCandle ? "Candle Glow" : "Warm Glow"))));
            }
            if (data.cachedColdHeat > 2.5) return data.cachedIceCrate ? "Ice Crate" : "Near Ice";
            if (data.bedWarmthTicks > 0) return "Bed Warmth";
            if (data.foodBuffTicks > 0) {
                if (data.foodBuffKind == 1) return "Hot Meal";
                if (data.foodBuffKind == 2) return "Cool Drink";
                if (data.foodBuffKind == 4) return "Spicy Kick";
                if (data.foodBuffKind == 5) return "Spicy Sweat";
            }
            if (holdingFishingRod && (isBeach || isOceanOrRiver) && data.bodyTemp >= 36.2 && data.bodyTemp <= 37.7) {
                return "Quiet Fishing";
            }
            if (heldNet <= -1.2 && data.bodyTemp > 37.3) return "Chilled Pack";
            if (heldNet >= 1.2 && (outdoorAmbient < 14.0 || y < 48)) return "Torch Warmth";
            if (player.isFallFlying()) return y > 110 ? "Sky Wind Chill" : "Gliding Breeze";
            if (inSnow) return isStorm ? "Blizzard" : "Falling Snow";
            if (data.shelterKind == ShelterKind.TREE_SHADE) {
                if (isCherry) return "Cherry Shade";
                if (isAcacia) return "Acacia Shade";
                return "Tree Shade";
            }
            if (data.shelterKind == ShelterKind.OVERHANG) {
                return data.cachedGlassRoof > 0.4 && sunWave > 0.2 ? "Sunlit Glass" : "Cliff Overhang";
            }
            if (data.shelterKind == ShelterKind.CAVE) {
                if (isDeepDark) return "Deep Dark";
                if (isLushCave) return "Lush Cave";
                if (isDripstone) return "Dripstone Cave";
                if (isVolcanic) return "Mantle Cave";
                if (isGlacial) return "Frostfire Cave";
                return data.roomTempOffset < -2.0 ? "Trapped Chill" : (y < -20 ? "Deep Cavern" : "In Cave");
            }
            if (data.shelterKind == ShelterKind.INDOORS) {
                if (data.cachedInSableShip) return "Airship Cabin";
                if (isEnd) return "End Shelter";
                if (isNether) return "Nether Hub";
                if (localRaining) return isStorm ? "Storm Shelter" : "Rain Shelter";
                if (localSnowing) return "Snow Shelter";
                if (data.roomTempOffset > 1.5) return "Trapped Warmth";
                if (data.roomTempOffset < -2.2) return "Trapped Chill";
                if (outdoorAmbient > 28.0) return "Cool Indoors";
                return data.cachedVentilation > 0.72 ? "Drafty Room" : "Quiet Indoors";
            }
            if (isNether) {
                if (isSoulNether) return "Soul Draft";
                if (isWarpedNether) return "Warped Air";
                if (isCrimsonNether) return "Crimson Heat";
                if (isBasaltNether) return "Basalt Ash";
                return "Nether Heat";
            }
            if (isEnd) {
                if (isEndSulfur) return "Sulfur Vent";
                if (isEndLush) return "End Grove";
                return isEndSmall ? "Void Gust" : "End Chill";
            }
            if (!isNether && !isEnd && y > 120) {
                return data.lastWindFactor > 0.85 ? "High Peak Gust" : "Mountain Air";
            }
            if (isHotSprings) return "Hot Springs";
            if (isVolcanic) return "Volcanic Air";
            if (isGlacial) return "Glacial Chill";
            if (isOasis) return "Oasis Breeze";
            if (isColdDesert) return "Cold Desert";
            if (isSnowyBadlands) return "Snowy Canyon";

            String climate = isDesert ? "Desert" : (isBadlands ? "Badlands" : (isSavanna ? "Savanna"
                    : (isJungle ? "Muggy" : (isSwamp ? "Misty" : (outdoorAmbient < -1.0 ? "Frosty"
                    : (outdoorAmbient < 9.0 ? "Chilly" : (outdoorAmbient > 29.0 ? "Warm"
                    : ((isBeach || isOceanOrRiver) ? "Breezy" : (outdoorAmbient < 16.0 ? "Crisp" : "Mild")))))))));
            String period = isStorm ? "Storm" : (localRaining ? "Rain" : (localSnowing ? "Snow"
                    : ((dayTick < 2000L || dayTick >= 22500L) ? "Dawn"
                    : ((dayTick >= 4500L && dayTick <= 8500L) ? "Noon"
                    : ((dayTick >= 11500L && dayTick <= 13500L) ? "Dusk"
                    : (dayTick > 13500L ? "Night" : "Day"))))));
            if (player.isSprinting()) return climate + " Sprint";
            if (isDesert && sunWave < -0.25) return "Desert Night";
            if (data.lastWindFactor > 0.85 && !localRaining) return climate + " Gust";
            return climate + " " + period;
        }

        private static boolean isRidingDryVessel(ServerPlayer player) {
            Entity v = player.getVehicle();
            if (v == null || v.isUnderWater()) return false;
            if (v instanceof Boat) return true;
            String id = BuiltInRegistries.ENTITY_TYPE.getKey(v.getType()).toString().toLowerCase(Locale.ROOT);
            return id.contains("boat") || id.contains("ship") || id.contains("raft") || id.contains("canoe")
                    || id.contains("cog") || id.contains("brigg") || id.contains("galley") || id.contains("drakkar")
                    || id.contains("galleon") || id.contains("caravel") || id.contains("dhow")
                    || id.contains("cart") || id.contains("wagon") || id.contains("airship");
        }

        private static boolean isIgnoreOverhead(BlockState s) {
            return s.isAir() || s.is(BlockTags.FLOWERS) || s.is(BlockTags.SAPLINGS)
                    || s.is(BlockTags.REPLACEABLE) || s.is(BlockTags.CANDLES)
                    || s.is(Blocks.SNOW) || s.is(Blocks.TORCH) || s.is(Blocks.WALL_TORCH)
                    || s.is(Blocks.LANTERN) || s.is(Blocks.SOUL_LANTERN) || s.is(Blocks.CHAIN)
                    || s.is(Blocks.GLOW_LICHEN) || s.is(Blocks.VINE) || s.is(Blocks.COBWEB);
        }

        private static boolean isGlassBlock(BlockState s) {
            if (s.is(C_GLASS_BLOCKS) || s.is(C_GLASS_PANES) || s.is(BlockTags.IMPERMEABLE)) return true;
            String desc = s.getBlock().getDescriptionId();
            return desc.endsWith(".glass") || desc.contains("glass_pane")
                    || desc.contains("stained_glass") || desc.contains("tinted_glass");
        }

        private static boolean isSolidWallBlock(BlockState s) {
            return !s.isAir() && !s.is(BlockTags.LEAVES) && (s.blocksMotion() || isGlassBlock(s));
        }

        private static boolean isCraftedBlock(BlockState s) {
            // Includes BlockTags.LOGS so wooden starter huts aren't mistaken for caves!
            if (s.is(BlockTags.PLANKS) || s.is(BlockTags.LOGS) || s.is(BlockTags.WOODEN_SLABS)
                    || s.is(BlockTags.WOODEN_STAIRS) || s.is(BlockTags.DOORS) || s.is(BlockTags.TRAPDOORS)
                    || s.is(BlockTags.WOOL) || s.is(BlockTags.TERRACOTTA) || s.is(BlockTags.STONE_BRICKS)
                    || isGlassBlock(s)) {
                return true;
            }
            Block b = s.getBlock();
            if (b == Blocks.COBBLESTONE || b == Blocks.MOSSY_COBBLESTONE || b == Blocks.BRICKS
                    || b == Blocks.COBBLED_DEEPSLATE || b == Blocks.SMOOTH_STONE || b == Blocks.CHISELED_STONE_BRICKS
                    || b == Blocks.MUD_BRICKS || b == Blocks.CUT_SANDSTONE || b == Blocks.CRAFTING_TABLE
                    || b == Blocks.FURNACE || b == Blocks.BLAST_FURNACE || b == Blocks.SMOKER
                    || b == Blocks.CHEST || b == Blocks.BARREL || b == Blocks.BOOKSHELF) {
                return true;
            }
            String d = b.getDescriptionId().toLowerCase(Locale.ROOT);
            return d.contains("brick") || d.contains("plank") || d.contains("concrete") || d.contains("polished") || d.contains("tile");
        }

        private static boolean isNaturalRockOrSoil(BlockState s) {
            if (isCraftedBlock(s)) return false;
            if (s.is(BlockTags.BASE_STONE_OVERWORLD) || s.is(BlockTags.BASE_STONE_NETHER)
                    || s.is(BlockTags.DIRT) || s.is(BlockTags.SAND) || s.is(BlockTags.SNOW)
                    || s.is(BlockTags.ICE) || s.is(C_ORES)) return true;
            Block b = s.getBlock();
            return b == Blocks.GRAVEL || b == Blocks.CLAY || b == Blocks.CALCITE || b == Blocks.DRIPSTONE_BLOCK
                    || b == Blocks.TUFF || b == Blocks.BASALT || b == Blocks.SMOOTH_BASALT || b == Blocks.BLACKSTONE
                    || b == Blocks.NETHERRACK || b == Blocks.SOUL_SAND || b == Blocks.SOUL_SOIL || b == Blocks.END_STONE
                    || b == Blocks.PACKED_ICE || b == Blocks.BLUE_ICE || b == Blocks.SNOW_BLOCK;
        }

        private static boolean isDoorOpen(BlockState s) {
            return s.is(BlockTags.DOORS) && s.hasProperty(BlockStateProperties.OPEN) && s.getValue(BlockStateProperties.OPEN);
        }

        private static boolean isVentBlock(BlockState s) {
            if (s.is(BlockTags.FENCES) || s.is(BlockTags.FENCE_GATES) || s.is(Blocks.IRON_BARS)) return true;
            return (s.is(BlockTags.TRAPDOORS) || s.is(BlockTags.DOORS))
                    && s.hasProperty(BlockStateProperties.OPEN) && s.getValue(BlockStateProperties.OPEN);
        }

        private static void updateShelterAndShade(ServerLevel level, BlockPos pos, boolean inWater, TemperatureData.PlayerTempData data) {
            if (inWater) {
                data.shelterKind = ShelterKind.OPEN;
                data.cachedShelter = 0.0;
                data.cachedOpenSides = 1.0;
                data.cachedHasRoof = false;
                data.cachedHasShade = false;
                data.cachedOpenDoor = false;
                data.cachedHasDoorOrGlass = false;
                data.cachedVentilation = 1.0;
                data.cachedOpeningLeak = 0.0;
                data.cachedGlassRoof = 0.0;
                return;
            }

            BlockPos head = pos.above();
            int roofHits = 0, leafHits = 0, glassHits = 0, naturalRoof = 0, craftedHits = 0;
            int[] roofHeights = new int[9];
            Arrays.fill(roofHeights, -1);
            int roofVentCount = 0;
            BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    int idx = (dx + 1) * 3 + (dz + 1);
                    for (int dy = 1; dy <= 8; dy++) {
                        cursor.set(head.getX() + dx, head.getY() + dy, head.getZ() + dz);
                        if (!level.isLoaded(cursor)) break;
                        BlockState s = level.getBlockState(cursor);
                        if (isIgnoreOverhead(s)) continue;
                        if (s.is(BlockTags.LEAVES)) {
                            leafHits++;
                            break;
                        }
                        if (isVentBlock(s)) {
                            roofVentCount++; // Actual open trapdoor/bars/fence in roof!
                            break;
                        }
                        if (s.blocksMotion() || isGlassBlock(s)) {
                            roofHeights[idx] = dy;
                            roofHits++;
                            if (isGlassBlock(s)) glassHits++;
                            if (isCraftedBlock(s)) craftedHits++;
                            else if (isNaturalRockOrSoil(s)) naturalRoof++;
                            break;
                        }
                    }
                }
            }

            // Median ceiling height of SOLID hits only (never confuses sloped roofs with open vents!)
            int validCount = 0;
            int[] sortedHeights = new int[9];
            for (int h : roofHeights) {
                if (h > 0) sortedHeights[validCount++] = h;
            }
            int medianCeiling = 8;
            if (validCount > 0) {
                Arrays.sort(sortedHeights, 0, validCount);
                medianCeiling = sortedHeights[validCount / 2];
            }

            int wallHits = 0, naturalWalls = 0, openVents = 0;
            boolean openDoor = false, sawDoorOrGlass = (glassHits > 0);
            double leakSum = 0.0;

            for (int[] dir : WALL_DIRS) {
                int dx = dir[0], dz = dir[1], maxDist = dir[2];
                boolean blocked = false;
                for (int dist = 1; dist <= maxDist; dist++) {
                    int rx = head.getX() + dx * dist;
                    int rz = head.getZ() + dz * dist;
                    cursor.set(rx, head.getY(), rz);
                    if (!level.isLoaded(cursor)) { blocked = false; break; }
                    BlockState hState = level.getBlockState(cursor);

                    if (isDoorOpen(hState)) {
                        openDoor = true;
                        sawDoorOrGlass = true;
                        openVents++;
                        leakSum += dist <= 1 ? 0.52 : (dist <= 2 ? 0.30 : 0.14);
                    } else if (isVentBlock(hState)) {
                        openVents++;
                        leakSum += dist <= 1 ? 0.28 : (dist <= 2 ? 0.14 : 0.06);
                    } else if (hState.is(BlockTags.DOORS) || isGlassBlock(hState)) {
                        sawDoorOrGlass = true;
                    }

                    if (isSolidWallBlock(hState)) {
                        cursor.set(rx, pos.getY(), rz);
                        BlockState lState = level.isLoaded(cursor) ? level.getBlockState(cursor) : Blocks.AIR.defaultBlockState();
                        cursor.set(rx, head.getY() + 1, rz);
                        BlockState uState = level.isLoaded(cursor) ? level.getBlockState(cursor) : Blocks.AIR.defaultBlockState();
                        if (isSolidWallBlock(lState) || isSolidWallBlock(uState)) {
                            blocked = true;
                            if (isCraftedBlock(hState)) craftedHits++;
                            else if (isNaturalRockOrSoil(hState)) naturalWalls++;
                            break;
                        }
                    }
                }
                if (blocked) {
                    wallHits++;
                } else if (roofHits >= 5) {
                    leakSum += 0.18;
                }
            }

            if (roofHits >= 5) {
                int roofHoles = Math.max(0, 9 - roofHits);
                leakSum += roofHoles * 0.10;
            }

            int totalMat = roofHits + wallHits;
            double naturalRatio = totalMat == 0 ? 0.0 : (naturalRoof + naturalWalls) / (double) totalMat;

            ShelterKind kind;
            if (roofHits >= 5 && wallHits >= 5) {
                kind = (naturalRatio >= 0.78 && craftedHits == 0 && !sawDoorOrGlass) ? ShelterKind.CAVE : ShelterKind.INDOORS;
            } else if (leafHits >= 3 && roofHits < 5) {
                kind = ShelterKind.TREE_SHADE;
            } else if (roofHits >= 2) {
                kind = ShelterKind.OVERHANG;
            } else {
                kind = ShelterKind.OPEN;
            }

            data.shelterKind = kind;
            data.cachedHasShade = (leafHits >= 2);
            data.cachedHasRoof = (roofHits >= 5);
            data.cachedGlassRoof = Mth.clamp(glassHits / 5.0, 0.0, 1.0);
            data.cachedOpenDoor = (kind == ShelterKind.INDOORS && openDoor);
            data.cachedHasDoorOrGlass = sawDoorOrGlass;
            data.cachedOpenSides = 1.0 - (wallHits / 8.0) * 0.85;
            data.cachedShelter = kind == ShelterKind.INDOORS ? Mth.clamp(0.60 + (wallHits / 8.0) * 0.30, 0.0, 0.90)
                    : (kind == ShelterKind.CAVE ? Mth.clamp(0.55 + (wallHits / 8.0) * 0.25, 0.0, 0.82)
                    : (kind == ShelterKind.OVERHANG ? 0.30 : 0.0));
            data.cachedOpeningLeak = (kind == ShelterKind.INDOORS || kind == ShelterKind.CAVE) ? Mth.clamp(leakSum, 0.0, 1.0) : 0.0;

            double vent = (kind != ShelterKind.INDOORS && kind != ShelterKind.CAVE) ? 1.0
                    : ((medianCeiling >= 5 ? 0.45 : (medianCeiling >= 4 ? 0.25 : 0.0))
                    + Math.min(0.65, (openVents + roofVentCount) * 0.14)
                    + Math.max(0, 8 - wallHits) * 0.10);
            data.cachedVentilation = Mth.clamp(vent, 0.0, 1.0);
        }

        private static double occlusionFactor(ServerLevel level, BlockPos center, int bx, int by, int bz, double dist) {
            if (!TemperatureConfig.COMMON.enableWallOcclusion.get() || dist <= 1.45) return 1.0;
            BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
            int ox = center.getX(), oy = center.getY() + 1, oz = center.getZ();
            int checks = dist > 2.8 ? 2 : 1;
            for (int c = 1; c <= checks; c++) {
                double f = c / (double) (checks + 1);
                int mx = (int) Math.floor(Mth.lerp(f, ox + 0.5, bx + 0.5));
                int my = (int) Math.floor(Mth.lerp(f, oy + 0.2, by + 0.5));
                int mz = (int) Math.floor(Mth.lerp(f, oz + 0.5, bz + 0.5));
                if ((mx == ox && my == oy && mz == oz) || (mx == bx && my == by && mz == bz)) continue;
                m.set(mx, my, mz);
                if (level.isLoaded(m)) {
                    BlockState s = level.getBlockState(m);
                    if (s.blocksMotion() && !isGlassBlock(s) && !isDoorOpen(s) && !isVentBlock(s)) {
                        return 0.28;
                    }
                }
            }
            return 1.0;
        }

        private static boolean isLitCampfire(BlockState s) {
            return s.getBlock() instanceof CampfireBlock
                    && s.hasProperty(CampfireBlock.LIT) && s.getValue(CampfireBlock.LIT)
                    && (!s.hasProperty(CampfireBlock.WATERLOGGED) || !s.getValue(CampfireBlock.WATERLOGGED));
        }

        /** Checks whether a campfire/stove has a working chimney flue leading up to open sky! */
        private static boolean hasChimneyFlue(ServerLevel level, BlockPos firePos) {
            BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
            for (int dy = 1; dy <= 10; dy++) {
                m.set(firePos.getX(), firePos.getY() + dy, firePos.getZ());
                if (!level.isLoaded(m)) return false;
                if (level.canSeeSky(m)) return true;
                BlockState s = level.getBlockState(m);
                if (!s.isAir() && !isVentBlock(s) && s.blocksMotion()
                        && !s.is(BlockTags.TRAPDOORS) && !s.is(Blocks.IRON_BARS)) {
                    return false;
                }
            }
            return level.canSeeSky(firePos.above(11));
        }

        private static String getBlazeBurnerLevel(BlockState s) {
            for (Property<?> p : s.getProperties()) {
                if (p.getName().equals("blaze")) {
                    return String.valueOf(s.getValue(p)).toLowerCase(Locale.ROOT);
                }
            }
            return "none";
        }

        private static boolean isLitHeatBlock(BlockState s) {
            byte bk = classifyBlock(s.getBlock(), s);
            return switch (bk) {
                case BK_CAMPFIRE -> isLitCampfire(s);
                case BK_FURNACE -> s.hasProperty(BlockStateProperties.LIT) && s.getValue(BlockStateProperties.LIT);
                case BK_FIRE, BK_LAVA, BK_MAGMA, BK_BURNT_HOT, BK_HEAT_TAG -> true;
                case BK_BLAZE_BURNER -> {
                    String lvl = getBlazeBurnerLevel(s);
                    yield lvl.equals("kindled") || lvl.equals("seething") || lvl.equals("fading");
                }
                case BK_STOVE -> !s.hasProperty(BlockStateProperties.LIT) || s.getValue(BlockStateProperties.LIT);
                default -> false;
            };
        }

        private static void updateNearbyBlocks(ServerLevel level, BlockPos center, TemperatureData.PlayerTempData data) {
            double campHeat = 0, lavaHeat = 0, fireHeat = 0, magmaHeat = 0, mildHeat = 0, coldHeat = 0;
            double campProx = 0, soulCampProx = 0, stoveProx = 0, lavaProx = 0, openFireProx = 0, magmaProx = 0;
            boolean sawFurn = false, sawBlast = false, sawSmok = false, sawBrew = false, sawCandle = false;
            boolean sawBlaze = false, sawHeatingCask = false, sawIceCrate = false, sawChimney = false;
            boolean sawBed = false;
            int cozyDecorCount = 0;

            BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
            BlockPos.MutableBlockPos below = new BlockPos.MutableBlockPos();
            for (int dx = -4; dx <= 4; dx++) {
                for (int dy = -2; dy <= 2; dy++) {
                    for (int dz = -4; dz <= 4; dz++) {
                        int bx = center.getX() + dx;
                        int by = center.getY() + dy;
                        int bz = center.getZ() + dz;
                        cursor.set(bx, by, bz);
                        if (!level.isLoaded(cursor)) continue;
                        BlockState state = level.getBlockState(cursor);
                        if (state.isAir()) continue;

                        Block b = state.getBlock();
                        byte bk = classifyBlock(b, state);
                        if (bk == BK_INERT) continue;

                        if (bk == BK_BED) { sawBed = true; continue; }
                        if (bk == BK_COZY_DECOR) { cozyDecorCount++; continue; }

                        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
                        if (dist > 4.5) continue;

                        double occ = occlusionFactor(level, center, bx, by, bz, dist);
                        double falloff = (1.0 / (1.0 + dist * 0.75)) * occ;
                        double prox = Mth.clamp(1.0 - dist / 4.3, 0.0, 1.0) * occ;

                        switch (bk) {
                            case BK_LAVA -> {
                                lavaHeat += 13.5 * falloff;
                                lavaProx = Math.max(lavaProx, prox);
                            }
                            case BK_CAMPFIRE -> {
                                if (isLitCampfire(state)) {
                                    if (b == Blocks.SOUL_CAMPFIRE) {
                                        campHeat += 7.2 * falloff;
                                        soulCampProx = Math.max(soulCampProx, prox);
                                    } else {
                                        campHeat += 10.5 * falloff;
                                        campProx = Math.max(campProx, prox);
                                    }
                                    if (!sawChimney && data.shelterKind == ShelterKind.INDOORS
                                            && ((state.hasProperty(CampfireBlock.SIGNAL_FIRE) && state.getValue(CampfireBlock.SIGNAL_FIRE))
                                            || hasChimneyFlue(level, cursor))) {
                                        sawChimney = true;
                                    }
                                }
                            }
                            case BK_FIRE -> {
                                fireHeat += (b == Blocks.SOUL_FIRE ? 6.5 : 9.5) * falloff;
                                openFireProx = Math.max(openFireProx, prox);
                            }
                            case BK_MAGMA -> {
                                magmaHeat += 4.5 * falloff;
                                magmaProx = Math.max(magmaProx, prox);
                            }
                            case BK_BURNT_HOT -> {
                                fireHeat += 8.2 * falloff;
                                openFireProx = Math.max(openFireProx, prox * 0.85);
                            }
                            case BK_BLAZE_BURNER -> {
                                String bl = getBlazeBurnerLevel(state);
                                if (bl.equals("seething")) {
                                    fireHeat += 11.0 * falloff;
                                    sawBlaze = true;
                                    stoveProx = Math.max(stoveProx, prox * 0.9);
                                } else if (bl.equals("kindled")) {
                                    mildHeat += 7.5 * falloff;
                                    sawBlaze = true;
                                    stoveProx = Math.max(stoveProx, prox * 0.9);
                                } else if (bl.equals("fading")) {
                                    mildHeat += 3.0 * falloff;
                                    sawBlaze = true;
                                }
                            }
                            case BK_HEATING_CASK -> {
                                mildHeat += 4.0 * falloff;
                                sawHeatingCask = true;
                                stoveProx = Math.max(stoveProx, prox * 0.75);
                            }
                            case BK_ICE_CRATE -> {
                                coldHeat += 5.5 * falloff;
                                sawIceCrate = true;
                            }
                            case BK_HEAT_TAG -> {
                                fireHeat += 8.0 * falloff;
                                openFireProx = Math.max(openFireProx, prox * 0.8);
                            }
                            case BK_COOKING_POT -> {
                                below.set(bx, by - 1, bz);
                                if (level.isLoaded(below) && isLitHeatBlock(level.getBlockState(below))) {
                                    mildHeat += 2.6 * falloff;
                                    stoveProx = Math.max(stoveProx, prox * 0.85);
                                }
                            }
                            case BK_STOVE -> {
                                if (!state.hasProperty(BlockStateProperties.LIT) || state.getValue(BlockStateProperties.LIT)) {
                                    mildHeat += 3.2 * falloff;
                                    stoveProx = Math.max(stoveProx, prox * 0.85);
                                }
                            }
                            case BK_FURNACE -> {
                                if (state.hasProperty(BlockStateProperties.LIT) && state.getValue(BlockStateProperties.LIT)) {
                                    mildHeat += (b == Blocks.BLAST_FURNACE ? 4.0 : 3.0) * falloff;
                                    if (b == Blocks.FURNACE) sawFurn = true;
                                    if (b == Blocks.BLAST_FURNACE) sawBlast = true;
                                    if (b == Blocks.SMOKER) sawSmok = true;
                                }
                            }
                            case BK_BREWING -> {
                                boolean active = (state.hasProperty(BrewingStandBlock.HAS_BOTTLE[0]) && state.getValue(BrewingStandBlock.HAS_BOTTLE[0]))
                                        || (state.hasProperty(BrewingStandBlock.HAS_BOTTLE[1]) && state.getValue(BrewingStandBlock.HAS_BOTTLE[1]))
                                        || (state.hasProperty(BrewingStandBlock.HAS_BOTTLE[2]) && state.getValue(BrewingStandBlock.HAS_BOTTLE[2]));
                                if (active) { mildHeat += 1.6 * falloff; sawBrew = true; }
                            }
                            case BK_CANDLE -> {
                                if (state.hasProperty(BlockStateProperties.LIT) && state.getValue(BlockStateProperties.LIT)) {
                                    mildHeat += 1.2 * falloff;
                                    sawCandle = true;
                                }
                            }
                            case BK_MILD_TORCH, BK_MILD_TAG -> mildHeat += 2.2 * falloff;
                            case BK_COLD_BLOCK, BK_COLD_TAG -> coldHeat += 5.0 * falloff;
                            default -> {}
                        }
                    }
                }
            }

            data.cachedCampfireHeat = Math.min(12.0, campHeat);
            data.cachedLavaHeat = Math.min(22.0, lavaHeat);
            data.cachedFireHeat = Math.min(14.0, fireHeat);
            data.cachedMagmaHeat = Math.min(5.0, magmaHeat);
            data.cachedMildHeat = mildHeat;
            data.cachedColdHeat = coldHeat;

            data.cachedCampfireProx = campProx;
            data.cachedSoulCampfireProx = soulCampProx;
            data.cachedStoveProx = stoveProx;
            data.cachedLavaProx = lavaProx;
            data.cachedOpenFireProx = openFireProx;
            data.cachedMagmaProx = magmaProx;

            data.cachedFurnace = sawFurn;
            data.cachedBlastFurnace = sawBlast;
            data.cachedSmoker = sawSmok;
            data.cachedBrewing = sawBrew;
            data.cachedCandle = sawCandle;
            data.cachedBlazeBurner = sawBlaze;
            data.cachedHeatingCask = sawHeatingCask;
            data.cachedIceCrate = sawIceCrate;
            data.cachedChimneyFlue = sawChimney;

            boolean hasHeat = campProx > 0.15 || soulCampProx > 0.15 || stoveProx > 0.15 || sawFurn || sawSmok;
            data.cachedHomeHearth = data.shelterKind == ShelterKind.INDOORS && hasHeat && sawBed && cozyDecorCount >= 2;
        }

        private static boolean isFanCatalyst(byte bk) {
            return bk == BK_LAVA || bk == BK_FIRE || bk == BK_MAGMA || bk == BK_CAMPFIRE
                    || bk == BK_BLAZE_BURNER || bk == BK_COLD_BLOCK || bk == BK_ICE_CRATE;
        }

        /**
         * Fixed 6-ray Create Encased Fan scan:
         * - Rays pass THROUGH ice, blue ice, ice crates, blaze burners, magma, water, lava, campfires!
         * - Rays stop at solid glass walls (realistic airflow!).
         * - Positive speed blows hot/cold/mist streams; negative suction speed vents stuffy rooms!
         * - Range scales with RPM (4..11 blocks).
         */
        private static void updateCreateFans(ServerLevel level, BlockPos center, TemperatureData.PlayerTempData data) {
            data.cachedFanKind = 0;
            data.cachedFanHeat = 0.0;
            data.cachedFanWind = 0.0;
            data.cachedFanSuctionVent = false;

            BlockPos origin = center.above();
            BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
            for (Direction dir : Direction.values()) {
                for (int dist = 1; dist <= 11; dist++) {
                    cursor.setWithOffset(origin, dir.getStepX() * dist, dir.getStepY() * dist, dir.getStepZ() * dist);
                    if (!level.isLoaded(cursor)) break;
                    BlockState s = level.getBlockState(cursor);
                    if (s.isAir()) continue;
                    Block b = s.getBlock();
                    byte bk = classifyBlock(b, s);

                    String path = BuiltInRegistries.BLOCK.getKey(b).getPath();
                    if (path.contains("encased_fan")) {
                        if (s.hasProperty(BlockStateProperties.FACING) && s.getValue(BlockStateProperties.FACING) == dir.getOpposite()) {
                            float speed = TemperatureCompat.getCreateFanSpeed(level, cursor);
                            float absRpm = Math.abs(speed);
                            if (absRpm > 1.0f) {
                                int maxReach = Mth.clamp(4 + Math.round(absRpm / 22.0f), 4, 11);
                                if (dist <= maxReach) {
                                    if (speed < 0.0f) {
                                        // Suction fan actively pulls stale air out -> vents stuffiness!
                                        data.cachedFanSuctionVent = true;
                                        data.cachedFanWind = 0.35;
                                        return;
                                    }
                                    int streamKind = 4; // plain breeze
                                    for (int k = dist - 1; k >= 1; k--) {
                                        BlockPos mid = origin.relative(dir, k);
                                        BlockState ms = level.getBlockState(mid);
                                        if (ms.isAir()) continue;
                                        byte mbk = classifyBlock(ms.getBlock(), ms);
                                        if (mbk == BK_LAVA || mbk == BK_FIRE || mbk == BK_MAGMA
                                                || (mbk == BK_CAMPFIRE && isLitCampfire(ms))
                                                || (mbk == BK_BLAZE_BURNER && isLitHeatBlock(ms))) {
                                            streamKind = 1;
                                        } else if (mbk == BK_COLD_BLOCK || mbk == BK_ICE_CRATE) {
                                            streamKind = 3;
                                        } else if (ms.getBlock() == Blocks.WATER || ms.getBlock() == Blocks.WATER_CAULDRON) {
                                            streamKind = 2;
                                        }
                                    }
                                    data.cachedFanKind = streamKind;
                                    data.cachedFanWind = 0.55;
                                    if (streamKind == 1) data.cachedFanHeat = 6.5;
                                    else if (streamKind == 2) data.cachedFanHeat = -3.5;
                                    else if (streamKind == 3) data.cachedFanHeat = -6.5;
                                    return;
                                }
                            }
                        }
                        break;
                    }

                    // Allow airflow through catalyst blocks, water, open doors, and vents; STOP at solid walls & solid glass!
                    boolean allowThrough = isFanCatalyst(bk) || b == Blocks.WATER || b == Blocks.WATER_CAULDRON
                            || isDoorOpen(s) || isVentBlock(s);
                    if (!allowThrough && s.blocksMotion()) {
                        break;
                    }
                }
            }
        }

        private static double getHeldWarmth(ItemStack stack) {
            ItemTempTag tag = classifyItemTag(stack);
            if (tag == ItemTempTag.POCKET_WARMER) return 2.2;
            if (tag == ItemTempTag.COOL_PACK) return -2.2;
            return 0.0;
        }
    }

    // ==================== TOKEN HELPERS ====================
    private static List<String> tokenize(String s) {
        List<String> out = new ArrayList<>();
        if (s == null || s.isEmpty()) return out;
        int start = -1;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean sep = (c == '.' || c == '_' || c == '-' || c == ':' || c == '/' || c == ' ');
            if (!sep && start == -1) start = i;
            else if (sep && start != -1) { out.add(s.substring(start, i)); start = -1; }
        }
        if (start != -1) out.add(s.substring(start));
        return out;
    }

    private static boolean hasAnyToken(List<String> tokens, String... targets) {
        for (String tok : tokens) {
            for (String tgt : targets) {
                if (tok.equals(tgt)) return true;
            }
        }
        return false;
    }

    private static boolean hasAdjacentTokens(List<String> tokens, String first, String second) {
        for (int i = 0; i < tokens.size() - 1; i++) {
            if (tokens.get(i).equals(first) && tokens.get(i + 1).equals(second)) return true;
        }
        return false;
    }

    // ==================== 6. EFFECTS, REWARDS, WHISPERS & ITEMS ====================
    public static final class TemperatureEffects {
        public static final ResourceKey<DamageType> HYPOTHERMIA_DAMAGE =
                ResourceKey.create(Registries.DAMAGE_TYPE, ResourceLocation.fromNamespaceAndPath(MODID, "hypothermia"));
        public static final ResourceKey<DamageType> HYPERTHERMIA_DAMAGE =
                ResourceKey.create(Registries.DAMAGE_TYPE, ResourceLocation.fromNamespaceAndPath(MODID, "hyperthermia"));
        private static boolean loggedMissingDamageType = false;

        private static boolean inCombat(ServerPlayer player) {
            int hb = player.getLastHurtByMobTimestamp();
            int hm = player.getLastHurtMobTimestamp();
            return (hb > 0 && player.tickCount >= hb && player.tickCount - hb < 120)
                    || (hm > 0 && player.tickCount >= hm && player.tickCount - hm < 120);
        }

        private static DamageSource safeThermalDamageSource(ServerLevel level, ResourceKey<DamageType> key, boolean cold) {
            Optional<Holder.Reference<DamageType>> opt = level.registryAccess()
                    .registryOrThrow(Registries.DAMAGE_TYPE).getHolder(key);
            if (opt.isPresent()) return new DamageSource(opt.get());
            if (!loggedMissingDamageType) {
                loggedMissingDamageType = true;
                LOGGER.warn("Missing damage_type JSON {} — falling back to vanilla damage source.", key.location());
            }
            return cold ? level.damageSources().freeze() : level.damageSources().onFire();
        }

        public static void whisperVariant(ServerPlayer player, TemperatureData.PlayerTempData data,
                                          String keyA, String keyB, int rgb, int cooldownTicks) {
            if (!data.recentFlavors.contains(keyA)) whisper(player, data, keyA, rgb, cooldownTicks, false);
            else whisper(player, data, keyB, rgb, cooldownTicks, false);
        }

        public static void whisper(ServerPlayer player, TemperatureData.PlayerTempData data,
                                   String flavorName, int rgb, int cooldownTicks, boolean priority) {
            if (!TemperatureConfig.COMMON.enableFlavorAlerts.get()) return;
            if (!priority) {
                if (!TemperatureConfig.COMMON.enableFunGimmicks.get()) return;
                if (data.globalWhisperCd > 0 || inCombat(player)) return;
                if (data.flavorCooldowns.containsKey(flavorName) || data.recentFlavors.contains(flavorName)) return;
            }
            data.flavorCooldowns.put(flavorName, cooldownTicks);
            data.recordRecentFlavor(flavorName);
            if (!priority) data.globalWhisperCd = 160;
            TemperatureData.sendWhisper(player, "foliostemperature.flavor." + flavorName, rgb, priority);
        }

        private static void updateRefreshedSpeedModifier(ServerPlayer player, boolean active) {
            AttributeInstance attr = player.getAttribute(Attributes.MOVEMENT_SPEED);
            if (attr == null) return;
            boolean has = attr.hasModifier(REFRESHED_SPEED_ID);
            if (active && !has) {
                attr.addTransientModifier(new AttributeModifier(
                        REFRESHED_SPEED_ID, 0.08, AttributeModifier.Operation.ADD_MULTIPLIED_BASE));
            } else if (!active && has) {
                attr.removeModifier(REFRESHED_SPEED_ID);
            }
        }

        public static void applyEffects(ServerPlayer player, TemperatureData.PlayerTempData data) {
            boolean stuffyBlocked = TemperatureConfig.COMMON.enableStuffyPenalties.get() && data.indoorHeatBuildup > 0.80;

            boolean refreshedActive = TemperatureConfig.COMMON.enableComfortRewards.get()
                    && data.comfortType == 2 && data.comfortTicks > 0;
            updateRefreshedSpeedModifier(player, refreshedActive);

            if ((data.comfortType == 1 || data.comfortType == 3 || data.comfortType == 4)
                    && data.comfortTicks > 0 && !stuffyBlocked && player.tickCount % 80 == 0) {
                if (player.getHealth() < player.getMaxHealth() && player.getFoodData().getFoodLevel() >= 14) {
                    player.heal(1.0f);
                }
            }

            if (data.comfortStreakActive && player.tickCount % 10 == 0) {
                FoodData fd = player.getFoodData();
                if (fd.getExhaustionLevel() > 0.0f) {
                    fd.setExhaustion(Math.max(0.0f, fd.getExhaustionLevel() - 0.03f));
                }
            }

            if (!TemperatureConfig.COMMON.enablePunishments.get()) return;

            ServerLevel level = player.serverLevel();
            TemperatureState state = TemperatureState.fromCelsius(data.bodyTemp);
            boolean activelyWarming = data.targetTemp >= 36.2 && data.ratePerSec > 0.02;
            boolean activelyCooling = data.targetTemp <= 37.8 && data.ratePerSec < -0.02;
            boolean cozyHearth = (data.comfortType == 3 || data.comfortType == 4) && data.comfortTicks > 0;

            if (state == TemperatureState.SEVERE_HYPOTHERMIA || state == TemperatureState.CRITICAL_HYPOTHERMIA) {
                if (data.lastAlertTier != -1) {
                    data.lastAlertTier = -1;
                    if (TemperatureConfig.COMMON.enableDangerToast.get()) {
                        TemperatureData.sendWhisper(player, "foliostemperature.alert.cold", state.getColorRgb(), true);
                    }
                    if (TemperatureConfig.COMMON.enableDangerSound.get()) {
                        level.playSound(null, player.blockPosition(), SoundEvents.PLAYER_HURT_FREEZE, SoundSource.PLAYERS, 0.25f, 0.9f);
                    }
                }
            } else if (state == TemperatureState.HEATSTROKE || state == TemperatureState.CRITICAL_HYPERTHERMIA) {
                if (data.lastAlertTier != 1) {
                    data.lastAlertTier = 1;
                    if (TemperatureConfig.COMMON.enableDangerToast.get()) {
                        TemperatureData.sendWhisper(player, "foliostemperature.alert.hot", state.getColorRgb(), true);
                    }
                    if (TemperatureConfig.COMMON.enableDangerSound.get()) {
                        level.playSound(null, player.blockPosition(), SoundEvents.WARDEN_HEARTBEAT, SoundSource.PLAYERS, 0.35f, 1.1f);
                    }
                }
            } else if (data.bodyTemp > 33.5 && data.bodyTemp < 39.5) {
                data.lastAlertTier = 0;
            }

            if (state.ordinal() <= TemperatureState.SHIVERING.ordinal() && !activelyWarming && !cozyHearth) {
                double coldAdaptDamp = data.acclimation < -0.2 ? (1.0 + data.acclimation * 0.25) : 1.0;
                float exh = state.ordinal() <= TemperatureState.SEVERE_HYPOTHERMIA.ordinal() ? 0.014f : 0.010f;
                player.causeFoodExhaustion((float) (exh * coldAdaptDamp));
            }
            if (state.ordinal() <= TemperatureState.HYPOTHERMIA.ordinal() && player.tickCount % 20 == 0) {
                int slowAmp = state.ordinal() <= TemperatureState.SEVERE_HYPOTHERMIA.ordinal() ? 1 : 0;
                player.addEffect(new MobEffectInstance(MobEffects.MOVEMENT_SLOWDOWN, 45, slowAmp, true, false, true));
                if (state.ordinal() <= TemperatureState.SEVERE_HYPOTHERMIA.ordinal() && !activelyWarming) {
                    player.addEffect(new MobEffectInstance(MobEffects.DIG_SLOWDOWN, 45, 0, true, false, true));
                }
            }

            double sweatStart = data.acclimation > 0.35 ? 38.85 : 39.2;
            if (data.bodyTemp >= sweatStart && !activelyCooling) {
                float exh = state.ordinal() >= TemperatureState.HEAT_EXHAUSTION.ordinal() ? 0.008f : 0.006f;
                player.causeFoodExhaustion(exh);
                TemperatureCompat.applyHeatThirstExhaustion(player, 0.010f);
            }
            if (state.ordinal() >= TemperatureState.HEAT_EXHAUSTION.ordinal() && player.tickCount % 20 == 0) {
                int weakAmp = state == TemperatureState.CRITICAL_HYPERTHERMIA ? 1 : 0;
                player.addEffect(new MobEffectInstance(MobEffects.WEAKNESS, 45, weakAmp, true, false, true));
                if (state.ordinal() >= TemperatureState.HEATSTROKE.ordinal() && !activelyCooling) {
                    player.addEffect(new MobEffectInstance(MobEffects.MOVEMENT_SLOWDOWN, 45, 0, true, false, true));
                    if (TemperatureConfig.COMMON.enableHeatstrokeNausea.get()) {
                        player.addEffect(new MobEffectInstance(MobEffects.CONFUSION, 70, 0, true, false, true));
                    }
                }
            }

            if (TemperatureConfig.COMMON.enablePeriodicDamage.get()
                    && (state == TemperatureState.CRITICAL_HYPOTHERMIA || state == TemperatureState.CRITICAL_HYPERTHERMIA)) {
                data.damageTimer++;
                if (data.damageTimer >= TemperatureConfig.COMMON.damageIntervalTicks.get()) {
                    data.damageTimer = 0;
                    if (state == TemperatureState.CRITICAL_HYPERTHERMIA && player.hasEffect(MobEffects.FIRE_RESISTANCE)) return;
                    boolean cold = state == TemperatureState.CRITICAL_HYPOTHERMIA;
                    player.hurt(safeThermalDamageSource(level, cold ? HYPOTHERMIA_DAMAGE : HYPERTHERMIA_DAMAGE, cold),
                            TemperatureConfig.COMMON.damageAmount.get().floatValue());
                }
            } else {
                data.damageTimer = 0;
            }
        }

        public static void handleItemConsumed(ServerPlayer player, ItemStack stack, TemperatureData.PlayerTempData data) {
            if (stack.isEmpty()) return;
            String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().toLowerCase(Locale.ROOT);
            List<String> t = tokenize(id);
            boolean gimmicks = TemperatureConfig.COMMON.enableFunGimmicks.get();

            // Milk clears spicy burn & alcohol vasodilation cleanly!
            if (stack.is(Items.MILK_BUCKET)) {
                data.suppressThirstDrinkTicks = 40;
                data.alcoholTicks = 0;
                data.spicyPhase2Ticks = 0;
                if (data.foodBuffKind == 4) {
                    data.foodBuffKind = 0;
                    data.foodBuffTicks = 0;
                    data.foodBuffTemp = 0.0;
                }
                if (data.bodyTemp >= 38.6) {
                    data.setFoodBuff(2, -0.8, 400);
                    data.setScenarioMoment("Cool Milk", 60);
                }
                return;
            }

            ItemTempTag tag = classifyItemTag(stack);

            if (tag == ItemTempTag.ALCOHOL && TemperatureConfig.COMMON.enableAlcoholEffects.get()) {
                data.suppressThirstDrinkTicks = 40;
                data.alcoholTicks = Math.max(data.alcoholTicks, 600);
                data.setScenarioMoment("Warm Glow", 70);
                whisper(player, data, "alcohol_false_warmth", 0xE8AE78, 900, false);
                return;
            }

            if (tag == ItemTempTag.SPICY && gimmicks) {
                data.suppressThirstDrinkTicks = 40;
                data.setFoodBuff(4, 0.85, 300);
                data.spicyPhase2Ticks = 520;
                data.setScenarioMoment("Spicy Kick", 80);
                whisper(player, data, "spicy_kick", 0xEE7F42, 600, false);
                return;
            }

            if (tag == ItemTempTag.WARMING) {
                data.suppressThirstDrinkTicks = 40;
                boolean isDrink = hasAnyToken(t, "tea", "cocoa", "coffee", "espresso", "latte", "matcha", "chai", "mocha", "broth", "tisane");
                data.setFoodBuff(1, 1.35, 900);
                data.spicyPhase2Ticks = 0;
                if (data.bodyTemp < 36.2) data.setComfort(1, 420);
                data.setScenarioMoment(isDrink ? "Warm Tea" : "Hot Stew", 80);
                whisper(player, data, isDrink ? "warm_tea" : "hot_stew", 0xF0AC5A, 700, false);
                return;
            }

            if (tag == ItemTempTag.COOLING) {
                boolean isIcy = isIcyFood(t, id);
                boolean isWaterPotion = stack.is(Items.POTION)
                        && stack.get(DataComponents.POTION_CONTENTS) != null
                        && stack.get(DataComponents.POTION_CONTENTS).is(Potions.WATER);
                data.setFoodBuff(2, isIcy ? -1.45 : -1.30, 900);
                data.spicyPhase2Ticks = 0;
                data.setScenarioMoment(isIcy ? "Iced Treat" : (isWaterPotion ? "Cool Water" : "Cool Drink"), 80);
                if (data.bodyTemp > 38.0) data.setComfort(2, 440);
                whisper(player, data, isIcy ? "iced_treat" : "cold_drink", 0x6AD4F5, 700, false);
                return;
            }

            // Hearty cooked meals use separate mealTicks so eating steak NEVER deletes Cool Drink or Spicy!
            if (gimmicks && stack.has(DataComponents.FOOD) && hasAnyToken(t, "cooked", "steak", "roast", "roasted", "baked",
                    "burger", "pie", "pasta", "pizza", "quiche", "lasagna", "fried", "patty", "ham", "bacon", "sausage",
                    "kebab", "skewer", "cutlet", "bread", "rice", "roll", "feast", "salmon", "cod", "tuna", "crab", "shrimp")) {
                data.mealTicks = Math.max(data.mealTicks, 500);
                if (data.foodBuffTicks == 0) {
                    data.setScenarioMoment("Hearty Meal", 70);
                }
                whisper(player, data, "hearty_meal", 0xE8C48C, 900, false);
            }
        }
    }

    // ==================== 7. EVENTS ====================
    public static final class TemperatureEvents {
        @SubscribeEvent
        public static void onPlayerTick(PlayerTickEvent.Post event) {
            if (!(event.getEntity() instanceof ServerPlayer player) || !TemperatureConfig.COMMON.enableMod.get()) return;
            TemperatureData.PlayerTempData data = TemperatureData.get(player);
            if (player.isCreative() || player.isSpectator()) {
                data.ratePerSec = 0.0;
                data.wasInWater = false;
                data.wasOnFire = false;
                data.cachedBurningNow = false;
                TemperatureEffects.updateRefreshedSpeedModifier(player, false);
                if (player.tickCount % 20 == 0) TemperatureData.syncToClient(player, data);
                return;
            }
            TemperatureCalculator.tickPlayer(player, data);
            TemperatureEffects.applyEffects(player, data);

            int curComfort = data.comfortTicks > 0 ? data.comfortType : 0;
            int curFood = data.foodBuffTicks > 0 ? data.foodBuffKind : 0;
            int curShock = data.shockTicks > 0 ? data.shockSign : 0;
            boolean discreteChange = !data.scenarioTag.equals(data.lastSyncedScenario)
                    || !data.effectHintKey.equals(data.lastSyncedEffect)
                    || data.envBadgeId != data.lastSyncedEnvBadge
                    || curComfort != data.lastSyncedComfort
                    || curFood != data.lastSyncedFoodKind
                    || curShock != data.lastSyncedShock
                    || data.armorStatus != data.lastSyncedArmorStatus
                    || (data.freshAirTicks > 0) != data.lastSyncedFreshAir
                    || (data.alcoholTicks > 0) != data.lastSyncedAlcohol
                    || data.cachedInRain != data.lastSyncedRain
                    || data.cachedInSnow != data.lastSyncedSnow
                    || data.comfortStreakActive != data.lastSyncedStreak
                    || data.cachedBurningNow != data.lastSyncedBurning
                    || data.cachedInHotSpring != data.lastSyncedHotSpring
                    || data.cachedInSwim != data.lastSyncedInSwim
                    || data.cachedHomeHearth != data.lastSyncedHomeHearth
                    || data.cachedHuddleActive != data.lastSyncedHuddle
                    || data.cachedFanSuctionVent != data.lastSyncedSuctionVent;

            boolean continuousDue = player.tickCount - data.lastSyncTick >= 4
                    && (Math.abs(data.bodyTemp - data.lastSyncedTemp) >= 0.08
                    || Math.abs(data.acclimation - data.lastSyncedAcclim) >= 0.05);

            if (discreteChange || continuousDue || player.tickCount % 10 == 0) {
                TemperatureData.syncToClient(player, data);
            }
        }

        @SubscribeEvent
        public static void onPlayerLogin(PlayerEvent.PlayerLoggedInEvent event) {
            if (!(event.getEntity() instanceof ServerPlayer player)) return;
            TemperatureData.PlayerTempData data = TemperatureData.get(player);
            data.prevThirstVal = -1.0;
            data.loginTicks = 0;
            data.lastSeasonBucket = 99;
            data.lastScanPos = null;
            data.lastSyncTick = -100;
            data.lastRescanTick = -100;
            if (!data.initialized) {
                data.initialized = true;
                data.graceTicks = TemperatureConfig.COMMON.gracePeriodSeconds.get() * 20;
            } else if (data.graceTicks < 0) {
                data.graceTicks = 0;
            }
            TemperatureData.syncToClient(player, data);
        }

        @SubscribeEvent
        public static void onPlayerLogout(PlayerEvent.PlayerLoggedOutEvent event) {
            if (event.getEntity() instanceof ServerPlayer player) {
                TemperatureData.PENDING_DEATH_TIPS.remove(player.getUUID());
            }
        }

        @SubscribeEvent
        public static void onPlayerDeath(LivingDeathEvent event) {
            if (!(event.getEntity() instanceof ServerPlayer player)) return;
            if (event.getSource().is(TemperatureEffects.HYPOTHERMIA_DAMAGE)) {
                TemperatureData.PENDING_DEATH_TIPS.put(player.getUUID(), -1);
            } else if (event.getSource().is(TemperatureEffects.HYPERTHERMIA_DAMAGE)) {
                TemperatureData.PENDING_DEATH_TIPS.put(player.getUUID(), 1);
            } else {
                TemperatureData.PENDING_DEATH_TIPS.remove(player.getUUID());
            }
        }

        @SubscribeEvent
        public static void onPlayerRespawn(PlayerEvent.PlayerRespawnEvent event) {
            if (!(event.getEntity() instanceof ServerPlayer player)) return;
            TemperatureData.PlayerTempData data = TemperatureData.get(player);
            TemperatureEffects.updateRefreshedSpeedModifier(player, false);
            if (!event.isEndConquered()) {
                Integer tip = TemperatureData.PENDING_DEATH_TIPS.remove(player.getUUID());
                data.resetVolatileOnDeath();
                if (TemperatureConfig.COMMON.enableDeathTips.get() && tip != null && tip != 0) {
                    TemperatureData.sendWhisper(player,
                            tip < 0 ? "foliostemperature.tip.cold_death" : "foliostemperature.tip.hot_death",
                            tip < 0 ? 0xA8DCFF : 0xFFC080, true);
                }
            } else {
                data.clearSpatialRuntime();
            }
            TemperatureData.syncToClient(player, data);
        }

        @SubscribeEvent
        public static void onDimensionChange(PlayerEvent.PlayerChangedDimensionEvent event) {
            if (!(event.getEntity() instanceof ServerPlayer player)) return;
            TemperatureData.PlayerTempData data = TemperatureData.get(player);
            data.clearSpatialRuntime();
            data.scenarioOverride = "";
            data.scenarioOverrideTicks = 0;
            TemperatureData.syncToClient(player, data);
        }

                @SubscribeEvent
        public static void onPlayerWakeUp(PlayerWakeUpEvent event) {
            if (!(event.getEntity() instanceof ServerPlayer player)) return;
            if (!event.wakeImmediately() && !event.updateLevel()) {
                TemperatureData.PlayerTempData data = TemperatureData.get(player);
                data.bodyTemp += (TemperatureState.NEUTRAL_C - data.bodyTemp) * 0.25;
                data.wetness *= 0.3;
                if (TemperatureConfig.COMMON.enableFunGimmicks.get()) {
                    if (data.shelterKind == ShelterKind.INDOORS || data.shelterKind == ShelterKind.CAVE) {
                        boolean heated = data.cachedCampfireProx > 0.15 || data.cachedStoveProx > 0.15
                                || data.cachedFurnace || data.cachedHeatingCask;
                        data.bedWarmthTicks = heated ? 700 : 500;
                        data.setScenarioMoment("Bed Warmth", 90);
                        TemperatureEffects.whisper(player, data, "bed_warmth", 0xF2D492, 600, false);
                    } else {
                        data.wetness = Math.max(data.wetness, 0.28);
                        data.setScenarioMoment("Dewy Morning", 90);
                        TemperatureEffects.whisper(player, data, "dewy_morning", 0xB8DCE8, 600, false);
                    }
                }
                TemperatureData.syncToClient(player, data);
            }
        }

        @SubscribeEvent
        public static void onRightClickBlock(PlayerInteractEvent.RightClickBlock event) {
            if (event.getHand() != InteractionHand.MAIN_HAND) return;
            if (!(event.getEntity() instanceof ServerPlayer player)) return;

            Level level = event.getLevel();
            BlockPos pos = event.getPos();
            BlockState state = level.getBlockState(pos);
            TemperatureData.PlayerTempData data = TemperatureData.get(player);

            // Throttled instant rescan (4-tick cooldown prevents door/trapdoor spam lag on 90-mod servers!)
            Block b = state.getBlock();
            if (state.is(BlockTags.DOORS) || state.is(BlockTags.TRAPDOORS) || state.is(BlockTags.FENCE_GATES)
                    || b instanceof CampfireBlock || b == Blocks.FURNACE || b == Blocks.BLAST_FURNACE
                    || b == Blocks.SMOKER || b == Blocks.WATER_CAULDRON) {
                if (player.tickCount - data.lastRescanTick >= 4) {
                    data.lastRescanTick = player.tickCount;
                    data.lastScanPos = null;
                }
            }

            if (!TemperatureConfig.COMMON.enableFunGimmicks.get()) return;
            if (player.isCreative() || player.isSpectator()) return;
            if (!state.is(Blocks.WATER_CAULDRON)) return;

            ItemStack held = player.getMainHandItem();
            if (!held.isEmpty()) {
                Item hi = held.getItem();
                if (hi instanceof BucketItem || hi instanceof PotionItem || hi == Items.GLASS_BOTTLE
                        || hi instanceof DyeItem || hi instanceof BannerItem
                        || (hi instanceof ArmorItem ai && ai.getMaterial().is(ArmorMaterials.LEATHER))) {
                    return;
                }
                if (!player.isOnFire()) return;
            }

            boolean burning = player.isOnFire();
            if (data.bodyTemp < 37.8 && !burning) return;

            if (burning) player.clearFire();
            data.bodyTemp = Math.max(37.0, data.bodyTemp - 0.55);
            data.wetness = Math.max(data.wetness, 0.45);
            data.setComfort(2, 440);
            data.setScenarioMoment(burning ? "Extinguished!" : "Cool Rinse", 80);
            if (level instanceof ServerLevel sl) {
                if (TemperatureConfig.COMMON.enableParticles.get()) {
                    sl.sendParticles(burning ? ParticleTypes.CLOUD : ParticleTypes.SPLASH,
                            pos.getX() + 0.5, pos.getY() + 1.0, pos.getZ() + 0.5, 8, 0.25, 0.15, 0.25, 0.05);
                }
                if (TemperatureConfig.COMMON.enableDangerSound.get()) {
                    sl.playSound(null, pos, burning ? SoundEvents.FIRE_EXTINGUISH : SoundEvents.GENERIC_SPLASH,
                            SoundSource.PLAYERS, 0.28f, 1.2f);
                }
            }
            LayeredCauldronBlock.lowerFillLevel(state, level, pos);
            TemperatureEffects.whisper(player, data, burning ? "extinguished_steam" : "cauldron_rinse", 0x6AD8EC, 400, false);
            TemperatureData.syncToClient(player, data);
            event.setCancellationResult(InteractionResult.SUCCESS);
            event.setCanceled(true);
        }

        @SubscribeEvent
        public static void onItemConsumed(LivingEntityUseItemEvent.Finish event) {
            if (event.getEntity() instanceof ServerPlayer player) {
                TemperatureEffects.handleItemConsumed(player, event.getItem(), TemperatureData.get(player));
            }
        }

        @SubscribeEvent
        public static void onProjectileImpact(ProjectileImpactEvent event) {
            if (event.getProjectile() instanceof ThrownPotion potion && potion.level() instanceof ServerLevel level) {
                PotionContents contents = potion.getItem().get(DataComponents.POTION_CONTENTS);
                if (contents != null && contents.is(Potions.WATER)) {
                    Vec3 hit = event.getRayTraceResult().getLocation();
                    for (ServerPlayer player : level.getEntitiesOfClass(ServerPlayer.class, new AABB(hit, hit).inflate(3.5))) {
                        if (player.isCreative() || player.isSpectator()) continue;
                        TemperatureData.PlayerTempData data = TemperatureData.get(player);
                        data.wetness = Math.max(data.wetness, 0.75);
                        data.postSwimTicks = 240;
                        if (data.bodyTemp > 38.0) {
                            data.setComfort(2, 420);
                            data.setScenarioMoment("Water Splash", 70);
                        }
                        TemperatureEffects.whisper(player, data, "water_splash_cool", 0x6AD4F5, 600, false);
                        TemperatureData.syncToClient(player, data);
                    }
                }
            } else if (TemperatureConfig.COMMON.enableFunGimmicks.get()
                    && event.getProjectile() instanceof Snowball snowball
                    && snowball.level() instanceof ServerLevel level
                    && event.getRayTraceResult() instanceof EntityHitResult ehr
                    && ehr.getEntity() instanceof ServerPlayer hitPlayer
                    && !hitPlayer.isCreative() && !hitPlayer.isSpectator()) {
                TemperatureData.PlayerTempData data = TemperatureData.get(hitPlayer);
                if (data.bodyTemp >= 37.3) {
                    data.bodyTemp = Math.max(36.8, data.bodyTemp - 0.25);
                    data.wetness = Math.min(1.0, data.wetness + 0.10);
                    data.setScenarioMoment("Snowball Splash", 70);
                    if (TemperatureConfig.COMMON.enableParticles.get()) {
                        level.sendParticles(ParticleTypes.SNOWFLAKE, hitPlayer.getX(), hitPlayer.getY() + 1.1, hitPlayer.getZ(), 5, 0.25, 0.25, 0.25, 0.02);
                    }
                    TemperatureEffects.whisper(hitPlayer, data, "snowball_friend", 0x9BE0FF, 500, false);
                    TemperatureData.syncToClient(hitPlayer, data);
                }
            }
        }

        @SubscribeEvent
        public static void onLivingHeal(LivingHealEvent event) {
            if (!(event.getEntity() instanceof ServerPlayer player)) return;
            if (!TemperatureConfig.COMMON.enablePunishments.get()) return;
            if (event.getAmount() > 1.05f) return;
            TemperatureData.PlayerTempData data = TemperatureData.get(player);
            if (data.bodyTemp < 32.8 || data.bodyTemp >= 40.8) event.setAmount(event.getAmount() * 0.5f);
        }
    }

    // ==================== 8. COMMANDS ====================
    public static final class TemperatureCommands {
        @SubscribeEvent
        public static void onRegisterCommands(RegisterCommandsEvent event) {
            event.getDispatcher().register(Commands.literal("temperature")
                    .then(Commands.literal("get").executes(ctx -> {
                        ServerPlayer player = ctx.getSource().getPlayerOrException();
                        TemperatureData.PlayerTempData data = TemperatureData.get(player);
                        TemperatureState state = TemperatureState.fromCelsius(data.bodyTemp);
                        ctx.getSource().sendSuccess(() -> Component.literal(String.format(Locale.US,
                                "Body: %.2f°C (%s) | Target: %.2f°C | Wet: %.0f%% | %s",
                                data.bodyTemp, Component.translatable(state.getTranslationKey()).getString(),
                                data.targetTemp, data.wetness * 100.0, data.scenarioTag)).withColor(state.getColorRgb()), false);
                        return 1;
                    }))
                    .then(Commands.literal("status").executes(ctx -> {
                        ServerPlayer player = ctx.getSource().getPlayerOrException();
                        TemperatureData.PlayerTempData data = TemperatureData.get(player);
                        TemperatureState state = TemperatureState.fromCelsius(data.bodyTemp);
                        String acclimLabel = data.acclimation <= -0.25 ? String.format(Locale.US, "Cold-Hardy (%.0f%%)", -data.acclimation * 100.0)
                                : (data.acclimation >= 0.25 ? String.format(Locale.US, "Heat-Hardy (%.0f%%)", data.acclimation * 100.0) : "Temperate");
                        StringBuilder buffs = new StringBuilder();
                        if (data.cachedHomeHearth) buffs.append("HomeHearth ");
                        if (data.cachedChimneyFlue) buffs.append("Chimney ");
                        if (data.cachedFanSuctionVent) buffs.append("SuctionVent ");
                        if (data.cachedHuddleActive) buffs.append("Huddle ");
                        if (data.cachedInHotSpring) buffs.append("HotSpring ");
                        if (data.cachedInSableShip) buffs.append("Airship ");
                        if (data.comfortType == 1 && data.comfortTicks > 0) buffs.append("Hearth ");
                        if (data.comfortType == 2 && data.comfortTicks > 0) buffs.append("Refreshed(+8%Spd) ");
                        if ((data.comfortType == 3 || data.comfortType == 4) && data.comfortTicks > 0) buffs.append("Cozy ");
                        if (data.comfortStreakActive) buffs.append("Thriving ");
                        if (data.bedWarmthTicks > 0) buffs.append("Rested ");
                        if (data.freshAirTicks > 0) buffs.append("FreshAir ");
                        if (data.mealTicks > 0) buffs.append("Meal ");
                        if (data.shockTicks > 0) buffs.append(data.shockSign < 0 ? "ColdShock " : "HeatShock ");
                        if (data.alcoholTicks > 0) buffs.append("Tipsy ");
                        if (data.indoorHeatBuildup > 0.72) buffs.append("Stuffy ");
                        if (data.foodBuffKind > 0 && data.foodBuffTicks > 0) buffs.append("FoodBuff ");
                        String active = buffs.length() == 0 ? "None" : buffs.toString().trim();
                        ctx.getSource().sendSuccess(() -> Component.literal(String.format(Locale.US,
                                "[Folio's Temp] %.1f°C (%s) -> %.1f°C | %s [%s]\nAcclimation: %s | Armor Cold: +%.1f°C | Ench: %+.1f°C | Nether Ward: -%.1f°C\nActive: %s",
                                data.bodyTemp, Component.translatable(state.getTranslationKey()).getString(), data.targetTemp,
                                data.scenarioTag, data.shelterKind.name(),
                                acclimLabel, data.armorColdBonus, data.dbgEnchantEffect, data.armorNetherShield, active)), false);
                        return 1;
                    }))
                    .then(Commands.literal("scenarios").executes(ctx -> {
                        ServerPlayer player = ctx.getSource().getPlayerOrException();
                        TemperatureData.PlayerTempData data = TemperatureData.get(player);
                        StringBuilder buffs = new StringBuilder();
                        if (data.comfortType == 1 && data.comfortTicks > 0) buffs.append(Component.translatable("foliostemperature.buff.hearth_warmth").getString()).append(" ");
                        if (data.comfortType == 2 && data.comfortTicks > 0) buffs.append(Component.translatable("foliostemperature.buff.refreshed").getString()).append(" ");
                        if ((data.comfortType == 3 || data.comfortType == 4) && data.comfortTicks > 0) buffs.append(Component.translatable("foliostemperature.buff.rainy_hearth").getString()).append(" ");
                        if (data.comfortStreakActive) buffs.append(Component.translatable("foliostemperature.buff.thriving").getString()).append(" ");
                        if (data.bedWarmthTicks > 0) buffs.append(Component.translatable("foliostemperature.buff.bed_warmth").getString()).append(" ");
                        if (data.shockTicks > 0) buffs.append(Component.translatable("foliostemperature.buff.shock").getString()).append(" ");
                        if (player.hasEffect(MobEffects.FIRE_RESISTANCE)) buffs.append(Component.translatable("foliostemperature.buff.heat_shield").getString()).append(" ");
                        if (player.hasEffect(MobEffects.CONDUIT_POWER)) buffs.append(Component.translatable("foliostemperature.buff.conduit").getString()).append(" ");
                        if (data.indoorHeatBuildup > 0.55) buffs.append(Component.translatable("foliostemperature.buff.stuffy_air").getString()).append(" ");
                        if (data.foodBuffKind > 0 && data.foodBuffTicks > 0) buffs.append(Component.translatable("foliostemperature.buff.food_buff").getString()).append(" ");
                        String activeBuffs = buffs.length() == 0 ? "None" : buffs.toString().trim();
                        ctx.getSource().sendSuccess(() -> Component.literal(String.format(Locale.US,
                                "[Folio's Temp] %s (%s)\nRoom Air: %.1f°C (%+.1f) | Leak: %.0f%% | Vent: %.0f%% (Chimney:%s Fan:%s) | Wind: %.2f\nBadges: %s",
                                data.scenarioTag, data.shelterKind.name(), data.dbgRoomAir, data.roomTempOffset,
                                data.cachedOpeningLeak * 100.0, data.cachedVentilation * 100.0,
                                data.cachedChimneyFlue ? "Y" : "N", data.cachedFanSuctionVent ? "Y" : "N",
                                data.lastWindFactor, activeBuffs)), false);
                        return 1;
                    }))
                    .then(Commands.literal("debug").executes(ctx -> {
                        ServerPlayer player = ctx.getSource().getPlayerOrException();
                        TemperatureData.PlayerTempData data = TemperatureData.get(player);
                        ctx.getSource().sendSuccess(() -> Component.literal(String.format(Locale.US,
                                "[Folio's Temp] Body: %.2f°C -> Target: %.2f°C (%+.3f°C/s) | %s [%s]\n"
                                        + "Felt: %.1f°C | Biome: %.1f | Season: %+.1f | Time: %+.1f | Alt: %+.1f\n"
                                        + "Shelter: %.0f%% | Room: %.1f°C | Leak: %+.1f°C (%.0f%%) | Vent: %.0f%% | Wind: %.2f\n"
                                        + "Blocks: %+.1f°C | Fan: %+.1f°C | Wet: %.0f%% (%+.1f°C) | Act: %+.1f°C\n"
                                        + "Armor: %+.1f°C | Ench: %+.1f°C | Acclim: %.2f (%+.1f°C) | Avg: %.1f°C | Shock: %ds | Grace: %ds",
                                data.bodyTemp, data.targetTemp, data.ratePerSec, data.scenarioTag, data.shelterKind.name(),
                                data.dbgAmbient, data.dbgBiome, data.dbgSeason, data.dbgTime, data.dbgAltitude,
                                data.cachedShelter * 100.0, data.dbgRoomAir, data.dbgLeakPull, data.cachedOpeningLeak * 100.0,
                                data.cachedVentilation * 100.0, data.lastWindFactor,
                                data.dbgBlockNet, data.dbgFanEffect, data.wetness * 100.0, data.dbgWetnessEffect, data.dbgActivity,
                                data.dbgArmorEffect, data.dbgEnchantEffect, data.acclimation, data.dbgAcclimEffect,
                                data.recentAmbientAvg, data.shockTicks / 20, Math.max(0, data.graceTicks) / 20)), false);
                        return 1;
                    }))
                    .then(Commands.literal("set").requires(src -> src.hasPermission(2))
                            .then(Commands.argument("celsius", DoubleArgumentType.doubleArg(25.0, 45.0)).executes(ctx -> {
                                ServerPlayer player = ctx.getSource().getPlayerOrException();
                                double val = DoubleArgumentType.getDouble(ctx, "celsius");
                                TemperatureData.PlayerTempData data = TemperatureData.get(player);
                                data.bodyTemp = val;
                                data.targetTemp = val;
                                data.ratePerSec = 0.0;
                                data.graceTicks = 0;
                                data.corpseRunGrace = false;
                                data.damageTimer = 0;
                                data.shockTicks = 0;
                                data.shockSign = 0;
                                data.lastAlertTier = val < 31.2 ? -1 : (val >= 40.8 ? 1 : 0);
                                data.prevShivering = val < 35.0;
                                data.prevSweating = val >= 39.2;
                                TemperatureData.syncToClient(player, data);
                                ctx.getSource().sendSuccess(() -> Component.literal(
                                        String.format(Locale.US, "Set body temperature to %.1f°C", val)), true);
                                return 1;
                            })))
                    .then(Commands.literal("adapt").requires(src -> src.hasPermission(2))
                            .then(Commands.argument("value", DoubleArgumentType.doubleArg(-1.0, 1.0)).executes(ctx -> {
                                ServerPlayer player = ctx.getSource().getPlayerOrException();
                                double val = DoubleArgumentType.getDouble(ctx, "value");
                                TemperatureData.PlayerTempData data = TemperatureData.get(player);
                                data.acclimation = val;
                                TemperatureData.syncToClient(player, data);
                                ctx.getSource().sendSuccess(() -> Component.literal(
                                        String.format(Locale.US, "Set acclimatization to %.2f (-1 cold .. +1 heat)", val)), true);
                                return 1;
                            })))
                    .then(Commands.literal("reset").requires(src -> src.hasPermission(2)).executes(ctx -> {
                        ServerPlayer player = ctx.getSource().getPlayerOrException();
                        TemperatureData.PlayerTempData data = TemperatureData.get(player);
                        data.resetVolatileOnDeath();
                        data.acclimation = 0.0;
                        data.graceTicks = 0;
                        data.corpseRunGrace = false;
                        TemperatureEffects.updateRefreshedSpeedModifier(player, false);
                        TemperatureData.syncToClient(player, data);
                        ctx.getSource().sendSuccess(() -> Component.literal("Reset body temperature & adaptation to neutral."), true);
                        return 1;
                    })));
        }
    }
}
