package com.foliostemperature;

import com.foliostemperature.FoliosTemperature.ShelterKind;
import com.foliostemperature.FoliosTemperature.TemperatureConfig;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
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
import net.minecraft.world.entity.animal.axolotl.Axolotl;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.decoration.Painting;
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
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BrewingStandBlock;
import net.minecraft.world.level.block.BubbleColumnBlock;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.JukeboxBlock;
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

import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static com.foliostemperature.TemperatureCatalog.*;
import static com.foliostemperature.TemperatureData.*;

/**
 * Spatial scanner for Folio's Temperature (Protocol "9" compatible):
 * - Coherent scan order: ocean/floor/cauldron -> BFS room + interior set -> radiant/comfort/sauna
 * - Exact 3D DDA voxel raycast occlusion with glass infrared attenuation (kills diagonal wall leaks)
 * - Horizontal-first 3D BFS (320 air cap, player-staggered 40t throttle) + chunk-border safety
 * - Furniture/fountain volume accuracy (counted without letting walls leak!)
 * - Interior fences/bars/grates verified for real exterior airflow before counting as leaks
 * - Directional horizontal escape tracking (open porches/docks stay OVERHANG, not LARGE_HALL)
 * - Cross-ventilation (opposite walls), average ceiling height, metal shed wall ratio
 * - Open-doorway adjacent-room heat/cold/soul bleed probe
 * - Rain-capped & 1-block-offset chimney flues (Campfire, Furnace, Blast Furnace, Smoker, FD Stove, Blaze)
 * - Deep 32-block aquifer probe (3-point cross), magma vent +/-1 wobble, Soul Sand cool bubble jets
 * - Solar-elevation shadow rays (zenith deadzone 5350..6650, long dawn/dusk rays, dappled leaf shade)
 * - Canyon wind funneling & multi-distance smooth frost-hollow basins
 * - Create Encased Fan multi-ray (feet + eye), FAN_TRANSPARENT pass-through, waterlogged water,
 *   RPM + distance scaling, and Lava/Fire + Water downstream -> Warm Steam Mist
 * - Modded Soul Campfire / Torch / Lantern & AbstractFurnaceBlock detection
 */
public final class TemperatureRoomScanner {
    private static final int MAX_BFS_AIR = 320;
    private static final int BFS_INTERVAL_TICKS = 40;
    private static final int MAX_OCEAN_SCAN = 40;
    private static final int MAX_AQUIFER_ROOF_SCAN = 32;
    private static final long EXTRA_STALE_NANOS = 300_000_000_000L; // 5 min safety prune

    // Horizontal-first BFS ordering so tall rooms don't exhaust budget straight up/down first
    private static final Direction[] BFS_DIRS = {
            Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST,
            Direction.UP, Direction.DOWN
    };

    private static final int[][] WALL_DIRS_4 = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
    private static final int[][] WALL_DIRS_8 = {
            {1, 0, 6}, {-1, 0, 6}, {0, 1, 6}, {0, -1, 6},
            {1, 1, 4}, {1, -1, 4}, {-1, 1, 4}, {-1, -1, 4}
    };

    // Per-player spatial extension cache (read directly by TemperaturePhysics without changing Protocol "9")
    private static final ConcurrentHashMap<UUID, RoomExtra> EXTRA_CACHE = new ConcurrentHashMap<>();
    private static long lastPruneNanos;

    public static final class RoomExtra {
        public double crossVentMult = 1.0;        // 1.0 normal, up to 1.42 for opposite-wall cross-breeze
        public double avgCeilingHeight = 3.0;     // vaulted hall height estimate
        public double metalWallRatio;             // iron/copper/gold/netherite conductive walls [0..1]
        public double smokeWatts;                 // heavy burners only (torches/candles/lamps excluded)
        public double doorBleedWarm;              // adjacent room warmth across open doorway
        public double doorBleedCold;              // adjacent room chill across open doorway
        public double doorBleedSoul;              // adjacent room soul cooling across open doorway
        public double soulBubbleProx;             // upward Soul Sand bubble column cooling [0..1]
        public double reefCalmFactor;             // dense kelp/coral calming underwater flow [0..1]
        public double canyonWindFactor;           // wind funnel boost between parallel walls [0..0.38]
        public double sunShadowStrength;          // smooth solar-elevation cast shadow [0..1]
        public double underwaterMagmaFloor;       // direct seabed magma foot contact [0..1]
        public boolean steamFanMist;              // Create fan blowing lava/fire across water downstream
        public boolean lavaBehindGlass;           // strongest nearby lava attenuated through glass
        public boolean chimneyFromBurner;         // rain-capped/offset chimney on campfire/furnace/stove
        public boolean nearSleepingFox;           // curled-up fox cozy bonus
        public boolean nearGuardianChill;         // eerie elder/guardian underwater chill
        public boolean nearAxolotlCalm;           // gentle axolotl calm nearby
        public boolean tallRoomOverhead;          // atrium / cathedral ceiling (>8 blocks)
        public boolean hasRoomMembership;         // true when BFS room sets belong to current enclosed room
        public int openEscapeSides;               // horizontal cardinal directions escaping to open air [0..4]
        public int debugBfsVolumeRaw;             // raw BFS volume before floor/bounds clamps
        public int debugOcclusionRays;            // rays cast this radiant scan

        // Transient BFS membership sets (prevents bed/comfort/sauna wall-bleed!)
        LongOpenHashSet roomAirSet;
        LongOpenHashSet roomBorderSet;
        long lastTouchNanos = System.nanoTime();
        BlockPos roomOrigin;
        String dimensionKey = "";

        public void resetRoomSets() {
            roomAirSet = null;
            roomBorderSet = null;
            roomOrigin = null;
            hasRoomMembership = false;
            crossVentMult = 1.0;
            avgCeilingHeight = 3.0;
            metalWallRatio = 0.0;
            doorBleedWarm = 0.0;
            doorBleedCold = 0.0;
            doorBleedSoul = 0.0;
            openEscapeSides = 0;
            tallRoomOverhead = false;
            debugBfsVolumeRaw = 0;
        }

        public void resetTransientAll() {
            resetRoomSets();
            smokeWatts = 0.0;
            soulBubbleProx = 0.0;
            reefCalmFactor = 0.0;
            canyonWindFactor = 0.0;
            sunShadowStrength = 0.0;
            underwaterMagmaFloor = 0.0;
            steamFanMist = false;
            lavaBehindGlass = false;
            chimneyFromBurner = false;
            nearSleepingFox = false;
            nearGuardianChill = false;
            nearAxolotlCalm = false;
            debugOcclusionRays = 0;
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
    }

    private TemperatureRoomScanner() {}

    public static RoomExtra getExtra(ServerPlayer player) {
        return EXTRA_CACHE.computeIfAbsent(player.getUUID(), id -> new RoomExtra());
    }

    public static RoomExtra peekExtra(UUID uuid) {
        return EXTRA_CACHE.get(uuid);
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
            Map.Entry<UUID, RoomExtra> e = it.next();
            if (now - e.getValue().lastTouchNanos > EXTRA_STALE_NANOS) {
                it.remove();
            }
        }
    }

    private static boolean isUltraWarmDimension(Level level) {
        return level.dimension() == Level.NETHER || level.dimensionType().ultraWarm();
    }

    /** Mod-safe check for Soul flames/campfires/lanterns/torches (Option A: Soul cools!). */
    private static boolean isSoulBlockSafe(Block b, BlockState state, byte bk) {
        if (bk == BK_SOUL_CAMPFIRE || bk == BK_SOUL_FIRE || bk == BK_SOUL_LIGHT) return true;
        if (bk == BK_CAMPFIRE || bk == BK_MILD_TORCH || bk == BK_FIRE) {
            String path = BuiltInRegistries.BLOCK.getKey(b).getPath().toLowerCase(Locale.ROOT);
            return path.contains("soul");
        }
        return false;
    }

    private static boolean isFurnaceLike(Block b, byte bk) {
        return bk == BK_FURNACE || b instanceof AbstractFurnaceBlock;
    }

    private static boolean isJackOLantern(Block b) {
        return b == Blocks.JACK_O_LANTERN;
    }

    public static void scanIfDue(ServerPlayer player, ServerLevel level, BlockPos pos,
                                 boolean inWater, TemperatureData.PlayerTempData data) {
        pruneStaleExtrasIfDue();
        RoomExtra extra = getExtra(player);
        extra.lastTouchNanos = System.nanoTime();

        String dimKey = level.dimension().location().toString();
        boolean dimChanged = !dimKey.equals(extra.dimensionKey);
        if (dimChanged) {
            extra.dimensionKey = dimKey;
            extra.resetTransientAll();
            data.lastBfsPos = null;
            data.lastScanPos = null;
        }

        boolean needsRadiant = data.lastScanPos == null
                || pos.distSqr(data.lastScanPos) > 100.0
                || (player.tickCount + player.getId()) % 10 == 0;
        if (!needsRadiant) return;

        boolean teleported = data.lastScanPos != null && pos.distSqr(data.lastScanPos) > 576.0;
        if (teleported) {
            extra.resetTransientAll();
            data.lastBfsPos = null;
        }
        data.lastScanPos = pos.immutable();

        // 0. Sky light, surface Y diff & ocean depth / aquifer / bubble columns
        BlockPos head = pos.above();
        boolean ultraWarm = isUltraWarmDimension(level);
        boolean isEnd = level.dimension() == Level.END;
        boolean hasSky = !ultraWarm && !isEnd && level.dimensionType().hasSkyLight();

        if (hasSky) {
            data.cachedSkyLight = level.isLoaded(head) ? level.getBrightness(LightLayer.SKY, head) : 15;
            int surfY = level.getHeight(Heightmap.Types.WORLD_SURFACE, head.getX(), head.getZ());
            data.cachedSurfaceYDiff = Math.max(0, surfY - head.getY());
        } else {
            data.cachedSkyLight = 0;
            data.cachedSurfaceYDiff = 0;
        }

        if (inWater) {
            scanOceanDepthAndAquifer(level, pos, head, hasSky, data, extra);
        } else {
            data.waterDepth = 0;
            data.aquiferWater = false;
            data.hydroVentProx = 0.0;
            extra.soulBubbleProx = 0.0;
            extra.reefCalmFactor = 0.0;
            extra.underwaterMagmaFloor = 0.0;
        }

        // 1. Floor conduction & feet state FIRST (fixes 10t cauldron/sauna lag!)
        updateFloorAndFeetState(level, pos, inWater, data, extra);

        // 2. Capped horizontal-first 3D BFS room simulation BEFORE nearby block/comfort/sauna checks
        boolean forceBfs = data.lastBfsPos == null
                || pos.distSqr(data.lastBfsPos) > 4.0
                || inWater
                || dimChanged
                || (extra.hasRoomMembership && !extra.isInsideOrBorder(head.getX(), head.getY(), head.getZ()));
        int staggeredInterval = BFS_INTERVAL_TICKS + (player.getId() & 7);
        boolean needsBfs = forceBfs || (player.tickCount - data.lastBfsTick) >= staggeredInterval;

        if (needsBfs) {
            data.lastBfsPos = pos.immutable();
            data.lastBfsTick = player.tickCount - (player.getId() & 7);
            updateRoomAndShelter(level, pos, inWater, hasSky, ultraWarm, data, extra);
            if (!inWater) {
                scanDistantLavaAndIce(level, pos, data);
            } else {
                data.cachedDistantLavaProx = 0.0;
                data.cachedDistantIceProx = 0.0;
            }
        }

        // 3. Radiant heat/cold, smoke wattage, chimneys, comfort & Sauna (now uses FRESH shelterKind + cauldron + BFS room set!)
        int blockComfortMask = updateNearbyBlocks(level, pos, ultraWarm, data, extra);

        // Entity decor (Paintings & ItemFrames) gated by room membership when enclosed
        boolean enclosed = data.shelterKind == ShelterKind.INDOORS || data.shelterKind == ShelterKind.LARGE_HALL;
        if (enclosed && needsBfs) {
            AABB decorBox = new AABB(pos).inflate(6.0);
            for (Painting p : level.getEntitiesOfClass(Painting.class, decorBox)) {
                BlockPos pp = p.blockPosition();
                if (extra.isInsideOrBorder(pp.getX(), pp.getY(), pp.getZ())) {
                    blockComfortMask |= CB_DECOR_MUSIC;
                    break;
                }
            }
            if ((blockComfortMask & CB_DECOR_MUSIC) == 0) {
                for (ItemFrame f : level.getEntitiesOfClass(ItemFrame.class, decorBox)) {
                    BlockPos fp = f.blockPosition();
                    if (extra.isInsideOrBorder(fp.getX(), fp.getY(), fp.getZ())) {
                        blockComfortMask |= CB_DECOR_MUSIC;
                        break;
                    }
                }
            }
        }

        // 4. Solar-elevation cast shadow ray (fixes noon 6000 snap + dappled leaf side shade)
        updateSunShadowRay(level, head, hasSky, data, extra);

        // 5. Dripstone & waterfall mist (disabled underwater)
        if (inWater) {
            data.cachedDripstoneCool = false;
            data.cachedWaterfallMist = false;
        } else {
            updateMicroMist(level, pos, data);
        }

        // 6. Create Encased Fan multi-ray combiner (feet + eye, FAN_TRANSPARENT, waterlogged water, steam mist)
        if (TemperatureCompat.isCreateEnabled()) {
            updateCreateFans(level, pos, data, extra);
        } else {
            data.cachedFanKind = 0;
            data.cachedFanHeat = 0.0;
            data.cachedFanWind = 0.0;
            extra.steamFanMist = false;
        }

        // 7. Tight 5-block entity aura scan (room-aware for pets/villagers indoors!)
        scanNearbyEntities(player, level, pos, inWater, data, extra);

        // 8. Finalize Home Hearth, Storm Hearth & 11-category Valheim Comfort Bitmask
        boolean hasCompanion = data.cachedNearbyPets > 0 || data.cachedNearbyPlayers > 0
                || data.cachedNearbyVillagers > 0 || extra.nearSleepingFox;
        if (hasCompanion) blockComfortMask |= CB_COMPANION;
        if (data.cachedChimneyFlue || (data.cachedVentilation >= 0.45 && data.indoorHeatBuildup <= 0.60)) {
            blockComfortMask |= CB_CHIMNEY;
        }
        if (data.cachedSauna || data.cachedInHotSpring) {
            blockComfortMask |= CB_SPA;
        }

        if (enclosed && data.cachedRoomVolume >= 12) {
            data.cachedComfortMask = blockComfortMask;
            data.cachedComfortScore = Integer.bitCount(blockComfortMask);
        } else {
            data.cachedComfortMask = 0;
            data.cachedComfortScore = 0;
        }

        data.cachedHomeHearth = enclosed && data.cachedHasLitHeatSource
                && data.cachedBedNearby && data.cachedCozyDecorCount >= 2;
        data.cachedStormHearth = enclosed && data.cachedHasLitHeatSource
                && hasSky && level.isThundering() && !inWater;
    }

    // ==================== FLOOR & FEET STATE ====================

    private static void updateFloorAndFeetState(ServerLevel level, BlockPos pos, boolean inWater,
                                                TemperatureData.PlayerTempData data, RoomExtra extra) {
        BlockState floor = level.isLoaded(pos.below()) ? level.getBlockState(pos.below()) : Blocks.AIR.defaultBlockState();
        BlockState feet = level.isLoaded(pos) ? level.getBlockState(pos) : Blocks.AIR.defaultBlockState();

        boolean enableFloor = TemperatureConfig.COMMON.enableFloorConduction.get();
        double cond = 0.0;
        if (enableFloor) {
            cond = classifyFloorConduction(floor, feet);
            // Catch log cabin floors as insulating (in addition to planks/wool/rugs)
            if (cond == 0.0 && (floor.is(BlockTags.LOGS) || feet.is(BlockTags.LOGS))) {
                cond = +0.55;
            }
        }
        data.cachedFloorConduction = cond;
        data.cachedOnMetalFloor = enableFloor && (isMetalFloorBlock(floor) || floor.is(Blocks.GOLD_BLOCK)
                || floor.is(Blocks.RAW_GOLD_BLOCK) || floor.is(Blocks.IRON_BARS));
        data.cachedOnSunBakedFloor = enableFloor && isSunBakedFloorBlock(floor);
        data.cachedOnMagma = floor.is(Blocks.MAGMA_BLOCK);
        extra.underwaterMagmaFloor = (inWater && data.cachedOnMagma) ? 1.0 : 0.0;

        data.cachedOnBisonFur = false;
        if (TemperatureCompat.isAlexsMobsLoaded()) {
            String f1 = BuiltInRegistries.BLOCK.getKey(floor.getBlock()).getPath();
            String f2 = BuiltInRegistries.BLOCK.getKey(feet.getBlock()).getPath();
            data.cachedOnBisonFur = f1.contains("bison_fur") || f2.contains("bison_fur");
        }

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

    // ==================== FROST HOLLOWS (WIDE SMOOTH BASIN PROBE) ====================

    /** Estimates cold-air pooling in calm terrain depressions on clear nights (dist 3..14, dy +2..+8). */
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
                        // Closer or taller bowl rim traps cold air more strongly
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

    // ==================== OCEAN DEPTH, 32-BLOCK AQUIFER & BUBBLE JETS ====================

    private static void scanOceanDepthAndAquifer(ServerLevel level, BlockPos pos, BlockPos head,
                                                 boolean hasSky, TemperatureData.PlayerTempData data,
                                                 RoomExtra extra) {
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        int depth = 0;
        int topWaterY = head.getY();
        boolean sawWaterExit = false;

        for (int dy = 0; dy <= MAX_OCEAN_SCAN; dy++) {
            m.set(head.getX(), head.getY() + dy, head.getZ());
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
        data.waterDepth = depth;

        // 32-block vertical ceiling probe with 3-point cross check (kills deep cavern blind spot & stalactite flicker!)
        boolean aquifer = false;
        if (hasSky && sawWaterExit) {
            int[][] cross = {{0, 0}, {2, 0}, {-2, 0}};
            int roofCols = 0;
            for (int[] off : cross) {
                int naturalRoof = 0;
                for (int dy = 1; dy <= MAX_AQUIFER_ROOF_SCAN; dy++) {
                    m.set(head.getX() + off[0], topWaterY + dy, head.getZ() + off[1]);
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
            aquifer = roofCols >= 2 || (roofCols == 1 && data.cachedSkyLight <= 2 && data.cachedSurfaceYDiff >= 8);
        } else if (hasSky && !sawWaterExit && data.cachedSkyLight <= 1 && data.cachedSurfaceYDiff > MAX_OCEAN_SCAN + 4) {
            aquifer = true;
        }
        data.aquiferWater = aquifer;

        // Hydrothermal magma vents (dy = -3..+1 fixes wobble miss!) + Soul Sand cool bubble jets + reef calm
        double vent = 0.0;
        double soulJet = 0.0;
        int calmPlants = 0;

        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                for (int dy = -3; dy <= 1; dy++) {
                    m.set(pos.getX() + dx, pos.getY() + dy, pos.getZ() + dz);
                    if (!level.isLoaded(m)) continue;
                    BlockState s = level.getBlockState(m);
                    double d = Math.sqrt(dx * dx + dy * dy + dz * dz);
                    if (s.is(Blocks.MAGMA_BLOCK)) {
                        vent = Math.max(vent, Mth.clamp(1.0 - d / 4.2, 0.0, 1.0));
                    } else if (s.is(Blocks.BUBBLE_COLUMN) && s.hasProperty(BubbleColumnBlock.DRAG_DOWN)) {
                        boolean dragDown = s.getValue(BubbleColumnBlock.DRAG_DOWN);
                        if (dragDown && dy >= -1 && dy <= 1) {
                            // Magma whirlpool bubble column warms deep water
                            vent = Math.max(vent, Mth.clamp(0.82 - d * 0.16, 0.30, 0.82));
                        } else if (!dragDown && dy >= -1 && dy <= 1) {
                            // Option A: Soul Sand upward bubble jet refreshes/cools warm water!
                            soulJet = Math.max(soulJet, Mth.clamp(0.85 - d * 0.18, 0.25, 0.85));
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

    // ==================== BLOCK CLASSIFICATION HELPERS ====================

    private static boolean isIgnoreOverhead(BlockState s) {
        return s.isAir() || s.is(BlockTags.FLOWERS) || s.is(BlockTags.SAPLINGS)
                || s.is(BlockTags.REPLACEABLE) || s.is(BlockTags.CANDLES)
                || s.is(Blocks.SNOW) || s.is(Blocks.TORCH) || s.is(Blocks.WALL_TORCH)
                || s.is(Blocks.SOUL_TORCH) || s.is(Blocks.SOUL_WALL_TORCH)
                || s.is(Blocks.LANTERN) || s.is(Blocks.SOUL_LANTERN) || s.is(Blocks.CHAIN)
                || s.is(Blocks.GLOW_LICHEN) || s.is(Blocks.VINE) || s.is(Blocks.COBWEB)
                || s.is(BlockTags.ALL_SIGNS) || s.is(BlockTags.BANNERS);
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
        if (s.is(BlockTags.DOORS) || s.is(BlockTags.TRAPDOORS) || s.is(BlockTags.FENCE_GATES)) {
            return true;
        }
        return s.blocksMotion() || isGlassBlock(s);
    }

    /**
     * Interior furniture/workstations/shallow fountains: counted in room VOLUME without
     * letting BFS escape through them (so a furnace/chest wall never leaks heat outside!).
     */
    private static boolean isVolumeOnlyInteriorProp(BlockState s) {
        Block b = s.getBlock();
        if (s.is(BlockTags.BEDS) || s.is(BlockTags.ANVIL) || s.is(BlockTags.SHULKER_BOXES)
                || s.is(BlockTags.CAULDRONS)) return true;
        if (b instanceof AbstractFurnaceBlock) return true;
        if (b == Blocks.CHEST || b == Blocks.TRAPPED_CHEST || b == Blocks.ENDER_CHEST
                || b == Blocks.BARREL || b == Blocks.CRAFTING_TABLE || b == Blocks.SMITHING_TABLE
                || b == Blocks.FLETCHING_TABLE || b == Blocks.CARTOGRAPHY_TABLE || b == Blocks.LOOM
                || b == Blocks.STONECUTTER || b == Blocks.GRINDSTONE || b == Blocks.ENCHANTING_TABLE
                || b == Blocks.LECTERN || b == Blocks.BREWING_STAND || b == Blocks.CAKE
                || b == Blocks.COMPOSTER || b == Blocks.BELL || b == Blocks.JUKEBOX
                || b == Blocks.NOTE_BLOCK || b == Blocks.BEACON) {
            return true;
        }
        // Decorative indoor water pools count as interior air volume, not stone wall faces
        return s.getFluidState().is(FluidTags.WATER);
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
                || s.is(Blocks.MOSS_BLOCK) || s.is(Blocks.BOOKSHELF)) {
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
                || b == Blocks.RAW_GOLD_BLOCK || b == Blocks.NETHERITE_BLOCK) {
            return true;
        }
        String p = BuiltInRegistries.BLOCK.getKey(b).getPath();
        return p.contains("copper") && !p.contains("ore") && !p.contains("grate")
                && !p.contains("bulb") && !p.contains("door") && !p.contains("trapdoor");
    }

    private static boolean isColdBleedWall(BlockState s) {
        Block b = s.getBlock();
        return b == Blocks.ICE || b == Blocks.PACKED_ICE || b == Blocks.BLUE_ICE
                || b == Blocks.SNOW_BLOCK || b == Blocks.POWDER_SNOW;
    }

    // ==================== SOLAR-ELEVATION SHADOW RAY (WITH DAPPLED LEAVES) ====================

    private static void updateSunShadowRay(ServerLevel level, BlockPos head, boolean hasSky,
                                           TemperatureData.PlayerTempData data, RoomExtra extra) {
        if (!hasSky || level.isRaining() || data.cachedHasRoof) {
            data.cachedSunShadow = false;
            extra.sunShadowStrength = 0.0;
            return;
        }
        long dayTick = Math.floorMod(level.getDayTime(), 24000L);
        if (dayTick < 150L || dayTick > 11850L) {
            data.cachedSunShadow = false;
            extra.sunShadowStrength = 0.0;
            return;
        }
        // Real solar zenith deadzone (5350..6650): overhead sun casts no horizontal wall shadow!
        if (dayTick >= 5350L && dayTick <= 6650L) {
            data.cachedSunShadow = false;
            extra.sunShadowStrength = 0.0;
            return;
        }

        double sunElev = Math.sin((dayTick / 12000.0) * Math.PI); // 0 at horizon, 1 at zenith
        sunElev = Mth.clamp(sunElev, 0.14, 0.99);
        double slope = sunElev / Math.max(0.20, Math.sqrt(1.0 - sunElev * sunElev)); // dy / dx
        int dxSign = dayTick < 6000L ? 1 : -1;
        int maxDist = Mth.clamp((int) Math.round(1.6 / Math.max(0.22, slope)), 2, 8);

        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        double shadowStr = 0.0;
        for (int step = 1; step <= maxDist; step++) {
            int dy = Math.max(1, Mth.floor(step * slope + 0.55));
            m.set(head.getX() + dxSign * step, head.getY() + dy, head.getZ());
            if (!level.isLoaded(m)) break;
            BlockState s = level.getBlockState(m);
            if (s.isAir() || isGlassBlock(s)) continue;
            if (s.is(BlockTags.LEAVES)) {
                // Dappled tree-edge morning/afternoon shade!
                shadowStr = Math.max(shadowStr, 0.65);
                if (shadowStr >= 0.95) break;
            } else if (isSolidWallBlock(s)) {
                shadowStr = 1.0;
                break;
            }
        }
        data.cachedSunShadow = shadowStr >= 0.60;
        extra.sunShadowStrength = shadowStr;
    }

    // ==================== COARSE DISTANT LAVA / ICE PROBE (r=6..12) ====================

    private static void scanDistantLavaAndIce(ServerLevel level, BlockPos pos, TemperatureData.PlayerTempData data) {
        double lavaProx = 0.0;
        double iceProx = 0.0;
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        int[] dys = {-2, 0, 2};
        int[] dists = {6, 8, 10, 12};
        for (int[] d : WALL_DIRS_4) {
            for (int dist : dists) {
                for (int dy : dys) {
                    m.set(pos.getX() + d[0] * dist, pos.getY() + dy, pos.getZ() + d[1] * dist);
                    if (!level.isLoaded(m)) continue;
                    BlockState s = level.getBlockState(m);
                    if (s.is(Blocks.LAVA) || s.is(Blocks.LAVA_CAULDRON)) {
                        lavaProx = Math.max(lavaProx, Mth.clamp(1.0 - (dist - 4.0) / 9.5, 0.0, 1.0));
                    } else if (s.is(Blocks.BLUE_ICE) || s.is(Blocks.PACKED_ICE)) {
                        iceProx = Math.max(iceProx, Mth.clamp(1.0 - (dist - 4.0) / 9.5, 0.0, 1.0));
                    }
                }
            }
        }
        data.cachedDistantLavaProx = lavaProx;
        data.cachedDistantIceProx = iceProx;
    }

    // ==================== HORIZONTAL-FIRST BFS ROOM SIMULATOR ====================

    private static void updateRoomAndShelter(ServerLevel level, BlockPos pos, boolean inWater,
                                             boolean hasSky, boolean ultraWarm,
                                             TemperatureData.PlayerTempData data, RoomExtra extra) {
        if (inWater) {
            extra.resetRoomSets();
            extra.canyonWindFactor = 0.0;
            data.shelterKind = ShelterKind.OPEN;
            data.cachedRoomVolume = 64;
            data.cachedShelter = 0.0;
            data.cachedOpenSides = 1.0;
            data.cachedHasRoof = false;
            data.cachedHasShade = false;
            data.cachedOpenDoor = false;
            data.cachedHasDoorOrGlass = false;
            data.cachedVentilation = 1.0;
            data.cachedHighVentRatio = 0.0;
            data.cachedOpeningLeak = 0.0;
            data.cachedGlassRoof = 0.0;
            data.cachedGlassWallRatio = 0.0;
            data.cachedInsulationFactor = 0.55;
            data.cachedThermalMass = 0.0;
            data.cachedColdWallBleed = 0.0;
            data.cachedWindbreakFactor = 0.0;
            return;
        }

        BlockPos head = pos.above();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

        // 1. 3x3 overhead roof/canopy check (extended height dy=1..14 center/cross for tall halls!)
        int roofHits = 0;
        int leafHits = 0;
        int glassRoofHits = 0;
        int roofVentHits = 0;
        int roofPartialHits = 0;
        int craftedOverhead = 0;
        int naturalOverhead = 0;
        int metalOverhead = 0;
        int ceilingSum = 0;
        int ceilingCount = 0;

        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                boolean isCross = (dx == 0 || dz == 0);
                int maxRoofDy = isCross ? 14 : 10;
                for (int dy = 1; dy <= maxRoofDy; dy++) {
                    cursor.set(head.getX() + dx, head.getY() + dy, head.getZ() + dz);
                    if (!level.isLoaded(cursor)) break;
                    BlockState s = level.getBlockState(cursor);
                    if (isIgnoreOverhead(s)) continue;
                    if (s.is(BlockTags.LEAVES)) {
                        leafHits++;
                        break;
                    }
                    if (isPermeableGrille(s) || isOpenThreshold(s)) {
                        if (level.canSeeSky(cursor.above())) {
                            roofVentHits++;
                        }
                        break;
                    }
                    if (isSolidWallBlock(s)) {
                        roofHits++;
                        ceilingSum += dy + 1;
                        ceilingCount++;
                        if (isGlassBlock(s)) glassRoofHits++;
                        if (isPartialSolid(s)) roofPartialHits++;
                        if (isMetalWall(s)) metalOverhead++;
                        if (isCraftedBlock(s)) craftedOverhead++;
                        else if (isNaturalRockOrSoil(s)) naturalOverhead++;
                        break;
                    }
                }
            }
        }

        double avgCeiling = ceilingCount > 0 ? (ceilingSum / (double) ceilingCount) : 3.0;
        extra.avgCeilingHeight = Mth.clamp(avgCeiling, 2.0, 14.0);
        extra.tallRoomOverhead = avgCeiling > 8.0;

        // Tall 1.18+ cheese caves / Ancient Cities / Trial Chambers (>14 block ceilings!)
        boolean tallUnderground = hasSky
                && level.isLoaded(head) && !level.canSeeSky(head)
                && data.cachedSkyLight <= 2
                && data.cachedSurfaceYDiff >= 6
                && leafHits < 2;

        data.cachedHasShade = leafHits >= 2;
        data.cachedHasRoof = roofHits >= 5 || tallUnderground;
        data.cachedGlassRoof = Mth.clamp(glassRoofHits / 5.0, 0.0, 1.0);

        // 2. Shifting directional wind + leeward single-wall windbreak + parallel canyon funneling
        int windDirIdx = (int) Math.floorMod(level.getDayTime() / 12000L, 4L);
        data.cachedWindDirIdx = windDirIdx;
        double windbreak = 0.0;
        boolean[] blockedDir = new boolean[4];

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
        data.cachedWindbreakFactor = Mth.clamp(windbreak, 0.0, 0.78);

        // Parallel canyon/alley wind funneling when open along the wind axis and flanked on perpendicular sides
        int oppWindIdx = (windDirIdx % 2 == 0) ? (windDirIdx + 1) : (windDirIdx - 1);
        int perpA = windDirIdx < 2 ? 2 : 0;
        int perpB = perpA + 1;
        boolean parallelWalls = blockedDir[perpA] && blockedDir[perpB] && !blockedDir[windDirIdx] && !blockedDir[oppWindIdx];
        extra.canyonWindFactor = parallelWalls ? 0.34 : 0.0;

        // 3. Quick 8-direction open sides check
        int wallHits = 0;
        for (int[] dir : WALL_DIRS_8) {
            int dx = dir[0], dz = dir[1], maxDist = dir[2];
            for (int dist = 1; dist <= maxDist; dist++) {
                cursor.set(head.getX() + dx * dist, head.getY(), head.getZ() + dz * dist);
                if (!level.isLoaded(cursor)) break; // never treat unloaded chunks as shelter walls!
                if (isSolidWallBlock(level.getBlockState(cursor))) {
                    wallHits++;
                    break;
                }
            }
        }
        data.cachedOpenSides = 1.0 - (wallHits / 8.0) * 0.85;

        // Skip full BFS when truly outdoors
        if (roofHits < 5 && !tallUnderground) {
            extra.resetRoomSets();
            data.shelterKind = leafHits >= 3 ? ShelterKind.TREE_SHADE
                    : (roofHits >= 2 ? ShelterKind.OVERHANG : ShelterKind.OPEN);
            data.cachedRoomVolume = 64;
            data.cachedShelter = data.shelterKind == ShelterKind.OVERHANG ? 0.32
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

        // 4. Horizontal-first 3D BFS flood-fill (max 320 air blocks)
        LongOpenHashSet visited = new LongOpenHashSet(MAX_BFS_AIR + 64);
        LongOpenHashSet roomAir = new LongOpenHashSet(MAX_BFS_AIR + 16);
        LongOpenHashSet roomBorders = new LongOpenHashSet(256);
        LongArrayFIFOQueue queue = new LongArrayFIFOQueue(160);

        long startKey = BlockPos.asLong(head.getX(), head.getY(), head.getZ());
        visited.add(startKey);
        roomAir.add(startKey);
        queue.enqueue(startKey);

        int volume = 0;
        int skyLeaks = 0;
        int lowVents = 0;
        int highVents = 0;
        int ventMask = 0; // bit 0=+X, 1=-X, 2=+Z, 3=-Z for cross-ventilation detection!
        int wallFaces = 0;
        int craftedWalls = craftedOverhead;
        int naturalWalls = naturalOverhead;
        int insulWalls = 0;
        int massWalls = 0;
        int metalWalls = metalOverhead;
        int glassWalls = glassRoofHits;
        int coldWalls = 0;
        int partialWalls = roofPartialHits;
        boolean sawOpenDoor = false;
        boolean sawDoorOrGlass = glassRoofHits > 0;
        boolean hitCap = false;
        int escapeMask = 0; // bit 0=+X, 1=-X, 2=+Z, 3=-Z for open porches/bridges!

        double bleedWarm = 0.0;
        double bleedCold = 0.0;
        double bleedSoul = 0.0;

        int originX = head.getX();
        int originY = head.getY();
        int originZ = head.getZ();

        BlockPos.MutableBlockPos beyond = new BlockPos.MutableBlockPos();

        while (!queue.isEmpty()) {
            long curr = queue.dequeueLong();
            int cx = BlockPos.getX(curr);
            int cy = BlockPos.getY(curr);
            int cz = BlockPos.getZ(curr);
            volume++;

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
                    // Track open horizontal escape side if reaching sky-visible exterior air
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
                    // Chunk border: do NOT invent fake solid wall faces!
                    visited.add(nKey);
                    continue;
                }

                BlockState ns = level.getBlockState(cursor);

                // Permeable grilles (fences / iron bars / copper grates): only count as exterior vents
                // if the block on the far side actually escapes to open sky/exterior air!
                if (isPermeableGrille(ns)) {
                    visited.add(nKey);
                    roomBorders.add(nKey);
                    beyond.set(nx + dir.getStepX(), ny + dir.getStepY(), nz + dir.getStepZ());
                    boolean connectsOutside = false;
                    if (level.isLoaded(beyond)) {
                        BlockState bs = level.getBlockState(beyond);
                        boolean skyBeyond = hasSky && (level.canSeeSky(beyond) || level.getBrightness(LightLayer.SKY, beyond) >= 13);
                        boolean passBeyond = isBfsPassable(bs);
                        if (skyBeyond && passBeyond) {
                            connectsOutside = true;
                        } else if (!hasSky && passBeyond && !roomAir.contains(BlockPos.asLong(beyond.getX(), beyond.getY(), beyond.getZ()))) {
                            connectsOutside = true;
                        }
                    }
                    if (connectsOutside) {
                        if (ny > originY) highVents++;
                        else lowVents++;
                        ventMask |= horizBit(nx - originX, nz - originZ);
                        if (hasSky && level.canSeeSky(beyond)) {
                            skyLeaks++;
                            escapeMask |= horizBit(nx - originX, nz - originZ);
                        }
                    }
                    continue;
                }

                // Open doors / trapdoors / fence gates: real exterior leak + adjacent-room heat/cold bleed probe!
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
                    // Adjacent-room bleed probe (1..3 blocks beyond the open threshold)
                    if (dir.getAxis().isHorizontal()) {
                        for (int step = 1; step <= 3; step++) {
                            beyond.set(nx + dir.getStepX() * step, ny, nz + dir.getStepZ() * step);
                            if (!level.isLoaded(beyond)) break;
                            BlockState bs = level.getBlockState(beyond);
                            if (bs.isAir()) continue;
                            byte mbk = classifyBlock(bs.getBlock(), bs);
                            if (isSoulBlockSafe(bs.getBlock(), bs, mbk)) {
                                if (mbk != BK_SOUL_CAMPFIRE || isLitCampfire(bs)) {
                                    bleedSoul = Math.max(bleedSoul, 2.2 / step);
                                }
                            } else if (isLitHeatBlock(bs)) {
                                double str = (mbk == BK_LAVA || mbk == BK_LAVA_CAULDRON) ? 4.8 : (mbk == BK_CAMPFIRE ? 3.8 : 2.6);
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

                // Interior furniture & decorative fountains add to volume WITHOUT leaking BFS through walls!
                if (isVolumeOnlyInteriorProp(ns)) {
                    visited.add(nKey);
                    roomBorders.add(nKey);
                    volume++;
                    if (ns.is(BlockTags.DOORS) || ns.is(BlockTags.TRAPDOORS)) sawDoorOrGlass = true;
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
                    if (ns.is(BlockTags.DOORS) || ns.is(BlockTags.TRAPDOORS) || isGlassBlock(ns)) {
                        sawDoorOrGlass = true;
                    }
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

        extra.debugBfsVolumeRaw = volume;
        int escapeSides = Integer.bitCount(escapeMask);
        extra.openEscapeSides = escapeSides;
        extra.doorBleedWarm = Math.min(4.0, bleedWarm * 0.38);
        extra.doorBleedCold = Math.min(2.6, bleedCold * 0.38);
        extra.doorBleedSoul = Math.min(2.4, bleedSoul * 0.38);

        data.cachedRoomVolume = Math.max(4, volume);
        data.cachedOpenDoor = sawOpenDoor;
        data.cachedHasDoorOrGlass = sawDoorOrGlass;

        int totalVents = lowVents + highVents + roofVentHits;
        double safeFaces = Math.max(1.0, wallFaces);
        double naturalRatio = (craftedWalls + naturalWalls) == 0 ? 0.0
                : naturalWalls / (double) (craftedWalls + naturalWalls);

        boolean hasPlacedLights = data.cachedTorch || data.cachedCandle || data.cachedCampfireProx > 0.1
                || data.cachedFurnace || data.cachedSmoker || data.cachedStoveProx > 0.1;

        // Classify shelter — open porches / docks (>=2 horizontal sky escapes + hitCap) stay OVERHANG!
        ShelterKind kind;
        if (tallUnderground && naturalRatio >= 0.72 && craftedWalls <= 2 && !sawDoorOrGlass) {
            kind = ShelterKind.CAVE;
        } else if (hitCap && escapeSides >= 2 && !(naturalRatio >= 0.80 && !sawDoorOrGlass)) {
            kind = ShelterKind.OVERHANG;
        } else if (hitCap) {
            kind = (naturalRatio >= 0.80 && craftedWalls == 0 && !sawDoorOrGlass)
                    ? ShelterKind.CAVE : ShelterKind.LARGE_HALL;
        } else if (naturalRatio >= 0.80 && craftedWalls == 0 && !sawDoorOrGlass && !hasPlacedLights) {
            kind = ShelterKind.CAVE;
        } else {
            kind = ShelterKind.INDOORS;
        }

        data.shelterKind = kind;
        data.cachedGlassWallRatio = Mth.clamp(glassWalls / safeFaces, 0.0, 1.0);
        data.cachedThermalMass = Mth.clamp(massWalls / safeFaces, 0.0, 1.0);
        data.cachedColdWallBleed = Mth.clamp(coldWalls / safeFaces, 0.0, 1.0);
        extra.metalWallRatio = Mth.clamp(metalWalls / safeFaces, 0.0, 1.0);

        // Insulation: wool/wood/hay high; stone mass moderate; glass & metal sheds conduct fast!
        double insulRaw = 0.52
                + (insulWalls / safeFaces) * 0.44
                + (massWalls / safeFaces) * 0.18
                - data.cachedGlassWallRatio * 0.28
                - extra.metalWallRatio * 0.26
                - data.cachedColdWallBleed * 0.22;
        data.cachedInsulationFactor = Mth.clamp(insulRaw, 0.22, 1.05);

        // Opening leak & cross-ventilation (opposite walls N+S or E+W flush stuffiness ~42% faster!)
        boolean crossVent = ((ventMask & 0b0011) == 0b0011) || ((ventMask & 0b1100) == 0b1100);
        double heightVentBoost = avgCeiling > 3.5 ? Mth.clamp(1.0 + (avgCeiling - 3.0) * 0.075, 1.0, 1.38) : 1.0;
        extra.crossVentMult = (crossVent ? 1.42 : 1.0) * heightVentBoost;

        double leakBase = (skyLeaks * 0.11) + (lowVents * 0.08) + (highVents * 0.09)
                + (partialWalls * 0.020) + (hitCap && kind != ShelterKind.CAVE ? 0.18 : 0.0)
                + (kind == ShelterKind.OVERHANG ? escapeSides * 0.12 : 0.0);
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
            case OVERHANG -> 0.34 - Math.max(0, escapeSides - 2) * 0.05;
            default -> 0.0;
        };
        data.cachedShelter = Mth.clamp(shelterBase, 0.22, 0.92);

        if (kind == ShelterKind.INDOORS || kind == ShelterKind.LARGE_HALL || kind == ShelterKind.CAVE) {
            extra.roomAirSet = roomAir;
            extra.roomBorderSet = roomBorders;
            extra.roomOrigin = head.immutable();
            extra.hasRoomMembership = true;
        } else {
            extra.roomAirSet = null;
            extra.roomBorderSet = null;
            extra.roomOrigin = null;
            extra.hasRoomMembership = false;
        }
    }

    private static int horizBit(int dx, int dz) {
        if (Math.abs(dx) >= Math.abs(dz)) return dx >= 0 ? 0b0001 : 0b0010;
        return dz >= 0 ? 0b0100 : 0b1000;
    }

    // ==================== EXACT 3D DDA VOXEL RAYCAST OCCLUSION ====================

    private static void occlusionFactor(ServerLevel level, BlockPos center, int bx, int by, int bz,
                                        double dist, OcclusionResult out) {
        if (!TemperatureConfig.COMMON.enableWallOcclusion.get() || dist <= 1.45) {
            out.factor = 1.0;
            out.hitGlass = false;
            return;
        }
        double torso = marchDdaRay(level, center.getX() + 0.5, center.getY() + 0.85, center.getZ() + 0.5,
                bx + 0.5, by + 0.5, bz + 0.5, bx, by, bz, out);
        boolean glassT = out.hitGlass;
        double eye = marchDdaRay(level, center.getX() + 0.5, center.getY() + 1.45, center.getZ() + 0.5,
                bx + 0.5, by + 0.5, bz + 0.5, bx, by, bz, out);
        boolean glassE = out.hitGlass;

        out.factor = Math.max(torso, eye);
        // Considered safely behind glass only when the strongest unblocked path passed through glass
        out.hitGlass = (torso >= eye) ? glassT : glassE;
    }

    /**
     * Exact bounded Amanatides & Woo 3D voxel traversal (zero allocations, zero diagonal wall leaks!).
     * Glass blocks infrared radiant heat gently (~0.46) while sunlight greenhouse still warms rooms.
     */
    private static double marchDdaRay(ServerLevel level, double ox, double oy, double oz,
                                      double tx, double ty, double tz,
                                      int bx, int by, int bz, OcclusionResult out) {
        out.hitGlass = false;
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

        for (int iter = 0; iter < 12; iter++) {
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
                mult *= 0.46; // glass stops intense IR heat while keeping cozy glow
                out.hitGlass = true;
            } else if (isPartialSolid(s)) {
                mult *= 0.70;
            } else if (s.getFluidState().is(FluidTags.WATER)) {
                mult *= 0.65;
            } else if (s.blocksMotion()) {
                mult *= 0.32;
            }
            if (mult <= 0.08) return 0.08;
        }
        return mult;
    }

    // ==================== LIT HEAT CHECKS & RAIN-CAPPED / OFFSET CHIMNEYS ====================

    private static boolean isLitCampfire(BlockState s) {
        return s.getBlock() instanceof CampfireBlock
                && s.hasProperty(CampfireBlock.LIT) && s.getValue(CampfireBlock.LIT)
                && (!s.hasProperty(CampfireBlock.WATERLOGGED) || !s.getValue(CampfireBlock.WATERLOGGED));
    }

    /**
     * Checks chimney flues up to 14 blocks: allows rain-capped chimneys (slab/trapdoor cap
     * directly over the flue with open sides) and 1-block horizontal offset smoke hoods!
     */
    private static boolean hasOpenChimneyFlue(ServerLevel level, BlockPos firePos) {
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos side = new BlockPos.MutableBlockPos();
        int curX = firePos.getX();
        int curZ = firePos.getZ();
        boolean offsetUsed = false;

        for (int dy = 1; dy <= 14; dy++) {
            m.set(curX, firePos.getY() + dy, curZ);
            if (!level.isLoaded(m)) return false;
            if (level.canSeeSky(m)) return true;

            BlockState s = level.getBlockState(m);
            if (s.isAir() || isVentBlock(s)) continue;

            // Rain-cap check: slab/trapdoor/solid cap above open smoke exit on 2+ sides!
            if (dy >= 2) {
                int openSideExits = 0;
                for (int[] d : WALL_DIRS_4) {
                    side.set(curX + d[0], firePos.getY() + dy - 1, curZ + d[1]);
                    if (level.isLoaded(side)) {
                        BlockState ss = level.getBlockState(side);
                        if ((ss.isAir() || isVentBlock(ss)) && level.canSeeSky(side)) {
                            openSideExits++;
                        }
                    }
                }
                if (openSideExits >= 1 && (isPartialSolid(s) || s.is(BlockTags.TRAPDOORS) || s.is(BlockTags.CAMPFIRES))) {
                    return true;
                }
            }

            // Allow one 1-block horizontal smoke-hood/baffle offset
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
            if (p.getName().equals("blaze")) {
                return String.valueOf(s.getValue(p)).toLowerCase(Locale.ROOT);
            }
        }
        return "none";
    }

    /** Option A: Soul Fire & Soul Campfire are EXCLUDED because they cool rather than heat! */
    public static boolean isLitHeatBlock(BlockState s) {
        Block b = s.getBlock();
        byte bk = classifyBlock(b, s);
        if (isSoulBlockSafe(b, s, bk)) return false;
        if (isFurnaceLike(b, bk)) {
            return s.hasProperty(BlockStateProperties.LIT) && s.getValue(BlockStateProperties.LIT);
        }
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

    // ==================== RADIANT, WATTAGE, SAUNA & ROOM-GATED COMFORT SCAN ====================

    private static int updateNearbyBlocks(ServerLevel level, BlockPos center, boolean ultraWarm,
                                          TemperatureData.PlayerTempData data, RoomExtra extra) {
        double mildSum = 0.0, domesticSum = 0.0, strongSum = 0.0, lavaSum = 0.0, coldSum = 0.0, soulColdSum = 0.0;
        double watts = 0.0;
        double smokeWatts = 0.0;
        double campProx = 0.0, soulProx = 0.0, stoveProx = 0.0, lavaProx = 0.0, openFireProx = 0.0, magmaProx = 0.0;
        double bestLavaWeight = 0.0;
        boolean bestLavaBehindGlass = false;

        boolean sawFurn = false, sawBlast = false, sawSmok = false, sawBrew = false, sawCandle = false, sawTorch = false;
        boolean sawBlaze = false, sawSteam = false, sawHeatingCask = false, sawIceCrate = false, sawSkillet = false;
        boolean sawChimney = false, sawChimneyBurner = false, sawPortal = false, sawBed = false, sawLitHeat = false;
        boolean sawWaterForSauna = false, sawWetSponge = false, sawJukeboxPlaying = false;
        int cozyDecor = 0;
        int amethystCount = 0;
        int comfortMask = 0;
        int rayCount = 0;

        OcclusionResult occRes = new OcclusionResult();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos below = new BlockPos.MutableBlockPos();
        boolean checkRoomMembership = extra.hasRoomMembership;

        for (int dx = -4; dx <= 4; dx++) {
            for (int dy = -2; dy <= 4; dy++) {
                for (int dz = -4; dz <= 4; dz++) {
                    double distSq = dx * dx + dy * dy + dz * dz;
                    if (distSq > 25.0) continue; // fast corner reject before chunk/block lookup!

                    int bx = center.getX() + dx;
                    int by = center.getY() + dy;
                    int bz = center.getZ() + dz;
                    cursor.set(bx, by, bz);
                    if (!level.isLoaded(cursor)) continue;
                    BlockState state = level.getBlockState(cursor);
                    if (state.isAir()) continue;

                    double dist = Math.sqrt(distSq);
                    Block b = state.getBlock();
                    boolean inSameRoom = !checkRoomMembership || extra.isInsideOrBorder(bx, by, bz);

                    // Sauna water MUST be in the same room (no underground lake bleeding through stone!)
                    if (inSameRoom && dist <= 4.5 && (state.is(Blocks.WATER_CAULDRON)
                            && state.hasProperty(LayeredCauldronBlock.LEVEL)
                            && state.getValue(LayeredCauldronBlock.LEVEL) >= 1
                            || state.getFluidState().is(FluidTags.WATER))) {
                        sawWaterForSauna = true;
                    }

                    byte bk = classifyBlock(b, state);
                    if (bk == BK_INERT && !isFurnaceLike(b, bk)) continue;

                    // Modded Soul campfire / torch / lantern safety (Option A!)
                    boolean soulSafe = isSoulBlockSafe(b, state, bk);

                    // Comfort blocks require same-room membership so neighboring rooms never leak!
                    if (bk == BK_BED) {
                        if (inSameRoom) { sawBed = true; comfortMask |= CB_BED; }
                        continue;
                    }
                    if (bk == BK_COZY_DECOR) {
                        if (inSameRoom) { cozyDecor++; comfortMask |= CB_SOFT_FLOOR; }
                        continue;
                    }
                    if (bk == BK_COMFORT_BOOK) {
                        if (inSameRoom) { cozyDecor++; comfortMask |= CB_BOOKS; }
                        continue;
                    }
                    if (bk == BK_COMFORT_GREENERY) {
                        if (inSameRoom) { cozyDecor++; comfortMask |= CB_GREENERY; }
                        continue;
                    }
                    if (bk == BK_COMFORT_TABLE) {
                        if (inSameRoom) { comfortMask |= CB_TABLE; }
                        continue;
                    }
                    if (bk == BK_COMFORT_DECOR) {
                        if (inSameRoom) { cozyDecor++; comfortMask |= CB_DECOR_MUSIC; }
                        continue;
                    }
                    if (bk == BK_JUKEBOX) {
                        if (inSameRoom && state.hasProperty(JukeboxBlock.HAS_RECORD) && state.getValue(JukeboxBlock.HAS_RECORD)) {
                            sawJukeboxPlaying = true;
                            comfortMask |= CB_DECOR_MUSIC;
                        }
                        continue;
                    }
                    if (bk == BK_AMETHYST) { amethystCount++; continue; }
                    if (bk == BK_WET_SPONGE) {
                        if (inSameRoom && dist <= 3.2) sawWetSponge = true;
                        continue;
                    }

                    occlusionFactor(level, center, bx, by, bz, dist, occRes);
                    rayCount++;
                    double occ = occRes.factor;
                    boolean hitGlass = occRes.hitGlass;

                    double dyHeat = center.getY() - by;
                    double plume = dyHeat > 0 ? (1.0 + Math.min(0.85, dyHeat * 0.35)) : (dyHeat < -1 ? 0.80 : 1.0);
                    double falloff = (1.0 / (1.0 + dist * 0.58)) * occ;
                    double prox = Mth.clamp(1.0 - dist / 4.6, 0.0, 1.0) * occ;
                    double wattOcc = inSameRoom ? occ : (occ * 0.25);

                    // Modded Soul overrides before switch
                    if (soulSafe) {
                        if (bk == BK_SOUL_CAMPFIRE || (bk == BK_CAMPFIRE)) {
                            if (isLitCampfire(state)) {
                                soulColdSum += 8.5 * falloff;
                                soulProx = Math.max(soulProx, prox);
                            }
                        } else if (bk == BK_SOUL_FIRE || bk == BK_FIRE) {
                            soulColdSum += 7.2 * falloff;
                            soulProx = Math.max(soulProx, prox);
                        } else {
                            soulColdSum += 2.6 * falloff;
                            soulProx = Math.max(soulProx, prox * 0.55);
                        }
                        continue;
                    }

                    // Modded AbstractFurnaceBlock safety
                    if (bk == BK_INERT && isFurnaceLike(b, bk)) {
                        if (state.hasProperty(BlockStateProperties.LIT) && state.getValue(BlockStateProperties.LIT)) {
                            domesticSum += 4.2 * falloff * plume;
                            watts += 4.2 * wattOcc;
                            smokeWatts += 4.2 * wattOcc;
                            sawFurn = true;
                            sawLitHeat = true;
                            if (inSameRoom) comfortMask |= CB_HEARTH;
                            if (!sawChimney && hasOpenChimneyFlue(level, cursor)) {
                                sawChimney = true;
                                sawChimneyBurner = true;
                            }
                        }
                        continue;
                    }

                    switch (bk) {
                        case BK_LAVA -> {
                            lavaSum += 15.5 * falloff * plume;
                            watts += 14.0 * wattOcc;
                            smokeWatts += 12.0 * wattOcc;
                            double lp = Mth.clamp(prox * (dyHeat > 0 ? 1.25 : 1.0), 0.0, 1.0);
                            lavaProx = Math.max(lavaProx, lp);
                            if (lp > bestLavaWeight) {
                                bestLavaWeight = lp;
                                bestLavaBehindGlass = hitGlass;
                            }
                            sawLitHeat = true;
                        }
                        case BK_LAVA_CAULDRON -> {
                            lavaSum += 8.5 * falloff * plume;
                            watts += 7.5 * wattOcc;
                            smokeWatts += 6.5 * wattOcc;
                            double lp = prox * 0.72;
                            lavaProx = Math.max(lavaProx, lp);
                            if (lp > bestLavaWeight) {
                                bestLavaWeight = lp;
                                bestLavaBehindGlass = hitGlass;
                            }
                            sawLitHeat = true;
                        }
                        case BK_RESPAWN_ANCHOR -> {
                            if (state.hasProperty(RespawnAnchorBlock.CHARGE) && state.getValue(RespawnAnchorBlock.CHARGE) > 0) {
                                mildSum += 2.6 * falloff;
                                watts += 1.6 * wattOcc;
                            }
                        }
                        case BK_CAMPFIRE -> {
                            if (isLitCampfire(state)) {
                                strongSum += 12.2 * falloff * plume;
                                watts += 9.5 * wattOcc;
                                smokeWatts += 9.5 * wattOcc;
                                campProx = Math.max(campProx, prox);
                                sawLitHeat = true;
                                if (inSameRoom) comfortMask |= CB_HEARTH;
                                if (!sawChimney && hasOpenChimneyFlue(level, cursor)) {
                                    sawChimney = true;
                                    sawChimneyBurner = true;
                                }
                            }
                        }
                        case BK_FIRE -> {
                            strongSum += 10.5 * falloff * plume;
                            watts += 8.5 * wattOcc;
                            smokeWatts += 8.5 * wattOcc;
                            openFireProx = Math.max(openFireProx, prox);
                            sawLitHeat = true;
                        }
                        case BK_MAGMA -> {
                            strongSum += 5.8 * falloff * plume;
                            watts += 4.2 * wattOcc;
                            smokeWatts += 2.0 * wattOcc;
                            magmaProx = Math.max(magmaProx, prox);
                        }
                        case BK_BURNT_HOT, BK_HEAT_TAG, BK_EXTRA_HEAT -> {
                            strongSum += 9.5 * falloff * plume;
                            watts += 7.5 * wattOcc;
                            smokeWatts += 7.0 * wattOcc;
                            openFireProx = Math.max(openFireProx, prox * 0.85);
                            sawLitHeat = true;
                            if (inSameRoom) comfortMask |= CB_HEARTH;
                            if (!sawChimney && hasOpenChimneyFlue(level, cursor)) {
                                sawChimney = true;
                                sawChimneyBurner = true;
                            }
                        }
                        case BK_BLAZE_BURNER -> {
                            String bl = getBlazeBurnerLevel(state);
                            if (bl.equals("seething")) {
                                strongSum += 13.0 * falloff * plume;
                                watts += 11.0 * wattOcc;
                                smokeWatts += 11.0 * wattOcc;
                                sawBlaze = true; sawLitHeat = true;
                                if (inSameRoom) comfortMask |= CB_HEARTH;
                                stoveProx = Math.max(stoveProx, prox * 0.9);
                                if (!sawChimney && hasOpenChimneyFlue(level, cursor)) {
                                    sawChimney = true; sawChimneyBurner = true;
                                }
                            } else if (bl.equals("kindled")) {
                                domesticSum += 8.5 * falloff * plume;
                                watts += 7.0 * wattOcc;
                                smokeWatts += 7.0 * wattOcc;
                                sawBlaze = true; sawLitHeat = true;
                                if (inSameRoom) comfortMask |= CB_HEARTH;
                                stoveProx = Math.max(stoveProx, prox * 0.9);
                            } else if (bl.equals("fading")) {
                                domesticSum += 3.5 * falloff;
                                watts += 2.8 * wattOcc;
                                smokeWatts += 2.0 * wattOcc;
                                sawBlaze = true; sawLitHeat = true;
                            }
                        }
                        case BK_STEAM_ENGINE -> {
                            domesticSum += 5.0 * falloff * plume;
                            watts += 5.5 * wattOcc;
                            smokeWatts += 3.0 * wattOcc;
                            sawSteam = true; sawLitHeat = true;
                        }
                        case BK_HEATING_CASK -> {
                            domesticSum += 4.8 * falloff;
                            watts += 4.5 * wattOcc;
                            smokeWatts += 2.5 * wattOcc;
                            sawHeatingCask = true; sawLitHeat = true;
                            if (inSameRoom) comfortMask |= CB_HEARTH;
                            stoveProx = Math.max(stoveProx, prox * 0.8);
                        }
                        case BK_COOKING_POT -> {
                            below.set(bx, by - 1, bz);
                            if (level.isLoaded(below) && isLitHeatBlock(level.getBlockState(below))) {
                                domesticSum += 3.4 * falloff;
                                watts += 3.0 * wattOcc;
                                smokeWatts += 1.2 * wattOcc;
                                stoveProx = Math.max(stoveProx, prox * 0.85);
                                sawLitHeat = true;
                                if (inSameRoom) comfortMask |= CB_TABLE;
                            }
                        }
                        case BK_SKILLET -> {
                            below.set(bx, by - 1, bz);
                            if (level.isLoaded(below) && isLitHeatBlock(level.getBlockState(below))) {
                                domesticSum += 3.0 * falloff;
                                watts += 2.4 * wattOcc;
                                smokeWatts += 1.0 * wattOcc;
                                sawSkillet = true; sawLitHeat = true;
                                if (inSameRoom) comfortMask |= CB_TABLE;
                            }
                        }
                        case BK_STOVE -> {
                            if (!state.hasProperty(BlockStateProperties.LIT) || state.getValue(BlockStateProperties.LIT)) {
                                domesticSum += 5.0 * falloff * plume;
                                watts += 5.2 * wattOcc;
                                smokeWatts += 4.8 * wattOcc;
                                stoveProx = Math.max(stoveProx, prox * 0.9);
                                sawLitHeat = true;
                                if (inSameRoom) comfortMask |= CB_HEARTH;
                                if (!sawChimney && hasOpenChimneyFlue(level, cursor)) {
                                    sawChimney = true; sawChimneyBurner = true;
                                }
                            }
                        }
                        case BK_FURNACE -> {
                            if (state.hasProperty(BlockStateProperties.LIT) && state.getValue(BlockStateProperties.LIT)) {
                                double fBase = b == Blocks.BLAST_FURNACE ? 5.8 : (b == Blocks.SMOKER ? 4.4 : 4.2);
                                double fWatt = b == Blocks.BLAST_FURNACE ? 6.5 : 4.2;
                                domesticSum += fBase * falloff * plume;
                                watts += fWatt * wattOcc;
                                smokeWatts += fWatt * wattOcc;
                                if (b == Blocks.FURNACE) sawFurn = true;
                                if (b == Blocks.BLAST_FURNACE) sawBlast = true;
                                if (b == Blocks.SMOKER) sawSmok = true;
                                sawLitHeat = true;
                                if (inSameRoom) comfortMask |= CB_HEARTH;
                                if (!sawChimney && hasOpenChimneyFlue(level, cursor)) {
                                    sawChimney = true; sawChimneyBurner = true;
                                }
                            }
                        }
                        case BK_BREWING -> {
                            boolean active = (state.hasProperty(BrewingStandBlock.HAS_BOTTLE[0]) && state.getValue(BrewingStandBlock.HAS_BOTTLE[0]))
                                    || (state.hasProperty(BrewingStandBlock.HAS_BOTTLE[1]) && state.getValue(BrewingStandBlock.HAS_BOTTLE[1]))
                                    || (state.hasProperty(BrewingStandBlock.HAS_BOTTLE[2]) && state.getValue(BrewingStandBlock.HAS_BOTTLE[2]));
                            if (active) {
                                mildSum += 2.0 * falloff;
                                watts += 1.6 * wattOcc;
                                sawBrew = true;
                            }
                        }
                        case BK_CANDLE -> {
                            if (state.hasProperty(BlockStateProperties.LIT) && state.getValue(BlockStateProperties.LIT)) {
                                mildSum += 1.5 * falloff;
                                watts += 0.9 * wattOcc;
                                sawCandle = true;
                                if (inSameRoom) comfortMask |= CB_WARM_LIGHT;
                            }
                        }
                        case BK_MILD_TORCH, BK_MILD_TAG, BK_EXTRA_MILD -> {
                            if (isJackOLantern(b)) {
                                // Carved pumpkin lantern glows softly like a mild lamp, not a blazing wall torch!
                                mildSum += 0.85 * falloff;
                                watts += 0.45 * wattOcc;
                            } else {
                                mildSum += 2.4 * falloff;
                                watts += 1.35 * wattOcc;
                                sawTorch = true;
                                if (inSameRoom && (b == Blocks.LANTERN || BuiltInRegistries.BLOCK.getKey(b).getPath().contains("lantern"))) {
                                    comfortMask |= CB_WARM_LIGHT;
                                }
                            }
                        }
                        case BK_MILD_LAMP -> {
                            boolean lit = !state.hasProperty(BlockStateProperties.LIT) || state.getValue(BlockStateProperties.LIT);
                            if (lit) {
                                mildSum += 0.55 * falloff;
                                watts += 0.35 * wattOcc;
                            }
                        }
                        case BK_NETHER_PORTAL -> {
                            if (ultraWarm) {
                                coldSum += 2.2 * falloff;
                                watts -= 1.0 * wattOcc;
                            } else {
                                mildSum += 2.0 * falloff;
                                watts += 1.0 * wattOcc;
                            }
                            sawPortal = true;
                        }
                        case BK_SNOW_BLOCK -> {
                            coldSum += 1.8 * falloff;
                            watts -= 1.0 * wattOcc;
                        }
                        case BK_ICE -> {
                            coldSum += 3.0 * falloff;
                            watts -= 1.8 * wattOcc;
                        }
                        case BK_PACKED_ICE -> {
                            coldSum += 4.2 * falloff;
                            watts -= 2.6 * wattOcc;
                        }
                        case BK_BLUE_ICE -> {
                            coldSum += 5.6 * falloff;
                            watts -= 3.8 * wattOcc;
                        }
                        case BK_POWDER_SNOW, BK_POWDER_SNOW_CAULDRON -> {
                            coldSum += 4.5 * falloff;
                            watts -= 2.4 * wattOcc;
                        }
                        case BK_ICE_CRATE -> {
                            coldSum += 5.0 * falloff;
                            watts -= 3.2 * wattOcc;
                            sawIceCrate = true;
                        }
                        case BK_COLD_TAG, BK_EXTRA_COLD -> {
                            coldSum += 4.5 * falloff;
                            watts -= 2.5 * wattOcc;
                        }
                        default -> {}
                    }
                }
            }
        }

        // Fold open-doorway adjacent-room heat/cold/soul bleed gently into radiant totals
        domesticSum += extra.doorBleedWarm;
        coldSum += extra.doorBleedCold;
        soulColdSum += extra.doorBleedSoul;

        data.rawMildSum = Math.min(mildSum, 28.0);
        data.rawDomesticSum = domesticSum;
        data.rawStrongSum = strongSum;
        data.rawLavaSum = lavaSum;
        data.rawColdSum = coldSum;
        data.rawSoulColdSum = soulColdSum;
        data.roomTotalWatts = watts;
        extra.smokeWatts = smokeWatts;
        extra.lavaBehindGlass = bestLavaBehindGlass;
        extra.chimneyFromBurner = sawChimneyBurner;
        extra.debugOcclusionRays = rayCount;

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
        data.cachedBedNearby = sawBed;
        data.cachedCozyDecorCount = cozyDecor;
        data.cachedWetSponge = sawWetSponge;
        data.cachedJukeboxPlaying = sawJukeboxPlaying;
        data.cachedAmethystGeode = amethystCount >= 4;

        boolean enclosed = data.shelterKind == ShelterKind.INDOORS || data.shelterKind == ShelterKind.LARGE_HALL;
        boolean warmForSauna = sawHeatingCask || campProx > 0.15 || magmaProx > 0.15 || sawSteam || (lavaProx > 0.15 && lavaProx < 0.55);
        data.cachedSauna = TemperatureConfig.COMMON.enableSauna.get()
                && enclosed && !ultraWarm && (sawWaterForSauna || data.cachedInWaterCauldron) && warmForSauna;

        return comfortMask;
    }

    // ==================== ENTITY AURA SCAN (ROOM-AWARE + COZY/AQUATIC MOBS) ====================

    private static void scanNearbyEntities(ServerPlayer player, ServerLevel level, BlockPos pos,
                                           boolean inWater, TemperatureData.PlayerTempData data, RoomExtra extra) {
        AABB box = new AABB(pos).inflate(5.0);
        data.cachedNearbyPlayers = level.getEntitiesOfClass(ServerPlayer.class, box,
                p -> p != player && !p.isSpectator()).size();

        boolean anyEnclosed = data.shelterKind == ShelterKind.INDOORS
                || data.shelterKind == ShelterKind.LARGE_HALL
                || data.shelterKind == ShelterKind.CAVE;

        int pets = 0;
        int livestock = 0;
        boolean sleepingFox = false;
        if (anyEnclosed || data.cachedCampfireProx > 0.20) {
            for (Animal a : level.getEntitiesOfClass(Animal.class, box, Animal::isAlive)) {
                BlockPos ap = a.blockPosition();
                if (extra.hasRoomMembership && anyEnclosed && !extra.isInsideOrBorder(ap.getX(), ap.getY(), ap.getZ())) {
                    continue;
                }
                if (a instanceof TamableAnimal ta && ta.isTame()) {
                    // Sitting/resting pets right beside you count warmly
                    pets += ta.isInSittingPose() ? 1 : 1;
                } else if (a instanceof Fox fox && fox.isSleeping()) {
                    sleepingFox = true;
                    pets++;
                } else if (anyEnclosed) {
                    livestock++;
                }
            }
        }
        data.cachedNearbyPets = Math.min(4, pets);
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
        boolean guardianChill = false;
        boolean axolotlCalm = false;

        for (LivingEntity le : level.getEntitiesOfClass(LivingEntity.class, box, e -> e != player && e.isAlive())) {
            double d = Math.max(1.0, Math.sqrt(le.distanceToSqr(player)));
            if (le instanceof Blaze || le instanceof MagmaCube || le instanceof Ghast) {
                mobHeat += 3.2 / d;
            } else if (le instanceof SnowGolem || le instanceof Stray || le instanceof PolarBear) {
                mobCool += 2.6 / d;
            } else if (le instanceof Breeze) {
                mobCool += 1.6 / d;
                mobWind = Math.max(mobWind, 0.55);
            } else if (inWater && (le instanceof Guardian || le instanceof ElderGuardian)) {
                mobCool += (le instanceof ElderGuardian ? 2.2 : 1.1) / d;
                guardianChill = true;
            } else if (inWater && le instanceof Axolotl) {
                axolotlCalm = true;
            }
        }

        data.cachedMobHeat = Math.min(4.5, mobHeat);
        data.cachedMobCool = Math.min(3.5, mobCool);
        data.cachedMobWind = mobWind;
        extra.nearGuardianChill = guardianChill;
        extra.nearAxolotlCalm = axolotlCalm;
    }

    // ==================== DRIPSTONE & WATERFALL MIST ====================

    private static void updateMicroMist(ServerLevel level, BlockPos pos, TemperatureData.PlayerTempData data) {
        boolean drip = false;
        boolean spray = false;
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();

        for (int dy = 2; dy <= 5; dy++) {
            m.set(pos.getX(), pos.getY() + dy, pos.getZ());
            if (!level.isLoaded(m)) break;
            if (level.getBlockState(m).is(Blocks.POINTED_DRIPSTONE)) {
                drip = true;
                break;
            }
        }
        for (int[] d : WALL_DIRS_4) {
            for (int dist = 1; dist <= 2; dist++) {
                m.set(pos.getX() + d[0] * dist, pos.getY() + 1, pos.getZ() + d[1] * dist);
                if (!level.isLoaded(m)) break;
                FluidState fs = level.getFluidState(m);
                if (fs.is(FluidTags.WATER) && !fs.isSource()) {
                    spray = true;
                    break;
                }
            }
            if (spray) break;
        }
        data.cachedDripstoneCool = drip;
        data.cachedWaterfallMist = spray;
    }

    // ==================== CREATE MULTI-FAN COMBINER (FEET+EYE, FAN_TRANSPARENT, STEAM MIST) ====================

    private static boolean isFanTransparent(BlockState s, byte bk) {
        if (s.isAir() || s.is(BlockTags.LEAVES) || s.is(BlockTags.ALL_SIGNS)
                || isPermeableGrille(s) || isOpenThreshold(s) || isIgnoreOverhead(s)) {
            return true;
        }
        if (s.getFluidState().is(FluidTags.WATER)) return true;
        if (bk == BK_COLD_TAG || bk == BK_ICE || bk == BK_PACKED_ICE || bk == BK_BLUE_ICE
                || bk == BK_SNOW_BLOCK || bk == BK_ICE_CRATE || bk == BK_EXTRA_COLD
                || bk == BK_SOUL_CAMPFIRE || bk == BK_SOUL_FIRE || bk == BK_SOUL_LIGHT) {
            return true;
        }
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

    private static void updateCreateFans(ServerLevel level, BlockPos center,
                                         TemperatureData.PlayerTempData data, RoomExtra extra) {
        double heatSum = 0.0;
        double windSum = 0.0;
        int bestKind = 0;
        double bestMag = 0.0;
        boolean anySteamMist = false;

        BlockPos[] origins = {center.above(), center}; // eye-level AND feet-level rays!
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
                            float absRpm = Math.abs(TemperatureCompat.getCreateFanSpeed(level, cursor));
                            if (absRpm >= 4.0f) {
                                boolean sawHot = false;
                                boolean sawWater = false;
                                boolean sawIce = false;
                                boolean sawSoul = false;

                                for (int k = dist - 1; k >= 1; k--) {
                                    mid.setWithOffset(origin, dir.getStepX() * k, dir.getStepY() * k, dir.getStepZ() * k);
                                    if (!level.isLoaded(mid)) continue;
                                    BlockState ms = level.getBlockState(mid);
                                    if (ms.isAir()) continue;
                                    Block mb = ms.getBlock();
                                    byte mbk = classifyBlock(mb, ms);

                                    if (isSoulBlockSafe(mb, ms, mbk)) {
                                        if (mbk != BK_SOUL_CAMPFIRE || isLitCampfire(ms)) {
                                            sawSoul = true;
                                        }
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

                                // Resolve combined catalyst cleanly (Lava/Fire + Water = Warm Steam Mist!)
                                int streamKind;
                                double baseDelta;
                                if (sawHot && sawWater) {
                                    streamKind = 2;
                                    baseDelta = +2.4;
                                    anySteamMist = true;
                                } else if (sawSoul) {
                                    streamKind = 5;
                                    baseDelta = -5.5;
                                } else if (sawHot) {
                                    streamKind = 1;
                                    baseDelta = +7.5;
                                } else if (sawIce) {
                                    streamKind = 3;
                                    baseDelta = -7.0;
                                } else if (sawWater) {
                                    streamKind = 2;
                                    baseDelta = -3.8;
                                } else {
                                    streamKind = 4; // plain breeze
                                    baseDelta = 0.0;
                                }

                                double rpmScale = Mth.clamp(0.65 + (absRpm / 128.0) * 0.55, 0.65, 1.25);
                                double distFalloff = Mth.clamp(1.0 - (dist - 1) * 0.065, 0.52, 1.0);
                                double delta = baseDelta * rpmScale * distFalloff;
                                double fanWind = 0.50 * rpmScale * distFalloff;

                                heatSum += delta;
                                windSum += fanWind;
                                double mag = Math.abs(delta) + (streamKind == 4 ? 0.1 : 0.0);
                                if (mag > bestMag) {
                                    bestMag = mag;
                                    bestKind = streamKind;
                                }
                            }
                        }
                        break;
                    }

                    if (!isFanTransparent(s, bk) && s.blocksMotion()) {
                        break;
                    }
                }
            }
        }

        extra.steamFanMist = anySteamMist;
        data.cachedFanKind = bestKind;
        data.cachedFanHeat = Mth.clamp(heatSum, -14.0, 14.0);
        data.cachedFanWind = Mth.clamp(windSum, 0.0, 1.15);
    }
}
