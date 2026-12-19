package com.foliostemperature;

import com.foliostemperature.FoliosTemperature.TemperatureConfig;
import com.foliostemperature.FoliosTemperature.TemperatureData;
import com.foliostemperature.FoliosTemperature.TemperatureState;
import net.minecraft.client.AttackIndicatorStatus;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.PlayerFaceRenderer;
import net.minecraft.client.resources.DefaultPlayerSkin;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.HumanoidArm;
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
 * Temperature HUD.
 *  - player head (vanilla PlayerFaceRenderer, safe fallback)
 *  - one full-range thermometer bar with comfort-window brackets + pointer
 *  - readout (outlined text so it stays readable on snow / sky / dark caves)
 *  - effect row above the readout: code-drawn 9x9 icons (no texture files, so no missing-texture squares)
 */
@EventBusSubscriber(modid = FoliosTemperature.MODID, value = Dist.CLIENT, bus = EventBusSubscriber.Bus.MOD)
public final class TemperatureHud {
    private static double displayTemp = TemperatureState.NEUTRAL_C;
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
        // only ever show OUR temperature, never while the camera is somebody else
        if (mc.getCameraEntity() != mc.player) return;
        if (!TemperatureConfig.CLIENT.hudEnabled.get()) return;
        if (TemperatureData.ClientCache.received && !TemperatureData.ClientCache.serverModEnabled) return;
        if (mc.player.isCreative() || mc.player.isSpectator()) return;

        long now = System.nanoTime();
        double dt = lastFrameNanos == 0L ? 0.016 : Mth.clamp((now - lastFrameNanos) / 1_000_000_000.0, 0.001, 0.1);
        lastFrameNanos = now;

        // ---- whisper packets ----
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

        // ---- server-lag-immune interpolation ----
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

        TemperatureState state = TemperatureState.fromCelsius(displayTemp);
        if (state != lastShownState) {
            lastShownState = state;
            stageBannerUntilNanos = now + 3_500_000_000L;
        }
        boolean bannerActive = now < stageBannerUntilNanos;
        double rate = Double.isFinite(TemperatureData.ClientCache.ratePerSec) ? TemperatureData.ClientCache.ratePerSec : 0.0;

        double alphaFactor = 1.0;
        double dangerPulse = 0.0;
        if (state.isDangerPulse()) {
            dangerPulse = 0.5 + 0.5 * Math.sin(now / 150_000_000.0);
            alphaFactor = 0.86 + 0.14 * dangerPulse;
        } else if (TemperatureConfig.CLIENT.fadeWhenBalanced.get()
                && state == TemperatureState.BALANCED && Math.abs(rate) < 0.015) {
            alphaFactor = 0.62;
        }
        int stateRgb = state.getColorRgb();

        // ---- layout (stays out of the way of the offhand slot / hotbar attack indicator) ----
        int sw = gfx.guiWidth();
        int sh = gfx.guiHeight();
        int x0 = (sw / 2) + 91 + 6 + TemperatureConfig.CLIENT.hudXOffset.get();
        if (mc.options.mainHand().get() == HumanoidArm.LEFT) {
            if (!mc.player.getOffhandItem().isEmpty()) x0 += 34;
        } else if (mc.options.attackIndicator().get() == AttackIndicatorStatus.HOTBAR) {
            x0 += 22;
        }
        int yOff = TemperatureConfig.CLIENT.hudYOffset.get();
        int y0 = sh - 22 + yOff;                       // top of hotbar row
        int barH = Mth.clamp(TemperatureConfig.CLIENT.barHeight.get(), 22, 60);
        int barBottom = sh + yOff;
        int barTop = barBottom - barH;

        // 1. head (unchanged look: shiver + tint)
        int shake = 0;
        if (displayTemp < 33.5 && ((now / 90_000_000L) % 2 == 0)) {
            shake = ((now / 180_000_000L) % 2 == 0) ? 1 : -1;
        }
        int hx = x0 + shake;
        int hy = y0 + 3;
        drawHead(gfx, mc, hx, hy, alphaFactor);
        double glaze = 30.0 + 22.0 * dangerPulse;
        gfx.fill(hx, hy, hx + 16, hy + 16, argb((int) glaze, alphaFactor, stateRgb));

        // 2. thermometer
        int barX = x0 + 19;
        int barW = 9;
        drawBar(gfx, barX, barTop, barW, barH, cursorNorm, state, stateRgb, alphaFactor, dangerPulse);

        // 3. readout
        int textX = barX + barW + 6;
        renderReadout(gfx, mc.font, textX, y0, state, stateRgb, alphaFactor, bannerActive, rate);

        // 4. effect row (debuffs + buffs) or scenario tag when nothing is active
        if (TemperatureConfig.CLIENT.showBuffBadges.get()) {
            renderEffectRow(gfx, mc.font, textX, y0 - 13, state, stateRgb, alphaFactor);
        }

        // 5. flavor whisper
        renderWhisper(gfx, mc.font, sw, x0, y0 - 26, now);
    }

    // ==================== HEAD ====================
    private static void drawHead(GuiGraphics gfx, Minecraft mc, int x, int y, double alpha) {
        gfx.setColor(1.0f, 1.0f, 1.0f, (float) alpha);
        try {
            PlayerFaceRenderer.draw(gfx, mc.player.getSkin(), x, y, 16);
        } catch (Throwable t) {
            try {
                PlayerFaceRenderer.draw(gfx, DefaultPlayerSkin.get(mc.player.getUUID()), x, y, 16);
            } catch (Throwable ignored) {
                gfx.fill(x, y, x + 16, y + 16, argb(255, alpha, 0x8A6A4A));
            }
        } finally {
            gfx.setColor(1.0f, 1.0f, 1.0f, 1.0f);
        }
    }

    // ==================== THERMOMETER ====================
    private static void drawBar(GuiGraphics gfx, int barX, int barTop, int w, int h, double cursorNorm,
                                TemperatureState state, int stateRgb, double alpha, double dangerPulse) {
        int outlineRgb = state.isDangerPulse()
                ? TemperatureState.lerpRgb(0x0B0E14, stateRgb, 0.58 * dangerPulse)
                : 0x0B0E14;
        gfx.fill(barX, barTop, barX + w, barTop + h, argb(240, alpha, outlineRgb));

        // inset glass (dark top/left, lighter bottom/right, like vanilla slots)
        int ix0 = barX + 1, ix1 = barX + w - 1, iy0 = barTop + 1, iy1 = barTop + h - 1;
        gfx.fill(ix0, iy0, ix1, iy1, argb(225, alpha, 0x1A1D24));
        gfx.fill(ix0, iy0, ix1, iy0 + 1, argb(255, alpha, 0x07080B));
        gfx.fill(ix0, iy0, ix0 + 1, iy1, argb(255, alpha, 0x07080B));
        gfx.fill(ix0, iy1 - 1, ix1, iy1, argb(200, alpha, 0x4D535F));
        gfx.fill(ix1 - 1, iy0, ix1, iy1, argb(200, alpha, 0x4D535F));

        int mx0 = barX + 2, mx1 = barX + w - 2;
        int rows = h - 4;
        int bottomY = barTop + h - 3;
        double zoneLo = TemperatureState.toNormalized(36.1);
        double zoneHi = TemperatureState.toNormalized(37.8);
        int cursorY = bottomY - (int) Math.round(Mth.clamp(cursorNorm, 0.0, 1.0) * (rows - 1));

        for (int i = 0; i < rows; i++) {
            int rowY = bottomY - i;
            double f = i / (double) (rows - 1);
            int base = TemperatureState.sampleMasterGradient(f);
            if (rowY > cursorY) {
                gfx.fill(mx0, rowY, mx0 + 1, rowY + 1, argb(250, alpha, TemperatureState.lerpRgb(base, 0xFFFFFF, 0.32)));
                gfx.fill(mx0 + 1, rowY, mx1 - 1, rowY + 1, argb(250, alpha, base));
                gfx.fill(mx1 - 1, rowY, mx1, rowY + 1, argb(250, alpha, TemperatureState.lerpRgb(base, 0x06090F, 0.28)));
            } else if (rowY < cursorY) {
                boolean comfy = f >= zoneLo && f <= zoneHi;
                gfx.fill(mx0, rowY, mx1, rowY + 1,
                        argb(comfy ? 125 : 70, alpha, TemperatureState.lerpRgb(0x1C2533, base, comfy ? 0.55 : 0.35)));
            } else {
                gfx.fill(mx0, rowY, mx1, rowY + 1, argb(255, alpha, TemperatureState.lerpRgb(base, 0xFFFFFF, 0.75)));
            }
        }

        // faint quarter ticks on the right bevel
        if (TemperatureConfig.CLIENT.showScrollingRuler.get()) {
            for (int q = 1; q <= 3; q++) {
                int ty = bottomY - (int) Math.round(q * 0.25 * (rows - 1));
                if (ty != cursorY) gfx.fill(ix1 - 1, ty, ix1, ty + 1, argb(110, alpha, 0xFFFFFF));
            }
        }

        // target mark
        if (TemperatureConfig.CLIENT.showTargetPip.get()) {
            double serverTarget = Double.isFinite(TemperatureData.ClientCache.serverTargetTemp)
                    ? TemperatureData.ClientCache.serverTargetTemp : displayTemp;
            int ty = bottomY - (int) Math.round(Mth.clamp(TemperatureState.toNormalized(serverTarget), 0.0, 1.0) * (rows - 1));
            if (Math.abs(ty - cursorY) >= 2) gfx.fill(mx0, ty, mx1, ty + 1, argb(170, alpha, 0xFFFFFF));
        }

        // comfort-window brackets on the outside-left (green = "stay between these")
        int zLoY = bottomY - (int) Math.round(zoneLo * (rows - 1));
        int zHiY = bottomY - (int) Math.round(zoneHi * (rows - 1));
        int bracket = argb(215, alpha, 0xB8F5C0);
        gfx.fill(barX - 2, zLoY, barX, zLoY + 1, bracket);
        gfx.fill(barX - 2, zHiY, barX, zHiY + 1, bracket);
        gfx.fill(barX - 2, zHiY, barX - 1, zLoY + 1, argb(120, alpha, 0xB8F5C0));

        // pointer (left-pointing triangle) on the right side
        int cx = barX + w + 1;
        int pc = argb(250, alpha, 0xF2F7FF);
        for (int dy = -2; dy <= 2; dy++) {
            int pw = 3 - Math.abs(dy);
            gfx.fill(cx + 3 - pw, cursorY + dy, cx + 3, cursorY + dy + 1, pc);
        }
    }

    // ==================== READOUT ====================
    private static void renderReadout(GuiGraphics gfx, Font font, int tx, int y0, TemperatureState state,
                                      int stateRgb, double alpha, boolean banner, double rate) {
        boolean showTemp = TemperatureConfig.CLIENT.showCelsius.get();
        boolean showLabel = TemperatureConfig.CLIENT.alwaysShowStageName.get()
                || state != TemperatureState.BALANCED || banner;

        int tempY = showLabel ? y0 + 3 : y0 + 7;
        int labelY = showTemp ? y0 + 12 : y0 + 8;

        if (showTemp) {
            String temp = String.format(Locale.ROOT, "%.1f\u00B0C", displayTemp);
            int tempRgb = TemperatureState.lerpRgb(stateRgb, 0xFFFFFF, 0.35);
            drawOutlined(gfx, font, Component.literal(temp), tx, tempY, tempRgb, alpha, 255);
            if (TemperatureConfig.CLIENT.showTrendArrow.get()) {
                drawTrend(gfx, tx + font.width(temp) + 4, tempY + 2, rate, alpha);
            }
        }
        if (showLabel) {
            drawOutlined(gfx, font, Component.translatable(state.getHudTranslationKey()), tx, labelY,
                    TemperatureState.lerpRgb(stateRgb, 0xFFFFFF, 0.12), alpha, 255);
        }
    }

    /** 1-3 chevrons, size depends on how fast the body is changing. */
    private static void drawTrend(GuiGraphics gfx, int x, int y, double rate, double alpha) {
        double mag = Math.abs(rate);
        int count = mag >= 0.12 ? 3 : (mag >= 0.06 ? 2 : (mag >= 0.02 ? 1 : 0));
        if (count == 0) return;
        boolean up = rate > 0.0;
        int rgb = up ? 0xFFB060 : 0x7AC8FF;
        int col = argb(255, alpha, rgb);
        int dark = argb(200, alpha, 0x000000);
        for (int i = 0; i < count; i++) {
            int cx = x + i * 6;
            for (int row = 0; row < 3; row++) {
                int half = up ? row : (2 - row);
                int ry = y + row;
                // dark 1px outline then colored pixels
                gfx.fill(cx + 2 - half - 1, ry, cx + 2 - half + 2, ry + 1, dark);
                gfx.fill(cx + 2 + half - 1, ry, cx + 2 + half + 2, ry + 1, dark);
                gfx.fill(cx + 2 - half, ry, cx + 2 - half + 1, ry + 1, col);
                gfx.fill(cx + 2 + half, ry, cx + 2 + half + 1, ry + 1, col);
            }
        }
    }

    private static void renderWhisper(GuiGraphics gfx, Font font, int sw, int x, int y, long now) {
        if (activeWhisperKey.isEmpty()) return;
        double elapsed = (now - activeWhisperStartNanos) / 1_000_000_000.0;
        double dur = activeWhisperPriority ? 6.0 : 4.0;
        if (elapsed >= dur) return;
        double fade = Math.min(Mth.clamp(elapsed / 0.2, 0.0, 1.0), Mth.clamp(dur - elapsed, 0.0, 1.0));
        if (fade <= 0.05) return;
        Component text = Component.translatable(activeWhisperKey);
        int w = font.width(text);
        int wx = Math.min(x, sw - 2 - w);
        drawOutlined(gfx, font, text, wx, y, activeWhisperColorRgb, fade, 255);
    }

    /** 1px dark outline all around so text is readable on snow, sky and in caves. */
    private static void drawOutlined(GuiGraphics gfx, Font font, Component text, int x, int y,
                                     int rgb, double alpha, int a255) {
        int oc = argb(215, alpha, 0x000000);
        for (int dx = -1; dx <= 1; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
                if (dx != 0 || dy != 0) gfx.drawString(font, text, x + dx, y + dy, oc, false);
            }
        }
        gfx.drawString(font, text, x, y, argb(a255, alpha, rgb), false);
    }

    // ==================== EFFECTS ====================
    private record Fx(String[] art, int underRgb, double frac, String key, String fallback, boolean debuff) {}

    /**
     * Debuffs mirror TemperatureEffects.applyEffects on the server:
     *  - stage <= SHIVERING (not warming up, no rainy hearth): extra hunger
     *  - stage <= HYPOTHERMIA: Slowness
     *  - stage >= SWEATING (not cooling down): extra hunger (+thirst with Thirst Was Taken)
     *  - stage >= HEAT_EXHAUSTION: Weakness
     *  - body temp < 32.8 or >= 40.8: healing halved
     */
    private static List<Fx> collectEffects(TemperatureState state) {
        List<Fx> out = new ArrayList<>(8);
        int ord = state.ordinal();
        boolean warming = TemperatureData.ClientCache.serverTargetTemp >= 36.2
                && TemperatureData.ClientCache.ratePerSec > 0.02;
        boolean cooling = TemperatureData.ClientCache.serverTargetTemp <= 37.8
                && TemperatureData.ClientCache.ratePerSec < -0.02;
        int comfort = TemperatureData.ClientCache.comfortType;

        if (ord <= TemperatureState.HYPOTHERMIA.ordinal()) {
            out.add(new Fx(ART_SLOW, UNDER_DEBUFF, -1.0, "foliostemperature.hud.fx.slow", "Slow", true));
        }
        boolean coldHunger = ord <= TemperatureState.SHIVERING.ordinal() && !warming && comfort != 3 && comfort != 4;
        boolean heatHunger = ord >= TemperatureState.SWEATING.ordinal() && !cooling;
        if (coldHunger || heatHunger) {
            out.add(new Fx(ART_HUNGER, UNDER_DEBUFF, -1.0, "foliostemperature.hud.fx.hunger", "Hunger", true));
        }
        if (ord >= TemperatureState.HEAT_EXHAUSTION.ordinal()) {
            out.add(new Fx(ART_WEAK, UNDER_DEBUFF, -1.0, "foliostemperature.hud.fx.weak", "Weak", true));
        }
        if (displayTemp < 32.8 || displayTemp >= 40.8) {
            out.add(new Fx(ART_HEAL, UNDER_DEBUFF, -1.0, "foliostemperature.hud.fx.heal", "Heal -50%", true));
        }
        if (TemperatureData.ClientCache.stuffyLevel > 55) {
            out.add(new Fx(ART_STUFFY, 0xB8C2CC, (TemperatureData.ClientCache.stuffyLevel - 55) / 45.0,
                    "foliostemperature.hud.fx.stuffy", "Stuffy", true));
        }

        int comfortTicks = TemperatureData.ClientCache.comfortTicks;
        int comfortMax = Math.max(1, TemperatureData.ClientCache.comfortMaxTicks);
        if (comfort > 0 && comfortTicks > 0) {
            if (comfort == 2) {
                out.add(new Fx(ART_DROP, 0x4CE8D0, comfortTicks / (double) comfortMax, "", "", false));
            } else {
                int bar = comfort == 1 ? 0xF2A84B : comfort == 4 ? 0x9BD8FF : 0xE8B568;
                out.add(new Fx(ART_FLAME, bar, comfortTicks / (double) comfortMax, "", "", false));
            }
        }
        if (TemperatureData.ClientCache.bedWarmthTicks > 0) {
            out.add(new Fx(ART_BED, 0xE8A29C, TemperatureData.ClientCache.bedWarmthTicks / 500.0, "", "", false));
        }
        if (TemperatureData.ClientCache.fireResActive && displayTemp >= 37.6) {
            out.add(new Fx(ART_WARD, 0xF2C84B, -1.0, "", "", false));
        }
        if (TemperatureData.ClientCache.conduitActive) {
            out.add(new Fx(ART_CONDUIT, 0x5CE0FF, -1.0, "", "", false));
        }
        if (TemperatureData.ClientCache.foodBuffKind > 0 && TemperatureData.ClientCache.foodBuffTicks > 0) {
            int kind = TemperatureData.ClientCache.foodBuffKind;
            int maxT = Math.max(1, TemperatureData.ClientCache.foodBuffMaxTicks);
            int bar = (kind == 2 || kind == 5) ? 0x5CE0FF : (kind == 4 ? 0xF05A3E : 0xF0B25A);
            out.add(new Fx(ART_MEAL, bar, TemperatureData.ClientCache.foodBuffTicks / (double) maxT, "", "", false));
        }
        return out;
    }

    private static void renderEffectRow(GuiGraphics gfx, Font font, int startX, int y, TemperatureState state,
                                        int stateRgb, double alpha) {
        List<Fx> list = collectEffects(state);
        if (list.isEmpty()) {
            // nothing active: show the live scenario tag (e.g. "Campfire Night"), dim
            String tag = TemperatureData.ClientCache.scenarioTag;
            if (TemperatureConfig.CLIENT.showScenarioTag.get() && tag != null && !tag.isEmpty()) {
                String shown = tag.length() > 24 ? tag.substring(0, 24) : tag;
                drawOutlined(gfx, font, Component.literal(shown), startX, y + 1, 0xC6D2E0, alpha * 0.85, 235);
            }
            return;
        }
        int x = startX;
        StringBuilder names = new StringBuilder();
        for (Fx fx : list) {
            drawArt(gfx, x, y, fx.art(), alpha);
            int w = fx.frac() < 0.0 ? 9 : Math.max(1, (int) Math.ceil(Mth.clamp(fx.frac(), 0.0, 1.0) * 9.0));
            gfx.fill(x, y + 9, x + 9, y + 10, argb(190, alpha, 0x0A0C10));
            gfx.fill(x, y + 9, x + w, y + 10, argb(245, alpha, fx.underRgb()));
            x += 11;
            if (fx.debuff() && !fx.key().isEmpty()) {
                if (names.length() > 0) names.append(", ");
                names.append(Component.translatableWithFallback(fx.key(), fx.fallback()).getString());
            }
        }
        if (names.length() > 0) {
            int rgb = TemperatureState.lerpRgb(stateRgb, 0xFFFFFF, 0.3);
            drawOutlined(gfx, font, Component.literal(names.toString()), x + 1, y + 1, rgb, alpha, 255);
        }
    }

    // ---- code-drawn 9x9 icons ('.' = transparent) ----
    private static final int UNDER_DEBUFF = 0xE0524A;

    private static final String[] ART_HUNGER = {
            "..kkkk...",
            ".kooook..",
            "kooyoook.",
            "kooooook.",
            ".kooook..",
            "..kkokk..",
            "....kwk..",
            "...kwwwk.",
            "...kkkkk."
    };
    private static final String[] ART_SLOW = {
            ".........",
            "..kkkk...",
            "..kcbk...",
            "..kcbk...",
            "..kbbk...",
            "..kbbkk..",
            "..kbbbbk.",
            ".kbbbbbbk",
            ".kkkkkkkk"
    };
    private static final String[] ART_WEAK = {
            "....k....",
            "...kwk...",
            "...kwk...",
            "...ksk...",
            "...ksk...",
            ".kkkkkkk.",
            "...knk...",
            "...knk...",
            "....k...."
    };
    private static final String[] ART_HEAL = {
            ".kkk.kkk.",
            "krrrkSSSk",
            "krwrrSSSk",
            "krrrrSSSk",
            ".krrrSSk.",
            "..krrSk..",
            "...krk...",
            "....k....",
            "........."
    };
    private static final String[] ART_FLAME = {
            "....k....",
            "...kok...",
            "..koook..",
            ".kooyook.",
            "kooyyyook",
            "kooyyyook",
            ".kooyook.",
            "..koook..",
            "...kkk..."
    };
    private static final String[] ART_DROP = {
            "....k....",
            "...kbk...",
            "..kbbbk..",
            "..kbbbk..",
            ".kbbcbbk.",
            ".kbcbbbk.",
            ".kbbbbbk.",
            "..kbbbk..",
            "...kkk..."
    };
    private static final String[] ART_BED = {
            ".........",
            ".........",
            "kkkkkkkkk",
            "kwwkrrrrk",
            "kwwkrrrrk",
            "kkkkkkkkk",
            "knkkkkknk",
            "kn.....nk",
            "........."
    };
    private static final String[] ART_WARD = {
            "kkkkkkkkk",
            "kyyyoyyyk",
            "kyyoooyyk",
            "kyoorooyk",
            "kyoorooyk",
            ".kyoooyk.",
            "..kyyyk..",
            "...kyk...",
            "....k...."
    };
    private static final String[] ART_CONDUIT = {
            "..kkkkk..",
            ".kccccck.",
            "kcccwccck",
            "kccwwwcck",
            "kcccwccck",
            "kccccccck",
            ".kccccck.",
            "..kkkkk..",
            "........."
    };
    private static final String[] ART_MEAL = {
            ".........",
            "..kkkkk..",
            ".koyooyk.",
            "koooooook",
            "knnnnnnnk",
            ".knnnnnk.",
            "..knnnk..",
            "...kkk...",
            "........."
    };
    private static final String[] ART_STUFFY = {
            ".........",
            "...kkk...",
            ".kkSSSkk.",
            "kSSsSSSSk",
            "kSsSSSSSk",
            "kSSSSSSSk",
            ".kkkkkkk.",
            ".........",
            "........."
    };

    private static int pal(char c) {
        return switch (c) {
            case 'k' -> 0x15110E;
            case 'w' -> 0xFFFFFF;
            case 'r' -> 0xE23B3B;
            case 'o' -> 0xF28A1E;
            case 'y' -> 0xF5D03A;
            case 'b' -> 0x4C9CFF;
            case 'c' -> 0x9AEBFF;
            case 'n' -> 0x9A6A3A;
            case 's' -> 0xC6D2E0;
            case 'S' -> 0x7A8696;
            default -> -1;
        };
    }

    private static void drawArt(GuiGraphics gfx, int x, int y, String[] art, double alpha) {
        for (int r = 0; r < art.length; r++) {
            String row = art[r];
            int c = 0;
            while (c < row.length()) {
                char ch = row.charAt(c);
                int end = c + 1;
                while (end < row.length() && row.charAt(end) == ch) end++;
                int rgb = pal(ch);
                if (rgb >= 0) gfx.fill(x + c, y + r, x + end, y + r + 1, argb(255, alpha, rgb));
                c = end;
            }
        }
    }

    // ==================== HELPERS ====================
    private static int argb(int alpha255, double factor, int rgb) {
        int a = (int) Math.round(Mth.clamp(alpha255 * factor, 0.0, 255.0));
        return (a << 24) | (rgb & 0xFFFFFF);
    }
}
