package com.foliostemperature;

import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import io.netty.buffer.ByteBuf;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.codec.ByteBufCodecs;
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
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EquipmentSlot;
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
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.AABB;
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
            public final ModConfigSpec.BooleanValue enablePeriodicDamage;
            public final ModConfigSpec.DoubleValue damageAmount;
            public final ModConfigSpec.IntValue damageIntervalTicks;

            public final ModConfigSpec.BooleanValue enableParticles;
            public final ModConfigSpec.BooleanValue enableDangerSound;
            public final ModConfigSpec.BooleanValue enableDangerToast;

            public final ModConfigSpec.BooleanValue enableSereneSeasonsCompat;
            public final ModConfigSpec.BooleanValue enableThirstCompat;

            Common(ModConfigSpec.Builder b) {
                b.push("general");
                enableMod = b.comment("Master toggle for Folio's Temperature simulation.").define("enableMod", true);
                gracePeriodSeconds = b.comment("Seconds on first join or death respawn where temperature shifts gently.")
                        .defineInRange("gracePeriodSeconds", 30, 0, 300);
                tempChangeSpeedMultiplier = b.comment("Global multiplier for thermal shift speed.")
                        .defineInRange("tempChangeSpeedMultiplier", 1.0, 0.1, 5.0);
                b.pop();

                b.push("environment");
                seasonStrength = b.comment("Multiplier for Serene Seasons impact.").defineInRange("seasonStrength", 1.0, 0.0, 3.0);
                shelterStrength = b.comment("How strongly walls, roofs, and glass windows insulate.").defineInRange("shelterStrength", 1.0, 0.0, 2.0);
                wetnessStrength = b.comment("Multiplier for rain/water cooling & evaporative cooling.").defineInRange("wetnessStrength", 1.0, 0.0, 2.0);
                blockHeatStrength = b.comment("Multiplier for nearby campfires, lava, furnaces, and ice.").defineInRange("blockHeatStrength", 1.0, 0.0, 3.0);
                b.pop();

                b.push("gameplay");
                enablePunishments = b.comment("Enable balanced thermal effects, healing slowdown at collapse, & exhaustion.")
                        .define("enablePunishments", true);
                enableComfortRewards = b.comment("Enable Hearth Comfort & Refreshed bonuses when recovering from extremes.")
                        .define("enableComfortRewards", true);
                enablePeriodicDamage = b.comment("Enable periodic damage at Critical Cold / Critical Heat.")
                        .define("enablePeriodicDamage", true);
                damageAmount = b.comment("Damage per pulse in HP (2.0 = 1 heart).").defineInRange("damageAmount", 1.5, 0.5, 10.0);
                damageIntervalTicks = b.comment("Ticks between damage pulses (20 ticks = 1 sec).").defineInRange("damageIntervalTicks", 80, 20, 600);
                b.pop();

                b.push("feedback");
                enableParticles = b.comment("Show subtle cold breath vapor and heat sweat droplets.").define("enableParticles", true);
                enableDangerSound = b.comment("Play a quiet sound cue when entering critical danger.").define("enableDangerSound", true);
                enableDangerToast = b.comment("Show a subtle one-time actionbar hint when entering critical danger.").define("enableDangerToast", true);
                b.pop();

                b.push("compatibility");
                enableSereneSeasonsCompat = b.comment("Soft compatibility with Serene Seasons.").define("enableSereneSeasonsCompat", true);
                enableThirstCompat = b.comment("Soft compatibility with Thirst Was Taken (extra drain in Sweating+, cooling when drinking).")
                        .define("enableThirstCompat", true);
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
            public final ModConfigSpec.BooleanValue showTrendArrow;
            public final ModConfigSpec.BooleanValue showScrollingRuler;
            public final ModConfigSpec.BooleanValue showTargetPip;
            public final ModConfigSpec.BooleanValue usePixelBitmapFont;
            public final ModConfigSpec.BooleanValue fadeWhenBalanced;

            Client(ModConfigSpec.Builder b) {
                b.push("hud");
                hudEnabled = b.comment("Render the Starcatcher-style vertical temperature gauge beside the hotbar.")
                        .define("hudEnabled", true);
                hudXOffset = b.comment("Horizontal pixel offset from right of hotbar.").defineInRange("hudXOffset", 0, -500, 500);
                hudYOffset = b.comment("Vertical pixel offset.").defineInRange("hudYOffset", 0, -500, 500);
                barHeight = b.comment("Height of the glass gauge channel in pixels (38 aligns cleanly; 46 reaches Thirst Was Taken).")
                        .defineInRange("barHeight", 38, 26, 68);
                showCelsius = b.comment("Show mini 0.0°C readout beside the gauge.").define("showCelsius", true);
                alwaysShowStageName = b.comment("Always show the stage name (if false, shows when non-Balanced or for 3.5s on change).")
                        .define("alwaysShowStageName", false);
                showTrendArrow = b.comment("Show crisp pixel ▲ / ▼ arrow beside Celsius.").define("showTrendArrow", true);
                showScrollingRuler = b.comment("Show subtle translucent 0.2°C / 1.0°C scrolling ruler lines inside the glass tube.")
                        .define("showScrollingRuler", true);
                showTargetPip = b.comment("Show faint pip indicating where body temperature is currently heading.")
                        .define("showTargetPip", true);
                usePixelBitmapFont = b.comment("Render ASCII numbers/labels using crisp 1:1 3x5 pixel bitmap glyphs.")
                        .define("usePixelBitmapFont", true);
                fadeWhenBalanced = b.comment("Gently soften gauge opacity when peacefully Balanced and steady.")
                        .define("fadeWhenBalanced", false);
                b.pop();
            }
        }
    }

    // ==================== 2. STAGES & ZOOM GRADIENT ====================
    public enum TemperatureState {
        CRITICAL_HYPOTHERMIA("critical_hypothermia", "CRITICAL COLD", Double.NEGATIVE_INFINITY, 29.5, 0xEBF9FF, true),
        SEVERE_HYPOTHERMIA("severe_hypothermia", "FROSTBITE", 29.5, 31.2, 0xAEE2FF, true),
        HYPOTHERMIA("hypothermia", "HYPOTHERMIA", 31.2, 32.8, 0x62B8FF, false),
        FREEZING("freezing", "FREEZING", 32.8, 34.0, 0x3D94F2, false),
        SHIVERING("shivering", "SHIVERING", 34.0, 35.0, 0x3684DB, false),
        COLD("cold", "COLD", 35.0, 35.6, 0x3BA6D9, false),
        CHILLY("chilly", "CHILLY", 35.6, 36.1, 0x45BEC7, false),

        COOL("cool", "COOL", 36.1, 36.5, 0x4AB89E, false),
        BALANCED("balanced", "BALANCED", 36.5, 37.4, 0x5BC289, false),
        WARM("warm", "WARM", 37.4, 37.8, 0x95C765, false),

        VERY_WARM("very_warm", "VERY WARM", 37.8, 38.4, 0xDEBC4B, false),
        HOT("hot", "HOT", 38.4, 39.2, 0xE88F35, false),
        SWEATING("sweating", "SWEATING", 39.2, 40.0, 0xEE682A, false),
        HEAT_EXHAUSTION("heat_exhaustion", "HEAT EXHAUST", 40.0, 40.8, 0xE33F2E, false),
        HEATSTROKE("heatstroke", "HEATSTROKE", 40.8, 41.6, 0xD6202C, true),
        CRITICAL_HYPERTHERMIA("critical_hyperthermia", "CRITICAL HEAT", 41.6, Double.POSITIVE_INFINITY, 0xFF3654, true);

        public static final double MIN_DISPLAY_C = 28.5;
        public static final double NEUTRAL_C = 37.0;
        public static final double MAX_DISPLAY_C = 42.2;

        private final String id;
        private final String shortHudLabel;
        private final double minInclusive;
        private final double maxExclusive;
        private final int colorRgb;
        private final boolean dangerPulse;

        TemperatureState(String id, String shortHudLabel, double minInclusive, double maxExclusive, int colorRgb, boolean dangerPulse) {
            this.id = id;
            this.shortHudLabel = shortHudLabel;
            this.minInclusive = minInclusive;
            this.maxExclusive = maxExclusive;
            this.colorRgb = colorRgb;
            this.dangerPulse = dangerPulse;
        }

        public String getTranslationKey() { return "foliostemperature.stage." + id; }
        public String getHudTranslationKey() { return "foliostemperature.hud." + id; }
        public String getShortHudLabel() { return shortHudLabel; }
        public int getColorRgb() { return colorRgb; }
        public int getColorArgb(int alpha) { return ((alpha & 0xFF) << 24) | (colorRgb & 0xFFFFFF); }
        public boolean isDangerPulse() { return dangerPulse; }
        public boolean isComfortable() { return this == COOL || this == BALANCED || this == WARM; }

        public static TemperatureState fromCelsius(double celsius) {
            for (TemperatureState state : values()) {
                if (celsius >= state.minInclusive && celsius < state.maxExclusive) return state;
            }
            return celsius < NEUTRAL_C ? CRITICAL_HYPOTHERMIA : CRITICAL_HYPERTHERMIA;
        }

        public static double toNormalized(double celsius) {
            if (celsius <= NEUTRAL_C) {
                return Mth.clamp(((celsius - MIN_DISPLAY_C) / (NEUTRAL_C - MIN_DISPLAY_C)) * 0.5, 0.0, 0.5);
            }
            return Mth.clamp(0.5 + ((celsius - NEUTRAL_C) / (MAX_DISPLAY_C - NEUTRAL_C)) * 0.5, 0.5, 1.0);
        }

        public static double computeHalfSpan(double norm) {
            double distFromCenter = Math.abs(norm - 0.5) * 2.0;
            return Mth.lerp(distFromCenter, 0.135, 0.105);
        }

        private static final double[] STOP_POS = {0.00, 0.14, 0.28, 0.40, 0.50, 0.62, 0.74, 0.87, 1.00};
        private static final int[] STOP_COLORS = {
                0xEBF9FF, // Ice White
                0x8DD8FF, // Pale Frost
                0x2B73D9, // Deep Cold Blue
                0x369C9B, // Muted Slate Teal
                0x52B07E, // Calm Sage Emerald
                0xCEAE4A, // Muted Honey Gold
                0xDB782E, // Warm Ochre Orange
                0xCF282E, // Crimson
                0x9E0D22  // Deep Hyperthermia Red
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
            int activeComfort = data.comfortTicks > 0 ? data.comfortType : 0;
            PacketDistributor.sendToPlayer(player, new TempSyncPayload(
                    data.bodyTemp, data.targetTemp, data.wetness, data.ratePerSec, data.graceTicks, activeComfort));
        }

        public static void registerPayloads(RegisterPayloadHandlersEvent event) {
            PayloadRegistrar registrar = event.registrar("2");
            registrar.playToClient(TempSyncPayload.TYPE, TempSyncPayload.STREAM_CODEC, TemperatureData::handleClientSync);
        }

        private static void handleClientSync(TempSyncPayload p, IPayloadContext ctx) {
            ctx.enqueueWork(() -> ClientCache.update(
                    p.bodyTemp(), p.targetTemp(), p.wetness(), p.ratePerSec(), p.graceTicks(), p.comfortType()));
        }

        public static final class PlayerTempData {
            // IMPORTANT: Keep defaults constant (never read ModConfig inside CODEC/default constructor!)
            public static final Codec<PlayerTempData> CODEC = RecordCodecBuilder.create(instance -> instance.group(
                    Codec.DOUBLE.optionalFieldOf("bodyTemp", TemperatureState.NEUTRAL_C).forGetter(d -> d.bodyTemp),
                    Codec.DOUBLE.optionalFieldOf("wetness", 0.0).forGetter(d -> d.wetness),
                    Codec.INT.optionalFieldOf("graceTicks", -1).forGetter(d -> d.graceTicks),
                    Codec.DOUBLE.optionalFieldOf("foodBuffTemp", 0.0).forGetter(d -> d.foodBuffTemp),
                    Codec.INT.optionalFieldOf("foodBuffTicks", 0).forGetter(d -> d.foodBuffTicks),
                    Codec.BOOL.optionalFieldOf("initialized", false).forGetter(d -> d.initialized),
                    Codec.INT.optionalFieldOf("comfortTicks", 0).forGetter(d -> d.comfortTicks),
                    Codec.INT.optionalFieldOf("comfortType", 0).forGetter(d -> d.comfortType)
            ).apply(instance, PlayerTempData::new));

            public double bodyTemp, targetTemp, wetness, ratePerSec, foodBuffTemp;
            public int graceTicks, foodBuffTicks, comfortTicks, comfortType;
            public boolean initialized;

            public double cachedShelter = 0.0, cachedBlockHeat = 0.0, cachedBlockCold = 0.0;
            public boolean cachedHasShade = false;
            public double lastSyncedTemp = TemperatureState.NEUTRAL_C;
            public int damageTimer = 0, lastAlertTier = 0;
            public double prevThirstVal = -1.0;
            public boolean hadColdStress = false, hadHeatStress = false;

            public double dbgBiome, dbgSeason, dbgTime, dbgAltitude, dbgWetnessEffect, dbgActivity, dbgAmbient = 20.0;

            public PlayerTempData() {
                this(TemperatureState.NEUTRAL_C, 0.0, -1, 0.0, 0, false, 0, 0);
            }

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
                this.lastSyncedTemp = bodyTemp;
            }
        }

        public record TempSyncPayload(
                double bodyTemp, double targetTemp, double wetness,
                double ratePerSec, int graceTicks, int comfortType
        ) implements CustomPacketPayload {
            public static final Type<TempSyncPayload> TYPE =
                    new Type<>(ResourceLocation.fromNamespaceAndPath(MODID, "temp_sync"));
            public static final StreamCodec<ByteBuf, TempSyncPayload> STREAM_CODEC = StreamCodec.composite(
                    ByteBufCodecs.DOUBLE, TempSyncPayload::bodyTemp,
                    ByteBufCodecs.DOUBLE, TempSyncPayload::targetTemp,
                    ByteBufCodecs.DOUBLE, TempSyncPayload::wetness,
                    ByteBufCodecs.DOUBLE, TempSyncPayload::ratePerSec,
                    ByteBufCodecs.VAR_INT, TempSyncPayload::graceTicks,
                    ByteBufCodecs.VAR_INT, TempSyncPayload::comfortType,
                    TempSyncPayload::new);
            @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
        }

        public static final class ClientCache {
            public static volatile double serverBodyTemp = TemperatureState.NEUTRAL_C;
            public static volatile double serverTargetTemp = TemperatureState.NEUTRAL_C;
            public static volatile double wetness = 0.0;
            public static volatile double ratePerSec = 0.0;
            public static volatile int graceTicks = 0;
            public static volatile int comfortType = 0;
            public static volatile long lastUpdateNanos = 0L;
            public static volatile boolean received = false;

            public static void update(double bodyTemp, double targetTemp, double wet, double rate, int grace, int comfort) {
                serverBodyTemp = bodyTemp;
                serverTargetTemp = targetTemp;
                wetness = wet;
                ratePerSec = rate;
                graceTicks = grace;
                comfortType = comfort;
                lastUpdateNanos = System.nanoTime();
                received = true;
            }

            public static void reset() {
                serverBodyTemp = TemperatureState.NEUTRAL_C;
                serverTargetTemp = TemperatureState.NEUTRAL_C;
                wetness = 0.0;
                ratePerSec = 0.0;
                graceTicks = 0;
                comfortType = 0;
                lastUpdateNanos = 0L;
                received = false;
            }
        }
    }

    // ==================== 4. SOFT MOD COMPATIBILITY ====================
    public static final class TemperatureCompat {
        private static boolean sereneLoaded = false;
        private static Method getSeasonStateMethod, usesSeasonsMethod, getSubSeasonMethod;
        private static Method getDayMethod, getSubSeasonDurationMethod, getSeasonCycleTicksMethod, getCycleDurationMethod;

        private static boolean thirstLoaded = false, thirstScanDone = false;
        private static AttachmentType<?> thirstAttachment = null;
        private static Method thirstAddExhaustion = null;
        private static Method thirstGetThirst = null;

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
            if (thirstLoaded) LOGGER.info("Thirst Was Taken detected! Enabling adaptive hydration link.");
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
                    double cycleFrac = (cycleTicks % cycleDur) / cycleDur; // 0.0 Early Spring .. 0.375 Mid Summer .. 0.875 Mid Winter
                    angle = (cycleFrac - 0.375) * (Math.PI * 2.0);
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
            for (Map.Entry<ResourceKey<AttachmentType<?>>, AttachmentType<?>> entry : NeoForgeRegistries.ATTACHMENT_TYPES.entrySet()) {
                if (entry.getKey().location().getNamespace().equals("thirst")) {
                    thirstAttachment = entry.getValue();
                    break;
                }
            }
        }

        public static void applyHeatThirstExhaustion(ServerPlayer player, float amount) {
            if (!thirstLoaded || !TemperatureConfig.COMMON.enableThirstCompat.get() || amount <= 0.0f) return;
            ensureThirstScanned();
            if (thirstAttachment == null) return;
            try {
                Object data = player.getData(thirstAttachment);
                if (data == null) return;
                if (thirstAddExhaustion == null) {
                    for (Method m : data.getClass().getMethods()) {
                        if ((m.getName().equals("addExhaustion") || m.getName().equals("increaseExhaustion"))
                                && m.getParameterCount() == 1
                                && (m.getParameterTypes()[0] == float.class || m.getParameterTypes()[0] == double.class)) {
                            thirstAddExhaustion = m;
                            break;
                        }
                    }
                }
                if (thirstAddExhaustion != null) thirstAddExhaustion.invoke(data, amount);
            } catch (Throwable ignored) {}
        }

        /**
         * Returns hydration ratio 0.0..1.0 (or 1.0 if Thirst Was Taken isn't installed),
         * and detects river/canteen drinking via upward thirst jumps.
         */
        public static double pollThirstRatioAndDrinkCheck(ServerPlayer player, TemperatureData.PlayerTempData tempData) {
            if (!thirstLoaded || !TemperatureConfig.COMMON.enableThirstCompat.get()) return 1.0;
            ensureThirstScanned();
            if (thirstAttachment == null) return 1.0;
            try {
                Object data = player.getData(thirstAttachment);
                if (data == null) return 1.0;
                if (thirstGetThirst == null) {
                    for (Method m : data.getClass().getMethods()) {
                        if ((m.getName().equals("getThirst") || m.getName().equals("getThirstLevel")) && m.getParameterCount() == 0) {
                            thirstGetThirst = m;
                            break;
                        }
                    }
                }
                if (thirstGetThirst != null) {
                    double curr = ((Number) thirstGetThirst.invoke(data)).doubleValue();
                    if (tempData.prevThirstVal >= 0 && curr - tempData.prevThirstVal >= 1.0) {
                        // Player drank from river, canteen, or modded drink!
                        tempData.foodBuffTemp = -1.1;
                        tempData.foodBuffTicks = 600;
                        if (tempData.bodyTemp > 38.0) {
                            tempData.comfortType = 2;
                            tempData.comfortTicks = 400;
                        }
                    }
                    tempData.prevThirstVal = curr;
                    return Mth.clamp(curr / 20.0, 0.0, 1.0);
                }
            } catch (Throwable ignored) {}
            return 1.0;
        }
    }

    // ==================== 5. HOMEOSTATIC THERMAL CALCULATOR ====================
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

            if (data.graceTicks < 0) {
                data.graceTicks = TemperatureConfig.COMMON.gracePeriodSeconds.get() * 20;
            }

            if (player.tickCount % 10 == 0) {
                updateShelterAndShade(level, pos, data);
                updateNearbyBlocks(level, pos, data);
            }

            double dt = 0.05;
            boolean inBoat = player.getVehicle() instanceof Boat;
            boolean inWater = !inBoat && player.isInWaterOrBubble();
            boolean inRain = !inBoat && level.isRainingAt(pos.above());

            if (inWater) {
                data.wetness = Math.min(1.0, data.wetness + 0.55 * dt);
            } else if (inRain && data.cachedShelter < 0.5) {
                data.wetness = Math.min(1.0, data.wetness + 0.12 * dt);
            } else {
                double drySpeed = 0.02 + data.cachedBlockHeat * 0.015 + data.cachedShelter * 0.012;
                data.wetness = Math.max(0.0, data.wetness - drySpeed * dt);
            }

            // 1. Accurate Biome Classification (Fixes Savanna == Desert Vanilla Bug!)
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
            boolean isOceanOrRiver = biomeHolder.is(BiomeTags.IS_OCEAN) || biomeHolder.is(BiomeTags.IS_RIVER);

            double ambientC;
            if (isNether) {
                ambientC = 44.0;
            } else if (isEnd) {
                ambientC = -9.0;
            } else if (isSavanna) {
                ambientC = 25.5;
            } else if (isJungle) {
                ambientC = 26.5;
            } else if (isBadlands) {
                ambientC = 29.0;
            } else if (isDesert) {
                ambientC = 30.5;
            } else {
                ambientC = 9.0 + Mth.clamp(rawBiomeTemp, -0.7f, 1.3f) * 13.5;
                if (biomeHolder.is(C_IS_SNOWY) || biomeHolder.is(C_IS_ICY) || biomePath.contains("snow") || biomePath.contains("frozen") || biomePath.contains("ice")) {
                    ambientC = Math.min(ambientC, -4.5);
                }
                if (biomeHolder.is(C_IS_COLD)) ambientC -= 4.0;
                if (biomeHolder.is(C_IS_HOT) && !isSavanna) ambientC += 2.5;
                if (isOceanOrRiver && rawBiomeTemp >= 0.4f) ambientC = Math.min(ambientC, 17.5);
            }
            data.dbgBiome = ambientC;

            // 2. Serene Seasons Offset
            double seasonOffset = (!isNether && !isEnd) ? TemperatureCompat.getSeasonAmbientOffset(level, rawBiomeTemp) : 0.0;
            data.dbgSeason = seasonOffset;

            // 3. Solar Radiation vs Shade & Dry Night Cooling
            double timeOffset = 0.0;
            double dryness = 1.0 - downfall;
            if (!isNether && !isEnd && level.dimensionType().hasSkyLight()) {
                double sunWave = Math.sin((level.getDayTime() % 24000L) / 24000.0 * Math.PI * 2.0);
                if (sunWave > 0) {
                    double maxSun = 3.5 + dryness * 4.5;
                    if (level.isRaining()) maxSun *= 0.2;
                    if (data.cachedHasShade) maxSun *= 0.28;
                    if (!player.getItemBySlot(EquipmentSlot.HEAD).isEmpty()) maxSun -= 1.4; // Helmet sun-hat shade!
                    timeOffset = sunWave * Math.max(0.0, maxSun);
                } else {
                    double maxNightChill = 4.5 + dryness * 6.5; // Clear dry deserts get chilly at night!
                    timeOffset = sunWave * maxNightChill;
                }
            }
            data.dbgTime = timeOffset;

            // 4. Altitude (Gentle for Aeronautics Cabins) & Caves (Terralith-Safe)
            double altOffset = 0.0;
            if (!isNether && !isEnd) {
                int y = pos.getY();
                if (y > 100) {
                    altOffset = Math.max(-10.0, -(y - 100) * 0.045);
                } else if (y < 52 && data.cachedShelter > 0.35) {
                    double caveDepth = Mth.clamp((52.0 - y) / 36.0, 0.0, 1.0);
                    double outside = ambientC + seasonOffset + timeOffset;
                    double caveRock = y < -30 ? 20.0 : 15.0;
                    // Blend 45% so Terralith ice/volcanic caves retain their character!
                    altOffset = (caveRock - outside) * caveDepth * 0.45;
                }
            }
            data.dbgAltitude = altOffset;

            // 5. Shelter & Nether Hub Protection
            double outdoorAmbient = ambientC + seasonOffset + timeOffset + altOffset;
            double shelter = Mth.clamp(data.cachedShelter * TemperatureConfig.COMMON.shelterStrength.get(), 0.0, 0.88);
            double shelteredAmbient = isNether
                    ? Mth.lerp(shelter * 0.55, outdoorAmbient, 31.0) // Enclosed Nether hubs stay Hot/Very Warm, never fatal
                    : Mth.lerp(shelter * 0.68, outdoorAmbient, 20.5);

            // 6. Wetness (25x water conduction + evaporative cooling vs humid mugginess)
            double wetnessEffect = 0.0;
            if (data.wetness > 0.01) {
                double wetScale = data.wetness * TemperatureConfig.COMMON.wetnessStrength.get();
                if (inWater) {
                    double waterTempDrop = isOceanOrRiver && ambientC < 5.0 ? -15.0 : -11.0;
                    wetnessEffect = waterTempDrop * wetScale;
                } else if (shelteredAmbient < 24.5) {
                    double windFactor = 1.0 - shelter * 0.55;
                    wetnessEffect = -8.5 * wetScale * windFactor;
                } else if (shelteredAmbient > 27.5) {
                    double evapStrength = 0.55 + dryness * 0.65;
                    wetnessEffect = -9.5 * wetScale * evapStrength;
                }
            }
            data.dbgWetnessEffect = wetnessEffect;

            // 7. Metabolic Exertion, Elytra Wind & Held Items
            double activityOffset = (player.isSprinting() ? 2.5 : 0.0) + (player.swinging ? 1.2 : 0.0);
            if (player.isFallFlying()) {
                activityOffset += (shelteredAmbient < 25.0 ? -4.0 : -3.0);
            }
            activityOffset += Mth.clamp(getHeldWarmth(player.getMainHandItem()) + getHeldWarmth(player.getOffhandItem()) * 0.7, -2.5, 2.5);
            data.dbgActivity = activityOffset;

            double blockNet = (data.cachedBlockHeat - data.cachedBlockCold) * TemperatureConfig.COMMON.blockHeatStrength.get();

            // Direct hazards
            double hazardOffset = 0.0, hazardSpeed = 1.0;
            if (player.isInLava()) { hazardOffset += 30.0; hazardSpeed = 12.0; }
            else if (player.isOnFire()) { hazardOffset += 18.0; hazardSpeed = 5.0; }
            if (player.isInPowderSnow) { hazardOffset -= 18.0; hazardSpeed = 4.0; }

            double perceivedAmbient = shelteredAmbient + wetnessEffect + activityOffset + blockNet + hazardOffset;
            data.dbgAmbient = perceivedAmbient;

            // Armor gentle stabilization (no leather prison!)
            double armorStabilization = Mth.clamp(player.getArmorValue() * 0.007, 0.0, 0.14);

            // Convert Perceived Ambient -> Physiological Target Core Temp
            double rawTarget;
            if (perceivedAmbient >= 16.0 && perceivedAmbient <= 27.0) {
                rawTarget = Mth.lerp((perceivedAmbient - 16.0) / 11.0, 36.65, 37.35);
            } else if (perceivedAmbient < 16.0) {
                rawTarget = 36.65 - Math.pow((16.0 - perceivedAmbient) / 4.0, 1.24);
            } else {
                rawTarget = 37.35 + Math.pow((perceivedAmbient - 27.0) / 5.2, 1.18);
            }
            double targetCore = Mth.lerp(armorStabilization, rawTarget, TemperatureState.NEUTRAL_C);

            // Circadian ±0.25°C biological rhythm
            long dayTick = level.getDayTime() % 24000L;
            targetCore += Math.sin(((dayTick - 3000L) / 24000.0) * Math.PI * 2.0) * 0.25;

            // Hydration & Starvation Homeostasis Defense Check
            double thirstRatio = TemperatureCompat.pollThirstRatioAndDrinkCheck(player, data);
            boolean starving = player.getFoodData().getFoodLevel() <= 4;
            boolean dehydrated = thirstRatio < 0.30;

            // Natural Overworld Air Soft-Cap (prevents dying randomly in Savanna/Desert unless starving/dehydrated/hazard!)
            boolean directHazard = hazardSpeed > 1.1 || (inWater && ambientC < 0.0) || isNether;
            if (!directHazard) {
                double maxAirHot = dehydrated ? 40.7 : 39.7;
                double minAirCold = starving ? 32.8 : 33.8;
                targetCore = Mth.clamp(targetCore, minAirCold, maxAirHot);
            }

            // Conduit Power protects underwater builders cleanly
            if (inWater && player.hasEffect(MobEffects.CONDUIT_POWER)) {
                targetCore = Mth.clamp(targetCore, 36.2, 37.6);
            }

            // Food/Drink thermal buffers & Refreshed heat shield
            if (data.foodBuffTicks > 0) {
                data.foodBuffTicks--;
                targetCore += data.foodBuffTemp;
            } else {
                data.foodBuffTemp = 0.0;
            }
            if (data.comfortTicks > 0) {
                data.comfortTicks--;
                if (data.comfortType == 2 && targetCore > 37.4) {
                    targetCore -= 1.2; // Refreshed buffer resists heat!
                }
            } else {
                data.comfortType = 0;
            }

            targetCore = Mth.clamp(targetCore, 27.5, 43.2);
            data.targetTemp = targetCore;

            // 8. 3-Phase Thermal Inertia & Breakpoint Slowdown
            double diff = targetCore - data.bodyTemp;
            double baseRate;
            if (data.bodyTemp >= 36.0 && data.bodyTemp <= 37.8) {
                baseRate = 0.065 + Math.min(0.08, Math.abs(diff) * 0.02); // Snappy & visible in comfort zone!
            } else {
                baseRate = 0.045 + Math.min(0.07, Math.abs(diff) * 0.015);
            }

            // Homeostasis Breakpoint Resistance (only slows pushing DEEPER into extremes, recovery is fast!)
            if (!directHazard) {
                if (diff < 0 && data.bodyTemp < 35.6 && !starving) {
                    baseRate *= (data.bodyTemp < 34.2 ? 0.22 : 0.42);
                } else if (diff > 0 && data.bodyTemp > 38.3 && !dehydrated) {
                    baseRate *= (data.bodyTemp > 39.5 ? 0.22 : 0.42);
                }
            }

            // Recovery is pleasantly snappy when you light a campfire or splash water!
            if ((data.bodyTemp < 36.2 && diff > 0) || (data.bodyTemp > 37.8 && diff < 0)) {
                baseRate *= 1.55;
            }

            if (inWater && diff < 0) baseRate *= 2.0;
            baseRate *= hazardSpeed * TemperatureConfig.COMMON.tempChangeSpeedMultiplier.get();

            if (data.graceTicks > 0) {
                data.graceTicks--;
                if (hazardSpeed <= 1.1) baseRate *= 0.35;
            }

            double maxStep = baseRate * dt;
            double oldTemp = data.bodyTemp;
            data.bodyTemp = Math.abs(diff) <= maxStep ? targetCore : data.bodyTemp + Math.signum(diff) * maxStep;
            data.ratePerSec = (data.bodyTemp - oldTemp) / dt;

            // Track stress for positive Hearth Comfort / Refreshed rewards
            if (data.bodyTemp < 35.8) data.hadColdStress = true;
            if (data.bodyTemp > 38.2) data.hadHeatStress = true;

            if (TemperatureConfig.COMMON.enableComfortRewards.get()) {
                if (data.hadColdStress && data.bodyTemp >= 36.1 && data.cachedBlockHeat > 2.5) {
                    data.hadColdStress = false;
                    data.comfortType = 1; // Hearth Comfort
                    data.comfortTicks = 500; // 25s
                } else if (data.hadHeatStress && data.bodyTemp <= 37.8 && (data.cachedHasShade || data.wetness > 0.2)) {
                    data.hadHeatStress = false;
                    data.comfortType = 2; // Refreshed
                    data.comfortTicks = 500;
                }
            }
        }

        private static void updateShelterAndShade(ServerLevel level, BlockPos pos, TemperatureData.PlayerTempData data) {
            BlockPos head = pos.above();
            boolean seesSky = level.canSeeSky(head);
            boolean hasRoof = !seesSky, hasLeafShade = false;
            if (seesSky) {
                for (int dy = 1; dy <= 7; dy++) {
                    BlockState up = level.getBlockState(head.above(dy));
                    if (up.is(BlockTags.LEAVES)) { hasLeafShade = true; break; }
                    if (!up.isAir() && up.blocksMotion()) { hasRoof = true; break; }
                }
            }
            data.cachedHasShade = hasLeafShade;

            int walls = 0;
            for (Direction dir : new Direction[]{Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST}) {
                for (int dist = 1; dist <= 5; dist++) {
                    BlockState s = level.getBlockState(head.relative(dir, dist));
                    if (!s.isAir() && (s.blocksMotion() || s.is(BlockTags.IMPERMEABLE)
                            || s.is(C_GLASS_BLOCKS) || s.is(C_GLASS_PANES)
                            || s.getBlock().getDescriptionId().contains("glass"))) {
                        walls++; break;
                    }
                }
            }
            data.cachedShelter = (hasRoof ? 0.55 : 0.0) + (walls / 4.0) * 0.45;
        }

        private static void updateNearbyBlocks(ServerLevel level, BlockPos center, TemperatureData.PlayerTempData data) {
            double heat = 0.0, mild = 0.0, cold = 0.0;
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

                        if (state.is(HEAT_SOURCES)
                                || (b instanceof CampfireBlock && state.hasProperty(CampfireBlock.LIT) && state.getValue(CampfireBlock.LIT))
                                || b == Blocks.LAVA || b == Blocks.FIRE || b == Blocks.SOUL_FIRE || b == Blocks.MAGMA_BLOCK) {
                            heat += 10.5 * falloff;
                        } else if (state.is(MILD_HEAT_SOURCES)
                                || ((b == Blocks.FURNACE || b == Blocks.BLAST_FURNACE || b == Blocks.SMOKER)
                                && state.hasProperty(BlockStateProperties.LIT) && state.getValue(BlockStateProperties.LIT))
                                || b == Blocks.TORCH || b == Blocks.WALL_TORCH || b == Blocks.LANTERN || b == Blocks.SOUL_LANTERN) {
                            mild += 3.2 * falloff;
                        } else if (state.is(COLD_SOURCES) || b == Blocks.ICE || b == Blocks.PACKED_ICE
                                || b == Blocks.BLUE_ICE || b == Blocks.POWDER_SNOW || b == Blocks.SNOW_BLOCK) {
                            cold += 5.0 * falloff;
                        }
                    }
                }
            }
            data.cachedBlockHeat = Math.min(13.0, heat) + Math.min(3.5, mild);
            data.cachedBlockCold = Math.min(9.0, cold);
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

    // ==================== 6. EFFECTS, REWARDS & ITEMS ====================
    public static final class TemperatureEffects {
        public static final ResourceKey<DamageType> HYPOTHERMIA_DAMAGE =
                ResourceKey.create(Registries.DAMAGE_TYPE, ResourceLocation.fromNamespaceAndPath(MODID, "hypothermia"));
        public static final ResourceKey<DamageType> HYPERTHERMIA_DAMAGE =
                ResourceKey.create(Registries.DAMAGE_TYPE, ResourceLocation.fromNamespaceAndPath(MODID, "hyperthermia"));

        public static void applyEffects(ServerPlayer player, TemperatureData.PlayerTempData data) {
            // Hearth Comfort gentle healing bonus even if punishments are toggled
            if (data.comfortType == 1 && data.comfortTicks > 0 && player.tickCount % 80 == 0) {
                if (player.getHealth() < player.getMaxHealth() && player.getFoodData().getFoodLevel() >= 14) {
                    player.heal(1.0f);
                }
            }

            if (!TemperatureConfig.COMMON.enablePunishments.get()) return;
            if (player.hasEffect(MobEffects.FIRE_RESISTANCE) && data.bodyTemp > 38.8) data.bodyTemp = 38.8;

            TemperatureState state = TemperatureState.fromCelsius(data.bodyTemp);
            ServerLevel level = player.serverLevel();

            // Skin-receptor aware particles: stop shivering/sweating right away when warming/cooling back!
            boolean activelyWarming = data.targetTemp >= 36.2 && data.ratePerSec > 0.02;
            boolean activelyCooling = data.targetTemp <= 37.8 && data.ratePerSec < -0.02;

            if (TemperatureConfig.COMMON.enableParticles.get()) {
                if (data.bodyTemp < 34.8 && !activelyWarming && player.tickCount % 32 == 0) {
                    Vec3 look = player.getLookAngle();
                    level.sendParticles(ParticleTypes.CLOUD, player.getX() + look.x * 0.35,
                            player.getEyeY() - 0.12, player.getZ() + look.z * 0.35, 1, 0.04, 0.02, 0.04, 0.008);
                } else if (data.bodyTemp >= 39.2 && !activelyCooling && player.tickCount % 28 == 0) {
                    level.sendParticles(ParticleTypes.FALLING_WATER, player.getX(),
                            player.getEyeY() - 0.05, player.getZ(), 1, 0.18, 0.05, 0.18, 0.01);
                }
            }

            if (state == TemperatureState.SEVERE_HYPOTHERMIA || state == TemperatureState.CRITICAL_HYPOTHERMIA) {
                if (data.lastAlertTier != -1) {
                    data.lastAlertTier = -1;
                    if (TemperatureConfig.COMMON.enableDangerToast.get())
                        player.displayClientMessage(Component.translatable("foliostemperature.alert.cold").withColor(state.getColorRgb()), true);
                    if (TemperatureConfig.COMMON.enableDangerSound.get())
                        level.playSound(null, player.blockPosition(), SoundEvents.PLAYER_HURT_FREEZE, SoundSource.PLAYERS, 0.25f, 0.9f);
                }
            } else if (state == TemperatureState.HEATSTROKE || state == TemperatureState.CRITICAL_HYPERTHERMIA) {
                if (data.lastAlertTier != 1) {
                    data.lastAlertTier = 1;
                    if (TemperatureConfig.COMMON.enableDangerToast.get())
                        player.displayClientMessage(Component.translatable("foliostemperature.alert.hot").withColor(state.getColorRgb()), true);
                    if (TemperatureConfig.COMMON.enableDangerSound.get())
                        level.playSound(null, player.blockPosition(), SoundEvents.WARDEN_HEARTBEAT, SoundSource.PLAYERS, 0.35f, 1.1f);
                }
            } else if (data.bodyTemp > 33.5 && data.bodyTemp < 39.5) {
                data.lastAlertTier = 0;
            }

            if (state.ordinal() <= TemperatureState.SHIVERING.ordinal() && !activelyWarming) {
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

        public static void handleItemConsumed(ItemStack stack, TemperatureData.PlayerTempData data) {
            if (stack.isEmpty()) return;
            String id = stack.getItem().getDescriptionId().toLowerCase(Locale.ROOT);

            boolean isHotDrinkOrFood = stack.is(TemperatureCalculator.WARMING_FOODS)
                    || stack.is(Items.MUSHROOM_STEW) || stack.is(Items.RABBIT_STEW)
                    || stack.is(Items.BEETROOT_SOUP) || stack.is(Items.SUSPICIOUS_STEW)
                    || id.contains("soup") || id.contains("stew") || id.contains("tea")
                    || id.contains("cocoa") || id.contains("coffee") || id.contains("hot_") || id.contains("ramen");

            if (isHotDrinkOrFood) {
                data.foodBuffTemp = 1.3;
                data.foodBuffTicks = 900; // 45 seconds
                return;
            }

            boolean water = false;
            if (stack.is(Items.POTION)) {
                PotionContents contents = stack.get(DataComponents.POTION_CONTENTS);
                if (contents != null && contents.is(Potions.WATER)) water = true;
            }

            if (water || stack.is(TemperatureCalculator.COOLING_FOODS) || stack.is(Items.MELON_SLICE)
                    || stack.is(Items.MILK_BUCKET) || stack.getUseAnimation() == UseAnim.DRINK
                    || id.contains("ice") || id.contains("juice") || id.contains("water")) {
                data.foodBuffTemp = -1.3;
                data.foodBuffTicks = 900;
                if (data.bodyTemp > 38.0) {
                    data.comfortType = 2;
                    data.comfortTicks = 400;
                }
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
            if (player.tickCount % 10 == 0 || Math.abs(data.bodyTemp - data.lastSyncedTemp) >= 0.08) {
                TemperatureData.syncToClient(player, data);
            }
        }

        @SubscribeEvent
        public static void onPlayerLogin(PlayerEvent.PlayerLoggedInEvent event) {
            if (!(event.getEntity() instanceof ServerPlayer player)) return;
            TemperatureData.PlayerTempData data = TemperatureData.get(player);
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
            if (!event.isEndConquered()) {
                data.bodyTemp = TemperatureState.NEUTRAL_C;
                data.targetTemp = TemperatureState.NEUTRAL_C;
                data.wetness = 0.0;
                data.foodBuffTemp = 0.0;
                data.foodBuffTicks = 0;
                data.comfortTicks = 0;
                data.comfortType = 0;
                data.damageTimer = 0;
                data.lastAlertTier = 0;
                data.hadColdStress = false;
                data.hadHeatStress = false;
                data.graceTicks = TemperatureConfig.COMMON.gracePeriodSeconds.get() * 20;
            }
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
            // Only runs on completed night sleep (false, false)
            if (!event.wakeImmediately() && !event.updateLevel()) {
                TemperatureData.PlayerTempData data = TemperatureData.get(player);
                data.bodyTemp += (TemperatureState.NEUTRAL_C - data.bodyTemp) * 0.25;
                data.wetness *= 0.3;
                TemperatureData.syncToClient(player, data);
            }
        }

        @SubscribeEvent
        public static void onItemConsumed(LivingEntityUseItemEvent.Finish event) {
            if (event.getEntity() instanceof ServerPlayer player) {
                TemperatureEffects.handleItemConsumed(event.getItem(), TemperatureData.get(player));
            }
        }

        @SubscribeEvent
        public static void onProjectileImpact(ProjectileImpactEvent event) {
            if (!(event.getProjectile() instanceof ThrownPotion potion)) return;
            if (!(potion.level() instanceof ServerLevel level)) return;
            PotionContents contents = potion.getItem().get(DataComponents.POTION_CONTENTS);
            if (contents != null && contents.is(Potions.WATER)) {
                Vec3 hit = event.getRayTraceResult().getLocation();
                AABB box = new AABB(hit, hit).inflate(3.5);
                for (ServerPlayer player : level.getEntitiesOfClass(ServerPlayer.class, box)) {
                    TemperatureData.PlayerTempData data = TemperatureData.get(player);
                    data.wetness = Math.max(data.wetness, 0.75);
                    if (data.bodyTemp > 38.0) {
                        data.comfortType = 2;
                        data.comfortTicks = 400;
                    }
                    TemperatureData.syncToClient(player, data);
                }
            }
        }

        @SubscribeEvent
        public static void onLivingHeal(LivingHealEvent event) {
            if (!(event.getEntity() instanceof ServerPlayer player)) return;
            if (!TemperatureConfig.COMMON.enablePunishments.get()) return;
            if (event.getAmount() > 1.05f) return; // Don't reduce potions or golden apples!
            TemperatureData.PlayerTempData data = TemperatureData.get(player);
            if (data.bodyTemp < 32.8 || data.bodyTemp >= 40.8) {
                event.setAmount(event.getAmount() * 0.5f);
            }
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
                                "Body: %.2f°C (%s) | Target: %.2f°C | Wetness: %.0f%%",
                                data.bodyTemp, Component.translatable(state.getTranslationKey()).getString(),
                                data.targetTemp, data.wetness * 100.0)).withColor(state.getColorRgb()), false);
                        return 1;
                    }))
                    .then(Commands.literal("debug").executes(ctx -> {
                        ServerPlayer player = ctx.getSource().getPlayerOrException();
                        TemperatureData.PlayerTempData data = TemperatureData.get(player);
                        ctx.getSource().sendSuccess(() -> Component.literal(String.format(Locale.US,
                                "[Folio's Temp] Body: %.2f°C -> Target: %.2f°C (%.3f°C/s)\n"
                                        + "Ambient: %.1f°C | Biome: %.1f | Season: %+.1f | Time: %+.1f | Alt: %+.1f\n"
                                        + "Shelter: %.0f%% | Wetness: %.0f%% (%+.1f) | BlockHeat: +%.1f/-%.1f | Activity: %+.1f | Comfort: %d | Grace: %ds",
                                data.bodyTemp, data.targetTemp, data.ratePerSec, data.dbgAmbient, data.dbgBiome,
                                data.dbgSeason, data.dbgTime, data.dbgAltitude, data.cachedShelter * 100.0,
                                data.wetness * 100.0, data.dbgWetnessEffect, data.cachedBlockHeat, data.cachedBlockCold,
                                data.dbgActivity, data.comfortType, Math.max(0, data.graceTicks) / 20)), false);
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
                        data.bodyTemp = TemperatureState.NEUTRAL_C;
                        data.wetness = 0.0;
                        data.foodBuffTemp = 0.0;
                        data.foodBuffTicks = 0;
                        data.comfortTicks = 0;
                        data.comfortType = 0;
                        data.damageTimer = 0;
                        data.hadColdStress = false;
                        data.hadHeatStress = false;
                        TemperatureData.syncToClient(player, data);
                        ctx.getSource().sendSuccess(() -> Component.literal("Reset body temperature to 37.0°C"), true);
                        return 1;
                    })));
        }
    }
}
