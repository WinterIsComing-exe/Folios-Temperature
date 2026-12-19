package com.foliostemperature;

import com.foliostemperature.FoliosTemperature.BalancePreset;
import com.foliostemperature.FoliosTemperature.ItemTempTag;
import com.foliostemperature.FoliosTemperature.ShelterKind;
import com.foliostemperature.FoliosTemperature.TemperatureConfig;
import com.foliostemperature.FoliosTemperature.TemperatureState;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.projectile.Snowball;
import net.minecraft.world.entity.projectile.ThrownPotion;
import net.minecraft.world.food.FoodData;
import net.minecraft.world.item.ArmorItem;
import net.minecraft.world.item.ArmorMaterials;
import net.minecraft.world.item.BannerItem;
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.DyeItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.PotionItem;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.LayeredCauldronBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.entity.ProjectileImpactEvent;
import net.neoforged.neoforge.event.entity.living.LivingDeathEvent;
import net.neoforged.neoforge.event.entity.living.LivingEntityUseItemEvent;
import net.neoforged.neoforge.event.entity.living.LivingEquipmentChangeEvent;
import net.neoforged.neoforge.event.entity.living.LivingHealEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.entity.player.PlayerWakeUpEvent;
import net.neoforged.neoforge.event.tick.PlayerTickEvent;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

public final class TemperatureEffects {
    public static final ResourceKey<DamageType> HYPOTHERMIA_DAMAGE =
            ResourceKey.create(Registries.DAMAGE_TYPE,
                    ResourceLocation.fromNamespaceAndPath(FoliosTemperature.MODID, "hypothermia"));
    public static final ResourceKey<DamageType> HYPERTHERMIA_DAMAGE =
            ResourceKey.create(Registries.DAMAGE_TYPE,
                    ResourceLocation.fromNamespaceAndPath(FoliosTemperature.MODID, "hyperthermia"));

    private static boolean loggedMissingDamageType;

    private TemperatureEffects() {}

    private static boolean inCombat(ServerPlayer player) {
        int hb = player.getLastHurtByMobTimestamp();
        int hm = player.getLastHurtMobTimestamp();
        return (hb > 0 && player.tickCount >= hb && player.tickCount - hb < 120)
                || (hm > 0 && player.tickCount >= hm && player.tickCount - hm < 120);
    }

    private static DamageSource safeThermalDamageSource(ServerLevel level, ResourceKey<DamageType> key, boolean cold) {
        Optional<Holder.Reference<DamageType>> opt = level.registryAccess()
                .registryOrThrow(Registries.DAMAGE_TYPE).getHolder(key);
        if (opt.isPresent()) return new DamageSource(opt.get());
        if (!loggedMissingDamageType) {
            loggedMissingDamageType = true;
            FoliosTemperature.LOGGER.warn("Missing damage_type JSON {} — falling back to vanilla damage source.", key.location());
        }
        return cold ? level.damageSources().freeze() : level.damageSources().onFire();
    }

    public static void whisperVariant(ServerPlayer player, TemperatureData.PlayerTempData data,
                                      String keyA, String keyB, int rgb, int cooldownTicks) {
        if (!data.recentFlavors.contains(keyA)) whisper(player, data, keyA, rgb, cooldownTicks, false, false);
        else whisper(player, data, keyB, rgb, cooldownTicks, false, false);
    }

    /**
     * Rolls a rare pop-culture / meme easter egg independently of mundane globalWhisperCd
     * so eggs aren't starved out. Never fires in combat or during lethal priority alerts.
     */
    public static boolean tryEasterEgg(ServerPlayer player, TemperatureData.PlayerTempData data,
                                       String eggKey, int rgb, double chance, int cooldownTicks) {
        if (!TemperatureConfig.COMMON.enableFlavorAlerts.get()) return false;
        if (!TemperatureConfig.COMMON.enableFunGimmicks.get()) return false;
        if (data.easterEggCd > 0 || inCombat(player)) return false;
        if (data.flavorCooldowns.containsKey(eggKey) || data.recentFlavors.contains(eggKey)) return false;
        if (player.getRandom().nextDouble() >= chance) return false;

        data.flavorCooldowns.put(eggKey, cooldownTicks);
        data.recordRecentFlavor(eggKey);
        data.easterEggCd = 800; // 40s minimum spacing between easter eggs
        data.globalWhisperCd = Math.max(data.globalWhisperCd, 160);
        TemperatureData.sendWhisper(player, "foliostemperature.flavor." + eggKey, rgb, false, true);
        return true;
    }

    public static void whisper(ServerPlayer player, TemperatureData.PlayerTempData data,
                               String flavorName, int rgb, int cooldownTicks,
                               boolean priority, boolean easterEgg) {
        if (!TemperatureConfig.COMMON.enableFlavorAlerts.get()) return;
        if (!priority) {
            if (!TemperatureConfig.COMMON.enableFunGimmicks.get()) return;
            if (data.globalWhisperCd > 0 || inCombat(player)) return;
            if (data.flavorCooldowns.containsKey(flavorName) || data.recentFlavors.contains(flavorName)) return;
        }
        data.flavorCooldowns.put(flavorName, cooldownTicks);
        data.recordRecentFlavor(flavorName);
        if (!priority) data.globalWhisperCd = 160;
        TemperatureData.sendWhisper(player, "foliostemperature.flavor." + flavorName, rgb, priority, easterEgg);
    }

    public static void updateRefreshedSpeedModifier(ServerPlayer player, boolean active) {
        AttributeInstance attr = player.getAttribute(Attributes.MOVEMENT_SPEED);
        if (attr == null) return;
        boolean has = attr.hasModifier(FoliosTemperature.REFRESHED_SPEED_ID);
        if (active && !has) {
            attr.addTransientModifier(new AttributeModifier(
                    FoliosTemperature.REFRESHED_SPEED_ID, 0.08, AttributeModifier.Operation.ADD_MULTIPLIED_BASE));
        } else if (!active && has) {
            attr.removeModifier(FoliosTemperature.REFRESHED_SPEED_ID);
        }
    }

    // ==================== GAMEPLAY EFFECTS ====================

    public static void applyEffects(ServerPlayer player, TemperatureData.PlayerTempData data) {
        BalancePreset preset = TemperatureConfig.COMMON.balancePreset.get();
        TemperatureState state = TemperatureState.fromCelsius(data.bodyTemp);
        boolean stuffyBlocked = TemperatureConfig.COMMON.enableStuffyPenalties.get() && data.indoorHeatBuildup > 0.72;
        boolean dangerous = data.cachedBurningNow || player.isInLava() || state.isAnhidrotic()
                || state == TemperatureState.CRITICAL_HYPOTHERMIA || state == TemperatureState.SEVERE_HYPOTHERMIA;

        boolean refreshedActive = TemperatureConfig.COMMON.enableComfortRewards.get()
                && !dangerous && data.comfortType == 2 && data.comfortTicks > 0;
        updateRefreshedSpeedModifier(player, refreshedActive);

        // Non-contradictory Hearth healing: NEVER heals while burning, over lava, stuffy, shivering, or critical!
        if (TemperatureConfig.COMMON.enableComfortRewards.get()
                && !dangerous && !stuffyBlocked && !state.isColdStress()
                && (data.comfortType == 1 || data.comfortType == 3 || data.comfortType == 4)
                && data.comfortTicks > 0 && player.tickCount % 80 == 0) {
            if (player.getHealth() < player.getMaxHealth() && player.getFoodData().getFoodLevel() >= 14) {
                player.heal(1.0f);
            }
        }

        // Thriving comfort streak: exhaustion grace
        if (data.comfortStreakActive && !stuffyBlocked && !dangerous && player.tickCount % 10 == 0) {
            FoodData fd = player.getFoodData();
            if (fd.getExhaustionLevel() > 0.0f) {
                fd.setExhaustion(Math.max(0.0f, fd.getExhaustionLevel() - 0.03f));
            }
        }

        if (!TemperatureConfig.COMMON.enablePunishments.get()) return;

        ServerLevel level = player.serverLevel();
        boolean cozyHearth = (data.comfortType == 3 || data.comfortType == 4) && data.comfortTicks > 0 && !dangerous;
        boolean activelyCooling = data.targetTemp <= 37.8 && data.ratePerSec < -0.02;

        // Dead-serious danger alerts (NEVER replaced by easter eggs!)
        if (state == TemperatureState.SEVERE_HYPOTHERMIA || state == TemperatureState.CRITICAL_HYPOTHERMIA) {
            if (data.lastAlertTier != -1) {
                data.lastAlertTier = -1;
                if (TemperatureConfig.COMMON.enableDangerToast.get()) {
                    TemperatureData.sendWhisper(player, "foliostemperature.alert.cold", state.getColorRgb(), true, false);
                }
                if (TemperatureConfig.COMMON.enableDangerSound.get()) {
                    level.playSound(null, player.blockPosition(), SoundEvents.PLAYER_HURT_FREEZE, SoundSource.PLAYERS, 0.25f, 0.9f);
                }
            }
        } else if (state == TemperatureState.HEATSTROKE || state == TemperatureState.CRITICAL_HYPERTHERMIA) {
            if (data.lastAlertTier != 1) {
                data.lastAlertTier = 1;
                if (TemperatureConfig.COMMON.enableDangerToast.get()) {
                    TemperatureData.sendWhisper(player, "foliostemperature.alert.hot", state.getColorRgb(), true, false);
                }
                if (TemperatureConfig.COMMON.enableDangerSound.get()) {
                    level.playSound(null, player.blockPosition(), SoundEvents.WARDEN_HEARTBEAT, SoundSource.PLAYERS, 0.35f, 1.1f);
                }
            }
        } else if (data.bodyTemp > 33.5 && data.bodyTemp < 39.5) {
            data.lastAlertTier = 0;
        }

        // Cold hunger drain (suppressed when standing right beside blazing fire warming up!) + cold diuresis
        if (state.isColdStress() && !data.warmingSuppressesDrain && !cozyHearth) {
            double coldAdaptDamp = data.acclimation < -0.2 ? (1.0 + data.acclimation * 0.25) : 1.0;
            float exh = state.ordinal() <= TemperatureState.SEVERE_HYPOTHERMIA.ordinal() ? 0.014f : 0.010f;
            player.causeFoodExhaustion((float) (exh * coldAdaptDamp));
            TemperatureCompat.applyHeatThirstExhaustion(player, 0.002f); // Mild cold diuresis
        }

        if (state.ordinal() <= TemperatureState.HYPOTHERMIA.ordinal() && player.tickCount % 20 == 0) {
            int slowAmp = state.ordinal() <= TemperatureState.SEVERE_HYPOTHERMIA.ordinal() ? 1 : 0;
            player.addEffect(new MobEffectInstance(MobEffects.MOVEMENT_SLOWDOWN, 45, slowAmp, true, false, true));
            if (state.ordinal() <= TemperatureState.SEVERE_HYPOTHERMIA.ordinal() && !data.warmingSuppressesDrain) {
                player.addEffect(new MobEffectInstance(MobEffects.DIG_SLOWDOWN, 45, 0, true, false, true));
            }
        }

        // Heat sweating hunger + tuned thirst drain (0.004f avoids double-draining alongside Thirst Was Taken!)
        double sweatStart = data.acclimation > 0.35 ? 38.85 : 39.2;
        if (data.bodyTemp >= sweatStart && !activelyCooling && !state.isAnhidrotic()) {
            float exh = state.ordinal() >= TemperatureState.HEAT_EXHAUSTION.ordinal() ? 0.008f : 0.006f;
            player.causeFoodExhaustion(exh);
            TemperatureCompat.applyHeatThirstExhaustion(player, 0.004f);
        }

        if (state.ordinal() >= TemperatureState.HEAT_EXHAUSTION.ordinal() && player.tickCount % 20 == 0) {
            int weakAmp = state == TemperatureState.CRITICAL_HYPERTHERMIA ? 1 : 0;
            player.addEffect(new MobEffectInstance(MobEffects.WEAKNESS, 45, weakAmp, true, false, true));
            if (state.isAnhidrotic() && !activelyCooling) {
                player.addEffect(new MobEffectInstance(MobEffects.MOVEMENT_SLOWDOWN, 45, 0, true, false, true));
                if (TemperatureConfig.COMMON.enableHeatstrokeNausea.get()) {
                    player.addEffect(new MobEffectInstance(MobEffects.CONFUSION, 70, 0, true, false, true));
                }
            }
        }

        // Periodic damage at Critical Cold / Critical Heat (Hyperpyrexia)
        if (TemperatureConfig.COMMON.enablePeriodicDamage.get()
                && (state == TemperatureState.CRITICAL_HYPOTHERMIA || state == TemperatureState.CRITICAL_HYPERTHERMIA)) {
            data.damageTimer++;
            if (data.damageTimer >= TemperatureConfig.COMMON.damageIntervalTicks.get()) {
                data.damageTimer = 0;
                if (state == TemperatureState.CRITICAL_HYPERTHERMIA && player.hasEffect(MobEffects.FIRE_RESISTANCE)) return;
                boolean cold = state == TemperatureState.CRITICAL_HYPOTHERMIA;
                float dmg = (float) (TemperatureConfig.COMMON.damageAmount.get() * preset.damageScale);
                player.hurt(safeThermalDamageSource(level, cold ? HYPOTHERMIA_DAMAGE : HYPERTHERMIA_DAMAGE, cold), dmg);
            }
        } else {
            data.damageTimer = 0;
        }
    }

    // ==================== FOOD & DRINK HANDLING ====================

    public static void handleItemConsumed(ServerPlayer player, ItemStack stack, TemperatureData.PlayerTempData data) {
        if (stack.isEmpty()) return;
        String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().toLowerCase(Locale.ROOT);
        List<String> t = TemperatureCatalog.tokenize(id);
        boolean gimmicks = TemperatureConfig.COMMON.enableFunGimmicks.get();

        // Milk clears spicy burn & alcohol vasodilation cleanly
        if (stack.is(Items.MILK_BUCKET)) {
            data.suppressThirstDrinkTicks = 40;
            data.alcoholTicks = 0;
            data.spicyPhase2Ticks = 0;
            if (data.foodBuffKind == 4) {
                data.foodBuffKind = 0;
                data.foodBuffTicks = 0;
                data.foodBuffTemp = 0.0;
            }
            if (data.bodyTemp >= 38.6) {
                data.setFoodBuff(2, -0.85, 420);
                data.setScenarioMoment("cool_milk", 60);
            }
            return;
        }

        // Honey bottle: gentle cozy soothing when cool/chilly
        if (stack.is(Items.HONEY_BOTTLE)) {
            data.suppressThirstDrinkTicks = 40;
            if (data.bodyTemp < 36.6) {
                data.setFoodBuff(1, 0.55, 420);
                data.setScenarioMoment("warm_honey", 60);
            }
            return;
        }

        ItemTempTag tag = TemperatureCatalog.classifyItemTag(stack);

        if (tag == ItemTempTag.ALCOHOL && TemperatureConfig.COMMON.enableAlcoholEffects.get()) {
            data.suppressThirstDrinkTicks = 40;
            data.alcoholTicks = Math.max(data.alcoholTicks, 600);
            data.setScenarioMoment("warm_glow", 70);
            whisper(player, data, "alcohol_false_warmth", 0xE8AE78, 900, false, false);
            return;
        }

        if (tag == ItemTempTag.SPICY && gimmicks) {
            data.suppressThirstDrinkTicks = 40;
            data.setFoodBuff(4, 0.90, 300);
            data.spicyPhase2Ticks = 540;
            data.setScenarioMoment("spicy_kick", 80);
            whisper(player, data, "spicy_kick", 0xEE7F42, 600, false, false);
            return;
        }

        if (tag == ItemTempTag.WARMING) {
            data.suppressThirstDrinkTicks = 40;
            boolean isDrink = TemperatureCatalog.hasAnyToken(t,
                    "tea", "sencha", "oolong", "hojicha", "matcha", "chai", "tisane",
                    "cocoa", "coffee", "espresso", "latte", "mocha", "broth");
            data.setFoodBuff(1, 1.40, 900);
            data.spicyPhase2Ticks = 0;
            if (data.bodyTemp < 36.2) data.setComfort(1, 420);
            data.setScenarioMoment(isDrink ? "warm_tea" : "hot_stew", 80);
            whisper(player, data, isDrink ? "warm_tea" : "hot_stew", 0xF0AC5A, 700, false, false);
            return;
        }

        if (tag == ItemTempTag.COOLING) {
            boolean isIcy = TemperatureCatalog.isIcyOrChilledFood(t, id);
            boolean isWaterPotion = stack.is(Items.POTION)
                    && stack.get(DataComponents.POTION_CONTENTS) != null
                    && stack.get(DataComponents.POTION_CONTENTS).is(Potions.WATER);
            data.suppressThirstDrinkTicks = 40; // Prevents Thirst drink poll from downgrading!
            data.setFoodBuff(2, isIcy ? -1.50 : -1.35, 900);
            data.spicyPhase2Ticks = 0;
            data.setScenarioMoment(isIcy ? "iced_treat" : (isWaterPotion ? "cool_water" : "cool_drink"), 80);
            if (data.bodyTemp > 38.0) data.setComfort(2, 440);
            if (!(data.dbgPerceivedAmbient > 28.0 && tryEasterEgg(player, data, "ee_stay_hydrated", 0x8CE8FF, 0.14, 10000))) {
                whisper(player, data, isIcy ? "iced_treat" : "cold_drink", 0x6AD4F5, 700, false, false);
            }
            return;
        }

        // Separate mealTicks so hearty cooked meals NEVER delete Cool Drink or Spicy!
        if (gimmicks && TemperatureCatalog.isHeartyMeal(stack, t)) {
            long day = player.serverLevel().getDayTime() / 24000L;
            if (day != data.lastMealDay) {
                data.lastMealDay = day;
                data.heartyMealsToday = 0;
            }
            data.heartyMealsToday++;
            data.mealTicks = Math.max(data.mealTicks, 520);
            if (data.foodBuffTicks == 0) {
                data.setScenarioMoment("hearty_meal", 70);
            }
            if (data.heartyMealsToday == 2 && !tryEasterEgg(player, data, "ee_second_breakfast", 0xF2D48E, 0.25, 16000)) {
                whisper(player, data, "hearty_meal", 0xE8C48C, 900, false, false);
            } else if (data.heartyMealsToday == 1) {
                whisper(player, data, "hearty_meal", 0xE8C48C, 900, false, false);
            }
        }
    }

    // ==================== EVENTS ====================

    public static final class TemperatureEvents {
        @SubscribeEvent
        public static void onPlayerTick(PlayerTickEvent.Post event) {
            if (!(event.getEntity() instanceof ServerPlayer player)) return;
            TemperatureData.PlayerTempData data = TemperatureData.get(player);

            // Clean disable state if admin toggles enableMod = false mid-game
            if (!TemperatureConfig.COMMON.enableMod.get()) {
                updateRefreshedSpeedModifier(player, false);
                if (data.lastSyncedEnabled || player.tickCount % 40 == 0) {
                    TemperatureData.syncDisabled(player, data);
                }
                return;
            }

            if (player.isCreative() || player.isSpectator()) {
                data.wasCreativeOrSpec = true;
                data.ratePerSec = 0.0;
                data.wasInWater = false;
                data.wasOnFire = false;
                data.cachedBurningNow = false;
                data.warmingSuppressesDrain = false;
                updateRefreshedSpeedModifier(player, false);
                if (player.tickCount % 20 == 0) TemperatureData.syncToClient(player, data);
                return;
            }

            // Reset stale caches cleanly on Creative/Spectator -> Survival transition
            if (data.wasCreativeOrSpec) {
                data.wasCreativeOrSpec = false;
                data.wetness = 0.0;
                data.damageTimer = 0;
                data.shockTicks = 0;
                data.shockSign = 0;
                data.afterdropTicks = 0;
                data.armorDirty = true;
                data.clearSpatialRuntime();
            }

            TemperaturePhysics.tickPlayer(player, data);
            applyEffects(player, data);

            int curComfort = data.comfortTicks > 0 ? data.comfortType : 0;
            int curFood = data.foodBuffTicks > 0 ? data.foodBuffKind : 0;
            int curShock = data.shockTicks > 0 ? data.shockSign : 0;
            boolean discreteChange = !data.scenarioKey.equals(data.lastSyncedScenario)
                    || !data.effectHintKey.equals(data.lastSyncedEffect)
                    || data.envBadgeId != data.lastSyncedEnvBadge
                    || curComfort != data.lastSyncedComfort
                    || curFood != data.lastSyncedFoodKind
                    || curShock != data.lastSyncedShock
                    || data.armorStatus != data.lastSyncedArmorStatus
                    || (data.freshAirTicks > 0) != data.lastSyncedFreshAir
                    || (data.alcoholTicks > 0) != data.lastSyncedAlcohol
                    || (data.mealTicks > 0) != data.lastSyncedMeal
                    || data.cachedInRain != data.lastSyncedRain
                    || data.cachedInSnow != data.lastSyncedSnow
                    || data.comfortStreakActive != data.lastSyncedStreak
                    || data.cachedBurningNow != data.lastSyncedBurning
                    || data.cachedInHotSpring != data.lastSyncedHotSpring
                    || data.cachedInSwim != data.lastSyncedInSwim
                    || data.cachedHomeHearth != data.lastSyncedHomeHearth
                    || data.cachedHuddleActive != data.lastSyncedHuddle
                    || data.warmingSuppressesDrain != data.lastSyncedWarmingSuppressed
                    || !data.lastSyncedEnabled;

            boolean continuousDue = (player.tickCount - data.lastSyncTick) >= 4
                    && (Math.abs(data.bodyTemp - data.lastSyncedTemp) >= 0.08
                    || Math.abs(data.acclimation - data.lastSyncedAcclim) >= 0.05);

            if (discreteChange || continuousDue || player.tickCount % 10 == 0) {
                TemperatureData.syncToClient(player, data);
            }
        }

        @SubscribeEvent
        public static void onEquipmentChange(LivingEquipmentChangeEvent event) {
            if (event.getEntity() instanceof ServerPlayer player) {
                TemperatureData.PlayerTempData data = TemperatureData.get(player);
                data.armorDirty = true;
            }
        }

        @SubscribeEvent
        public static void onPlayerLogin(PlayerEvent.PlayerLoggedInEvent event) {
            if (!(event.getEntity() instanceof ServerPlayer player)) return;
            TemperatureData.PlayerTempData data = TemperatureData.get(player);
            data.prevThirstVal = -1.0;
            data.loginTicks = 0;
            data.lastSeasonBucket = 99;
            data.lastScanPos = null;
            data.lastBfsPos = null;
            data.lastSyncTick = -100;
            data.lastRescanTick = -100;
            data.outdoorAmbientSeeded = false;
            data.armorDirty = true;
            if (!data.initialized) {
                data.initialized = true;
                data.graceTicks = TemperatureConfig.COMMON.gracePeriodSeconds.get() * 20;
            } else if (data.graceTicks < 0) {
                data.graceTicks = 0;
            }
            TemperatureData.syncToClient(player, data);
        }

        @SubscribeEvent
        public static void onPlayerLogout(PlayerEvent.PlayerLoggedOutEvent event) {
            if (event.getEntity() instanceof ServerPlayer player) {
                updateRefreshedSpeedModifier(player, false);
                TemperatureData.PENDING_DEATH_TIPS.remove(player.getUUID());
            }
        }

        @SubscribeEvent
        public static void onPlayerDeath(LivingDeathEvent event) {
            if (!(event.getEntity() instanceof ServerPlayer player)) return;
            updateRefreshedSpeedModifier(player, false);
            if (event.getSource().is(HYPOTHERMIA_DAMAGE)) {
                TemperatureData.PENDING_DEATH_TIPS.put(player.getUUID(), -1);
            } else if (event.getSource().is(HYPERTHERMIA_DAMAGE)) {
                TemperatureData.PENDING_DEATH_TIPS.put(player.getUUID(), 1);
            } else {
                TemperatureData.PENDING_DEATH_TIPS.remove(player.getUUID());
            }
        }

        @SubscribeEvent
        public static void onPlayerRespawn(PlayerEvent.PlayerRespawnEvent event) {
            if (!(event.getEntity() instanceof ServerPlayer player)) return;
            TemperatureData.PlayerTempData data = TemperatureData.get(player);
            updateRefreshedSpeedModifier(player, false);
            if (!event.isEndConquered()) {
                Integer tip = TemperatureData.PENDING_DEATH_TIPS.remove(player.getUUID());
                data.resetVolatileOnDeath();
                if (TemperatureConfig.COMMON.enableDeathTips.get() && tip != null && tip != 0) {
                    TemperatureData.sendWhisper(player,
                            tip < 0 ? "foliostemperature.tip.cold_death" : "foliostemperature.tip.hot_death",
                            tip < 0 ? 0xA8DCFF : 0xFFC080, true, false);
                }
            } else {
                data.clearSpatialRuntime();
            }
            TemperatureData.syncToClient(player, data);
        }

        @SubscribeEvent
        public static void onDimensionChange(PlayerEvent.PlayerChangedDimensionEvent event) {
            if (!(event.getEntity() instanceof ServerPlayer player)) return;
            TemperatureData.PlayerTempData data = TemperatureData.get(player);
            data.clearSpatialRuntime();
            data.scenarioOverride = "";
            data.scenarioOverrideTicks = 0;
            data.armorDirty = true;
            TemperatureData.syncToClient(player, data);
        }

        @SubscribeEvent
        public static void onPlayerWakeUp(PlayerWakeUpEvent event) {
            if (!(event.getEntity() instanceof ServerPlayer player)) return;
            if (!event.wakeImmediately() && !event.updateLevel()) {
                TemperatureData.PlayerTempData data = TemperatureData.get(player);
                data.bodyTemp += (TemperatureState.NEUTRAL_C - data.bodyTemp) * 0.28;
                data.wetness *= 0.30;
                // Prevent fake thermal shock when morning/weather skips overnight!
                data.outdoorAmbientSeeded = false;
                data.recentAmbientAvg = 19.0;
                data.lastBfsPos = null;
                if (TemperatureConfig.COMMON.enableFunGimmicks.get()) {
                    if (data.shelterKind == ShelterKind.INDOORS || data.shelterKind == ShelterKind.LARGE_HALL
                            || data.shelterKind == ShelterKind.CAVE) {
                        data.bedWarmthTicks = data.cachedHasLitHeatSource ? 700 : 500;
                        data.setScenarioMoment("bed_warmth", 90);
                        whisper(player, data, "bed_warmth", 0xF2D492, 600, false, false);
                    } else {
                        data.wetness = Math.max(data.wetness, 0.28);
                        data.setScenarioMoment("dewy_morning", 90);
                        whisper(player, data, "dewy_morning", 0xB8DCE8, 600, false, false);
                    }
                }
                TemperatureData.syncToClient(player, data);
            }
        }

        @SubscribeEvent
        public static void onRightClickBlock(PlayerInteractEvent.RightClickBlock event) {
            if (event.getHand() != InteractionHand.MAIN_HAND) return;
            if (!(event.getEntity() instanceof ServerPlayer player)) return;

            Level level = event.getLevel();
            BlockPos pos = event.getPos();
            BlockState state = level.getBlockState(pos);
            TemperatureData.PlayerTempData data = TemperatureData.get(player);

            Block b = state.getBlock();
            if (state.is(BlockTags.DOORS) || state.is(BlockTags.TRAPDOORS) || state.is(BlockTags.FENCE_GATES)
                    || b instanceof CampfireBlock || b == Blocks.FURNACE || b == Blocks.BLAST_FURNACE
                    || b == Blocks.SMOKER || b == Blocks.WATER_CAULDRON || b == Blocks.LAVA_CAULDRON) {
                if (player.tickCount - data.lastRescanTick >= 4) {
                    data.lastRescanTick = player.tickCount;
                    data.lastScanPos = null;
                    data.lastBfsPos = null;
                }
            }

            if (!TemperatureConfig.COMMON.enableFunGimmicks.get()) return;
            if (player.isCreative() || player.isSpectator()) return;
            if (!state.is(Blocks.WATER_CAULDRON)) return;

            ItemStack held = player.getMainHandItem();
            if (!held.isEmpty()) {
                Item hi = held.getItem();
                if (hi instanceof BucketItem || hi instanceof PotionItem || hi == Items.GLASS_BOTTLE
                        || hi instanceof DyeItem || hi instanceof BannerItem
                        || (hi instanceof ArmorItem ai && ai.getMaterial().is(ArmorMaterials.LEATHER))) {
                    return;
                }
                if (!player.isOnFire()) return;
            }

            boolean burning = player.isOnFire();
            if (data.bodyTemp < 37.8 && !burning) return;

            if (burning) player.clearFire();
            data.bodyTemp = Math.max(37.0, data.bodyTemp - 0.55);
            data.wetness = Math.max(data.wetness, 0.45);
            data.setComfort(2, 440);
            data.setScenarioMoment(burning ? "extinguished" : "cool_rinse", 80);
            if (level instanceof ServerLevel sl) {
                if (TemperatureConfig.COMMON.enableParticles.get()) {
                    sl.sendParticles(burning ? ParticleTypes.CLOUD : ParticleTypes.SPLASH,
                            pos.getX() + 0.5, pos.getY() + 1.0, pos.getZ() + 0.5, 8, 0.25, 0.15, 0.25, 0.05);
                }
                if (TemperatureConfig.COMMON.enableDangerSound.get()) {
                    sl.playSound(null, pos, burning ? SoundEvents.FIRE_EXTINGUISH : SoundEvents.GENERIC_SPLASH,
                            SoundSource.PLAYERS, 0.28f, 1.2f);
                }
            }
            LayeredCauldronBlock.lowerFillLevel(state, level, pos);
            whisper(player, data, burning ? "extinguished_steam" : "cauldron_rinse", 0x6AD8EC, 400, false, false);
            TemperatureData.syncToClient(player, data);
            event.setCancellationResult(InteractionResult.SUCCESS);
            event.setCanceled(true);
        }

        @SubscribeEvent
        public static void onItemConsumed(LivingEntityUseItemEvent.Finish event) {
            if (event.getEntity() instanceof ServerPlayer player) {
                handleItemConsumed(player, event.getItem(), TemperatureData.get(player));
            }
        }

        @SubscribeEvent
        public static void onProjectileImpact(ProjectileImpactEvent event) {
            if (event.getProjectile() instanceof ThrownPotion potion && potion.level() instanceof ServerLevel level) {
                PotionContents contents = potion.getItem().get(DataComponents.POTION_CONTENTS);
                if (contents != null && contents.is(Potions.WATER)) {
                    Vec3 hit = event.getRayTraceResult().getLocation();
                    for (ServerPlayer player : level.getEntitiesOfClass(ServerPlayer.class, new AABB(hit, hit).inflate(3.5))) {
                        if (player.isCreative() || player.isSpectator()) continue;
                        TemperatureData.PlayerTempData data = TemperatureData.get(player);
                        if (player.isOnFire()) player.clearFire();
                        data.wetness = Math.max(data.wetness, 0.75);
                        data.postSwimTicks = 240;
                        if (data.bodyTemp > 38.0) {
                            data.bodyTemp = Math.max(37.4, data.bodyTemp - 0.35);
                            data.setComfort(2, 420);
                            data.setScenarioMoment("water_splash", 70);
                        }
                        whisper(player, data, "water_splash_cool", 0x6AD4F5, 600, false, false);
                        TemperatureData.syncToClient(player, data);
                    }
                }
            } else if (TemperatureConfig.COMMON.enableFunGimmicks.get()
                    && event.getProjectile() instanceof Snowball snowball
                    && snowball.level() instanceof ServerLevel level
                    && event.getRayTraceResult() instanceof EntityHitResult ehr
                    && ehr.getEntity() instanceof ServerPlayer hitPlayer
                    && !hitPlayer.isCreative() && !hitPlayer.isSpectator()) {
                TemperatureData.PlayerTempData data = TemperatureData.get(hitPlayer);
                if (data.bodyTemp >= 37.3) {
                    data.bodyTemp = Math.max(36.8, data.bodyTemp - 0.28);
                    data.wetness = Math.min(1.0, data.wetness + 0.12);
                    data.setScenarioMoment("snowball_splash", 70);
                    if (TemperatureConfig.COMMON.enableParticles.get()) {
                        level.sendParticles(ParticleTypes.SNOWFLAKE, hitPlayer.getX(), hitPlayer.getY() + 1.1, hitPlayer.getZ(), 5, 0.25, 0.25, 0.25, 0.02);
                    }
                    whisper(hitPlayer, data, "snowball_friend", 0x9BE0FF, 500, false, false);
                    TemperatureData.syncToClient(hitPlayer, data);
                }
            }
        }

        @SubscribeEvent
        public static void onLivingHeal(LivingHealEvent event) {
            if (!(event.getEntity() instanceof ServerPlayer player)) return;
            if (!TemperatureConfig.COMMON.enablePunishments.get()) return;
            if (event.getAmount() > 1.05f) return;
            TemperatureData.PlayerTempData data = TemperatureData.get(player);
            if (data.bodyTemp < 32.8 || data.bodyTemp >= 40.8) {
                event.setAmount(event.getAmount() * 0.5f);
            }
        }
    }

    // ==================== COMMANDS ====================

    public static final class TemperatureCommands {
        private record Factor(String label, double value) {}

        private static String formatTopFactors(List<Factor> list, boolean positive) {
            List<Factor> filtered = new ArrayList<>();
            for (Factor f : list) {
                if (positive ? f.value() > 0.15 : f.value() < -0.15) filtered.add(f);
            }
            filtered.sort(positive
                    ? Comparator.comparingDouble(Factor::value).reversed()
                    : Comparator.comparingDouble(Factor::value));
            if (filtered.isEmpty()) return "None";
            StringBuilder sb = new StringBuilder();
            int n = Math.min(3, filtered.size());
            for (int i = 0; i < n; i++) {
                if (i > 0) sb.append(", ");
                sb.append(String.format(Locale.US, "%+.1fC %s", filtered.get(i).value(), filtered.get(i).label()));
            }
            return sb.toString();
        }

        @SubscribeEvent
        public static void onRegisterCommands(RegisterCommandsEvent event) {
            event.getDispatcher().register(Commands.literal("temperature")
                    .then(Commands.literal("get").executes(ctx -> {
                        ServerPlayer player = ctx.getSource().getPlayerOrException();
                        TemperatureData.PlayerTempData data = TemperatureData.get(player);
                        TemperatureState state = TemperatureState.fromCelsius(data.bodyTemp);
                        ctx.getSource().sendSuccess(() -> Component.literal(String.format(Locale.US,
                                "Body: %.2f°C (%s) | Target: %.2f°C | Wet: %.0f%% | %s",
                                data.bodyTemp,
                                Component.translatable(state.getTranslationKey()).getString(),
                                data.targetTemp, data.wetness * 100.0,
                                Component.translatable("foliostemperature.scenario." + data.scenarioKey).getString()))
                                .withColor(state.getColorRgb()), false);
                        return 1;
                    }))
                    .then(Commands.literal("explain").executes(ctx -> {
                        ServerPlayer player = ctx.getSource().getPlayerOrException();
                        TemperatureData.PlayerTempData d = TemperatureData.get(player);
                        List<Factor> factors = List.of(
                                new Factor("Season", d.dbgSeason),
                                new Factor("Sun/Night", d.dbgSolar),
                                new Factor("Altitude", d.dbgAltitude),
                                new Factor("FrostHollow", d.dbgFrostHollow),
                                new Factor("WindChill", d.dbgWindChillDelta),
                                new Factor("Humidity", d.dbgHeatIndexDelta),
                                new Factor("RoomAir", d.dbgRoomWattEffect),
                                new Factor("Stuffiness", d.dbgStuffyHeat),
                                new Factor("DoorDraft", d.dbgLeakPull),
                                new Factor("Floor", d.dbgFloorEffect),
                                new Factor("Wetness", d.dbgWetnessEffect),
                                new Factor("Torches", d.dbgRadiantMild),
                                new Factor("Stoves/Furn", d.dbgRadiantDomestic),
                                new Factor("Fires/Magma", d.dbgRadiantStrong),
                                new Factor("Lava", d.dbgRadiantLava),
                                new Factor("Ice", -d.dbgRadiantCold),
                                new Factor("Fans", d.dbgFanEffect),
                                new Factor("Activity", d.dbgActivity),
                                new Factor("Armor", d.dbgArmorEffect),
                                new Factor("Enchants", d.dbgEnchantEffect),
                                new Factor("Acclim", d.dbgAcclimEffect),
                                new Factor("Pets/Barn", d.dbgAnimalWarmth),
                                new Factor("Hazard", d.dbgHazardOffset)
                        );
                        ctx.getSource().sendSuccess(() -> Component.literal(String.format(Locale.US,
                                "[Folio's Temp] Felt: %.1f°C -> Target: %.1f°C [%s]\n+ Warming: %s\n- Cooling: %s",
                                d.dbgPerceivedAmbient, d.targetTemp, d.shelterKind.name(),
                                formatTopFactors(factors, true), formatTopFactors(factors, false))), false);
                        return 1;
                    }))
                    .then(Commands.literal("status").executes(ctx -> {
                        ServerPlayer player = ctx.getSource().getPlayerOrException();
                        TemperatureData.PlayerTempData data = TemperatureData.get(player);
                        TemperatureState state = TemperatureState.fromCelsius(data.bodyTemp);
                        String acclimLabel = data.acclimation <= -0.25 ? String.format(Locale.US, "Cold-Hardy (%.0f%%)", -data.acclimation * 100.0)
                                : (data.acclimation >= 0.25 ? String.format(Locale.US, "Heat-Hardy (%.0f%%)", data.acclimation * 100.0) : "Temperate");
                        StringBuilder buffs = new StringBuilder();
                        if (data.cachedHomeHearth) buffs.append("HomeHearth ");
                        if (data.cachedChimneyFlue) buffs.append("Chimney ");
                        if (data.cachedHuddleActive) buffs.append("Huddle ");
                        if (data.cachedInHotSpring) buffs.append("HotSpring ");
                        if (data.comfortType == 1 && data.comfortTicks > 0) buffs.append("Hearth ");
                        if (data.comfortType == 2 && data.comfortTicks > 0) buffs.append("Refreshed(+8%Spd) ");
                        if ((data.comfortType == 3 || data.comfortType == 4) && data.comfortTicks > 0) buffs.append("Cozy ");
                        if (data.comfortStreakActive) buffs.append("Thriving ");
                        if (data.bedWarmthTicks > 0) buffs.append("Rested ");
                        if (data.mealTicks > 0) buffs.append("Meal ");
                        if (data.residualWarmthTicks > 0) buffs.append("WarmLingering ");
                        if (data.freshAirTicks > 0) buffs.append("FreshAir ");
                        if (data.shockTicks > 0) buffs.append(data.shockSign < 0 ? "ColdShock " : "HeatShock ");
                        if (data.afterdropTicks > 0) buffs.append("Afterdrop ");
                        if (data.alcoholTicks > 0) buffs.append("Tipsy ");
                        if (data.indoorHeatBuildup > 0.72) buffs.append("Stuffy ");
                        if (data.foodBuffKind > 0 && data.foodBuffTicks > 0) buffs.append("FoodBuff ");
                        String active = buffs.length() == 0 ? "None" : buffs.toString().trim();
                        ctx.getSource().sendSuccess(() -> Component.literal(String.format(Locale.US,
                                "[Folio's Temp] %.1f°C (%s) -> %.1f°C | %s [%s Vol:%d %.1fW]\nAcclimation: %s | Armor Cold: +%.1f°C | SunShade: -%.1f°C | Ench: %+.1f°C | NetherWard: -%.1f°C\nActive: %s",
                                data.bodyTemp,
                                Component.translatable(state.getTranslationKey()).getString(),
                                data.targetTemp,
                                Component.translatable("foliostemperature.scenario." + data.scenarioKey).getString(),
                                data.shelterKind.name(), data.cachedRoomVolume, data.roomTotalWatts,
                                acclimLabel, data.armorColdBonus, data.armorSunShade, data.dbgEnchantEffect,
                                data.armorNetherShield, active)), false);
                        return 1;
                    }))
                    .then(Commands.literal("debug").executes(ctx -> {
                        ServerPlayer player = ctx.getSource().getPlayerOrException();
                        TemperatureData.PlayerTempData d = TemperatureData.get(player);
                        ctx.getSource().sendSuccess(() -> Component.literal(String.format(Locale.US,
                                "[Folio's Temp vFinal | %s | Hooks: %s]\n"
                                        + "Body: %.2f°C -> Target: %.2f°C (%+.3f°C/s) | Felt: %.1f°C | %s [%s]\n"
                                        + "Biome: %.1f | Season: %+.1f | Sun: %+.1f | Alt: %+.1f | Hollow: %+.1f\n"
                                        + "Wind: %.1f km/h (NOAA %+.1f) | RH: %.0f%% (HI %+.1f) | Break: %.0f%%\n"
                                        + "Room Vol:%d W:%.1f Insul:%.2f Lag:%+.1f Stuffy:%.0f%% (%+.1f) Leak:%.0f%% (%+.1f) Vent:%.0f%% High:%.0f%% Chim:%s\n"
                                        + "Rad: M%+.1f D%+.1f S%+.1f L%+.1f C-%+.1f | Fan:%+.1f | Floor:%+.1f | Wet:%.0f%% (%+.1f)\n"
                                        + "Act:%+.1f | Armor:%+.1f | Ench:%+.1f | Acclim:%.2f (%+.1f) | Pets/Barn:%+.1f | Shock:%ds | Grace:%ds",
                                TemperatureConfig.COMMON.balancePreset.get().name(),
                                TemperatureCompat.getActiveHooksSummary(),
                                d.bodyTemp, d.targetTemp, d.ratePerSec, d.dbgPerceivedAmbient, d.scenarioKey, d.shelterKind.name(),
                                d.dbgBiome, d.dbgSeason, d.dbgSolar, d.dbgAltitude, d.dbgFrostHollow,
                                d.dbgWindKmh, d.dbgWindChillDelta, d.dbgHumidityPct, d.dbgHeatIndexDelta, d.cachedWindbreakFactor * 100.0,
                                d.cachedRoomVolume, d.roomTotalWatts, d.cachedInsulationFactor, d.roomThermalLag,
                                d.indoorHeatBuildup * 100.0, d.dbgStuffyHeat, d.cachedOpeningLeak * 100.0, d.dbgLeakPull,
                                d.cachedVentilation * 100.0, d.cachedHighVentRatio * 100.0, d.cachedChimneyFlue ? "Y" : "N",
                                d.dbgRadiantMild, d.dbgRadiantDomestic, d.dbgRadiantStrong, d.dbgRadiantLava, d.dbgRadiantCold,
                                d.dbgFanEffect, d.dbgFloorEffect, d.wetness * 100.0, d.dbgWetnessEffect,
                                d.dbgActivity, d.dbgArmorEffect, d.dbgEnchantEffect, d.acclimation, d.dbgAcclimEffect,
                                d.dbgAnimalWarmth, d.shockTicks / 20, Math.max(0, d.graceTicks) / 20)), false);
                        return 1;
                    }))
                    .then(Commands.literal("set").requires(src -> src.hasPermission(2))
                            .then(Commands.argument("celsius", DoubleArgumentType.doubleArg(25.0, 45.0)).executes(ctx -> {
                                ServerPlayer player = ctx.getSource().getPlayerOrException();
                                double val = DoubleArgumentType.getDouble(ctx, "celsius");
                                TemperatureData.PlayerTempData data = TemperatureData.get(player);
                                TemperatureState st = TemperatureState.fromCelsius(val);
                                double sweatThresh = data.acclimation > 0.35 ? 38.85 : 39.2;
                                data.bodyTemp = val;
                                data.targetTemp = val;
                                data.ratePerSec = 0.0;
                                data.graceTicks = 0;
                                data.corpseRunGrace = false;
                                data.damageTimer = 0;
                                data.shockTicks = 0;
                                data.shockSign = 0;
                                data.afterdropTicks = 0;
                                data.lastAlertTier = val < 31.2 ? -1 : (val >= 40.8 ? 1 : 0);
                                data.prevShivering = st.isActivelyShivering();
                                data.prevSweating = val >= sweatThresh && !st.isAnhidrotic();
                                data.prevAnhidrotic = st.isAnhidrotic();
                                TemperatureData.syncToClient(player, data);
                                ctx.getSource().sendSuccess(() -> Component.literal(
                                        String.format(Locale.US, "Set body temperature to %.1f°C", val)), true);
                                return 1;
                            })))
                    .then(Commands.literal("adapt").requires(src -> src.hasPermission(2))
                            .then(Commands.argument("value", DoubleArgumentType.doubleArg(-1.0, 1.0)).executes(ctx -> {
                                ServerPlayer player = ctx.getSource().getPlayerOrException();
                                double val = DoubleArgumentType.getDouble(ctx, "value");
                                TemperatureData.PlayerTempData data = TemperatureData.get(player);
                                data.acclimation = val;
                                TemperatureData.syncToClient(player, data);
                                ctx.getSource().sendSuccess(() -> Component.literal(
                                        String.format(Locale.US, "Set acclimatization to %.2f (-1 cold .. +1 heat)", val)), true);
                                return 1;
                            })))
                    .then(Commands.literal("reset").requires(src -> src.hasPermission(2)).executes(ctx -> {
                        ServerPlayer player = ctx.getSource().getPlayerOrException();
                        TemperatureData.PlayerTempData data = TemperatureData.get(player);
                        data.resetVolatileOnDeath();
                        data.acclimation = 0.0;
                        data.graceTicks = 0;
                        data.corpseRunGrace = false;
                        updateRefreshedSpeedModifier(player, false);
                        TemperatureData.syncToClient(player, data);
                        ctx.getSource().sendSuccess(() -> Component.literal("Reset body temperature & adaptation to neutral."), true);
                        return 1;
                    })));
        }
    }
}
