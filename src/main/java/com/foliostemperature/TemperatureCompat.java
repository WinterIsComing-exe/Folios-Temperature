package com.foliostemperature;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.attachment.AttachmentType;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.registries.NeoForgeRegistries;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe isolated soft-compatibility layer.
 * All optional mod hooks are strictly gated on ModList.get().isLoaded(...)
 * and use volatile lazy-cached reflection plus tick-throttled season/curios caches.
 */
public final class TemperatureCompat {
    public record CuriosThermal(double warmDryBonus, double soulCoolBonus) {
        public static final CuriosThermal NONE = new CuriosThermal(0.0, 0.0);
    }

    private record SeasonCacheEntry(int levelId, long gameTime, long dayTime, double wave) {}

    private static volatile boolean sereneLoaded;
    private static volatile boolean thirstLoaded;
    private static volatile boolean createLoaded;
    private static volatile boolean curiosLoaded;
    private static volatile boolean farmersDelightLoaded;
    private static volatile boolean brewinLoaded;
    private static volatile boolean hearthAndHarvestLoaded;
    private static volatile boolean burntLoaded;
    private static volatile boolean alexsMobsLoaded;
    private static volatile boolean comfortsLoaded;
    private static volatile boolean starcatcherLoaded;

    private static volatile boolean thirstScanDone;
    private static volatile boolean curiosScanDone;
    private static volatile boolean createFanScanDone;

    private static volatile Method getSeasonStateMethod;
    private static volatile Method usesSeasonsMethod;
    private static volatile Method getSubSeasonMethod;
    private static volatile Method getDayMethod;
    private static volatile Method getSubSeasonDurationMethod;
    private static volatile Method getSeasonCycleTicksMethod;
    private static volatile Method getCycleDurationMethod;

    private static volatile AttachmentType<?> thirstAttachment;
    private static volatile Method thirstAddExhaustion;
    private static volatile Method thirstGetThirst;

    private static volatile Method curiosGetInvMethod;
    private static volatile Method curiosGetEquippedMethod;

    private static volatile Method createFanGetSpeedMethod;
    private static volatile Field createAirCurrentField;
    private static volatile Field createPushingField;

    private static final ConcurrentHashMap<ResourceLocation, SeasonCacheEntry> SEASON_CACHE = new ConcurrentHashMap<>();

    private TemperatureCompat() {}

    public static boolean isSereneLoaded() { return sereneLoaded; }
    public static boolean isThirstLoaded() { return thirstLoaded; }
    public static boolean isCreateLoaded() { return createLoaded; }
    public static boolean isCuriosLoaded() { return curiosLoaded; }
    public static boolean isFarmersDelightLoaded() { return farmersDelightLoaded; }
    public static boolean isBrewinLoaded() { return brewinLoaded; }
    public static boolean isHearthAndHarvestLoaded() { return hearthAndHarvestLoaded; }
    public static boolean isBurntLoaded() { return burntLoaded; }
    public static boolean isAlexsMobsLoaded() { return alexsMobsLoaded; }
    public static boolean isComfortsLoaded() { return comfortsLoaded; }
    public static boolean isStarcatcherLoaded() { return starcatcherLoaded; }

    public static boolean isThirstActive() {
        return thirstLoaded
                && FoliosTemperature.TemperatureConfig.COMMON.enableThirstCompat.get()
                && thirstAttachment != null;
    }

    public static boolean isCreateEnabled() {
        return createLoaded && FoliosTemperature.TemperatureConfig.COMMON.enableCreateCompat.get();
    }

    public static boolean isSereneEnabled() {
        return sereneLoaded && FoliosTemperature.TemperatureConfig.COMMON.enableSereneSeasonsCompat.get();
    }

    public static void clearSeasonCache() {
        SEASON_CACHE.clear();
    }

    public static void init() {
        ModList mods = ModList.get();

        sereneLoaded = mods.isLoaded("sereneseasons");
        if (sereneLoaded) {
            try {
                Class<?> helperClass = Class.forName("sereneseasons.api.season.SeasonHelper");
                getSeasonStateMethod = helperClass.getMethod("getSeasonState", Level.class);
                try {
                    usesSeasonsMethod = helperClass.getMethod("usesSeasons", Level.class);
                } catch (Throwable ignored) {}
                Class<?> stateClass = Class.forName("sereneseasons.api.season.ISeasonState");
                getSubSeasonMethod = stateClass.getMethod("getSubSeason");
                try { getDayMethod = stateClass.getMethod("getDay"); } catch (Throwable ignored) {}
                try { getSubSeasonDurationMethod = stateClass.getMethod("getSubSeasonDuration"); } catch (Throwable ignored) {}
                try { getSeasonCycleTicksMethod = stateClass.getMethod("getSeasonCycleTicks"); } catch (Throwable ignored) {}
                try { getCycleDurationMethod = stateClass.getMethod("getCycleDuration"); } catch (Throwable ignored) {}
                FoliosTemperature.LOGGER.info("Serene Seasons detected: cached continuous sub-season + solar curve enabled.");
            } catch (Throwable t) {
                sereneLoaded = false;
                FoliosTemperature.LOGGER.warn("Serene Seasons API lookup failed; disabling season compat.");
            }
        }

        thirstLoaded = mods.isLoaded("thirst");
        if (thirstLoaded) {
            FoliosTemperature.LOGGER.info("Thirst Was Taken detected: heat-sweat hydration hook enabled.");
        }

        createLoaded = mods.isLoaded("create");
        if (createLoaded) {
            FoliosTemperature.LOGGER.info("Create detected: Blaze Burners, Steam Engines, Diving Suits, Cardboard & blowing Encased Fans enabled.");
        }

        curiosLoaded = mods.isLoaded("curios");
        if (curiosLoaded) {
            FoliosTemperature.LOGGER.info("Curios API detected: cached belt lantern thermal hook enabled (Soul cools, regular warms dry).");
        }

        farmersDelightLoaded = mods.isLoaded("farmersdelight");
        brewinLoaded = mods.isLoaded("brewinandchewin");
        hearthAndHarvestLoaded = mods.isLoaded("hearthandharvest");
        burntLoaded = mods.isLoaded("burnt");
        alexsMobsLoaded = mods.isLoaded("alexsmobs");
        comfortsLoaded = mods.isLoaded("comforts");
        starcatcherLoaded = mods.isLoaded("starcatcher");
    }

    public static String getActiveHooksSummary() {
        StringBuilder sb = new StringBuilder();
        if (isSereneEnabled()) sb.append("SereneSeasons ");
        if (thirstLoaded && FoliosTemperature.TemperatureConfig.COMMON.enableThirstCompat.get()) {
            sb.append(thirstAttachment != null ? "Thirst(OK) " : "Thirst(NoAttach) ");
        }
        if (isCreateEnabled()) sb.append("Create ");
        if (curiosLoaded && FoliosTemperature.TemperatureConfig.COMMON.enableCuriosCompat.get()) sb.append("Curios ");
        if (farmersDelightLoaded) sb.append("FD ");
        if (brewinLoaded) sb.append("B&C ");
        if (hearthAndHarvestLoaded) sb.append("H&H ");
        if (burntLoaded) sb.append("Burnt ");
        if (alexsMobsLoaded) sb.append("AlexsMobs ");
        if (comfortsLoaded) sb.append("Comforts ");
        if (starcatcherLoaded) sb.append("Starcatcher ");
        return sb.length() == 0 ? "Vanilla-only" : sb.toString().trim();
    }

    private static double getCachedSeasonWave(Level level) {
        if (!isSereneEnabled() || getSeasonStateMethod == null || getSubSeasonMethod == null) return Double.NaN;
        ResourceLocation dimKey = level.dimension().location();
        int levelId = System.identityHashCode(level);
        long gameTime = level.getGameTime();
        long dayTime = level.getDayTime();

        SeasonCacheEntry cached = SEASON_CACHE.get(dimKey);
        if (cached != null
                && cached.levelId() == levelId
                && gameTime >= cached.gameTime() && (gameTime - cached.gameTime()) < 60L
                && Math.abs(dayTime - cached.dayTime()) < 100L) {
            return cached.wave();
        }

        double wave = computeSeasonWaveUncached(level);
        SEASON_CACHE.put(dimKey, new SeasonCacheEntry(levelId, gameTime, dayTime, wave));
        return wave;
    }

    private static double computeSeasonWaveUncached(Level level) {
        try {
            Method uses = usesSeasonsMethod;
            if (uses != null) {
                Object usesObj = uses.invoke(null, level);
                if (usesObj instanceof Boolean b && !b) return Double.NaN;
            } else if (level.dimension() != Level.OVERWORLD) {
                return Double.NaN;
            }
            Object state = getSeasonStateMethod.invoke(null, level);
            if (state == null) return Double.NaN;

            double angle;
            Method cycleTicksM = getSeasonCycleTicksMethod;
            Method cycleDurM = getCycleDurationMethod;
            if (cycleTicksM != null && cycleDurM != null) {
                double cycleTicks = ((Number) cycleTicksM.invoke(state)).doubleValue();
                double cycleDur = Math.max(1.0, ((Number) cycleDurM.invoke(state)).doubleValue());
                angle = (((cycleTicks % cycleDur) / cycleDur) - 0.375) * (Math.PI * 2.0);
            } else {
                Object subObj = getSubSeasonMethod.invoke(state);
                if (!(subObj instanceof Enum<?> subEnum)) return Double.NaN;
                double subIndex = subEnum.ordinal();
                Method dayM = getDayMethod;
                Method subDurM = getSubSeasonDurationMethod;
                if (dayM != null && subDurM != null) {
                    double day = ((Number) dayM.invoke(state)).doubleValue();
                    double subDur = Math.max(1.0, ((Number) subDurM.invoke(state)).doubleValue());
                    subIndex += Mth.clamp((day % subDur) / subDur, 0.0, 0.99);
                }
                angle = ((subIndex - 4.5) / 12.0) * (Math.PI * 2.0);
            }
            double w = Math.cos(angle);
            return Double.isFinite(w) ? Mth.clamp(w, -1.0, 1.0) : Double.NaN;
        } catch (Throwable t) {
            return Double.NaN;
        }
    }

    /**
     * Seasonal ambient offset using explicit biome climate flags instead of brittle temp float checks.
     */
    public static double getSeasonAmbientOffset(Level level, boolean tropicalOrAridDamped, boolean swampDamped) {
        double wave = getCachedSeasonWave(level);
        if (!Double.isFinite(wave)) return 0.0;
        double latDamp = tropicalOrAridDamped ? 0.40 : (swampDamped ? 0.60 : 1.0);
        return wave * (wave >= 0 ? 7.5 : 11.5) * latDamp
                * FoliosTemperature.TemperatureConfig.COMMON.seasonStrength.get();
    }

    /** Summer sun hits 1.20x stronger, winter sun hits 0.60x weaker. Returns 1.0 when seasons inactive. */
    public static double getSeasonSolarMultiplier(Level level) {
        double wave = getCachedSeasonWave(level);
        if (!Double.isFinite(wave)) return 1.0;
        return Mth.clamp(0.90 + wave * 0.30, 0.60, 1.20);
    }

    private static void ensureThirstScanned() {
        if (thirstScanDone || !thirstLoaded) return;
        synchronized (TemperatureCompat.class) {
            if (thirstScanDone || !thirstLoaded) return;
            AttachmentType<?> best = null;
            int bestScore = -1;
            for (Map.Entry<ResourceKey<AttachmentType<?>>, AttachmentType<?>> e : NeoForgeRegistries.ATTACHMENT_TYPES.entrySet()) {
                ResourceLocation loc = e.getKey().location();
                if (!loc.getNamespace().equals("thirst")) continue;
                String path = loc.getPath().toLowerCase(Locale.ROOT);
                int score = path.equals("player_thirst") || path.equals("thirst_data") ? 100
                        : (path.equals("thirst") ? 90
                        : (path.contains("player") && path.contains("thirst") ? 80
                        : (path.contains("thirst") ? 60
                        : (path.contains("player") ? 40 : 10))));
                if (score > bestScore) {
                    bestScore = score;
                    best = e.getValue();
                }
            }
            thirstAttachment = best;
            thirstScanDone = true;
            if (best == null) {
                FoliosTemperature.LOGGER.warn("Thirst Was Taken is installed, but no matching attachment type was found.");
            }
        }
    }

    public static void applyHeatThirstExhaustion(ServerPlayer player, float amount) {
        if (!thirstLoaded || !FoliosTemperature.TemperatureConfig.COMMON.enableThirstCompat.get() || amount <= 0.0f) return;
        if (player.hasEffect(MobEffects.FIRE_RESISTANCE)) return;
        ensureThirstScanned();
        AttachmentType<?> attach = thirstAttachment;
        if (attach == null) return;
        try {
            Object d = player.getData(attach);
            if (d == null) return;
            Method mAdd = thirstAddExhaustion;
            if (mAdd == null) {
                for (Method m : d.getClass().getMethods()) {
                    if ((m.getName().equals("addExhaustion") || m.getName().equals("increaseExhaustion"))
                            && m.getParameterCount() == 1
                            && (m.getParameterTypes()[0] == float.class || m.getParameterTypes()[0] == double.class)) {
                        mAdd = m;
                        thirstAddExhaustion = m;
                        break;
                    }
                }
            }
            if (mAdd != null && mAdd.getDeclaringClass().isInstance(d)) {
                if (mAdd.getParameterTypes()[0] == double.class) {
                    mAdd.invoke(d, (double) amount);
                } else {
                    mAdd.invoke(d, amount);
                }
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Polls Thirst Was Taken hydration ratio [0..1] and detects external drink jumps
     * (canteen / hand-cupped water) into the independent cool food channel + skin drop.
     */
    public static double pollThirstRatioAndDrinkCheck(ServerPlayer player,
                                                      TemperatureData.PlayerTempData tempData,
                                                      boolean inRain) {
        if (!thirstLoaded || !FoliosTemperature.TemperatureConfig.COMMON.enableThirstCompat.get()) return 1.0;
        ensureThirstScanned();
        AttachmentType<?> attach = thirstAttachment;
        if (attach == null) return 1.0;
        try {
            Object d = player.getData(attach);
            if (d == null) return 1.0;
            Method mGet = thirstGetThirst;
            if (mGet == null) {
                for (Method m : d.getClass().getMethods()) {
                    if ((m.getName().equals("getThirst") || m.getName().equals("getThirstLevel")) && m.getParameterCount() == 0) {
                        mGet = m;
                        thirstGetThirst = m;
                        break;
                    }
                }
            }
            if (mGet != null && mGet.getDeclaringClass().isInstance(d)) {
                double curr = ((Number) mGet.invoke(d)).doubleValue();
                boolean canApplyCool = tempData.loginTicks > 60
                        && tempData.suppressThirstDrinkTicks == 0
                        && tempData.coolFoodTicks < 250;
                double jump = curr - tempData.prevThirstVal;
                if (canApplyCool && tempData.prevThirstVal >= 0 && jump >= 1.0 && jump <= 12.0) {
                    double mult = tempData.coreTemp >= 38.4 ? 1.5 : 1.0;
                    tempData.setCoolFood((inRain ? -1.0 : -1.15) * mult, 650);
                    tempData.skinTemp = Mth.clamp(tempData.skinTemp - (inRain ? 1.8 : 2.2), 4.0, 44.5);
                    if (tempData.coreTemp >= 36.4) {
                        tempData.setScenarioMoment(inRain ? "rainwater" : "cool_drink", 70);
                        TemperatureEffects.whisper(player, tempData,
                                inRain ? "rainwater_drink" : "cold_drink", 0x6AD4F5, 1800, false, false);
                    }
                }
                tempData.prevThirstVal = curr;
                return Mth.clamp(curr / 20.0, 0.0, 1.0);
            }
        } catch (Throwable ignored) {}
        return 1.0;
    }

    /**
     * Scans Curios belt lanterns/warmers (called on armorDirty / every 20t, NOT every tick).
     * Separates dry-only warm bonus (muted underwater) from eerie Soul cooling (active everywhere).
     */
    public static CuriosThermal scanCuriosThermal(ServerPlayer player) {
        if (!curiosLoaded || !FoliosTemperature.TemperatureConfig.COMMON.enableCuriosCompat.get()) {
            return CuriosThermal.NONE;
        }
        try {
            if (!curiosScanDone) {
                synchronized (TemperatureCompat.class) {
                    if (!curiosScanDone) {
                        Class<?> api = Class.forName("top.theillusivec4.curios.api.CuriosApi");
                        curiosGetInvMethod = api.getMethod("getCuriosInventory", LivingEntity.class);
                        curiosScanDone = true;
                    }
                }
            }
            Method getInv = curiosGetInvMethod;
            if (getInv == null) return CuriosThermal.NONE;
            Object optObj = getInv.invoke(null, player);
            if (!(optObj instanceof Optional<?> opt) || opt.isEmpty()) return CuriosThermal.NONE;
            Object handler = opt.get();
            Method getEq = curiosGetEquippedMethod;
            if (getEq == null) {
                getEq = handler.getClass().getMethod("getEquippedCurios");
                curiosGetEquippedMethod = getEq;
            }
            Object invObj = getEq.invoke(handler);
            if (!(invObj instanceof IItemHandler inv)) return CuriosThermal.NONE;

            double bestWarm = 0.0;
            double bestSoulCool = 0.0;
            for (int i = 0; i < inv.getSlots(); i++) {
                ItemStack stack = inv.getStackInSlot(i);
                if (stack.isEmpty()) continue;
                String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().toLowerCase(Locale.ROOT);
                if (id.contains("sea_lantern") || id.contains("redstone_torch") || id.contains("jack_o_lantern")) continue;
                List<String> tokens = TemperatureCatalog.tokenize(id);
                boolean isWarmer = TemperatureCatalog.hasAnyToken(tokens, "lantern", "torch")
                        || TemperatureCatalog.hasAdjacentTokens(tokens, "hand", "warmer");
                if (!isWarmer) continue;
                if (TemperatureCatalog.hasAnyToken(tokens, "soul")) {
                    bestSoulCool = Math.min(bestSoulCool, -1.2);
                } else if (TemperatureCatalog.hasAnyToken(tokens, "copper")) {
                    bestWarm = Math.max(bestWarm, 1.5);
                } else {
                    bestWarm = Math.max(bestWarm, 1.8);
                }
            }
            return new CuriosThermal(Mth.clamp(bestWarm, 0.0, 2.0), Mth.clamp(bestSoulCool, -1.5, 0.0));
        } catch (Throwable ignored) {
            return CuriosThermal.NONE;
        }
    }

    /**
     * Returns rotational speed of a Create Encased Fan ONLY if it is actively BLOWING outward.
     * Suction fans (pushing == false) return 0.0f. Falls back safely if fields differ across versions.
     */
    public static float getCreateFanBlowSpeed(ServerLevel level, BlockPos fanPos) {
        if (!isCreateEnabled()) return 0.0f;
        try {
            BlockEntity be = level.getBlockEntity(fanPos);
            if (be == null) return 0.0f;
            if (!createFanScanDone) {
                synchronized (TemperatureCompat.class) {
                    if (!createFanScanDone) {
                        for (Method m : be.getClass().getMethods()) {
                            if (m.getName().equals("getSpeed") && m.getParameterCount() == 0) {
                                createFanGetSpeedMethod = m;
                                break;
                            }
                        }
                        createAirCurrentField = findFieldRecursive(be.getClass(), "airCurrent");
                        if (createAirCurrentField != null) {
                            createPushingField = findFieldRecursive(createAirCurrentField.getType(), "pushing");
                        }
                        createFanScanDone = true;
                    }
                }
            }
            Method speedM = createFanGetSpeedMethod;
            if (speedM == null || !speedM.getDeclaringClass().isInstance(be)) return 0.0f;
            float absSpeed = Math.abs(((Number) speedM.invoke(be)).floatValue());
            if (absSpeed < 4.0f) return 0.0f;

            Field acField = createAirCurrentField;
            Field pushField = createPushingField;
            if (acField != null && pushField != null && acField.getDeclaringClass().isInstance(be)) {
                Object ac = acField.get(be);
                if (ac != null && pushField.getDeclaringClass().isInstance(ac)) {
                    Object pushingObj = pushField.get(ac);
                    if (pushingObj instanceof Boolean pushing && !pushing) {
                        return 0.0f; // suction mode — pulls air away instead of blowing toward player
                    }
                }
            }
            return absSpeed;
        } catch (Throwable ignored) {
            return 0.0f;
        }
    }

    private static Field findFieldRecursive(Class<?> type, String name) {
        Class<?> cur = type;
        while (cur != null && cur != Object.class) {
            try {
                Field f = cur.getField(name);
                return f;
            } catch (NoSuchFieldException ignored) {}
            try {
                Field f = cur.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (Throwable ignored) {}
            cur = cur.getSuperclass();
        }
        return null;
    }

    /** Detects Brewin' And Chewin' Tipsy effect cleanly only when the mod is installed. */
    public static boolean hasTipsyEffect(ServerPlayer player) {
        if (!brewinLoaded) return false;
        for (MobEffectInstance inst : player.getActiveEffects()) {
            ResourceLocation key = BuiltInRegistries.MOB_EFFECT.getKey(inst.getEffect().value());
            if (key != null && key.getPath().toLowerCase(Locale.ROOT).contains("tipsy")) {
                return true;
            }
        }
        return false;
    }
}
