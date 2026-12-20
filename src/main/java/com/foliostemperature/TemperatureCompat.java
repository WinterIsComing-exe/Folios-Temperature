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

import java.lang.reflect.Method;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Isolated soft-compatibility layer.
 * Every optional mod hook is strictly gated on ModList.get().isLoaded(...).
 */
public final class TemperatureCompat {
    private static boolean sereneLoaded;
    private static boolean thirstLoaded;
    private static boolean createLoaded;
    private static boolean curiosLoaded;
    private static boolean farmersDelightLoaded;
    private static boolean brewinLoaded;
    private static boolean hearthAndHarvestLoaded;
    private static boolean youkaisFeastsLoaded;
    private static boolean burntLoaded;
    private static boolean alexsMobsLoaded;
    private static boolean comfortsLoaded;
    private static boolean starcatcherLoaded;

    private static boolean thirstScanDone;
    private static boolean curiosScanDone;
    private static boolean createSpeedScanDone;

    private static Method getSeasonStateMethod;
    private static Method usesSeasonsMethod;
    private static Method getSubSeasonMethod;
    private static Method getDayMethod;
    private static Method getSubSeasonDurationMethod;
    private static Method getSeasonCycleTicksMethod;
    private static Method getCycleDurationMethod;

    private static AttachmentType<?> thirstAttachment;
    private static Method thirstAddExhaustion;
    private static Method thirstGetThirst;

    private static Method curiosGetInvMethod;
    private static Method curiosGetEquippedMethod;
    private static Method createFanGetSpeedMethod;

    private TemperatureCompat() {}

    public static boolean isSereneLoaded() { return sereneLoaded; }
    public static boolean isThirstLoaded() { return thirstLoaded; }
    public static boolean isCreateLoaded() { return createLoaded; }
    public static boolean isCuriosLoaded() { return curiosLoaded; }
    public static boolean isFarmersDelightLoaded() { return farmersDelightLoaded; }
    public static boolean isBrewinLoaded() { return brewinLoaded; }
    public static boolean isHearthAndHarvestLoaded() { return hearthAndHarvestLoaded; }
    public static boolean isYoukaisFeastsLoaded() { return youkaisFeastsLoaded; }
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
                FoliosTemperature.LOGGER.info("Serene Seasons detected: continuous sub-season + solar curve enabled.");
            } catch (Throwable t) {
                sereneLoaded = false;
                FoliosTemperature.LOGGER.warn("Serene Seasons API lookup failed; disabling season compat.");
            }
        }

        thirstLoaded = mods.isLoaded("thirst");
        if (thirstLoaded) {
            FoliosTemperature.LOGGER.info("Thirst Was Taken detected: safe hydration hook enabled.");
        }

        createLoaded = mods.isLoaded("create");
        if (createLoaded) {
            FoliosTemperature.LOGGER.info("Create detected: Blaze Burners, Steam Engines, Diving Suits, Cardboard & blowing Encased Fans enabled.");
        }

        curiosLoaded = mods.isLoaded("curios");
        if (curiosLoaded) {
            FoliosTemperature.LOGGER.info("Curios API detected: tiered belt lantern thermal hook enabled (Soul cools, regular warms).");
        }

        farmersDelightLoaded = mods.isLoaded("farmersdelight");
        brewinLoaded = mods.isLoaded("brewinandchewin");
        hearthAndHarvestLoaded = mods.isLoaded("hearthandharvest");
        youkaisFeastsLoaded = mods.isLoaded("youkaisfeasts");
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
        if (youkaisFeastsLoaded) sb.append("YoukaisFeasts ");
        if (burntLoaded) sb.append("Burnt ");
        if (alexsMobsLoaded) sb.append("AlexsMobs ");
        if (comfortsLoaded) sb.append("Comforts ");
        if (starcatcherLoaded) sb.append("Starcatcher ");
        return sb.length() == 0 ? "Vanilla-only" : sb.toString().trim();
    }

    private static double computeSeasonWave(Level level) {
        if (!isSereneEnabled() || getSeasonStateMethod == null || getSubSeasonMethod == null) return Double.NaN;
        try {
            if (usesSeasonsMethod != null) {
                Object uses = usesSeasonsMethod.invoke(null, level);
                if (uses instanceof Boolean b && !b) return Double.NaN;
            } else if (level.dimension() != Level.OVERWORLD) {
                return Double.NaN;
            }
            Object state = getSeasonStateMethod.invoke(null, level);
            if (state == null) return Double.NaN;

            double angle;
            if (getSeasonCycleTicksMethod != null && getCycleDurationMethod != null) {
                double cycleTicks = ((Number) getSeasonCycleTicksMethod.invoke(state)).doubleValue();
                double cycleDur = Math.max(1.0, ((Number) getCycleDurationMethod.invoke(state)).doubleValue());
                angle = (((cycleTicks % cycleDur) / cycleDur) - 0.375) * (Math.PI * 2.0);
            } else {
                Object subObj = getSubSeasonMethod.invoke(state);
                if (!(subObj instanceof Enum<?> subEnum)) return Double.NaN;
                double subIndex = subEnum.ordinal();
                if (getDayMethod != null && getSubSeasonDurationMethod != null) {
                    double day = ((Number) getDayMethod.invoke(state)).doubleValue();
                    double subDur = Math.max(1.0, ((Number) getSubSeasonDurationMethod.invoke(state)).doubleValue());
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

    public static double getSeasonAmbientOffset(Level level, double baseBiomeTemp) {
        double wave = computeSeasonWave(level);
        if (!Double.isFinite(wave)) return 0.0;
        double latDamp = (baseBiomeTemp > 1.3 || (baseBiomeTemp >= 0.93 && baseBiomeTemp <= 0.97)) ? 0.40 : 1.0;
        return wave * (wave >= 0 ? 7.5 : 11.5) * latDamp
                * FoliosTemperature.TemperatureConfig.COMMON.seasonStrength.get();
    }

    /** Summer sun hits 1.20x stronger, winter sun hits 0.60x weaker. Returns 1.0 when seasons inactive. */
    public static double getSeasonSolarMultiplier(Level level) {
        double wave = computeSeasonWave(level);
        if (!Double.isFinite(wave)) return 1.0;
        return Mth.clamp(0.90 + wave * 0.30, 0.60, 1.20);
    }

    private static void ensureThirstScanned() {
        if (thirstScanDone || !thirstLoaded) return;
        thirstScanDone = true;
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
        if (thirstAttachment == null) {
            FoliosTemperature.LOGGER.warn("Thirst Was Taken is installed, but no matching attachment type was found.");
        }
    }

    public static void applyHeatThirstExhaustion(ServerPlayer player, float amount) {
        if (!thirstLoaded || !FoliosTemperature.TemperatureConfig.COMMON.enableThirstCompat.get() || amount <= 0.0f) return;
        // Match Thirst Was Taken's own Fire Resistance dehydration protection
        if (player.hasEffect(MobEffects.FIRE_RESISTANCE)) return;
        ensureThirstScanned();
        if (thirstAttachment == null) return;
        try {
            Object d = player.getData(thirstAttachment);
            if (d == null) return;
            if (thirstAddExhaustion == null) {
                for (Method m : d.getClass().getMethods()) {
                    if ((m.getName().equals("addExhaustion") || m.getName().equals("increaseExhaustion"))
                            && m.getParameterCount() == 1
                            && (m.getParameterTypes()[0] == float.class || m.getParameterTypes()[0] == double.class)) {
                        thirstAddExhaustion = m;
                        break;
                    }
                }
            }
            if (thirstAddExhaustion != null && thirstAddExhaustion.getDeclaringClass().isInstance(d)) {
                if (thirstAddExhaustion.getParameterTypes()[0] == double.class) {
                    thirstAddExhaustion.invoke(d, (double) amount);
                } else {
                    thirstAddExhaustion.invoke(d, amount);
                }
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Polls Thirst Was Taken hydration ratio [0..1] and detects external drink jumps
     * WITHOUT overwriting a stronger cooling drink buff.
     */
    public static double pollThirstRatioAndDrinkCheck(ServerPlayer player,
                                                      TemperatureData.PlayerTempData tempData,
                                                      boolean inRain) {
        if (!thirstLoaded || !FoliosTemperature.TemperatureConfig.COMMON.enableThirstCompat.get()) return 1.0;
        ensureThirstScanned();
        if (thirstAttachment == null) return 1.0;
        try {
            Object d = player.getData(thirstAttachment);
            if (d == null) return 1.0;
            if (thirstGetThirst == null) {
                for (Method m : d.getClass().getMethods()) {
                    if ((m.getName().equals("getThirst") || m.getName().equals("getThirstLevel")) && m.getParameterCount() == 0) {
                        thirstGetThirst = m;
                        break;
                    }
                }
            }
            if (thirstGetThirst != null && thirstGetThirst.getDeclaringClass().isInstance(d)) {
                double curr = ((Number) thirstGetThirst.invoke(d)).doubleValue();
                boolean canApplyCool = tempData.loginTicks > 60
                        && tempData.suppressThirstDrinkTicks == 0
                        && (tempData.foodBuffTicks == 0
                        || (tempData.foodBuffKind == 2 && tempData.foodBuffTicks < 250));
                double jump = curr - tempData.prevThirstVal;
                if (canApplyCool && tempData.prevThirstVal >= 0 && jump >= 1.0 && jump <= 12.0) {
                    double mult = tempData.bodyTemp >= 38.4 ? 1.5 : 1.0;
                    tempData.setFoodBuff(2, (inRain ? -1.0 : -1.15) * mult, 650);
                    tempData.setScenarioMoment(inRain ? "rainwater" : "cool_drink", 70);
                    if (tempData.bodyTemp > 38.0) tempData.setComfort(2, 420);
                    TemperatureEffects.whisper(player, tempData,
                            inRain ? "rainwater_drink" : "cold_drink", 0x6AD4F5, 1200, false, false);
                }
                tempData.prevThirstVal = curr;
                return Mth.clamp(curr / 20.0, 0.0, 1.0);
            }
        } catch (Throwable ignored) {}
        return 1.0;
    }

    /**
     * Tiered hands-free belt lantern thermal effect from Curios (Traveler's Lantern).
     * Option A: Soul lanterns cool (-1.2C), copper warms (+1.5C), regular warms (+1.8C).
     */
    public static double getCuriosThermalBonus(ServerPlayer player) {
        if (!curiosLoaded || !FoliosTemperature.TemperatureConfig.COMMON.enableCuriosCompat.get()) return 0.0;
        try {
            if (!curiosScanDone) {
                curiosScanDone = true;
                Class<?> api = Class.forName("top.theillusivec4.curios.api.CuriosApi");
                curiosGetInvMethod = api.getMethod("getCuriosInventory", LivingEntity.class);
            }
            if (curiosGetInvMethod == null) return 0.0;
            Object optObj = curiosGetInvMethod.invoke(null, player);
            if (!(optObj instanceof Optional<?> opt) || opt.isEmpty()) return 0.0;
            Object handler = opt.get();
            if (curiosGetEquippedMethod == null) {
                curiosGetEquippedMethod = handler.getClass().getMethod("getEquippedCurios");
            }
            Object invObj = curiosGetEquippedMethod.invoke(handler);
            if (!(invObj instanceof IItemHandler inv)) return 0.0;

            double bestWarm = 0.0;
            double bestCool = 0.0;
            for (int i = 0; i < inv.getSlots(); i++) {
                ItemStack stack = inv.getStackInSlot(i);
                if (stack.isEmpty()) continue;
                String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().toLowerCase(Locale.ROOT);
                if (id.contains("sea_lantern") || id.contains("redstone_torch") || id.contains("jack_o_lantern")) continue;
                if (id.contains("lantern") || id.contains("torch") || id.contains("hand_warmer")) {
                    if (id.contains("soul")) {
                        bestCool = Math.min(bestCool, -1.2);
                    } else if (id.contains("copper")) {
                        bestWarm = Math.max(bestWarm, 1.5);
                    } else {
                        bestWarm = Math.max(bestWarm, 1.8);
                    }
                }
            }
            return Mth.clamp(bestWarm + bestCool, -1.5, 2.0);
        } catch (Throwable ignored) {
            return 0.0;
        }
    }

    /** Returns rotational speed of a Create Encased Fan (blowing-only check in scanner). */
    public static float getCreateFanSpeed(ServerLevel level, BlockPos fanPos) {
        if (!isCreateEnabled()) return 0.0f;
        try {
            BlockEntity be = level.getBlockEntity(fanPos);
            if (be == null) return 0.0f;
            if (!createSpeedScanDone) {
                createSpeedScanDone = true;
                for (Method m : be.getClass().getMethods()) {
                    if (m.getName().equals("getSpeed") && m.getParameterCount() == 0) {
                        createFanGetSpeedMethod = m;
                        break;
                    }
                }
            }
            if (createFanGetSpeedMethod != null && createFanGetSpeedMethod.getDeclaringClass().isInstance(be)) {
                return ((Number) createFanGetSpeedMethod.invoke(be)).floatValue();
            }
            return 0.0f;
        } catch (Throwable ignored) {
            return 0.0f;
        }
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
