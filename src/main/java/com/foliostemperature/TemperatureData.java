package com.foliostemperature;

import com.foliostemperature.FoliosTemperature.ShelterKind;
import com.foliostemperature.FoliosTemperature.TemperatureConfig;
import com.foliostemperature.FoliosTemperature.TemperatureState;
import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffects;
import net.neoforged.neoforge.attachment.AttachmentType;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;
import net.neoforged.neoforge.registries.DeferredRegister;
import net.neoforged.neoforge.registries.NeoForgeRegistries;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

public final class TemperatureData {
    public static final DeferredRegister<AttachmentType<?>> ATTACHMENT_TYPES =
            DeferredRegister.create(NeoForgeRegistries.ATTACHMENT_TYPES, FoliosTemperature.MODID);

    /** Survives .copyOnDeath() Codec serialization reliably. */
    public static final Map<UUID, Integer> PENDING_DEATH_TIPS = new ConcurrentHashMap<>();

    public static final Supplier<AttachmentType<PlayerTempData>> PLAYER_TEMP =
            ATTACHMENT_TYPES.register("player_temp",
                    () -> AttachmentType.builder(PlayerTempData::new)
                            .serialize(PlayerTempData.CODEC)
                            .copyOnDeath()
                            .build());

    private TemperatureData() {}

    public static PlayerTempData get(ServerPlayer player) {
        return player.getData(PLAYER_TEMP);
    }

    public static void syncToClient(ServerPlayer player, PlayerTempData data) {
        syncToClient(player, data, TemperatureConfig.COMMON.enableMod.get());
    }

    public static void syncDisabled(ServerPlayer player, PlayerTempData data) {
        syncToClient(player, data, false);
    }

    private static void syncToClient(ServerPlayer player, PlayerTempData data, boolean enabled) {
        data.lastSyncTick = player.tickCount;
        data.lastSyncedTemp = data.bodyTemp;
        data.lastSyncedScenario = data.scenarioKey;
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
        data.lastSyncedMeal = data.mealTicks > 0;
        data.lastSyncedWarmingSuppressed = data.warmingSuppressesDrain;
        data.lastSyncedEnabled = enabled;

        int stuffyPct = Mth.clamp((int) Math.round(data.indoorHeatBuildup * 100.0), 0, 100);
        boolean fireRes = player.hasEffect(MobEffects.FIRE_RESISTANCE);
        boolean conduit = player.hasEffect(MobEffects.CONDUIT_POWER);
        double coldDrainFactor = data.acclimation < -0.2 ? (1.0 + data.acclimation * 0.25) : 1.0;

        PacketDistributor.sendToPlayer(player, new TempSyncPayload(
                enabled, data.bodyTemp, data.targetTemp, data.wetness, data.ratePerSec,
                Math.max(0, data.graceTicks), data.lastSyncedComfort, Math.max(0, data.comfortTicks),
                Math.max(1, data.comfortMaxTicks), Math.max(0, data.bedWarmthTicks),
                Math.max(0, data.mealTicks), data.lastSyncedFoodKind, Math.max(0, data.foodBuffTicks),
                Math.max(1, data.foodBuffMaxTicks), stuffyPct, data.envBadgeId, fireRes, conduit,
                data.scenarioKey == null ? "" : data.scenarioKey,
                data.effectHintKey == null ? "" : data.effectHintKey,
                data.acclimation, Math.max(0, data.shockTicks), data.shockSign,
                data.comfortStreakActive, Math.max(0, data.alcoholTicks), data.armorStatus,
                Math.max(0, data.freshAirTicks), data.cachedInRain, data.cachedInSnow,
                TemperatureCompat.isThirstActive(), TemperatureConfig.COMMON.enablePeriodicDamage.get(),
                data.cachedBurningNow, data.cachedInHotSpring, data.cachedInSwim,
                data.cachedHomeHearth, data.cachedHuddleActive, coldDrainFactor,
                data.warmingSuppressesDrain));
    }

    public static void sendWhisper(ServerPlayer player, String fullKey, int rgb, boolean priority, boolean easterEgg) {
        PacketDistributor.sendToPlayer(player, new TempWhisperPayload(fullKey, rgb, priority, easterEgg));
    }

    public static void registerPayloads(RegisterPayloadHandlersEvent event) {
        PayloadRegistrar r = event.registrar(FoliosTemperature.PROTOCOL_VERSION);
        r.playToClient(TempSyncPayload.TYPE, TempSyncPayload.STREAM_CODEC, TemperatureData::handleSync);
        r.playToClient(TempWhisperPayload.TYPE, TempWhisperPayload.STREAM_CODEC, TemperatureData::handleWhisper);
    }

    private static void handleSync(TempSyncPayload p, IPayloadContext ctx) {
        ctx.enqueueWork(() -> ClientCache.update(p));
    }

    private static void handleWhisper(TempWhisperPayload p, IPayloadContext ctx) {
        ctx.enqueueWork(() -> ClientCache.pushWhisper(p.langKey(), p.colorRgb(), p.priority(), p.easterEgg()));
    }

    // ==================== DFU-SAFE PERSISTENT RECORDS ====================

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
                Codec.DOUBLE.optionalFieldOf("recentAmbientAvg", 19.0).forGetter(SaveExt::recentAmbientAvg),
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

    public record SaveBio(
            int residualWarmthTicks, double roomThermalLag, int afterdropTicks,
            double smoothedOutdoorAmbient, boolean seenColdHint, boolean seenHeatHint,
            int heartyMealsToday
    ) {
        public static final Codec<SaveBio> CODEC = RecordCodecBuilder.create(i -> i.group(
                Codec.INT.optionalFieldOf("residualWarmthTicks", 0).forGetter(SaveBio::residualWarmthTicks),
                Codec.DOUBLE.optionalFieldOf("roomThermalLag", 0.0).forGetter(SaveBio::roomThermalLag),
                Codec.INT.optionalFieldOf("afterdropTicks", 0).forGetter(SaveBio::afterdropTicks),
                Codec.DOUBLE.optionalFieldOf("smoothedOutdoorAmbient", 19.0).forGetter(SaveBio::smoothedOutdoorAmbient),
                Codec.BOOL.optionalFieldOf("seenColdHint", false).forGetter(SaveBio::seenColdHint),
                Codec.BOOL.optionalFieldOf("seenHeatHint", false).forGetter(SaveBio::seenHeatHint),
                Codec.INT.optionalFieldOf("heartyMealsToday", 0).forGetter(SaveBio::heartyMealsToday)
        ).apply(i, SaveBio::new));
    }

    // ==================== PLAYER TEMPERATURE STATE ====================

    public static final class PlayerTempData {
        public static final Codec<PlayerTempData> CODEC = RecordCodecBuilder.create(i -> i.group(
                SaveCore.CODEC.optionalFieldOf("core",
                        new SaveCore(TemperatureState.NEUTRAL_C, 0.0, -1, false, 0, 0.0, 0, 500, 0, 0, 0, 500, 0))
                        .forGetter(PlayerTempData::toSaveCore),
                SaveExt.CODEC.optionalFieldOf("ext",
                        new SaveExt(0, 0.0, 0.0, 0.0, 19.0, 0, 0, 0, 0, false, false, 0, 0, false))
                        .forGetter(PlayerTempData::toSaveExt),
                SaveBio.CODEC.optionalFieldOf("bio",
                        new SaveBio(0, 0.0, 0, 19.0, false, false, 0))
                        .forGetter(PlayerTempData::toSaveBio)
        ).apply(i, PlayerTempData::new));

        // Persistent core state
        public double bodyTemp;
        public double targetTemp;
        public double wetness;
        public double ratePerSec;
        public double foodBuffTemp;
        public int graceTicks;
        public int foodBuffKind;
        public int foodBuffTicks;
        public int foodBuffMaxTicks = 500;
        public int spicyPhase2Ticks;
        public int comfortType;
        public int comfortTicks;
        public int comfortMaxTicks = 500;
        public int mealTicks;
        public boolean initialized;

        // Persistent extended / physiological state
        public int bedWarmthTicks;
        public double roomTempOffset;
        public double roomThermalLag;
        public double indoorHeatBuildup;
        public double acclimation;
        public double recentAmbientAvg = 19.0;
        public double smoothedOutdoorAmbient = 19.0;
        public boolean outdoorAmbientSeeded;
        public int comfortStreakTicks;
        public int alcoholTicks;
        public int shockTicks;
        public int shockSign;
        public int residualWarmthTicks;
        public int afterdropTicks;
        public int freshAirTicks;
        public boolean seenColdHint;
        public boolean seenHeatHint;
        public int heartyMealsToday;
        public long lastMealDay = -1L;
        public boolean hadColdStress;
        public boolean hadHeatStress;
        public int lastAlertTier;
        public int damageTimer;
        public boolean graceEndedAnnounced;

        // Runtime timers & flags
        public int suppressThirstDrinkTicks;
        public int lastRescanTick = -100;
        public int lastBfsTick = -100;
        public int lastArmorTick = -100;
        public int lastSyncTick = -100;
        public int postSwimTicks;
        public int postRainCoolTicks;
        public int warmingHandsTicks;
        public int shakeCount;
        public int shakeWindowTicks;
        public int loginTicks;
        public int globalWhisperCd;
        public int easterEggCd;
        public int lastSeasonBucket = 99;
        public double prevThirstVal = -1.0;
        public boolean comfortStreakActive;
        public boolean wasStuffy;
        public boolean corpseRunGrace;
        public boolean wasInWater;
        public boolean wasInHotSpring;
        public boolean wasOnFire;
        public boolean wasOnGround = true;
        public boolean wasCrouching;
        public boolean wasRaining;
        public boolean wasCreativeOrSpec;
        public boolean prevShivering;
        public boolean prevSweating;
        public boolean prevAnhidrotic;
        public boolean warmingSuppressesDrain;

        // Spatial / BFS Room caches
        public BlockPos lastScanPos;
        public BlockPos lastBfsPos;
        public ShelterKind shelterKind = ShelterKind.OPEN;
        public int cachedRoomVolume = 64;
        public double cachedShelter;
        public double cachedOpenSides = 1.0;
        public double cachedVentilation = 1.0;
        public double cachedHighVentRatio;
        public double cachedOpeningLeak;
        public double cachedGlassRoof;
        public double cachedGlassWallRatio;
        public double cachedInsulationFactor = 0.55;
        public double cachedThermalMass;
        public double cachedColdWallBleed;
        public double cachedFloorConduction;
        public double cachedWindbreakFactor;
        public boolean cachedHasShade;
        public boolean cachedHasRoof;
        public boolean cachedOpenDoor;
        public boolean cachedHasDoorOrGlass;
        public boolean cachedInRain;
        public boolean cachedInSnow;
        public boolean cachedChimneyFlue;
        public boolean cachedHomeHearth;
        public boolean cachedOnBisonFur;
        public boolean cachedBurningNow;
        public boolean cachedInHotSpring;
        public boolean cachedInSwim;
        public boolean cachedInWaterCauldron;
        public boolean cachedHuddleActive;
        public boolean cachedDripstoneCool;
        public boolean cachedWaterfallMist;
        public boolean cachedHasNetherPortal;
        public boolean cachedHasLitHeatSource;
        public int cachedNearbyPlayers;
        public int cachedNearbyPets;
        public int cachedNearbyLivestock;

        // Radiant & wattage caches (raw pre-saturation sums!)
        public double rawMildSum;
        public double rawDomesticSum;
        public double rawStrongSum;
        public double rawLavaSum;
        public double rawColdSum;
        public double roomTotalWatts;
        public double cachedCampfireProx;
        public double cachedSoulCampfireProx;
        public double cachedStoveProx;
        public double cachedLavaProx;
        public double cachedOpenFireProx;
        public double cachedMagmaProx;
        public double cachedFanHeat;
        public double cachedFanWind;
        public int cachedFanKind; // 0 none, 1 hot, 2 water-mist, 3 ice, 4 wind
        public boolean cachedFurnace;
        public boolean cachedBlastFurnace;
        public boolean cachedSmoker;
        public boolean cachedBrewing;
        public boolean cachedCandle;
        public boolean cachedTorch;
        public boolean cachedBlazeBurner;
        public boolean cachedSteamEngine;
        public boolean cachedHeatingCask;
        public boolean cachedIceCrate;
        public boolean cachedSkillet;
        public boolean cachedBedNearby;
        public int cachedCozyDecorCount;

        // Armor & enchantment snapshot (cached, not recomputed every tick!)
        public boolean armorDirty = true;
        public double armorColdBonus;
        public double armorMetalSunHeat;
        public double armorNetherShield;
        public double armorSunShade;
        public double armorWindBlock;
        public double armorWetRetention = 0.35; // 0 = sheds fast (bare/metal), 1 = holds water (wool/fur)
        public double armorMetalWetChill;
        public boolean hasCardboardArmor;
        public boolean hasInsulatedBoots;
        public boolean hasLeatherOrWoolBoots;
        public boolean hasFroststalkerHelmet;
        public boolean hasCrocodileChestplate;
        public boolean hasRoadrunnerBoots;
        public boolean hasTurtleHelmet;
        public double enchantHeatShield;
        public double enchantColdComfort;
        public int armorStatus; // 0 none, 1 cold-insul, 2 metal-sun, 3 nether-ward, 4 frost-gear, 5 heat-gear, 6 sun-shade, 7 soggy-cardboard

        // Scenario keys (short suffix IDs -> client prepends "foliostemperature.scenario.")
        public String scenarioKey = "mild_day";
        public String scenarioOverride = "";
        public int scenarioOverrideTicks;
        public String effectHintKey = "";
        public int envBadgeId;

        // Sync deduplication
        public double lastSyncedTemp = TemperatureState.NEUTRAL_C;
        public double lastSyncedAcclim;
        public String lastSyncedScenario = "";
        public String lastSyncedEffect = "";
        public int lastSyncedEnvBadge;
        public int lastSyncedComfort;
        public int lastSyncedFoodKind;
        public int lastSyncedShock;
        public int lastSyncedArmorStatus;
        public boolean lastSyncedFreshAir;
        public boolean lastSyncedAlcohol;
        public boolean lastSyncedRain;
        public boolean lastSyncedSnow;
        public boolean lastSyncedStreak;
        public boolean lastSyncedBurning;
        public boolean lastSyncedHotSpring;
        public boolean lastSyncedInSwim;
        public boolean lastSyncedHomeHearth;
        public boolean lastSyncedHuddle;
        public boolean lastSyncedMeal;
        public boolean lastSyncedWarmingSuppressed;
        public boolean lastSyncedEnabled = true;

        public final Map<String, Integer> flavorCooldowns = new HashMap<>();
        public final Deque<String> recentFlavors = new ArrayDeque<>();

        // Full telemetry snapshot for /temperature debug & /temperature explain
        public double dbgBiome;
        public double dbgSeason;
        public double dbgSolar;
        public double dbgAltitude;
        public double dbgFrostHollow;
        public double dbgWindKmh;
        public double dbgWindChillDelta;
        public double dbgHumidityPct = 50.0;
        public double dbgHeatIndexDelta;
        public double dbgRoomAir = 20.0;
        public double dbgRoomWattEffect;
        public double dbgStuffyHeat;
        public double dbgLeakPull;
        public double dbgFloorEffect;
        public double dbgWetnessEffect;
        public double dbgActivity;
        public double dbgRadiantMild;
        public double dbgRadiantDomestic;
        public double dbgRadiantStrong;
        public double dbgRadiantLava;
        public double dbgRadiantCold;
        public double dbgRadiantNet;
        public double dbgFanEffect;
        public double dbgArmorEffect;
        public double dbgEnchantEffect;
        public double dbgAcclimEffect;
        public double dbgAlcoholFeel;
        public double dbgHazardOffset;
        public double dbgAnimalWarmth;
        public double dbgPerceivedAmbient = 20.0;
        public double lastWindFactor;

        public PlayerTempData() {
            this.bodyTemp = TemperatureState.NEUTRAL_C;
            this.targetTemp = TemperatureState.NEUTRAL_C;
            this.graceTicks = -1;
            this.lastSyncedTemp = this.bodyTemp;
        }

        public PlayerTempData(SaveCore c, SaveExt e, SaveBio b) {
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
            this.roomTempOffset = Double.isFinite(e.roomTempOffset()) ? Mth.clamp(e.roomTempOffset(), -12.0, 24.0) : 0.0;
            this.indoorHeatBuildup = Double.isFinite(e.indoorHeatBuildup()) ? Mth.clamp(e.indoorHeatBuildup(), 0.0, 1.0) : 0.0;
            this.acclimation = Double.isFinite(e.acclimation()) ? Mth.clamp(e.acclimation(), -1.0, 1.0) : 0.0;
            this.recentAmbientAvg = Double.isFinite(e.recentAmbientAvg()) ? Mth.clamp(e.recentAmbientAvg(), -30.0, 60.0) : 19.0;
            this.comfortStreakTicks = Math.max(0, e.comfortStreakTicks());
            this.alcoholTicks = Math.max(0, e.alcoholTicks());
            this.shockTicks = Math.max(0, e.shockTicks());
            this.shockSign = Mth.clamp(e.shockSign(), -1, 1);
            this.hadColdStress = e.hadColdStress();
            this.hadHeatStress = e.hadHeatStress();
            this.lastAlertTier = Mth.clamp(e.lastAlertTier(), -1, 1);
            this.damageTimer = Math.max(0, e.damageTimer());
            this.graceEndedAnnounced = e.graceEndedAnnounced();

            this.residualWarmthTicks = Math.max(0, b.residualWarmthTicks());
            this.roomThermalLag = Double.isFinite(b.roomThermalLag()) ? Mth.clamp(b.roomThermalLag(), -4.0, 5.0) : 0.0;
            this.afterdropTicks = Math.max(0, b.afterdropTicks());
            this.smoothedOutdoorAmbient = Double.isFinite(b.smoothedOutdoorAmbient()) ? Mth.clamp(b.smoothedOutdoorAmbient(), -35.0, 65.0) : 19.0;
            this.outdoorAmbientSeeded = true;
            this.seenColdHint = b.seenColdHint();
            this.seenHeatHint = b.seenHeatHint();
            this.heartyMealsToday = Math.max(0, b.heartyMealsToday());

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

        private SaveBio toSaveBio() {
            return new SaveBio(residualWarmthTicks, roomThermalLag, afterdropTicks,
                    smoothedOutdoorAmbient, seenColdHint, seenHeatHint, heartyMealsToday);
        }

        public void setComfort(int type, int ticks) {
            this.comfortType = type;
            this.comfortTicks = Math.max(this.comfortTicks, ticks);
            this.comfortMaxTicks = Math.max(this.comfortMaxTicks, this.comfortTicks);
        }

        public void clearComfort() {
            this.comfortType = 0;
            this.comfortTicks = 0;
        }

        public void setFoodBuff(int kind, double tempDelta, int ticks) {
            this.foodBuffKind = kind;
            this.foodBuffTemp = tempDelta;
            this.foodBuffTicks = ticks;
            this.foodBuffMaxTicks = Math.max(1, ticks);
        }

        public void setScenarioMoment(String keySuffix, int ticks) {
            this.scenarioOverride = keySuffix;
            this.scenarioOverrideTicks = ticks;
            this.scenarioKey = keySuffix;
        }

        public void recordRecentFlavor(String key) {
            recentFlavors.remove(key);
            recentFlavors.addLast(key);
            while (recentFlavors.size() > 12) recentFlavors.removeFirst();
        }

        public void tickTimers() {
            loginTicks++;
            if (globalWhisperCd > 0) globalWhisperCd--;
            if (easterEggCd > 0) easterEggCd--;
            if (scenarioOverrideTicks > 0) scenarioOverrideTicks--;
            if (postSwimTicks > 0) postSwimTicks--;
            if (postRainCoolTicks > 0) postRainCoolTicks--;
            if (bedWarmthTicks > 0) bedWarmthTicks--;
            if (alcoholTicks > 0) alcoholTicks--;
            if (mealTicks > 0) mealTicks--;
            if (residualWarmthTicks > 0) residualWarmthTicks--;
            if (afterdropTicks > 0) afterdropTicks--;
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
            lastBfsPos = null;
            lastBfsTick = -100;
            roomTempOffset = 0.0;
            roomThermalLag = 0.0;
            indoorHeatBuildup = 0.0;
            outdoorAmbientSeeded = false;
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
            cachedBurningNow = false;
            cachedInHotSpring = false;
            cachedInSwim = false;
            cachedInWaterCauldron = false;
            cachedHuddleActive = false;
            cachedDripstoneCool = false;
            cachedWaterfallMist = false;
            cachedFanKind = 0;
            cachedFanHeat = 0.0;
            cachedFanWind = 0.0;
            cachedRoomVolume = 64;
            roomTotalWatts = 0.0;
            warmingSuppressesDrain = false;
        }

        public void resetVolatileOnDeath() {
            bodyTemp = TemperatureState.NEUTRAL_C;
            targetTemp = TemperatureState.NEUTRAL_C;
            ratePerSec = 0.0;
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
            residualWarmthTicks = 0;
            afterdropTicks = 0;
            alcoholTicks = 0;
            shockTicks = 0;
            shockSign = 0;
            freshAirTicks = 0;
            acclimation *= 0.25;
            prevShivering = false;
            prevSweating = false;
            prevAnhidrotic = false;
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
            scenarioKey = "mild_day";
            effectHintKey = "";
            envBadgeId = 0;
            armorDirty = true;
            clearSpatialRuntime();
            graceTicks = TemperatureConfig.COMMON.corpseRunGraceSeconds.get() * 20;
            corpseRunGrace = true;
        }
    }

    // ==================== PROTOCOL "8" PAYLOADS ====================

    public record TempSyncPayload(
            boolean modEnabled, double bodyTemp, double targetTemp, double wetness, double ratePerSec,
            int graceTicks, int comfortType, int comfortTicks, int comfortMaxTicks,
            int bedWarmthTicks, int mealTicks, int foodBuffKind, int foodBuffTicks, int foodBuffMaxTicks,
            int stuffyLevel, int envBadgeId, boolean fireResActive, boolean conduitActive,
            String scenarioKey, String effectHintKey,
            double acclimation, int shockTicks, int shockSign,
            boolean comfortStreakActive, int alcoholTicks, int armorStatus,
            int freshAirTicks, boolean inRain, boolean inSnow,
            boolean thirstLoaded, boolean periodicDamageEnabled,
            boolean burningNow, boolean inHotSpring, boolean inSwim,
            boolean homeHearth, boolean huddleActive, double coldDrainFactor,
            boolean warmingSuppressesDrain
    ) implements CustomPacketPayload {
        public static final Type<TempSyncPayload> TYPE =
                new Type<>(ResourceLocation.fromNamespaceAndPath(FoliosTemperature.MODID, "temp_sync"));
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
                    b.writeVarInt(p.mealTicks());
                    b.writeVarInt(p.foodBuffKind());
                    b.writeVarInt(p.foodBuffTicks());
                    b.writeVarInt(p.foodBuffMaxTicks());
                    b.writeVarInt(p.stuffyLevel());
                    b.writeVarInt(p.envBadgeId());
                    b.writeBoolean(p.fireResActive());
                    b.writeBoolean(p.conduitActive());
                    b.writeUtf(p.scenarioKey() == null ? "" : p.scenarioKey(), 64);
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
                    b.writeDouble(p.coldDrainFactor());
                    b.writeBoolean(p.warmingSuppressesDrain());
                },
                b -> new TempSyncPayload(
                        b.readBoolean(), b.readDouble(), b.readDouble(), b.readDouble(), b.readDouble(),
                        b.readVarInt(), b.readVarInt(), b.readVarInt(), b.readVarInt(),
                        b.readVarInt(), b.readVarInt(), b.readVarInt(), b.readVarInt(), b.readVarInt(),
                        b.readVarInt(), b.readVarInt(), b.readBoolean(), b.readBoolean(),
                        b.readUtf(64), b.readUtf(64),
                        b.readDouble(), b.readVarInt(), b.readVarInt(),
                        b.readBoolean(), b.readVarInt(), b.readVarInt(),
                        b.readVarInt(), b.readBoolean(), b.readBoolean(),
                        b.readBoolean(), b.readBoolean(),
                        b.readBoolean(), b.readBoolean(), b.readBoolean(),
                        b.readBoolean(), b.readBoolean(), b.readDouble(),
                        b.readBoolean())
        );
        @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
    }

    public record TempWhisperPayload(String langKey, int colorRgb, boolean priority, boolean easterEgg) implements CustomPacketPayload {
        public static final Type<TempWhisperPayload> TYPE =
                new Type<>(ResourceLocation.fromNamespaceAndPath(FoliosTemperature.MODID, "temp_whisper"));
        public static final StreamCodec<FriendlyByteBuf, TempWhisperPayload> STREAM_CODEC = StreamCodec.of(
                (b, p) -> {
                    b.writeUtf(p.langKey(), 96);
                    b.writeInt(p.colorRgb());
                    b.writeBoolean(p.priority());
                    b.writeBoolean(p.easterEgg());
                },
                b -> new TempWhisperPayload(b.readUtf(96), b.readInt(), b.readBoolean(), b.readBoolean())
        );
        @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
    }

    // ==================== CLIENT CACHE ====================

    public static final class ClientCache {
        public static volatile boolean serverModEnabled = true;
        public static volatile double serverBodyTemp = TemperatureState.NEUTRAL_C;
        public static volatile double serverTargetTemp = TemperatureState.NEUTRAL_C;
        public static volatile double wetness;
        public static volatile double ratePerSec;
        public static volatile int graceTicks;
        public static volatile int comfortType;
        public static volatile int comfortTicks;
        public static volatile int comfortMaxTicks = 500;
        public static volatile int bedWarmthTicks;
        public static volatile int mealTicks;
        public static volatile int foodBuffKind;
        public static volatile int foodBuffTicks;
        public static volatile int foodBuffMaxTicks = 500;
        public static volatile int stuffyLevel;
        public static volatile int envBadgeId;
        public static volatile boolean fireResActive;
        public static volatile boolean conduitActive;
        public static volatile String scenarioKey = "";
        public static volatile String effectHintKey = "";
        public static volatile double acclimation;
        public static volatile int shockTicks;
        public static volatile int shockSign;
        public static volatile boolean comfortStreakActive;
        public static volatile int alcoholTicks;
        public static volatile int armorStatus;
        public static volatile int freshAirTicks;
        public static volatile boolean inRain;
        public static volatile boolean inSnow;
        public static volatile boolean thirstLoaded;
        public static volatile boolean periodicDamageEnabled = true;
        public static volatile boolean burningNow;
        public static volatile boolean inHotSpring;
        public static volatile boolean inSwim;
        public static volatile boolean homeHearth;
        public static volatile boolean huddleActive;
        public static volatile double coldDrainFactor = 1.0;
        public static volatile boolean warmingSuppressesDrain;

        public static volatile String whisperKey = "";
        public static volatile int whisperColorRgb = 0xD2DCE8;
        public static volatile long whisperSeq;
        public static volatile boolean whisperPriority;
        public static volatile boolean whisperEasterEgg;
        public static volatile long lastUpdateNanos;
        public static volatile boolean received;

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
            mealTicks = p.mealTicks();
            foodBuffKind = p.foodBuffKind();
            foodBuffTicks = p.foodBuffTicks();
            foodBuffMaxTicks = Math.max(1, p.foodBuffMaxTicks());
            stuffyLevel = p.stuffyLevel();
            envBadgeId = p.envBadgeId();
            fireResActive = p.fireResActive();
            conduitActive = p.conduitActive();
            scenarioKey = p.scenarioKey() == null ? "" : p.scenarioKey();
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
            coldDrainFactor = p.coldDrainFactor();
            warmingSuppressesDrain = p.warmingSuppressesDrain();
            lastUpdateNanos = System.nanoTime();
            received = true;
        }

        public static void pushWhisper(String key, int rgb, boolean priority, boolean easterEgg) {
            whisperKey = key == null ? "" : key;
            whisperColorRgb = rgb;
            whisperPriority = priority;
            whisperEasterEgg = easterEgg;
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
            mealTicks = 0;
            foodBuffKind = 0;
            foodBuffTicks = 0;
            foodBuffMaxTicks = 500;
            stuffyLevel = 0;
            envBadgeId = 0;
            fireResActive = false;
            conduitActive = false;
            scenarioKey = "";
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
            coldDrainFactor = 1.0;
            warmingSuppressesDrain = false;
            whisperKey = "";
            whisperColorRgb = 0xD2DCE8;
            whisperSeq = 0L;
            whisperPriority = false;
            whisperEasterEgg = false;
            lastUpdateNanos = 0L;
            received = false;
        }
    }
}
