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
import net.minecraft.world.entity.animal.PolarBear;
import net.minecraft.world.entity.animal.SnowGolem;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.decoration.Painting;
import net.minecraft.world.entity.monster.Blaze;
import net.minecraft.world.entity.monster.Ghast;
import net.minecraft.world.entity.monster.MagmaCube;
import net.minecraft.world.entity.monster.Stray;
import net.minecraft.world.entity.monster.breeze.Breeze;
import net.minecraft.world.entity.npc.AbstractVillager;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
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

import java.util.List;
import java.util.Locale;

import static com.foliostemperature.TemperatureCatalog.*;
import static com.foliostemperature.TemperatureData.*;

/**
 * Spatial scanner for Folio's Temperature (Protocol "9"):
 * - 40-block ocean depth + natural-rock flooded aquifer + magma hydrothermal vents
 * - Heightmap + LightLayer.SKY tall-cave detection + persistent natural CAVE
 * - Capped 3D BFS flood-fill room simulator (320 air max, 40t throttle)
 * - Coarse distant lava/ice check (r=6..10)
 * - Copper Grate & Scaffolding airflow pass-through
 * - Directional wind + leeward single-wall windbreak + sun-angle cast shadow ray
 * - Soul Flame cooling (Option A) & Create blowing-only multi-fan combiner
 * - 11-category Valheim-style Comfort bitmask + Steam Sauna + Amethyst Geode + Wet Sponge
 * - Floor conduction (metal, sun-baked, mud, sculk, rugs, bison_fur) + powder snow cauldron + waterlogged feet
 * - Entity aura scan (pets, livestock, villagers, Blaze/MagmaCube/Ghast, SnowGolem/Stray/PolarBear, Breeze)
 */
public final class TemperatureRoomScanner {
    private static final int MAX_BFS_AIR = 320;
    private static final int BFS_INTERVAL_TICKS = 40;
    private static final int MAX_OCEAN_SCAN = 40;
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

        // 0. Ocean depth, flooded aquifer, sky light & surfaceY difference
        BlockPos head = pos.above();
        boolean hasSky = level.dimension() != Level.NETHER && level.dimension() != Level.END
                && level.dimensionType().hasSkyLight();
        if (hasSky) {
            data.cachedSkyLight = level.getBrightness(LightLayer.SKY, head);
            int surfY = level.getHeight(Heightmap.Types.WORLD_SURFACE, head.getX(), head.getZ());
            data.cachedSurfaceYDiff = Math.max(0, surfY - head.getY());
        } else {
            data.cachedSkyLight = 0;
            data.cachedSurfaceYDiff = 0;
        }

        if (inWater) {
            scanOceanDepthAndAquifer(level, pos, head, hasSky, data);
        } else {
            data.waterDepth = 0;
            data.aquiferWater = false;
            data.hydroVentProx = 0.0;
        }

        // 1. Radiant & wattage + Comfort block scan (dy = -2..+4)
        int blockComfortMask = updateNearbyBlocks(level, pos, data);

        // 2. Capped BFS room simulation (throttled 40t / >2 blocks / interact)
        boolean needsBfs = data.lastBfsPos == null
                || pos.distSqr(data.lastBfsPos) > 4.0
                || (player.tickCount - data.lastBfsTick) >= BFS_INTERVAL_TICKS
                || inWater;
        if (needsBfs) {
            data.lastBfsPos = pos.immutable();
            data.lastBfsTick = player.tickCount;
            updateRoomAndShelter(level, pos, inWater, hasSky, data);
            if (!inWater) {
                scanDistantLavaAndIce(level, pos, data);
            } else {
                data.cachedDistantLavaProx = 0.0;
                data.cachedDistantIceProx = 0.0;
            }
            // Entity decor (Paintings & ItemFrames) checked strictly on 40t BFS when enclosed
            if (data.shelterKind == ShelterKind.INDOORS || data.shelterKind == ShelterKind.LARGE_HALL) {
                AABB decorBox = new AABB(pos).inflate(6.0);
                boolean hasDecorEntity = !level.getEntitiesOfClass(Painting.class, decorBox).isEmpty()
                        || !level.getEntitiesOfClass(ItemFrame.class, decorBox).isEmpty();
                if (hasDecorEntity) blockComfortMask |= CB_DECOR_MUSIC;
            }
        }

        // 3. Sun-angle directional cast shadow ray (overworld daylight outside roof)
        updateSunShadowRay(level, head, hasSky, data);

        // 4. Floor conduction + metal/sun-baked/magma/cauldron/waterlogged checks
        BlockState floor = level.isLoaded(pos.below()) ? level.getBlockState(pos.below()) : Blocks.AIR.defaultBlockState();
        BlockState feet = level.isLoaded(pos) ? level.getBlockState(pos) : Blocks.AIR.defaultBlockState();
        data.cachedFloorConduction = TemperatureConfig.COMMON.enableFloorConduction.get()
                ? classifyFloorConduction(floor, feet) : 0.0;
        data.cachedOnMetalFloor = TemperatureConfig.COMMON.enableFloorConduction.get() && isMetalFloorBlock(floor);
        data.cachedOnSunBakedFloor = TemperatureConfig.COMMON.enableFloorConduction.get() && isSunBakedFloorBlock(floor);
        data.cachedOnMagma = floor.is(Blocks.MAGMA_BLOCK);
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

        // 5. Dripstone & waterfall mist (disabled underwater to stop current false-positives!)
        if (inWater) {
            data.cachedDripstoneCool = false;
            data.cachedWaterfallMist = false;
        } else {
            updateMicroMist(level, pos, data);
        }

        // 6. Create Encased Fan multi-fan combiner (blowing-only, includes Soul Fire cooling!)
        if (TemperatureCompat.isCreateEnabled()) {
            updateCreateFans(level, pos, data);
        } else {
            data.cachedFanKind = 0;
            data.cachedFanHeat = 0.0;
            data.cachedFanWind = 0.0;
        }

        // 7. Tight 5-block entity aura scan (players, pets, livestock, villagers, thermal mobs)
        AABB box = new AABB(pos).inflate(5.0);
        data.cachedNearbyPlayers = level.getEntitiesOfClass(ServerPlayer.class, box,
                p -> p != player && !p.isSpectator()).size();

        boolean anyEnclosed = data.shelterKind == ShelterKind.INDOORS
                || data.shelterKind == ShelterKind.LARGE_HALL
                || data.shelterKind == ShelterKind.CAVE;

        List<Animal> animals = (anyEnclosed || data.cachedCampfireProx > 0.20)
                ? level.getEntitiesOfClass(Animal.class, box, Animal::isAlive) : List.of();
        int pets = 0;
        int livestock = 0;
        for (Animal a : animals) {
            if (a instanceof TamableAnimal ta && ta.isTame()) pets++;
            else if (anyEnclosed) livestock++;
        }
        data.cachedNearbyPets = Math.min(4, pets);
        data.cachedNearbyLivestock = Math.min(8, livestock);

        if (anyEnclosed) {
            data.cachedNearbyVillagers = Math.min(3,
                    level.getEntitiesOfClass(AbstractVillager.class, box, AbstractVillager::isAlive).size());
        } else {
            data.cachedNearbyVillagers = 0;
        }

        // Thermal mob auras (Blaze/MagmaCube/Ghast heat, SnowGolem/Stray/PolarBear cool, Breeze wind)
        double mobHeat = 0.0, mobCool = 0.0, mobWind = 0.0;
        for (net.minecraft.world.entity.LivingEntity le : level.getEntitiesOfClass(
                net.minecraft.world.entity.LivingEntity.class, box, e -> e != player && e.isAlive())) {
            if (le instanceof Blaze || le instanceof MagmaCube || le instanceof Ghast) {
                double d = Math.max(1.0, Math.sqrt(le.distanceToSqr(player)));
                mobHeat += 3.2 / d;
            } else if (le instanceof SnowGolem || le instanceof Stray || le instanceof PolarBear) {
                double d = Math.max(1.0, Math.sqrt(le.distanceToSqr(player)));
                mobCool += 2.6 / d;
            } else if (le instanceof Breeze) {
                double d = Math.max(1.0, Math.sqrt(le.distanceToSqr(player)));
                mobCool += 1.6 / d;
                mobWind = Math.max(mobWind, 0.55);
            }
        }
        data.cachedMobHeat = Math.min(4.5, mobHeat);
        data.cachedMobCool = Math.min(3.5, mobCool);
        data.cachedMobWind = mobWind;

        // 8. Finalize Home Hearth, Storm Hearth & 11-category Valheim Comfort Bitmask
        boolean enclosed = data.shelterKind == ShelterKind.INDOORS || data.shelterKind == ShelterKind.LARGE_HALL;
        boolean hasCompanion = data.cachedNearbyPets > 0 || data.cachedNearbyPlayers > 0 || data.cachedNearbyVillagers > 0;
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

    // ==================== OCEAN DEPTH, AQUIFER & HYDROTHERMAL VENT ====================

    private static void scanOceanDepthAndAquifer(ServerLevel level, BlockPos pos, BlockPos head,
                                                 boolean hasSky, TemperatureData.PlayerTempData data) {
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

        // Flooded aquifer requires >= 3 natural rock/soil blocks above the water surface
        // (ignores floating icebergs and crafted prismarine ocean monuments!)
        boolean aquifer = false;
        if (hasSky && sawWaterExit) {
            int naturalRoof = 0;
            for (int dy = 1; dy <= 10; dy++) {
                m.set(head.getX(), topWaterY + dy, head.getZ());
                if (!level.isLoaded(m)) break;
                BlockState s = level.getBlockState(m);
                if (isNaturalRockOrSoil(s) && !s.is(BlockTags.ICE) && !s.is(BlockTags.SNOW)
                        && !s.is(Blocks.PACKED_ICE) && !s.is(Blocks.BLUE_ICE)) {
                    naturalRoof++;
                    if (naturalRoof >= 3) {
                        aquifer = true;
                        break;
                    }
                }
            }
        } else if (hasSky && !sawWaterExit && data.cachedSkyLight <= 1 && data.cachedSurfaceYDiff > MAX_OCEAN_SCAN + 4) {
            aquifer = true;
        }
        data.aquiferWater = aquifer;

        // Hydrothermal vent check: magma blocks below or active downward bubble column nearby
        double vent = 0.0;
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                for (int dy = -3; dy <= 0; dy++) {
                    m.set(pos.getX() + dx, pos.getY() + dy, pos.getZ() + dz);
                    if (!level.isLoaded(m)) continue;
                    BlockState s = level.getBlockState(m);
                    if (s.is(Blocks.MAGMA_BLOCK)) {
                        double d = Math.sqrt(dx * dx + dy * dy + dz * dz);
                        vent = Math.max(vent, Mth.clamp(1.0 - d / 4.2, 0.0, 1.0));
                    } else if (dy == 0 && s.is(Blocks.BUBBLE_COLUMN)
                            && s.hasProperty(BubbleColumnBlock.DRAG_DOWN)
                            && s.getValue(BubbleColumnBlock.DRAG_DOWN)) {
                        vent = Math.max(vent, 0.72);
                    }
                }
            }
        }
        data.hydroVentProx = vent;
    }

    // ==================== BLOCK CLASSIFICATION HELPERS ====================

    private static boolean isIgnoreOverhead(BlockState s) {
        return s.isAir() || s.is(BlockTags.FLOWERS) || s.is(BlockTags.SAPLINGS)
                || s.is(BlockTags.REPLACEABLE) || s.is(BlockTags.CANDLES)
                || s.is(Blocks.SNOW) || s.is(Blocks.TORCH) || s.is(Blocks.WALL_TORCH)
                || s.is(Blocks.SOUL_TORCH) || s.is(Blocks.SOUL_WALL_TORCH)
                || s.is(Blocks.LANTERN) || s.is(Blocks.SOUL_LANTERN) || s.is(Blocks.CHAIN)
                || s.is(Blocks.GLOW_LICHEN) || s.is(Blocks.VINE) || s.is(Blocks.COBWEB);
    }

    private static boolean isGlassBlock(BlockState s) {
        if (s.is(C_GLASS_BLOCKS) || s.is(C_GLASS_PANES) || s.is(BlockTags.IMPERMEABLE)) return true;
        String desc = s.getBlock().getDescriptionId();
        return desc.endsWith(".glass") || desc.contains("glass_pane")
                || desc.contains("stained_glass") || desc.contains("tinted_glass");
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

    private static boolean isVentBlock(BlockState s) {
        if (s.is(BlockTags.FENCES) || s.is(Blocks.IRON_BARS) || isCopperGrate(s)) return true;
        return isDoorOpen(s) || isTrapdoorOpen(s) || isFenceGateOpen(s);
    }

    private static boolean isSolidWallBlock(BlockState s) {
        if (s.isAir() || s.is(BlockTags.LEAVES) || s.is(Blocks.SCAFFOLDING)) return false;
        if (isVentBlock(s)) return false;
        if (s.is(BlockTags.DOORS) || s.is(BlockTags.TRAPDOORS) || s.is(BlockTags.FENCE_GATES)) {
            return true;
        }
        return s.blocksMotion() || isGlassBlock(s);
    }

    private static boolean isBfsPassable(BlockState s) {
        if (s.isAir() || isIgnoreOverhead(s) || s.is(Blocks.SCAFFOLDING)) return true;
        if (isVentBlock(s)) return true;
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
                || b == Blocks.FURNACE || b == Blocks.BLAST_FURNACE || b == Blocks.SMOKER
                || b == Blocks.CHEST || b == Blocks.BARREL || b == Blocks.BOOKSHELF
                || b == Blocks.PRISMARINE || b == Blocks.PRISMARINE_BRICKS || b == Blocks.DARK_PRISMARINE) {
            return true;
        }
        String d = b.getDescriptionId().toLowerCase(Locale.ROOT);
        return d.contains("brick") || d.contains("plank") || d.contains("concrete")
                || d.contains("polished") || d.contains("tile");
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

    private static boolean isColdBleedWall(BlockState s) {
        Block b = s.getBlock();
        return b == Blocks.ICE || b == Blocks.PACKED_ICE || b == Blocks.BLUE_ICE
                || b == Blocks.SNOW_BLOCK || b == Blocks.POWDER_SNOW;
    }

    // ==================== SUN-ANGLE CAST SHADOW ====================

    private static void updateSunShadowRay(ServerLevel level, BlockPos head, boolean hasSky,
                                         TemperatureData.PlayerTempData data) {
        if (!hasSky || level.isRaining() || data.cachedHasRoof) {
            data.cachedSunShadow = false;
            return;
        }
        long dayTick = Math.floorMod(level.getDayTime(), 24000L);
        if (dayTick < 200L || dayTick > 11800L) {
            data.cachedSunShadow = false;
            return;
        }
        // MC sun rises in East (+X, dayTick=0), overhead at 6000, sets in West (-X, 12000)
        int dx = dayTick < 6000L ? 1 : -1;
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        boolean shadowed = false;
        for (int step = 1; step <= 4; step++) {
            m.set(head.getX() + dx * step, head.getY() + (step >= 3 ? 2 : 1), head.getZ());
            if (!level.isLoaded(m)) break;
            if (isSolidWallBlock(level.getBlockState(m))) {
                shadowed = true;
                break;
            }
        }
        data.cachedSunShadow = shadowed;
    }

    // ==================== COARSE DISTANT LAVA / ICE PROBE (r=6..10) ====================

    private static void scanDistantLavaAndIce(ServerLevel level, BlockPos pos, TemperatureData.PlayerTempData data) {
        double lavaProx = 0.0;
        double iceProx = 0.0;
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        int[] dys = {-2, 0, 2};
        int[] dists = {6, 8, 10};
        for (int[] d : WALL_DIRS_4) {
            for (int dist : dists) {
                for (int dy : dys) {
                    m.set(pos.getX() + d[0] * dist, pos.getY() + dy, pos.getZ() + d[1] * dist);
                    if (!level.isLoaded(m)) continue;
                    BlockState s = level.getBlockState(m);
                    if (s.is(Blocks.LAVA) || s.is(Blocks.LAVA_CAULDRON)) {
                        lavaProx = Math.max(lavaProx, Mth.clamp(1.0 - (dist - 4.0) / 8.0, 0.0, 1.0));
                    } else if (s.is(Blocks.BLUE_ICE) || s.is(Blocks.PACKED_ICE)) {
                        iceProx = Math.max(iceProx, Mth.clamp(1.0 - (dist - 4.0) / 8.0, 0.0, 1.0));
                    }
                }
            }
        }
        data.cachedDistantLavaProx = lavaProx;
        data.cachedDistantIceProx = iceProx;
    }

    // ==================== CAPPED BFS ROOM SIMULATOR ====================

    private static void updateRoomAndShelter(ServerLevel level, BlockPos pos, boolean inWater,
                                             boolean hasSky, TemperatureData.PlayerTempData data) {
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

        // Tall 1.18+ cheese caves / Ancient Cities / Trial Chambers (>8 block ceilings!)
        boolean tallUnderground = hasSky
                && !level.canSeeSky(head)
                && data.cachedSkyLight <= 2
                && data.cachedSurfaceYDiff >= 6
                && leafHits < 2;

        data.cachedHasShade = leafHits >= 2;
        data.cachedHasRoof = roofHits >= 5 || tallUnderground;
        data.cachedGlassRoof = Mth.clamp(glassRoofHits / 5.0, 0.0, 1.0);

        // 2. Shifting directional wind + leeward 2-high single-wall windbreak
        int windDirIdx = (int) Math.floorMod(level.getDayTime() / 12000L, 4L);
        data.cachedWindDirIdx = windDirIdx;
        double windbreak = 0.0;
        for (int i = 0; i < WALL_DIRS_4.length; i++) {
            int[] d = WALL_DIRS_4[i];
            for (int dist = 1; dist <= 2; dist++) {
                cursor.set(pos.getX() + d[0] * dist, pos.getY(), pos.getZ() + d[1] * dist);
                if (!level.isLoaded(cursor)) break;
                BlockState lo = level.getBlockState(cursor);
                cursor.set(pos.getX() + d[0] * dist, pos.getY() + 1, pos.getZ() + d[1] * dist);
                BlockState hi = level.isLoaded(cursor) ? level.getBlockState(cursor) : Blocks.AIR.defaultBlockState();
                if (isSolidWallBlock(lo) && isSolidWallBlock(hi)) {
                    windbreak += (i == windDirIdx) ? 0.58 : 0.12;
                    break;
                }
            }
        }
        data.cachedWindbreakFactor = Mth.clamp(windbreak, 0.0, 0.78);

        // 3. Quick 8-direction open sides check
        int wallHits = 0;
        for (int[] dir : WALL_DIRS_8) {
            int dx = dir[0], dz = dir[1], maxDist = dir[2];
            for (int dist = 1; dist <= maxDist; dist++) {
                cursor.set(head.getX() + dx * dist, head.getY(), head.getZ() + dz * dist);
                if (!level.isLoaded(cursor)) { wallHits++; break; }
                if (isSolidWallBlock(level.getBlockState(cursor))) {
                    wallHits++;
                    break;
                }
            }
        }
        data.cachedOpenSides = 1.0 - (wallHits / 8.0) * 0.85;

        // Skip full BFS only when truly outdoors (never skip tall underground caves!)
        if (roofHits < 5 && !tallUnderground) {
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
                || data.cachedFurnace || data.cachedSmoker || data.cachedStoveProx > 0.1;

        ShelterKind kind;
        if (tallUnderground && naturalRatio >= 0.72 && craftedWalls <= 2 && !sawDoorOrGlass) {
            kind = ShelterKind.CAVE;
        } else if (hitCap) {
            // Keep massive natural caverns as CAVE even after dropping torches!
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

        double insulRaw = 0.52
                + (insulWalls / safeFaces) * 0.42
                + (massWalls / safeFaces) * 0.18
                - data.cachedGlassWallRatio * 0.28
                - data.cachedColdWallBleed * 0.22;
        data.cachedInsulationFactor = Mth.clamp(insulRaw, 0.25, 1.05);

        double leakBase = (skyLeaks * 0.11) + (lowVents * 0.08) + (highVents * 0.09)
                + (roofPartialHits * 0.025) + (hitCap && kind != ShelterKind.CAVE ? 0.18 : 0.0);
        data.cachedOpeningLeak = Mth.clamp(leakBase, 0.0, 1.0);

        double totalVentScore = totalVents == 0 ? 0.0
                : Math.min(1.0, (lowVents * 0.14) + ((highVents + roofVentHits) * 0.26) + (skyLeaks * 0.16));
        data.cachedVentilation = Mth.clamp(totalVentScore + (kind == ShelterKind.LARGE_HALL ? 0.35 : 0.0), 0.0, 1.0);
        data.cachedHighVentRatio = totalVents == 0 ? 0.0
                : Mth.clamp((highVents + roofVentHits) / (double) Math.max(1, totalVents), 0.0, 1.0);

        double shelterBase = switch (kind) {
            case INDOORS -> 0.88 - data.cachedOpeningLeak * 0.28 - data.cachedGlassWallRatio * 0.12;
            case CAVE -> 0.84 - data.cachedOpeningLeak * 0.20;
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
                if (isPartialSolid(s)) lowest = Math.min(lowest, 0.70);
                else if (s.blocksMotion()) lowest = Math.min(lowest, 0.34);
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

    private static boolean hasOpenChimneyFlue(ServerLevel level, BlockPos firePos) {
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        for (int dy = 1; dy <= 12; dy++) {
            m.set(firePos.getX(), firePos.getY() + dy, firePos.getZ());
            if (!level.isLoaded(m)) return false;
            if (level.canSeeSky(m)) return true;
            BlockState s = level.getBlockState(m);
            if (s.isAir() || isVentBlock(s)) continue;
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

    /** Option A: Soul Fire & Soul Campfire are EXCLUDED because they cool rather than heat! */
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

    // ==================== RADIANT, WATTAGE, SAUNA & COMFORT BLOCK SCAN ====================

    private static int updateNearbyBlocks(ServerLevel level, BlockPos center, TemperatureData.PlayerTempData data) {
        double mildSum = 0.0, domesticSum = 0.0, strongSum = 0.0, lavaSum = 0.0, coldSum = 0.0, soulColdSum = 0.0;
        double watts = 0.0;
        double campProx = 0.0, soulProx = 0.0, stoveProx = 0.0, lavaProx = 0.0, openFireProx = 0.0, magmaProx = 0.0;
        boolean sawFurn = false, sawBlast = false, sawSmok = false, sawBrew = false, sawCandle = false, sawTorch = false;
        boolean sawBlaze = false, sawSteam = false, sawHeatingCask = false, sawIceCrate = false, sawSkillet = false;
        boolean sawChimney = false, sawPortal = false, sawBed = false, sawLitHeat = false;
        boolean sawWaterForSauna = false, sawWetSponge = false, sawJukeboxPlaying = false;
        int cozyDecor = 0;
        int amethystCount = 0;
        int comfortMask = 0;
        boolean isNether = level.dimension() == Level.NETHER;

        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos below = new BlockPos.MutableBlockPos();

        for (int dx = -4; dx <= 4; dx++) {
            for (int dy = -2; dy <= 4; dy++) {
                for (int dz = -4; dz <= 4; dz++) {
                    int bx = center.getX() + dx;
                    int by = center.getY() + dy;
                    int bz = center.getZ() + dz;
                    cursor.set(bx, by, bz);
                    if (!level.isLoaded(cursor)) continue;
                    BlockState state = level.getBlockState(cursor);
                    if (state.isAir()) continue;

                    double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
                    Block b = state.getBlock();

                    if (dist <= 4.5 && (state.is(Blocks.WATER_CAULDRON)
                            && state.hasProperty(LayeredCauldronBlock.LEVEL)
                            && state.getValue(LayeredCauldronBlock.LEVEL) >= 1
                            || state.getFluidState().is(FluidTags.WATER))) {
                        sawWaterForSauna = true;
                    }

                    byte bk = classifyBlock(b, state);
                    if (bk == BK_INERT) continue;

                    if (bk == BK_BED) { sawBed = true; comfortMask |= CB_BED; continue; }
                    if (bk == BK_COZY_DECOR) { cozyDecor++; comfortMask |= CB_SOFT_FLOOR; continue; }
                    if (bk == BK_COMFORT_BOOK) { cozyDecor++; comfortMask |= CB_BOOKS; continue; }
                    if (bk == BK_COMFORT_GREENERY) { cozyDecor++; comfortMask |= CB_GREENERY; continue; }
                    if (bk == BK_COMFORT_TABLE) { comfortMask |= CB_TABLE; continue; }
                    if (bk == BK_COMFORT_DECOR) { cozyDecor++; comfortMask |= CB_DECOR_MUSIC; continue; }
                    if (bk == BK_JUKEBOX) {
                        if (state.hasProperty(JukeboxBlock.HAS_RECORD) && state.getValue(JukeboxBlock.HAS_RECORD)) {
                            sawJukeboxPlaying = true;
                            comfortMask |= CB_DECOR_MUSIC;
                        }
                        continue;
                    }
                    if (bk == BK_AMETHYST) { amethystCount++; continue; }
                    if (bk == BK_WET_SPONGE) {
                        if (dist <= 3.2) sawWetSponge = true;
                        continue;
                    }

                    if (dist > 5.0) continue;

                    double occ = occlusionFactor(level, center, bx, by, bz, dist);
                    double dyHeat = center.getY() - by;
                    double plume = dyHeat > 0 ? (1.0 + Math.min(0.85, dyHeat * 0.35)) : (dyHeat < -1 ? 0.80 : 1.0);
                    double falloff = (1.0 / (1.0 + dist * 0.58)) * occ;
                    double prox = Mth.clamp(1.0 - dist / 4.6, 0.0, 1.0) * occ;

                    switch (bk) {
                        case BK_LAVA -> {
                            lavaSum += 15.5 * falloff * plume;
                            watts += 14.0 * occ;
                            lavaProx = Math.max(lavaProx, Mth.clamp(prox * (dyHeat > 0 ? 1.25 : 1.0), 0.0, 1.0));
                            sawLitHeat = true;
                        }
                        case BK_LAVA_CAULDRON -> {
                            lavaSum += 8.5 * falloff * plume;
                            watts += 7.5 * occ;
                            lavaProx = Math.max(lavaProx, prox * 0.72);
                            sawLitHeat = true;
                        }
                        case BK_RESPAWN_ANCHOR -> {
                            if (state.hasProperty(RespawnAnchorBlock.CHARGE) && state.getValue(RespawnAnchorBlock.CHARGE) > 0) {
                                mildSum += 2.6 * falloff;
                                watts += 1.6 * occ;
                            }
                        }
                        case BK_SOUL_CAMPFIRE -> {
                            if (isLitCampfire(state)) {
                                soulColdSum += 8.5 * falloff;
                                soulProx = Math.max(soulProx, prox);
                            }
                        }
                        case BK_SOUL_FIRE -> {
                            soulColdSum += 7.2 * falloff;
                            soulProx = Math.max(soulProx, prox);
                        }
                        case BK_SOUL_LIGHT -> {
                            soulColdSum += 2.6 * falloff;
                            soulProx = Math.max(soulProx, prox * 0.55);
                        }
                        case BK_CAMPFIRE -> {
                            if (isLitCampfire(state)) {
                                strongSum += 12.2 * falloff * plume;
                                watts += 9.5 * occ;
                                campProx = Math.max(campProx, prox);
                                sawLitHeat = true;
                                comfortMask |= CB_HEARTH;
                                if (!sawChimney && hasOpenChimneyFlue(level, cursor)) {
                                    sawChimney = true;
                                }
                            }
                        }
                        case BK_FIRE -> {
                            strongSum += 10.5 * falloff * plume;
                            watts += 8.5 * occ;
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
                            comfortMask |= CB_HEARTH;
                        }
                        case BK_BLAZE_BURNER -> {
                            String bl = getBlazeBurnerLevel(state);
                            if (bl.equals("seething")) {
                                strongSum += 13.0 * falloff * plume;
                                watts += 11.0 * occ;
                                sawBlaze = true; sawLitHeat = true;
                                comfortMask |= CB_HEARTH;
                                stoveProx = Math.max(stoveProx, prox * 0.9);
                            } else if (bl.equals("kindled")) {
                                domesticSum += 8.5 * falloff * plume;
                                watts += 7.0 * occ;
                                sawBlaze = true; sawLitHeat = true;
                                comfortMask |= CB_HEARTH;
                                stoveProx = Math.max(stoveProx, prox * 0.9);
                            } else if (bl.equals("fading")) {
                                domesticSum += 3.5 * falloff;
                                watts += 2.8 * occ;
                                sawBlaze = true; sawLitHeat = true;
                            }
                        }
                        case BK_STEAM_ENGINE -> {
                            domesticSum += 5.0 * falloff * plume;
                            watts += 5.5 * occ;
                            sawSteam = true; sawLitHeat = true;
                        }
                        case BK_HEATING_CASK -> {
                            domesticSum += 4.8 * falloff;
                            watts += 4.5 * occ;
                            sawHeatingCask = true; sawLitHeat = true;
                            comfortMask |= CB_HEARTH;
                            stoveProx = Math.max(stoveProx, prox * 0.8);
                        }
                        case BK_COOKING_POT -> {
                            below.set(bx, by - 1, bz);
                            if (level.isLoaded(below) && isLitHeatBlock(level.getBlockState(below))) {
                                domesticSum += 3.4 * falloff;
                                watts += 3.0 * occ;
                                stoveProx = Math.max(stoveProx, prox * 0.85);
                                sawLitHeat = true;
                                comfortMask |= CB_TABLE;
                            }
                        }
                        case BK_SKILLET -> {
                            below.set(bx, by - 1, bz);
                            if (level.isLoaded(below) && isLitHeatBlock(level.getBlockState(below))) {
                                domesticSum += 3.0 * falloff;
                                watts += 2.4 * occ;
                                sawSkillet = true; sawLitHeat = true;
                                comfortMask |= CB_TABLE;
                            }
                        }
                        case BK_STOVE -> {
                            if (!state.hasProperty(BlockStateProperties.LIT) || state.getValue(BlockStateProperties.LIT)) {
                                domesticSum += 5.0 * falloff * plume;
                                watts += 5.2 * occ;
                                stoveProx = Math.max(stoveProx, prox * 0.9);
                                sawLitHeat = true;
                                comfortMask |= CB_HEARTH;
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
                                comfortMask |= CB_HEARTH;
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
                                comfortMask |= CB_WARM_LIGHT;
                            }
                        }
                        case BK_MILD_TORCH, BK_MILD_TAG, BK_EXTRA_MILD -> {
                            mildSum += 2.4 * falloff;
                            watts += 1.35 * occ;
                            sawTorch = true;
                            if (b == Blocks.LANTERN) comfortMask |= CB_WARM_LIGHT;
                        }
                        case BK_MILD_LAMP -> {
                            boolean lit = !state.hasProperty(BlockStateProperties.LIT) || state.getValue(BlockStateProperties.LIT);
                            if (lit) {
                                mildSum += 0.55 * falloff;
                                watts += 0.35 * occ;
                            }
                        }
                        case BK_NETHER_PORTAL -> {
                            // Direction-aware: warm seep into Overworld, faint cool draft inside Nether!
                            if (isNether) {
                                coldSum += 2.2 * falloff;
                                watts -= 1.0 * occ;
                            } else {
                                mildSum += 2.0 * falloff;
                                watts += 1.0 * occ;
                            }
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
                        case BK_POWDER_SNOW, BK_POWDER_SNOW_CAULDRON -> {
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

        data.rawMildSum = Math.min(mildSum, 28.0);
        data.rawDomesticSum = domesticSum;
        data.rawStrongSum = strongSum;
        data.rawLavaSum = lavaSum;
        data.rawColdSum = coldSum;
        data.rawSoulColdSum = soulColdSum;
        data.roomTotalWatts = watts;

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
                && enclosed && !isNether && (sawWaterForSauna || data.cachedInWaterCauldron) && warmForSauna;

        return comfortMask;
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
                || bk == BK_SNOW_BLOCK || bk == BK_ICE_CRATE || bk == BK_EXTRA_COLD
                || bk == BK_SOUL_CAMPFIRE || bk == BK_SOUL_FIRE || bk == BK_SOUL_LIGHT) {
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
                                if (mbk == BK_SOUL_FIRE || mbk == BK_SOUL_LIGHT
                                        || (mbk == BK_SOUL_CAMPFIRE && isLitCampfire(ms))) {
                                    streamKind = 5; // Soul AC cool blue breeze!
                                } else if (mbk == BK_LAVA || mbk == BK_LAVA_CAULDRON || mbk == BK_FIRE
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
                                case 5 -> -5.5;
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
