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
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BrewingStandBlock;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.LayeredCauldronBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;

import java.util.List;
import java.util.Locale;

import static com.foliostemperature.TemperatureCatalog.*;

/**
 * Spatial scanner for Folio's Temperature:
 * - Capped BFS flood-fill room simulator (max 320 air blocks, throttled 40t / >2 blocks / interact)
 * - Roof/slab/stair/trapdoor/door/chimney flue rules (closed trapdoors properly seal!)
 * - Wall insulation, thermal mass (lag/flywheel), glass solar gain & cold ice-wall bleed
 * - High vs low vent detection (Stack Effect)
 * - Wildbound-style 2-high leeward windbreak check
 * - Smooth multi-point occlusion + rising vertical heat plumes
 * - Raw pre-saturation radiant sums & convective room thermal wattage
 * - Create blowing-only multi-fan combining (gated strictly on create loaded)
 * - Floor conduction, water cauldrons, dripstone/waterfall mist, pets & barn livestock
 */
public final class TemperatureRoomScanner {
    private static final int MAX_BFS_AIR = 320;
    private static final int BFS_INTERVAL_TICKS = 40;
    private static final int[][] WALL_DIRS_4 = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
    private static final int[][] WALL_DIRS_8 = {
            {1, 0, 6}, {-1, 0, 6}, {0, 1, 6}, {0, -1, 6},
            {1, 1, 4}, {1, -1, 4}, {-1, 1, 4}, {-1, -1, 4}
    };

    private TemperatureRoomScanner() {}

    public static void scanIfDue(ServerPlayer player, ServerLevel level, BlockPos pos,
                                 boolean inWater, TemperatureData.PlayerTempData data) {
        boolean needsRadiant = data.lastScanPos == null
                || pos.distSqr(data.lastScanPos) > 100.0
                || (player.tickCount + player.getId()) % 10 == 0;
        if (!needsRadiant) return;

        data.lastScanPos = pos.immutable();

        // 1. Radiant & wattage block scan first so placed lights inform starter-dugout classification
        updateNearbyBlocks(level, pos, data);

        // 2. Capped BFS room simulation (throttled independently to 40t / >2 blocks moved / invalidated)
        boolean needsBfs = data.lastBfsPos == null
                || pos.distSqr(data.lastBfsPos) > 4.0
                || (player.tickCount - data.lastBfsTick) >= BFS_INTERVAL_TICKS
                || inWater;
        if (needsBfs) {
            data.lastBfsPos = pos.immutable();
            data.lastBfsTick = player.tickCount;
            updateRoomAndShelter(level, pos, inWater, data);
        }

        // 3. Recompute Home Hearth now that both room kind & block scan are fresh
        boolean enclosed = data.shelterKind == ShelterKind.INDOORS || data.shelterKind == ShelterKind.LARGE_HALL;
        data.cachedHomeHearth = enclosed && data.cachedHasLitHeatSource
                && data.cachedBedNearby && data.cachedCozyDecorCount >= 2;

        // 4. Floor conduction + bison fur check
        BlockState floor = level.isLoaded(pos.below()) ? level.getBlockState(pos.below()) : Blocks.AIR.defaultBlockState();
        BlockState feet = level.isLoaded(pos) ? level.getBlockState(pos) : Blocks.AIR.defaultBlockState();
        data.cachedFloorConduction = TemperatureConfig.COMMON.enableFloorConduction.get()
                ? classifyFloorConduction(floor, feet) : 0.0;
        data.cachedOnBisonFur = false;
        if (TemperatureCompat.isAlexsMobsLoaded()) {
            String f1 = BuiltInRegistries.BLOCK.getKey(floor.getBlock()).getPath();
            String f2 = BuiltInRegistries.BLOCK.getKey(feet.getBlock()).getPath();
            data.cachedOnBisonFur = f1.contains("bison_fur") || f2.contains("bison_fur");
        }

        // 5. Standing inside a filled water cauldron (never lowers fill level!)
        data.cachedInWaterCauldron = feet.is(Blocks.WATER_CAULDRON)
                && feet.hasProperty(LayeredCauldronBlock.LEVEL)
                && feet.getValue(LayeredCauldronBlock.LEVEL) >= 1;

        // 6. Dripstone cooling & waterfall spray check
        updateMicroMist(level, pos, data);

        // 7. Create Encased Fan multi-fan combining (strictly gated on Create loaded + enabled)
        if (TemperatureCompat.isCreateEnabled()) {
            updateCreateFans(level, pos, data);
        } else {
            data.cachedFanKind = 0;
            data.cachedFanHeat = 0.0;
            data.cachedFanWind = 0.0;
        }

        // 8. Tight social & barn warmth entity scan (5-block radius, 10-tick throttled!)
        AABB box = new AABB(pos).inflate(5.0);
        data.cachedNearbyPlayers = level.getEntitiesOfClass(ServerPlayer.class, box,
                p -> p != player && !p.isSpectator()).size();

        boolean anyEnclosed = data.shelterKind == ShelterKind.INDOORS
                || data.shelterKind == ShelterKind.LARGE_HALL
                || data.shelterKind == ShelterKind.CAVE;
        if (anyEnclosed || data.cachedCampfireProx > 0.20) {
            List<Animal> animals = level.getEntitiesOfClass(Animal.class, box, Animal::isAlive);
            int pets = 0;
            int livestock = 0;
            for (Animal a : animals) {
                if (a instanceof TamableAnimal ta && ta.isTame()) pets++;
                else if (anyEnclosed) livestock++;
            }
            data.cachedNearbyPets = Math.min(4, pets);
            data.cachedNearbyLivestock = Math.min(8, livestock);
        } else {
            data.cachedNearbyPets = 0;
            data.cachedNearbyLivestock = 0;
        }
    }

    /** Estimates cold-air pooling in calm deep terrain depressions on clear nights. */
    public static double estimateFrostHollow(ServerLevel level, BlockPos pos) {
        if (!TemperatureConfig.COMMON.enableFrostHollows.get()) return 0.0;
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        int rimCount = 0;
        int myY = pos.getY();
        for (int[] d : WALL_DIRS_4) {
            boolean higherWall = false;
            for (int dist = 3; dist <= 10; dist += 2) {
                m.set(pos.getX() + d[0] * dist, myY + 4, pos.getZ() + d[1] * dist);
                if (!level.isLoaded(m)) break;
                BlockState s = level.getBlockState(m);
                if (s.blocksMotion() && !s.is(BlockTags.LEAVES)) {
                    higherWall = true;
                    break;
                }
            }
            if (higherWall) rimCount++;
        }
        return rimCount >= 4 ? 1.0 : (rimCount == 3 ? 0.5 : 0.0);
    }

    // ==================== BLOCK CLASSIFICATION HELPERS ====================

    private static boolean isIgnoreOverhead(BlockState s) {
        return s.isAir() || s.is(BlockTags.FLOWERS) || s.is(BlockTags.SAPLINGS)
                || s.is(BlockTags.REPLACEABLE) || s.is(BlockTags.CANDLES)
                || s.is(Blocks.SNOW) || s.is(Blocks.TORCH) || s.is(Blocks.WALL_TORCH)
                || s.is(Blocks.LANTERN) || s.is(Blocks.SOUL_LANTERN) || s.is(Blocks.CHAIN)
                || s.is(Blocks.GLOW_LICHEN) || s.is(Blocks.VINE) || s.is(Blocks.COBWEB);
    }

    private static boolean isGlassBlock(BlockState s) {
        if (s.is(C_GLASS_BLOCKS) || s.is(C_GLASS_PANES) || s.is(BlockTags.IMPERMEABLE)) return true;
        String desc = s.getBlock().getDescriptionId();
        return desc.endsWith(".glass") || desc.contains("glass_pane")
                || desc.contains("stained_glass") || desc.contains("tinted_glass");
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

    /** True if air can freely vent through this block (closed doors/trapdoors/gates do NOT vent!). */
    private static boolean isVentBlock(BlockState s) {
        if (s.is(BlockTags.FENCES) || s.is(Blocks.IRON_BARS)) return true;
        return isDoorOpen(s) || isTrapdoorOpen(s) || isFenceGateOpen(s);
    }

    private static boolean isSolidWallBlock(BlockState s) {
        if (s.isAir() || s.is(BlockTags.LEAVES)) return false;
        if (isVentBlock(s)) return false;
        if (s.is(BlockTags.DOORS) || s.is(BlockTags.TRAPDOORS) || s.is(BlockTags.FENCE_GATES)) {
            return true; // Closed door/trapdoor/gate counts as solid seal!
        }
        return s.blocksMotion() || isGlassBlock(s);
    }

    private static boolean isBfsPassable(BlockState s) {
        if (s.isAir() || isIgnoreOverhead(s)) return true;
        if (isVentBlock(s)) return true;
        if (isDoubleSlab(s)) return false;
        if (isGlassBlock(s)) return false;
        return !s.blocksMotion() && s.getFluidState().isEmpty();
    }

    private static boolean isCraftedBlock(BlockState s) {
        if (s.is(BlockTags.PLANKS) || s.is(BlockTags.LOGS) || s.is(BlockTags.WOODEN_SLABS)
                || s.is(BlockTags.WOODEN_STAIRS) || s.is(BlockTags.DOORS) || s.is(BlockTags.TRAPDOORS)
                || s.is(BlockTags.WOOL) || s.is(BlockTags.TERRACOTTA) || s.is(BlockTags.STONE_BRICKS)
                || isGlassBlock(s)) {
            return true;
        }
        Block b = s.getBlock();
        if (b == Blocks.COBBLESTONE || b == Blocks.MOSSY_COBBLESTONE || b == Blocks.BRICKS
                || b == Blocks.COBBLED_DEEPSLATE || b == Blocks.SMOOTH_STONE || b == Blocks.CHISELED_STONE_BRICKS
                || b == Blocks.MUD_BRICKS || b == Blocks.CUT_SANDSTONE || b == Blocks.CRAFTING_TABLE
                || b == Blocks.FURNACE || b == Blocks.BLAST_FURNACE || b == Blocks.SMOKER
                || b == Blocks.CHEST || b == Blocks.BARREL || b == Blocks.BOOKSHELF) {
            return true;
        }
        String d = b.getDescriptionId().toLowerCase(Locale.ROOT);
        return d.contains("brick") || d.contains("plank") || d.contains("concrete")
                || d.contains("polished") || d.contains("tile");
    }

    private static boolean isNaturalRockOrSoil(BlockState s) {
        if (isCraftedBlock(s)) return false;
        if (s.is(BlockTags.BASE_STONE_OVERWORLD) || s.is(BlockTags.BASE_STONE_NETHER)
                || s.is(BlockTags.DIRT) || s.is(BlockTags.SAND) || s.is(BlockTags.SNOW)
                || s.is(BlockTags.ICE) || s.is(C_ORES)) return true;
        Block b = s.getBlock();
        return b == Blocks.GRAVEL || b == Blocks.CLAY || b == Blocks.CALCITE || b == Blocks.DRIPSTONE_BLOCK
                || b == Blocks.TUFF || b == Blocks.BASALT || b == Blocks.SMOOTH_BASALT || b == Blocks.BLACKSTONE
                || b == Blocks.NETHERRACK || b == Blocks.SOUL_SAND || b == Blocks.SOUL_SOIL || b == Blocks.END_STONE
                || b == Blocks.PACKED_ICE || b == Blocks.BLUE_ICE || b == Blocks.SNOW_BLOCK;
    }

    private static boolean isHighInsulationWall(BlockState s) {
        if (s.is(BlockTags.WOOL) || s.is(BlockTags.WOOL_CARPETS) || s.is(BlockTags.PLANKS)
                || s.is(BlockTags.LOGS) || s.is(BlockTags.WOODEN_SLABS) || s.is(Blocks.HAY_BLOCK)
                || s.is(Blocks.MOSS_BLOCK) || s.is(Blocks.BOOKSHELF)) {
            return true;
        }
        if (TemperatureCompat.isAlexsMobsLoaded()) {
            return BuiltInRegistries.BLOCK.getKey(s.getBlock()).getPath().contains("bison_fur");
        }
        return false;
    }

    private static boolean isThermalMassWall(BlockState s) {
        Block b = s.getBlock();
        return s.is(BlockTags.BASE_STONE_OVERWORLD) || s.is(BlockTags.STONE_BRICKS)
                || s.is(BlockTags.TERRACOTTA) || b == Blocks.COBBLESTONE || b == Blocks.DEEPSLATE
                || b == Blocks.BRICKS || b == Blocks.MUD_BRICKS || b == Blocks.SANDSTONE
                || b == Blocks.RED_SANDSTONE || b == Blocks.CUT_SANDSTONE || b == Blocks.OBSIDIAN
                || b == Blocks.BLACKSTONE;
    }

    private static boolean isColdBleedWall(BlockState s) {
        Block b = s.getBlock();
        return b == Blocks.ICE || b == Blocks.PACKED_ICE || b == Blocks.BLUE_ICE
                || b == Blocks.SNOW_BLOCK || b == Blocks.POWDER_SNOW;
    }

    // ==================== CAPPED BFS ROOM SIMULATOR ====================

    private static void updateRoomAndShelter(ServerLevel level, BlockPos pos, boolean inWater,
                                             TemperatureData.PlayerTempData data) {
        if (inWater) {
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

        // 1. 3x3 overhead roof/canopy check
        int roofHits = 0;
        int leafHits = 0;
        int glassRoofHits = 0;
        int roofVentHits = 0;
        int roofPartialHits = 0;
        int craftedOverhead = 0;
        int naturalOverhead = 0;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dy = 1; dy <= 8; dy++) {
                    cursor.set(head.getX() + dx, head.getY() + dy, head.getZ() + dz);
                    if (!level.isLoaded(cursor)) break;
                    BlockState s = level.getBlockState(cursor);
                    if (isIgnoreOverhead(s)) continue;
                    if (s.is(BlockTags.LEAVES)) {
                        leafHits++;
                        break;
                    }
                    if (isVentBlock(s)) {
                        roofVentHits++;
                        break;
                    }
                    if (isSolidWallBlock(s)) {
                        roofHits++;
                        if (isGlassBlock(s)) glassRoofHits++;
                        if (isPartialSolid(s)) roofPartialHits++;
                        if (isCraftedBlock(s)) craftedOverhead++;
                        else if (isNaturalRockOrSoil(s)) naturalOverhead++;
                        break;
                    }
                }
            }
        }

        data.cachedHasShade = leafHits >= 2;
        data.cachedHasRoof = roofHits >= 5;
        data.cachedGlassRoof = Mth.clamp(glassRoofHits / 5.0, 0.0, 1.0);

        // 2. Wildbound-style 2-high directional windbreak check
        int windbreakDirs = 0;
        for (int[] d : WALL_DIRS_4) {
            for (int dist = 1; dist <= 2; dist++) {
                cursor.set(pos.getX() + d[0] * dist, pos.getY(), pos.getZ() + d[1] * dist);
                if (!level.isLoaded(cursor)) break;
                BlockState lo = level.getBlockState(cursor);
                cursor.set(pos.getX() + d[0] * dist, pos.getY() + 1, pos.getZ() + d[1] * dist);
                BlockState hi = level.isLoaded(cursor) ? level.getBlockState(cursor) : Blocks.AIR.defaultBlockState();
                if (isSolidWallBlock(lo) && isSolidWallBlock(hi)) {
                    windbreakDirs++;
                    break;
                }
            }
        }
        data.cachedWindbreakFactor = Mth.clamp(windbreakDirs * 0.22, 0.0, 0.72);

        // 3. Quick 8-direction open sides check (helps classify OPEN/OVERHANG/TREE_SHADE cheaply)
        int wallHits = 0;
        for (int[] dir : WALL_DIRS_8) {
            int dx = dir[0], dz = dir[1], maxDist = dir[2];
            for (int dist = 1; dist <= maxDist; dist++) {
                cursor.set(head.getX() + dx * dist, head.getY(), head.getZ() + dz * dist);
                if (!level.isLoaded(cursor)) { wallHits++; break; }
                BlockState s = level.getBlockState(cursor);
                if (isSolidWallBlock(s)) {
                    wallHits++;
                    break;
                }
            }
        }
        data.cachedOpenSides = 1.0 - (wallHits / 8.0) * 0.85;

        // Skip full BFS when clearly outdoors with no roof
        if (roofHits < 5) {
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

        // 4. Capped 3D BFS flood-fill (max 320 air blocks)
        LongOpenHashSet visited = new LongOpenHashSet(MAX_BFS_AIR + 32);
        LongArrayFIFOQueue queue = new LongArrayFIFOQueue(128);

        long startKey = BlockPos.asLong(head.getX(), head.getY(), head.getZ());
        visited.add(startKey);
        queue.enqueue(startKey);

        int volume = 0;
        int skyLeaks = 0;
        int lowVents = 0;
        int highVents = 0;
        int wallFaces = 0;
        int craftedWalls = craftedOverhead;
        int naturalWalls = naturalOverhead;
        int insulWalls = 0;
        int massWalls = 0;
        int glassWalls = glassRoofHits;
        int coldWalls = 0;
        boolean sawOpenDoor = false;
        boolean sawDoorOrGlass = glassRoofHits > 0;
        boolean hitCap = false;

        int originX = head.getX();
        int originY = head.getY();
        int originZ = head.getZ();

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

            // Limit horizontal/vertical drift so tunnels don't drain entire budget in one line
            for (Direction dir : Direction.values()) {
                int nx = cx + dir.getStepX();
                int ny = cy + dir.getStepY();
                int nz = cz + dir.getStepZ();

                if (Math.abs(nx - originX) > 10 || Math.abs(nz - originZ) > 10 || Math.abs(ny - originY) > 7) {
                    hitCap = true;
                    continue;
                }

                long nKey = BlockPos.asLong(nx, ny, nz);
                if (visited.contains(nKey)) continue;

                cursor.set(nx, ny, nz);
                if (!level.isLoaded(cursor)) {
                    // Unloaded chunk edge counts as sealed wall — never leak fake blizzard wind!
                    wallFaces++;
                    visited.add(nKey);
                    continue;
                }

                BlockState ns = level.getBlockState(cursor);
                if (isVentBlock(ns)) {
                    visited.add(nKey);
                    if (isDoorOpen(ns)) {
                        sawOpenDoor = true;
                        sawDoorOrGlass = true;
                    }
                    if (ny > originY) highVents++;
                    else lowVents++;
                    if (level.canSeeSky(cursor)) skyLeaks++;
                    continue;
                }

                if (isBfsPassable(ns)) {
                    visited.add(nKey);
                    if (dir == Direction.UP && level.canSeeSky(cursor)) {
                        skyLeaks++;
                        highVents++;
                    } else {
                        queue.enqueue(nKey);
                    }
                } else {
                    visited.add(nKey);
                    wallFaces++;
                    if (ns.is(BlockTags.DOORS) || ns.is(BlockTags.TRAPDOORS) || isGlassBlock(ns)) {
                        sawDoorOrGlass = true;
                    }
                    if (isGlassBlock(ns)) glassWalls++;
                    if (isCraftedBlock(ns)) craftedWalls++;
                    else if (isNaturalRockOrSoil(ns)) naturalWalls++;
                    if (isHighInsulationWall(ns)) insulWalls++;
                    if (isThermalMassWall(ns)) massWalls++;
                    if (isColdBleedWall(ns)) coldWalls++;
                }
            }
        }

        data.cachedRoomVolume = Math.max(4, volume);
        data.cachedOpenDoor = sawOpenDoor;
        data.cachedHasDoorOrGlass = sawDoorOrGlass;

        int totalVents = lowVents + highVents + roofVentHits;
        double safeFaces = Math.max(1.0, wallFaces);
        double naturalRatio = (craftedWalls + naturalWalls) == 0 ? 0.0
                : naturalWalls / (double) (craftedWalls + naturalWalls);

        boolean hasPlacedLights = data.cachedTorch || data.cachedCandle || data.cachedCampfireProx > 0.1
                || data.cachedSoulCampfireProx > 0.1 || data.cachedFurnace || data.cachedSmoker
                || data.cachedStoveProx > 0.1;

        ShelterKind kind;
        if (hitCap && (skyLeaks >= 6 || wallHits < 4)) {
            kind = ShelterKind.LARGE_HALL;
        } else if (hitCap) {
            kind = (naturalRatio >= 0.80 && craftedWalls == 0 && !sawDoorOrGlass && !hasPlacedLights)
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

        double insulRaw = 0.52
                + (insulWalls / safeFaces) * 0.42
                + (massWalls / safeFaces) * 0.18
                - data.cachedGlassWallRatio * 0.28
                - data.cachedColdWallBleed * 0.22;
        data.cachedInsulationFactor = Mth.clamp(insulRaw, 0.25, 1.05);

        double leakBase = (skyLeaks * 0.11) + (lowVents * 0.08) + (highVents * 0.09)
                + (roofPartialHits * 0.025) + (hitCap ? 0.18 : 0.0);
        data.cachedOpeningLeak = Mth.clamp(leakBase, 0.0, 1.0);

        double totalVentScore = totalVents == 0 ? 0.0
                : Math.min(1.0, (lowVents * 0.14) + ((highVents + roofVentHits) * 0.26) + (skyLeaks * 0.16));
        data.cachedVentilation = Mth.clamp(totalVentScore + (kind == ShelterKind.LARGE_HALL ? 0.35 : 0.0), 0.0, 1.0);
        data.cachedHighVentRatio = totalVents == 0 ? 0.0
                : Mth.clamp((highVents + roofVentHits) / (double) Math.max(1, totalVents), 0.0, 1.0);

        double shelterBase = switch (kind) {
            case INDOORS -> 0.88 - data.cachedOpeningLeak * 0.28 - data.cachedGlassWallRatio * 0.12;
            case CAVE -> 0.82 - data.cachedOpeningLeak * 0.22;
            case LARGE_HALL -> 0.68 - data.cachedOpeningLeak * 0.20;
            default -> 0.0;
        };
        data.cachedShelter = Mth.clamp(shelterBase, 0.25, 0.92);
    }

    // ==================== SMOOTH MULTI-POINT OCCLUSION ====================

    private static double occlusionFactor(ServerLevel level, BlockPos center, int bx, int by, int bz, double dist) {
        if (!TemperatureConfig.COMMON.enableWallOcclusion.get() || dist <= 1.65) return 1.0;
        double torso = sampleOcclusionRay(level, center.getX() + 0.5, center.getY() + 0.85, center.getZ() + 0.5, bx, by, bz, dist);
        double eye = sampleOcclusionRay(level, center.getX() + 0.5, center.getY() + 1.45, center.getZ() + 0.5, bx, by, bz, dist);
        return Math.max(torso, eye);
    }

    private static double sampleOcclusionRay(ServerLevel level, double ox, double oy, double oz,
                                             int bx, int by, int bz, double dist) {
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        int checks = dist > 3.0 ? 2 : 1;
        double lowest = 1.0;
        for (int c = 1; c <= checks; c++) {
            double f = c / (double) (checks + 1);
            int mx = Mth.floor(Mth.lerp(f, ox, bx + 0.5));
            int my = Mth.floor(Mth.lerp(f, oy, by + 0.5));
            int mz = Mth.floor(Mth.lerp(f, oz, bz + 0.5));
            if (mx == bx && my == by && mz == bz) continue;
            if (mx == Mth.floor(ox) && mz == Mth.floor(oz) && (my == Mth.floor(oy) || my == Mth.floor(oy) - 1)) continue;
            m.set(mx, my, mz);
            if (level.isLoaded(m)) {
                BlockState s = level.getBlockState(m);
                if (s.isAir() || isGlassBlock(s) || isVentBlock(s)) continue;
                if (isPartialSolid(s)) {
                    lowest = Math.min(lowest, 0.70);
                } else if (s.blocksMotion()) {
                    lowest = Math.min(lowest, 0.34);
                }
            }
        }
        return lowest;
    }

    // ==================== LIT HEAT CHECKS & CHIMNEY FLUE ====================

    private static boolean isLitCampfire(BlockState s) {
        return s.getBlock() instanceof CampfireBlock
                && s.hasProperty(CampfireBlock.LIT) && s.getValue(CampfireBlock.LIT)
                && (!s.hasProperty(CampfireBlock.WATERLOGGED) || !s.getValue(CampfireBlock.WATERLOGGED));
    }

    /** Closed trapdoors properly BLOCK the flue! Requires real open air/vent path to sky. */
    private static boolean hasOpenChimneyFlue(ServerLevel level, BlockPos firePos) {
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        for (int dy = 1; dy <= 12; dy++) {
            m.set(firePos.getX(), firePos.getY() + dy, firePos.getZ());
            if (!level.isLoaded(m)) return false;
            if (level.canSeeSky(m)) return true;
            BlockState s = level.getBlockState(m);
            if (s.isAir() || isVentBlock(s)) continue;
            // Closed trapdoors, solid stone, slabs all seal the chimney!
            return false;
        }
        return level.canSeeSky(firePos.above(13));
    }

    private static String getBlazeBurnerLevel(BlockState s) {
        for (Property<?> p : s.getProperties()) {
            if (p.getName().equals("blaze")) {
                return String.valueOf(s.getValue(p)).toLowerCase(Locale.ROOT);
            }
        }
        return "none";
    }

    public static boolean isLitHeatBlock(BlockState s) {
        byte bk = classifyBlock(s.getBlock(), s);
        return switch (bk) {
            case BK_CAMPFIRE -> isLitCampfire(s);
            case BK_FURNACE -> s.hasProperty(BlockStateProperties.LIT) && s.getValue(BlockStateProperties.LIT);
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

    // ==================== RADIANT & THERMAL WATTAGE SCAN ====================

    private static void updateNearbyBlocks(ServerLevel level, BlockPos center, TemperatureData.PlayerTempData data) {
        double mildSum = 0.0, domesticSum = 0.0, strongSum = 0.0, lavaSum = 0.0, coldSum = 0.0;
        double watts = 0.0;
        double campProx = 0.0, soulCampProx = 0.0, stoveProx = 0.0, lavaProx = 0.0, openFireProx = 0.0, magmaProx = 0.0;
        boolean sawFurn = false, sawBlast = false, sawSmok = false, sawBrew = false, sawCandle = false, sawTorch = false;
        boolean sawBlaze = false, sawSteam = false, sawHeatingCask = false, sawIceCrate = false, sawSkillet = false;
        boolean sawChimney = false, sawPortal = false, sawBed = false, sawLitHeat = false;
        int cozyDecor = 0;

        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos below = new BlockPos.MutableBlockPos();

        for (int dx = -4; dx <= 4; dx++) {
            for (int dy = -2; dy <= 3; dy++) {
                for (int dz = -4; dz <= 4; dz++) {
                    int bx = center.getX() + dx;
                    int by = center.getY() + dy;
                    int bz = center.getZ() + dz;
                    cursor.set(bx, by, bz);
                    if (!level.isLoaded(cursor)) continue;
                    BlockState state = level.getBlockState(cursor);
                    if (state.isAir()) continue;

                    Block b = state.getBlock();
                    byte bk = classifyBlock(b, state);
                    if (bk == BK_INERT) continue;

                    if (bk == BK_BED) { sawBed = true; continue; }
                    if (bk == BK_COZY_DECOR) { cozyDecor++; continue; }

                    double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
                    if (dist > 4.8) continue;

                    double occ = occlusionFactor(level, center, bx, by, bz, dist);
                    // Hot air rises: standing above a heat source gets strong vertical plume boost!
                    double dyHeat = center.getY() - by;
                    double plume = dyHeat > 0 ? (1.0 + Math.min(0.85, dyHeat * 0.35)) : (dyHeat < -1 ? 0.80 : 1.0);
                    double falloff = (1.0 / (1.0 + dist * 0.58)) * occ;
                    double prox = Mth.clamp(1.0 - dist / 4.6, 0.0, 1.0) * occ;

                    switch (bk) {
                        case BK_LAVA -> {
                            double val = 15.5 * falloff * plume;
                            lavaSum += val;
                            watts += 14.0 * occ;
                            lavaProx = Math.max(lavaProx, Mth.clamp(prox * (dyHeat > 0 ? 1.25 : 1.0), 0.0, 1.0));
                            sawLitHeat = true;
                        }
                        case BK_LAVA_CAULDRON -> {
                            double val = 8.5 * falloff * plume;
                            lavaSum += val;
                            watts += 7.5 * occ;
                            lavaProx = Math.max(lavaProx, prox * 0.72);
                            sawLitHeat = true;
                        }
                        case BK_CAMPFIRE -> {
                            if (isLitCampfire(state)) {
                                if (b == Blocks.SOUL_CAMPFIRE) {
                                    strongSum += 8.2 * falloff * plume;
                                    watts += 6.0 * occ;
                                    soulCampProx = Math.max(soulCampProx, prox);
                                } else {
                                    strongSum += 12.2 * falloff * plume;
                                    watts += 9.5 * occ;
                                    campProx = Math.max(campProx, prox);
                                }
                                sawLitHeat = true;
                                if (!sawChimney && hasOpenChimneyFlue(level, cursor)) {
                                    sawChimney = true;
                                }
                            }
                        }
                        case BK_FIRE -> {
                            boolean soul = b == Blocks.SOUL_FIRE;
                            strongSum += (soul ? 6.8 : 10.5) * falloff * plume;
                            watts += (soul ? 5.0 : 8.5) * occ;
                            openFireProx = Math.max(openFireProx, prox);
                            sawLitHeat = true;
                        }
                        case BK_MAGMA -> {
                            strongSum += 5.8 * falloff * plume;
                            watts += 4.2 * occ;
                            magmaProx = Math.max(magmaProx, prox);
                        }
                        case BK_BURNT_HOT, BK_HEAT_TAG, BK_EXTRA_HEAT -> {
                            strongSum += 9.5 * falloff * plume;
                            watts += 7.5 * occ;
                            openFireProx = Math.max(openFireProx, prox * 0.85);
                            sawLitHeat = true;
                        }
                        case BK_BLAZE_BURNER -> {
                            String bl = getBlazeBurnerLevel(state);
                            if (bl.equals("seething")) {
                                strongSum += 13.0 * falloff * plume;
                                watts += 11.0 * occ;
                                sawBlaze = true;
                                sawLitHeat = true;
                                stoveProx = Math.max(stoveProx, prox * 0.9);
                            } else if (bl.equals("kindled")) {
                                domesticSum += 8.5 * falloff * plume;
                                watts += 7.0 * occ;
                                sawBlaze = true;
                                sawLitHeat = true;
                                stoveProx = Math.max(stoveProx, prox * 0.9);
                            } else if (bl.equals("fading")) {
                                domesticSum += 3.5 * falloff;
                                watts += 2.8 * occ;
                                sawBlaze = true;
                                sawLitHeat = true;
                            }
                        }
                        case BK_STEAM_ENGINE -> {
                            domesticSum += 5.0 * falloff * plume;
                            watts += 5.5 * occ;
                            sawSteam = true;
                            sawLitHeat = true;
                        }
                        case BK_HEATING_CASK -> {
                            domesticSum += 4.8 * falloff;
                            watts += 4.5 * occ;
                            sawHeatingCask = true;
                            sawLitHeat = true;
                            stoveProx = Math.max(stoveProx, prox * 0.8);
                        }
                        case BK_COOKING_POT -> {
                            below.set(bx, by - 1, bz);
                            if (level.isLoaded(below) && isLitHeatBlock(level.getBlockState(below))) {
                                domesticSum += 3.4 * falloff;
                                watts += 3.0 * occ;
                                stoveProx = Math.max(stoveProx, prox * 0.85);
                                sawLitHeat = true;
                            }
                        }
                        case BK_SKILLET -> {
                            below.set(bx, by - 1, bz);
                            if (level.isLoaded(below) && isLitHeatBlock(level.getBlockState(below))) {
                                domesticSum += 3.0 * falloff;
                                watts += 2.4 * occ;
                                sawSkillet = true;
                                sawLitHeat = true;
                            }
                        }
                        case BK_STOVE -> {
                            if (!state.hasProperty(BlockStateProperties.LIT) || state.getValue(BlockStateProperties.LIT)) {
                                domesticSum += 5.0 * falloff * plume;
                                watts += 5.2 * occ;
                                stoveProx = Math.max(stoveProx, prox * 0.9);
                                sawLitHeat = true;
                            }
                        }
                        case BK_FURNACE -> {
                            if (state.hasProperty(BlockStateProperties.LIT) && state.getValue(BlockStateProperties.LIT)) {
                                double fBase = b == Blocks.BLAST_FURNACE ? 5.8 : (b == Blocks.SMOKER ? 4.4 : 4.2);
                                domesticSum += fBase * falloff * plume;
                                watts += (b == Blocks.BLAST_FURNACE ? 6.5 : 4.2) * occ;
                                if (b == Blocks.FURNACE) sawFurn = true;
                                if (b == Blocks.BLAST_FURNACE) sawBlast = true;
                                if (b == Blocks.SMOKER) sawSmok = true;
                                sawLitHeat = true;
                            }
                        }
                        case BK_BREWING -> {
                            boolean active = (state.hasProperty(BrewingStandBlock.HAS_BOTTLE[0]) && state.getValue(BrewingStandBlock.HAS_BOTTLE[0]))
                                    || (state.hasProperty(BrewingStandBlock.HAS_BOTTLE[1]) && state.getValue(BrewingStandBlock.HAS_BOTTLE[1]))
                                    || (state.hasProperty(BrewingStandBlock.HAS_BOTTLE[2]) && state.getValue(BrewingStandBlock.HAS_BOTTLE[2]));
                            if (active) {
                                mildSum += 2.0 * falloff;
                                watts += 1.6 * occ;
                                sawBrew = true;
                            }
                        }
                        case BK_CANDLE -> {
                            if (state.hasProperty(BlockStateProperties.LIT) && state.getValue(BlockStateProperties.LIT)) {
                                mildSum += 1.5 * falloff;
                                watts += 0.9 * occ;
                                sawCandle = true;
                            }
                        }
                        case BK_MILD_TORCH, BK_MILD_TAG, BK_EXTRA_MILD -> {
                            mildSum += 2.4 * falloff;
                            watts += 1.35 * occ;
                            sawTorch = true;
                        }
                        case BK_NETHER_PORTAL -> {
                            mildSum += 1.8 * falloff;
                            watts += 0.8 * occ;
                            sawPortal = true;
                        }
                        case BK_SNOW_BLOCK -> {
                            coldSum += 1.8 * falloff;
                            watts -= 1.0 * occ;
                        }
                        case BK_ICE -> {
                            coldSum += 3.0 * falloff;
                            watts -= 1.8 * occ;
                        }
                        case BK_PACKED_ICE -> {
                            coldSum += 4.2 * falloff;
                            watts -= 2.6 * occ;
                        }
                        case BK_BLUE_ICE -> {
                            coldSum += 5.6 * falloff;
                            watts -= 3.8 * occ;
                        }
                        case BK_POWDER_SNOW -> {
                            coldSum += 4.5 * falloff;
                            watts -= 2.4 * occ;
                        }
                        case BK_ICE_CRATE -> {
                            coldSum += 5.0 * falloff;
                            watts -= 3.2 * occ;
                            sawIceCrate = true;
                        }
                        case BK_COLD_TAG, BK_EXTRA_COLD -> {
                            coldSum += 4.5 * falloff;
                            watts -= 2.5 * occ;
                        }
                        default -> {}
                    }
                }
            }
        }

        data.rawMildSum = mildSum;
        data.rawDomesticSum = domesticSum;
        data.rawStrongSum = strongSum;
        data.rawLavaSum = lavaSum;
        data.rawColdSum = coldSum;
        data.roomTotalWatts = watts;

        data.cachedCampfireProx = campProx;
        data.cachedSoulCampfireProx = soulCampProx;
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

    // ==================== CREATE MULTI-FAN COMBINER (BLOWING-ONLY, REACH 8) ====================

    private static boolean isFanCatalystPassable(BlockState s, byte bk) {
        if (bk == BK_COLD_TAG || bk == BK_ICE || bk == BK_PACKED_ICE || bk == BK_BLUE_ICE
                || bk == BK_SNOW_BLOCK || bk == BK_ICE_CRATE || bk == BK_EXTRA_COLD) {
            return true;
        }
        if (isLitHeatBlock(s)) return true;
        Block b = s.getBlock();
        return b == Blocks.WATER || b == Blocks.WATER_CAULDRON;
    }

    private static void updateCreateFans(ServerLevel level, BlockPos center, TemperatureData.PlayerTempData data) {
        double heatSum = 0.0;
        double windSum = 0.0;
        int bestKind = 0;
        double bestMag = 0.0;

        BlockPos origin = center.above();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos mid = new BlockPos.MutableBlockPos();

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
                    if (s.hasProperty(BlockStateProperties.FACING)
                            && s.getValue(BlockStateProperties.FACING) == dir.getOpposite()) {
                        float absRpm = Math.abs(TemperatureCompat.getCreateFanSpeed(level, cursor));
                        if (absRpm >= 4.0f) {
                            int streamKind = 4; // plain breeze
                            for (int k = dist - 1; k >= 1; k--) {
                                mid.setWithOffset(origin, dir.getStepX() * k, dir.getStepY() * k, dir.getStepZ() * k);
                                if (!level.isLoaded(mid)) continue;
                                BlockState ms = level.getBlockState(mid);
                                if (ms.isAir()) continue;
                                byte mbk = classifyBlock(ms.getBlock(), ms);
                                if (mbk == BK_LAVA || mbk == BK_LAVA_CAULDRON || mbk == BK_FIRE
                                        || mbk == BK_MAGMA || mbk == BK_BURNT_HOT || mbk == BK_EXTRA_HEAT
                                        || (mbk == BK_CAMPFIRE && isLitCampfire(ms))
                                        || (mbk == BK_BLAZE_BURNER && isLitHeatBlock(ms))) {
                                    streamKind = 1;
                                } else if (mbk == BK_ICE || mbk == BK_PACKED_ICE || mbk == BK_BLUE_ICE
                                        || mbk == BK_SNOW_BLOCK || mbk == BK_ICE_CRATE || mbk == BK_EXTRA_COLD) {
                                    streamKind = 3;
                                } else if (ms.getBlock() == Blocks.WATER || ms.getBlock() == Blocks.WATER_CAULDRON) {
                                    streamKind = 2;
                                }
                            }
                            double delta = switch (streamKind) {
                                case 1 -> +7.5;
                                case 2 -> -3.8;
                                case 3 -> -7.0;
                                default -> 0.0;
                            };
                            heatSum += delta;
                            windSum += 0.50;
                            double mag = Math.abs(delta) + (streamKind == 4 ? 0.1 : 0.0);
                            if (mag > bestMag) {
                                bestMag = mag;
                                bestKind = streamKind;
                            }
                        }
                    }
                    break;
                }

                // Allow airflow through active catalysts, water, open doors & vents; stop at solid walls & glass!
                if (!isFanCatalystPassable(s, bk) && !isVentBlock(s) && s.blocksMotion()) {
                    break;
                }
            }
        }

        data.cachedFanKind = bestKind;
        data.cachedFanHeat = Mth.clamp(heatSum, -14.0, 14.0);
        data.cachedFanWind = Mth.clamp(windSum, 0.0, 1.0);
    }
}
