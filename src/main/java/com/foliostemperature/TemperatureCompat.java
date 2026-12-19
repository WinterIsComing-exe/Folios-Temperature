package com.foliostemperature;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffectInstance;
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
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

public final class TemperatureCompat {
    private static boolean sereneLoaded, thirstLoaded, createLoaded, curiosLoaded, sableLoaded;
    private static boolean thirstScanDone, curiosScanDone, createSpeedScanDone, sableScanDone;

    private static Method getSeasonStateMethod, usesSeasonsMethod, getSubSeasonMethod;
    private static Method getDayMethod, getSubSeasonDurationMethod, getSeasonCycleTicksMethod, getCycleDurationMethod;

    private static AttachmentType<?> thirstAttachment;
    private static Method thirstAddExhaustion, thirstGetThirst;

    private static Method curiosGetInvMethod, curiosGetEquippedMethod;
    private static Method createFanGetSpeedMethod;

    private static Object sableCompanionInstance;
    private static Method sableGetContainingMethod;

    private TemperatureCompat() {}

    public static boolean isThirstActive() {
        return thirstLoaded && FoliosTemperature.TemperatureConfig.COMMON.enableThirstCompat.get() && thirstAttachment != null;
    }

    public static boolean isCreateEnabled() {
        return createLoaded && FoliosTemperature.TemperatureConfig.COMMON.enableCreateCompat.get();
    }

    public static boolean isSableLoaded() {
        return sableLoaded;
    }

    public static void init() {
        sereneLoaded = ModList.get().isLoaded("sereneseasons");
        if (sereneLoaded) {
            try {
                Class<?> helperClass = Class.forName("sereneseasons.api.season.SeasonHelper");
                getSeasonStateMethod = helperClass.getMethod("getSeasonState", Level.class);
                try { usesSeasonsMethod = helperClass.getMethod("usesSeasons", Level.class); } catch (Throwable ignored) {}
                Class<?> stateClass = Class.forName("sereneseasons.api.season.ISeasonState");
                getSubSeasonMethod = stateClass.getMethod("getSubSeason");
                try { getDayMethod = stateClass.getMethod("getDay"); } catch (Throwable ignored) {}
                try { getSubSeasonDurationMethod = stateClass.getMethod("getSubSeasonDuration"); } catch (Throwable ignored) {}
                try { getSeasonCycleTicksMethod = stateClass.getMethod("getSeasonCycleTicks"); } catch (Throwable ignored) {}
                try { getCycleDurationMethod = stateClass.getMethod("getCycleDuration"); } catch (Throwable ignored) {}
                FoliosTemperature.LOGGER.info("Serene Seasons detected! Continuous sub-season curve enabled.");
            } catch (Throwable t) {
                sereneLoaded = false;
            }
        }

        thirstLoaded = ModList.get().isLoaded("thirst");
        if (thirstLoaded) {
            FoliosTemperature.LOGGER.info("Thirst Was Taken detected! Safe hydration hook enabled.");
        }

        createLoaded = ModList.get().isLoaded("create");
        if (createLoaded) {
            FoliosTemperature.LOGGER.info("Create detected! Blaze Burner, Encased Fan AC/Heat/Suction Venting enabled.");
        }

        curiosLoaded = ModList.get().isLoaded("curios");
        if (curiosLoaded) {
            FoliosTemperature.LOGGER.info("Curios API detected! Tiered belt lantern warmth enabled.");
        }

        sableLoaded = ModList.get().isLoaded("sable");
        if (sableLoaded) {
            FoliosTemperature.LOGGER.info("Sable detected! Throttled sub-level cabin awareness enabled.");
        }
    }

    public static double getSeasonAmbientOffset(Level level, double baseBiomeTemp) {
        if (!sereneLoaded || !FoliosTemperature.TemperatureConfig.COMMON.enableSereneSeasonsCompat.get()
                || getSeasonStateMethod == null || getSubSeasonMethod == null) return 0.0;
        try {
            if (usesSeasonsMethod != null) {
                Object uses = usesSeasonsMethod.invoke(null, level);
                if (uses instanceof Boolean b && !b) return 0.0;
            } else if (level.dimension() != Level.OVERWORLD) {
                return 0.0;
            }
            Object state = getSeasonStateMethod.invoke(null, level);
            if (state == null) return 0.0;

            double angle;
            if (getSeasonCycleTicksMethod != null && getCycleDurationMethod != null) {
                double cycleTicks = ((Number) getSeasonCycleTicksMethod.invoke(state)).doubleValue();
                double cycleDur = Math.max(1.0, ((Number) getCycleDurationMethod.invoke(state)).doubleValue());
                angle = (((cycleTicks % cycleDur) / cycleDur) - 0.375) * (Math.PI * 2.0);
            } else {
                Object subObj = getSubSeasonMethod.invoke(state);
                if (!(subObj instanceof Enum<?> subEnum)) return 0.0;
                double subIndex = subEnum.ordinal();
                if (getDayMethod != null && getSubSeasonDurationMethod != null) {
                    double day = ((Number) getDayMethod.invoke(state)).doubleValue();
                    double subDur = Math.max(1.0, ((Number) getSubSeasonDurationMethod.invoke(state)).doubleValue());
                    subIndex += Mth.clamp((day % subDur) / subDur, 0.0, 0.99);
                }
                angle = ((subIndex - 4.5) / 12.0) * (Math.PI * 2.0);
            }
            double wave = Math.cos(angle);
            double latDamp = baseBiomeTemp > 1.3 ? 0.40 : 1.0;
            return wave * (wave >= 0 ? 7.5 : 11.5) * latDamp
                    * FoliosTemperature.TemperatureConfig.COMMON.seasonStrength.get();
        } catch (Throwable t) {
            return 0.0;
        }
    }

    /** Picks the highest-priority Thirst Was Taken attachment deterministically. */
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
    }

    public static void applyHeatThirstExhaustion(ServerPlayer player, float amount) {
        if (!thirstLoaded || !FoliosTemperature.TemperatureConfig.COMMON.enableThirstCompat.get() || amount <= 0.0f) return;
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
            if (thirstAddExhaustion != null) {
                if (thirstAddExhaustion.getParameterTypes()[0] == double.class) {
                    thirstAddExhaustion.invoke(d, (double) amount);
                } else {
                    thirstAddExhaustion.invoke(d, amount);
                }
            }
        } catch (Throwable ignored) {}
    }

    public static double pollThirstRatioAndDrinkCheck(ServerPlayer player,
                                                      FoliosTemperature.TemperatureData.PlayerTempData tempData,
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
            if (thirstGetThirst != null) {
                double curr = ((Number) thirstGetThirst.invoke(d)).doubleValue();
                boolean canApplyCool = tempData.loginTicks > 60
                        && tempData.suppressThirstDrinkTicks == 0
                        && (tempData.foodBuffTicks == 0 || tempData.foodBuffKind == 2);
                double jump = curr - tempData.prevThirstVal;
                // Ignore huge jumps (e.g. command refill or respawn sync)
                if (canApplyCool && tempData.prevThirstVal >= 0 && jump >= 1.0 && jump <= 12.0) {
                    tempData.setFoodBuff(2, inRain ? -0.95 : -1.1, 600);
                    tempData.setScenarioMoment(inRain ? "Rainwater" : "Cool Drink", 70);
                    if (tempData.bodyTemp > 38.0) tempData.setComfort(2, 400);
                    FoliosTemperature.TemperatureEffects.whisper(player, tempData,
                            inRain ? "rainwater_drink" : "cold_drink", 0x6AD4F5, 1200, false);
                }
                tempData.prevThirstVal = curr;
                return Mth.clamp(curr / 20.0, 0.0, 1.0);
            }
        } catch (Throwable ignored) {}
        return 1.0;
    }

    /** Tiered hands-free belt lantern warmth from Curios (Traveler's Lantern: regular/copper/soul). */
    public static double getCuriosWarmthBonus(ServerPlayer player) {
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

            double bonus = 0.0;
            for (int i = 0; i < inv.getSlots(); i++) {
                ItemStack stack = inv.getStackInSlot(i);
                if (stack.isEmpty()) continue;
                String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().toLowerCase(Locale.ROOT);
                if (id.contains("sea_lantern") || id.contains("redstone_torch")) continue;
                if (id.contains("lantern") || id.contains("torch") || id.contains("hand_warmer")) {
                    double tier = id.contains("soul") ? 1.0 : (id.contains("copper") ? 1.5 : 1.8);
                    bonus = Math.max(bonus, tier);
                }
            }
            return bonus;
        } catch (Throwable ignored) {
            return 0.0;
        }
    }

    /**
     * Returns signed rotational speed of a Create Encased Fan (positive = blow, negative = suck, 0 = off).
     * Returns Float.NaN if unable to read speed safely.
     */
    public static float getCreateFanSpeed(ServerLevel level, BlockPos fanPos) {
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

    /**
     * Throttled check (call ONLY inside the 10-tick scan, never per-tick!) for whether the player
     * is currently standing inside a Sable / Create Aeronautics sub-level airship.
     */
    public static boolean isInsideSableSubLevel(ServerLevel level, BlockPos pos) {
        if (!sableLoaded) return false;
        try {
            if (!sableScanDone) {
                sableScanDone = true;
                Class<?> api = Class.forName("dev.ryanhcode.sable.companion.SableCompanion");
                Field instField = api.getField("INSTANCE");
                sableCompanionInstance = instField.get(null);
                if (sableCompanionInstance != null) {
                    for (Method m : sableCompanionInstance.getClass().getMethods()) {
                        if (m.getName().equals("getContaining") && m.getParameterCount() == 2
                                && m.getParameterTypes()[0].isAssignableFrom(ServerLevel.class)) {
                            sableGetContainingMethod = m;
                            break;
                        }
                    }
                }
            }
            if (sableCompanionInstance != null && sableGetContainingMethod != null) {
                Object sub = sableGetContainingMethod.invoke(sableCompanionInstance, level, pos);
                return sub != null;
            }
        } catch (Throwable ignored) {
            sableGetContainingMethod = null;
        }
        return false;
    }

    /** Detects Brewin' And Chewin' Tipsy effect without hard-depending on the mod. */
    public static boolean hasTipsyEffect(ServerPlayer player) {
        for (MobEffectInstance inst : player.getActiveEffects()) {
            ResourceLocation key = BuiltInRegistries.MOB_EFFECT.getKey(inst.getEffect().value());
            if (key != null && key.getPath().toLowerCase(Locale.ROOT).contains("tipsy")) {
                return true;
            }
        }
        return false;
    }
}
