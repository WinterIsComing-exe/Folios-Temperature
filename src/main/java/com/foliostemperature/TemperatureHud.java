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

        double alphaFactor = 1.0;
        if (state.isDangerPulse()) {
            alphaFactor = 0.72 + 0.28 * Math.sin(now / 150_000_000.0);
        } else if (TemperatureConfig.CLIENT.fadeWhenBalanced.get()
                && state == TemperatureState.BALANCED
                && Math.abs(TemperatureData.ClientCache.ratePerSec) < 0.015) {
            alphaFactor = 0.45;
        }
        int mainAlpha = (int) Math.round(255 * alphaFactor);

        int sw = gfx.guiWidth();
        int sh = gfx.guiHeight();
        int barWidth = 5;
        int barHeight = TemperatureConfig.CLIENT.barHeight.get();
        int barX = (sw / 2) + 91 + 6 + TemperatureConfig.CLIENT.hudXOffset.get();
        int barBottom = sh - 3 + TemperatureConfig.CLIENT.hudYOffset.get();
        int barTop = barBottom - barHeight;

        int borderColor = state.isDangerPulse()
                ? state.getColorArgb((int) (190 * alphaFactor))
                : ((int) (200 * alphaFactor) << 24) | 0x101318;
        int bgColor = ((int) (180 * alphaFactor) << 24) | 0x0A0C10;

        gfx.fill(barX - 1, barTop - 1, barX + barWidth + 1, barBottom + 1, borderColor);
        gfx.fill(barX, barTop, barX + barWidth, barBottom, bgColor);

        double[] win = TemperatureState.computeZoomWindow(displayZoomNorm);
        double winMin = win[0], winMax = win[1];

        for (int py = 0; py < barHeight; py++) {
            double fracFromBottom = 1.0 - (py / (double) Math.max(1, barHeight - 1));
            int rgb = TemperatureState.sampleMasterGradient(Mth.lerp(fracFromBottom, winMin, winMax));
            gfx.fill(barX, barTop + py, barX + barWidth, barTop + py + 1, ((int) (235 * alphaFactor) << 24) | rgb);
        }

        double cursorFrac = Mth.clamp((targetNorm - winMin) / Math.max(0.0001, winMax - winMin), 0.0, 1.0);
        int cursorY = (int) Math.round(barBottom - 1 - cursorFrac * (barHeight - 1));
        gfx.fill(barX - 2, cursorY - 1, barX + barWidth + 2, cursorY + 2, ((int) (210 * alphaFactor) << 24) | 0x080A0E);
        gfx.fill(barX - 2, cursorY, barX + barWidth + 2, cursorY + 1, ((int) (255 * alphaFactor) << 24) | 0xFFFFFF);

        Font font = mc.font;
        int textX = barX + barWidth + 5;
        int textColor = state.getColorArgb(mainAlpha);
        boolean showC = TemperatureConfig.CLIENT.showCelsius.get();
        boolean showName = TemperatureConfig.CLIENT.showStageName.get();

        if (showC || showName) {
            float scale = 0.72f;
            int centerY = barTop + (barHeight / 2) - (showC && showName ? 7 : 3);
            gfx.pose().pushPose();
            gfx.pose().translate(textX, centerY, 0);
            gfx.pose().scale(scale, scale, 1.0f);

            int lineY = 0;
            if (showC) {
                String arrow = "";
                if (TemperatureConfig.CLIENT.showTrendArrow.get()) {
                    double rate = TemperatureData.ClientCache.ratePerSec;
                    if (rate > 0.012) arrow = " ▲";
                    else if (rate < -0.012) arrow = " ▼";
                }
                gfx.drawString(font, String.format(Locale.US, "%.1f°C%s", displayTemp, arrow), 0, lineY, textColor, true);
                lineY += 10;
            }
            if (showName) {
                gfx.drawString(font, Component.translatable(state.getTranslationKey()), 0, lineY, textColor, true);
            }
            gfx.pose().popPose();
        }
    }

    private TemperatureHud() {}
}
