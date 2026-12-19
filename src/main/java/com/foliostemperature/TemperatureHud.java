package com.foliostemperature;

import com.foliostemperature.FoliosTemperature.TemperatureConfig;
import com.foliostemperature.FoliosTemperature.TemperatureData;
import com.foliostemperature.FoliosTemperature.TemperatureState;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.PlayerFaceRenderer;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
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

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * U-wrap hotbar-adjacent temperature HUD (26x22, exact Hotbar height):
 *   [ 16x16 expressive Avatar cradled inside a 54-step U-gauge ]   35.2°C -0.08
 *   Left = Cold (28.5°C) | Bottom center = Neutral (37.0°C) | Right = Hot (42.2°C)
 *                                                                   Swimming
 * Above (only when active): compact icon + metric chips + adaptive-contrast whispers.
 */
@EventBusSubscriber(modid = FoliosTemperature.MODID, value = Dist.CLIENT, bus = EventBusSubscriber.Bus.MOD)
public final class TemperatureHud {
    private static final int WRAP_W = 26;
    private static final int WRAP_H = 22;
    private static final int FACE_SIZE = 16;   // exact 2x scaling of vanilla 8x8 head texture
    private static final int U_STEPS = 54;     // 27 cold steps (left) + 27 hot steps (right)
    private static final int GAP_WRAP_TEXT = 5;

    private static double displayTemp = TemperatureState.NEUTRAL_C;
    private static long lastFrameNanos = 0L;
    private static long lastLumSampleNanos = 0L;
    private static double targetBgLum = 0.25;
    private static double smoothedBgLum = 0.25;
    private static boolean onBrightBg = false;

    private static TemperatureState lastShownState = TemperatureState.BALANCED;
    private static long stageBannerUntilNanos = 0L;

    private static long lastSeenWhisperSeq = 0L;
    private static String activeWhisperKey = "";
    private static int activeWhisperColorRgb = 0xDCE4EC;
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
        lastFrameNanos = 0L;
        lastLumSampleNanos = 0L;
        targetBgLum = 0.25;
        smoothedBgLum = 0.25;
        onBrightBg = false;
        lastShownState = TemperatureState.BALANCED;
        stageBannerUntilNanos = 0L;
        lastSeenWhisperSeq = 0L;
        activeWhisperKey = "";
        activeWhisperColorRgb = 0xDCE4EC;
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
        if (mc.player == null || mc.level == null || mc.options.hideGui) return;
        if (!TemperatureConfig.CLIENT.hudEnabled.get()) return;
        if (TemperatureData.ClientCache.received && !TemperatureData.ClientCache.serverModEnabled) return;
        if (mc.player.isCreative() || mc.player.isSpectator()) return;

        long now = System.nanoTime();
        double dt = lastFrameNanos == 0L ? 0.016 : Mth.clamp((now - lastFrameNanos) / 1_000_000_000.0, 0.001, 0.1);
        lastFrameNanos = now;

        // ---- Sample lower-right background luminance (throttled 20Hz, zero GPU readback!) ----
        if (now - lastLumSampleNanos >= 50_000_000L) {
            lastLumSampleNanos = now;
            targetBgLum = estimateLowerRightLuminance(mc);
        }
        smoothedBgLum += (targetBgLum - smoothedBgLum) * (1.0 - Math.exp(-7.0 * dt));
        // Hysteresis prevents flickering when crossing snow/dirt borders
        if (!onBrightBg && smoothedBgLum > 0.56) onBrightBg = true;
        else if (onBrightBg && smoothedBgLum < 0.48) onBrightBg = false;

        // ---- Incoming whispers ----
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

        // ---- Server-lag-immune interpolation ----
        double targetServerTemp = TemperatureData.ClientCache.serverBodyTemp;
        if (!Double.isFinite(targetServerTemp)) targetServerTemp = TemperatureState.NEUTRAL_C;
        if (!Double.isFinite(displayTemp)) displayTemp = TemperatureState.NEUTRAL_C;

        double rate = Double.isFinite(TemperatureData.ClientCache.ratePerSec) ? TemperatureData.ClientCache.ratePerSec : 0.0;
        double serverGoal = Double.isFinite(TemperatureData.ClientCache.serverTargetTemp)
                ? TemperatureData.ClientCache.serverTargetTemp
                : targetServerTemp;

        if (TemperatureData.ClientCache.received && TemperatureData.ClientCache.lastUpdateNanos > 0L) {
            double ageSec = Mth.clamp((now - TemperatureData.ClientCache.lastUpdateNanos) / 1_000_000_000.0, 0.0, 1.0);
            double predicted = targetServerTemp + rate * ageSec;
            targetServerTemp = rate >= 0.0
                    ? Math.min(predicted, Math.max(targetServerTemp, serverGoal))
                    : Math.max(predicted, Math.min(targetServerTemp, serverGoal));
        }

        displayTemp += (targetServerTemp - displayTemp) * (1.0 - Math.exp(-8.5 * dt));
        displayTemp = Mth.clamp(displayTemp, TemperatureState.MIN_DISPLAY_C - 2.0, TemperatureState.MAX_DISPLAY_C + 2.0);
        double cursorNorm = TemperatureState.toNormalized(displayTemp);
        double targetNorm = TemperatureState.toNormalized(serverGoal);

        TemperatureState state = TemperatureState.fromCelsius(displayTemp);
        if (state != lastShownState) {
            lastShownState = state;
            stageBannerUntilNanos = now + 3_200_000_000L;
        }
        boolean bannerActive = now < stageBannerUntilNanos;

        // Strong crisp opacity — never drops washed-out on bright biomes
        double alphaFactor = 1.0;
        double dangerPulse = 0.0;
        if (state.isDangerPulse()) {
            dangerPulse = 0.5 + 0.5 * Math.sin(now / 150_000_000.0);
            alphaFactor = 0.90 + 0.10 * dangerPulse;
        } else if (TemperatureConfig.CLIENT.fadeWhenBalanced.get()
                && state == TemperatureState.BALANCED
                && Math.abs(rate) < 0.015) {
            alphaFactor = 0.85;
        }

        int sw = gfx.guiWidth();
        int sh = gfx.guiHeight();
        int xOff = TemperatureConfig.CLIENT.hudXOffset.get();
        int yOff = TemperatureConfig.CLIENT.hudYOffset.get();

        int wrapX = (sw / 2) + 91 + 6 + xOff;
        int wrapY = sh - WRAP_H + yOff; // flush with 22px Hotbar Slot 9
        int textX = wrapX + WRAP_W + GAP_WRAP_TEXT;

        int stateRgb = state.getColorRgb();
        boolean isExtreme = state.isDangerPulse()
                || state.ordinal() <= TemperatureState.FREEZING.ordinal()
                || state.ordinal() >= TemperatureState.HEAT_EXHAUSTION.ordinal();
        String scenario = TemperatureData.ClientCache.scenarioTag == null ? "" : TemperatureData.ClientCache.scenarioTag;
        boolean burningNow = mc.player.isOnFire()
                || scenario.equals("On Fire") || scenario.equals("In Lava") || scenario.equals("Scorching Lava");

        // 1. Expressive 16x16 Avatar + 2. U-wrap gauge bar around left/bottom/right
        renderWrappedPortrait(gfx, mc, wrapX, wrapY, cursorNorm, targetNorm, state, stateRgb,
                dangerPulse, alphaFactor, burningNow, now);

        // 3. Crisp native-size Celsius + tiny +/- drift rate + description underneath
        renderReadout(gfx, mc.font, textX, wrapY, state, stateRgb, rate, alphaFactor, bannerActive, isExtreme, scenario);

        // 4. Meaningful icon + value chips above the HUD (hidden when nothing active)
        int chipRows = 0;
        if (TemperatureConfig.CLIENT.showBuffBadges.get()) {
            chipRows = renderStatusChips(gfx, mc.font, wrapX, wrapY - 10, state, serverGoal, rate, scenario, alphaFactor);
        }

        // 5. Whisper line stacked cleanly above chips so nothing overlaps
        int whisperY = chipRows > 0 ? wrapY - 21 : wrapY - 11;
        renderWhisper(gfx, mc.font, sw, wrapX, whisperY, now);
    }

    // ==================== 1 & 2. AVATAR + U-WRAP GAUGE ====================
    private static void renderWrappedPortrait(GuiGraphics gfx, Minecraft mc, int wx, int wy,
                                              double cursorNorm, double targetNorm,
                                              TemperatureState state, int stateRgb,
                                              double dangerPulse, double alpha,
                                              boolean burningNow, long now) {
        int shake = 0;
        if (displayTemp < 33.8 && ((now / 85_000_000L) % 2 == 0)) {
            shake = ((now / 170_000_000L) % 2 == 0) ? 1 : -1;
        }
        int x = wx + shake;
        int y = wy;

        // Subtle inner dark hairline seam around face (left, right, bottom)
        int seamCol = argb(190, alpha, onBrightBg ? 0x1E2633 : 0x0C1016);
        gfx.fill(x + 4, y + 1, x + 5, y + 18, seamCol);
        gfx.fill(x + 21, y + 1, x + 22, y + 18, seamCol);
        gfx.fill(x + 4, y + 17, x + 22, y + 18, seamCol);

        // Crisp 16x16 native 2x skin face
        int fx = x + 5;
        int fy = y + 1;
        gfx.setColor(1.0f, 1.0f, 1.0f, (float) alpha);
        PlayerFaceRenderer.draw(gfx, mc.player.getSkin(), fx, fy, FACE_SIZE);
        gfx.setColor(1.0f, 1.0f, 1.0f, 1.0f);

        // Subtle expressive overlays on/around the face (never hides dark skins!)
        renderAvatarExpressions(gfx, fx, fy, state, stateRgb, dangerPulse, alpha, burningNow, now);

        // U-shaped outer rim (soft slate; shifts to pulsing danger color when extreme or burning)
        int rimBase = onBrightBg ? 0x2A3442 : 0x202A38;
        int rimRgb = burningNow
                ? TemperatureState.lerpRgb(0x6E2010, 0xFF8C2A, 0.55 + 0.45 * Math.sin(now / 95_000_000.0))
                : (state.isDangerPulse()
                ? TemperatureState.lerpRgb(rimBase, stateRgb, 0.55 + 0.35 * dangerPulse)
                : (!state.isComfortable() ? TemperatureState.lerpRgb(rimBase, stateRgb, 0.35) : rimBase));
        int rimCol = argb(onBrightBg ? 230 : 215, alpha, rimRgb);

        // Open-top U outer border silhouette (smooth rounded bottom corners)
        gfx.fill(x + 1, y, x + 4, y + 1, rimCol);            // top-left cap
        gfx.fill(x + 22, y, x + 25, y + 1, rimCol);          // top-right cap
        gfx.fill(x, y + 1, x + 1, y + 18, rimCol);           // left outer
        gfx.fill(x + 25, y + 1, x + 26, y + 18, rimCol);     // right outer
        gfx.fill(x + 1, y + 18, x + 2, y + 20, rimCol);      // bottom-left curve
        gfx.fill(x + 24, y + 18, x + 25, y + 20, rimCol);    // bottom-right curve
        gfx.fill(x + 2, y + 20, x + 3, y + 21, rimCol);      // bottom-left inner step
        gfx.fill(x + 23, y + 20, x + 24, y + 21, rimCol);    // bottom-right inner step
        gfx.fill(x + 3, y + 21, x + 23, y + 22, rimCol);     // bottom outer edge

        // 54-step U-gauge: index 0 (left-top cold) -> 26.5 (bottom-center neutral) -> 53 (right-top hot)
        double centerIdx = (U_STEPS - 1) * 0.5;
        int cursorIdx = Mth.clamp((int) Math.round(cursorNorm * (U_STEPS - 1)), 0, U_STEPS - 1);
        int targetIdx = Mth.clamp((int) Math.round(targetNorm * (U_STEPS - 1)), 0, U_STEPS - 1);

        int loLit, hiLit;
        if (Math.abs(cursorIdx - centerIdx) <= 1.5) {
            // Balanced cradle glows gently across the bottom center
            loLit = 25;
            hiLit = 28;
        } else if (cursorIdx < centerIdx) {
            loLit = cursorIdx;
            hiLit = 27;
        } else {
            loLit = 26;
            hiLit = cursorIdx;
        }

        int trackBase = onBrightBg ? 0x263140 : 0x111720;
        for (int i = 0; i < U_STEPS; i++) {
            double norm = i / (double) (U_STEPS - 1);
            int gradRgb = TemperatureState.sampleMasterGradient(norm);
            boolean lit = (i >= loLit && i <= hiLit);
            if (lit) {
                int midRgb = TemperatureState.lerpRgb(gradRgb, 0xFFFFFF, 0.24);
                int edgeRgb = TemperatureState.lerpRgb(gradRgb, 0x05080D, 0.16);
                drawUStep(gfx, x, y, i, argb(252, alpha, gradRgb), argb(255, alpha, midRgb), argb(248, alpha, edgeRgb));
            } else {
                int unlitRgb = TemperatureState.lerpRgb(trackBase, gradRgb, 0.22);
                int unlitCol = argb(onBrightBg ? 200 : 185, alpha, unlitRgb);
                drawUStep(gfx, x, y, i, unlitCol, unlitCol, unlitCol);
            }
        }

        // Subtle neutral 37.0°C center notch right on the bottom rim
        int notchCol = argb(230, alpha, onBrightBg ? 0x1E6E3E : 0xB8F5C8);
        gfx.fill(x + 12, y + 21, x + 14, y + 22, notchCol);

        // Faint target drift pip on outer edge when moving noticeably toward a different target
        if (TemperatureConfig.CLIENT.showTargetPip.get() && Math.abs(targetIdx - cursorIdx) >= 2) {
            drawUOuterPip(gfx, x, y, targetIdx, argb(220, alpha, onBrightBg ? 0x101824 : 0xFFFFFF));
        }

        // Crisp live cursor marker (bright bar + subtle 1px outer nub so exact spot pops instantly)
        int curCore = argb(255, alpha, onBrightBg ? 0xFFFFFF : 0xFFFFFF);
        int curEdge = argb(255, alpha, stateRgb);
        drawUStep(gfx, x, y, cursorIdx, curEdge, curCore, curCore);
        drawUOuterPip(gfx, x, y, cursorIdx, curCore);
    }

    private static void renderAvatarExpressions(GuiGraphics gfx, int fx, int fy,
                                                TemperatureState state, int stateRgb,
                                                double dangerPulse, double alpha,
                                                boolean burningNow, long now) {
        // 1. Subtle skin wash only at meaningful extremes (keeps dark skins clear)
        if (burningNow) {
            int heatWash = (int) (32 + 24 * Math.sin(now / 90_000_000.0));
            gfx.fill(fx, fy, fx + FACE_SIZE, fy + FACE_SIZE, argb(heatWash, alpha, 0xFF5A18));
        } else if (displayTemp < 35.0) {
            double coldFrac = Mth.clamp((35.0 - displayTemp) / 5.5, 0.0, 1.0);
            gfx.fill(fx, fy, fx + FACE_SIZE, fy + FACE_SIZE, argb((int) (18 + 30 * coldFrac), alpha, 0x4DA8FF));
        } else if (displayTemp >= 38.6) {
            double hotFrac = Mth.clamp((displayTemp - 38.6) / 3.0, 0.0, 1.0);
            gfx.fill(fx, fy, fx + FACE_SIZE, fy + FACE_SIZE, argb((int) (16 + 26 * hotFrac + 12 * dangerPulse), alpha, 0xFF4B2B));
        }

        // 2. Frost crystals creeping in from inner corners when chilly/freezing
        if (displayTemp < 36.0) {
            double frost = Mth.clamp((36.0 - displayTemp) / 5.0, 0.0, 1.0);
            int frostCol = argb((int) (115 + 125 * frost), alpha, 0xDCF5FF);
            int frostDim = argb((int) (75 + 90 * frost), alpha, 0x8AD4FF);
            // Four 1px inner corners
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
        }

        // 3. Animated frost breath puff drifting off lower cheek when shivering / freezing
        if (displayTemp < 34.8) {
            int phase = (int) ((now / 360_000_000L) % 6);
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

        // 4. Animated sweat droplets sliding down the temple/cheek when sweating or overheating
        if (displayTemp >= 39.0) {
            int step = (int) ((now / (displayTemp >= 40.5 ? 210_000_000L : 310_000_000L)) % 6);
            int dy = Math.min(step, 4);
            int dropAlpha = step >= 5 ? 90 : 235;
            // Right temple glossy sweat drop
            int sx = fx + 13;
            int sy = fy + 2 + dy;
            gfx.fill(sx, sy, sx + 2, sy + 2, argb(dropAlpha, alpha, 0x52B8FF));
            gfx.fill(sx, sy + 2, sx + 1, sy + 3, argb(dropAlpha, alpha, 0x3A98F0));
            gfx.fill(sx, sy, sx + 1, sy + 1, argb(dropAlpha, alpha, 0xDCF5FF)); // highlight bead

            // Second cheek drop at Heatstroke+
            if (displayTemp >= 40.6) {
                int step2 = (step + 3) % 6;
                int dy2 = Math.min(step2, 4);
                int a2 = step2 >= 5 ? 80 : 215;
                gfx.fill(fx + 1, fy + 4 + dy2, fx + 2, fy + 6 + dy2, argb(a2, alpha, 0x62C8FF));
            }
        }

        // 5. Animated flame wisps licking up bottom corners when actually burning / in lava
        if (burningNow) {
            int f1 = (int) ((now / 120_000_000L) % 3);
            int f2 = (int) (((now / 100_000_000L) + 1) % 3);
            drawMiniFlame(gfx, fx + 1, fy + 13 - f1, alpha);
            drawMiniFlame(gfx, fx + 12, fy + 13 - f2, alpha);
        } else if (displayTemp >= 40.8) {
            // Heat shimmer ember rising gently at Heatstroke
            int rise = (int) ((now / 260_000_000L) % 5);
            gfx.fill(fx + 3 + (rise % 2), fy + 2 - Math.min(rise, 2), fx + 4 + (rise % 2), fy + 3 - Math.min(rise, 2),
                    argb(200 - rise * 35, alpha, 0xFFB84D));
        }

        // 6. Wet water sheen beads along bottom edge (distinct from heat sweat)
        if (TemperatureData.ClientCache.wetness > 0.25 && displayTemp < 39.0) {
            int wb = (int) ((now / 420_000_000L) % 2);
            gfx.fill(fx + 2, fy + 14 + wb, fx + 3, fy + 15 + wb, argb(210, alpha, 0x62C2FF));
            gfx.fill(fx + 12, fy + 15 - wb, fx + 13, fy + 16 - wb, argb(210, alpha, 0x48A6F5));
        }

        // 7. Gentle comfort sparkle in upper-left corner (Hearth gold / Refreshed aqua)
        int comfort = TemperatureData.ClientCache.comfortType;
        if (comfort > 0 && TemperatureData.ClientCache.comfortTicks > 0 && !burningNow && !state.isDangerPulse()) {
            int pulse = (int) (130 + 95 * (0.5 + 0.5 * Math.sin(now / 380_000_000.0)));
            int spRgb = (comfort == 2) ? 0x6EF2DF : (comfort == 4 ? 0xB8E6FF : 0xFFD478);
            gfx.fill(fx + 1, fy + 1, fx + 2, fy + 2, argb(pulse, alpha, spRgb));
        }
    }

    private static void drawMiniFlame(GuiGraphics gfx, int x, int y, double alpha) {
        gfx.fill(x + 1, y, x + 2, y + 1, argb(235, alpha, 0xFF7020));
        gfx.fill(x, y + 1, x + 3, y + 3, argb(245, alpha, 0xFF9428));
        gfx.fill(x + 1, y + 2, x + 2, y + 3, argb(255, alpha, 0xFFE866));
    }

    /** Paints one 3px-thick slice along the 54-step symmetric U-path. */
    private static void drawUStep(GuiGraphics gfx, int wx, int wy, int idx, int coreCol, int midCol, int edgeCol) {
        if (idx <= 16) {
            int row = 1 + idx;
            gfx.fill(wx + 1, wy + row, wx + 2, wy + row + 1, edgeCol);
            gfx.fill(wx + 2, wy + row, wx + 3, wy + row + 1, midCol);
            gfx.fill(wx + 3, wy + row, wx + 4, wy + row + 1, coreCol);
        } else if (idx == 17) {
            gfx.fill(wx + 2, wy + 18, wx + 4, wy + 20, coreCol);
            gfx.fill(wx + 3, wy + 20, wx + 4, wy + 21, edgeCol);
            gfx.fill(wx + 2, wy + 18, wx + 3, wy + 19, midCol);
        } else if (idx <= 35) {
            int col = 4 + (idx - 18);
            gfx.fill(wx + col, wy + 18, wx + col + 1, wy + 19, coreCol);
            gfx.fill(wx + col, wy + 19, wx + col + 1, wy + 20, midCol);
            gfx.fill(wx + col, wy + 20, wx + col + 1, wy + 21, edgeCol);
        } else if (idx == 36) {
            gfx.fill(wx + 22, wy + 18, wx + 24, wy + 20, coreCol);
            gfx.fill(wx + 22, wy + 20, wx + 23, wy + 21, edgeCol);
            gfx.fill(wx + 23, wy + 18, wx + 24, wy + 19, midCol);
        } else {
            int row = 17 - (idx - 37);
            gfx.fill(wx + 22, wy + row, wx + 23, wy + row + 1, coreCol);
            gfx.fill(wx + 23, wy + row, wx + 24, wy + row + 1, midCol);
            gfx.fill(wx + 24, wy + row, wx + 25, wy + row + 1, edgeCol);
        }
    }

    /** Places a crisp 1px outer pip on the U-rim for live cursor or target drift goal. */
    private static void drawUOuterPip(GuiGraphics gfx, int wx, int wy, int idx, int col) {
        if (idx <= 16) {
            gfx.fill(wx, wy + 1 + idx, wx + 1, wy + 2 + idx, col);
        } else if (idx == 17) {
            gfx.fill(wx + 1, wy + 19, wx + 2, wy + 20, col);
        } else if (idx <= 35) {
            int c = 4 + (idx - 18);
            gfx.fill(wx + c, wy + 21, wx + c + 1, wy + 22, col);
        } else if (idx == 36) {
            gfx.fill(wx + 24, wy + 19, wx + 25, wy + 20, col);
        } else {
            gfx.fill(wx + 25, wy + 17 - (idx - 37), wx + 26, wy + 18 - (idx - 37), col);
        }
    }

    // ==================== 3. CRISP READOUT + +/- DRIFT ====================
    private static void renderReadout(GuiGraphics gfx, Font font, int tx, int wrapY, TemperatureState state,
                                      int stateRgb, double rate, double alpha, boolean banner,
                                      boolean isExtreme, String scenario) {
        int nextY = wrapY + 2;

        if (TemperatureConfig.CLIENT.showCelsius.get()) {
            String temp = String.format(Locale.ROOT, "%.1f\u00B0C", displayTemp);
            int tempRgb;
            if (onBrightBg) {
                tempRgb = state.isComfortable()
                        ? 0x131B26
                        : darkenForSnow(stateRgb, isExtreme ? 0.62 : 0.48);
            } else {
                tempRgb = state.isComfortable()
                        ? 0xFFFFFF
                        : TemperatureState.lerpRgb(0xFFFFFF, stateRgb, isExtreme ? 0.55 : 0.32);
            }
            drawAdaptiveText(gfx, font, temp, tx, nextY, tempRgb, alpha);

            // Tiny +/- drift number (replaces trend arrow; hides when steady)
            if (TemperatureConfig.CLIENT.showTrendArrow.get() && Math.abs(rate) >= 0.01) {
                boolean rising = rate > 0.0;
                double abs = Math.abs(rate);
                String delta = String.format(Locale.ROOT, abs < 0.10 ? "%+.2f" : "%+.1f", rate);
                int deltaRgb = onBrightBg
                        ? (rising ? 0x8F3C00 : 0x0C4F82)
                        : (rising ? 0xFFB266 : 0x7AD8FF);
                int dx = tx + font.width(temp) + 3;
                gfx.pose().pushPose();
                gfx.pose().translate(dx, nextY + 1.5f, 0.0f);
                gfx.pose().scale(0.75f, 0.75f, 1.0f);
                drawAdaptiveText(gfx, font, delta, 0, 0, deltaRgb, alpha);
                gfx.pose().popPose();
            }

            nextY = wrapY + 12;
        }

        boolean showStage = isExtreme || banner || TemperatureConfig.CLIENT.alwaysShowStageName.get();
        boolean hasScenario = TemperatureConfig.CLIENT.showScenarioTag.get() && !scenario.isEmpty();

        Component label;
        int labelRgb;
        if (showStage || !hasScenario) {
            label = Component.translatable(state.getHudTranslationKey());
            if (onBrightBg) {
                labelRgb = (isExtreme || banner) ? darkenForSnow(stateRgb, 0.58) : 0x263140;
            } else {
                labelRgb = (isExtreme || banner) ? TemperatureState.lerpRgb(stateRgb, 0xFFFFFF, 0.25) : 0xD8E0E8;
            }
        } else {
            label = Component.literal(scenario);
            labelRgb = onBrightBg ? 0x263140 : 0xD8E0E8;
        }
        drawAdaptiveText(gfx, font, label, tx, nextY, labelRgb, alpha);
    }

    // ==================== 4. INFORMATIVE ICON + VALUE CHIPS ====================
    private record StatusChip(String[] icon, int iconRgb, int accentRgb, String label) {}

    private static int renderStatusChips(GuiGraphics gfx, Font font, int startX, int y,
                                         TemperatureState state, double serverGoal, double rate,
                                         String scenario, double alpha) {
        List<StatusChip> chips = new ArrayList<>(4);
        boolean activelyWarming = serverGoal >= 36.2 && rate > 0.02;
        boolean activelyCooling = serverGoal <= 37.8 && rate < -0.02;
        int comfort = TemperatureData.ClientCache.comfortType;
        boolean cozyHearth = (comfort == 3 || comfort == 4) && TemperatureData.ClientCache.comfortTicks > 0;

        // Real penalty / drain metrics first (matches FoliosTemperature.java exact formulas!)
        if (state == TemperatureState.CRITICAL_HYPOTHERMIA
                || (state == TemperatureState.CRITICAL_HYPERTHERMIA && !TemperatureData.ClientCache.fireResActive)) {
            chips.add(new StatusChip(ICON_HEART, 0xFF4C5E, 0xFF9AA5, "Hurt"));
        }
        if (displayTemp < 32.8 || displayTemp >= 40.8) {
            chips.add(new StatusChip(ICON_BROKEN_HEART, 0xF05868, 0xFFBAC2, "-50%"));
        }
        if (state.ordinal() <= TemperatureState.SHIVERING.ordinal() && !activelyWarming && !cozyHearth) {
            // 0.010f exhaustion/tick = 0.20/s = 1 food point (half-drumstick) per 20s
            chips.add(new StatusChip(ICON_DRUMSTICK, 0xC97A4A, 0xF5D8B8, "-1/20s"));
        } else if (state.ordinal() >= TemperatureState.SWEATING.ordinal() && !activelyCooling) {
            // 0.006f exhaustion/tick = 0.12/s = 1 food point (half-drumstick) per 33s
            chips.add(new StatusChip(ICON_DRUMSTICK, 0xC97A4A, 0xF5D8B8, "-1/33s"));
        }
        if (state.ordinal() <= TemperatureState.HYPOTHERMIA.ordinal()) {
            chips.add(new StatusChip(ICON_BOOT, 0x7BC4FF, 0xCFEAFF, "Slow"));
        } else if (state.ordinal() >= TemperatureState.HEAT_EXHAUSTION.ordinal()) {
            chips.add(new StatusChip(ICON_SWORD, 0xFFA25A, 0xFFE0B8, "Weak"));
        }

        // Useful situational values (no redundant "Indoors" / "Swimming" icon!)
        if (TemperatureData.ClientCache.stuffyLevel > 55) {
            String sLabel = TemperatureData.ClientCache.stuffyLevel > 72 ? "Vent" : "Stuffy";
            chips.add(new StatusChip(ICON_SMOKE, 0xC0CCD8, 0xE2E8F0, sLabel));
        }
        if (TemperatureData.ClientCache.fireResActive && displayTemp >= 37.6) {
            chips.add(new StatusChip(ICON_SHIELD, 0xFF9436, 0xFFD4A0, "Ward"));
        } else if (TemperatureData.ClientCache.conduitActive) {
            chips.add(new StatusChip(ICON_SHIELD, 0x5CE0FF, 0xC8F6FF, "Calm"));
        }
        if ((comfort == 1 || cozyHearth) && TemperatureData.ClientCache.comfortTicks > 0) {
            chips.add(new StatusChip(ICON_HEART, 0xFF8A5C, 0xFFD4B0, "+1HP/4s"));
        } else if (comfort == 2 && TemperatureData.ClientCache.comfortTicks > 0) {
            chips.add(new StatusChip(ICON_SHIELD, 0x52E8D0, 0xC4FFF5, "Fresh"));
        }
        int wetPct = (int) Math.round(Mth.clamp(TemperatureData.ClientCache.wetness, 0.0, 1.0) * 100.0);
        boolean inSwimTag = scenario.contains("Swim") || scenario.equals("Cooling Dip");
        if (wetPct >= 15 && !inSwimTag) {
            chips.add(new StatusChip(ICON_DROPLET, 0x52B4FF, 0xC6E8FF, wetPct + "%"));
        }
        int foodKind = TemperatureData.ClientCache.foodBuffKind;
        if (foodKind > 0 && TemperatureData.ClientCache.foodBuffTicks > 0) {
            String fLabel = switch (foodKind) {
                case 1 -> "Hot";
                case 2, 5 -> "Cool";
                case 4 -> "Spicy";
                default -> "Meal";
            };
            int fCol = (foodKind == 2 || foodKind == 5) ? 0x5CE0FF : (foodKind == 4 ? 0xF06842 : 0xF0B85A);
            chips.add(new StatusChip(ICON_BOWL, fCol, 0xF5E6CC, fLabel));
        }

        if (chips.isEmpty()) return 0;

        int x = startX;
        int shown = Math.min(3, chips.size());
        for (int i = 0; i < shown; i++) {
            StatusChip chip = chips.get(i);
            int iconRgb = onBrightBg ? darkenForSnow(chip.iconRgb(), 0.55) : chip.iconRgb();
            int textRgb = onBrightBg ? 0x1A2430 : chip.accentRgb();

            // Tiny soft pill backing only behind the 7x7 icon so the shape reads clearly
            int bgCol = onBrightBg ? argb(95, alpha, 0xFFFFFF) : argb(120, alpha, 0x0E141D);
            gfx.fill(x + 1, y, x + 6, y + 7, bgCol);
            gfx.fill(x, y + 1, x + 7, y + 6, bgCol);
            drawMask(gfx, x + 1, y + 1, chip.icon(), argb(252, alpha, iconRgb));

            // Crisp compact value right next to icon (0.78f keeps it tidy and tight)
            float sc = 0.78f;
            gfx.pose().pushPose();
            gfx.pose().translate(x + 8.5f, y + 1.0f, 0.0f);
            gfx.pose().scale(sc, sc, 1.0f);
            drawAdaptiveText(gfx, font, chip.label(), 0, 0, textRgb, alpha);
            gfx.pose().popPose();

            x += 9 + Math.round(font.width(chip.label()) * sc) + 5;
        }
        return 1;
    }

    // ==================== 5. WHISPERS ====================
    private static void renderWhisper(GuiGraphics gfx, Font font, int sw, int x, int y, long now) {
        if (activeWhisperKey.isEmpty()) return;
        double elapsed = (now - activeWhisperStartNanos) / 1_000_000_000.0;
        double dur = activeWhisperPriority ? 6.0 : 4.0;
        if (elapsed >= dur) return;
        double fade = Math.min(Mth.clamp(elapsed / 0.2, 0.0, 1.0), Mth.clamp(dur - elapsed, 0.0, 1.0));
        if (fade <= 0.02) return;

        Component text = Component.translatable(activeWhisperKey);
        int w = font.width(text);
        int wx = Mth.clamp(Math.min(x, sw - 4 - w), 2, Math.max(2, sw - 4 - w));
        int color = onBrightBg ? darkenForSnow(activeWhisperColorRgb, 0.56) : activeWhisperColorRgb;
        drawAdaptiveText(gfx, font, text, wx, y, color, fade);
    }

    // ==================== ADAPTIVE LUMINANCE SAMPLER ====================
    private static double estimateLowerRightLuminance(Minecraft mc) {
        ClientLevel level = mc.level;
        if (level == null || mc.player == null) return 0.25;
        if (mc.player.isEyeInFluid(FluidTags.WATER)) return 0.22; // ocean blue stays dark/readable for white text
        if (mc.player.isEyeInFluid(FluidTags.LAVA)) return 0.35;

        Vec3 eye = mc.player.getEyePosition(1.0f);
        float yaw = mc.player.getYRot();
        float pitch = mc.player.getXRot();
        boolean nightVision = mc.player.hasEffect(MobEffects.NIGHT_VISION);
        int skyDarken = level.getSkyDarken();
        double rainDim = 1.0 - level.getRainLevel(1.0f) * 0.25;

        // 3 rays angled toward the lower-right HUD region behind Hotbar Slot 9
        float[][] offsets = {{14.0f, 15.0f}, {22.0f, 9.0f}, {9.0f, 22.0f}};
        double sum = 0.0;
        for (float[] off : offsets) {
            Vec3 dir = Vec3.directionFromRotation(Mth.clamp(pitch + off[1], -89.0f, 89.0f), yaw + off[0]);
            Vec3 end = eye.add(dir.scale(18.0));
            BlockHitResult hit = level.clip(new ClipContext(eye, end, ClipContext.Block.VISUAL, ClipContext.Fluid.ANY, mc.player));

            if (hit.getType() == HitResult.Type.BLOCK) {
                BlockPos pos = hit.getBlockPos();
                if (!level.isLoaded(pos)) {
                    sum += 0.25;
                    continue;
                }
                BlockState bs = level.getBlockState(pos);
                int mapCol = bs.getMapColor(level, pos).col;
                double baseLum = mapCol == 0 ? 0.30 : relativeLuminance(mapCol);

                BlockPos litPos = pos.relative(hit.getDirection());
                int skyL = level.getBrightness(LightLayer.SKY, litPos);
                int blkL = level.getBrightness(LightLayer.BLOCK, litPos);
                double effLight = Math.max(0.0, Math.max(skyL - skyDarken, blkL)) / 15.0;
                if (nightVision) effLight = Math.max(effLight, 0.85);
                if (level.dimension() == net.minecraft.world.level.Level.OVERWORLD && skyL > 4) effLight *= rainDim;
                sum += baseLum * (0.10 + 0.90 * effLight);
            } else {
                // Open sky in lower-right
                if (level.dimension() == net.minecraft.world.level.Level.NETHER) sum += 0.22;
                else if (level.dimension() == net.minecraft.world.level.Level.END) sum += 0.10;
                else {
                    double daySky = Mth.clamp((15.0 - skyDarken) / 15.0, 0.05, 1.0) * rainDim;
                    sum += 0.72 * daySky;
                }
            }
        }
        return Mth.clamp(sum / offsets.length, 0.0, 1.0);
    }

    private static double relativeLuminance(int rgb) {
        double r = ((rgb >> 16) & 0xFF) / 255.0;
        double g = ((rgb >> 8) & 0xFF) / 255.0;
        double b = (rgb & 0xFF) / 255.0;
        return 0.2126 * r + 0.7152 * g + 0.0722 * b;
    }

    private static int darkenForSnow(int rgb, double factor) {
        return TemperatureState.lerpRgb(rgb, 0x0B121C, factor);
    }

    // ==================== HELPERS ====================
    /** Single crisp adaptive drop shadow (dark shadow on normal views; light sheen on daylight snow). */
    private static void drawAdaptiveText(GuiGraphics gfx, Font font, String text, int x, int y, int rgb, double alpha) {
        int shadowCol = onBrightBg ? argb(95, alpha, 0xFFFFFF) : argb(160, alpha, 0x05080D);
        gfx.drawString(font, text, x + 1, y + 1, shadowCol, false);
        gfx.drawString(font, text, x, y, argb(255, alpha, rgb), false);
    }

    private static void drawAdaptiveText(GuiGraphics gfx, Font font, Component text, int x, int y, int rgb, double alpha) {
        int shadowCol = onBrightBg ? argb(95, alpha, 0xFFFFFF) : argb(160, alpha, 0x05080D);
        gfx.drawString(font, text, x + 1, y + 1, shadowCol, false);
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

    // Crisp 5x5 pixel icon masks (zero external textures)
    private static final String[] ICON_DRUMSTICK = {
            ".###.",
            "####.",
            "###..",
            "..#..",
            "...##"
    };
    private static final String[] ICON_HEART = {
            ".#.#.",
            "#####",
            "#####",
            ".###.",
            "..#.."
    };
    private static final String[] ICON_BROKEN_HEART = {
            ".#.#.",
            "##.##",
            "#.#.#",
            ".#.#.",
            "..#.."
    };
    private static final String[] ICON_BOOT = {
            ".##..",
            ".##..",
            ".##..",
            ".####",
            ".####"
    };
    private static final String[] ICON_SWORD = {
            "...##",
            "..##.",
            "#.##.",
            ".##..",
            "#..#."
    };
    private static final String[] ICON_DROPLET = {
            "..#..",
            ".###.",
            "#####",
            "#####",
            ".###."
    };
    private static final String[] ICON_SHIELD = {
            "#####",
            "#####",
            "#####",
            ".###.",
            "..#.."
    };
    private static final String[] ICON_SMOKE = {
            "..##.",
            ".###.",
            "##...",
            ".###.",
            ".##.."
    };
    private static final String[] ICON_BOWL = {
            ".#.#.",
            ".....",
            "#####",
            "#####",
            ".###."
    };
}
