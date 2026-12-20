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
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.DamageTypeTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.damagesource.DamageTypes;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.projectile.Snowball;
import net.minecraft.world.entity.projectile.ThrownPotion;
import net.minecraft.world.entity.projectile.windcharge.AbstractWindCharge;
import net.minecraft.world.food.FoodData;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.item.ArmorItem;
import net.minecraft.world.item.ArmorMaterials;
import net.minecraft.world.item.BannerItem;
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.DyeItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.PotionItem;
import net.minecraft.world.item.UseAnim;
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

    public static void whisperVariant(ServerPlayer player, PlayerTempData data,
                                      String keyA, String keyB, int rgb, int cooldownTicks) {
        if (!data.recentFlavors.contains(keyA)) whisper(player, data, keyA, rgb, cooldownTicks, false, false);
        else whisper(player, data, keyB, rgb, cooldownTicks, false, false);
    }

    public static boolean tryEasterEgg(ServerPlayer player, PlayerTempData data,
                                       String eggKey, int rgb, double chance, int cooldownTicks) {
        if (!TemperatureConfig.COMMON.enableFlavorAlerts.get()) return false;
        if (!TemperatureConfig.COMMON.enableFunGimmicks.get()) return false;
        if (data.easterEggCd > 0 || data.globalWhisperCd > 0 || inCombat(player)) return false;
        if (data.flavorCooldowns.containsKey(eggKey) || data.recentFlavors.contains(eggKey)) return false;
        if (player.getRandom().nextDouble() >= chance) return false;

        data.flavorCooldowns.put(eggKey, cooldownTicks);
        data.recordRecentFlavor(eggKey);
        data.easterEggCd = 800;
        data.globalWhisperCd = Math.max(data.globalWhisperCd, 160);
        TemperatureData.sendWhisper(player, "foliostemperature.flavor." + eggKey, rgb, false, true);
        return true;
    }

    public static void whisper(ServerPlayer player, PlayerTempData data,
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

    /** Clears ALL transient Folio's Temperature modifiers cleanly — zero permanent stat leaks. */
    public static void clearAllModifiers(ServerPlayer player) {
        setTransientModifier(player, Attributes.MOVEMENT_SPEED, FoliosTemperature.REFRESHED_SPEED_ID, 0.0);
        setTransientModifier(player, Attributes.BLOCK_BREAK_SPEED, FoliosTemperature.BREAK_SPEED_ID, 0.0);
        setTransientModifier(player, Attributes.ATTACK_SPEED, FoliosTemperature.ATTACK_SPEED_ID, 0.0);
    }

    // ==================== GAMEPLAY EFFECTS (3-STAGE SOFT ESCALATION + REWARDS) ====================

    public static void applyEffects(ServerPlayer player, PlayerTempData data) {
        BalancePreset preset = TemperatureConfig.COMMON.balancePreset.get();
        TemperatureState state = TemperatureState.fromCelsius(data.bodyTemp);
        boolean stuffyBlocked = TemperatureConfig.COMMON.enableStuffyPenalties.get() && data.indoorHeatBuildup > 0.72;
        boolean dangerous = data.cachedBurningNow || player.isInLava() || state.isAnhidrotic()
                || state == TemperatureState.CRITICAL_HYPOTHERMIA || state == TemperatureState.SEVERE_HYPOTHERMIA;

        boolean refreshedActive = TemperatureConfig.COMMON.enableComfortRewards.get()
                && !dangerous
                && ((data.comfortType == 2 && data.comfortTicks > 0) || data.secondWindTicks > 0 || data.rainReliefTicks > 0);
        setTransientModifier(player, Attributes.MOVEMENT_SPEED, FoliosTemperature.REFRESHED_SPEED_ID,
                refreshedActive ? 0.08 : 0.0);

        // Soft attribute friction (zero potion-box clutter!) + Rested / Cold-Hardy mining perks
        double breakMod = 0.0;
        double attackMod = 0.0;
        if (TemperatureConfig.COMMON.enablePunishments.get()) {
            if (data.escalationStage == 3 && !data.warmingSuppressesDrain) {
                breakMod = -0.20;
                attackMod = -0.10;
            } else if (data.escalationStage == 2 && data.adrenalineTicks == 0 && !data.warmingSuppressesDrain) {
                breakMod = -0.10;
            }
        }
        if (breakMod >= 0.0) {
            if (data.restedTicks > 0 && !state.isColdStress() && !dangerous) breakMod += 0.05;
            if (data.acclimation <= -0.45 && (data.cachedInSnow || data.dbgBiome < 4.0)) breakMod += 0.05;
        }
        setTransientModifier(player, Attributes.BLOCK_BREAK_SPEED, FoliosTemperature.BREAK_SPEED_ID, breakMod);
        setTransientModifier(player, Attributes.ATTACK_SPEED, FoliosTemperature.ATTACK_SPEED_ID, attackMod);

        // Hearth / Cozy passive regen (never heals while burning, stuffy, shivering, or critical!)
        if (TemperatureConfig.COMMON.enableComfortRewards.get()
                && !dangerous && !stuffyBlocked && !state.isColdStress()
                && (data.comfortType == 1 || data.comfortType == 3 || data.comfortType == 4)
                && data.comfortTicks > 0 && player.tickCount % 80 == 0) {
            if (player.getHealth() < player.getMaxHealth() && player.getFoodData().getFoodLevel() >= 14) {
                player.heal(1.0f);
            }
        }

        // Rested (-15% exhaustion) & Thriving comfort streak grace
        if (!stuffyBlocked && !dangerous && player.tickCount % 10 == 0) {
            FoodData fd = player.getFoodData();
            double reduce = (data.restedTicks > 0 ? 0.045 : 0.0) + (data.comfortStreakActive ? 0.03 : 0.0);
            if (reduce > 0.0 && fd.getExhaustionLevel() > 0.0f) {
                fd.setExhaustion((float) Math.max(0.0, fd.getExhaustionLevel() - reduce));
            }
        }

        if (!TemperatureConfig.COMMON.enablePunishments.get()) return;

        ServerLevel level = player.serverLevel();
        boolean cozyHearth = (data.comfortType == 3 || data.comfortType == 4) && data.comfortTicks > 0 && !dangerous;
        boolean activelyCooling = data.targetTemp <= 37.8 && data.ratePerSec < -0.02;

        // Dead-serious danger alerts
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

        // Cold hunger drain + mild cold diuresis (suppressed by fire / Adrenaline / Cozy Hearth)
        if (state.isColdStress() && !data.warmingSuppressesDrain && !cozyHearth) {
            double coldAdaptDamp = data.acclimation < -0.2 ? (1.0 + data.acclimation * 0.25) : 1.0;
            float exh = data.escalationStage >= 3 ? 0.014f : (data.escalationStage == 2 ? 0.010f : (player.isSprinting() ? 0.008f : 0.004f));
            player.causeFoodExhaustion((float) (exh * coldAdaptDamp));
            TemperatureCompat.applyHeatThirstExhaustion(player, 0.002f);
        }

        // Slowness waits until <32.8C (after ramp!) — never stacks instant walls on Chilly/Shivering!
        if (state.ordinal() <= TemperatureState.HYPOTHERMIA.ordinal() && data.escalationStage >= 2
                && !data.warmingSuppressesDrain && player.tickCount % 20 == 0) {
            int slowAmp = data.escalationStage >= 3 ? 1 : 0;
            player.addEffect(new MobEffectInstance(MobEffects.MOVEMENT_SLOWDOWN, 45, slowAmp, true, false, true));
        }

        // Heat sweating hunger + thirst drain (stops in dry anhidrotic Heatstroke!)
        double sweatStart = data.acclimation > 0.35 ? 38.85 : 39.2;
        if (data.bodyTemp >= sweatStart && !activelyCooling && !state.isAnhidrotic()) {
            double heatAdaptDamp = data.acclimation > 0.2 ? (1.0 - data.acclimation * 0.20) : 1.0;
            float exh = data.escalationStage >= 5 ? 0.008f : 0.005f;
            player.causeFoodExhaustion((float) (exh * heatAdaptDamp));
            TemperatureCompat.applyHeatThirstExhaustion(player, 0.004f);
        }

        if (data.escalationStage >= 5 && player.tickCount % 20 == 0) {
            int weakAmp = state == TemperatureState.CRITICAL_HYPERTHERMIA ? 1 : 0;
            player.addEffect(new MobEffectInstance(MobEffects.WEAKNESS, 45, weakAmp, true, false, true));
            if (state.isAnhidrotic() && !activelyCooling) {
                player.addEffect(new MobEffectInstance(MobEffects.MOVEMENT_SLOWDOWN, 45, 0, true, false, true));
                if (TemperatureConfig.COMMON.enableHeatstrokeNausea.get()) {
                    player.addEffect(new MobEffectInstance(MobEffects.CONFUSION, 70, 0, true, false, true));
                }
            }
        }

        // Periodic damage at Critical Cold / Heat (never during grace or while sleeping!)
        if (TemperatureConfig.COMMON.enablePeriodicDamage.get()
                && data.graceTicks == 0 && !player.isSleeping()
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

    // ==================== FOOD, DRINK, APPETITE & HOT MEAL WINDOW ====================

    private static void setFoodBuffNoDowngrade(PlayerTempData data, int kind, double newDelta, int newTicks) {
        if (data.foodBuffTicks > 80 && data.foodBuffKind == kind) {
            if (Math.abs(data.foodBuffTemp) > Math.abs(newDelta)) {
                data.foodBuffTicks = Math.max(data.foodBuffTicks, Math.min(data.foodBuffMaxTicks, data.foodBuffTicks + newTicks / 3));
                return;
            }
        }
        data.setFoodBuff(kind, newDelta, newTicks);
    }

    public static void handleItemConsumed(ServerPlayer player, ItemStack stack, PlayerTempData data) {
        if (stack.isEmpty()) return;
        String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().toLowerCase(Locale.ROOT);
        List<String> t = TemperatureCatalog.tokenize(id);
        boolean gimmicks = TemperatureConfig.COMMON.enableFunGimmicks.get();
        boolean heatMild = data.bodyTemp >= 38.4;

        // Golden Apple / Enchanted Golden Apple: softens thermal shock & shivering
        if (stack.is(Items.GOLDEN_APPLE) || stack.is(Items.ENCHANTED_GOLDEN_APPLE)) {
            data.shockTicks = 0;
            data.shockSign = 0;
            data.afterdropTicks = 0;
            if (data.bodyTemp < 36.2) data.setComfort(1, 300);
            whisper(player, data, "golden_comfort", 0xFFE27A, 1600, false, false);
            return;
        }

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
                data.setFoodBuff(2, -0.85 * (heatMild ? 1.5 : 1.0), 420);
                data.setScenarioMoment("cool_milk", 60);
            }
            return;
        }

        if (stack.is(Items.HONEY_BOTTLE)) {
            data.suppressThirstDrinkTicks = 40;
            if (data.bodyTemp < 36.6) {
                setFoodBuffNoDowngrade(data, 1, 0.55, 420);
                data.setScenarioMoment("warm_honey", 60);
            }
            return;
        }

        ItemTempTag tag = TemperatureCatalog.classifyItemTag(stack);

        // Loss of Appetite in Heat Mild+ (-15% saturation on heavy non-cooling/non-soup foods; AppleSkin-safe!)
        FoodProperties food = stack.get(DataComponents.FOOD);
        if (heatMild && TemperatureConfig.COMMON.enablePunishments.get()
                && food != null && food.nutrition() >= 4
                && stack.getUseAnimation() != UseAnim.DRINK
                && tag != ItemTempTag.COOLING && tag != ItemTempTag.WARMING
                && tag != ItemTempTag.ALCOHOL) {
            FoodData fd = player.getFoodData();
            float satCut = Math.min(fd.getSaturationLevel(), food.saturation() * 0.15f);
            if (satCut > 0.01f) {
                fd.setSaturation(fd.getSaturationLevel() - satCut);
                whisper(player, data, "heat_appetite", 0xF0A268, 2200, false, false);
            }
        }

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
            boolean byFire = (data.cachedCampfireProx > 0.30 || data.cachedStoveProx > 0.30)
                    && player.getDeltaMovement().horizontalDistanceSqr() < 0.002;
            int dur = byFire ? 1350 : 900; // +50% fireside tea bonus!
            setFoodBuffNoDowngrade(data, 1, 1.40, dur);
            data.spicyPhase2Ticks = 0;
            if (data.bodyTemp < 36.2) data.setComfort(1, byFire ? 600 : 420);
            data.setScenarioMoment(isDrink ? "warm_tea" : "hot_stew", 80);
            whisper(player, data, isDrink ? "warm_tea" : "hot_stew", 0xF0AC5A, 700, false, false);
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
            double mult = heatMild ? 1.5 : 1.0; // Cooling drinks 1.5x stronger in heat!
            double coolDelta = isBerry ? -0.70 : (isIcy ? -1.50 : -1.35);
            int coolDur = isBerry ? 400 : 900;
            setFoodBuffNoDowngrade(data, 2, coolDelta * mult, coolDur);
            data.spicyPhase2Ticks = 0;
            data.setScenarioMoment(isIcy ? "iced_treat" : (isWaterPotion ? "cool_water" : "cool_drink"), 80);
            if (data.bodyTemp > 38.0) data.setComfort(2, 440);
            if (!(data.dbgPerceivedAmbient > 28.0 && tryEasterEgg(player, data, "ee_stay_hydrated", 0x8CE8FF, 0.14, 10000))) {
                whisper(player, data, isIcy ? "iced_treat" : "cold_drink", 0x6AD4F5, 700, false, false);
            }
            return;
        }

        // Fireside marshmallow snack (Hearth & Harvest / campfire snacks!)
        if (gimmicks && data.cachedCampfireProx > 0.25 && TemperatureCatalog.isMarshmallowItem(stack)) {
            data.mealTicks = Math.max(data.mealTicks, 1200);
            data.hotMealFresh = true;
            data.setComfort(1, 500);
            data.setScenarioMoment("campfire_marshmallow", 80);
            if (TemperatureConfig.COMMON.enableDangerSound.get()) {
                player.serverLevel().playSound(null, player.blockPosition(), SoundEvents.CAMPFIRE_CRACKLE, SoundSource.PLAYERS, 0.28f, 1.15f);
            }
            whisper(player, data, "campfire_marshmallow", 0xFFD8A0, 900, false, false);
            return;
        }

        // Hearty cooked meal & player-side Freshly Cooked Hot Meal window (stacking-safe!)
        if (gimmicks && TemperatureCatalog.isHeartyMeal(stack, t)) {
            long day = player.serverLevel().getDayTime() / 24000L;
            if (day != data.lastMealDay) {
                data.lastMealDay = day;
                data.heartyMealsToday = 0;
            }
            data.heartyMealsToday++;

            boolean nearHeat = data.cachedCampfireProx > 0.20 || data.cachedStoveProx > 0.20
                    || data.cachedFurnace || data.cachedSmoker;
            boolean freshHot = data.freshCookTicks > 0 || nearHeat;
            if (freshHot) {
                data.mealTicks = Math.max(data.mealTicks, 3600); // 3 min cold-resistant Hot Meal!
                data.hotMealFresh = true;
                data.freshCookTicks = 0;
                data.setScenarioMoment("hot_meal_fresh", 85);
                whisper(player, data, "hot_meal_fresh", 0xF5B86E, 1000, false, false);
            } else {
                data.mealTicks = Math.max(data.mealTicks, 520);
                if (data.foodBuffTicks == 0) data.setScenarioMoment("hearty_meal", 70);
                if (data.heartyMealsToday == 2 && !tryEasterEgg(player, data, "ee_second_breakfast", 0xF2D48E, 0.25, 16000)) {
                    whisper(player, data, "hearty_meal", 0xE8C48C, 900, false, false);
                } else if (data.heartyMealsToday == 1) {
                    whisper(player, data, "hearty_meal", 0xE8C48C, 900, false, false);
                }
            }

            // SMP Tavern Feast bonus!
            if (data.cachedNearbyPlayers >= 2 && data.cachedHasLitHeatSource) {
                data.setComfort(3, 600);
                if (data.restedTicks < 6000) {
                    data.restedTicks = 6000;
                    data.restedMaxTicks = Math.max(data.restedMaxTicks, 6000);
                }
                whisper(player, data, "tavern_feast", 0xFFD478, 2400, false, false);
            }
        }
    }

    // ==================== EVENTS ====================

    public static final class TemperatureEvents {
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
                data.warmingSuppressesDrain = false;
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
                data.wetness = 0.0;
                data.damageTimer = 0;
                data.shockTicks = 0;
                data.shockSign = 0;
                data.afterdropTicks = 0;
                data.coldEscalationTicks = 0;
                data.heatEscalationTicks = 0;
                data.escalationStage = 0;
                data.adrenalineTicks = 0;
                data.armorDirty = true;
                data.clearSpatialRuntime();
            }

            TemperaturePhysics.tickPlayer(player, data);
            applyEffects(player, data);

            int curComfort = data.comfortTicks > 0 ? data.comfortType : 0;
            int curFood = data.foodBuffTicks > 0 ? data.foodBuffKind : 0;
            int curShock = data.shockTicks > 0 ? data.shockSign : 0;
            int resState = Math.max(data.residualWarmthTicks, data.residualCoolthTicks) > 0
                    ? (data.residualWarmthTicks >= data.residualCoolthTicks ? 1 : 2) : 0;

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
                    || !data.lastSyncedEnabled
                    || data.causeFlags != data.lastSyncedCauseFlags
                    || data.waterDepth != data.lastSyncedWaterDepth
                    || data.escalationStage != data.lastSyncedEscalation
                    || resState != data.lastSyncedResidualActive
                    || (data.restedTicks > 0) != data.lastSyncedRested
                    || data.cachedComfortScore != data.lastSyncedComfortScore;

            boolean continuousDue = (player.tickCount - data.lastSyncTick) >= 4
                    && (Math.abs(data.bodyTemp - data.lastSyncedTemp) >= 0.08
                    || Math.abs(data.acclimation - data.lastSyncedAcclim) >= 0.05);

            if (discreteChange || continuousDue || player.tickCount % 10 == 0) {
                TemperatureData.syncToClient(player, data);
            }
        }

        @SubscribeEvent
        public static void onItemSmelted(PlayerEvent.ItemSmeltedEvent event) {
            if (!(event.getEntity() instanceof ServerPlayer player)) return;
            if (event.getSmelting().has(DataComponents.FOOD)) {
                PlayerTempData data = TemperatureData.get(player);
                data.freshCookTicks = 1200; // 60s window to enjoy Fresh Hot Meal!
            }
        }

        @SubscribeEvent
        public static void onLivingDamage(LivingDamageEvent.Post event) {
            if (!TemperatureConfig.COMMON.enableAdrenaline.get()) return;
            DamageSource src = event.getSource();
            // Exclude thermal & non-combat environmental damage
            if (src.is(HYPOTHERMIA_DAMAGE) || src.is(HYPERTHERMIA_DAMAGE)
                    || src.is(DamageTypeTags.IS_FALL) || src.is(DamageTypeTags.IS_DROWNING)
                    || src.is(DamageTypeTags.IS_FIRE) || src.is(DamageTypeTags.IS_FREEZING)
                    || src.is(DamageTypes.STARVE)) {
                return;
            }
            if (!(src.getEntity() instanceof LivingEntity) && !(src.getDirectEntity() instanceof Projectile)) {
                return;
            }
            if (event.getEntity() instanceof ServerPlayer victim && !victim.isCreative() && !victim.isSpectator()) {
                TemperatureData.get(victim).adrenalineTicks = 200;
            }
            Entity attacker = src.getEntity();
            if (attacker instanceof ServerPlayer atk && !atk.isCreative() && !atk.isSpectator()) {
                TemperatureData.get(atk).adrenalineTicks = 200;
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
            } else {
                data.clearSpatialRuntime();
            }
            TemperatureRoomScanner.clearExtra(player.getUUID());
            TemperaturePhysics.markNeedsAmbientReseed(player.getUUID());
            TemperatureData.syncToClient(player, data);
        }

        @SubscribeEvent
        public static void onDimensionChange(PlayerEvent.PlayerChangedDimensionEvent event) {
            if (!(event.getEntity() instanceof ServerPlayer player)) return;
            PlayerTempData data = TemperatureData.get(player);
            data.clearSpatialRuntime();
            TemperatureRoomScanner.clearExtra(player.getUUID());
            TemperaturePhysics.markNeedsAmbientReseed(player.getUUID());
            data.coldEscalationTicks = 0;
            data.heatEscalationTicks = 0;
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
                boolean warmBedroom = (data.shelterKind == ShelterKind.INDOORS || data.shelterKind == ShelterKind.LARGE_HALL)
                        && data.cachedHasLitHeatSource;
                boolean outdoorsCold = data.shelterKind == ShelterKind.OPEN && data.dbgPerceivedAmbient < 6.0;
                double recoverFrac = warmBedroom ? 0.42 : (outdoorsCold ? 0.12 : 0.28);
                data.bodyTemp += (TemperatureState.NEUTRAL_C - data.bodyTemp) * recoverFrac;
                data.wetness *= warmBedroom ? 0.15 : 0.30;
                data.outdoorAmbientSeeded = false;
                TemperaturePhysics.markNeedsAmbientReseed(player.getUUID());
                data.prevDayTime = -1L;
                data.lastBfsPos = null;

                BlockPos sleepPos = data.lastSleepPos != null ? data.lastSleepPos : player.blockPosition();
                data.lastSleepPos = null;
                String bedPath = "";
                if (player.serverLevel().isLoaded(sleepPos)) {
                    bedPath = BuiltInRegistries.BLOCK.getKey(player.serverLevel().getBlockState(sleepPos).getBlock())
                            .getPath().toLowerCase(Locale.ROOT);
                }
                boolean isSleepingBag = bedPath.contains("sleeping_bag");
                boolean isHammock = bedPath.contains("hammock");

                if (TemperatureConfig.COMMON.enableFunGimmicks.get()) {
                    if (isHammock) {
                        data.residualCoolthTicks = Math.max(data.residualCoolthTicks, 300);
                        data.setScenarioMoment("hammock_wake", 90);
                        whisper(player, data, "hammock_wake", 0xA8E4D8, 600, false, false);
                    } else if (isSleepingBag || data.shelterKind == ShelterKind.INDOORS
                            || data.shelterKind == ShelterKind.LARGE_HALL || data.shelterKind == ShelterKind.CAVE) {
                        data.bedWarmthTicks = data.cachedHasLitHeatSource ? 700 : 500;
                        data.setScenarioMoment(isSleepingBag ? "sleeping_bag_wake" : "bed_warmth", 90);
                        whisper(player, data, isSleepingBag ? "sleeping_bag_wake" : "bed_warmth", 0xF2D492, 600, false, false);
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
            PlayerTempData data = TemperatureData.get(player);

            String bPath = BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath().toLowerCase(Locale.ROOT);
            if (state.is(BlockTags.BEDS) || bPath.contains("sleeping_bag") || bPath.contains("hammock")) {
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
                        data.wetness = Math.max(data.wetness, 0.75);
                        data.postSwimTicks = 240;
                        boolean teammateSave = thrower != null && thrower != player && data.bodyTemp >= 38.4;
                        if (data.bodyTemp > 38.0) {
                            data.bodyTemp = Math.max(37.4, data.bodyTemp - 0.45);
                            data.setComfort(2, 420);
                            if (teammateSave) {
                                data.secondWindTicks = Math.max(data.secondWindTicks, 160);
                                data.setScenarioMoment("cool_save", 80);
                            } else {
                                data.setScenarioMoment("water_splash", 70);
                            }
                        }
                        whisper(player, data, teammateSave ? "cool_save" : "water_splash_cool", 0x6AD4F5, 600, false, false);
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
                    if (data.bodyTemp >= 37.0) {
                        data.bodyTemp = Math.max(36.7, data.bodyTemp - 0.35);
                        data.setScenarioMoment("wind_gust_cool", 65);
                        whisper(player, data, "wind_gust_cool", 0xA8ECFF, 700, false, false);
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
                boolean teammateSave = thrower != null && thrower != hitPlayer && data.bodyTemp >= 38.4;
                if (data.bodyTemp >= 37.3) {
                    data.bodyTemp = Math.max(36.8, data.bodyTemp - 0.28);
                    data.wetness = Math.min(1.0, data.wetness + 0.12);
                    if (teammateSave) {
                        data.secondWindTicks = Math.max(data.secondWindTicks, 160);
                        data.setScenarioMoment("cool_save", 80);
                    } else {
                        data.setScenarioMoment("snowball_splash", 70);
                    }
                    if (TemperatureConfig.COMMON.enableParticles.get()) {
                        level.sendParticles(ParticleTypes.SNOWFLAKE, hitPlayer.getX(), hitPlayer.getY() + 1.1, hitPlayer.getZ(), 5, 0.25, 0.25, 0.25, 0.02);
                    }
                    whisper(hitPlayer, data, teammateSave ? "cool_save" : "snowball_friend", 0x9BE0FF, 500, false, false);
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

        private static String buildFixHint(PlayerTempData d) {
            if ((d.causeFlags & CF_WET_CHILL) != 0) return "Fix: Dry off by fire, sun, or indoors.";
            if ((d.causeFlags & CF_AQUIFER) != 0 || (d.causeFlags & CF_DEEP_DIVE) != 0) return "Fix: Surface, wear diving suit, or find magma vents.";
            if ((d.causeFlags & CF_SUN_ARMOR) != 0) return "Fix: Step into shade/water or remove metal armor.";
            if (d.indoorHeatBuildup > 0.72) return "Fix: Open a door, trapdoor, window, or copper grate.";
            if ((d.causeFlags & CF_WIND_CHILL) != 0) return "Fix: Duck behind a windward wall or crouch.";
            if (d.bodyTemp < 35.6) return "Fix: Campfire, shelter, off-hand lantern, or hot meal.";
            if (d.bodyTemp >= 38.4) return "Fix: Shade, water, cool drink, or Soul Fire.";
            return "Comfortable.";
        }

        private static String formatComfortChecklist(PlayerTempData d) {
            int mask = d.cachedComfortMask;
            String[] names = {"Hearth", "Bed", "SoftFloor", "Books", "Greenery", "Table", "WarmLight", "Decor/Music", "Chimney/Vent", "Companion", "Spa"};
            StringBuilder has = new StringBuilder();
            StringBuilder miss = new StringBuilder();
            for (int i = 0; i < names.length; i++) {
                if ((mask & (1 << i)) != 0) has.append("+").append(names[i]).append(" ");
                else miss.append("-").append(names[i]).append(" ");
            }
            double presetScale = TemperatureConfig.COMMON.balancePreset.get().comfortScale;
            int earnedSec = d.cachedComfortScore > 0
                    ? (int) Math.round((180 + d.cachedComfortScore * 54 + (d.cachedStormHearth ? 120 : 0)) * presetScale) : 0;
            return String.format(Locale.US,
                    "[Comfort %d/11 | %s | Vol:%d]\nActive: %s\nMissing: %s\nCharge: %ds/%ds | Earns: %dm%02ds Rested | Active Rested: %dm%02ds",
                    d.cachedComfortScore, d.shelterKind.name(), d.cachedRoomVolume,
                    has.isEmpty() ? "None" : has.toString().trim(),
                    miss.isEmpty() ? "MAX!" : miss.toString().trim(),
                    d.comfortChargeTicks / 20, d.comfortChargeTarget / 20,
                    earnedSec / 60, earnedSec % 60,
                    d.restedTicks / 1200, (d.restedTicks / 20) % 60);
        }

        private static String formatDebug(PlayerTempData d) {
            return String.format(Locale.US,
                    "[Folio's Temp P9 | %s | Hooks: %s]\n"
                            + "Body: %.2fC / %.1fF -> %.2fC (%+.3fC/s) | Felt: %.1fC | %s [%s] Esc:%d\n"
                            + "Biome: %.1f | Season: %+.1f | Front: %+.1f | Sun: %+.1f | Alt: %+.1f | CaveGeo: %+.1f (Z:%d Sky:%d) | Hollow: %+.1f\n"
                            + "Water: %db %s %.1fC Vent:%.2f | Wind: %.1fkm/h Dir:%d (WC %+.1f) | RH:%.0f%% (HI %+.1f) Break:%.0f%% Shade:%s\n"
                            + "Room Vol:%d W:%.1f Insul:%.2f Lag:%+.1f Stuffy:%.0f%%(%+.1f) Leak:%.0f%%(%+.1f) Sauna:%s Comf:%d/11\n"
                            + "Rad: M%+.1f D%+.1f S%+.1f L%+.1f C-%+.1f Soul-%+.1f | Fan:%+.1f | Floor:%+.1f | Wet:%.0f%%(%+.1f)\n"
                            + "Act:%+.1f Armor:%+.1f Albedo:%+.1f Ench:%+.1f Acclim:%.2f(%+.1f) Pets:%+.1f Mobs:%+.1f | Rest:%ds Adr:%ds ResW:%ds ResC:%ds Cook:%ds Grace:%ds",
                    TemperatureConfig.COMMON.balancePreset.get().name(),
                    TemperatureCompat.getActiveHooksSummary(),
                    d.bodyTemp, TemperatureState.toFahrenheit(d.bodyTemp), d.targetTemp, d.ratePerSec,
                    d.dbgPerceivedAmbient, d.scenarioKey, d.shelterKind.name(), d.escalationStage,
                    d.dbgBiome, d.dbgSeason, d.dbgWeatherFront, d.dbgSolar, d.dbgAltitude,
                    d.dbgUnderground, d.cachedUndergroundZone, d.cachedSkyLight, d.dbgFrostHollow,
                    d.waterDepth, d.aquiferWater ? "AQUIFER" : "OPEN", d.dbgWaterTemp, d.hydroVentProx,
                    d.dbgWindKmh, d.cachedWindDirIdx, d.dbgWindChillDelta, d.dbgHumidityPct, d.dbgHeatIndexDelta,
                    d.cachedWindbreakFactor * 100.0, (d.cachedHasShade || d.cachedSunShadow) ? "Y" : "N",
                    d.cachedRoomVolume, d.roomTotalWatts, d.cachedInsulationFactor, d.roomThermalLag,
                    d.indoorHeatBuildup * 100.0, d.dbgStuffyHeat, d.cachedOpeningLeak * 100.0, d.dbgLeakPull,
                    d.cachedSauna ? "Y" : "N", d.cachedComfortScore,
                    d.dbgRadiantMild, d.dbgRadiantDomestic, d.dbgRadiantStrong, d.dbgRadiantLava,
                    d.dbgRadiantCold, d.dbgSoulCool, d.dbgFanEffect, d.dbgFloorEffect,
                    d.wetness * 100.0, d.dbgWetnessEffect,
                    d.dbgActivity, d.dbgArmorEffect, d.dbgDyedAlbedo, d.dbgEnchantEffect,
                    d.acclimation, d.dbgAcclimEffect, d.dbgAnimalWarmth, d.dbgMobEffect,
                    d.restedTicks / 20, d.adrenalineTicks / 20, d.residualWarmthTicks / 20,
                    d.residualCoolthTicks / 20, d.freshCookTicks / 20, Math.max(0, d.graceTicks) / 20);
        }

        @SubscribeEvent
        public static void onRegisterCommands(RegisterCommandsEvent event) {
            event.getDispatcher().register(Commands.literal("temperature")
                    .then(Commands.literal("get").executes(ctx -> {
                        ServerPlayer player = ctx.getSource().getPlayerOrException();
                        PlayerTempData data = TemperatureData.get(player);
                        TemperatureState state = TemperatureState.fromCelsius(data.bodyTemp);
                        ctx.getSource().sendSuccess(() -> Component.literal(String.format(Locale.US,
                                "Body: %.1f\u00B0C / %.1f\u00B0F (%s) | Target: %.1f\u00B0C | Wet: %.0f%% | %s",
                                data.bodyTemp, TemperatureState.toFahrenheit(data.bodyTemp),
                                Component.translatable(state.getTranslationKey()).getString(),
                                data.targetTemp, data.wetness * 100.0,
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
                                new Factor("Torches", d.dbgRadiantMild),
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
                                new Factor("Pets/Barn", d.dbgAnimalWarmth),
                                new Factor("Mobs", d.dbgMobEffect),
                                new Factor("Albedo", d.dbgDyedAlbedo),
                                new Factor("Hazard", d.dbgHazardOffset),
                                new Factor("FireRescue", TemperaturePhysics.getRescueDelta(player.getUUID()))
                        );
                        ctx.getSource().sendSuccess(() -> Component.literal(String.format(Locale.US,
                                "[Folio's Temp] Felt: %.1f\u00B0C -> Target: %.1f\u00B0C [%s%s]\n+ Warming: %s\n- Cooling: %s\n%s",
                                d.dbgPerceivedAmbient, d.targetTemp, d.shelterKind.name(),
                                d.waterDepth > 0 ? (" Depth:" + d.waterDepth) : "",
                                formatTopFactors(factors, true), formatTopFactors(factors, false),
                                buildFixHint(d))), false);
                        return 1;
                    }))
                    .then(Commands.literal("comfort").executes(ctx -> {
                        ServerPlayer player = ctx.getSource().getPlayerOrException();
                        ctx.getSource().sendSuccess(() -> Component.literal(formatComfortChecklist(TemperatureData.get(player))), false);
                        return 1;
                    }))
                    .then(Commands.literal("status").executes(ctx -> {
                        ServerPlayer player = ctx.getSource().getPlayerOrException();
                        PlayerTempData data = TemperatureData.get(player);
                        TemperatureState state = TemperatureState.fromCelsius(data.bodyTemp);
                        String acclimLabel = data.acclimation <= -0.25 ? String.format(Locale.US, "Cold-Hardy (%.0f%%)", -data.acclimation * 100.0)
                                : (data.acclimation >= 0.25 ? String.format(Locale.US, "Heat-Hardy (%.0f%%)", data.acclimation * 100.0) : "Temperate");
                        StringBuilder buffs = new StringBuilder();
                        if (data.restedTicks > 0) buffs.append("Rested(").append(data.restedTicks / 1200).append("m) ");
                        if (data.adrenalineTicks > 0) buffs.append("Adrenaline ");
                        if (data.secondWindTicks > 0) buffs.append("SecondWind ");
                        if (data.cachedSauna) buffs.append("Sauna ");
                        if (data.cachedStormHearth) buffs.append("StormHearth ");
                        if (data.cachedHomeHearth) buffs.append("HomeHearth ");
                        if (data.cachedChimneyFlue) buffs.append("Chimney ");
                        if (data.cachedHuddleActive) buffs.append("Huddle ");
                        if (data.cachedInHotSpring) buffs.append("HotSpring ");
                        if (data.comfortType == 1 && data.comfortTicks > 0) buffs.append("Hearth ");
                        if (data.comfortType == 2 && data.comfortTicks > 0) buffs.append("Refreshed ");
                        if (data.comfortStreakActive) buffs.append("Thriving ");
                        if (data.bedWarmthTicks > 0) buffs.append("BedWarm ");
                        if (data.mealTicks > 0) buffs.append(data.hotMealFresh ? "HotMeal " : "Meal ");
                        if (data.residualWarmthTicks > 0) buffs.append("ResWarm ");
                        if (data.residualCoolthTicks > 0) buffs.append("ResCool ");
                        if (data.freshAirTicks > 0) buffs.append("FreshAir ");
                        if (data.shockTicks > 0) buffs.append(data.shockSign < 0 ? "ColdShock " : "HeatShock ");
                        if (data.afterdropTicks > 0) buffs.append("Afterdrop ");
                        if (data.alcoholTicks > 0) buffs.append("Tipsy ");
                        if (data.indoorHeatBuildup > 0.72) buffs.append("Stuffy ");
                        if (data.foodBuffKind > 0 && data.foodBuffTicks > 0) buffs.append("FoodBuff ");
                        String active = buffs.isEmpty() ? "None" : buffs.toString().trim();
                        ctx.getSource().sendSuccess(() -> Component.literal(String.format(Locale.US,
                                "[Folio's Temp] %.1f\u00B0C (%s) -> %.1f\u00B0C | %s [%s Vol:%d %.1fW Depth:%d CaveZ:%d]\nAcclimation: %s | ArmorCold: +%.1f\u00B0C | Diving: %.0f%% | NetherWard: -%.1f\u00B0C | Esc: %d\nActive: %s",
                                data.bodyTemp,
                                Component.translatable(state.getTranslationKey()).getString(),
                                data.targetTemp,
                                Component.translatable("foliostemperature.scenario." + data.scenarioKey).getString(),
                                data.shelterKind.name(), data.cachedRoomVolume, data.roomTotalWatts,
                                data.waterDepth, data.cachedUndergroundZone,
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
                                data.coldEscalationTicks = 0;
                                data.heatEscalationTicks = 0;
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
                                        String.format(Locale.US, "Set body temperature to %.1f\u00B0C", val)), true);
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
                        ctx.getSource().sendSuccess(() -> Component.literal("Reset body temperature, modifiers & adaptation to neutral."), true);
                        return 1;
                    })));
        }
    }
}
