package com.foliostemperature;

import com.foliostemperature.FoliosTemperature.BalancePreset;
import com.foliostemperature.FoliosTemperature.ItemTempTag;
import com.foliostemperature.FoliosTemperature.ShelterKind;
import com.foliostemperature.FoliosTemperature.TemperatureConfig;
import com.foliostemperature.FoliosTemperature.TemperatureState;
import com.foliostemperature.TemperatureCatalog.BiomeClimate;
import com.foliostemperature.TemperatureRoomScanner.RoomExtra;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.animal.camel.Camel;
import net.minecraft.world.entity.monster.Strider;
import net.minecraft.world.item.ArmorItem;
import net.minecraft.world.item.ArmorMaterials;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.DyedItemColor;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static com.foliostemperature.TemperatureData.*;

public final class TemperaturePhysics {
    // Grounded light-activity outdoor thermoneutral zone (ASHRAE/ISO adjusted for walking)
    private static final double COMFORT_LOW_C = 16.6;
    private static final double COMFORT_HIGH_C = 24.4;

    // Smooth decimal target transfer curve constants
    private static final double COLD_DIVISOR = 6.85;
    private static final double COLD_EXPONENT = 1.17;
    private static final double HEAT_DIVISOR = 6.35;
    private static final double HEAT_EXPONENT = 1.15;

    // Underwater conduction anchors (water conducts ~25x faster than air)
    private static final double WATER_NEUTRAL_C = 26.8;
    private static final double WATER_CONDUCT_MULT = 1.42;

    // Hysteresis thresholds prevent flickering whispers/badges right on boundary decimals
    private static final double SHIVER_ENTER_C = 35.0;
    private static final double SHIVER_EXIT_C = 35.32;
    private static final double SWEAT_ENTER_C = 39.15;
    private static final double SWEAT_ENTER_ADAPT_C = 38.75;
    private static final double SWEAT_EXIT_C = 38.72;
    private static final double SWEAT_SHEEN_CAP = 0.175;

    // Smoke-heavy burner threshold for stuffiness (torches/candles excluded!)
    private static final double STUFFY_SMOKE_WATTS_MIN = 14.8;

    private static final long EXTRA_STALE_NANOS = 300_000_000_000L; // 5 min safety prune
    private static final ConcurrentHashMap<UUID, PhysicsExtra> EXTRA_CACHE = new ConcurrentHashMap<>();
    private static long lastPruneNanos;

    public static final class PhysicsExtra {
        public boolean recentAmbientSeeded;
        public boolean shiverActiveHyst;
        public boolean sweatActiveHyst;
        public double cloudWetBlend;         // smooth 0..1 overcast/rain damping transition
        public double postRainHumidBoost;    // warm-biome steamy humidity spike after rain ends
        public boolean hasPrevPos;
        public double prevPosX;
        public double prevPosZ;
        public int prevTickCount = -1;
        public double smoothedVehicleSpeed;  // real displacement speed (blocks/tick)
        public String prevDimKey = "";
        public double dbgRescueDelta;        // exact rescue-floor adjustment for /temperature explain
        public double dbgWaterDelta;         // exact water conduction delta (zero double-counting!)
        public boolean sunHeatingActive;     // independent of single-slot armorStatus masking
        public int postWakeQuietTicks;       // suppresses spurious thermal shock right after sleep
        long lastTouchNanos = System.nanoTime();
    }

    private TemperaturePhysics() {}

    public static PhysicsExtra getExtra(ServerPlayer player) {
        return EXTRA_CACHE.computeIfAbsent(player.getUUID(), id -> new PhysicsExtra());
    }

    public static double getRescueDelta(UUID uuid) {
        PhysicsExtra px = EXTRA_CACHE.get(uuid);
        return px != null ? px.dbgRescueDelta : 0.0;
    }

    public static void clearExtra(UUID uuid) {
        EXTRA_CACHE.remove(uuid);
    }

    public static void markNeedsAmbientReseed(UUID uuid) {
        PhysicsExtra px = EXTRA_CACHE.get(uuid);
        if (px != null) {
            px.recentAmbientSeeded = false;
            px.hasPrevPos = false;
            px.smoothedVehicleSpeed = 0.0;
            px.postWakeQuietTicks = 160;
        }
    }

    private static void pruneStaleExtrasIfDue() {
        long now = System.nanoTime();
        if (now - lastPruneNanos < 60_000_000_000L) return;
        lastPruneNanos = now;
        Iterator<Map.Entry<UUID, PhysicsExtra>> it = EXTRA_CACHE.entrySet().iterator();
        while (it.hasNext()) {
            if (now - it.next().getValue().lastTouchNanos > EXTRA_STALE_NANOS) {
                it.remove();
            }
        }
    }

    /** Smooth diminishing-returns saturation curve: bounded [0, max), zero cliff caps. */
    public static double saturate(double rawSum, double max, double k) {
        if (rawSum <= 0.0 || max <= 0.0 || k <= 0.0) return 0.0;
        return max * (1.0 - Math.exp(-rawSum / k));
    }

    /** NOAA Wind Chill delta in degC (Ta <= 10C, V > 4.8 km/h), blended smoothly across 10..14C. */
    private static double computeWindChillDelta(double airC, double windKmh) {
        if (airC >= 14.0 || windKmh <= 4.8) return 0.0;
        double vPow = Math.pow(Math.min(windKmh, 80.0), 0.16);
        double wc = 13.12 + 0.6215 * airC - 11.37 * vPow + 0.3965 * airC * vPow;
        double delta = Math.min(0.0, wc - airC);
        double blend = Mth.clamp((14.0 - airC) / 4.0, 0.0, 1.0);
        return Mth.clamp(delta * blend, -18.0, 0.0);
    }

    /**
     * NWS Rothfusz Heat Index delta in degC with soft asymptotic cap (~8.8C) and 26..29C blend,
     * so humid open-sky jungles feel authentically muggy without roasting hotter than the Nether!
     */
    private static double computeHeatIndexDelta(double airC, double rhPct) {
        if (airC <= 26.0 || rhPct < 30.0) return 0.0;
        double tF = airC * 1.8 + 32.0;
        double rh = Mth.clamp(rhPct, 0.0, 100.0);
        double hiF = -42.379 + 2.04901523 * tF + 10.14333127 * rh
                - 0.22475541 * tF * rh - 0.00683783 * tF * tF
                - 0.05481717 * rh * rh + 0.00122874 * tF * tF * rh
                + 0.00085282 * tF * rh * rh - 0.00000199 * tF * tF * rh * rh;
        if (rh < 13.0 && tF >= 80.0 && tF <= 112.0) {
            hiF -= ((13.0 - rh) / 4.0) * Math.sqrt((17.0 - Math.abs(tF - 95.0)) / 17.0);
        } else if (rh > 85.0 && tF >= 80.0 && tF <= 87.0) {
            hiF += ((rh - 85.0) / 10.0) * ((87.0 - tF) / 5.0);
        }
        double hiC = (hiF - 32.0) / 1.8;
        double rawDelta = Math.max(0.0, hiC - airC);
        double blendT = Mth.clamp((airC - 26.0) / 3.0, 0.0, 1.0);
        double blendRh = Mth.clamp((rh - 30.0) / 18.0, 0.0, 1.0);
        return saturate(rawDelta * blendT * blendRh, 8.8, 6.2);
    }

    private static double computeDisplacementSpeed(ServerPlayer player, PhysicsExtra px) {
        double curX = player.getX();
        double curZ = player.getZ();
        int curTick = player.tickCount;
        double inst = 0.0;
        if (px.hasPrevPos && curTick > px.prevTickCount && (curTick - px.prevTickCount) <= 4) {
            double dtTicks = curTick - px.prevTickCount;
            double dx = curX - px.prevPosX;
            double dz = curZ - px.prevPosZ;
            double dist = Math.sqrt(dx * dx + dz * dz) / dtTicks;
            // Reject teleports (> 2.5 blocks/tick is ~180 km/h)
            if (dist <= 2.5) inst = dist;
        }
        px.prevPosX = curX;
        px.prevPosZ = curZ;
        px.prevTickCount = curTick;
        px.hasPrevPos = true;
        px.smoothedVehicleSpeed += (inst - px.smoothedVehicleSpeed) * 0.25;
        return px.smoothedVehicleSpeed;
    }

    public static void tickPlayer(ServerPlayer player, PlayerTempData data) {
        pruneStaleExtrasIfDue();
        ServerLevel level = player.serverLevel();
        BlockPos pos = player.blockPosition();
        BalancePreset preset = TemperatureConfig.COMMON.balancePreset.get();
        PhysicsExtra px = getExtra(player);
        px.lastTouchNanos = System.nanoTime();
        if (px.postWakeQuietTicks > 0) px.postWakeQuietTicks--;

        data.tickTimers();

        if (data.restedTicks > 0 && !player.isSleeping()) {
            data.restedTicks--;
        }

        if (data.graceTicks < 0) {
            data.graceTicks = TemperatureConfig.COMMON.gracePeriodSeconds.get() * 20;
        }

        // Dimension change safety: cleanly re-seed ambient baseline instead of carrying stale 19C/Nether avg
        String dimKey = level.dimension().location().toString();
        if (!dimKey.equals(px.prevDimKey)) {
            px.prevDimKey = dimKey;
            px.recentAmbientSeeded = false;
            px.hasPrevPos = false;
            px.smoothedVehicleSpeed = 0.0;
            data.outdoorAmbientSeeded = false;
        }

        // Guard against /time set jumps & sleep-skip morning jumps causing fake thermal shock!
        long fullDayTime = level.getDayTime();
        if (data.prevDayTime >= 0L && Math.abs(fullDayTime - data.prevDayTime) > 1500L) {
            data.outdoorAmbientSeeded = false;
            px.recentAmbientSeeded = false;
            px.postWakeQuietTicks = Math.max(px.postWakeQuietTicks, 140);
        }
        data.prevDayTime = fullDayTime;

        // Clear trapped room air on same-dimension teleport (> 24 blocks jump)
        if (data.lastScanPos != null && pos.distSqr(data.lastScanPos) > 576.0) {
            data.clearSpatialRuntime();
            TemperatureRoomScanner.getExtra(player).resetTransientAll();
            px.hasPrevPos = false;
            px.smoothedVehicleSpeed = 0.0;
        }

        double realDispSpeed = computeDisplacementSpeed(player, px);
        boolean inVessel = TemperatureCatalog.isVesselEntity(player.getVehicle());
        boolean inRealWater = !inVessel && (player.isInWaterOrBubble() || player.isEyeInFluid(FluidTags.WATER));

        // 1. Spatial scan (floor/cauldron -> horizontal-first BFS room -> radiant/comfort/sauna/fans/entities)
        TemperatureRoomScanner.scanIfDue(player, level, pos, inRealWater, data);
        RoomExtra rx = TemperatureRoomScanner.getExtra(player);
        boolean inWater = inRealWater || data.cachedInWaterCauldron;

        // 2. Cached armor & enchantment scan (dirty flag or every 20t)
        if (data.armorDirty || (player.tickCount - data.lastArmorTick) >= 20) {
            data.armorDirty = false;
            data.lastArmorTick = player.tickCount;
            updateArmorAndEnchantments(player, level, data);
        }

        double dt = 0.05;
        boolean gimmicks = TemperatureConfig.COMMON.enableFunGimmicks.get();
        boolean crouching = player.isShiftKeyDown();
        boolean onGround = player.onGround();

        // 3. Shake-off water gimmick (3 hops or crouch-taps outside rain/water)
        if (gimmicks && !inWater && !player.onClimbable() && !level.isRainingAt(pos.above()) && data.wetness > 0.24) {
            boolean hopped = !onGround && data.wasOnGround && player.getDeltaMovement().y > 0.22;
            boolean crouchTap = crouching && !data.wasCrouching && onGround;
            if (hopped || crouchTap) {
                data.shakeCount++;
                data.shakeWindowTicks = 34;
                if (data.shakeCount >= 3) {
                    data.shakeCount = 0;
                    data.shakeWindowTicks = 0;
                    boolean nearFireOrSun = data.cachedCampfireProx > 0.20 || data.cachedStoveProx > 0.20
                            || (!data.cachedHasRoof && !data.cachedHasShade && !level.isRaining());
                    data.wetness = Math.max(0.0, data.wetness - (nearFireOrSun ? 0.45 : 0.30));
                    data.setScenarioMoment("shake_off_water", 60);
                    if (TemperatureConfig.COMMON.enableParticles.get()) {
                        level.sendParticles(ParticleTypes.SPLASH, player.getX(), player.getY() + 0.9, player.getZ(),
                                10, 0.35, 0.25, 0.35, 0.08);
                    }
                    playSound(level, pos, SoundEvents.PLAYER_SPLASH, 0.18f, 1.45f);
                    TemperatureEffects.whisper(player, data, "shake_off_water", 0x9BD4F5, 900, false, false);
                }
            }
        }
        data.wasOnGround = onGround;
        data.wasCrouching = crouching;

        // 4. Biome, dimension (supports custom ultraWarm dimensions!), weather & smooth cloud blend
        Holder<Biome> biomeHolder = level.getBiome(pos);
        Biome biome = biomeHolder.value();
        float rawBiomeTemp = biome.getBaseTemperature();
        float downfall = Mth.clamp(biome.getModifiedClimateSettings().downfall(), 0.0f, 1.0f);
        String biomePath = biomeHolder.unwrapKey().map(k -> k.location().getPath()).orElse("").toLowerCase(Locale.ROOT);

        boolean isNether = level.dimension() == Level.NETHER || level.dimensionType().ultraWarm();
        boolean isEnd = level.dimension() == Level.END;
        boolean hasSky = !isNether && !isEnd && level.dimensionType().hasSkyLight();

        BiomeClimate bc = TemperatureCatalog.classifyBiome(level, biomeHolder, biomePath, rawBiomeTemp, downfall);
        data.dbgBiome = bc.baseAmbientC();
        data.dbgHumidityPct = bc.humidityPct();

        boolean globalRaining = hasSky && level.isRaining();
        boolean isStorm = globalRaining && level.isThundering();
        double targetCloud = globalRaining ? (isStorm ? 1.0 : 0.85) : 0.0;
        px.cloudWetBlend += (targetCloud - px.cloudWetBlend) * (0.14 * dt * 2.0); // smooth ~7s fade

        Biome.Precipitation prec = hasSky ? biome.getPrecipitationAt(pos) : Biome.Precipitation.NONE;
        boolean localRaining = globalRaining && prec == Biome.Precipitation.RAIN;
        boolean localSnowing = globalRaining && prec == Biome.Precipitation.SNOW;
        boolean inRain = localRaining && level.isRainingAt(pos.above()) && !data.cachedHasRoof;
        boolean inSnow = localSnowing && data.shelterKind == ShelterKind.OPEN;
        data.cachedInRain = inRain;
        data.cachedInSnow = inSnow;

        if (localRaining && data.shelterKind == ShelterKind.OPEN) {
            data.postRainCoolTicks = 2400;
            if (bc.baseAmbientC() > 22.5) px.postRainHumidBoost = 14.0;
        } else if (px.postRainHumidBoost > 0.0) {
            px.postRainHumidBoost = Math.max(0.0, px.postRainHumidBoost - 0.12 * dt);
        }
        if (localRaining || localSnowing) {
            data.dbgHumidityPct = Math.max(data.dbgHumidityPct, 82.0);
        } else if (px.postRainHumidBoost > 0.1) {
            data.dbgHumidityPct = Math.min(96.0, data.dbgHumidityPct + px.postRainHumidBoost);
        }

        // Rain relief when rain breaks overheating outdoors!
        if (localRaining && !data.wasRaining && data.bodyTemp >= 38.4 && data.shelterKind == ShelterKind.OPEN && data.loginTicks > 100) {
            data.rainReliefTicks = 240;
            data.setComfort(2, 420);
            data.setScenarioMoment("rain_relief", 80);
            TemperatureEffects.whisper(player, data, "rain_relief", 0x6EF2DF, 1800, false, false);
        } else if (localRaining && !data.wasRaining && data.shelterKind == ShelterKind.OPEN && data.loginTicks > 100) {
            TemperatureEffects.whisper(player, data, "first_rain_drops", 0x9ACBF0, 2400, false, false);
        }
        data.wasRaining = localRaining;

        // Heated bath / hot spring detection — NOW includes water cauldrons in saunas / by campfires!
        boolean warmCauldron = data.cachedInWaterCauldron
                && (data.cachedSauna || data.cachedCampfireProx > 0.25 || data.cachedStoveProx > 0.25);
        boolean heatedBath = warmCauldron || (inRealWater && (bc.hotSprings()
                || (data.cachedMagmaProx > 0.28 && data.waterDepth <= 4)
                || (data.cachedCampfireProx > 0.30 && data.shelterKind != ShelterKind.OPEN)));
        data.cachedInHotSpring = heatedBath;
        data.cachedInSwim = inWater;

        // 5. Serene Seasons + Deterministic Weather Fronts (+/-3.0C multi-day wave)
        double seasonOffset = hasSky ? TemperatureCompat.getSeasonAmbientOffset(level, rawBiomeTemp) : 0.0;
        double solarSeasonMult = hasSky ? TemperatureCompat.getSeasonSolarMultiplier(level) : 1.0;
        double frontOffset = 0.0;
        if (hasSky && TemperatureConfig.COMMON.enableWeatherFronts.get()) {
            double seedPhase = (level.getSeed() & 1023L) * 0.0061359;
            double frontWave = Math.sin((fullDayTime / 120000.0) * Math.PI * 2.0 + seedPhase);
            frontOffset = frontWave * 3.0;
        }
        data.dbgSeason = seasonOffset;
        data.dbgWeatherFront = frontOffset;

        if (hasSky && data.loginTicks > 200) {
            int sBucket = seasonOffset <= -5.0 ? -1 : (seasonOffset >= 4.0 ? 1 : 0);
            if (data.lastSeasonBucket != 99 && sBucket != data.lastSeasonBucket) {
                if (sBucket == -1) TemperatureEffects.whisper(player, data, "season_chill", 0x9BD4FF, 6000, false, false);
                else if (sBucket == 1) TemperatureEffects.whisper(player, data, "season_warmth", 0xF0C26C, 6000, false, false);
            }
            data.lastSeasonBucket = sBucket;
        }

        // 6. Solar glare (peaks noon 6000) vs Afternoon Thermal Lag (peaks ~8200) + smooth cloudWetBlend + shadowStrength
        long dayTick = Math.floorMod(fullDayTime, 24000L);
        double solarOffset = 0.0;
        double sunGlareWave = 0.0;
        double dryness = (bc.jungle() || bc.swamp() || bc.lushCave()) ? 0.12 : Mth.clamp(1.0 - data.dbgHumidityPct / 100.0, 0.05, 0.92);
        double shadeFactor = data.cachedHasShade ? 0.72 : (rx.sunShadowStrength * 0.72);
        boolean shaded = data.cachedHasShade || data.cachedSunShadow;
        int y = pos.getY();

        if (hasSky) {
            sunGlareWave = Math.sin((dayTick / 24000.0) * Math.PI * 2.0);
            double airLagWave = Math.sin(((dayTick - 2200.0) / 24000.0) * Math.PI * 2.0);
            double cloudSunMult = Mth.lerp(px.cloudWetBlend, 1.0, 0.22);
            double cloudNightMult = Mth.lerp(px.cloudWetBlend, 1.0, 0.45);

            if (airLagWave > 0.0) {
                double highUv = (y >= 192 && sunGlareWave > 0.2 && !globalRaining) ? 1.5 * sunGlareWave : 0.0;
                double maxSun = (4.0 + dryness * 5.0) * solarSeasonMult + highUv;
                maxSun *= cloudSunMult;
                maxSun *= (1.0 - shadeFactor);
                double albedoMod = TemperatureConfig.COMMON.enableDyedAlbedo.get() ? data.dyedSunAlbedo : 0.0;
                data.dbgDyedAlbedo = albedoMod;
                double shadeCut = data.armorSunShade;
                if (player.getVehicle() instanceof Camel && (bc.desert() || bc.badlands())) shadeCut += 1.6;
                maxSun = Math.max(0.0, maxSun - shadeCut + albedoMod);
                solarOffset = airLagWave * maxSun;

                // Greenhouse / Sunroom passive solar gain
                if ((data.cachedGlassRoof > 0.20 || data.cachedGlassWallRatio > 0.30) && px.cloudWetBlend < 0.7) {
                    double glassGain = Math.max(data.cachedGlassRoof, data.cachedGlassWallRatio * 0.7);
                    solarOffset += Math.max(0.0, sunGlareWave) * 3.8 * glassGain * solarSeasonMult * cloudSunMult;
                    if (sunGlareWave > 0.45 && bc.baseAmbientC() < 24.0) {
                        TemperatureEffects.whisper(player, data, "sunroom_glass", 0xF4DA88, 2400, false, false);
                    }
                }
                if (shadeCut >= 1.5 && sunGlareWave > 0.55 && !data.cachedHasRoof && bc.baseAmbientC() > 24.0) {
                    TemperatureEffects.whisper(player, data, "sun_hat_shade", 0xE6D89C, 3000, false, false);
                }
            } else {
                data.dbgDyedAlbedo = 0.0;
                double aridExtraDrop = data.dbgHumidityPct < 25.0 ? 2.4 : 0.0;
                double nightSwing = (4.8 + dryness * 7.8 + aridExtraDrop) * cloudNightMult;
                solarOffset = airLagWave * nightSwing;
                if (data.cachedGlassRoof > 0.25 && px.cloudWetBlend < 0.6) {
                    solarOffset -= Math.abs(airLagWave) * 2.2 * data.cachedGlassRoof * cloudNightMult;
                }
            }
            if (px.cloudWetBlend < 0.25 && data.postRainCoolTicks > 0 && data.shelterKind == ShelterKind.OPEN) {
                double nightFade = sunGlareWave > 0.0 ? 1.0 : 0.35;
                solarOffset -= 1.4 * nightFade * Mth.clamp(data.postRainCoolTicks / 2400.0, 0.0, 1.0);
            }
        } else {
            data.dbgDyedAlbedo = 0.0;
        }
        data.dbgSolar = solarOffset;

        // 7. Altitude, Nether vertical gradient, Smooth 3-Zone Caves & Frost Hollows
        double altOffset = 0.0;
        double undergroundEffect = 0.0;
        double frostHollow = 0.0;
        boolean enclosedShelter = data.shelterKind == ShelterKind.INDOORS
                || data.shelterKind == ShelterKind.LARGE_HALL
                || data.shelterKind == ShelterKind.CAVE;
        boolean undergroundCave = hasSky
                && level.isLoaded(pos.above()) && !level.canSeeSky(pos.above())
                && data.cachedSurfaceYDiff >= 6
                && enclosedShelter;
        data.cachedUndergroundZone = 0;

        double surfaceOutdoorNow = bc.baseAmbientC() + seasonOffset + frontOffset + solarOffset;

        if (isNether) {
            if (y >= 128) altOffset = -5.5;
            else if (y <= 40) altOffset = +3.5 * Mth.clamp((40.0 - y) / 15.0, 0.2, 1.0);
        } else if (hasSky) {
            if (y > 96 && !enclosedShelter) {
                altOffset = Math.max(-11.0, -(y - 96) * 0.052);
            }
            if (undergroundCave && !bc.specialCave()) {
                double caveBlend = Mth.clamp(Math.max(data.cachedSurfaceYDiff / 14.0, (15.0 - data.cachedSkyLight) / 15.0), 0.0, 1.0);
                double caveBase = y >= 0 ? 14.0 : Mth.lerp(Mth.clamp(-y / 60.0, 0.0, 1.0), 14.0, 23.0);
                undergroundEffect = (caveBase - surfaceOutdoorNow) * (caveBlend * 0.90);
                data.cachedUndergroundZone = caveBlend < 0.5 ? 1 : (y >= 0 ? 2 : 3);
            } else if (undergroundCave && bc.specialCave()) {
                data.cachedUndergroundZone = y >= 0 ? 2 : 3;
            }
            if (data.shelterKind == ShelterKind.OPEN && px.cloudWetBlend < 0.3 && sunGlareWave < -0.25) {
                double hollowDepth = TemperatureRoomScanner.estimateFrostHollow(level, pos);
                if (hollowDepth > 0.0) {
                    frostHollow = -3.8 * hollowDepth * Math.abs(sunGlareWave);
                }
            }
        }
        data.dbgAltitude = altOffset;
        data.dbgUnderground = undergroundEffect;
        data.dbgFrostHollow = frostHollow;

        double rawOutdoorAmbient = surfaceOutdoorNow + altOffset + undergroundEffect + frostHollow;
        if (!data.outdoorAmbientSeeded || Math.abs(rawOutdoorAmbient - data.smoothedOutdoorAmbient) > 18.0) {
            data.smoothedOutdoorAmbient = rawOutdoorAmbient;
            data.outdoorAmbientSeeded = true;
        } else {
            data.smoothedOutdoorAmbient += (rawOutdoorAmbient - data.smoothedOutdoorAmbient) * (0.28 * dt);
        }
        double outdoorAmbient = data.smoothedOutdoorAmbient;

        // 8. Wind estimation (real displacement speed fixes boats/ships/horses + canyon funneling!)
        double windFactor;
        if (isEnd) {
            double gust = 0.85 + 0.30 * Math.sin(fullDayTime / 140.0);
            windFactor = enclosedShelter ? 0.04 : (bc.endSmall() ? 1.0 * gust : 0.48 * gust);
        } else if (isNether) {
            windFactor = y >= 128 ? 0.55 : (bc.soulNether() && !enclosedShelter ? 0.52 : (bc.basaltNether() ? 0.35 : 0.12));
        } else if (undergroundCave && data.cachedUndergroundZone >= 2) {
            windFactor = data.cachedOpeningLeak * 0.18;
        } else {
            windFactor = enclosedShelter ? (data.cachedOpeningLeak * 0.25) : data.cachedOpenSides * (data.cachedHasRoof ? 0.18 : 0.72);
            if (!enclosedShelter && (y > 95 || bc.skylands())) windFactor += Mth.clamp((Math.max(y, 110) - 95) / 80.0, 0.0, 0.60);
            if ((localRaining || localSnowing) && data.shelterKind == ShelterKind.OPEN) windFactor += isStorm ? 0.60 : 0.28;
            if ((bc.oceanOrRiver() || bc.beach()) && !enclosedShelter) windFactor += 0.24;
            if (!enclosedShelter && rx.canyonWindFactor > 0.0) windFactor += rx.canyonWindFactor;
            if (!enclosedShelter && (isStorm || y > 120 || bc.oceanOrRiver() || bc.skylands())) {
                windFactor *= 0.85 + 0.30 * Math.sin(fullDayTime / 110.0 + (pos.getX() * 0.01));
            }
            if (player.getVehicle() != null && !enclosedShelter) {
                double vehSpd = Math.max(Math.sqrt(player.getVehicle().getDeltaMovement().horizontalDistanceSqr()), realDispSpeed);
                windFactor += Mth.clamp(vehSpd * 1.45, 0.0, 1.15);
            }
            if (player.isFallFlying()) windFactor += 1.25 + Mth.clamp((y - 90.0) / 140.0, 0.0, 0.40);
            if (player.isAutoSpinAttack()) windFactor += 1.10;
        }
        if (!enclosedShelter && data.cachedWindbreakFactor > 0.0) {
            windFactor *= (1.0 - data.cachedWindbreakFactor);
        }
        if (crouching && (data.cachedWindbreakFactor > 0.0 || enclosedShelter)) {
            windFactor *= 0.68;
        }
        windFactor = Math.max(0.0, windFactor - data.armorWindBlock * (1.0 - data.cachedShelter));
        windFactor += data.cachedFanWind + data.cachedMobWind;
        data.lastWindFactor = inRealWater ? 0.0 : Mth.clamp(windFactor, 0.0, 2.0);
        data.dbgWindKmh = data.lastWindFactor * 26.5;

        // 9. Thermal shock — uses pure surface/biome temp (fixes fake wake-up/time-set/cave shocks!)
        boolean currentlyOnFire = player.isOnFire();
        // NEVER fake "on fire" flames when safely admiring lava behind a glass wall!
        data.cachedBurningNow = currentlyOnFire || player.isInLava();

        double shockRefAmbient = surfaceOutdoorNow + altOffset;
        if (!px.recentAmbientSeeded || data.loginTicks <= 80 || px.postWakeQuietTicks > 0) {
            data.recentAmbientAvg = shockRefAmbient;
            px.recentAmbientSeeded = true;
        } else {
            if (TemperatureConfig.COMMON.enableThermalShock.get() && data.graceTicks == 0
                    && data.shelterKind == ShelterKind.OPEN && !inRealWater && !undergroundCave && data.shockTicks < 100) {
                double jump = shockRefAmbient - data.recentAmbientAvg;
                if (Math.abs(jump) >= 24.0) {
                    data.shockTicks = 560;
                    data.shockSign = jump < 0 ? -1 : 1;
                    String key = jump < 0 ? "thermal_shock_cold"
                            : (data.acclimation < -0.25 ? "thermal_shock_hot_adapted" : "thermal_shock_hot");
                    TemperatureEffects.whisper(player, data, key, jump < 0 ? 0x74C8FF : 0xFF8C42, 1800, false, false);
                }
            }
            data.recentAmbientAvg += (shockRefAmbient - data.recentAmbientAvg) * 0.0007;
        }

        // 10. Water immersion, hot springs, warm sauna cauldrons, sweat sheen & armor-aware drying
        if (inWater) {
            if (!data.wasInWater) {
                if (currentlyOnFire || data.wasOnFire) {
                    player.clearFire();
                    data.bodyTemp = Math.max(37.2, data.bodyTemp - 0.35);
                    data.setScenarioMoment("extinguished", 70);
                    spawnSteam(level, player, 10);
                    playSound(level, pos, SoundEvents.FIRE_EXTINGUISH, 0.30f, 1.1f);
                    TemperatureEffects.whisper(player, data, "extinguished_steam", 0xD8ECF8, 900, false, false);
                } else if (heatedBath) {
                    TemperatureEffects.whisper(player, data, "hot_spring_bath", 0xF5CFA0, 1800, false, false);
                } else if (gimmicks && data.bodyTemp >= 38.6) {
                    data.bodyTemp = Math.max(37.3, data.bodyTemp - 0.50);
                    data.setComfort(2, 480);
                    data.setScenarioMoment("instant_relief", 80);
                    spawnSteam(level, player, 8);
                    playSound(level, pos, SoundEvents.FIRE_EXTINGUISH, 0.22f, 1.3f);
                    TemperatureEffects.whisper(player, data, "instant_relief", 0x6BE8D8, 1200, false, false);
                } else if (gimmicks && !data.cachedInWaterCauldron && bc.waterSurfaceC() < 8.0 && data.bodyTemp >= 36.2) {
                    data.bodyTemp = Math.max(34.5, data.bodyTemp - 0.35);
                    data.setScenarioMoment("cold_shock", 80);
                    playSound(level, pos, SoundEvents.PLAYER_HURT_FREEZE, 0.22f, 1.15f);
                    TemperatureEffects.whisper(player, data, "cold_shock", 0x78CCFF, 1200, false, false);
                } else if (bc.waterSurfaceC() < 2.0 && !data.cachedInWaterCauldron) {
                    if (!TemperatureEffects.tryEasterEgg(player, data, "ee_revenant", 0xB8DCFF, 0.10, 14000)) {
                        TemperatureEffects.whisper(player, data, "icy_swim", 0x8CD6FF, 1800, false, false);
                    }
                } else if (data.cachedInWaterCauldron) {
                    data.setScenarioMoment("cauldron_dip", 60);
                }
            }
            if (heatedBath) {
                data.hotSpringSoakTicks++;
                if (data.hotSpringSoakTicks == 160 && gimmicks) {
                    data.shockTicks = 0; data.shockSign = 0;
                    data.afterdropTicks = 0;
                    data.setComfort(1, 6000);
                    TemperatureEffects.whisper(player, data, "spa_soak_complete", 0xF5D4A0, 3600, false, false);
                }
                if (TemperatureConfig.COMMON.enableParticles.get() && player.tickCount % 18 == 0) {
                    level.sendParticles(ParticleTypes.CLOUD, player.getX(), player.getY() + 0.85, player.getZ(), 1, 0.35, 0.15, 0.35, 0.015);
                }
            } else {
                data.hotSpringSoakTicks = 0;
            }
            data.wasInWater = true;
            data.wasInHotSpring = heatedBath;
            data.postSwimTicks = 0;
            data.wetness = Math.min(1.0, data.wetness + (data.cachedInWaterCauldron ? 0.35 : 0.60) * dt);
        } else {
            data.hotSpringSoakTicks = 0;
            if (data.wasInWater) {
                data.wasInWater = false;
                if (data.wasInHotSpring && gimmicks) {
                    data.setComfort(1, 500);
                    data.setScenarioMoment("steamed_relaxed", 90);
                    TemperatureEffects.whisper(player, data, "steamed_relaxed", 0xF5D4A0, 1600, false, false);
                } else if (data.wetness > 0.25) {
                    data.postSwimTicks = 320;
                    if (data.bodyTemp < 35.0 && data.wetness > 0.35) {
                        data.afterdropTicks = 100;
                    }
                    if (gimmicks && data.lastWindFactor > 0.30 && data.cachedCampfireProx < 0.2) {
                        TemperatureEffects.whisper(player, data,
                                outdoorAmbient < 14.0 ? "post_swim_chill" : "post_swim_wind", 0x7AC8F2, 1200, false, false);
                    }
                }
                data.wasInHotSpring = false;
            }
            if (currentlyOnFire || player.isInLava()) {
                if (data.wetness > 0.15) spawnSteam(level, player, 3);
                data.wetness = Math.max(0.0, data.wetness - 0.90 * dt);
            } else if (inRain) {
                data.wetness = Math.min(1.0, data.wetness + 0.13 * dt);
                TemperatureEffects.whisper(player, data,
                        isStorm ? "soaked_storm" : (outdoorAmbient < 14.0 ? "chilled_rain" : "warm_rain_walk"),
                        0x84C2EE, 2000, false, false);
            } else {
                if (data.cachedWaterloggedFeet) {
                    data.wetness = Math.min(0.35, Math.max(data.wetness, data.wetness + 0.08 * dt));
                }
                if (inSnow) {
                    data.wetness = Math.min(0.45, data.wetness + 0.02 * dt);
                    TemperatureEffects.whisper(player, data, isStorm ? "blizzard_walk" : "falling_snow", 0xBCE0FF, 2200, false, false);
                }
                double sunDry = (!shaded && px.cloudWetBlend < 0.35 && sunGlareWave > 0.2 && !data.cachedHasRoof) ? 0.022 : 0.0;
                double fireDry = (data.rawStrongSum * 0.008) + (data.rawDomesticSum * 0.006) + (data.rawLavaSum * 0.014);
                double humiditySlow = Mth.clamp(1.25 - data.dbgHumidityPct / 120.0, 0.45, 1.2);
                double comfortDryBoost = 1.0 + Math.min(0.45, data.cachedComfortScore * 0.042);
                double retentionMult = Mth.lerp(data.armorWetRetention, 1.12, 0.58);
                double netherEvap = isNether ? 0.24 : (bc.desert() && sunGlareWave > 0.3 ? 0.045 : 0.0);
                double drySpeed = (0.0145 + sunDry + netherEvap + (data.cachedHomeHearth ? 0.024 : 0.0)
                        + fireDry + data.cachedShelter * 0.012 + data.lastWindFactor * 0.014)
                        * humiditySlow * retentionMult * comfortDryBoost;
                data.wetness = Math.max(0.0, data.wetness - drySpeed * dt);

                // Subtle skin sweat sheen while actively sweating (never triggers Soggy Cardboard!)
                if (px.sweatActiveHyst && data.wetness < SWEAT_SHEEN_CAP) {
                    data.wetness = Math.min(SWEAT_SHEEN_CAP, data.wetness + 0.011 * dt);
                }
            }
        }

        // 11. Convective Room Air — insulation-weighted base + ADDITIVE passive wall mass & active watts!
        double shelter = Mth.clamp(data.cachedShelter * TemperatureConfig.COMMON.shelterStrength.get(), 0.0, 0.92);
        double roomHeatMult = TemperatureConfig.COMMON.roomHeatStrength.get();
        double insulWeight = Mth.clamp(0.62 + data.cachedInsulationFactor * 0.24, 0.55, 0.88);
        double shelteredBase = isNether
                ? Mth.lerp(shelter * 0.58, outdoorAmbient, 31.0)
                : (isEnd ? Mth.lerp(shelter * 0.72, outdoorAmbient, 17.5)
                : (undergroundCave && data.cachedUndergroundZone >= 2
                ? outdoorAmbient
                : Mth.lerp(Mth.clamp(shelter * insulWeight, 0.0, 0.86), outdoorAmbient, 20.0)));

        double leakPull = 0.0;
        double stuffyHeat = 0.0;
        boolean roomEnclosed = enclosedShelter && !inRealWater;

        if (!roomEnclosed) {
            if (data.shelterKind == ShelterKind.OPEN || data.shelterKind == ShelterKind.TREE_SHADE) {
                data.roomTempOffset = 0.0;
                data.roomThermalLag = 0.0;
                data.indoorHeatBuildup = 0.0;
                data.wasStuffy = false;
            } else {
                data.roomTempOffset *= Math.pow(0.88, dt * 20.0);
                data.roomThermalLag *= Math.pow(0.92, dt * 20.0);
                data.indoorHeatBuildup = Math.max(0.0, data.indoorHeatBuildup - 0.35 * dt);
            }
        } else {
            double effectiveVent = Mth.clamp(
                    (data.cachedVentilation + (data.cachedChimneyFlue ? 0.58 : 0.0)) * rx.crossVentMult, 0.0, 1.0);
            double stackMult = TemperatureConfig.COMMON.enableStackEffect.get()
                    ? (1.0 + data.cachedHighVentRatio * 0.95) : 1.0;
            double ventDump = Mth.clamp(effectiveVent * stackMult * 0.42, 0.0, 0.78);
            double seal = 1.0 - Mth.clamp(data.cachedOpeningLeak, 0.0, 1.0);
            double volScale = Math.sqrt(Math.max(8, data.cachedRoomVolume));

            // Passive wall mass / ice bleed / metal shed swing ALWAYS computed cleanly
            double passiveGoal = 0.0;
            if (outdoorAmbient < 12.0) {
                passiveGoal = Mth.clamp((outdoorAmbient - 15.0) * 0.26 - data.cachedColdWallBleed * 4.2 - rx.metalWallRatio * 2.2, -11.0, 0.0);
            } else if (outdoorAmbient > 27.0) {
                double metalSolarOven = (hasSky && px.cloudWetBlend < 0.4 && sunGlareWave > 0.3) ? (rx.metalWallRatio * 3.8 * sunGlareWave) : 0.0;
                passiveGoal = Mth.clamp((22.0 - outdoorAmbient) * 0.44 * (0.5 + data.cachedThermalMass * 0.75) + metalSolarOven, -7.5, 4.0);
            } else {
                passiveGoal = -data.cachedColdWallBleed * 3.5;
            }

            // Active convective watts ADD smoothly to passiveGoal (kills 2-torch Nether +9.5C cliff!)
            double wattGoal = (data.roomTotalWatts / volScale)
                    * 5.85 * data.cachedInsulationFactor
                    * (0.45 + seal * 0.55)
                    * (1.0 - ventDump)
                    * roomHeatMult;
            wattGoal = Mth.clamp(wattGoal, -12.0, 22.0);

            double targetRoom = Mth.clamp(passiveGoal + wattGoal, -12.5, 24.5);
            double rate = (0.045 + Math.min(0.08, Math.abs(data.roomTotalWatts) * 0.002)
                    + (outdoorAmbient < shelteredBase + data.roomTempOffset - 2.0 && effectiveVent > 0.45 ? 0.025 : 0.0)) * dt;
            data.roomTempOffset += (targetRoom - data.roomTempOffset) * rate;
            data.roomTempOffset = Mth.clamp(data.roomTempOffset, -12.5, 24.5);

            // Decouple underground stone lag from surface day/night swings
            if (TemperatureConfig.COMMON.enableThermalLag.get() && data.cachedThermalMass > 0.20 && !undergroundCave) {
                double lagTarget = Mth.clamp((outdoorAmbient - 20.0) * 0.22 * data.cachedThermalMass, -4.0, 5.0);
                data.roomThermalLag += (lagTarget - data.roomThermalLag) * (0.004 * dt);
            } else {
                data.roomThermalLag *= Math.pow(0.99, dt * 20.0);
            }

            // Smoke-only stuffiness (torches/candles/lamps excluded! Starter cabins stay cozy!)
            boolean stuffyRisk = data.shelterKind == ShelterKind.INDOORS
                    && data.cachedRoomVolume < 160
                    && !data.cachedSauna
                    && rx.smokeWatts >= STUFFY_SMOKE_WATTS_MIN
                    && effectiveVent < 0.68
                    && !data.cachedChimneyFlue;
            if (stuffyRisk) {
                double wattPressure = Mth.clamp((rx.smokeWatts - 11.5) / 26.0, 0.25, 1.0);
                double targetStuffy = Mth.clamp((1.0 - effectiveVent) * wattPressure * (12.0 / Math.max(12.0, volScale * 3.0)), 0.0, 1.0);
                data.indoorHeatBuildup += (targetStuffy - data.indoorHeatBuildup) * (0.085 * dt);
                if (data.indoorHeatBuildup > 0.72) {
                    data.wasStuffy = true;
                    if (!TemperatureEffects.tryEasterEgg(player, data, "ee_this_is_fine", 0xFFAC5E, 0.14, 12000)) {
                        TemperatureEffects.whisper(player, data, data.indoorHeatBuildup > 0.86 ? "needs_vent" : "stuffy_hearth", 0xE8B968, 2200, false, false);
                    }
                    if (TemperatureConfig.COMMON.enableParticles.get() && player.tickCount % 32 == 0) {
                        level.sendParticles(ParticleTypes.CAMPFIRE_COSY_SMOKE, player.getX(), player.getEyeY() + 0.8, player.getZ(), 1, 0.45, 0.1, 0.45, 0.006);
                    }
                }
            } else {
                double flush = (0.07 + effectiveVent * 0.18 * stackMult) * dt;
                data.indoorHeatBuildup = Math.max(0.0, data.indoorHeatBuildup - flush);
                if (data.wasStuffy && (effectiveVent >= 0.60 || data.cachedSauna)) {
                    data.wasStuffy = false;
                    data.indoorHeatBuildup *= 0.40;
                    data.freshAirTicks = 160;
                    if (TemperatureConfig.COMMON.enableComfortRewards.get()) {
                        player.addEffect(new MobEffectInstance(MobEffects.DIG_SPEED, 120, 0, true, false, true));
                    }
                    TemperatureEffects.whisper(player, data, "fresh_air_vented", 0x9BE8E0, 1600, false, false);
                }
            }

            if (TemperatureConfig.COMMON.enableStuffyPenalties.get()) {
                stuffyHeat = (data.indoorHeatBuildup * data.indoorHeatBuildup) * 6.5 * roomHeatMult;
            }

            if (data.cachedOpeningLeak >= 0.08) {
                double roomAirNow = shelteredBase + data.roomTempOffset + stuffyHeat;
                double delta = outdoorAmbient - roomAirNow;
                leakPull = delta * data.cachedOpeningLeak * 0.40;
                if (delta < -3.5 && (data.cachedOpenDoor || data.cachedOpeningLeak >= 0.15)) {
                    TemperatureEffects.whisper(player, data, "open_door_draft", 0x9ACCEB, 2400, false, false);
                } else if (delta > 3.5 && (data.cachedOpenDoor || data.cachedOpeningLeak >= 0.15)) {
                    TemperatureEffects.whisper(player, data, "hot_draft", 0xF0B274, 2400, false, false);
                }
            }
        }

        double roomAirFinal = shelteredBase + data.roomTempOffset + data.roomThermalLag + stuffyHeat;
        data.dbgRoomAir = roomAirFinal;
        data.dbgRoomWattEffect = data.roomTempOffset + data.roomThermalLag;
        data.dbgStuffyHeat = stuffyHeat;
        data.dbgLeakPull = leakPull;
        double shelteredAmbient = roomAirFinal + leakPull;

        // Symmetric base-exit Residual Warmth (20s) & Residual Coolth (15s)
        if (data.prevShelterEnclosed && !roomEnclosed && !inRealWater) {
            if (data.prevRoomWarm && outdoorAmbient < 12.0) {
                data.residualWarmthTicks = Math.max(data.residualWarmthTicks, 400);
            } else if (data.prevRoomCool && outdoorAmbient > 29.0) {
                data.residualCoolthTicks = Math.max(data.residualCoolthTicks, 300);
            }
        }
        data.prevShelterEnclosed = roomEnclosed;
        data.prevRoomWarm = roomEnclosed && roomAirFinal >= 18.0;
        data.prevRoomCool = roomEnclosed && roomAirFinal <= 22.5;

        // 12. Sauna Room comfort ticks
        if (data.cachedSauna && !inRealWater && !data.cachedBurningNow) {
            data.saunaTicks++;
            if (data.saunaTicks == 80) {
                data.shockTicks = 0; data.shockSign = 0;
                data.afterdropTicks = 0;
                data.setComfort(1, 3600);
                if (!TemperatureEffects.tryEasterEgg(player, data, "ee_sauna_ladle", 0xFFE2BA, 0.16, 14000)) {
                    TemperatureEffects.whisper(player, data, "sauna_steam", 0xF5D4A8, 2200, false, false);
                }
                playSound(level, pos, SoundEvents.FIRE_EXTINGUISH, 0.16f, 1.35f);
            }
            if (TemperatureConfig.COMMON.enableParticles.get() && player.tickCount % 16 == 0) {
                level.sendParticles(ParticleTypes.CLOUD, player.getX(), player.getY() + 0.9, player.getZ(), 2, 0.45, 0.25, 0.45, 0.015);
            }
        } else {
            data.saunaTicks = 0;
        }

        // 13. Acclimatization drift (FIXED: checks actual indoor air temp, not roomTempOffset > 4!)
        if (TemperatureConfig.COMMON.enableAcclimatization.get()) {
            double speedMult = TemperatureConfig.COMMON.acclimationSpeedMultiplier.get();
            double airExposed = roomEnclosed ? roomAirFinal : outdoorAmbient;
            boolean exposed = !roomEnclosed || isNether || isEnd || airExposed < 10.0 || airExposed > 28.5;
            if (exposed && speedMult > 0.0) {
                if (airExposed < 6.0) {
                    double str = Mth.clamp((6.0 - airExposed) / 14.0, 0.35, 1.5);
                    data.acclimation = Math.max(-1.0, data.acclimation - 0.000014 * str * speedMult);
                } else if (airExposed > 27.5) {
                    double str = Mth.clamp((airExposed - 27.5) / 14.0, 0.35, 1.5);
                    data.acclimation = Math.min(1.0, data.acclimation + 0.000014 * str * speedMult);
                } else {
                    data.acclimation += (0.0 - data.acclimation) * (0.0000025 * speedMult);
                }
            }
            data.acclimation = Mth.clamp(data.acclimation, -1.0, 1.0);
        } else {
            data.acclimation = 0.0;
        }

        // 14. Radiant diminishing-returns tiers + Option A Soul Cooling + Distant Lava/Ice
        double blockMult = TemperatureConfig.COMMON.blockHeatStrength.get();
        double radMild = saturate(data.rawMildSum, 9.5, 6.0) * blockMult;
        double radDom = saturate(data.rawDomesticSum, 16.0, 10.0) * blockMult;
        double radStrong = saturate(data.rawStrongSum, 24.0, 12.5) * blockMult;
        double radLava = saturate(data.rawLavaSum + data.cachedDistantLavaProx * 4.5, 36.0, 14.0) * blockMult;
        double radCold = saturate(data.rawColdSum + data.cachedDistantIceProx * 2.5, 14.0, 8.5) * blockMult;
        double radSoulCool = saturate(data.rawSoulColdSum, 12.0, 9.0) * blockMult;
        double radNet = radMild + radDom + radStrong + radLava - radCold - radSoulCool;
        data.dbgRadiantMild = radMild;
        data.dbgRadiantDomestic = radDom;
        data.dbgRadiantStrong = radStrong;
        data.dbgRadiantLava = radLava;
        data.dbgRadiantCold = radCold;
        data.dbgSoulCool = radSoulCool;
        data.dbgRadiantNet = radNet;

        double fanEffect = data.cachedFanHeat * blockMult;
        data.dbgFanEffect = fanEffect;

        // 15. Floor conduction (magma crouch, metal cold/sun, sun-baked ground, Frost Walker)
        double floorEffect = data.cachedFloorConduction;
        if (data.cachedOnMagma && crouching) floorEffect = Math.min(floorEffect, 1.0);
        if (data.cachedOnMetalFloor) {
            if (shelteredAmbient < 8.0) floorEffect -= 1.2;
            else if (hasSky && px.cloudWetBlend < 0.3 && !shaded && !data.cachedHasRoof && sunGlareWave > 0.35 && bc.baseAmbientC() > 24.0) {
                floorEffect += 2.0;
            }
        }
        if (data.cachedOnSunBakedFloor && hasSky && px.cloudWetBlend < 0.3 && !shaded && !data.cachedHasRoof
                && dayTick >= 5500L && dayTick <= 10500L && bc.baseAmbientC() > 22.0) {
            floorEffect += 1.2;
        }
        if (floorEffect < 0.0 && data.hasLeatherOrWoolBoots) floorEffect *= 0.35;
        boolean onIcyFloor = floorEffect <= -1.0 || data.cachedPowderSnowCauldron;
        if (onIcyFloor && data.frostWalkerLvlCached > 0) {
            floorEffect *= Math.max(0.25, 1.0 - data.frostWalkerLvlCached * 0.30);
        }
        if (data.cachedPowderSnowCauldron && !data.hasInsulatedBoots) floorEffect -= 3.5;
        data.dbgFloorEffect = floorEffect;

        // Dripstone/waterfall mist + Wet Sponge cooling + Mob auras + Animal/Villager/Sleeping Fox warmth
        double mistCool = 0.0;
        if ((data.cachedDripstoneCool || data.cachedWaterfallMist) && (shelteredAmbient > 22.0 || data.bodyTemp > 38.0)) {
            mistCool = data.cachedWaterfallMist ? -2.2 : -1.2;
        }
        if (data.cachedWetSponge && hasSky && !isNether && shelteredAmbient > 24.0) {
            mistCool -= 1.5;
        }
        double animalWarmth = 0.0;
        if (gimmicks && (data.cachedNearbyPets > 0 || data.cachedNearbyLivestock > 0 || data.cachedNearbyVillagers > 0 || rx.nearSleepingFox)
                && shelteredAmbient < 18.0) {
            animalWarmth = Math.min(3.0, data.cachedNearbyPets * 0.55 + data.cachedNearbyLivestock * 0.30
                    + data.cachedNearbyVillagers * 0.35 + (rx.nearSleepingFox ? 0.35 : 0.0));
        }
        data.dbgAnimalWarmth = animalWarmth;
        double mobEffect = data.cachedMobHeat - data.cachedMobCool;
        data.dbgMobEffect = mobEffect;

        // 16. Water Temp Model (26.8C anchor, 1.42x, shallow wade 0.62x, Soul bubbles, exact telemetry!)
        double wcDelta = 0.0;
        double hiDelta = 0.0;
        double wetnessEffect = 0.0;
        double preArmorAir;
        boolean deepColdDive = false;

        if (inRealWater) {
            double df = Mth.clamp(data.waterDepth / 22.0, 0.0, 1.0);
            double wTemp = Mth.lerp(df, bc.waterSurfaceC(), bc.waterDeepC());
            if (hasSky && data.waterDepth <= 4 && !data.aquiferWater) {
                wTemp += sunGlareWave * Mth.lerp(px.cloudWetBlend, 1.8, 0.5);
            }
            if (data.aquiferWater) {
                wTemp = 9.0 - df * 1.0;
            }
            if (heatedBath) {
                wTemp = Math.max(wTemp, 31.0);
            } else {
                if (data.hydroVentProx > 0.15) {
                    wTemp = Math.max(wTemp, Mth.lerp(data.hydroVentProx, 18.0, 24.5));
                    if (!TemperatureEffects.tryEasterEgg(player, data, "ee_ocean_campfire", 0x9AE8DF, 0.14, 14000)) {
                        TemperatureEffects.whisper(player, data, "hydrothermal_vent", 0x8CE8DE, 2200, false, false);
                    }
                }
                if (rx.soulBubbleProx > 0.15 && wTemp > 14.0) {
                    // Option A: Soul Sand upward bubble jet refreshes/cools warm water!
                    wTemp = Math.max(13.5, wTemp - 3.4 * rx.soulBubbleProx);
                }
            }
            data.waterTempC = wTemp;
            data.dbgWaterTemp = wTemp;

            double wadeFactor = (data.waterDepth == 0) ? 0.62 : 1.0; // ankle/waist deep != fully submerged!
            double reefCalmCut = 1.0 - rx.reefCalmFactor * 0.14;
            if (wTemp < WATER_NEUTRAL_C) {
                double waterColdGap = (WATER_NEUTRAL_C - wTemp) * WATER_CONDUCT_MULT * wadeFactor * reefCalmCut;
                double diveCut = Mth.clamp(data.divingInsulation + Math.min(0.30, data.respirationLvlCached * 0.10), 0.0, 0.78);
                double effectiveGap = waterColdGap * (1.0 - diveCut);
                preArmorAir = WATER_NEUTRAL_C - effectiveGap;
            } else {
                preArmorAir = heatedBath ? Math.min(26.2, wTemp - 4.8) : Math.min(27.5, wTemp);
            }

            // Underwater magma block foot warmth + lava/soul/mob transfer
            double magmaFloorUnderwater = rx.underwaterMagmaFloor > 0.0 ? (crouching ? 1.0 : 1.8) : 0.0;
            preArmorAir += radLava * 0.35 - radSoulCool * 0.25 + mobEffect * 0.2 + magmaFloorUnderwater;

            // Exact non-double-counted telemetry offset relative to comfort upper edge!
            wetnessEffect = preArmorAir - COMFORT_HIGH_C;
            px.dbgWaterDelta = wetnessEffect;

            if (data.waterDepth >= 10 && wTemp < 10.0) {
                deepColdDive = true;
                if (!data.seenDeepDiveHint && TemperatureConfig.COMMON.enableFirstTimeTips.get()) {
                    data.seenDeepDiveHint = true;
                    TemperatureData.sendWhisper(player, "foliostemperature.tip.first_deep_dive", 0x7ED8FF, true, false);
                } else if (data.waterDepth >= 24) {
                    TemperatureEffects.tryEasterEgg(player, data, "ee_subnautica", 0x8CE4FF, 0.16, 14000);
                }
            }
            data.dbgWindChillDelta = 0.0;
            data.dbgHeatIndexDelta = 0.0;
            data.dbgWetnessEffect = wetnessEffect;
        } else {
            data.waterTempC = bc.waterSurfaceC();
            data.dbgWaterTemp = data.waterTempC;
            px.dbgWaterDelta = 0.0;
            wcDelta = computeWindChillDelta(shelteredAmbient, data.dbgWindKmh);
            hiDelta = (isNether || isEnd) ? 0.0 : computeHeatIndexDelta(shelteredAmbient, data.dbgHumidityPct);
            data.dbgWindChillDelta = wcDelta;
            data.dbgHeatIndexDelta = hiDelta;

            if (data.wetness > 0.01) {
                double wetScale = data.wetness * TemperatureConfig.COMMON.wetnessStrength.get();
                if (data.cachedInWaterCauldron) {
                    if (heatedBath) {
                        wetnessEffect = +3.2; // cozy sauna cauldron bath!
                    } else {
                        wetnessEffect = shelteredAmbient > 22.0 ? -8.5 * wetScale : -4.5 * wetScale;
                    }
                } else {
                    // Smooth continuous blend across 20..26C (kills the -3.8C desert cliff at 24.0C!)
                    double windBoost = 0.55 + data.lastWindFactor * 0.65;
                    double metalChill = data.armorMetalWetChill * data.lastWindFactor;
                    double coldWet = -(7.8 + metalChill) * wetScale * windBoost * (1.0 - shelter * 0.52);
                    double evap = (0.35 + dryness * 0.85) * (0.68 + data.lastWindFactor * 0.55);
                    double hotEvap = -9.5 * wetScale * evap * (1.0 - shelter * 0.25);
                    double blend = Mth.clamp((shelteredAmbient - 20.0) / 6.0, 0.0, 1.0);
                    wetnessEffect = Mth.lerp(blend, coldWet, hotEvap);
                }
            }
            double netherBoatRelief = (isNether && player.getVehicle() != null && data.lastWindFactor > 0.5)
                    ? -Math.min(1.5, data.lastWindFactor * 0.9) : 0.0;
            data.dbgWetnessEffect = wetnessEffect;
            preArmorAir = shelteredAmbient + wcDelta + hiDelta + wetnessEffect + radNet
                    + fanEffect + floorEffect + mistCool + animalWarmth + mobEffect + netherBoatRelief;
        }

        // 17. Hearth, warming hands, huddle, metabolic exertion & held items
        boolean hasRealCampfire = data.cachedCampfireProx > 0.18;
        boolean hasDomesticWarmth = hasRealCampfire || data.cachedStoveProx > 0.18
                || data.cachedFurnace || data.cachedSmoker || data.cachedBlazeBurner
                || data.cachedSteamEngine || data.cachedHeatingCask;
        boolean rainyHearth = roomEnclosed && hasDomesticWarmth && localRaining && !inWater;
        boolean snowyHearth = roomEnclosed && hasDomesticWarmth && localSnowing && !inWater;
        boolean huddle = hasRealCampfire && (data.cachedNearbyPlayers > 0 || data.cachedNearbyPets > 0) && !inWater;
        data.cachedHuddleActive = huddle;

        boolean stillOrCrouch = crouching || player.getDeltaMovement().horizontalDistanceSqr() < 0.002;
        boolean warmingHandsNow = gimmicks
                && (data.cachedCampfireProx > 0.36 || data.cachedStoveProx > 0.36)
                && !inWater && stillOrCrouch;

        // Post-blizzard rewarming afterdrop (rushing soaked straight from sub-zero storm to blazing fire!)
        if (warmingHandsNow && data.wetness > 0.35 && outdoorAmbient < 0.0 && data.bodyTemp < 35.4 && data.afterdropTicks == 0) {
            data.afterdropTicks = 80;
        }

        if (warmingHandsNow) {
            data.warmingHandsTicks++;
            data.residualWarmthTicks = Math.max(data.residualWarmthTicks, 400);
            if (data.warmingHandsTicks == 45) {
                int bonus = huddle ? 240 : 0;
                data.setComfort(1, (int) ((600 + bonus) * preset.comfortScale));
                if (snowyHearth || bc.baseAmbientC() < 4.0) {
                    if (!TemperatureEffects.tryEasterEgg(player, data, "ee_elio_fireplace", 0xF5B87A, 0.10, 14000)) {
                        TemperatureEffects.whisperVariant(player, data, "warming_hands", "warming_hands_2", 0xF0AC56, 1500);
                    }
                } else {
                    if (!TemperatureEffects.tryEasterEgg(player, data, "ee_bonfire_lit", 0xFFB85E, 0.10, 14000)) {
                        TemperatureEffects.whisperVariant(player, data, "warming_hands", "warming_hands_2", 0xF0AC56, 1500);
                    }
                }
                playSound(level, pos, SoundEvents.CAMPFIRE_CRACKLE, 0.28f, 1.0f);
            }
        } else {
            data.warmingHandsTicks = 0;
        }

        boolean isRiding = player.getVehicle() != null;
        double activityOffset = 0.0;
        if (TemperatureConfig.COMMON.enableExertionHeat.get()) {
            activityOffset = (!isRiding && player.isSprinting() ? 2.6 : 0.0)
                    + (player.swinging ? 1.4 : 0.0)
                    + (inRealWater && player.isSwimming() ? 1.0 : 0.0)
                    + (inRealWater && player.hasEffect(MobEffects.DOLPHINS_GRACE) ? 1.6 : 0.0);
        }
        if (stillOrCrouch && (shaded || inVessel) && shelteredAmbient > 25.0) {
            activityOffset -= 1.6;
        }
        if (warmingHandsNow) activityOffset += 2.6 + (huddle ? 1.4 : 0.0);
        else if (data.residualWarmthTicks > 0 && shelteredAmbient < 16.0) activityOffset += 1.6;
        else if (data.residualCoolthTicks > 0 && shelteredAmbient > 26.0) activityOffset -= 1.8;

        // Tiered Off-Hand > Main-Hand thermal items + Curios (Soul lanterns stay active underwater!)
        double curiosThermal = TemperatureCompat.getCuriosThermalBonus(player);
        if (inRealWater && curiosThermal > 0.0) curiosThermal *= 0.45;
        ItemStack mainHand = player.getMainHandItem();
        ItemStack offHand = player.getOffhandItem();
        double heldNet = Mth.clamp(
                getHeldThermal(mainHand, false, inRealWater)
                        + getHeldThermal(offHand, true, inRealWater)
                        + curiosThermal,
                -3.0, 3.2);
        boolean soulHeldOrWorn = TemperatureCatalog.classifyItemTag(mainHand) == ItemTempTag.SOUL_COOL
                || TemperatureCatalog.classifyItemTag(offHand) == ItemTempTag.SOUL_COOL
                || curiosThermal < -0.1;

        if (!inRealWater && data.cachedNearbyPlayers > 0 && shelteredAmbient < 15.0) {
            AABB nearP = new AABB(pos).inflate(2.5);
            for (ServerPlayer other : level.getEntitiesOfClass(ServerPlayer.class, nearP, p -> p != player && !p.isSpectator())) {
                if (TemperatureCatalog.classifyItemTag(other.getMainHandItem()) == ItemTempTag.POCKET_WARMER
                        || TemperatureCatalog.classifyItemTag(other.getOffhandItem()) == ItemTempTag.POCKET_WARMER) {
                    heldNet = Math.min(3.2, heldNet + 1.1);
                    break;
                }
            }
        }
        activityOffset += heldNet;
        data.dbgActivity = activityOffset;

        // 18. Armor material & enchantment synergies (independent sunHeatingActive flag!)
        double armorEffect = 0.0;
        double enchantEffect = 0.0;
        data.armorStatus = 0;
        px.sunHeatingActive = false;

        if (TemperatureConfig.COMMON.enableArmorInsulation.get()) {
            if (inRealWater && data.hasDivingArmor) {
                data.armorStatus = 8;
            } else if (data.hasCardboardArmor && data.wetness > 0.35 && preArmorAir < 18.0) {
                armorEffect -= 1.4;
                data.armorStatus = 7;
            } else if (preArmorAir < 18.0 && data.armorColdBonus > 0.05) {
                double coldBonus = inRealWater ? data.armorColdBonus * 0.35 : data.armorColdBonus;
                double applied = Math.min(coldBonus, 18.0 - preArmorAir);
                armorEffect += applied;
                if (applied >= 1.0 && !inRealWater) data.armorStatus = 1;
            }

            if (TemperatureConfig.COMMON.enableMetalSunHeat.get()
                    && data.armorMetalSunHeat > 0.05
                    && hasSky && px.cloudWetBlend < 0.35 && !shaded && !data.cachedHasRoof
                    && sunGlareWave > 0.30 && outdoorAmbient > 25.0) {
                armorEffect += data.armorMetalSunHeat * sunGlareWave;
                px.sunHeatingActive = true;
                data.armorStatus = 2;
                TemperatureEffects.whisper(player, data, "metal_sun_heat", 0xF0A862, 3000, false, false);
            }
            if (data.armorNetherShield > 0.05 && (isNether || data.cachedLavaProx > 0.28)) {
                armorEffect -= data.armorNetherShield;
                if (data.armorStatus != 8) data.armorStatus = 3;
            }
            if (data.hasFroststalkerHelmet) {
                if (preArmorAir > 23.0) { armorEffect -= 1.8; data.armorStatus = 4; }
                else if (inSnow || bc.glacial() || preArmorAir < 2.0) { armorEffect -= 0.7; }
            }
            if (data.hasCrocodileChestplate && (bc.desert() || bc.badlands() || bc.swamp() || preArmorAir > 24.0)) {
                armorEffect -= 1.8;
                data.armorStatus = 5;
            }
            if (data.hasRoadrunnerBoots && (bc.desert() || bc.badlands())) {
                armorEffect -= 1.2;
                data.armorStatus = 5;
            }
            if (data.armorStatus == 0 && data.armorSunShade >= 1.5 && hasSky && sunGlareWave > 0.35 && outdoorAmbient > 25.0) {
                data.armorStatus = 6;
            }
        }
        data.dbgArmorEffect = armorEffect;

        if (TemperatureConfig.COMMON.enableEnchantmentSynergy.get()) {
            double preEnch = preArmorAir + armorEffect;
            if (data.enchantHeatShield > 0.05 && (isNether || preEnch > 25.5 || data.cachedLavaProx > 0.25)) {
                enchantEffect -= Math.min(data.enchantHeatShield, Math.max(0.0, preEnch - 21.0));
            }
            if (!inRealWater && y > 110 && data.respirationLvlCached > 0 && preEnch < 17.0) {
                enchantEffect += Math.min(1.5, data.respirationLvlCached * 0.5);
            }
        }
        data.dbgEnchantEffect = enchantEffect;

        // 19. Acclimatization & Alcohol
        double roughAir = preArmorAir + activityOffset + armorEffect + enchantEffect;
        double acclimEffect = 0.0;
        if (TemperatureConfig.COMMON.enableAcclimatization.get() && Math.abs(data.acclimation) > 0.05) {
            if (data.acclimation < 0 && roughAir < 17.0) {
                acclimEffect = Math.min(-data.acclimation * 4.0, 17.0 - roughAir);
            } else if (data.acclimation > 0 && roughAir > 25.0) {
                acclimEffect = -Math.min(data.acclimation * 4.0, roughAir - 25.0);
            }
        }
        data.dbgAcclimEffect = acclimEffect;

        if (TemperatureConfig.COMMON.enableAlcoholEffects.get() && TemperatureCompat.hasTipsyEffect(player) && data.alcoholTicks < 40) {
            data.alcoholTicks = 120;
        }
        double alcoholFeel = 0.0;
        if (data.alcoholTicks > 0 && TemperatureConfig.COMMON.enableAlcoholEffects.get()) {
            alcoholFeel = 0.85;
            if (roughAir < 8.0) {
                alcoholFeel -= 2.1;
                TemperatureEffects.whisper(player, data, "alcohol_cold_loss", 0xE89B78, 1800, false, false);
            }
        }
        data.dbgAlcoholFeel = alcoholFeel;

        // 20. Hazards + Hard Rescue Floors (occlusion/glass-aware, reconciled telemetry!)
        double hazardOffset = 0.0;
        double hazardSpeed = 1.0;
        boolean directHazardTouch = player.isInLava() || currentlyOnFire || (player.isInPowderSnow && !data.hasInsulatedBoots);
        if (player.isInLava()) {
            hazardOffset += 34.0;
            hazardSpeed = 11.0;
            TemperatureEffects.tryEasterEgg(player, data, "ee_terminator_lava", 0xFF7032, 0.25, 16000);
        } else if (currentlyOnFire) {
            hazardOffset += 20.0;
            hazardSpeed = 5.0;
        }
        if (player.isInPowderSnow) {
            if (data.hasInsulatedBoots) {
                hazardOffset -= 2.0;
                player.setTicksFrozen(0);
                data.managedFrostTicks = 0;
                TemperatureEffects.whisper(player, data, "leather_boots_snow", 0xB8E0F8, 2400, false, false);
            } else {
                hazardOffset -= 16.0;
                hazardSpeed = 3.6;
                if (data.bodyTemp >= 36.2) {
                    player.setTicksFrozen(Math.min(player.getTicksFrozen(), 10));
                }
            }
        }
        if (player.getVehicle() instanceof Strider && isNether) {
            hazardOffset -= 3.5;
        }
        if (data.corpseRunGrace && directHazardTouch) {
            data.corpseRunGrace = false;
            data.graceTicks = 0;
        }
        data.dbgHazardOffset = hazardOffset;

        double rawPerceived = roughAir + acclimEffect + alcoholFeel + hazardOffset;
        double perceivedAmbient = rawPerceived;

        if (!inRealWater && (data.cachedCampfireProx > 0.45 || data.cachedStoveProx > 0.45) && perceivedAmbient < 15.8) {
            perceivedAmbient = 15.8; // Hugging a lit campfire/stove ALWAYS rescues you!
        }
        if (!player.isInLava() && data.cachedLavaProx > 0.30) {
            double maxLavaFloor = rx.lavaBehindGlass ? 27.5 : 52.0;
            double lavaFloor = Mth.lerp(Mth.clamp((data.cachedLavaProx - 0.30) / 0.55, 0.0, 1.0),
                    rx.lavaBehindGlass ? 20.0 : 37.5, maxLavaFloor);
            if (perceivedAmbient < lavaFloor) perceivedAmbient = lavaFloor;
        }
        if (!Double.isFinite(perceivedAmbient)) perceivedAmbient = 20.0;
        px.dbgRescueDelta = perceivedAmbient - rawPerceived;
        data.dbgPerceivedAmbient = perceivedAmbient;

        // 21. Core Temperature Target Curve (natural decimal math + symmetric preset scaling!)
        double presetCurve = preset.heatCurveScale;
        double heatCurveMult = TemperatureConfig.COMMON.heatCurveStrength.get() * presetCurve;
        double rawTarget;
        if (perceivedAmbient >= COMFORT_LOW_C && perceivedAmbient <= COMFORT_HIGH_C) {
            rawTarget = Mth.lerp((perceivedAmbient - COMFORT_LOW_C) / (COMFORT_HIGH_C - COMFORT_LOW_C), 36.6, 37.4);
        } else if (perceivedAmbient < COMFORT_LOW_C) {
            rawTarget = 36.6 - Math.pow((COMFORT_LOW_C - perceivedAmbient) / COLD_DIVISOR, COLD_EXPONENT) * presetCurve;
        } else {
            rawTarget = 37.4 + Math.pow((perceivedAmbient - COMFORT_HIGH_C) / HEAT_DIVISOR, HEAT_EXPONENT) * heatCurveMult;
        }
        double armorStab = Mth.clamp(data.armorColdBonus * 0.015, 0.0, 0.12);
        double targetCore = Mth.lerp(armorStab, rawTarget, TemperatureState.NEUTRAL_C);
        if (hasSky && !undergroundCave) {
            // Subtle authentic circadian wave: lowest ~4:30 AM (22500), highest ~4:30 PM (10500)
            targetCore += -0.08 + Math.sin(((dayTick - 4500L) / 24000.0) * Math.PI * 2.0) * 0.28;
        }

        double thirstRatio = TemperatureCompat.pollThirstRatioAndDrinkCheck(player, data, inRain);
        boolean starving = player.getFoodData().getFoodLevel() <= 4;
        boolean dehydrated = thirstRatio < 0.30;

        if (inRealWater && player.hasEffect(MobEffects.CONDUIT_POWER)) {
            targetCore = Mth.clamp(targetCore, 36.2, 37.6);
            TemperatureEffects.whisper(player, data, "conduit_steady", 0x76E4E8, 3600, false, false);
        }

        if (data.mealTicks > 0 && targetCore < 37.5) {
            targetCore += data.hotMealFresh ? 0.90 : 0.55;
        }
        if (data.foodBuffTicks > 0) {
            data.foodBuffTicks--;
            targetCore += data.foodBuffTemp;
            if (data.foodBuffTicks == 0) {
                if (data.spicyPhase2Ticks > 0) {
                    data.setFoodBuff(5, -0.95, data.spicyPhase2Ticks);
                    data.spicyPhase2Ticks = 0;
                    data.setScenarioMoment("spicy_sweat", 70);
                    TemperatureEffects.whisper(player, data, "spicy_sweat", 0x7CD8E8, 900, false, false);
                } else {
                    data.foodBuffTemp = 0.0;
                    data.foodBuffKind = 0;
                }
            }
        }
        if (data.bedWarmthTicks > 0 && targetCore < 36.8) targetCore = Mth.lerp(0.65, targetCore, 37.0);
        if ((heatedBath || data.cachedSauna) && targetCore < 37.2) targetCore = Mth.lerp(0.50, targetCore, 37.2);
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

        // Sauna / Steam drying buffer (kept strictly separate from CF_SAUNA outdoor badge!)
        boolean saunaDryingBuffer = !inRealWater && data.wetness > 0.30
                && (data.cachedSauna || radStrong >= 3.0 || radDom >= 3.0)
                && data.bodyTemp < 39.2 && targetCore > 37.6;
        if (saunaDryingBuffer) {
            targetCore = Mth.lerp(0.55, targetCore, 37.6);
        }

        targetCore = Mth.clamp(targetCore, 27.0, 43.8);
        if (player.hasEffect(MobEffects.FIRE_RESISTANCE) && targetCore > 38.8) targetCore = 38.8;
        if (!Double.isFinite(targetCore)) targetCore = TemperatureState.NEUTRAL_C;
        data.targetTemp = targetCore;

        // 22. Thermal Inertia — gentler mild drift, snappy danger, 2.25x recovery toward comfort!
        double diff = targetCore - data.bodyTemp;
        double baseRate;
        if (Math.abs(diff) < 1.8 && data.bodyTemp >= 35.8 && data.bodyTemp <= 38.0) {
            baseRate = 0.038 + Math.abs(diff) * 0.019;
        } else if (data.bodyTemp >= 36.0 && data.bodyTemp <= 37.8) {
            baseRate = 0.062 + Math.min(0.085, Math.abs(diff) * 0.020);
        } else {
            baseRate = 0.052 + Math.min(0.082, Math.abs(diff) * 0.017);
        }

        double comfortRecBoost = 1.0 + Math.min(0.45, data.cachedComfortScore * 0.042);
        if ((data.bodyTemp < 36.4 && diff > 0) || (data.bodyTemp > 37.6 && diff < 0)) {
            baseRate *= 2.25 * (diff > 0 && roomEnclosed ? comfortRecBoost : 1.0);
        }
        if (warmingHandsNow && diff > 0) baseRate *= (huddle ? 1.65 : 1.35);
        if (inRealWater && !heatedBath && diff < 0) baseRate *= (1.90 * (1.0 - data.divingInsulation * 0.45));
        if (starving && diff < 0) baseRate *= 1.25;
        if (dehydrated && diff > 0) baseRate *= 1.25;
        if (data.afterdropTicks > 0 && diff > 0) baseRate *= 0.45;
        if (TemperatureConfig.COMMON.enableAcclimatization.get()) {
            if (data.acclimation < -0.25 && diff > 0 && perceivedAmbient > 25.0) baseRate *= 1.0 + (-data.acclimation * 0.30);
            else if (data.acclimation > 0.25 && diff < 0 && perceivedAmbient < 17.0) baseRate *= 1.0 + (data.acclimation * 0.30);
        }
        if (data.shockTicks > 0 && ((data.shockSign < 0 && diff < 0) || (data.shockSign > 0 && diff > 0))) baseRate *= 1.35;
        if (data.alcoholTicks > 0 && diff < 0 && perceivedAmbient < 8.0) baseRate *= 1.35;
        baseRate *= hazardSpeed * TemperatureConfig.COMMON.tempChangeSpeedMultiplier.get() * preset.speedScale;

        if (data.graceTicks > 0) {
            data.graceTicks--;
            if (hazardSpeed <= 1.1) baseRate *= (data.corpseRunGrace ? 0.20 : 0.35);
            if (data.graceTicks == 0) {
                data.corpseRunGrace = false;
                if (!data.graceEndedAnnounced) {
                    data.graceEndedAnnounced = true;
                    TemperatureEffects.whisper(player, data, "grace_period_end", 0xC8D4E0, 6000, false, false);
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

        // 23. 3-Stage Soft Escalation Ramp (PAUSED/DECAYS during graceTicks > 0!)
        int rampTicks = preset.rampSeconds * 20;
        if (data.graceTicks > 0) {
            data.coldEscalationTicks = Math.max(0, data.coldEscalationTicks - 2);
            data.heatEscalationTicks = Math.max(0, data.heatEscalationTicks - 2);
        } else if (data.bodyTemp < 34.0) {
            data.coldEscalationTicks = Math.min(rampTicks + 100, data.coldEscalationTicks + 1);
            data.heatEscalationTicks = Math.max(0, data.heatEscalationTicks - 4);
        } else if (data.bodyTemp >= 40.0) {
            data.heatEscalationTicks = Math.min(rampTicks + 100, data.heatEscalationTicks + 1);
            data.coldEscalationTicks = Math.max(0, data.coldEscalationTicks - 4);
        } else {
            data.coldEscalationTicks = Math.max(0, data.coldEscalationTicks - 3);
            data.heatEscalationTicks = Math.max(0, data.heatEscalationTicks - 3);
        }

        if (data.bodyTemp < 31.2) data.escalationStage = 3;
        else if (data.bodyTemp < 34.0 && data.coldEscalationTicks >= rampTicks) data.escalationStage = 2;
        else if (data.bodyTemp <= 35.6) data.escalationStage = 1;
        else if (data.bodyTemp >= 40.8) data.escalationStage = 6;
        else if (data.bodyTemp >= 40.0 && data.heatEscalationTicks >= rampTicks) data.escalationStage = 5;
        else if (data.bodyTemp >= 38.4) data.escalationStage = 4;
        else data.escalationStage = 0;

        // Subtle vanilla frost-border sync (<= 120 ticks -> ZERO double freeze damage!)
        if (!player.isInPowderSnow) {
            if (data.bodyTemp < 31.2) {
                int targetFrost = (int) Mth.clamp((31.2 - data.bodyTemp) * 40.0 + 35.0, 35.0, 120.0);
                if (player.getTicksFrozen() < targetFrost) {
                    player.setTicksFrozen(targetFrost);
                    data.managedFrostTicks = targetFrost;
                }
            } else if (data.managedFrostTicks > 0) {
                if (player.getTicksFrozen() <= data.managedFrostTicks) {
                    player.setTicksFrozen(0);
                }
                data.managedFrostTicks = 0;
            }
        }

        // 24. Physiological hysteresis, Hints, Second Wind & damp-pause Valheim Rested charging
        TemperatureState curState = TemperatureState.fromCelsius(data.bodyTemp);
        double sweatEnter = (data.acclimation > 0.35) ? SWEAT_ENTER_ADAPT_C : SWEAT_ENTER_C;
        if (curState == TemperatureState.SEVERE_HYPOTHERMIA || curState == TemperatureState.CRITICAL_HYPOTHERMIA) {
            px.shiverActiveHyst = false;
        } else if (data.bodyTemp < SHIVER_ENTER_C) {
            px.shiverActiveHyst = true;
        } else if (data.bodyTemp > SHIVER_EXIT_C) {
            px.shiverActiveHyst = false;
        }

        if (curState.isAnhidrotic()) {
            px.sweatActiveHyst = false;
        } else if (data.bodyTemp >= sweatEnter) {
            px.sweatActiveHyst = true;
        } else if (data.bodyTemp < SWEAT_EXIT_C) {
            px.sweatActiveHyst = false;
        }

        boolean shivNow = px.shiverActiveHyst;
        boolean sweatNow = px.sweatActiveHyst;
        boolean anhidNow = curState.isAnhidrotic();

        if (shivNow && !data.prevShivering) {
            if (!data.seenColdHint && TemperatureConfig.COMMON.enableFirstTimeTips.get()) {
                data.seenColdHint = true;
                TemperatureData.sendWhisper(player, "foliostemperature.tip.first_cold", 0xA8DCFF, true, false);
            } else {
                TemperatureEffects.whisper(player, data, "shivering_start", 0x7BC4FF, 1600, false, false);
            }
        }
        if (sweatNow && !data.prevSweating) {
            if (!data.seenHeatHint && TemperatureConfig.COMMON.enableFirstTimeTips.get()) {
                data.seenHeatHint = true;
                TemperatureData.sendWhisper(player, "foliostemperature.tip.first_heat", 0xFFB870, true, false);
            } else {
                TemperatureEffects.whisper(player, data, "sweating_start", 0xF09B54, 1600, false, false);
            }
        }
        if (anhidNow && !data.prevAnhidrotic) {
            TemperatureEffects.whisper(player, data, "anhidrosis_dry", 0xFF6050, 2000, false, false);
        }
        if (data.bodyTemp < 31.0 && oldTemp >= 31.0) {
            TemperatureEffects.whisper(player, data, "paradoxical_warmth", 0xD2EAFF, 6000, false, false);
        }
        data.prevShivering = shivNow;
        data.prevSweating = sweatNow;
        data.prevAnhidrotic = anhidNow;

        // Suppress cold hunger drain by strong domestic heat too (furnace/stove/blaze burner!)
        data.warmingSuppressesDrain = warmingHandsNow
                || ((radStrong >= 4.0 || radDom >= 4.0 || radLava >= 4.0) && data.bodyTemp < 36.2);

        if (data.cachedBurningNow || player.isInLava() || curState.isAnhidrotic()
                || curState == TemperatureState.CRITICAL_HYPOTHERMIA
                || curState == TemperatureState.SEVERE_HYPOTHERMIA) {
            if (data.comfortType == 1 || data.comfortType == 3 || data.comfortType == 4) {
                data.clearComfort();
            }
            data.hadSevereStress = curState == TemperatureState.CRITICAL_HYPOTHERMIA
                    || curState == TemperatureState.SEVERE_HYPOTHERMIA
                    || curState.isAnhidrotic();
        }

        if (data.bodyTemp < 35.8) data.hadColdStress = true;
        if (data.bodyTemp > 38.2) data.hadHeatStress = true;

        if (data.hadSevereStress && data.bodyTemp >= 36.5 && data.bodyTemp <= 37.4 && !data.cachedBurningNow) {
            data.hadSevereStress = false;
            if (TemperatureConfig.COMMON.enableComfortRewards.get()) {
                data.secondWindTicks = 400;
                playSound(level, pos, SoundEvents.PLAYER_LEVELUP, 0.20f, 1.35f);
                TemperatureEffects.whisper(player, data, "second_wind", 0x8CE8B8, 2400, false, false);
            }
        }

        // Valheim-style Home Comfort -> Portable Rested buff (damp-pause instead of wiping progress!)
        boolean stuffyBlock = data.indoorHeatBuildup > 0.60;
        boolean baseHomeOk = TemperatureConfig.COMMON.enableComfortRested.get()
                && (data.shelterKind == ShelterKind.INDOORS || data.shelterKind == ShelterKind.LARGE_HALL)
                && data.cachedRoomVolume >= 12
                && data.cachedComfortScore >= 1
                && !stuffyBlock && !data.cachedBurningNow
                && data.bodyTemp >= 35.8 && data.bodyTemp <= 37.9;
        if (baseHomeOk && data.wetness <= 0.25) {
            int baseCharge = (localRaining || isStorm) ? 160 : 300;
            if (data.cachedJukeboxPlaying) baseCharge = (int) (baseCharge * 0.65);
            data.comfortChargeTarget = Math.max(80, baseCharge);
            data.comfortChargeTicks = Math.min(data.comfortChargeTarget, data.comfortChargeTicks + 1);
            if (data.comfortChargeTicks >= data.comfortChargeTarget) {
                int stormBonus = isStorm ? 120 : 0;
                int sec = (int) Math.round((180 + data.cachedComfortScore * 54 + stormBonus) * preset.comfortScale);
                int earnedTicks = sec * 20;
                if (earnedTicks > data.restedTicks) {
                    boolean fresh = data.restedTicks == 0;
                    data.restedTicks = earnedTicks;
                    data.restedMaxTicks = earnedTicks;
                    if (fresh) {
                        playSound(level, pos, SoundEvents.EXPERIENCE_ORB_PICKUP, 0.22f, 1.25f);
                        TemperatureEffects.whisper(player, data, "rested_earned", 0xF5D488, 3600, false, false);
                    }
                }
            }
        } else if (baseHomeOk && data.wetness <= 0.42 && hasDomesticWarmth) {
            // Pause gently while drying off indoors near a hearth!
        } else {
            data.comfortChargeTicks = Math.max(0, data.comfortChargeTicks - 2);
        }

        // Comfort Streak
        if (TemperatureConfig.COMMON.enableComfortStreaks.get()
                && data.graceTicks == 0 && !stuffyBlock && !data.cachedBurningNow
                && data.bodyTemp >= 36.5 && data.bodyTemp <= 37.4) {
            data.comfortStreakTicks = Math.min(2400, data.comfortStreakTicks + 1);
            if (data.comfortStreakTicks >= 1200 && !data.comfortStreakActive) {
                data.comfortStreakActive = true;
                TemperatureEffects.whisper(player, data, "comfort_streak", 0x8CE8A8, 3600, false, false);
            }
        } else {
            data.comfortStreakTicks = Math.max(0, data.comfortStreakTicks - (stuffyBlock ? 12 : 4));
            if (data.comfortStreakTicks == 0) data.comfortStreakActive = false;
        }

        // Home / Rainy / Snowy / Storm Hearth
        if (TemperatureConfig.COMMON.enableComfortRewards.get() && !data.cachedBurningNow && !stuffyBlock) {
            if (data.cachedStormHearth) {
                if (data.comfortType == 0 || data.comfortTicks < 100) data.setComfort(3, (int) (460 * preset.comfortScale));
                TemperatureEffects.whisper(player, data, "storm_hearth", 0xFFD478, 3000, false, false);
            } else if (data.cachedHomeHearth) {
                if (data.comfortType == 0 || data.comfortTicks < 100) data.setComfort(3, (int) (420 * preset.comfortScale));
                if (!TemperatureEffects.tryEasterEgg(player, data, "ee_calcifer", 0xFFC868, 0.08, 16000)) {
                    TemperatureEffects.whisper(player, data, "home_hearth", 0xF5C87A, 3200, false, false);
                }
            } else if (rainyHearth) {
                if (data.comfortType == 0 || data.comfortTicks < 100) data.setComfort(3, (int) (380 * preset.comfortScale));
                if (!TemperatureEffects.tryEasterEgg(player, data, "ee_stardew", 0xF0C878, 0.10, 14000)) {
                    TemperatureEffects.whisper(player, data, "rainy_hearth", 0xF0BE6E, 2600, false, false);
                }
            } else if (snowyHearth) {
                if (data.comfortType == 0 || data.comfortTicks < 100) data.setComfort(4, (int) (380 * preset.comfortScale));
                TemperatureEffects.whisper(player, data, "snowy_hearth", 0xD2EAFF, 2600, false, false);
            }

            if (data.hadColdStress && data.bodyTemp >= 36.1) {
                data.hadColdStress = false;
                if (hasDomesticWarmth) {
                    data.setComfort(1, (int) (560 * preset.comfortScale));
                    TemperatureEffects.whisperVariant(player, data, "hearth_warmth", "hearth_warmth_2", 0xF0AE5A, 1500);
                }
            } else if (data.hadHeatStress && data.bodyTemp <= 37.8) {
                data.hadHeatStress = false;
                if (shaded || data.wetness > 0.2) {
                    data.setComfort(2, (int) (520 * preset.comfortScale));
                    TemperatureEffects.whisper(player, data, "refreshed", 0x62E6D2, 1500, false, false);
                }
            }
        }

        if (isNether && radSoulCool >= 3.0) {
            TemperatureEffects.tryEasterEgg(player, data, "ee_nether_ac", 0x7CE8FF, 0.14, 14000);
        } else if (radSoulCool >= 2.0 && !inRealWater) {
            TemperatureEffects.whisper(player, data, "soul_flame", 0x6CE4FF, 2600, false, false);
        }

        // Cause Flags Bitmask (FIXED: CF_SOUL_COOL precedence, CF_SAUNA outdoor leak, sunHeatingActive!)
        int cf = 0;
        if (!inRealWater && data.wetness > 0.22 && shelteredAmbient < 18.0) cf |= CF_WET_CHILL;
        if (!inRealWater && data.dbgWindChillDelta <= -2.0) cf |= CF_WIND_CHILL;
        if (px.sunHeatingActive) cf |= CF_SUN_ARMOR;
        if (deepColdDive) cf |= CF_DEEP_DIVE;
        if (inRealWater && data.aquiferWater) cf |= CF_AQUIFER;
        if (inRealWater && data.hydroVentProx > 0.15) cf |= CF_HYDRO_VENT;
        if (data.cachedSauna) cf |= CF_SAUNA;
        if (inRealWater && data.hasDivingArmor) cf |= CF_DIVING_INSUL;
        if (data.residualWarmthTicks > 0) cf |= CF_RESIDUAL_WARM;
        else if (data.residualCoolthTicks > 0) cf |= CF_RESIDUAL_COOL;
        if (data.mealTicks > 0 && data.hotMealFresh) cf |= CF_HOT_MEAL_FRESH;
        if (data.adrenalineTicks > 0) cf |= CF_ADRENALINE;
        if (data.cachedStormHearth) cf |= CF_STORM_HEARTH;
        if (radSoulCool >= 1.5 || soulHeldOrWorn || (inRealWater && rx.soulBubbleProx > 0.25)) cf |= CF_SOUL_COOL;
        if (data.secondWindTicks > 0 || data.rainReliefTicks > 0) cf |= CF_SECOND_WIND;
        if (data.escalationStage >= 4) cf |= CF_APPETITE_LOSS;
        if ((data.escalationStage == 2 || data.escalationStage == 3) && data.adrenalineTicks == 0) cf |= CF_STIFF_FINGERS;
        if (heatedBath || data.hotSpringSoakTicks >= 160) cf |= CF_SPA;
        if (data.restedTicks > 0) cf |= CF_RESTED;
        data.causeFlags = cf;

        boolean holdingFishingRod = TemperatureCatalog.isFishingRodItem(mainHand)
                || TemperatureCatalog.isFishingRodItem(offHand);
        boolean holdingBed = mainHand.is(ItemTags.BEDS) || offHand.is(ItemTags.BEDS);

        if (!warmingHandsNow && !heatedBath && !data.cachedSauna && px.postWakeQuietTicks == 0) {
            contextualWhispers(player, data, rx, bc, isNether, isEnd, hasSky, localRaining, localSnowing, isStorm,
                    inWater, inVessel, sunGlareWave, dayTick, outdoorAmbient, y, stillOrCrouch, hasRealCampfire, holdingBed);
        }

        data.scenarioKey = resolveScenarioKey(player, data, rx, bc, inWater, inRealWater, heatedBath, inRain, inSnow,
                localRaining, localSnowing, isStorm, isNether, isEnd, dayTick, sunGlareWave, outdoorAmbient, y,
                heldNet, rainyHearth, snowyHearth, warmingHandsNow, hasRealCampfire, radSoulCool,
                leakPull, huddle, holdingFishingRod, deepColdDive, frontOffset, shaded);

        data.envBadgeId = computeEnvBadgeId(data, inWater, isNether, isEnd);
        data.effectHintKey = computeEffectHintKey(player, data, curState);
        data.wasOnFire = currentlyOnFire;

        // Sparse ambient particles (breath vapor, sweat stops in anhidrosis, steam, ice sparks)
        if (TemperatureConfig.COMMON.enableParticles.get()) {
            boolean coldAirBreath = ((undergroundCave ? shelteredAmbient : outdoorAmbient) < 5.0)
                    && !inWater && !isNether && data.shelterKind != ShelterKind.INDOORS;
            if ((data.bodyTemp < 34.8 || coldAirBreath) && !data.warmingSuppressesDrain && player.tickCount % 36 == 0) {
                Vec3 look = player.getLookAngle();
                level.sendParticles(ParticleTypes.CLOUD, player.getX() + look.x * 0.35,
                        player.getEyeY() - 0.12, player.getZ() + look.z * 0.35, 1, 0.04, 0.02, 0.04, 0.008);
            } else if (sweatNow && player.tickCount % 26 == 0) {
                level.sendParticles(ParticleTypes.FALLING_WATER, player.getX(),
                        player.getEyeY() - 0.05, player.getZ(), 1, 0.18, 0.05, 0.18, 0.01);
            } else if (data.wetness > 0.22 && !inWater
                    && (data.cachedCampfireProx > 0.28 || data.cachedLavaProx > 0.28 || data.cachedStoveProx > 0.28)
                    && player.tickCount % 16 == 0) {
                level.sendParticles(ParticleTypes.CLOUD, player.getX(),
                        player.getY() + 0.9, player.getZ(), 1, 0.22, 0.25, 0.22, 0.015);
            } else if (!isRiding && player.isSprinting() && data.cachedFloorConduction <= -2.0 && player.tickCount % 8 == 0) {
                level.sendParticles(ParticleTypes.SNOWFLAKE, player.getX(), player.getY() + 0.08, player.getZ(),
                        2, 0.2, 0.02, 0.2, 0.02);
            }
        }
    }

    // ==================== ARMOR & ENCHANTMENT CACHE ====================

    private static int getEnchantLevelSafe(ServerLevel level, ItemStack stack, ResourceKey<Enchantment> key) {
        try {
            Optional<Holder.Reference<Enchantment>> holder = level.registryAccess()
                    .registryOrThrow(Registries.ENCHANTMENT).getHolder(key);
            return holder.map(stack::getEnchantmentLevel).orElse(0);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    public static void updateArmorAndEnchantments(ServerPlayer player, ServerLevel level, PlayerTempData data) {
        double cold = 0.0, metal = 0.0, netherShield = 0.0, windBlock = 0.0, sunShade = 0.0;
        double wetRet = 0.0, metalWetChill = 0.0, diveInsul = 0.0, albedo = 0.0;
        int fireProtSum = 0, frostWalkerLvl = 0, respirationLvl = 0;
        boolean cardboard = false, leatherBoots = false, woolOrLeatherBoots = false;
        boolean frostHelmet = false, crocChest = false, roadrunner = false, turtle = false, spikedTurtle = false;
        boolean anyDiving = false;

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

            String id = BuiltInRegistries.ITEM.getKey(st.getItem()).toString().toLowerCase(Locale.ROOT);
            double w = weights[i];

            DyedItemColor dyed = st.get(DataComponents.DYED_COLOR);
            if (dyed != null) {
                int rgb = dyed.rgb();
                int r = (rgb >> 16) & 0xFF, g = (rgb >> 8) & 0xFF, b = rgb & 0xFF;
                double lum = (0.299 * r + 0.587 * g + 0.114 * b) / 255.0;
                if (lum > 0.80) albedo -= 0.35;
                else if (lum < 0.20) albedo += 0.35;
            }

            if (TemperatureCompat.isCreateLoaded() && id.startsWith("create:")) {
                if (TemperatureCatalog.isCreateDivingId(id)) {
                    anyDiving = true;
                    diveInsul += 0.22 * (slots[i] == EquipmentSlot.CHEST ? 1.2 : 1.0);
                    windBlock += 0.10 * w;
                    if (id.contains("netherite")) {
                        cold += 0.25 * w;
                        netherShield += 0.70 * w;
                        metal += 0.40 * w;
                    } else {
                        metal += 0.45 * w;
                    }
                    continue;
                }
                if (id.contains("cardboard_")) {
                    cardboard = true;
                    cold += 0.55 * w;
                    windBlock += 0.06 * w;
                    wetRet += 0.30 * w;
                    continue;
                }
            }

            if (TemperatureCompat.isStarcatcherLoaded() && id.startsWith("starcatcher:")
                    && id.contains("fisherman") && id.contains("hat")) {
                sunShade += 2.2;
                continue;
            }

            if (st.is(Items.CARVED_PUMPKIN)) {
                windBlock += 0.08;
                sunShade += 0.8;
                continue;
            }

            if (st.is(Items.TURTLE_HELMET)) {
                turtle = true;
                sunShade += 1.6;
                diveInsul += 0.20;
                continue;
            }

            if (!(st.getItem() instanceof ArmorItem armor)) continue;
            List<String> t = TemperatureCatalog.tokenize(id);

            if (TemperatureCompat.isAlexsMobsLoaded() && id.startsWith("alexsmobs:")) {
                if (id.contains("froststalker_helmet")) { frostHelmet = true; continue; }
                if (id.contains("crocodile_chestplate")) { crocChest = true; windBlock += 0.06 * w; continue; }
                if (id.contains("roadrunner_boots")) { roadrunner = true; continue; }
                if (id.contains("sombrero")) { sunShade += 2.6; continue; }
                if (id.contains("rocky_chestplate")) { sunShade += 0.8; windBlock += 0.08 * w; continue; }
                if (id.contains("spiked_turtle_shell")) {
                    spikedTurtle = true; sunShade += 1.8; diveInsul += 0.22; continue;
                }
                if (id.contains("frontier_cap")) {
                    cold += 1.8; windBlock += 0.10; wetRet += 0.25; continue;
                }
            }

            if (TemperatureCatalog.isInsulatingArmor(armor, t)) {
                cold += 1.15 * w;
                windBlock += 0.08 * w;
                wetRet += 0.24 * w;
                if (slots[i] == EquipmentSlot.HEAD && armor.getMaterial().is(ArmorMaterials.LEATHER)) sunShade += 2.1;
                if (slots[i] == EquipmentSlot.FEET) {
                    leatherBoots = armor.getMaterial().is(ArmorMaterials.LEATHER);
                    woolOrLeatherBoots = true;
                }
            } else if (armor.getMaterial().is(ArmorMaterials.NETHERITE)) {
                cold += 0.20 * w;
                windBlock += 0.10 * w;
                metal += 0.45 * w;
                netherShield += 0.70 * w;
                metalWetChill += 0.40 * w;
            } else if (armor.getMaterial().is(ArmorMaterials.IRON)) {
                windBlock += 0.09 * w;
                metal += 0.50 * w;
                metalWetChill += 0.55 * w;
            } else if (armor.getMaterial().is(ArmorMaterials.GOLD)) {
                windBlock += 0.06 * w;
                metal += 0.38 * w;
                metalWetChill += 0.45 * w;
            } else if (armor.getMaterial().is(ArmorMaterials.CHAIN)) {
                windBlock += 0.02 * w;
                metal += 0.25 * w;
                metalWetChill += 0.30 * w;
            }
        }

        data.armorColdBonus = cold;
        data.armorMetalSunHeat = metal;
        data.armorNetherShield = netherShield;
        data.armorSunShade = sunShade;
        data.armorWindBlock = Mth.clamp(windBlock, 0.0, 0.52);
        data.armorWetRetention = Mth.clamp(wetRet, 0.0, 1.0);
        data.armorMetalWetChill = Mth.clamp(metalWetChill, 0.0, 2.5);
        data.divingInsulation = Mth.clamp(diveInsul, 0.0, 0.72);
        data.dyedSunAlbedo = Mth.clamp(albedo, -1.0, 1.0);
        data.hasCardboardArmor = cardboard;
        data.hasInsulatedBoots = leatherBoots;
        data.hasLeatherOrWoolBoots = woolOrLeatherBoots;
        data.hasFroststalkerHelmet = frostHelmet;
        data.hasCrocodileChestplate = crocChest;
        data.hasRoadrunnerBoots = roadrunner;
        data.hasTurtleHelmet = turtle;
        data.hasSpikedTurtle = spikedTurtle;
        data.hasDivingArmor = anyDiving;
        data.fireProtSumCached = fireProtSum;
        data.frostWalkerLvlCached = frostWalkerLvl;
        data.respirationLvlCached = respirationLvl;
        data.enchantHeatShield = Math.min(4.0, fireProtSum * 0.28);
        data.enchantColdComfort = Math.min(1.8, frostWalkerLvl * 0.6) + Math.min(1.5, respirationLvl * 0.5);
    }

    // ==================== WHISPERS & EASTER EGGS ====================

    private static void contextualWhispers(ServerPlayer player, PlayerTempData data, RoomExtra rx,
                                           BiomeClimate bc, boolean isNether, boolean isEnd, boolean hasSky,
                                           boolean localRaining, boolean localSnowing, boolean isStorm,
                                           boolean inWater, boolean inVessel, double sunWave, long dayTick,
                                           double outdoorAmbient, int y, boolean still, boolean hasRealCampfire,
                                           boolean holdingBed) {
        if (data.loginTicks < 140 || inWater) return;

        if (isNether && holdingBed) {
            TemperatureEffects.tryEasterEgg(player, data, "ee_nether_bed", 0xFF8852, 0.30, 16000);
        }
        if (inVessel && bc.baseAmbientC() < 0.0 && data.lastWindFactor > 0.35) {
            TemperatureEffects.tryEasterEgg(player, data, "ee_shiver_timbers", 0xA8DCFF, 0.14, 14000);
        }
        if (data.acclimation <= -0.45 && (localSnowing || bc.glacial())) {
            TemperatureEffects.tryEasterEgg(player, data, "ee_frozen", 0xC4EAFF, 0.12, 18000);
        }
        if (localSnowing && still && dayTick > 13500L && data.shelterKind == ShelterKind.OPEN) {
            TemperatureEffects.tryEasterEgg(player, data, "ee_blade_runner", 0xB8D4F5, 0.12, 16000);
        }

        if (player.hasEffect(MobEffects.FIRE_RESISTANCE) && data.bodyTemp >= 38.2) {
            TemperatureEffects.whisper(player, data, "fire_res_shield", 0xF2C84B, 3000, false, false);
        }
        if (data.cachedFanKind == 1) TemperatureEffects.whisper(player, data, "create_fan_hot", 0xFF9844, 2400, false, false);
        else if (data.cachedFanKind == 3) TemperatureEffects.whisper(player, data, "create_fan_ice", 0x8CE0FF, 2400, false, false);
        else if (data.cachedFanKind == 2) TemperatureEffects.whisper(player, data, "create_fan_mist", rx.steamFanMist ? 0xF5D8B8 : 0x7ADCF0, 2400, false, false);
        else if (data.cachedFanKind == 5) TemperatureEffects.whisper(player, data, "create_fan_soul", 0x74E4FF, 2400, false, false);

        if (data.cachedAmethystGeode && data.shelterKind == ShelterKind.CAVE) {
            TemperatureEffects.whisper(player, data, "amethyst_geode", 0xD2AEFF, 3800, false, false);
        }
        if (data.cachedLavaProx > 0.28 && !rx.lavaBehindGlass) {
            if (isNether && TemperatureEffects.tryEasterEgg(player, data, "ee_cast_it", 0xFF8C38, 0.10, 14000)) return;
            TemperatureEffects.whisperVariant(player, data, "lava_heat", "lava_heat_2", 0xFF9638, 2200);
            return;
        }
        if (data.cachedHasNetherPortal) {
            TemperatureEffects.whisper(player, data, "nether_portal_ripple", 0xC89CFF, 3800, false, false);
        }
        if ((data.cachedHasShade || data.cachedSunShadow) && !isNether && !isEnd && bc.baseAmbientC() > 26.0 && sunWave > 0.25) {
            if (!TemperatureEffects.tryEasterEgg(player, data, "ee_crema_summer", 0xF2D492, 0.08, 16000)) {
                TemperatureEffects.whisperVariant(player, data, "tree_shade", "tree_shade_2", 0xA8DFB0, 3200);
            }
            return;
        }
        if (bc.beach() && outdoorAmbient > 25.0 && data.lastWindFactor > 0.35) {
            TemperatureEffects.tryEasterEgg(player, data, "ee_julio_beach", 0xF5D498, 0.10, 16000);
        }
        if (data.shelterKind == ShelterKind.INDOORS && data.bodyTemp < 35.0) {
            TemperatureEffects.tryEasterEgg(player, data, "ee_five_blankets", 0xA8D4FF, 0.14, 14000);
        }
        if (data.shelterKind == ShelterKind.INDOORS && data.cachedTorch && data.cachedHasLitHeatSource && !hasRealCampfire) {
            TemperatureEffects.tryEasterEgg(player, data, "ee_hollow_knight", 0xF2D8A2, 0.08, 16000);
        }
        if (isNether) {
            TemperatureEffects.whisper(player, data, bc.soulNether() ? "nether_soul_draft"
                    : (bc.warpedNether() ? "nether_warped" : "nether_heat"), 0xEE7848, 3600, false, false);
            return;
        }
        if (isEnd) {
            TemperatureEffects.whisper(player, data, bc.endSulfur() ? "end_sulfur_vent"
                    : (bc.endSmall() ? "end_island_gust" : "end_void_chill"), 0xC4A8EE, 3600, false, false);
            return;
        }
        if (hasSky && !localRaining && !localSnowing) {
            if (bc.desert() && sunWave > 0.35 && data.shelterKind == ShelterKind.OPEN) {
                if (TemperatureEffects.tryEasterEgg(player, data, "ee_mojave", 0xF5C878, 0.12, 16000)) return;
                if (TemperatureEffects.tryEasterEgg(player, data, "ee_dune", 0xF2C274, 0.10, 16000)) return;
                TemperatureEffects.whisper(player, data, "desert_dry_heat", 0xF0C070, 3600, false, false);
            } else if (dayTick >= 5500L && dayTick <= 7000L && bc.baseAmbientC() >= 18.0 && bc.baseAmbientC() <= 24.0) {
                TemperatureEffects.tryEasterEgg(player, data, "ee_praise_sun", 0xFFE27A, 0.10, 16000);
            } else if (dayTick < 1600L && outdoorAmbient < 4.0) {
                if (!TemperatureEffects.tryEasterEgg(player, data, "ee_frieren", 0xCFE8FF, 0.12, 16000)) {
                    TemperatureEffects.whisper(player, data, "snowy_morning", 0xCFE8FF, 3600, false, false);
                }
            } else if (dayTick >= 16500L && dayTick <= 19500L && outdoorAmbient < 4.0 && data.shelterKind == ShelterKind.OPEN) {
                if (!TemperatureEffects.tryEasterEgg(player, data, "ee_shining", 0xA8C8EE, 0.10, 16000)) {
                    TemperatureEffects.whisper(player, data, "moonlit_chill", 0xA8C0E8, 3600, false, false);
                }
            } else if (y > 125 && outdoorAmbient < 4.0 && data.shelterKind == ShelterKind.OPEN) {
                if (!TemperatureEffects.tryEasterEgg(player, data, "ee_whiterun", 0xB8D8F2, 0.12, 16000)) {
                    TemperatureEffects.whisper(player, data, "mountain_thin_air", 0xB8D4E8, 3200, false, false);
                }
            }
        }
    }

    // ==================== SCENARIO KEY RESOLVER (FIXED COLD_SNAP + PRIORITY SHADOWING!) ====================

    private static String resolveScenarioKey(ServerPlayer player, PlayerTempData data, RoomExtra rx,
                                               BiomeClimate bc, boolean inWater, boolean inRealWater,
                                               boolean heatedBath, boolean inRain, boolean inSnow,
                                               boolean localRaining, boolean localSnowing, boolean isStorm,
                                               boolean isNether, boolean isEnd, long dayTick,
                                               double sunWave, double outdoorAmbient, int y,
                                               double heldNet, boolean rainyHearth, boolean snowyHearth,
                                               boolean warmingHandsNow, boolean hasRealCampfire,
                                               double radSoulCool, double leakPull, boolean huddle,
                                               boolean holdingFishingRod, boolean deepColdDive,
                                               double frontOffset, boolean shaded) {
        if (data.scenarioOverrideTicks > 0 && !data.scenarioOverride.isEmpty()) return data.scenarioOverride;
        if (player.isInLava()) return "in_lava";
        if (player.isOnFire()) return "on_fire";
        if (player.isInPowderSnow) return data.hasInsulatedBoots ? "snow_boots" : "powder_snow";
        if (data.cachedLavaProx > 0.65 && !rx.lavaBehindGlass) return "scorching_lava";
        if (data.cachedLavaProx > 0.35 && !rx.lavaBehindGlass) return "lava_heat";
        if (data.cachedLavaProx > 0.18) return "lava_glow";
        if (data.cachedOpenFireProx > 0.28) return data.shelterKind == ShelterKind.TREE_SHADE ? "wildfire_heat" : "open_flame";
        if (data.cachedFanKind == 1) return "blaze_fan";
        if (data.cachedFanKind == 3) return "ice_fan";
        if (data.cachedFanKind == 2) return rx.steamFanMist ? "sauna_room" : "water_fan";
        if (data.cachedFanKind == 5) return "soul_fan";
        if (data.cachedSauna) return "sauna_room";
        if (heatedBath) return bc.hotSprings() ? "hot_spring" : "warm_bath";
        if (data.cachedInWaterCauldron) return "cauldron_dip";
        if (inRealWater) {
            if (data.hydroVentProx > 0.15) return "hydrothermal_vent";
            if (rx.soulBubbleProx > 0.25) return "soul_ac";
            if (data.aquiferWater) return "flooded_cave";
            if (bc.warmRiver()) return "warm_river";
            if (data.waterDepth >= 22 && data.waterTempC < 10.0) return "abyssal_dive";
            if (deepColdDive) return "deep_ocean";
            if (data.hasDivingArmor) return "diving_suit";
            if (bc.frozenOcean()) return "icy_swim";
            if (data.waterTempC < 12.0) return "cold_swim";
            if (bc.warmOcean() || bc.lukewarmOcean()) return "coral_swim";
            return data.bodyTemp > 38.0 ? "cooling_dip" : "swimming";
        }
        if (warmingHandsNow) return huddle ? "campfire_huddle" : "warming_hands";
        if (data.cachedStormHearth) return "storm_hearth";
        if (data.cachedHomeHearth) return "home_hearth";
        if (rainyHearth) return data.indoorHeatBuildup > 0.72 ? "warm_rainy_cabin" : "rainy_hearth";
        if (snowyHearth) return data.indoorHeatBuildup > 0.72 ? "warm_snowy_cabin" : "snowy_hearth";
        if (data.adrenalineTicks > 0) return "adrenaline_rush";
        if (data.secondWindTicks > 0) return "second_wind";
        if (data.wetness > 0.20) {
            if (isNether || hasRealCampfire || data.cachedStoveProx > 0.25) return "steam_drying";
            if (inRain) return isStorm ? "soaked_storm" : (outdoorAmbient < 14.0 ? "chilled_rain" : "warm_rain_walk");
            if (data.shelterKind != ShelterKind.INDOORS && data.shelterKind != ShelterKind.LARGE_HALL) {
                if (data.postSwimTicks > 0 && data.lastWindFactor > 0.30) {
                    return outdoorAmbient < 15.0 ? "post_swim_chill" : "post_swim_breeze";
                }
                if (data.lastWindFactor > 0.48) return outdoorAmbient < 13.0 ? "wet_wind_chill" : "evap_breeze";
                if (sunWave > 0.25 && !shaded && !localRaining && !localSnowing) return "sun_drying";
                return bc.beach() ? "beach_breeze" : "air_drying";
            }
            return "damp_indoors";
        }
        if ((data.shelterKind == ShelterKind.INDOORS || data.shelterKind == ShelterKind.LARGE_HALL) && data.cachedOpeningLeak >= 0.08) {
            if (leakPull < -1.5) return data.cachedOpenDoor ? "open_door_draft" : "cold_leak";
            if (leakPull > 1.5) return "hot_draft";
        }
        if ((data.shelterKind == ShelterKind.INDOORS || data.shelterKind == ShelterKind.LARGE_HALL) && data.roomTotalWatts >= 4.0) {
            if (data.cachedChimneyFlue) return "chimney_hearth";
            if (data.indoorHeatBuildup > 0.76) return "stuffy_hearth";
            if (data.indoorHeatBuildup > 0.55) return "needs_vent";
            if (data.cachedTorch && !hasRealCampfire && !data.cachedFurnace && data.cachedStoveProx <= 0.15) return "torchlit_room";
            if (data.cachedVentilation > 0.72) return "vented_hearth";
            return outdoorAmbient < 10.0 ? "cozy_cabin" : "hearth_room";
        }
        if (radSoulCool >= 2.0) return isNether ? "soul_ac" : "soul_flame";
        if (hasRealCampfire) {
            if (huddle) return "campfire_huddle";
            if (outdoorAmbient < 4.0) return "campfire_snow";
            if (dayTick >= 13000L && dayTick <= 23000L) return "campfire_night";
            return "by_campfire";
        }
        if (data.cachedBlazeBurner) return "blaze_burner";
        if (data.cachedSteamEngine) return "steam_engine";
        if (data.cachedHeatingCask) return "heating_cask";
        if (data.cachedSkillet) return "sizzling_skillet";
        if (data.cachedMagmaProx > 0.30) return "magma_heat";
        if (data.rawDomesticSum > 1.5) {
            return data.cachedStoveProx > 0.18 ? "kitchen_stove"
                    : (data.cachedBlastFurnace ? "blast_furnace" : (data.cachedSmoker ? "smoker_glow" : "furnace_glow"));
        }
        if (data.rawMildSum > 2.5) return data.cachedCandle ? "candle_glow" : "torchlit_room";
        if (data.rawColdSum > 2.5) return data.cachedIceCrate ? "ice_crate" : "near_ice";
        if (holdingFishingRod) {
            if (isNether) return "lava_fishing";
            if (isEnd) return "void_fishing";
            if (bc.frozenOcean() || bc.glacial() || outdoorAmbient < 2.0) return "ice_fishing";
            if (bc.beach() || bc.oceanOrRiver()) return "quiet_fishing";
        }
        if (player.isFallFlying()) return y > 110 ? "sky_wind_chill" : "gliding_breeze";
        if (inSnow) return isStorm ? "blizzard" : "falling_snow";
        if (data.shelterKind == ShelterKind.TREE_SHADE) return bc.cherry() ? "cherry_shade" : (bc.acacia() ? "acacia_shade" : "tree_shade");
        if (data.shelterKind == ShelterKind.OVERHANG) {
            if (localRaining) return "porch_rain";
            return data.cachedGlassRoof > 0.4 && sunWave > 0.2 ? "sunlit_glass" : "cliff_overhang";
        }
        if (data.shelterKind == ShelterKind.CAVE) {
            if (data.cachedAmethystGeode) return "amethyst_geode";
            if (bc.deepDark()) return "deep_dark";
            if (bc.lushCave()) return "lush_cave";
            if (bc.dripstone()) return "dripstone_cave";
            if (bc.saltCave()) return "salt_cave";
            if (bc.volcanic()) return "mantle_cave";
            if (bc.glacial()) return "frostfire_cave";
            return data.roomTempOffset < -2.0 ? "trapped_chill" : "in_cave";
        }
        if (data.shelterKind == ShelterKind.LARGE_HALL) return "large_hall";
        if (data.shelterKind == ShelterKind.INDOORS) {
            if (isEnd) return "end_shelter";
            if (isNether) return "nether_hub";
            if (localRaining) return isStorm ? "storm_shelter" : "rain_shelter";
            if (localSnowing) return "snow_shelter";
            if (data.roomTempOffset > 2.5) return "trapped_warmth";
            if (data.roomTempOffset < -2.2) return "trapped_chill";
            if (outdoorAmbient > 28.0) return "cool_indoors";
            return data.cachedColdWallBleed > 0.4 ? "igloo_chill" : "quiet_indoors";
        }
        if (isNether) {
            if (player.getVehicle() instanceof Strider) return "strider_shield";
            if (y >= 128) return "nether_roof";
            if (bc.soulNether()) return "soul_draft";
            if (bc.warpedNether()) return "warped_air";
            if (bc.crimsonNether()) return "crimson_heat";
            if (bc.basaltNether()) return "basalt_ash";
            return "nether_heat";
        }
        if (isEnd) {
            if (bc.endSulfur()) return "sulfur_vent";
            if (bc.endLush()) return "end_grove";
            return bc.endSmall() ? "void_gust" : "end_chill";
        }
        if (data.cachedSunShadow && !data.cachedHasRoof && sunWave > 0.2 && bc.baseAmbientC() > 24.0) return "cast_shadow";
        if (data.cachedOnSunBakedFloor && sunWave > 0.3 && bc.baseAmbientC() > 24.0) return "sunbaked_ground";
        if (data.cachedOnMetalFloor && outdoorAmbient < 6.0) return "metal_floor_cold";
        if (y > 120) return data.lastWindFactor > 0.85 ? "high_peak_gust" : "mountain_air";
        if (bc.hotSprings()) return "hot_springs";
        if (bc.volcanic()) return "volcanic_air";
        if (bc.glacial()) return "glacial_chill";
        if (bc.oasis()) return "oasis_breeze";
        if (bc.coldDesert()) return "cold_desert";
        if (bc.snowyBadlands()) return "snowy_canyon";
        if (bc.desert()) return sunWave < -0.25 ? "desert_night" : (sunWave > 0.35 ? "sweltering_noon" : "desert_day");
        if (bc.badlands()) return "badlands_glare";
        if (bc.savanna()) return "savanna_breeze";
        if (bc.jungle()) return "jungle_muggy";
        if (bc.swamp()) return "swamp_mist";
        if (data.dbgFrostHollow < -1.2) return "frost_hollow";
        if (isStorm) return "storm_gale";
        if (localRaining) return outdoorAmbient < 12.0 ? "cold_rain" : "mild_rain";

        // Long-duration subtle buffs now sit BELOW active storms/biomes/caves/hazards (fixes priority shadowing!)
        if (heldNet <= -1.2 && data.bodyTemp > 37.3) return "chilled_pack";
        if (heldNet >= 1.2 && (outdoorAmbient < 14.0 || y < 48)) return "torch_warmth";
        if (data.residualWarmthTicks > 0) return "residual_warmth";
        if (data.residualCoolthTicks > 0) return "residual_coolth";
        if (data.bedWarmthTicks > 0) return "bed_warmth";
        if (data.mealTicks > 0 && data.hotMealFresh) return "hot_meal_fresh";
        if (data.foodBuffTicks > 0) {
            return switch (data.foodBuffKind) {
                case 1 -> "hot_meal";
                case 2 -> "cool_drink";
                case 4 -> "spicy_kick";
                case 5 -> "spicy_sweat";
                default -> "mild_day";
            };
        }

        // FIXED: Strict ambient sanity gates on weather fronts so sunny 20C plains never reads "Cold Snap"!
        if (frontOffset >= 2.5 && outdoorAmbient >= 27.0) return "heatwave";
        if (frontOffset <= -2.5 && outdoorAmbient < 10.0) return "cold_snap";

        if (outdoorAmbient < -1.0) return "frosty_air";
        if (outdoorAmbient < 9.0) return dayTick < 2000L ? "hoarfrost_dawn" : "chilly_day";
        if (outdoorAmbient > 28.0) return dayTick >= 4500L && dayTick <= 8500L ? "sweltering_noon" : "hot_day";
        if (bc.beach() || bc.oceanOrRiver()) return "sea_breeze";
        if (dayTick > 13500L || dayTick < 1500L) return "cool_night";
        return "mild_day";
    }

    private static int computeEnvBadgeId(PlayerTempData data, boolean inWater, boolean isNether, boolean isEnd) {
        if (data.cachedLavaProx > 0.25 || data.cachedOpenFireProx > 0.30) return 1;
        if (inWater || data.wetness > 0.30) return 2;
        if (data.shelterKind == ShelterKind.TREE_SHADE) return 4;
        if (data.shelterKind == ShelterKind.CAVE) return 5;
        if (data.shelterKind == ShelterKind.INDOORS || data.shelterKind == ShelterKind.LARGE_HALL) return 6;
        if (isNether) return 7;
        if (isEnd) return 8;
        if (data.lastWindFactor > 0.85) return 3;
        return 0;
    }

    private static String computeEffectHintKey(ServerPlayer player, PlayerTempData data, TemperatureState state) {
        if (state == TemperatureState.CRITICAL_HYPOTHERMIA || state == TemperatureState.SEVERE_HYPOTHERMIA
                || state == TemperatureState.HEATSTROKE || state == TemperatureState.CRITICAL_HYPERTHERMIA) {
            return "foliostemperature.effect.collapse";
        }
        if (data.adrenalineTicks > 0) return "foliostemperature.effect.adrenaline";
        if (data.secondWindTicks > 0) return "foliostemperature.effect.second_wind";
        if (state.ordinal() <= TemperatureState.HYPOTHERMIA.ordinal()) return "foliostemperature.effect.cold_slow";
        if (state.ordinal() >= TemperatureState.HEAT_EXHAUSTION.ordinal()) return "foliostemperature.effect.heat_weak";
        if (state.ordinal() >= TemperatureState.SWEATING.ordinal()) return "foliostemperature.effect.sweat";
        if (state.ordinal() <= TemperatureState.SHIVERING.ordinal()) return "foliostemperature.effect.shiver";
        if (player.hasEffect(MobEffects.FIRE_RESISTANCE) && data.bodyTemp >= 37.6) return "foliostemperature.effect.shield";
        if (data.indoorHeatBuildup > 0.72) return "foliostemperature.effect.stuffy";
        if (data.restedTicks > 0) return "foliostemperature.effect.rested_home";
        if (data.comfortStreakActive) return "foliostemperature.effect.thriving";
        if (data.comfortTicks > 0) {
            if (data.comfortType == 1) return "foliostemperature.effect.hearth";
            if (data.comfortType == 2) return "foliostemperature.effect.fresh";
            if (data.comfortType == 3 || data.comfortType == 4) return "foliostemperature.effect.cozy";
        }
        if (data.bedWarmthTicks > 0) return "foliostemperature.effect.rested";
        return "";
    }

    /** Tiered off-hand > main-hand warmth/cooling (plain torches soften underwater; Soul stays cool!). */
    private static double getHeldThermal(ItemStack stack, boolean offhand, boolean inRealWater) {
        if (stack.isEmpty()) return 0.0;
        Item item = stack.getItem();
        ItemTempTag tag = TemperatureCatalog.classifyItemTag(stack);
        if (tag == ItemTempTag.POCKET_WARMER) {
            double v = item == Items.LAVA_BUCKET ? (offhand ? 3.0 : 2.2) : (offhand ? 2.4 : 1.6);
            if (inRealWater && item == Items.TORCH) v *= 0.40;
            return v;
        }
        if (tag == ItemTempTag.SOUL_COOL) return offhand ? -2.0 : -1.4;
        if (tag == ItemTempTag.COOL_PACK) {
            if (item == Items.BLUE_ICE) return offhand ? -2.6 : -1.9;
            if (item == Items.PACKED_ICE) return offhand ? -2.2 : -1.6;
            if (item == Items.ICE || item == Items.POWDER_SNOW_BUCKET) return offhand ? -1.9 : -1.3;
            return offhand ? -1.4 : -1.0; // Snowball
        }
        return 0.0;
    }

    private static void spawnSteam(ServerLevel level, ServerPlayer player, int count) {
        if (!TemperatureConfig.COMMON.enableParticles.get()) return;
        level.sendParticles(ParticleTypes.CLOUD, player.getX(), player.getY() + 1.0, player.getZ(), count, 0.3, 0.25, 0.3, 0.03);
    }

    private static void playSound(ServerLevel level, BlockPos pos, net.minecraft.sounds.SoundEvent sound, float vol, float pitch) {
        if (!TemperatureConfig.COMMON.enableDangerSound.get()) return;
        level.playSound(null, pos, sound, SoundSource.PLAYERS, vol, pitch);
    }
}
