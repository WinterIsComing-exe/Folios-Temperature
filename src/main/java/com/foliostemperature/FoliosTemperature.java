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
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.TagKey;
import net.minecraft.util.Mth;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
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
import net.neoforged.neoforge.event.entity.living.LivingEntityUseItemEvent;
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

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Locale;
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
            TemperatureHud.registerConfigScreen(modContainer);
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
                gracePeriodSeconds = b.comment("Seconds after joining/respawning where temperature changes gently.")
                        .defineInRange("gracePeriodSeconds", 30, 0, 300);
                tempChangeSpeedMultiplier = b.comment("Global multiplier for how quickly body temperature shifts.")
                        .defineInRange("tempChangeSpeedMultiplier", 1.0, 0.1, 5.0);
                b.pop();

                b.push("environment");
                seasonStrength = b.comment("Multiplier for Serene Seasons impact.").defineInRange("seasonStrength", 1.0, 0.0, 3.0);
                shelterStrength = b.comment("How strongly walls, roofs, and windows insulate.").defineInRange("shelterStrength", 1.0, 0.0, 2.0);
                wetnessStrength = b.comment("Multiplier for rain/water cooling & desert evaporative cooling.").defineInRange("wetnessStrength", 1.0, 0.0, 2.0);
                blockHeatStrength = b.comment("Multiplier for nearby campfires, lava, furnaces, and ice.").defineInRange("blockHeatStrength", 1.0, 0.0, 3.0);
                b.pop();

                b.push("punishments");
                enablePunishments = b.comment("Enable balanced effects & exhaustion at extremes.").define("enablePunishments", true);
                enablePeriodicDamage = b.comment("Enable periodic damage at Critical Hypothermia / Critical Hyperthermia.")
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
                enableThirstCompat = b.comment("Soft compatibility with Thirst Was Taken (only in severe heat).")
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
            public final ModConfigSpec.BooleanValue showStageName;
            public final ModConfigSpec.BooleanValue showTrendArrow;
            public final ModConfigSpec.BooleanValue fadeWhenBalanced;

            Client(ModConfigSpec.Builder b) {
                b.push("hud");
                hudEnabled = b.comment("Render the vertical zoomed temperature bar beside the hotbar.").define("hudEnabled", true);
                hudXOffset = b.comment("Horizontal pixel offset.").defineInRange("hudXOffset", 0, -500, 500);
                hudYOffset = b.comment("Vertical pixel offset.").defineInRange("hudYOffset", 0, -500, 500);
                barHeight = b.comment("Vertical bar height in pixels (48 aligns up to Thirst Was Taken).")
                        .defineInRange("barHeight", 48, 28, 80);
                showCelsius = b.comment("Show mini 0.0°C readout beside the bar.").define("showCelsius", true);
                showStageName = b.comment("Show the temperature stage name below the Celsius text.").define("showStageName", true);
                showTrendArrow = b.comment("Show ▲ / ▼ arrow beside Celsius.").define("showTrendArrow", true);
                fadeWhenBalanced = b.comment("Gently fade HUD when safely Balanced and steady.").define("fadeWhenBalanced", false);
                b.pop();
            }
        }
    }

    // ==================== 2. STAGES & ZOOM GRADIENT ====================
    public enum TemperatureState {
        CRITICAL_HYPOTHERMIA("critical_hypothermia", Double.NEGATIVE_INFINITY, 29.5, 0xEBF9FF, true),
        SEVERE_HYPOTHERMIA("severe_hypothermia", 29.5, 31.2, 0xB8E6FF, true),
        HYPOTHERMIA("hypothermia", 31.2, 32.8, 0x6EC6FF, false),
        MILD_HYPOTHERMIA("mild_hypothermia", 32.8, 34.0, 0x3D9EFF, false),
        FREEZING("freezing", 34.0, 35.0, 0x3282F6, false),
        COLD("cold", 35.0, 35.6, 0x3BB2F6, false),
        CHILLY("chilly", 35.6, 36.1, 0x45D0E6, false),

        COOL("cool", 36.1, 36.5, 0x4CE0B3, false),
        BALANCED("balanced", 36.5, 37.4, 0x6EEB7A, false),
        WARM("warm", 37.4, 37.8, 0xA8EC68, false),

        VERY_WARM("very_warm", 37.8, 38.4, 0xF5D547, false),
        HOT("hot", 38.4, 39.2, 0xFFA630, false),
        SWELTERING("sweltering", 39.2, 40.0, 0xFF7029, false),
        HEAT_EXHAUSTION("heat_exhaustion", 40.0, 40.8, 0xFF472E, false),
        HEATSTROKE("heatstroke", 40.8, 41.6, 0xE6222E, true),
        CRITICAL_HYPERTHERMIA("critical_hyperthermia", 41.6, Double.POSITIVE_INFINITY, 0xFF3B5C, true);

        public static final double MIN_DISPLAY_C = 28.5;
        public static final double NEUTRAL_C = 37.0;
        public static final double MAX_DISPLAY_C = 42.2;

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

        public String getTranslationKey() { return "foliostemperature.stage." + id; }
        public int getColorRgb() { return colorRgb; }
        public int getColorArgb(int alpha) { return ((alpha & 0xFF) << 24) | (colorRgb & 0xFFFFFF); }
        public boolean isDangerPulse() { return dangerPulse; }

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

        public static double[] computeZoomWindow(double norm) {
            double distFromCenter = Math.abs(norm - 0.5) * 2.0;
            double halfSpan = Mth.lerp(distFromCenter, 0.25, 0.16);
            double center = Mth.clamp(norm, halfSpan, 1.0 - halfSpan);
            return new double[]{center - halfSpan, center + halfSpan};
        }

        private static final double[] STOP_POS = {0.00, 0.14, 0.28, 0.40, 0.50, 0.62, 0.74, 0.87, 1.00};
        private static final int[] STOP_COLORS = {
                0xEBF9FF, 0x9BE0FF, 0x2F85FF, 0x36D6BF, 0x6EEB7A, 0xF5D547, 0xFF832B, 0xE8252E, 0xB80A24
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
            PacketDistributor.sendToPlayer(player, new TempSyncPayload(
                    data.bodyTemp, data.targetTemp, data.wetness, data.ratePerSec, data.graceTicks));
        }

        public static void registerPayloads(RegisterPayloadHandlersEvent event) {
            PayloadRegistrar registrar = event.registrar("1");
            registrar.playToClient(TempSyncPayload.TYPE, TempSyncPayload.STREAM_CODEC, TemperatureData::handleClientSync);
        }

        private static void handleClientSync(TempSyncPayload p, IPayloadContext ctx) {
            ctx.enqueueWork(() -> ClientCache.update(p.bodyTemp(), p.targetTemp(), p.wetness(), p.ratePerSec(), p.graceTicks()));
        }

        public static final class PlayerTempData {
            public static final Codec<PlayerTempData> CODEC = RecordCodecBuilder.create(instance -> instance.group(
                    Codec.DOUBLE.optionalFieldOf("bodyTemp", TemperatureState.NEUTRAL_C).forGetter(d -> d.bodyTemp),
                    Codec.DOUBLE.optionalFieldOf("wetness", 0.0).forGetter(d -> d.wetness),
                    Codec.INT.optionalFieldOf("graceTicks", 600).forGetter(d -> d.graceTicks),
                    Codec.DOUBLE.optionalFieldOf("foodBuffTemp", 0.0).forGetter(d -> d.foodBuffTemp),
                    Codec.INT.optionalFieldOf("foodBuffTicks", 0).forGetter(d -> d.foodBuffTicks)
            ).apply(instance, PlayerTempData::new));

            public double bodyTemp, targetTemp, wetness, ratePerSec, foodBuffTemp;
            public int graceTicks, foodBuffTicks;
            public double cachedShelter = 0.0, cachedBlockHeat = 0.0, cachedBlockCold = 0.0;
            public boolean cachedHasShade = false;
            public double lastSyncedTemp = TemperatureState.NEUTRAL_C;
            public int damageTimer = 0, lastAlertTier = 0;
            public double dbgBiome, dbgSeason, dbgTime, dbgAltitude, dbgWetnessEffect, dbgActivity, dbgAmbient = 20.0;

            public PlayerTempData() {
                this(TemperatureState.NEUTRAL_C, 0.0, TemperatureConfig.COMMON.gracePeriodSeconds.get() * 20, 0.0, 0);
            }

            public PlayerTempData(double bodyTemp, double wetness, int graceTicks, double foodBuffTemp, int foodBuffTicks) {
                this.bodyTemp = bodyTemp;
                this.targetTemp = bodyTemp;
                this.wetness = wetness;
                this.graceTicks = graceTicks;
                this.foodBuffTemp = foodBuffTemp;
                this.foodBuffTicks = foodBuffTicks;
                this.lastSyncedTemp = bodyTemp;
            }
        }

        public record TempSyncPayload(double bodyTemp, double targetTemp, double wetness, double ratePerSec, int graceTicks)
                implements CustomPacketPayload {
            public static final Type<TempSyncPayload> TYPE =
                    new Type<>(ResourceLocation.fromNamespaceAndPath(MODID, "temp_sync"));
            public static final StreamCodec<ByteBuf, TempSyncPayload> STREAM_CODEC = StreamCodec.composite(
                    ByteBufCodecs.DOUBLE, TempSyncPayload::bodyTemp,
                    ByteBufCodecs.DOUBLE, TempSyncPayload::targetTemp,
                    ByteBufCodecs.DOUBLE, TempSyncPayload::wetness,
                    ByteBufCodecs.DOUBLE, TempSyncPayload::ratePerSec,
                    ByteBufCodecs.VAR_INT, TempSyncPayload::graceTicks,
                    TempSyncPayload::new);
            @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
        }

        public static final class ClientCache {
            public static volatile double serverBodyTemp = TemperatureState.NEUTRAL_C;
            public static volatile double serverTargetTemp = TemperatureState.NEUTRAL_C;
            public static volatile double wetness = 0.0;
            public static volatile double ratePerSec = 0.0;
            public static volatile int graceTicks = 0;
            public static volatile long lastUpdateNanos = 0L;
            public static volatile boolean received = false;

            public static void update(double bodyTemp, double targetTemp, double wet, double rate, int grace) {
                serverBodyTemp = bodyTemp;
                serverTargetTemp = targetTemp;
                wetness = wet;
                ratePerSec = rate;
                graceTicks = grace;
                lastUpdateNanos = System.nanoTime();
                received = true;
            }
        }
    }

    // ==================== 4. SOFT MOD COMPATIBILITY ====================
    public static final class TemperatureCompat {
        private static boolean sereneLoaded = false;
        private static Method getSeasonStateMethod, getSubSeasonMethod, getSeasonCycleTicksMethod;
        private static boolean thirstLoaded = false, thirstReflectionTried = false;
        private static Object thirstAttachmentType;
        private static Method addExhaustionMethod;

        public static void init() {
            sereneLoaded = ModList.get().isLoaded("sereneseasons");
            if (sereneLoaded) {
                try {
                    Class<?> helperClass = Class.forName("sereneseasons.api.season.SeasonHelper");
                    getSeasonStateMethod = helperClass.getMethod("getSeasonState", Level.class);
                    Class<?> stateClass = Class.forName("sereneseasons.api.season.ISeasonState");
                    getSubSeasonMethod = stateClass.getMethod("getSubSeason");
                    try { getSeasonCycleTicksMethod = stateClass.getMethod("getSeasonCycleTicks"); } catch (Throwable ignored) {}
                    LOGGER.info("Serene Seasons detected! Enabling 12 sub-season temperature integration.");
                } catch (Throwable t) {
                    sereneLoaded = false;
                }
            }
            thirstLoaded = ModList.get().isLoaded("thirst");
            if (thirstLoaded) LOGGER.info("Thirst Was Taken detected! Enabling severe-heat thirst link.");
        }

        public static double getSeasonAmbientOffset(Level level, double baseBiomeTemp) {
            if (!sereneLoaded || !TemperatureConfig.COMMON.enableSereneSeasonsCompat.get()
                    || getSeasonStateMethod == null || getSubSeasonMethod == null) return 0.0;
            try {
                Object state = getSeasonStateMethod.invoke(null, level);
                if (state == null) return 0.0;
                Object subObj = getSubSeasonMethod.invoke(state);
                if (!(subObj instanceof Enum<?> subEnum)) return 0.0;

                double subIndex = subEnum.ordinal();
                if (getSeasonCycleTicksMethod != null) {
                    try {
                        int ticks = ((Number) getSeasonCycleTicksMethod.invoke(state)).intValue();
                        subIndex += ((ticks % 24000) / 24000.0) * 0.25;
                    } catch (Throwable ignored) {}
                }
                double wave = Math.cos(((subIndex - 4.5) / 12.0) * (Math.PI * 2.0));
                double latDamp = baseBiomeTemp > 1.3 ? 0.45 : 1.0;
                return wave * (wave >= 0 ? 8.0 : 11.5) * latDamp * TemperatureConfig.COMMON.seasonStrength.get();
            } catch (Throwable t) {
                return 0.0;
            }
        }

        public static void applyHeatThirstExhaustion(ServerPlayer player, float amount) {
            if (!thirstLoaded || !TemperatureConfig.COMMON.enableThirstCompat.get() || amount <= 0.0f) return;
            if (!thirstReflectionTried) {
                thirstReflectionTried = true;
                tryInitThirst();
            }
            if (thirstAttachmentType != null && addExhaustionMethod != null) {
                try {
                    @SuppressWarnings("unchecked")
                    AttachmentType<Object> att = (AttachmentType<Object>) thirstAttachmentType;
                    Object data = player.getData(att);
                    if (data != null) addExhaustionMethod.invoke(data, amount);
                } catch (Throwable ignored) {}
            }
        }

        private static void tryInitThirst() {
            String[] classes = {
                    "dev.ghen.thirst.foundation.common.capability.ModAttachment",
                    "dev.ghen.thirst.foundation.common.capability.ModCapabilities",
                    "dev.ghen.thirst.content.thirst.PlayerThirst"
            };
            for (String clsName : classes) {
                try {
                    for (Field f : Class.forName(clsName).getDeclaredFields()) {
                        f.setAccessible(true);
                        Object val = f.get(null);
                        if (val instanceof AttachmentType<?> att) { thirstAttachmentType = att; break; }
                        if (val instanceof Supplier<?> sup && sup.get() instanceof AttachmentType<?> att) {
                            thirstAttachmentType = att; break;
                        }
                    }
                    if (thirstAttachmentType != null) break;
                } catch (Throwable ignored) {}
            }
            try {
                for (Method m : Class.forName("dev.ghen.thirst.content.thirst.PlayerThirst").getMethods()) {
                    if ((m.getName().equals("addExhaustion") || m.getName().equals("increaseExhaustion"))
                            && m.getParameterCount() == 1
                            && (m.getParameterTypes()[0] == float.class || m.getParameterTypes()[0] == double.class)) {
                        addExhaustionMethod = m; break;
                    }
                }
            } catch (Throwable ignored) {}
        }
    }

    // ==================== 5. THERMAL CALCULATOR ====================
    public static final class TemperatureCalculator {
        public static final TagKey<Block> HEAT_SOURCES = BlockTags.create(ResourceLocation.fromNamespaceAndPath(MODID, "heat_sources"));
        public static final TagKey<Block> MILD_HEAT_SOURCES = BlockTags.create(ResourceLocation.fromNamespaceAndPath(MODID, "mild_heat_sources"));
        public static final TagKey<Block> COLD_SOURCES = BlockTags.create(ResourceLocation.fromNamespaceAndPath(MODID, "cold_sources"));
        public static final TagKey<Item> WARMING_FOODS = TagKey.create(Registries.ITEM, ResourceLocation.fromNamespaceAndPath(MODID, "warming_foods"));
        public static final TagKey<Item> COOLING_FOODS = TagKey.create(Registries.ITEM, ResourceLocation.fromNamespaceAndPath(MODID, "cooling_foods"));

        private static final TagKey<Biome> C_IS_HOT = TagKey.create(Registries.BIOME, ResourceLocation.fromNamespaceAndPath("c", "is_hot"));
        private static final TagKey<Biome> C_IS_COLD = TagKey.create(Registries.BIOME, ResourceLocation.fromNamespaceAndPath("c", "is_cold"));
        private static final TagKey<Biome> C_IS_SNOWY = TagKey.create(Registries.BIOME, ResourceLocation.fromNamespaceAndPath("c", "is_snowy"));
        private static final TagKey<Biome> C_IS_DESERT = TagKey.create(Registries.BIOME, ResourceLocation.fromNamespaceAndPath("c", "is_desert"));

        public static void tickPlayer(ServerPlayer player, TemperatureData.PlayerTempData data) {
            ServerLevel level = player.serverLevel();
            BlockPos pos = player.blockPosition();

            if (player.tickCount % 10 == 0) {
                updateShelterAndShade(level, pos, data);
                updateNearbyBlocks(level, pos, data);
            }

            double dt = 0.05;
            boolean inWater = player.isInWaterOrBubble();
            boolean inRain = level.isRainingAt(pos.above());
            if (inWater) {
                data.wetness = Math.min(1.0, data.wetness + 0.45 * dt);
            } else if (inRain && data.cachedShelter < 0.5) {
                data.wetness = Math.min(1.0, data.wetness + 0.08 * dt);
            } else {
                double drySpeed = 0.015 + data.cachedBlockHeat * 0.008 + data.cachedShelter * 0.01;
                data.wetness = Math.max(0.0, data.wetness - drySpeed * dt);
            }

            Holder<Biome> biomeHolder = level.getBiome(pos);
            float rawBiomeTemp = biomeHolder.value().getBaseTemperature();
            boolean isNether = level.dimension() == Level.NETHER;
            boolean isEnd = level.dimension() == Level.END;

            double ambientC;
            if (isNether) {
                ambientC = 45.0;
            } else if (isEnd) {
                ambientC = -8.0;
            } else {
                ambientC = 10.0 + rawBiomeTemp * 13.5;
                if (biomeHolder.is(C_IS_SNOWY)) ambientC = Math.min(ambientC, -4.0);
                if (biomeHolder.is(C_IS_COLD)) ambientC -= 4.0;
                if (biomeHolder.is(C_IS_DESERT)) ambientC = Math.max(ambientC, 36.0);
                if (biomeHolder.is(C_IS_HOT)) ambientC += 3.0;
            }
            data.dbgBiome = ambientC;

            double seasonOffset = (!isNether && !isEnd) ? TemperatureCompat.getSeasonAmbientOffset(level, rawBiomeTemp) : 0.0;
            data.dbgSeason = seasonOffset;

            double timeOffset = 0.0;
            if (!isNether && !isEnd && level.dimensionType().hasSkyLight()) {
                double sunWave = Math.sin(((level.getDayTime() % 24000L) / 24000.0) * Math.PI * 2.0);
                if (sunWave > 0) {
                    double maxSun = (rawBiomeTemp >= 1.5 ? 7.0 : 4.0);
                    if (level.isRaining()) maxSun *= 0.25;
                    if (data.cachedHasShade) maxSun *= 0.35;
                    timeOffset = sunWave * maxSun;
                } else {
                    timeOffset = sunWave * (rawBiomeTemp >= 1.5 ? 11.0 : 6.0);
                }
            }
            data.dbgTime = timeOffset;

            double altOffset = 0.0;
            if (!isNether && !isEnd) {
                int y = pos.getY();
                if (y > 85) {
                    altOffset = -(y - 85) * 0.075;
                } else if (y < 52 && data.cachedShelter > 0.35) {
                    double caveDepth = Mth.clamp((52.0 - y) / 36.0, 0.0, 1.0);
                    double outside = ambientC + seasonOffset + timeOffset;
                    altOffset = ((y < -30 ? 20.5 : 15.0) - outside) * caveDepth * 0.72;
                }
            }
            data.dbgAltitude = altOffset;

            double outdoorAmbient = ambientC + seasonOffset + timeOffset + altOffset;
            double shelter = Mth.clamp(data.cachedShelter * TemperatureConfig.COMMON.shelterStrength.get(), 0.0, 0.85);
            double shelteredAmbient = Mth.lerp(shelter * 0.65, outdoorAmbient, 20.0);

            double wetnessEffect = 0.0;
            if (data.wetness > 0.01) {
                double wetScale = data.wetness * TemperatureConfig.COMMON.wetnessStrength.get();
                if (shelteredAmbient < 24.0) wetnessEffect = -8.5 * wetScale * (1.0 - shelter * 0.5);
                else if (shelteredAmbient > 29.0) wetnessEffect = -7.0 * wetScale;
            }
            data.dbgWetnessEffect = wetnessEffect;

            double activityOffset = (player.isSprinting() ? 2.2 : 0.0) + (player.swinging ? 1.0 : 0.0);
            activityOffset += Mth.clamp(getHeldWarmth(player.getMainHandItem()) + getHeldWarmth(player.getOffhandItem()) * 0.7, -2.5, 2.5);
            data.dbgActivity = activityOffset;

            double blockNet = (data.cachedBlockHeat - data.cachedBlockCold) * TemperatureConfig.COMMON.blockHeatStrength.get();

            double hazardOffset = 0.0, hazardSpeed = 1.0;
            if (player.isInLava()) { hazardOffset += 28.0; hazardSpeed = 11.0; }
            else if (player.isOnFire()) { hazardOffset += 16.0; hazardSpeed = 4.5; }
            if (player.isInPowderSnow) { hazardOffset -= 16.0; hazardSpeed = 3.5; }

            double perceivedAmbient = shelteredAmbient + wetnessEffect + activityOffset + blockNet + hazardOffset;
            data.dbgAmbient = perceivedAmbient;

            double armorStabilization = Mth.clamp(player.getArmorValue() * 0.007, 0.0, 0.14);
            double rawTarget;
            if (perceivedAmbient >= 16.0 && perceivedAmbient <= 27.0) {
                rawTarget = Mth.lerp((perceivedAmbient - 16.0) / 11.0, 36.65, 37.35);
            } else if (perceivedAmbient < 16.0) {
                rawTarget = 36.65 - Math.pow((16.0 - perceivedAmbient) / 4.2, 1.28);
            } else {
                rawTarget = 37.35 + Math.pow((perceivedAmbient - 27.0) / 5.4, 1.20);
            }
            double targetCore = Mth.lerp(armorStabilization, rawTarget, TemperatureState.NEUTRAL_C);

            if (data.foodBuffTicks > 0) {
                data.foodBuffTicks--;
                targetCore += data.foodBuffTemp;
            } else {
                data.foodBuffTemp = 0.0;
            }
            targetCore = Mth.clamp(targetCore, 27.5, 43.2);
            data.targetTemp = targetCore;

            double diff = targetCore - data.bodyTemp;
            double rate = (0.028 + Math.min(0.08, Math.abs(diff) * 0.014)) * (inWater && diff < 0 ? 1.85 : 1.0)
                    * hazardSpeed * TemperatureConfig.COMMON.tempChangeSpeedMultiplier.get();

            if (data.graceTicks > 0) {
                data.graceTicks--;
                if (hazardSpeed <= 1.1) rate *= 0.35;
            }

            double maxStep = rate * dt;
            double oldTemp = data.bodyTemp;
            data.bodyTemp = Math.abs(diff) <= maxStep ? targetCore : data.bodyTemp + Math.signum(diff) * maxStep;
            data.ratePerSec = (data.bodyTemp - oldTemp) / dt;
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
                            || s.getBlock() == Blocks.GLASS || s.getBlock() == Blocks.GLASS_PANE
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
            if (item == Items.TORCH || item == Items.LANTERN || item == Items.SOUL_LANTERN || item == Items.LAVA_BUCKET) return 1.5;
            if (item == Items.SNOWBALL || item == Items.ICE || item == Items.PACKED_ICE
                    || item == Items.BLUE_ICE || item == Items.POWDER_SNOW_BUCKET) return -1.5;
            String id = item.getDescriptionId();
            return (id.contains("lantern") || id.contains("torch")) ? 1.2 : 0.0;
        }
    }

    // ==================== 6. EFFECTS, FEEDBACK & FOODS ====================
    public static final class TemperatureEffects {
        public static final ResourceKey<DamageType> HYPOTHERMIA_DAMAGE =
                ResourceKey.create(Registries.DAMAGE_TYPE, ResourceLocation.fromNamespaceAndPath(MODID, "hypothermia"));
        public static final ResourceKey<DamageType> HYPERTHERMIA_DAMAGE =
                ResourceKey.create(Registries.DAMAGE_TYPE, ResourceLocation.fromNamespaceAndPath(MODID, "hyperthermia"));

        public static void applyEffects(ServerPlayer player, TemperatureData.PlayerTempData data) {
            if (!TemperatureConfig.COMMON.enablePunishments.get()) return;
            if (player.hasEffect(MobEffects.FIRE_RESISTANCE) && data.bodyTemp > 38.8) data.bodyTemp = 38.8;

            TemperatureState state = TemperatureState.fromCelsius(data.bodyTemp);
            ServerLevel level = player.serverLevel();

            if (TemperatureConfig.COMMON.enableParticles.get()) {
                if (data.bodyTemp < 35.0 && player.tickCount % 35 == 0) {
                    Vec3 look = player.getLookAngle();
                    level.sendParticles(ParticleTypes.CLOUD, player.getX() + look.x * 0.35,
                            player.getEyeY() - 0.12, player.getZ() + look.z * 0.35, 1, 0.04, 0.02, 0.04, 0.008);
                } else if (data.bodyTemp >= 39.2 && player.tickCount % 30 == 0) {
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

            if (state.ordinal() <= TemperatureState.FREEZING.ordinal()) player.causeFoodExhaustion(0.008f);
            if (state.ordinal() <= TemperatureState.HYPOTHERMIA.ordinal() && player.tickCount % 20 == 0) {
                player.addEffect(new MobEffectInstance(MobEffects.MOVEMENT_SLOWDOWN, 45, 0, true, false, true));
            }

            if (state.ordinal() >= TemperatureState.SWELTERING.ordinal()) {
                player.causeFoodExhaustion(0.006f);
                TemperatureCompat.applyHeatThirstExhaustion(player, 0.012f);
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
            boolean water = false;
            if (stack.is(Items.POTION)) {
                PotionContents contents = stack.get(DataComponents.POTION_CONTENTS);
                if (contents != null && contents.is(Potions.WATER)) water = true;
            }
            if (water || stack.is(TemperatureCalculator.COOLING_FOODS) || stack.is(Items.MELON_SLICE)) {
                data.foodBuffTemp = -0.45;
                data.foodBuffTicks = 400;
                return;
            }
            String id = stack.getItem().getDescriptionId();
            if (stack.is(TemperatureCalculator.WARMING_FOODS) || stack.is(Items.MUSHROOM_STEW)
                    || stack.is(Items.RABBIT_STEW) || stack.is(Items.BEETROOT_SOUP) || stack.is(Items.SUSPICIOUS_STEW)
                    || id.contains("soup") || id.contains("stew") || id.contains("tea") || id.contains("cocoa")) {
                data.foodBuffTemp = 0.45;
                data.foodBuffTicks = 400;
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
            if (player.tickCount % 10 == 0 || Math.abs(data.bodyTemp - data.lastSyncedTemp) >= 0.12) {
                TemperatureData.syncToClient(player, data);
            }
        }

        @SubscribeEvent
        public static void onPlayerLogin(PlayerEvent.PlayerLoggedInEvent event) {
            if (!(event.getEntity() instanceof ServerPlayer player)) return;
            TemperatureData.PlayerTempData data = TemperatureData.get(player);
            data.graceTicks = Math.max(data.graceTicks, TemperatureConfig.COMMON.gracePeriodSeconds.get() * 20);
            TemperatureData.syncToClient(player, data);
        }

        @SubscribeEvent
        public static void onPlayerRespawn(PlayerEvent.PlayerRespawnEvent event) {
            if (!(event.getEntity() instanceof ServerPlayer player)) return;
            TemperatureData.PlayerTempData data = TemperatureData.get(player);
            data.bodyTemp = TemperatureState.NEUTRAL_C;
            data.targetTemp = TemperatureState.NEUTRAL_C;
            data.wetness = 0.0;
            data.foodBuffTemp = 0.0;
            data.foodBuffTicks = 0;
            data.damageTimer = 0;
            data.lastAlertTier = 0;
            data.graceTicks = TemperatureConfig.COMMON.gracePeriodSeconds.get() * 20;
            TemperatureData.syncToClient(player, data);
        }

        @SubscribeEvent
        public static void onPlayerWakeUp(PlayerWakeUpEvent event) {
            if (!(event.getEntity() instanceof ServerPlayer player)) return;
            if (event.wakeImmediately() || event.updateLevel()) {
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
                                        + "Shelter: %.0f%% | Wetness: %.0f%% (%+.1f) | BlockHeat: +%.1f/-%.1f | Activity: %+.1f | Grace: %ds",
                                data.bodyTemp, data.targetTemp, data.ratePerSec, data.dbgAmbient, data.dbgBiome,
                                data.dbgSeason, data.dbgTime, data.dbgAltitude, data.cachedShelter * 100.0,
                                data.wetness * 100.0, data.dbgWetnessEffect, data.cachedBlockHeat, data.cachedBlockCold,
                                data.dbgActivity, data.graceTicks / 20)), false);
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
                        data.damageTimer = 0;
                        TemperatureData.syncToClient(player, data);
                        ctx.getSource().sendSuccess(() -> Component.literal("Reset body temperature to 37.0°C"), true);
                        return 1;
                    })));
        }
    }
}
