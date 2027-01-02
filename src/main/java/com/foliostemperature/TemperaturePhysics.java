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
import net.minecraft.sounds.SoundEvent;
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
 * Full SI-Unit 2-Node Bioheat Physics Engine (v1.2 Physics Core):
 * - Psychrometrics: Magnus-Tetens/Buck vapor pressure (kPa), Dew Point, Stull Wet-Bulb, breath mixing, respiratory loss
 * - SolarAstronomy: Barometric air density rho(y), Kasten-Young air mass, direct beam W/m^2 & ground-albedo bounce
 * - RoomThermalODE: Physical U*A wall transmittance, thermal capacitance C_room, buoyancy stack pressure dP, cool-roof albedo
 * - WaterConvection: Nusselt forced/free water convection h_w + Beer-Lambert shallow solar heating + cold afterdrop
 * - HumanBioheat2Node: Gagge 2-Node Core+Skin balance (W/m^2, clo, i_m, L/h vasomotor blood flow, shivering, anhidrosis)
 */
public final class TemperaturePhysics {
    private static final double DT = 0.05;
    private static final double BASE_CLOTHING_CLO = 0.88;
    private static final double C_SKIN_EFF = 135.0;   // J/(m^2*K) scaled to MC game-time
    private static final double C_CORE_EFF = 2200.0;  // J/(m^2*K) scaled to MC game-time

    private static final double SHIVER_ENTER_C = 35.0;
    private static final double SHIVER_EXIT_C = 35.32;
    private static final double SWEAT_ENTER_C = 39.15;
    private static final double SWEAT_ENTER_ADAPT_C = 38.75;
    private static final double SWEAT_EXIT_C = 38.72;
    private static final double STUFFY_SMOKE_WATTS_MIN = 18.0;

    private static final long EXTRA_STALE_NANOS = 300_000_000_000L;
    private static final ConcurrentHashMap<UUID, PhysicsExtra> EXTRA_CACHE = new ConcurrentHashMap<>();
    private static long lastPruneNanos;

    public static final class PhysicsExtra {
        public net.minecraft.core.BlockPos hollowPos;
        public double hollowDepth;
        public int hollowAt;
        public double solvedCore = Double.NaN;
        public int solvedAt;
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

    // ==================== SI MODULE 1: PSYCHROMETRICS ====================

    public static final class Psychrometrics {
        /** Magnus-Tetens saturation vapor pressure (kPa), switching smoothly to Buck ice curve < 0C. */
        public static double satVaporPressureKpa(double tempC) {
            double t = Mth.clamp(tempC, -50.0, 65.0);
            if (t >= 0.0) return 0.61078 * Math.exp((17.27 * t) / (t + 237.3));
            return 0.61078 * Math.exp((21.875 * t) / (t + 265.5));
        }

        public static double ambientVaporKpa(double tempC, double rhPct) {
            return Mth.clamp(rhPct / 100.0, 0.02, 1.0) * satVaporPressureKpa(tempC);
        }

        public static double dewPointC(double tempC, double rhPct) {
            double ea = Math.max(0.01, ambientVaporKpa(tempC, rhPct));
            double g = Math.log(ea / 0.61078);
            return Mth.clamp((237.3 * g) / Math.max(0.5, 17.27 - g), -55.0, tempC);
        }

        /** Stull (2011) Wet-Bulb Temperature (C) accurate across -20..+50C. */
        public static double wetBulbC(double tempC, double rhPct) {
            double rh = Mth.clamp(rhPct, 5.0, 100.0);
            return tempC * Math.atan(0.151977 * Math.sqrt(rh + 8.313659))
                    + Math.atan(tempC + rh)
                    - Math.atan(rh - 1.676331)
                    + 0.00391838 * Math.pow(rh, 1.5) * Math.atan(0.023101 * rh)
                    - 4.686035;
        }

        /** True thermodynamic condensation check: exhaled 34C 95% RH breath mixes 25/75 with local air. */
        public static boolean doesBreathCondense(double airTempC, double rhPct) {
            double tMix = 0.25 * 34.0 + 0.75 * airTempC;
            double eMix = 0.25 * (0.95 * satVaporPressureKpa(34.0)) + 0.75 * ambientVaporKpa(airTempC, rhPct);
            return eMix > satVaporPressureKpa(tMix);
        }

        /** ASHRAE 55 / Fanger respiratory convective + evaporative heat loss (W/m^2). */
        public static double respiratoryLossWm2(double metWm2, double airTempC, double eaKpa) {
            return 0.0014 * metWm2 * (34.0 - airTempC) + 0.0173 * metWm2 * (5.87 - eaKpa);
        }
    }

    // ==================== SI MODULE 2: SOLAR ASTRONOMY & BAROMETRY ====================

    public static final class SolarAstronomy {
        public static double relAirDensity(int y) {
            return Math.exp(-Math.max(0, y - 63) / 950.0);
        }

        public static double directSolarBeamWm2(double sinElev, double relDensity, double seasonMult, double cloudBlend) {
            if (sinElev <= 0.02) return 0.0;
            double elevDeg = Math.toDegrees(Math.asin(Mth.clamp(sinElev, 0.02, 1.0)));
            double airMass = Math.min(12.0, 1.0 / (sinElev + 0.15 * Math.pow(elevDeg + 3.885, -1.253)));
            double clearBeam = 1361.0 * Math.pow(0.70, Math.pow(airMass, 0.678)) * seasonMult * (1.0 + 0.12 * (1.0 - relDensity));
            return clearBeam * (1.0 - 0.78 * cloudBlend);
        }

        /** Projected solar flux (W/m^2) on standing body + reflected ground albedo bounce. */
        public static double solarLoadOnBodyWm2(double beamWm2, double sinElev, double groundAlbedo,
                                                double shadeFactor, double clothingAbsorb) {
            if (beamWm2 <= 0.5) return 0.0;
            double cosZenith = Math.sqrt(Math.max(0.0, 1.0 - sinElev * sinElev));
            double projCylinder = 0.24 + 0.10 * cosZenith;
            double globalHoriz = beamWm2 * sinElev;
            double diffuseSky = 0.16 * globalHoriz;
            double directBody = beamWm2 * projCylinder * (1.0 - shadeFactor);
            double albedoBounce = (groundAlbedo > 0.6 ? 0.12 : 0.42) * globalHoriz * groundAlbedo * (1.0 - shadeFactor * 0.65);
            return (directBody + diffuseSky * (1.0 - shadeFactor * 0.5) + albedoBounce) * clothingAbsorb;
        }
    }

    // ==================== SI MODULE 3: ROOM THERMODYNAMICS ODE ====================

    public static final class RoomThermalODE {
        /** Computes steady-state room equilibrium & updates room air + wall mass lag smoothly. */
        public static double stepRoomAir(PlayerTempData data, RoomExtra rx, double outdoorC,
                                         boolean enclosed, boolean undergroundCave, double shelterStrength,
                                         double roomHeatMult, double clearGlassRoof, double beamWm2, double sinElev) {
            if (!enclosed) {
                if (data.shelterKind == ShelterKind.OPEN || data.shelterKind == ShelterKind.TREE_SHADE) {
                    data.roomTempOffset = 0.0;
                    data.roomThermalLag = 0.0;
                    data.indoorHeatBuildup = 0.0;
                } else {
                    data.roomTempOffset *= Math.pow(0.88, DT * 20.0);
                    data.roomThermalLag *= Math.pow(0.92, DT * 20.0);
                    data.indoorHeatBuildup = Math.max(0.0, data.indoorHeatBuildup - 0.35 * DT);
                }
                return outdoorC;
            }

            double curRoom = outdoorC + data.roomTempOffset + data.roomThermalLag;
            double dT = Math.abs(curRoom - outdoorC);
            double tAvgK = Math.max(230.0, 273.15 + 0.5 * (curRoom + outdoorC));

            // Buoyancy stack pressure airflow (m^3/s) through high vents/chimney
            double effVentArea = rx.ventAreaM2 + (data.cachedChimneyFlue ? 0.55 : 0.0);
            double stackFlow = 0.62 * effVentArea * Math.sqrt(2.0 * 9.81 * rx.roomHeightM * (dT / tAvgK));
            double crossFlow = effVentArea * 0.35 * rx.crossVentMult * (0.3 + data.lastWindFactor);
            double ventConductanceWK = 1.2 * 1005.0 * (stackFlow + crossFlow) * 0.025; // scaled to envelope W/K

            double wallUA = rx.roomWallUA / Math.max(0.4, shelterStrength);
            double totalLossWK = Math.max(6.0, wallUA + ventConductanceWK);

            // Roof solar absorptivity + enclosed clear-glass greenhouse flux
            double roofSolarW = !undergroundCave && beamWm2 > 1.0
                    ? (beamWm2 * sinElev * (rx.roofSolarAbsorb - 0.45) * 3.8 * (1.0 - clearGlassRoof))
                    : 0.0;
            double greenhouseW = !undergroundCave && beamWm2 > 1.0 && (clearGlassRoof > 0.20 || data.cachedGlassWallRatio > 0.30)
                    ? (beamWm2 * sinElev * Math.max(clearGlassRoof, data.cachedGlassWallRatio * 0.65) * 1.15)
                    : 0.0;

            double qSourcesW = (Math.max(rx.burnerWattsReal, rx.roomSourceWatts) * roomHeatMult) + roofSolarW + greenhouseW;
            // Clamp convective target sensibly so 1 campfire warms gently while multi-furnace rooms get hot
            double targetOffset = Mth.clamp(qSourcesW / totalLossWK, -12.0, 22.0);
            double tauRoom = Math.max(12.0, (data.cachedRoomVolume * 14.0) / totalLossWK);
            data.roomTempOffset += (targetOffset - data.roomTempOffset) * (DT / tauRoom);
            data.roomTempOffset = Mth.clamp(data.roomTempOffset, -12.5, 22.5);

            // Wall thermal mass lag (stone/brick stores daytime heat & buffers extreme swings)
            if (TemperatureConfig.COMMON.enableThermalLag.get() && data.cachedThermalMass > 0.18 && !undergroundCave) {
                double massCapScale = Mth.clamp(rx.roomThermalCapJ / 85000.0, 0.2, 1.2);
                double lagTarget = Mth.clamp((outdoorC - 20.0) * 0.22 * data.cachedThermalMass * massCapScale, -4.0, 5.0);
                data.roomThermalLag += (lagTarget - data.roomThermalLag) * (0.005 * DT);
            } else {
                data.roomThermalLag *= Math.pow(0.99, DT * 20.0);
            }
            return outdoorC + data.roomTempOffset + data.roomThermalLag;
        }
    }

    // ==================== SI MODULE 4: WATER FLUID CONVECTION ====================

    public static final class WaterConvection {
        /** Nusselt forced + free convection in water (W/(m^2*K)), cushioned by Diving Suit. */
        public static double waterConductanceWm2K(double relFlowSpeedMs, boolean swimming, double submersionFrac, double diveCut) {
            double vEff = relFlowSpeedMs + (swimming ? 1.15 : 0.08);
            double hWater = 95.0 + 185.0 * Math.sqrt(vEff);
            return hWater * Mth.clamp(submersionFrac, 0.15, 1.0) * (1.0 - diveCut * 0.78);
        }

        /** Beer-Lambert solar warming in clear shallow water (I(z) = I0 * exp(-0.22 * depth)). */
        public static double beerLambertSolarC(double beamWm2, double sinElev, int depth, boolean aquifer) {
            if (aquifer || beamWm2 <= 10.0 || depth > 10) return 0.0;
            return 0.75 * (beamWm2 * sinElev / 850.0) * Math.exp(-0.22 * depth);
        }
    }

    // ==================== SI MODULE 5: GAGGE 2-NODE HUMAN BIOHEAT ====================

    public static final class HumanBioheat2Node {
        public record BioInput(
                boolean inWater, double airOrWaterC, double eaKpa, double windMs, double relAirDensity,
                double metWm2, double clo, double vaporPerm, double solarOnBodyWm2,
                double radFluxNetWm2, double floorFluxWm2, double waterHwWm2,
                boolean alcoholVasodilated, boolean fireResCap, double hazardFluxWm2,
                double foodFluxWm2, double bathTargetPullWm2
        ) {}

        public record FluxStep(double dCoreWm2, double dSkinWm2, double bloodK, double sweatWetness, double evapWm2) {}

        public static FluxStep evaluate(double coreC, double skinC, BioInput in) {
            double coreSig = coreC - 36.8;
            double skinSig = skinC - 33.0;

            // Hypothalamic vasomotor blood flow (6.3 constricted -> 90.0 dilated L/(m^2*h))
            double dilate = Math.max(0.0, coreSig) * 42.0 + Math.max(0.0, skinSig) * 3.5;
            double constrict = Math.max(0.0, -coreSig) * 1.4 + Math.max(0.0, -skinSig) * 0.45;
            double bloodLh = Mth.clamp((6.75 + dilate) / (1.0 + constrict), 6.3, 90.0);
            if (in.alcoholVasodilated) bloodLh = Math.max(bloodLh, 48.0);
            double bloodK = 5.28 + 1.163 * bloodLh; // exact Gagge conductance W/(m^2*K)

            // Shivering thermogenesis (peaks ~34.0C, collapses clinically < 31.2C)
            double shivWm2 = 0.0;
            if (coreC < 35.6 && coreC > 29.0 && !in.alcoholVasodilated) {
                double coldDrive = Math.max(0.0, 35.6 - coreC) * 48.0 + Math.max(0.0, 32.5 - skinC) * 4.5;
                double collapse = coreC < 32.0 ? Mth.clamp((coreC - 29.5) / 2.5, 0.0, 1.0) : 1.0;
                shivWm2 = Math.min(165.0, coldDrive * collapse);
            }

            double qCoreToSkin = bloodK * (coreC - skinC);
            double qResp = in.inWater ? 0.0 : Psychrometrics.respiratoryLossWm2(in.metWm2, in.airOrWaterC, in.eaKpa);
            double dCoreWm2 = (in.metWm2 + shivWm2 + in.foodFluxWm2 + in.bathTargetPullWm2) - qCoreToSkin - qResp;

            double qSkinOut;
            double sweatW = 0.06;
            double evapWm2 = 0.0;
            if (in.inWater) {
                qSkinOut = in.waterHwWm2 * (skinC - in.airOrWaterC);
            } else {
                double hc = Math.max(3.1, 8.3 * Math.pow(Math.max(0.10, in.windMs), 0.6)) * Math.pow(in.relAirDensity, 0.6);
                double hr = 4.7;
                double rCl = 0.155 * in.clo;
                double hEff = 1.0 / (rCl + 1.0 / (hc + hr));
                double dryOut = hEff * (skinC - in.airOrWaterC);

                // Regulatory sweat wettedness (collapses above 40.8C anhidrotic heatstroke!)
                double regSweat = 0.0;
                if (coreC < 40.8 && (coreSig > 0.25 || skinSig > 0.8)) {
                    regSweat = Mth.clamp(Math.max(0.0, coreSig) * 0.42 + Math.max(0.0, skinSig) * 0.08, 0.0, 0.94);
                }
                sweatW = Math.max(0.06, regSweat);
                double rEvapCl = rCl / (16.5 * Math.max(0.12, in.vaporPerm));
                double heEff = 1.0 / (rEvapCl + 1.0 / (16.5 * hc));
                double eSkSat = Psychrometrics.satVaporPressureKpa(skinC);
                evapWm2 = Math.max(-15.0, sweatW * heEff * (eSkSat - in.eaKpa));
                qSkinOut = dryOut + evapWm2;
            }

            double dSkinWm2 = qCoreToSkin - qSkinOut + in.solarOnBodyWm2 + in.radFluxNetWm2 + in.floorFluxWm2 + in.hazardFluxWm2;
            return new FluxStep(dCoreWm2, dSkinWm2, bloodK, sweatW, evapWm2);
        }

        /** Solves steady-state equilibrium core temperature via 10 fast bisection steps (zero drift mismatch!). */
        public static double solveEquilibriumCore(BioInput in) {
            double lo = 26.5, hi = 44.0;
            for (int iter = 0; iter < 10; iter++) {
                double mid = 0.5 * (lo + hi);
                double sk = Mth.clamp(mid - 3.6, 4.0, 44.5);
                // Relax skin 4 iterations at candidate core
                for (int s = 0; s < 4; s++) {
                    // Newton step on the skin balance: stays stable in water and strong wind
                    double f = evaluate(mid, sk, in).dSkinWm2();
                    double slope = Math.min(-1.0, (evaluate(mid, sk + 0.25, in).dSkinWm2() - f) * 4.0);
                    sk = Mth.clamp(sk - Mth.clamp(f / slope, -6.0, 6.0), 4.0, 44.5);
                }
                FluxStep net = evaluate(mid, sk, in);
                if (net.dCoreWm2() > 0.0) lo = mid;
                else hi = mid;
            }
            return 0.5 * (lo + hi);
        }
    }

    // ==================== LIFECYCLE HELPERS ====================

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
        return temp * Mth.clamp(ticks / fadeWindow, 0.0, 1.0);
    }

    private static double computeDisplacementSpeed(ServerPlayer player, PhysicsExtra px) {
        double curX = player.getX(), curZ = player.getZ();
        int curTick = player.tickCount;
        double inst = 0.0;
        if (px.hasPrevPos && curTick > px.prevTickCount && (curTick - px.prevTickCount) <= 4) {
            double dist = Math.hypot(curX - px.prevPosX, curZ - px.prevPosZ) / (curTick - px.prevTickCount);
            if (dist <= 4.5) inst = dist;
        }
        px.prevPosX = curX; px.prevPosZ = curZ; px.prevTickCount = curTick; px.hasPrevPos = true;
        px.smoothedVehicleSpeed += (inst - px.smoothedVehicleSpeed) * 0.25;
        return px.smoothedVehicleSpeed;
    }

    // ==================== MAIN TICK ====================

    public static void tickPlayer(ServerPlayer player, PlayerTempData data) {
        pruneStaleExtrasIfDue();
        ServerLevel level = player.serverLevel();
        BlockPos pos = player.blockPosition();
        BalancePreset preset = TemperatureConfig.COMMON.balancePreset.get();
        PhysicsExtra px = getExtra(player);
        px.lastTouchNanos = System.nanoTime();
        if (px.postWakeQuietTicks > 0) px.postWakeQuietTicks--;

        data.tickTimers();

        if (data.graceTicks < 0) data.graceTicks = TemperatureConfig.COMMON.gracePeriodSeconds.get() * 20;
        if (player.isSleeping()) { data.ratePerSec = 0.0; return; }

        String dimKey = level.dimension().location().toString();
        boolean dimChanged = !dimKey.equals(px.prevDimKey);
        if (dimChanged) {
            px.prevDimKey = dimKey;
            px.hasPrevPos = false;
            px.smoothedVehicleSpeed = 0.0;
            data.outdoorAmbientSeeded = false;
            data.waterTempSeeded = false;
        }

        long fullDayTime = level.getDayTime();
        if (data.prevDayTime >= 0L && Math.abs(fullDayTime - data.prevDayTime) > 1500L) {
            data.outdoorAmbientSeeded = false;
            px.recentAmbientSeeded = false;
            px.postWakeQuietTicks = Math.max(px.postWakeQuietTicks, 140);
        }
        data.prevDayTime = fullDayTime;

        if (data.lastScanPos != null && pos.distSqr(data.lastScanPos) > 576.0) {
            data.clearSpatialRuntime();
            TemperatureRoomScanner.getExtra(player).resetTransientAll();
            px.hasPrevPos = false; px.smoothedVehicleSpeed = 0.0;
        }

        double realDispSpeed = computeDisplacementSpeed(player, px);
        boolean inVessel = TemperatureCatalog.isVesselEntity(player.getVehicle());
        boolean inRealWater = !inVessel && (player.isInWaterOrBubble() || player.isEyeInFluid(FluidTags.WATER));

        TemperatureRoomScanner.scanIfDue(player, level, pos, inRealWater, realDispSpeed, data);
        RoomExtra rx = TemperatureRoomScanner.getExtra(player);
        if (!rx.hasBlendedBiome || rx.centerClimate == null) return;
        BiomeClimate bc = rx.centerClimate;
        boolean inWater = inRealWater || data.cachedInWaterCauldron;

        if (data.armorDirty || (player.tickCount - data.lastArmorTick) >= 20) {
            data.armorDirty = false;
            data.lastArmorTick = player.tickCount;
            updateArmorAndEnchantments(player, level, data);
        }

        boolean gimmicks = TemperatureConfig.COMMON.enableFunGimmicks.get();
        boolean crouching = player.isShiftKeyDown();
        boolean onGround = player.onGround();

        // Shake-off water
        if (gimmicks && !inWater && !player.onClimbable() && !level.isRainingAt(pos.above()) && data.externalWetness > 0.24) {
            boolean hopped = !onGround && data.wasOnGround && player.getDeltaMovement().y > 0.22;
            boolean crouchTap = crouching && !data.wasCrouching && onGround;
            if (hopped || crouchTap) {
                data.shakeCount++;
                data.shakeWindowTicks = 34;
                if (data.shakeCount >= 3) {
                    data.shakeCount = 0; data.shakeWindowTicks = 0;
                    boolean nearFireOrSun = data.cachedCampfireProx > 0.20 || data.cachedStoveProx > 0.20
                            || (!data.cachedHasRoof && !data.cachedHasShade && !level.isRaining());
                    data.externalWetness = Math.max(0.0, data.externalWetness - (nearFireOrSun ? 0.45 : 0.30));
                    data.setScenarioMoment("shake_off_water", 60);
                    if (TemperatureConfig.COMMON.enableParticles.get()) {
                        level.sendParticles(ParticleTypes.SPLASH, player.getX(), player.getY() + 0.9, player.getZ(), 10, 0.35, 0.25, 0.35, 0.08);
                    }
                    playSound(level, pos, SoundEvents.PLAYER_SPLASH, 0.18f, 1.45f);
                    TemperatureEffects.whisper(player, data, "shake_off_water", 0x9BD4F5, 1800, false, false);
                }
            }
        }
        data.wasOnGround = onGround;
        data.wasCrouching = crouching;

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
        px.cloudWetBlend += ((globalRaining ? (isStorm ? 1.0 : 0.85) : 0.0) - px.cloudWetBlend) * (0.14 * DT * 2.0);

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
        if (localRaining || localSnowing) data.dbgHumidityPct = Math.max(data.dbgHumidityPct, 82.0);
        else if (px.postRainHumidBoost > 0.1) data.dbgHumidityPct = Math.min(96.0, data.dbgHumidityPct + px.postRainHumidBoost);

        if (localRaining && !data.wasRaining && data.coreTemp >= 38.4 && data.shelterKind == ShelterKind.OPEN && data.loginTicks > 100) {
            data.skinTemp = Math.max(24.0, data.skinTemp - 2.0);
            TemperatureEffects.whisper(player, data, "rain_relief", 0x6EF2DF, 2400, false, false);
        } else if (localRaining && !data.wasRaining && data.shelterKind == ShelterKind.OPEN && data.loginTicks > 100) {
            TemperatureEffects.whisper(player, data, "first_rain_drops", 0x9ACBF0, 3200, false, false);
        }
        data.wasRaining = localRaining;

        boolean warmCauldron = data.cachedInWaterCauldron
                && (data.cachedSauna || data.cachedCampfireProx > 0.25 || data.cachedStoveProx > 0.25);
        boolean heatedBath = warmCauldron || (inRealWater && (bc.hotSprings()
                || (data.cachedMagmaProx > 0.35 && data.waterDepth <= 4 && data.hydroVentProx > 0.25)
                || (data.cachedCampfireProx > 0.28 && data.cachedEnclosedForPool)));
        data.cachedInHotSpring = heatedBath;
        data.cachedInSwim = inWater;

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

        // Shade & Solar Astronomy
        double clearGlassRoof = Math.max(0.0, data.cachedGlassRoof - data.cachedTintedGlassRoof);
        double shadeFactor;
        if (data.cachedHasRoof) shadeFactor = Mth.lerp(clearGlassRoof, 0.90, 0.12);
        else if (data.cachedRoofHits >= 2) shadeFactor = Mth.clamp(data.cachedRoofHits / 6.0, 0.45, 0.85);
        else if (data.cachedLeafHits >= 2) shadeFactor = Mth.clamp(data.cachedLeafHits / 7.0, 0.20, 0.72);
        else shadeFactor = rx.sunShadowStrength * 0.72;
        boolean shaded = shadeFactor >= 0.45;

        long dayTick = Math.floorMod(fullDayTime, 24000L);
        int y = pos.getY();
        double relDensity = SolarAstronomy.relAirDensity(y);
        double sunGlareWave = hasNaturalCycle ? Math.sin((dayTick / 24000.0) * Math.PI * 2.0) : 0.0;
        double sinElev = (hasNaturalCycle && dayTick <= 12000L) ? Math.max(0.0, sunGlareWave) : 0.0;
        double solarBeamWm2 = hasNaturalCycle ? SolarAstronomy.directSolarBeamWm2(sinElev, relDensity, solarSeasonMult, px.cloudWetBlend) : 0.0;
        double dryness = (bc.jungle() || bc.swamp() || bc.lushCave()) ? 0.12 : Mth.clamp(1.0 - data.dbgHumidityPct / 100.0, 0.05, 0.92);

        double airSwingC = 0.0;
        if (hasNaturalCycle) {
            double airLagWave = Math.sin(((dayTick - 2200.0) / 24000.0) * Math.PI * 2.0);
            double cloudSunMult = Mth.lerp(px.cloudWetBlend, 1.0, 0.22);
            double cloudNightMult = Mth.lerp(px.cloudWetBlend, 1.0, 0.45);
            if (airLagWave > 0.0) {
                airSwingC = airLagWave * (3.2 + dryness * 4.0) * solarSeasonMult * cloudSunMult;
            } else {
                double aridDrop = data.dbgHumidityPct < 25.0 ? 2.4 : 0.0;
                airSwingC = airLagWave * (4.5 + dryness * 7.5 + aridDrop) * cloudNightMult;
            }
            if (px.cloudWetBlend < 0.25 && data.postRainCoolTicks > 0 && data.shelterKind == ShelterKind.OPEN) {
                airSwingC -= 1.4 * (sunGlareWave > 0.0 ? 1.0 : 0.35) * Mth.clamp(data.postRainCoolTicks / 2400.0, 0.0, 1.0);
            }
        }
        data.dbgSolar = airSwingC;

        double altOffset = 0.0, undergroundEffect = 0.0, frostHollow = 0.0;
        boolean enclosedShelter = data.cachedEnclosedForPool;
        boolean undergroundCave = hasSky && !level.canSeeSky(pos.above()) && data.cachedSurfaceYDiff >= 6 && enclosedShelter;
        data.cachedUndergroundZone = 0;
        double surfaceOutdoorNow = rx.blendedAmbientC + seasonOffset + frontOffset + airSwingC;

        if (isNether) {
            if (y >= 128) altOffset = -5.5;
            else if (y <= 40) altOffset = +3.5 * Mth.clamp((40.0 - y) / 15.0, 0.2, 1.0);
        } else if (hasSky) {
            if (y > 96 && !enclosedShelter) altOffset = Math.max(-11.0, -(y - 96) * 0.052);
            if (undergroundCave && !bc.specialCave()) {
                double caveBlend = Mth.clamp(Math.max(data.cachedSurfaceYDiff / 14.0, (15.0 - data.cachedSkyLight) / 15.0), 0.0, 1.0);
                double caveBase = y >= 0 ? 14.0 : Mth.lerp(Mth.clamp(-y / 60.0, 0.0, 1.0), 14.0, 23.0);
                undergroundEffect = (caveBase - surfaceOutdoorNow) * (caveBlend * 0.90);
                data.cachedUndergroundZone = caveBlend < 0.5 ? 1 : (y >= 0 ? 2 : 3);
            } else if (undergroundCave) {
                data.cachedUndergroundZone = y >= 0 ? 2 : 3;
            }
            if (data.shelterKind == ShelterKind.OPEN && px.cloudWetBlend < 0.3 && sunGlareWave < -0.25 && hasNaturalCycle) {
                // Terrain barely changes, so probe every 5 seconds or after moving a few blocks
                if (px.hollowPos == null || player.tickCount - px.hollowAt >= 100 || player.tickCount < px.hollowAt
                        || px.hollowPos.distSqr(pos) > 9.0) {
                    px.hollowDepth = TemperatureRoomScanner.estimateFrostHollow(level, pos);
                    px.hollowPos = pos.immutable();
                    px.hollowAt = player.tickCount;
                }
                double hollowDepth = px.hollowDepth;
                if (hollowDepth > 0.0) frostHollow = -3.8 * hollowDepth * Math.abs(sunGlareWave);
            }
        }
        data.dbgAltitude = altOffset; data.dbgUnderground = undergroundEffect; data.dbgFrostHollow = frostHollow;

        double rawOutdoorAmbient = surfaceOutdoorNow + altOffset + undergroundEffect + frostHollow;
        if (!data.outdoorAmbientSeeded) { data.smoothedOutdoorAmbient = rawOutdoorAmbient; data.outdoorAmbientSeeded = true; }
        else data.smoothedOutdoorAmbient += (rawOutdoorAmbient - data.smoothedOutdoorAmbient) * (0.28 * DT);
        double outdoorAmbient = data.smoothedOutdoorAmbient;

        // Wind speed (m/s & dimensionless windFactor)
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
        if (!enclosedShelter && data.cachedWindbreakFactor > 0.0) windFactor *= (1.0 - data.cachedWindbreakFactor);
        if (crouching && (data.cachedWindbreakFactor > 0.0 || enclosedShelter)) windFactor *= 0.68;
        windFactor = Math.max(0.0, windFactor - data.armorWindBlock * (1.0 - data.cachedShelter));
        windFactor += data.cachedFanWind + data.cachedMobWind;
        data.lastWindFactor = inRealWater ? 0.0 : Mth.clamp(windFactor, 0.0, 2.0);
        double windMs = 0.25 + data.lastWindFactor * 7.35 + (player.isSprinting() && !inRealWater ? 1.2 : 0.0);
        data.dbgWindKmh = windMs * 3.6;

        // Portal & dimension thermal shock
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
                if (Math.abs(jump) >= 24.0 && !(jump > 0 && player.hasEffect(MobEffects.FIRE_RESISTANCE))) {
                    data.shockTicks = 520; data.shockSign = jump < 0 ? -1 : 1;
                    data.skinTemp = Mth.clamp(data.skinTemp + (jump < 0 ? -5.5 : 5.0), 4.0, 44.5);
                    String key = jump < 0 ? "thermal_shock_cold"
                            : (data.acclimation < -0.25 ? "thermal_shock_hot_adapted" : "thermal_shock_hot");
                    TemperatureEffects.whisper(player, data, key, jump < 0 ? 0x74C8FF : 0xFF8C42, 1800, false, false);
                }
            }
            data.recentAmbientAvg += (shockRefAmbient - data.recentAmbientAvg) * 0.0007;
        }

        if (isNether && !data.seenNetherHint && data.loginTicks > 100
                && TemperatureConfig.COMMON.enableFirstTimeTips.get()
                && !player.hasEffect(MobEffects.FIRE_RESISTANCE)
                && data.armorNetherShield < 2.0 && bc.baseAmbientC() >= 38.0) {
            data.seenNetherHint = true;
            TemperatureData.sendWhisper(player, "foliostemperature.tip.first_nether", 0xFFB068, true, false);
        }

        // Wetness & Dawn Dew Point condensation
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
                if (data.hotSpringSoakTicks == 100) { data.shockTicks = 0; data.shockSign = 0; data.afterdropTicks = 0; }
                if (TemperatureConfig.COMMON.enableParticles.get() && player.tickCount % 18 == 0) {
                    level.sendParticles(ParticleTypes.CLOUD, player.getX(), player.getY() + 0.85, player.getZ(), 1, 0.35, 0.15, 0.35, 0.015);
                }
            } else data.hotSpringSoakTicks = 0;
            data.wasInWater = true; data.wasInHotSpring = heatedBath; data.postSwimTicks = 0;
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
                    if (data.waterTempC < 16.0 && data.coreTemp < 36.0) data.afterdropTicks = Math.max(data.afterdropTicks, 360);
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
                data.externalWetness = Math.min(1.0, data.externalWetness + (isStorm ? 0.082 : 0.045) * DT);
                TemperatureEffects.whisper(player, data,
                        isStorm ? "soaked_storm" : (outdoorAmbient < 14.0 ? "chilled_rain" : "warm_rain_walk"), 0x84C2EE, 2800, false, false);
            } else {
                if (data.cachedWaterloggedFeet && data.externalWetness < 0.35) data.externalWetness = Math.min(0.35, data.externalWetness + 0.06 * DT);
                if (inSnow) {
                    data.externalWetness = Math.min(0.45, data.externalWetness + 0.02 * DT);
                    TemperatureEffects.whisper(player, data, isStorm ? "blizzard_walk" : "falling_snow", 0xBCE0FF, 3000, false, false);
                }
                // Dew condensation when open sky at dawn meets Dew Point
                if (hasNaturalCycle && (dayTick >= 22500L || dayTick < 1500L)
                        && data.shelterKind == ShelterKind.OPEN && data.externalWetness < 0.16
                        && outdoorAmbient <= Psychrometrics.dewPointC(outdoorAmbient, data.dbgHumidityPct) + 0.8) {
                    data.externalWetness = Math.min(0.16, data.externalWetness + 0.008 * DT);
                }
                double sunDry = (!shaded && px.cloudWetBlend < 0.35 && solarBeamWm2 > 180.0 && !data.cachedHasRoof) ? 0.022 : 0.0;
                double fireDry = (data.rawStrongSum * 0.009) + (data.rawDomesticSum * 0.006) + (data.rawLavaSum * 0.014);
                double humiditySlow = Mth.clamp(1.25 - data.dbgHumidityPct / 120.0, 0.45, 1.2);
                double retentionMult = Mth.lerp(data.armorWetRetention, 1.12, 0.58);
                double netherEvap = isNether ? 0.24 : (bc.desert() && solarBeamWm2 > 220.0 && !shaded ? 0.045 : 0.0);
                double saunaDry = data.cachedSauna ? 0.032 : 0.0;
                double drySpeed = (0.0145 + sunDry + netherEvap + saunaDry + fireDry + data.cachedShelter * 0.012 + data.lastWindFactor * 0.014)
                        * humiditySlow * retentionMult;
                data.externalWetness = Math.max(0.0, data.externalWetness - drySpeed * DT);
                if (data.externalWetness < 0.20 && data.afterdropTicks > 0 && fireDry > 0.01) data.afterdropTicks = 0;
            }
        }

        // Room Thermal ODE (real U*A, C_room, stack pressure, cool/dark roofs!)
        double shelter = Mth.clamp(data.cachedShelter * TemperatureConfig.COMMON.shelterStrength.get(), 0.0, 0.92);
        double roomHeatMult = TemperatureConfig.COMMON.roomHeatStrength.get();
        double baseAirAnchor;
        if (isNether) baseAirAnchor = Mth.lerp(shelter * 0.62, outdoorAmbient, Math.min(outdoorAmbient, 26.5));
        else if (isEnd) baseAirAnchor = Mth.lerp(shelter * 0.72, outdoorAmbient, Math.max(outdoorAmbient, 17.5));
        else if (undergroundCave && data.cachedUndergroundZone >= 2) baseAirAnchor = outdoorAmbient;
        else baseAirAnchor = Mth.lerp(Mth.clamp(shelter * 0.75, 0.0, 0.85), outdoorAmbient, 20.0);

        boolean roomEnclosed = enclosedShelter && !inRealWater;
        double roomAirFinal = RoomThermalODE.stepRoomAir(data, rx, baseAirAnchor, roomEnclosed,
                undergroundCave, Math.max(0.25, TemperatureConfig.COMMON.shelterStrength.get()),
                roomHeatMult, clearGlassRoof, solarBeamWm2, sinElev);

        double stuffyHeat = 0.0, leakPull = 0.0;
        if (roomEnclosed) {
            double effectiveVent = Mth.clamp((data.cachedVentilation + (data.cachedChimneyFlue ? 0.58 : 0.0)) * rx.crossVentMult, 0.0, 1.0);
            double stackMult = TemperatureConfig.COMMON.enableStackEffect.get() ? (1.0 + data.cachedHighVentRatio * 0.95) : 1.0;
            boolean stuffyRisk = TemperatureConfig.COMMON.enableStuffySmoke.get()
                    && data.shelterKind == ShelterKind.INDOORS && data.cachedRoomVolume < 140
                    && !data.cachedSauna && rx.smokeWatts >= STUFFY_SMOKE_WATTS_MIN
                    && effectiveVent < 0.55 && !data.cachedChimneyFlue;
            double volScale = Math.max(5.5, Math.sqrt(Math.max(8, data.cachedRoomVolume)));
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
                data.indoorHeatBuildup = Math.max(0.0, data.indoorHeatBuildup - (0.07 + effectiveVent * 0.18 * stackMult) * DT);
                if (data.wasStuffy && (effectiveVent >= 0.55 || data.cachedSauna)) {
                    data.wasStuffy = false; data.indoorHeatBuildup *= 0.40;
                    TemperatureEffects.whisper(player, data, "fresh_air_vented", 0x9BE8E0, 2400, false, false);
                }
            }
            if (TemperatureConfig.COMMON.enableStuffySmoke.get()) stuffyHeat = (data.indoorHeatBuildup * data.indoorHeatBuildup) * 4.5 * roomHeatMult;
            if (data.cachedOpeningLeak >= 0.08) {
                double delta = outdoorAmbient - (roomAirFinal + stuffyHeat);
                leakPull = delta * data.cachedOpeningLeak * 0.35;
                if (delta < -3.5 && (data.cachedOpenDoor || data.cachedOpeningLeak >= 0.15)) {
                    TemperatureEffects.whisper(player, data, "open_door_draft", 0x9ACCEB, 3200, false, false);
                } else if (delta > 3.5 && (data.cachedOpenDoor || data.cachedOpeningLeak >= 0.15)) {
                    TemperatureEffects.whisper(player, data, "hot_draft", 0xF0B274, 3200, false, false);
                }
            }
        }
        double shelteredAmbient = roomAirFinal + stuffyHeat + leakPull;
        data.dbgRoomAir = roomAirFinal + stuffyHeat;
        data.dbgRoomWattEffect = data.roomTempOffset + data.roomThermalLag;
        data.dbgStuffyHeat = stuffyHeat;
        data.dbgLeakPull = leakPull;

        // Sauna & Acclimatization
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
        } else data.saunaTicks = 0;

        if (TemperatureConfig.COMMON.enableAcclimatization.get()) {
            double speedMult = TemperatureConfig.COMMON.acclimationSpeedMultiplier.get();
            double airExposed = roomEnclosed ? roomAirFinal : outdoorAmbient;
            if ((!roomEnclosed || isNether || isEnd || airExposed < 10.0 || airExposed > 28.5) && speedMult > 0.0) {
                if (airExposed < 6.0) data.acclimation = Math.max(-1.0, data.acclimation - 0.000014 * Mth.clamp((6.0 - airExposed) / 14.0, 0.35, 1.5) * speedMult);
                else if (airExposed > 27.5) data.acclimation = Math.min(1.0, data.acclimation + 0.000014 * Mth.clamp((airExposed - 27.5) / 14.0, 0.35, 1.5) * speedMult);
                else data.acclimation += (0.0 - data.acclimation) * (0.0000025 * speedMult);
            }
            data.acclimation = Mth.clamp(data.acclimation, -1.0, 1.0);
        } else data.acclimation = 0.0;

        // Gather Stefan-Boltzmann radiant flux + clothing clo + metabolic W/m^2!
        boolean ridingStrider = player.getVehicle() instanceof Strider && isNether;
        double blockMult = TemperatureConfig.COMMON.blockHeatStrength.get();
        double sbWarm = Math.min(480.0, rx.radFluxWarmWm2) * (ridingStrider ? 0.35 : 1.0);
        double sbLavaOcc = Math.min(45.0, rx.radFluxLavaOccWm2);
        double sbCold = Math.max(-220.0, rx.radFluxColdWm2);
        double sbSoul = Math.max(-145.0, rx.radFluxSoulWm2);
        double netRadWm2 = (sbWarm + sbLavaOcc + sbCold + sbSoul) * blockMult;

        // Held pocket items
        ItemStack mainHand = player.getMainHandItem();
        ItemStack offHand = player.getOffhandItem();
        double curiosWarm = inRealWater ? 0.0 : data.curiosWarmCached;
        double curiosSoul = data.curiosSoulCoolCached;
        double heldNetC = Mth.clamp(getHeldThermal(mainHand, false, inRealWater)
                + getHeldThermal(offHand, true, inRealWater) + curiosWarm + curiosSoul, -3.0, 3.2);
        boolean soulHeldOrWorn = TemperatureCatalog.classifyItemTag(mainHand) == ItemTempTag.SOUL_COOL
                || TemperatureCatalog.classifyItemTag(offHand) == ItemTempTag.SOUL_COOL || curiosSoul < -0.1;

        if (!inRealWater && data.cachedNearbyPlayers > 0 && shelteredAmbient < 15.0) {
            for (ServerPlayer other : level.getEntitiesOfClass(ServerPlayer.class, new AABB(pos).inflate(2.5), p -> p != player && !p.isSpectator())) {
                if (TemperatureCatalog.classifyItemTag(other.getMainHandItem()) == ItemTempTag.POCKET_WARMER
                        || TemperatureCatalog.classifyItemTag(other.getOffhandItem()) == ItemTempTag.POCKET_WARMER) {
                    heldNetC = Math.min(3.2, heldNetC + 1.1); break;
                }
            }
        }
        netRadWm2 += heldNetC * 18.0 + (data.cachedFanHeat * blockMult) * 14.0
                + (data.cachedMobHeat - data.cachedMobCool) * 14.0;

        boolean stillOrCrouch = crouching || player.getDeltaMovement().horizontalDistanceSqr() < 0.002;
        boolean warmingHandsNow = gimmicks && !inWater
                && (data.cachedCampfireProx > 0.36 || data.cachedStoveProx > 0.36)
                && stillOrCrouch && (data.coreTemp < 36.6 || shelteredAmbient < 15.0);
        if (warmingHandsNow) {
            data.warmingHandsTicks++;
            if (data.warmingHandsTicks == 45) {
                if (localSnowing && data.cachedEnclosedForPool && dayTick >= 13200L
                        && TemperatureEffects.tryEasterEgg(player, data, "ee_calcifer", 0xFFC868, 0.14, 16000)) {
                    // easter egg shown
                } else if (dayTick >= 13200L && dayTick < 22500L
                        && TemperatureEffects.tryEasterEgg(player, data, "ee_bonfire_lit", 0xFFB85E, 0.14, 16000)) {
                    // easter egg shown
                } else {
                    TemperatureEffects.whisper(player, data, "warming_hands", 0xF0AC56, 2400, false, false);
                }
                playSound(level, pos, SoundEvents.CAMPFIRE_CRACKLE, 0.25f, 1.0f);
            }
        } else data.warmingHandsTicks = 0;

        // Metabolic heat (W/m^2)
        boolean isRiding = player.getVehicle() != null;
        double metWm2 = 58.0;
        if (TemperatureConfig.COMMON.enableExertionHeat.get() && !inRealWater) {
            if (!isRiding && player.isSprinting()) metWm2 += 72.0;
            else if (realDispSpeed > 0.05 && !isRiding) metWm2 += 18.0;
            if (player.swinging) metWm2 += 24.0;
        } else if (inRealWater) {
            if (player.hasEffect(MobEffects.DOLPHINS_GRACE)) metWm2 += 95.0;
            else if (player.isSwimming()) metWm2 += 68.0;
            if (player.swinging) metWm2 += 18.0;
        }
        if (warmingHandsNow) metWm2 += 25.0 * Mth.clamp((22.0 - shelteredAmbient) / 7.0, 0.0, 1.0);
        if (stillOrCrouch && (shaded || inVessel) && shelteredAmbient > 25.0) metWm2 = Math.max(46.0, metWm2 - 12.0);
        if (gimmicks && (data.cachedNearbyPets > 0 || data.cachedNearbyLivestock > 0
                || data.cachedNearbyVillagers > 0 || rx.nearSleepingFox) && shelteredAmbient < 18.0) {
            double animalW = Math.min(3.0, data.cachedNearbyPets * 0.55 + data.cachedNearbyLivestock * 0.30
                    + data.cachedNearbyVillagers * 0.35 + (rx.nearSleepingFox ? 0.35 : 0.0));
            netRadWm2 += animalW * 12.0;
            data.dbgAnimalWarmth = animalW;
        } else data.dbgAnimalWarmth = 0.0;

        // Open-lava radiant floor, applied before armor, enchantments and wetness so they still protect
        if (!inRealWater && !player.isInLava() && !ridingStrider && data.cachedLavaProx > 0.25
                && !rx.lavaBehindSolidWall && !rx.lavaBehindGlass) {
            double openLavaW = Mth.clamp((data.cachedLavaProx - 0.25) / 0.60, 0.0, 1.0) * 440.0;
            netRadWm2 = Math.max(netRadWm2, openLavaW);
        }

        // A wet sponge nearby cools a hot room
        if (gimmicks && !inWater && data.cachedWetSponge && shelteredAmbient > 23.0) netRadWm2 -= 14.0;

        // Clothing clo, vapor permeability i_m, solar load & armor status
        data.armorStatus = 0; px.sunHeatingActive = false;
        double wetCloDrop = 1.0 - data.externalWetness * (data.hasCardboardArmor ? 0.85 : 0.58);
        double clo = BASE_CLOTHING_CLO + (TemperatureConfig.COMMON.enableArmorInsulation.get()
                ? (data.armorColdBonus * 0.22 * wetCloDrop) : 0.0);
        double vaporPerm = data.hasDivingArmor ? 0.14 : (data.armorNetherShield > 2.5 ? 0.24 : 0.48);

        double solarAbsorb = 0.55;
        if (TemperatureConfig.COMMON.enableDyedAlbedo.get() && !shaded && !data.cachedHasRoof) {
            solarAbsorb = Mth.clamp(0.55 + data.dyedSunAlbedo * 0.22, 0.30, 0.82);
        }
        double solarOnBodyWm2 = (!inRealWater && hasNaturalCycle)
                ? SolarAstronomy.solarLoadOnBodyWm2(solarBeamWm2, sinElev, rx.groundAlbedo, shadeFactor, solarAbsorb)
                : 0.0;
        // Weak comfort from the sun in freezing air; no change at 20 C and above
        solarOnBodyWm2 *= Mth.clamp(0.45 + 0.55 * shelteredAmbient / 20.0, 0.45, 1.0);
        if (TemperatureConfig.COMMON.enableArmorInsulation.get() && !inRealWater) {
            if (data.hasCardboardArmor && data.externalWetness > 0.35 && shelteredAmbient < 18.0) {
                clo = Math.max(0.35, clo - 0.30); data.armorStatus = 7;
            } else if (data.armorColdBonus >= 1.0 && shelteredAmbient < 18.0) {
                data.armorStatus = 1;
            }
            if (TemperatureConfig.COMMON.enableMetalSunHeat.get() && data.armorMetalSunHeat > 0.05
                    && solarBeamWm2 > 180.0 && !shaded && !data.cachedHasRoof && outdoorAmbient > 25.0) {
                solarOnBodyWm2 += data.armorMetalSunHeat * 36.0 * (solarBeamWm2 / 850.0);
                px.sunHeatingActive = true; data.armorStatus = 2;
                TemperatureEffects.whisper(player, data, "metal_sun_heat", 0xF0A862, 3600, false, false);
            }
            if (data.armorNetherShield > 0.05 && (isNether || outdoorAmbient > 28.0 || data.cachedLavaProx > 0.25)) {
                double shieldCut = Math.min(data.armorNetherShield, Math.max(0.0, shelteredAmbient - 22.0));
                netRadWm2 -= shieldCut * 14.0;
                if (shieldCut >= 0.8) data.armorStatus = 3;
            }
            if (data.hasFroststalkerHelmet) {
                if (shelteredAmbient > 23.0) { netRadWm2 -= 28.0; data.armorStatus = 4; }
                else if (inSnow || bc.glacial() || shelteredAmbient < 2.0) netRadWm2 -= 10.0;
            }
            if (data.hasCrocodileChestplate && (bc.desert() || bc.badlands() || bc.swamp() || shelteredAmbient > 24.0)) {
                netRadWm2 -= 28.0; data.armorStatus = 5;
            }
            if (data.hasRoadrunnerBoots && (bc.desert() || bc.badlands())) {
                netRadWm2 -= 18.0; data.armorStatus = 5;
            }
            if (data.armorStatus == 0 && data.armorSunShade >= 1.5 && solarBeamWm2 > 200.0 && !shaded && !data.cachedHasRoof && outdoorAmbient > 25.0) {
                solarOnBodyWm2 *= 0.65;
                data.armorStatus = 6;
            }
            if (player.getVehicle() instanceof Camel && (bc.desert() || bc.badlands())) solarOnBodyWm2 *= 0.65;
        }
        if (TemperatureConfig.COMMON.enableEnchantmentSynergy.get() && data.enchantHeatShield > 0.05
                && (isNether || shelteredAmbient > 25.5 || data.cachedLavaProx > 0.25)) {
            netRadWm2 -= Math.min(data.enchantHeatShield, Math.max(0.0, shelteredAmbient - 21.0)) * 13.0;
        }

        // Floor conduction W/m^2
        double floorEffect = data.cachedFloorConduction;
        if (data.cachedOnMagma && (crouching || data.frostWalkerLvlCached > 0)) {
            floorEffect = data.frostWalkerLvlCached > 0 ? 0.0 : Math.min(floorEffect, 0.8);
        }
        if (data.cachedOnMetalFloor) {
            if (shelteredAmbient < 8.0) floorEffect -= 1.2;
            else if (solarBeamWm2 > 250.0 && !shaded && !data.cachedHasRoof && rx.blendedAmbientC > 24.0) floorEffect += 2.0;
        }
        if (data.cachedOnSunBakedFloor && solarBeamWm2 > 250.0 && !shaded && !data.cachedHasRoof && rx.blendedAmbientC > 22.0) floorEffect += 1.2;
        if (floorEffect < 0.0 && data.hasLeatherOrWoolBoots) floorEffect *= 0.35;
        if ((floorEffect <= -1.0 || data.cachedPowderSnowCauldron) && data.frostWalkerLvlCached > 0) {
            floorEffect *= Math.max(0.25, 1.0 - data.frostWalkerLvlCached * 0.30);
        }
        if (data.cachedPowderSnowCauldron && !data.hasInsulatedBoots) floorEffect -= 3.5;
        double floorFluxWm2 = floorEffect * 9.5 * Mth.clamp(rx.floorThermalK, 0.25, 2.2);
        data.dbgFloorEffect = floorEffect;

        // Wet clothing evaporative boost + Water Immersion physics
        double waterHw = 0.0;
        double fluidTempC = shelteredAmbient;
        boolean deepColdDive = false;

        if (inRealWater) {
            double df = Mth.clamp(data.waterDepth / 22.0, 0.0, 1.0);
            double rawWTemp = Mth.lerp(df, rx.blendedWaterSurfC, rx.blendedWaterDeepC)
                    + (hasSky ? seasonOffset * 0.35 : 0.0)
                    + (hasNaturalCycle ? WaterConvection.beerLambertSolarC(solarBeamWm2, sinElev, data.waterDepth, data.aquiferWater) : 0.0);
            rawWTemp = Mth.clamp(rawWTemp, -1.0, 33.0);
            if (data.aquiferWater && !bc.specialCave() && !bc.hotSprings()) rawWTemp = 9.0 - df * 1.0;
            if (heatedBath) rawWTemp = Math.max(rawWTemp, 34.0);
            else {
                if (data.hydroVentProx > 0.20) {
                    rawWTemp = Math.max(rawWTemp, Mth.lerp(data.hydroVentProx, 16.0, 24.5));
                    TemperatureEffects.whisper(player, data, "hydrothermal_vent", 0x8CE8DE, 3000, false, false);
                }
                if (rx.soulBubbleProx > 0.20 && rawWTemp > 14.0) rawWTemp = Math.max(13.5, rawWTemp - 3.4 * rx.soulBubbleProx);
            }
            if (!data.waterTempSeeded) { data.waterTempC = rawWTemp; data.waterTempSeeded = true; }
            else data.waterTempC += (rawWTemp - data.waterTempC) * (0.18 * DT);
            data.dbgWaterTemp = data.waterTempC;
            fluidTempC = data.waterTempC;

            if (px.prevWaterDepth >= 10 && data.waterDepth <= 4 && data.waterTempC < 16.0 && data.coreTemp < 36.0) {
                data.afterdropTicks = Math.max(data.afterdropTicks, 320);
            }
            px.prevWaterDepth = data.waterDepth;

            double diveCut = Mth.clamp(data.divingInsulation + Math.min(0.30, data.respirationLvlCached * 0.10)
                    + (data.acclimation < -0.1 ? Math.min(0.20, -data.acclimation * 0.22) : 0.0), 0.0, 0.80);
            waterHw = WaterConvection.waterConductanceWm2K(rx.waterFlowMs, player.isSwimming(), data.submersionFrac, diveCut)
                    * (1.0 - rx.reefCalmFactor * 0.14);
            if (data.hasDivingArmor) data.armorStatus = 8;
            if (data.waterDepth >= 8 && data.waterTempC < 12.0) {
                deepColdDive = true;
                if (!data.seenDeepDiveHint && data.loginTicks > 100 && TemperatureConfig.COMMON.enableFirstTimeTips.get()) {
                    data.seenDeepDiveHint = true;
                    TemperatureData.sendWhisper(player, "foliostemperature.tip.first_deep_dive", 0x7ED8FF, true, false);
                }
            }
            netRadWm2 = heldNetC * 12.0 + (rx.underwaterMagmaFloor > 0.0 && data.frostWalkerLvlCached == 0 ? (crouching ? 18.0 : 32.0) : 0.0);
            floorFluxWm2 = 0.0;
            solarOnBodyWm2 = 0.0;
        } else {
            px.prevWaterDepth = 0;
            data.waterTempC = rx.blendedWaterSurfC;
            data.dbgWaterTemp = data.waterTempC;
            data.waterTempSeeded = false;
            if (data.externalWetness > 0.02) {
                // External wet clothes boost skin evaporative heat flux directly!
                double wetMult = TemperatureConfig.COMMON.wetnessStrength.get();
                double ea = Psychrometrics.ambientVaporKpa(shelteredAmbient, data.dbgHumidityPct);
                double eSk = Psychrometrics.satVaporPressureKpa(data.skinTemp);
                double dryDrive = Math.max(0.4, eSk - ea);
                netRadWm2 -= data.externalWetness * wetMult * dryDrive * (18.0 + data.lastWindFactor * 22.0);
            }
        }

        // Direct physical hazards (W/m^2)
        double hazardFluxWm2 = 0.0;
        if (player.isInLava()) hazardFluxWm2 = 950.0;
        else if (currentlyOnFire) hazardFluxWm2 = 580.0;
        if (player.isInPowderSnow) {
            if (data.hasInsulatedBoots) {
                hazardFluxWm2 -= 18.0; player.setTicksFrozen(0); data.managedFrostTicks = 0;
                TemperatureEffects.whisper(player, data, "leather_boots_snow", 0xB8E0F8, 3600, false, false);
            } else hazardFluxWm2 -= 420.0;
        }
        if (ridingStrider) hazardFluxWm2 -= 55.0;

        boolean directHazardTouch = player.isInLava() || currentlyOnFire
                || (player.isInPowderSnow && !data.hasInsulatedBoots);
        if (data.graceTicks > 0 && directHazardTouch) {
            data.corpseRunGrace = false; data.graceTicks = 0;
        }

        // Food, bath & acclimation internal/surface energy fluxes (W/m^2)
        double foodFluxWm2 = 0.0;
        if (data.mealTicks > 0 && data.coreTemp < 37.5) {
            foodFluxWm2 += (data.hotMealFresh ? 32.0 : 18.0) * Mth.clamp(data.mealTicks / 120.0, 0.0, 1.0);
        }
        if (data.warmFoodTicks > 0) {
            foodFluxWm2 += taperedFoodDelta(data.warmFoodTemp, data.warmFoodTicks, data.warmFoodMaxTicks) * 28.0;
            data.warmFoodTicks--; if (data.warmFoodTicks == 0) data.warmFoodTemp = 0.0;
        }
        if (data.coolFoodTicks > 0) {
            foodFluxWm2 += taperedFoodDelta(data.coolFoodTemp, data.coolFoodTicks, data.coolFoodMaxTicks) * 32.0;
            data.coolFoodTicks--; if (data.coolFoodTicks == 0) data.coolFoodTemp = 0.0;
        }
        if (data.spicyTicks > 0) {
            data.spicyTicks--;
            if (data.spicyPhase == 1) {
                foodFluxWm2 += 14.0 * Mth.clamp(data.spicyTicks / 60.0, 0.0, 1.0);
                if (data.spicyTicks == 0) {
                    data.spicyPhase = 2; data.spicyTicks = 560; data.spicyMaxTicks = 560;
                    TemperatureEffects.whisper(player, data, "spicy_sweat", 0x7CD8E8, 1800, false, false);
                }
            } else if (data.spicyPhase == 2) {
                double evapScale = Mth.clamp((90.0 - data.dbgHumidityPct) / 55.0, 0.25, 1.0);
                netRadWm2 -= Mth.lerp(evapScale, 12.0, 52.0) * Mth.clamp(data.spicyTicks / 100.0, 0.0, 1.0);
                if (TemperatureConfig.COMMON.enableParticles.get() && player.tickCount % 22 == 0) {
                    level.sendParticles(ParticleTypes.FALLING_WATER, player.getX(), player.getEyeY() - 0.05, player.getZ(), 1, 0.16, 0.04, 0.16, 0.01);
                }
                if (data.spicyTicks == 0) data.spicyPhase = 0;
            }
        }
        if (TemperatureConfig.COMMON.enableAcclimatization.get() && Math.abs(data.acclimation) > 0.05) {
            if (data.acclimation < 0 && fluidTempC < 17.0) metWm2 += -data.acclimation * 26.0;
            else if (data.acclimation > 0 && fluidTempC > 25.0) netRadWm2 -= data.acclimation * 32.0;
        }
        double bathPullWm2 = (heatedBath || data.cachedSauna || (data.bedWarmthTicks > 0 && outdoorAmbient < 18.0))
                && data.coreTemp < 37.2 ? 38.0 : 0.0;

        if (TemperatureConfig.COMMON.enableAlcoholEffects.get() && TemperatureCompat.hasTipsyEffect(player) && data.alcoholTicks < 40) {
            data.alcoholTicks = 120; data.alcoholMaxTicks = Math.max(data.alcoholMaxTicks, 120);
        }
        boolean alcoholActive = data.alcoholTicks > 0 && TemperatureConfig.COMMON.enableAlcoholEffects.get();
        if (alcoholActive && fluidTempC < 12.0) {
            TemperatureEffects.whisper(player, data, "alcohol_cold_loss", 0xE89B78, 2800, false, false);
        }

        double eaKpa = Psychrometrics.ambientVaporKpa(fluidTempC, data.dbgHumidityPct);
        boolean fireResCap = player.hasEffect(MobEffects.FIRE_RESISTANCE);
        // Heat above the comfort threshold, scaled by the balance preset and heatCurveStrength
        double feltTempC = fluidTempC;
        if (!inRealWater && fluidTempC > 24.4) {
            feltTempC = 24.4 + (fluidTempC - 24.4) * preset.heatCurveScale * TemperatureConfig.COMMON.heatCurveStrength.get();
        }
        HumanBioheat2Node.BioInput bioIn = new HumanBioheat2Node.BioInput(
                inRealWater, feltTempC, eaKpa, windMs, relDensity,
                metWm2, clo, vaporPerm, solarOnBodyWm2, netRadWm2, floorFluxWm2, waterHw,
                alcoholActive, fireResCap, hazardFluxWm2, foodFluxWm2, bathPullWm2);

        // Solve steady-state equilibrium core temp + live 2-Node step!
        // The target only drives the cursor, so solving it twice a second is enough
        if (Double.isNaN(px.solvedCore) || player.tickCount - px.solvedAt >= 10 || player.tickCount < px.solvedAt) {
            px.solvedCore = HumanBioheat2Node.solveEquilibriumCore(bioIn);
            px.solvedAt = player.tickCount;
        }
        double eqCore = px.solvedCore;
        if (inRealWater && player.hasEffect(MobEffects.CONDUIT_POWER)) {
            eqCore = Mth.clamp(eqCore, 35.8, 37.6);
            TemperatureEffects.whisper(player, data, "conduit_steady", 0x76E4E8, 4000, false, false);
        }
        eqCore = Mth.clamp(eqCore, 27.0, 43.8);
        if (fireResCap && eqCore > 38.6) eqCore = 38.6;
        if (!Double.isFinite(eqCore)) eqCore = TemperatureState.NEUTRAL_C;
        data.targetTemp = eqCore;

        HumanBioheat2Node.FluxStep step = HumanBioheat2Node.evaluate(data.coreTemp, data.skinTemp, bioIn);
        double thirstRatio = TemperatureCompat.pollThirstRatioAndDrinkCheck(player, data, inRain);
        boolean starving = player.getFoodData().getFoodLevel() <= 4;
        boolean dehydrated = thirstRatio < 0.30;

        double speedScale = TemperatureConfig.COMMON.tempChangeSpeedMultiplier.get() * preset.speedScale;
        double skinStep = (step.dSkinWm2() / C_SKIN_EFF) * DT * speedScale;
        data.skinTemp = Mth.clamp(data.skinTemp + Mth.clamp(skinStep, -1.2, 1.2), 4.0, 44.5);

        double coreFlux = step.dCoreWm2();
        if (inRealWater && player.hasEffect(MobEffects.CONDUIT_POWER) && (data.coreTemp < 35.8 || data.coreTemp > 37.6)) {
            coreFlux += (36.8 - data.coreTemp) * 35.0;
        }
        if (starving && coreFlux < 0.0) coreFlux *= 1.25;
        if (dehydrated && coreFlux > 0.0) coreFlux *= 1.25;
        if (data.afterdropTicks > 0 && coreFlux > 0.0 && !warmingHandsNow && !heatedBath && !data.cachedSauna) {
            coreFlux *= 0.25;
        }
        if (data.graceTicks > 0) {
            data.graceTicks--;
            if (!directHazardTouch) coreFlux *= 0.25;
            if (data.graceTicks == 0) {
                data.corpseRunGrace = false;
                if (!data.graceEndedAnnounced) {
                    data.graceEndedAnnounced = true;
                    TemperatureEffects.whisper(player, data, "grace_period_end", 0xC8D4E0, 6000, false, false);
                }
            }
        }
        if (fireResCap && data.coreTemp > 38.6) coreFlux = Math.min(coreFlux, (38.6 - data.coreTemp) * 160.0);

        double oldCore = data.coreTemp;
        // Drifting away from 37C is 20% gentler; recovering and direct hazards run at full speed
        double driftScale = (!directHazardTouch && (oldCore - TemperatureState.NEUTRAL_C) * coreFlux > 0.0) ? 0.80 : 1.0;
        double coreStep = (coreFlux / C_CORE_EFF) * DT * speedScale * driftScale;
        double nextCore = Mth.clamp(oldCore + Mth.clamp(coreStep, -0.35, 0.35), 26.5, 44.0);
        if (!Double.isFinite(nextCore)) nextCore = TemperatureState.NEUTRAL_C;
        data.coreTemp = nextCore;
        data.ratePerSec = (data.coreTemp - oldCore) / DT;
        data.dbgConductance = step.bloodK() / C_CORE_EFF;
        data.dbgPerceivedAmbient = fluidTempC;
        data.dbgRadiantNet = netRadWm2;
        data.dbgWetnessEffect = inRealWater ? -waterHw * 0.1 : -data.externalWetness * 6.0;
        data.dbgActivity = metWm2;
        data.dbgArmorEffect = (clo - BASE_CLOTHING_CLO) * 5.0;
        data.dbgFanEffect = data.cachedFanHeat;

        // Escalation stages & vanilla frost sync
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
        // Exposure timers: penalties build up instead of switching on the instant a line is crossed
        double sweatLine = data.acclimation > 0.35 ? 38.75 : 39.15;
        if (data.graceTicks == 0 && data.coreTemp < 35.0) data.coldStressTicks = Math.min(rampTicks, data.coldStressTicks + 1);
        else data.coldStressTicks = Math.max(0, data.coldStressTicks - 3);
        if (data.graceTicks == 0 && data.coreTemp >= sweatLine) data.heatStressTicks = Math.min(rampTicks, data.heatStressTicks + 1);
        else data.heatStressTicks = Math.max(0, data.heatStressTicks - 3);
        if (data.coreTemp < 31.2) data.escalationStage = 3;
        else if (data.coreTemp < 34.0 && data.coldEscalationTicks >= rampTicks) data.escalationStage = 2;
        else if (data.coreTemp < 35.0) data.escalationStage = 1;
        else if (data.coreTemp >= 40.8) data.escalationStage = 6;
        else if (data.coreTemp >= 40.0 && data.heatEscalationTicks >= rampTicks) data.escalationStage = 5;
        else if (data.coreTemp >= 39.2) data.escalationStage = 4;
        else data.escalationStage = 0;

        if (!player.isInPowderSnow && !data.cachedPowderSnowCauldron) {
            if (data.coreTemp < 31.2) {
                int targetFrost = (int) Mth.clamp((31.2 - data.coreTemp) * 40.0 + 35.0, 35.0, 120.0);
                if (player.getTicksFrozen() < targetFrost) { player.setTicksFrozen(targetFrost); data.managedFrostTicks = targetFrost; }
            } else if (data.managedFrostTicks > 0) {
                if (player.getTicksFrozen() <= data.managedFrostTicks) player.setTicksFrozen(0);
                data.managedFrostTicks = 0;
            }
        }

        // Hysteresis & Hearth Warmth
        TemperatureState curState = TemperatureState.fromCelsius(data.coreTemp);
        double sweatEnter = data.acclimation > 0.35 ? SWEAT_ENTER_ADAPT_C : SWEAT_ENTER_C;
        if (curState == TemperatureState.SEVERE_HYPOTHERMIA || curState == TemperatureState.CRITICAL_HYPOTHERMIA) px.shiverActiveHyst = false;
        else if (data.coreTemp < SHIVER_ENTER_C) px.shiverActiveHyst = true;
        else if (data.coreTemp > SHIVER_EXIT_C) px.shiverActiveHyst = false;

        if (curState.isAnhidrotic()) px.sweatActiveHyst = false;
        else if (data.coreTemp >= sweatEnter) px.sweatActiveHyst = true;
        else if (data.coreTemp < SWEAT_EXIT_C) px.sweatActiveHyst = false;

        boolean shiverSuppressed = data.adrenalineTicks > 0 || alcoholActive || warmingHandsNow
                || ((sbWarm > 140.0) && data.coreTemp < 36.2);
        data.suppressColdDrain = shiverSuppressed;
        // Alcohol numbs shivering but does not give your hands or legs their strength back
        data.suppressColdDebuffs = data.adrenalineTicks > 0 || warmingHandsNow
                || ((sbWarm > 140.0) && data.coreTemp < 36.2);

        boolean shivNow = px.shiverActiveHyst && !shiverSuppressed;
        boolean sweatNow = px.sweatActiveHyst;
        boolean anhidNow = curState.isAnhidrotic();
        if (shivNow && !data.prevShivering) {
            if (!data.seenColdHint && data.loginTicks > 100 && TemperatureConfig.COMMON.enableFirstTimeTips.get()) {
                data.seenColdHint = true; TemperatureData.sendWhisper(player, "foliostemperature.tip.first_cold", 0xA8DCFF, true, false);
            } else TemperatureEffects.whisper(player, data, "shivering_start", 0x7BC4FF, 2400, false, false);
        }
        if (sweatNow && !data.prevSweating) {
            if (!data.seenHeatHint && data.loginTicks > 100 && TemperatureConfig.COMMON.enableFirstTimeTips.get()) {
                data.seenHeatHint = true; TemperatureData.sendWhisper(player, "foliostemperature.tip.first_heat", 0xFFB870, true, false);
            } else TemperatureEffects.whisper(player, data, "sweating_start", 0xF09B54, 2400, false, false);
        }
        if (anhidNow && !data.prevAnhidrotic) TemperatureEffects.whisper(player, data, "anhidrosis_dry", 0xFF6050, 2600, false, false);
        data.prevShivering = shivNow; data.prevSweating = sweatNow; data.prevAnhidrotic = anhidNow;

        if (data.coreTemp < 35.0) data.hadColdStress = true;
        if (data.coreTemp >= 39.2) data.hadHeatStress = true;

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
        if (isNether && Math.abs(sbSoul) > 45.0) TemperatureEffects.tryEasterEgg(player, data, "ee_nether_ac", 0x7CE8FF, 0.14, 16000);
        else if (Math.abs(sbSoul) > 35.0 && !inRealWater) TemperatureEffects.whisper(player, data, "soul_flame", 0x6CE4FF, 3200, false, false);

        int cf = 0;
        if (!inRealWater && data.externalWetness > 0.22 && shelteredAmbient < 18.0) cf |= CF_WET_CHILL;
        if (!inRealWater && data.lastWindFactor > 0.45 && shelteredAmbient < 14.0) cf |= CF_WIND_CHILL;
        if (px.sunHeatingActive) cf |= CF_SUN_ARMOR;
        if (deepColdDive) cf |= CF_DEEP_DIVE;
        if (inRealWater && data.aquiferWater) cf |= CF_AQUIFER;
        if (inRealWater && data.hydroVentProx > 0.20) cf |= CF_HYDRO_VENT;
        if (data.cachedSauna) cf |= CF_SAUNA;
        if (data.hasDivingHelmet) cf |= CF_DIVING_HELMET;
        if (inRealWater && data.hasDivingArmor) cf |= CF_DIVING_INSUL;
        if (Math.abs(sbSoul) > 25.0 || soulHeldOrWorn || (inRealWater && rx.soulBubbleProx > 0.25)) cf |= CF_SOUL_COOL;
        if ((data.escalationStage == 2 || data.escalationStage == 3) && !data.suppressColdDebuffs) cf |= CF_STIFF_FINGERS;
        boolean lowHealCold = data.coreTemp < 32.8 && data.coldStressTicks >= rampTicks;
        boolean lowHealHot = data.coreTemp >= 40.8 && data.heatStressTicks >= rampTicks;
        if (TemperatureConfig.COMMON.enablePunishments.get() && (lowHealCold || lowHealHot)) cf |= CF_LOW_HEAL;
        if (data.hearthWarmthActive) cf |= CF_HEARTH_WARMTH;
        if (data.mealTicks > 0 && data.hotMealFresh) cf |= CF_HOT_MEAL_FRESH;
        if (px.shiverActiveHyst) cf |= CF_SHIVERING;
        if (shiverSuppressed) cf |= CF_SHIVER_SUPPR;
        if (px.sweatActiveHyst) cf |= CF_SWEATING;
        if (data.afterdropTicks > 0) cf |= CF_AFTERDROP;
        if (heatedBath) cf |= CF_SPA;
        if (alcoholActive) cf |= CF_ALCOHOL_TIPS;
        data.causeFlags = cf;

        data.topWarmCause = pickTopWarmCause(data, currentlyOnFire, heatedBath, solarOnBodyWm2, sbWarm, metWm2, clo);
        data.topCoolCause = pickTopCoolCause(data, inRealWater, shaded, sbCold, sbSoul, altOffset, undergroundEffect, airSwingC);

        boolean holdingRod = TemperatureCatalog.isFishingRodItem(mainHand) || TemperatureCatalog.isFishingRodItem(offHand);
        boolean holdingBed = mainHand.is(ItemTags.BEDS) || offHand.is(ItemTags.BEDS);
        if (!warmingHandsNow && !heatedBath && !data.cachedSauna && px.postWakeQuietTicks == 0) {
            contextualWhispers(player, data, rx, bc, isNether, isEnd, hasNaturalCycle, localRaining, localSnowing,
                    inWater, sunGlareWave, dayTick, outdoorAmbient, y, holdingBed);
        }

        data.scenarioKey = resolveScenarioKey(player, data, rx, bc, curState, inWater, inRealWater, heatedBath,
                inRain, inSnow, localRaining, localSnowing, isStorm, isNether, isEnd, hasNaturalCycle,
                dayTick, sunGlareWave, outdoorAmbient, y, heldNetC, warmingHandsNow, data.cachedCampfireProx > 0.18,
                Math.abs(sbSoul) / 20.0, leakPull, holdingRod, deepColdDive, frontOffset, shaded);
        data.effectHintKey = computeEffectHintKey(player, data, curState);
        data.wasOnFire = currentlyOnFire;

        // Exact thermodynamic breath condensation!
        if (TemperatureConfig.COMMON.enableParticles.get()) {
            double airCheck = undergroundCave ? shelteredAmbient : outdoorAmbient;
            if (!inWater && !isNether && !currentlyOnFire && !data.cachedSauna
                    && Psychrometrics.doesBreathCondense(airCheck, data.dbgHumidityPct)
                    && player.tickCount % 50 == 0) {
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

    private static byte pickTopWarmCause(PlayerTempData d, boolean onFire, boolean heatedBath,
                                         double solarWm2, double sbWarm, double metWm2, double clo) {
        if (onFire) return CAUSE_FIRE_HAZARD;
        if (d.cachedSauna || heatedBath) return CAUSE_BATH_SAUNA;
        if (d.cachedLavaProx > 0.25) return CAUSE_LAVA;
        if (d.cachedCampfireProx > 0.20) return CAUSE_CAMPFIRE;
        if (d.cachedStoveProx > 0.20 || d.cachedFurnace || d.cachedBlazeBurner) return CAUSE_FURNACE_STOVE;
        if (solarWm2 > 140.0) return CAUSE_SUN;
        if (sbWarm > 60.0) return CAUSE_TORCH_LIGHT;
        if (d.warmFoodTicks > 0) return CAUSE_WARM_DRINK;
        if (clo > 1.25) return CAUSE_WARM_GEAR;
        if (metWm2 > 95.0) return CAUSE_ACTIVITY;
        if (d.cachedFanHeat > 1.5) return CAUSE_FAN_HEAT;
        if (d.dbgAnimalWarmth > 0.5) return CAUSE_ANIMALS;
        if (d.cachedFloorConduction > 1.0) return CAUSE_FLOOR_WARM;
        if (d.cachedShelter >= 0.65 && d.roomTempOffset > 1.5) return CAUSE_SHELTER;
        return CAUSE_NONE;
    }

    private static byte pickTopCoolCause(PlayerTempData d, boolean inRealWater, boolean shaded,
                                         double sbCold, double sbSoul, double altOff, double caveOff, double airSwingC) {
        if (inRealWater && d.waterTempC < 26.0) return CAUSE_COLD_WATER;
        if (d.cachedPowderSnowCauldron) return CAUSE_SNOW_HAZARD;
        if (d.lastWindFactor > 0.45 && d.dbgPerceivedAmbient < 14.0) return CAUSE_WIND;
        if (!inRealWater && d.externalWetness > 0.22) return CAUSE_WET_EVAP;
        if (Math.abs(sbSoul) > 25.0) return CAUSE_SOUL_FIRE;
        if (Math.abs(sbCold) > 35.0) return CAUSE_ICE;
        if (d.coolFoodTicks > 0) return CAUSE_COOL_DRINK;
        if (d.spicyPhase == 2) return CAUSE_SPICY_SWEAT;
        if (d.cachedFanHeat < -1.5) return CAUSE_FAN_COOL;
        if (d.cachedFloorConduction < -1.0) return CAUSE_FLOOR_COLD;
        if (d.armorNetherShield > 1.0 && d.dbgPerceivedAmbient > 28.0) return CAUSE_NETHER_WARD;
        if (altOff < -2.0) return CAUSE_ALTITUDE;
        if (caveOff < -2.0) return CAUSE_CAVE_COOL;
        if (shaded && d.dbgBiome > 25.0) return CAUSE_SHADE;
        if (airSwingC < -2.0) return CAUSE_NIGHT_AIR;
        return CAUSE_NONE;
    }

    // ==================== ARMOR, ENCHANTMENTS & CURIOS CACHE ====================

    private static int getEnchantLevelSafe(ServerLevel level, ItemStack stack, ResourceKey<Enchantment> key) {
        try {
            Optional<Holder.Reference<Enchantment>> holder = level.registryAccess()
                    .registryOrThrow(Registries.ENCHANTMENT).getHolder(key);
            return holder.map(stack::getEnchantmentLevel).orElse(0);
        } catch (Throwable ignored) { return 0; }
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
                if (st.canWalkOnPowderedSnow(player)) { powderBoots = true; woolOrLeatherBoots = true; }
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
                if (lum > 0.80) albedo -= 0.35; else if (lum < 0.20) albedo += 0.35;
            }

            if (TemperatureCompat.isCreateLoaded() && id.startsWith("create:")) {
                if (TemperatureCatalog.isCreateDivingId(id)) {
                    anyDiving = true;
                    if (slots[i] == EquipmentSlot.HEAD && TemperatureCatalog.isCreateDivingHelmetId(id)) divingHelmet = true;
                    diveInsul += 0.22 * (slots[i] == EquipmentSlot.CHEST ? 1.2 : 1.0);
                    windBlock += 0.10 * w;
                    if (id.contains("netherite")) { cold += 0.25 * w; netherShield += 1.31 * w; }
                    else metal += 0.45 * w;
                    continue;
                }
                if (id.contains("cardboard_")) { cardboard = true; cold += 0.55 * w; windBlock += 0.06 * w; wetRet += 0.30 * w; continue; }
            }

            if (TemperatureCompat.isStarcatcherLoaded() && id.startsWith("starcatcher:")
                    && id.contains("fisherman") && id.contains("hat")) { sunShade += 2.2; continue; }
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
                cold += 0.20 * w; windBlock += 0.10 * w; netherShield += 1.31 * w; metalWetChill += 0.30 * w;
            } else if (armor.getMaterial().is(ArmorMaterials.IRON)) {
                windBlock += 0.09 * w; metal += 0.50 * w; metalWetChill += 0.55 * w;
            } else if (armor.getMaterial().is(ArmorMaterials.GOLD)) {
                windBlock += 0.06 * w; metal += 0.38 * w; metalWetChill += 0.45 * w;
            } else if (armor.getMaterial().is(ArmorMaterials.CHAIN)) {
                windBlock += 0.02 * w; metal += 0.25 * w; metalWetChill += 0.30 * w;
            }
        }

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

    // ==================== WHISPERS & SCENARIOS ====================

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
            if (data.rawLavaSum > 2.0 || data.roomTempOffset > 4.0) return "lava_cave";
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

    private static void playSound(ServerLevel level, BlockPos pos, SoundEvent sound, float vol, float pitch) {
        if (!TemperatureConfig.COMMON.enableDangerSound.get()) return;
        level.playSound(null, pos, sound, SoundSource.PLAYERS, vol, pitch);
    }
}
