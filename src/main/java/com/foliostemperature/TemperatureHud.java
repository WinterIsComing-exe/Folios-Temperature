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
import net.minecraft.util.FormattedCharSequence;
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

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@EventBusSubscriber(modid = FoliosTemperature.MODID, value = Dist.CLIENT, bus = EventBusSubscriber.Bus.MOD)
public final class TemperatureHud {
    private static double displayTemp = TemperatureState.NEUTRAL_C;
    private static double displayZoomCenter = 0.5;
    private static long lastFrameNanos = 0L;
    private static TemperatureState lastShownState = TemperatureState.BALANCED;
    private static long stageBannerUntilNanos = 0L;

    private static String lastScenarioTag = "";
    private static long scenarioUntilNanos = 0L;

    private static long lastSeenWhisperSeq = 0L;
    private static String activeWhisperKey = "";
    private static int activeWhisperColorRgb = 0xE6ECF5;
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
        lastScenarioTag = "";
        scenarioUntilNanos = 0L;
        lastSeenWhisperSeq = 0L;
        activeWhisperKey = "";
        activeWhisperColorRgb = 0xE6ECF5;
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
        if (!TemperatureConfig.COMMON.enableMod.get() || !TemperatureConfig.CLIENT.hudEnabled.get()) return;
        if (mc.player.isCreative() || mc.player.isSpectator()) return;

        long now = System.nanoTime();
        double dt = lastFrameNanos == 0L ? 0.016 : Math.min(0.1, Math.max(0.001, (now - lastFrameNanos) / 1_000_000_000.0));
        lastFrameNanos = now;

        // Track incoming whisper packets cleanly
        long seq = TemperatureData.ClientCache.whisperSeq;
        if (seq != lastSeenWhisperSeq) {
            lastSeenWhisperSeq = seq;
            String incomingKey = TemperatureData.ClientCache.whisperKey;
            if (incomingKey != null && !incomingKey.isEmpty()) {
                activeWhisperKey = incomingKey;
                activeWhisperColorRgb = TemperatureData.ClientCache.whisperColorRgb;
                activeWhisperPriority = TemperatureData.ClientCache.whisperPriority;
                activeWhisperStartNanos = now;
            }
        }

        // Server-lag-immune client interpolation with NaN guards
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

        // ~2.0°C zoomed window so even 0.1°C visibly moves the liquid
        double distFromCenter = Math.abs(cursorNorm - 0.5) * 2.0;
        double halfSpan = Mth.lerp(distFromCenter, 0.085, 0.068);

        double deadzone = halfSpan * 0.58;
        double goalCenter = displayZoomCenter;
        if (cursorNorm > displayZoomCenter + deadzone) goalCenter = cursorNorm - deadzone;
        else if (cursorNorm < displayZoomCenter - deadzone) goalCenter = cursorNorm + deadzone;
        goalCenter = Mth.clamp(goalCenter, halfSpan, 1.0 - halfSpan);
        displayZoomCenter += (goalCenter - displayZoomCenter) * (1.0 - Math.exp(-5.0 * dt));
        displayZoomCenter = Mth.clamp(displayZoomCenter, halfSpan, 1.0 - halfSpan);

        double winMin = displayZoomCenter - halfSpan;
        double winMax = displayZoomCenter + halfSpan;

        TemperatureState state = TemperatureState.fromCelsius(displayTemp);
        if (state != lastShownState) {
            lastShownState = state;
            stageBannerUntilNanos = now + 3_500_000_000L;
        }

        String currentScenario = TemperatureData.ClientCache.scenarioTag;
        if (currentScenario == null) currentScenario = "";
        if (!currentScenario.equals(lastScenarioTag)) {
            lastScenarioTag = currentScenario;
            if (!currentScenario.isEmpty()) {
                scenarioUntilNanos = now + 4_000_000_000L;
            }
        }

        double alphaFactor = 1.0;
        double dangerPulse = 0.0;
        if (state.isDangerPulse()) {
            dangerPulse = 0.5 + 0.5 * Math.sin(now / 150_000_000.0);
            alphaFactor = 0.85 + 0.15 * dangerPulse;
        } else if (TemperatureConfig.CLIENT.fadeWhenBalanced.get()
                && state == TemperatureState.BALANCED
                && Math.abs(TemperatureData.ClientCache.ratePerSec) < 0.015
                && now >= scenarioUntilNanos) {
            alphaFactor = 0.58;
        }

        // Sleek straight vertical glass bar (no bulb): 4px inner column, 6px outer width
        int sw = gfx.guiWidth();
        int sh = gfx.guiHeight();
        int totalH = Mth.clamp(TemperatureConfig.CLIENT.barHeight.get(), 22, 60);
        int innerH = Math.max(20, totalH - 2);
        int innerW = 4;
        int trackX = (sw / 2) + 91 + 7 + TemperatureConfig.CLIENT.hudXOffset.get();
        int bottomY = sh - 2 + TemperatureConfig.CLIENT.hudYOffset.get();
        int innerBottom = bottomY - 1;
        int innerTop = innerBottom - innerH;

        // Crisp 1px Minecraft-style near-black outline (pulses gently only in critical danger)
        int outlineRgb = state.isDangerPulse()
                ? TemperatureState.lerpRgb(0x0D0F14, state.getColorRgb(), 0.55 * dangerPulse)
                : 0x0D0F14;
        int outlineArgb = ((int) Math.round(238 * alphaFactor) << 24) | outlineRgb;

        // Exact meniscus height inside the glass bar
        double cursorFrac = Mth.clamp((cursorNorm - winMin) / Math.max(0.0001, winMax - winMin), 0.0, 1.0);
        int cursorY = (int) Math.round(innerBottom - 1 - cursorFrac * (innerH - 1));
        if (displayTemp < 33.5 && ((now / 90_000_000L) % 2 == 0)) {
            cursorY = Mth.clamp(cursorY + (((now / 180_000_000L) % 2 == 0) ? 1 : -1), innerTop, innerBottom - 1);
        } else {
            cursorY = Mth.clamp(cursorY, innerTop, innerBottom - 1);
        }

        // 1. Sleek straight beveled glass border (4 outer corners open for clean vanilla UI feel)
        gfx.fill(trackX, innerTop - 1, trackX + innerW, innerTop, outlineArgb);
        gfx.fill(trackX, innerBottom, trackX + innerW, innerBottom + 1, outlineArgb);
        gfx.fill(trackX - 1, innerTop, trackX, innerBottom, outlineArgb);
        gfx.fill(trackX + innerW, innerTop, trackX + innerW + 1, innerBottom, outlineArgb);

        // 2. Lit liquid BELOW meniscus + dark translucent glass ABOVE meniscus
        for (int py = 0; py < innerH; py++) {
            int rowY = innerTop + py;
            double frac = 1.0 - (py / (double) Math.max(1, innerH - 1));
            int baseRgb = TemperatureState.sampleMasterGradient(Mth.lerp(frac, winMin, winMax));

            if (rowY > cursorY) {
                int leftRgb = TemperatureState.lerpRgb(baseRgb, 0xFFFFFF, 0.28);
                int midLeftRgb = TemperatureState.lerpRgb(baseRgb, 0xFFFFFF, 0.07);
                int rightRgb = TemperatureState.lerpRgb(baseRgb, 0x090C12, 0.22);
                int a = (int) (242 * alphaFactor) << 24;
                gfx.fill(trackX, rowY, trackX + 1, rowY + 1, a | leftRgb);
                gfx.fill(trackX + 1, rowY, trackX + 2, rowY + 1, a | midLeftRgb);
                gfx.fill(trackX + 2, rowY, trackX + 3, rowY + 1, a | baseRgb);
                gfx.fill(trackX + 3, rowY, trackX + 4, rowY + 1, a | rightRgb);
            } else if (rowY < cursorY) {
                int glassRgb = TemperatureState.lerpRgb(0x141820, baseRgb, 0.16);
                int aGlass = (int) (170 * alphaFactor) << 24;
                gfx.fill(trackX, rowY, trackX + innerW, rowY + 1, aGlass | glassRgb);
                gfx.fill(trackX, rowY, trackX + 1, rowY + 1, ((int) (46 * alphaFactor) << 24) | 0xFFFFFF);
            } else {
                int topRgb = TemperatureState.lerpRgb(baseRgb, 0xFFFFFF, 0.58);
                int glintRgb = TemperatureState.lerpRgb(baseRgb, 0xFFFFFF, 0.85);
                int a = (int) (248 * alphaFactor) << 24;
                gfx.fill(trackX, rowY, trackX + 1, rowY + 1, a | glintRgb);
                gfx.fill(trackX + 1, rowY, trackX + 4, rowY + 1, a | topRgb);
            }
        }

        // 3. Subtle scrolling 0.5°C / 1.0°C glass graduation ticks
        if (TemperatureConfig.CLIENT.showScrollingRuler.get()) {
            for (int step = 280; step <= 430; step += 5) {
                double c = step / 10.0;
                double tNorm = TemperatureState.toNormalized(c);
                if (tNorm <= winMin || tNorm >= winMax) continue;
                double f = (tNorm - winMin) / Math.max(0.0001, winMax - winMin);
                int ry = (int) Math.round(innerBottom - 1 - f * (innerH - 1));
                if (ry == cursorY || ry < innerTop || ry >= innerBottom) continue;
                boolean major = (step % 10 == 0);
                int a = (int) ((ry < cursorY ? (major ? 75 : 40) : (major ? 56 : 28)) * alphaFactor) << 24;
                if (major) {
                    gfx.fill(trackX + 2, ry, trackX + innerW, ry + 1, a | 0xFFFFFF);
                } else {
                    gfx.fill(trackX + innerW - 1, ry, trackX + innerW, ry + 1, a | 0xFFFFFF);
                }
            }
        }

        // 4. Faint target indicator line inside the glass
        if (TemperatureConfig.CLIENT.showTargetPip.get()) {
            double serverTarget = Double.isFinite(TemperatureData.ClientCache.serverTargetTemp)
                    ? TemperatureData.ClientCache.serverTargetTemp
                    : displayTemp;
            double targetNorm = TemperatureState.toNormalized(serverTarget);
            double pipFrac = Mth.clamp((targetNorm - winMin) / Math.max(0.0001, winMax - winMin), 0.0, 1.0);
            int pipY = Mth.clamp((int) Math.round(innerBottom - 1 - pipFrac * (innerH - 1)), innerTop, innerBottom - 1);
            if (Math.abs(pipY - cursorY) >= 2) {
                int pipRgb = TemperatureState.fromCelsius(serverTarget).getColorRgb();
                gfx.fill(trackX, pipY, trackX + innerW, pipY + 1, ((int) (140 * alphaFactor) << 24) | pipRgb);
            }
        }

        // 5. Crisp mini pixel-art status badges above the bar (no missing PNG checkerboards!)
        if (TemperatureConfig.CLIENT.showBuffBadges.get()) {
            renderBuffBadges(gfx, trackX - 1, innerTop - 10, alphaFactor);
        }

        // 6. Clean floating Minecraft readout beside the bar
        renderFloatingReadout(gfx, mc.font, trackX + innerW + 5, innerTop + (innerH / 2), state, alphaFactor, now);

        // 7. Custom italic, zero-background cozy whisper line above the hotbar stack
        if (TemperatureConfig.CLIENT.showFlavorWhisper.get()) {
            boolean underwater = mc.player.getAirSupply() < mc.player.getMaxAirSupply();
            renderFlavorWhisper(gfx, mc.font, sw, sh, underwater, now);
        }
    }

    private static void renderBuffBadges(GuiGraphics gfx, int startX, int y, double alpha) {
        int bx = startX;
        int comfort = TemperatureData.ClientCache.comfortType;
        int comfortTicks = TemperatureData.ClientCache.comfortTicks;
        int comfortMax = Math.max(1, TemperatureData.ClientCache.comfortMaxTicks);

        if (comfort > 0 && comfortTicks > 0) {
            double frac = Mth.clamp(comfortTicks / (double) comfortMax, 0.0, 1.0);
            if (comfort == 1) {
                drawBadgeFrame(gfx, bx, y, 0xF2A84B, frac, alpha);
                drawFlameGlyph(gfx, bx + 1, y + 1, alpha);
            } else if (comfort == 2) {
                drawBadgeFrame(gfx, bx, y, 0x5CE0CB, frac, alpha);
                drawFreshGlyph(gfx, bx + 1, y + 1, alpha);
            } else {
                drawBadgeFrame(gfx, bx, y, 0xE8B568, frac, alpha);
                drawRoofGlyph(gfx, bx + 1, y + 1, alpha);
            }
            bx += 9;
        }

        int bedTicks = TemperatureData.ClientCache.bedWarmthTicks;
        if (bedTicks > 0) {
            double frac = Mth.clamp(bedTicks / 500.0, 0.0, 1.0);
            drawBadgeFrame(gfx, bx, y, 0xE6A8A2, frac, alpha);
            drawBedGlyph(gfx, bx + 1, y + 1, alpha);
            bx += 9;
        }

        if (TemperatureData.ClientCache.fireResActive && displayTemp >= 37.6) {
            drawBadgeFrame(gfx, bx, y, 0xF2C84B, 1.0, alpha);
            drawShieldGlyph(gfx, bx + 1, y + 1, alpha);
            bx += 9;
        }

        int stuffy = TemperatureData.ClientCache.stuffyLevel;
        if (stuffy > 55) {
            double frac = Mth.clamp((stuffy - 55) / 45.0, 0.15, 1.0);
            drawBadgeFrame(gfx, bx, y, 0xB8C0CA, frac, alpha);
            drawSmokeGlyph(gfx, bx + 1, y + 1, alpha);
        }
    }

    private static void drawBadgeFrame(GuiGraphics gfx, int x, int y, int barRgb, double frac, double alpha) {
        int out = ((int) Math.round(230 * alpha) << 24) | 0x0D0F14;
        int bg = ((int) Math.round(185 * alpha) << 24) | 0x161A22;
        int track = ((int) Math.round(190 * alpha) << 24) | 0x0B0D12;
        int bar = ((int) Math.round(240 * alpha) << 24) | barRgb;

        // Rounded-corner 7x7 icon box
        gfx.fill(x + 1, y, x + 6, y + 1, out);
        gfx.fill(x + 1, y + 6, x + 6, y + 7, out);
        gfx.fill(x, y + 1, x + 1, y + 6, out);
        gfx.fill(x + 6, y + 1, x + 7, y + 6, out);
        gfx.fill(x + 1, y + 1, x + 6, y + 6, bg);

        // Mini 5px countdown bar tucked under the badge
        gfx.fill(x + 1, y + 7, x + 6, y + 8, track);
        int fillW = Math.max(1, (int) Math.round(frac * 5.0));
        gfx.fill(x + 1, y + 7, x + 1 + fillW, y + 8, bar);
    }

    private static void drawFlameGlyph(GuiGraphics gfx, int x, int y, double a) {
        int outer = ((int) (245 * a) << 24) | 0xEE7F32;
        int core = ((int) (250 * a) << 24) | 0xFFE38A;
        gfx.fill(x + 2, y, x + 3, y + 1, outer);
        gfx.fill(x + 1, y + 1, x + 4, y + 4, outer);
        gfx.fill(x + 1, y + 4, x + 4, y + 5, outer);
        gfx.fill(x + 2, y + 2, x + 3, y + 4, core);
    }

    private static void drawFreshGlyph(GuiGraphics gfx, int x, int y, double a) {
        int main = ((int) (245 * a) << 24) | 0x5CE0CB;
        int hi = ((int) (250 * a) << 24) | 0xC6FFF6;
        gfx.fill(x + 2, y, x + 3, y + 1, hi);
        gfx.fill(x + 1, y + 1, x + 4, y + 4, main);
        gfx.fill(x + 2, y + 4, x + 3, y + 5, main);
        gfx.fill(x + 1, y + 2, x + 2, y + 3, hi);
    }

    private static void drawRoofGlyph(GuiGraphics gfx, int x, int y, double a) {
        int roof = ((int) (245 * a) << 24) | 0xD99A52;
        int warm = ((int) (250 * a) << 24) | 0xFFE08C;
        gfx.fill(x + 2, y, x + 3, y + 1, roof);
        gfx.fill(x + 1, y + 1, x + 4, y + 2, roof);
        gfx.fill(x, y + 2, x + 5, y + 3, roof);
        gfx.fill(x + 1, y + 3, x + 4, y + 5, roof);
        gfx.fill(x + 2, y + 3, x + 3, y + 5, warm);
    }

    private static void drawBedGlyph(GuiGraphics gfx, int x, int y, double a) {
        int pillow = ((int) (250 * a) << 24) | 0xFFF3E6;
        int blanket = ((int) (245 * a) << 24) | 0xD96C6C;
        gfx.fill(x, y + 1, x + 2, y + 3, pillow);
        gfx.fill(x + 2, y + 2, x + 5, y + 4, blanket);
        gfx.fill(x, y + 3, x + 5, y + 4, blanket);
    }

    private static void drawShieldGlyph(GuiGraphics gfx, int x, int y, double a) {
        int rim = ((int) (245 * a) << 24) | 0xE6B845;
        int core = ((int) (250 * a) << 24) | 0xFFF1A8;
        gfx.fill(x, y, x + 5, y + 3, rim);
        gfx.fill(x + 1, y + 3, x + 4, y + 4, rim);
        gfx.fill(x + 2, y + 4, x + 3, y + 5, rim);
        gfx.fill(x + 1, y + 1, x + 4, y + 3, core);
    }

    private static void drawSmokeGlyph(GuiGraphics gfx, int x, int y, double a) {
        int light = ((int) (225 * a) << 24) | 0xD4DCE6;
        int mid = ((int) (210 * a) << 24) | 0x929DA8;
        gfx.fill(x + 1, y, x + 4, y + 2, light);
        gfx.fill(x, y + 2, x + 3, y + 4, mid);
        gfx.fill(x + 2, y + 3, x + 5, y + 5, light);
    }

    private static void renderFloatingReadout(GuiGraphics gfx, Font font, int x, int midY,
                                              TemperatureState state, double alpha, long now) {
        boolean showC = TemperatureConfig.CLIENT.showCelsius.get();
        boolean showName = TemperatureConfig.CLIENT.alwaysShowStageName.get()
                || state != TemperatureState.BALANCED
                || now < stageBannerUntilNanos;

        String scenario = TemperatureData.ClientCache.scenarioTag;
        if (scenario == null) scenario = "";
        double scenarioAlpha = 0.0;
        if (TemperatureConfig.CLIENT.showScenarioTag.get() && !scenario.isEmpty() && now < scenarioUntilNanos) {
            long rem = scenarioUntilNanos - now;
            scenarioAlpha = rem < 1_000_000_000L ? (rem / 1_000_000_000.0) : 1.0;
        }
        int scenarioAlphaByte = (int) Math.round(215 * alpha * scenarioAlpha);
        boolean showScenario = scenarioAlphaByte >= 8;

        if (!showC && !showName && !showScenario) return;

        double rate = TemperatureData.ClientCache.ratePerSec;
        int arrowDir = rate > 0.012 ? 1 : (rate < -0.012 ? -1 : 0);
        boolean wetIcon = TemperatureData.ClientCache.wetness > 0.25;
        int comfort = TemperatureData.ClientCache.comfortType;

        String tempStr = String.format(Locale.US, "%.1f°C", displayTemp);
        String stageTitle = toTitleCase(Component.translatable(state.getHudTranslationKey()).getString());

        int tempAlphaByte = Math.max(8, (int) Math.round(248 * alpha));
        int tempColor = state.isComfortable()
                ? ((tempAlphaByte << 24) | 0xF4F7FB)
                : state.getColorArgb(tempAlphaByte);
        int stageColor = state.getColorArgb(tempAlphaByte);
        int scenarioColor = (scenarioAlphaByte << 24) | 0xC6D0DC;

        if (!TemperatureConfig.CLIENT.usePixelBitmapFont.get()) {
            int totalH = (showC ? 9 : 0) + (showName ? 6 : 0) + (showScenario ? 5 : 0);
            int cy = midY - (totalH / 2);

            if (showC) {
                gfx.drawString(font, tempStr, x, cy, tempColor, true);
                int ax = x + font.width(tempStr) + 3;
                if (arrowDir != 0 && TemperatureConfig.CLIENT.showTrendArrow.get()) {
                    drawTinyChevron(gfx, ax, cy + 3, arrowDir > 0, alpha);
                    ax += 5;
                }
                if (wetIcon) {
                    drawWetDroplet(gfx, ax, cy + 1, alpha);
                    ax += 6;
                }
                if (comfort > 0) {
                    int sparkRgb = comfort == 2 ? 0x62E8D0 : 0xF2BA5E;
                    drawComfortSpark(gfx, ax, cy + 2, sparkRgb, alpha);
                }
                cy += 10;
            }

            if (showName) {
                gfx.pose().pushPose();
                gfx.pose().translate(x, cy, 0);
                gfx.pose().scale(0.5f, 0.5f, 1.0f);
                gfx.drawString(font, stageTitle, 0, 0, stageColor, true);
                gfx.pose().popPose();
                cy += 6;
            }

            if (showScenario) {
                gfx.pose().pushPose();
                gfx.pose().translate(x, cy, 0);
                gfx.pose().scale(0.5f, 0.5f, 1.0f);
                gfx.drawString(font, scenario, 0, 0, scenarioColor, true);
                gfx.pose().popPose();
            }
        } else {
            int totalH = (showC ? 6 : 0) + (showName ? 6 : 0) + (showScenario ? 5 : 0);
            int cy = midY - (totalH / 2);

            if (showC) {
                PixelFont.drawShadow(gfx, tempStr, x, cy, tempColor, alpha);
                int ax = x + PixelFont.measure(tempStr) + 3;
                if (arrowDir != 0 && TemperatureConfig.CLIENT.showTrendArrow.get()) {
                    drawTinyChevron(gfx, ax, cy + 1, arrowDir > 0, alpha);
                    ax += 5;
                }
                if (wetIcon) {
                    drawWetDroplet(gfx, ax, cy, alpha);
                    ax += 6;
                }
                if (comfort > 0) {
                    int sparkRgb = comfort == 2 ? 0x62E8D0 : 0xF2BA5E;
                    drawComfortSpark(gfx, ax, cy + 1, sparkRgb, alpha);
                }
                cy += 7;
            }

            if (showName) {
                if (PixelFont.isSupported(stageTitle)) {
                    PixelFont.drawShadow(gfx, stageTitle.toUpperCase(Locale.ROOT), x, cy, stageColor, alpha);
                } else {
                    gfx.pose().pushPose();
                    gfx.pose().translate(x, cy, 0);
                    gfx.pose().scale(0.5f, 0.5f, 1.0f);
                    gfx.drawString(font, stageTitle, 0, 0, stageColor, true);
                    gfx.pose().popPose();
                }
                cy += 7;
            }

            if (showScenario) {
                gfx.pose().pushPose();
                gfx.pose().translate(x, cy, 0);
                gfx.pose().scale(0.5f, 0.5f, 1.0f);
                gfx.drawString(font, scenario, 0, 0, scenarioColor, true);
                gfx.pose().popPose();
            }
        }
    }

    // Custom floating italic whisper with ZERO background box and safe alpha cutoff
    private static void renderFlavorWhisper(GuiGraphics gfx, Font font, int sw, int sh, boolean underwater, long now) {
        if (activeWhisperKey == null || activeWhisperKey.isEmpty() || activeWhisperStartNanos == 0L) return;

        double elapsedSec = (now - activeWhisperStartNanos) / 1_000_000_000.0;
        double holdEnd = activeWhisperPriority ? 4.5 : 3.8;
        double totalDur = holdEnd + 0.8;
        if (elapsedSec < 0.0 || elapsedSec >= totalDur) return;

        double fade;
        if (elapsedSec < 0.3) {
            double t = elapsedSec / 0.3;
            fade = 1.0 - (1.0 - t) * (1.0 - t);
        } else if (elapsedSec < holdEnd) {
            fade = 1.0;
        } else {
            fade = 1.0 - ((elapsedSec - holdEnd) / 0.8);
        }

        // Guard against vanilla Font treating alpha 1..3 as fully opaque 255
        int alphaByte = (int) Math.round(Mth.clamp(fade, 0.0, 1.0) * 238.0);
        if (alphaByte < 8) return;

        Component text = Component.translatable(activeWhisperKey).withStyle(style -> style.withItalic(true));
        int maxW = Math.max(120, Math.min(280, sw - 28));
        List<FormattedCharSequence> lines = font.split(text, maxW);
        int baseY = sh - (underwater ? 74 : 64) - (lines.size() - 1) * 10;
        int color = (alphaByte << 24) | (activeWhisperColorRgb & 0xFFFFFF);

        for (int i = 0; i < lines.size(); i++) {
            FormattedCharSequence line = lines.get(i);
            int lw = font.width(line);
            gfx.drawString(font, line, (sw - lw) / 2, baseY + i * 10, color, true);
        }
    }

    private static String toTitleCase(String s) {
        if (s == null || s.isEmpty()) return "";
        String[] words = s.toLowerCase(Locale.ROOT).split(" ");
        StringBuilder sb = new StringBuilder();
        for (String w : words) {
            if (!w.isEmpty()) {
                if (sb.length() > 0) sb.append(' ');
                sb.append(Character.toUpperCase(w.charAt(0)));
                if (w.length() > 1) sb.append(w.substring(1));
            }
        }
        return sb.toString();
    }

    // Minimal 3x2 off-white chevron with subtle 1px drop shadow
    private static void drawTinyChevron(GuiGraphics gfx, int x, int y, boolean up, double alpha) {
        int col = ((int) (235 * alpha) << 24) | 0xE6EBF2;
        int sh = ((int) (170 * alpha) << 24) | 0x0C0E14;
        if (up) {
            gfx.fill(x + 2, y + 1, x + 3, y + 2, sh);
            gfx.fill(x + 1, y + 2, x + 2, y + 3, sh);
            gfx.fill(x + 3, y + 2, x + 4, y + 3, sh);
            gfx.fill(x + 1, y, x + 2, y + 1, col);
            gfx.fill(x, y + 1, x + 1, y + 2, col);
            gfx.fill(x + 2, y + 1, x + 3, y + 2, col);
        } else {
            gfx.fill(x + 1, y + 1, x + 2, y + 2, sh);
            gfx.fill(x + 3, y + 1, x + 4, y + 2, sh);
            gfx.fill(x + 2, y + 2, x + 3, y + 3, sh);
            gfx.fill(x, y, x + 1, y + 1, col);
            gfx.fill(x + 2, y, x + 3, y + 1, col);
            gfx.fill(x + 1, y + 1, x + 2, y + 2, col);
        }
    }

    // Mini dark-outlined blue droplet matching Thirst Was Taken style
    private static void drawWetDroplet(GuiGraphics gfx, int x, int y, double alpha) {
        int out = ((int) (230 * alpha) << 24) | 0x0D0F14;
        int body = ((int) (250 * alpha) << 24) | 0x2F8AF5;
        int hi = ((int) (250 * alpha) << 24) | 0x8AD0FF;
        gfx.fill(x + 1, y, x + 2, y + 1, out);
        gfx.fill(x, y + 1, x + 3, y + 4, out);
        gfx.fill(x + 1, y + 1, x + 2, y + 3, body);
        gfx.fill(x + 1, y + 1, x + 2, y + 2, hi);
    }

    // Tiny cozy spark dot (gold = Hearth/Rainy Hearth, mint = Refreshed)
    private static void drawComfortSpark(GuiGraphics gfx, int x, int y, int rgb, double alpha) {
        int sh = ((int) (180 * alpha) << 24) | 0x0D0F14;
        int col = ((int) (245 * alpha) << 24) | rgb;
        gfx.fill(x + 1, y + 1, x + 4, y + 3, sh);
        gfx.fill(x + 1, y, x + 2, y + 3, col);
        gfx.fill(x, y + 1, x + 3, y + 2, col);
    }

    // ==================== OPTIONAL 1:1 3x5 PIXEL FONT (CLEAN DROP SHADOW) ====================
    private static final class PixelFont {
        private static final Map<Character, int[]> GLYPHS = new HashMap<>();
        private static final Map<Character, Integer> WIDTHS = new HashMap<>();

        static {
            add('0', 3, 0b111, 0b101, 0b101, 0b101, 0b111);
            add('1', 3, 0b010, 0b110, 0b010, 0b010, 0b111);
            add('2', 3, 0b111, 0b001, 0b111, 0b100, 0b111);
            add('3', 3, 0b111, 0b001, 0b111, 0b001, 0b111);
            add('4', 3, 0b101, 0b101, 0b111, 0b001, 0b001);
            add('5', 3, 0b111, 0b100, 0b111, 0b001, 0b111);
            add('6', 3, 0b111, 0b100, 0b111, 0b101, 0b111);
            add('7', 3, 0b111, 0b001, 0b001, 0b010, 0b010);
            add('8', 3, 0b111, 0b101, 0b111, 0b101, 0b111);
            add('9', 3, 0b111, 0b101, 0b111, 0b001, 0b111);
            add('.', 1, 0b0, 0b0, 0b0, 0b0, 0b1);
            add('-', 3, 0b000, 0b000, 0b111, 0b000, 0b000);
            add('°', 3, 0b010, 0b101, 0b010, 0b000, 0b000);
            add(' ', 2, 0, 0, 0, 0, 0);

            add('A', 3, 0b010, 0b101, 0b111, 0b101, 0b101);
            add('B', 3, 0b110, 0b101, 0b110, 0b101, 0b110);
            add('C', 3, 0b011, 0b100, 0b100, 0b100, 0b011);
            add('D', 3, 0b110, 0b101, 0b101, 0b101, 0b110);
            add('E', 3, 0b111, 0b100, 0b110, 0b100, 0b111);
            add('F', 3, 0b111, 0b100, 0b110, 0b100, 0b100);
            add('G', 3, 0b011, 0b100, 0b101, 0b101, 0b011);
            add('H', 3, 0b101, 0b101, 0b111, 0b101, 0b101);
            add('I', 3, 0b111, 0b010, 0b010, 0b010, 0b111);
            add('J', 3, 0b001, 0b001, 0b001, 0b101, 0b010);
            add('K', 3, 0b101, 0b101, 0b110, 0b101, 0b101);
            add('L', 3, 0b100, 0b100, 0b100, 0b100, 0b111);
            add('M', 5, 0b10001, 0b11011, 0b10101, 0b10001, 0b10001);
            add('N', 4, 0b1001, 0b1101, 0b1011, 0b1001, 0b1001);
            add('O', 3, 0b010, 0b101, 0b101, 0b101, 0b010);
            add('P', 3, 0b110, 0b101, 0b110, 0b100, 0b100);
            add('Q', 3, 0b010, 0b101, 0b101, 0b110, 0b011);
            add('R', 3, 0b110, 0b101, 0b110, 0b101, 0b101);
            add('S', 3, 0b011, 0b100, 0b010, 0b001, 0b110);
            add('T', 3, 0b111, 0b010, 0b010, 0b010, 0b010);
            add('U', 3, 0b101, 0b101, 0b101, 0b101, 0b111);
            add('V', 3, 0b101, 0b101, 0b101, 0b010, 0b010);
            add('W', 5, 0b10001, 0b10001, 0b10101, 0b11011, 0b10001);
            add('X', 3, 0b101, 0b101, 0b010, 0b101, 0b101);
            add('Y', 3, 0b101, 0b101, 0b010, 0b010, 0b010);
            add('Z', 3, 0b111, 0b001, 0b010, 0b100, 0b111);
        }

        private static void add(char c, int w, int r0, int r1, int r2, int r3, int r4) {
            GLYPHS.put(c, new int[]{r0, r1, r2, r3, r4});
            WIDTHS.put(c, w);
        }

        static boolean isSupported(String s) {
            String upper = s.toUpperCase(Locale.ROOT);
            for (int i = 0; i < upper.length(); i++) {
                if (!GLYPHS.containsKey(upper.charAt(i))) return false;
            }
            return true;
        }

        static int measure(String s) {
            int w = 0;
            for (int i = 0; i < s.length(); i++) {
                w += WIDTHS.getOrDefault(s.charAt(i), 3);
                if (i < s.length() - 1) w += 1;
            }
            return w;
        }

        static void drawShadow(GuiGraphics gfx, String s, int x, int y, int argb, double alpha) {
            int shadow = ((int) (190 * alpha) << 24) | 0x0C0E14;
            int cx = x;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                int[] rows = GLYPHS.get(c);
                int w = WIDTHS.getOrDefault(c, 3);
                if (rows != null) {
                    for (int ry = 0; ry < 5; ry++) {
                        int mask = rows[ry];
                        for (int rx = 0; rx < w; rx++) {
                            if (((mask >> (w - 1 - rx)) & 1) == 1) {
                                int px = cx + rx, py = y + ry;
                                gfx.fill(px + 1, py + 1, px + 2, py + 2, shadow);
                            }
                        }
                    }
                }
                cx += w + 1;
            }
            cx = x;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                int[] rows = GLYPHS.get(c);
                int w = WIDTHS.getOrDefault(c, 3);
                if (rows != null) {
                    for (int ry = 0; ry < 5; ry++) {
                        int mask = rows[ry];
                        for (int rx = 0; rx < w; rx++) {
                            if (((mask >> (w - 1 - rx)) & 1) == 1) {
                                gfx.fill(cx + rx, y + ry, cx + rx + 1, y + ry + 1, argb);
                            }
                        }
                    }
                }
                cx += w + 1;
            }
        }
    }

    private TemperatureHud() {}
}
