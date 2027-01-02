package com.foliostemperature;

import com.foliostemperature.FoliosTemperature.ShelterKind;
import com.foliostemperature.FoliosTemperature.TemperatureConfig;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.Fox;
import net.minecraft.world.entity.animal.PolarBear;
import net.minecraft.world.entity.animal.SnowGolem;
import net.minecraft.world.entity.monster.Blaze;
import net.minecraft.world.entity.monster.ElderGuardian;
import net.minecraft.world.entity.monster.Ghast;
import net.minecraft.world.entity.monster.Guardian;
import net.minecraft.world.entity.monster.MagmaCube;
import net.minecraft.world.entity.monster.Stray;
import net.minecraft.world.entity.monster.breeze.Breeze;
import net.minecraft.world.entity.npc.AbstractVillager;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BrewingStandBlock;
import net.minecraft.world.level.block.BubbleColumnBlock;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.LayeredCauldronBlock;
import net.minecraft.world.level.block.RespawnAnchorBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static com.foliostemperature.TemperatureCatalog.*;
import static com.foliostemperature.TemperatureData.*;

/**
 * High-precision spatial & physical scanner for Folio's Temperature:
 * - Structural U-value (W/(m^2*K)), thermal capacitance C, stack height H & open vent area (m^2)
 * - Roof solar absorptivity (cool pale roofs vs dark heat-absorbing roofs) & ground surface albedo
 * - Stefan-Boltzmann T^4 solid-angle radiant flux (W/m^2) through exact 3D DDA voxel raycasts
 * - Fluid current speed (m/s), eyePos ocean thermocline, horizontal waterfall guard & tight vents
 * - 4-neighbor biome blending (+-8 blocks) & pool-preserving indoor Sauna BFS
 */
public final class TemperatureRoomScanner {
    private static final double STEFAN_BOLTZMANN = 5.670374419e-8;
    private static final double REF_SKIN_K = 306.15; // 33.0 C reference for directional radiant sum

    private static final int MAX_BFS_AIR = 320;
    private static final int BFS_INTERVAL_TICKS = 40;
    private static final int MIN_BFS_INTERVAL_TICKS = 15;
    private static final int MAX_OCEAN_SCAN = 40;
    private static final int MAX_AQUIFER_ROOF_SCAN = 32;
    private static final long EXTRA_STALE_NANOS = 300_000_000_000L;

    private static final Direction[] BFS_DIRS = {
            Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST,
            Direction.UP, Direction.DOWN
    };

    private static final int[][] WALL_DIRS_4 = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
    private static final int[][] WALL_DIRS_8 = {
            {1, 0, 6}, {-1, 0, 6}, {0, 1, 6}, {0, -1, 6},
            {1, 1, 4}, {1, -1, 4}, {-1, 1, 4}, {-1, -1, 4}
    };

    private static final ConcurrentHashMap<UUID, RoomExtra> EXTRA_CACHE = new ConcurrentHashMap<>();
    private static long lastPruneNanos;

    public static final class RoomExtra {
        public double crossVentMult = 1.0;
        public double metalWallRatio;
        public double smokeWatts;
        public double doorBleedWarm;
        public double doorBleedCold;
        public double doorBleedSoul;
        public double soulBubbleProx;
        public double reefCalmFactor;
        public double canyonWindFactor;
        public double sunShadowStrength;
        public double underwaterMagmaFloor;
        public boolean steamFanMist;
        public boolean lavaBehindGlass;
        public boolean lavaBehindSolidWall;
        public boolean nearSleepingFox;
        public boolean hasRoomMembership;
        public int openEscapeSides;
        public int openFenceEscapeSides;
        public double lastNaturalRatio;
        public double lastCraftedRatio;
        public boolean lastHitCap;
        public boolean lastSawDoorOrGlass;

        // SI Physical Room & Surface Parameters
        public double roomWallUA = 28.0;          // W/K aggregate envelope transmittance
        public double roomThermalCapJ = 42000.0;  // effective room wall capacitance proxy
        public double roomHeightM = 3.0;          // effective stack height in meters
        public double ventAreaM2;                 // effective open vent area in m^2
        public double highVentFrac;               // upper-zone vent fraction [0..1]
        public double groundAlbedo = 0.22;        // surface solar reflectance [0.06..0.82]
        public double roofSolarAbsorb = 0.55;     // roof solar absorptivity [0.28..0.88]
        public double floorThermalK = 0.5;        // floor material conductivity W/(m*K)
        public double waterFlowMs;                // fluid current speed m/s
        public double radFluxWarmWm2;             // positive radiant flux on body (W/m^2)
        public double radFluxColdWm2;             // ice radiative cooling sink (W/m^2)
        public double radFluxSoulWm2;             // Soul endothermic sink (W/m^2)
        public double radFluxLavaOccWm2;          // occluded conductive lava warmth (W/m^2)
        public double burnerWattsReal;            // actual thermal power inside room (W)

        // Smooth 4-neighbor blended biome values
        public boolean hasBlendedBiome;
        public double blendedAmbientC = 19.0;
        public double blendedHumidityPct = 50.0;
        public double blendedWaterSurfC = 16.0;
        public double blendedWaterDeepC = 5.0;
        public BiomeClimate centerClimate;
        public String centerBiomePath = "";
        public BlockPos lastBiomePos;

        LongOpenHashSet roomAirSet;
        double roomSourceWatts;
        LongOpenHashSet roomBorderSet;
        long lastTouchNanos = System.nanoTime();
        String dimensionKey = "";
        boolean lastWasInWater;

        public void resetRoomSets() {
            roomAirSet = null;
            roomSourceWatts = 0.0;
            roomBorderSet = null;
            hasRoomMembership = false;
            crossVentMult = 1.0;
            metalWallRatio = 0.0;
            doorBleedWarm = 0.0;
            doorBleedCold = 0.0;
            doorBleedSoul = 0.0;
            openEscapeSides = 0;
            openFenceEscapeSides = 0;
            lastNaturalRatio = 0.0;
            lastCraftedRatio = 0.0;
            lastHitCap = false;
            lastSawDoorOrGlass = false;
            roomWallUA = 28.0;
            roomThermalCapJ = 42000.0;
            roomHeightM = 3.0;
            ventAreaM2 = 0.0;
            highVentFrac = 0.0;
            roofSolarAbsorb = 0.55;
        }

        public void resetTransientAll() {
            resetRoomSets();
            smokeWatts = 0.0;
            soulBubbleProx = 0.0;
            reefCalmFactor = 0.0;
            canyonWindFactor = 0.0;
            sunShadowStrength = 0.0;
            underwaterMagmaFloor = 0.0;
            waterFlowMs = 0.0;
            radFluxWarmWm2 = 0.0;
            radFluxColdWm2 = 0.0;
            radFluxSoulWm2 = 0.0;
            radFluxLavaOccWm2 = 0.0;
            burnerWattsReal = 0.0;
            steamFanMist = false;
            lavaBehindGlass = false;
            lavaBehindSolidWall = false;
            nearSleepingFox = false;
            hasBlendedBiome = false;
            centerClimate = null;
            centerBiomePath = "";
            lastBiomePos = null;
            lastWasInWater = false;
        }

        boolean isInsideOrBorder(long posKey) {
            if (!hasRoomMembership) return true;
            return (roomAirSet != null && roomAirSet.contains(posKey))
                    || (roomBorderSet != null && roomBorderSet.contains(posKey));
        }

        boolean isInsideOrBorder(int x, int y, int z) {
            return isInsideOrBorder(BlockPos.asLong(x, y, z));
        }
    }

    private static final class OcclusionResult {
        double factor;
        boolean hitGlass;
        boolean hitSolidWall;
    }

    private TemperatureRoomScanner() {}

    public static RoomExtra getExtra(ServerPlayer player) {
        return EXTRA_CACHE.computeIfAbsent(player.getUUID(), id -> new RoomExtra());
    }

    public static void clearExtra(UUID uuid) {
        EXTRA_CACHE.remove(uuid);
    }

    private static void pruneStaleExtrasIfDue() {
        long now = System.nanoTime();
        if (now - lastPruneNanos < 60_000_000_000L) return;
        lastPruneNanos = now;
        Iterator<Map.Entry<UUID, RoomExtra>> it = EXTRA_CACHE.entrySet().iterator();
        while (it.hasNext()) {
            if (now - it.next().getValue().lastTouchNanos > EXTRA_STALE_NANOS) it.remove();
        }
    }

    private static boolean isUltraWarmDimension(Level level) {
        return level.dimension() == Level.NETHER || level.dimensionType().ultraWarm();
    }

    private static boolean isSoulBlockSafe(Block b, byte bk) {
        if (bk == BK_SOUL_CAMPFIRE || bk == BK_SOUL_FIRE || bk == BK_SOUL_LIGHT) return true;
        if (bk == BK_CAMPFIRE || bk == BK_MILD_TORCH || bk == BK_FIRE) {
            return BuiltInRegistries.BLOCK.getKey(b).getPath().toLowerCase(Locale.ROOT).contains("soul");
        }
        return false;
    }

    private static boolean isFurnaceLike(Block b, byte bk) {
        return bk == BK_FURNACE || b instanceof AbstractFurnaceBlock;
    }

    /** Stefan-Boltzmann radiative flux in W/m^2 through solid-angle view factor & DDA occlusion. */
    private static double stefanBoltzmannFlux(double srcKelvin, double effAreaM2, double dist, double occ, double plume) {
        double t4Src = Math.pow(srcKelvin, 4.0);
        double t4Ref = Math.pow(REF_SKIN_K, 4.0);
        double rEff = Math.max(0.70, dist);
        double viewFactor = Math.min(0.45, (effAreaM2 / (4.0 * Math.PI * rEff * rEff)));
        return 0.97 * STEFAN_BOLTZMANN * (t4Src - t4Ref) * viewFactor * occ * plume;
    }

    public static void scanIfDue(ServerPlayer player, ServerLevel level, BlockPos pos,
                                 boolean inRealWater, double realDispSpeed, PlayerTempData data) {
        pruneStaleExtrasIfDue();
        RoomExtra extra = getExtra(player);
        extra.lastTouchNanos = System.nanoTime();

        BlockPos eyePos = BlockPos.containing(player.getX(), player.getEyeY(), player.getZ());
        if (!level.isLoaded(pos) || !level.isLoaded(eyePos) || !level.isLoaded(pos.below())) {
            return;
        }

        String dimKey = level.dimension().location().toString();
        boolean dimChanged = !dimKey.equals(extra.dimensionKey);
        if (dimChanged) {
            extra.dimensionKey = dimKey;
            extra.resetTransientAll();
            data.lastBfsPos = null;
            data.lastScanPos = null;
        }

        boolean waterChanged = inRealWater != extra.lastWasInWater;
        extra.lastWasInWater = inRealWater;

        boolean needsRadiant = data.lastScanPos == null
                || waterChanged
                || pos.distSqr(data.lastScanPos) > 100.0
                || (player.tickCount + player.getId()) % 10 == 0;
        if (!needsRadiant) return;

        data.lastScanPos = pos.immutable();

        boolean ultraWarm = isUltraWarmDimension(level);
        boolean isEnd = level.dimension() == Level.END;
        boolean hasSky = !ultraWarm && !isEnd && level.dimensionType().hasSkyLight();

        updateBlendedBiome(level, pos, extra);

        if (hasSky) {
            data.cachedSkyLight = level.getBrightness(LightLayer.SKY, eyePos);
            int surfY = level.getHeight(Heightmap.Types.WORLD_SURFACE, eyePos.getX(), eyePos.getZ());
            data.cachedSurfaceYDiff = Math.max(0, surfY - eyePos.getY());
        } else {
            data.cachedSkyLight = 0;
            data.cachedSurfaceYDiff = 0;
        }

        updateFloorAndFeetState(level, pos, inRealWater, data, extra);

        if (inRealWater) {
            scanOceanDepthAndAquifer(player, level, pos, eyePos, hasSky, data, extra);
        } else {
            data.waterDepth = 0;
            data.submersionFrac = 0.0;
            data.aquiferWater = false;
            data.hydroVentProx = 0.0;
            extra.waterFlowMs = 0.0;
            extra.soulBubbleProx = 0.0;
            extra.reefCalmFactor = 0.0;
            extra.underwaterMagmaFloor = 0.0;
        }

        int sinceBfs = player.tickCount - data.lastBfsTick;
        double moveDistSq = data.lastBfsPos == null ? Double.MAX_VALUE : pos.distSqr(data.lastBfsPos);
        double distThresholdSq = realDispSpeed > 0.35 ? 16.0 : 4.0;
        boolean exitedCachedRoom = extra.hasRoomMembership && !extra.isInsideOrBorder(eyePos.getX(), eyePos.getY(), eyePos.getZ());
        boolean forceBfs = data.lastBfsPos == null || dimChanged || waterChanged;
        int staggeredInterval = BFS_INTERVAL_TICKS + (player.getId() & 7);
        boolean needsBfs = forceBfs
                || (sinceBfs >= MIN_BFS_INTERVAL_TICKS && (moveDistSq > distThresholdSq || exitedCachedRoom))
                || sinceBfs >= staggeredInterval;

        if (needsBfs) {
            data.lastBfsPos = pos.immutable();
            data.lastBfsTick = player.tickCount - (player.getId() & 7);
            updateRoomAndShelter(level, pos, eyePos, inRealWater, hasSky, data, extra);
        }

        updateNearbyBlocks(level, pos, eyePos, ultraWarm, data, extra);

        if (needsBfs && !inRealWater && (data.shelterKind == ShelterKind.CAVE
                || data.shelterKind == ShelterKind.INDOORS || data.shelterKind == ShelterKind.LARGE_HALL)) {
            refineCaveClassification(data, extra);
        }

        updateSunShadowRay(level, eyePos, hasSky, data, extra);

        if (inRealWater) {
            data.cachedDripstoneCool = false;
            data.cachedWaterfallMist = false;
        } else {
            updateMicroMist(level, pos, data);
        }

        if (TemperatureCompat.isCreateEnabled()) {
            updateCreateFans(level, pos, data, extra);
        } else {
            data.cachedFanKind = 0;
            data.cachedFanHeat = 0.0;
            data.cachedFanWind = 0.0;
            extra.steamFanMist = false;
        }

        scanNearbyEntities(player, level, pos, inRealWater, data, extra);
    }

    // ==================== 4-NEIGHBOR BIOME BLENDING ====================

    private static void updateBlendedBiome(ServerLevel level, BlockPos pos, RoomExtra extra) {
        if (extra.hasBlendedBiome && extra.lastBiomePos != null && pos.distSqr(extra.lastBiomePos) < 9.0) {
            return;
        }
        extra.lastBiomePos = pos.immutable();

        Holder<Biome> ch = level.getBiome(pos);
        String cPath = ch.unwrapKey().map(k -> k.location().getPath()).orElse("").toLowerCase(Locale.ROOT);
        Biome cBiome = ch.value();
        BiomeClimate cClim = classifyBiome(level, pos, ch, cPath, cBiome.getBaseTemperature(),
                Mth.clamp(cBiome.getModifiedClimateSettings().downfall(), 0.0f, 1.0f));
        extra.centerClimate = cClim;
        extra.centerBiomePath = cPath;

        double wSum = 2.0;
        double ambSum = cClim.baseAmbientC() * 2.0;
        double humSum = cClim.humidityPct() * 2.0;
        double wsSum = cClim.waterSurfaceC() * 2.0;
        double wdSum = cClim.waterDeepC() * 2.0;

        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        for (int[] d : WALL_DIRS_4) {
            m.set(pos.getX() + d[0] * 8, pos.getY(), pos.getZ() + d[1] * 8);
            if (!level.isLoaded(m)) continue;
            Holder<Biome> nh = level.getBiome(m);
            String nPath = nh.unwrapKey().map(k -> k.location().getPath()).orElse("").toLowerCase(Locale.ROOT);
            Biome nBiome = nh.value();
            BiomeClimate nClim = classifyBiome(level, m, nh, nPath, nBiome.getBaseTemperature(),
                    Mth.clamp(nBiome.getModifiedClimateSettings().downfall(), 0.0f, 1.0f));
            if (nClim.specialCave() != cClim.specialCave()) continue;
            ambSum += nClim.baseAmbientC();
            humSum += nClim.humidityPct();
            wsSum += nClim.waterSurfaceC();
            wdSum += nClim.waterDeepC();
            wSum += 1.0;
        }

        extra.blendedAmbientC = ambSum / wSum;
        extra.blendedHumidityPct = humSum / wSum;
        extra.blendedWaterSurfC = wsSum / wSum;
        extra.blendedWaterDeepC = wdSum / wSum;
        extra.hasBlendedBiome = true;
    }

    // ==================== FLOOR CONDUCTIVITY & SURFACE ALBEDO ====================

    private static double estimateGroundAlbedo(BlockState floor, BlockState feet) {
        if (feet.is(Blocks.SNOW) || floor.is(Blocks.SNOW_BLOCK) || floor.is(Blocks.POWDER_SNOW)) return 0.78;
        if (floor.is(Blocks.ICE) || floor.is(Blocks.PACKED_ICE) || floor.is(Blocks.BLUE_ICE)) return 0.58;
        if (floor.is(Blocks.SAND) || floor.is(Blocks.SANDSTONE) || floor.is(Blocks.CUT_SANDSTONE)
                || floor.is(Blocks.QUARTZ_BLOCK) || floor.is(Blocks.CALCITE)) return 0.40;
        if (floor.is(Blocks.RED_SAND) || floor.is(Blocks.RED_SANDSTONE) || floor.is(BlockTags.TERRACOTTA)) return 0.30;
        if (floor.is(Blocks.BASALT) || floor.is(Blocks.BLACKSTONE) || floor.is(Blocks.OBSIDIAN)
                || floor.is(Blocks.DEEPSLATE) || floor.is(Blocks.MUD)) return 0.08;
        return 0.20;
    }

    private static double estimateFloorConductivity(BlockState floor, BlockState feet) {
        if (isInsulatingFloor(feet) || isInsulatingFloor(floor)) return 0.14;
        Block fb = floor.getBlock();
        if (isMetalFloorBlock(floor)) return 4.2;
        if (fb == Blocks.BLUE_ICE || fb == Blocks.PACKED_ICE || fb == Blocks.ICE) return 2.2;
        if (fb == Blocks.MAGMA_BLOCK) return 2.6;
        if (floor.is(BlockTags.BASE_STONE_OVERWORLD) || floor.is(BlockTags.STONE_BRICKS)
                || fb == Blocks.COBBLESTONE || fb == Blocks.DEEPSLATE) return 1.5;
        if (fb == Blocks.MUD) return 1.1;
        return 0.45;
    }

    private static double estimateRoofSolarAbsorptivity(BlockState s) {
        if (isTintedGlass(s)) return 0.30;
        if (isGlassBlock(s)) return 0.12;
        String p = BuiltInRegistries.BLOCK.getKey(s.getBlock()).getPath().toLowerCase(Locale.ROOT);
        if (p.contains("white") || p.contains("snow") || p.contains("quartz") || p.contains("calcite")
                || p.contains("birch") || p.contains("pale") || p.contains("sandstone") || p.contains("diorite")) {
            return 0.28; // Pale cool roof!
        }
        if (p.contains("black") || p.contains("deepslate") || p.contains("obsidian") || p.contains("basalt")
                || p.contains("dark_oak") || p.contains("nether_brick") || p.contains("coal")) {
            return 0.86; // Dark heat-absorbing roof!
        }
        return 0.55;
    }

    private static double estimateBlockUValue(BlockState s) {
        if (isHighInsulationWall(s)) return 0.45;
        if (isMetalWall(s)) return 7.50;
        if (isGlassBlock(s)) return 4.80;
        if (isColdBleedWall(s)) return 3.20;
        if (isThermalMassWall(s)) return 1.65;
        return 1.15;
    }

    private static double estimateBlockHeatCap(BlockState s) {
        if (isThermalMassWall(s)) return 2600.0;
        if (isMetalWall(s)) return 1800.0;
        if (isHighInsulationWall(s)) return 450.0;
        if (isGlassBlock(s)) return 300.0;
        return 900.0;
    }

    private static void updateFloorAndFeetState(ServerLevel level, BlockPos pos, boolean inWater,
                                                PlayerTempData data, RoomExtra extra) {
        BlockState floor = level.getBlockState(pos.below());
        BlockState feet = level.getBlockState(pos);

        boolean enableFloor = TemperatureConfig.COMMON.enableFloorConduction.get();
        data.cachedFloorConduction = enableFloor ? classifyFloorConduction(floor, feet) : 0.0;
        extra.floorThermalK = enableFloor ? estimateFloorConductivity(floor, feet) : 0.2;
        extra.groundAlbedo = estimateGroundAlbedo(floor, feet);
        data.cachedOnMetalFloor = enableFloor && isMetalFloorBlock(floor);
        data.cachedOnSunBakedFloor = enableFloor && isSunBakedFloorBlock(floor);
        data.cachedOnMagma = floor.is(Blocks.MAGMA_BLOCK);
        extra.underwaterMagmaFloor = (inWater && data.cachedOnMagma) ? 1.0 : 0.0;

        data.cachedInWaterCauldron = feet.is(Blocks.WATER_CAULDRON)
                && feet.hasProperty(LayeredCauldronBlock.LEVEL)
                && feet.getValue(LayeredCauldronBlock.LEVEL) >= 1;
        data.cachedPowderSnowCauldron = feet.is(Blocks.POWDER_SNOW_CAULDRON)
                && feet.hasProperty(LayeredCauldronBlock.LEVEL)
                && feet.getValue(LayeredCauldronBlock.LEVEL) >= 1;
        data.cachedWaterloggedFeet = !inWater
                && feet.hasProperty(BlockStateProperties.WATERLOGGED)
                && feet.getValue(BlockStateProperties.WATERLOGGED);
    }

    // ==================== FROST HOLLOWS ====================

    public static double estimateFrostHollow(ServerLevel level, BlockPos pos) {
        if (!TemperatureConfig.COMMON.enableFrostHollows.get()) return 0.0;
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        int myY = pos.getY();
        double rimScore = 0.0;

        for (int[] d : WALL_DIRS_4) {
            double bestDir = 0.0;
            for (int dist = 3; dist <= 13; dist += 2) {
                for (int dy = 2; dy <= 7; dy += 2) {
                    m.set(pos.getX() + d[0] * dist, myY + dy, pos.getZ() + d[1] * dist);
                    if (!level.isLoaded(m)) break;
                    BlockState s = level.getBlockState(m);
                    if (isSolidWallBlock(s) && !s.is(BlockTags.LEAVES)) {
                        double hFactor = Mth.clamp(dy / 4.5, 0.45, 1.0);
                        double dFactor = Mth.clamp(1.15 - (dist - 3.0) / 16.0, 0.50, 1.0);
                        bestDir = Math.max(bestDir, hFactor * dFactor);
                        break;
                    }
                }
                if (bestDir >= 0.90) break;
            }
            rimScore += bestDir;
        }

        if (rimScore >= 3.35) return 1.0;
        if (rimScore >= 2.35) return Mth.clamp((rimScore - 2.0) / 1.5, 0.35, 0.85);
        return 0.0;
    }

    // ==================== OCEAN DEPTH, FLUID FLOW, AQUIFER & VENTS ====================

    private static void scanOceanDepthAndAquifer(ServerPlayer player, ServerLevel level, BlockPos pos,
                                                 BlockPos eyePos, boolean hasSky,
                                                 PlayerTempData data, RoomExtra extra) {
        boolean eyeSubmerged = player.isEyeInFluid(FluidTags.WATER);
        FluidState feetFluid = level.getFluidState(pos);
        FluidState torsoFluid = level.getFluidState(pos.above());
        double subFrac;
        if (eyeSubmerged) {
            subFrac = 1.0;
        } else if (torsoFluid.is(FluidTags.WATER)) {
            subFrac = Mth.clamp(0.65 + torsoFluid.getOwnHeight() * 0.25, 0.65, 0.90);
        } else if (feetFluid.is(FluidTags.WATER)) {
            subFrac = Mth.clamp(0.15 + feetFluid.getOwnHeight() * 0.45, 0.15, 0.60);
        } else {
            subFrac = 0.20;
        }
        data.submersionFrac = subFrac;

        // Real fluid flow velocity (m/s) for forced Nusselt convection in rivers/waterfalls
        Vec3 flowVec = eyeSubmerged ? level.getFluidState(eyePos).getFlow(level, eyePos)
                : (torsoFluid.is(FluidTags.WATER) ? torsoFluid.getFlow(level, pos.above()) : feetFluid.getFlow(level, pos));
        extra.waterFlowMs = Mth.clamp(flowVec.length() * 1.6, 0.0, 2.2);

        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        int horizWater = 0;
        for (int[] d : WALL_DIRS_4) {
            m.set(eyePos.getX() + d[0], eyePos.getY(), eyePos.getZ() + d[1]);
            if (level.isLoaded(m) && (level.getFluidState(m).is(FluidTags.WATER)
                    || level.getBlockState(m).is(Blocks.BUBBLE_COLUMN))) {
                horizWater++;
            }
        }

        int depth = 0;
        int topWaterY = eyePos.getY();
        boolean sawWaterExit = false;
        if (eyeSubmerged && horizWater >= 2) {
            for (int dy = 0; dy <= MAX_OCEAN_SCAN; dy++) {
                m.set(eyePos.getX(), eyePos.getY() + dy, eyePos.getZ());
                if (!level.isLoaded(m)) break;
                FluidState fs = level.getFluidState(m);
                BlockState bs = level.getBlockState(m);
                if (fs.is(FluidTags.WATER) || bs.is(Blocks.BUBBLE_COLUMN)) {
                    depth++;
                    topWaterY = m.getY();
                } else {
                    sawWaterExit = true;
                    break;
                }
            }
        }
        data.waterDepth = depth;

        BiomeClimate cClim = extra.centerClimate;
        boolean allowAquifer = hasSky && (cClim == null || (!cClim.specialCave() && !cClim.hotSprings()));
        boolean aquifer = false;
        if (allowAquifer && data.cachedSkyLight <= 1) {
            if (sawWaterExit) {
                int[][] cross = {{0, 0}, {2, 0}, {-2, 0}};
                int roofCols = 0;
                for (int[] off : cross) {
                    int naturalRoof = 0;
                    for (int dy = 1; dy <= MAX_AQUIFER_ROOF_SCAN; dy++) {
                        m.set(eyePos.getX() + off[0], topWaterY + dy, eyePos.getZ() + off[1]);
                        if (!level.isLoaded(m)) break;
                        BlockState s = level.getBlockState(m);
                        if (isNaturalRockOrSoil(s) && !s.is(BlockTags.ICE) && !s.is(BlockTags.SNOW)
                                && !s.is(Blocks.PACKED_ICE) && !s.is(Blocks.BLUE_ICE)) {
                            naturalRoof++;
                            if (naturalRoof >= 3) {
                                roofCols++;
                                break;
                            }
                        }
                    }
                }
                aquifer = roofCols >= 2;
            } else if (depth >= MAX_OCEAN_SCAN && data.cachedSurfaceYDiff > MAX_OCEAN_SCAN + 4) {
                aquifer = true;
            }
        }
        data.aquiferWater = aquifer;

        double vent = 0.0;
        double soulJet = 0.0;
        int calmPlants = 0;
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                for (int dy = -4; dy <= 1; dy++) {
                    m.set(pos.getX() + dx, pos.getY() + dy, pos.getZ() + dz);
                    if (!level.isLoaded(m)) continue;
                    BlockState s = level.getBlockState(m);
                    double d = Math.sqrt(dx * dx + dy * dy + dz * dz);
                    boolean inPlume = Math.abs(dx) <= 1 && Math.abs(dz) <= 1 && dy <= 0;

                    if (inPlume && s.is(Blocks.MAGMA_BLOCK)) {
                        vent = Math.max(vent, Mth.clamp(1.0 - d / 4.2, 0.25, 1.0));
                    } else if (inPlume && s.is(Blocks.BUBBLE_COLUMN) && s.hasProperty(BubbleColumnBlock.DRAG_DOWN)) {
                        if (s.getValue(BubbleColumnBlock.DRAG_DOWN)) {
                            vent = Math.max(vent, Mth.clamp(0.90 - d * 0.14, 0.35, 0.90));
                        } else {
                            soulJet = Math.max(soulJet, Mth.clamp(0.90 - d * 0.14, 0.30, 0.90));
                        }
                    } else if (dy >= -1 && dy <= 1 && (s.is(Blocks.KELP) || s.is(Blocks.KELP_PLANT)
                            || s.is(Blocks.SEAGRASS) || s.is(Blocks.TALL_SEAGRASS) || s.is(BlockTags.CORALS))) {
                        calmPlants++;
                    }
                }
            }
        }
        data.hydroVentProx = vent;
        extra.soulBubbleProx = soulJet;
        extra.reefCalmFactor = Mth.clamp(calmPlants / 10.0, 0.0, 1.0);
    }

    // ==================== BLOCK HELPERS ====================

    private static boolean isIgnoreOverhead(BlockState s) {
        return s.isAir() || s.is(BlockTags.FLOWERS) || s.is(BlockTags.SAPLINGS)
                || s.is(BlockTags.REPLACEABLE) || s.is(BlockTags.CANDLES)
                || s.is(Blocks.SNOW) || s.is(Blocks.TORCH) || s.is(Blocks.WALL_TORCH)
                || s.is(Blocks.SOUL_TORCH) || s.is(Blocks.SOUL_WALL_TORCH)
                || s.is(Blocks.LANTERN) || s.is(Blocks.SOUL_LANTERN) || s.is(Blocks.CHAIN)
                || s.is(Blocks.GLOW_LICHEN) || s.is(Blocks.VINE) || s.is(Blocks.COBWEB)
                || s.is(BlockTags.ALL_SIGNS) || s.is(BlockTags.BANNERS);
    }

    private static boolean isTintedGlass(BlockState s) {
        return s.is(Blocks.TINTED_GLASS);
    }

    private static boolean isGlassBlock(BlockState s) {
        if (s.is(C_GLASS_BLOCKS) || s.is(C_GLASS_PANES) || s.is(BlockTags.IMPERMEABLE)) return true;
        String desc = s.getBlock().getDescriptionId().toLowerCase(Locale.ROOT);
        return desc.endsWith(".glass") || desc.contains("glass_pane")
                || desc.contains("stained_glass") || desc.contains("tinted_glass")
                || desc.contains("window");
    }

    private static boolean isCopperGrate(BlockState s) {
        return BuiltInRegistries.BLOCK.getKey(s.getBlock()).getPath().contains("copper_grate");
    }

    private static boolean isDoubleSlab(BlockState s) {
        return s.getBlock() instanceof SlabBlock
                && s.hasProperty(SlabBlock.TYPE)
                && s.getValue(SlabBlock.TYPE) == SlabType.DOUBLE;
    }

    private static boolean isPartialSolid(BlockState s) {
        if (isDoubleSlab(s)) return false;
        return s.getBlock() instanceof SlabBlock || s.getBlock() instanceof StairBlock;
    }

    private static boolean isDoorOpen(BlockState s) {
        return s.is(BlockTags.DOORS)
                && s.hasProperty(BlockStateProperties.OPEN)
                && s.getValue(BlockStateProperties.OPEN);
    }

    private static boolean isTrapdoorOpen(BlockState s) {
        return s.is(BlockTags.TRAPDOORS)
                && s.hasProperty(BlockStateProperties.OPEN)
                && s.getValue(BlockStateProperties.OPEN);
    }

    private static boolean isFenceGateOpen(BlockState s) {
        return s.is(BlockTags.FENCE_GATES)
                && s.hasProperty(BlockStateProperties.OPEN)
                && s.getValue(BlockStateProperties.OPEN);
    }

    private static boolean isOpenThreshold(BlockState s) {
        return isDoorOpen(s) || isTrapdoorOpen(s) || isFenceGateOpen(s);
    }

    private static boolean isPermeableGrille(BlockState s) {
        return s.is(BlockTags.FENCES) || s.is(Blocks.IRON_BARS) || isCopperGrate(s);
    }

    private static boolean isVentBlock(BlockState s) {
        return isPermeableGrille(s) || isOpenThreshold(s);
    }

    private static boolean isSolidWallBlock(BlockState s) {
        if (s.isAir() || s.is(BlockTags.LEAVES) || s.is(Blocks.SCAFFOLDING)) return false;
        if (isVentBlock(s)) return false;
        if (s.is(BlockTags.DOORS) || s.is(BlockTags.TRAPDOORS) || s.is(BlockTags.FENCE_GATES)) return true;
        return s.blocksMotion() || isGlassBlock(s);
    }

    private static boolean isVolumeOnlyInteriorProp(BlockState s) {
        Block b = s.getBlock();
        if (s.is(BlockTags.BEDS) || s.is(BlockTags.ANVIL) || s.is(BlockTags.SHULKER_BOXES)
                || s.is(BlockTags.CAULDRONS)) return true;
        if (b instanceof AbstractFurnaceBlock) return true;
        return b == Blocks.CHEST || b == Blocks.TRAPPED_CHEST || b == Blocks.ENDER_CHEST
                || b == Blocks.BARREL || b == Blocks.CRAFTING_TABLE || b == Blocks.SMITHING_TABLE
                || b == Blocks.FLETCHING_TABLE || b == Blocks.CARTOGRAPHY_TABLE || b == Blocks.LOOM
                || b == Blocks.STONECUTTER || b == Blocks.GRINDSTONE || b == Blocks.ENCHANTING_TABLE
                || b == Blocks.LECTERN || b == Blocks.BREWING_STAND || b == Blocks.CAKE
                || b == Blocks.COMPOSTER || b == Blocks.BELL || b == Blocks.JUKEBOX
                || b == Blocks.NOTE_BLOCK || b == Blocks.BEACON;
    }

    private static boolean isBfsPassable(BlockState s) {
        if (s.isAir() || isIgnoreOverhead(s) || s.is(Blocks.SCAFFOLDING)) return true;
        if (isOpenThreshold(s)) return true;
        if (isDoubleSlab(s) || isGlassBlock(s)) return false;
        return !s.blocksMotion() && s.getFluidState().isEmpty();
    }

    private static boolean isCraftedBlock(BlockState s) {
        if (s.is(BlockTags.PLANKS) || s.is(BlockTags.LOGS) || s.is(BlockTags.WOODEN_SLABS)
                || s.is(BlockTags.WOODEN_STAIRS) || s.is(BlockTags.DOORS) || s.is(BlockTags.TRAPDOORS)
                || s.is(BlockTags.WOOL) || s.is(BlockTags.TERRACOTTA) || s.is(BlockTags.STONE_BRICKS)
                || isGlassBlock(s) || isCopperGrate(s)) {
            return true;
        }
        Block b = s.getBlock();
        if (b == Blocks.COBBLESTONE || b == Blocks.MOSSY_COBBLESTONE || b == Blocks.BRICKS
                || b == Blocks.COBBLED_DEEPSLATE || b == Blocks.SMOOTH_STONE || b == Blocks.CHISELED_STONE_BRICKS
                || b == Blocks.MUD_BRICKS || b == Blocks.CUT_SANDSTONE || b == Blocks.CRAFTING_TABLE
                || b instanceof AbstractFurnaceBlock
                || b == Blocks.CHEST || b == Blocks.BARREL || b == Blocks.BOOKSHELF
                || b == Blocks.PRISMARINE || b == Blocks.PRISMARINE_BRICKS || b == Blocks.DARK_PRISMARINE) {
            return true;
        }
        String d = b.getDescriptionId().toLowerCase(Locale.ROOT);
        return d.contains("brick") || d.contains("plank") || d.contains("concrete")
                || d.contains("polished") || d.contains("tile") || d.contains("shingle")
                || d.contains("thatch") || d.contains("adobe");
    }

    public static boolean isNaturalRockOrSoil(BlockState s) {
        if (isCraftedBlock(s)) return false;
        if (s.is(BlockTags.BASE_STONE_OVERWORLD) || s.is(BlockTags.BASE_STONE_NETHER)
                || s.is(BlockTags.DIRT) || s.is(BlockTags.SAND) || s.is(BlockTags.SNOW)
                || s.is(BlockTags.ICE) || s.is(C_ORES)) return true;
        Block b = s.getBlock();
        return b == Blocks.GRAVEL || b == Blocks.CLAY || b == Blocks.CALCITE || b == Blocks.DRIPSTONE_BLOCK
                || b == Blocks.POINTED_DRIPSTONE || b == Blocks.TUFF || b == Blocks.BASALT
                || b == Blocks.SMOOTH_BASALT || b == Blocks.BLACKSTONE || b == Blocks.NETHERRACK
                || b == Blocks.SOUL_SAND || b == Blocks.SOUL_SOIL || b == Blocks.END_STONE
                || b == Blocks.PACKED_ICE || b == Blocks.BLUE_ICE || b == Blocks.SNOW_BLOCK
                || b == Blocks.MUD || b == Blocks.PACKED_MUD || b == Blocks.MOSS_BLOCK
                || b == Blocks.SCULK || b == Blocks.MYCELIUM || b == Blocks.PODZOL
                || b == Blocks.COARSE_DIRT || b == Blocks.ROOTED_DIRT || b == Blocks.RED_SAND
                || b == Blocks.SANDSTONE || b == Blocks.RED_SANDSTONE || b == Blocks.TERRACOTTA
                || b == Blocks.AMETHYST_BLOCK || b == Blocks.BUDDING_AMETHYST;
    }

    private static boolean isHighInsulationWall(BlockState s) {
        if (s.is(BlockTags.WOOL) || s.is(BlockTags.WOOL_CARPETS) || s.is(BlockTags.PLANKS)
                || s.is(BlockTags.LOGS) || s.is(BlockTags.WOODEN_SLABS) || s.is(Blocks.HAY_BLOCK)
                || s.is(Blocks.MOSS_BLOCK) || s.is(Blocks.BOOKSHELF) || s.is(Blocks.SNOW_BLOCK)) {
            return true;
        }
        return TemperatureCompat.isAlexsMobsLoaded()
                && BuiltInRegistries.BLOCK.getKey(s.getBlock()).getPath().contains("bison_fur");
    }

    private static boolean isThermalMassWall(BlockState s) {
        Block b = s.getBlock();
        return s.is(BlockTags.BASE_STONE_OVERWORLD) || s.is(BlockTags.STONE_BRICKS)
                || s.is(BlockTags.TERRACOTTA) || b == Blocks.COBBLESTONE || b == Blocks.DEEPSLATE
                || b == Blocks.BRICKS || b == Blocks.MUD_BRICKS || b == Blocks.PACKED_MUD
                || b == Blocks.SANDSTONE || b == Blocks.RED_SANDSTONE || b == Blocks.CUT_SANDSTONE
                || b == Blocks.OBSIDIAN || b == Blocks.BLACKSTONE;
    }

    private static boolean isMetalWall(BlockState s) {
        Block b = s.getBlock();
        if (b == Blocks.IRON_BLOCK || b == Blocks.RAW_IRON_BLOCK || b == Blocks.GOLD_BLOCK
                || b == Blocks.RAW_GOLD_BLOCK || b == Blocks.NETHERITE_BLOCK) return true;
        return isSolidCopperBlock(b);
    }

    private static boolean isColdBleedWall(BlockState s) {
        Block b = s.getBlock();
        return b == Blocks.ICE || b == Blocks.PACKED_ICE || b == Blocks.BLUE_ICE
                || b == Blocks.FROSTED_ICE || b == Blocks.POWDER_SNOW;
    }

    // ==================== SOLAR SHADOW RAY ====================

    private static void updateSunShadowRay(ServerLevel level, BlockPos eyePos, boolean hasSky,
                                           PlayerTempData data, RoomExtra extra) {
        if (!hasSky || level.isRaining() || data.cachedHasRoof) {
            data.cachedSunShadow = false;
            extra.sunShadowStrength = 0.0;
            return;
        }
        long dayTick = Math.floorMod(level.getDayTime(), 24000L);
        if (dayTick < 150L || dayTick > 11850L || (dayTick >= 5350L && dayTick <= 6650L)) {
            data.cachedSunShadow = false;
            extra.sunShadowStrength = 0.0;
            return;
        }

        double sunElev = Mth.clamp(Math.sin((dayTick / 12000.0) * Math.PI), 0.14, 0.99);
        double slope = sunElev / Math.max(0.20, Math.sqrt(1.0 - sunElev * sunElev));
        int dxSign = dayTick < 6000L ? 1 : -1;
        int maxDist = Mth.clamp((int) Math.round(1.6 / Math.max(0.22, slope)), 2, 8);

        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        double shadowStr = 0.0;
        for (int step = 1; step <= maxDist; step++) {
            int dy = Math.max(1, Mth.floor(step * slope + 0.55));
            m.set(eyePos.getX() + dxSign * step, eyePos.getY() + dy, eyePos.getZ());
            if (!level.isLoaded(m)) break;
            BlockState s = level.getBlockState(m);
            if (s.isAir() || (isGlassBlock(s) && !isTintedGlass(s))) continue;
            if (s.is(BlockTags.LEAVES)) {
                shadowStr = Math.max(shadowStr, 0.65);
            } else if (isTintedGlass(s) || isSolidWallBlock(s)) {
                shadowStr = 1.0;
                break;
            }
        }
        data.cachedSunShadow = shadowStr >= 0.60;
        extra.sunShadowStrength = shadowStr;
    }

    // ==================== BFS ROOM SIMULATOR (SI WALL U-VALUE, C_ROOM, STACK H) ====================

    private static void updateRoomAndShelter(ServerLevel level, BlockPos pos, BlockPos eyePos,
                                             boolean inRealWater, boolean hasSky,
                                             PlayerTempData data, RoomExtra extra) {
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

        int roofHits = 0, leafHits = 0, glassRoofHits = 0, tintedRoofHits = 0;
        int roofVentHits = 0, roofPartialHits = 0, craftedOverhead = 0, naturalOverhead = 0, metalOverhead = 0;
        double roofAbsorbSum = 0.0;
        int ceilingSum = 0, ceilingCount = 0;

        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                int maxRoofDy = (dx == 0 || dz == 0) ? 14 : 10;
                for (int dy = 1; dy <= maxRoofDy; dy++) {
                    cursor.set(eyePos.getX() + dx, eyePos.getY() + dy, eyePos.getZ() + dz);
                    if (!level.isLoaded(cursor)) break;
                    BlockState s = level.getBlockState(cursor);
                    if (isIgnoreOverhead(s) || s.is(Blocks.WATER)) continue;
                    if (s.is(BlockTags.LEAVES)) {
                        leafHits++;
                        break;
                    }
                    if (isPermeableGrille(s) || isOpenThreshold(s)) {
                        if (hasSky && level.canSeeSky(cursor.above())) roofVentHits++;
                        break;
                    }
                    if (isSolidWallBlock(s)) {
                        roofHits++;
                        ceilingSum += dy + 1;
                        ceilingCount++;
                        roofAbsorbSum += estimateRoofSolarAbsorptivity(s);
                        if (isTintedGlass(s)) tintedRoofHits++;
                        else if (isGlassBlock(s)) glassRoofHits++;
                        if (isPartialSolid(s)) roofPartialHits++;
                        if (isMetalWall(s)) metalOverhead++;
                        if (isCraftedBlock(s)) craftedOverhead++;
                        else if (isNaturalRockOrSoil(s)) naturalOverhead++;
                        break;
                    }
                }
            }
        }

        boolean tallUnderground = hasSky
                && !level.canSeeSky(eyePos)
                && data.cachedSkyLight <= 2
                && data.cachedSurfaceYDiff >= 6
                && leafHits < 2;

        data.cachedRoofHits = roofHits;
        data.cachedLeafHits = leafHits;
        data.cachedHasShade = leafHits >= 2;
        data.cachedHasRoof = roofHits >= 5 || tallUnderground;
        data.cachedGlassRoof = Mth.clamp(glassRoofHits / 5.0, 0.0, 1.0);
        data.cachedTintedGlassRoof = Mth.clamp(tintedRoofHits / 5.0, 0.0, 1.0);
        extra.roofSolarAbsorb = ceilingCount > 0 ? (roofAbsorbSum / ceilingCount) : 0.55;
        double estRoofHeight = ceilingCount > 0 ? (ceilingSum / (double) ceilingCount) : 3.0;

        if (inRealWater && !data.cachedHasRoof) {
            extra.resetRoomSets();
            extra.canyonWindFactor = 0.0;
            data.shelterKind = ShelterKind.OPEN;
            data.cachedEnclosedForPool = false;
            data.cachedRoomVolume = 64;
            data.cachedShelter = 0.0;
            data.cachedOpenSides = 1.0;
            data.cachedOpenDoor = false;
            data.cachedHasDoorOrGlass = false;
            data.cachedVentilation = 1.0;
            data.cachedHighVentRatio = 0.0;
            data.cachedOpeningLeak = 0.0;
            data.cachedGlassWallRatio = 0.0;
            data.cachedInsulationFactor = 0.55;
            data.cachedThermalMass = 0.0;
            data.cachedColdWallBleed = 0.0;
            data.cachedWindbreakFactor = 0.0;
            return;
        }

        int windDirIdx = (int) Math.floorMod(level.getDayTime() / 12000L, 4L);
        data.cachedWindDirIdx = windDirIdx;
        double windbreak = 0.0;
        boolean[] blockedDir = new boolean[4];

        if (!inRealWater) {
            for (int i = 0; i < WALL_DIRS_4.length; i++) {
                int[] d = WALL_DIRS_4[i];
                for (int dist = 1; dist <= 2; dist++) {
                    cursor.set(pos.getX() + d[0] * dist, pos.getY(), pos.getZ() + d[1] * dist);
                    if (!level.isLoaded(cursor)) break;
                    BlockState lo = level.getBlockState(cursor);
                    cursor.set(pos.getX() + d[0] * dist, pos.getY() + 1, pos.getZ() + d[1] * dist);
                    BlockState hi = level.isLoaded(cursor) ? level.getBlockState(cursor) : Blocks.AIR.defaultBlockState();
                    if (isSolidWallBlock(lo) && isSolidWallBlock(hi)) {
                        blockedDir[i] = true;
                        windbreak += (i == windDirIdx) ? 0.58 : 0.12;
                        break;
                    }
                }
            }
        }
        data.cachedWindbreakFactor = Mth.clamp(windbreak, 0.0, 0.78);

        int oppWindIdx = (windDirIdx % 2 == 0) ? (windDirIdx + 1) : (windDirIdx - 1);
        int perpA = windDirIdx < 2 ? 2 : 0;
        int perpB = perpA + 1;
        extra.canyonWindFactor = (!inRealWater && blockedDir[perpA] && blockedDir[perpB]
                && !blockedDir[windDirIdx] && !blockedDir[oppWindIdx]) ? 0.34 : 0.0;

        int wallHits = 0;
        for (int[] dir : WALL_DIRS_8) {
            int dx = dir[0], dz = dir[1], maxDist = dir[2];
            for (int dist = 1; dist <= maxDist; dist++) {
                cursor.set(eyePos.getX() + dx * dist, eyePos.getY(), eyePos.getZ() + dz * dist);
                if (!level.isLoaded(cursor)) break;
                if (isSolidWallBlock(level.getBlockState(cursor))) {
                    wallHits++;
                    break;
                }
            }
        }
        data.cachedOpenSides = 1.0 - (wallHits / 8.0) * 0.85;

        if (!data.cachedHasRoof) {
            extra.resetRoomSets();
            data.shelterKind = leafHits >= 3 ? ShelterKind.TREE_SHADE
                    : (roofHits >= 2 ? ShelterKind.OVERHANG : ShelterKind.OPEN);
            data.cachedEnclosedForPool = false;
            data.cachedRoomVolume = 64;
            data.cachedShelter = data.shelterKind == ShelterKind.OVERHANG ? 0.34
                    : (data.shelterKind == ShelterKind.TREE_SHADE ? 0.14 : 0.0);
            data.cachedOpenDoor = false;
            data.cachedHasDoorOrGlass = false;
            data.cachedVentilation = 1.0;
            data.cachedHighVentRatio = 0.0;
            data.cachedOpeningLeak = 0.0;
            data.cachedGlassWallRatio = 0.0;
            data.cachedInsulationFactor = 0.50;
            data.cachedThermalMass = 0.0;
            data.cachedColdWallBleed = 0.0;
            return;
        }

        LongOpenHashSet visited = new LongOpenHashSet(MAX_BFS_AIR + 64);
        LongOpenHashSet roomAir = new LongOpenHashSet(MAX_BFS_AIR + 16);
        LongOpenHashSet roomBorders = new LongOpenHashSet(256);
        LongArrayFIFOQueue queue = new LongArrayFIFOQueue(160);

        long startKey = BlockPos.asLong(eyePos.getX(), eyePos.getY(), eyePos.getZ());
        visited.add(startKey);
        roomAir.add(startKey);
        queue.enqueue(startKey);

        int volume = 0, skyLeaks = 0, lowVents = 0, highVents = 0, ventMask = 0, wallFaces = 0;
        int craftedWalls = craftedOverhead, naturalWalls = naturalOverhead;
        int insulWalls = 0, massWalls = 0, metalWalls = metalOverhead;
        int glassWalls = glassRoofHits + tintedRoofHits, coldWalls = 0, partialWalls = roofPartialHits;
        int minY = eyePos.getY(), maxY = eyePos.getY();
        double uaSum = 0.0, heatCapSum = 0.0;
        boolean sawOpenDoor = false, sawDoorOrGlass = (glassRoofHits + tintedRoofHits) > 0, hitCap = false;
        int escapeMask = 0, fenceEscapeMask = 0;
        double bleedWarm = 0.0, bleedCold = 0.0, bleedSoul = 0.0;
        double roomSourceW = 0.0;
        int originX = eyePos.getX(), originY = eyePos.getY(), originZ = eyePos.getZ();
        BlockPos.MutableBlockPos beyond = new BlockPos.MutableBlockPos();

        while (!queue.isEmpty()) {
            long curr = queue.dequeueLong();
            int cx = BlockPos.getX(curr);
            int cy = BlockPos.getY(curr);
            int cz = BlockPos.getZ(curr);
            volume++;
            minY = Math.min(minY, cy);
            maxY = Math.max(maxY, cy);

            if (volume >= MAX_BFS_AIR) {
                hitCap = true;
                break;
            }

            for (Direction dir : BFS_DIRS) {
                int nx = cx + dir.getStepX();
                int ny = cy + dir.getStepY();
                int nz = cz + dir.getStepZ();

                if (Math.abs(nx - originX) > 10 || Math.abs(nz - originZ) > 10 || Math.abs(ny - originY) > 8) {
                    hitCap = true;
                    cursor.set(nx, ny, nz);
                    if (level.isLoaded(cursor) && (!hasSky || level.canSeeSky(cursor))) {
                        escapeMask |= horizBit(nx - originX, nz - originZ);
                    }
                    continue;
                }

                long nKey = BlockPos.asLong(nx, ny, nz);
                if (visited.contains(nKey)) continue;

                cursor.set(nx, ny, nz);
                if (!level.isLoaded(cursor)) {
                    visited.add(nKey);
                    continue;
                }

                BlockState ns = level.getBlockState(cursor);
                if (isLitHeatBlock(ns)) {
                    byte hk = classifyBlock(ns.getBlock(), ns);
                    roomSourceW += (hk == BK_LAVA || hk == BK_LAVA_CAULDRON) ? 130.0 : (hk == BK_CAMPFIRE ? 1400.0 : 600.0);
                }
                // A one-wide gap in a built wall counts as a doorway, so small rooms stay separate
                if (isDoorway(level, cursor, dir)) {
                    visited.add(nKey);
                    roomBorders.add(nKey);
                    if (ny > originY) highVents++;
                    else lowVents++;
                    ventMask |= horizBit(nx - originX, nz - originZ);
                    continue;
                }
                if (ns.is(Blocks.WATER) && ny >= originY - 2 && ny <= originY + 1) {
                    visited.add(nKey);
                    roomAir.add(nKey);
                    queue.enqueue(nKey);
                    continue;
                }

                if (isPermeableGrille(ns)) {
                    visited.add(nKey);
                    roomBorders.add(nKey);
                    beyond.set(nx + dir.getStepX(), ny + dir.getStepY(), nz + dir.getStepZ());
                    boolean connectsOutside = false;
                    if (level.isLoaded(beyond)) {
                        BlockState bs = level.getBlockState(beyond);
                        boolean skyBeyond = hasSky && (level.canSeeSky(beyond) || level.getBrightness(LightLayer.SKY, beyond) >= 13);
                        boolean passBeyond = isBfsPassable(bs);
                        if (skyBeyond && passBeyond) connectsOutside = true;
                        else if (!hasSky && passBeyond && !roomAir.contains(BlockPos.asLong(beyond.getX(), beyond.getY(), beyond.getZ()))) {
                            connectsOutside = true;
                        }
                    }
                    if (connectsOutside) {
                        if (ny > originY) highVents++;
                        else lowVents++;
                        ventMask |= horizBit(nx - originX, nz - originZ);
                        if (dir.getAxis().isHorizontal()) fenceEscapeMask |= horizBit(nx - originX, nz - originZ);
                        if (hasSky && level.canSeeSky(beyond)) {
                            skyLeaks++;
                            escapeMask |= horizBit(nx - originX, nz - originZ);
                        }
                    }
                    continue;
                }

                if (isOpenThreshold(ns)) {
                    visited.add(nKey);
                    roomBorders.add(nKey);
                    if (isDoorOpen(ns)) {
                        sawOpenDoor = true;
                        sawDoorOrGlass = true;
                    }
                    if (ny > originY) highVents++;
                    else lowVents++;
                    ventMask |= horizBit(nx - originX, nz - originZ);
                    if (hasSky && level.canSeeSky(cursor)) {
                        skyLeaks++;
                        escapeMask |= horizBit(nx - originX, nz - originZ);
                    }
                    if (dir.getAxis().isHorizontal()) {
                        for (int step = 1; step <= 3; step++) {
                            beyond.set(nx + dir.getStepX() * step, ny, nz + dir.getStepZ() * step);
                            if (!level.isLoaded(beyond)) break;
                            BlockState bs = level.getBlockState(beyond);
                            if (bs.isAir()) continue;
                            byte mbk = classifyBlock(bs.getBlock(), bs);
                            if (isSoulBlockSafe(bs.getBlock(), mbk)) {
                                if (mbk != BK_SOUL_CAMPFIRE || isLitCampfire(bs)) bleedSoul = Math.max(bleedSoul, 2.2 / step);
                            } else if (isLitHeatBlock(bs)) {
                                double str = (mbk == BK_LAVA || mbk == BK_LAVA_CAULDRON) ? 4.2 : (mbk == BK_CAMPFIRE ? 3.2 : 2.2);
                                bleedWarm = Math.max(bleedWarm, str / step);
                            } else if (mbk == BK_BLUE_ICE || mbk == BK_PACKED_ICE || mbk == BK_ICE_CRATE) {
                                bleedCold = Math.max(bleedCold, 2.8 / step);
                            } else if (bs.blocksMotion()) {
                                break;
                            }
                        }
                    }
                    continue;
                }

                if (isVolumeOnlyInteriorProp(ns)) {
                    visited.add(nKey);
                    roomBorders.add(nKey);
                    volume++;
                    continue;
                }

                if (isBfsPassable(ns)) {
                    visited.add(nKey);
                    if (dir == Direction.UP && hasSky && level.canSeeSky(cursor)) {
                        skyLeaks++;
                        highVents++;
                    } else {
                        roomAir.add(nKey);
                        queue.enqueue(nKey);
                    }
                } else {
                    visited.add(nKey);
                    roomBorders.add(nKey);
                    wallFaces++;
                    uaSum += estimateBlockUValue(ns);
                    heatCapSum += estimateBlockHeatCap(ns);
                    if (ns.is(BlockTags.DOORS) || ns.is(BlockTags.TRAPDOORS) || isGlassBlock(ns)) sawDoorOrGlass = true;
                    if (isGlassBlock(ns)) glassWalls++;
                    if (isPartialSolid(ns)) partialWalls++;
                    if (isCraftedBlock(ns)) craftedWalls++;
                    else if (isNaturalRockOrSoil(ns)) naturalWalls++;
                    if (isHighInsulationWall(ns)) insulWalls++;
                    if (isThermalMassWall(ns)) massWalls++;
                    if (isMetalWall(ns)) metalWalls++;
                    if (isColdBleedWall(ns)) coldWalls++;
                }
            }
        }

        extra.roomSourceWatts = Math.min(4500.0, roomSourceW);
        int escapeSides = Integer.bitCount(escapeMask);
        int fenceEscapeSides = Integer.bitCount(fenceEscapeMask);
        extra.openEscapeSides = escapeSides;
        extra.openFenceEscapeSides = fenceEscapeSides;
        extra.doorBleedWarm = Math.min(3.5, bleedWarm * 0.35);
        extra.doorBleedCold = Math.min(2.6, bleedCold * 0.38);
        extra.doorBleedSoul = Math.min(2.4, bleedSoul * 0.38);

        data.cachedRoomVolume = Math.max(4, volume);
        data.cachedOpenDoor = sawOpenDoor;
        data.cachedHasDoorOrGlass = sawDoorOrGlass;

        int totalVents = lowVents + highVents + roofVentHits;
        double safeFaces = Math.max(1.0, wallFaces);
        double totalMat = craftedWalls + naturalWalls;
        double naturalRatio = totalMat == 0 ? 0.0 : naturalWalls / totalMat;
        double craftedRatio = totalMat == 0 ? 0.0 : craftedWalls / totalMat;
        extra.lastNaturalRatio = naturalRatio;
        extra.lastCraftedRatio = craftedRatio;
        extra.lastHitCap = hitCap;
        extra.lastSawDoorOrGlass = sawDoorOrGlass;

        boolean isNaturalCave = naturalRatio >= 0.78 && craftedRatio <= 0.15 && !sawDoorOrGlass;
        ShelterKind kind;
        if (tallUnderground && isNaturalCave) kind = ShelterKind.CAVE;
        else if (fenceEscapeSides >= 3 || (hitCap && escapeSides >= 2 && !isNaturalCave)) kind = ShelterKind.OVERHANG;
        else if (hitCap) kind = isNaturalCave ? ShelterKind.CAVE : ShelterKind.LARGE_HALL;
        else if (isNaturalCave && !data.cachedTorch && !data.cachedCandle) kind = ShelterKind.CAVE;
        else kind = ShelterKind.INDOORS;

        data.shelterKind = kind;
        data.cachedEnclosedForPool = (kind == ShelterKind.INDOORS || kind == ShelterKind.LARGE_HALL || kind == ShelterKind.CAVE);
        data.cachedGlassWallRatio = Mth.clamp(glassWalls / safeFaces, 0.0, 1.0);
        data.cachedThermalMass = Mth.clamp(massWalls / safeFaces, 0.0, 1.0);
        data.cachedColdWallBleed = Mth.clamp(coldWalls / safeFaces, 0.0, 1.0);
        extra.metalWallRatio = Mth.clamp(metalWalls / safeFaces, 0.0, 1.0);

        // SI room physical properties
        extra.roomHeightM = Mth.clamp(Math.max(estRoofHeight, (maxY - minY + 1)), 2.0, 14.0);
        extra.roomWallUA = Math.max(8.0, uaSum + partialWalls * 1.4);
        extra.roomThermalCapJ = Math.max(12000.0, heatCapSum + volume * 1200.0);
        extra.ventAreaM2 = Math.max(0.0, lowVents * 0.45 + (highVents + roofVentHits) * 0.55 + skyLeaks * 0.65);
        extra.highVentFrac = totalVents == 0 ? 0.0 : Mth.clamp((highVents + roofVentHits + skyLeaks) / (double) Math.max(1, totalVents), 0.0, 1.0);

        double insulRaw = 0.52 + (insulWalls / safeFaces) * 0.44 + (massWalls / safeFaces) * 0.18
                - data.cachedGlassWallRatio * 0.28 - extra.metalWallRatio * 0.26 - data.cachedColdWallBleed * 0.22;
        data.cachedInsulationFactor = Mth.clamp(insulRaw, 0.22, 1.05);

        boolean crossVent = ((ventMask & 0b0011) == 0b0011) || ((ventMask & 0b1100) == 0b1100);
        extra.crossVentMult = crossVent ? 1.42 : 1.0;

        double leakBase = (skyLeaks * 0.11) + (lowVents * 0.08) + (highVents * 0.09)
                + (partialWalls * 0.020) + (hitCap && kind != ShelterKind.CAVE ? 0.18 : 0.0)
                + (kind == ShelterKind.OVERHANG ? Math.max(escapeSides, fenceEscapeSides) * 0.12 : 0.0);
        data.cachedOpeningLeak = Mth.clamp(leakBase, 0.0, 1.0);

        double totalVentScore = totalVents == 0 ? 0.0
                : Math.min(1.0, (lowVents * 0.14) + ((highVents + roofVentHits) * 0.26) + (skyLeaks * 0.16));
        if (kind == ShelterKind.OVERHANG) totalVentScore = 1.0;
        data.cachedVentilation = Mth.clamp((totalVentScore * (crossVent ? 1.25 : 1.0))
                + (kind == ShelterKind.LARGE_HALL ? 0.35 : 0.0), 0.0, 1.0);
        data.cachedHighVentRatio = totalVents == 0 ? 0.0
                : Mth.clamp((highVents + roofVentHits) / (double) Math.max(1, totalVents), 0.0, 1.0);

        double shelterBase = switch (kind) {
            case INDOORS -> 0.88 - data.cachedOpeningLeak * 0.28 - data.cachedGlassWallRatio * 0.12 - extra.metalWallRatio * 0.08;
            case CAVE -> 0.84 - data.cachedOpeningLeak * 0.20;
            case LARGE_HALL -> 0.68 - data.cachedOpeningLeak * 0.20;
            case OVERHANG -> 0.34 - Math.max(0, Math.max(escapeSides, fenceEscapeSides) - 2) * 0.05;
            default -> 0.0;
        };
        data.cachedShelter = Mth.clamp(shelterBase, 0.22, 0.92);

        if (data.cachedEnclosedForPool) {
            extra.roomAirSet = roomAir;
            extra.roomBorderSet = roomBorders;
            extra.hasRoomMembership = true;
        } else {
            extra.roomAirSet = null;
            extra.roomBorderSet = null;
            extra.hasRoomMembership = false;
        }
    }

    private static void refineCaveClassification(PlayerTempData data, RoomExtra extra) {
        if (extra.lastHitCap) return;
        boolean isNaturalCave = extra.lastNaturalRatio >= 0.78 && extra.lastCraftedRatio <= 0.15 && !extra.lastSawDoorOrGlass;
        boolean hasPlacedLights = data.cachedTorch || data.cachedCandle || data.cachedCampfireProx > 0.1
                || data.cachedFurnace || data.cachedSmoker || data.cachedStoveProx > 0.1;
        if (isNaturalCave && !hasPlacedLights) data.shelterKind = ShelterKind.CAVE;
        else if (data.shelterKind == ShelterKind.CAVE && (!isNaturalCave || hasPlacedLights)) data.shelterKind = ShelterKind.INDOORS;
    }

    private static boolean isDoorway(ServerLevel level, BlockPos at, Direction dir) {
        BlockState here = level.getBlockState(at);
        // Real doors and grates keep their own open/closed handling
        if (!dir.getAxis().isHorizontal() || !isBfsPassable(here) || isOpenThreshold(here) || isPermeableGrille(here)) return false;
        Direction side = dir.getClockWise();
        int a = gapTo(level, at, side);
        int b = gapTo(level, at, side.getOpposite());
        if (a < 0 || b < 0 || a + b > 1) return false; // openings 1 or 2 blocks wide
        if (!isSolidWallBlock(level.getBlockState(at.above())) && !isSolidWallBlock(level.getBlockState(at.above(2)))) return false;
        BlockPos next = at.relative(dir);
        // Only a doorway if the space beyond is wider than the gap (so corridors are not cut)
        return isBfsPassable(level.getBlockState(next))
                && (isBfsPassable(level.getBlockState(next.relative(side, a + 1)))
                || isBfsPassable(level.getBlockState(next.relative(side.getOpposite(), b + 1))));
    }

    /** Open cells between this one and a built wall (0 or 1), or -1 if there is no wall that close. */
    private static int gapTo(ServerLevel level, BlockPos at, Direction side) {
        if (isBuiltWall(level, at.relative(side))) return 0;
        return isBfsPassable(level.getBlockState(at.relative(side))) && isBuiltWall(level, at.relative(side, 2)) ? 1 : -1;
    }

    private static boolean isBuiltWall(ServerLevel level, BlockPos at) {
        BlockState s = level.getBlockState(at);
        return isSolidWallBlock(s) && isCraftedBlock(s);
    }

    private static int horizBit(int dx, int dz) {
        if (Math.abs(dx) >= Math.abs(dz)) return dx >= 0 ? 0b0001 : 0b0010;
        return dz >= 0 ? 0b0100 : 0b1000;
    }

    // ==================== 3D DDA VOXEL RAYCAST OCCLUSION ====================

    private static void occlusionFactor(ServerLevel level, BlockPos pos, int bx, int by, int bz,
                                        double dist, OcclusionResult out) {
        if (!TemperatureConfig.COMMON.enableWallOcclusion.get() || dist <= 1.45) {
            out.factor = 1.0;
            out.hitGlass = false;
            out.hitSolidWall = false;
            return;
        }
        double torso = marchDdaRay(level, pos.getX() + 0.5, pos.getY() + 0.85, pos.getZ() + 0.5,
                bx + 0.5, by + 0.5, bz + 0.5, bx, by, bz, out, 14);
        boolean glassT = out.hitGlass, solidT = out.hitSolidWall;
        double eye = marchDdaRay(level, pos.getX() + 0.5, pos.getY() + 1.45, pos.getZ() + 0.5,
                bx + 0.5, by + 0.5, bz + 0.5, bx, by, bz, out, 14);
        out.factor = Math.max(torso, eye);
        out.hitGlass = (torso >= eye) ? glassT : out.hitGlass;
        out.hitSolidWall = (torso >= eye) ? solidT : out.hitSolidWall;
    }

    private static double marchDdaRay(ServerLevel level, double ox, double oy, double oz,
                                      double tx, double ty, double tz,
                                      int bx, int by, int bz, OcclusionResult out, int maxIters) {
        out.hitGlass = false;
        out.hitSolidWall = false;
        double rx = tx - ox, ry = ty - oy, rz = tz - oz;
        int x = Mth.floor(ox), y = Mth.floor(oy), z = Mth.floor(oz);
        int startX = x, startY = y, startZ = z;

        int stepX = rx > 0 ? 1 : (rx < 0 ? -1 : 0);
        int stepY = ry > 0 ? 1 : (ry < 0 ? -1 : 0);
        int stepZ = rz > 0 ? 1 : (rz < 0 ? -1 : 0);

        double tDeltaX = stepX != 0 ? Math.abs(1.0 / rx) : Double.POSITIVE_INFINITY;
        double tDeltaY = stepY != 0 ? Math.abs(1.0 / ry) : Double.POSITIVE_INFINITY;
        double tDeltaZ = stepZ != 0 ? Math.abs(1.0 / rz) : Double.POSITIVE_INFINITY;

        double tMaxX = stepX > 0 ? ((x + 1.0 - ox) * tDeltaX) : (stepX < 0 ? ((ox - x) * tDeltaX) : Double.POSITIVE_INFINITY);
        double tMaxY = stepY > 0 ? ((y + 1.0 - oy) * tDeltaY) : (stepY < 0 ? ((oy - y) * tDeltaY) : Double.POSITIVE_INFINITY);
        double tMaxZ = stepZ > 0 ? ((z + 1.0 - oz) * tDeltaZ) : (stepZ < 0 ? ((oz - z) * tDeltaZ) : Double.POSITIVE_INFINITY);

        double mult = 1.0;
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();

        for (int iter = 0; iter < maxIters; iter++) {
            if (tMaxX < tMaxY) {
                if (tMaxX < tMaxZ) { x += stepX; tMaxX += tDeltaX; }
                else { z += stepZ; tMaxZ += tDeltaZ; }
            } else {
                if (tMaxY < tMaxZ) { y += stepY; tMaxY += tDeltaY; }
                else { z += stepZ; tMaxZ += tDeltaZ; }
            }
            if (x == bx && y == by && z == bz) break;
            if (x == startX && z == startZ && (y == startY || y == startY - 1)) continue;

            m.set(x, y, z);
            if (!level.isLoaded(m)) break;
            BlockState s = level.getBlockState(m);
            if (s.isAir() || isVentBlock(s) || isIgnoreOverhead(s)) continue;

            if (isGlassBlock(s)) {
                mult *= 0.38;
                out.hitGlass = true;
            } else if (isPartialSolid(s)) {
                mult *= 0.45;
                out.hitSolidWall = true;
            } else if (s.getFluidState().is(FluidTags.WATER)) {
                mult *= 0.55;
            } else if (s.blocksMotion()) {
                mult *= 0.12;
                out.hitSolidWall = true;
            }
            if (mult <= 0.02) return 0.02;
        }
        return mult;
    }

    // ==================== CHIMNEYS & LIT HEAT ====================

    private static boolean isLitCampfire(BlockState s) {
        return s.getBlock() instanceof CampfireBlock
                && s.hasProperty(CampfireBlock.LIT) && s.getValue(CampfireBlock.LIT)
                && (!s.hasProperty(CampfireBlock.WATERLOGGED) || !s.getValue(CampfireBlock.WATERLOGGED));
    }

    private static boolean hasOpenChimneyFlue(ServerLevel level, BlockPos firePos) {
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos side = new BlockPos.MutableBlockPos();
        int curX = firePos.getX(), curZ = firePos.getZ();
        boolean offsetUsed = false;

        for (int dy = 1; dy <= 14; dy++) {
            m.set(curX, firePos.getY() + dy, curZ);
            if (!level.isLoaded(m)) return false;
            if (level.canSeeSky(m)) return true;

            BlockState s = level.getBlockState(m);
            if (s.isAir() || isVentBlock(s)) continue;

            if (dy >= 2) {
                int openSideExits = 0;
                for (int[] d : WALL_DIRS_4) {
                    side.set(curX + d[0], firePos.getY() + dy - 1, curZ + d[1]);
                    if (level.isLoaded(side)) {
                        BlockState ss = level.getBlockState(side);
                        if ((ss.isAir() || isVentBlock(ss)) && level.canSeeSky(side)) openSideExits++;
                    }
                }
                if (openSideExits >= 2 && (isPartialSolid(s) || s.is(BlockTags.TRAPDOORS) || s.is(BlockTags.CAMPFIRES))) {
                    return true;
                }
            }

            if (!offsetUsed) {
                boolean shifted = false;
                for (int[] d : WALL_DIRS_4) {
                    side.set(curX + d[0], firePos.getY() + dy, curZ + d[1]);
                    if (level.isLoaded(side)) {
                        BlockState ss = level.getBlockState(side);
                        if (ss.isAir() || isVentBlock(ss)) {
                            curX += d[0];
                            curZ += d[1];
                            offsetUsed = true;
                            shifted = true;
                            break;
                        }
                    }
                }
                if (shifted) continue;
            }
            return false;
        }
        return level.canSeeSky(new BlockPos(curX, firePos.getY() + 15, curZ));
    }

    private static String getBlazeBurnerLevel(BlockState s) {
        for (Property<?> p : s.getProperties()) {
            if (p.getName().equals("blaze")) return String.valueOf(s.getValue(p)).toLowerCase(Locale.ROOT);
        }
        return "none";
    }

    public static boolean isLitHeatBlock(BlockState s) {
        Block b = s.getBlock();
        byte bk = classifyBlock(b, s);
        if (isSoulBlockSafe(b, bk)) return false;
        if (isFurnaceLike(b, bk)) return s.hasProperty(BlockStateProperties.LIT) && s.getValue(BlockStateProperties.LIT);
        return switch (bk) {
            case BK_CAMPFIRE -> isLitCampfire(s);
            case BK_FIRE, BK_LAVA, BK_LAVA_CAULDRON, BK_MAGMA, BK_BURNT_HOT,
                 BK_HEATING_CASK, BK_HEAT_TAG, BK_EXTRA_HEAT -> true;
            case BK_BLAZE_BURNER -> {
                String lvl = getBlazeBurnerLevel(s);
                yield lvl.equals("kindled") || lvl.equals("seething") || lvl.equals("fading");
            }
            case BK_STOVE -> !s.hasProperty(BlockStateProperties.LIT) || s.getValue(BlockStateProperties.LIT);
            default -> false;
        };
    }

    // ==================== STEFAN-BOLTZMANN RADIANT & BURNER POWER SCAN ====================

    private static void updateNearbyBlocks(ServerLevel level, BlockPos pos, BlockPos eyePos,
                                           boolean ultraWarm, PlayerTempData data, RoomExtra extra) {
        double mildSum = 0.0, lampSum = 0.0, domesticSum = 0.0, strongSum = 0.0;
        double lavaSum = 0.0, lavaOccSum = 0.0, coldSum = 0.0, soulColdSum = 0.0;
        double sbWarmFlux = 0.0, sbColdFlux = 0.0, sbSoulFlux = 0.0, sbLavaOccFlux = 0.0;
        double watts = 0.0, mildWatts = 0.0, lampWatts = 0.0, smokeWatts = 0.0, realRoomWatts = 0.0;
        double campProx = 0.0, soulProx = 0.0, stoveProx = 0.0, lavaProx = 0.0, openFireProx = 0.0, magmaProx = 0.0;
        double bestLavaWeight = 0.0;
        boolean bestLavaBehindGlass = false, bestLavaBehindSolid = false;

        boolean sawFurn = false, sawBlast = false, sawSmok = false, sawBrew = false, sawCandle = false, sawTorch = false;
        boolean sawBlaze = false, sawSteam = false, sawHeatingCask = false, sawIceCrate = false, sawSkillet = false;
        boolean sawChimney = false, sawPortal = false, sawLitHeat = false, sawWetSponge = false;
        int saunaWaterBlocks = 0, saunaWaterCauldrons = 0, amethystCount = 0;

        OcclusionResult occRes = new OcclusionResult();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos below = new BlockPos.MutableBlockPos();
        boolean checkRoomMembership = extra.hasRoomMembership;

        for (int dx = -4; dx <= 4; dx++) {
            for (int dy = -5; dy <= 4; dy++) {
                for (int dz = -4; dz <= 4; dz++) {
                    double distSq = dx * dx + dy * dy + dz * dz;
                    if (distSq > (dy < -2 ? 41.0 : 25.0)) continue;

                    int bx = pos.getX() + dx;
                    int by = pos.getY() + dy;
                    int bz = pos.getZ() + dz;
                    cursor.set(bx, by, bz);
                    if (!level.isLoaded(cursor)) continue;
                    BlockState state = level.getBlockState(cursor);
                    if (state.isAir()) continue;
                    if (dy < -2 && !state.is(Blocks.LAVA)) continue; // deeper cells only look for lava

                    double dist = Math.sqrt(distSq);
                    Block b = state.getBlock();
                    boolean inSameRoom = !checkRoomMembership || extra.isInsideOrBorder(bx, by, bz);

                    if (inSameRoom && dist <= 4.5) {
                        if (state.is(Blocks.WATER)) saunaWaterBlocks++;
                        else if (state.is(Blocks.WATER_CAULDRON)
                                && state.hasProperty(LayeredCauldronBlock.LEVEL)
                                && state.getValue(LayeredCauldronBlock.LEVEL) >= 1) {
                            saunaWaterCauldrons++;
                        }
                    }

                    byte bk = classifyBlock(b, state);
                    if (bk == BK_INERT && !isFurnaceLike(b, bk)) continue;
                    if (bk == BK_AMETHYST) { amethystCount++; continue; }
                    if (bk == BK_WET_SPONGE) {
                        if (inSameRoom && dist <= 3.2) sawWetSponge = true;
                        continue;
                    }

                    occlusionFactor(level, pos, bx, by, bz, dist, occRes);
                    double occ = occRes.factor;
                    boolean hitGlass = occRes.hitGlass;
                    boolean hitSolid = occRes.hitSolidWall;

                    double dyHeat = eyePos.getY() - by;
                    double plume = dyHeat > 0 ? (1.0 + Math.min(0.75, dyHeat * 0.30)) : (dyHeat < -1 ? 0.80 : 1.0);
                    double falloff = (1.0 / (1.0 + dist * 0.58)) * occ;
                    double prox = Mth.clamp(1.0 - dist / (dy < -2 ? 6.4 : 4.6), 0.0, 1.0) * occ;
                    double wattOcc = inSameRoom ? occ : (occ * 0.15);

                    if (isSoulBlockSafe(b, bk)) {
                        if (bk == BK_SOUL_CAMPFIRE || bk == BK_CAMPFIRE) {
                            if (isLitCampfire(state)) {
                                soulColdSum += 7.5 * falloff;
                                sbSoulFlux += -stefanBoltzmannFlux(246.0, 0.55, dist, occ, 1.0);
                                soulProx = Math.max(soulProx, prox);
                            }
                        } else if (bk == BK_SOUL_FIRE || bk == BK_FIRE) {
                            soulColdSum += 6.5 * falloff;
                            sbSoulFlux += -stefanBoltzmannFlux(250.0, 0.45, dist, occ, 1.0);
                            soulProx = Math.max(soulProx, prox);
                        } else {
                            soulColdSum += 2.2 * falloff;
                            sbSoulFlux += -stefanBoltzmannFlux(262.0, 0.18, dist, occ, 1.0);
                            soulProx = Math.max(soulProx, prox * 0.55);
                        }
                        continue;
                    }

                    if (bk == BK_INERT && isFurnaceLike(b, bk)) {
                        if (state.hasProperty(BlockStateProperties.LIT) && state.getValue(BlockStateProperties.LIT)) {
                            domesticSum += 4.2 * falloff * plume;
                            sbWarmFlux += stefanBoltzmannFlux(680.0, 0.22, dist, occ, plume);
                            watts += 4.2 * wattOcc;
                            realRoomWatts += 650.0 * wattOcc;
                            smokeWatts += 4.2 * wattOcc;
                            sawFurn = true; sawLitHeat = true;
                            if (!sawChimney && hasOpenChimneyFlue(level, cursor)) sawChimney = true;
                        }
                        continue;
                    }

                    switch (bk) {
                        case BK_LAVA -> {
                            double flux = stefanBoltzmannFlux(1280.0, 0.55, dist, occ, plume);
                            if (hitSolid && !hitGlass) {
                                lavaOccSum += 10.0 * falloff;
                                sbLavaOccFlux += flux;
                            } else {
                                lavaSum += 15.5 * falloff * plume;
                                sbWarmFlux += flux;
                            }
                            watts += 14.0 * wattOcc;
                            realRoomWatts += 1800.0 * wattOcc;
                            smokeWatts += 12.0 * wattOcc;
                            double lp = Mth.clamp(prox * (dyHeat > 0 ? 1.25 : 1.0), 0.0, 1.0);
                            lavaProx = Math.max(lavaProx, lp);
                            if (lp > bestLavaWeight) {
                                bestLavaWeight = lp;
                                bestLavaBehindGlass = hitGlass;
                                bestLavaBehindSolid = hitSolid;
                            }
                            sawLitHeat = true;
                        }
                        case BK_LAVA_CAULDRON -> {
                            lavaOccSum += 4.5 * falloff;
                            sbLavaOccFlux += stefanBoltzmannFlux(820.0, 0.24, dist, occ, plume);
                            watts += 3.5 * wattOcc;
                            realRoomWatts += 420.0 * wattOcc;
                            smokeWatts += 1.5 * wattOcc;
                            double lp = prox * 0.45;
                            lavaProx = Math.max(lavaProx, lp);
                            if (lp > bestLavaWeight) {
                                bestLavaWeight = lp;
                                bestLavaBehindGlass = hitGlass;
                                bestLavaBehindSolid = true;
                            }
                            sawLitHeat = true;
                        }
                        case BK_RESPAWN_ANCHOR -> {
                            if (state.hasProperty(RespawnAnchorBlock.CHARGE) && state.getValue(RespawnAnchorBlock.CHARGE) > 0) {
                                lampSum += 1.6 * falloff;
                                lampWatts += 0.6 * wattOcc;
                            }
                        }
                        case BK_CAMPFIRE -> {
                            if (isLitCampfire(state)) {
                                strongSum += 8.2 * falloff * plume;
                                sbWarmFlux += stefanBoltzmannFlux(820.0, 0.28, dist, occ, plume);
                                watts += 6.0 * wattOcc;
                                realRoomWatts += 950.0 * wattOcc;
                                smokeWatts += 6.0 * wattOcc;
                                campProx = Math.max(campProx, prox);
                                sawLitHeat = true;
                                if (!sawChimney && hasOpenChimneyFlue(level, cursor)) sawChimney = true;
                            }
                        }
                        case BK_FIRE -> {
                            strongSum += 9.5 * falloff * plume;
                            sbWarmFlux += stefanBoltzmannFlux(940.0, 0.40, dist, occ, plume);
                            watts += 7.5 * wattOcc;
                            realRoomWatts += 1200.0 * wattOcc;
                            smokeWatts += 7.5 * wattOcc;
                            openFireProx = Math.max(openFireProx, prox);
                            sawLitHeat = true;
                        }
                        case BK_MAGMA -> {
                            strongSum += 5.2 * falloff * plume;
                            sbWarmFlux += stefanBoltzmannFlux(740.0, 0.24, dist, occ, plume);
                            watts += 3.8 * wattOcc;
                            realRoomWatts += 520.0 * wattOcc;
                            smokeWatts += 1.5 * wattOcc;
                            magmaProx = Math.max(magmaProx, prox);
                        }
                        case BK_BURNT_HOT, BK_HEAT_TAG, BK_EXTRA_HEAT -> {
                            strongSum += 8.2 * falloff * plume;
                            sbWarmFlux += stefanBoltzmannFlux(820.0, 0.28, dist, occ, plume);
                            watts += 6.0 * wattOcc;
                            realRoomWatts += 900.0 * wattOcc;
                            smokeWatts += 6.0 * wattOcc;
                            openFireProx = Math.max(openFireProx, prox * 0.80);
                            sawLitHeat = true;
                            if (!sawChimney && hasOpenChimneyFlue(level, cursor)) sawChimney = true;
                        }
                        case BK_BLAZE_BURNER -> {
                            String bl = getBlazeBurnerLevel(state);
                            if (bl.equals("seething")) {
                                strongSum += 12.0 * falloff * plume;
                                sbWarmFlux += stefanBoltzmannFlux(1020.0, 0.34, dist, occ, plume);
                                watts += 9.5 * wattOcc; realRoomWatts += 1400.0 * wattOcc; smokeWatts += 9.5 * wattOcc;
                                sawBlaze = true; sawLitHeat = true; stoveProx = Math.max(stoveProx, prox * 0.9);
                                if (!sawChimney && hasOpenChimneyFlue(level, cursor)) sawChimney = true;
                            } else if (bl.equals("kindled")) {
                                domesticSum += 7.5 * falloff * plume;
                                sbWarmFlux += stefanBoltzmannFlux(820.0, 0.25, dist, occ, plume);
                                watts += 6.0 * wattOcc; realRoomWatts += 900.0 * wattOcc; smokeWatts += 6.0 * wattOcc;
                                sawBlaze = true; sawLitHeat = true; stoveProx = Math.max(stoveProx, prox * 0.9);
                            } else if (bl.equals("fading")) {
                                domesticSum += 3.2 * falloff;
                                sbWarmFlux += stefanBoltzmannFlux(600.0, 0.18, dist, occ, 1.0);
                                watts += 2.4 * wattOcc; realRoomWatts += 350.0 * wattOcc; smokeWatts += 1.6 * wattOcc;
                                sawBlaze = true; sawLitHeat = true;
                            }
                        }
                        case BK_STEAM_ENGINE -> {
                            domesticSum += 3.0 * falloff * plume;
                            sbWarmFlux += stefanBoltzmannFlux(520.0, 0.22, dist, occ, plume);
                            watts += 3.0 * wattOcc; realRoomWatts += 420.0 * wattOcc; smokeWatts += 1.5 * wattOcc;
                            sawSteam = true; sawLitHeat = true;
                        }
                        case BK_HEATING_CASK -> {
                            domesticSum += 4.8 * falloff;
                            sbWarmFlux += stefanBoltzmannFlux(640.0, 0.24, dist, occ, 1.0);
                            watts += 4.5 * wattOcc; realRoomWatts += 600.0 * wattOcc; smokeWatts += 2.5 * wattOcc;
                            sawHeatingCask = true; sawLitHeat = true; stoveProx = Math.max(stoveProx, prox * 0.8);
                        }
                        case BK_COOKING_POT -> {
                            below.set(bx, by - 1, bz);
                            if (level.isLoaded(below) && isLitHeatBlock(level.getBlockState(below))) {
                                domesticSum += 3.0 * falloff;
                                sbWarmFlux += stefanBoltzmannFlux(520.0, 0.16, dist, occ, 1.0);
                                watts += 2.5 * wattOcc; realRoomWatts += 320.0 * wattOcc; smokeWatts += 1.0 * wattOcc;
                                stoveProx = Math.max(stoveProx, prox * 0.85); sawLitHeat = true;
                            }
                        }
                        case BK_SKILLET -> {
                            below.set(bx, by - 1, bz);
                            if (level.isLoaded(below) && isLitHeatBlock(level.getBlockState(below))) {
                                domesticSum += 2.6 * falloff;
                                sbWarmFlux += stefanBoltzmannFlux(500.0, 0.14, dist, occ, 1.0);
                                watts += 2.0 * wattOcc; realRoomWatts += 260.0 * wattOcc; smokeWatts += 0.8 * wattOcc;
                                sawSkillet = true; sawLitHeat = true;
                            }
                        }
                        case BK_STOVE -> {
                            if (!state.hasProperty(BlockStateProperties.LIT) || state.getValue(BlockStateProperties.LIT)) {
                                domesticSum += 4.8 * falloff * plume;
                                sbWarmFlux += stefanBoltzmannFlux(700.0, 0.24, dist, occ, plume);
                                watts += 4.8 * wattOcc; realRoomWatts += 750.0 * wattOcc; smokeWatts += 4.4 * wattOcc;
                                stoveProx = Math.max(stoveProx, prox * 0.9); sawLitHeat = true;
                                if (!sawChimney && hasOpenChimneyFlue(level, cursor)) sawChimney = true;
                            }
                        }
                        case BK_FURNACE -> {
                            if (state.hasProperty(BlockStateProperties.LIT) && state.getValue(BlockStateProperties.LIT)) {
                                double fBase = b == Blocks.BLAST_FURNACE ? 5.4 : (b == Blocks.SMOKER ? 4.2 : 4.0);
                                double fWatt = b == Blocks.BLAST_FURNACE ? 6.0 : 4.0;
                                double srcK = b == Blocks.BLAST_FURNACE ? 760.0 : 660.0;
                                domesticSum += fBase * falloff * plume;
                                sbWarmFlux += stefanBoltzmannFlux(srcK, 0.24, dist, occ, plume);
                                watts += fWatt * wattOcc; realRoomWatts += (fWatt * 155.0) * wattOcc; smokeWatts += fWatt * wattOcc;
                                if (b == Blocks.FURNACE) sawFurn = true;
                                if (b == Blocks.BLAST_FURNACE) sawBlast = true;
                                if (b == Blocks.SMOKER) sawSmok = true;
                                sawLitHeat = true;
                                if (!sawChimney && hasOpenChimneyFlue(level, cursor)) sawChimney = true;
                            }
                        }
                        case BK_BREWING -> {
                            boolean active = (state.hasProperty(BrewingStandBlock.HAS_BOTTLE[0]) && state.getValue(BrewingStandBlock.HAS_BOTTLE[0]))
                                    || (state.hasProperty(BrewingStandBlock.HAS_BOTTLE[1]) && state.getValue(BrewingStandBlock.HAS_BOTTLE[1]))
                                    || (state.hasProperty(BrewingStandBlock.HAS_BOTTLE[2]) && state.getValue(BrewingStandBlock.HAS_BOTTLE[2]));
                            if (active) {
                                mildSum += 1.6 * falloff;
                                sbWarmFlux += stefanBoltzmannFlux(460.0, 0.08, dist, occ, 1.0);
                                mildWatts += 0.40 * wattOcc; sawBrew = true;
                            }
                        }
                        case BK_CANDLE -> {
                            if (state.hasProperty(BlockStateProperties.LIT) && state.getValue(BlockStateProperties.LIT)) {
                                mildSum += 1.2 * falloff;
                                sbWarmFlux += stefanBoltzmannFlux(480.0, 0.025, dist, occ, 1.0);
                                mildWatts += 0.30 * wattOcc; sawCandle = true;
                            }
                        }
                        case BK_MILD_TORCH, BK_MILD_TAG, BK_EXTRA_MILD -> {
                            mildSum += 2.0 * falloff;
                            sbWarmFlux += stefanBoltzmannFlux(520.0, 0.035, dist, occ, 1.0);
                            mildWatts += 0.40 * wattOcc; sawTorch = true;
                        }
                        case BK_MILD_LAMP -> {
                            boolean lit = !state.hasProperty(BlockStateProperties.LIT) || state.getValue(BlockStateProperties.LIT);
                            if (lit) {
                                lampSum += 0.50 * falloff;
                                lampWatts += 0.15 * wattOcc;
                            }
                        }
                        case BK_NETHER_PORTAL -> {
                            if (ultraWarm) {
                                coldSum += 2.2 * falloff; watts -= 1.0 * wattOcc;
                            } else {
                                mildSum += 1.8 * falloff; mildWatts += 0.40 * wattOcc;
                            }
                            sawPortal = true;
                        }
                        case BK_SNOW_BLOCK -> { /* Packed snow insulates cleanly */ }
                        case BK_ICE -> {
                            coldSum += 3.0 * falloff;
                            sbColdFlux += -stefanBoltzmannFlux(268.0, 0.65, dist, occ, 1.0);
                            watts -= 1.8 * wattOcc; realRoomWatts -= 180.0 * wattOcc;
                        }
                        case BK_PACKED_ICE -> {
                            coldSum += 4.2 * falloff;
                            sbColdFlux += -stefanBoltzmannFlux(258.0, 0.65, dist, occ, 1.0);
                            watts -= 2.6 * wattOcc; realRoomWatts -= 260.0 * wattOcc;
                        }
                        case BK_BLUE_ICE -> {
                            coldSum += 5.6 * falloff;
                            sbColdFlux += -stefanBoltzmannFlux(248.0, 0.70, dist, occ, 1.0);
                            watts -= 3.8 * wattOcc; realRoomWatts -= 380.0 * wattOcc;
                        }
                        case BK_POWDER_SNOW, BK_POWDER_SNOW_CAULDRON -> {
                            coldSum += 4.5 * falloff;
                            sbColdFlux += -stefanBoltzmannFlux(256.0, 0.55, dist, occ, 1.0);
                            watts -= 2.4 * wattOcc; realRoomWatts -= 240.0 * wattOcc;
                        }
                        case BK_ICE_CRATE -> {
                            coldSum += 5.0 * falloff;
                            sbColdFlux += -stefanBoltzmannFlux(254.0, 0.65, dist, occ, 1.0);
                            watts -= 3.2 * wattOcc; realRoomWatts -= 320.0 * wattOcc;
                            sawIceCrate = true;
                        }
                        case BK_COLD_TAG, BK_EXTRA_COLD -> {
                            coldSum += 4.5 * falloff;
                            sbColdFlux += -stefanBoltzmannFlux(255.0, 0.60, dist, occ, 1.0);
                            watts -= 2.5 * wattOcc; realRoomWatts -= 250.0 * wattOcc;
                        }
                        default -> {}
                    }
                }
            }
        }

        domesticSum += extra.doorBleedWarm;
        coldSum += extra.doorBleedCold;
        soulColdSum += extra.doorBleedSoul;

        data.rawMildSum = Math.min(mildSum, 16.0);
        data.rawLampSum = Math.min(lampSum, 6.0);
        data.rawMildWatts = Math.min(mildWatts, 3.2);
        data.rawLampWatts = Math.min(lampWatts, 1.2);
        data.rawDomesticSum = domesticSum;
        data.rawStrongSum = strongSum;
        data.rawLavaSum = lavaSum;
        data.rawLavaOccludedSum = lavaOccSum;
        data.rawColdSum = coldSum;
        data.rawSoulColdSum = soulColdSum;
        data.roomTotalWatts = watts + data.rawMildWatts + data.rawLampWatts;

        extra.burnerWattsReal = realRoomWatts + (data.rawMildWatts + data.rawLampWatts) * 75.0;
        extra.radFluxWarmWm2 = sbWarmFlux + extra.doorBleedWarm * 14.0;
        extra.radFluxColdWm2 = sbColdFlux + extra.doorBleedCold * 14.0;
        extra.radFluxSoulWm2 = sbSoulFlux + extra.doorBleedSoul * 14.0;
        extra.radFluxLavaOccWm2 = sbLavaOccFlux;
        extra.smokeWatts = smokeWatts;
        extra.lavaBehindGlass = bestLavaBehindGlass;
        extra.lavaBehindSolidWall = bestLavaBehindSolid;

        data.cachedCampfireProx = campProx;
        data.cachedSoulProx = soulProx;
        data.cachedStoveProx = stoveProx;
        data.cachedLavaProx = lavaProx;
        data.cachedOpenFireProx = openFireProx;
        data.cachedMagmaProx = magmaProx;

        data.cachedFurnace = sawFurn;
        data.cachedBlastFurnace = sawBlast;
        data.cachedSmoker = sawSmok;
        data.cachedBrewing = sawBrew;
        data.cachedCandle = sawCandle;
        data.cachedTorch = sawTorch;
        data.cachedBlazeBurner = sawBlaze;
        data.cachedSteamEngine = sawSteam;
        data.cachedHeatingCask = sawHeatingCask;
        data.cachedIceCrate = sawIceCrate;
        data.cachedSkillet = sawSkillet;
        data.cachedChimneyFlue = sawChimney;
        data.cachedHasNetherPortal = sawPortal;
        data.cachedHasLitHeatSource = sawLitHeat;
        data.cachedWetSponge = sawWetSponge;
        data.cachedAmethystGeode = amethystCount >= 4;

        boolean warmForSauna = sawHeatingCask || campProx > 0.15 || magmaProx > 0.15 || sawSteam
                || (lavaProx > 0.15 && lavaProx < 0.55 && !bestLavaBehindSolid);
        data.cachedSauna = TemperatureConfig.COMMON.enableSauna.get()
                && data.cachedEnclosedForPool
                && data.cachedRoomVolume >= 12 && data.cachedRoomVolume <= 140
                && !ultraWarm
                && (saunaWaterBlocks >= 2 || saunaWaterCauldrons >= 1 || data.cachedInWaterCauldron)
                && warmForSauna;
    }

    // ==================== ENTITY AURA SCAN ====================

    private static void scanNearbyEntities(ServerPlayer player, ServerLevel level, BlockPos pos,
                                           boolean inWater, PlayerTempData data, RoomExtra extra) {
        AABB box = new AABB(pos).inflate(5.0);
        data.cachedNearbyPlayers = level.getEntitiesOfClass(ServerPlayer.class, box,
                p -> p != player && !p.isSpectator()).size();

        boolean anyEnclosed = data.cachedEnclosedForPool;
        double pets = 0.0;
        int livestock = 0;
        boolean sleepingFox = false;
        if (anyEnclosed || data.cachedCampfireProx > 0.20) {
            for (Animal a : level.getEntitiesOfClass(Animal.class, box, Animal::isAlive)) {
                BlockPos ap = a.blockPosition();
                if (extra.hasRoomMembership && anyEnclosed && !extra.isInsideOrBorder(ap.getX(), ap.getY(), ap.getZ())) {
                    continue;
                }
                if (a instanceof TamableAnimal ta && ta.isTame()) {
                    pets += ta.isInSittingPose() ? 1.5 : 1.0;
                } else if (a instanceof Fox fox && fox.isSleeping()) {
                    sleepingFox = true;
                    pets += 1.0;
                } else if (anyEnclosed) {
                    livestock++;
                }
            }
        }
        data.cachedNearbyPets = Math.min(4.0, pets);
        data.cachedNearbyLivestock = Math.min(8, livestock);
        extra.nearSleepingFox = sleepingFox;

        int villagers = 0;
        if (anyEnclosed) {
            for (AbstractVillager v : level.getEntitiesOfClass(AbstractVillager.class, box, AbstractVillager::isAlive)) {
                BlockPos vp = v.blockPosition();
                if (!extra.hasRoomMembership || extra.isInsideOrBorder(vp.getX(), vp.getY(), vp.getZ())) {
                    villagers++;
                }
            }
        }
        data.cachedNearbyVillagers = Math.min(3, villagers);

        double mobHeat = 0.0, mobCool = 0.0, mobWind = 0.0;
        for (LivingEntity le : level.getEntitiesOfClass(LivingEntity.class, box, e -> e != player && e.isAlive())) {
            double d = Math.max(1.0, Math.sqrt(le.distanceToSqr(player)));
            if (le instanceof Blaze || le instanceof MagmaCube || le instanceof Ghast) mobHeat += 3.2 / d;
            else if (le instanceof SnowGolem || le instanceof Stray || le instanceof PolarBear) mobCool += 2.6 / d;
            else if (le instanceof Breeze) { mobCool += 1.6 / d; mobWind = Math.max(mobWind, 0.55); }
            else if (inWater && (le instanceof Guardian || le instanceof ElderGuardian)) {
                mobCool += (le instanceof ElderGuardian ? 2.2 : 1.1) / d;
            }
        }
        data.cachedMobHeat = Math.min(4.5, mobHeat);
        data.cachedMobCool = Math.min(3.5, mobCool);
        data.cachedMobWind = mobWind;
    }

    // ==================== DRIPSTONE & WATERFALL MIST ====================

    private static void updateMicroMist(ServerLevel level, BlockPos pos, PlayerTempData data) {
        boolean drip = false, spray = false;
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        for (int dy = 2; dy <= 5; dy++) {
            m.set(pos.getX(), pos.getY() + dy, pos.getZ());
            if (!level.isLoaded(m)) break;
            if (level.getBlockState(m).is(Blocks.POINTED_DRIPSTONE)) { drip = true; break; }
        }
        for (int[] d : WALL_DIRS_4) {
            for (int dist = 1; dist <= 2; dist++) {
                m.set(pos.getX() + d[0] * dist, pos.getY() + 1, pos.getZ() + d[1] * dist);
                if (!level.isLoaded(m)) break;
                FluidState fs = level.getFluidState(m);
                if (fs.is(FluidTags.WATER) && !fs.isSource()) { spray = true; break; }
            }
            if (spray) break;
        }
        data.cachedDripstoneCool = drip;
        data.cachedWaterfallMist = spray;
    }

    // ==================== CREATE BLOWING-ONLY MULTI-FAN COMBINER ====================

    private static boolean isFanTransparent(BlockState s, byte bk) {
        if (s.isAir() || s.is(BlockTags.LEAVES) || s.is(BlockTags.ALL_SIGNS)
                || isPermeableGrille(s) || isOpenThreshold(s) || isIgnoreOverhead(s)) return true;
        if (s.getFluidState().is(FluidTags.WATER)) return true;
        if (bk == BK_COLD_TAG || bk == BK_ICE || bk == BK_PACKED_ICE || bk == BK_BLUE_ICE
                || bk == BK_SNOW_BLOCK || bk == BK_ICE_CRATE || bk == BK_EXTRA_COLD
                || bk == BK_SOUL_CAMPFIRE || bk == BK_SOUL_FIRE || bk == BK_SOUL_LIGHT) return true;
        if (isLitHeatBlock(s)) return true;
        Block b = s.getBlock();
        if (b == Blocks.WATER || b == Blocks.WATER_CAULDRON) return true;
        String path = BuiltInRegistries.BLOCK.getKey(b).getPath().toLowerCase(Locale.ROOT);
        return path.contains("sail_frame") || path.contains("copycat");
    }

    private static boolean isFanWaterBlock(BlockState ms) {
        if (ms.getBlock() == Blocks.WATER || ms.getBlock() == Blocks.WATER_CAULDRON) return true;
        if (ms.getFluidState().is(FluidTags.WATER)) return true;
        return ms.hasProperty(BlockStateProperties.WATERLOGGED) && ms.getValue(BlockStateProperties.WATERLOGGED);
    }

    private static void updateCreateFans(ServerLevel level, BlockPos center, PlayerTempData data, RoomExtra extra) {
        double heatSum = 0.0, windSum = 0.0, bestMag = 0.0;
        int bestKind = 0;
        boolean anySteamMist = false;

        BlockPos[] origins = {center.above(), center};
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos mid = new BlockPos.MutableBlockPos();
        LongOpenHashSet countedFans = new LongOpenHashSet(8);

        for (BlockPos origin : origins) {
            for (Direction dir : Direction.values()) {
                for (int dist = 1; dist <= 8; dist++) {
                    cursor.setWithOffset(origin, dir.getStepX() * dist, dir.getStepY() * dist, dir.getStepZ() * dist);
                    if (!level.isLoaded(cursor)) break;
                    BlockState s = level.getBlockState(cursor);
                    if (s.isAir()) continue;
                    Block b = s.getBlock();
                    byte bk = classifyBlock(b, s);

                    String path = BuiltInRegistries.BLOCK.getKey(b).getPath();
                    if (path.contains("encased_fan")) {
                        long fanKey = cursor.asLong();
                        if (countedFans.add(fanKey)
                                && s.hasProperty(BlockStateProperties.FACING)
                                && s.getValue(BlockStateProperties.FACING) == dir.getOpposite()) {
                            float absRpm = TemperatureCompat.getCreateFanBlowSpeed(level, cursor);
                            if (absRpm >= 4.0f) {
                                boolean sawHot = false, sawWater = false, sawIce = false, sawSoul = false;
                                for (int k = dist - 1; k >= 1; k--) {
                                    mid.setWithOffset(origin, dir.getStepX() * k, dir.getStepY() * k, dir.getStepZ() * k);
                                    if (!level.isLoaded(mid)) continue;
                                    BlockState ms = level.getBlockState(mid);
                                    if (ms.isAir()) continue;
                                    Block mb = ms.getBlock();
                                    byte mbk = classifyBlock(mb, ms);

                                    if (isSoulBlockSafe(mb, mbk)) {
                                        if (mbk != BK_SOUL_CAMPFIRE || isLitCampfire(ms)) sawSoul = true;
                                    } else if (mbk == BK_LAVA || mbk == BK_LAVA_CAULDRON || mbk == BK_FIRE
                                            || mbk == BK_MAGMA || mbk == BK_BURNT_HOT || mbk == BK_EXTRA_HEAT
                                            || (mbk == BK_CAMPFIRE && isLitCampfire(ms))
                                            || (mbk == BK_BLAZE_BURNER && isLitHeatBlock(ms))) {
                                        sawHot = true;
                                    } else if (mbk == BK_ICE || mbk == BK_PACKED_ICE || mbk == BK_BLUE_ICE
                                            || mbk == BK_SNOW_BLOCK || mbk == BK_ICE_CRATE || mbk == BK_EXTRA_COLD) {
                                        sawIce = true;
                                    } else if (isFanWaterBlock(ms)) {
                                        sawWater = true;
                                    }
                                }

                                int streamKind;
                                double baseDelta;
                                if (sawHot && sawWater) { streamKind = 2; baseDelta = +2.4; anySteamMist = true; }
                                else if (sawSoul) { streamKind = 5; baseDelta = -5.5; }
                                else if (sawHot) { streamKind = 1; baseDelta = +7.0; }
                                else if (sawIce) { streamKind = 3; baseDelta = -6.5; }
                                else if (sawWater) { streamKind = 2; baseDelta = -3.8; }
                                else { streamKind = 4; baseDelta = 0.0; }

                                double rpmScale = Mth.clamp(0.65 + (absRpm / 128.0) * 0.55, 0.65, 1.25);
                                double distFalloff = Mth.clamp(1.0 - (dist - 1) * 0.065, 0.52, 1.0);
                                double delta = baseDelta * rpmScale * distFalloff;
                                double fanWind = 0.50 * rpmScale * distFalloff;

                                heatSum += delta;
                                windSum += fanWind;
                                double mag = Math.abs(delta) + (streamKind == 4 ? 0.1 : 0.0);
                                if (mag > bestMag) { bestMag = mag; bestKind = streamKind; }
                            }
                        }
                        break;
                    }

                    if (!isFanTransparent(s, bk) && s.blocksMotion()) break;
                }
            }
        }

        extra.steamFanMist = anySteamMist;
        data.cachedFanKind = bestKind;
        data.cachedFanHeat = Mth.clamp(heatSum, -14.0, 14.0);
        data.cachedFanWind = Mth.clamp(windSum, 0.0, 1.15);
    }
}
