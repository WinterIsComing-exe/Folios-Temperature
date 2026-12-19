package com.foliostemperature;

import com.foliostemperature.FoliosTemperature.BalancePreset;
import com.foliostemperature.FoliosTemperature.ItemTempTag;
import com.foliostemperature.FoliosTemperature.ShelterKind;
import com.foliostemperature.FoliosTemperature.TemperatureConfig;
import com.foliostemperature.FoliosTemperature.TemperatureState;
import com.foliostemperature.TemperatureCatalog.BiomeClimate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ArmorItem;
import net.minecraft.world.item.ArmorMaterials;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.phys.Vec3;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

public final class TemperaturePhysics {
    private static final double COMFORT_LOW_C = 17.0;
    private static final double COMFORT_HIGH_C = 25.0;

    private TemperaturePhysics() {}

    /** Smooth diminishing-returns saturation curve: bounded [0, max), zero cliff caps. */
    public static double saturate(double rawSum, double max, double k) {
        if (rawSum <= 0.0 || max <= 0.0 || k <= 0.0) return 0.0;
        return max * (1.0 - Math.exp(-rawSum / k));
    }

    /**
     * NOAA / Environment Canada Wind Chill delta in degC (Ta <= 10C, V > 4.8 km/h),
     * smoothly blended across 10..14C and capped at -18C delta to avoid runaway speeds.
     */
    private static double computeWindChillDelta(double airC, double windKmh) {
        if (airC >= 14.0 || windKmh <= 4.8) return 0.0;
        double vPow = Math.pow(Math.min(windKmh, 80.0), 0.16);
        double wc = 13.12 + 0.6215 * airC - 11.37 * vPow + 0.3965 * airC * vPow;
        double delta = Math.min(0.0, wc - airC);
        double blend = Mth.clamp((14.0 - airC) / 4.0, 0.0, 1.0);
        return Mth.clamp(delta * blend, -18.0, 0.0);
    }

    /**
     * NWS Rothfusz Heat Index delta in degC (Ta >= 27C, RH >= 40%),
     * smoothly blended across 24..27C and capped at +14C delta.
     */
    private static double computeHeatIndexDelta(double airC, double rhPct) {
        if (airC <= 24.0 || rhPct < 30.0) return 0.0;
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
        double delta = Math.max(0.0, hiC - airC);
        double blendT = Mth.clamp((airC - 24.0) / 3.0, 0.0, 1.0);
        double blendRh = Mth.clamp((rh - 30.0) / 15.0, 0.0, 1.0);
        return Mth.clamp(delta * blendT * blendRh, 0.0, 14.0);
    }

    public static void tickPlayer(ServerPlayer player, TemperatureData.PlayerTempData data) {
        ServerLevel level = player.serverLevel();
        BlockPos pos = player.blockPosition();
        BalancePreset preset = TemperatureConfig.COMMON.balancePreset.get();
        data.tickTimers();

        if (data.graceTicks < 0) {
            data.graceTicks = TemperatureConfig.COMMON.gracePeriodSeconds.get() * 20;
        }

        // Clear trapped room air on same-dimension teleport (> 24 blocks jump)
        if (data.lastScanPos != null && pos.distSqr(data.lastScanPos) > 576.0) {
            data.clearSpatialRuntime();
        }

        boolean inVessel = TemperatureCatalog.isVesselEntity(player.getVehicle());
        boolean inRealWater = !inVessel && (player.isInWaterOrBubble() || player.isEyeInFluid(FluidTags.WATER));

        // 1. Spatial scan (10t radiant/wattage/entities + 40t capped BFS room simulator)
        TemperatureRoomScanner.scanIfDue(player, level, pos, inRealWater, data);
        boolean inWater = inRealWater || data.cachedInWaterCauldron;

        // 2. Cached armor & enchantment scan (dirty flag or every 20 ticks — zero per-tick registry lookups!)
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
                    data.wetness = Math.max(0.0, data.wetness - 0.30);
                    data.setScenarioMoment("shake_off_water", 60);
                    if (TemperatureConfig.COMMON.enableParticles.get()) {
                        level.sendParticles(ParticleTypes.SPLASH, player.getX(), player.getY() + 0.9, player.getZ(), 10, 0.35, 0.25, 0.35, 0.08);
                    }
                    if (TemperatureConfig.COMMON.enableDangerSound.get()) {
                        level.playSound(null, pos, SoundEvents.PLAYER_SPLASH, SoundSource.PLAYERS, 0.18f, 1.45f);
                    }
                    TemperatureEffects.whisper(player, data, "shake_off_water", 0x9BD4F5, 900, false, false);
                }
            }
        }
        data.wasOnGround = onGround;
        data.wasCrouching = crouching;

        // 4. Biome, dimension, weather & precipitation
        Holder<Biome> biomeHolder = level.getBiome(pos);
        Biome biome = biomeHolder.value();
        float rawBiomeTemp = biome.getBaseTemperature();
        float downfall = Mth.clamp(biome.getModifiedClimateSettings().downfall(), 0.0f, 1.0f);
        String biomePath = biomeHolder.unwrapKey().map(k -> k.location().getPath()).orElse("").toLowerCase(Locale.ROOT);

        boolean isNether = level.dimension() == Level.NETHER;
        boolean isEnd = level.dimension() == Level.END;
        boolean hasSky = !isNether && !isEnd && level.dimensionType().hasSkyLight();

        BiomeClimate bc = TemperatureCatalog.classifyBiome(level, biomeHolder, biomePath, rawBiomeTemp, downfall);
        data.dbgBiome = bc.baseAmbientC();
        data.dbgHumidityPct = bc.humidityPct();

        // Open carts & open Small Ships decks get wet in rain/snow unless roofed
        boolean globalRaining = hasSky && level.isRaining();
        boolean isStorm = globalRaining && level.isThundering();
        Biome.Precipitation prec = hasSky ? biome.getPrecipitationAt(pos) : Biome.Precipitation.NONE;
        boolean localRaining = globalRaining && prec == Biome.Precipitation.RAIN;
        boolean localSnowing = globalRaining && prec == Biome.Precipitation.SNOW;
        boolean inRain = localRaining && level.isRainingAt(pos.above()) && !data.cachedHasRoof;
        boolean inSnow = localSnowing && data.shelterKind == ShelterKind.OPEN;
        data.cachedInRain = inRain;
        data.cachedInSnow = inSnow;

        if (localRaining && data.shelterKind == ShelterKind.OPEN) {
            data.postRainCoolTicks = 2400;
        }
        if (localRaining || localSnowing) {
            data.dbgHumidityPct = Math.max(data.dbgHumidityPct, 82.0);
        }

        // Heated bath / hot spring detection
        boolean heatedBath = inRealWater && (bc.hotSprings()
                || data.cachedMagmaProx > 0.28
                || (data.cachedCampfireProx > 0.30 && data.shelterKind != ShelterKind.OPEN)
                || data.cachedLavaProx > 0.35);
        data.cachedInHotSpring = heatedBath;
        data.cachedInSwim = inWater;

        // 5. Serene Seasons offset & seasonal solar angle (never runs in Nether/End!)
        double seasonOffset = hasSky ? TemperatureCompat.getSeasonAmbientOffset(level, rawBiomeTemp) : 0.0;
        double solarSeasonMult = hasSky ? TemperatureCompat.getSeasonSolarMultiplier(level) : 1.0;
        data.dbgSeason = seasonOffset;

        if (hasSky && data.loginTicks > 200) {
            int sBucket = seasonOffset <= -5.0 ? -1 : (seasonOffset >= 4.0 ? 1 : 0);
            if (data.lastSeasonBucket != 99 && sBucket != data.lastSeasonBucket) {
                if (sBucket == -1) TemperatureEffects.whisper(player, data, "season_chill", 0x9BD4FF, 6000, false, false);
                else if (sBucket == 1) TemperatureEffects.whisper(player, data, "season_warmth", 0xF0C26C, 6000, false, false);
            }
            data.lastSeasonBucket = sBucket;
        }

        // 6. Solar radiation, cloud-insulated radiative night cooling & greenhouse glass
        long dayTick = Math.floorMod(level.getDayTime(), 24000L);
        double solarOffset = 0.0;
        double sunWave = 0.0;
        double dryness = (bc.jungle() || bc.swamp() || bc.lushCave()) ? 0.12 : Mth.clamp(1.0 - data.dbgHumidityPct / 100.0, 0.05, 0.92);

        if (hasSky) {
            sunWave = Math.sin((dayTick / 24000.0) * Math.PI * 2.0);
            if (sunWave > 0.0) {
                double maxSun = (4.0 + dryness * 5.0) * solarSeasonMult;
                if (globalRaining) maxSun *= 0.22;
                if (data.cachedHasShade) maxSun *= 0.26;
                // Sun-blocking headwear ONLY (leather cap / sombrero / turtle helmet) — metal helmets do NOT cool!
                double shadeCut = data.armorSunShade;
                maxSun = Math.max(0.0, maxSun - shadeCut);
                solarOffset = sunWave * maxSun;

                // Greenhouse / Sunroom passive solar gain
                if ((data.cachedGlassRoof > 0.20 || data.cachedGlassWallRatio > 0.30) && !globalRaining) {
                    double glassGain = Math.max(data.cachedGlassRoof, data.cachedGlassWallRatio * 0.7);
                    solarOffset += sunWave * 3.8 * glassGain * solarSeasonMult;
                    if (sunWave > 0.45 && bc.baseAmbientC() < 24.0) {
                        TemperatureEffects.whisper(player, data, "sunroom_glass", 0xF4DA88, 2400, false, false);
                    }
                }
                if (shadeCut >= 1.5 && sunWave > 0.55 && !data.cachedHasRoof && bc.baseAmbientC() > 24.0) {
                    TemperatureEffects.whisper(player, data, "sun_hat_shade", 0xE6D89C, 3000, false, false);
                }
            } else {
                // Radiative night cooling: strongest under clear dry skies, muted by clouds/rain!
                double cloudInsul = globalRaining ? 0.45 : 1.0;
                double nightSwing = (4.8 + dryness * 7.8) * cloudInsul;
                solarOffset = sunWave * nightSwing;
                // Clear-night frost drop through glass roofs/walls
                if (data.cachedGlassRoof > 0.25 && !globalRaining) {
                    solarOffset -= Math.abs(sunWave) * 2.2 * data.cachedGlassRoof;
                }
            }
            if (!globalRaining && data.postRainCoolTicks > 0 && data.shelterKind == ShelterKind.OPEN) {
                solarOffset -= 1.4 * Mth.clamp(data.postRainCoolTicks / 2400.0, 0.0, 1.0);
            }
        }
        data.dbgSolar = solarOffset;

        // 7. Altitude, Nether vertical gradient, caves & Frost Hollows
        double altOffset = 0.0;
        double frostHollow = 0.0;
        int y = pos.getY();
        boolean enclosedShelter = data.shelterKind == ShelterKind.INDOORS || data.shelterKind == ShelterKind.LARGE_HALL;
        if (isNether) {
            // Nether Roof (Y >= 128) is cooler/windier; lava-ocean depths (Y <= 40) are hotter!
            if (y >= 128) altOffset = -5.5;
            else if (y <= 40) altOffset = +3.5 * Mth.clamp((40.0 - y) / 15.0, 0.2, 1.0);
        } else if (hasSky) {
            if (y > 96 && !enclosedShelter) {
                altOffset = Math.max(-11.0, -(y - 96) * 0.052);
            } else if (y < 52 && (data.shelterKind == ShelterKind.CAVE || data.shelterKind == ShelterKind.INDOORS) && !bc.specialCave()) {
                double depth = Mth.clamp((52.0 - y) / 36.0, 0.0, 1.0);
                double outside = bc.baseAmbientC() + seasonOffset + solarOffset;
                double caveRock = y < -30 ? 20.5 : 15.0;
                altOffset = (caveRock - outside) * depth * 0.48;
            }
            // Frost hollow pooling on calm clear nights
            if (data.shelterKind == ShelterKind.OPEN && !globalRaining && sunWave < -0.25) {
                double hollowDepth = TemperatureRoomScanner.estimateFrostHollow(level, pos);
                if (hollowDepth > 0.0) {
                    frostHollow = -3.8 * hollowDepth * Math.abs(sunWave);
                }
            }
        }
        data.dbgAltitude = altOffset;
        data.dbgFrostHollow = frostHollow;

        // Smooth narrow biome borders so crossing tiny strips doesn't cause jarring whiplash
        double rawOutdoorAmbient = bc.baseAmbientC() + seasonOffset + solarOffset + altOffset + frostHollow;
        if (!data.outdoorAmbientSeeded || Math.abs(rawOutdoorAmbient - data.smoothedOutdoorAmbient) > 18.0) {
            data.smoothedOutdoorAmbient = rawOutdoorAmbient;
            data.outdoorAmbientSeeded = true;
        } else {
            data.smoothedOutdoorAmbient += (rawOutdoorAmbient - data.smoothedOutdoorAmbient) * (0.28 * dt);
        }
        double outdoorAmbient = data.smoothedOutdoorAmbient;

        // 8. Wind estimation (leeward windbreaks, altitude, storm, ships/carts/horses/minecarts/elytra/riptide)
        double windFactor;
        if (isEnd) {
            windFactor = enclosedShelter ? 0.04 : (bc.endSmall() ? 1.0 : 0.48);
        } else if (isNether) {
            windFactor = y >= 128 ? 0.55 : (bc.soulNether() && !enclosedShelter ? 0.52 : (bc.basaltNether() ? 0.35 : 0.12));
        } else {
            windFactor = enclosedShelter ? (data.cachedOpeningLeak * 0.25) : data.cachedOpenSides * (data.cachedHasRoof ? 0.18 : 0.72);
            if (!enclosedShelter && y > 95) windFactor += Mth.clamp((y - 95) / 80.0, 0.0, 0.60);
            if ((localRaining || localSnowing) && data.shelterKind == ShelterKind.OPEN) windFactor += isStorm ? 0.60 : 0.28;
            if ((bc.oceanOrRiver() || bc.beach()) && !enclosedShelter) windFactor += 0.24;
            // Transport speed-based wind chill (ships, carts, horses, camels, minecarts, ice boat highways!)
            Entity vehicle = player.getVehicle();
            if (vehicle != null && !enclosedShelter) {
                double horizSpeed = Math.sqrt(vehicle.getDeltaMovement().horizontalDistanceSqr());
                windFactor += Mth.clamp(horizSpeed * 1.45, 0.0, 1.15);
            }
            if (player.isFallFlying()) windFactor += 1.25;
            if (player.isAutoSpinAttack()) windFactor += 1.10; // Riptide trident!
        }
        // Apply Wildbound-style 2-high leeward windbreak + armor wind blocking
        if (!enclosedShelter && data.cachedWindbreakFactor > 0.0) {
            windFactor *= (1.0 - data.cachedWindbreakFactor);
        }
        windFactor = Math.max(0.0, windFactor - data.armorWindBlock * (1.0 - data.cachedShelter));
        windFactor += data.cachedFanWind;
        data.lastWindFactor = Mth.clamp(windFactor, 0.0, 2.0);
        data.dbgWindKmh = data.lastWindFactor * 28.0;

        if (localRaining && !data.wasRaining && data.shelterKind == ShelterKind.OPEN && data.loginTicks > 100) {
            TemperatureEffects.whisper(player, data, "first_rain_drops", 0x9ACBF0, 2400, false, false);
        }
        data.wasRaining = localRaining;

        // 9. Thermal shock (real harsh dimension/biome jumps only)
        boolean currentlyOnFire = player.isOnFire();
        data.cachedBurningNow = currentlyOnFire || player.isInLava() || data.cachedLavaProx > 0.62;

        if (TemperatureConfig.COMMON.enableThermalShock.get() && data.graceTicks == 0 && data.loginTicks > 120) {
            double jump = rawOutdoorAmbient - data.recentAmbientAvg;
            if (Math.abs(jump) >= 24.0 && data.shelterKind == ShelterKind.OPEN && data.shockTicks < 100) {
                data.shockTicks = 560;
                data.shockSign = jump < 0 ? -1 : 1;
                String key = jump < 0 ? "thermal_shock_cold"
                        : (data.acclimation < -0.25 ? "thermal_shock_hot_adapted" : "thermal_shock_hot");
                TemperatureEffects.whisper(player, data, key, jump < 0 ? 0x74C8FF : 0xFF8C42, 1800, false, false);
            }
        }
        if (data.loginTicks <= 40) {
            data.recentAmbientAvg = rawOutdoorAmbient;
        } else {
            data.recentAmbientAvg += (rawOutdoorAmbient - data.recentAmbientAvg) * 0.0007;
        }

        // 10. Water immersion, cauldrons, hot springs, drying rates (per-material!) & afterdrop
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
                } else if (gimmicks && !data.cachedInWaterCauldron && outdoorAmbient < 8.0 && data.bodyTemp >= 36.2) {
                    data.bodyTemp = Math.max(34.5, data.bodyTemp - 0.35);
                    data.setScenarioMoment("cold_shock", 80);
                    playSound(level, pos, SoundEvents.PLAYER_HURT_FREEZE, 0.22f, 1.15f);
                    TemperatureEffects.whisper(player, data, "cold_shock", 0x78CCFF, 1200, false, false);
                } else if (bc.baseAmbientC() < 0.0 && !data.cachedInWaterCauldron) {
                    if (!TemperatureEffects.tryEasterEgg(player, data, "ee_revenant", 0xB8DCFF, 0.10, 14000)) {
                        TemperatureEffects.whisper(player, data, "icy_swim", 0x8CD6FF, 1800, false, false);
                    }
                } else if (data.cachedInWaterCauldron) {
                    data.setScenarioMoment("cauldron_dip", 60);
                }
            }
            if (heatedBath && TemperatureConfig.COMMON.enableParticles.get() && player.tickCount % 18 == 0) {
                level.sendParticles(ParticleTypes.CLOUD, player.getX(), player.getY() + 0.85, player.getZ(), 1, 0.35, 0.15, 0.35, 0.015);
            }
            data.wasInWater = true;
            data.wasInHotSpring = heatedBath;
            data.postSwimTicks = 0;
            data.wetness = Math.min(1.0, data.wetness + (data.cachedInWaterCauldron ? 0.35 : 0.60) * dt);
        } else {
            if (data.wasInWater) {
                data.wasInWater = false;
                if (data.wasInHotSpring && gimmicks) {
                    data.setComfort(1, 500);
                    data.setScenarioMoment("steamed_relaxed", 90);
                    TemperatureEffects.whisper(player, data, "steamed_relaxed", 0xF5D4A0, 1600, false, false);
                } else if (data.wetness > 0.25) {
                    data.postSwimTicks = 320;
                    if (data.bodyTemp < 35.0 && data.wetness > 0.35) {
                        data.afterdropTicks = 100; // Realistic 5s steam-off afterdrop lag!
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
                if (inSnow) {
                    data.wetness = Math.min(0.45, data.wetness + 0.02 * dt);
                    TemperatureEffects.whisper(player, data, isStorm ? "blizzard_walk" : "falling_snow", 0xBCE0FF, 2200, false, false);
                }
                double sunDry = (!data.cachedHasShade && !globalRaining && sunWave > 0.2 && !data.cachedHasRoof) ? 0.022 : 0.0;
                double fireDry = (data.rawStrongSum * 0.008) + (data.rawDomesticSum * 0.006) + (data.rawLavaSum * 0.014);
                double humiditySlow = Mth.clamp(1.25 - data.dbgHumidityPct / 120.0, 0.45, 1.2);
                double retentionMult = Mth.lerp(data.armorWetRetention, 1.25, 0.65); // bare/metal dries faster than soggy wool/leather
                double netherEvap = isNether ? 0.24 : (bc.desert() && sunWave > 0.3 ? 0.045 : 0.0);
                double drySpeed = (0.018 + sunDry + netherEvap + (data.cachedHomeHearth ? 0.022 : 0.0)
                        + fireDry + data.cachedShelter * 0.012 + data.lastWindFactor * 0.014) * humiditySlow * retentionMult;
                data.wetness = Math.max(0.0, data.wetness - drySpeed * dt);
            }
        }

        // 11. Convective Room Air (wattage / volume), Stack Effect, Thermal Lag, Night Flush & Stuffiness
        double shelter = Mth.clamp(data.cachedShelter * TemperatureConfig.COMMON.shelterStrength.get(), 0.0, 0.92);
        double roomHeatMult = TemperatureConfig.COMMON.roomHeatStrength.get();
        double shelteredBase = isNether
                ? Mth.lerp(shelter * 0.56, outdoorAmbient, 31.0)
                : (isEnd ? Mth.lerp(shelter * 0.72, outdoorAmbient, 17.5)
                : Mth.lerp(shelter * 0.70, outdoorAmbient, 20.0));

        double leakPull = 0.0;
        double stuffyHeat = 0.0;
        boolean roomEnclosed = data.shelterKind == ShelterKind.INDOORS
                || data.shelterKind == ShelterKind.LARGE_HALL
                || data.shelterKind == ShelterKind.CAVE;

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
                    data.cachedVentilation + (data.cachedChimneyFlue ? 0.58 : 0.0), 0.0, 1.0);
            double stackMult = TemperatureConfig.COMMON.enableStackEffect.get()
                    ? (1.0 + data.cachedHighVentRatio * 0.95) : 1.0;
            double ventDump = Mth.clamp(effectiveVent * stackMult * 0.42, 0.0, 0.78);
            double seal = 1.0 - Mth.clamp(data.cachedOpeningLeak, 0.0, 1.0);
            double volScale = Math.sqrt(Math.max(8, data.cachedRoomVolume));

            // Convective wattage-driven room temperature offset (torches/candles/stoves/furnaces/campfires/lava ALL count!)
            if (data.roomTotalWatts >= 0.5) {
                double targetRoom = (data.roomTotalWatts / volScale)
                        * 4.8 * data.cachedInsulationFactor
                        * (0.45 + seal * 0.55)
                        * (1.0 - ventDump)
                        * roomHeatMult;
                targetRoom = Mth.clamp(targetRoom, -12.0, 24.0);
                double buildupRate = (0.055 + Math.min(0.08, Math.abs(data.roomTotalWatts) * 0.002)) * dt;
                data.roomTempOffset += (targetRoom - data.roomTempOffset) * buildupRate;
            } else if (data.roomTotalWatts < -0.5) {
                // Unheated cold ice/crate cellar
                double coldGoal = Mth.clamp((data.roomTotalWatts / volScale) * 4.5 - data.cachedColdWallBleed * 3.5, -12.0, -0.5);
                data.roomTempOffset += (coldGoal - data.roomTempOffset) * (0.04 * dt);
            } else {
                // Unheated room drifts gently toward insulated outside climate + cold wall bleed
                double goal;
                if (outdoorAmbient < 12.0) {
                    goal = Mth.clamp((outdoorAmbient - 15.0) * 0.32 - data.cachedColdWallBleed * 4.2, -11.0, 0.0);
                } else if (outdoorAmbient > 27.0) {
                    goal = Mth.clamp((22.0 - outdoorAmbient) * 0.42 * (0.5 + data.cachedThermalMass * 0.7), -6.5, 0.0);
                } else {
                    goal = -data.cachedColdWallBleed * 3.5;
                }
                // Night flush cooling: open vents on a cool night flush indoor heat 2.5x faster!
                double rate = ((outdoorAmbient < shelteredBase + data.roomTempOffset - 2.0 && effectiveVent > 0.45) ? 0.065 : 0.020) * dt;
                data.roomTempOffset += (goal - data.roomTempOffset) * rate;
            }
            data.roomTempOffset = Mth.clamp(data.roomTempOffset, -12.0, 24.0);

            // Thermal Lag / Flywheel (thick stone/brick/terracotta rooms absorb daytime heat & release gently at night)
            if (TemperatureConfig.COMMON.enableThermalLag.get() && data.cachedThermalMass > 0.20) {
                double lagTarget = Mth.clamp((outdoorAmbient - 20.0) * 0.22 * data.cachedThermalMass, -4.0, 5.0);
                data.roomThermalLag += (lagTarget - data.roomThermalLag) * (0.004 * dt);
            } else {
                data.roomThermalLag *= Math.pow(0.99, dt * 20.0);
            }

            // Stuffiness: ONLY builds when enclosed with significant heat watts (>= 12W) and poorly vented!
            // (Prevents normal starter cabins with 1 furnace + 4 torches from getting choked by smoke!)
            boolean stuffyRisk = data.roomTotalWatts >= 12.0 && effectiveVent < 0.68 && !data.cachedChimneyFlue;
            if (stuffyRisk) {
                double wattPressure = Mth.clamp((data.roomTotalWatts - 10.0) / 28.0, 0.25, 1.0);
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
                if (data.wasStuffy && effectiveVent >= 0.60) {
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

            if (data.cachedOpeningLeak > 0.15) {
                double roomAirNow = shelteredBase + data.roomTempOffset + stuffyHeat;
                double delta = outdoorAmbient - roomAirNow;
                leakPull = delta * data.cachedOpeningLeak * 0.40;
                if (delta < -3.0 && data.cachedOpenDoor) {
                    TemperatureEffects.whisper(player, data, "open_door_draft", 0x9ACCEB, 2400, false, false);
                } else if (delta > 3.0 && data.cachedOpenDoor) {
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

        // 12. Acclimatization drift (real exposure only)
        if (TemperatureConfig.COMMON.enableAcclimatization.get()) {
            double speedMult = TemperatureConfig.COMMON.acclimationSpeedMultiplier.get();
            boolean exposed = !roomEnclosed || isNether || isEnd || data.roomTempOffset < -2.0 || data.roomTempOffset > 4.0;
            if (exposed && speedMult > 0.0) {
                if (outdoorAmbient < 6.0) {
                    double str = Mth.clamp((6.0 - outdoorAmbient) / 14.0, 0.35, 1.5);
                    data.acclimation = Math.max(-1.0, data.acclimation - 0.000014 * str * speedMult);
                } else if (outdoorAmbient > 27.5) {
                    double str = Mth.clamp((outdoorAmbient - 27.5) / 14.0, 0.35, 1.5);
                    data.acclimation = Math.min(1.0, data.acclimation + 0.000014 * str * speedMult);
                } else {
                    data.acclimation += (0.0 - data.acclimation) * (0.0000025 * speedMult);
                }
            }
            data.acclimation = Mth.clamp(data.acclimation, -1.0, 1.0);
        } else {
            data.acclimation = 0.0;
        }

        // 13. Radiant diminishing-returns tiers (NO flat cliff caps!)
        double blockMult = TemperatureConfig.COMMON.blockHeatStrength.get();
        double radMild = saturate(data.rawMildSum, 9.5, 6.0) * blockMult;
        double radDom = saturate(data.rawDomesticSum, 16.0, 10.0) * blockMult;
        double radStrong = saturate(data.rawStrongSum, 24.0, 12.5) * blockMult;
        double radLava = saturate(data.rawLavaSum, 36.0, 14.0) * blockMult;
        double radCold = saturate(data.rawColdSum, 14.0, 8.5) * blockMult;
        double radNet = radMild + radDom + radStrong + radLava - radCold;
        data.dbgRadiantMild = radMild;
        data.dbgRadiantDomestic = radDom;
        data.dbgRadiantStrong = radStrong;
        data.dbgRadiantLava = radLava;
        data.dbgRadiantCold = radCold;
        data.dbgRadiantNet = radNet;

        double fanEffect = data.cachedFanHeat * blockMult;
        data.dbgFanEffect = fanEffect;

        // 14. Floor conduction + dripstone/waterfall cool mist + animal/barn body warmth
        double floorEffect = data.cachedFloorConduction;
        if (floorEffect < 0.0 && data.hasLeatherOrWoolBoots) {
            floorEffect *= 0.35; // Leather/wool boots insulate feet on cold stone/ice!
        } else if (floorEffect < -1.0 && data.enchantColdComfort > 0.5) {
            floorEffect *= 0.45; // Frost Walker softens ice chill!
        }
        data.dbgFloorEffect = floorEffect;

        double mistCool = 0.0;
        if ((data.cachedDripstoneCool || data.cachedWaterfallMist) && (shelteredAmbient > 22.0 || data.bodyTemp > 38.0)) {
            mistCool = data.cachedWaterfallMist ? -2.2 : -1.2;
        }

        double animalWarmth = 0.0;
        if (gimmicks && (data.cachedNearbyPets > 0 || data.cachedNearbyLivestock > 0) && shelteredAmbient < 18.0) {
            animalWarmth = Math.min(2.5, data.cachedNearbyPets * 0.45 + data.cachedNearbyLivestock * 0.30);
        }
        data.dbgAnimalWarmth = animalWarmth;

        // 15. NOAA Wind Chill & NWS Rothfusz Heat Index (wet-bulb feel!)
        double wcDelta = inWater ? 0.0 : computeWindChillDelta(shelteredAmbient, data.dbgWindKmh);
        double hiDelta = (inWater || isNether || isEnd) ? 0.0 : computeHeatIndexDelta(shelteredAmbient, data.dbgHumidityPct);
        data.dbgWindChillDelta = wcDelta;
        data.dbgHeatIndexDelta = hiDelta;

        // 16. Wetness + Evaporative cooling (Hot Springs override cold water!)
        double wetnessEffect = 0.0;
        if (data.wetness > 0.01) {
            double wetScale = data.wetness * TemperatureConfig.COMMON.wetnessStrength.get();
            if (heatedBath) {
                wetnessEffect = +7.5;
            } else if (inRealWater) {
                if (bc.warmRiver()) wetnessEffect = -2.5 * wetScale;
                else if (bc.oceanOrRiver() && bc.baseAmbientC() < 5.0) wetnessEffect = -14.5 * wetScale;
                else wetnessEffect = -10.5 * wetScale;
            } else if (data.cachedInWaterCauldron) {
                wetnessEffect = shelteredAmbient > 22.0 ? -8.5 * wetScale : -4.5 * wetScale;
            } else {
                double windBoost = 0.55 + data.lastWindFactor * 0.65;
                if (shelteredAmbient < 24.0) {
                    double metalChill = data.armorMetalWetChill * data.lastWindFactor;
                    wetnessEffect = -(7.8 + metalChill) * wetScale * windBoost * (1.0 - shelter * 0.55);
                } else {
                    // Evaporative cooling scales dramatically with DRYNESS (huge in deserts, weak in humid jungles!)
                    double evap = (0.35 + dryness * 0.85) * (0.70 + data.lastWindFactor * 0.55);
                    wetnessEffect = -9.5 * wetScale * evap;
                }
            }
        }
        data.dbgWetnessEffect = wetnessEffect;

        // 17. Hearth, warming hands, residual warmth & activity / transport
        boolean hasRealCampfire = data.cachedCampfireProx > 0.18 || data.cachedSoulCampfireProx > 0.18;
        boolean hasDomesticWarmth = hasRealCampfire || data.cachedStoveProx > 0.18
                || data.cachedFurnace || data.cachedSmoker || data.cachedBlazeBurner
                || data.cachedSteamEngine || data.cachedHeatingCask;
        boolean rainyHearth = enclosedShelter && hasDomesticWarmth && localRaining && !inWater;
        boolean snowyHearth = enclosedShelter && hasDomesticWarmth && localSnowing && !inWater;
        boolean huddle = hasRealCampfire && (data.cachedNearbyPlayers > 0 || data.cachedNearbyPets > 0) && !inWater;
        data.cachedHuddleActive = huddle;

        boolean stillOrCrouch = crouching || player.getDeltaMovement().horizontalDistanceSqr() < 0.002;
        boolean warmingHandsNow = gimmicks
                && (data.cachedCampfireProx > 0.36 || data.cachedSoulCampfireProx > 0.36 || data.cachedStoveProx > 0.36)
                && !inWater && stillOrCrouch;

        if (warmingHandsNow) {
            data.warmingHandsTicks++;
            data.residualWarmthTicks = Math.max(data.residualWarmthTicks, 500); // 25s lingering warmth!
            if (data.warmingHandsTicks == 45) {
                int bonus = huddle ? 220 : 0;
                data.setComfort(1, (int) ((600 + bonus) * preset.comfortScale));
                if (data.cachedSoulCampfireProx > data.cachedCampfireProx) {
                    TemperatureEffects.whisper(player, data, "soul_flame", 0x82D8F2, 1500, false, false);
                } else if (snowyHearth || bc.baseAmbientC() < 4.0) {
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

        // Metabolic activity (riding mounts does NOT grant player sprint heat!)
        boolean isRiding = player.getVehicle() != null;
        double activityOffset = (!isRiding && player.isSprinting() ? 2.8 : 0.0) + (player.swinging ? 1.2 : 0.0);
        if (stillOrCrouch && (data.cachedHasShade || inVessel) && shelteredAmbient > 25.0) {
            activityOffset -= 1.6;
        }
        if (warmingHandsNow) activityOffset += 2.6 + (huddle ? 1.2 : 0.0);
        else if (data.residualWarmthTicks > 0 && shelteredAmbient < 16.0) activityOffset += 1.6;

        // Tiered Curios belt lantern (muted underwater, Nether, or scorching >29C)
        double curiosWarmth = (inWater || isNether || outdoorAmbient > 29.0)
                ? 0.0 : TemperatureCompat.getCuriosWarmthBonus(player);
        double heldNet = Mth.clamp(
                getHeldWarmth(player.getMainHandItem())
                        + getHeldWarmth(player.getOffhandItem()) * 0.7
                        + curiosWarmth,
                -2.6, 2.8);
        activityOffset += heldNet;
        data.dbgActivity = activityOffset;

        // 18. Armor material & enchantment synergies (2-boolean Alex's Mobs fix + Create Cardboard!)
        double preArmorAir = shelteredAmbient + wcDelta + hiDelta + wetnessEffect + radNet
                + fanEffect + floorEffect + mistCool + animalWarmth;
        double armorEffect = 0.0;
        double enchantEffect = 0.0;
        data.armorStatus = 0;

        if (TemperatureConfig.COMMON.enableArmorInsulation.get()) {
            // Soggy cardboard loses insulation & feels chilly!
            if (data.hasCardboardArmor && data.wetness > 0.35 && preArmorAir < 18.0) {
                armorEffect -= 1.4;
                data.armorStatus = 7;
            } else if (preArmorAir < 18.0 && data.armorColdBonus > 0.05) {
                double applied = Math.min(data.armorColdBonus, 18.0 - preArmorAir);
                armorEffect += applied;
                if (applied >= 1.0) data.armorStatus = 1;
            }
            if (TemperatureConfig.COMMON.enableMetalSunHeat.get()
                    && data.armorMetalSunHeat > 0.05
                    && hasSky && !globalRaining && !data.cachedHasShade && !data.cachedHasRoof
                    && sunWave > 0.30 && outdoorAmbient > 25.0) {
                armorEffect += data.armorMetalSunHeat * sunWave;
                data.armorStatus = 2;
                TemperatureEffects.whisper(player, data, "metal_sun_heat", 0xF0A862, 3000, false, false);
            }
            if (data.armorNetherShield > 0.05 && (isNether || data.cachedLavaProx > 0.28)) {
                armorEffect -= data.armorNetherShield;
                data.armorStatus = 3;
            }
            // Independent booleans: wearing BOTH froststalker_helmet AND crocodile_chestplate works!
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
            if (data.armorStatus == 0 && data.armorSunShade >= 1.5 && hasSky && sunWave > 0.35 && outdoorAmbient > 25.0) {
                data.armorStatus = 6;
            }
        }
        data.dbgArmorEffect = armorEffect;

        if (TemperatureConfig.COMMON.enableEnchantmentSynergy.get()) {
            double preEnch = preArmorAir + armorEffect;
            if (data.enchantHeatShield > 0.05 && (isNether || preEnch > 25.5 || data.cachedLavaProx > 0.25)) {
                enchantEffect -= Math.min(data.enchantHeatShield, Math.max(0.0, preEnch - 21.0));
            }
            if (data.enchantColdComfort > 0.05 && preEnch < 17.0) {
                enchantEffect += Math.min(data.enchantColdComfort, 17.0 - preEnch);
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

        // 20. Hazards (lava proximity override properly scales 38..54C, NOT flat 30C!)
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
                player.setTicksFrozen(0); // Leather boots prevent vanilla freeze stacking!
                TemperatureEffects.whisper(player, data, "leather_boots_snow", 0xB8E0F8, 2400, false, false);
            } else {
                hazardOffset -= 16.0;
                hazardSpeed = 3.6;
                // Coordinate with vanilla ticksFrozen so warm players don't suffer double freeze!
                if (data.bodyTemp >= 36.2) {
                    player.setTicksFrozen(Math.min(player.getTicksFrozen(), 10));
                }
            }
        }
        if (data.corpseRunGrace && directHazardTouch) {
            data.corpseRunGrace = false;
            data.graceTicks = 0;
        }
        data.dbgHazardOffset = hazardOffset;

        double perceivedAmbient = roughAir + acclimEffect + alcoholFeel + hazardOffset;
        if (!player.isInLava() && data.cachedLavaProx > 0.30) {
            double lavaFloor = Mth.lerp(Mth.clamp((data.cachedLavaProx - 0.30) / 0.55, 0.0, 1.0), 38.0, 54.0);
            if (perceivedAmbient < lavaFloor) perceivedAmbient = lavaFloor;
        }
        if (!Double.isFinite(perceivedAmbient)) perceivedAmbient = 20.0;
        data.dbgPerceivedAmbient = perceivedAmbient;

        // 21. Core Temperature Target Curve (centered 17..25C, NO 39.7C non-hazard clamp!)
        double heatCurveMult = TemperatureConfig.COMMON.heatCurveStrength.get() * preset.heatCurveScale;
        double rawTarget;
        if (perceivedAmbient >= COMFORT_LOW_C && perceivedAmbient <= COMFORT_HIGH_C) {
            rawTarget = Mth.lerp((perceivedAmbient - COMFORT_LOW_C) / (COMFORT_HIGH_C - COMFORT_LOW_C), 36.6, 37.4);
        } else if (perceivedAmbient < COMFORT_LOW_C) {
            rawTarget = 36.6 - Math.pow((COMFORT_LOW_C - perceivedAmbient) / 4.2, 1.22);
        } else {
            rawTarget = 37.4 + Math.pow((perceivedAmbient - COMFORT_HIGH_C) / 4.3, 1.18) * heatCurveMult;
        }
        double armorStab = Mth.clamp(data.armorColdBonus * 0.015, 0.0, 0.12);
        double targetCore = Mth.lerp(armorStab, rawTarget, TemperatureState.NEUTRAL_C);
        // Circadian wave ONLY in dimensions with a real sun!
        if (hasSky) {
            targetCore += Math.sin(((dayTick - 3000L) / 24000.0) * Math.PI * 2.0) * 0.22;
        }

        double thirstRatio = TemperatureCompat.pollThirstRatioAndDrinkCheck(player, data, inRain);
        boolean starving = player.getFoodData().getFoodLevel() <= 4;
        boolean dehydrated = thirstRatio < 0.30;

        // Conduit stabilizes underwater builders even in icy oceans
        if (inRealWater && player.hasEffect(MobEffects.CONDUIT_POWER)) {
            targetCore = Mth.clamp(targetCore, 36.2, 37.6);
            TemperatureEffects.whisper(player, data, "conduit_steady", 0x76E4E8, 3600, false, false);
        }

        // Meal warmth ONLY helps when not already overheating (>38C)!
        if (data.mealTicks > 0 && targetCore < 38.0) targetCore += 0.55;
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
        if (heatedBath && targetCore < 37.0) targetCore = Mth.lerp(0.48, targetCore, 37.2);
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

        // Soft balance caps for starvation/dehydration only in mild biomes; extreme biomes stay truly dangerous!
        targetCore = Mth.clamp(targetCore, 27.0, 43.8);
        if (player.hasEffect(MobEffects.FIRE_RESISTANCE) && targetCore > 38.8) targetCore = 38.8;
        if (!Double.isFinite(targetCore)) targetCore = TemperatureState.NEUTRAL_C;
        data.targetTemp = targetCore;

        // 22. Thermal Inertia, Afterdrop & Time-to-Critical Pacing
        double diff = targetCore - data.bodyTemp;
        double baseRate = (data.bodyTemp >= 36.0 && data.bodyTemp <= 37.8)
                ? 0.075 + Math.min(0.09, Math.abs(diff) * 0.022)
                : 0.055 + Math.min(0.085, Math.abs(diff) * 0.018);

        if ((data.bodyTemp < 36.2 && diff > 0) || (data.bodyTemp > 37.8 && diff < 0)) baseRate *= 1.55;
        if (warmingHandsNow && diff > 0) baseRate *= (huddle ? 1.70 : 1.40);
        if (inRealWater && !heatedBath && diff < 0) baseRate *= 1.95;
        if (starving && diff < 0) baseRate *= 1.25;
        if (dehydrated && diff > 0) baseRate *= 1.25;

        // Afterdrop: coming out of icy water straight to fire briefly slows core rise while steaming off
        if (data.afterdropTicks > 0 && diff > 0) {
            baseRate *= 0.45;
        }
        if (TemperatureConfig.COMMON.enableAcclimatization.get()) {
            if (data.acclimation < -0.25 && diff > 0 && perceivedAmbient > 25.0) baseRate *= 1.0 + (-data.acclimation * 0.30);
            else if (data.acclimation > 0.25 && diff < 0 && perceivedAmbient < 17.0) baseRate *= 1.0 + (data.acclimation * 0.30);
        }
        if (data.shockTicks > 0 && ((data.shockSign < 0 && diff < 0) || (data.shockSign > 0 && diff > 0))) {
            baseRate *= 1.35;
        }
        if (data.alcoholTicks > 0 && diff < 0 && perceivedAmbient < 8.0) {
            baseRate *= 1.35;
        }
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

        // 23. Physiological thresholds, One-Time Survival Hints & Contradiction Killer
        TemperatureState curState = TemperatureState.fromCelsius(data.bodyTemp);
        double sweatThreshold = (data.acclimation > 0.35) ? 38.85 : 39.2;
        boolean shivNow = curState.isActivelyShivering();
        boolean sweatNow = data.bodyTemp >= sweatThreshold && !curState.isAnhidrotic();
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

        // Contradiction killer: suppress shivering hunger drain when standing beside blazing fire warming up!
        data.warmingSuppressesDrain = warmingHandsNow
                || ((radStrong >= 4.0 || radLava >= 4.0) && data.bodyTemp < 36.2);

        // Cancel cozy Hearth comfort immediately when burning, in lethal lava, or critical!
        if (data.cachedBurningNow || player.isInLava() || curState.isAnhidrotic()
                || curState == TemperatureState.CRITICAL_HYPOTHERMIA
                || curState == TemperatureState.SEVERE_HYPOTHERMIA) {
            if (data.comfortType == 1 || data.comfortType == 3 || data.comfortType == 4) {
                data.clearComfort();
            }
        }

        if (data.bodyTemp < 35.8) data.hadColdStress = true;
        if (data.bodyTemp > 38.2) data.hadHeatStress = true;

        // Comfort Streak (blocked when stuffy > 0.65 or near lethal lava!)
        boolean stuffyBlock = data.indoorHeatBuildup > 0.65;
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

        // Home / Rainy / Snowy Hearth comfort (only when not burning or stuffy!)
        if (TemperatureConfig.COMMON.enableComfortRewards.get() && !data.cachedBurningNow && !stuffyBlock) {
            if (data.cachedHomeHearth) {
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
                if (data.cachedHasShade || data.wetness > 0.2) {
                    data.setComfort(2, (int) (520 * preset.comfortScale));
                    TemperatureEffects.whisper(player, data, "refreshed", 0x62E6D2, 1500, false, false);
                }
            }
        }

        // Contextual whispers & rare easter eggs
        boolean holdingFishingRod = player.getMainHandItem().is(Items.FISHING_ROD)
                || player.getOffhandItem().is(Items.FISHING_ROD);
        boolean holdingBed = player.getMainHandItem().is(net.minecraft.tags.ItemTags.BEDS)
                || player.getOffhandItem().is(net.minecraft.tags.ItemTags.BEDS);
        contextualWhispers(player, data, bc, isNether, isEnd, hasSky, localRaining, localSnowing, isStorm,
                inWater, inVessel, sunWave, dayTick, outdoorAmbient, y, stillOrCrouch, hasRealCampfire, holdingBed);

        // Scenario suffix key (100% translatable!)
        data.scenarioKey = resolveScenarioKey(player, data, bc, inWater, heatedBath, inRain, inSnow,
                localRaining, localSnowing, isStorm, isNether, isEnd, dayTick, sunWave, outdoorAmbient, y,
                heldNet, rainyHearth, snowyHearth, warmingHandsNow, hasRealCampfire, leakPull, huddle, holdingFishingRod);

        data.envBadgeId = computeEnvBadgeId(data, inWater, isNether, isEnd);
        data.effectHintKey = computeEffectHintKey(player, data, curState);
        data.wasOnFire = currentlyOnFire;

        // Ambient particles (breath vapor, sweat drops when NOT anhidrotic, fire steam drying)
        if (TemperatureConfig.COMMON.enableParticles.get()) {
            boolean coldAirBreath = outdoorAmbient < 5.0 && !enclosedShelter && !inWater && !isNether;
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

    public static void updateArmorAndEnchantments(ServerPlayer player, ServerLevel level, TemperatureData.PlayerTempData data) {
        double cold = 0.0, metal = 0.0, netherShield = 0.0, windBlock = 0.0, sunShade = 0.0;
        double wetRet = 0.0, metalWetChill = 0.0;
        int fireProtSum = 0, frostWalkerLvl = 0, respirationLvl = 0;
        boolean cardboard = false, leatherBoots = false, woolOrLeatherBoots = false;
        boolean frostHelmet = false, crocChest = false, roadrunner = false, turtle = false;

        EquipmentSlot[] slots = {EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET};
        double[] weights = {0.9, 1.4, 1.1, 0.8};
        for (int i = 0; i < slots.length; i++) {
            ItemStack st = player.getItemBySlot(slots[i]);
            if (st.isEmpty()) continue;

            // Read enchantments from ANY worn item (even pumpkins/skulls/modded hats!)
            fireProtSum += getEnchantLevelSafe(level, st, Enchantments.FIRE_PROTECTION);
            if (slots[i] == EquipmentSlot.FEET) {
                frostWalkerLvl = Math.max(frostWalkerLvl, getEnchantLevelSafe(level, st, Enchantments.FROST_WALKER));
            }
            if (slots[i] == EquipmentSlot.HEAD) {
                respirationLvl = Math.max(respirationLvl, getEnchantLevelSafe(level, st, Enchantments.RESPIRATION));
            }

            if (!(st.getItem() instanceof ArmorItem armor)) continue;
            String id = BuiltInRegistries.ITEM.getKey(armor).toString().toLowerCase(Locale.ROOT);
            List<String> t = TemperatureCatalog.tokenize(id);
            double w = weights[i];

            if (st.is(Items.TURTLE_HELMET)) {
                turtle = true;
                sunShade += 1.6;
                continue;
            }
            if (TemperatureCompat.isAlexsMobsLoaded() && id.startsWith("alexsmobs:")) {
                if (id.contains("froststalker_helmet")) { frostHelmet = true; continue; }
                if (id.contains("crocodile_chestplate")) { crocChest = true; windBlock += 0.06 * w; continue; }
                if (id.contains("roadrunner_boots")) { roadrunner = true; continue; }
                if (id.contains("sombrero")) { sunShade += 2.6; continue; }
                if (id.contains("rocky_chestplate")) { sunShade += 0.8; windBlock += 0.08 * w; continue; }
                if (id.contains("frontier_cap")) {
                    cold += 1.8; windBlock += 0.10; wetRet += 0.25; continue;
                }
            }
            if (TemperatureCompat.isCreateLoaded() && id.startsWith("create:")) {
                if (id.contains("cardboard_")) {
                    cardboard = true;
                    cold += 0.55 * w;
                    windBlock += 0.06 * w;
                    wetRet += 0.30 * w;
                    continue;
                }
                if (id.contains("netherite_diving_")) {
                    cold += 0.20 * w; windBlock += 0.10 * w; metal += 0.45 * w; netherShield += 0.70 * w;
                    metalWetChill += 0.45 * w; continue;
                }
                if (id.contains("copper_diving_")) {
                    windBlock += 0.09 * w; metal += 0.45 * w; metalWetChill += 0.55 * w; continue;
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
            }
            // Diamond intentionally neutral — no sun-heating metal penalty!
        }

        data.armorColdBonus = cold;
        data.armorMetalSunHeat = metal;
        data.armorNetherShield = netherShield;
        data.armorSunShade = sunShade;
        data.armorWindBlock = Mth.clamp(windBlock, 0.0, 0.52);
        data.armorWetRetention = Mth.clamp(wetRet, 0.0, 1.0);
        data.armorMetalWetChill = Mth.clamp(metalWetChill, 0.0, 2.5);
        data.hasCardboardArmor = cardboard;
        data.hasInsulatedBoots = leatherBoots;
        data.hasLeatherOrWoolBoots = woolOrLeatherBoots;
        data.hasFroststalkerHelmet = frostHelmet;
        data.hasCrocodileChestplate = crocChest;
        data.hasRoadrunnerBoots = roadrunner;
        data.hasTurtleHelmet = turtle;
        data.enchantHeatShield = Math.min(4.0, fireProtSum * 0.28);
        data.enchantColdComfort = Math.min(1.8, frostWalkerLvl * 0.6) + Math.min(1.2, respirationLvl * 0.4);
    }

    // ==================== WHISPERS & EASTER EGGS ====================

    private static void contextualWhispers(ServerPlayer player, TemperatureData.PlayerTempData data,
                                           BiomeClimate bc, boolean isNether, boolean isEnd, boolean hasSky,
                                           boolean localRaining, boolean localSnowing, boolean isStorm,
                                           boolean inWater, boolean inVessel, double sunWave, long dayTick,
                                           double outdoorAmbient, int y, boolean still, boolean hasRealCampfire,
                                           boolean holdingBed) {
        if (data.loginTicks < 140 || inWater) return;

        // Easter egg: holding a bed in the Nether
        if (isNether && holdingBed) {
            TemperatureEffects.tryEasterEgg(player, data, "ee_nether_bed", 0xFF8852, 0.30, 16000);
        }
        // Easter egg: sailing a boat/Small Ship in icy water
        if (inVessel && bc.baseAmbientC() < 0.0 && data.lastWindFactor > 0.35) {
            TemperatureEffects.tryEasterEgg(player, data, "ee_shiver_timbers", 0xA8DCFF, 0.14, 14000);
        }
        // Easter egg: Frozen (only when genuinely cold-adapted in snow!)
        if (data.acclimation <= -0.45 && (localSnowing || bc.glacial())) {
            TemperatureEffects.tryEasterEgg(player, data, "ee_frozen", 0xC4EAFF, 0.12, 18000);
        }
        // Easter egg: Blade Runner 2049 (still outdoors in snow at night)
        if (localSnowing && still && dayTick > 13500L && data.shelterKind == ShelterKind.OPEN) {
            TemperatureEffects.tryEasterEgg(player, data, "ee_blade_runner", 0xB8D4F5, 0.12, 16000);
        }

        if (player.hasEffect(MobEffects.FIRE_RESISTANCE) && data.bodyTemp >= 38.2) {
            TemperatureEffects.whisper(player, data, "fire_res_shield", 0xF2C84B, 3000, false, false);
        }
        if (data.cachedFanKind == 1) TemperatureEffects.whisper(player, data, "create_fan_hot", 0xFF9844, 2400, false, false);
        else if (data.cachedFanKind == 3) TemperatureEffects.whisper(player, data, "create_fan_ice", 0x8CE0FF, 2400, false, false);
        else if (data.cachedFanKind == 2) TemperatureEffects.whisper(player, data, "create_fan_mist", 0x7ADCF0, 2400, false, false);

        if (data.cachedLavaProx > 0.28) {
            if (isNether && TemperatureEffects.tryEasterEgg(player, data, "ee_cast_it", 0xFF8C38, 0.10, 14000)) return;
            TemperatureEffects.whisperVariant(player, data, "lava_heat", "lava_heat_2", 0xFF9638, 2200);
            return;
        }
        if (data.cachedHasNetherPortal) {
            TemperatureEffects.whisper(player, data, "nether_portal_ripple", 0xC89CFF, 3800, false, false);
        }
        if (data.cachedHasShade && !isNether && !isEnd && bc.baseAmbientC() > 26.0 && sunWave > 0.25) {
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

    // ==================== TRANSLATABLE SCENARIO KEY RESOLVER ====================

    private static String resolveScenarioKey(ServerPlayer player, TemperatureData.PlayerTempData data,
                                               BiomeClimate bc, boolean inWater, boolean heatedBath,
                                               boolean inRain, boolean inSnow, boolean localRaining,
                                               boolean localSnowing, boolean isStorm, boolean isNether, boolean isEnd,
                                               long dayTick, double sunWave, double outdoorAmbient, int y,
                                               double heldNet, boolean rainyHearth, boolean snowyHearth,
                                               boolean warmingHandsNow, boolean hasRealCampfire,
                                               double leakPull, boolean huddle, boolean holdingFishingRod) {
        if (data.scenarioOverrideTicks > 0 && !data.scenarioOverride.isEmpty()) return data.scenarioOverride;
        if (player.isInLava()) return "in_lava";
        if (player.isOnFire()) return "on_fire";
        if (player.isInPowderSnow) return data.hasInsulatedBoots ? "snow_boots" : "powder_snow";
        if (data.cachedLavaProx > 0.65) return "scorching_lava";
        if (data.cachedLavaProx > 0.35) return "lava_heat";
        if (data.cachedLavaProx > 0.18) return "lava_glow";
        if (data.cachedOpenFireProx > 0.28) return data.shelterKind == ShelterKind.TREE_SHADE ? "wildfire_heat" : "open_flame";
        if (data.cachedFanKind == 1) return "blaze_fan";
        if (data.cachedFanKind == 3) return "ice_fan";
        if (data.cachedFanKind == 2) return "water_fan";
        if (heatedBath) return bc.hotSprings() ? "hot_spring" : "warm_bath";
        if (data.cachedInWaterCauldron) return "cauldron_dip";
        if (inWater) {
            if (bc.warmRiver()) return "warm_river";
            if (bc.baseAmbientC() < 0.0) return "icy_swim";
            if (outdoorAmbient < 12.0) return "cold_swim";
            if (outdoorAmbient > 28.0) return "refreshing_swim";
            return data.bodyTemp > 38.0 ? "cooling_dip" : "swimming";
        }
        if (warmingHandsNow) {
            if (data.cachedSoulCampfireProx > data.cachedCampfireProx) return "soul_flame";
            return huddle ? "campfire_huddle" : "warming_hands";
        }
        if (data.cachedHomeHearth) return "home_hearth";
        if (rainyHearth) return data.indoorHeatBuildup > 0.72 ? "warm_rainy_cabin" : "rainy_hearth";
        if (snowyHearth) return data.indoorHeatBuildup > 0.72 ? "warm_snowy_cabin" : "snowy_hearth";
        if (data.wetness > 0.18) {
            if (isNether || hasRealCampfire || data.cachedStoveProx > 0.25) return "steam_drying";
            if (inRain) return isStorm ? "soaked_storm" : (outdoorAmbient < 14.0 ? "chilled_rain" : "warm_rain_walk");
            if (data.shelterKind != ShelterKind.INDOORS && data.shelterKind != ShelterKind.LARGE_HALL) {
                if (data.postSwimTicks > 0 && data.lastWindFactor > 0.30) {
                    return outdoorAmbient < 15.0 ? "post_swim_chill" : "post_swim_breeze";
                }
                if (data.lastWindFactor > 0.48) return outdoorAmbient < 13.0 ? "wet_wind_chill" : "evap_breeze";
                if (sunWave > 0.25 && !data.cachedHasShade && !localRaining && !localSnowing) return "sun_drying";
                return bc.beach() ? "beach_breeze" : "air_drying";
            }
            return "damp_indoors";
        }
        if ((data.shelterKind == ShelterKind.INDOORS || data.shelterKind == ShelterKind.LARGE_HALL) && data.cachedOpeningLeak > 0.22) {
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
        if (hasRealCampfire) {
            if (huddle) return "campfire_huddle";
            if (outdoorAmbient < 4.0) return "campfire_snow";
            if (dayTick >= 13000L && dayTick <= 23000L) return "campfire_night";
            return data.cachedSoulCampfireProx > data.cachedCampfireProx ? "soul_campfire" : "by_campfire";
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
        if (data.bedWarmthTicks > 0) return "bed_warmth";
        if (data.foodBuffTicks > 0) {
            return switch (data.foodBuffKind) {
                case 1 -> "hot_meal";
                case 2 -> "cool_drink";
                case 4 -> "spicy_kick";
                case 5 -> "spicy_sweat";
                default -> "mild_day";
            };
        }
        if (holdingFishingRod && (bc.beach() || bc.oceanOrRiver()) && data.bodyTemp >= 36.2 && data.bodyTemp <= 37.7) {
            return "quiet_fishing";
        }
        if (heldNet <= -1.2 && data.bodyTemp > 37.3) return "chilled_pack";
        if (heldNet >= 1.2 && (outdoorAmbient < 14.0 || y < 48)) return "torch_warmth";
        if (player.isFallFlying()) return y > 110 ? "sky_wind_chill" : "gliding_breeze";
        if (inSnow) return isStorm ? "blizzard" : "falling_snow";
        if (data.shelterKind == ShelterKind.TREE_SHADE) return bc.cherry() ? "cherry_shade" : (bc.acacia() ? "acacia_shade" : "tree_shade");
        if (data.shelterKind == ShelterKind.OVERHANG) return data.cachedGlassRoof > 0.4 && sunWave > 0.2 ? "sunlit_glass" : "cliff_overhang";
        if (data.shelterKind == ShelterKind.CAVE) {
            if (bc.deepDark()) return "deep_dark";
            if (bc.lushCave()) return "lush_cave";
            if (bc.dripstone()) return "dripstone_cave";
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
        if (outdoorAmbient < -1.0) return "frosty_air";
        if (outdoorAmbient < 9.0) return dayTick < 2000L ? "hoarfrost_dawn" : "chilly_day";
        if (outdoorAmbient > 28.0) return dayTick >= 4500L && dayTick <= 8500L ? "sweltering_noon" : "hot_day";
        if (bc.beach() || bc.oceanOrRiver()) return "sea_breeze";
        if (dayTick > 13500L || dayTick < 1500L) return "cool_night";
        return "mild_day";
    }

    private static int computeEnvBadgeId(TemperatureData.PlayerTempData data, boolean inWater, boolean isNether, boolean isEnd) {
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

    private static double getHeldWarmth(ItemStack stack) {
        ItemTempTag tag = TemperatureCatalog.classifyItemTag(stack);
        if (tag == ItemTempTag.POCKET_WARMER) return 2.2;
        if (tag == ItemTempTag.COOL_PACK) return -2.2;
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
