package com.foliostemperature;

import com.foliostemperature.FoliosTemperature.BalancePreset;
import com.foliostemperature.FoliosTemperature.ItemTempTag;
import com.foliostemperature.FoliosTemperature.ShelterKind;
import com.foliostemperature.FoliosTemperature.TemperatureConfig;
import com.foliostemperature.FoliosTemperature.TemperatureState;
import com.foliostemperature.TemperatureCatalog.BiomeClimate;
import com.foliostemperature.TemperatureCompat.CuriosThermal;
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
import net.minecraft.world.effect.MobEffects;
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

/**
 * 2-Node Gagge-style bioheat engine (Core + Skin):
 * - Organic physics-driven drift from real thermal delta x conductance k_core (no flat timers)
 * - Decoupled smooth ocean thermocline, seasonal water coupling & real cold-water afterdrop
 * - Indoor/porch solar shade, decoupled direct sun glare vs ground air lag
 * - Portal thermal shocks preserved across dimensions; smooth desert-to-cave cooling
 * - Balanced campfires, anti-mob torch/lamp caps, Strider lava shielding, Netherite heat shield
 * - Humidity-scaled TRPV1 spicy sweating, alcohol vasodilation & authoritative shiver sync
 */
public final class TemperaturePhysics {
    private static final double COMFORT_LOW_C = 16.6;
    private static final double COMFORT_HIGH_C = 24.4;
    private static final double COLD_DIVISOR = 6.85;
    private static final double COLD_EXPONENT = 1.17;
    private static final double HEAT_DIVISOR = 6.35;
    private static final double HEAT_EXPONENT = 1.15;

    private static final double SHIVER_ENTER_C = 35.0;
    private static final double SHIVER_EXIT_C = 35.32;
    private static final double SWEAT_ENTER_C = 39.15;
    private static final double SWEAT_ENTER_ADAPT_C = 38.75;
    private static final double SWEAT_EXIT_C = 38.72;

    private static final double STUFFY_SMOKE_WATTS_MIN = 18.0;
    private static final double DT = 0.05;

    private static final long EXTRA_STALE_NANOS = 300_000_000_000L;
    private static final ConcurrentHashMap<UUID, PhysicsExtra> EXTRA_CACHE = new ConcurrentHashMap<>();
    private static long lastPruneNanos;

    public static final class PhysicsExtra {
        public boolean recentAmbientSeeded;
        public boolean shiverActiveHyst;
        public boolean sweatActiveHyst;
        public double cloudWetBlend;
        public double postRainHumidBoost;
        public boolean hasPrevPos;
        public double prevPosX;
        public double prevPosZ;
        public int prevTickCount = -1;
        public double smoothedVehicleSpeed;
        public String prevDimKey = "";
        public double dbgRescueDelta;
        public boolean sunHeatingActive;
        public int postWakeQuietTicks;
        public int prevWaterDepth;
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

    public static void markEndConqueredQuiet(UUID uuid) {
        PhysicsExtra px = EXTRA_CACHE.get(uuid);
        if (px != null) {
            px.recentAmbientSeeded = false;
            px.postWakeQuietTicks = 180;
        }
    }

    private static void pruneStaleExtrasIfDue() {
        long now = System.nanoTime();
        if (now - lastPruneNanos < 60_000_000_000L) return;
        lastPruneNanos = now;
        Iterator<Map.Entry<UUID, PhysicsExtra>> it = EXTRA_CACHE.entrySet().iterator();
        while (it.hasNext()) {
            if (now - it.next().getValue().lastTouchNanos > EXTRA_STALE_NANOS) it.remove();
        }
    }

    public static double saturate(double rawSum, double max, double k) {
        if (rawSum <= 0.0 || max <= 0.0 || k <= 0.0) return 0.0;
        return max * (1.0 - Math.exp(-rawSum / k));
    }

    private static double taperedFoodDelta(double temp, int ticks, int maxTicks) {
        if (ticks <= 0 || Math.abs(temp) < 1e-4) return 0.0;
        double fadeWindow = Math.max(20.0, maxTicks * 0.20);
        double fade = Mth.clamp(ticks / fadeWindow, 0.0, 1.0);
        return temp * fade;
    }

    private static double computeWindChillDelta(double airC, double windKmh) {
        if (airC >= 14.0 || windKmh <= 4.8) return 0.0;
        double vPow = Math.pow(Math.min(windKmh, 80.0), 0.16);
        double wc = 13.12 + 0.6215 * airC - 11.37 * vPow + 0.3965 * airC * vPow;
        double delta = Math.min(0.0, wc - airC);
        double blend = Mth.clamp((14.0 - airC) / 4.0, 0.0, 1.0);
        return Mth.clamp(delta * blend, -18.0, 0.0);
    }

    /** Soft-capped (+5.5C) NWS Rothfusz Heat Index so summer swamps stay muggy without beating deserts. */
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
        double rawDelta = Math.max(0.0, ((hiF - 32.0) / 1.8) - airC);
        double blendT = Mth.clamp((airC - 26.0) / 3.0, 0.0, 1.0);
        double blendRh = Mth.clamp((rh - 30.0) / 18.0, 0.0, 1.0);
        return saturate(rawDelta * blendT * blendRh, 5.5, 6.5);
    }

    private static double computeDisplacementSpeed(ServerPlayer player, PhysicsExtra px) {
        double curX = player.getX();
        double curZ = player.getZ();
        int curTick = player.tickCount;
        double inst = 0.0;
        if (px.hasPrevPos && curTick > px.prevTickCount && (curTick - px.prevTickCount) <= 4) {
            double dtTicks = curTick - px.prevTickCount;
            double dist = Math.hypot(curX - px.prevPosX, curZ - px.prevPosZ) / dtTicks;
            // Reject teleports while allowing blue-ice Nether boats (~3.64 blocks/tick = 72.7 m/s)
            if (dist <= 4.5) inst = dist;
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

        if (data.graceTicks < 0) {
            data.graceTicks = TemperatureConfig.COMMON.gracePeriodSeconds.get() * 20;
        }

        // Pause thermal drift cleanly while sleeping (onPlayerWakeUp normalizes morning temp!)
        if (player.isSleeping()) {
            data.ratePerSec = 0.0;
            return;
        }

        // Dimension change: re-seed air/water baseline, PRESERVE recentAmbientAvg so portal thermal shocks fire!
        String dimKey = level.dimension().location().toString();
        boolean dimChanged = !dimKey.equals(px.prevDimKey);
        if (dimChanged) {
            px.prevDimKey = dimKey;
            px.hasPrevPos = false;
            px.smoothedVehicleSpeed = 0.0;
            data.outdoorAmbientSeeded = false;
            data.waterTempSeeded = false;
        }

        // Guard against /time set jumps & sleep-skip morning jumps (non-sleepers on SMP!)
        long fullDayTime = level.getDayTime();
        if (data.prevDayTime >= 0L && Math.abs(fullDayTime - data.prevDayTime) > 1500L) {
            data.outdoorAmbientSeeded = false;
            px.recentAmbientSeeded = false;
            px.postWakeQuietTicks = Math.max(px.postWakeQuietTicks, 140);
        }
        data.prevDayTime = fullDayTime;

        // Real teleport (> 24 blocks jump) resets trapped room state & outdoor smoothing
        if (data.lastScanPos != null && pos.distSqr(data.lastScanPos) > 576.0) {
            data.clearSpatialRuntime();
            TemperatureRoomScanner.getExtra(player).resetTransientAll();
            px.hasPrevPos = false;
            px.smoothedVehicleSpeed = 0.0;
        }

        double realDispSpeed = computeDisplacementSpeed(player, px);
        boolean inVessel = TemperatureCatalog.isVesselEntity(player.getVehicle());
        boolean inRealWater = !inVessel && (player.isInWaterOrBubble() || player.isEyeInFluid(FluidTags.WATER));

        // 1. Spatial scan (unloaded-chunk safe, eyePos BFS, pool-preserving Sauna, 4-neighbor biome blend)
        TemperatureRoomScanner.scanIfDue(player, level, pos, inRealWater, realDispSpeed, data);
        RoomExtra rx = TemperatureRoomScanner.getExtra(player);
        if (!rx.hasBlendedBiome || rx.centerClimate == null) {
            return; // wait for initial chunks to finish loading
        }
        BiomeClimate bc = rx.centerClimate;
        boolean inWater = inRealWater || data.cachedInWaterCauldron;

        // 2. Cached armor, enchantments & Curios scan (dirty flag or every 20t)
        if (data.armorDirty || (player.tickCount - data.lastArmorTick) >= 20) {
            data.armorDirty = false;
            data.lastArmorTick = player.tickCount;
            updateArmorAndEnchantments(player, level, data);
        }

        boolean gimmicks = TemperatureConfig.COMMON.enableFunGimmicks.get();
        boolean crouching = player.isShiftKeyDown();
        boolean onGround = player.onGround();

        // 3. Shake-off water gimmick (3 hops or crouch-taps outside rain/water)
        if (gimmicks && !inWater && !player.onClimbable() && !level.isRainingAt(pos.above()) && data.externalWetness > 0.24) {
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
                    data.externalWetness = Math.max(0.0, data.externalWetness - (nearFireOrSun ? 0.45 : 0.30));
                    data.setScenarioMoment("shake_off_water", 60);
                    if (TemperatureConfig.COMMON.enableParticles.get()) {
                        level.sendParticles(ParticleTypes.SPLASH, player.getX(), player.getY() + 0.9, player.getZ(),
                                10, 0.35, 0.25, 0.35, 0.08);
                    }
                    playSound(level, pos, SoundEvents.PLAYER_SPLASH, 0.18f, 1.45f);
                    TemperatureEffects.whisper(player, data, "shake_off_water", 0x9BD4F5, 1800, false, false);
                }
            }
        }
        data.wasOnGround = onGround;
        data.wasCrouching = crouching;

        // 4. Dimension flags (including non-ultraWarm ceiling, fixed-time & sky-island dims!)
        boolean isNether = level.dimension() == Level.NETHER || level.dimensionType().ultraWarm();
        boolean isEnd = level.dimension() == Level.END;
        boolean hasSky = !isNether && !isEnd && level.dimensionType().hasSkyLight();
        boolean isCeilingDim = !isNether && !isEnd && level.dimensionType().hasCeiling() && !hasSky;
        boolean hasNaturalCycle = hasSky && level.dimensionType().natural() && !level.dimensionType().hasFixedTime();
        boolean isAetherLike = hasSky && level.dimension().location().getPath().toLowerCase(Locale.ROOT).contains("aether");

        data.dbgBiome = rx.blendedAmbientC;
        data.dbgHumidityPct = rx.blendedHumidityPct;

        boolean globalRaining = hasSky && level.isRaining();
        boolean isStorm = globalRaining && level.isThundering();
        double targetCloud = globalRaining ? (isStorm ? 1.0 : 0.85) : 0.0;
        px.cloudWetBlend += (targetCloud - px.cloudWetBlend) * (0.14 * DT * 2.0);

        Biome.Precipitation prec = hasSky ? level.getBiome(pos).value().getPrecipitationAt(pos) : Biome.Precipitation.NONE;
        boolean localRaining = globalRaining && prec == Biome.Precipitation.RAIN;
        boolean localSnowing = globalRaining && prec == Biome.Precipitation.SNOW;
        boolean inRain = localRaining && level.isRainingAt(pos.above()) && !data.cachedHasRoof;
        boolean inSnow = localSnowing && data.shelterKind == ShelterKind.OPEN;
        data.cachedInRain = inRain;
        data.cachedInSnow = inSnow;

        if (localRaining && data.shelterKind == ShelterKind.OPEN) {
            data.postRainCoolTicks = 2400;
            if (rx.blendedAmbientC > 22.5) px.postRainHumidBoost = 14.0;
        } else if (px.postRainHumidBoost > 0.0) {
            px.postRainHumidBoost = Math.max(0.0, px.postRainHumidBoost - 0.12 * DT);
        }
        if (localRaining || localSnowing) {
            data.dbgHumidityPct = Math.max(data.dbgHumidityPct, 82.0);
        } else if (px.postRainHumidBoost > 0.1) {
            data.dbgHumidityPct = Math.min(96.0, data.dbgHumidityPct + px.postRainHumidBoost);
        }

        // Rain-break relief whisper (natural cooling only — NO speed buff!)
        if (localRaining && !data.wasRaining && data.coreTemp >= 38.4 && data.shelterKind == ShelterKind.OPEN && data.loginTicks > 100) {
            data.skinTemp = Math.max(24.0, data.skinTemp - 2.0);
            TemperatureEffects.whisper(player, data, "rain_relief", 0x6EF2DF, 2400, false, false);
        } else if (localRaining && !data.wasRaining && data.shelterKind == ShelterKind.OPEN && data.loginTicks > 100) {
            TemperatureEffects.whisper(player, data, "first_rain_drops", 0x9ACBF0, 3200, false, false);
        }
        data.wasRaining = localRaining;

        // Heated bath / hot spring (works INSIDE enclosed campfire-heated pools!)
        boolean warmCauldron = data.cachedInWaterCauldron
                && (data.cachedSauna || data.cachedCampfireProx > 0.25 || data.cachedStoveProx > 0.25);
        boolean heatedBath = warmCauldron || (inRealWater && (bc.hotSprings()
                || (data.cachedMagmaProx > 0.35 && data.waterDepth <= 4 && data.hydroVentProx > 0.25)
                || (data.cachedCampfireProx > 0.28 && data.cachedEnclosedForPool)));
        data.cachedInHotSpring = heatedBath;
        data.cachedInSwim = inWater;

        // 5. Serene Seasons (cached 60t, explicit biome damping!) + weather fronts
        boolean tropOrArid = bc.desert() || bc.jungle() || bc.badlands() || bc.savanna();
        double seasonOffset = hasSky ? TemperatureCompat.getSeasonAmbientOffset(level, tropOrArid, bc.swamp()) : 0.0;
        double solarSeasonMult = hasSky ? TemperatureCompat.getSeasonSolarMultiplier(level) : 1.0;
        double frontOffset = 0.0;
        if (hasNaturalCycle && TemperatureConfig.COMMON.enableWeatherFronts.get()) {
            double seedPhase = (level.getSeed() & 1023L) * 0.0061359;
            frontOffset = Math.sin((fullDayTime / 120000.0) * Math.PI * 2.0 + seedPhase) * 3.0;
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

        // 6. Shade (FIXED solid roof/porch/tinted glass!) + decoupled sunGlareWave vs airLagWave
        double clearGlassRoof = Math.max(0.0, data.cachedGlassRoof - data.cachedTintedGlassRoof);
        double shadeFactor;
        if (data.cachedHasRoof) {
            shadeFactor = Mth.lerp(clearGlassRoof, 0.90, 0.12);
        } else if (data.cachedRoofHits >= 2) {
            shadeFactor = Mth.clamp(data.cachedRoofHits / 6.0, 0.45, 0.85);
        } else if (data.cachedLeafHits >= 2) {
            shadeFactor = Mth.clamp(data.cachedLeafHits / 7.0, 0.20, 0.72);
        } else {
            shadeFactor = rx.sunShadowStrength * 0.72;
        }
        boolean shaded = shadeFactor >= 0.45;

        long dayTick = Math.floorMod(fullDayTime, 24000L);
        double solarOffset = 0.0;
        double sunGlareWave = 0.0;
        double dryness = (bc.jungle() || bc.swamp() || bc.lushCave()) ? 0.12
                : Mth.clamp(1.0 - data.dbgHumidityPct / 100.0, 0.05, 0.92);
        int y = pos.getY();

        if (hasNaturalCycle) {
            sunGlareWave = Math.sin((dayTick / 24000.0) * Math.PI * 2.0);
            double airLagWave = Math.sin(((dayTick - 2200.0) / 24000.0) * Math.PI * 2.0);
            double cloudSunMult = Mth.lerp(px.cloudWetBlend, 1.0, 0.22);
            double cloudNightMult = Mth.lerp(px.cloudWetBlend, 1.0, 0.45);
            boolean directSunUp = sunGlareWave > 0.0;

            if (airLagWave > 0.0) {
                double maxAirWarm = (3.4 + dryness * 4.2) * solarSeasonMult * cloudSunMult;
                solarOffset = airLagWave * maxAirWarm * (data.cachedHasRoof && clearGlassRoof < 0.2 ? 0.35 : 1.0);
            } else {
                double aridExtraDrop = data.dbgHumidityPct < 25.0 ? 2.4 : 0.0;
                double nightSwing = (4.8 + dryness * 7.8 + aridExtraDrop) * cloudNightMult;
                solarOffset = airLagWave * nightSwing;
                if (clearGlassRoof > 0.25 && data.cachedHasRoof && px.cloudWetBlend < 0.6) {
                    solarOffset -= Math.abs(airLagWave) * 2.0 * clearGlassRoof * cloudNightMult;
                }
            }

            // Direct sun glare, UV, albedo & sun-hat shade STRICTLY require sunGlareWave > 0!
            if (directSunUp) {
                double highUv = (y >= 192 && sunGlareWave > 0.2 && !globalRaining) ? 1.5 * sunGlareWave : 0.0;
                double directSun = ((1.2 + dryness * 1.8) * solarSeasonMult + highUv)
                        * cloudSunMult * (1.0 - shadeFactor);
                double albedoMod = (TemperatureConfig.COMMON.enableDyedAlbedo.get() && !shaded && !data.cachedHasRoof)
                        ? data.dyedSunAlbedo * cloudSunMult * sunGlareWave : 0.0;
                data.dbgDyedAlbedo = albedoMod;
                double shadeCut = data.armorSunShade * (1.0 - shadeFactor);
                if (player.getVehicle() instanceof Camel && (bc.desert() || bc.badlands())) shadeCut += 1.6;
                solarOffset += Math.max(0.0, directSun - shadeCut + albedoMod);

                // Greenhouse gain strictly inside ENCLOSED clear-glass rooms!
                boolean enclosedGlass = data.shelterKind == ShelterKind.INDOORS || data.shelterKind == ShelterKind.LARGE_HALL;
                if (enclosedGlass && (clearGlassRoof > 0.20 || data.cachedGlassWallRatio > 0.30) && px.cloudWetBlend < 0.7) {
                    double glassGain = Math.max(clearGlassRoof, data.cachedGlassWallRatio * 0.7);
                    solarOffset += sunGlareWave * 3.8 * glassGain * solarSeasonMult * cloudSunMult;
                    if (sunGlareWave > 0.45 && rx.blendedAmbientC < 24.0) {
                        TemperatureEffects.whisper(player, data, "sunroom_glass", 0xF4DA88, 3600, false, false);
                    }
                }
                if (shadeCut >= 1.2 && sunGlareWave > 0.55 && !shaded && !data.cachedHasRoof && rx.blendedAmbientC > 24.0) {
                    TemperatureEffects.whisper(player, data, "sun_hat_shade", 0xE6D89C, 4000, false, false);
                }
            } else {
                data.dbgDyedAlbedo = 0.0;
            }

            if (px.cloudWetBlend < 0.25 && data.postRainCoolTicks > 0 && data.shelterKind == ShelterKind.OPEN) {
                double nightFade = directSunUp ? 1.0 : 0.35;
                solarOffset -= 1.4 * nightFade * Mth.clamp(data.postRainCoolTicks / 2400.0, 0.0, 1.0);
            }
        } else {
            data.dbgDyedAlbedo = 0.0;
        }
        data.dbgSolar = solarOffset;

        // 7. Altitude, Nether gradient, geothermal caves & frost hollows
        double altOffset = 0.0;
        double undergroundEffect = 0.0;
        double frostHollow = 0.0;
        boolean enclosedShelter = data.cachedEnclosedForPool;
        boolean undergroundCave = hasSky && !level.canSeeSky(pos.above())
                && data.cachedSurfaceYDiff >= 6 && enclosedShelter;
        data.cachedUndergroundZone = 0;

        double surfaceOutdoorNow = rx.blendedAmbientC + seasonOffset + frontOffset + solarOffset;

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
            } else if (undergroundCave) {
                data.cachedUndergroundZone = y >= 0 ? 2 : 3;
            }
            if (data.shelterKind == ShelterKind.OPEN && px.cloudWetBlend < 0.3 && sunGlareWave < -0.25 && hasNaturalCycle) {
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
        // Smooth desert -> cave cooling (only hard-snap on login/dim-change/respawn/wake/teleport!)
        if (!data.outdoorAmbientSeeded) {
            data.smoothedOutdoorAmbient = rawOutdoorAmbient;
            data.outdoorAmbientSeeded = true;
        } else {
            data.smoothedOutdoorAmbient += (rawOutdoorAmbient - data.smoothedOutdoorAmbient) * (0.28 * DT);
        }
        double outdoorAmbient = data.smoothedOutdoorAmbient;

        // 8. Wind estimation (End gentle void breeze, Nether drafts, ceiling dims calm, Aether airy!)
        double windFactor;
        if (isEnd) {
            double gust = 0.85 + 0.30 * Math.sin(fullDayTime / 140.0);
            windFactor = enclosedShelter ? 0.04 : (bc.endSmall() ? 0.55 * gust : (bc.endCrystal() ? 0.45 * gust : 0.22 * gust));
        } else if (isNether) {
            windFactor = y >= 128 ? 0.55 : (bc.soulNether() && !enclosedShelter ? 0.48 : (bc.basaltNether() ? 0.32 : 0.12));
        } else if (isCeilingDim) {
            windFactor = enclosedShelter ? (data.cachedOpeningLeak * 0.14) : 0.12;
        } else if (undergroundCave && data.cachedUndergroundZone >= 2) {
            windFactor = data.cachedOpeningLeak * 0.18;
        } else {
            windFactor = enclosedShelter ? (data.cachedOpeningLeak * 0.25) : data.cachedOpenSides * (data.cachedHasRoof ? 0.18 : 0.72);
            if (!enclosedShelter && (y > 95 || bc.skylands() || isAetherLike)) {
                windFactor += Mth.clamp((Math.max(y, 110) - 95) / 80.0, 0.0, 0.55);
                if (isAetherLike) windFactor += 0.25;
            }
            if ((localRaining || localSnowing) && data.shelterKind == ShelterKind.OPEN) windFactor += isStorm ? 0.60 : 0.28;
            if ((bc.oceanOrRiver() || bc.beach()) && !enclosedShelter) windFactor += 0.24;
            if (!enclosedShelter && rx.canyonWindFactor > 0.0) windFactor += rx.canyonWindFactor;
            if (!enclosedShelter && (isStorm || y > 120 || bc.oceanOrRiver() || bc.skylands() || isAetherLike)) {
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

        // 9. Portal & dimension-jump thermal shock (preserved across dim changes!)
        boolean currentlyOnFire = player.isOnFire();
        data.cachedBurningNow = currentlyOnFire || player.isInLava();
        double shockRefAmbient = rx.blendedAmbientC + seasonOffset + altOffset;
        if (!px.recentAmbientSeeded || data.loginTicks <= 80 || px.postWakeQuietTicks > 0) {
            data.recentAmbientAvg = shockRefAmbient;
            px.recentAmbientSeeded = true;
        } else {
            boolean allowShock = TemperatureConfig.COMMON.enableThermalShock.get()
                    && data.graceTicks == 0 && !inRealWater && data.shockTicks < 100
                    && (dimChanged || (data.shelterKind == ShelterKind.OPEN && !undergroundCave));
            if (allowShock) {
                double jump = shockRefAmbient - data.recentAmbientAvg;
                boolean shieldedHotEntry = jump > 0 && player.hasEffect(MobEffects.FIRE_RESISTANCE);
                if (Math.abs(jump) >= 24.0 && !shieldedHotEntry) {
                    data.shockTicks = 520;
                    data.shockSign = jump < 0 ? -1 : 1;
                    data.skinTemp = Mth.clamp(data.skinTemp + (jump < 0 ? -5.5 : 5.0), 4.0, 44.5);
                    String key = jump < 0 ? "thermal_shock_cold"
                            : (data.acclimation < -0.25 ? "thermal_shock_hot_adapted" : "thermal_shock_hot");
                    TemperatureEffects.whisper(player, data, key, jump < 0 ? 0x74C8FF : 0xFF8C42, 1800, false, false);
                }
            }
            data.recentAmbientAvg += (shockRefAmbient - data.recentAmbientAvg) * 0.0007;
        }

        // First-time unprotected Nether entry tip
        if (isNether && !data.seenNetherHint && data.loginTicks > 100
                && TemperatureConfig.COMMON.enableFirstTimeTips.get()
                && !player.hasEffect(MobEffects.FIRE_RESISTANCE)
                && data.armorNetherShield < 2.0 && bc.baseAmbientC() >= 38.0) {
            data.seenNetherHint = true;
            TemperatureData.sendWhisper(player, "foliostemperature.tip.first_nether", 0xFFB068, true, false);
        }

        // 10. Water immersion, Sauna/Hot Spring (NO portable HP exploit!), sweat-free externalWetness
        if (inWater) {
            if (!data.wasInWater) {
                if (currentlyOnFire || data.wasOnFire) {
                    player.clearFire();
                    data.skinTemp = Mth.lerp(0.55, data.skinTemp, 31.0);
                    data.setScenarioMoment("extinguished", 70);
                    spawnSteam(level, player, 10);
                    playSound(level, pos, SoundEvents.FIRE_EXTINGUISH, 0.30f, 1.1f);
                    TemperatureEffects.whisper(player, data, "extinguished_steam", 0xD8ECF8, 1200, false, false);
                } else if (heatedBath) {
                    data.shockTicks = 0; data.shockSign = 0; data.afterdropTicks = 0;
                    TemperatureEffects.whisper(player, data, "hot_spring_bath", 0xF5CFA0, 2400, false, false);
                } else if (gimmicks && data.coreTemp >= 38.4) {
                    data.skinTemp = Math.max(18.0, data.skinTemp - 6.0);
                    data.setScenarioMoment("instant_relief", 80);
                    spawnSteam(level, player, 6);
                    playSound(level, pos, SoundEvents.GENERIC_SPLASH, 0.20f, 1.25f);
                    TemperatureEffects.whisper(player, data, "instant_relief", 0x6BE8D8, 1800, false, false);
                } else if (gimmicks && !data.cachedInWaterCauldron && rx.blendedWaterSurfC < 8.0 && data.coreTemp >= 36.2) {
                    data.skinTemp = Math.max(6.0, data.skinTemp - 7.5);
                    data.setScenarioMoment("cold_shock", 80);
                    playSound(level, pos, SoundEvents.PLAYER_HURT_FREEZE, 0.22f, 1.15f);
                    TemperatureEffects.whisper(player, data, "cold_shock", 0x78CCFF, 1800, false, false);
                } else if (rx.blendedWaterSurfC < 2.0 && !data.cachedInWaterCauldron) {
                    TemperatureEffects.whisper(player, data, "icy_swim", 0x8CD6FF, 2400, false, false);
                }
            }
            if (heatedBath) {
                data.hotSpringSoakTicks++;
                if (data.hotSpringSoakTicks == 100) {
                    data.shockTicks = 0; data.shockSign = 0; data.afterdropTicks = 0;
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
            data.externalWetness = Math.min(1.0, data.externalWetness + (data.cachedInWaterCauldron ? 0.35 : 0.60) * DT);
        } else {
            data.hotSpringSoakTicks = 0;
            if (data.wasInWater) {
                data.wasInWater = false;
                if (data.wasInHotSpring) {
                    data.setScenarioMoment("steamed_relaxed", 80);
                    TemperatureEffects.whisper(player, data, "steamed_relaxed", 0xF5D4A0, 2200, false, false);
                } else if (data.externalWetness > 0.25) {
                    data.postSwimTicks = 320;
                    // Real afterdrop only after genuinely cold water (<16C) while core < 36.0C!
                    if (data.waterTempC < 16.0 && data.coreTemp < 36.0) {
                        data.afterdropTicks = Math.max(data.afterdropTicks, 360);
                    }
                    if (gimmicks && data.lastWindFactor > 0.30 && data.cachedCampfireProx < 0.2) {
                        TemperatureEffects.whisper(player, data,
                                outdoorAmbient < 14.0 ? "post_swim_chill" : "post_swim_wind", 0x7AC8F2, 1800, false, false);
                    }
                }
                data.wasInHotSpring = false;
            }
            if (currentlyOnFire || player.isInLava()) {
                if (data.externalWetness > 0.15) spawnSteam(level, player, 3);
                data.externalWetness = Math.max(0.0, data.externalWetness - 0.90 * DT);
            } else if (inRain) {
                // Fair soaking pace (~22s rain, ~12s thunderstorm)
                data.externalWetness = Math.min(1.0, data.externalWetness + (isStorm ? 0.082 : 0.045) * DT);
                TemperatureEffects.whisper(player, data,
                        isStorm ? "soaked_storm" : (outdoorAmbient < 14.0 ? "chilled_rain" : "warm_rain_walk"),
                        0x84C2EE, 2800, false, false);
            } else {
                if (data.cachedWaterloggedFeet) {
                    data.externalWetness = Math.min(0.35, Math.max(data.externalWetness, data.externalWetness + 0.06 * DT));
                }
                if (inSnow) {
                    data.externalWetness = Math.min(0.45, data.externalWetness + 0.02 * DT);
                    TemperatureEffects.whisper(player, data, isStorm ? "blizzard_walk" : "falling_snow", 0xBCE0FF, 3000, false, false);
                }
                double sunDry = (!shaded && px.cloudWetBlend < 0.35 && sunGlareWave > 0.2 && !data.cachedHasRoof) ? 0.022 : 0.0;
                double fireDry = (data.rawStrongSum * 0.009) + (data.rawDomesticSum * 0.006) + (data.rawLavaSum * 0.014);
                double humiditySlow = Mth.clamp(1.25 - data.dbgHumidityPct / 120.0, 0.45, 1.2);
                double retentionMult = Mth.lerp(data.armorWetRetention, 1.12, 0.58);
                double netherEvap = isNether ? 0.24 : (bc.desert() && sunGlareWave > 0.3 && !shaded ? 0.045 : 0.0);
                double saunaDry = data.cachedSauna ? 0.032 : 0.0;
                double drySpeed = (0.0145 + sunDry + netherEvap + saunaDry
                        + fireDry + data.cachedShelter * 0.012 + data.lastWindFactor * 0.014)
                        * humiditySlow * retentionMult;
                data.externalWetness = Math.max(0.0, data.externalWetness - drySpeed * DT);
                if (data.externalWetness < 0.20 && data.afterdropTicks > 0 && fireDry > 0.01) {
                    data.afterdropTicks = 0; // drying off beside a fire clears afterdrop!
                }
            }
        }

        // 11. Convective Room Air (shelter clamps toward comfort; tiny huts never explode!)
        double shelter = Mth.clamp(data.cachedShelter * TemperatureConfig.COMMON.shelterStrength.get(), 0.0, 0.92);
        double roomHeatMult = TemperatureConfig.COMMON.roomHeatStrength.get();
        double insulWeight = Mth.clamp(0.62 + data.cachedInsulationFactor * 0.24, 0.55, 0.88);
        double shelteredBase;
        if (isNether) {
            // Never warm a cooler biome like Soul Sand Valley (28C) UP inside shelter!
            shelteredBase = Mth.lerp(shelter * 0.62, outdoorAmbient, Math.min(outdoorAmbient, 26.5));
        } else if (isEnd) {
            shelteredBase = Mth.lerp(shelter * 0.72, outdoorAmbient, Math.max(outdoorAmbient, 17.5));
        } else if (undergroundCave && data.cachedUndergroundZone >= 2) {
            shelteredBase = outdoorAmbient;
        } else {
            shelteredBase = Mth.lerp(Mth.clamp(shelter * insulWeight, 0.0, 0.86), outdoorAmbient, 20.0);
        }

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
                data.roomTempOffset *= Math.pow(0.88, DT * 20.0);
                data.roomThermalLag *= Math.pow(0.92, DT * 20.0);
                data.indoorHeatBuildup = Math.max(0.0, data.indoorHeatBuildup - 0.35 * DT);
            }
        } else {
            double effectiveVent = Mth.clamp((data.cachedVentilation + (data.cachedChimneyFlue ? 0.58 : 0.0)) * rx.crossVentMult, 0.0, 1.0);
            double stackMult = TemperatureConfig.COMMON.enableStackEffect.get() ? (1.0 + data.cachedHighVentRatio * 0.95) : 1.0;
            double ventDump = Mth.clamp(effectiveVent * stackMult * 0.42, 0.0, 0.78);
            double seal = 1.0 - Mth.clamp(data.cachedOpeningLeak, 0.0, 1.0);
            // Floor volScale at 5.5 so tiny starter huts stay cozy instead of turning into ovens!
            double volScale = Math.max(5.5, Math.sqrt(Math.max(8, data.cachedRoomVolume)));

            double passiveGoal;
            if (outdoorAmbient < 12.0) {
                passiveGoal = Mth.clamp((outdoorAmbient - 15.0) * 0.26 - data.cachedColdWallBleed * 4.2 - rx.metalWallRatio * 2.2, -11.0, 0.0);
            } else if (outdoorAmbient > 27.0) {
                double metalSolarOven = (hasNaturalCycle && px.cloudWetBlend < 0.4 && sunGlareWave > 0.3) ? (rx.metalWallRatio * 3.8 * sunGlareWave) : 0.0;
                passiveGoal = Mth.clamp((22.0 - outdoorAmbient) * 0.44 * (0.5 + data.cachedThermalMass * 0.75) + metalSolarOven, -7.5, 4.0);
            } else {
                passiveGoal = -data.cachedColdWallBleed * 3.5;
            }

            double wattGoal = (data.roomTotalWatts / volScale) * 5.85 * data.cachedInsulationFactor
                    * (0.45 + seal * 0.55) * (1.0 - ventDump) * roomHeatMult;
            wattGoal = Mth.clamp(wattGoal, -12.0, 20.0);

            double targetRoom = Mth.clamp(passiveGoal + wattGoal, -12.5, 22.0);
            double rRate = (0.045 + Math.min(0.08, Math.abs(data.roomTotalWatts) * 0.002)
                    + (outdoorAmbient < shelteredBase + data.roomTempOffset - 2.0 && effectiveVent > 0.45 ? 0.025 : 0.0)) * DT;
            data.roomTempOffset = Mth.clamp(data.roomTempOffset + (targetRoom - data.roomTempOffset) * rRate, -12.5, 22.0);

            if (TemperatureConfig.COMMON.enableThermalLag.get() && data.cachedThermalMass > 0.20 && !undergroundCave) {
                double lagTarget = Mth.clamp((outdoorAmbient - 20.0) * 0.22 * data.cachedThermalMass, -4.0, 5.0);
                data.roomThermalLag += (lagTarget - data.roomThermalLag) * (0.004 * DT);
            } else {
                data.roomThermalLag *= Math.pow(0.99, DT * 20.0);
            }

            boolean stuffyRisk = TemperatureConfig.COMMON.enableStuffySmoke.get()
                    && data.shelterKind == ShelterKind.INDOORS
                    && data.cachedRoomVolume < 140
                    && !data.cachedSauna
                    && rx.smokeWatts >= STUFFY_SMOKE_WATTS_MIN
                    && effectiveVent < 0.55
                    && !data.cachedChimneyFlue;
            if (stuffyRisk) {
                double wattPressure = Mth.clamp((rx.smokeWatts - 14.0) / 24.0, 0.25, 1.0);
                double targetStuffy = Mth.clamp((1.0 - effectiveVent) * wattPressure * (12.0 / Math.max(12.0, volScale * 2.5)), 0.0, 1.0);
                data.indoorHeatBuildup += (targetStuffy - data.indoorHeatBuildup) * (0.08 * DT);
                if (data.indoorHeatBuildup > 0.72) {
                    data.wasStuffy = true;
                    if (!data.seenStuffyHint && data.loginTicks > 100 && TemperatureConfig.COMMON.enableFirstTimeTips.get()) {
                        data.seenStuffyHint = true;
                        TemperatureData.sendWhisper(player, "foliostemperature.tip.first_stuffy", 0xE8B968, true, false);
                    } else if (!TemperatureEffects.tryEasterEgg(player, data, "ee_this_is_fine", 0xFFAC5E, 0.14, 16000)) {
                        TemperatureEffects.whisper(player, data, data.indoorHeatBuildup > 0.86 ? "needs_vent" : "stuffy_hearth", 0xE8B968, 2800, false, false);
                    }
                    if (TemperatureConfig.COMMON.enableParticles.get() && player.tickCount % 32 == 0) {
                        level.sendParticles(ParticleTypes.CAMPFIRE_COSY_SMOKE, player.getX(), player.getEyeY() + 0.8, player.getZ(), 1, 0.45, 0.1, 0.45, 0.006);
                    }
                }
            } else {
                double flush = (0.07 + effectiveVent * 0.18 * stackMult) * DT;
                data.indoorHeatBuildup = Math.max(0.0, data.indoorHeatBuildup - flush);
                if (data.wasStuffy && (effectiveVent >= 0.55 || data.cachedSauna)) {
                    data.wasStuffy = false;
                    data.indoorHeatBuildup *= 0.40;
                    TemperatureEffects.whisper(player, data, "fresh_air_vented", 0x9BE8E0, 2400, false, false);
                }
            }

            if (TemperatureConfig.COMMON.enableStuffySmoke.get()) {
                stuffyHeat = (data.indoorHeatBuildup * data.indoorHeatBuildup) * 5.5 * roomHeatMult;
            }
            if (data.cachedOpeningLeak >= 0.08) {
                double delta = outdoorAmbient - (shelteredBase + data.roomTempOffset + stuffyHeat);
                leakPull = delta * data.cachedOpeningLeak * 0.40;
                if (delta < -3.5 && (data.cachedOpenDoor || data.cachedOpeningLeak >= 0.15)) {
                    TemperatureEffects.whisper(player, data, "open_door_draft", 0x9ACCEB, 3200, false, false);
                } else if (delta > 3.5 && (data.cachedOpenDoor || data.cachedOpeningLeak >= 0.15)) {
                    TemperatureEffects.whisper(player, data, "hot_draft", 0xF0B274, 3200, false, false);
                }
            }
        }

        double roomAirFinal = shelteredBase + data.roomTempOffset + data.roomThermalLag + stuffyHeat;
        data.dbgRoomAir = roomAirFinal;
        data.dbgRoomWattEffect = data.roomTempOffset + data.roomThermalLag;
        data.dbgStuffyHeat = stuffyHeat;
        data.dbgLeakPull = leakPull;
        double shelteredAmbient = roomAirFinal + leakPull;

        // 12. Sauna steam & clearing shock/afterdrop
        if (data.cachedSauna && !data.cachedBurningNow) {
            data.saunaTicks++;
            if (data.saunaTicks == 80) {
                data.shockTicks = 0; data.shockSign = 0; data.afterdropTicks = 0;
                TemperatureEffects.whisper(player, data, "sauna_steam", 0xF5D4A8, 3000, false, false);
                playSound(level, pos, SoundEvents.FIRE_EXTINGUISH, 0.16f, 1.35f);
            }
            if (TemperatureConfig.COMMON.enableParticles.get() && player.tickCount % 16 == 0) {
                level.sendParticles(ParticleTypes.CLOUD, player.getX(), player.getY() + 0.9, player.getZ(), 2, 0.45, 0.25, 0.45, 0.015);
            }
        } else {
            data.saunaTicks = 0;
        }

        // 13. Passive acclimatization drift
        if (TemperatureConfig.COMMON.enableAcclimatization.get()) {
            double speedMult = TemperatureConfig.COMMON.acclimationSpeedMultiplier.get();
            double airExposed = roomEnclosed ? roomAirFinal : outdoorAmbient;
            boolean exposed = !roomEnclosed || isNether || isEnd || airExposed < 10.0 || airExposed > 28.5;
            if (exposed && speedMult > 0.0) {
                if (airExposed < 6.0) {
                    data.acclimation = Math.max(-1.0, data.acclimation - 0.000014 * Mth.clamp((6.0 - airExposed) / 14.0, 0.35, 1.5) * speedMult);
                } else if (airExposed > 27.5) {
                    data.acclimation = Math.min(1.0, data.acclimation + 0.000014 * Mth.clamp((airExposed - 27.5) / 14.0, 0.35, 1.5) * speedMult);
                } else {
                    data.acclimation += (0.0 - data.acclimation) * (0.0000025 * speedMult);
                }
            }
            data.acclimation = Mth.clamp(data.acclimation, -1.0, 1.0);
        } else {
            data.acclimation = 0.0;
        }

        // 14. Radiant tiers (anti-mob torch/lamp caps + Strider lava damping + Soul AC cap!)
        boolean ridingStrider = player.getVehicle() instanceof Strider && isNether;
        double striderLavaDamp = ridingStrider ? 0.30 : 1.0;
        double blockMult = TemperatureConfig.COMMON.blockHeatStrength.get();

        double radMild = saturate(data.rawMildSum, 4.5, 5.0) * blockMult;
        double radLamp = saturate(data.rawLampSum, 1.5, 5.0) * blockMult;
        double radDom = saturate(data.rawDomesticSum, 14.0, 9.5) * blockMult;
        double radStrong = saturate(data.rawStrongSum, 14.0, 9.5) * blockMult;
        double radLavaOpen = saturate(data.rawLavaSum + data.cachedDistantLavaProx * 4.5, 32.0, 14.0) * striderLavaDamp * blockMult;
        double radLavaOcc = saturate(data.rawLavaOccludedSum, 3.0, 5.0) * blockMult;
        double radLava = radLavaOpen + radLavaOcc;
        double radCold = saturate(data.rawColdSum + data.cachedDistantIceProx * 2.5, 14.0, 8.5) * blockMult;
        double radSoulCool = saturate(data.rawSoulColdSum, 7.5, 7.5) * blockMult;
        double radNet = radMild + radLamp + radDom + radStrong + radLava - radCold - radSoulCool;

        data.dbgRadiantMild = radMild + radLamp;
        data.dbgRadiantDomestic = radDom;
        data.dbgRadiantStrong = radStrong;
        data.dbgRadiantLava = radLava;
        data.dbgRadiantCold = radCold;
        data.dbgSoulCool = radSoulCool;
        data.dbgRadiantNet = radNet;

        double fanEffect = data.cachedFanHeat * blockMult;
        data.dbgFanEffect = fanEffect;

        // 15. Floor conduction (Frost Walker negates magma heat too!)
        double floorEffect = data.cachedFloorConduction;
        if (data.cachedOnMagma && (crouching || data.frostWalkerLvlCached > 0)) {
            floorEffect = data.frostWalkerLvlCached > 0 ? 0.0 : Math.min(floorEffect, 0.8);
        }
        if (data.cachedOnMetalFloor) {
            if (shelteredAmbient < 8.0) floorEffect -= 1.2;
            else if (hasNaturalCycle && px.cloudWetBlend < 0.3 && !shaded && !data.cachedHasRoof
                    && sunGlareWave > 0.35 && rx.blendedAmbientC > 24.0) floorEffect += 2.0;
        }
        if (data.cachedOnSunBakedFloor && hasNaturalCycle && px.cloudWetBlend < 0.3 && !shaded && !data.cachedHasRoof
                && dayTick >= 5500L && dayTick <= 10500L && rx.blendedAmbientC > 22.0) {
            floorEffect += 1.2;
        }
        if (floorEffect < 0.0 && data.hasLeatherOrWoolBoots) floorEffect *= 0.35;
        if ((floorEffect <= -1.0 || data.cachedPowderSnowCauldron) && data.frostWalkerLvlCached > 0) {
            floorEffect *= Math.max(0.25, 1.0 - data.frostWalkerLvlCached * 0.30);
        }
        if (data.cachedPowderSnowCauldron && !data.hasInsulatedBoots) floorEffect -= 3.5;
        data.dbgFloorEffect = floorEffect;

        double mistCool = 0.0;
        if ((data.cachedDripstoneCool || data.cachedWaterfallMist) && (shelteredAmbient > 22.0 || data.coreTemp > 38.0)) {
            mistCool = data.cachedWaterfallMist ? -2.2 : -1.2;
        }
        if (data.cachedWetSponge && hasSky && !isNether && shelteredAmbient > 24.0) mistCool -= 1.5;

        double animalWarmth = 0.0;
        if (gimmicks && (data.cachedNearbyPets > 0 || data.cachedNearbyLivestock > 0
                || data.cachedNearbyVillagers > 0 || rx.nearSleepingFox) && shelteredAmbient < 18.0) {
            animalWarmth = Math.min(3.0, data.cachedNearbyPets * 0.55 + data.cachedNearbyLivestock * 0.30
                    + data.cachedNearbyVillagers * 0.35 + (rx.nearSleepingFox ? 0.35 : 0.0));
        }
        data.dbgAnimalWarmth = animalWarmth;
        double mobEffect = data.cachedMobHeat - data.cachedMobCool;
        data.dbgMobEffect = mobEffect;

        // 16. Water vs Air Equilibrium Curve (DECOUPLED realistic water model!)
        double presetCurve = preset.heatCurveScale;
        double heatCurveMult = TemperatureConfig.COMMON.heatCurveStrength.get() * presetCurve;
        double wcDelta = 0.0, hiDelta = 0.0, wetnessEffect = 0.0;
        double activityOffset = 0.0, armorEffect = 0.0, enchantEffect = 0.0, acclimEffect = 0.0;
        double alcoholFeel = 0.0, hazardOffset = 0.0, hazardSpeed = 1.0;
        double rawTarget;
        double feltAir = shelteredAmbient;
        boolean deepColdDive = false;
        boolean soulHeldOrWorn = false;
        boolean warmingHandsNow = false;
        boolean isRiding = player.getVehicle() != null;
        boolean stillOrCrouch = crouching || player.getDeltaMovement().horizontalDistanceSqr() < 0.002;
        boolean currentlyOnFireNow = currentlyOnFire;

        ItemStack mainHand = player.getMainHandItem();
        ItemStack offHand = player.getOffhandItem();
        double curiosWarm = inRealWater ? 0.0 : data.curiosWarmCached; // muted underwater!
        double curiosSoul = data.curiosSoulCoolCached;
        double heldNet = Mth.clamp(getHeldThermal(mainHand, false, inRealWater)
                + getHeldThermal(offHand, true, inRealWater) + curiosWarm + curiosSoul, -3.0, 3.2);
        soulHeldOrWorn = TemperatureCatalog.classifyItemTag(mainHand) == ItemTempTag.SOUL_COOL
                || TemperatureCatalog.classifyItemTag(offHand) == ItemTempTag.SOUL_COOL
                || curiosSoul < -0.1;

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

        // Armor status snapshot
        data.armorStatus = 0;
        px.sunHeatingActive = false;

        if (inRealWater) {
            // Smooth water temperature (decoupled from strong day/night swing, lightly season-coupled!)
            double df = Mth.clamp(data.waterDepth / 22.0, 0.0, 1.0);
            double rawWTemp = Mth.lerp(df, rx.blendedWaterSurfC, rx.blendedWaterDeepC)
                    + (hasSky ? seasonOffset * 0.35 : 0.0);
            if (hasSky && data.waterDepth <= 4 && !data.aquiferWater && hasNaturalCycle) {
                rawWTemp += sunGlareWave * Mth.lerp(px.cloudWetBlend, 0.6, 0.2);
            }
            rawWTemp = Mth.clamp(rawWTemp, -1.0, 33.0);
            if (data.aquiferWater && !bc.specialCave() && !bc.hotSprings()) {
                rawWTemp = 9.0 - df * 1.0;
            }
            if (heatedBath) {
                rawWTemp = Math.max(rawWTemp, 34.0);
            } else {
                if (data.hydroVentProx > 0.20) {
                    rawWTemp = Math.max(rawWTemp, Mth.lerp(data.hydroVentProx, 16.0, 24.5));
                    TemperatureEffects.whisper(player, data, "hydrothermal_vent", 0x8CE8DE, 3000, false, false);
                }
                if (rx.soulBubbleProx > 0.20 && rawWTemp > 14.0) {
                    rawWTemp = Math.max(13.5, rawWTemp - 3.4 * rx.soulBubbleProx);
                }
            }
            if (!data.waterTempSeeded) {
                data.waterTempC = rawWTemp;
                data.waterTempSeeded = true;
            } else {
                data.waterTempC += (rawWTemp - data.waterTempC) * (0.18 * DT);
            }
            data.dbgWaterTemp = data.waterTempC;

            // Detect rapid ascent from deep cold water -> natural afterdrop
            if (px.prevWaterDepth >= 10 && data.waterDepth <= 4 && data.waterTempC < 16.0 && data.coreTemp < 36.0) {
                data.afterdropTicks = Math.max(data.afterdropTicks, 320);
            }
            px.prevWaterDepth = data.waterDepth;

            // Direct water thermoneutral curve (swimming/Dolphin's Grace shifts wNeutral — zero double-counting!)
            double wNeutral = 29.0;
            if (player.hasEffect(MobEffects.DOLPHINS_GRACE)) wNeutral = 24.5;
            else if (player.isSwimming()) wNeutral = 26.5;

            double reefCalmCut = 1.0 - rx.reefCalmFactor * 0.14;
            double diveCut = Mth.clamp(data.divingInsulation + Math.min(0.30, data.respirationLvlCached * 0.10), 0.0, 0.78);
            double acclimWaterCut = data.acclimation < -0.1 ? Math.min(0.20, -data.acclimation * 0.22) : 0.0;
            double effectiveDiveCut = Mth.clamp(diveCut + acclimWaterCut, 0.0, 0.80);

            if (data.waterTempC < wNeutral) {
                double gap = (wNeutral - data.waterTempC) * data.submersionFrac * reefCalmCut * (1.0 - effectiveDiveCut);
                rawTarget = 36.6 - Math.pow(gap / 9.2, 1.22) * presetCurve;
            } else {
                rawTarget = Mth.clamp(36.8 + (data.waterTempC - wNeutral) * 0.12, 36.8, 37.5);
            }
            if (player.swinging) rawTarget += 0.25;
            rawTarget += Math.min(0.45, Math.max(-0.50, heldNet * 0.25)) + mobEffect * 0.12
                    + (rx.underwaterMagmaFloor > 0.0 && data.frostWalkerLvlCached == 0 ? (crouching ? 0.25 : 0.45) : 0.0);

            if (data.hasDivingArmor) data.armorStatus = 8;
            if (data.waterDepth >= 8 && data.waterTempC < 12.0) {
                deepColdDive = true;
                if (!data.seenDeepDiveHint && data.loginTicks > 100 && TemperatureConfig.COMMON.enableFirstTimeTips.get()) {
                    data.seenDeepDiveHint = true;
                    TemperatureData.sendWhisper(player, "foliostemperature.tip.first_deep_dive", 0x7ED8FF, true, false);
                }
            }
            feltAir = data.waterTempC;
            data.dbgWetnessEffect = (rawTarget - 37.0) * 6.0;
            data.dbgWindChillDelta = 0.0;
            data.dbgHeatIndexDelta = 0.0;
            px.dbgRescueDelta = 0.0;
        } else {
            px.prevWaterDepth = 0;
            data.waterTempC = rx.blendedWaterSurfC;
            data.dbgWaterTemp = data.waterTempC;
            data.waterTempSeeded = false;

            wcDelta = computeWindChillDelta(shelteredAmbient, data.dbgWindKmh);
            hiDelta = (isNether || isEnd || isCeilingDim) ? 0.0 : computeHeatIndexDelta(shelteredAmbient, data.dbgHumidityPct);
            data.dbgWindChillDelta = wcDelta;
            data.dbgHeatIndexDelta = hiDelta;

            if (data.externalWetness > 0.01) {
                double wetScale = data.externalWetness * TemperatureConfig.COMMON.wetnessStrength.get();
                if (data.cachedInWaterCauldron) {
                    wetnessEffect = heatedBath ? +3.2 : (shelteredAmbient > 22.0 ? -8.5 * wetScale : -4.5 * wetScale);
                } else {
                    double windBoost = 0.55 + data.lastWindFactor * 0.65;
                    double metalChill = data.armorMetalWetChill * data.lastWindFactor;
                    double coldWet = -(7.8 + metalChill) * wetScale * windBoost * (1.0 - shelter * 0.52);
                    double evap = (0.35 + dryness * 0.85) * (0.68 + data.lastWindFactor * 0.55);
                    double hotEvap = -9.5 * wetScale * evap * (1.0 - shelter * 0.25);
                    wetnessEffect = Mth.lerp(Mth.clamp((shelteredAmbient - 20.0) / 6.0, 0.0, 1.0), coldWet, hotEvap);
                }
            }
            double netherBoatRelief = (isNether && player.getVehicle() != null && data.lastWindFactor > 0.5)
                    ? -Math.min(1.5, data.lastWindFactor * 0.9) : 0.0;
            data.dbgWetnessEffect = wetnessEffect;

            double preArmorAir = shelteredAmbient + wcDelta + hiDelta + wetnessEffect + radNet
                    + fanEffect + floorEffect + mistCool + animalWarmth + mobEffect + netherBoatRelief;

            // Warming Hands strictly when chilly/cold (never cooks you in heat!)
            warmingHandsNow = gimmicks
                    && (data.cachedCampfireProx > 0.36 || data.cachedStoveProx > 0.36)
                    && !data.cachedInWaterCauldron && stillOrCrouch
                    && (data.coreTemp < 36.6 || shelteredAmbient < 15.0);
            if (warmingHandsNow) {
                data.warmingHandsTicks++;
                if (data.warmingHandsTicks == 45) {
                    if (localSnowing && data.cachedEnclosedForPool && dayTick >= 13200L) {
                        if (!TemperatureEffects.tryEasterEgg(player, data, "ee_calcifer", 0xFFC868, 0.14, 16000)) {
                            TemperatureEffects.whisper(player, data, "warming_hands", 0xF0AC56, 2400, false, false);
                        }
                    } else if (dayTick >= 13200L && dayTick < 22500L
                            && TemperatureEffects.tryEasterEgg(player, data, "ee_bonfire_lit", 0xFFB85E, 0.14, 16000)) {
                        // easter egg shown
                    } else {
                        TemperatureEffects.whisper(player, data, "warming_hands", 0xF0AC56, 2400, false, false);
                    }
                    playSound(level, pos, SoundEvents.CAMPFIRE_CRACKLE, 0.25f, 1.0f);
                }
            } else {
                data.warmingHandsTicks = 0;
            }

            if (TemperatureConfig.COMMON.enableExertionHeat.get()) {
                activityOffset = (!isRiding && player.isSprinting() ? 2.4 : 0.0) + (player.swinging ? 1.2 : 0.0);
            }
            if (stillOrCrouch && (shaded || inVessel) && shelteredAmbient > 25.0) activityOffset -= 1.6;
            if (warmingHandsNow) {
                double handScale = Mth.clamp((22.0 - shelteredAmbient) / 7.0, 0.0, 1.0);
                activityOffset += 2.2 * handScale;
            }
            activityOffset += heldNet;
            data.dbgActivity = activityOffset;

            // Armor insulation & material synergies (Netherite never heats in sun!)
            if (TemperatureConfig.COMMON.enableArmorInsulation.get()) {
                if (data.hasCardboardArmor && data.externalWetness > 0.35 && preArmorAir < 18.0) {
                    armorEffect -= 1.4;
                    data.armorStatus = 7;
                } else if (preArmorAir < 18.0 && data.armorColdBonus > 0.05) {
                    double applied = Math.min(data.armorColdBonus, 18.0 - preArmorAir);
                    armorEffect += applied;
                    if (applied >= 1.0) data.armorStatus = 1;
                }
                if (TemperatureConfig.COMMON.enableMetalSunHeat.get() && data.armorMetalSunHeat > 0.05
                        && hasNaturalCycle && px.cloudWetBlend < 0.35 && !shaded && !data.cachedHasRoof
                        && sunGlareWave > 0.30 && outdoorAmbient > 25.0) {
                    armorEffect += data.armorMetalSunHeat * sunGlareWave;
                    px.sunHeatingActive = true;
                    data.armorStatus = 2;
                    TemperatureEffects.whisper(player, data, "metal_sun_heat", 0xF0A862, 3600, false, false);
                }
                if (data.armorNetherShield > 0.05 && (isNether || outdoorAmbient > 28.0 || data.cachedLavaProx > 0.25)) {
                    double applied = Math.min(data.armorNetherShield, Math.max(0.0, preArmorAir - 22.0));
                    armorEffect -= applied;
                    if (applied >= 0.8) data.armorStatus = 3;
                }
                if (data.hasFroststalkerHelmet) {
                    if (preArmorAir > 23.0) { armorEffect -= 1.8; data.armorStatus = 4; }
                    else if (inSnow || bc.glacial() || preArmorAir < 2.0) armorEffect -= 0.7;
                }
                if (data.hasCrocodileChestplate && (bc.desert() || bc.badlands() || bc.swamp() || preArmorAir > 24.0)) {
                    armorEffect -= 1.8; data.armorStatus = 5;
                }
                if (data.hasRoadrunnerBoots && (bc.desert() || bc.badlands())) {
                    armorEffect -= 1.2; data.armorStatus = 5;
                }
                if (data.armorStatus == 0 && data.armorSunShade >= 1.5 && hasNaturalCycle
                        && sunGlareWave > 0.35 && !shaded && !data.cachedHasRoof && outdoorAmbient > 25.0) {
                    data.armorStatus = 6;
                }
            }
            data.dbgArmorEffect = armorEffect;

            if (TemperatureConfig.COMMON.enableEnchantmentSynergy.get()) {
                double preEnch = preArmorAir + armorEffect;
                if (data.enchantHeatShield > 0.05 && (isNether || preEnch > 25.5 || data.cachedLavaProx > 0.25)) {
                    enchantEffect -= Math.min(data.enchantHeatShield, Math.max(0.0, preEnch - 21.0));
                }
                if (y > 110 && data.respirationLvlCached > 0 && preEnch < 17.0) {
                    enchantEffect += Math.min(1.5, data.respirationLvlCached * 0.5);
                }
            }
            data.dbgEnchantEffect = enchantEffect;

            double roughAir = preArmorAir + activityOffset + armorEffect + enchantEffect;
            if (TemperatureConfig.COMMON.enableAcclimatization.get() && Math.abs(data.acclimation) > 0.05) {
                if (data.acclimation < 0 && roughAir < 17.0) acclimEffect = Math.min(-data.acclimation * 4.0, 17.0 - roughAir);
                else if (data.acclimation > 0 && roughAir > 25.0) acclimEffect = -Math.min(data.acclimation * 4.0, roughAir - 25.0);
            }
            data.dbgAcclimEffect = acclimEffect;

            if (TemperatureConfig.COMMON.enableAlcoholEffects.get() && TemperatureCompat.hasTipsyEffect(player) && data.alcoholTicks < 40) {
                data.alcoholTicks = 120;
                data.alcoholMaxTicks = Math.max(data.alcoholMaxTicks, 120);
            }
            if (data.alcoholTicks > 0 && TemperatureConfig.COMMON.enableAlcoholEffects.get() && roughAir < 12.0) {
                alcoholFeel = -2.0; // real vasodilation dumps heat faster in cold air
                TemperatureEffects.whisper(player, data, "alcohol_cold_loss", 0xE89B78, 2800, false, false);
            }
            data.dbgAlcoholFeel = alcoholFeel;

            if (player.isInLava()) {
                hazardOffset += 34.0; hazardSpeed = 6.0;
            } else if (currentlyOnFireNow) {
                hazardOffset += 20.0; hazardSpeed = 3.8;
            }
            if (player.isInPowderSnow) {
                if (data.hasInsulatedBoots) {
                    hazardOffset -= 1.5;
                    player.setTicksFrozen(0);
                    data.managedFrostTicks = 0;
                    TemperatureEffects.whisper(player, data, "leather_boots_snow", 0xB8E0F8, 3600, false, false);
                } else {
                    hazardOffset -= 16.0; hazardSpeed = 3.2;
                }
            }
            if (ridingStrider) hazardOffset -= 3.5;

            data.dbgHazardOffset = hazardOffset;
            double rawPerceived = roughAir + acclimEffect + alcoholFeel + hazardOffset;
            feltAir = rawPerceived;

            if ((data.cachedCampfireProx > 0.45 || data.cachedStoveProx > 0.45) && feltAir < 15.8) {
                feltAir = 15.8;
            }
            // Open-lava rescue floor requires DIRECT line of sight (not behind solid wall/glass/Strider!)
            if (!player.isInLava() && !ridingStrider && data.cachedLavaProx > 0.30
                    && !rx.lavaBehindSolidWall && !rx.lavaBehindGlass) {
                double lavaFloor = Mth.lerp(Mth.clamp((data.cachedLavaProx - 0.30) / 0.55, 0.0, 1.0), 37.5, 50.0);
                if (feltAir < lavaFloor) feltAir = lavaFloor;
            }
            if (!Double.isFinite(feltAir)) feltAir = 20.0;
            px.dbgRescueDelta = feltAir - rawPerceived;

            if (feltAir >= COMFORT_LOW_C && feltAir <= COMFORT_HIGH_C) {
                rawTarget = Mth.lerp((feltAir - COMFORT_LOW_C) / (COMFORT_HIGH_C - COMFORT_LOW_C), 36.6, 37.4);
            } else if (feltAir < COMFORT_LOW_C) {
                rawTarget = 36.6 - Math.pow((COMFORT_LOW_C - feltAir) / COLD_DIVISOR, COLD_EXPONENT) * presetCurve;
            } else {
                rawTarget = 37.4 + Math.pow((feltAir - COMFORT_HIGH_C) / HEAT_DIVISOR, HEAT_EXPONENT) * heatCurveMult;
            }
        }
        data.dbgPerceivedAmbient = feltAir;

        // Direct hazard clears 15s grace immediately!
        boolean directHazardTouch = player.isInLava() || currentlyOnFireNow
                || (player.isInPowderSnow && !data.hasInsulatedBoots);
        if (data.graceTicks > 0 && directHazardTouch) {
            data.corpseRunGrace = false;
            data.graceTicks = 0;
        }

        // Subtle circadian wave strictly in natural day/night dimensions
        double targetCore = rawTarget;
        if (hasNaturalCycle && !undergroundCave) {
            targetCore += -0.08 + Math.sin(((dayTick - 4500L) / 24000.0) * Math.PI * 2.0) * 0.28;
        }

        double thirstRatio = TemperatureCompat.pollThirstRatioAndDrinkCheck(player, data, inRain);
        boolean starving = player.getFoodData().getFoodLevel() <= 4;
        boolean dehydrated = thirstRatio < 0.30;

        if (inRealWater && player.hasEffect(MobEffects.CONDUIT_POWER)) {
            targetCore = Mth.clamp(targetCore, 35.8, 37.6);
            TemperatureEffects.whisper(player, data, "conduit_steady", 0x76E4E8, 4000, false, false);
        }

        // Independent tapered warm/cool food channels + meal + humidity-scaled TRPV1 spicy!
        if (data.mealTicks > 0 && targetCore < 37.5) {
            targetCore += (data.hotMealFresh ? 0.90 : 0.55) * Mth.clamp(data.mealTicks / 120.0, 0.0, 1.0);
        }
        if (data.warmFoodTicks > 0) {
            targetCore += taperedFoodDelta(data.warmFoodTemp, data.warmFoodTicks, data.warmFoodMaxTicks);
            data.warmFoodTicks--;
            if (data.warmFoodTicks == 0) data.warmFoodTemp = 0.0;
        }
        if (data.coolFoodTicks > 0) {
            targetCore += taperedFoodDelta(data.coolFoodTemp, data.coolFoodTicks, data.coolFoodMaxTicks);
            data.coolFoodTicks--;
            if (data.coolFoodTicks == 0) data.coolFoodTemp = 0.0;
        }
        if (data.spicyTicks > 0) {
            data.spicyTicks--;
            if (data.spicyPhase == 1) {
                targetCore += 0.45 * Mth.clamp(data.spicyTicks / 60.0, 0.0, 1.0);
                if (data.spicyTicks == 0) {
                    data.spicyPhase = 2;
                    data.spicyTicks = 560; // 28s gustatory sweat cooling!
                    data.spicyMaxTicks = 560;
                    TemperatureEffects.whisper(player, data, "spicy_sweat", 0x7CD8E8, 1800, false, false);
                }
            } else if (data.spicyPhase == 2) {
                double rh = Mth.clamp(data.dbgHumidityPct, 10.0, 95.0);
                double evapScale = Mth.clamp((90.0 - rh) / 55.0, 0.25, 1.0);
                double coolDelta = Mth.lerp(evapScale, -0.30, -1.15);
                targetCore += coolDelta * Mth.clamp(data.spicyTicks / 100.0, 0.0, 1.0);
                if (TemperatureConfig.COMMON.enableParticles.get() && player.tickCount % 22 == 0) {
                    level.sendParticles(ParticleTypes.FALLING_WATER, player.getX(), player.getEyeY() - 0.05, player.getZ(), 1, 0.16, 0.04, 0.16, 0.01);
                }
                if (data.spicyTicks == 0) data.spicyPhase = 0;
            }
        }
        if (data.bedWarmthTicks > 0 && targetCore < 36.8 && outdoorAmbient < 18.0) {
            targetCore = Mth.lerp(0.65, targetCore, 37.0);
        }
        if ((heatedBath || data.cachedSauna) && targetCore < 37.2) {
            targetCore = Mth.lerp(0.55, targetCore, 37.2);
        }

        targetCore = Mth.clamp(targetCore, 27.0, 43.8);
        boolean fireResCap = player.hasEffect(MobEffects.FIRE_RESISTANCE);
        if (fireResCap && targetCore > 38.6) targetCore = 38.6;
        if (!Double.isFinite(targetCore)) targetCore = TemperatureState.NEUTRAL_C;
        data.targetTemp = targetCore;

        // 17. NODE 1: Skin Temperature Update (fast peripheral sensor)
        double skinTarget;
        if (player.isInLava()) {
            skinTarget = 44.5;
        } else if (currentlyOnFireNow) {
            skinTarget = 44.0;
        } else if (player.isInPowderSnow && !data.hasInsulatedBoots) {
            skinTarget = 4.0;
        } else {
            double skinAir;
            if (inRealWater) {
                skinAir = 33.0;
            } else if (feltAir >= COMFORT_LOW_C && feltAir <= COMFORT_HIGH_C) {
                skinAir = 33.0;
            } else if (feltAir < COMFORT_LOW_C) {
                skinAir = Mth.clamp(33.0 - (COMFORT_LOW_C - feltAir) * 0.62, 4.0, 33.0);
            } else {
                skinAir = Mth.clamp(33.0 + (feltAir - COMFORT_HIGH_C) * 0.35, 33.0, 44.5);
            }
            if (inRealWater) {
                double wSkin = Mth.clamp(data.waterTempC + 1.5, 4.0, 38.0);
                double diveProt = Mth.clamp(data.divingInsulation * 0.50, 0.0, 0.45);
                skinTarget = Mth.lerp(data.submersionFrac, skinAir, Mth.lerp(diveProt, wSkin, 33.0));
            } else {
                skinTarget = skinAir;
            }
        }
        double dryInsulFrac = Mth.clamp(data.armorColdBonus / 5.5, 0.0, 1.0) * (1.0 - data.externalWetness * 0.60);
        double diveCutSkin = Mth.clamp(data.divingInsulation + Math.min(0.30, data.respirationLvlCached * 0.10), 0.0, 0.78);
        double kSkin = 0.045 + data.lastWindFactor * 0.065
                + data.externalWetness * (0.06 + data.lastWindFactor * 0.09);
        kSkin *= (1.0 - dryInsulFrac * 0.35);
        if (inRealWater) kSkin = Math.max(kSkin, 0.22 * data.submersionFrac * (1.0 - diveCutSkin * 0.65));
        if (warmingHandsNow || heatedBath || data.cachedSauna) kSkin = Math.max(kSkin, 0.22);
        if (player.isInLava()) kSkin = 1.50;
        else if (currentlyOnFireNow) kSkin = 1.10;
        else if (player.isInPowderSnow && !data.hasInsulatedBoots) kSkin = 0.85;
        data.skinTemp = Mth.clamp(data.skinTemp + (skinTarget - data.skinTemp) * Math.min(0.45, kSkin * DT * preset.speedScale), 4.0, 44.5);

        // 18. NODE 2: Core Temperature Conductance Update (physics-driven, zero flat timers!)
        double diff = targetCore - data.coreTemp;
        double kCore = 0.010;
        if (!inRealWater) {
            kCore *= (1.0 + data.lastWindFactor * 0.45);
            kCore *= (1.0 + data.externalWetness * 0.65);
            kCore *= (1.0 - dryInsulFrac * 0.42);
            if (data.dbgHumidityPct > 60.0 && targetCore > 38.5) {
                kCore *= (1.0 + ((data.dbgHumidityPct - 60.0) / 100.0) * 0.65);
            }
        } else if (!heatedBath && diff < 0.0) {
            kCore = Math.max(kCore, 0.024 * data.submersionFrac * (1.0 - diveCutSkin * 0.65));
        }
        kCore *= hazardSpeed;

        // Stimulus-gated recovery boost (uses real skin/env truth — never Alcohol's fake flush!)
        boolean realWarmSupport = (data.skinTemp >= 32.0 && (feltAir >= 17.5 || data.warmFoodTicks > 0))
                || warmingHandsNow || heatedBath || data.cachedSauna
                || (data.coreTemp < 36.6 && (data.rawStrongSum > 2.5 || data.rawDomesticSum > 2.5));
        boolean realCoolSupport = (data.skinTemp <= 33.5 && (feltAir <= 25.0 || (inRealWater && data.waterTempC < 28.0)
                || data.coolFoodTicks > 0 || data.spicyPhase == 2))
                || (fireResCap && data.coreTemp > 38.6);
        if ((data.coreTemp < 36.6 && diff > 0.0 && realWarmSupport)
                || (data.coreTemp > 37.4 && diff < 0.0 && realCoolSupport)) {
            kCore *= 2.4;
        }

        // Cold-skin afterdrop clamp (rising from 5C ocean into 13.5C water stays flat/cool!)
        if ((inRealWater || data.afterdropTicks > 0) && data.skinTemp <= 24.0
                && data.skinTemp < data.coreTemp - 10.0 && diff > 0.0
                && !warmingHandsNow && !heatedBath && !data.cachedSauna) {
            kCore *= 0.15;
        }

        if (data.alcoholTicks > 0 && TemperatureConfig.COMMON.enableAlcoholEffects.get() && diff < 0.0 && feltAir < 12.0) {
            kCore *= 1.45;
        }
        if (starving && diff < 0.0) kCore *= 1.25;
        if (dehydrated && diff > 0.0) kCore *= 1.25;
        if (data.shockTicks > 0 && ((data.shockSign < 0 && diff < 0.0) || (data.shockSign > 0 && diff > 0.0))) kCore *= 1.30;
        kCore *= TemperatureConfig.COMMON.tempChangeSpeedMultiplier.get() * preset.speedScale;

        if (data.graceTicks > 0) {
            data.graceTicks--;
            if (hazardSpeed <= 1.1) kCore *= 0.25;
            if (data.graceTicks == 0) {
                data.corpseRunGrace = false;
                if (!data.graceEndedAnnounced) {
                    data.graceEndedAnnounced = true;
                    TemperatureEffects.whisper(player, data, "grace_period_end", 0xC8D4E0, 6000, false, false);
                }
            }
        }
        if (fireResCap && data.coreTemp > 38.6 && diff < 0.0) kCore = Math.max(kCore, 0.35);

        double alpha = Math.min(0.25, kCore * DT);
        double oldCore = data.coreTemp;
        double nextCore = Mth.clamp(oldCore + diff * alpha, 26.5, 44.0);
        if (!Double.isFinite(nextCore)) nextCore = TemperatureState.NEUTRAL_C;
        data.coreTemp = nextCore;
        data.ratePerSec = (data.coreTemp - oldCore) / DT;
        data.dbgConductance = kCore;

        // 19. Aligned Escalation Stages (35.0..39.2C clean!)
        int rampTicks = preset.rampSeconds * 20;
        if (data.graceTicks > 0) {
            data.coldEscalationTicks = Math.max(0, data.coldEscalationTicks - 2);
            data.heatEscalationTicks = Math.max(0, data.heatEscalationTicks - 2);
        } else if (data.coreTemp < 34.0) {
            data.coldEscalationTicks = Math.min(rampTicks + 100, data.coldEscalationTicks + 1);
            data.heatEscalationTicks = Math.max(0, data.heatEscalationTicks - 4);
        } else if (data.coreTemp >= 40.0) {
            data.heatEscalationTicks = Math.min(rampTicks + 100, data.heatEscalationTicks + 1);
            data.coldEscalationTicks = Math.max(0, data.coldEscalationTicks - 4);
        } else {
            data.coldEscalationTicks = Math.max(0, data.coldEscalationTicks - 3);
            data.heatEscalationTicks = Math.max(0, data.heatEscalationTicks - 3);
        }

        if (data.coreTemp < 31.2) data.escalationStage = 3;
        else if (data.coreTemp < 34.0 && data.coldEscalationTicks >= rampTicks) data.escalationStage = 2;
        else if (data.coreTemp < 35.0) data.escalationStage = 1;
        else if (data.coreTemp >= 40.8) data.escalationStage = 6;
        else if (data.coreTemp >= 40.0 && data.heatEscalationTicks >= rampTicks) data.escalationStage = 5;
        else if (data.coreTemp >= 39.2) data.escalationStage = 4;
        else data.escalationStage = 0;

        // Subtle vanilla frost-border sync (<= 120t -> ZERO double powder-snow freeze damage!)
        if (!player.isInPowderSnow && !data.cachedPowderSnowCauldron) {
            if (data.coreTemp < 31.2) {
                int targetFrost = (int) Mth.clamp((31.2 - data.coreTemp) * 40.0 + 35.0, 35.0, 120.0);
                if (player.getTicksFrozen() < targetFrost) {
                    player.setTicksFrozen(targetFrost);
                    data.managedFrostTicks = targetFrost;
                }
            } else if (data.managedFrostTicks > 0) {
                if (player.getTicksFrozen() <= data.managedFrostTicks) player.setTicksFrozen(0);
                data.managedFrostTicks = 0;
            }
        }

        // 20. Unified Authoritative Hysteresis (shared across Physics, Effects & HUD!)
        TemperatureState curState = TemperatureState.fromCelsius(data.coreTemp);
        double sweatEnter = data.acclimation > 0.35 ? SWEAT_ENTER_ADAPT_C : SWEAT_ENTER_C;
        if (curState == TemperatureState.SEVERE_HYPOTHERMIA || curState == TemperatureState.CRITICAL_HYPOTHERMIA) {
            px.shiverActiveHyst = false;
        } else if (data.coreTemp < SHIVER_ENTER_C) px.shiverActiveHyst = true;
        else if (data.coreTemp > SHIVER_EXIT_C) px.shiverActiveHyst = false;

        if (curState.isAnhidrotic()) px.sweatActiveHyst = false;
        else if (data.coreTemp >= sweatEnter) px.sweatActiveHyst = true;
        else if (data.coreTemp < SWEAT_EXIT_C) px.sweatActiveHyst = false;

        boolean shiverSuppressed = data.adrenalineTicks > 0
                || (data.alcoholTicks > 0 && TemperatureConfig.COMMON.enableAlcoholEffects.get())
                || warmingHandsNow
                || ((radStrong >= 3.5 || radDom >= 3.5 || radLavaOpen >= 3.5) && data.coreTemp < 36.2);
        data.suppressColdDrain = shiverSuppressed;

        boolean shivNow = px.shiverActiveHyst && !shiverSuppressed;
        boolean sweatNow = px.sweatActiveHyst;
        boolean anhidNow = curState.isAnhidrotic();

        if (shivNow && !data.prevShivering) {
            if (!data.seenColdHint && data.loginTicks > 100 && TemperatureConfig.COMMON.enableFirstTimeTips.get()) {
                data.seenColdHint = true;
                TemperatureData.sendWhisper(player, "foliostemperature.tip.first_cold", 0xA8DCFF, true, false);
            } else {
                TemperatureEffects.whisper(player, data, "shivering_start", 0x7BC4FF, 2400, false, false);
            }
        }
        if (sweatNow && !data.prevSweating) {
            if (!data.seenHeatHint && data.loginTicks > 100 && TemperatureConfig.COMMON.enableFirstTimeTips.get()) {
                data.seenHeatHint = true;
                TemperatureData.sendWhisper(player, "foliostemperature.tip.first_heat", 0xFFB870, true, false);
            } else {
                TemperatureEffects.whisper(player, data, "sweating_start", 0xF09B54, 2400, false, false);
            }
        }
        if (anhidNow && !data.prevAnhidrotic) {
            TemperatureEffects.whisper(player, data, "anhidrosis_dry", 0xFF6050, 2600, false, false);
        }
        data.prevShivering = shivNow;
        data.prevSweating = sweatNow;
        data.prevAnhidrotic = anhidNow;

        if (data.coreTemp < 35.0) data.hadColdStress = true;
        if (data.coreTemp >= 39.2) data.hadHeatStress = true;

        // Hearth Warmth strictly for recovering cold players indoors (34.0-36.6C, NEVER heat stress!)
        boolean stuffyBlock = TemperatureConfig.COMMON.enableStuffySmoke.get() && data.indoorHeatBuildup > 0.72;
        data.hearthWarmthActive = TemperatureConfig.COMMON.enableHearthWarmth.get()
                && data.cachedEnclosedForPool && data.cachedHasLitHeatSource
                && !stuffyBlock && !data.cachedBurningNow && !curState.isHeatStress()
                && data.coreTemp >= 34.0 && data.coreTemp <= 36.6
                && data.escalationStage <= 1 && data.shockTicks == 0;

        if (data.hadColdStress && data.coreTemp >= 36.2) {
            data.hadColdStress = false;
            if (data.cachedCampfireProx > 0.20 || data.cachedStoveProx > 0.20 || data.cachedFurnace) {
                TemperatureEffects.whisper(player, data, "hearth_warmth", 0xF0AE5A, 2800, false, false);
            }
        } else if (data.hadHeatStress && data.coreTemp <= 37.8) {
            data.hadHeatStress = false;
            if (shaded || data.externalWetness > 0.2 || inRealWater) {
                TemperatureEffects.whisper(player, data, "refreshed", 0x62E6D2, 2800, false, false);
            }
        }

        if (isNether && radSoulCool >= 2.5) {
            TemperatureEffects.tryEasterEgg(player, data, "ee_nether_ac", 0x7CE8FF, 0.14, 16000);
        } else if (radSoulCool >= 2.0 && !inRealWater) {
            TemperatureEffects.whisper(player, data, "soul_flame", 0x6CE4FF, 3200, false, false);
        }

        // Cause flags bitmask (authoritative sync)
        int cf = 0;
        if (!inRealWater && data.externalWetness > 0.22 && shelteredAmbient < 18.0) cf |= CF_WET_CHILL;
        if (!inRealWater && data.dbgWindChillDelta <= -2.0) cf |= CF_WIND_CHILL;
        if (px.sunHeatingActive) cf |= CF_SUN_ARMOR;
        if (deepColdDive) cf |= CF_DEEP_DIVE;
        if (inRealWater && data.aquiferWater) cf |= CF_AQUIFER;
        if (inRealWater && data.hydroVentProx > 0.20) cf |= CF_HYDRO_VENT;
        if (data.cachedSauna) cf |= CF_SAUNA;
        if (data.hasDivingHelmet) cf |= CF_DIVING_HELMET;
        if (inRealWater && data.hasDivingArmor) cf |= CF_DIVING_INSUL;
        if (radSoulCool >= 1.5 || soulHeldOrWorn || (inRealWater && rx.soulBubbleProx > 0.25)) cf |= CF_SOUL_COOL;
        if ((data.escalationStage == 2 || data.escalationStage == 3) && !shiverSuppressed) cf |= CF_STIFF_FINGERS;
        if (data.hearthWarmthActive) cf |= CF_HEARTH_WARMTH;
        if (data.mealTicks > 0 && data.hotMealFresh) cf |= CF_HOT_MEAL_FRESH;
        if (px.shiverActiveHyst) cf |= CF_SHIVERING;
        if (shiverSuppressed) cf |= CF_SHIVER_SUPPR;
        if (px.sweatActiveHyst) cf |= CF_SWEATING;
        if (data.afterdropTicks > 0) cf |= CF_AFTERDROP;
        if (heatedBath) cf |= CF_SPA;
        if (data.alcoholTicks > 0 && TemperatureConfig.COMMON.enableAlcoholEffects.get()) cf |= CF_ALCOHOL_TIPS;
        data.causeFlags = cf;

        computeTopCauses(data, inRealWater, shaded, sunGlareWave, altOffset, undergroundEffect,
                wcDelta, wetnessEffect, radMild + radLamp, radDom, radStrong, radLava, radCold,
                radSoulCool, fanEffect, floorEffect, animalWarmth, armorEffect, enchantEffect,
                activityOffset, currentlyOnFireNow, heatedBath, data.cachedSauna);

        boolean holdingRod = TemperatureCatalog.isFishingRodItem(mainHand) || TemperatureCatalog.isFishingRodItem(offHand);
        boolean holdingBed = mainHand.is(ItemTags.BEDS) || offHand.is(ItemTags.BEDS);
        if (!warmingHandsNow && !heatedBath && !data.cachedSauna && px.postWakeQuietTicks == 0) {
            contextualWhispers(player, data, rx, bc, isNether, isEnd, hasNaturalCycle, localRaining, localSnowing,
                    inWater, sunGlareWave, dayTick, outdoorAmbient, y, holdingBed);
        }

        data.scenarioKey = resolveScenarioKey(player, data, rx, bc, curState, inWater, inRealWater, heatedBath,
                inRain, inSnow, localRaining, localSnowing, isStorm, isNether, isEnd, hasNaturalCycle,
                dayTick, sunGlareWave, outdoorAmbient, y, heldNet, warmingHandsNow, data.cachedCampfireProx > 0.18,
                radSoulCool, leakPull, holdingRod, deepColdDive, frontOffset, shaded);
        data.effectHintKey = computeEffectHintKey(player, data, curState);
        data.wasOnFire = currentlyOnFireNow;

        // Cold-breath puffs strictly on cold felt air (<3.0C) every ~2.5s (independent of alcohol!)
        if (TemperatureConfig.COMMON.enableParticles.get()) {
            double airCheck = undergroundCave ? shelteredAmbient : outdoorAmbient;
            if (airCheck < 3.0 && !inWater && !isNether && !currentlyOnFireNow && !data.cachedSauna && player.tickCount % 50 == 0) {
                Vec3 look = player.getLookAngle();
                level.sendParticles(ParticleTypes.CLOUD, player.getX() + look.x * 0.35,
                        player.getEyeY() - 0.14, player.getZ() + look.z * 0.35, 1, 0.03, 0.02, 0.03, 0.006);
            } else if (sweatNow && !inWater && player.tickCount % 26 == 0) {
                level.sendParticles(ParticleTypes.FALLING_WATER, player.getX(),
                        player.getEyeY() - 0.05, player.getZ(), 1, 0.18, 0.05, 0.18, 0.01);
            } else if (data.externalWetness > 0.22 && !inWater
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

    private static void computeTopCauses(PlayerTempData d, boolean inRealWater, boolean shaded, double sunWave,
                                         double altOff, double caveOff, double wcDelta, double wetEff,
                                         double radMild, double radDom, double radStrong, double radLava,
                                         double radCold, double radSoul, double fanEff, double floorEff,
                                         double animalW, double armorEff, double enchEff, double actOff,
                                         boolean onFire, boolean heatedBath, boolean sauna) {
        byte bestW = CAUSE_NONE; double wScore = 0.4;
        if (onFire) { bestW = CAUSE_FIRE_HAZARD; wScore = 99.0; }
        else if (sauna || heatedBath) { bestW = CAUSE_BATH_SAUNA; wScore = 8.0; }
        if (radLava > wScore) { bestW = CAUSE_LAVA; wScore = radLava; }
        if (radStrong > wScore) { bestW = CAUSE_CAMPFIRE; wScore = radStrong; }
        if (radDom > wScore) { bestW = CAUSE_FURNACE_STOVE; wScore = radDom; }
        if (radMild > wScore) { bestW = CAUSE_TORCH_LIGHT; wScore = radMild; }
        if (fanEff > wScore) { bestW = CAUSE_FAN_HEAT; wScore = fanEff; }
        if (sunWave > 0.2 && !shaded && d.dbgSolar > wScore) { bestW = CAUSE_SUN; wScore = d.dbgSolar; }
        if (armorEff > wScore) { bestW = CAUSE_WARM_GEAR; wScore = armorEff; }
        if (d.warmFoodTicks > 0 && d.warmFoodTemp > wScore) { bestW = CAUSE_WARM_DRINK; wScore = d.warmFoodTemp; }
        if (animalW > wScore) { bestW = CAUSE_ANIMALS; wScore = animalW; }
        if (floorEff > wScore) { bestW = CAUSE_FLOOR_WARM; wScore = floorEff; }
        if (actOff > wScore) { bestW = CAUSE_ACTIVITY; wScore = actOff; }
        if (d.cachedShelter >= 0.65 && d.roomTempOffset > wScore) { bestW = CAUSE_SHELTER; wScore = d.roomTempOffset; }
        d.topWarmCause = bestW;

        byte bestC = CAUSE_NONE; double cScore = 0.4;
        if (inRealWater && d.waterTempC < 26.0) { bestC = CAUSE_COLD_WATER; cScore = (26.0 - d.waterTempC) * 0.6; }
        if (d.dbgHazardOffset < -5.0) { bestC = CAUSE_SNOW_HAZARD; cScore = 99.0; }
        if (-wcDelta > cScore) { bestC = CAUSE_WIND; cScore = -wcDelta; }
        if (!inRealWater && -wetEff > cScore) { bestC = CAUSE_WET_EVAP; cScore = -wetEff; }
        if (radSoul > cScore) { bestC = CAUSE_SOUL_FIRE; cScore = radSoul; }
        if (radCold > cScore) { bestC = CAUSE_ICE; cScore = radCold; }
        if (-fanEff > cScore) { bestC = CAUSE_FAN_COOL; cScore = -fanEff; }
        if (-floorEff > cScore) { bestC = CAUSE_FLOOR_COLD; cScore = -floorEff; }
        if (-altOff > cScore) { bestC = CAUSE_ALTITUDE; cScore = -altOff; }
        if (-caveOff > cScore) { bestC = CAUSE_CAVE_COOL; cScore = -caveOff; }
        if (d.coolFoodTicks > 0 && -d.coolFoodTemp > cScore) { bestC = CAUSE_COOL_DRINK; cScore = -d.coolFoodTemp; }
        if (d.spicyPhase == 2 && 0.9 > cScore) { bestC = CAUSE_SPICY_SWEAT; cScore = 0.9; }
        if (d.armorNetherShield > 0.5 && -(armorEff + enchEff) > cScore) { bestC = CAUSE_NETHER_WARD; cScore = -(armorEff + enchEff); }
        if (shaded && d.dbgBiome > 25.0 && 1.8 > cScore) { bestC = CAUSE_SHADE; cScore = 1.8; }
        if (d.dbgSolar < -1.5 && -d.dbgSolar > cScore) { bestC = CAUSE_NIGHT_AIR; cScore = -d.dbgSolar; }
        d.topCoolCause = bestC;
    }

    // ==================== ARMOR, ENCHANTMENTS & CURIOS CACHE ====================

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
        boolean cardboard = false, powderBoots = false, woolOrLeatherBoots = false;
        boolean frostHelmet = false, crocChest = false, roadrunner = false, divingHelmet = false, anyDiving = false;

        EquipmentSlot[] slots = {EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET};
        double[] weights = {0.9, 1.4, 1.1, 0.8};
        for (int i = 0; i < slots.length; i++) {
            ItemStack st = player.getItemBySlot(slots[i]);
            if (st.isEmpty()) continue;

            fireProtSum += getEnchantLevelSafe(level, st, Enchantments.FIRE_PROTECTION);
            if (slots[i] == EquipmentSlot.FEET) {
                frostWalkerLvl = Math.max(frostWalkerLvl, getEnchantLevelSafe(level, st, Enchantments.FROST_WALKER));
                if (st.canWalkOnPowderSnow(player)) {
                    powderBoots = true;
                    woolOrLeatherBoots = true;
                }
            }
            if (slots[i] == EquipmentSlot.HEAD) {
                respirationLvl = Math.max(respirationLvl, getEnchantLevelSafe(level, st, Enchantments.RESPIRATION));
            }

            String id = BuiltInRegistries.ITEM.getKey(st.getItem()).toString().toLowerCase(Locale.ROOT);
            double w = weights[i];

            DyedItemColor dyed = st.get(DataComponents.DYED_COLOR);
            if (dyed != null) {
                int rgb = dyed.rgb();
                double lum = (0.299 * ((rgb >> 16) & 0xFF) + 0.587 * ((rgb >> 8) & 0xFF) + 0.114 * (rgb & 0xFF)) / 255.0;
                if (lum > 0.80) albedo -= 0.35;
                else if (lum < 0.20) albedo += 0.35;
            }

            if (TemperatureCompat.isCreateLoaded() && id.startsWith("create:")) {
                if (TemperatureCatalog.isCreateDivingId(id)) {
                    anyDiving = true;
                    if (slots[i] == EquipmentSlot.HEAD && TemperatureCatalog.isCreateDivingHelmetId(id)) {
                        divingHelmet = true;
                    }
                    diveInsul += 0.22 * (slots[i] == EquipmentSlot.CHEST ? 1.2 : 1.0);
                    windBlock += 0.10 * w;
                    if (id.contains("netherite")) {
                        cold += 0.25 * w;
                        netherShield += 1.31 * w; // consistent Netherite heat ward, NO desert sun heat!
                    } else {
                        metal += 0.45 * w;
                    }
                    continue;
                }
                if (id.contains("cardboard_")) {
                    cardboard = true; cold += 0.55 * w; windBlock += 0.06 * w; wetRet += 0.30 * w;
                    continue;
                }
            }

            if (TemperatureCompat.isStarcatcherLoaded() && id.startsWith("starcatcher:")
                    && id.contains("fisherman") && id.contains("hat")) {
                sunShade += 2.2;
                continue;
            }
            if (st.is(Items.CARVED_PUMPKIN)) { windBlock += 0.08; sunShade += 0.8; continue; }
            if (st.is(Items.TURTLE_HELMET)) { sunShade += 1.6; diveInsul += 0.20; continue; }
            if (!(st.getItem() instanceof ArmorItem armor)) continue;

            List<String> t = TemperatureCatalog.tokenize(id);
            if (TemperatureCompat.isAlexsMobsLoaded() && id.startsWith("alexsmobs:")) {
                if (id.contains("froststalker_helmet")) { frostHelmet = true; continue; }
                if (id.contains("crocodile_chestplate")) { crocChest = true; windBlock += 0.06 * w; continue; }
                if (id.contains("roadrunner_boots")) { roadrunner = true; continue; }
                if (id.contains("sombrero")) { sunShade += 2.6; continue; }
                if (id.contains("rocky_chestplate")) { sunShade += 0.8; windBlock += 0.08 * w; continue; }
                if (id.contains("spiked_turtle_shell")) { sunShade += 1.8; diveInsul += 0.22; continue; }
                if (id.contains("frontier_cap")) { cold += 1.8; windBlock += 0.10; wetRet += 0.25; continue; }
            }

            if (TemperatureCatalog.isInsulatingArmor(armor, t)) {
                cold += 1.15 * w; windBlock += 0.08 * w; wetRet += 0.24 * w;
                if (slots[i] == EquipmentSlot.HEAD && armor.getMaterial().is(ArmorMaterials.LEATHER)) sunShade += 2.1;
                if (slots[i] == EquipmentSlot.FEET) {
                    if (armor.getMaterial().is(ArmorMaterials.LEATHER)) powderBoots = true;
                    woolOrLeatherBoots = true;
                }
            } else if (armor.getMaterial().is(ArmorMaterials.NETHERITE)) {
                // Consistent -5.5C full-set heat ward (zero desert sun heating!)
                cold += 0.20 * w; windBlock += 0.10 * w;
                netherShield += 1.31 * w;
                metalWetChill += 0.30 * w;
            } else if (armor.getMaterial().is(ArmorMaterials.IRON)) {
                windBlock += 0.09 * w; metal += 0.50 * w; metalWetChill += 0.55 * w;
            } else if (armor.getMaterial().is(ArmorMaterials.GOLD)) {
                windBlock += 0.06 * w; metal += 0.38 * w; metalWetChill += 0.45 * w;
            } else if (armor.getMaterial().is(ArmorMaterials.CHAIN)) {
                windBlock += 0.02 * w; metal += 0.25 * w; metalWetChill += 0.30 * w;
            }
        }

        // Cached Curios belt lanterns (zero per-tick reflection!)
        CuriosThermal ct = TemperatureCompat.scanCuriosThermal(player);
        data.curiosWarmCached = ct.warmDryBonus();
        data.curiosSoulCoolCached = ct.soulCoolBonus();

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
        data.hasInsulatedBoots = powderBoots;
        data.hasLeatherOrWoolBoots = woolOrLeatherBoots;
        data.hasFroststalkerHelmet = frostHelmet;
        data.hasCrocodileChestplate = crocChest;
        data.hasRoadrunnerBoots = roadrunner;
        data.hasDivingHelmet = divingHelmet;
        data.hasDivingArmor = anyDiving;
        data.frostWalkerLvlCached = frostWalkerLvl;
        data.respirationLvlCached = respirationLvl;
        data.enchantHeatShield = Math.min(4.0, fireProtSum * 0.28);
    }

    // ==================== WHISPERS (7 SHORT FITTING EASTER EGGS) ====================

    private static void contextualWhispers(ServerPlayer player, PlayerTempData data, RoomExtra rx,
                                           BiomeClimate bc, boolean isNether, boolean isEnd, boolean hasNaturalCycle,
                                           boolean localRaining, boolean localSnowing, boolean inWater,
                                           double sunWave, long dayTick, double outdoorAmbient, int y, boolean holdingBed) {
        if (data.loginTicks < 100 || inWater) return;
        if (isNether && holdingBed) TemperatureEffects.tryEasterEgg(player, data, "ee_nether_bed", 0xFF8852, 0.30, 16000);
        if (player.hasEffect(MobEffects.FIRE_RESISTANCE) && data.coreTemp >= 38.0) {
            TemperatureEffects.whisper(player, data, "fire_res_shield", 0xF2C84B, 3600, false, false);
        }
        if (data.cachedFanKind == 1) TemperatureEffects.whisper(player, data, "create_fan_hot", 0xFF9844, 3000, false, false);
        else if (data.cachedFanKind == 3) TemperatureEffects.whisper(player, data, "create_fan_ice", 0x8CE0FF, 3000, false, false);
        else if (data.cachedFanKind == 2) TemperatureEffects.whisper(player, data, "create_fan_mist", rx.steamFanMist ? 0xF5D8B8 : 0x7ADCF0, 3000, false, false);
        else if (data.cachedFanKind == 5) TemperatureEffects.whisper(player, data, "create_fan_soul", 0x74E4FF, 3000, false, false);

        if (data.cachedAmethystGeode && data.shelterKind == ShelterKind.CAVE) {
            TemperatureEffects.whisper(player, data, "amethyst_geode", 0xD2AEFF, 4200, false, false);
        }
        if (data.cachedLavaProx > 0.32 && !rx.lavaBehindGlass && !rx.lavaBehindSolidWall) {
            TemperatureEffects.whisper(player, data, "lava_heat", 0xFF9638, 2800, false, false);
            return;
        }
        if ((data.cachedHasShade || data.cachedSunShadow) && !isNether && !isEnd && rx.blendedAmbientC > 26.0 && sunWave > 0.25) {
            TemperatureEffects.whisper(player, data, "tree_shade", 0xA8DFB0, 3600, false, false);
            return;
        }
        if (isNether) {
            TemperatureEffects.whisper(player, data, bc.soulNether() ? "nether_soul_draft"
                    : (bc.warpedNether() ? "nether_warped" : "nether_heat"), 0xEE7848, 4200, false, false);
            return;
        }
        if (isEnd) {
            TemperatureEffects.whisper(player, data, bc.endSulfur() ? "end_sulfur_vent" : "end_void_chill", 0xC4A8EE, 4200, false, false);
            return;
        }
        if (hasNaturalCycle && !localRaining && !localSnowing) {
            if (bc.desert() && sunWave > 0.35 && data.shelterKind == ShelterKind.OPEN) {
                TemperatureEffects.whisper(player, data, "desert_dry_heat", 0xF0C070, 4200, false, false);
            } else if (dayTick >= 5500L && dayTick <= 6800L && rx.blendedAmbientC >= 18.0 && rx.blendedAmbientC <= 24.0) {
                TemperatureEffects.tryEasterEgg(player, data, "ee_praise_sun", 0xFFE27A, 0.12, 16000);
            } else if (y > 125 && outdoorAmbient < 4.0 && data.shelterKind == ShelterKind.OPEN) {
                TemperatureEffects.whisper(player, data, "mountain_thin_air", 0xB8D4E8, 3800, false, false);
            }
        }
    }

    // ==================== SCENARIO RESOLVER (HAZARD -> STRESS -> ENV -> TIME) ====================

    private static String resolveScenarioKey(ServerPlayer player, PlayerTempData data, RoomExtra rx,
                                               BiomeClimate bc, TemperatureState curState,
                                               boolean inWater, boolean inRealWater, boolean heatedBath,
                                               boolean inRain, boolean inSnow, boolean localRaining, boolean localSnowing,
                                               boolean isStorm, boolean isNether, boolean isEnd, boolean hasNaturalCycle,
                                               long dayTick, double sunWave, double outdoorAmbient, int y,
                                               double heldNet, boolean warmingHandsNow, boolean hasRealCampfire,
                                               double radSoulCool, double leakPull, boolean holdingRod,
                                               boolean deepColdDive, double frontOffset, boolean shaded) {
        if (data.scenarioOverrideTicks > 0 && !data.scenarioOverride.isEmpty()) return data.scenarioOverride;
        if (player.isInLava()) return "in_lava";
        if (player.isOnFire()) return "on_fire";
        if (player.isInPowderSnow) return data.hasInsulatedBoots ? "snow_boots" : "powder_snow";

        // Active extreme/core stress ALWAYS takes priority over trivial actions like Warming Hands!
        if (curState == TemperatureState.CRITICAL_HYPERTHERMIA || curState == TemperatureState.HEATSTROKE) return "heatstroke";
        if (curState == TemperatureState.CRITICAL_HYPOTHERMIA || curState == TemperatureState.SEVERE_HYPOTHERMIA) return "hypothermia";

        if (data.cachedLavaProx > 0.60 && !rx.lavaBehindGlass && !rx.lavaBehindSolidWall) return "scorching_lava";
        if (data.cachedLavaProx > 0.32 && !rx.lavaBehindGlass && !rx.lavaBehindSolidWall) return "lava_heat";
        if (data.cachedOpenFireProx > 0.28) return data.shelterKind == ShelterKind.TREE_SHADE ? "wildfire_heat" : "open_flame";
        if (data.cachedFanKind == 1) return "blaze_fan";
        if (data.cachedFanKind == 3) return "ice_fan";
        if (data.cachedFanKind == 2) return rx.steamFanMist ? "sauna_room" : "water_fan";
        if (data.cachedFanKind == 5) return "soul_fan";
        if (data.cachedSauna) return "sauna_room";
        if (heatedBath) return bc.hotSprings() ? "hot_spring" : "warm_bath";
        if (data.cachedInWaterCauldron) return "cauldron_dip";

        if (inRealWater) {
            if (data.hydroVentProx > 0.20) return "hydrothermal_vent";
            if (rx.soulBubbleProx > 0.25) return "soul_ac";
            if (data.aquiferWater) return "flooded_cave";
            if (bc.warmRiver()) return "warm_river";
            if (data.waterDepth >= 22 && data.waterTempC < 10.0) return "abyssal_dive";
            if (deepColdDive) return "deep_ocean";
            if (data.hasDivingArmor) return "diving_suit";
            if (bc.frozenOcean()) return "icy_swim";
            if (data.waterTempC < 12.0) return "cold_swim";
            if (bc.warmOcean() || bc.lukewarmOcean()) return "coral_swim";
            return data.coreTemp > 38.0 ? "cooling_dip" : "swimming";
        }

        if (data.indoorHeatBuildup > 0.72 && TemperatureConfig.COMMON.enableStuffySmoke.get()) return "stuffy_hearth";
        if (warmingHandsNow && !curState.isHeatStress()) return "warming_hands";

        if (data.externalWetness > 0.20) {
            if (isNether || hasRealCampfire || data.cachedStoveProx > 0.25) return "steam_drying";
            if (inRain) return isStorm ? "soaked_storm" : (outdoorAmbient < 14.0 ? "chilled_rain" : "warm_rain_walk");
            if (!data.cachedEnclosedForPool) {
                if (data.postSwimTicks > 0 && data.lastWindFactor > 0.30) {
                    return outdoorAmbient < 15.0 ? "post_swim_chill" : "post_swim_breeze";
                }
                if (data.lastWindFactor > 0.48) return outdoorAmbient < 13.0 ? "wet_wind_chill" : "evap_breeze";
                if (hasNaturalCycle && sunWave > 0.25 && !shaded && !localRaining && !localSnowing) return "sun_drying";
                return bc.beach() ? "beach_breeze" : "air_drying";
            }
            return "damp_indoors";
        }

        if (data.cachedEnclosedForPool && data.cachedOpeningLeak >= 0.08) {
            if (leakPull < -1.5) return data.cachedOpenDoor ? "open_door_draft" : "cold_leak";
            if (leakPull > 1.5) return "hot_draft";
        }
        if (radSoulCool >= 2.0) return isNether ? "soul_ac" : "soul_flame";
        if (hasRealCampfire) {
            if (outdoorAmbient < 4.0) return "campfire_snow";
            if (hasNaturalCycle && dayTick >= 13200L && dayTick < 22500L) return "campfire_night";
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
        if (data.rawColdSum > 2.5) return data.cachedIceCrate ? "ice_crate" : "near_ice";
        if (holdingRod) {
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
            return shaded && hasNaturalCycle && sunWave > 0.2 ? "porch_shade" : "cliff_overhang";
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
            if (data.cachedGlassRoof > 0.35 && data.cachedTintedGlassRoof < 0.2 && hasNaturalCycle && sunWave > 0.2) return "sunlit_glass";
            if (data.cachedChimneyFlue && data.cachedHasLitHeatSource) return "chimney_hearth";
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
        if (data.cachedSunShadow && !data.cachedHasRoof && hasNaturalCycle && sunWave > 0.2 && rx.blendedAmbientC > 24.0) return "cast_shadow";
        if (data.cachedOnSunBakedFloor && hasNaturalCycle && sunWave > 0.3 && rx.blendedAmbientC > 24.0) return "sunbaked_ground";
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

        if (heldNet <= -1.2 && data.coreTemp > 37.3) return "chilled_pack";
        if (heldNet >= 1.2 && (outdoorAmbient < 14.0 || y < 48)) return "torch_warmth";
        if (data.bedWarmthTicks > 0 && outdoorAmbient < 18.0) return "bed_warmth";
        if (data.mealTicks > 0 && data.hotMealFresh) return "hot_meal_fresh";
        if (data.spicyTicks > 0) return data.spicyPhase == 2 ? "spicy_sweat" : "spicy_kick";
        if (data.coolFoodTicks > 0 && data.coolFoodTicks >= data.warmFoodTicks) return "cool_drink";
        if (data.warmFoodTicks > 0) return "hot_meal";

        if (frontOffset >= 2.5 && outdoorAmbient >= 27.0) return "heatwave";
        if (frontOffset <= -2.5 && outdoorAmbient < 10.0) return "cold_snap";

        if (outdoorAmbient < -1.0) return "frosty_air";
        if (outdoorAmbient < 9.0) return (hasNaturalCycle && (dayTick >= 22500L || dayTick < 1200L)) ? "hoarfrost_dawn" : "chilly_day";
        if (outdoorAmbient > 28.0) return (hasNaturalCycle && dayTick >= 4500L && dayTick <= 8500L) ? "sweltering_noon" : "hot_day";
        if (bc.beach() || bc.oceanOrRiver()) return "sea_breeze";

        // Accurate Minecraft Java tick windows (0 = 6:00 AM sunrise, 1000 = 7:00 AM, 6000 = noon, 12000 = sunset)
        if (!hasNaturalCycle) return "mild_day";
        if (dayTick >= 22500L || dayTick < 1200L) return "dawn";
        if (dayTick < 4500L) return "morning";
        if (dayTick <= 8500L) return "mild_day";
        if (dayTick < 11800L) return "afternoon";
        if (dayTick < 13200L) return "dusk";
        if (outdoorAmbient < 18.0) return "cool_night";
        return outdoorAmbient > 24.0 ? "warm_night" : "mild_night";
    }

    private static String computeEffectHintKey(ServerPlayer player, PlayerTempData data, TemperatureState state) {
        if (state == TemperatureState.CRITICAL_HYPOTHERMIA || state == TemperatureState.SEVERE_HYPOTHERMIA
                || state == TemperatureState.HEATSTROKE || state == TemperatureState.CRITICAL_HYPERTHERMIA) {
            return "foliostemperature.effect.collapse";
        }
        if (state.ordinal() <= TemperatureState.HYPOTHERMIA.ordinal()) return "foliostemperature.effect.cold_slow";
        if (state.ordinal() >= TemperatureState.HEAT_EXHAUSTION.ordinal()) return "foliostemperature.effect.heat_weak";
        if (state.ordinal() >= TemperatureState.SWEATING.ordinal()) return "foliostemperature.effect.sweat";
        if (state.isColdStress() && !data.suppressColdDrain) return "foliostemperature.effect.shiver";
        if (player.hasEffect(MobEffects.FIRE_RESISTANCE) && data.coreTemp >= 37.6) return "foliostemperature.effect.shield";
        if (data.indoorHeatBuildup > 0.72 && TemperatureConfig.COMMON.enableStuffySmoke.get()) return "foliostemperature.effect.stuffy";
        if (data.hearthWarmthActive) return "foliostemperature.effect.hearth";
        if (data.bedWarmthTicks > 0) return "foliostemperature.effect.rested";
        if (data.afterdropTicks > 0) return "foliostemperature.effect.afterdrop";
        return "";
    }

    /** Plain torches & lanterns mute completely underwater; Soul stays cool everywhere! */
    private static double getHeldThermal(ItemStack stack, boolean offhand, boolean inRealWater) {
        if (stack.isEmpty()) return 0.0;
        Item item = stack.getItem();
        ItemTempTag tag = TemperatureCatalog.classifyItemTag(stack);
        if (tag == ItemTempTag.POCKET_WARMER) {
            if (inRealWater) return item == Items.LAVA_BUCKET ? (offhand ? 0.6 : 0.4) : 0.0;
            return item == Items.LAVA_BUCKET ? (offhand ? 3.0 : 2.2) : (offhand ? 2.4 : 1.6);
        }
        if (tag == ItemTempTag.SOUL_COOL) return offhand ? -2.0 : -1.4;
        if (tag == ItemTempTag.COOL_PACK) {
            if (item == Items.BLUE_ICE) return offhand ? -2.6 : -1.9;
            if (item == Items.PACKED_ICE) return offhand ? -2.2 : -1.6;
            if (item == Items.ICE || item == Items.POWDER_SNOW_BUCKET) return offhand ? -1.9 : -1.3;
            return offhand ? -1.4 : -1.0;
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
