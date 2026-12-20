package com.foliostemperature;

import com.foliostemperature.FoliosTemperature.ItemTempTag;
import com.foliostemperature.FoliosTemperature.TemperatureConfig;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BiomeTags;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.TagKey;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.vehicle.Boat;
import net.minecraft.world.item.ArmorItem;
import net.minecraft.world.item.ArmorMaterials;
import net.minecraft.world.item.FishingRodItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.PotionItem;
import net.minecraft.world.item.UseAnim;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.FlowerPotBlock;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Verified catalog of blocks, items, vessels, floor conduction, comfort props, and biomes
 * (Vanilla 1.21.1 + Terralith 2.6.2 + Farmer's Delight + Brewin' And Chewin' + Youkais' Feasts
 *  + Hearth & Harvest + Burnt + Alex's Mobs + Create 6.0 + Small Ships 2.0.2 + Starcatcher + Comforts).
 */
public final class TemperatureCatalog {
    // Datapack tags
    public static final TagKey<Block> HEAT_SOURCES =
            BlockTags.create(ResourceLocation.fromNamespaceAndPath(FoliosTemperature.MODID, "heat_sources"));
    public static final TagKey<Block> MILD_HEAT_SOURCES =
            BlockTags.create(ResourceLocation.fromNamespaceAndPath(FoliosTemperature.MODID, "mild_heat_sources"));
    public static final TagKey<Block> COLD_SOURCES =
            BlockTags.create(ResourceLocation.fromNamespaceAndPath(FoliosTemperature.MODID, "cold_sources"));
    // Support both singular (legacy) and plural (1.21.1 FD addons)
    public static final TagKey<Block> FD_HEAT_SOURCE =
            BlockTags.create(ResourceLocation.fromNamespaceAndPath("farmersdelight", "heat_source"));
    public static final TagKey<Block> FD_HEAT_SOURCES =
            BlockTags.create(ResourceLocation.fromNamespaceAndPath("farmersdelight", "heat_sources"));

    public static final TagKey<Item> WARMING_FOODS =
            TagKey.create(Registries.ITEM, ResourceLocation.fromNamespaceAndPath(FoliosTemperature.MODID, "warming_foods"));
    public static final TagKey<Item> COOLING_FOODS =
            TagKey.create(Registries.ITEM, ResourceLocation.fromNamespaceAndPath(FoliosTemperature.MODID, "cooling_foods"));

    public static final TagKey<Biome> C_IS_HOT = TagKey.create(Registries.BIOME, ResourceLocation.fromNamespaceAndPath("c", "is_hot"));
    public static final TagKey<Biome> C_IS_COLD = TagKey.create(Registries.BIOME, ResourceLocation.fromNamespaceAndPath("c", "is_cold"));
    public static final TagKey<Biome> C_IS_SNOWY = TagKey.create(Registries.BIOME, ResourceLocation.fromNamespaceAndPath("c", "is_snowy"));
    public static final TagKey<Biome> C_IS_ICY = TagKey.create(Registries.BIOME, ResourceLocation.fromNamespaceAndPath("c", "is_icy"));
    public static final TagKey<Biome> C_IS_DESERT = TagKey.create(Registries.BIOME, ResourceLocation.fromNamespaceAndPath("c", "is_desert"));
    public static final TagKey<Biome> C_IS_SAVANNA = TagKey.create(Registries.BIOME, ResourceLocation.fromNamespaceAndPath("c", "is_savanna"));
    public static final TagKey<Biome> C_IS_BADLANDS = TagKey.create(Registries.BIOME, ResourceLocation.fromNamespaceAndPath("c", "is_badlands"));
    public static final TagKey<Biome> C_IS_SWAMP = TagKey.create(Registries.BIOME, ResourceLocation.fromNamespaceAndPath("c", "is_swamp"));

    public static final TagKey<Block> C_GLASS_BLOCKS = BlockTags.create(ResourceLocation.fromNamespaceAndPath("c", "glass_blocks"));
    public static final TagKey<Block> C_GLASS_PANES = BlockTags.create(ResourceLocation.fromNamespaceAndPath("c", "glass_panes"));
    public static final TagKey<Block> C_ORES = BlockTags.create(ResourceLocation.fromNamespaceAndPath("c", "ores"));

    // Block thermal kinds
    public static final byte BK_INERT = 0;
    public static final byte BK_LAVA = 1;
    public static final byte BK_LAVA_CAULDRON = 2;
    public static final byte BK_CAMPFIRE = 3;
    public static final byte BK_FIRE = 4;
    public static final byte BK_MAGMA = 5;
    public static final byte BK_BURNT_HOT = 6;
    public static final byte BK_BLAZE_BURNER = 7;
    public static final byte BK_STEAM_ENGINE = 8;
    public static final byte BK_HEATING_CASK = 9;
    public static final byte BK_ICE_CRATE = 10;
    public static final byte BK_COOKING_POT = 11;
    public static final byte BK_SKILLET = 12;
    public static final byte BK_STOVE = 13;
    public static final byte BK_FURNACE = 14;
    public static final byte BK_BREWING = 15;
    public static final byte BK_CANDLE = 16;
    public static final byte BK_MILD_TORCH = 17;
    public static final byte BK_NETHER_PORTAL = 18;
    public static final byte BK_SNOW_BLOCK = 19;
    public static final byte BK_ICE = 20;
    public static final byte BK_PACKED_ICE = 21;
    public static final byte BK_BLUE_ICE = 22;
    public static final byte BK_POWDER_SNOW = 23;
    public static final byte BK_COZY_DECOR = 24;
    public static final byte BK_HEAT_TAG = 25;
    public static final byte BK_MILD_TAG = 26;
    public static final byte BK_COLD_TAG = 27;
    public static final byte BK_BED = 28;
    public static final byte BK_EXTRA_HEAT = 29;
    public static final byte BK_EXTRA_MILD = 30;
    public static final byte BK_EXTRA_COLD = 31;
    public static final byte BK_SOUL_CAMPFIRE = 32;
    public static final byte BK_SOUL_FIRE = 33;
    public static final byte BK_SOUL_LIGHT = 34;
    public static final byte BK_POWDER_SNOW_CAULDRON = 35;
    public static final byte BK_WET_SPONGE = 36;
    public static final byte BK_RESPAWN_ANCHOR = 37;
    public static final byte BK_MILD_LAMP = 38;
    public static final byte BK_AMETHYST = 39;
    public static final byte BK_JUKEBOX = 40;
    public static final byte BK_COMFORT_BOOK = 41;
    public static final byte BK_COMFORT_GREENERY = 42;
    public static final byte BK_COMFORT_TABLE = 43;
    public static final byte BK_COMFORT_DECOR = 44;

    // Thread-safe & atomically swapped on config reload (safe for singleplayer integrated JVM)
    private static volatile ConcurrentHashMap<Block, Byte> BLOCK_KIND_CACHE = new ConcurrentHashMap<>();
    private static volatile Set<Block> OVERRIDE_HEAT_BLOCKS = Set.of();
    private static volatile Set<Block> OVERRIDE_MILD_BLOCKS = Set.of();
    private static volatile Set<Block> OVERRIDE_COLD_BLOCKS = Set.of();
    private static volatile Set<Item> OVERRIDE_WARM_ITEMS = Set.of();
    private static volatile Set<Item> OVERRIDE_COOL_ITEMS = Set.of();
    private static volatile Set<Item> OVERRIDE_SPICY_ITEMS = Set.of();
    private static volatile Set<Item> OVERRIDE_ALCOHOL_ITEMS = Set.of();

    private TemperatureCatalog() {}

    public static void reloadOverrides() {
        try {
            OVERRIDE_HEAT_BLOCKS = parseBlockSet(TemperatureConfig.COMMON.extraHeatBlocks.get(), "extraHeatBlocks");
            OVERRIDE_MILD_BLOCKS = parseBlockSet(TemperatureConfig.COMMON.extraMildHeatBlocks.get(), "extraMildHeatBlocks");
            OVERRIDE_COLD_BLOCKS = parseBlockSet(TemperatureConfig.COMMON.extraColdBlocks.get(), "extraColdBlocks");
            OVERRIDE_WARM_ITEMS = parseItemSet(TemperatureConfig.COMMON.extraWarmingItems.get(), "extraWarmingItems");
            OVERRIDE_COOL_ITEMS = parseItemSet(TemperatureConfig.COMMON.extraCoolingItems.get(), "extraCoolingItems");
            OVERRIDE_SPICY_ITEMS = parseItemSet(TemperatureConfig.COMMON.extraSpicyItems.get(), "extraSpicyItems");
            OVERRIDE_ALCOHOL_ITEMS = parseItemSet(TemperatureConfig.COMMON.extraAlcoholItems.get(), "extraAlcoholItems");
            BLOCK_KIND_CACHE = new ConcurrentHashMap<>();
            FoliosTemperature.LOGGER.info("Reloaded Folio's Temperature TOML overrides (blocks:{}/{}/{}, items:{}/{}/{}/{}).",
                    OVERRIDE_HEAT_BLOCKS.size(), OVERRIDE_MILD_BLOCKS.size(), OVERRIDE_COLD_BLOCKS.size(),
                    OVERRIDE_WARM_ITEMS.size(), OVERRIDE_COOL_ITEMS.size(),
                    OVERRIDE_SPICY_ITEMS.size(), OVERRIDE_ALCOHOL_ITEMS.size());
        } catch (Throwable t) {
            FoliosTemperature.LOGGER.warn("Failed to reload TOML overrides: {}", t.getMessage());
        }
    }

    private static Set<Block> parseBlockSet(List<? extends String> raw, String field) {
        if (raw == null || raw.isEmpty()) return Set.of();
        Set<Block> out = new HashSet<>();
        for (String s : raw) {
            if (s == null || s.isBlank()) continue;
            ResourceLocation rl = ResourceLocation.tryParse(s.trim().toLowerCase(Locale.ROOT));
            if (rl == null) {
                FoliosTemperature.LOGGER.warn("Invalid block ID '{}' in {}", s, field);
                continue;
            }
            Optional<Block> opt = BuiltInRegistries.BLOCK.getOptional(rl);
            if (opt.isPresent()) out.add(opt.get());
            else FoliosTemperature.LOGGER.warn("Unknown block ID '{}' in {}", s, field);
        }
        return out;
    }

    private static Set<Item> parseItemSet(List<? extends String> raw, String field) {
        if (raw == null || raw.isEmpty()) return Set.of();
        Set<Item> out = new HashSet<>();
        for (String s : raw) {
            if (s == null || s.isBlank()) continue;
            ResourceLocation rl = ResourceLocation.tryParse(s.trim().toLowerCase(Locale.ROOT));
            if (rl == null) {
                FoliosTemperature.LOGGER.warn("Invalid item ID '{}' in {}", s, field);
                continue;
            }
            Optional<Item> opt = BuiltInRegistries.ITEM.getOptional(rl);
            if (opt.isPresent()) out.add(opt.get());
            else FoliosTemperature.LOGGER.warn("Unknown item ID '{}' in {}", s, field);
        }
        return out;
    }

    public static byte classifyBlock(Block b, BlockState state) {
        ConcurrentHashMap<Block, Byte> cache = BLOCK_KIND_CACHE;
        Byte cached = cache.get(b);
        if (cached != null) return cached;
        byte kind = computeBlockKind(b, state);
        cache.put(b, kind);
        return kind;
    }

    private static byte computeBlockKind(Block b, BlockState state) {
        if (OVERRIDE_HEAT_BLOCKS.contains(b)) return BK_EXTRA_HEAT;
        if (OVERRIDE_MILD_BLOCKS.contains(b)) return BK_EXTRA_MILD;
        if (OVERRIDE_COLD_BLOCKS.contains(b)) return BK_EXTRA_COLD;

        if (b == Blocks.LAVA) return BK_LAVA;
        if (b == Blocks.LAVA_CAULDRON) return BK_LAVA_CAULDRON;
        if (b == Blocks.POWDER_SNOW_CAULDRON) return BK_POWDER_SNOW_CAULDRON;
        if (b == Blocks.SOUL_CAMPFIRE) return BK_SOUL_CAMPFIRE;
        if (b instanceof CampfireBlock) {
            String cp = BuiltInRegistries.BLOCK.getKey(b).getPath().toLowerCase(Locale.ROOT);
            return cp.contains("soul") ? BK_SOUL_CAMPFIRE : BK_CAMPFIRE;
        }
        if (b == Blocks.SOUL_FIRE) return BK_SOUL_FIRE;
        if (b == Blocks.FIRE) return BK_FIRE;
        if (b == Blocks.MAGMA_BLOCK) return BK_MAGMA;
        if (b == Blocks.FURNACE || b == Blocks.BLAST_FURNACE || b == Blocks.SMOKER || b instanceof AbstractFurnaceBlock) return BK_FURNACE;
        if (b == Blocks.BREWING_STAND) return BK_BREWING;
        if (b == Blocks.NETHER_PORTAL) return BK_NETHER_PORTAL;
        if (b == Blocks.RESPAWN_ANCHOR) return BK_RESPAWN_ANCHOR;
        if (b == Blocks.WET_SPONGE) return BK_WET_SPONGE;
        if (b == Blocks.AMETHYST_BLOCK || b == Blocks.BUDDING_AMETHYST) return BK_AMETHYST;
        if (b == Blocks.JUKEBOX) return BK_JUKEBOX;
        if (b == Blocks.SOUL_TORCH || b == Blocks.SOUL_WALL_TORCH || b == Blocks.SOUL_LANTERN) return BK_SOUL_LIGHT;
        if (state.is(BlockTags.CANDLES)) return BK_CANDLE;
        if (b == Blocks.TORCH || b == Blocks.WALL_TORCH || b == Blocks.LANTERN) return BK_MILD_TORCH;
        if (b == Blocks.GLOWSTONE || b == Blocks.SHROOMLIGHT || b == Blocks.REDSTONE_LAMP || b == Blocks.JACK_O_LANTERN) return BK_MILD_LAMP;

        if (b == Blocks.BLUE_ICE) return BK_BLUE_ICE;
        if (b == Blocks.PACKED_ICE) return BK_PACKED_ICE;
        if (b == Blocks.ICE || b == Blocks.FROSTED_ICE) return BK_ICE;
        if (b == Blocks.POWDER_SNOW) return BK_POWDER_SNOW;
        if (b == Blocks.SNOW_BLOCK) return BK_SNOW_BLOCK;

        if (state.is(BlockTags.BEDS)) return BK_BED;
        if (b == Blocks.BOOKSHELF || b == Blocks.CHISELED_BOOKSHELF || b == Blocks.LECTERN) return BK_COMFORT_BOOK;
        if (b instanceof FlowerPotBlock || b == Blocks.FLOWER_POT || b == Blocks.AZALEA || b == Blocks.FLOWERING_AZALEA) return BK_COMFORT_GREENERY;
        if (b == Blocks.CAKE || b == Blocks.CRAFTING_TABLE || b == Blocks.BARREL) return BK_COMFORT_TABLE;
        if (state.is(BlockTags.BANNERS)) return BK_COMFORT_DECOR;
        if (state.is(BlockTags.WOOL) || state.is(BlockTags.WOOL_CARPETS)) return BK_COZY_DECOR;

        ResourceLocation key = BuiltInRegistries.BLOCK.getKey(b);
        String ns = key.getNamespace();
        String path = key.getPath();

        if (path.contains("copper_bulb")) return BK_MILD_LAMP;

        // Burnt mod: active embers / fire barrels / copper fire only
        if (TemperatureCompat.isBurntLoaded() && ns.equals("burnt")) {
            if (path.contains("smolder") || path.contains("smoulder")
                    || path.contains("ember") || path.contains("blaze_barrel")
                    || path.contains("fire_barrel") || path.contains("copper_fire")) {
                return BK_BURNT_HOT;
            }
        }

        // Create 6.0 blocks
        if (TemperatureCompat.isCreateLoaded()) {
            if (path.contains("blaze_burner")) return BK_BLAZE_BURNER;
            if (path.equals("steam_engine") && ns.equals("create")) return BK_STEAM_ENGINE;
        }

        // Brewin' And Chewin' blocks
        if (TemperatureCompat.isBrewinLoaded()) {
            if (path.contains("heating_cask")) return BK_HEATING_CASK;
            if (path.contains("ice_crate")) return BK_ICE_CRATE;
        }

        // Hearth & Harvest blocks
        if (TemperatureCompat.isHearthAndHarvestLoaded() && ns.equals("hearthandharvest")) {
            if (path.contains("cask") || path.contains("keg")) return BK_COMFORT_TABLE;
            if (path.contains("straw_rug") || path.contains("hay_rug")) return BK_COZY_DECOR;
        }

        // Starcatcher aquariums
        if (TemperatureCompat.isStarcatcherLoaded() && ns.equals("starcatcher") && path.contains("aquarium")) {
            return BK_COMFORT_DECOR;
        }

        // Farmer's Delight blocks + both singular/plural heat_source(s) tags
        if (TemperatureCompat.isFarmersDelightLoaded()) {
            if (path.contains("cooking_pot")) return BK_COOKING_POT;
            if (path.equals("skillet") || path.endsWith("_skillet")) return BK_SKILLET;
            if (path.contains("stove")) return BK_STOVE;
            if (state.is(FD_HEAT_SOURCES) || state.is(FD_HEAT_SOURCE)) return BK_HEAT_TAG;
        }

        // Alex's Mobs cozy floor decor
        if (TemperatureCompat.isAlexsMobsLoaded() && path.contains("bison_fur")) {
            return BK_COZY_DECOR;
        }

        if (state.is(HEAT_SOURCES)) return BK_HEAT_TAG;
        if (state.is(MILD_HEAT_SOURCES)) return BK_MILD_TAG;
        if (state.is(COLD_SOURCES)) return BK_COLD_TAG;
        return BK_INERT;
    }

    /** Base floor conduction offset in degC (metal & sun-baked floors handled contextually in physics). */
    public static double classifyFloorConduction(BlockState floor, BlockState feet) {
        if (isInsulatingFloor(feet) || isInsulatingFloor(floor)) {
            if (feet.is(BlockTags.WOOL_CARPETS) || floor.is(BlockTags.WOOL)) return +0.9;
            if (TemperatureCompat.isHearthAndHarvestLoaded()) {
                String p1 = BuiltInRegistries.BLOCK.getKey(floor.getBlock()).getPath();
                String p2 = BuiltInRegistries.BLOCK.getKey(feet.getBlock()).getPath();
                if (p1.contains("straw_rug") || p2.contains("straw_rug")
                        || p1.contains("hay_rug") || p2.contains("hay_rug")) {
                    return +0.8;
                }
            }
            if (TemperatureCompat.isAlexsMobsLoaded()) {
                String p1 = BuiltInRegistries.BLOCK.getKey(floor.getBlock()).getPath();
                String p2 = BuiltInRegistries.BLOCK.getKey(feet.getBlock()).getPath();
                if (p1.contains("bison_fur") || p2.contains("bison_fur")) return +1.4;
            }
            return +0.6;
        }
        Block fb = floor.getBlock();
        if (fb == Blocks.BLUE_ICE) return -2.8;
        if (fb == Blocks.PACKED_ICE) return -2.0;
        if (fb == Blocks.ICE || fb == Blocks.FROSTED_ICE || fb == Blocks.POWDER_SNOW) return -1.5;
        if (fb == Blocks.SNOW_BLOCK || feet.is(Blocks.SNOW)) return -1.0;
        if (fb == Blocks.MAGMA_BLOCK) return +2.2;
        if (fb == Blocks.MUD) return -0.6;
        if (fb == Blocks.SCULK || fb == Blocks.SCULK_CATALYST || fb == Blocks.SCULK_SHRIEKER || fb == Blocks.SCULK_SENSOR) return -0.4;
        if (floor.is(BlockTags.BASE_STONE_OVERWORLD) || floor.is(BlockTags.STONE_BRICKS)
                || fb == Blocks.COBBLESTONE || fb == Blocks.DEEPSLATE) return -0.5;
        return 0.0;
    }

    public static boolean isMetalFloorBlock(BlockState floor) {
        Block fb = floor.getBlock();
        if (fb == Blocks.IRON_BLOCK || fb == Blocks.RAW_IRON_BLOCK || fb == Blocks.GOLD_BLOCK
                || fb == Blocks.RAW_GOLD_BLOCK || fb == Blocks.NETHERITE_BLOCK
                || fb == Blocks.ANVIL || fb == Blocks.CHIPPED_ANVIL || fb == Blocks.DAMAGED_ANVIL) {
            return true;
        }
        String p = BuiltInRegistries.BLOCK.getKey(fb).getPath();
        return p.contains("copper")
                && !p.contains("ore") && !p.contains("grate") && !p.contains("bulb")
                && !p.contains("trapdoor") && !p.contains("door");
    }

    public static boolean isSunBakedFloorBlock(BlockState floor) {
        Block fb = floor.getBlock();
        return fb == Blocks.SAND || fb == Blocks.RED_SAND || fb == Blocks.SANDSTONE
                || fb == Blocks.RED_SANDSTONE || fb == Blocks.CUT_SANDSTONE || fb == Blocks.CUT_RED_SANDSTONE
                || fb == Blocks.BASALT || fb == Blocks.SMOOTH_BASALT || fb == Blocks.BLACKSTONE
                || floor.is(BlockTags.TERRACOTTA);
    }

    public static boolean isInsulatingFloor(BlockState s) {
        if (s.is(BlockTags.WOOL) || s.is(BlockTags.WOOL_CARPETS) || s.is(BlockTags.PLANKS)
                || s.is(BlockTags.LOGS)
                || s.is(BlockTags.WOODEN_SLABS) || s.is(BlockTags.BEDS) || s.is(Blocks.HAY_BLOCK)
                || s.is(Blocks.MOSS_BLOCK) || s.is(Blocks.MOSS_CARPET)) {
            return true;
        }
        String p = BuiltInRegistries.BLOCK.getKey(s.getBlock()).getPath();
        if (TemperatureCompat.isHearthAndHarvestLoaded() && (p.contains("straw_rug") || p.contains("hay_rug"))) {
            return true;
        }
        return TemperatureCompat.isAlexsMobsLoaded() && p.contains("bison_fur");
    }

    public static boolean isVesselEntity(Entity v) {
        if (v == null || v.isUnderWater()) return false;
        if (v instanceof Boat) return true;
        String id = BuiltInRegistries.ENTITY_TYPE.getKey(v.getType()).toString().toLowerCase(Locale.ROOT);
        return id.contains("boat") || id.contains("ship") || id.contains("raft") || id.contains("canoe")
                || id.contains("cog") || id.contains("brigg") || id.contains("galley") || id.contains("drakkar")
                || id.contains("galleon") || id.contains("caravel") || id.contains("dhow")
                || id.contains("cart") || id.contains("wagon") || id.contains("airship");
    }

    public static boolean isFishingRodItem(ItemStack stack) {
        if (stack.isEmpty()) return false;
        if (stack.getItem() instanceof FishingRodItem) return true;
        if (TemperatureCompat.isStarcatcherLoaded()) {
            String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().toLowerCase(Locale.ROOT);
            return id.startsWith("starcatcher:") && id.contains("rod");
        }
        return false;
    }

    public static boolean isMarshmallowItem(ItemStack stack) {
        if (stack.isEmpty()) return false;
        String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath().toLowerCase(Locale.ROOT);
        return id.contains("marshmallow");
    }

    public static boolean isCreateDivingId(String id) {
        if (!id.startsWith("create:")) return false;
        String path = id.substring("create:".length());
        return path.contains("diving_helmet") || path.contains("diving_boots")
                || path.equals("copper_backtank") || path.equals("netherite_backtank");
    }

    // ==================== ITEM CLASSIFICATION (PHYSICS + TOOLTIPS) ====================

    public static ItemTempTag classifyItemTag(ItemStack stack) {
        if (stack.isEmpty()) return ItemTempTag.NONE;
        Item item = stack.getItem();

        if (OVERRIDE_SPICY_ITEMS.contains(item)) return ItemTempTag.SPICY;
        if (OVERRIDE_ALCOHOL_ITEMS.contains(item)) return ItemTempTag.ALCOHOL;
        if (OVERRIDE_WARM_ITEMS.contains(item)) return ItemTempTag.WARMING;
        if (OVERRIDE_COOL_ITEMS.contains(item)) return ItemTempTag.COOLING;

        // Option A: Soul flames cool!
        if (item == Items.SOUL_TORCH || item == Items.SOUL_LANTERN) {
            return ItemTempTag.SOUL_COOL;
        }
        if (item == Items.TORCH || item == Items.LANTERN || item == Items.LAVA_BUCKET) {
            return ItemTempTag.POCKET_WARMER;
        }
        if (item == Items.SNOWBALL || item == Items.ICE || item == Items.PACKED_ICE
                || item == Items.BLUE_ICE || item == Items.POWDER_SNOW_BUCKET) {
            return ItemTempTag.COOL_PACK;
        }

        String id = BuiltInRegistries.ITEM.getKey(item).toString().toLowerCase(Locale.ROOT);
        List<String> t = tokenize(id);

        // Check Create diving gear & cardboard BEFORE ArmorItem (backtanks may not extend ArmorItem!)
        if (TemperatureCompat.isCreateLoaded() && id.startsWith("create:")) {
            if (isCreateDivingId(id)) return ItemTempTag.DIVING_GEAR;
            if (id.contains("cardboard_")) return ItemTempTag.INSULATED;
        }

        // Check Starcatcher sun hats
        if (TemperatureCompat.isStarcatcherLoaded() && id.startsWith("starcatcher:")
                && id.contains("fisherman") && id.contains("hat")) {
            return ItemTempTag.SUN_SHADE;
        }

        if (item == Items.TURTLE_HELMET) return ItemTempTag.SUN_SHADE;

        if (item instanceof ArmorItem armor) {
            if (TemperatureCompat.isAlexsMobsLoaded() && id.startsWith("alexsmobs:")) {
                if (id.contains("froststalker_helmet")) return ItemTempTag.FROST_GEAR;
                if (id.contains("crocodile_chestplate") || id.contains("roadrunner_boots")) return ItemTempTag.HEAT_GEAR;
                if (id.contains("frontier_cap")) return ItemTempTag.INSULATED;
                if (id.contains("sombrero") || id.contains("rocky_chestplate") || id.contains("spiked_turtle_shell")) {
                    return ItemTempTag.SUN_SHADE;
                }
            }
            if (armor.getMaterial().is(ArmorMaterials.NETHERITE)) return ItemTempTag.NETHER_WARD;
            if (isInsulatingArmor(armor, t)) return ItemTempTag.INSULATED;
            if (isSunHeatingMetalArmor(armor)) return ItemTempTag.HEAT_TRAPPING;
            return ItemTempTag.NONE;
        }

        if (!stack.has(DataComponents.FOOD) && hasAnyToken(t, "lantern", "torch")
                && !id.contains("sea_lantern") && !id.contains("redstone_torch") && !id.contains("jack_o_lantern")) {
            return hasAnyToken(t, "soul") ? ItemTempTag.SOUL_COOL : ItemTempTag.POCKET_WARMER;
        }

        if (item instanceof PotionItem) {
            PotionContents contents = stack.get(DataComponents.POTION_CONTENTS);
            if (contents != null) {
                if (contents.is(Potions.FIRE_RESISTANCE) || contents.is(Potions.LONG_FIRE_RESISTANCE)) {
                    return ItemTempTag.NONE;
                }
                if (contents.is(Potions.WATER)) return ItemTempTag.COOLING;
            }
        }

        if (item == Items.MILK_BUCKET) return ItemTempTag.NONE;
        if (item == Items.HONEY_BOTTLE) return ItemTempTag.WARMING;
        if (item == Items.SWEET_BERRIES || item == Items.GLOW_BERRIES) return ItemTempTag.COOLING;

        UseAnim anim = stack.getUseAnimation();
        boolean edibleOrDrinkable = stack.has(DataComponents.FOOD)
                || anim == UseAnim.EAT || anim == UseAnim.DRINK;
        if (!edibleOrDrinkable) return ItemTempTag.NONE;

        // STRICT ORDER:
        if (isNonAlcoholicRefreshment(t, id)) return ItemTempTag.COOLING;
        if (isIcyOrChilledFood(t, id)) return ItemTempTag.COOLING;
        if (isSpicyFood(t)) return ItemTempTag.SPICY;
        if (isHotDrinkOrStew(stack, t)) return ItemTempTag.WARMING;
        if (isAlcoholDrink(t, id)) return ItemTempTag.ALCOHOL;
        if (isColdDrinkOrFruit(stack, t)) return ItemTempTag.COOLING;
        return ItemTempTag.NONE;
    }

    public static boolean isInsulatingArmor(ArmorItem armor, List<String> t) {
        if (armor.getMaterial().is(ArmorMaterials.LEATHER)) return true;
        return hasAnyToken(t, "wool", "fur", "parka", "coat", "scarf", "pelt", "fleece",
                "knit", "winter", "thermal", "cloak", "frontier", "cardboard");
    }

    public static boolean isSunHeatingMetalArmor(ArmorItem armor) {
        return armor.getMaterial().is(ArmorMaterials.IRON)
                || armor.getMaterial().is(ArmorMaterials.GOLD)
                || armor.getMaterial().is(ArmorMaterials.NETHERITE)
                || armor.getMaterial().is(ArmorMaterials.CHAIN);
    }

    private static boolean isNonAlcoholicRefreshment(List<String> t, String id) {
        if (hasAdjacentTokens(t, "root", "beer") || hasAdjacentTokens(t, "ginger", "beer")) return true;
        if (hasAdjacentTokens(t, "glittering", "grenadine")) return true;
        return id.startsWith("farmersdelight:") && hasAdjacentTokens(t, "apple", "cider");
    }

    public static boolean isIcyOrChilledFood(List<String> t, String id) {
        if (hasAdjacentTokens(t, "root", "beer") || hasAdjacentTokens(t, "ginger", "beer")) return false;
        if (hasAdjacentTokens(t, "iced", "tea") || hasAdjacentTokens(t, "sweet", "tea")
                || hasAdjacentTokens(t, "iced", "coffee")
                || hasAdjacentTokens(t, "cold", "brew") || hasAdjacentTokens(t, "ice", "cream")
                || hasAdjacentTokens(t, "shaved", "ice") || hasAdjacentTokens(t, "big", "popsicle")
                || hasAdjacentTokens(t, "peach", "tapioca") || hasAdjacentTokens(t, "green", "water")
                || hasAdjacentTokens(t, "agua", "fresca") || hasAdjacentTokens(t, "cold", "noodles")
                || hasAdjacentTokens(t, "cold", "soba") || hasAdjacentTokens(t, "chilled", "soba")
                || hasAdjacentTokens(t, "glow", "berry") && hasAnyToken(t, "custard")) {
            return true;
        }
        return hasAnyToken(t, "iced", "frozen", "chilled", "peppermint", "mint", "popsicle", "sorbet",
                "slush", "slushie", "smoothie", "milkshake", "sherbet", "gelato", "granita", "affogato",
                "snowcone",
                "shirayuki", "mizuyokan", "gazpacho", "lassi", "horchata", "kompot", "cucumber",
                "blueberry", "raspberry", "grape", "grapes")
                || id.endsWith(":ice");
    }

    public static boolean isSpicyFood(List<String> t) {
        return hasAnyToken(t, "chili", "chilli", "curry", "vindaloo", "sambal", "rendang", "spicy",
                "jalapeno", "habanero", "harissa", "salsa", "wasabi", "sriracha", "tabasco",
                "cayenne", "jerk", "kimchi", "fiery", "inferno")
                || (hasAnyToken(t, "pepper") && !hasAnyToken(t, "bell", "mint"))
                || hasAdjacentTokens(t, "hot", "sauce")
                || hasAdjacentTokens(t, "chili", "oil");
    }

    public static boolean isHotDrinkOrStew(ItemStack stack, List<String> t) {
        if (hasAnyToken(t, "tea", "sencha", "oolong", "hojicha", "matcha", "chai", "tisane",
                "cocoa", "coffee", "espresso", "latte", "mocha", "broth")) {
            return true;
        }
        if (hasAdjacentTokens(t, "hot", "chocolate") || hasAdjacentTokens(t, "chocolate", "milk")
                || hasAdjacentTokens(t, "builders", "tea") || hasAdjacentTokens(t, "fiery", "fondue")
                || hasAdjacentTokens(t, "hot", "toddy") || hasAdjacentTokens(t, "mulled", "wine")) {
            return true;
        }
        return stack.is(WARMING_FOODS)
                || stack.is(Items.MUSHROOM_STEW) || stack.is(Items.RABBIT_STEW)
                || stack.is(Items.BEETROOT_SOUP) || stack.is(Items.SUSPICIOUS_STEW)
                || hasAnyToken(t, "soup", "stew", "ramen", "porridge", "oatmeal", "noodle", "noodles",
                "pho", "udon", "laksa", "gumbo", "jambalaya", "pozole", "borscht", "minestrone",
                "goulash", "chowder", "bisque", "dumpling", "dumplings", "congee", "fondue",
                "miso", "grits", "gluhwein");
    }

    public static boolean isAlcoholDrink(List<String> t, String id) {
        if (isNonAlcoholicRefreshment(t, id) || hasAnyToken(t, "vinegar")) return false;
        if (hasAdjacentTokens(t, "hard", "cider") || hasAdjacentTokens(t, "bloody", "mary")
                || hasAdjacentTokens(t, "pale", "jane") || hasAdjacentTokens(t, "dread", "nog")
                || hasAdjacentTokens(t, "withering", "dross") || hasAdjacentTokens(t, "salty", "folly")
                || hasAdjacentTokens(t, "strongroot", "ale") || hasAdjacentTokens(t, "saccharine", "rum")
                || hasAdjacentTokens(t, "steel", "toe") || hasAdjacentTokens(t, "egg", "grog")
                || hasAdjacentTokens(t, "red", "rum") || hasAdjacentTokens(t, "van", "allen")) {
            return true;
        }
        if (hasAnyToken(t, "vodka", "mead", "rum", "stout", "grog", "whiskey", "brandy",
                "wine", "sake", "suigei", "ale", "lager", "liquor", "gin", "beer", "booze",
                "bourbon", "tequila", "absinthe", "moonshine", "perry", "kvass",
                "mio", "burgundy", "champagne")) {
            return true;
        }
        return TemperatureCompat.isBrewinLoaded()
                && id.startsWith("brewinandchewin:")
                && hasAnyToken(t, "tankard", "mug");
    }

    public static boolean isColdDrinkOrFruit(ItemStack stack, List<String> t) {
        if (hasAdjacentTokens(t, "hard", "cider")) return false;
        return stack.is(COOLING_FOODS)
                || stack.is(Items.MELON_SLICE)
                || hasAnyToken(t, "juice", "water", "lemonade", "soda", "cola", "cider", "squash",
                "tonic", "kombucha", "melon", "coconut");
    }

    public static boolean isHeartyMeal(ItemStack stack, List<String> t) {
        if (stack.is(Items.POTATO) || stack.is(Items.POISONOUS_POTATO) || hasAnyToken(t, "poisonous")) {
            return false;
        }
        return stack.has(DataComponents.FOOD) && (hasAnyToken(t,
                "cooked", "steak", "roast", "roasted", "baked", "burger", "pie", "pasta",
                "pizza", "quiche", "lasagna", "fried", "patty", "ham", "bacon", "sausage",
                "kebab", "skewer", "cutlet", "bread", "rice", "roll", "feast",
                "salmon", "cod", "tuna", "crab", "shrimp", "pancake", "pancakes",
                "waffle", "waffles", "potato")
                || hasAdjacentTokens(t, "hot", "dog")
                || hasAdjacentTokens(t, "cherry", "pie"));
    }

    // ==================== BIOME CLIMATE CATALOG (VANILLA + TERRALITH 2.6.2) ====================

    public record BiomeClimate(
            double baseAmbientC,
            double humidityPct,
            String biomeFlag,
            boolean desert, boolean coldDesert, boolean badlands, boolean snowyBadlands,
            boolean savanna, boolean jungle, boolean swamp, boolean volcanic, boolean hotSprings,
            boolean glacial, boolean oasis, boolean deepDark, boolean lushCave, boolean dripstone,
            boolean saltCave, boolean specialCave, boolean mushroom, boolean cherry, boolean acacia,
            boolean oceanOrRiver, boolean warmRiver, boolean warmOcean, boolean lukewarmOcean,
            boolean coldOcean, boolean frozenOcean, boolean beach, boolean skylands,
            double waterSurfaceC, double waterDeepC,
            boolean soulNether, boolean warpedNether, boolean crimsonNether, boolean basaltNether,
            boolean infernoNether, boolean visceralNether, boolean crystalNether,
            boolean endSulfur, boolean endLush, boolean endCrystal, boolean endSmall,
            boolean endHighlands, boolean endChorus
    ) {}

    public static BiomeClimate classifyBiome(Level level, Holder<Biome> holder, String biomePath,
                                             float rawBiomeTemp, float downfall) {
        List<String> b = tokenize(biomePath);
        boolean isNether = level.dimension() == Level.NETHER || level.dimensionType().ultraWarm();
        boolean isEnd = level.dimension() == Level.END;
        boolean isOcean = holder.is(BiomeTags.IS_OCEAN) || hasAnyToken(b, "ocean");
        boolean isRiver = holder.is(BiomeTags.IS_RIVER) || hasAnyToken(b, "river");
        boolean isOceanOrRiver = isOcean || isRiver;
        boolean isBeach = hasAnyToken(b, "beach", "shore", "dunes");
        boolean skylands = hasAnyToken(b, "skylands");

        boolean desert = false, coldDesert = false, badlands = false, snowyBadlands = false;
        boolean savanna = false, jungle = false, swamp = false, volcanic = false, hotSprings = false;
        boolean glacial = false, oasis = false, deepDark = false, lushCave = false, dripstone = false;
        boolean saltCave = false, specialCave = false, mushroom = false, cherry = false, acacia = false;
        boolean warmRiver = false, warmOcean = false, lukewarmOcean = false, coldOcean = false, frozenOcean = false;
        boolean soulNether = false, warpedNether = false, crimsonNether = false, basaltNether = false;
        boolean infernoNether = false, visceralNether = false, crystalNether = false;
        boolean endSulfur = false, endLush = false, endCrystal = false, endSmall = false, endHighlands = false, endChorus = false;

        double ambientC;
        double humidityPct = Mth.clamp(downfall * 85.0 + 10.0, 12.0, 95.0);
        double waterSurfC = 16.0;
        double waterDeepC = 5.0;
        String flag = "";

        if (isNether) {
            humidityPct = 10.0;
            if (hasAnyToken(b, "soul", "withered", "abyss", "bone", "toxic")) {
                ambientC = 33.5; soulNether = true; flag = "nether_soul";
            } else if (hasAnyToken(b, "warped", "weeping", "overgrown")) {
                ambientC = 38.0; warpedNether = true; flag = "nether_warped";
            } else if (hasAnyToken(b, "visceral", "flesh", "blood")) {
                ambientC = 44.5; visceralNether = true; flag = "nether_visceral";
            } else if (hasAnyToken(b, "crimson", "undergrowth")) {
                ambientC = 44.0; crimsonNether = true; flag = "nether_crimson";
            } else if (hasAnyToken(b, "crystalline", "crystal", "quartz")) {
                ambientC = 43.0; crystalNether = true; flag = "nether_crystal";
            } else if (hasAnyToken(b, "inferno", "erupting", "magma", "blaze", "brimstone", "hell")) {
                ambientC = 49.0; infernoNether = true; flag = "nether_inferno";
            } else if (hasAnyToken(b, "basalt", "volcanic", "ash", "caldera")) {
                ambientC = 47.0; basaltNether = true; flag = "nether_basalt";
            } else {
                ambientC = 44.5; flag = "nether";
            }
        } else if (isEnd) {
            humidityPct = 15.0;
            if (hasAnyToken(b, "sulfur", "sulphur", "geyser", "thermal")) {
                ambientC = 6.5; endSulfur = true; flag = "end_sulfur";
            } else if (hasAnyToken(b, "lush", "amber", "blossom", "oasis", "garden", "umbrella", "reef", "wilds")) {
                ambientC = 1.5; endLush = true; flag = "end_lush";
            } else if (hasAnyToken(b, "crystal", "frost", "ice", "star", "astral", "shadow", "corruption")) {
                ambientC = -14.0; endCrystal = true; flag = "end_crystal";
            } else if (hasAnyToken(b, "small", "barrens", "void", "outer", "flats")) {
                ambientC = -12.5; endSmall = true; flag = "end_small";
            } else if (hasAnyToken(b, "highlands")) {
                ambientC = -9.5; endHighlands = true; flag = "end_highlands";
            } else if (hasAnyToken(b, "chorus", "megalith", "mushroom")) {
                ambientC = -6.5; endChorus = true; flag = "end_chorus";
            } else {
                ambientC = -8.0; flag = "end";
            }
        } else {
            // Explicit ocean biome tiers (fixes warm_ocean bug!)
            if (isOcean) {
                humidityPct = 78.0;
                if (hasAnyToken(b, "frozen", "ice", "icy")) {
                    frozenOcean = true; ambientC = 0.0; waterSurfC = 1.0; waterDeepC = -1.0;
                } else if (hasAnyToken(b, "cold")) {
                    coldOcean = true; ambientC = 8.5; waterSurfC = 8.0; waterDeepC = 2.0;
                } else if (hasAnyToken(b, "lukewarm")) {
                    lukewarmOcean = true; ambientC = 21.0; waterSurfC = 21.0; waterDeepC = 11.0;
                } else if (hasAnyToken(b, "warm")) {
                    warmOcean = true; ambientC = 25.0; waterSurfC = 25.0; waterDeepC = 15.0;
                } else {
                    ambientC = 16.0; waterSurfC = 16.0; waterDeepC = 5.0;
                }
            } else if (hasAnyToken(b, "warm") && hasAnyToken(b, "river")) {
                ambientC = 22.5; warmRiver = true; humidityPct = 65.0;
                waterSurfC = 22.5; waterDeepC = 18.0;
            } else if (hasAnyToken(b, "oasis") || hasAdjacentTokens(b, "lush", "desert") || hasAdjacentTokens(b, "mirage", "isles")) {
                ambientC = 24.5; oasis = true; humidityPct = 52.0;
                waterSurfC = 22.0; waterDeepC = 17.0;
            } else if (hasAnyToken(b, "hot") && hasAnyToken(b, "springs")
                    || hasAnyToken(b, "yellowstone", "geyser")
                    || (hasAnyToken(b, "thermal") && !hasAnyToken(b, "caves"))) {
                ambientC = 22.5; hotSprings = true; humidityPct = 78.0;
                waterSurfC = 32.0; waterDeepC = 30.0;
            } else if (hasAnyToken(b, "thermal") && hasAnyToken(b, "caves")) {
                ambientC = 32.5; volcanic = true; hotSprings = true; specialCave = true; humidityPct = 72.0;
                waterSurfC = 32.0; waterDeepC = 30.0;
            } else if (hasAnyToken(b, "mantle")) {
                ambientC = 35.5; volcanic = true; specialCave = true; humidityPct = 20.0;
                waterSurfC = 28.0; waterDeepC = 25.0;
            } else if (hasAnyToken(b, "frostfire")) {
                ambientC = -7.0; glacial = true; specialCave = true; humidityPct = 40.0;
                waterSurfC = 1.0; waterDeepC = -1.0;
            } else if (hasAdjacentTokens(b, "salt", "caves")) {
                ambientC = 12.0; saltCave = true; specialCave = true; humidityPct = 28.0;
                waterSurfC = 11.0; waterDeepC = 9.0;
            } else if (hasAdjacentTokens(b, "desert", "caves")) {
                ambientC = 24.0; specialCave = true; humidityPct = 18.0;
                waterSurfC = 19.0; waterDeepC = 14.0;
            } else if (hasAdjacentTokens(b, "fungal", "caves")) {
                ambientC = 17.0; mushroom = true; specialCave = true; humidityPct = 78.0;
                waterSurfC = 15.0; waterDeepC = 12.0;
            } else if (skylands && hasAnyToken(b, "winter")) {
                ambientC = -5.5; glacial = true;
                waterSurfC = 1.5; waterDeepC = 0.0;
            } else if (hasAnyToken(b, "alpha") && hasAnyToken(b, "winter")) {
                ambientC = -4.0; glacial = true;
                waterSurfC = 2.0; waterDeepC = 0.5;
            } else if (hasAnyToken(b, "cold") && (hasAnyToken(b, "desert") || hasAnyToken(b, "shrubland"))) {
                ambientC = 2.0; coldDesert = true; humidityPct = 20.0;
                waterSurfC = 6.0; waterDeepC = 3.0;
            } else if (hasAnyToken(b, "snowy") && (hasAnyToken(b, "badlands") || hasAnyToken(b, "mesa"))) {
                ambientC = 1.5; snowyBadlands = true; humidityPct = 28.0;
                waterSurfC = 5.0; waterDeepC = 2.0;
            } else if (hasAnyToken(b, "glacial", "siberian", "tundra", "permafrost", "muskeg", "wintry")
                    || (hasAnyToken(b, "ice") && hasAnyToken(b, "marsh"))
                    || (hasAnyToken(b, "frozen") && hasAnyToken(b, "cliffs"))) {
                ambientC = hasAnyToken(b, "glacial") ? -8.5 : -5.5;
                glacial = true; humidityPct = 45.0;
                waterSurfC = 1.0; waterDeepC = -1.0;
            } else if (hasAnyToken(b, "volcanic", "volcano", "caldera", "obsidian")) {
                ambientC = 32.5; volcanic = true; humidityPct = 22.0;
                waterSurfC = 24.0; waterDeepC = 19.0;
            } else if (hasAdjacentTokens(b, "deep", "dark")) {
                ambientC = 8.0; deepDark = true; specialCave = true; humidityPct = 60.0;
                waterSurfC = 7.0; waterDeepC = 5.0;
            } else if (hasAdjacentTokens(b, "lush", "caves") || hasAdjacentTokens(b, "underground", "jungle")) {
                ambientC = 20.0; lushCave = true; specialCave = true; humidityPct = 88.0;
                waterSurfC = 18.0; waterDeepC = 15.0;
            } else if (hasAnyToken(b, "dripstone")) {
                ambientC = 13.0; dripstone = true; specialCave = true; humidityPct = 72.0;
                waterSurfC = 11.0; waterDeepC = 9.0;
            } else if (hasAdjacentTokens(b, "cloud", "forest")) {
                ambientC = 13.5; humidityPct = 88.0;
                waterSurfC = 12.0; waterDeepC = 8.0;
            } else if (hasAnyToken(b, "desert", "sands", "dunes")
                    || (hasAnyToken(b, "arid") && hasAnyToken(b, "highlands"))
                    || holder.is(C_IS_DESERT)) {
                ambientC = 31.5; desert = true; humidityPct = 14.0;
                waterSurfC = 22.0; waterDeepC = 16.0;
            } else if (holder.is(BiomeTags.IS_BADLANDS) || holder.is(C_IS_BADLANDS)
                    || hasAnyToken(b, "badlands", "mesa", "canyon", "bryce")
                    || hasAdjacentTokens(b, "sandstone", "valley")) {
                ambientC = 29.5; badlands = true; humidityPct = 20.0;
                waterSurfC = 21.0; waterDeepC = 15.0;
            } else if (holder.is(BiomeTags.IS_SAVANNA) || holder.is(C_IS_SAVANNA)
                    || hasAnyToken(b, "savanna", "shrubland", "brushland", "scrubland", "steppe", "dryland")) {
                ambientC = hasAnyToken(b, "hot", "ashen") ? 28.5 : 26.0;
                savanna = true; acacia = hasAnyToken(b, "savanna"); humidityPct = 32.0;
                waterSurfC = 20.0; waterDeepC = 14.0;
            } else if (holder.is(BiomeTags.IS_JUNGLE) || hasAnyToken(b, "jungle", "rainforest", "tropical")) {
                ambientC = 27.5; jungle = true; humidityPct = 88.0;
                waterSurfC = 23.0; waterDeepC = 16.0;
            } else if (holder.is(C_IS_SWAMP) || hasAnyToken(b, "swamp", "mangrove", "bayou", "bog", "marsh", "mire", "wetland", "orchid")) {
                ambientC = 22.0; swamp = true; humidityPct = 86.0;
                waterSurfC = 18.0; waterDeepC = 13.0;
            } else if (hasAnyToken(b, "mushroom", "fungal")) {
                ambientC = 19.0; mushroom = true; humidityPct = 62.0;
                waterSurfC = 16.5; waterDeepC = 11.0;
            } else if (hasAnyToken(b, "cherry", "sakura", "lavender", "mystic", "origin")) {
                ambientC = hasAnyToken(b, "snowy") ? -1.5 : 17.5;
                cherry = hasAnyToken(b, "cherry", "sakura");
                waterSurfC = hasAnyToken(b, "snowy") ? 2.5 : 15.5;
                waterDeepC = hasAnyToken(b, "snowy") ? 0.5 : 9.0;
            } else if (hasAnyToken(b, "alpine", "crag", "summit", "peaks", "yosemite", "emerald", "scarlet", "painted")
                    && rawBiomeTemp < 0.40f) {
                ambientC = 4.0;
                waterSurfC = 5.0; waterDeepC = 2.0;
            } else {
                ambientC = 9.5 + Mth.clamp(rawBiomeTemp, -0.7f, 1.3f) * 13.5;
                if (holder.is(C_IS_SNOWY) || holder.is(C_IS_ICY)
                        || hasAnyToken(b, "snow", "snowy", "frozen", "ice", "icy")) {
                    ambientC = Math.min(ambientC, -4.5);
                }
                if (holder.is(C_IS_COLD)) ambientC -= 4.0;
                if (holder.is(C_IS_HOT) && !savanna) ambientC += 2.5;
                if (hasAdjacentTokens(b, "skylands", "summer")) ambientC += 3.5;

                if (isRiver) {
                    waterSurfC = Mth.clamp(ambientC, 4.0, 22.0);
                    waterDeepC = Math.max(2.0, waterSurfC - 3.5);
                } else {
                    waterSurfC = Mth.clamp(ambientC - 1.0, 2.0, 22.0);
                    waterDeepC = Math.max(1.0, waterSurfC - 6.0);
                }
            }
        }

        return new BiomeClimate(
                ambientC, humidityPct, flag,
                desert, coldDesert, badlands, snowyBadlands,
                savanna, jungle, swamp, volcanic, hotSprings,
                glacial, oasis, deepDark, lushCave, dripstone,
                saltCave, specialCave, mushroom, cherry, acacia,
                isOceanOrRiver, warmRiver, warmOcean, lukewarmOcean,
                coldOcean, frozenOcean, isBeach, skylands,
                waterSurfC, waterDeepC,
                soulNether, warpedNether, crimsonNether, basaltNether,
                infernoNether, visceralNether, crystalNether,
                endSulfur, endLush, endCrystal, endSmall, endHighlands, endChorus
        );
    }

    // ==================== TOKEN HELPERS ====================

    public static List<String> tokenize(String s) {
        List<String> out = new ArrayList<>();
        if (s == null || s.isEmpty()) return out;
        int start = -1;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean sep = (c == '.' || c == '_' || c == '-' || c == ':' || c == '/' || c == ' ');
            if (!sep && start == -1) start = i;
            else if (sep && start != -1) {
                out.add(s.substring(start, i));
                start = -1;
            }
        }
        if (start != -1) out.add(s.substring(start));
        return out;
    }

    public static boolean hasAnyToken(List<String> tokens, String... targets) {
        for (String tok : tokens) {
            for (String tgt : targets) {
                if (tok.equals(tgt)) return true;
            }
        }
        return false;
    }

    public static boolean hasAdjacentTokens(List<String> tokens, String first, String second) {
        for (int i = 0; i < tokens.size() - 1; i++) {
            if (tokens.get(i).equals(first) && tokens.get(i + 1).equals(second)) return true;
        }
        return false;
    }
}
