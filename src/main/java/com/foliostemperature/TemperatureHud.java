package com.foliostemperature;

import com.foliostemperature.FoliosTemperature.TemperatureConfig;
import com.foliostemperature.FoliosTemperature.TemperatureData;
import com.foliostemperature.FoliosTemperature.TemperatureState;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RegisterGuiLayersEvent;
import net.neoforged.neoforge.client.gui.ConfigurationScreen;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.neoforged.neoforge.client.gui.VanillaGuiLayers;

import java.util.Locale;

@EventBusSubscriber(modid = FoliosTemperature.MODID, value = Dist.CLIENT, bus = EventBusSubscriber.Bus.MOD)
public final class TemperatureHud {
    private static final int BAR_WIDTH = 5;     // inner width in px
    private static final int BAND_PX = 2;       // gradient is drawn in 2px bands (pixel-art look)
    private static final float TEXT_SCALE = 0.75f;

    private static double displayTemp = TemperatureState.NEUTRAL_C;
    private static double displayZoomNorm = 0.5;
    private static long lastFrameNanos = 0L;

    public static void registerConfigScreen(ModContainer container) {
        container.registerExtensionPoint(IConfigScreenFactory.class, ConfigurationScreen::new);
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
        if (!TemperatureConfig.COMMON.enableMod.get() || !TemperatureConfig.CLIENT.hudEnabled.get()) return;
        if (mc.player.isCreative() || mc.player.isSpectator()) return;

        // ---------- smoothing (unchanged logic) ----------
        long now = System.nanoTime();
        double dt = lastFrameNanos == 0L ? 0.016 : Math.min(0.1, (now - lastFrameNanos) / 1_000_000_000.0);
        lastFrameNanos = now;

        double targetServerTemp = TemperatureData.ClientCache.serverBodyTemp;
        if (TemperatureData.ClientCache.received && TemperatureData.ClientCache.lastUpdateNanos > 0L) {
            double ageSec = Math.min(1.0, (now - TemperatureData.ClientCache.lastUpdateNanos) / 1_000_000_000.0);
            double predicted = targetServerTemp + TemperatureData.ClientCache.ratePerSec * ageSec;
            double goal = TemperatureData.ClientCache.serverTargetTemp;
            targetServerTemp = TemperatureData.ClientCache.ratePerSec >= 0
                    ? Math.min(predicted, Math.max(targetServerTemp, goal))
                    : Math.max(predicted, Math.min(targetServerTemp, goal));
        }

        displayTemp += (targetServerTemp - displayTemp) * (1.0 - Math.exp(-7.5 * dt));
        double targetNorm = TemperatureState.toNormalized(displayTemp);
        displayZoomNorm += (targetNorm - displayZoomNorm) * (1.0 - Math.exp(-5.0 * dt));

        TemperatureState state = TemperatureState.fromCelsius(displayTemp);

        double af = 1.0;
        if (state.isDangerPulse()) {
            af = 0.72 + 0.28 * Math.sin(now / 150_000_000.0);
        } else if (TemperatureConfig.CLIENT.fadeWhenBalanced.get()
                && state == TemperatureState.BALANCED
                && Math.abs(TemperatureData.ClientCache.ratePerSec) < 0.015) {
            af = 0.45;
        }
        int mainAlpha = (int) Math.round(255 * af);

        // ---------- layout ----------
        int sw = gfx.guiWidth();
        int sh = gfx.guiHeight();
        int barHeight = TemperatureConfig.CLIENT.barHeight.get();
        int barX = (sw / 2) + 91 + 8 + TemperatureConfig.CLIENT.hudXOffset.get();
        int barBottom = sh - 3 + TemperatureConfig.CLIENT.hudYOffset.get();
        int barTop = barBottom - barHeight;

        // ---------- frame: dark outline + inset bevel (like vanilla slots) ----------
        int outline = state.isDangerPulse()
                ? state.getColorArgb((int) (220 * af))
                : argb(235 * af, 0x0B0B0B);
        gfx.fill(barX - 2, barTop - 2, barX + BAR_WIDTH + 2, barBottom + 2, outline);
        gfx.fill(barX - 1, barTop - 1, barX + BAR_WIDTH + 1, barBottom + 1, argb(255 * af, 0x8B8B8B));
        gfx.fill(barX - 1, barTop - 1, barX + BAR_WIDTH + 1, barTop, argb(255 * af, 0x373737));          // top shadow
        gfx.fill(barX - 1, barTop, barX, barBottom + 1, argb(255 * af, 0x373737));                       // left shadow
        gfx.fill(barX - 1, barBottom, barX + BAR_WIDTH + 1, barBottom + 1, argb(255 * af, 0xC6C6C6));    // bottom light
        gfx.fill(barX + BAR_WIDTH, barTop, barX + BAR_WIDTH + 1, barBottom + 1, argb(255 * af, 0xC6C6C6)); // right light

        // ---------- gradient: banded + muted, with a tiny cylinder shading ----------
        double[] win = TemperatureState.computeZoomWindow(displayZoomNorm);
        double winMin = win[0], winMax = win[1];

        for (int py = 0; py < barHeight; py += BAND_PX) {
            int h = Math.min(BAND_PX, barHeight - py);
            double fracFromBottom = 1.0 - (py + h / 2.0) / barHeight;
            int rgb = mute(TemperatureState.sampleMasterGradient(Mth.lerp(fracFromBottom, winMin, winMax)) & 0xFFFFFF);
            int y0 = barTop + py;
            int y1 = y0 + h;
            gfx.fill(barX, y0, barX + 1, y1, argb(245 * af, shade(rgb, 28)));
            gfx.fill(barX + 1, y0, barX + BAR_WIDTH - 1, y1, argb(245 * af, rgb));
            gfx.fill(barX + BAR_WIDTH - 1, y0, barX + BAR_WIDTH, y1, argb(245 * af, shade(rgb, -34)));
        }

        // ---------- cursor: outlined 2px marker ----------
        double cursorFrac = Mth.clamp((targetNorm - winMin) / Math.max(0.0001, winMax - winMin), 0.0, 1.0);
        int cy = (int) Math.round(barBottom - 1 - cursorFrac * (barHeight - 1));
        gfx.fill(barX - 3, cy - 1, barX + BAR_WIDTH + 3, cy + 3, argb(230 * af, 0x0B0B0B));
        gfx.fill(barX - 2, cy, barX + BAR_WIDTH + 2, cy + 1, argb(255 * af, 0xF2F2F2));
        gfx.fill(barX - 2, cy + 1, barX + BAR_WIDTH + 2, cy + 2, argb(255 * af, 0xB4B4B4));

        // ---------- text: stage-colored, faint backdrop, pixel arrow ----------
        Font font = mc.font;
        boolean showC = TemperatureConfig.CLIENT.showCelsius.get();
        boolean showName = TemperatureConfig.CLIENT.showStageName.get();
        if (!showC && !showName) return;

        int textX = barX + BAR_WIDTH + 6;
        int textColor = state.getColorArgb(mainAlpha);

        String tempStr = String.format(Locale.US, "%.1f\u00B0C", displayTemp);
        Component nameComp = Component.translatable(state.getTranslationKey());

        int arrowDir = 0;
        if (showC && TemperatureConfig.CLIENT.showTrendArrow.get()) {
            double rate = TemperatureData.ClientCache.ratePerSec;
            if (rate > 0.012) arrowDir = 1;
            else if (rate < -0.012) arrowDir = -1;
        }

        int lines = (showC ? 1 : 0) + (showName ? 1 : 0);
        int textH = Math.round((8 + (lines - 1) * 10) * TEXT_SCALE);
        int w1 = showC ? Math.round(font.width(tempStr) * TEXT_SCALE) + (arrowDir != 0 ? 8 : 0) : 0;
        int w2 = showName ? Math.round(font.width(nameComp) * TEXT_SCALE) : 0;
        int textW = Math.max(w1, w2);
        int textY = barTop + (barHeight / 2) - (textH / 2);

        gfx.fill(textX - 2, textY - 2, textX + textW + 2, textY + textH + 2, argb(105 * af, 0x000000));

        gfx.pose().pushPose();
        gfx.pose().translate((float) textX, (float) textY, 0.0f);
        gfx.pose().scale(TEXT_SCALE, TEXT_SCALE, 1.0f);
        int lineY = 0;
        if (showC) {
            gfx.drawString(font, tempStr, 0, lineY, textColor, true);
            lineY += 10;
        }
        if (showName) {
            gfx.drawString(font, nameComp, 0, lineY, textColor, true);
        }
        gfx.pose().popPose();

        if (arrowDir != 0) {
            int ax = textX + Math.round(font.width(tempStr) * TEXT_SCALE) + 3;
            int ay = textY + 1;
            drawArrow(gfx, ax + 1, ay + 1, arrowDir > 0, argb(160 * af, 0x000000)); // drop shadow
            drawArrow(gfx, ax, ay, arrowDir > 0, textColor);
        }
    }

    /** 5x3 pixel triangle, like a tiny vanilla-style icon. */
    private static void drawArrow(GuiGraphics gfx, int x, int y, boolean up, int color) {
        for (int row = 0; row < 3; row++) {
            int w = up ? (row * 2 + 1) : ((2 - row) * 2 + 1);
            int x0 = x + 2 - w / 2;
            gfx.fill(x0, y + row, x0 + w, y + row + 1, color);
        }
    }

    /** Pulls the saturated gradient toward gray and darkens it a bit so it sits in the vanilla HUD. */
    private static int mute(int rgb) {
        int r = (rgb >> 16) & 0xFF, g = (rgb >> 8) & 0xFF, b = rgb & 0xFF;
        double lum = 0.299 * r + 0.587 * g + 0.114 * b;
        r = clamp8((int) (Mth.lerp(0.30, r, lum) * 0.90));
        g = clamp8((int) (Mth.lerp(0.30, g, lum) * 0.90));
        b = clamp8((int) (Mth.lerp(0.30, b, lum) * 0.90));
        return (r << 16) | (g << 8) | b;
    }

    private static int shade(int rgb, int d) {
        int r = clamp8(((rgb >> 16) & 0xFF) + d);
        int g = clamp8(((rgb >> 8) & 0xFF) + d);
        int b = clamp8((rgb & 0xFF) + d);
        return (r << 16) | (g << 8) | b;
    }

    private static int clamp8(int v) {
        return v < 0 ? 0 : Math.min(v, 255);
    }

    private static int argb(double alpha, int rgb) {
        int a = (int) Math.round(Mth.clamp(alpha, 0.0, 255.0));
        return (a << 24) | (rgb & 0xFFFFFF);
    }

    private TemperatureHud() {}
}
