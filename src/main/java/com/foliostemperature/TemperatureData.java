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
    // Cause flag bitmask (authoritative server truth synced for HUD icons, avatar & tooltip)
    public static final int CF_WET_CHILL       = 1 << 0;
    public static final int CF_WIND_CHILL      = 1 << 1;
    public static final int CF_SUN_ARMOR       = 1 << 2;
    public static final int CF_DEEP_DIVE       = 1 << 3;
    public static final int CF_AQUIFER         = 1 << 4;
    public static final int CF_HYDRO_VENT      = 1 << 5;
    public static final int CF_SAUNA           = 1 << 6;
    public static final int CF_DIVING_HELMET   = 1 << 7;
    public static final int CF_DIVING_INSUL    = 1 << 8;
    public static final int CF_SOUL_COOL       = 1 << 9;
    public static final int CF_STIFF_FINGERS   = 1 << 10;
    public static final int CF_HEARTH_WARMTH   = 1 << 11;
    public static final int CF_HOT_MEAL_FRESH  = 1 << 12;
    public static final int CF_SHIVERING       = 1 << 13;
    public static final int CF_SHIVER_SUPPR    = 1 << 14;
    public static final int CF_SWEATING        = 1 << 15;
    public static final int CF_AFTERDROP       = 1 << 16;
    public static final int CF_SPA             = 1 << 17;
    public static final int CF_ALCOHOL_TIPS    = 1 << 18;
    public static final int CF_LOW_HEAL        = 1 << 19;

    // Compact live cause IDs for ChatScreen hover breakdown (2 bytes total)
    public static final byte CAUSE_NONE          = 0;
    public static final byte CAUSE_SUN           = 1;
    public static final byte CAUSE_CAMPFIRE      = 2;
    public static final byte CAUSE_FURNACE_STOVE = 3;
    public static final byte CAUSE_LAVA          = 4;
    public static final byte CAUSE_TORCH_LIGHT   = 5;
    public static final byte CAUSE_SHELTER       = 6;
    public static final byte CAUSE_WARM_GEAR     = 7;
    public static final byte CAUSE_WARM_DRINK    = 8;
    public static final byte CAUSE_ACTIVITY      = 9;
    public static final byte CAUSE_BATH_SAUNA    = 10;
    public static final byte CAUSE_FAN_HEAT      = 11;
    public static final byte CAUSE_ANIMALS       = 12;
    public static final byte CAUSE_FLOOR_WARM    = 13;
    public static final byte CAUSE_FIRE_HAZARD   = 14;

    public static final byte CAUSE_WIND          = 20;
    public static final byte CAUSE_WET_EVAP      = 21;
    public static final byte CAUSE_COLD_WATER    = 22;
    public static final byte CAUSE_SHADE         = 23;
    public static final byte CAUSE_ICE           = 24;
    public static final byte CAUSE_SOUL_FIRE     = 25;
    public static final byte CAUSE_NIGHT_AIR     = 26;
    public static final byte CAUSE_ALTITUDE      = 27;
    public static final byte CAUSE_COOL_DRINK    = 28;
    public static final byte CAUSE_FAN_COOL      = 29;
    public static final byte CAUSE_FLOOR_COLD    = 30;
    public static final byte CAUSE_NETHER_WARD   = 31;
    public static final byte CAUSE_SNOW_HAZARD   = 32;
    public static final byte CAUSE_SPICY_SWEAT   = 33;
    public static final byte CAUSE_CAVE_COOL     = 34;

    public static final DeferredRegister<AttachmentType<?>> ATTACHMENT_TYPES =
            DeferredRegister.create(NeoForgeRegistries.ATTACHMENT_TYPES, FoliosTemperature.MODID);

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
        data.lastSyncedCore = data.coreTemp;
        data.lastSyncedSkin = data.skinTemp;
        data.lastSyncedScenario = data.scenarioKey;
        data.lastSyncedEffect = data.effectHintKey;
        data.lastSyncedAcclim = data.acclimation;
        data.lastSyncedShock = data.shockTicks > 0 ? data.shockSign : 0;
        data.lastSyncedArmorStatus = data.armorStatus;
        data.lastSyncedAlcohol = data.alcoholTicks > 0;
        data.lastSyncedRain = data.cachedInRain;
        data.lastSyncedSnow = data.cachedInSnow;
        data.lastSyncedBurning = data.cachedBurningNow;
        data.lastSyncedHotSpring = data.cachedInHotSpring;
        data.lastSyncedInSwim = data.cachedInSwim;
        data.lastSyncedMeal = data.mealTicks > 0;
        data.lastSyncedWarmFood = data.warmFoodTicks > 0;
        data.lastSyncedCoolFood = data.coolFoodTicks > 0;
        data.lastSyncedSpicyPhase = data.spicyTicks > 0 ? data.spicyPhase : 0;
        data.lastSyncedSuppressColdDrain = data.suppressColdDrain;
        data.lastSyncedEnabled = enabled;
        data.lastSyncedCauseFlags = data.causeFlags;
        data.lastSyncedWaterDepth = data.waterDepth;
        data.lastSyncedEscalation = data.escalationStage;
        data.lastSyncedTopWarm = data.topWarmCause;
        data.lastSyncedTopCool = data.topCoolCause;

        int stuffyPct = Mth.clamp((int) Math.round(data.indoorHeatBuildup * 100.0), 0, 100);
        boolean fireRes = player.hasEffect(MobEffects.FIRE_RESISTANCE);
        boolean conduit = player.hasEffect(MobEffects.CONDUIT_POWER);
        double coldDrainFactor = data.acclimation < -0.2 ? (1.0 + data.acclimation * 0.25) : 1.0;

        PacketDistributor.sendToPlayer(player, new TempSyncPayload(
                enabled, data.coreTemp, data.skinTemp, data.targetTemp, data.externalWetness,
                data.waterTempC, data.ratePerSec,
                Math.max(0, data.graceTicks),
                Math.max(0, data.bedWarmthTicks), Math.max(1, data.bedWarmthMaxTicks),
                Math.max(0, data.mealTicks), Math.max(1, data.mealMaxTicks),
                Math.max(0, data.warmFoodTicks), Math.max(1, data.warmFoodMaxTicks),
                Math.max(0, data.coolFoodTicks), Math.max(1, data.coolFoodMaxTicks),
                data.lastSyncedSpicyPhase, Math.max(0, data.spicyTicks), Math.max(1, data.spicyMaxTicks),
                Math.max(0, data.alcoholTicks), Math.max(1, data.alcoholMaxTicks),
                stuffyPct, fireRes, conduit,
                data.scenarioKey == null ? "" : data.scenarioKey,
                data.effectHintKey == null ? "" : data.effectHintKey,
                data.acclimation, Math.max(0, data.shockTicks), data.shockSign,
                data.armorStatus, data.cachedInRain, data.cachedInSnow,
                TemperatureCompat.isThirstActive(), TemperatureConfig.COMMON.enablePeriodicDamage.get(),
                data.cachedBurningNow, data.cachedInHotSpring, data.cachedInSwim,
                coldDrainFactor, data.suppressColdDrain,
                data.causeFlags, Math.max(0, data.waterDepth), data.escalationStage,
                data.topWarmCause, data.topCoolCause));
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

    // ==================== BACKWARD-SAFE DFU CODECS ====================

    public record SaveCore(
            double coreTemp, double skinTemp, double externalWetness, int graceTicks, boolean initialized,
            double warmFoodTemp, int warmFoodTicks, int warmFoodMaxTicks,
            double coolFoodTemp, int coolFoodTicks, int coolFoodMaxTicks,
            int spicyPhase, int spicyTicks, int spicyMaxTicks, int mealTicks
    ) {
        public static final Codec<SaveCore> CODEC = RecordCodecBuilder.create(i -> i.group(
                // Keeps "bodyTemp" and "wetness" keys so existing worlds migrate cleanly without reset!
                Codec.DOUBLE.optionalFieldOf("bodyTemp", TemperatureState.NEUTRAL_C).forGetter(SaveCore::coreTemp),
                Codec.DOUBLE.optionalFieldOf("skinTemp", TemperatureState.NEUTRAL_SKIN_C).forGetter(SaveCore::skinTemp),
                Codec.DOUBLE.optionalFieldOf("wetness", 0.0).forGetter(SaveCore::externalWetness),
                Codec.INT.optionalFieldOf("graceTicks", -1).forGetter(SaveCore::graceTicks),
                Codec.BOOL.optionalFieldOf("initialized", false).forGetter(SaveCore::initialized),
                Codec.DOUBLE.optionalFieldOf("warmFoodTemp", 0.0).forGetter(SaveCore::warmFoodTemp),
                Codec.INT.optionalFieldOf("warmFoodTicks", 0).forGetter(SaveCore::warmFoodTicks),
                Codec.INT.optionalFieldOf("warmFoodMaxTicks", 900).forGetter(SaveCore::warmFoodMaxTicks),
                Codec.DOUBLE.optionalFieldOf("coolFoodTemp", 0.0).forGetter(SaveCore::coolFoodTemp),
                Codec.INT.optionalFieldOf("coolFoodTicks", 0).forGetter(SaveCore::coolFoodTicks),
                Codec.INT.optionalFieldOf("coolFoodMaxTicks", 900).forGetter(SaveCore::coolFoodMaxTicks),
                Codec.INT.optionalFieldOf("spicyPhase", 0).forGetter(SaveCore::spicyPhase),
                Codec.INT.optionalFieldOf("spicyTicks", 0).forGetter(SaveCore::spicyTicks),
                Codec.INT.optionalFieldOf("spicyMaxTicks", 560).forGetter(SaveCore::spicyMaxTicks),
                Codec.INT.optionalFieldOf("mealTicks", 0).forGetter(SaveCore::mealTicks)
        ).apply(i, SaveCore::new));
    }

    public record SaveExt(
            int bedWarmthTicks, int bedWarmthMaxTicks, double roomTempOffset, double indoorHeatBuildup,
            double acclimation, double recentAmbientAvg, int alcoholTicks, int alcoholMaxTicks,
            int shockTicks, int shockSign, boolean hadColdStress, boolean hadHeatStress,
            int lastAlertTier, int damageTimer, boolean graceEndedAnnounced
    ) {
        public static final Codec<SaveExt> CODEC = RecordCodecBuilder.create(i -> i.group(
                Codec.INT.optionalFieldOf("bedWarmthTicks", 0).forGetter(SaveExt::bedWarmthTicks),
                Codec.INT.optionalFieldOf("bedWarmthMaxTicks", 700).forGetter(SaveExt::bedWarmthMaxTicks),
                Codec.DOUBLE.optionalFieldOf("roomTempOffset", 0.0).forGetter(SaveExt::roomTempOffset),
                Codec.DOUBLE.optionalFieldOf("indoorHeatBuildup", 0.0).forGetter(SaveExt::indoorHeatBuildup),
                Codec.DOUBLE.optionalFieldOf("acclimation", 0.0).forGetter(SaveExt::acclimation),
                Codec.DOUBLE.optionalFieldOf("recentAmbientAvg", 19.0).forGetter(SaveExt::recentAmbientAvg),
                Codec.INT.optionalFieldOf("alcoholTicks", 0).forGetter(SaveExt::alcoholTicks),
                Codec.INT.optionalFieldOf("alcoholMaxTicks", 600).forGetter(SaveExt::alcoholMaxTicks),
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
            double roomThermalLag, int afterdropTicks, double smoothedOutdoorAmbient,
            boolean seenColdHint, boolean seenHeatHint, boolean seenDeepDiveHint,
            boolean seenStuffyHint, boolean seenNetherHint,
            int heartyMealsToday, long lastMealDay, int freshCookTicks
    ) {
        public static final Codec<SaveBio> CODEC = RecordCodecBuilder.create(i -> i.group(
                Codec.DOUBLE.optionalFieldOf("roomThermalLag", 0.0).forGetter(SaveBio::roomThermalLag),
                Codec.INT.optionalFieldOf("afterdropTicks", 0).forGetter(SaveBio::afterdropTicks),
                Codec.DOUBLE.optionalFieldOf("smoothedOutdoorAmbient", 19.0).forGetter(SaveBio::smoothedOutdoorAmbient),
                Codec.BOOL.optionalFieldOf("seenColdHint", false).forGetter(SaveBio::seenColdHint),
                Codec.BOOL.optionalFieldOf("seenHeatHint", false).forGetter(SaveBio::seenHeatHint),
                Codec.BOOL.optionalFieldOf("seenDeepDiveHint", false).forGetter(SaveBio::seenDeepDiveHint),
                Codec.BOOL.optionalFieldOf("seenStuffyHint", false).forGetter(SaveBio::seenStuffyHint),
                Codec.BOOL.optionalFieldOf("seenNetherHint", false).forGetter(SaveBio::seenNetherHint),
                Codec.INT.optionalFieldOf("heartyMealsToday", 0).forGetter(SaveBio::heartyMealsToday),
                Codec.LONG.optionalFieldOf("lastMealDay", -1L).forGetter(SaveBio::lastMealDay),
                Codec.INT.optionalFieldOf("freshCookTicks", 0).forGetter(SaveBio::freshCookTicks)
        ).apply(i, SaveBio::new));
    }

    /** Penalty build-up timers, so relogging does not reset them. */
    public record SaveRamp(int coldStressTicks, int heatStressTicks, int coldEscalationTicks, int heatEscalationTicks) {
        public static final Codec<SaveRamp> CODEC = RecordCodecBuilder.create(i -> i.group(
                Codec.INT.optionalFieldOf("coldStressTicks", 0).forGetter(SaveRamp::coldStressTicks),
                Codec.INT.optionalFieldOf("heatStressTicks", 0).forGetter(SaveRamp::heatStressTicks),
                Codec.INT.optionalFieldOf("coldEscalationTicks", 0).forGetter(SaveRamp::coldEscalationTicks),
                Codec.INT.optionalFieldOf("heatEscalationTicks", 0).forGetter(SaveRamp::heatEscalationTicks)
        ).apply(i, SaveRamp::new));
    }

    // ==================== PLAYER TEMPERATURE STATE ====================

    public static final class PlayerTempData {
        public static final Codec<PlayerTempData> CODEC = RecordCodecBuilder.create(i -> i.group(
                SaveCore.CODEC.optionalFieldOf("core",
                        new SaveCore(TemperatureState.NEUTRAL_C, TemperatureState.NEUTRAL_SKIN_C, 0.0, -1, false,
                                0.0, 0, 900, 0.0, 0, 900, 0, 0, 560, 0))
                        .forGetter(PlayerTempData::toSaveCore),
                SaveExt.CODEC.optionalFieldOf("ext",
                        new SaveExt(0, 700, 0.0, 0.0, 0.0, 19.0, 0, 600, 0, 0, false, false, 0, 0, false))
                        .forGetter(PlayerTempData::toSaveExt),
                SaveBio.CODEC.optionalFieldOf("bio",
                        new SaveBio(0.0, 0, 19.0, false, false, false, false, false, 0, -1L, 0))
                        .forGetter(PlayerTempData::toSaveBio),
                SaveRamp.CODEC.optionalFieldOf("ramp", new SaveRamp(0, 0, 0, 0))
                        .forGetter(PlayerTempData::toSaveRamp)
        ).apply(i, PlayerTempData::new));

        // 2-Node Persistent Bioheat State
        public double coreTemp;
        public double skinTemp;
        public double targetTemp;
        public double externalWetness;
        public double ratePerSec;
        public int graceTicks;
        public boolean initialized;

        // Independent Food & Drink Polarity + TRPV1 Spicy Phases
        public double warmFoodTemp;
        public int warmFoodTicks;
        public int warmFoodMaxTicks = 900;
        public double coolFoodTemp;
        public int coolFoodTicks;
        public int coolFoodMaxTicks = 900;
        public int spicyPhase; // 0 none, 1 warm flush, 2 gustatory sweat
        public int spicyTicks;
        public int spicyMaxTicks = 560;
        public int mealTicks;
        public int mealMaxTicks = 520;
        public boolean hotMealFresh;
        public int freshCookTicks;
        public ResourceLocation lastSmeltedFoodId;

        // Persistent Extended State
        public int bedWarmthTicks;
        public int bedWarmthMaxTicks = 700;
        public double roomTempOffset;
        public double roomThermalLag;
        public double indoorHeatBuildup;
        public double acclimation;
        public double recentAmbientAvg = 19.0;
        public double smoothedOutdoorAmbient = 19.0;
        public boolean outdoorAmbientSeeded;
        public int alcoholTicks;
        public int alcoholMaxTicks = 600;
        public int shockTicks;
        public int shockSign;
        public int afterdropTicks;
        public boolean seenColdHint;
        public boolean seenHeatHint;
        public boolean seenDeepDiveHint;
        public boolean seenStuffyHint;
        public boolean seenNetherHint;
        public int heartyMealsToday;
        public long lastMealDay = -1L;
        public boolean hadColdStress;
        public boolean hadHeatStress;
        public int lastAlertTier;
        public int damageTimer;
        public boolean graceEndedAnnounced;

        // Runtime Timers & Flags
        public int suppressThirstDrinkTicks;
        public int lastRescanTick = -100;
        public int lastBfsTick = -100;
        public int lastArmorTick = -100;
        public int lastSyncTick = -100;
        public long prevDayTime = -1L;
        public BlockPos lastSleepPos;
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
        public int coldEscalationTicks;
        public int heatEscalationTicks;
        public int escalationStage;
        public int adrenalineTicks; // strictly silent server-side!
        public int saunaTicks;
        public int hotSpringSoakTicks;
        public int managedFrostTicks;
        public int causeFlags;
        public byte topWarmCause;
        public byte topCoolCause;
        public boolean hearthWarmthActive;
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
        public boolean suppressColdDrain;
        public boolean suppressColdDebuffs; // like above, but alcohol does not count
        public int coldStressTicks;
        public int heatStressTicks;

        // Spatial / Ocean / Cave Caches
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
        public double cachedTintedGlassRoof;
        public double cachedGlassWallRatio;
        public double cachedInsulationFactor = 0.55;
        public double cachedThermalMass;
        public double cachedColdWallBleed;
        public double cachedFloorConduction;
        public double cachedWindbreakFactor;
        public int cachedWindDirIdx;
        public int cachedRoofHits;
        public int cachedLeafHits;
        public boolean cachedSunShadow;
        public boolean cachedHasShade;
        public boolean cachedHasRoof;
        public boolean cachedOpenDoor;
        public boolean cachedHasDoorOrGlass;
        public boolean cachedInRain;
        public boolean cachedInSnow;
        public boolean cachedChimneyFlue;
        public boolean cachedEnclosedForPool;
        public boolean cachedOnMetalFloor;
        public boolean cachedOnSunBakedFloor;
        public boolean cachedOnMagma;
        public boolean cachedPowderSnowCauldron;
        public boolean cachedWaterloggedFeet;
        public boolean cachedBurningNow;
        public boolean cachedInHotSpring;
        public boolean cachedInSwim;
        public boolean cachedInWaterCauldron;
        public boolean cachedDripstoneCool;
        public boolean cachedWaterfallMist;
        public boolean cachedHasNetherPortal;
        public boolean cachedHasLitHeatSource;
        public boolean cachedSauna;
        public boolean cachedWetSponge;
        public boolean cachedAmethystGeode;
        public int waterDepth;
        public double submersionFrac;
        public boolean aquiferWater;
        public double waterTempC = 20.0;
        public boolean waterTempSeeded;
        public double hydroVentProx;
        public int cachedSkyLight = 15;
        public int cachedSurfaceYDiff;
        public int cachedUndergroundZone;
        public int cachedNearbyPlayers;
        public double cachedNearbyPets;
        public int cachedNearbyLivestock;
        public int cachedNearbyVillagers;
        public double cachedMobHeat;
        public double cachedMobCool;
        public double cachedMobWind;

        // Radiant & Wattage Caches
        public double rawMildSum;
        public double rawLampSum;
        public double rawDomesticSum;
        public double rawStrongSum;
        public double rawLavaSum;
        public double rawLavaOccludedSum;
        public double rawColdSum;
        public double rawSoulColdSum;
        public double rawMildWatts;
        public double rawLampWatts;
        public double roomTotalWatts;
        public double cachedCampfireProx;
        public double cachedSoulProx;
        public double cachedStoveProx;
        public double cachedLavaProx;
        public double cachedOpenFireProx;
        public double cachedMagmaProx;
        public double cachedFanHeat;
        public double cachedFanWind;
        public int cachedFanKind;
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

        // Armor, Enchantment & Curios Snapshot
        public boolean armorDirty = true;
        public double curiosWarmCached;
        public double curiosSoulCoolCached;
        public double armorColdBonus;
        public double armorMetalSunHeat;
        public double armorNetherShield;
        public double armorSunShade;
        public double armorWindBlock;
        public double armorWetRetention = 0.35;
        public double armorMetalWetChill;
        public double divingInsulation;
        public double dyedSunAlbedo;
        public boolean hasCardboardArmor;
        public boolean hasInsulatedBoots;
        public boolean hasLeatherOrWoolBoots;
        public boolean hasFroststalkerHelmet;
        public boolean hasCrocodileChestplate;
        public boolean hasRoadrunnerBoots;
        public boolean hasDivingHelmet;
        public boolean hasDivingArmor;
        public int frostWalkerLvlCached;
        public int respirationLvlCached;
        public double enchantHeatShield;
        public int armorStatus;

        // Scenario Keys
        public String scenarioKey = "mild_day";
        public String scenarioOverride = "";
        public int scenarioOverrideTicks;
        public String effectHintKey = "";

        // Sync Deduplication
        public double lastSyncedCore = TemperatureState.NEUTRAL_C;
        public double lastSyncedSkin = TemperatureState.NEUTRAL_SKIN_C;
        public double lastSyncedAcclim;
        public String lastSyncedScenario = "";
        public String lastSyncedEffect = "";
        public int lastSyncedShock;
        public int lastSyncedArmorStatus;
        public boolean lastSyncedAlcohol;
        public boolean lastSyncedRain;
        public boolean lastSyncedSnow;
        public boolean lastSyncedBurning;
        public boolean lastSyncedHotSpring;
        public boolean lastSyncedInSwim;
        public boolean lastSyncedMeal;
        public boolean lastSyncedWarmFood;
        public boolean lastSyncedCoolFood;
        public int lastSyncedSpicyPhase;
        public boolean lastSyncedSuppressColdDrain;
        public boolean lastSyncedEnabled = true;
        public int lastSyncedCauseFlags;
        public int lastSyncedWaterDepth;
        public int lastSyncedEscalation;
        public byte lastSyncedTopWarm;
        public byte lastSyncedTopCool;

        public final Map<String, Integer> flavorCooldowns = new HashMap<>();
        public final Deque<String> recentFlavors = new ArrayDeque<>();

        // Debug Telemetry (/temperature debug & explain)
        public double dbgBiome;
        public double dbgSeason;
        public double dbgWeatherFront;
        public double dbgSolar;
        public double dbgAltitude;
        public double dbgUnderground;
        public double dbgFrostHollow;
        public double dbgWaterTemp = 20.0;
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
        public double dbgSoulCool;
        public double dbgRadiantNet;
        public double dbgFanEffect;
        public double dbgArmorEffect;
        public double dbgDyedAlbedo;
        public double dbgEnchantEffect;
        public double dbgAcclimEffect;
        public double dbgAlcoholFeel;
        public double dbgHazardOffset;
        public double dbgAnimalWarmth;
        public double dbgMobEffect;
        public double dbgPerceivedAmbient = 20.0;
        public double dbgConductance;
        public double lastWindFactor;

        public PlayerTempData() {
            this.coreTemp = TemperatureState.NEUTRAL_C;
            this.skinTemp = TemperatureState.NEUTRAL_SKIN_C;
            this.targetTemp = TemperatureState.NEUTRAL_C;
            this.graceTicks = -1;
            this.lastSyncedCore = this.coreTemp;
            this.lastSyncedSkin = this.skinTemp;
        }

        public PlayerTempData(SaveCore c, SaveExt e, SaveBio b, SaveRamp r) {
            this.coldStressTicks = Math.max(0, r.coldStressTicks());
            this.heatStressTicks = Math.max(0, r.heatStressTicks());
            this.coldEscalationTicks = Math.max(0, r.coldEscalationTicks());
            this.heatEscalationTicks = Math.max(0, r.heatEscalationTicks());
            this.coreTemp = Double.isFinite(c.coreTemp()) ? Mth.clamp(c.coreTemp(), 25.0, 45.0) : TemperatureState.NEUTRAL_C;
            this.skinTemp = Double.isFinite(c.skinTemp()) ? Mth.clamp(c.skinTemp(), 4.0, 44.5) : TemperatureState.NEUTRAL_SKIN_C;
            this.targetTemp = this.coreTemp;
            this.externalWetness = Double.isFinite(c.externalWetness()) ? Mth.clamp(c.externalWetness(), 0.0, 1.0) : 0.0;
            this.graceTicks = c.graceTicks();
            this.initialized = c.initialized();
            this.warmFoodTemp = Double.isFinite(c.warmFoodTemp()) ? c.warmFoodTemp() : 0.0;
            this.warmFoodTicks = Math.max(0, c.warmFoodTicks());
            this.warmFoodMaxTicks = Math.max(1, c.warmFoodMaxTicks());
            this.coolFoodTemp = Double.isFinite(c.coolFoodTemp()) ? c.coolFoodTemp() : 0.0;
            this.coolFoodTicks = Math.max(0, c.coolFoodTicks());
            this.coolFoodMaxTicks = Math.max(1, c.coolFoodMaxTicks());
            this.spicyPhase = Mth.clamp(c.spicyPhase(), 0, 2);
            this.spicyTicks = Math.max(0, c.spicyTicks());
            this.spicyMaxTicks = Math.max(1, c.spicyMaxTicks());
            this.mealTicks = Math.max(0, c.mealTicks());
            this.mealMaxTicks = Math.max(520, this.mealTicks);

            this.bedWarmthTicks = Math.max(0, e.bedWarmthTicks());
            this.bedWarmthMaxTicks = Math.max(1, e.bedWarmthMaxTicks());
            this.roomTempOffset = Double.isFinite(e.roomTempOffset()) ? Mth.clamp(e.roomTempOffset(), -12.0, 24.0) : 0.0;
            this.indoorHeatBuildup = Double.isFinite(e.indoorHeatBuildup()) ? Mth.clamp(e.indoorHeatBuildup(), 0.0, 1.0) : 0.0;
            this.acclimation = Double.isFinite(e.acclimation()) ? Mth.clamp(e.acclimation(), -1.0, 1.0) : 0.0;
            this.recentAmbientAvg = Double.isFinite(e.recentAmbientAvg()) ? Mth.clamp(e.recentAmbientAvg(), -30.0, 60.0) : 19.0;
            this.alcoholTicks = Math.max(0, e.alcoholTicks());
            this.alcoholMaxTicks = Math.max(1, e.alcoholMaxTicks());
            this.shockTicks = Math.max(0, e.shockTicks());
            this.shockSign = Mth.clamp(e.shockSign(), -1, 1);
            this.hadColdStress = e.hadColdStress();
            this.hadHeatStress = e.hadHeatStress();
            this.lastAlertTier = Mth.clamp(e.lastAlertTier(), -1, 1);
            this.damageTimer = Math.max(0, e.damageTimer());
            this.graceEndedAnnounced = e.graceEndedAnnounced();

            this.roomThermalLag = Double.isFinite(b.roomThermalLag()) ? Mth.clamp(b.roomThermalLag(), -4.0, 5.0) : 0.0;
            this.afterdropTicks = Math.max(0, b.afterdropTicks());
            this.smoothedOutdoorAmbient = Double.isFinite(b.smoothedOutdoorAmbient()) ? Mth.clamp(b.smoothedOutdoorAmbient(), -35.0, 65.0) : 19.0;
            this.outdoorAmbientSeeded = true;
            this.seenColdHint = b.seenColdHint();
            this.seenHeatHint = b.seenHeatHint();
            this.seenDeepDiveHint = b.seenDeepDiveHint();
            this.seenStuffyHint = b.seenStuffyHint();
            this.seenNetherHint = b.seenNetherHint();
            this.heartyMealsToday = Math.max(0, b.heartyMealsToday());
            this.lastMealDay = b.lastMealDay();
            this.freshCookTicks = Math.max(0, b.freshCookTicks());

            this.lastSyncedCore = this.coreTemp;
            this.lastSyncedSkin = this.skinTemp;
            this.wasStuffy = this.indoorHeatBuildup > 0.72;
        }

        private SaveRamp toSaveRamp() {
            return new SaveRamp(coldStressTicks, heatStressTicks, coldEscalationTicks, heatEscalationTicks);
        }

        private SaveCore toSaveCore() {
            return new SaveCore(coreTemp, skinTemp, externalWetness, graceTicks, initialized,
                    warmFoodTemp, warmFoodTicks, warmFoodMaxTicks,
                    coolFoodTemp, coolFoodTicks, coolFoodMaxTicks,
                    spicyPhase, spicyTicks, spicyMaxTicks, mealTicks);
        }

        private SaveExt toSaveExt() {
            return new SaveExt(bedWarmthTicks, bedWarmthMaxTicks, roomTempOffset, indoorHeatBuildup,
                    acclimation, recentAmbientAvg, alcoholTicks, alcoholMaxTicks,
                    shockTicks, shockSign, hadColdStress, hadHeatStress,
                    lastAlertTier, damageTimer, graceEndedAnnounced);
        }

        private SaveBio toSaveBio() {
            return new SaveBio(roomThermalLag, afterdropTicks, smoothedOutdoorAmbient,
                    seenColdHint, seenHeatHint, seenDeepDiveHint, seenStuffyHint, seenNetherHint,
                    heartyMealsToday, lastMealDay, freshCookTicks);
        }

        public void setWarmFood(double deltaC, int ticks) {
            if (this.warmFoodTicks > 80 && this.warmFoodTemp > deltaC) {
                this.warmFoodTicks = Math.max(this.warmFoodTicks, Math.min(this.warmFoodMaxTicks, this.warmFoodTicks + ticks / 3));
                return;
            }
            this.warmFoodTemp = deltaC;
            this.warmFoodTicks = ticks;
            this.warmFoodMaxTicks = Math.max(1, ticks);
        }

        public void setCoolFood(double deltaC, int ticks) {
            if (this.coolFoodTicks > 80 && this.coolFoodTemp < deltaC) {
                this.coolFoodTicks = Math.max(this.coolFoodTicks, Math.min(this.coolFoodMaxTicks, this.coolFoodTicks + ticks / 3));
                return;
            }
            this.coolFoodTemp = deltaC;
            this.coolFoodTicks = ticks;
            this.coolFoodMaxTicks = Math.max(1, ticks);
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
            if (mealTicks > 0) {
                mealTicks--;
                if (mealTicks == 0) hotMealFresh = false;
            }
            if (freshCookTicks > 0) {
                freshCookTicks--;
                if (freshCookTicks == 0) lastSmeltedFoodId = null;
            }
            if (afterdropTicks > 0) afterdropTicks--;
            if (adrenalineTicks > 0) adrenalineTicks--;
            if (shockTicks > 0) {
                shockTicks--;
                if (shockTicks == 0) shockSign = 0;
            }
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
            prevDayTime = -1L;
            roomTempOffset = 0.0;
            roomThermalLag = 0.0;
            indoorHeatBuildup = 0.0;
            outdoorAmbientSeeded = false;
            waterTempSeeded = false;
            wasInWater = false;
            wasInHotSpring = false;
            wasOnFire = false;
            wasStuffy = false;
            hearthWarmthActive = false;
            postSwimTicks = 0;
            warmingHandsTicks = 0;
            saunaTicks = 0;
            hotSpringSoakTicks = 0;
            shakeCount = 0;
            shakeWindowTicks = 0;
            cachedInRain = false;
            cachedInSnow = false;
            cachedChimneyFlue = false;
            cachedEnclosedForPool = false;
            cachedOnMetalFloor = false;
            cachedOnSunBakedFloor = false;
            cachedOnMagma = false;
            cachedPowderSnowCauldron = false;
            cachedWaterloggedFeet = false;
            cachedBurningNow = false;
            cachedInHotSpring = false;
            cachedInSwim = false;
            cachedInWaterCauldron = false;
            cachedDripstoneCool = false;
            cachedWaterfallMist = false;
            cachedSauna = false;
            cachedWetSponge = false;
            cachedAmethystGeode = false;
            cachedSunShadow = false;
            cachedRoofHits = 0;
            cachedLeafHits = 0;
            cachedTintedGlassRoof = 0.0;
            cachedFanKind = 0;
            cachedFanHeat = 0.0;
            cachedFanWind = 0.0;
            cachedRoomVolume = 64;
            roomTotalWatts = 0.0;
            rawMildWatts = 0.0;
            rawLampWatts = 0.0;
            waterDepth = 0;
            submersionFrac = 0.0;
            aquiferWater = false;
            hydroVentProx = 0.0;
            cachedSkyLight = 15;
            cachedSurfaceYDiff = 0;
            cachedUndergroundZone = 0;
            rawMildSum = 0.0;
            rawLampSum = 0.0;
            rawDomesticSum = 0.0;
            rawStrongSum = 0.0;
            rawLavaSum = 0.0;
            rawLavaOccludedSum = 0.0;
            rawColdSum = 0.0;
            rawSoulColdSum = 0.0;
            cachedCampfireProx = 0.0;
            cachedStoveProx = 0.0;
            cachedLavaProx = 0.0;
            cachedOpenFireProx = 0.0;
            cachedMagmaProx = 0.0;
            cachedSoulProx = 0.0;
            cachedFurnace = false;
            cachedBlastFurnace = false;
            cachedSmoker = false;
            cachedBrewing = false;
            cachedCandle = false;
            cachedTorch = false;
            cachedBlazeBurner = false;
            cachedSteamEngine = false;
            cachedHeatingCask = false;
            cachedIceCrate = false;
            cachedSkillet = false;
            cachedHasNetherPortal = false;
            cachedHasLitHeatSource = false;
            cachedMobHeat = 0.0;
            cachedMobCool = 0.0;
            cachedMobWind = 0.0;
            cachedNearbyVillagers = 0;
            cachedNearbyPets = 0.0;
            suppressColdDrain = false;
        }

        public void resetVolatileOnDeath() {
            coreTemp = TemperatureState.NEUTRAL_C;
            skinTemp = TemperatureState.NEUTRAL_SKIN_C;
            targetTemp = TemperatureState.NEUTRAL_C;
            ratePerSec = 0.0;
            externalWetness = 0.0;
            warmFoodTemp = 0.0;
            warmFoodTicks = 0;
            warmFoodMaxTicks = 900;
            coolFoodTemp = 0.0;
            coolFoodTicks = 0;
            coolFoodMaxTicks = 900;
            spicyPhase = 0;
            spicyTicks = 0;
            spicyMaxTicks = 560;
            mealTicks = 0;
            mealMaxTicks = 520;
            hotMealFresh = false;
            freshCookTicks = 0;
            lastSmeltedFoodId = null;
            bedWarmthTicks = 0;
            bedWarmthMaxTicks = 700;
            afterdropTicks = 0;
            alcoholTicks = 0;
            alcoholMaxTicks = 600;
            shockTicks = 0;
            shockSign = 0;
            coldEscalationTicks = 0;
            heatEscalationTicks = 0;
            coldStressTicks = 0;
            heatStressTicks = 0;
            escalationStage = 0;
            adrenalineTicks = 0;
            managedFrostTicks = 0;
            causeFlags = 0;
            topWarmCause = CAUSE_NONE;
            topCoolCause = CAUSE_NONE;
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
            lastSleepPos = null;
            lastRescanTick = -100;
            lastBfsTick = -100;
            lastArmorTick = -100;
            lastSyncTick = -100;
            armorDirty = true;
            clearSpatialRuntime();
            graceTicks = TemperatureConfig.COMMON.corpseRunGraceSeconds.get() * 20;
            corpseRunGrace = true;
        }
    }

    // ==================== PROTOCOL "10" PAYLOADS ====================

    public record TempSyncPayload(
            boolean modEnabled, double coreTemp, double skinTemp, double targetTemp,
            double externalWetness, double waterTempC, double ratePerSec,
            int graceTicks, int bedWarmthTicks, int bedWarmthMaxTicks,
            int mealTicks, int mealMaxTicks,
            int warmFoodTicks, int warmFoodMaxTicks,
            int coolFoodTicks, int coolFoodMaxTicks,
            int spicyPhase, int spicyTicks, int spicyMaxTicks,
            int alcoholTicks, int alcoholMaxTicks,
            int stuffyLevel, boolean fireResActive, boolean conduitActive,
            String scenarioKey, String effectHintKey,
            double acclimation, int shockTicks, int shockSign,
            int armorStatus, boolean inRain, boolean inSnow,
            boolean thirstLoaded, boolean periodicDamageEnabled,
            boolean burningNow, boolean inHotSpring, boolean inSwim,
            double coldDrainFactor, boolean suppressColdDrain,
            int causeFlags, int waterDepth, int escalationStage,
            byte topWarmCause, byte topCoolCause
    ) implements CustomPacketPayload {
        public static final Type<TempSyncPayload> TYPE =
                new Type<>(ResourceLocation.fromNamespaceAndPath(FoliosTemperature.MODID, "temp_sync"));
        public static final StreamCodec<FriendlyByteBuf, TempSyncPayload> STREAM_CODEC = StreamCodec.of(
                (b, p) -> {
                    b.writeBoolean(p.modEnabled());
                    b.writeDouble(p.coreTemp());
                    b.writeDouble(p.skinTemp());
                    b.writeDouble(p.targetTemp());
                    b.writeDouble(p.externalWetness());
                    b.writeDouble(p.waterTempC());
                    b.writeDouble(p.ratePerSec());
                    b.writeVarInt(p.graceTicks());
                    b.writeVarInt(p.bedWarmthTicks());
                    b.writeVarInt(p.bedWarmthMaxTicks());
                    b.writeVarInt(p.mealTicks());
                    b.writeVarInt(p.mealMaxTicks());
                    b.writeVarInt(p.warmFoodTicks());
                    b.writeVarInt(p.warmFoodMaxTicks());
                    b.writeVarInt(p.coolFoodTicks());
                    b.writeVarInt(p.coolFoodMaxTicks());
                    b.writeVarInt(p.spicyPhase());
                    b.writeVarInt(p.spicyTicks());
                    b.writeVarInt(p.spicyMaxTicks());
                    b.writeVarInt(p.alcoholTicks());
                    b.writeVarInt(p.alcoholMaxTicks());
                    b.writeVarInt(p.stuffyLevel());
                    b.writeBoolean(p.fireResActive());
                    b.writeBoolean(p.conduitActive());
                    b.writeUtf(p.scenarioKey() == null ? "" : p.scenarioKey(), 64);
                    b.writeUtf(p.effectHintKey() == null ? "" : p.effectHintKey(), 64);
                    b.writeDouble(p.acclimation());
                    b.writeVarInt(p.shockTicks());
                    b.writeVarInt(p.shockSign());
                    b.writeVarInt(p.armorStatus());
                    b.writeBoolean(p.inRain());
                    b.writeBoolean(p.inSnow());
                    b.writeBoolean(p.thirstLoaded());
                    b.writeBoolean(p.periodicDamageEnabled());
                    b.writeBoolean(p.burningNow());
                    b.writeBoolean(p.inHotSpring());
                    b.writeBoolean(p.inSwim());
                    b.writeDouble(p.coldDrainFactor());
                    b.writeBoolean(p.suppressColdDrain());
                    b.writeVarInt(p.causeFlags());
                    b.writeVarInt(p.waterDepth());
                    b.writeVarInt(p.escalationStage());
                    b.writeByte(p.topWarmCause());
                    b.writeByte(p.topCoolCause());
                },
                b -> new TempSyncPayload(
                        b.readBoolean(), b.readDouble(), b.readDouble(), b.readDouble(),
                        b.readDouble(), b.readDouble(), b.readDouble(),
                        b.readVarInt(), b.readVarInt(), b.readVarInt(),
                        b.readVarInt(), b.readVarInt(),
                        b.readVarInt(), b.readVarInt(),
                        b.readVarInt(), b.readVarInt(),
                        b.readVarInt(), b.readVarInt(), b.readVarInt(),
                        b.readVarInt(), b.readVarInt(),
                        b.readVarInt(), b.readBoolean(), b.readBoolean(),
                        b.readUtf(64), b.readUtf(64),
                        b.readDouble(), b.readVarInt(), b.readVarInt(),
                        b.readVarInt(), b.readBoolean(), b.readBoolean(),
                        b.readBoolean(), b.readBoolean(),
                        b.readBoolean(), b.readBoolean(), b.readBoolean(),
                        b.readDouble(), b.readBoolean(),
                        b.readVarInt(), b.readVarInt(), b.readVarInt(),
                        b.readByte(), b.readByte())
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
        public static volatile double serverCoreTemp = TemperatureState.NEUTRAL_C;
        public static volatile double serverSkinTemp = TemperatureState.NEUTRAL_SKIN_C;
        public static volatile double serverTargetTemp = TemperatureState.NEUTRAL_C;
        public static volatile double externalWetness;
        public static volatile double waterTempC = 20.0;
        public static volatile double ratePerSec;
        public static volatile int graceTicks;
        public static volatile int bedWarmthTicks;
        public static volatile int bedWarmthMaxTicks = 700;
        public static volatile int mealTicks;
        public static volatile int mealMaxTicks = 520;
        public static volatile int warmFoodTicks;
        public static volatile int warmFoodMaxTicks = 900;
        public static volatile int coolFoodTicks;
        public static volatile int coolFoodMaxTicks = 900;
        public static volatile int spicyPhase;
        public static volatile int spicyTicks;
        public static volatile int spicyMaxTicks = 560;
        public static volatile int alcoholTicks;
        public static volatile int alcoholMaxTicks = 600;
        public static volatile int stuffyLevel;
        public static volatile boolean fireResActive;
        public static volatile boolean conduitActive;
        public static volatile String scenarioKey = "";
        public static volatile String effectHintKey = "";
        public static volatile double acclimation;
        public static volatile int shockTicks;
        public static volatile int shockSign;
        public static volatile int armorStatus;
        public static volatile boolean inRain;
        public static volatile boolean inSnow;
        public static volatile boolean thirstLoaded;
        public static volatile boolean periodicDamageEnabled = true;
        public static volatile boolean burningNow;
        public static volatile boolean inHotSpring;
        public static volatile boolean inSwim;
        public static volatile double coldDrainFactor = 1.0;
        public static volatile boolean suppressColdDrain;
        public static volatile int causeFlags;
        public static volatile int waterDepth;
        public static volatile int escalationStage;
        public static volatile byte topWarmCause;
        public static volatile byte topCoolCause;

        public static volatile String whisperKey = "";
        public static volatile int whisperColorRgb = 0xD2DCE8;
        public static volatile long whisperSeq;
        public static volatile boolean whisperPriority;
        public static volatile boolean whisperEasterEgg;
        public static volatile long lastUpdateNanos;
        public static volatile boolean received;

        public static void update(TempSyncPayload p) {
            serverModEnabled = p.modEnabled();
            serverCoreTemp = p.coreTemp();
            serverSkinTemp = p.skinTemp();
            serverTargetTemp = p.targetTemp();
            externalWetness = p.externalWetness();
            waterTempC = p.waterTempC();
            ratePerSec = p.ratePerSec();
            graceTicks = p.graceTicks();
            bedWarmthTicks = p.bedWarmthTicks();
            bedWarmthMaxTicks = Math.max(1, p.bedWarmthMaxTicks());
            mealTicks = p.mealTicks();
            mealMaxTicks = Math.max(1, p.mealMaxTicks());
            warmFoodTicks = p.warmFoodTicks();
            warmFoodMaxTicks = Math.max(1, p.warmFoodMaxTicks());
            coolFoodTicks = p.coolFoodTicks();
            coolFoodMaxTicks = Math.max(1, p.coolFoodMaxTicks());
            spicyPhase = p.spicyPhase();
            spicyTicks = p.spicyTicks();
            spicyMaxTicks = Math.max(1, p.spicyMaxTicks());
            alcoholTicks = p.alcoholTicks();
            alcoholMaxTicks = Math.max(1, p.alcoholMaxTicks());
            stuffyLevel = p.stuffyLevel();
            fireResActive = p.fireResActive();
            conduitActive = p.conduitActive();
            scenarioKey = p.scenarioKey() == null ? "" : p.scenarioKey();
            effectHintKey = p.effectHintKey() == null ? "" : p.effectHintKey();
            acclimation = p.acclimation();
            shockTicks = p.shockTicks();
            shockSign = p.shockSign();
            armorStatus = p.armorStatus();
            inRain = p.inRain();
            inSnow = p.inSnow();
            thirstLoaded = p.thirstLoaded();
            periodicDamageEnabled = p.periodicDamageEnabled();
            burningNow = p.burningNow();
            inHotSpring = p.inHotSpring();
            inSwim = p.inSwim();
            coldDrainFactor = p.coldDrainFactor();
            suppressColdDrain = p.suppressColdDrain();
            causeFlags = p.causeFlags();
            waterDepth = p.waterDepth();
            escalationStage = p.escalationStage();
            topWarmCause = p.topWarmCause();
            topCoolCause = p.topCoolCause();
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
            serverCoreTemp = TemperatureState.NEUTRAL_C;
            serverSkinTemp = TemperatureState.NEUTRAL_SKIN_C;
            serverTargetTemp = TemperatureState.NEUTRAL_C;
            externalWetness = 0.0;
            waterTempC = 20.0;
            ratePerSec = 0.0;
            graceTicks = 0;
            bedWarmthTicks = 0;
            bedWarmthMaxTicks = 700;
            mealTicks = 0;
            mealMaxTicks = 520;
            warmFoodTicks = 0;
            warmFoodMaxTicks = 900;
            coolFoodTicks = 0;
            coolFoodMaxTicks = 900;
            spicyPhase = 0;
            spicyTicks = 0;
            spicyMaxTicks = 560;
            alcoholTicks = 0;
            alcoholMaxTicks = 600;
            stuffyLevel = 0;
            fireResActive = false;
            conduitActive = false;
            scenarioKey = "";
            effectHintKey = "";
            acclimation = 0.0;
            shockTicks = 0;
            shockSign = 0;
            armorStatus = 0;
            inRain = false;
            inSnow = false;
            thirstLoaded = false;
            periodicDamageEnabled = true;
            burningNow = false;
            inHotSpring = false;
            inSwim = false;
            coldDrainFactor = 1.0;
            suppressColdDrain = false;
            causeFlags = 0;
            waterDepth = 0;
            escalationStage = 0;
            topWarmCause = CAUSE_NONE;
            topCoolCause = CAUSE_NONE;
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
