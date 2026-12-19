package com.foliostemperature;

import com.foliostemperature.FoliosTemperature.TemperatureConfig;
import com.foliostemperature.FoliosTemperature.TemperatureData;
import com.foliostemperature.FoliosTemperature.TemperatureState;
import net.minecraft.client.DeltaTracker;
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
import net.neoforged.neoforge.client.event.RegisterGuiLayersEvent;
import net.neoforged.neoforge.client.gui.ConfigurationScreen;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.neoforged.neoforge.client.gui.VanillaGuiLayers;
import net.neoforged.neoforge.common.NeoForge;

import java.util.Locale;

/**
 * Temperature HUD, design "1+4":
 * one connected 22px-tall frame next to Hotbar slot 9 =
 * [ player head + bottom gradient strip | 5 vertical segments ] + unshadowed text.
 */
@EventBusSubscriber(modid = FoliosTemperature.MODID, value = Dist.CLIENT, bus = EventBusSubscriber.Bus.MOD)
public final class TemperatureHud {
    private static final int FRAME_W = 27;
    private static final int FRAME_H = 22;

    private static double displayTemp = TemperatureState.NEUTRAL_C;
    private static double displayZoomCenter = 0.5;
    private static long lastFrameNanos = 0L;
    private static TemperatureState lastShownState = TemperatureState.BALANCED;
    private static long stageBannerUntilNanos = 0L;

    private static long lastSeenWhisperSeq = 0L;
    private static String activeWhisperKey = "";
    private static int activeWhisperColorRgb = 0xD2DCE8;
    private static long activeWhisperStartNanos = 0L;
    private static boolean activeWhisperPriority = false;

    public static void registerClientHooks(ModContainer container) {
        container.registerExtensionPoint(IConfigScreenFactory.class, ConfigurationScreen::new);
        NeoForge.EVENT_BUS.addListener((ClientPlayerNetworkEvent.LoggingOut e) -> resetClientState());
        NeoForge.EVENT_BUS.addListener((ClientPlayerNetworkEvent.LoggingIn e) -> resetClientState());
    }

    private static void resetClientState() {
        TemperatureData.ClientCache.reset();
        displayTemp = TemperatureState.NEUTRAL_C;
        displayZoomCenter = 0.5;
        lastFrameNanos = 0L;
        lastShownState = TemperatureState.BALANCED;
        stageBannerUntilNanos = 0L;
        lastSeenWhisperSeq = 0L;
        activeWhisperKey = "";
        activeWhisperColorRgb = 0xD2DCE8;
        activeWhisperStartNanos = 0L;
        activeWhisperPriority = false;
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
        if (TemperatureData.ClientCache.received && !TemperatureData.ClientCache.serverModEnabled) return;
        if (mc.player.isCreative() || mc.player.isSpectator()) return;

        long now = System.nanoTime();
        double dt = lastFrameNanos == 0L ? 0.016 : Mth.clamp((now - lastFrameNanos) / 1_000_000_000.0, 0.001, 0.1);
        lastFrameNanos = now;

        // ---- Incoming whisper packets ----
        long seq = TemperatureData.ClientCache.whisperSeq;
        if (seq != lastSeenWhisperSeq) {
            lastSeenWhisperSeq = seq;
            String incoming = TemperatureData.ClientCache.whisperKey;
            if (incoming != null && !incoming.isEmpty()) {
                activeWhisperKey = incoming;
                activeWhisperColorRgb = TemperatureData.ClientCache.whisperColorRgb;
                activeWhisperPriority = TemperatureData.ClientCache.whisperPriority;
                activeWhisperStartNanos = now;
            }
        }

        // ---- Server-lag-immune interpolation with NaN guards ----
        double targetServerTemp = TemperatureData.ClientCache.serverBodyTemp;
        if (!Double.isFinite(targetServerTemp)) targetServerTemp = TemperatureState.NEUTRAL_C;
        if (!Double.isFinite(displayTemp)) displayTemp = TemperatureState.NEUTRAL_C;

        if (TemperatureData.ClientCache.received && TemperatureData.ClientCache.lastUpdateNanos > 0L) {
            double ageSec = Mth.clamp((now - TemperatureData.ClientCache.lastUpdateNanos) / 1_000_000_000.0, 0.0, 1.0);
            double rate = Double.isFinite(TemperatureData.ClientCache.ratePerSec) ? TemperatureData.ClientCache.ratePerSec : 0.0;
            double goal = Double.isFinite(TemperatureData.ClientCache.serverTargetTemp)
                    ? TemperatureData.ClientCache.serverTargetTemp
                    : targetServerTemp;
            double predicted = targetServerTemp + rate * ageSec;
            targetServerTemp = rate >= 0.0
                    ? Math.min(predicted, Math.max(targetServerTemp, goal))
                    : Math.max(predicted, Math.min(targetServerTemp, goal));
        }

        displayTemp += (targetServerTemp - displayTemp) * (1.0 - Math.exp(-8.5 * dt));
        displayTemp = Mth.clamp(displayTemp, TemperatureState.MIN_DISPLAY_C - 2.0, TemperatureState.MAX_DISPLAY_C + 2.0);
        double cursorNorm = TemperatureState.toNormalized(displayTemp);

        // ---- Zoomed window (~2.2C) used by the bottom gradient strip ----
        double distFromCenter = Math.abs(cursorNorm - 0.5) * 2.0;
        double halfSpan = Mth.lerp(distFromCenter, 0.090, 0.072);

        double deadzone = halfSpan * 0.56;
        double goalCenter = displayZoomCenter;
        if (cursorNorm > displayZoomCenter + deadzone) goalCenter = cursorNorm - deadzone;
        else if (cursorNorm < displayZoomCenter - deadzone) goalCenter = cursorNorm + deadzone;
        goalCenter = Mth.clamp(goalCenter, halfSpan, 1.0 - halfSpan);
        displayZoomCenter += (goalCenter - displayZoomCenter) * (1.0 - Math.exp(-5.0 * dt));
        displayZoomCenter = Mth.clamp(displayZoomCenter, halfSpan, 1.0 - halfSpan);

        double winMin = displayZoomCenter - halfSpan;
        double winMax = displayZoomCenter + halfSpan;
        double winSpan = Math.max(0.0001, winMax - winMin);

        TemperatureState state = TemperatureState.fromCelsius(displayTemp);
        if (state != lastShownState) {
            lastShownState = state;
            stageBannerUntilNanos = now + 3_500_000_000L;
        }
        boolean bannerActive = now < stageBannerUntilNanos;

        double alphaFactor = 1.0;
        double dangerPulse = 0.0;
        if (state.isDangerPulse()) {
            dangerPulse = 0.5 + 0.5 * Math.sin(now / 150_000_000.0);
            alphaFactor = 0.86 + 0.14 * dangerPulse;
        } else if (TemperatureConfig.CLIENT.fadeWhenBalanced.get()
                && state == TemperatureState.BALANCED
                && Math.abs(TemperatureData.ClientCache.ratePerSec) < 0.015) {
            alphaFactor = 0.62;
        }

        // ---- Layout: frame is exactly Hotbar height (22px), flush to the bottom edge ----
        int sw = gfx.guiWidth();
        int sh = gfx.guiHeight();
        int xOff = TemperatureConfig.CLIENT.hudXOffset.get();
        int yOff = TemperatureConfig.CLIENT.hudYOffset.get();
        int x0 = (sw / 2) + 91 + 6 + xOff;
        int y0 = sh - FRAME_H + yOff;

        int stateRgb = state.getColorRgb();
        int outlineRgb = state.isDangerPulse()
                ? TemperatureState.lerpRgb(0x0B0E14, stateRgb, 0.58 * dangerPulse)
                : 0x0B0E14;
        int outlineArgb = argb(242, alphaFactor, outlineRgb);

        // 1. Connected frame (rounded corners) + dark background
        drawFrame(gfx, x0, y0, FRAME_W, FRAME_H, outlineArgb, argb(200, alphaFactor, 0x10151D));

        // 2. Player head (16x16) with shiver + frost/heat glaze
        int shake = 0;
        if (displayTemp < 33.5 && ((now / 90_000_000L) % 2 == 0)) {
            shake = ((now / 180_000_000L) % 2 == 0) ? 1 : -1;
        }
        int hx = x0 + 3 + shake;
        int hy = y0 + 2;
        gfx.setColor(1.0f, 1.0f, 1.0f, (float) alphaFactor);
        PlayerFaceRenderer.draw(gfx, mc.player.getSkin(), hx, hy, 16);
        gfx.setColor(1.0f, 1.0f, 1.0f, 1.0f);

        double glaze = 30.0 + 22.0 * dangerPulse;
        gfx.fill(hx, hy, hx + 16, hy + 16, argb((int) glaze, alphaFactor, stateRgb));
        int rim = argb(120, alphaFactor, TemperatureState.lerpRgb(stateRgb, 0xFFFFFF, 0.25));
        gfx.fill(hx, hy, hx + 16, hy + 1, rim);
        gfx.fill(hx, hy + 15, hx + 16, hy + 16, rim);
        gfx.fill(hx, hy + 1, hx + 1, hy + 15, rim);
        gfx.fill(hx + 15, hy + 1, hx + 16, hy + 15, rim);

        // 3. Gradient strip under the head (zoomed window) + live cursor + target tick
        int bx = x0 + 3;
        int by = y0 + 19;
        gfx.fill(bx - 1, by, bx + 17, by + 2, argb(220, alphaFactor, 0x0A0C10));
        for (int px = 0; px < 16; px++) {
            double f = px / 15.0;
            int rgb = TemperatureState.sampleMasterGradient(Mth.lerp(f, winMin, winMax));
            gfx.fill(bx + px, by, bx + px + 1, by + 2, argb(240, alphaFactor, rgb));
        }
        double cursorFrac = Mth.clamp((cursorNorm - winMin) / winSpan, 0.0, 1.0);
        int tickX = bx + (int) Math.round(cursorFrac * 15.0);

        if (TemperatureConfig.CLIENT.showTargetPip.get()) {
            double serverTarget = Double.isFinite(TemperatureData.ClientCache.serverTargetTemp)
                    ? TemperatureData.ClientCache.serverTargetTemp
                    : displayTemp;
            double pipFrac = Mth.clamp((TemperatureState.toNormalized(serverTarget) - winMin) / winSpan, 0.0, 1.0);
            int pipX = bx + (int) Math.round(pipFrac * 15.0);
            if (Math.abs(pipX - tickX) >= 2) {
                gfx.fill(pipX, by, pipX + 1, by + 2, argb(170, alphaFactor, 0xFFFFFF));
            }
        }
        gfx.fill(tickX, y0 + 18, tickX + 1, y0 + 21, argb(255, alphaFactor, 0xF2F7FF));

        // 4. Divider + 5 vertical segments (whole-range level)
        gfx.fill(x0 + 21, y0 + 1, x0 + 22, y0 + 21, argb(150, alphaFactor, outlineRgb));
        for (int i = 0; i < 5; i++) {
            double lo = i / 5.0;
            double hi = (i + 1) / 5.0;
            int segTop = y0 + 2 + (4 - i) * 4;
            int segRgb = TemperatureState.sampleMasterGradient((lo + hi) * 0.5);
            gfx.fill(x0 + 23, segTop, x0 + 25, segTop + 3,
                    argb(210, alphaFactor, TemperatureState.lerpRgb(0x1C2533, segRgb, 0.22)));
            double fill = Mth.clamp((cursorNorm - lo) / (hi - lo), 0.0, 1.0);
            if (fill > 0.0) {
                int lit = Math.max(1, (int) Math.round(fill * 3.0));
                gfx.fill(x0 + 23, segTop + 3 - lit, x0 + 25, segTop + 3, argb(250, alphaFactor, segRgb));
                if (fill < 1.0) {
                    // brighter top row on the segment currently being filled
                    gfx.fill(x0 + 23, segTop + 3 - lit, x0 + 25, segTop + 4 - lit,
                            argb(255, alphaFactor, TemperatureState.lerpRgb(segRgb, 0xFFFFFF, 0.55)));
                }
            }
        }

        // 5. Text to the right of the frame (no shadow)
        renderReadout(gfx, mc.font, x0 + FRAME_W + 4, y0, state, stateRgb, alphaFactor, bannerActive);

        // 6. Compact buff pips above the frame
        if (TemperatureConfig.CLIENT.showBuffBadges.get()) {
            renderPips(gfx, x0, y0 - 7, alphaFactor);
        }

        // 7. Whisper line above everything
        renderWhisper(gfx, mc.font, sw, x0, y0 - 18, now);
    }

    // ==================== TEXT ====================
    private static void renderReadout(GuiGraphics gfx, Font font, int tx, int y0, TemperatureState state,
                                      int stateRgb, double alpha, boolean banner) {
        String temp = String.format(Locale.ROOT, "%.1f\u00B0C", displayTemp);
        int tempRgb = TemperatureState.lerpRgb(stateRgb, 0xFFFFFF, 0.35);
        gfx.drawString(font, temp, tx, y0 + 3, argb(255, alpha, tempRgb), false);

        int labelRgb = banner ? stateRgb : 0xB8C2CC;
        gfx.drawString(font, prettyName(state), tx, y0 + 12, argb(banner ? 255 : 210, alpha, labelRgb), false);
    }

    private static String prettyName(TemperatureState state) {
        String raw = state.name().toLowerCase(Locale.ROOT).replace('_', ' ');
        return raw.isEmpty() ? raw : Character.toUpperCase(raw.charAt(0)) + raw.substring(1);
    }

    private static void renderWhisper(GuiGraphics gfx, Font font, int sw, int x, int y, long now) {
        if (activeWhisperKey.isEmpty()) return;
        double elapsed = (now - activeWhisperStartNanos) / 1_000_000_000.0;
        double dur = activeWhisperPriority ? 6.0 : 4.0;
        if (elapsed >= dur) return;
        double fade = Math.min(Mth.clamp(elapsed / 0.2, 0.0, 1.0), Mth.clamp(dur - elapsed, 0.0, 1.0));
        if (fade <= 0.02) return;
        Component text = Component.translatable(activeWhisperKey);
        int w = font.width(text);
        int wx = Math.min(x, sw - 2 - w);
        gfx.drawString(font, text, wx, y, argb(255, fade, activeWhisperColorRgb), false);
    }

    // ==================== BUFF PIPS (5x5) ====================
    private static void renderPips(GuiGraphics gfx, int startX, int y, double alpha) {
        int x = startX;
        int shown = 0;

        int envId = TemperatureData.ClientCache.envBadgeId;
        if (envId > 0) {
            drawPip(gfx, x, y, envColor(envId), -1.0, alpha);
            x += 6;
            shown++;
        }

        int comfort = TemperatureData.ClientCache.comfortType;
        int comfortTicks = TemperatureData.ClientCache.comfortTicks;
        int comfortMax = Math.max(1, TemperatureData.ClientCache.comfortMaxTicks);
        if (comfort > 0 && comfortTicks > 0) {
            int rgb = comfort == 1 ? 0xF2A84B : comfort == 2 ? 0x4CE8D0 : comfort == 4 ? 0x9BD8FF : 0xE8B568;
            drawPip(gfx, x, y, rgb, comfortTicks / (double) comfortMax, alpha);
            x += 6;
            shown++;
        } else if (TemperatureData.ClientCache.bedWarmthTicks > 0) {
            drawPip(gfx, x, y, 0xE8A29C, TemperatureData.ClientCache.bedWarmthTicks / 500.0, alpha);
            x += 6;
            shown++;
        }

        if (TemperatureData.ClientCache.stuffyLevel > 55) {
            drawPip(gfx, x, y, 0xB8C2CC, (TemperatureData.ClientCache.stuffyLevel - 55) / 45.0, alpha);
            x += 6;
        } else if (TemperatureData.ClientCache.fireResActive && displayTemp >= 37.6) {
            drawPip(gfx, x, y, 0xFF8A2A, -1.0, alpha);
            x += 6;
        } else if (TemperatureData.ClientCache.conduitActive) {
            drawPip(gfx, x, y, 0x5CE0FF, -1.0, alpha);
            x += 6;
        } else if (TemperatureData.ClientCache.foodBuffKind > 0 && TemperatureData.ClientCache.foodBuffTicks > 0) {
            int kind = TemperatureData.ClientCache.foodBuffKind;
            int maxT = Math.max(1, TemperatureData.ClientCache.foodBuffMaxTicks);
            int rgb = (kind == 2 || kind == 5) ? 0x5CE0FF : (kind == 4 ? 0xF05A3E : 0xF0B25A);
            drawPip(gfx, x, y, rgb, TemperatureData.ClientCache.foodBuffTicks / (double) maxT, alpha);
        }
    }

    private static int envColor(int envId) {
        return switch (envId) {
            case 1 -> 0xFF6A1F; // lava
            case 2 -> 0x4C9CFF; // water
            case 3 -> 0xC6D2E0; // wind
            case 4 -> 0x6CD06C; // foliage
            case 5 -> 0x8A8F99; // cave
            case 6 -> 0xE8B568; // shelter
            case 7 -> 0xC83C3C; // nether
            case 8 -> 0xB070E0; // end
            default -> 0xD2DCE8;
        };
    }

    /** 5x5 pip; frac < 0 means "always full", otherwise fills 3 inner rows from the bottom. */
    private static void drawPip(GuiGraphics gfx, int x, int y, int rgb, double frac, double a) {
        gfx.fill(x, y, x + 5, y + 5, argb(235, a, 0x0D0F14));
        gfx.fill(x + 1, y + 1, x + 4, y + 4, argb(200, a, 0x161B24));
        int rows = frac < 0.0 ? 3 : Math.max(1, (int) Math.ceil(Mth.clamp(frac, 0.0, 1.0) * 3.0));
        gfx.fill(x + 1, y + 4 - rows, x + 4, y + 4, argb(250, a, rgb));
    }

    // ==================== HELPERS ====================
    /** Frame with the 4 corner pixels omitted (Minecraft-style rounded look). */
    private static void drawFrame(GuiGraphics gfx, int x, int y, int w, int h, int outlineArgb, int bgArgb) {
        gfx.fill(x + 1, y + 1, x + w - 1, y + h - 1, bgArgb);
        gfx.fill(x + 1, y, x + w - 1, y + 1, outlineArgb);
        gfx.fill(x + 1, y + h - 1, x + w - 1, y + h, outlineArgb);
        gfx.fill(x, y + 1, x + 1, y + h - 1, outlineArgb);
        gfx.fill(x + w - 1, y + 1, x + w, y + h - 1, outlineArgb);
    }

    private static int argb(int alpha255, double factor, int rgb) {
        int a = (int) Math.round(Mth.clamp(alpha255 * factor, 0.0, 255.0));
        return (a << 24) | (rgb & 0xFFFFFF);
    }
}
