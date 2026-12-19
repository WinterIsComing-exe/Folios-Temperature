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
import net.minecraft.tags.TagKey;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.projectile.Snowball;
import net.minecraft.world.entity.projectile.ThrownPotion;
import net.minecraft.world.entity.vehicle.Boat;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.UseAnim;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.LayeredCauldronBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.attachment.AttachmentType;
import net.neoforged.neoforge.common.ModConfigSpec;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.entity.ProjectileImpactEvent;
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

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

@Mod(FoliosTemperature.MODID)
public class FoliosTemperature {
    public static final String MODID = "foliostemperature";
    public static final Logger LOGGER = LoggerFactory.getLogger("FoliosTemperature");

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
            public final ModConfigSpec.DoubleValue tempChangeSpeedMultiplier;
            public final ModConfigSpec.DoubleValue seasonStrength;
            public final ModConfigSpec.DoubleValue shelterStrength;
            public final ModConfigSpec.DoubleValue wetnessStrength;
            public final ModConfigSpec.DoubleValue blockHeatStrength;
            public final ModConfigSpec.BooleanValue enablePunishments;
            public final ModConfigSpec.BooleanValue enableComfortRewards;
            public final ModConfigSpec.BooleanValue enableFunGimmicks;
            public final ModConfigSpec.BooleanValue enablePeriodicDamage;
            public final ModConfigSpec.DoubleValue damageAmount;
            public final ModConfigSpec.IntValue damageIntervalTicks;
            public final ModConfigSpec.BooleanValue enableParticles;
            public final ModConfigSpec.BooleanValue enableDangerSound;
            public final ModConfigSpec.BooleanValue enableDangerToast;
            public final ModConfigSpec.BooleanValue enableFlavorAlerts;
            public final ModConfigSpec.BooleanValue enableSereneSeasonsCompat;
            public final ModConfigSpec.BooleanValue enableThirstCompat;

            Common(ModConfigSpec.Builder b) {
                b.push("general");
                enableMod = b.comment("Master toggle for Folio's Temperature.").define("enableMod", true);
                gracePeriodSeconds = b.comment("Grace seconds on first join or death respawn.")
                        .defineInRange("gracePeriodSeconds", 30, 0, 300);
                tempChangeSpeedMultiplier = b.comment("Global multiplier for thermal shift speed.")
                        .defineInRange("tempChangeSpeedMultiplier", 1.0, 0.1, 5.0);
                b.pop();

                b.push("environment");
                seasonStrength = b.comment("Multiplier for Serene Seasons impact.").defineInRange("seasonStrength", 1.0, 0.0, 3.0);
                shelterStrength = b.comment("How strongly walls, roofs, and glass insulate.").defineInRange("shelterStrength", 1.0, 0.0, 2.0);
                wetnessStrength = b.comment("Multiplier for rain/water and evaporative wind chill.").defineInRange("wetnessStrength", 1.0, 0.0, 2.0);
                blockHeatStrength = b.comment("Multiplier for campfires, stoves, furnaces, lava, and ice.").defineInRange("blockHeatStrength", 1.0, 0.0, 3.0);
                b.pop();

                b.push("gameplay");
                enablePunishments = b.comment("Enable balanced thermal effects and collapse regen slowdown.").define("enablePunishments", true);
                enableComfortRewards = b.comment("Enable Hearth Warmth, Rainy Hearth, and Refreshed bonuses.").define("enableComfortRewards", true);
                enableFunGimmicks = b.comment("Enable shake-off water, cauldron rinse, warming hands, bed warmth, spicy food, shared campfire, and snowball cooling.").define("enableFunGimmicks", true);
                enablePeriodicDamage = b.comment("Enable periodic damage at Critical Cold or Critical Heat.").define("enablePeriodicDamage", true);
                damageAmount = b.comment("Damage per pulse in HP (2.0 = 1 heart).").defineInRange("damageAmount", 1.5, 0.5, 10.0);
                damageIntervalTicks = b.comment("Ticks between damage pulses (20 = 1s).").defineInRange("damageIntervalTicks", 80, 20, 600);
                b.pop();

                b.push("feedback");
                enableParticles = b.comment("Show breath vapor, drying steam, droplets, embers, and sweat.").define("enableParticles", true);
                enableDangerSound = b.comment("Play quiet sound cues for danger, fire warmth, and splashes.").define("enableDangerSound", true);
                enableDangerToast = b.comment("Show critical danger warning whisper.").define("enableDangerToast", true);
                enableFlavorAlerts = b.comment("Send the 90 cozy scenario whispers (rendered italic without a box).").define("enableFlavorAlerts", true);
                b.pop();

                b.push("compatibility");
                enableSereneSeasonsCompat = b.comment("Soft compatibility with Serene Seasons.").define("enableSereneSeasonsCompat", true);
                enableThirstCompat = b.comment("Soft compatibility with Thirst Was Taken.").define("enableThirstCompat", true);
                b.pop();
            }
        }

        public static final class Client {
            public final ModConfigSpec.BooleanValue hudEnabled;
            public final ModConfigSpec.IntValue hudXOffset;
            public final ModConfigSpec.IntValue hudYOffset;
            public final ModConfigSpec.IntValue barHeight;
            public final ModConfigSpec.BooleanValue showCelsius;
            public final ModConfigSpec.BooleanValue alwaysShowStageName;
            public final ModConfigSpec.BooleanValue showScenarioTag;
            public final ModConfigSpec.BooleanValue showFlavorWhisper;
            public final ModConfigSpec.BooleanValue showBuffBadges;
            public final ModConfigSpec.BooleanValue showTrendArrow;
            public final ModConfigSpec.BooleanValue showScrollingRuler;
            public final ModConfigSpec.BooleanValue showTargetPip;
            public final ModConfigSpec.BooleanValue usePixelBitmapFont;
            public final ModConfigSpec.BooleanValue fadeWhenBalanced;

            Client(ModConfigSpec.Builder b) {
                b.push("hud");
                hudEnabled = b.comment("Render the vertical temperature bar beside the hotbar.").define("hudEnabled", true);
                hudXOffset = b.comment("Horizontal pixel offset from right of hotbar.").defineInRange("hudXOffset", 0, -500, 500);
                hudYOffset = b.comment("Vertical pixel offset.").defineInRange("hudYOffset", 0, -500, 500);
                barHeight = b.comment("Total height of the straight glass bar in pixels.").defineInRange("barHeight", 36, 22, 60);
                showCelsius = b.comment("Show Celsius readout beside the bar.").define("showCelsius", true);
                alwaysShowStageName = b.comment("Always show the stage name even when Balanced.").define("alwaysShowStageName", false);
                showScenarioTag = b.comment("Briefly whisper the active cause below the stage name.").define("showScenarioTag", true);
                showFlavorWhisper = b.comment("Show floating italic zero-background scenario whispers.").define("showFlavorWhisper", true);
                showBuffBadges = b.comment("Show mini pixel-art status badges above the bar.").define("showBuffBadges", true);
                showTrendArrow = b.comment("Show minimal 3x2 chevron beside Celsius.").define("showTrendArrow", true);
                showScrollingRuler = b.comment("Show subtle scrolling ruler ticks inside the glass.").define("showScrollingRuler", true);
                showTargetPip = b.comment("Show faint target pip inside the glass.").define("showTargetPip", true);
                usePixelBitmapFont = b.comment("Use legacy 3x5 pixel font instead of native Minecraft font.").define("usePixelBitmapFont", false);
                fadeWhenBalanced = b.comment("Soften bar opacity when peacefully Balanced and steady.").define("fadeWhenBalanced", false);
                b.pop();
            }
        }
    }

    // ==================== 2. STAGES & GRADIENT ====================
    public enum TemperatureState {
        CRITICAL_HYPOTHERMIA("critical_hypothermia", Double.NEGATIVE_INFINITY, 29.5, 0xE8F8FF, true),
        SEVERE_HYPOTHERMIA("severe_hypothermia", 29.5, 31.2, 0x9BD9FF, true),
        HYPOTHERMIA("hypothermia", 31.2, 32.8, 0x4EA9FF, false),
        FREEZING("freezing", 32.8, 34.0, 0x2E88EC, false),
        SHIVERING("shivering", 34.0, 35.0, 0x3596E0, false),
        COLD("cold", 35.0, 35.6, 0x2CAAD6, false),
        CHILLY("chilly", 35.6, 36.1, 0x26C0B8, false),
        COOL("cool", 36.1, 36.5, 0x32C49A, false),
        BALANCED("balanced", 36.5, 37.4, 0x4CC96A, false),
        WARM("warm", 37.4, 37.8, 0xA8D158, false),
        VERY_WARM("very_warm", 37.8, 38.4, 0xE8C640, false),
        HOT("hot", 38.4, 39.2, 0xF09B38, false),
        SWEATING("sweating", 39.2, 40.0, 0xEE6D2E, false),
        HEAT_EXHAUSTION("heat_exhaustion", 40.0, 40.8, 0xE04338, false),
        HEATSTROKE("heatstroke", 40.8, 41.6, 0xCF2630, true),
        CRITICAL_HYPERTHERMIA("critical_hyperthermia", 41.6, Double.POSITIVE_INFINITY, 0xFF425C, true);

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
        public int getColorArgb(int alpha) { return ((alpha & 0xFF) << 24) | (colorRgb & 0xFFFFFF); }
        public boolean isDangerPulse() { return dangerPulse; }
        public boolean isComfortable() { return this == COOL || this == BALANCED || this == WARM; }

        public static TemperatureState fromCelsius(double c) {
            for (TemperatureState s : values()) {
                if (c >= s.minInclusive && c < s.maxExclusive) return s;
            }
            return c < NEUTRAL_C ? CRITICAL_HYPOTHERMIA : CRITICAL_HYPERTHERMIA;
        }

        public static double toNormalized(double c) {
            if (c <= NEUTRAL_C) return Mth.clamp(((c - MIN_DISPLAY_C) / (NEUTRAL_C - MIN_DISPLAY_C)) * 0.5, 0.0, 0.5);
            return Mth.clamp(0.5 + ((c - NEUTRAL_C) / (MAX_DISPLAY_C - NEUTRAL_C)) * 0.5, 0.5, 1.0);
        }

        private static final double[] STOP_POS = {0.00, 0.13, 0.27, 0.39, 0.50, 0.62, 0.74, 0.87, 1.00};
        private static final int[] STOP_COLORS = {
                0xE8F8FF, 0x78CCFF, 0x2E88EC, 0x25B8A8, 0x4CC968, 0xE8C640, 0xEE8330, 0xDC3838, 0x9B162C
        };

        public static int sampleMasterGradient(double norm) {
            double t = Mth.clamp(norm, 0.0, 1.0);
            for (int i = 0; i < STOP_POS.length - 1; i++) {
                if (t <= STOP_POS[i + 1]) {
                    return lerpRgb(STOP_COLORS[i], STOP_COLORS[i + 1], (t - STOP_POS[i]) / (STOP_POS[i + 1] - STOP_POS[i]));
                }
            }
            return STOP_COLORS[STOP_COLORS.length - 1];
        }

        public static int lerpRgb(int c1, int c2, double t) {
            double f = Mth.clamp(t, 0.0, 1.0);
            int r = (int) Math.round(((c1 >> 16) & 0xFF) + (((c2 >> 16) & 0xFF) - ((c1 >> 16) & 0xFF)) * f);
            int g = (int) Math.round(((c1 >> 8) & 0xFF) + (((c2 >> 8) & 0xFF) - ((c1 >> 8) & 0xFF)) * f);
            int b = (int) Math.round((c1 & 0xFF) + ((c2 & 0xFF) - (c1 & 0xFF)) * f);
            return (r << 16) | (g << 8) | b;
        }
    }

    // ==================== 3. PLAYER DATA & NETWORK SYNC ====================
    public static final class TemperatureData {
        public static final DeferredRegister<AttachmentType<?>> ATTACHMENT_TYPES =
                DeferredRegister.create(NeoForgeRegistries.ATTACHMENT_TYPES, MODID);

        public static final Supplier<AttachmentType<PlayerTempData>> PLAYER_TEMP =
                ATTACHMENT_TYPES.register("player_temp",
                        () -> AttachmentType.builder(PlayerTempData::new).serialize(PlayerTempData.CODEC).build());

        public static PlayerTempData get(ServerPlayer player) { return player.getData(PLAYER_TEMP); }

        public static void syncToClient(ServerPlayer player, PlayerTempData data) {
            data.lastSyncedTemp = data.bodyTemp;
            data.lastSyncedScenario = data.scenarioTag;
            int activeComfort = data.comfortTicks > 0 ? data.comfortType : 0;
            int stuffyPct = Mth.clamp((int) Math.round(data.indoorHeatBuildup * 100.0), 0, 100);
            boolean fireRes = player.hasEffect(MobEffects.FIRE_RESISTANCE);
            PacketDistributor.sendToPlayer(player, new TempSyncPayload(
                    data.bodyTemp, data.targetTemp, data.wetness, data.ratePerSec,
                    data.graceTicks, activeComfort, Math.max(0, data.comfortTicks), Math.max(1, data.comfortMaxTicks),
                    Math.max(0, data.bedWarmthTicks), stuffyPct, fireRes, data.scenarioTag));
        }

        public static void sendWhisper(ServerPlayer player, String fullKey, int rgb, boolean priority) {
            PacketDistributor.sendToPlayer(player, new TempWhisperPayload(fullKey, rgb, priority));
        }

        public static void registerPayloads(RegisterPayloadHandlersEvent event) {
            PayloadRegistrar r = event.registrar("4");
            r.playToClient(TempSyncPayload.TYPE, TempSyncPayload.STREAM_CODEC, TemperatureData::handleSync);
            r.playToClient(TempWhisperPayload.TYPE, TempWhisperPayload.STREAM_CODEC, TemperatureData::handleWhisper);
        }

        private static void handleSync(TempSyncPayload p, IPayloadContext ctx) {
            ctx.enqueueWork(() -> ClientCache.update(p));
        }

        private static void handleWhisper(TempWhisperPayload p, IPayloadContext ctx) {
            ctx.enqueueWork(() -> ClientCache.pushWhisper(p.langKey(), p.colorRgb(), p.priority()));
        }

        public static final class PlayerTempData {
            public static final Codec<PlayerTempData> CODEC = RecordCodecBuilder.create(i -> i.group(
                    Codec.DOUBLE.optionalFieldOf("bodyTemp", TemperatureState.NEUTRAL_C).forGetter(d -> d.bodyTemp),
                    Codec.DOUBLE.optionalFieldOf("wetness", 0.0).forGetter(d -> d.wetness),
                    Codec.INT.optionalFieldOf("graceTicks", -1).forGetter(d -> d.graceTicks),
                    Codec.DOUBLE.optionalFieldOf("foodBuffTemp", 0.0).forGetter(d -> d.foodBuffTemp),
                    Codec.INT.optionalFieldOf("foodBuffTicks", 0).forGetter(d -> d.foodBuffTicks),
                    Codec.BOOL.optionalFieldOf("initialized", false).forGetter(d -> d.initialized),
                    Codec.INT.optionalFieldOf("comfortTicks", 0).forGetter(d -> d.comfortTicks),
                    Codec.INT.optionalFieldOf("comfortType", 0).forGetter(d -> d.comfortType)
            ).apply(i, PlayerTempData::new));

            public double bodyTemp, targetTemp, wetness, ratePerSec, foodBuffTemp;
            public int graceTicks, foodBuffTicks, comfortTicks, comfortType, comfortMaxTicks = 500;
            public boolean initialized;

            // Spatial caches
            public double cachedShelter, cachedBlockHeat, cachedBlockCold;
            public double cachedFireProximity, cachedVentilation = 1.0, cachedOpenSides = 1.0;
            public double cachedGlassRoof, cachedNearbyPlayers;
            public boolean cachedHasShade, cachedHasRoof, cachedHasCampfire, cachedSoulFire;
            public boolean cachedOpenDoor, cachedFurnace, cachedBlastFurnace, cachedSmoker, cachedBrewing, cachedStove;

            // Runtime daily-life & biology state
            public double indoorHeatBuildup, lastWindFactor;
            public boolean wasInWater, wasOnGround = true, wasCrouching, wasRaining;
            public int postSwimTicks, bedWarmthTicks, spicyPhase2Ticks, warmingHandsTicks;
            public int shakeCount, shakeWindowTicks, foodBuffKind;
            public int loginTicks, globalWhisperCd, lastSeasonBucket = 99;
            public int lastAlertTier, damageTimer;
            public double prevThirstVal = -1.0;
            public boolean hadColdStress, hadHeatStress, graceEndedAnnounced;
            public boolean prevShivering, prevSweating;

            public String scenarioTag = "", scenarioOverride = "", lastSyncedScenario = "";
            public int scenarioOverrideTicks;
            public double lastSyncedTemp = TemperatureState.NEUTRAL_C;
            public final Map<String, Integer> flavorCooldowns = new HashMap<>();

            public double dbgBiome, dbgSeason, dbgTime, dbgAltitude, dbgWetnessEffect, dbgActivity, dbgAmbient = 20.0;

            public PlayerTempData() { this(TemperatureState.NEUTRAL_C, 0.0, -1, 0.0, 0, false, 0, 0); }

            public PlayerTempData(double bodyTemp, double wetness, int graceTicks, double foodBuffTemp,
                                  int foodBuffTicks, boolean initialized, int comfortTicks, int comfortType) {
                this.bodyTemp = bodyTemp;
                this.targetTemp = bodyTemp;
                this.wetness = wetness;
                this.graceTicks = graceTicks;
                this.foodBuffTemp = foodBuffTemp;
                this.foodBuffTicks = foodBuffTicks;
                this.initialized = initialized;
                this.comfortTicks = comfortTicks;
                this.comfortType = comfortType;
                this.comfortMaxTicks = Math.max(500, comfortTicks);
                this.lastSyncedTemp = bodyTemp;
            }

            public void setComfort(int type, int ticks) {
                this.comfortType = type;
                this.comfortTicks = Math.max(this.comfortTicks, ticks);
                this.comfortMaxTicks = Math.max(this.comfortMaxTicks, this.comfortTicks);
            }

            public void setScenarioMoment(String tag, int ticks) {
                this.scenarioOverride = tag;
                this.scenarioOverrideTicks = ticks;
                this.scenarioTag = tag;
            }

            public void tickTimers() {
                loginTicks++;
                if (globalWhisperCd > 0) globalWhisperCd--;
                if (scenarioOverrideTicks > 0) scenarioOverrideTicks--;
                if (postSwimTicks > 0) postSwimTicks--;
                if (bedWarmthTicks > 0) bedWarmthTicks--;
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

            public void resetVolatileOnDeath() {
                bodyTemp = TemperatureState.NEUTRAL_C;
                targetTemp = TemperatureState.NEUTRAL_C;
                wetness = 0.0;
                foodBuffTemp = 0.0;
                foodBuffTicks = 0;
                foodBuffKind = 0;
                spicyPhase2Ticks = 0;
                comfortTicks = 0;
                comfortType = 0;
                comfortMaxTicks = 500;
                indoorHeatBuildup = 0.0;
                postSwimTicks = 0;
                bedWarmthTicks = 0;
                warmingHandsTicks = 0;
                shakeCount = 0;
                shakeWindowTicks = 0;
                wasInWater = false;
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
                scenarioOverride = "";
                scenarioOverrideTicks = 0;
                scenarioTag = "";
                graceTicks = TemperatureConfig.COMMON.gracePeriodSeconds.get() * 20;
            }
        }

        public record TempSyncPayload(
                double bodyTemp, double targetTemp, double wetness, double ratePerSec,
                int graceTicks, int comfortType, int comfortTicks, int comfortMaxTicks,
                int bedWarmthTicks, int stuffyLevel, boolean fireResActive, String scenarioTag
        ) implements CustomPacketPayload {
            public static final Type<TempSyncPayload> TYPE =
                    new Type<>(ResourceLocation.fromNamespaceAndPath(MODID, "temp_sync"));
            public static final StreamCodec<FriendlyByteBuf, TempSyncPayload> STREAM_CODEC = StreamCodec.of(
                    (b, p) -> {
                        b.writeDouble(p.bodyTemp());
                        b.writeDouble(p.targetTemp());
                        b.writeDouble(p.wetness());
                        b.writeDouble(p.ratePerSec());
                        b.writeVarInt(p.graceTicks());
                        b.writeVarInt(p.comfortType());
                        b.writeVarInt(p.comfortTicks());
                        b.writeVarInt(p.comfortMaxTicks());
                        b.writeVarInt(p.bedWarmthTicks());
                        b.writeVarInt(p.stuffyLevel());
                        b.writeBoolean(p.fireResActive());
                        b.writeUtf(p.scenarioTag() == null ? "" : p.scenarioTag(), 48);
                    },
                    b -> new TempSyncPayload(
                            b.readDouble(), b.readDouble(), b.readDouble(), b.readDouble(),
                            b.readVarInt(), b.readVarInt(), b.readVarInt(), b.readVarInt(),
                            b.readVarInt(), b.readVarInt(), b.readBoolean(), b.readUtf(48))
            );
            @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
        }

        public record TempWhisperPayload(String langKey, int colorRgb, boolean priority) implements CustomPacketPayload {
            public static final Type<TempWhisperPayload> TYPE =
                    new Type<>(ResourceLocation.fromNamespaceAndPath(MODID, "temp_whisper"));
            public static final StreamCodec<FriendlyByteBuf, TempWhisperPayload> STREAM_CODEC = StreamCodec.of(
                    (b, p) -> {
                        b.writeUtf(p.langKey(), 80);
                        b.writeInt(p.colorRgb());
                        b.writeBoolean(p.priority());
                    },
                    b -> new TempWhisperPayload(b.readUtf(80), b.readInt(), b.readBoolean())
            );
            @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
        }

        public static final class ClientCache {
            public static volatile double serverBodyTemp = TemperatureState.NEUTRAL_C;
            public static volatile double serverTargetTemp = TemperatureState.NEUTRAL_C;
            public static volatile double wetness = 0.0;
            public static volatile double ratePerSec = 0.0;
            public static volatile int graceTicks = 0;
            public static volatile int comfortType = 0;
            public static volatile int comfortTicks = 0;
            public static volatile int comfortMaxTicks = 500;
            public static volatile int bedWarmthTicks = 0;
            public static volatile int stuffyLevel = 0;
            public static volatile boolean fireResActive = false;
            public static volatile String scenarioTag = "";
            public static volatile String whisperKey = "";
            public static volatile int whisperColorRgb = 0xE6ECF5;
            public static volatile long whisperSeq = 0L;
            public static volatile boolean whisperPriority = false;
            public static volatile long lastUpdateNanos = 0L;
            public static volatile boolean received = false;

            public static void update(TempSyncPayload p) {
                serverBodyTemp = p.bodyTemp();
                serverTargetTemp = p.targetTemp();
                wetness = p.wetness();
                ratePerSec = p.ratePerSec();
                graceTicks = p.graceTicks();
                comfortType = p.comfortType();
                comfortTicks = p.comfortTicks();
                comfortMaxTicks = Math.max(1, p.comfortMaxTicks());
                bedWarmthTicks = p.bedWarmthTicks();
                stuffyLevel = p.stuffyLevel();
                fireResActive = p.fireResActive();
                scenarioTag = p.scenarioTag() == null ? "" : p.scenarioTag();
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
                serverBodyTemp = TemperatureState.NEUTRAL_C;
                serverTargetTemp = TemperatureState.NEUTRAL_C;
                wetness = 0.0;
                ratePerSec = 0.0;
                graceTicks = 0;
                comfortType = 0;
                comfortTicks = 0;
                comfortMaxTicks = 500;
                bedWarmthTicks = 0;
                stuffyLevel = 0;
                fireResActive = false;
                scenarioTag = "";
                whisperKey = "";
                whisperColorRgb = 0xE6ECF5;
                whisperSeq = 0L;
                whisperPriority = false;
                lastUpdateNanos = 0L;
                received = false;
            }
        }
    }

    // ==================== 4. SOFT MOD COMPATIBILITY ====================
    public static final class TemperatureCompat {
        private static boolean sereneLoaded, thirstLoaded, thirstScanDone;
        private static Method getSeasonStateMethod, usesSeasonsMethod, getSubSeasonMethod;
        private static Method getDayMethod, getSubSeasonDurationMethod, getSeasonCycleTicksMethod, getCycleDurationMethod;
        private static AttachmentType<?> thirstAttachment;
        private static Method thirstAddExhaustion, thirstGetThirst;

        public static void init() {
            sereneLoaded = ModList.get().isLoaded("sereneseasons");
            if (sereneLoaded) {
                try {
                    Class<?> helperClass = Class.forName("sereneseasons.api.season.SeasonHelper");
                    getSeasonStateMethod = helperClass.getMethod("getSeasonState", Level.class);
                    try { usesSeasonsMethod = helperClass.getMethod("usesSeasons", Level.class); } catch (Throwable ignored) {}
                    Class<?> stateClass = Class.forName("sereneseasons.api.season.ISeasonState");
                    getSubSeasonMethod = stateClass.getMethod("getSubSeason");
                    try { getDayMethod = stateClass.getMethod("getDay"); } catch (Throwable ignored) {}
                    try { getSubSeasonDurationMethod = stateClass.getMethod("getSubSeasonDuration"); } catch (Throwable ignored) {}
                    try { getSeasonCycleTicksMethod = stateClass.getMethod("getSeasonCycleTicks"); } catch (Throwable ignored) {}
                    try { getCycleDurationMethod = stateClass.getMethod("getCycleDuration"); } catch (Throwable ignored) {}
                    LOGGER.info("Serene Seasons detected! Multi-day sub-season integration enabled.");
                } catch (Throwable t) {
                    sereneLoaded = false;
                }
            }
            thirstLoaded = ModList.get().isLoaded("thirst");
            if (thirstLoaded) LOGGER.info("Thirst Was Taken detected! Enabling hydration link.");
        }

        public static double getSeasonAmbientOffset(Level level, double baseBiomeTemp) {
            if (!sereneLoaded || !TemperatureConfig.COMMON.enableSereneSeasonsCompat.get()
                    || getSeasonStateMethod == null || getSubSeasonMethod == null) return 0.0;
            try {
                if (usesSeasonsMethod != null) {
                    Object uses = usesSeasonsMethod.invoke(null, level);
                    if (uses instanceof Boolean b && !b) return 0.0;
                } else if (level.dimension() != Level.OVERWORLD) {
                    return 0.0;
                }
                Object state = getSeasonStateMethod.invoke(null, level);
                if (state == null) return 0.0;

                double angle;
                if (getSeasonCycleTicksMethod != null && getCycleDurationMethod != null) {
                    double cycleTicks = ((Number) getSeasonCycleTicksMethod.invoke(state)).doubleValue();
                    double cycleDur = Math.max(1.0, ((Number) getCycleDurationMethod.invoke(state)).doubleValue());
                    angle = (((cycleTicks % cycleDur) / cycleDur) - 0.375) * (Math.PI * 2.0);
                } else {
                    Object subObj = getSubSeasonMethod.invoke(state);
                    if (!(subObj instanceof Enum<?> subEnum)) return 0.0;
                    double subIndex = subEnum.ordinal();
                    if (getDayMethod != null && getSubSeasonDurationMethod != null) {
                        double day = ((Number) getDayMethod.invoke(state)).doubleValue();
                        double subDur = Math.max(1.0, ((Number) getSubSeasonDurationMethod.invoke(state)).doubleValue());
                        subIndex += Mth.clamp((day % subDur) / subDur, 0.0, 0.99);
                    }
                    angle = ((subIndex - 4.5) / 12.0) * (Math.PI * 2.0);
                }
                double wave = Math.cos(angle);
                double latDamp = baseBiomeTemp > 1.3 ? 0.40 : 1.0;
                return wave * (wave >= 0 ? 7.5 : 11.5) * latDamp * TemperatureConfig.COMMON.seasonStrength.get();
            } catch (Throwable t) {
                return 0.0;
            }
        }

        private static void ensureThirstScanned() {
            if (thirstScanDone || !thirstLoaded) return;
            thirstScanDone = true;
            for (Map.Entry<ResourceKey<AttachmentType<?>>, AttachmentType<?>> e : NeoForgeRegistries.ATTACHMENT_TYPES.entrySet()) {
                if (e.getKey().location().getNamespace().equals("thirst")) {
                    thirstAttachment = e.getValue();
                    break;
                }
            }
        }

        public static void applyHeatThirstExhaustion(ServerPlayer player, float amount) {
            if (!thirstLoaded || !TemperatureConfig.COMMON.enableThirstCompat.get() || amount <= 0.0f) return;
            ensureThirstScanned();
            if (thirstAttachment == null) return;
            try {
                Object d = player.getData(thirstAttachment);
                if (d == null) return;
                if (thirstAddExhaustion == null) {
                    for (Method m : d.getClass().getMethods()) {
                        if ((m.getName().equals("addExhaustion") || m.getName().equals("increaseExhaustion"))
                                && m.getParameterCount() == 1
                                && (m.getParameterTypes()[0] == float.class || m.getParameterTypes()[0] == double.class)) {
                            thirstAddExhaustion = m;
                            break;
                        }
                    }
                }
                if (thirstAddExhaustion != null) thirstAddExhaustion.invoke(d, amount);
            } catch (Throwable ignored) {}
        }

        public static double pollThirstRatioAndDrinkCheck(ServerPlayer player, TemperatureData.PlayerTempData tempData) {
            if (!thirstLoaded || !TemperatureConfig.COMMON.enableThirstCompat.get()) return 1.0;
            ensureThirstScanned();
            if (thirstAttachment == null) return 1.0;
            try {
                Object d = player.getData(thirstAttachment);
                if (d == null) return 1.0;
                if (thirstGetThirst == null) {
                    for (Method m : d.getClass().getMethods()) {
                        if ((m.getName().equals("getThirst") || m.getName().equals("getThirstLevel")) && m.getParameterCount() == 0) {
                            thirstGetThirst = m;
                            break;
                        }
                    }
                }
                if (thirstGetThirst != null) {
                    double curr = ((Number) thirstGetThirst.invoke(d)).doubleValue();
                    if (tempData.prevThirstVal >= 0 && curr - tempData.prevThirstVal >= 1.0) {
                        tempData.foodBuffTemp = -1.1;
                        tempData.foodBuffTicks = 600;
                        tempData.foodBuffKind = 2;
                        tempData.setScenarioMoment("Cool Drink", 70);
                        if (tempData.bodyTemp > 38.0) tempData.setComfort(2, 400);
                        TemperatureEffects.whisper(player, tempData, "cold_drink", 0x6AD4F5, 1200, false);
                    }
                    tempData.prevThirstVal = curr;
                    return Mth.clamp(curr / 20.0, 0.0, 1.0);
                }
            } catch (Throwable ignored) {}
            return 1.0;
        }
    }

    // ==================== 5. THERMAL CALCULATOR & 90-SCENARIO ENGINE ====================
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
        private static final TagKey<Block> C_GLASS_BLOCKS = BlockTags.create(ResourceLocation.fromNamespaceAndPath("c", "glass_blocks"));
        private static final TagKey<Block> C_GLASS_PANES = BlockTags.create(ResourceLocation.fromNamespaceAndPath("c", "glass_panes"));

        public static void tickPlayer(ServerPlayer player, TemperatureData.PlayerTempData data) {
            ServerLevel level = player.serverLevel();
            BlockPos pos = player.blockPosition();
            data.tickTimers();

            if (data.graceTicks < 0) data.graceTicks = TemperatureConfig.COMMON.gracePeriodSeconds.get() * 20;

            if (player.tickCount % 10 == 0) {
                updateShelterAndShade(level, pos, data);
                updateNearbyBlocks(level, pos, data);
                data.cachedNearbyPlayers = level.getEntitiesOfClass(ServerPlayer.class, new AABB(pos).inflate(6.0),
                        p -> p != player && !p.isSpectator()).size();
            }

            double dt = 0.05;
            boolean gimmicks = TemperatureConfig.COMMON.enableFunGimmicks.get();
            boolean inBoat = player.getVehicle() instanceof Boat;
            boolean inWater = !inBoat && player.isInWaterOrBubble();
            boolean raining = level.isRaining();
            boolean isStorm = level.isThundering();
            boolean inRain = !inBoat && level.isRainingAt(pos.above());
            boolean onGround = player.onGround();
            boolean crouching = player.isShiftKeyDown();

            // 1. Shake off water gimmick (hop 3 times or crouch-tap 3 times while damp)
            if (gimmicks && !inWater && !inRain && data.wetness > 0.24) {
                boolean hopped = !onGround && data.wasOnGround && player.getDeltaMovement().y > 0.22;
                boolean crouchTap = crouching && !data.wasCrouching;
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

            // 2. Biome classification
            Holder<Biome> biomeHolder = level.getBiome(pos);
            Biome biome = biomeHolder.value();
            float rawBiomeTemp = biome.getBaseTemperature();
            float downfall = Mth.clamp(biome.getModifiedClimateSettings().downfall(), 0.0f, 1.0f);
            String biomePath = biomeHolder.unwrapKey().map(k -> k.location().getPath()).orElse("");

            boolean isNether = level.dimension() == Level.NETHER;
            boolean isEnd = level.dimension() == Level.END;
            boolean isSavanna = biomeHolder.is(BiomeTags.IS_SAVANNA) || biomeHolder.is(C_IS_SAVANNA) || biomePath.contains("savanna");
            boolean isBadlands = biomeHolder.is(BiomeTags.IS_BADLANDS) || biomePath.contains("badlands") || biomePath.contains("mesa");
            boolean isDesert = biomeHolder.is(C_IS_DESERT) || biomePath.contains("desert");
            boolean isJungle = biomeHolder.is(BiomeTags.IS_JUNGLE) || biomePath.contains("jungle");
            boolean isLushCave = biomePath.contains("lush_caves");
            boolean isOceanOrRiver = biomeHolder.is(BiomeTags.IS_OCEAN) || biomeHolder.is(BiomeTags.IS_RIVER);
            boolean isBeach = biomePath.contains("beach") || biomePath.contains("shore");

            double ambientC;
            if (isNether) ambientC = 44.0;
            else if (isEnd) ambientC = -9.0;
            else if (isSavanna) ambientC = 25.5;
            else if (isJungle) ambientC = 26.5;
            else if (isBadlands) ambientC = 29.0;
            else if (isDesert) ambientC = 30.5;
            else {
                ambientC = 9.0 + Mth.clamp(rawBiomeTemp, -0.7f, 1.3f) * 13.5;
                if (biomeHolder.is(C_IS_SNOWY) || biomeHolder.is(C_IS_ICY) || biomePath.contains("snow") || biomePath.contains("frozen") || biomePath.contains("ice")) {
                    ambientC = Math.min(ambientC, -4.5);
                }
                if (biomeHolder.is(C_IS_COLD)) ambientC -= 4.0;
                if (biomeHolder.is(C_IS_HOT) && !isSavanna) ambientC += 2.5;
                if (isOceanOrRiver && rawBiomeTemp >= 0.4f) ambientC = Math.min(ambientC, 17.5);
            }
            data.dbgBiome = ambientC;

            // 3. Serene Seasons offset & subtle transition whisper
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

            // 4. Solar radiation, sunroom glass, helmet sun-hat shade & night cooling
            long dayTick = level.getDayTime() % 24000L;
            double timeOffset = 0.0, sunWave = 0.0;
            double dryness = 1.0 - downfall;
            boolean hasHelmet = !player.getItemBySlot(EquipmentSlot.HEAD).isEmpty();
            if (!isNether && !isEnd && level.dimensionType().hasSkyLight()) {
                sunWave = Math.sin((dayTick / 24000.0) * Math.PI * 2.0);
                if (sunWave > 0) {
                    double maxSun = 3.5 + dryness * 4.5;
                    if (raining) maxSun *= 0.2;
                    if (data.cachedHasShade) maxSun *= 0.28;
                    if (hasHelmet) maxSun -= 1.4;
                    timeOffset = sunWave * Math.max(0.0, maxSun);
                    if (data.cachedGlassRoof > 0.25 && !raining) {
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
            }
            data.dbgTime = timeOffset;

            // 5. Altitude & caves
            double altOffset = 0.0;
            int y = pos.getY();
            if (!isNether && !isEnd) {
                if (y > 100) altOffset = Math.max(-10.0, -(y - 100) * 0.045);
                else if (y < 52 && data.cachedShelter > 0.35) {
                    double caveDepth = Mth.clamp((52.0 - y) / 36.0, 0.0, 1.0);
                    double outside = ambientC + seasonOffset + timeOffset;
                    double caveRock = y < -30 ? 20.0 : 15.0;
                    altOffset = (caveRock - outside) * caveDepth * 0.45;
                }
            }
            data.dbgAltitude = altOffset;

            // 6. Wind estimate
            double windFactor = 0.0;
            if (!isNether && !isEnd) {
                windFactor = data.cachedOpenSides * (data.cachedHasRoof ? 0.22 : 0.72);
                if (y > 95) windFactor += Mth.clamp((y - 95) / 80.0, 0.0, 0.55);
                if (raining && !data.cachedHasRoof) windFactor += isStorm ? 0.55 : 0.25;
                if (isOceanOrRiver || isBeach) windFactor += 0.22;
                if (player.isFallFlying()) windFactor += 1.0;
            }
            data.lastWindFactor = Mth.clamp(windFactor, 0.0, 1.8);

            // 7. Rain start detection
            if (raining && !data.wasRaining && !isNether && !isEnd && !data.cachedHasRoof && data.loginTicks > 100) {
                TemperatureEffects.whisper(player, data, "first_rain_drops", 0x9ACBF0, 2400, false);
            }
            data.wasRaining = raining;

            // 8. Water entry, Thermal Shock vs Instant Relief & Post-Swim Wind
            double outdoorAmbient = ambientC + seasonOffset + timeOffset + altOffset;
            if (inWater) {
                if (!data.wasInWater && gimmicks) {
                    if (data.bodyTemp >= 38.6) {
                        data.bodyTemp = Math.max(37.4, data.bodyTemp - 0.45);
                        data.setComfort(2, 450);
                        data.setScenarioMoment("Instant Relief", 80);
                        if (TemperatureConfig.COMMON.enableParticles.get()) {
                            level.sendParticles(ParticleTypes.CLOUD, player.getX(), player.getY() + 1.0, player.getZ(), 8, 0.35, 0.25, 0.35, 0.03);
                        }
                        if (TemperatureConfig.COMMON.enableDangerSound.get()) {
                            level.playSound(null, pos, SoundEvents.FIRE_EXTINGUISH, SoundSource.PLAYERS, 0.22f, 1.3f);
                        }
                        TemperatureEffects.whisper(player, data, "instant_relief", 0x6BE8D8, 1200, false);
                    } else if (outdoorAmbient < 8.0 && data.bodyTemp >= 36.2) {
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
                data.wasInWater = true;
                data.postSwimTicks = 0;
                data.wetness = Math.min(1.0, data.wetness + 0.55 * dt);
            } else {
                if (data.wasInWater) {
                    data.wasInWater = false;
                    if (data.wetness > 0.22) {
                        data.postSwimTicks = 300;
                        if (gimmicks && data.lastWindFactor > 0.30 && data.cachedFireProximity < 0.2) {
                            String key = outdoorAmbient < 14.0 ? "post_swim_chill" : (isBeach ? "beach_breeze" : "post_swim_wind");
                            TemperatureEffects.whisper(player, data, key, 0x7AC8F2, 1200, false);
                        }
                    }
                }
                if (inRain && data.cachedShelter < 0.5) {
                    data.wetness = Math.min(1.0, data.wetness + 0.12 * dt);
                    if (isStorm) TemperatureEffects.whisper(player, data, "soaked_storm", 0x7BAEE0, 2000, false);
                    else if (outdoorAmbient < 14.0) TemperatureEffects.whisper(player, data, "chilled_rain", 0x84C2EE, 2000, false);
                    else TemperatureEffects.whisper(player, data, "warm_rain_walk", 0x9ED8E8, 2200, false);
                } else {
                    double sunDry = (!data.cachedHasShade && !raining && sunWave > 0.2 && !data.cachedHasRoof) ? 0.018 : 0.0;
                    double drySpeed = 0.018 + sunDry + data.cachedBlockHeat * 0.018 + data.cachedShelter * 0.010 + data.lastWindFactor * 0.010;
                    data.wetness = Math.max(0.0, data.wetness - drySpeed * dt);
                    if (sunDry > 0.0 && data.wetness > 0.25 && outdoorAmbient > 18.0) {
                        TemperatureEffects.whisper(player, data, "sun_drying", 0xE8D998, 2400, false);
                    }
                }
            }

            // 9. Indoor fireplace heat buildup, ventilation & open-door drafts
            boolean hasIndoorFire = data.cachedShelter > 0.52 && data.cachedFireProximity > 0.18;
            if (hasIndoorFire) {
                double soulDamp = data.cachedSoulFire ? 0.55 : 1.0;
                double trapFactor = Mth.clamp(1.0 - data.cachedVentilation, 0.0, 1.0);
                double targetBuildup = Mth.clamp((0.24 + trapFactor * 0.76) * soulDamp, 0.0, 1.0);
                data.indoorHeatBuildup += (targetBuildup - data.indoorHeatBuildup) * (0.04 * dt);

                if (gimmicks && trapFactor > 0.55 && data.indoorHeatBuildup > 0.72) {
                    TemperatureEffects.whisper(player, data, data.indoorHeatBuildup > 0.85 ? "needs_vent" : "stuffy_hearth", 0xE8B968, 2200, false);
                    if (TemperatureConfig.COMMON.enableParticles.get() && player.tickCount % 38 == 0) {
                        level.sendParticles(ParticleTypes.CAMPFIRE_COSY_SMOKE, player.getX(), player.getEyeY() + 0.9, player.getZ(), 1, 0.5, 0.1, 0.5, 0.006);
                    }
                } else if (data.cachedVentilation > 0.72) {
                    TemperatureEffects.whisper(player, data, "vented_hearth", 0xD8E2D0, 3000, false);
                }
            } else {
                data.indoorHeatBuildup = Math.max(0.0, data.indoorHeatBuildup - (0.06 + data.cachedVentilation * 0.10) * dt);
            }
            double indoorTrapOffset = data.indoorHeatBuildup * 4.5;
            if (data.cachedOpenDoor && data.cachedShelter > 0.45 && outdoorAmbient < 12.0) {
                indoorTrapOffset -= 1.8;
                TemperatureEffects.whisper(player, data, "open_door_draft", 0x9AC8E8, 2400, false);
            }

            double shelter = Mth.clamp(data.cachedShelter * TemperatureConfig.COMMON.shelterStrength.get(), 0.0, 0.88);
            double shelteredAmbient = isNether
                    ? Mth.lerp(shelter * 0.55, outdoorAmbient, 31.0)
                    : Mth.lerp(shelter * 0.68, outdoorAmbient, 20.5);
            shelteredAmbient += indoorTrapOffset;

            // 10. Wetness + Evaporative Wind Chill
            double wetnessEffect = 0.0;
            if (data.wetness > 0.01) {
                double wetScale = data.wetness * TemperatureConfig.COMMON.wetnessStrength.get();
                if (inWater) {
                    wetnessEffect = (isOceanOrRiver && ambientC < 5.0 ? -15.0 : -11.0) * wetScale;
                } else {
                    double windBoost = 0.55 + data.lastWindFactor * 0.72;
                    if (shelteredAmbient < 24.5) {
                        wetnessEffect = -8.2 * wetScale * windBoost * (1.0 - shelter * 0.52);
                    } else if (shelteredAmbient > 27.5) {
                        double evapStrength = (0.55 + dryness * 0.65) * (0.75 + data.lastWindFactor * 0.55);
                        wetnessEffect = -10.5 * wetScale * evapStrength;
                        if (isDesert && data.wetness > 0.25) {
                            TemperatureEffects.whisper(player, data, "desert_evap", 0x8CDCE0, 2400, false);
                        }
                    } else if (data.postSwimTicks > 0 || data.lastWindFactor > 0.35) {
                        wetnessEffect = -4.8 * wetScale * windBoost;
                    }
                }
            }
            data.dbgWetnessEffect = wetnessEffect;

            // 11. Cozy combos: Rainy Hearth, Warming Hands, Shared Campfire & Shared Shelter
            boolean rainyHearth = data.cachedHasRoof && data.cachedShelter > 0.45 && data.cachedFireProximity > 0.2
                    && raining && !isNether && !isEnd && !inWater;
            boolean stillOrCrouch = crouching || player.getDeltaMovement().horizontalDistanceSqr() < 0.002;
            boolean warmingHandsNow = gimmicks && data.cachedFireProximity > 0.42 && !inWater && stillOrCrouch;

            if (warmingHandsNow) {
                data.warmingHandsTicks++;
                if (data.warmingHandsTicks == 50) {
                    data.setComfort(1, 600);
                    TemperatureEffects.whisper(player, data,
                            data.cachedSoulFire ? "soul_flame" : "warming_hands",
                            data.cachedSoulFire ? 0x82D8F2 : 0xF0AC56, 1500, false);
                    if (TemperatureConfig.COMMON.enableDangerSound.get()) {
                        level.playSound(null, pos, SoundEvents.CAMPFIRE_CRACKLE, SoundSource.BLOCKS, 0.30f, 1.0f);
                    }
                }
                if (data.cachedNearbyPlayers > 0 && data.cachedHasCampfire) {
                    TemperatureEffects.whisper(player, data, "shared_campfire", 0xF5BE74, 3000, false);
                }
            } else {
                data.warmingHandsTicks = 0;
            }

            if (rainyHearth && TemperatureConfig.COMMON.enableComfortRewards.get()) {
                if (data.comfortType == 0 || data.comfortTicks < 100) data.setComfort(3, 360);
                TemperatureEffects.whisper(player, data, "rainy_hearth", 0xF0BE6E, 2600, false);
            }
            if (data.cachedShelter > 0.65 && data.cachedNearbyPlayers > 0 && (raining || outdoorAmbient < 6.0)) {
                TemperatureEffects.whisper(player, data, "shared_shelter", 0xD8C6A0, 3200, false);
            }

            // 12. Workstation, Lamp, Biome & Daily Whispers
            contextualWhispers(player, data, isNether, isEnd, isDesert, isBadlands, isSavanna, isJungle, isLushCave,
                    raining, isStorm, inWater, inRain, sunWave, dayTick, outdoorAmbient, y, stillOrCrouch);

            // 13. Activity, Resting in Shade, Elytra & Held Items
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
            if (stillOrCrouch && (data.cachedHasShade || inBoat) && shelteredAmbient > 26.0) {
                activityOffset -= 1.4;
                TemperatureEffects.whisper(player, data, "rest_in_shade", 0x9CD4BE, 2600, false);
            }
            double heldNet = Mth.clamp(getHeldWarmth(player.getMainHandItem()) + getHeldWarmth(player.getOffhandItem()) * 0.7, -2.5, 2.5);
            if (heldNet <= -1.2 && data.bodyTemp > 37.3) {
                TemperatureEffects.whisper(player, data, "ice_pack", 0x98DCFF, 2000, false);
            } else if (heldNet >= 1.2 && (outdoorAmbient < 13.0 || y < 48)) {
                boolean hasLava = player.getMainHandItem().is(Items.LAVA_BUCKET) || player.getOffhandItem().is(Items.LAVA_BUCKET);
                String key = hasLava ? "lava_bucket_warm" : (y < 48 ? "torch_cave" : "lantern_pocket");
                TemperatureEffects.whisper(player, data, key, 0xF2C278, 2200, false);
            }
            activityOffset += heldNet;
            data.dbgActivity = activityOffset;

            double blockNet = (data.cachedBlockHeat - data.cachedBlockCold) * TemperatureConfig.COMMON.blockHeatStrength.get();
            if (warmingHandsNow) blockNet += 2.2 + (data.cachedNearbyPlayers > 0 ? 1.0 : 0.0);

            double hazardOffset = 0.0, hazardSpeed = 1.0;
            if (player.isInLava()) { hazardOffset += 30.0; hazardSpeed = 12.0; }
            else if (player.isOnFire()) { hazardOffset += 18.0; hazardSpeed = 5.0; }
            if (player.isInPowderSnow) { hazardOffset -= 18.0; hazardSpeed = 4.0; }

            double perceivedAmbient = shelteredAmbient + wetnessEffect + activityOffset + blockNet + hazardOffset;
            data.dbgAmbient = perceivedAmbient;

            double armorStabilization = Mth.clamp(player.getArmorValue() * 0.007, 0.0, 0.14);
            double rawTarget;
            if (perceivedAmbient >= 16.0 && perceivedAmbient <= 27.0) {
                rawTarget = Mth.lerp((perceivedAmbient - 16.0) / 11.0, 36.65, 37.35);
            } else if (perceivedAmbient < 16.0) {
                rawTarget = 36.65 - Math.pow((16.0 - perceivedAmbient) / 4.0, 1.24);
            } else {
                rawTarget = 37.35 + Math.pow((perceivedAmbient - 27.0) / 5.2, 1.18);
            }
            double targetCore = Mth.lerp(armorStabilization, rawTarget, TemperatureState.NEUTRAL_C);
            targetCore += Math.sin(((dayTick - 3000L) / 24000.0) * Math.PI * 2.0) * 0.25;

            double thirstRatio = TemperatureCompat.pollThirstRatioAndDrinkCheck(player, data);
            boolean starving = player.getFoodData().getFoodLevel() <= 4;
            boolean dehydrated = thirstRatio < 0.30;

            boolean directHazard = hazardSpeed > 1.1 || (inWater && ambientC < 0.0) || isNether;
            if (!directHazard) {
                targetCore = Mth.clamp(targetCore, starving ? 32.8 : 33.8, dehydrated ? 40.7 : 39.7);
            }
            if (inWater && player.hasEffect(MobEffects.CONDUIT_POWER)) {
                targetCore = Mth.clamp(targetCore, 36.2, 37.6);
                TemperatureEffects.whisper(player, data, "conduit_steady", 0x76E4E8, 3600, false);
            }

            // Food / spicy 2-phase buffers
            if (data.foodBuffTicks > 0) {
                data.foodBuffTicks--;
                targetCore += data.foodBuffTemp;
                if (data.foodBuffTicks == 0) {
                    if (data.spicyPhase2Ticks > 0) {
                        data.foodBuffTemp = -0.9;
                        data.foodBuffTicks = data.spicyPhase2Ticks;
                        data.spicyPhase2Ticks = 0;
                        data.foodBuffKind = 5;
                        data.setScenarioMoment("Spicy Sweat", 70);
                        TemperatureEffects.whisper(player, data, "spicy_sweat", 0x7CD8E8, 900, false);
                    } else {
                        data.foodBuffTemp = 0.0;
                        data.foodBuffKind = 0;
                    }
                }
            }
            if (data.bedWarmthTicks > 0 && targetCore < 36.8) targetCore = Mth.lerp(0.65, targetCore, 37.0);
            if (data.comfortTicks > 0) {
                data.comfortTicks--;
                if (data.comfortType == 2 && targetCore > 37.4) targetCore -= 1.2;
                else if (data.comfortType == 3 && (targetCore < 36.5 || targetCore > 37.6)) targetCore = Mth.lerp(0.35, targetCore, 37.0);
            } else {
                data.comfortType = 0;
            }

            targetCore = Mth.clamp(targetCore, 27.5, 43.2);
            data.targetTemp = targetCore;

            // 14. 3-Phase thermal inertia
            double diff = targetCore - data.bodyTemp;
            double baseRate = (data.bodyTemp >= 36.0 && data.bodyTemp <= 37.8)
                    ? 0.065 + Math.min(0.08, Math.abs(diff) * 0.02)
                    : 0.045 + Math.min(0.07, Math.abs(diff) * 0.015);
            if (!directHazard) {
                if (diff < 0 && data.bodyTemp < 35.6 && !starving) baseRate *= (data.bodyTemp < 34.2 ? 0.22 : 0.42);
                else if (diff > 0 && data.bodyTemp > 38.3 && !dehydrated) baseRate *= (data.bodyTemp > 39.5 ? 0.22 : 0.42);
            }
            if ((data.bodyTemp < 36.2 && diff > 0) || (data.bodyTemp > 37.8 && diff < 0)) baseRate *= 1.55;
            if (warmingHandsNow && diff > 0) baseRate *= 1.35;
            if (inWater && diff < 0) baseRate *= 2.0;
            baseRate *= hazardSpeed * TemperatureConfig.COMMON.tempChangeSpeedMultiplier.get();

            if (data.graceTicks > 0) {
                data.graceTicks--;
                if (hazardSpeed <= 1.1) baseRate *= 0.35;
                if (data.graceTicks == 0 && !data.graceEndedAnnounced) {
                    data.graceEndedAnnounced = true;
                    TemperatureEffects.whisper(player, data, "grace_period_end", 0xC8D4E0, 6000, false);
                }
            }

            double maxStep = baseRate * dt;
            double oldTemp = data.bodyTemp;
            data.bodyTemp = Math.abs(diff) <= maxStep ? targetCore : data.bodyTemp + Math.signum(diff) * maxStep;
            data.ratePerSec = (data.bodyTemp - oldTemp) / dt;

            // Body response transitions
            boolean shivNow = data.bodyTemp < 35.0;
            boolean sweatNow = data.bodyTemp >= 39.2;
            if (shivNow && !data.prevShivering) TemperatureEffects.whisper(player, data, "shivering_start", 0x7BC4FF, 1600, false);
            if (sweatNow && !data.prevSweating) TemperatureEffects.whisper(player, data, "sweating_start", 0xF09B54, 1600, false);
            data.prevShivering = shivNow;
            data.prevSweating = sweatNow;

            if (data.bodyTemp < 35.8) data.hadColdStress = true;
            if (data.bodyTemp > 38.2) data.hadHeatStress = true;

            if (TemperatureConfig.COMMON.enableComfortRewards.get()) {
                if (data.hadColdStress && data.bodyTemp >= 36.1) {
                    data.hadColdStress = false;
                    if (data.cachedBlockHeat > 2.5) {
                        data.setComfort(1, 500);
                        TemperatureEffects.whisper(player, data, "hearth_warmth", 0xF0AE5A, 1500, false);
                    } else {
                        TemperatureEffects.whisper(player, data, "recovering_cold", 0xB8E0C0, 1800, false);
                    }
                } else if (data.hadHeatStress && data.bodyTemp <= 37.8) {
                    data.hadHeatStress = false;
                    if (data.cachedHasShade || data.wetness > 0.2) {
                        data.setComfort(2, 500);
                        TemperatureEffects.whisper(player, data, "refreshed", 0x62E6D2, 1500, false);
                    } else {
                        TemperatureEffects.whisper(player, data, "recovering_heat", 0xA8DFD8, 1800, false);
                    }
                }
            }

            if (gimmicks && !inWater && data.wetness > 0.28 && data.cachedFireProximity > 0.35) {
                TemperatureEffects.whisper(player, data, "drying_fire", 0xD8E8F5, 1400, false);
            }

            data.scenarioTag = resolveScenario(player, level, data, inWater, inRain, isStorm, isNether, isEnd,
                    isDesert, isBadlands, isSavanna, isJungle, isOceanOrRiver, isBeach,
                    dayTick, sunWave, ambientC, outdoorAmbient, dryness, y, heldNet, rainyHearth, warmingHandsNow);
        }

        private static void contextualWhispers(ServerPlayer player, TemperatureData.PlayerTempData data,
                                               boolean isNether, boolean isEnd, boolean isDesert, boolean isBadlands,
                                               boolean isSavanna, boolean isJungle, boolean isLushCave,
                                               boolean raining, boolean isStorm, boolean inWater, boolean inRain,
                                               double sunWave, long dayTick, double outdoorAmbient, int y, boolean still) {
            if (data.loginTicks < 160 || inWater) return;
            if (player.hasEffect(MobEffects.FIRE_RESISTANCE) && data.bodyTemp >= 38.2) {
                TemperatureEffects.whisper(player, data, "fire_res_shield", 0xF2C84B, 3000, false);
            }
            if (data.cachedFireProximity > 0.25 && !data.cachedHasRoof) {
                if (outdoorAmbient < 3.0) TemperatureEffects.whisper(player, data, "campfire_snow", 0xF0BA78, 2800, false);
                else if (dayTick >= 13000L && dayTick <= 23000L) TemperatureEffects.whisper(player, data, "campfire_night", 0xF0AE64, 2800, false);
                else if (data.lastWindFactor > 0.55) TemperatureEffects.whisper(player, data, "campfire_wind", 0xE8BA84, 2800, false);
            }
            if (data.cachedBlockHeat > 1.8) {
                if (data.cachedStove) TemperatureEffects.whisper(player, data, "kitchen_stove", 0xF0BE74, 3000, false);
                else if (data.cachedBlastFurnace) TemperatureEffects.whisper(player, data, "blast_furnace_heat", 0xEE9648, 3000, false);
                else if (data.cachedSmoker) TemperatureEffects.whisper(player, data, "smoker_aroma", 0xE6B87A, 3000, false);
                else if (data.cachedFurnace) TemperatureEffects.whisper(player, data, "furnace_glow", 0xE8AE68, 3000, false);
                else if (data.cachedBrewing) TemperatureEffects.whisper(player, data, "brewing_warmth", 0xD8B4E8, 3200, false);
            }
            if (data.cachedShelter > 0.72) {
                if (isStorm) TemperatureEffects.whisper(player, data, "thunder_shelter", 0xB8C6DA, 2800, false);
                else if (raining) TemperatureEffects.whisper(player, data, "sheltered_storm", 0xA8C8DE, 2800, false);
                else if (outdoorAmbient < 2.0) TemperatureEffects.whisper(player, data, "sheltered_cold", 0xB8D8C2, 3000, false);
                else if (outdoorAmbient > 31.0) TemperatureEffects.whisper(player, data, "sheltered_heat", 0xB8DFD2, 3000, false);
                else if (isNether) TemperatureEffects.whisper(player, data, "nether_hub_safe", 0xE6AE7E, 3600, false);
                else if (data.wetness > 0.25) TemperatureEffects.whisper(player, data, "damp_indoors", 0x9AC4DC, 2400, false);
                else if (data.cachedVentilation > 0.75 && outdoorAmbient < 12.0) TemperatureEffects.whisper(player, data, "drafty_room", 0xB0C4D8, 3000, false);
                return;
            }
            if (y < 48 && data.cachedShelter > 0.35 && !isNether && !isEnd) {
                if (isLushCave) TemperatureEffects.whisper(player, data, "lush_humidity", 0x9AD8B4, 3400, false);
                else if (y < -22) TemperatureEffects.whisper(player, data, "deep_rock_warmth", 0xC8C2B8, 3400, false);
                else if (outdoorAmbient > 24.0) TemperatureEffects.whisper(player, data, "cave_cool", 0x9AC6D4, 3400, false);
                return;
            }
            if (isNether) { TemperatureEffects.whisper(player, data, "nether_heat", 0xEE7848, 3600, false); return; }
            if (isEnd) { TemperatureEffects.whisper(player, data, "end_void_chill", 0xC4A8EE, 3600, false); return; }
            if (y > 125 && !data.cachedHasRoof) {
                if (raining && outdoorAmbient < 4.0) TemperatureEffects.whisper(player, data, "blizzard_walk", 0xA8D8FF, 2200, false);
                else TemperatureEffects.whisper(player, data, "mountain_thin_air", 0xB8D4E8, 3200, false);
                return;
            }
            if (!raining && !inRain) {
                if (dayTick < 1500L && outdoorAmbient < 4.0) TemperatureEffects.whisper(player, data, "snowy_morning", 0xCFE8FF, 3600, false);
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

        private static String resolveScenario(ServerPlayer player, ServerLevel level, TemperatureData.PlayerTempData data,
                                              boolean inWater, boolean inRain, boolean isStorm, boolean isNether, boolean isEnd,
                                              boolean isDesert, boolean isBadlands, boolean isSavanna, boolean isJungle,
                                              boolean isOceanOrRiver, boolean isBeach, long dayTick, double sunWave,
                                              double ambientC, double outdoorAmbient, double dryness, int y,
                                              double heldNet, boolean rainyHearth, boolean warmingHandsNow) {
            if (data.scenarioOverrideTicks > 0 && !data.scenarioOverride.isEmpty()) return data.scenarioOverride;
            if (player.isInLava()) return "In Lava";
            if (player.isOnFire()) return "On Fire";
            if (player.isInPowderSnow) return "Powder Snow";
            if (inWater) {
                if (ambientC < 0.0) return "Icy Swim";
                if (outdoorAmbient < 12.0) return "Cold Swim";
                if (outdoorAmbient > 29.0) return "Refreshing Swim";
                return data.bodyTemp > 38.0 ? "Cooling Dip" : "Swimming";
            }
            if (warmingHandsNow) return data.cachedSoulFire ? "Soul Flame" : (data.cachedNearbyPlayers > 0 ? "Shared Campfire" : "Warming Hands");
            if (rainyHearth) return data.indoorHeatBuildup > 0.72 ? "Warm Rainy Cabin" : "Rainy Hearth";
            if (data.wetness > 0.18) {
                if (data.cachedFireProximity > 0.25) return "Steam Drying";
                if (inRain) return isStorm ? "Soaked in Storm" : (outdoorAmbient < 14.0 ? "Chilled by Rain" : "Warm Rain Walk");
                if (data.cachedShelter < 0.45) {
                    if (data.postSwimTicks > 0 && data.lastWindFactor > 0.30) return outdoorAmbient < 15.0 ? "Post-Swim Chill" : "Post-Swim Breeze";
                    if (data.lastWindFactor > 0.48) return outdoorAmbient < 13.0 ? "Wet Wind Chill" : (dryness > 0.55 ? "Evap Breeze" : "Breezy & Damp");
                    if (sunWave > 0.25 && !data.cachedHasShade && !level.isRaining()) return "Sun-Drying";
                    return isBeach ? "Beach Breeze" : "Air-Drying";
                }
                return "Damp Indoors";
            }
            if (data.cachedShelter > 0.52 && data.cachedFireProximity > 0.18) {
                if (data.cachedVentilation < 0.40) return data.indoorHeatBuildup > 0.78 ? "Stuffy Hearth" : (data.indoorHeatBuildup > 0.50 ? "Needs Vent" : "Trapped Warmth");
                if (data.cachedVentilation > 0.72) return "Vented Hearth";
                return outdoorAmbient < 10.0 ? "Cozy Cabin" : "Hearth Room";
            }
            if (data.cachedOpenDoor && data.cachedShelter > 0.45 && outdoorAmbient < 12.0) return "Open Door Draft";
            if (data.cachedFireProximity > 0.20) {
                if (outdoorAmbient < 4.0) return "Campfire in Snow";
                if (dayTick >= 13000L && dayTick <= 23000L) return "Campfire Night";
                if (data.lastWindFactor > 0.60) return "Campfire Breeze";
                return data.cachedSoulFire ? "Soul Campfire" : "By Campfire";
            }
            if (data.cachedBlockHeat > 2.2) return data.cachedStove ? "Kitchen Stove" : (data.cachedShelter > 0.5 ? "Workshop Heat" : "Warm Glow");
            if (data.cachedBlockCold > 2.5) return "Near Ice";
            if (data.bedWarmthTicks > 0) return "Bed Warmth";
            if (data.foodBuffTicks > 0) {
                if (data.foodBuffKind == 1) return "Hot Meal";
                if (data.foodBuffKind == 2) return "Cool Drink";
                if (data.foodBuffKind == 3) return "Hearty Meal";
                if (data.foodBuffKind == 4) return "Spicy Kick";
                if (data.foodBuffKind == 5) return "Spicy Sweat";
            }
            if (heldNet <= -1.2 && data.bodyTemp > 37.3) return "Chilled Pack";
            if (heldNet >= 1.2 && (outdoorAmbient < 14.0 || y < 48)) return "Torch Warmth";
            if (player.isFallFlying()) return y > 110 ? "Sky Wind Chill" : "Gliding Breeze";
            if (!isNether && !isEnd && y > 120) return data.lastWindFactor > 0.85 ? (outdoorAmbient < 6.0 ? "Peak Blizzard" : "High Peak Gust") : (outdoorAmbient < 6.0 ? "Thin Peak Air" : "Mountain Air");
            if (isNether) return data.cachedShelter > 0.5 ? "Nether Hub" : "Scorched Air";
            if (isEnd) return "End Void Chill";
            if (y < 48 && data.cachedShelter > 0.35) return outdoorAmbient > 26.0 ? "Cool Cave" : (y < -20 ? "Deep Rock Air" : "Cave Shelter");
            if (data.cachedGlassRoof > 0.25 && sunWave > 0.25 && !level.isRaining()) return "Sunlit Glass";
            if (data.cachedShelter > 0.65) {
                if (level.isRaining()) return isStorm ? "Storm Shelter" : "Rain Shelter";
                if (outdoorAmbient < 5.0) return "Warm Indoors";
                if (outdoorAmbient > 30.0) return "Shaded Indoors";
                return data.cachedVentilation > 0.72 ? "Drafty Room" : "Quiet Indoors";
            }
            String climate = isDesert ? "Desert" : (isBadlands ? "Badlands" : (isSavanna ? "Savanna" : (isJungle ? "Muggy"
                    : (outdoorAmbient < -1.0 ? "Frosty" : (outdoorAmbient < 9.0 ? "Chilly" : (outdoorAmbient > 29.0 ? "Warm"
                    : ((isBeach || isOceanOrRiver) ? "Breezy" : (outdoorAmbient < 16.0 ? "Crisp" : "Mild"))))))));
            String period = isStorm ? "Storm" : (level.isRaining() ? "Rain"
                    : ((dayTick < 2000L || dayTick >= 22500L) ? "Dawn"
                    : ((dayTick >= 4500L && dayTick <= 8500L) ? "Noon"
                    : ((dayTick >= 11500L && dayTick <= 13500L) ? "Dusk"
                    : (dayTick > 13500L ? "Night" : "Day")))));
            if (data.cachedHasShade && sunWave > 0.2 && outdoorAmbient > 24.0) return climate + " Shade";
            if (player.isSprinting()) return climate + " Sprint";
            if (isDesert && sunWave < -0.25) return "Desert Night";
            if (isJungle && outdoorAmbient > 25.0 && !data.cachedHasShade) return "Muggy Heat";
            if (data.lastWindFactor > 0.85 && !level.isRaining()) return climate + " Gust";
            return climate + " " + period;
        }

        private static boolean isGlassBlock(BlockState s) {
            return s.is(C_GLASS_BLOCKS) || s.is(C_GLASS_PANES) || s.getBlock().getDescriptionId().contains("glass");
        }

        private static boolean isVentBlock(BlockState s) {
            if (s.is(BlockTags.FENCES) || s.is(BlockTags.FENCE_GATES) || s.is(Blocks.IRON_BARS)) return true;
            if ((s.is(BlockTags.TRAPDOORS) || s.is(BlockTags.DOORS))
                    && s.hasProperty(BlockStateProperties.OPEN) && s.getValue(BlockStateProperties.OPEN)) return true;
            return false;
        }

        private static void updateShelterAndShade(ServerLevel level, BlockPos pos, TemperatureData.PlayerTempData data) {
            BlockPos head = pos.above();
            boolean seesSky = level.canSeeSky(head);
            boolean hasRoof = !seesSky, hasLeafShade = false;
            int ceilingHeight = 0, glassHits = 0;

            if (seesSky) {
                for (int dy = 1; dy <= 7; dy++) {
                    BlockState up = level.getBlockState(head.above(dy));
                    if (isGlassBlock(up)) glassHits++;
                    if (up.is(BlockTags.LEAVES)) { hasLeafShade = true; break; }
                    if (!up.isAir() && up.blocksMotion()) { hasRoof = true; ceilingHeight = dy; break; }
                }
            } else {
                for (int dy = 1; dy <= 8; dy++) {
                    BlockState up = level.getBlockState(head.above(dy));
                    if (isGlassBlock(up)) glassHits++;
                    if (!up.isAir() && up.blocksMotion()) { ceilingHeight = dy; break; }
                }
                if (ceilingHeight == 0) ceilingHeight = 8;
            }
            data.cachedHasShade = hasLeafShade;
            data.cachedHasRoof = hasRoof;
            data.cachedGlassRoof = Mth.clamp(glassHits * 0.6, 0.0, 1.0);

            int walls = 0, openVents = 0;
            boolean openDoor = false;
            for (Direction dir : new Direction[]{Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST}) {
                boolean blocked = false;
                for (int dist = 1; dist <= 5; dist++) {
                    BlockState s = level.getBlockState(head.relative(dir, dist));
                    if (s.is(BlockTags.DOORS) && s.hasProperty(BlockStateProperties.OPEN) && s.getValue(BlockStateProperties.OPEN)) {
                        openDoor = true;
                        openVents++;
                    } else if (isVentBlock(s)) {
                        openVents++;
                    }
                    if (!s.isAir() && (s.blocksMotion() || s.is(BlockTags.IMPERMEABLE) || isGlassBlock(s))) {
                        blocked = true;
                        break;
                    }
                }
                if (blocked) walls++;
            }
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    for (int dy = 1; dy <= 4; dy++) {
                        BlockPos check = head.offset(dx, dy, dz);
                        if (level.canSeeSky(check) || isVentBlock(level.getBlockState(check))) { openVents++; break; }
                    }
                }
            }
            data.cachedOpenDoor = openDoor;
            data.cachedOpenSides = 1.0 - (walls / 4.0) * 0.80;
            data.cachedShelter = (hasRoof ? 0.55 : 0.0) + (walls / 4.0) * 0.45;
            double vent = !hasRoof ? 1.0 : ((ceilingHeight >= 5 ? 0.45 : (ceilingHeight >= 4 ? 0.25 : 0.0))
                    + Math.min(0.65, openVents * 0.14) + (4 - walls) * 0.18);
            data.cachedVentilation = Mth.clamp(vent, 0.0, 1.0);
        }

        private static void updateNearbyBlocks(ServerLevel level, BlockPos center, TemperatureData.PlayerTempData data) {
            double heat = 0.0, mild = 0.0, cold = 0.0, fireProx = 0.0;
            boolean sawCampfire = false, sawSoul = false, sawFurn = false, sawBlast = false, sawSmok = false, sawBrew = false, sawStove = false;
            BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
            for (int dx = -4; dx <= 4; dx++) {
                for (int dy = -2; dy <= 2; dy++) {
                    for (int dz = -4; dz <= 4; dz++) {
                        cursor.set(center.getX() + dx, center.getY() + dy, center.getZ() + dz);
                        BlockState state = level.getBlockState(cursor);
                        if (state.isAir()) continue;
                        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
                        if (dist > 4.5) continue;
                        double falloff = 1.0 / (1.0 + dist * 0.75);
                        Block b = state.getBlock();
                        String desc = b.getDescriptionId();

                        boolean litCampfire = b instanceof CampfireBlock && state.hasProperty(CampfireBlock.LIT) && state.getValue(CampfireBlock.LIT);
                        boolean isStove = (desc.contains("stove") || desc.contains("cooking_pot"))
                                && (!state.hasProperty(BlockStateProperties.LIT) || state.getValue(BlockStateProperties.LIT));
                        boolean isLitFurnace = (b == Blocks.FURNACE || b == Blocks.BLAST_FURNACE || b == Blocks.SMOKER)
                                && state.hasProperty(BlockStateProperties.LIT) && state.getValue(BlockStateProperties.LIT);

                        if (state.is(HEAT_SOURCES) || litCampfire || b == Blocks.LAVA || b == Blocks.FIRE
                                || b == Blocks.SOUL_FIRE || b == Blocks.MAGMA_BLOCK) {
                            boolean soul = (b == Blocks.SOUL_CAMPFIRE || b == Blocks.SOUL_FIRE);
                            heat += (soul ? 7.8 : 10.5) * falloff;
                            fireProx = Math.max(fireProx, Mth.clamp(1.0 - dist / 4.2, 0.0, 1.0));
                            if (litCampfire) sawCampfire = true;
                            if (soul) sawSoul = true;
                        } else if (state.is(MILD_HEAT_SOURCES) || isStove || isLitFurnace || b == Blocks.BREWING_STAND
                                || b == Blocks.TORCH || b == Blocks.WALL_TORCH || b == Blocks.LANTERN || b == Blocks.SOUL_LANTERN) {
                            mild += (b == Blocks.BLAST_FURNACE ? 4.2 : (b == Blocks.BREWING_STAND ? 1.8 : 3.2)) * falloff;
                            if (isStove) { sawStove = true; fireProx = Math.max(fireProx, Mth.clamp(0.75 - dist / 4.8, 0.0, 0.8)); }
                            if (b == Blocks.FURNACE && isLitFurnace) sawFurn = true;
                            if (b == Blocks.BLAST_FURNACE && isLitFurnace) sawBlast = true;
                            if (b == Blocks.SMOKER && isLitFurnace) sawSmok = true;
                            if (b == Blocks.BREWING_STAND) sawBrew = true;
                        } else if (state.is(COLD_SOURCES) || b == Blocks.ICE || b == Blocks.PACKED_ICE
                                || b == Blocks.BLUE_ICE || b == Blocks.POWDER_SNOW || b == Blocks.SNOW_BLOCK) {
                            cold += 5.0 * falloff;
                        }
                    }
                }
            }
            data.cachedBlockHeat = Math.min(13.0, heat) + Math.min(3.5, mild);
            data.cachedBlockCold = Math.min(9.0, cold);
            data.cachedFireProximity = fireProx;
            data.cachedHasCampfire = sawCampfire;
            data.cachedSoulFire = sawSoul;
            data.cachedFurnace = sawFurn;
            data.cachedBlastFurnace = sawBlast;
            data.cachedSmoker = sawSmok;
            data.cachedBrewing = sawBrew;
            data.cachedStove = sawStove;
        }

        private static double getHeldWarmth(ItemStack stack) {
            if (stack.isEmpty()) return 0.0;
            Item item = stack.getItem();
            if (item == Items.TORCH || item == Items.LANTERN || item == Items.SOUL_LANTERN || item == Items.LAVA_BUCKET) return 2.2;
            if (item == Items.SNOWBALL || item == Items.ICE || item == Items.PACKED_ICE
                    || item == Items.BLUE_ICE || item == Items.POWDER_SNOW_BUCKET) return -2.2;
            String id = item.getDescriptionId();
            return (id.contains("lantern") || id.contains("torch")) ? 1.8 : 0.0;
        }
    }

    // ==================== 6. EFFECTS, WHISPERS & ITEMS ====================
    public static final class TemperatureEffects {
        public static final ResourceKey<DamageType> HYPOTHERMIA_DAMAGE =
                ResourceKey.create(Registries.DAMAGE_TYPE, ResourceLocation.fromNamespaceAndPath(MODID, "hypothermia"));
        public static final ResourceKey<DamageType> HYPERTHERMIA_DAMAGE =
                ResourceKey.create(Registries.DAMAGE_TYPE, ResourceLocation.fromNamespaceAndPath(MODID, "hyperthermia"));

        private static boolean inCombat(ServerPlayer player) {
            int hb = player.getLastHurtByMobTimestamp();
            int hm = player.getLastHurtMobTimestamp();
            return (hb > 0 && player.tickCount >= hb && player.tickCount - hb < 120)
                    || (hm > 0 && player.tickCount >= hm && player.tickCount - hm < 120);
        }

        public static void whisper(ServerPlayer player, TemperatureData.PlayerTempData data,
                                   String flavorName, int rgb, int cooldownTicks, boolean priority) {
            if (!TemperatureConfig.COMMON.enableFlavorAlerts.get()) return;
            if (!priority) {
                if (!TemperatureConfig.COMMON.enableFunGimmicks.get()) return;
                if (data.globalWhisperCd > 0 || inCombat(player)) return;
                if (data.flavorCooldowns.containsKey(flavorName)) return;
            }
            data.flavorCooldowns.put(flavorName, cooldownTicks);
            if (!priority) data.globalWhisperCd = 160; // 8s quiet gap
            TemperatureData.sendWhisper(player, "foliostemperature.flavor." + flavorName, rgb, priority);
        }

        public static void applyEffects(ServerPlayer player, TemperatureData.PlayerTempData data) {
            if ((data.comfortType == 1 || data.comfortType == 3) && data.comfortTicks > 0 && player.tickCount % 80 == 0) {
                if (player.getHealth() < player.getMaxHealth() && player.getFoodData().getFoodLevel() >= 14) {
                    player.heal(1.0f);
                }
            }
            ServerLevel level = player.serverLevel();
            boolean activelyWarming = data.targetTemp >= 36.2 && data.ratePerSec > 0.02;
            boolean activelyCooling = data.targetTemp <= 37.8 && data.ratePerSec < -0.02;

            if (TemperatureConfig.COMMON.enableParticles.get()) {
                boolean coldAirBreath = data.dbgAmbient < 5.0 && data.cachedShelter < 0.7;
                if ((data.bodyTemp < 34.8 || coldAirBreath) && !activelyWarming && player.tickCount % 36 == 0) {
                    Vec3 look = player.getLookAngle();
                    level.sendParticles(ParticleTypes.CLOUD, player.getX() + look.x * 0.35,
                            player.getEyeY() - 0.12, player.getZ() + look.z * 0.35, 1, 0.04, 0.02, 0.04, 0.008);
                } else if (data.bodyTemp >= 39.2 && !activelyCooling && player.tickCount % 28 == 0) {
                    level.sendParticles(ParticleTypes.FALLING_WATER, player.getX(),
                            player.getEyeY() - 0.05, player.getZ(), 1, 0.18, 0.05, 0.18, 0.01);
                } else if (data.wetness > 0.25 && data.cachedFireProximity > 0.32 && player.tickCount % 16 == 0) {
                    level.sendParticles(ParticleTypes.CLOUD, player.getX(),
                            player.getY() + 0.9, player.getZ(), 1, 0.22, 0.25, 0.22, 0.015);
                }
            }

            if (!TemperatureConfig.COMMON.enablePunishments.get()) return;
            if (player.hasEffect(MobEffects.FIRE_RESISTANCE) && data.bodyTemp > 38.8) data.bodyTemp = 38.8;
            TemperatureState state = TemperatureState.fromCelsius(data.bodyTemp);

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

            if (state.ordinal() <= TemperatureState.SHIVERING.ordinal() && !activelyWarming && data.comfortType != 3) {
                player.causeFoodExhaustion(0.010f);
            }
            if (state.ordinal() <= TemperatureState.HYPOTHERMIA.ordinal() && player.tickCount % 20 == 0) {
                player.addEffect(new MobEffectInstance(MobEffects.MOVEMENT_SLOWDOWN, 45, 0, true, false, true));
            }
            if (state.ordinal() >= TemperatureState.SWEATING.ordinal() && !activelyCooling) {
                player.causeFoodExhaustion(0.006f);
                TemperatureCompat.applyHeatThirstExhaustion(player, 0.014f);
            }
            if (state.ordinal() >= TemperatureState.HEAT_EXHAUSTION.ordinal() && player.tickCount % 20 == 0) {
                player.addEffect(new MobEffectInstance(MobEffects.WEAKNESS, 45, 0, true, false, true));
            }

            if (TemperatureConfig.COMMON.enablePeriodicDamage.get()
                    && (state == TemperatureState.CRITICAL_HYPOTHERMIA || state == TemperatureState.CRITICAL_HYPERTHERMIA)) {
                data.damageTimer++;
                if (data.damageTimer >= TemperatureConfig.COMMON.damageIntervalTicks.get()) {
                    data.damageTimer = 0;
                    if (state == TemperatureState.CRITICAL_HYPERTHERMIA && player.hasEffect(MobEffects.FIRE_RESISTANCE)) return;
                    ResourceKey<DamageType> key = state == TemperatureState.CRITICAL_HYPOTHERMIA ? HYPOTHERMIA_DAMAGE : HYPERTHERMIA_DAMAGE;
                    player.hurt(new DamageSource(level.registryAccess().registryOrThrow(Registries.DAMAGE_TYPE).getHolderOrThrow(key)),
                            TemperatureConfig.COMMON.damageAmount.get().floatValue());
                }
            } else {
                data.damageTimer = 0;
            }
        }

        private static boolean isIcyDrinkOrFood(String id) {
            return id.contains("ice_cream") || id.contains("iced_") || id.contains("popsicle")
                    || id.contains("sorbet") || id.contains("slush") || id.contains("frost")
                    || id.contains("smoothie") || id.contains("milkshake") || id.contains("sherbet")
                    || id.endsWith(".ice") || id.endsWith("_ice");
        }

        public static void handleItemConsumed(ServerPlayer player, ItemStack stack, TemperatureData.PlayerTempData data) {
            if (stack.isEmpty()) return;
            String id = stack.getItem().getDescriptionId().toLowerCase(Locale.ROOT);
            boolean gimmicks = TemperatureConfig.COMMON.enableFunGimmicks.get();

            if (gimmicks && (id.contains("chili") || id.contains("chilli") || id.contains("pepper")
                    || id.contains("curry") || id.contains("spicy") || id.contains("jalapeno")
                    || id.contains("salsa") || id.contains("wasabi") || id.contains("hot_sauce"))) {
                data.foodBuffTemp = 0.85;
                data.foodBuffTicks = 300;
                data.spicyPhase2Ticks = 500;
                data.foodBuffKind = 4;
                data.setScenarioMoment("Spicy Kick", 80);
                whisper(player, data, "spicy_kick", 0xEE7F42, 600, false);
                return;
            }

            boolean isHotDrink = id.contains("tea") || id.contains("cocoa") || id.contains("coffee") || id.contains("hot_");
            boolean isHotStew = stack.is(TemperatureCalculator.WARMING_FOODS)
                    || stack.is(Items.MUSHROOM_STEW) || stack.is(Items.RABBIT_STEW)
                    || stack.is(Items.BEETROOT_SOUP) || stack.is(Items.SUSPICIOUS_STEW)
                    || id.contains("soup") || id.contains("stew") || id.contains("ramen")
                    || id.contains("broth") || id.contains("porridge") || id.contains("oatmeal") || id.contains("noodle");

            if (isHotDrink || isHotStew) {
                data.foodBuffTemp = 1.3;
                data.foodBuffTicks = 900;
                data.spicyPhase2Ticks = 0;
                data.foodBuffKind = 1;
                data.setScenarioMoment(isHotDrink ? "Warm Tea" : "Hot Stew", 80);
                whisper(player, data, isHotDrink ? "warm_tea" : "hot_stew", 0xF0AC5A, 700, false);
                return;
            }

            boolean water = false;
            if (stack.is(Items.POTION)) {
                PotionContents contents = stack.get(DataComponents.POTION_CONTENTS);
                if (contents != null && contents.is(Potions.WATER)) water = true;
            }
            boolean icy = isIcyDrinkOrFood(id);
            if (water || icy || stack.is(TemperatureCalculator.COOLING_FOODS) || stack.is(Items.MELON_SLICE)
                    || stack.is(Items.MILK_BUCKET) || stack.getUseAnimation() == UseAnim.DRINK
                    || id.contains("juice") || id.contains("water") || id.contains("lemonade") || id.contains("soda") || id.contains("cider")) {
                data.foodBuffTemp = -1.3;
                data.foodBuffTicks = 900;
                data.spicyPhase2Ticks = 0;
                data.foodBuffKind = 2;
                data.setScenarioMoment(icy ? "Iced Treat" : "Cool Drink", 80);
                if (data.bodyTemp > 38.0) data.setComfort(2, 400);
                whisper(player, data, icy ? "iced_treat" : "cold_drink", 0x6AD4F5, 700, false);
                return;
            }

            if (gimmicks && stack.has(DataComponents.FOOD) && (id.contains("cooked") || id.contains("steak")
                    || id.contains("roast") || id.contains("baked") || id.contains("burger")
                    || id.contains("pie") || id.contains("pasta") || id.contains("pizza") || id.contains("fried"))) {
                data.foodBuffTemp = 0.55;
                data.foodBuffTicks = 500;
                data.spicyPhase2Ticks = 0;
                data.foodBuffKind = 3;
                data.setScenarioMoment("Hearty Meal", 70);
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
                if (player.tickCount % 20 == 0) TemperatureData.syncToClient(player, data);
                return;
            }
            TemperatureCalculator.tickPlayer(player, data);
            TemperatureEffects.applyEffects(player, data);
            if (player.tickCount % 10 == 0
                    || Math.abs(data.bodyTemp - data.lastSyncedTemp) >= 0.08
                    || !data.scenarioTag.equals(data.lastSyncedScenario)) {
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
            if (!data.initialized) {
                data.initialized = true;
                data.graceTicks = TemperatureConfig.COMMON.gracePeriodSeconds.get() * 20;
            } else if (data.graceTicks < 0) {
                data.graceTicks = 0;
            }
            TemperatureData.syncToClient(player, data);
        }

        @SubscribeEvent
        public static void onPlayerRespawn(PlayerEvent.PlayerRespawnEvent event) {
            if (!(event.getEntity() instanceof ServerPlayer player)) return;
            TemperatureData.PlayerTempData data = TemperatureData.get(player);
            if (!event.isEndConquered()) data.resetVolatileOnDeath();
            TemperatureData.syncToClient(player, data);
        }

        @SubscribeEvent
        public static void onDimensionChange(PlayerEvent.PlayerChangedDimensionEvent event) {
            if (!(event.getEntity() instanceof ServerPlayer player)) return;
            TemperatureData.PlayerTempData data = TemperatureData.get(player);
            TemperatureCalculator.updateShelterAndShade(player.serverLevel(), player.blockPosition(), data);
            TemperatureCalculator.updateNearbyBlocks(player.serverLevel(), player.blockPosition(), data);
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
                    if (data.cachedHasRoof) {
                        data.bedWarmthTicks = 500;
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
            if (!TemperatureConfig.COMMON.enableFunGimmicks.get()) return;
            if (event.getHand() != InteractionHand.MAIN_HAND) return;
            if (!(event.getEntity() instanceof ServerPlayer player)) return;
            if (!player.getMainHandItem().isEmpty()) return;

            Level level = event.getLevel();
            BlockPos pos = event.getPos();
            BlockState state = level.getBlockState(pos);
            if (!state.is(Blocks.WATER_CAULDRON)) return;

            TemperatureData.PlayerTempData data = TemperatureData.get(player);
            if (data.bodyTemp < 37.8) return;

            data.bodyTemp = Math.max(37.0, data.bodyTemp - 0.55);
            data.wetness = Math.max(data.wetness, 0.45);
            data.setComfort(2, 420);
            data.setScenarioMoment("Cool Rinse", 80);
            if (level instanceof ServerLevel sl) {
                if (TemperatureConfig.COMMON.enableParticles.get()) {
                    sl.sendParticles(ParticleTypes.SPLASH, pos.getX() + 0.5, pos.getY() + 1.0, pos.getZ() + 0.5, 8, 0.25, 0.15, 0.25, 0.05);
                }
                if (TemperatureConfig.COMMON.enableDangerSound.get()) {
                    sl.playSound(null, pos, SoundEvents.GENERIC_SPLASH, SoundSource.PLAYERS, 0.28f, 1.25f);
                }
            }
            LayeredCauldronBlock.lowerFillLevel(state, level, pos);
            TemperatureEffects.whisper(player, data, "cauldron_rinse", 0x6AD8EC, 400, false);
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
                        TemperatureData.PlayerTempData data = TemperatureData.get(player);
                        data.wetness = Math.max(data.wetness, 0.75);
                        data.postSwimTicks = 240;
                        if (data.bodyTemp > 38.0) {
                            data.setComfort(2, 400);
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
                    && ehr.getEntity() instanceof ServerPlayer hitPlayer) {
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
                                "Body: %.2f°C (%s) | Target: %.2f°C | Wetness: %.0f%% | %s",
                                data.bodyTemp, Component.translatable(state.getTranslationKey()).getString(),
                                data.targetTemp, data.wetness * 100.0, data.scenarioTag)).withColor(state.getColorRgb()), false);
                        return 1;
                    }))
                    .then(Commands.literal("scenarios").executes(ctx -> {
                        ServerPlayer player = ctx.getSource().getPlayerOrException();
                        TemperatureData.PlayerTempData data = TemperatureData.get(player);
                        StringBuilder buffs = new StringBuilder();
                        if (data.comfortType == 1 && data.comfortTicks > 0) buffs.append(Component.translatable("foliostemperature.buff.hearth_warmth").getString()).append(" ");
                        if (data.comfortType == 2 && data.comfortTicks > 0) buffs.append(Component.translatable("foliostemperature.buff.refreshed").getString()).append(" ");
                        if (data.comfortType == 3 && data.comfortTicks > 0) buffs.append(Component.translatable("foliostemperature.buff.rainy_hearth").getString()).append(" ");
                        if (data.bedWarmthTicks > 0) buffs.append(Component.translatable("foliostemperature.buff.bed_warmth").getString()).append(" ");
                        if (player.hasEffect(MobEffects.FIRE_RESISTANCE)) buffs.append(Component.translatable("foliostemperature.buff.heat_shield").getString()).append(" ");
                        if (data.indoorHeatBuildup > 0.55) buffs.append(Component.translatable("foliostemperature.buff.stuffy_air").getString()).append(" ");
                        String activeBuffs = buffs.length() == 0 ? "None" : buffs.toString().trim();
                        ctx.getSource().sendSuccess(() -> Component.literal(String.format(Locale.US,
                                "[Folio's Temp] Scenario: %s\nWind: %.2f | Shelter: %.0f%% | Vent: %.0f%% | Open Door: %s\nIndoor Buildup: +%.1f°C | Active Badges: %s",
                                data.scenarioTag, data.lastWindFactor, data.cachedShelter * 100.0,
                                data.cachedVentilation * 100.0, data.cachedOpenDoor ? "Yes" : "No",
                                data.indoorHeatBuildup * 4.5, activeBuffs)), false);
                        return 1;
                    }))
                    .then(Commands.literal("debug").executes(ctx -> {
                        ServerPlayer player = ctx.getSource().getPlayerOrException();
                        TemperatureData.PlayerTempData data = TemperatureData.get(player);
                        ctx.getSource().sendSuccess(() -> Component.literal(String.format(Locale.US,
                                "[Folio's Temp] Body: %.2f°C -> Target: %.2f°C (%.3f°C/s) | %s\n"
                                        + "Ambient: %.1f°C | Biome: %.1f | Season: %+.1f | Time: %+.1f | Alt: %+.1f\n"
                                        + "Shelter: %.0f%% | Vent: %.0f%% | Buildup: +%.1f°C | Wind: %.2f | DoorDraft: %s\n"
                                        + "Wetness: %.0f%% (%+.1f) | BlockHeat: +%.1f/-%.1f | Activity: %+.1f | Grace: %ds",
                                data.bodyTemp, data.targetTemp, data.ratePerSec, data.scenarioTag,
                                data.dbgAmbient, data.dbgBiome, data.dbgSeason, data.dbgTime, data.dbgAltitude,
                                data.cachedShelter * 100.0, data.cachedVentilation * 100.0, data.indoorHeatBuildup * 4.5,
                                data.lastWindFactor, data.cachedOpenDoor ? "Yes" : "No",
                                data.wetness * 100.0, data.dbgWetnessEffect, data.cachedBlockHeat, data.cachedBlockCold,
                                data.dbgActivity, Math.max(0, data.graceTicks) / 20)), false);
                        return 1;
                    }))
                    .then(Commands.literal("set").requires(src -> src.hasPermission(2))
                            .then(Commands.argument("celsius", DoubleArgumentType.doubleArg(25.0, 45.0)).executes(ctx -> {
                                ServerPlayer player = ctx.getSource().getPlayerOrException();
                                double val = DoubleArgumentType.getDouble(ctx, "celsius");
                                TemperatureData.PlayerTempData data = TemperatureData.get(player);
                                data.bodyTemp = val;
                                data.graceTicks = 0;
                                TemperatureData.syncToClient(player, data);
                                ctx.getSource().sendSuccess(() -> Component.literal(
                                        String.format(Locale.US, "Set body temperature to %.1f°C", val)), true);
                                return 1;
                            })))
                    .then(Commands.literal("reset").requires(src -> src.hasPermission(2)).executes(ctx -> {
                        ServerPlayer player = ctx.getSource().getPlayerOrException();
                        TemperatureData.PlayerTempData data = TemperatureData.get(player);
                        data.resetVolatileOnDeath();
                        data.graceTicks = 0;
                        TemperatureData.syncToClient(player, data);
                        ctx.getSource().sendSuccess(() -> Component.literal("Reset body temperature to 37.0°C"), true);
                        return 1;
                    })));
        }
    }
}
