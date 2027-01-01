package com.foliostemperature;

import com.foliostemperature.FoliosTemperature.BalancePreset;
import com.foliostemperature.FoliosTemperature.ItemTempTag;
import com.foliostemperature.FoliosTemperature.ShelterKind;
import com.foliostemperature.FoliosTemperature.TemperatureConfig;
import com.foliostemperature.FoliosTemperature.TemperatureState;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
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
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.DamageTypeTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.damagesource.DamageTypes;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.projectile.Snowball;
import net.minecraft.world.entity.projectile.ThrownPotion;
import net.minecraft.world.entity.projectile.windcharge.AbstractWindCharge;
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
import net.neoforged.neoforge.event.AddReloadListenerEvent;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.entity.ProjectileImpactEvent;
import net.neoforged.neoforge.event.entity.living.LivingDamageEvent;
import net.neoforged.neoforge.event.entity.living.LivingDeathEvent;
import net.neoforged.neoforge.event.entity.living.LivingEntityUseItemEvent;
import net.neoforged.neoforge.event.entity.living.LivingEquipmentChangeEvent;
import net.neoforged.neoforge.event.entity.living.LivingHealEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.entity.player.PlayerWakeUpEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.tick.PlayerTickEvent;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import static com.foliostemperature.TemperatureData.*;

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
            FoliosTemperature.LOGGER.warn("Missing damage_type JSON {}: falling back to vanilla damage source.", key.location());
        }
        return cold ? level.damageSources().freeze() : level.damageSources().onFire();
    }

    /** Rare short fitting easter egg (client toggleable separately from survival whispers). */
    public static boolean tryEasterEgg(ServerPlayer player, PlayerTempData data,
                                       String eggKey, int rgb, double chance, int cooldownTicks) {
        if (!TemperatureConfig.COMMON.enableFlavorAlerts.get()) return false;
        if (data.loginTicks < 200 || player.isSleeping()) return false;
        if (data.easterEggCd > 0 || data.globalWhisperCd > 0 || inCombat(player)) return false;
        if (data.flavorCooldowns.containsKey(eggKey) || data.recentFlavors.contains(eggKey)) return false;
        if (player.getRandom().nextDouble() >= chance) return false;

        data.flavorCooldowns.put(eggKey, cooldownTicks);
        data.recordRecentFlavor(eggKey);
        data.easterEggCd = 7200; // 6 min
        data.globalWhisperCd = Math.max(data.globalWhisperCd, 3600); // 3 min
        TemperatureData.sendWhisper(player, "foliostemperature.flavor." + eggKey, rgb, false, true);
        return true;
    }

    /** Ambient whisper decoupled from enableFunGimmicks with a 3 minute global cooldown. */
    public static void whisper(ServerPlayer player, PlayerTempData data,
                               String flavorName, int rgb, int cooldownTicks,
                               boolean priority, boolean easterEgg) {
        if (!TemperatureConfig.COMMON.enableFlavorAlerts.get()) return;
        if (!priority) {
            if (data.loginTicks < 200 || player.isSleeping()) return;
            if (data.globalWhisperCd > 0 || inCombat(player)) return;
            if (data.flavorCooldowns.containsKey(flavorName) || data.recentFlavors.contains(flavorName)) return;
        }
        data.flavorCooldowns.put(flavorName, cooldownTicks);
        data.recordRecentFlavor(flavorName);
        if (!priority) data.globalWhisperCd = 3600;
        TemperatureData.sendWhisper(player, "foliostemperature.flavor." + flavorName, rgb, priority, easterEgg);
    }

    private static void setTransientModifier(ServerPlayer player, Holder<Attribute> attrHolder,
                                             ResourceLocation id, double amount) {
        AttributeInstance attr = player.getAttribute(attrHolder);
        if (attr == null) return;
        AttributeModifier existing = attr.getModifier(id);
        if (Math.abs(amount) < 1e-4) {
            if (existing != null) attr.removeModifier(id);
            return;
        }
        if (existing != null && Math.abs(existing.amount() - amount) < 1e-4) return;
        if (existing != null) attr.removeModifier(id);
        attr.addTransientModifier(new AttributeModifier(id, amount, AttributeModifier.Operation.ADD_MULTIPLIED_BASE));
    }

    public static void clearAllModifiers(ServerPlayer player) {
        setTransientModifier(player, Attributes.BLOCK_BREAK_SPEED, FoliosTemperature.BREAK_SPEED_ID, 0.0);
        setTransientModifier(player, Attributes.ATTACK_SPEED, FoliosTemperature.ATTACK_SPEED_ID, 0.0);
    }

    // ==================== GROUNDED GAMEPLAY EFFECTS ====================

    public static void applyEffects(ServerPlayer player, PlayerTempData data) {
        if (player.isSleeping()) return;

        BalancePreset preset = TemperatureConfig.COMMON.balancePreset.get();
        TemperatureState state = TemperatureState.fromCelsius(data.coreTemp);

        // Stiff Fingers (suppressed cleanly by silent hostile Adrenaline, Alcohol, or warming by fire)
        double breakMod = 0.0;
        double attackMod = 0.0;
        if (TemperatureConfig.COMMON.enablePunishments.get() && !data.suppressColdDebuffs) {
            if (data.escalationStage == 3) {
                breakMod = -0.20;
                attackMod = -0.10;
            } else if (data.escalationStage == 2) {
                breakMod = -0.10;
            }
        }
        setTransientModifier(player, Attributes.BLOCK_BREAK_SPEED, FoliosTemperature.BREAK_SPEED_ID, breakMod);
        setTransientModifier(player, Attributes.ATTACK_SPEED, FoliosTemperature.ATTACK_SPEED_ID, attackMod);

        // Serious conditions also appear as real status effects.
        if (TemperatureConfig.COMMON.enablePunishments.get() && player.tickCount % 20 == 0) {
            if (state.ordinal() <= TemperatureState.HYPOTHERMIA.ordinal()) {
                showCondition(player, FoliosTemperature.HYPOTHERMIA_EFFECT);
            }
            if (breakMod < 0.0) showCondition(player, FoliosTemperature.STIFF_FINGERS_EFFECT);
            if ((state == TemperatureState.HEATSTROKE || state == TemperatureState.CRITICAL_HYPERTHERMIA)
                    && !player.hasEffect(MobEffects.FIRE_RESISTANCE)) {
                showCondition(player, FoliosTemperature.HEATSTROKE_EFFECT);
            }
            if (data.shockTicks > 0) showCondition(player, FoliosTemperature.THERMAL_SHOCK_EFFECT);
        }

        // Hearth Warmth: strictly enclosed + lit heat + recovering 34.0-36.6C + zero heat stress/debuffs!
        if (data.hearthWarmthActive && !inCombat(player) && player.tickCount % 160 == 0) {
            if (player.getHealth() < player.getMaxHealth() && player.getFoodData().getFoodLevel() >= 16) {
                player.heal(1.0f);
            }
        }

        if (!TemperatureConfig.COMMON.enablePunishments.get()) return;

        ServerLevel level = player.serverLevel();
        boolean activelyCooling = data.targetTemp <= 37.8 && data.ratePerSec < -0.012;

        // Dead-serious critical danger warnings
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
            if (data.lastAlertTier != 1 && !player.hasEffect(MobEffects.FIRE_RESISTANCE)) {
                data.lastAlertTier = 1;
                if (TemperatureConfig.COMMON.enableDangerToast.get()) {
                    TemperatureData.sendWhisper(player, "foliostemperature.alert.hot", state.getColorRgb(), true, false);
                }
                if (TemperatureConfig.COMMON.enableDangerSound.get()) {
                    level.playSound(null, player.blockPosition(), SoundEvents.WARDEN_HEARTBEAT, SoundSource.PLAYERS, 0.35f, 1.1f);
                }
            }
        } else if (data.coreTemp > 33.5 && data.coreTemp < 39.5) {
            data.lastAlertTier = 0;
        }

        // Cold shivering hunger burn ONLY (no cold thirst drain!)
        if (state.isColdStress() && !data.suppressColdDrain) {
            double coldAdaptDamp = data.acclimation < -0.2 ? (1.0 + data.acclimation * 0.25) : 1.0;
            float exh = data.escalationStage >= 3 ? 0.014f
                    : (data.escalationStage == 2 ? 0.010f : (player.isSprinting() ? 0.008f : 0.004f));
            double coldRamp = data.coldStressTicks / (double) (preset.rampSeconds * 20);
            player.causeFoodExhaustion((float) (exh * coldAdaptDamp * Mth.clamp(coldRamp, 0.0, 1.0)));
        }

        // Cold Slowness waits until Hypothermia (< 32.8C) after ramp
        if (state.ordinal() <= TemperatureState.HYPOTHERMIA.ordinal() && data.escalationStage >= 2
                && !data.suppressColdDebuffs && player.tickCount % 20 == 0) {
            int slowAmp = data.escalationStage >= 3 ? 1 : 0;
            player.addEffect(new MobEffectInstance(MobEffects.MOVEMENT_SLOWDOWN, 45, slowAmp, true, false, true));
        }

        // Heat sweating hunger + Thirst drain (stops in dry anhidrotic Heatstroke!)
        double sweatStart = data.acclimation > 0.35 ? 38.75 : 39.15;
        if (data.coreTemp >= sweatStart && !activelyCooling && !state.isAnhidrotic()) {
            double heatAdaptDamp = data.acclimation > 0.2 ? (1.0 - data.acclimation * 0.20) : 1.0;
            float exh = data.escalationStage >= 5 ? 0.008f : 0.005f;
            double heatRamp = Mth.clamp(data.heatStressTicks / (double) (preset.rampSeconds * 20), 0.0, 1.0);
            player.causeFoodExhaustion((float) (exh * heatAdaptDamp * heatRamp));
            TemperatureCompat.applyHeatThirstExhaustion(player, (float) (0.004 * heatRamp));
        }

        if (data.escalationStage >= 5 && player.tickCount % 20 == 0) {
            int weakAmp = state == TemperatureState.CRITICAL_HYPERTHERMIA ? 1 : 0;
            player.addEffect(new MobEffectInstance(MobEffects.WEAKNESS, 45, weakAmp, true, false, true));
            if (state.isAnhidrotic() && !activelyCooling && !player.hasEffect(MobEffects.FIRE_RESISTANCE)) {
                player.addEffect(new MobEffectInstance(MobEffects.MOVEMENT_SLOWDOWN, 45, 0, true, false, true));
                if (TemperatureConfig.COMMON.enableHeatstrokeNausea.get()) {
                    player.addEffect(new MobEffectInstance(MobEffects.CONFUSION, 70, 0, true, false, true));
                }
            }
        }

        // Periodic lethal pulse at Critical Cold (< 29.5C) or Critical Heat (>= 41.6C)
        if (TemperatureConfig.COMMON.enablePeriodicDamage.get()
                && data.graceTicks == 0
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

    private static void showCondition(ServerPlayer player, Holder<MobEffect> effect) {
        player.addEffect(new MobEffectInstance(effect, 45, 0, true, false, true));
    }

    // ==================== FOOD, DRINK & SMELTED-ITEM TRACKING ====================

    public static void handleItemConsumed(ServerPlayer player, ItemStack stack, PlayerTempData data) {
        if (stack.isEmpty()) return;
        ResourceLocation itemRl = BuiltInRegistries.ITEM.getKey(stack.getItem());
        String id = itemRl.toString().toLowerCase(Locale.ROOT);
        List<String> t = TemperatureCatalog.tokenize(id);
        boolean gimmicks = TemperatureConfig.COMMON.enableFunGimmicks.get();
        boolean heatMild = data.coreTemp >= 38.4;

        if (stack.is(Items.GOLDEN_APPLE) || stack.is(Items.ENCHANTED_GOLDEN_APPLE)) {
            data.shockTicks = 0;
            data.shockSign = 0;
            data.afterdropTicks = 0;
            if (data.coreTemp < 36.2) data.skinTemp = Math.max(data.skinTemp, 31.0);
            whisper(player, data, "golden_comfort", 0xFFE27A, 2400, false, false);
            return;
        }

        if (stack.is(Items.MILK_BUCKET)) {
            data.suppressThirstDrinkTicks = 40;
            data.alcoholTicks = 0;
            data.spicyPhase = 0;
            data.spicyTicks = 0;
            if (data.coreTemp >= 38.4) {
                data.setCoolFood(-0.85 * (heatMild ? 1.5 : 1.0), 420);
                data.skinTemp = Math.max(16.0, data.skinTemp - 2.5);
                data.setScenarioMoment("cool_milk", 60);
            }
            return;
        }

        if (stack.is(Items.HONEY_BOTTLE)) {
            data.suppressThirstDrinkTicks = 40;
            if (data.coreTemp < 36.6) {
                data.setWarmFood(0.55, 420);
                data.setScenarioMoment("warm_honey", 60);
            }
            return;
        }

        ItemTempTag tag = TemperatureCatalog.classifyItemTag(stack);

        if (tag == ItemTempTag.ALCOHOL && TemperatureConfig.COMMON.enableAlcoholEffects.get()) {
            data.suppressThirstDrinkTicks = 40;
            data.alcoholTicks = Math.max(data.alcoholTicks, 600);
            data.alcoholMaxTicks = Math.max(data.alcoholMaxTicks, data.alcoholTicks);
            data.setScenarioMoment("warm_glow", 70);
            whisper(player, data, "alcohol_false_warmth", 0xE8AE78, 1800, false, false);
            return;
        }

        if (tag == ItemTempTag.SPICY && gimmicks) {
            data.suppressThirstDrinkTicks = 40;
            data.spicyPhase = 1;
            data.spicyTicks = 240; // 12s warm flush -> 28s humidity-scaled gustatory sweat!
            data.spicyMaxTicks = 240;
            data.setScenarioMoment("spicy_kick", 80);
            whisper(player, data, "spicy_kick", 0xEE7F42, 1600, false, false);
            return;
        }

        if (tag == ItemTempTag.WARMING) {
            data.suppressThirstDrinkTicks = 40;
            boolean isDrink = TemperatureCatalog.hasAnyToken(t,
                    "tea", "sencha", "oolong", "hojicha", "matcha", "chai", "tisane",
                    "cocoa", "coffee", "espresso", "latte", "mocha", "broth", "milk");
            boolean byFire = (data.cachedCampfireProx > 0.30 || data.cachedStoveProx > 0.30)
                    && player.getDeltaMovement().horizontalDistanceSqr() < 0.002;
            data.setWarmFood(1.40, byFire ? 1350 : 900);
            if (data.coreTemp < 36.6) data.skinTemp = Math.min(36.0, data.skinTemp + 2.0);
            data.setScenarioMoment(isDrink ? "warm_tea" : "hot_stew", 80);
            whisper(player, data, isDrink ? "warm_tea" : "hot_stew", 0xF0AC5A, 1800, false, false);
            return;
        }

        if (tag == ItemTempTag.COOLING) {
            boolean isIcy = TemperatureCatalog.isIcyOrChilledFood(t, id);
            boolean isBerry = stack.is(Items.SWEET_BERRIES) || stack.is(Items.GLOW_BERRIES)
                    || TemperatureCatalog.hasAnyToken(t, "blueberry", "raspberry", "grape", "grapes");
            boolean isWaterPotion = stack.is(Items.POTION)
                    && stack.get(DataComponents.POTION_CONTENTS) != null
                    && stack.get(DataComponents.POTION_CONTENTS).is(Potions.WATER);
            data.suppressThirstDrinkTicks = 40;
            double mult = heatMild ? 1.5 : 1.0;
            double coolDelta = isBerry ? -0.70 : (isIcy ? -1.50 : -1.35);
            int coolDur = isBerry ? 400 : 900;
            data.setCoolFood(coolDelta * mult, coolDur);
            if (data.coreTemp >= 37.2) {
                data.skinTemp = Math.max(16.0, data.skinTemp - (isIcy ? 4.2 : (isBerry ? 1.5 : 2.8)));
            }
            data.setScenarioMoment(isIcy ? "iced_treat" : (isWaterPotion ? "cool_water" : "cool_drink"), 80);
            whisper(player, data, isIcy ? "iced_treat" : "cold_drink", 0x6AD4F5, 1800, false, false);
            return;
        }

        if (gimmicks && data.cachedCampfireProx > 0.25 && TemperatureCatalog.isMarshmallowItem(stack)) {
            data.mealTicks = Math.max(data.mealTicks, 1200);
            data.mealMaxTicks = Math.max(data.mealMaxTicks, data.mealTicks);
            data.hotMealFresh = true;
            data.setScenarioMoment("campfire_marshmallow", 80);
            if (TemperatureConfig.COMMON.enableDangerSound.get()) {
                player.serverLevel().playSound(null, player.blockPosition(), SoundEvents.CAMPFIRE_CRACKLE, SoundSource.PLAYERS, 0.25f, 1.15f);
            }
            whisper(player, data, "campfire_marshmallow", 0xFFD8A0, 2000, false, false);
            return;
        }

        if (gimmicks && TemperatureCatalog.isHeartyMeal(stack, t)) {
            long day = player.serverLevel().getDayTime() / 24000L;
            if (day != data.lastMealDay) {
                data.lastMealDay = day;
                data.heartyMealsToday = 0;
            }
            data.heartyMealsToday++;

            boolean nearHeat = data.cachedCampfireProx > 0.20 || data.cachedStoveProx > 0.20
                    || data.cachedFurnace || data.cachedSmoker;
            boolean matchesSmelted = data.freshCookTicks > 0 && data.lastSmeltedFoodId != null
                    && data.lastSmeltedFoodId.equals(itemRl);
            if (matchesSmelted || nearHeat) {
                data.mealTicks = Math.max(data.mealTicks, 3200);
                data.mealMaxTicks = Math.max(data.mealMaxTicks, data.mealTicks);
                data.hotMealFresh = true;
                if (matchesSmelted) {
                    data.freshCookTicks = 0;
                    data.lastSmeltedFoodId = null;
                }
                data.setScenarioMoment("hot_meal_fresh", 85);
                whisper(player, data, "hot_meal_fresh", 0xF5B86E, 2200, false, false);
            } else {
                data.mealTicks = Math.max(data.mealTicks, 520);
                data.mealMaxTicks = Math.max(data.mealMaxTicks, data.mealTicks);
                if (data.heartyMealsToday == 2) {
                    if (!tryEasterEgg(player, data, "ee_second_breakfast", 0xF2D48E, 0.25, 16000)) {
                        whisper(player, data, "hearty_meal", 0xE8C48C, 2200, false, false);
                    }
                } else if (data.heartyMealsToday == 1) {
                    whisper(player, data, "hearty_meal", 0xE8C48C, 2200, false, false);
                }
            }
        }
    }

    // ==================== EVENTS ====================

    public static final class TemperatureEvents {
        @SubscribeEvent
        public static void onAddReloadListeners(AddReloadListenerEvent event) {
            // Invalidate block thermal cache when datapack tags reload via /reload
            event.addListener((ResourceManagerReloadListener) rm -> TemperatureCatalog.clearBlockCache());
        }

        @SubscribeEvent
        public static void onPlayerTick(PlayerTickEvent.Post event) {
            if (!(event.getEntity() instanceof ServerPlayer player)) return;
            PlayerTempData data = TemperatureData.get(player);

            if (!TemperatureConfig.COMMON.enableMod.get()) {
                clearAllModifiers(player);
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
                data.suppressColdDrain = false;
                if (data.managedFrostTicks > 0) {
                    player.setTicksFrozen(0);
                    data.managedFrostTicks = 0;
                }
                clearAllModifiers(player);
                if (player.tickCount % 20 == 0) TemperatureData.syncToClient(player, data);
                return;
            }

            if (data.wasCreativeOrSpec) {
                data.wasCreativeOrSpec = false;
                data.skinTemp = TemperatureState.NEUTRAL_SKIN_C;
                data.damageTimer = 0;
                data.shockTicks = 0;
                data.shockSign = 0;
                data.afterdropTicks = 0;
                data.coldEscalationTicks = 0;
                data.heatEscalationTicks = 0;
                data.coldStressTicks = 0;
                data.heatStressTicks = 0;
                data.escalationStage = 0;
                data.adrenalineTicks = 0;
                data.lastRescanTick = -100;
                data.lastBfsTick = -100;
                data.armorDirty = true;
                data.clearSpatialRuntime();
            }

            TemperaturePhysics.tickPlayer(player, data);
            applyEffects(player, data);

            int curShock = data.shockTicks > 0 ? data.shockSign : 0;
            int curSpicy = data.spicyTicks > 0 ? data.spicyPhase : 0;

            boolean discreteChange = !data.scenarioKey.equals(data.lastSyncedScenario)
                    || !data.effectHintKey.equals(data.lastSyncedEffect)
                    || curShock != data.lastSyncedShock
                    || data.armorStatus != data.lastSyncedArmorStatus
                    || (data.alcoholTicks > 0) != data.lastSyncedAlcohol
                    || (data.mealTicks > 0) != data.lastSyncedMeal
                    || (data.warmFoodTicks > 0) != data.lastSyncedWarmFood
                    || (data.coolFoodTicks > 0) != data.lastSyncedCoolFood
                    || curSpicy != data.lastSyncedSpicyPhase
                    || data.cachedInRain != data.lastSyncedRain
                    || data.cachedInSnow != data.lastSyncedSnow
                    || data.cachedBurningNow != data.lastSyncedBurning
                    || data.cachedInHotSpring != data.lastSyncedHotSpring
                    || data.cachedInSwim != data.lastSyncedInSwim
                    || data.suppressColdDrain != data.lastSyncedSuppressColdDrain
                    || !data.lastSyncedEnabled
                    || data.causeFlags != data.lastSyncedCauseFlags
                    || data.waterDepth != data.lastSyncedWaterDepth
                    || data.escalationStage != data.lastSyncedEscalation
                    || data.topWarmCause != data.lastSyncedTopWarm
                    || data.topCoolCause != data.lastSyncedTopCool;

            boolean continuousDue = (player.tickCount - data.lastSyncTick) >= 4
                    && (Math.abs(data.coreTemp - data.lastSyncedCore) >= 0.06
                    || Math.abs(data.skinTemp - data.lastSyncedSkin) >= 0.25
                    || Math.abs(data.acclimation - data.lastSyncedAcclim) >= 0.05);

            if (discreteChange || continuousDue || player.tickCount % 10 == 0) {
                TemperatureData.syncToClient(player, data);
            }
        }

        @SubscribeEvent
        public static void onItemSmelted(PlayerEvent.ItemSmeltedEvent event) {
            if (!(event.getEntity() instanceof ServerPlayer player)) return;
            ItemStack smelted = event.getSmelting();
            if (smelted.has(DataComponents.FOOD)) {
                PlayerTempData data = TemperatureData.get(player);
                data.lastSmeltedFoodId = BuiltInRegistries.ITEM.getKey(smelted.getItem());
                data.freshCookTicks = 1200;
            }
        }

        /** Silent hidden Adrenaline: strictly < 34.0C victim taking damage from hostile Enemy mobs only! */
        @SubscribeEvent
        public static void onLivingDamage(LivingDamageEvent.Post event) {
            if (!TemperatureConfig.COMMON.enableAdrenaline.get()) return;
            if (!(event.getEntity() instanceof ServerPlayer victim)) return;
            if (victim.isCreative() || victim.isSpectator()) return;
            DamageSource src = event.getSource();
            if (src.is(HYPOTHERMIA_DAMAGE) || src.is(HYPERTHERMIA_DAMAGE)
                    || src.is(DamageTypeTags.IS_FALL) || src.is(DamageTypeTags.IS_DROWNING)
                    || src.is(DamageTypeTags.IS_FIRE) || src.is(DamageTypeTags.IS_FREEZING)
                    || src.is(DamageTypes.STARVE)) {
                return;
            }
            Entity attacker = src.getEntity();
            if (!(attacker instanceof Enemy)) return; // catches Monster, Ghast, Slime, Phantom, Hoglin, Dragon, etc.!
            PlayerTempData data = TemperatureData.get(victim);
            if (data.coreTemp < 34.0) {
                data.adrenalineTicks = 160; // 8s silent Stiff Fingers relief
            }
        }

        @SubscribeEvent
        public static void onEquipmentChange(LivingEquipmentChangeEvent event) {
            if (event.getEntity() instanceof ServerPlayer player) {
                TemperatureData.get(player).armorDirty = true;
            }
        }

        @SubscribeEvent
        public static void onPlayerLogin(PlayerEvent.PlayerLoggedInEvent event) {
            if (!(event.getEntity() instanceof ServerPlayer player)) return;
            PlayerTempData data = TemperatureData.get(player);
            data.prevThirstVal = -1.0;
            data.loginTicks = 0;
            data.lastSeasonBucket = 99;
            data.lastScanPos = null;
            data.lastBfsPos = null;
            data.lastSleepPos = null;
            data.prevDayTime = -1L;
            data.lastRescanTick = -100;
            data.lastBfsTick = -100;
            data.lastArmorTick = -100;
            data.lastSyncTick = -100;
            data.outdoorAmbientSeeded = false;
            data.waterTempSeeded = false;
            data.armorDirty = true;
            data.mealMaxTicks = Math.max(data.mealMaxTicks, data.mealTicks); // meal bar stays correct after relog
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
                clearAllModifiers(player);
                TemperatureRoomScanner.clearExtra(player.getUUID());
                TemperaturePhysics.clearExtra(player.getUUID());
                TemperatureData.PENDING_DEATH_TIPS.remove(player.getUUID());
            }
        }

        @SubscribeEvent
        public static void onPlayerDeath(LivingDeathEvent event) {
            if (!(event.getEntity() instanceof ServerPlayer player)) return;
            clearAllModifiers(player);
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
            PlayerTempData data = TemperatureData.get(player);
            clearAllModifiers(player);
            if (!event.isEndConquered()) {
                Integer tip = TemperatureData.PENDING_DEATH_TIPS.remove(player.getUUID());
                data.resetVolatileOnDeath();
                player.setTicksFrozen(0);
                if (TemperatureConfig.COMMON.enableDeathTips.get() && tip != null && tip != 0) {
                    TemperatureData.sendWhisper(player,
                            tip < 0 ? "foliostemperature.tip.cold_death" : "foliostemperature.tip.hot_death",
                            tip < 0 ? 0xA8DCFF : 0xFFC080, true, false);
                }
                TemperaturePhysics.markNeedsAmbientReseed(player.getUUID());
            } else {
                // Returning victorious through End fountain: suppress portal shock!
                data.clearSpatialRuntime();
                TemperaturePhysics.markEndConqueredQuiet(player.getUUID());
            }
            TemperatureRoomScanner.clearExtra(player.getUUID());
            TemperatureData.syncToClient(player, data);
        }

        @SubscribeEvent
        public static void onDimensionChange(PlayerEvent.PlayerChangedDimensionEvent event) {
            if (!(event.getEntity() instanceof ServerPlayer player)) return;
            PlayerTempData data = TemperatureData.get(player);
            // Preserve recentAmbientAvg so portal thermal shocks actually trigger!
            data.clearSpatialRuntime();
            TemperatureRoomScanner.clearExtra(player.getUUID());
            data.coldEscalationTicks = 0;
            data.heatEscalationTicks = 0;
            data.coldStressTicks = 0;
            data.heatStressTicks = 0;
            data.adrenalineTicks = 0;
            data.scenarioOverride = "";
            data.scenarioOverrideTicks = 0;
            data.armorDirty = true;
            TemperatureData.syncToClient(player, data);
        }

        @SubscribeEvent
        public static void onPlayerWakeUp(PlayerWakeUpEvent event) {
            if (!(event.getEntity() instanceof ServerPlayer player)) return;
            if (!event.wakeImmediately() && !event.updateLevel()) {
                PlayerTempData data = TemperatureData.get(player);
                boolean warmBedroom = data.cachedEnclosedForPool && data.cachedHasLitHeatSource;
                boolean outdoorsCold = data.shelterKind == ShelterKind.OPEN && data.dbgPerceivedAmbient < 6.0;
                double recoverFrac = warmBedroom ? 0.42 : (outdoorsCold ? 0.12 : 0.28);
                data.coreTemp += (TemperatureState.NEUTRAL_C - data.coreTemp) * recoverFrac;
                data.skinTemp += (TemperatureState.NEUTRAL_SKIN_C - data.skinTemp) * recoverFrac;
                data.externalWetness *= warmBedroom ? 0.15 : 0.30;
                data.afterdropTicks = 0;
                data.shockTicks = 0;
                data.shockSign = 0;
                data.coldEscalationTicks = 0;
                data.heatEscalationTicks = 0;
                data.coldStressTicks = 0;
                data.heatStressTicks = 0;
                data.outdoorAmbientSeeded = false;
                data.prevDayTime = -1L;
                data.lastBfsPos = null;
                TemperaturePhysics.markNeedsAmbientReseed(player.getUUID());

                BlockPos sleepPos = data.lastSleepPos != null ? data.lastSleepPos : player.blockPosition();
                data.lastSleepPos = null;
                String bedPath = "";
                if (player.serverLevel().isLoaded(sleepPos)) {
                    bedPath = BuiltInRegistries.BLOCK.getKey(player.serverLevel().getBlockState(sleepPos).getBlock())
                            .getPath().toLowerCase(Locale.ROOT);
                }
                boolean isSleepingBag = TemperatureCatalog.isSleepingBagPath(bedPath);
                boolean isHammock = TemperatureCatalog.isHammockPath(bedPath);

                if (TemperatureConfig.COMMON.enableFunGimmicks.get()) {
                    if (isHammock) {
                        data.skinTemp = Math.min(data.skinTemp, 30.0);
                        data.setScenarioMoment("hammock_wake", 90);
                        whisper(player, data, "hammock_wake", 0xA8E4D8, 1200, false, false);
                    } else if (isSleepingBag || data.cachedEnclosedForPool) {
                        if (data.dbgBiome < 18.0 || data.coreTemp < 36.8) {
                            int dur = data.cachedHasLitHeatSource ? 700 : 500;
                            data.bedWarmthTicks = dur;
                            data.bedWarmthMaxTicks = dur;
                            data.setScenarioMoment(isSleepingBag ? "sleeping_bag_wake" : "bed_warmth", 90);
                            whisper(player, data, isSleepingBag ? "sleeping_bag_wake" : "bed_warmth", 0xF2D492, 1200, false, false);
                        }
                    } else {
                        data.externalWetness = Math.max(data.externalWetness, 0.28);
                        data.setScenarioMoment("dewy_morning", 90);
                        whisper(player, data, "dewy_morning", 0xB8DCE8, 1200, false, false);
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
            PlayerTempData data = TemperatureData.get(player);

            String bPath = BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath().toLowerCase(Locale.ROOT);
            if (state.is(BlockTags.BEDS) || TemperatureCatalog.isSleepingBagPath(bPath) || TemperatureCatalog.isHammockPath(bPath)) {
                data.lastSleepPos = pos.immutable();
            }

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
            if (data.coreTemp < 38.4 && !burning) return; // only rinse when genuinely hot or burning!

            if (burning) player.clearFire();
            data.skinTemp = Mth.clamp(Mth.lerp(0.55, data.skinTemp, 24.0), 16.0, 44.5);
            data.externalWetness = Math.max(data.externalWetness, 0.45);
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
            whisper(player, data, burning ? "extinguished_steam" : "cauldron_rinse", 0x6AD8EC, 1200, false, false);
            TemperatureData.syncToClient(player, data);
            event.setCancellationResult(InteractionResult.SUCCESS);
            event.setCanceled(true);
        }

        private static void invalidateNearbyPlayers(Level level, BlockPos pos) {
            if (!(level instanceof ServerLevel sl)) return;
            AABB box = new AABB(pos).inflate(10.0);
            for (ServerPlayer sp : sl.getEntitiesOfClass(ServerPlayer.class, box)) {
                PlayerTempData d = TemperatureData.get(sp);
                if (sp.tickCount - d.lastRescanTick >= 6) {
                    d.lastRescanTick = sp.tickCount;
                    d.lastScanPos = null;
                    d.lastBfsPos = null;
                }
            }
        }

        @SubscribeEvent
        public static void onBlockPlaced(BlockEvent.EntityPlaceEvent event) {
            if (event.getEntity() instanceof ServerPlayer) {
                invalidateNearbyPlayers((Level) event.getLevel(), event.getPos());
            }
        }

        @SubscribeEvent
        public static void onBlockBroken(BlockEvent.BreakEvent event) {
            if (event.getPlayer() instanceof ServerPlayer) {
                invalidateNearbyPlayers((Level) event.getLevel(), event.getPos());
            }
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
                    Entity thrower = potion.getOwner();
                    for (ServerPlayer player : level.getEntitiesOfClass(ServerPlayer.class, new AABB(hit, hit).inflate(3.5))) {
                        if (player.isCreative() || player.isSpectator()) continue;
                        PlayerTempData data = TemperatureData.get(player);
                        if (player.isOnFire()) player.clearFire();
                        data.externalWetness = Math.max(data.externalWetness, 0.75);
                        data.postSwimTicks = 240;
                        boolean teammateSave = thrower != null && thrower != player && data.coreTemp >= 38.4;
                        if (data.coreTemp >= 37.8) {
                            data.skinTemp = Math.max(18.0, data.skinTemp - 6.5);
                            data.setScenarioMoment(teammateSave ? "cool_save" : "water_splash", 70);
                            whisper(player, data, teammateSave ? "cool_save" : "water_splash_cool", 0x6AD4F5, 1600, false, false);
                        } else if (data.coreTemp < 35.5) {
                            data.skinTemp = Math.max(6.0, data.skinTemp - 4.5);
                            whisper(player, data, "cold_shock", 0x78CCFF, 1600, false, false);
                        } else {
                            data.skinTemp = Math.max(14.0, data.skinTemp - 3.5);
                        }
                        TemperatureData.syncToClient(player, data);
                    }
                }
            } else if (TemperatureConfig.COMMON.enableFunGimmicks.get()
                    && event.getProjectile() instanceof AbstractWindCharge wc
                    && wc.level() instanceof ServerLevel level) {
                Vec3 hit = event.getRayTraceResult().getLocation();
                for (ServerPlayer player : level.getEntitiesOfClass(ServerPlayer.class, new AABB(hit, hit).inflate(3.5))) {
                    if (player.isCreative() || player.isSpectator()) continue;
                    PlayerTempData data = TemperatureData.get(player);
                    if (data.coreTemp >= 37.4) {
                        data.skinTemp = Math.max(20.0, data.skinTemp - 2.5);
                        data.setScenarioMoment("wind_gust_cool", 65);
                        whisper(player, data, "wind_gust_cool", 0xA8ECFF, 1800, false, false);
                        TemperatureData.syncToClient(player, data);
                    }
                }
            } else if (TemperatureConfig.COMMON.enableFunGimmicks.get()
                    && event.getProjectile() instanceof Snowball snowball
                    && snowball.level() instanceof ServerLevel level
                    && event.getRayTraceResult() instanceof EntityHitResult ehr
                    && ehr.getEntity() instanceof ServerPlayer hitPlayer
                    && !hitPlayer.isCreative() && !hitPlayer.isSpectator()) {
                PlayerTempData data = TemperatureData.get(hitPlayer);
                Entity thrower = snowball.getOwner();
                boolean teammateSave = thrower != null && thrower != hitPlayer && data.coreTemp >= 38.4;
                if (data.coreTemp >= 37.8 || data.skinTemp >= 34.0) {
                    data.skinTemp = Math.max(18.0, data.skinTemp - 3.5);
                    data.externalWetness = Math.min(1.0, data.externalWetness + 0.15);
                    data.setScenarioMoment(teammateSave ? "cool_save" : "snowball_splash", 70);
                    if (TemperatureConfig.COMMON.enableParticles.get()) {
                        level.sendParticles(ParticleTypes.SNOWFLAKE, hitPlayer.getX(), hitPlayer.getY() + 1.1, hitPlayer.getZ(), 5, 0.25, 0.25, 0.25, 0.02);
                    }
                    whisper(hitPlayer, data, teammateSave ? "cool_save" : "snowball_friend", 0x9BE0FF, 1600, false, false);
                    TemperatureData.syncToClient(hitPlayer, data);
                }
            }
        }

        @SubscribeEvent
        public static void onLivingHeal(LivingHealEvent event) {
            if (!(event.getEntity() instanceof ServerPlayer player)) return;
            if (!TemperatureConfig.COMMON.enablePunishments.get()) return;
            if (event.getAmount() > 1.05f) return;
            PlayerTempData data = TemperatureData.get(player);
            if ((data.causeFlags & CF_LOW_HEAL) != 0) {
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

        private static String buildFixHint(PlayerTempData d) {
            if ((d.causeFlags & CF_WET_CHILL) != 0) return "Fix: Dry off by fire, sun, or indoors.";
            if ((d.causeFlags & CF_AQUIFER) != 0 || (d.causeFlags & CF_DEEP_DIVE) != 0) return "Fix: Surface, wear diving suit, or find magma vents.";
            if ((d.causeFlags & CF_SUN_ARMOR) != 0) return "Fix: Step into shade/water or remove metal armor.";
            if (d.indoorHeatBuildup > 0.72) return "Fix: Open a door, trapdoor, window, or copper grate.";
            if ((d.causeFlags & CF_WIND_CHILL) != 0) return "Fix: Duck behind a windward wall or crouch.";
            if (d.coreTemp < 35.6) return "Fix: Campfire, shelter, off-hand lantern, or hot meal.";
            if (d.coreTemp >= 38.4) return "Fix: Shade, water, cool drink, or Soul Fire.";
            return "Comfortable.";
        }

        private static String formatDebug(PlayerTempData d) {
            return String.format(Locale.US,
                    "[Folio's Temp P10 | %s | Hooks: %s]\n"
                            + "Core: %.2fC / %.1fF | Skin: %.2fC -> Eq: %.2fC (%+.3fC/s, k=%.4f/s) | Felt: %.1fC | %s [%s] Esc:%d\n"
                            + "Biome: %.1f | Season: %+.1f | Front: %+.1f | Sun: %+.1f | Alt: %+.1f | CaveGeo: %+.1f (Z:%d Sky:%d) | Hollow: %+.1f\n"
                            + "Water: %db (sub:%.2f) %s %.1fC Vent:%.2f | Wind: %.1fkm/h (WC %+.1f) | RH:%.0f%% (HI %+.1f) Roof:%d Leaf:%d\n"
                            + "Room Vol:%d W:%.1f Insul:%.2f Lag:%+.1f Stuffy:%.0f%%(%+.1f) Leak:%.0f%%(%+.1f) Sauna:%s PoolEnc:%s\n"
                            + "Rad: M%+.1f D%+.1f S%+.1f L%+.1f C-%+.1f Soul-%+.1f | Fan:%+.1f | Floor:%+.1f | ExtWet:%.0f%%(%+.1f)\n"
                            + "Act:%+.1f Armor:%+.1f Albedo:%+.1f Ench:%+.1f Acclim:%.2f(%+.1f) Pets:%+.1f Mobs:%+.1f | After:%ds Grace:%ds",
                    TemperatureConfig.COMMON.balancePreset.get().name(),
                    TemperatureCompat.getActiveHooksSummary(),
                    d.coreTemp, TemperatureState.toFahrenheit(d.coreTemp), d.skinTemp, d.targetTemp,
                    d.ratePerSec, d.dbgConductance, d.dbgPerceivedAmbient, d.scenarioKey, d.shelterKind.name(), d.escalationStage,
                    d.dbgBiome, d.dbgSeason, d.dbgWeatherFront, d.dbgSolar, d.dbgAltitude,
                    d.dbgUnderground, d.cachedUndergroundZone, d.cachedSkyLight, d.dbgFrostHollow,
                    d.waterDepth, d.submersionFrac, d.aquiferWater ? "AQUIFER" : "OPEN", d.dbgWaterTemp, d.hydroVentProx,
                    d.dbgWindKmh, d.dbgWindChillDelta, d.dbgHumidityPct, d.dbgHeatIndexDelta, d.cachedRoofHits, d.cachedLeafHits,
                    d.cachedRoomVolume, d.roomTotalWatts, d.cachedInsulationFactor, d.roomThermalLag,
                    d.indoorHeatBuildup * 100.0, d.dbgStuffyHeat, d.cachedOpeningLeak * 100.0, d.dbgLeakPull,
                    d.cachedSauna ? "Y" : "N", d.cachedEnclosedForPool ? "Y" : "N",
                    d.dbgRadiantMild, d.dbgRadiantDomestic, d.dbgRadiantStrong, d.dbgRadiantLava,
                    d.dbgRadiantCold, d.dbgSoulCool, d.dbgFanEffect, d.dbgFloorEffect,
                    d.externalWetness * 100.0, d.dbgWetnessEffect,
                    d.dbgActivity, d.dbgArmorEffect, d.dbgDyedAlbedo, d.dbgEnchantEffect,
                    d.acclimation, d.dbgAcclimEffect, d.dbgAnimalWarmth, d.dbgMobEffect,
                    d.afterdropTicks / 20, Math.max(0, d.graceTicks) / 20);
        }

        private static double restingSkinForCore(double coreC) {
            if (coreC >= 36.5 && coreC <= 37.4) return TemperatureState.NEUTRAL_SKIN_C;
            return coreC < 36.5
                    ? Mth.clamp(33.0 - (36.5 - coreC) * 3.0, 8.0, 33.0)
                    : Mth.clamp(33.0 + (coreC - 37.4) * 1.6, 33.0, 42.0);
        }

        @SubscribeEvent
        public static void onRegisterCommands(RegisterCommandsEvent event) {
            event.getDispatcher().register(Commands.literal("temperature")
                    .then(Commands.literal("get").executes(ctx -> {
                        ServerPlayer player = ctx.getSource().getPlayerOrException();
                        PlayerTempData data = TemperatureData.get(player);
                        TemperatureState state = TemperatureState.fromCelsius(data.coreTemp);
                        ctx.getSource().sendSuccess(() -> Component.literal(String.format(Locale.US,
                                "Core: %.1f\u00B0C / %.1f\u00B0F (Skin: %.1f\u00B0C) [%s] -> Eq: %.1f\u00B0C | Wet: %.0f%% | %s",
                                data.coreTemp, TemperatureState.toFahrenheit(data.coreTemp), data.skinTemp,
                                Component.translatable(state.getTranslationKey()).getString(),
                                data.targetTemp, data.externalWetness * 100.0,
                                Component.translatable("foliostemperature.scenario." + data.scenarioKey).getString()))
                                .withColor(state.getColorRgb()), false);
                        return 1;
                    }))
                    .then(Commands.literal("explain").executes(ctx -> {
                        ServerPlayer player = ctx.getSource().getPlayerOrException();
                        PlayerTempData d = TemperatureData.get(player);
                        List<Factor> factors = List.of(
                                new Factor("Season", d.dbgSeason),
                                new Factor("Front", d.dbgWeatherFront),
                                new Factor("Sun/Night", d.dbgSolar),
                                new Factor("Altitude", d.dbgAltitude),
                                new Factor("CaveGeo", d.dbgUnderground),
                                new Factor("FrostHollow", d.dbgFrostHollow),
                                new Factor("WindChill", d.dbgWindChillDelta),
                                new Factor("Humidity", d.dbgHeatIndexDelta),
                                new Factor("RoomAir", d.dbgRoomWattEffect),
                                new Factor("Stuffiness", d.dbgStuffyHeat),
                                new Factor("DoorDraft", d.dbgLeakPull),
                                new Factor("Floor", d.dbgFloorEffect),
                                new Factor("Wet/Water", d.dbgWetnessEffect),
                                new Factor("Lights", d.dbgRadiantMild),
                                new Factor("Stoves/Furn", d.dbgRadiantDomestic),
                                new Factor("Fires/Magma", d.dbgRadiantStrong),
                                new Factor("Lava", d.dbgRadiantLava),
                                new Factor("Ice", -d.dbgRadiantCold),
                                new Factor("SoulAC", -d.dbgSoulCool),
                                new Factor("Fans", d.dbgFanEffect),
                                new Factor("Activity", d.dbgActivity),
                                new Factor("Armor", d.dbgArmorEffect),
                                new Factor("Enchants", d.dbgEnchantEffect),
                                new Factor("Acclim", d.dbgAcclimEffect),
                                new Factor("Animals", d.dbgAnimalWarmth),
                                new Factor("Mobs", d.dbgMobEffect),
                                new Factor("Albedo", d.dbgDyedAlbedo),
                                new Factor("Hazard", d.dbgHazardOffset),
                                new Factor("FireRescue", TemperaturePhysics.getRescueDelta(player.getUUID()))
                        );
                        ctx.getSource().sendSuccess(() -> Component.literal(String.format(Locale.US,
                                "[Folio's Temp] Felt: %.1f\u00B0C | Skin: %.1f\u00B0C -> Eq: %.1f\u00B0C [%s%s]\n+ Warming: %s\n- Cooling: %s\n%s",
                                d.dbgPerceivedAmbient, d.skinTemp, d.targetTemp, d.shelterKind.name(),
                                d.waterDepth > 0 ? (" Depth:" + d.waterDepth) : "",
                                formatTopFactors(factors, true), formatTopFactors(factors, false),
                                buildFixHint(d))), false);
                        return 1;
                    }))
                    .then(Commands.literal("status").executes(ctx -> {
                        ServerPlayer player = ctx.getSource().getPlayerOrException();
                        PlayerTempData data = TemperatureData.get(player);
                        TemperatureState state = TemperatureState.fromCelsius(data.coreTemp);
                        String acclimLabel = data.acclimation <= -0.25 ? String.format(Locale.US, "Cold-Hardy (%.0f%%)", -data.acclimation * 100.0)
                                : (data.acclimation >= 0.25 ? String.format(Locale.US, "Heat-Hardy (%.0f%%)", data.acclimation * 100.0) : "Temperate");
                        StringBuilder buffs = new StringBuilder();
                        if (data.hearthWarmthActive) buffs.append("Hearth ");
                        if (data.cachedSauna) buffs.append("Sauna ");
                        if (data.cachedInHotSpring) buffs.append("HotSpring ");
                        if (data.cachedChimneyFlue) buffs.append("Chimney ");
                        if (data.bedWarmthTicks > 0) buffs.append("BedWarm ");
                        if (data.mealTicks > 0) buffs.append(data.hotMealFresh ? "HotMeal " : "Meal ");
                        if (data.warmFoodTicks > 0) buffs.append("WarmFood ");
                        if (data.coolFoodTicks > 0) buffs.append("CoolFood ");
                        if (data.spicyTicks > 0) buffs.append(data.spicyPhase == 2 ? "SpicySweat " : "SpicyFlush ");
                        if (data.shockTicks > 0) buffs.append(data.shockSign < 0 ? "ColdShock " : "HeatShock ");
                        if (data.afterdropTicks > 0) buffs.append("Afterdrop ");
                        if (data.alcoholTicks > 0) buffs.append("Tipsy ");
                        if (data.indoorHeatBuildup > 0.72) buffs.append("Stuffy ");
                        String active = buffs.isEmpty() ? "None" : buffs.toString().trim();
                        ctx.getSource().sendSuccess(() -> Component.literal(String.format(Locale.US,
                                "[Folio's Temp] Core %.1f\u00B0C / Skin %.1f\u00B0C (%s) -> %.1f\u00B0C | %s [%s Vol:%d %.1fW Depth:%d]\nAcclimation: %s | ArmorCold: +%.1f\u00B0C | Diving: %.0f%% | NetherWard: -%.1f\u00B0C | Esc: %d\nActive: %s",
                                data.coreTemp, data.skinTemp,
                                Component.translatable(state.getTranslationKey()).getString(),
                                data.targetTemp,
                                Component.translatable("foliostemperature.scenario." + data.scenarioKey).getString(),
                                data.shelterKind.name(), data.cachedRoomVolume, data.roomTotalWatts, data.waterDepth,
                                acclimLabel, data.armorColdBonus, data.divingInsulation * 100.0,
                                data.armorNetherShield, data.escalationStage, active)), false);
                        return 1;
                    }))
                    .then(Commands.literal("debug").executes(ctx -> {
                        ServerPlayer player = ctx.getSource().getPlayerOrException();
                        ctx.getSource().sendSuccess(() -> Component.literal(formatDebug(TemperatureData.get(player))), false);
                        return 1;
                    }))
                    .then(Commands.literal("check").requires(src -> src.hasPermission(2))
                            .then(Commands.argument("target", EntityArgument.player()).executes(ctx -> {
                                ServerPlayer target = EntityArgument.getPlayer(ctx, "target");
                                ctx.getSource().sendSuccess(() -> Component.literal(
                                        "Target: " + target.getScoreboardName() + "\n" + formatDebug(TemperatureData.get(target))), false);
                                return 1;
                            })))
                    .then(Commands.literal("set").requires(src -> src.hasPermission(2))
                            .then(Commands.argument("celsius", DoubleArgumentType.doubleArg(25.0, 45.0)).executes(ctx -> {
                                ServerPlayer player = ctx.getSource().getPlayerOrException();
                                double val = DoubleArgumentType.getDouble(ctx, "celsius");
                                PlayerTempData data = TemperatureData.get(player);
                                TemperatureState st = TemperatureState.fromCelsius(val);
                                double sweatThresh = data.acclimation > 0.35 ? 38.75 : 39.15;
                                data.coreTemp = val;
                                data.skinTemp = restingSkinForCore(val);
                                data.targetTemp = val;
                                data.ratePerSec = 0.0;
                                data.graceTicks = 0;
                                data.corpseRunGrace = false;
                                data.damageTimer = 0;
                                data.shockTicks = 0;
                                data.shockSign = 0;
                                data.afterdropTicks = 0;
                                data.coldEscalationTicks = 0;
                                data.heatEscalationTicks = 0;
                                data.coldStressTicks = 0;
                                data.heatStressTicks = 0;
                                data.escalationStage = 0;
                                data.lastAlertTier = val < 31.2 ? -1 : (val >= 40.8 ? 1 : 0);
                                data.prevShivering = st.isActivelyShivering();
                                data.prevSweating = val >= sweatThresh && !st.isAnhidrotic();
                                data.prevAnhidrotic = st.isAnhidrotic();
                                if (val >= 31.2 && data.managedFrostTicks > 0) {
                                    player.setTicksFrozen(0);
                                    data.managedFrostTicks = 0;
                                }
                                TemperatureData.syncToClient(player, data);
                                ctx.getSource().sendSuccess(() -> Component.literal(
                                        String.format(Locale.US, "Set core temperature to %.1f\u00B0C (skin %.1f\u00B0C)", val, data.skinTemp)), true);
                                return 1;
                            })))
                    .then(Commands.literal("adapt").requires(src -> src.hasPermission(2))
                            .then(Commands.argument("value", DoubleArgumentType.doubleArg(-1.0, 1.0)).executes(ctx -> {
                                ServerPlayer player = ctx.getSource().getPlayerOrException();
                                double val = DoubleArgumentType.getDouble(ctx, "value");
                                PlayerTempData data = TemperatureData.get(player);
                                data.acclimation = val;
                                TemperatureData.syncToClient(player, data);
                                ctx.getSource().sendSuccess(() -> Component.literal(
                                        String.format(Locale.US, "Set acclimatization to %.2f (-1 cold .. +1 heat)", val)), true);
                                return 1;
                            })))
                    .then(Commands.literal("reset").requires(src -> src.hasPermission(2)).executes(ctx -> {
                        ServerPlayer player = ctx.getSource().getPlayerOrException();
                        PlayerTempData data = TemperatureData.get(player);
                        data.resetVolatileOnDeath();
                        data.acclimation = 0.0;
                        data.graceTicks = 0;
                        data.corpseRunGrace = false;
                        player.setTicksFrozen(0);
                        clearAllModifiers(player);
                        TemperatureData.syncToClient(player, data);
                        ctx.getSource().sendSuccess(() -> Component.literal("Reset core/skin temperature, modifiers & adaptation to neutral."), true);
                        return 1;
                    })));
        }
    }
}
