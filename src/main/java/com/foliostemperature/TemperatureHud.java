package com.foliostemperature;

import com.foliostemperature.FoliosTemperature.HudAnchor;
import com.foliostemperature.FoliosTemperature.HudMode;
import com.foliostemperature.FoliosTemperature.ItemTempTag;
import com.foliostemperature.FoliosTemperature.TemperatureConfig;
import com.foliostemperature.FoliosTemperature.TemperatureState;
import com.foliostemperature.FoliosTemperature.WhisperMode;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.ChatFormatting;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.PlayerFaceRenderer;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterGuiLayersEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.gui.ConfigurationScreen;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.neoforged.neoforge.client.gui.VanillaGuiLayers;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.player.ItemTooltipEvent;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Clean expressive temperature HUD (18px tall avatar + twin Cold/Hot bars + readout + chips + whispers).
 * Strictly isolated to Dist.CLIENT. Includes pause-safe timers, HUD anchor presets,
 * Celsius/Fahrenheit toggle, Shiver-Stop (<31.2C), and Anhidrosis (>=40.8C).
 */
@EventBusSubscriber(modid = FoliosTemperature.MODID, value = Dist.CLIENT, bus = EventBusSubscriber.Bus.MOD)
public final class TemperatureHud {
    private static final int FACE_SIZE = 16;
    private static final int AVATAR_BOX = 18;
    private static final int GAP_AVATAR_BARS = 3;
    private static final int LINE_OUTER_W = 4;
    private static final int LINE_GAP = 1;
    private static final int BARS_H = 18;
    private static final int BAR_INNER_H = 16;
    private static final int GAP_BARS_TEXT = 5;

    private static final float DESC_SCALE = 0.72f;
    private static final float CHIP_SCALE = 0.68f;
    private static final float WHISPER_SCALE = 0.68f;
    private static final double SIGNIFICANT_RATE = 0.025;
    private static final double URGENT_RATE = 0.20;

    public static final KeyMapping HUD_MODE_KEY = new KeyMapping(
            "foliostemperature.key.cycle_hud",
            InputConstants.Type.KEYSYM,
            InputConstants.UNKNOWN.getValue(),
            "foliostemperature.key.category"
    );

    private static double displayTemp = TemperatureState.NEUTRAL_C;
    private static long lastFrameNanos;
    private static double activeClockSec;
    private static TemperatureState lastShownState = TemperatureState.BALANCED;
    private static double stageBannerUntilSec;

    private static long lastSeenWhisperSeq;
    private static String activeWhisperKey = "";
    private static int activeWhisperColorRgb = 0xDCE4EC;
    private static double activeWhisperStartSec;
    private static boolean activeWhisperPriority;
    private static boolean activeWhisperEasterEgg;

    public static void registerClientHooks(ModContainer container) {
        container.registerExtensionPoint(IConfigScreenFactory.class, ConfigurationScreen::new);
        NeoForge.EVENT_BUS.addListener((ClientPlayerNetworkEvent.LoggingOut e) -> resetClientState());
        NeoForge.EVENT_BUS.addListener((ClientPlayerNetworkEvent.LoggingIn e) -> resetClientState());
        NeoForge.EVENT_BUS.addListener(TemperatureHud::onItemTooltip);
        NeoForge.EVENT_BUS.addListener(TemperatureHud::onClientTick);
    }

    private static void resetClientState() {
        TemperatureData.ClientCache.reset();
        displayTemp = TemperatureState.NEUTRAL_C;
        lastFrameNanos = 0L;
        activeClockSec = 0.0;
        lastShownState = TemperatureState.BALANCED;
        stageBannerUntilSec = 0.0;
        lastSeenWhisperSeq = 0L;
        activeWhisperKey = "";
        activeWhisperColorRgb = 0xDCE4EC;
        activeWhisperStartSec = 0.0;
        activeWhisperPriority = false;
        activeWhisperEasterEgg = false;
    }

    private static void onClientTick(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return;
        while (HUD_MODE_KEY.consumeClick()) {
            HudMode cur = TemperatureConfig.CLIENT.hudMode.get();
            HudMode next = switch (cur) {
                case FULL -> HudMode.MINIMAL;
                case MINIMAL -> HudMode.HIDDEN;
                case HIDDEN -> HudMode.FULL;
            };
            TemperatureConfig.CLIENT.hudMode.set(next);
            TemperatureConfig.CLIENT_SPEC.save();
            mc.player.displayClientMessage(
                    Component.translatable("foliostemperature.hud_mode." + next.name().toLowerCase(Locale.ROOT)), true);
        }
    }

    private static void onItemTooltip(ItemTooltipEvent event) {
        if (!TemperatureConfig.CLIENT.enableItemTooltips.get()) return;
        if (TemperatureData.ClientCache.received && !TemperatureData.ClientCache.serverModEnabled) return;
        ItemTempTag tag = FoliosTemperature.classifyItemTag(event.getItemStack());
        if (tag == ItemTempTag.NONE) return;

        Component line = switch (tag) {
            case WARMING -> Component.translatable("foliostemperature.tooltip.warming").withStyle(ChatFormatting.GOLD);
            case COOLING -> Component.translatable("foliostemperature.tooltip.cooling").withStyle(ChatFormatting.AQUA);
            case SPICY -> Component.translatable("foliostemperature.tooltip.spicy").withStyle(ChatFormatting.RED);
            case ALCOHOL -> Component.translatable("foliostemperature.tooltip.alcohol").withStyle(ChatFormatting.YELLOW);
            case INSULATED -> Component.translatable("foliostemperature.tooltip.insulated").withStyle(ChatFormatting.GREEN);
            case HEAT_TRAPPING -> Component.translatable("foliostemperature.tooltip.heat_trapping").withStyle(ChatFormatting.GRAY);
            case NETHER_WARD -> Component.translatable("foliostemperature.tooltip.nether_ward").withStyle(ChatFormatting.LIGHT_PURPLE);
            case SUN_SHADE -> Component.translatable("foliostemperature.tooltip.sun_shade").withStyle(ChatFormatting.GREEN);
            case POCKET_WARMER -> Component.translatable("foliostemperature.tooltip.pocket_warmer").withStyle(ChatFormatting.GOLD);
            case COOL_PACK -> Component.translatable("foliostemperature.tooltip.cool_pack").withStyle(ChatFormatting.AQUA);
            case FROST_GEAR -> Component.translatable("foliostemperature.tooltip.frost_gear").withStyle(ChatFormatting.AQUA);
            case HEAT_GEAR -> Component.translatable("foliostemperature.tooltip.heat_gear").withStyle(ChatFormatting.GOLD);
            default -> null;
        };
        if (line != null) event.getToolTip().add(line);
    }

    @SubscribeEvent
    public static void onRegisterKeyMappings(RegisterKeyMappingsEvent event) {
        event.register(HUD_MODE_KEY);
    }

    @SubscribeEvent
    public static void onRegisterGuiLayers(RegisterGuiLayersEvent event) {
        event.registerAbove(
                VanillaGuiLayers.HOTBAR,
                ResourceLocation.fromNamespaceAndPath(FoliosTemperature.MODID, "temperature_bar"),
                TemperatureHud::render
        );
    }

    private static void render(GuiGraphics gfx, DeltaTracker deltaTracker) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.options.hideGui) return;
        if (!TemperatureConfig.CLIENT.hudEnabled.get()) return;
        HudMode mode = TemperatureConfig.CLIENT.hudMode.get();
        if (mode == HudMode.HIDDEN) return;
        if (TemperatureData.ClientCache.received && !TemperatureData.ClientCache.serverModEnabled) return;
        if (mc.player.isCreative() || mc.player.isSpectator()) return;

        // Pause-safe elapsed clock: freezes whispers/banners/easing while singleplayer is paused
        long now = System.nanoTime();
        boolean paused = mc.isPaused();
        double dt = 0.0;
        if (!paused && lastFrameNanos != 0L) {
            dt = Mth.clamp((now - lastFrameNanos) / 1_000_000_000.0, 0.001, 0.1);
        }
        lastFrameNanos = now;
        activeClockSec += dt;

        long seq = TemperatureData.ClientCache.whisperSeq;
        if (seq != lastSeenWhisperSeq) {
            lastSeenWhisperSeq = seq;
            String incoming = TemperatureData.ClientCache.whisperKey;
            if (incoming != null && !incoming.isEmpty()) {
                activeWhisperKey = incoming;
                activeWhisperColorRgb = TemperatureData.ClientCache.whisperColorRgb;
                activeWhisperPriority = TemperatureData.ClientCache.whisperPriority;
                activeWhisperEasterEgg = TemperatureData.ClientCache.whisperEasterEgg;
                activeWhisperStartSec = activeClockSec;
            }
        }

        double targetServerTemp = TemperatureData.ClientCache.serverBodyTemp;
        if (!Double.isFinite(targetServerTemp)) targetServerTemp = TemperatureState.NEUTRAL_C;
        if (!Double.isFinite(displayTemp)) displayTemp = TemperatureState.NEUTRAL_C;

        double rate = Double.isFinite(TemperatureData.ClientCache.ratePerSec) ? TemperatureData.ClientCache.ratePerSec : 0.0;
        double serverGoal = Double.isFinite(TemperatureData.ClientCache.serverTargetTemp)
                ? TemperatureData.ClientCache.serverTargetTemp : targetServerTemp;

        if (!paused && TemperatureData.ClientCache.received && TemperatureData.ClientCache.lastUpdateNanos > 0L) {
            double ageSec = Mth.clamp((now - TemperatureData.ClientCache.lastUpdateNanos) / 1_000_000_000.0, 0.0, 1.0);
            double predicted = targetServerTemp + rate * ageSec;
            targetServerTemp = rate >= 0.0
                    ? Math.min(predicted, Math.max(targetServerTemp, serverGoal))
                    : Math.max(predicted, Math.min(targetServerTemp, serverGoal));
        }

        if (Math.abs(targetServerTemp - displayTemp) > 2.0) {
            displayTemp = targetServerTemp;
            lastShownState = TemperatureState.fromCelsius(displayTemp);
            stageBannerUntilSec = 0.0;
        } else if (dt > 0.0) {
            displayTemp += (targetServerTemp - displayTemp) * (1.0 - Math.exp(-8.5 * dt));
        }
        displayTemp = Mth.clamp(displayTemp, TemperatureState.MIN_DISPLAY_C - 2.0, TemperatureState.MAX_DISPLAY_C + 2.0);

        TemperatureState state = TemperatureState.fromCelsius(displayTemp);
        if (state != lastShownState) {
            lastShownState = state;
            stageBannerUntilSec = activeClockSec + 3.2;
        }
        boolean bannerActive = activeClockSec < stageBannerUntilSec;

        boolean extremeBlink = TemperatureConfig.CLIENT.enableExtremeHudBlink.get() && state.isDangerPulse();
        boolean blinkOn = extremeBlink && ((((long) (activeClockSec / 0.26)) % 2) == 0);

        double alphaFactor = 1.0;
        double dangerPulse = 0.0;
        if (state.isDangerPulse() || TemperatureData.ClientCache.shockTicks > 0) {
            dangerPulse = 0.5 + 0.5 * Math.sin(activeClockSec / 0.15);
            alphaFactor = blinkOn ? 1.0 : (0.76 + 0.24 * dangerPulse);
        } else if (TemperatureConfig.CLIENT.fadeWhenBalanced.get()
                && state == TemperatureState.BALANCED
                && Math.abs(rate) < 0.015) {
            alphaFactor = 0.84;
        }

        int sw = gfx.guiWidth();
        int sh = gfx.guiHeight();
        int xOff = TemperatureConfig.CLIENT.hudXOffset.get();
        int yOff = TemperatureConfig.CLIENT.hudYOffset.get();
        HudAnchor anchor = TemperatureConfig.CLIENT.hudAnchor.get();

        int avatarX;
        int baseY;
        boolean topAnchored = (anchor == HudAnchor.TOP_LEFT || anchor == HudAnchor.TOP_RIGHT);
        switch (anchor) {
            case HOTBAR_LEFT -> { avatarX = (sw / 2) - 91 - 96 + xOff; baseY = sh - BARS_H - 2 + yOff; }
            case TOP_LEFT -> { avatarX = 6 + xOff; baseY = 6 + yOff; }
            case TOP_RIGHT -> { avatarX = sw - 96 + xOff; baseY = 6 + yOff; }
            case BOTTOM_LEFT -> { avatarX = 6 + xOff; baseY = sh - BARS_H - 4 + yOff; }
            case BOTTOM_RIGHT -> { avatarX = sw - 96 + xOff; baseY = sh - BARS_H - 4 + yOff; }
            default -> { avatarX = (sw / 2) + 91 + 6 + xOff; baseY = sh - BARS_H - 2 + yOff; }
        }
        int barsX = avatarX + AVATAR_BOX + GAP_AVATAR_BARS;
        int textX = barsX + (LINE_OUTER_W * 2 + LINE_GAP) + GAP_BARS_TEXT;

        int stateRgb = state.getColorRgb();
        boolean isExtreme = state.isDangerPulse()
                || state.ordinal() <= TemperatureState.FREEZING.ordinal()
                || state.ordinal() >= TemperatureState.HEAT_EXHAUSTION.ordinal();
        String scenarioKey = TemperatureData.ClientCache.scenarioKey == null ? "" : TemperatureData.ClientCache.scenarioKey;
        boolean burningNow = mc.player.isOnFire() || TemperatureData.ClientCache.burningNow;

        renderAvatar(gfx, mc, avatarX, baseY, state, stateRgb, dangerPulse, blinkOn, alphaFactor, burningNow);
        renderTwinBars(gfx, barsX, baseY, serverGoal, state, dangerPulse, blinkOn, alphaFactor);
        renderReadout(gfx, mc.font, textX, baseY, state, stateRgb, rate, blinkOn, extremeBlink, alphaFactor,
                bannerActive, isExtreme, mode == HudMode.FULL, scenarioKey);

        int chipY = topAnchored ? baseY + BARS_H + 3 : baseY - 9;
        int chipRows = 0;
        if (mode == HudMode.FULL && TemperatureConfig.CLIENT.showBuffBadges.get()) {
            chipRows = renderStatusChips(gfx, mc.font, sw, avatarX, chipY, state, serverGoal, rate, alphaFactor);
        }

        if (mode == HudMode.FULL) {
            int whisperY = topAnchored
                    ? (chipRows > 0 ? baseY + BARS_H + 12 : baseY + BARS_H + 3)
                    : (chipRows > 0 ? baseY - 18 : baseY - 9);
            renderWhisper(gfx, mc.font, sw, avatarX, whisperY);
        }
    }

    // ==================== 1. EXPRESSIVE AVATAR (SHIVER-STOP & ANHIDROSIS) ====================
    private static void renderAvatar(GuiGraphics gfx, Minecraft mc, int ax, int ay,
                                     TemperatureState state, int stateRgb, double dangerPulse,
                                     boolean blinkOn, double alpha, boolean burningNow) {
        boolean expr = TemperatureConfig.CLIENT.enableAvatarExpressions.get();
        // Clinically accurate Shiver-Stop: active shaking ONLY in 31.2..35.0C, STILL below 31.2C!
        int shake = 0;
        if (expr && state.isActivelyShivering() && ((((long) (activeClockSec / 0.085)) % 2) == 0)) {
            shake = ((((long) (activeClockSec / 0.170)) % 2) == 0) ? 1 : -1;
        }
        int x = ax + shake;
        int y = ay;

        int rimRgb;
        if (blinkOn) {
            rimRgb = TemperatureState.lerpRgb(stateRgb, 0xFFFFFF, 0.55);
        } else if (burningNow) {
            rimRgb = TemperatureState.lerpRgb(0x6E2010, 0xFF8C2A, 0.55 + 0.45 * Math.sin(activeClockSec / 0.095));
        } else if (TemperatureData.ClientCache.shockTicks > 0) {
            int shockRgb = TemperatureData.ClientCache.shockSign < 0 ? 0x62C8FF : 0xFF7B38;
            rimRgb = TemperatureState.lerpRgb(0x26303E, shockRgb, 0.5 + 0.5 * dangerPulse);
        } else if (state.isDangerPulse()) {
            rimRgb = TemperatureState.lerpRgb(0x26303E, stateRgb, 0.55 + 0.35 * dangerPulse);
        } else if (!state.isComfortable()) {
            rimRgb = TemperatureState.lerpRgb(0x26303E, stateRgb, 0.35);
        } else if (TemperatureData.ClientCache.comfortStreakActive) {
            rimRgb = TemperatureState.lerpRgb(0x26303E, 0x68D88A, 0.35);
        } else {
            rimRgb = 0x26303E;
        }

        int rimCol = argb(blinkOn ? 255 : (state.isComfortable() && TemperatureData.ClientCache.shockTicks == 0 ? 155 : 210), alpha, rimRgb);
        gfx.fill(x + 1, y, x + AVATAR_BOX - 1, y + 1, rimCol);
        gfx.fill(x + 1, y + AVATAR_BOX - 1, x + AVATAR_BOX - 1, y + AVATAR_BOX, rimCol);
        gfx.fill(x, y + 1, x + 1, y + AVATAR_BOX - 1, rimCol);
        gfx.fill(x + AVATAR_BOX - 1, y + 1, x + AVATAR_BOX, y + AVATAR_BOX - 1, rimCol);

        if (blinkOn) {
            int halo = argb(200, 1.0, stateRgb);
            gfx.fill(x + 1, y - 1, x + AVATAR_BOX - 1, y, halo);
            gfx.fill(x + 1, y + AVATAR_BOX, x + AVATAR_BOX - 1, y + AVATAR_BOX + 1, halo);
            gfx.fill(x - 1, y + 1, x, y + AVATAR_BOX - 1, halo);
            gfx.fill(x + AVATAR_BOX, y + 1, x + AVATAR_BOX + 1, y + AVATAR_BOX - 1, halo);
        }

        int fx = x + 1;
        int fy = y + 1;
        gfx.setColor(1.0f, 1.0f, 1.0f, (float) alpha);
        PlayerFaceRenderer.draw(gfx, mc.player.getSkin(), fx, fy, FACE_SIZE);
        gfx.setColor(1.0f, 1.0f, 1.0f, 1.0f);

        if (!expr) return;

        // Skin wash: pale blue in severe cold; dry bright red in classic anhidrotic Heatstroke!
        if (burningNow) {
            int heatWash = (int) (30 + 22 * Math.sin(activeClockSec / 0.090));
            gfx.fill(fx, fy, fx + FACE_SIZE, fy + FACE_SIZE, argb(heatWash, alpha, 0xFF5A18));
        } else if (state.isAnhidrotic()) {
            int dryRed = (int) (36 + 22 * dangerPulse);
            gfx.fill(fx, fy, fx + FACE_SIZE, fy + FACE_SIZE, argb(dryRed, alpha, 0xE62E2E));
        } else if (displayTemp < 35.0) {
            double coldFrac = Mth.clamp((35.0 - displayTemp) / 5.5, 0.0, 1.0);
            gfx.fill(fx, fy, fx + FACE_SIZE, fy + FACE_SIZE, argb((int) (18 + 32 * coldFrac), alpha, 0x4DA8FF));
        } else if (displayTemp >= 38.4) {
            double hotFrac = Mth.clamp((displayTemp - 38.4) / 2.6, 0.0, 1.0);
            gfx.fill(fx, fy, fx + FACE_SIZE, fy + FACE_SIZE, argb((int) (16 + 26 * hotFrac + 10 * dangerPulse), alpha, 0xFF4B2B));
        }

        if (displayTemp >= 38.0 && !state.isAnhidrotic() && !burningNow) {
            int blushA = (int) Mth.clamp((displayTemp - 38.0) * 35.0, 35.0, 110.0);
            gfx.fill(fx + 2, fy + 10, fx + 4, fy + 11, argb(blushA, alpha, 0xFF6B6B));
            gfx.fill(fx + 12, fy + 10, fx + 14, fy + 11, argb(blushA, alpha, 0xFF6B6B));
        }

        if (displayTemp < 36.0) {
            double frost = Mth.clamp((36.0 - displayTemp) / 5.0, 0.0, 1.0);
            int frostCol = argb((int) (115 + 120 * frost), alpha, 0xDCF5FF);
            int frostDim = argb((int) (75 + 90 * frost), alpha, 0x8AD4FF);
            gfx.fill(fx, fy, fx + 1, fy + 1, frostCol);
            gfx.fill(fx + 15, fy, fx + 16, fy + 1, frostCol);
            gfx.fill(fx, fy + 15, fx + 1, fy + 16, frostCol);
            gfx.fill(fx + 15, fy + 15, fx + 16, fy + 16, frostCol);
            if (frost > 0.30) {
                gfx.fill(fx + 1, fy, fx + 2, fy + 1, frostDim);
                gfx.fill(fx, fy + 1, fx + 1, fy + 2, frostDim);
                gfx.fill(fx + 14, fy, fx + 15, fy + 1, frostDim);
                gfx.fill(fx + 15, fy + 1, fx + 16, fy + 2, frostDim);
                gfx.fill(fx, fy + 14, fx + 1, fy + 15, frostDim);
                gfx.fill(fx + 1, fy + 15, fx + 2, fy + 16, frostDim);
                gfx.fill(fx + 14, fy + 15, fx + 15, fy + 16, frostDim);
                gfx.fill(fx + 15, fy + 14, fx + 16, fy + 15, frostDim);
            }
            if (displayTemp < 32.8) {
                gfx.fill(fx + 6, fy + 12, fx + 10, fy + 13, argb((int) (80 + 70 * frost), alpha, 0x9AD8FF));
            }
        }

        if (displayTemp < 34.8 && state.isActivelyShivering()) {
            int phase = (int) (((long) (activeClockSec / 0.360)) % 6);
            if (phase < 4) {
                int px = fx + 10 + phase;
                int py = fy + 12 - (phase / 2);
                int pAlpha = 210 - phase * 45;
                gfx.fill(px, py, px + 2, py + 1, argb(pAlpha, alpha, 0xEDF8FF));
                if (phase == 1 || phase == 2) {
                    gfx.fill(px, py - 1, px + 1, py, argb(pAlpha - 40, alpha, 0xD2EEFF));
                }
            }
        }

        // Sweat drops (STOPS in classic dry anhidrotic Heatstroke >= 40.8C!)
        double sweatStart = TemperatureData.ClientCache.acclimation > 0.35 ? 38.85 : 39.2;
        if (displayTemp >= sweatStart && !state.isAnhidrotic()) {
            int step = (int) (((long) (activeClockSec / (displayTemp >= 40.2 ? 0.210 : 0.310))) % 6);
            int dy = Math.min(step, 4);
            int dropAlpha = step >= 5 ? 90 : 235;
            int sx = fx + 13;
            int sy = fy + 2 + dy;
            gfx.fill(sx, sy, sx + 2, sy + 2, argb(dropAlpha, alpha, 0x52B8FF));
            gfx.fill(sx, sy + 2, sx + 1, sy + 3, argb(dropAlpha, alpha, 0x3A98F0));
            gfx.fill(sx, sy, sx + 1, sy + 1, argb(dropAlpha, alpha, 0xDCF5FF));
        }

        if (burningNow) {
            int f1 = (int) (((long) (activeClockSec / 0.120)) % 3);
            int f2 = (int) ((((long) (activeClockSec / 0.100)) + 1) % 3);
            drawMiniFlame(gfx, fx + 1, fy + 13 - f1, alpha);
            drawMiniFlame(gfx, fx + 12, fy + 13 - f2, alpha);
        } else if (state.isAnhidrotic()) {
            int rise = (int) (((long) (activeClockSec / 0.240)) % 5);
            gfx.fill(fx + 3 + (rise % 2), fy + 2 - Math.min(rise, 2), fx + 4 + (rise % 2), fy + 3 - Math.min(rise, 2),
                    argb(215 - rise * 35, alpha, 0xFFB84D));
        }

        if (TemperatureData.ClientCache.inHotSpring
                || (TemperatureData.ClientCache.wetness > 0.25 && (burningNow || displayTemp >= 39.2))) {
            int st = (int) (((long) (activeClockSec / 0.280)) % 5);
            int sa = 185 - st * 32;
            if (sa > 30) {
                gfx.fill(fx + 4 + (st % 2), fy - Math.min(st, 2), fx + 6 + (st % 2), fy + 1 - Math.min(st, 2),
                        argb(sa, alpha, 0xEEF6FF));
            }
        }

        if (TemperatureData.ClientCache.inRain) {
            int rp = (int) (((long) (activeClockSec / 0.180)) % 4);
            gfx.fill(fx + 2 + rp * 4, fy, fx + 3 + rp * 4, fy + 2, argb(200, alpha, 0x76C4FF));
        } else if (TemperatureData.ClientCache.inSnow) {
            int sp = (int) (((long) (activeClockSec / 0.420)) % 4);
            gfx.fill(fx + 2 + sp * 3, fy, fx + 3 + sp * 3, fy + 1, argb(225, alpha, 0xF4FAFF));
            gfx.fill(fx + 13 - sp * 3, fy + 1, fx + 14 - sp * 3, fy + 2, argb(190, alpha, 0xDCEEFF));
        }

        if (TemperatureData.ClientCache.wetness > 0.25 && displayTemp < 39.0 && !TemperatureData.ClientCache.inHotSpring) {
            int wb = (int) (((long) (activeClockSec / 0.420)) % 2);
            gfx.fill(fx + 2, fy + 14 + wb, fx + 3, fy + 15 + wb, argb(205, alpha, 0x62C2FF));
            gfx.fill(fx + 12, fy + 15 - wb, fx + 13, fy + 16 - wb, argb(205, alpha, 0x48A6F5));
        }

        int comfort = TemperatureData.ClientCache.comfortType;
        if (!burningNow && !state.isDangerPulse()) {
            if (TemperatureData.ClientCache.homeHearth) {
                int pulse = (int) (145 + 85 * (0.5 + 0.5 * Math.sin(activeClockSec / 0.360)));
                gfx.fill(fx + 1, fy + 1, fx + 2, fy + 2, argb(pulse, alpha, 0xFFC85E));
            } else if (comfort > 0 && TemperatureData.ClientCache.comfortTicks > 0) {
                int pulse = (int) (130 + 90 * (0.5 + 0.5 * Math.sin(activeClockSec / 0.380)));
                int spRgb = (comfort == 2) ? 0x6EF2DF : (comfort == 4 ? 0xB8E6FF : 0xFFD478);
                gfx.fill(fx + 1, fy + 1, fx + 2, fy + 2, argb(pulse, alpha, spRgb));
            } else if (TemperatureData.ClientCache.bedWarmthTicks > 0 || TemperatureData.ClientCache.comfortStreakActive) {
                int pulse = (int) (110 + 80 * (0.5 + 0.5 * Math.sin(activeClockSec / 0.520)));
                int spRgb = TemperatureData.ClientCache.bedWarmthTicks > 0 ? 0xF5C29E : 0x7CE89A;
                gfx.fill(fx + 1, fy + 1, fx + 2, fy + 2, argb(pulse, alpha, spRgb));
            }
        }
    }

    private static void drawMiniFlame(GuiGraphics gfx, int x, int y, double alpha) {
        gfx.fill(x + 1, y, x + 2, y + 1, argb(235, alpha, 0xFF7020));
        gfx.fill(x, y + 1, x + 3, y + 3, argb(245, alpha, 0xFF9428));
        gfx.fill(x + 1, y + 2, x + 2, y + 3, argb(255, alpha, 0xFFE866));
    }

    // ==================== 2. TWIN THIN COLD / HOT BARS ====================
    private static void renderTwinBars(GuiGraphics gfx, int bx, int by, double serverGoal,
                                       TemperatureState state, double dangerPulse, boolean blinkOn, double alpha) {
        int coldX = bx;
        int hotX = bx + LINE_OUTER_W + LINE_GAP;

        double coldFrac = Mth.clamp((TemperatureState.NEUTRAL_C - displayTemp)
                / (TemperatureState.NEUTRAL_C - TemperatureState.MIN_DISPLAY_C), 0.0, 1.0);
        double hotFrac = Mth.clamp((displayTemp - TemperatureState.NEUTRAL_C)
                / (TemperatureState.MAX_DISPLAY_C - TemperatureState.NEUTRAL_C), 0.0, 1.0);

        boolean isBalanced = state == TemperatureState.BALANCED;
        boolean coldDanger = state.isDangerPulse() && displayTemp < TemperatureState.NEUTRAL_C;
        boolean hotDanger = state.isDangerPulse() && displayTemp > TemperatureState.NEUTRAL_C;

        int coldBorder = argb((coldDanger && blinkOn) ? 255 : (coldDanger ? 215 : 155), alpha,
                coldDanger ? (blinkOn ? 0xFFFFFF : TemperatureState.lerpRgb(0x1B2B3C, 0x8EDBFF, 0.55 * dangerPulse)) : 0x1A2633);
        int hotBorder = argb((hotDanger && blinkOn) ? 255 : (hotDanger ? 215 : 155), alpha,
                hotDanger ? (blinkOn ? 0xFFFFFF : TemperatureState.lerpRgb(0x36201B, 0xFF5A42, 0.55 * dangerPulse)) : 0x2E1E1B);

        drawThinSlot(gfx, coldX, by, LINE_OUTER_W, BARS_H, coldBorder, argb(170, alpha, 0x101A26));
        drawThinSlot(gfx, hotX, by, LINE_OUTER_W, BARS_H, hotBorder, argb(170, alpha, 0x1E1311));

        if (displayTemp < 36.85) {
            int lit = Math.max(1, (int) Math.round(coldFrac * BAR_INNER_H));
            for (int r = 0; r < lit; r++) {
                double f = r / (double) Math.max(1, BAR_INNER_H - 1);
                int colRgb = sampleColdGradient(f);
                int py = by + BARS_H - 2 - r;
                if (r == lit - 1 || (coldDanger && blinkOn)) colRgb = TemperatureState.lerpRgb(colRgb, 0xFFFFFF, 0.45);
                gfx.fill(coldX + 1, py, coldX + 3, py + 1, argb(250, alpha, colRgb));
            }
        } else if (isBalanced) {
            gfx.fill(coldX + 1, by + BARS_H - 3, coldX + 3, by + BARS_H - 1, argb(225, alpha, 0x3AD46B));
        }

        if (displayTemp > 37.15) {
            int lit = Math.max(1, (int) Math.round(hotFrac * BAR_INNER_H));
            for (int r = 0; r < lit; r++) {
                double f = r / (double) Math.max(1, BAR_INNER_H - 1);
                int colRgb = sampleHotGradient(f);
                int py = by + BARS_H - 2 - r;
                if (r == lit - 1 || (hotDanger && blinkOn)) colRgb = TemperatureState.lerpRgb(colRgb, 0xFFFFFF, 0.42);
                gfx.fill(hotX + 1, py, hotX + 3, py + 1, argb(250, alpha, colRgb));
            }
        } else if (isBalanced) {
            gfx.fill(hotX + 1, by + BARS_H - 3, hotX + 3, by + BARS_H - 1, argb(225, alpha, 0x3AD46B));
        }

        if (TemperatureConfig.CLIENT.showTargetPip.get() && Math.abs(serverGoal - displayTemp) >= 0.4) {
            if (serverGoal < 36.6) {
                double gf = Mth.clamp((TemperatureState.NEUTRAL_C - serverGoal)
                        / (TemperatureState.NEUTRAL_C - TemperatureState.MIN_DISPLAY_C), 0.0, 1.0);
                int gy = by + BARS_H - 2 - Math.round((float) (gf * (BAR_INNER_H - 1)));
                gfx.fill(coldX + 1, gy, coldX + 3, gy + 1, argb(200, alpha, 0xFFFFFF));
            } else if (serverGoal > 37.4) {
                double gf = Mth.clamp((serverGoal - TemperatureState.NEUTRAL_C)
                        / (TemperatureState.MAX_DISPLAY_C - TemperatureState.NEUTRAL_C), 0.0, 1.0);
                int gy = by + BARS_H - 2 - Math.round((float) (gf * (BAR_INNER_H - 1)));
                gfx.fill(hotX + 1, gy, hotX + 3, gy + 1, argb(200, alpha, 0xFFFFFF));
            }
        }
    }

    private static int sampleColdGradient(double f) {
        if (f < 0.4) return TemperatureState.lerpRgb(0x22C8A8, 0x2B92FF, f / 0.4);
        if (f < 0.8) return TemperatureState.lerpRgb(0x2B92FF, 0x7ED4FF, (f - 0.4) / 0.4);
        return TemperatureState.lerpRgb(0x7ED4FF, 0xEBFBFF, (f - 0.8) / 0.2);
    }

    private static int sampleHotGradient(double f) {
        if (f < 0.35) return TemperatureState.lerpRgb(0xC6DC38, 0xF5C22E, f / 0.35);
        if (f < 0.72) return TemperatureState.lerpRgb(0xF5C22E, 0xFF7A1F, (f - 0.35) / 0.37);
        return TemperatureState.lerpRgb(0xFF7A1F, 0xEB2828, (f - 0.72) / 0.28);
    }

    private static void drawThinSlot(GuiGraphics gfx, int x, int y, int w, int h, int borderCol, int bgCol) {
        gfx.fill(x + 1, y + 1, x + w - 1, y + h - 1, bgCol);
        gfx.fill(x + 1, y, x + w - 1, y + 1, borderCol);
        gfx.fill(x + 1, y + h - 1, x + w - 1, y + h, borderCol);
        gfx.fill(x, y + 1, x + 1, y + h - 1, borderCol);
        gfx.fill(x + w - 1, y + 1, x + w, y + h - 1, borderCol);
    }

    // ==================== 3. TEMP READOUT (°C / °F) + ARROWS + TRANSLATABLE SCENARIO ====================
    private static void renderReadout(GuiGraphics gfx, Font font, int tx, int baseY, TemperatureState state,
                                      int stateRgb, double rate, boolean blinkOn, boolean extremeBlink,
                                      double alpha, boolean banner, boolean isExtreme, boolean showSubLabel,
                                      String scenarioKey) {
        int nextY = showSubLabel ? baseY + 1 : baseY + 5;

        if (TemperatureConfig.CLIENT.showCelsius.get()) {
            boolean useF = TemperatureConfig.CLIENT.showFahrenheit.get();
            String temp = useF
                    ? String.format(Locale.ROOT, "%.1f\u00B0F", TemperatureState.toFahrenheit(displayTemp))
                    : String.format(Locale.ROOT, "%.1f\u00B0C", displayTemp);
            int tempRgb = blinkOn
                    ? TemperatureState.lerpRgb(stateRgb, 0xFFFFFF, 0.75)
                    : (state.isComfortable()
                    ? 0xFFFFFF
                    : TemperatureState.lerpRgb(0xFFFFFF, stateRgb, isExtreme ? 0.50 : 0.28));
            drawSoftText(gfx, font, temp, tx, nextY, tempRgb, alpha);

            int afterX = tx + font.width(temp) + 3;
            if (TemperatureConfig.CLIENT.showTrendArrow.get() && Math.abs(rate) >= SIGNIFICANT_RATE) {
                boolean rising = rate > 0.0;
                boolean urgent = Math.abs(rate) >= URGENT_RATE;
                int arrowRgb = rising ? (urgent ? 0xFF7836 : 0xFFB062) : (urgent ? 0x5CC8FF : 0x82DAFF);
                drawArrow(gfx, afterX, nextY + 1, rising, urgent, arrowRgb, alpha);
                afterX += 7;
            }
            if (extremeBlink && blinkOn) {
                drawMask(gfx, afterX + 1, nextY + 2, ICON_WARN, argb(120, 1.0, 0x05080D));
                drawMask(gfx, afterX, nextY + 1, ICON_WARN, argb(255, 1.0, stateRgb));
            }
            nextY = baseY + 11;
        }

        if (!showSubLabel) return;

        boolean showStage = isExtreme || banner || TemperatureConfig.CLIENT.alwaysShowStageName.get();
        boolean hasScenario = TemperatureConfig.CLIENT.showScenarioTag.get() && !scenarioKey.isEmpty();

        Component label;
        int labelRgb;
        if (showStage || !hasScenario) {
            label = Component.translatable(state.getHudTranslationKey());
            labelRgb = blinkOn ? 0xFFFFFF
                    : ((isExtreme || banner) ? TemperatureState.lerpRgb(stateRgb, 0xFFFFFF, 0.28) : 0xCED6DE);
        } else {
            label = Component.translatable("foliostemperature.scenario." + scenarioKey);
            labelRgb = 0xCED6DE;
        }

        gfx.pose().pushPose();
        gfx.pose().translate(tx, nextY, 0.0f);
        gfx.pose().scale(DESC_SCALE, DESC_SCALE, 1.0f);
        drawSoftText(gfx, font, label, 0, 0, labelRgb, alpha);
        gfx.pose().popPose();
    }

    private static void drawArrow(GuiGraphics gfx, int x, int y, boolean up, boolean urgent, int rgb, double alpha) {
        String[] mask = up
                ? (urgent ? ICON_UP_DOUBLE : ICON_UP_ARROW)
                : (urgent ? ICON_DOWN_DOUBLE : ICON_DOWN_ARROW);
        drawMask(gfx, x + 1, y + 1, mask, argb(120, alpha, 0x05080D));
        drawMask(gfx, x, y, mask, argb(245, alpha, rgb));
    }

    // ==================== 4. SMART PRIORITY STATUS CHIPS (+N OVERFLOW) ====================
    private record StatusChip(int priority, String[] icon, int iconRgb, int accentRgb, String text) {}

    private static String tr(String key) {
        return Component.translatable("foliostemperature.chip." + key).getString();
    }

    private static int renderStatusChips(GuiGraphics gfx, Font font, int sw, int startX, int y,
                                         TemperatureState state, double serverGoal, double rate, double alpha) {
        List<StatusChip> chips = new ArrayList<>(8);
        boolean exact = TemperatureConfig.CLIENT.enableExactDrainMetrics.get();
        boolean activelyCooling = serverGoal <= 37.8 && rate < -0.02;
        boolean suppressColdDrain = TemperatureData.ClientCache.warmingSuppressesDrain;
        int comfort = TemperatureData.ClientCache.comfortType;
        boolean dangerous = TemperatureData.ClientCache.burningNow || state.isAnhidrotic()
                || state == TemperatureState.CRITICAL_HYPOTHERMIA || state == TemperatureState.SEVERE_HYPOTHERMIA;
        boolean cozyHearth = (comfort == 3 || comfort == 4) && TemperatureData.ClientCache.comfortTicks > 0 && !dangerous;
        double acclim = TemperatureData.ClientCache.acclimation;
        double sweatStart = acclim > 0.35 ? 38.85 : 39.2;

        // Priority 0: Lethal / Shock
        if (TemperatureData.ClientCache.periodicDamageEnabled
                && (state == TemperatureState.CRITICAL_HYPOTHERMIA
                || (state == TemperatureState.CRITICAL_HYPERTHERMIA && !TemperatureData.ClientCache.fireResActive))) {
            chips.add(new StatusChip(0, ICON_HEART, 0xFF4C5E, 0xFFB0B8, tr("hurt")));
        }
        if (TemperatureData.ClientCache.shockTicks > 0) {
            int col = TemperatureData.ClientCache.shockSign < 0 ? 0x62C8FF : 0xFF8C42;
            chips.add(new StatusChip(0, ICON_SHOCK, col, 0xFFE8C8, tr("shock")));
        }

        // Priority 1: Severe penalties / Stuffy room warning
        if (displayTemp < 32.8 || displayTemp >= 40.8) {
            chips.add(new StatusChip(1, ICON_BROKEN_HEART, 0xF05868, 0xFFC2CA, exact ? "-50%" : tr("low_heal")));
        }
        if (TemperatureData.ClientCache.stuffyLevel > 55) {
            chips.add(new StatusChip(1, ICON_SMOKE, 0xC0CCD8, 0xE2E8F0,
                    TemperatureData.ClientCache.stuffyLevel > 72 ? tr("vent") : tr("stuffy")));
        }

        // Priority 2: Active drains & debuffs (NO contradictory drain while warming by fire!)
        if (state.isColdStress() && !suppressColdDrain && !cozyHearth) {
            double cdFactor = Mth.clamp(TemperatureData.ClientCache.coldDrainFactor, 0.70, 1.0);
            int sec = state.ordinal() <= TemperatureState.SEVERE_HYPOTHERMIA.ordinal()
                    ? (int) Math.round(14.3 / cdFactor)
                    : (int) Math.round(20.0 / cdFactor);
            chips.add(new StatusChip(2, ICON_DRUMSTICK, 0xC97A4A, 0xF5D8B8, exact ? ("-1/" + sec + "s") : tr("hunger")));
        } else if (displayTemp >= sweatStart && !activelyCooling && !state.isAnhidrotic()) {
            String drain = !exact ? tr("hunger")
                    : (state.ordinal() >= TemperatureState.HEAT_EXHAUSTION.ordinal() ? "-1/25s" : "-1/33s");
            chips.add(new StatusChip(2, ICON_DRUMSTICK, 0xC97A4A, 0xF5D8B8, drain));
            if (TemperatureData.ClientCache.thirstLoaded) {
                chips.add(new StatusChip(2, ICON_DROPLET, 0x5CC8FF, 0xCCF0FF, tr("thirst")));
            }
        }
        if (state.ordinal() <= TemperatureState.HYPOTHERMIA.ordinal()) {
            chips.add(new StatusChip(2, ICON_BOOT, 0x7BC4FF, 0xD4ECFF, tr("slow")));
            if (state.ordinal() <= TemperatureState.SEVERE_HYPOTHERMIA.ordinal() && !suppressColdDrain) {
                chips.add(new StatusChip(2, ICON_PICKAXE, 0x9BB8D8, 0xD8E6F5, tr("fatigue")));
            }
        } else if (state.ordinal() >= TemperatureState.HEAT_EXHAUSTION.ordinal()) {
            chips.add(new StatusChip(2, ICON_SWORD, 0xFFA25A, 0xFFE2BE, tr("weak")));
        }

        // Priority 3: Positive states & comfort (NEVER show +1HP/4s while burning/critical/shivering!)
        if (TemperatureData.ClientCache.inHotSpring) {
            chips.add(new StatusChip(3, ICON_HEART, 0xF5BE74, 0xFFE8C8, tr("hot_spring")));
        }
        if (TemperatureData.ClientCache.huddleActive) {
            chips.add(new StatusChip(3, ICON_STAR, 0xFFA85C, 0xFFE2BC, tr("huddle")));
        }
        if (TemperatureData.ClientCache.freshAirTicks > 0 && TemperatureData.ClientCache.stuffyLevel <= 55) {
            chips.add(new StatusChip(3, ICON_WIND, 0x86ECE2, 0xD4FFF9, tr("fresh_air")));
        }
        if (TemperatureData.ClientCache.alcoholTicks > 0) {
            chips.add(new StatusChip(3, ICON_MUG, 0xE89EFF, 0xF5DCFF, tr("tipsy")));
        }
        if (TemperatureData.ClientCache.fireResActive && displayTemp >= 37.6) {
            chips.add(new StatusChip(3, ICON_SHIELD, 0xFF9436, 0xFFD8A8, tr("ward")));
        } else if (TemperatureData.ClientCache.conduitActive) {
            chips.add(new StatusChip(3, ICON_SHIELD, 0x5CE0FF, 0xCCF8FF, tr("calm")));
        }
        if (!dangerous && !state.isColdStress() && TemperatureData.ClientCache.stuffyLevel <= 72) {
            if (TemperatureData.ClientCache.homeHearth) {
                chips.add(new StatusChip(3, ICON_HEART, 0xFFC25E, 0xFFE8B8, tr("home")));
            } else if ((comfort == 1 || cozyHearth) && TemperatureData.ClientCache.comfortTicks > 0) {
                chips.add(new StatusChip(3, ICON_HEART, 0xFF8A5C, 0xFFD8B8, exact ? "+1HP/4s" : tr("regen")));
            } else if (comfort == 2 && TemperatureData.ClientCache.comfortTicks > 0) {
                chips.add(new StatusChip(3, ICON_SHIELD, 0x52E8D0, 0xC8FFF6, tr("fresh")));
            } else if (TemperatureData.ClientCache.comfortStreakActive) {
                chips.add(new StatusChip(3, ICON_STAR, 0x7EE89E, 0xDCFFE4, tr("thriving")));
            } else if (TemperatureData.ClientCache.bedWarmthTicks > 0) {
                chips.add(new StatusChip(3, ICON_BED, 0xF0B0A8, 0xFFE2DC, tr("rested")));
            }
        }

        // Priority 4: Gear, Acclimation, Wetness, Food & Meal
        int armorStatus = TemperatureData.ClientCache.armorStatus;
        if (armorStatus == 1) chips.add(new StatusChip(4, ICON_TUNIC, 0xC99862, 0xF5E0C2, tr("insulated")));
        else if (armorStatus == 2) chips.add(new StatusChip(4, ICON_TUNIC, 0xFF8E48, 0xFFD8B8, tr("hot_gear")));
        else if (armorStatus == 3) chips.add(new StatusChip(4, ICON_TUNIC, 0xB88CE8, 0xE6D8FF, tr("nether_ward")));
        else if (armorStatus == 4) chips.add(new StatusChip(4, ICON_SNOW, 0x7ED8FF, 0xD8F4FF, tr("frost_gear")));
        else if (armorStatus == 5) chips.add(new StatusChip(4, ICON_TUNIC, 0xF0B85A, 0xFFECC8, tr("heat_gear")));
        else if (armorStatus == 6) chips.add(new StatusChip(4, ICON_SHIELD, 0x92E2A0, 0xDCFFE4, tr("sun_shade")));
        else if (armorStatus == 7) chips.add(new StatusChip(4, ICON_DROPLET, 0x8CA2B8, 0xD4E2EE, tr("soggy")));

        if (Math.abs(acclim) >= 0.45) {
            boolean cold = acclim < 0;
            chips.add(new StatusChip(4, cold ? ICON_SNOW : ICON_STAR,
                    cold ? 0x8CE0FF : 0xFFC25C, cold ? 0xDAF4FF : 0xFFECC8,
                    tr(cold ? "cold_hardy" : "heat_hardy")));
        }

        if (TemperatureConfig.CLIENT.enableWetnessChip.get()) {
            int wetPct = (int) Math.round(Mth.clamp(TemperatureData.ClientCache.wetness, 0.0, 1.0) * 100.0);
            if (wetPct >= 15 && !TemperatureData.ClientCache.inSwim) {
                chips.add(new StatusChip(4, ICON_DROPLET, 0x52B4FF, 0xCCE8FF, wetPct + "%"));
            }
        }
        int foodKind = TemperatureData.ClientCache.foodBuffKind;
        if (foodKind > 0 && TemperatureData.ClientCache.foodBuffTicks > 0) {
            String fKey = switch (foodKind) {
                case 1 -> "hot";
                case 2, 5 -> "cool";
                case 4 -> "spicy";
                default -> "meal";
            };
            String[] fIcon = foodKind == 4 ? ICON_FLAME_SPICY : (foodKind == 2 || foodKind == 5 ? ICON_SNOW : ICON_BOWL);
            int fCol = (foodKind == 2 || foodKind == 5) ? 0x5CE0FF : (foodKind == 4 ? 0xF06842 : 0xF0B85A);
            chips.add(new StatusChip(4, fIcon, fCol, 0xF5E6CC, tr(fKey)));
        } else if (TemperatureData.ClientCache.mealTicks > 0) {
            chips.add(new StatusChip(4, ICON_BOWL, 0xE8C48C, 0xF5E6CC, tr("meal")));
        }

        if (chips.isEmpty()) return 0;

        chips.sort(Comparator.comparingInt(StatusChip::priority));
        int shown = Math.min(3, chips.size());
        int overflow = chips.size() - shown;
        String overflowText = overflow > 0 ? "+" + overflow : "";

        int totalW = 0;
        for (int i = 0; i < shown; i++) {
            totalW += 9 + Math.round(font.width(chips.get(i).text()) * CHIP_SCALE) + (i < shown - 1 ? 5 : 0);
        }
        if (overflow > 0) totalW += 4 + Math.round(font.width(overflowText) * CHIP_SCALE);

        int x = Math.min(startX, Math.max(2, sw - 4 - totalW));
        for (int i = 0; i < shown; i++) {
            StatusChip chip = chips.get(i);
            int bgCol = argb(115, alpha, 0x0E141D);
            gfx.fill(x + 1, y, x + 6, y + 7, bgCol);
            gfx.fill(x, y + 1, x + 7, y + 6, bgCol);
            drawMask(gfx, x + 1, y + 1, chip.icon(), argb(250, alpha, chip.iconRgb()));

            gfx.pose().pushPose();
            gfx.pose().translate(x + 8.5f, y + 1.0f, 0.0f);
            gfx.pose().scale(CHIP_SCALE, CHIP_SCALE, 1.0f);
            drawSoftText(gfx, font, chip.text(), 0, 0, chip.accentRgb(), alpha);
            gfx.pose().popPose();

            x += 9 + Math.round(font.width(chip.text()) * CHIP_SCALE) + 5;
        }
        if (overflow > 0) {
            gfx.pose().pushPose();
            gfx.pose().translate(x, y + 1.0f, 0.0f);
            gfx.pose().scale(CHIP_SCALE, CHIP_SCALE, 1.0f);
            drawSoftText(gfx, font, overflowText, 0, 0, 0xA8B8C8, alpha);
            gfx.pose().popPose();
        }
        return 1;
    }

    // ==================== 5. WHISPERS (PAUSE-SAFE + PER-CLIENT EASTER EGG TOGGLE) ====================
    private static void renderWhisper(GuiGraphics gfx, Font font, int sw, int x, int y) {
        WhisperMode mode = TemperatureConfig.CLIENT.whisperMode.get();
        if (mode == WhisperMode.OFF) return;
        if (mode == WhisperMode.IMPORTANT_ONLY && !activeWhisperPriority) return;
        if (activeWhisperEasterEgg && !TemperatureConfig.CLIENT.enableEasterEggs.get()) return;
        if (activeWhisperKey.isEmpty()) return;

        double elapsed = activeClockSec - activeWhisperStartSec;
        double dur = activeWhisperPriority ? 6.0 : 4.2;
        if (elapsed >= dur || elapsed < 0.0) return;
        double fade = Math.min(Mth.clamp(elapsed / 0.2, 0.0, 1.0), Mth.clamp(dur - elapsed, 0.0, 1.0));
        if (fade <= 0.02) return;

        Component text = Component.translatable(activeWhisperKey);
        int scaledW = Math.round(font.width(text) * WHISPER_SCALE);
        int wx = (x + scaledW <= sw - 4) ? x : Math.max(2, sw - 4 - scaledW);

        gfx.pose().pushPose();
        gfx.pose().translate(wx, y, 0.0f);
        gfx.pose().scale(WHISPER_SCALE, WHISPER_SCALE, 1.0f);
        drawSoftText(gfx, font, text, 0, 0, activeWhisperColorRgb, fade);
        gfx.pose().popPose();
    }

    // ==================== HELPERS ====================
    private static void drawSoftText(GuiGraphics gfx, Font font, String text, int x, int y, int rgb, double alpha) {
        gfx.drawString(font, text, x + 1, y + 1, argb(120, alpha, 0x05080D), false);
        gfx.drawString(font, text, x, y, argb(255, alpha, rgb), false);
    }

    private static void drawSoftText(GuiGraphics gfx, Font font, Component text, int x, int y, int rgb, double alpha) {
        gfx.drawString(font, text, x + 1, y + 1, argb(120, alpha, 0x05080D), false);
        gfx.drawString(font, text, x, y, argb(255, alpha, rgb), false);
    }

    private static void drawMask(GuiGraphics gfx, int x, int y, String[] shape, int argbCol) {
        for (int row = 0; row < 5; row++) {
            String line = shape[row];
            for (int col = 0; col < 5; col++) {
                if (line.charAt(col) == '#') {
                    gfx.fill(x + col, y + row, x + col + 1, y + row + 1, argbCol);
                }
            }
        }
    }

    private static int argb(int alpha255, double factor, int rgb) {
        int a = (int) Math.round(Mth.clamp(alpha255 * factor, 0.0, 255.0));
        return (a << 24) | (rgb & 0xFFFFFF);
    }

    private static final String[] ICON_WARN = {"..#..", "..#..", "..#..", ".....", "..#.."};
    private static final String[] ICON_UP_ARROW = {"..#..", ".###.", "#.#.#", "..#..", "..#.."};
    private static final String[] ICON_DOWN_ARROW = {"..#..", "..#..", "#.#.#", ".###.", "..#.."};
    private static final String[] ICON_UP_DOUBLE = {"..#..", ".#.#.", "#.#.#", ".#.#.", "#...#"};
    private static final String[] ICON_DOWN_DOUBLE = {"#...#", ".#.#.", "#.#.#", ".#.#.", "..#.."};
    private static final String[] ICON_DRUMSTICK = {".###.", "####.", "###..", "..#..", "...##"};
    private static final String[] ICON_HEART = {".#.#.", "#####", "#####", ".###.", "..#.."};
    private static final String[] ICON_BROKEN_HEART = {".#.#.", "##.##", "#.#.#", ".#.#.", "..#.."};
    private static final String[] ICON_BOOT = {".##..", ".##..", ".##..", ".####", ".####"};
    private static final String[] ICON_PICKAXE = {".####", "..##.", ".#.#.", "#..#.", "#...."};
    private static final String[] ICON_SWORD = {"...##", "..##.", "#.##.", ".##..", "#..#."};
    private static final String[] ICON_DROPLET = {"..#..", ".###.", "#####", "#####", ".###."};
    private static final String[] ICON_SHIELD = {"#####", "#####", "#####", ".###.", "..#.."};
    private static final String[] ICON_SMOKE = {"..##.", ".###.", "##...", ".###.", ".##.."};
    private static final String[] ICON_WIND = {"####.", "....#", ".###.", ".....", "#####"};
    private static final String[] ICON_BOWL = {".#.#.", ".....", "#####", "#####", ".###."};
    private static final String[] ICON_BED = {"#....", "##.##", "#####", "#####", "#...#"};
    private static final String[] ICON_TUNIC = {"#.#.#", "#####", ".###.", ".###.", ".###."};
    private static final String[] ICON_STAR = {"..#..", "..#..", "#####", "..#..", "..#.."};
    private static final String[] ICON_SHOCK = {"..##.", ".##..", "#####", "..##.", ".##.."};
    private static final String[] ICON_FLAME_SPICY = {"..#..", ".##..", ".###.", "#####", ".###."};
    private static final String[] ICON_SNOW = {"..#..", "#.#.#", "#####", "#.#.#", "..#.."};
    private static final String[] ICON_MUG = {"###..", "#.#.#", "#.#.#", "#.#..", "###.."};
}
