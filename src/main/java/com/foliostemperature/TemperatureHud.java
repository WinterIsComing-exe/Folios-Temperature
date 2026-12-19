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

        // Track incoming whisper packets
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

        // Zoomed ~2.2°C stem window so every small shift is visible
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

        TemperatureState state = TemperatureState.fromCelsius(displayTemp);
        if (state != lastShownState) {
            lastShownState = state;
            stageBannerUntilNanos = now + 3_500_000_000L;
        }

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

        // Chunky thermometer: 6px inner liquid (8px outer), 28px tall (flush to Hotbar bottom sh-1!)
        int sw = gfx.guiWidth();
        int sh = gfx.guiHeight();
        int xOff = TemperatureConfig.CLIENT.hudXOffset.get();
        int yOff = TemperatureConfig.CLIENT.hudYOffset.get();
        int totalH = Mth.clamp(TemperatureConfig.CLIENT.barHeight.get(), 22, 60);
        int innerH = Math.max(20, totalH - 2);
        int innerW = 6;
        int trackX = (sw / 2) + 91 + 7 + xOff;
        int innerBottom = sh - 1 + yOff; // outer bottom border draws on row sh-1 (exact Hotbar bottom!)
        int innerTop = innerBottom - innerH;

        // Crisp 1px Minecraft-style dark border (gently pulses in critical danger)
        int outlineRgb = state.isDangerPulse()
                ? TemperatureState.lerpRgb(0x0B0E14, state.getColorRgb(), 0.58 * dangerPulse)
                : 0x0B0E14;
        int outlineArgb = ((int) Math.round(242 * alphaFactor) << 24) | outlineRgb;

        double cursorFrac = Mth.clamp((cursorNorm - winMin) / Math.max(0.0001, winMax - winMin), 0.0, 1.0);
        int cursorY = (int) Math.round(innerBottom - 1 - cursorFrac * (innerH - 1));
        if (displayTemp < 33.5 && ((now / 90_000_000L) % 2 == 0)) {
            cursorY = Mth.clamp(cursorY + (((now / 180_000_000L) % 2 == 0) ? 1 : -1), innerTop, innerBottom - 1);
        } else {
            cursorY = Mth.clamp(cursorY, innerTop, innerBottom - 1);
        }

        // 1. Rounded 1px outer frame (4 corner pixels omitted)
        gfx.fill(trackX, innerTop - 1, trackX + innerW, innerTop, outlineArgb);
        gfx.fill(trackX, innerBottom, trackX + innerW, innerBottom + 1, outlineArgb);
        gfx.fill(trackX - 1, innerTop, trackX, innerBottom, outlineArgb);
        gfx.fill(trackX + innerW, innerTop, trackX + innerW + 1, innerBottom, outlineArgb);

        // 2. Vibrant liquid BELOW meniscus + clearly visible frosted glass ABOVE meniscus
        for (int py = 0; py < innerH; py++) {
            int rowY = innerTop + py;
            double frac = 1.0 - (py / (double) Math.max(1, innerH - 1));
            int baseRgb = TemperatureState.sampleMasterGradient(Mth.lerp(frac, winMin, winMax));

            if (rowY > cursorY) {
                int leftHi = TemperatureState.lerpRgb(baseRgb, 0xFFFFFF, 0.34);
                int leftMid = TemperatureState.lerpRgb(baseRgb, 0xFFFFFF, 0.12);
                int rightMid = TemperatureState.lerpRgb(baseRgb, 0x06090F, 0.08);
                int rightSh = TemperatureState.lerpRgb(baseRgb, 0x06090F, 0.24);
                int a = (int) (248 * alphaFactor) << 24;
                gfx.fill(trackX, rowY, trackX + 1, rowY + 1, a | leftHi);
                gfx.fill(trackX + 1, rowY, trackX + 2, rowY + 1, a | leftMid);
                gfx.fill(trackX + 2, rowY, trackX + 4, rowY + 1, a | baseRgb);
                gfx.fill(trackX + 4, rowY, trackX + 5, rowY + 1, a | rightMid);
                gfx.fill(trackX + 5, rowY, trackX + 6, rowY + 1, a | rightSh);
            } else if (rowY < cursorY) {
                int glassRgb = TemperatureState.lerpRgb(0x1C2533, baseRgb, 0.26);
                int aGlass = (int) (208 * alphaFactor) << 24;
                gfx.fill(trackX, rowY, trackX + innerW, rowY + 1, aGlass | glassRgb);
                gfx.fill(trackX, rowY, trackX + 1, rowY + 1, ((int) (68 * alphaFactor) << 24) | 0xFFFFFF);
            } else {
                int topRgb = TemperatureState.lerpRgb(baseRgb, 0xFFFFFF, 0.62);
                int glintRgb = TemperatureState.lerpRgb(baseRgb, 0xFFFFFF, 0.90);
                int a = (int) (252 * alphaFactor) << 24;
                gfx.fill(trackX, rowY, trackX + 2, rowY + 1, a | glintRgb);
                gfx.fill(trackX + 2, rowY, trackX + 6, rowY + 1, a | topRgb);
            }
        }

        // 3. Outer & subtle inner thermometer graduation ticks
        if (TemperatureConfig.CLIENT.showScrollingRuler.get()) {
            for (int step = 280; step <= 430; step += 5) {
                double c = step / 10.0;
                double tNorm = TemperatureState.toNormalized(c);
                if (tNorm <= winMin || tNorm >= winMax) continue;
                double f = (tNorm - winMin) / Math.max(0.0001, winMax - winMin);
                int ry = (int) Math.round(innerBottom - 1 - f * (innerH - 1));
                if (ry == cursorY || ry < innerTop || ry >= innerBottom) continue;
                boolean major = (step % 10 == 0);
                int innerAlpha = (int) ((ry < cursorY ? (major ? 90 : 48) : (major ? 66 : 32)) * alphaFactor) << 24;
                if (major) {
                    gfx.fill(trackX + 4, ry, trackX + innerW, ry + 1, innerAlpha | 0xFFFFFF);
                    gfx.fill(trackX + innerW + 1, ry, trackX + innerW + 2, ry + 1, ((int) (190 * alphaFactor) << 24) | 0xC6D2E0);
                } else {
                    gfx.fill(trackX + innerW - 1, ry, trackX + innerW, ry + 1, innerAlpha | 0xFFFFFF);
                }
            }
        }

        // 4. Target pip line inside the glass
        if (TemperatureConfig.CLIENT.showTargetPip.get()) {
            double serverTarget = Double.isFinite(TemperatureData.ClientCache.serverTargetTemp)
                    ? TemperatureData.ClientCache.serverTargetTemp
                    : displayTemp;
            double targetNorm = TemperatureState.toNormalized(serverTarget);
            double pipFrac = Mth.clamp((targetNorm - winMin) / Math.max(0.0001, winMax - winMin), 0.0, 1.0);
            int pipY = Mth.clamp((int) Math.round(innerBottom - 1 - pipFrac * (innerH - 1)), innerTop, innerBottom - 1);
            if (Math.abs(pipY - cursorY) >= 2) {
                int pipRgb = TemperatureState.fromCelsius(serverTarget).getColorRgb();
                gfx.fill(trackX, pipY, trackX + innerW, pipY + 1, ((int) (160 * alphaFactor) << 24) | pipRgb);
            }
        }

        // 5. Crisp 2px outer pointer notch hugging the live liquid height
        int notchCol = ((int) (245 * alphaFactor) << 24) | 0xF2F7FF;
        gfx.fill(trackX + innerW + 1, cursorY, trackX + innerW + 3, cursorY + 1, notchCol);

        // 6. Exact 9x9 (1:1) square icon row aligned to Hunger bar (rows sh-39..sh-31, clean 2px gap above bar!)
        if (TemperatureConfig.CLIENT.showBuffBadges.get()) {
            int badgeY = Math.min(sh - 39 + yOff, innerTop - 12);
            renderSquareIcons(gfx, trackX - 1, badgeY, state, alphaFactor);
        }

        // 7. All text grouped cleanly beside the bar (no floating line across Hearts/Hotbar!)
        renderGroupedReadout(gfx, mc.font, sw, trackX + innerW + 6, innerTop + (innerH / 2), state, alphaFactor, now);
    }

    // ==================== EXACT 9x9 (1:1) SQUARE ICON SYSTEM ====================
    private static void renderSquareIcons(GuiGraphics gfx, int startX, int y, TemperatureState state, double alpha) {
        int bx = startX;
        int shown = 0;

        // Slot 1 (ALWAYS visible): Live primary state or dominant environment icon
        int envId = TemperatureData.ClientCache.envBadgeId;
        drawSquareBox(gfx, bx, y, 0x0D0F14, 0x161B24, alpha);
        drawPrimaryGlyph(gfx, bx + 1, y + 1, envId, state, alpha);
        bx += 11;
        shown++;

        // Slot 2: Active Hearth / Cozy / Refreshed / Bed Warmth (countdown bar INSIDE bottom row y+7!)
        int comfort = TemperatureData.ClientCache.comfortType;
        int comfortTicks = TemperatureData.ClientCache.comfortTicks;
        int comfortMax = Math.max(1, TemperatureData.ClientCache.comfortMaxTicks);
        if (comfort > 0 && comfortTicks > 0 && shown < 3) {
            double frac = Mth.clamp(comfortTicks / (double) comfortMax, 0.0, 1.0);
            if (comfort == 1) {
                drawSquareBoxWithBar(gfx, bx, y, 0xF2A84B, frac, alpha);
                drawFlameGlyph(gfx, bx + 2, y + 1, alpha);
            } else if (comfort == 2) {
                drawSquareBoxWithBar(gfx, bx, y, 0x4CE8D0, frac, alpha);
                drawFreshGlyph(gfx, bx + 2, y + 1, alpha);
            } else {
                drawSquareBoxWithBar(gfx, bx, y, comfort == 4 ? 0x9BD8FF : 0xE8B568, frac, alpha);
                drawRoofGlyph(gfx, bx + 2, y + 1, comfort == 4, alpha);
            }
            bx += 11;
            shown++;
        } else if (TemperatureData.ClientCache.bedWarmthTicks > 0 && shown < 3) {
            double frac = Mth.clamp(TemperatureData.ClientCache.bedWarmthTicks / 500.0, 0.0, 1.0);
            drawSquareBoxWithBar(gfx, bx, y, 0xE8A29C, frac, alpha);
            drawBedGlyph(gfx, bx + 2, y + 1, alpha);
            bx += 11;
            shown++;
        }

        // Slot 3: Stuffy / Fire Shield / Conduit / Food Buff
        if (shown < 3) {
            if (TemperatureData.ClientCache.stuffyLevel > 55) {
                double frac = Mth.clamp((TemperatureData.ClientCache.stuffyLevel - 55) / 45.0, 0.15, 1.0);
                drawSquareBoxWithBar(gfx, bx, y, 0xB8C2CC, frac, alpha);
                drawSmokeGlyph(gfx, bx + 2, y + 1, alpha);
            } else if (TemperatureData.ClientCache.fireResActive && displayTemp >= 37.6) {
                drawSquareBox(gfx, bx, y, 0x0D0F14, 0x201D14, alpha);
                drawShieldGlyph(gfx, bx + 2, y + 2, alpha);
            } else if (TemperatureData.ClientCache.conduitActive) {
                drawSquareBox(gfx, bx, y, 0x0D0F14, 0x122228, alpha);
                drawConduitGlyph(gfx, bx + 2, y + 2, alpha);
            } else if (TemperatureData.ClientCache.foodBuffKind > 0 && TemperatureData.ClientCache.foodBuffTicks > 0) {
                int kind = TemperatureData.ClientCache.foodBuffKind;
                int maxT = Math.max(1, TemperatureData.ClientCache.foodBuffMaxTicks);
                double frac = Mth.clamp(TemperatureData.ClientCache.foodBuffTicks / (double) maxT, 0.0, 1.0);
                int barCol = (kind == 2 || kind == 5) ? 0x5CE0FF : (kind == 4 ? 0xF05A3E : 0xF0B25A);
                drawSquareBoxWithBar(gfx, bx, y, barCol, frac, alpha);
                drawFoodGlyph(gfx, bx + 2, y + 1, kind, alpha);
            }
        }
    }

    private static void drawPrimaryGlyph(GuiGraphics gfx, int x, int y, int envId, TemperatureState state, double a) {
        if (envId == 1) drawLavaDropGlyph(gfx, x + 1, y + 1, a);
        else if (envId == 2) drawWaterDrop7(gfx, x + 1, y + 1, a);
        else if (envId == 3) drawWindGlyph(gfx, x + 1, y + 1, a);
        else if (envId == 4) drawLeafGlyph(gfx, x + 1, y + 1, a);
        else if (envId == 5) drawCaveGlyph(gfx, x + 1, y + 1, a);
        else if (envId == 6) drawRoofGlyph(gfx, x + 1, y + 1, false, a);
        else if (envId == 7) drawNetherGlyph(gfx, x + 1, y + 1, a);
        else if (envId == 8) drawEndGlyph(gfx, x + 1, y + 1, a);
        else {
            if (state.ordinal() <= TemperatureState.SEVERE_HYPOTHERMIA.ordinal()) {
                drawSnowflakeGlyph(gfx, x + 1, y + 1, 0xE8F8FF, a);
            } else if (state.ordinal() <= TemperatureState.CHILLY.ordinal()) {
                drawSnowflakeGlyph(gfx, x + 1, y + 1, 0x52B8FF, a);
            } else if (state.isComfortable()) {
                drawLeafGlyph(gfx, x + 1, y + 1, a);
            } else if (state.ordinal() <= TemperatureState.SWEATING.ordinal()) {
                drawSunGlyph(gfx, x + 1, y + 1, state.getColorRgb(), a);
            } else {
                drawSunGlyph(gfx, x + 1, y + 1, 0xFF3B4A, a);
            }
        }
    }

    // Strict 9x9 (1:1) rounded square box
    private static void drawSquareBox(GuiGraphics gfx, int x, int y, int borderRgb, int bgRgb, double a) {
        int out = ((int) Math.round(235 * a) << 24) | borderRgb;
        int bg = ((int) Math.round(196 * a) << 24) | bgRgb;
        gfx.fill(x + 1, y, x + 8, y + 1, out);
        gfx.fill(x + 1, y + 8, x + 8, y + 9, out);
        gfx.fill(x, y + 1, x + 1, y + 8, out);
        gfx.fill(x + 8, y + 1, x + 9, y + 8, out);
        gfx.fill(x + 1, y + 1, x + 8, y + 8, bg);
    }

    // Strict 9x9 (1:1) rounded square box with countdown bar INSIDE row y+7 (never stretched!)
    private static void drawSquareBoxWithBar(GuiGraphics gfx, int x, int y, int barRgb, double frac, double a) {
        drawSquareBox(gfx, x, y, 0x0D0F14, 0x161B24, a);
        int track = ((int) Math.round(210 * a) << 24) | 0x0A0C10;
        int fill = ((int) Math.round(248 * a) << 24) | barRgb;
        gfx.fill(x + 1, y + 7, x + 8, y + 8, track);
        int w = Math.max(1, (int) Math.round(Mth.clamp(frac, 0.0, 1.0) * 7.0));
        gfx.fill(x + 1, y + 7, x + 1 + w, y + 8, fill);
    }

    private static void drawSnowflakeGlyph(GuiGraphics gfx, int x, int y, int rgb, double a) {
        int c = ((int) (250 * a) << 24) | rgb;
        int mid = ((int) (250 * a) << 24) | 0xFFFFFF;
        gfx.fill(x + 2, y, x + 3, y + 5, c);
        gfx.fill(x, y + 2, x + 5, y + 3, c);
        gfx.fill(x + 1, y + 1, x + 2, y + 2, c);
        gfx.fill(x + 3, y + 1, x + 4, y + 2, c);
        gfx.fill(x + 1, y + 3, x + 2, y + 4, c);
        gfx.fill(x + 3, y + 3, x + 4, y + 4, c);
        gfx.fill(x + 2, y + 2, x + 3, y + 3, mid);
    }

    private static void drawSunGlyph(GuiGraphics gfx, int x, int y, int rgb, double a) {
        int ray = ((int) (245 * a) << 24) | rgb;
        int core = ((int) (252 * a) << 24) | TemperatureState.lerpRgb(rgb, 0xFFF4A8, 0.55);
        gfx.fill(x + 2, y, x + 3, y + 1, ray);
        gfx.fill(x + 2, y + 4, x + 3, y + 5, ray);
        gfx.fill(x, y + 2, x + 1, y + 3, ray);
        gfx.fill(x + 4, y + 2, x + 5, y + 3, ray);
        gfx.fill(x + 1, y + 1, x + 4, y + 4, core);
    }

    private static void drawLavaDropGlyph(GuiGraphics gfx, int x, int y, double a) {
        int rim = ((int) (248 * a) << 24) | 0xD93818;
        int core = ((int) (252 * a) << 24) | 0xFFAE24;
        gfx.fill(x + 2, y, x + 3, y + 1, rim);
        gfx.fill(x + 1, y + 1, x + 4, y + 4, rim);
        gfx.fill(x + 2, y + 4, x + 3, y + 5, rim);
        gfx.fill(x + 2, y + 2, x + 3, y + 4, core);
    }

    private static void drawWaterDrop7(GuiGraphics gfx, int x, int y, double a) {
        int body = ((int) (250 * a) << 24) | 0x2F8AF5;
        int hi = ((int) (252 * a) << 24) | 0xA6DCFF;
        gfx.fill(x + 2, y, x + 3, y + 1, hi);
        gfx.fill(x + 1, y + 1, x + 4, y + 4, body);
        gfx.fill(x + 2, y + 4, x + 3, y + 5, body);
        gfx.fill(x + 1, y + 2, x + 2, y + 3, hi);
    }

    private static void drawWindGlyph(GuiGraphics gfx, int x, int y, double a) {
        int c = ((int) (245 * a) << 24) | 0xCFE6F8;
        gfx.fill(x, y + 1, x + 4, y + 2, c);
        gfx.fill(x + 3, y, x + 4, y + 1, c);
        gfx.fill(x + 1, y + 3, x + 5, y + 4, c);
    }

    private static void drawLeafGlyph(GuiGraphics gfx, int x, int y, double a) {
        int main = ((int) (248 * a) << 24) | 0x38C962;
        int hi = ((int) (250 * a) << 24) | 0x9EF09A;
        gfx.fill(x + 1, y + 1, x + 4, y + 4, main);
        gfx.fill(x + 3, y, x + 5, y + 2, main);
        gfx.fill(x, y + 4, x + 1, y + 5, main);
        gfx.fill(x + 2, y + 1, x + 3, y + 3, hi);
    }

    private static void drawCaveGlyph(GuiGraphics gfx, int x, int y, double a) {
        int stone = ((int) (245 * a) << 24) | 0x9AA4B0;
        int dark = ((int) (240 * a) << 24) | 0x343C48;
        gfx.fill(x, y, x + 5, y + 5, stone);
        gfx.fill(x + 1, y + 2, x + 4, y + 5, dark);
        gfx.fill(x + 2, y + 1, x + 3, y + 2, dark);
    }

    private static void drawNetherGlyph(GuiGraphics gfx, int x, int y, double a) {
        int rock = ((int) (245 * a) << 24) | 0xA8322D;
        int glow = ((int) (250 * a) << 24) | 0xFF942E;
        gfx.fill(x, y, x + 5, y + 5, rock);
        gfx.fill(x + 1, y + 2, x + 4, y + 4, glow);
        gfx.fill(x + 2, y + 1, x + 3, y + 2, glow);
    }

    private static void drawEndGlyph(GuiGraphics gfx, int x, int y, double a) {
        int voidCol = ((int) (245 * a) << 24) | 0xB88CE8;
        int eye = ((int) (250 * a) << 24) | 0xE6D2FF;
        gfx.fill(x + 1, y, x + 4, y + 5, voidCol);
        gfx.fill(x, y + 1, x + 5, y + 4, voidCol);
        gfx.fill(x + 2, y + 1, x + 3, y + 4, eye);
    }

    private static void drawFlameGlyph(GuiGraphics gfx, int x, int y, double a) {
        int outer = ((int) (248 * a) << 24) | 0xEE7F32;
        int core = ((int) (252 * a) << 24) | 0xFFE68A;
        gfx.fill(x + 2, y, x + 3, y + 1, outer);
        gfx.fill(x + 1, y + 1, x + 4, y + 5, outer);
        gfx.fill(x + 2, y + 2, x + 3, y + 4, core);
    }

    private static void drawFreshGlyph(GuiGraphics gfx, int x, int y, double a) {
        int main = ((int) (248 * a) << 24) | 0x4CE8D0;
        int hi = ((int) (252 * a) << 24) | 0xC6FFF6;
        gfx.fill(x + 2, y, x + 3, y + 1, hi);
        gfx.fill(x + 1, y + 1, x + 4, y + 4, main);
        gfx.fill(x + 2, y + 4, x + 3, y + 5, main);
        gfx.fill(x + 1, y + 2, x + 2, y + 3, hi);
    }

    private static void drawRoofGlyph(GuiGraphics gfx, int x, int y, boolean snowy, double a) {
        int roof = ((int) (248 * a) << 24) | (snowy ? 0xD8ECFF : 0xD99A52);
        int wall = ((int) (240 * a) << 24) | 0x8A6238;
        int warm = ((int) (252 * a) << 24) | 0xFFE08C;
        gfx.fill(x + 2, y, x + 3, y + 1, roof);
        gfx.fill(x + 1, y + 1, x + 4, y + 2, roof);
        gfx.fill(x, y + 2, x + 5, y + 3, roof);
        gfx.fill(x + 1, y + 3, x + 4, y + 5, wall);
        gfx.fill(x + 2, y + 3, x + 3, y + 5, warm);
    }

    private static void drawBedGlyph(GuiGraphics gfx, int x, int y, double a) {
        int pillow = ((int) (250 * a) << 24) | 0xFFF3E6;
        int blanket = ((int) (248 * a) << 24) | 0xE06A6A;
        gfx.fill(x, y + 1, x + 2, y + 3, pillow);
        gfx.fill(x + 2, y + 2, x + 5, y + 4, blanket);
        gfx.fill(x, y + 3, x + 5, y + 5, blanket);
    }

    private static void drawShieldGlyph(GuiGraphics gfx, int x, int y, double a) {
        int rim = ((int) (248 * a) << 24) | 0xE6B845;
        int core = ((int) (252 * a) << 24) | 0xFFF1A8;
        gfx.fill(x, y, x + 5, y + 3, rim);
        gfx.fill(x + 1, y + 3, x + 4, y + 4, rim);
        gfx.fill(x + 2, y + 4, x + 3, y + 5, rim);
        gfx.fill(x + 1, y + 1, x + 4, y + 3, core);
    }

    private static void drawConduitGlyph(GuiGraphics gfx, int x, int y, double a) {
        int ring = ((int) (248 * a) << 24) | 0x4ED8E6;
        int core = ((int) (252 * a) << 24) | 0xE6FFFF;
        gfx.fill(x + 1, y, x + 4, y + 5, ring);
        gfx.fill(x, y + 1, x + 5, y + 4, ring);
        gfx.fill(x + 2, y + 2, x + 3, y + 3, core);
    }

    private static void drawSmokeGlyph(GuiGraphics gfx, int x, int y, double a) {
        int light = ((int) (235 * a) << 24) | 0xDCE4EE;
        int mid = ((int) (220 * a) << 24) | 0x929DA8;
        gfx.fill(x + 1, y, x + 4, y + 2, light);
        gfx.fill(x, y + 2, x + 3, y + 4, mid);
        gfx.fill(x + 2, y + 3, x + 5, y + 5, light);
    }

    private static void drawFoodGlyph(GuiGraphics gfx, int x, int y, int kind, double a) {
        int c;
        if (kind == 2) c = ((int) (250 * a) << 24) | 0x72DCFF;
        else if (kind == 4 || kind == 5) c = ((int) (250 * a) << 24) | 0xF05238;
        else c = ((int) (250 * a) << 24) | 0xF0B25A;
        int hi = ((int) (250 * a) << 24) | 0xFFF2CC;
        if (kind == 2) {
            gfx.fill(x + 1, y + 1, x + 4, y + 4, c);
            gfx.fill(x + 1, y + 1, x + 3, y + 2, hi);
        } else {
            gfx.fill(x, y + 2, x + 5, y + 4, c);
            gfx.fill(x + 1, y + 4, x + 4, y + 5, c);
            gfx.fill(x + 1, y, x + 2, y + 1, hi);
            gfx.fill(x + 3, y + 1, x + 4, y + 2, hi);
        }
    }

    // ==================== GROUPED MOBILE-SAFE READOUT ====================
    private static void renderGroupedReadout(GuiGraphics gfx, Font font, int sw, int x, int midY,
                                             TemperatureState state, double alpha, long now) {
        boolean showC = TemperatureConfig.CLIENT.showCelsius.get();
        String effectKey = TemperatureData.ClientCache.effectHintKey;
        boolean hasEffect = effectKey != null && !effectKey.isEmpty();

        boolean showName = TemperatureConfig.CLIENT.alwaysShowStageName.get()
                || state != TemperatureState.BALANCED
                || hasEffect
                || now < stageBannerUntilNanos;

        double whisperElapsed = activeWhisperStartNanos == 0L ? 99.0 : (now - activeWhisperStartNanos) / 1_000_000_000.0;
        double whisperHold = activeWhisperPriority ? 4.8 : 3.6;
        boolean showWhisper = !activeWhisperKey.isEmpty() && whisperElapsed >= 0.0 && whisperElapsed < (whisperHold + 0.6);
        double whisperFade = 1.0;
        if (showWhisper) {
            if (whisperElapsed < 0.25) whisperFade = whisperElapsed / 0.25;
            else if (whisperElapsed > whisperHold) whisperFade = 1.0 - ((whisperElapsed - whisperHold) / 0.6);
        }
        int whisperAlphaByte = (int) Math.round(Mth.clamp(whisperFade, 0.0, 1.0) * 232.0 * alpha);
        if (showWhisper && whisperAlphaByte < 8) showWhisper = false;

        String scenario = TemperatureData.ClientCache.scenarioTag;
        if (scenario == null) scenario = "";
        boolean showScenario = TemperatureConfig.CLIENT.showScenarioTag.get() && !scenario.isEmpty();

        if (!showC && !showName && !showWhisper && !showScenario) return;

        double rate = TemperatureData.ClientCache.ratePerSec;
        int arrowDir = rate > 0.012 ? 1 : (rate < -0.012 ? -1 : 0);
        String tempStr = String.format(Locale.US, "%.1f°C", displayTemp);
        String stageTitle = toTitleCase(Component.translatable(state.getHudTranslationKey()).getString());

        String stageLine = stageTitle;
        if (hasEffect) {
            String fx = Component.translatable(effectKey).getString();
            if (!fx.isEmpty()) stageLine = stageTitle + ", " + fx;
        }

        int tempAlpha = Math.max(8, (int) Math.round(252 * alpha));
        int tempColor = state.isComfortable()
                ? ((tempAlpha << 24) | 0xF5F8FC)
                : state.getColorArgb(tempAlpha);
        int stageColor = state.getColorArgb(tempAlpha);

        // Mobile-safe wrap width (scaled 0.5f -> *2 effective pixel width!)
        int availPx = Math.max(46, sw - x - 4);
        int maxHalfScaledWidth = availPx * 2;

        List<FormattedCharSequence> stageLines = showName ? font.split(Component.literal(stageLine), maxHalfScaledWidth) : null;
        int stageCount = stageLines == null ? 0 : Math.min(2, stageLines.size());

        List<FormattedCharSequence> subLines = null;
        int subColor = 0;
        if (showWhisper) {
            Component comp = Component.translatable(activeWhisperKey).withStyle(s -> s.withItalic(true));
            subLines = font.split(comp, maxHalfScaledWidth);
            subColor = (whisperAlphaByte << 24) | (activeWhisperColorRgb & 0xFFFFFF);
        } else if (showScenario) {
            subLines = font.split(Component.literal(scenario), maxHalfScaledWidth);
            subColor = (Math.max(8, (int) Math.round(212 * alpha)) << 24) | 0xC8D4E2;
        }
        int subCount = subLines == null ? 0 : Math.min(2, subLines.size());

        int totalH = (showC ? 9 : 0) + (stageCount * 5) + (stageCount > 0 && subCount > 0 ? 1 : 0) + (subCount * 5);
        int cy = midY - (totalH / 2);

        if (showC) {
            if (!TemperatureConfig.CLIENT.usePixelBitmapFont.get()) {
                gfx.drawString(font, tempStr, x, cy, tempColor, true);
                if (arrowDir != 0 && TemperatureConfig.CLIENT.showTrendArrow.get()) {
                    drawCrispChevron(gfx, x + font.width(tempStr) + 3, cy + 2, arrowDir > 0, alpha);
                }
                cy += 10;
            } else {
                PixelFont.drawShadow(gfx, tempStr, x, cy, tempColor, alpha);
                if (arrowDir != 0 && TemperatureConfig.CLIENT.showTrendArrow.get()) {
                    drawCrispChevron(gfx, x + PixelFont.measure(tempStr) + 3, cy + 1, arrowDir > 0, alpha);
                }
                cy += 7;
            }
        }

        if (stageCount > 0 && stageLines != null) {
            for (int i = 0; i < stageCount; i++) {
                FormattedCharSequence line = stageLines.get(i);
                gfx.pose().pushPose();
                gfx.pose().translate(x, cy, 0);
                gfx.pose().scale(0.5f, 0.5f, 1.0f);
                gfx.drawString(font, line, 0, 0, stageColor, true);
                gfx.pose().popPose();
                cy += 5;
            }
            if (subCount > 0) cy += 1;
        }

        if (subCount > 0 && subLines != null) {
            for (int i = 0; i < subCount; i++) {
                FormattedCharSequence line = subLines.get(i);
                gfx.pose().pushPose();
                gfx.pose().translate(x, cy, 0);
                gfx.pose().scale(0.5f, 0.5f, 1.0f);
                gfx.drawString(font, line, 0, 0, subColor, true);
                gfx.pose().popPose();
                cy += 5;
            }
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

    // Sharp 5x3 hollow chevron (^ / v) readable on mobile screens
    private static void drawCrispChevron(GuiGraphics gfx, int x, int y, boolean up, double alpha) {
        int col = ((int) (245 * alpha) << 24) | 0xEDF3FA;
        int sh = ((int) (190 * alpha) << 24) | 0x0A0D12;
        if (up) {
            gfx.fill(x + 3, y + 1, x + 4, y + 2, sh);
            gfx.fill(x + 2, y + 2, x + 3, y + 3, sh);
            gfx.fill(x + 4, y + 2, x + 5, y + 3, sh);
            gfx.fill(x + 1, y + 3, x + 2, y + 4, sh);
            gfx.fill(x + 5, y + 3, x + 6, y + 4, sh);

            gfx.fill(x + 2, y, x + 3, y + 1, col);
            gfx.fill(x + 1, y + 1, x + 2, y + 2, col);
            gfx.fill(x + 3, y + 1, x + 4, y + 2, col);
            gfx.fill(x, y + 2, x + 1, y + 3, col);
            gfx.fill(x + 4, y + 2, x + 5, y + 3, col);
        } else {
            gfx.fill(x + 1, y + 1, x + 2, y + 2, sh);
            gfx.fill(x + 5, y + 1, x + 6, y + 2, sh);
            gfx.fill(x + 2, y + 2, x + 3, y + 3, sh);
            gfx.fill(x + 4, y + 2, x + 5, y + 3, sh);
            gfx.fill(x + 3, y + 3, x + 4, y + 4, sh);

            gfx.fill(x, y, x + 1, y + 1, col);
            gfx.fill(x + 4, y, x + 5, y + 1, col);
            gfx.fill(x + 1, y + 1, x + 2, y + 2, col);
            gfx.fill(x + 3, y + 1, x + 4, y + 2, col);
            gfx.fill(x + 2, y + 2, x + 3, y + 3, col);
        }
    }

    // Optional legacy 3x5 bitmap font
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
            add('C', 3, 0b011, 0b100, 0b100, 0b100, 0b011);
        }

        private static void add(char c, int w, int r0, int r1, int r2, int r3, int r4) {
            GLYPHS.put(c, new int[]{r0, r1, r2, r3, r4});
            WIDTHS.put(c, w);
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
            int shadow = ((int) (195 * alpha) << 24) | 0x0C0E14;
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
