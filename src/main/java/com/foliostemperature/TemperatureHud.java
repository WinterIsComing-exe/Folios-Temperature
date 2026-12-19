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
 * Temperature HUD (frameless): player head + one slim vertical bar + text.
 * Previously design "1+4":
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

        // 1. Player head (16x16), no frame, with shiver + frost/heat glaze
        int shake = 0;
        if (displayTemp < 33.5 && ((now / 90_000_000L) % 2 == 0)) {
            shake = ((now / 180_000_000L) % 2 == 0) ? 1 : -1;
        }
        int hx = x0 + shake;
        int hy = y0 + 3;
        gfx.setColor(1.0f, 1.0f, 1.0f, (float) alphaFactor);
        PlayerFaceRenderer.draw(gfx, mc.player.getSkin(), hx, hy, 16);
        gfx.setColor(1.0f, 1.0f, 1.0f, 1.0f);

        double glaze = 30.0 + 22.0 * dangerPulse;
        gfx.fill(hx, hy, hx + 16, hy + 16, argb((int) glaze, alphaFactor, stateRgb));

        // 2. One slim vertical bar right next to the head (zoomed window, same height as head)
        int barX = x0 + 16 + 3;
        int barTop = hy;
        int barH = 16;
        int barW = 3;
        gfx.fill(barX - 1, barTop - 1, barX + barW + 1, barTop + barH + 1, outlineArgb);

        double cursorFrac = Mth.clamp((cursorNorm - winMin) / winSpan, 0.0, 1.0);
        int cursorY = barTop + barH - 1 - (int) Math.round(cursorFrac * (barH - 1));

        for (int py = 0; py < barH; py++) {
            int rowY = barTop + py;
            double f = 1.0 - py / (double) (barH - 1);
            int rgb = TemperatureState.sampleMasterGradient(Mth.lerp(f, winMin, winMax));
            if (rowY > cursorY) {
                gfx.fill(barX, rowY, barX + barW, rowY + 1, argb(250, alphaFactor, rgb));
            } else if (rowY < cursorY) {
                gfx.fill(barX, rowY, barX + barW, rowY + 1,
                        argb(200, alphaFactor, TemperatureState.lerpRgb(0x1C2533, rgb, 0.26)));
            } else {
                gfx.fill(barX, rowY, barX + barW, rowY + 1,
                        argb(255, alphaFactor, TemperatureState.lerpRgb(rgb, 0xFFFFFF, 0.7)));
            }
        }
        // small pointer notch on the right of the bar
        gfx.fill(barX + barW + 1, cursorY, barX + barW + 3, cursorY + 1, argb(245, alphaFactor, 0xF2F7FF));

        if (TemperatureConfig.CLIENT.showTargetPip.get()) {
            double serverTarget = Double.isFinite(TemperatureData.ClientCache.serverTargetTemp)
                    ? TemperatureData.ClientCache.serverTargetTemp
                    : displayTemp;
            double pipFrac = Mth.clamp((TemperatureState.toNormalized(serverTarget) - winMin) / winSpan, 0.0, 1.0);
            int pipY = barTop + barH - 1 - (int) Math.round(pipFrac * (barH - 1));
            if (Math.abs(pipY - cursorY) >= 2) {
                gfx.fill(barX, pipY, barX + barW, pipY + 1, argb(170, alphaFactor, 0xFFFFFF));
            }
        }

        // 3. Text right of the bar (no shadow)
        renderReadout(gfx, mc.font, barX + barW + 6, y0, state, stateRgb, alphaFactor, bannerActive);

        // 6. Effect icons (real debuffs/buffs) + one-line explanation above the head
        if (TemperatureConfig.CLIENT.showBuffBadges.get()) {
            renderEffects(gfx, mc.font, x0, y0 - 12, state, stateRgb, alphaFactor);
        }

        // 7. Whisper line above everything
        renderWhisper(gfx, mc.font, sw, x0, y0 - 24, now);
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

    // ==================== EFFECT ICONS (9x9, vanilla effect sprites) ====================
    private static final ResourceLocation SPR_SLOW = fx("slowness");
    private static final ResourceLocation SPR_WEAK = fx("weakness");
    private static final ResourceLocation SPR_HUNGER = fx("hunger");
    private static final ResourceLocation SPR_REGEN = fx("regeneration");
    private static final ResourceLocation SPR_FIRE = fx("fire_resistance");
    private static final ResourceLocation SPR_CONDUIT = fx("conduit_power");
    private static final ResourceLocation SPR_RESIST = fx("resistance");
    private static final ResourceLocation SPR_NAUSEA = fx("nausea");
    private static final ResourceLocation SPR_SAT = fx("saturation");
    private static final ResourceLocation SPR_WATER = fx("water_breathing");

    private static ResourceLocation fx(String name) {
        return ResourceLocation.withDefaultNamespace("mob_effect/" + name);
    }

    private static final int DEBUFF_UNDERLINE = 0xE0524A;

    /**
     * Debuffs come from the same rules as TemperatureEffects.applyEffects (server):
     *  - stage <= SHIVERING (not warming up / no rainy hearth): extra hunger
     *  - stage <= HYPOTHERMIA: Slowness I
     *  - stage >= SWEATING (not cooling down): extra hunger (+thirst with Thirst Was Taken)
     *  - stage >= HEAT_EXHAUSTION: Weakness I
     *  - body temp < 32.8 or >= 40.8: healing halved
     * The explanation line is the server's own effectHintKey.
     */
    private static void renderEffects(GuiGraphics gfx, Font font, int startX, int y, TemperatureState state,
                                      int stateRgb, double alpha) {
        int ord = state.ordinal();
        int x = startX;
        boolean anyDebuff = false;

        boolean warming = TemperatureData.ClientCache.serverTargetTemp >= 36.2
                && TemperatureData.ClientCache.ratePerSec > 0.02;
        boolean cooling = TemperatureData.ClientCache.serverTargetTemp <= 37.8
                && TemperatureData.ClientCache.ratePerSec < -0.02;
        int comfort = TemperatureData.ClientCache.comfortType;

        // ---- Debuffs ----
        if (ord <= TemperatureState.HYPOTHERMIA.ordinal()) {
            x = effIcon(gfx, x, y, SPR_SLOW, 0xFFFFFF, alpha, DEBUFF_UNDERLINE, -1.0);
            anyDebuff = true;
        }
        boolean coldHunger = ord <= TemperatureState.SHIVERING.ordinal() && !warming && comfort != 3 && comfort != 4;
        boolean heatHunger = ord >= TemperatureState.SWEATING.ordinal() && !cooling;
        if (coldHunger || heatHunger) {
            x = effIcon(gfx, x, y, SPR_HUNGER, 0xFFFFFF, alpha, DEBUFF_UNDERLINE, -1.0);
            anyDebuff = true;
        }
        if (ord >= TemperatureState.HEAT_EXHAUSTION.ordinal()) {
            x = effIcon(gfx, x, y, SPR_WEAK, 0xFFFFFF, alpha, DEBUFF_UNDERLINE, -1.0);
            anyDebuff = true;
        }
        if (displayTemp < 32.8 || displayTemp >= 40.8) {
            // healing halved: regeneration icon tinted red
            x = effIcon(gfx, x, y, SPR_REGEN, 0xFF6A6A, alpha, DEBUFF_UNDERLINE, -1.0);
            anyDebuff = true;
        }

        // ---- Buffs (timed ones show a countdown underline) ----
        int comfortTicks = TemperatureData.ClientCache.comfortTicks;
        int comfortMax = Math.max(1, TemperatureData.ClientCache.comfortMaxTicks);
        if (comfort > 0 && comfortTicks > 0) {
            ResourceLocation spr = comfort == 2 ? SPR_WATER : SPR_REGEN; // Fresh vs Hearth/Cozy
            int bar = comfort == 1 ? 0xF2A84B : comfort == 2 ? 0x4CE8D0 : comfort == 4 ? 0x9BD8FF : 0xE8B568;
            x = effIcon(gfx, x, y, spr, 0xFFFFFF, alpha, bar, comfortTicks / (double) comfortMax);
        }
        if (TemperatureData.ClientCache.bedWarmthTicks > 0) {
            x = effIcon(gfx, x, y, SPR_RESIST, 0xFFFFFF, alpha, 0xE8A29C,
                    TemperatureData.ClientCache.bedWarmthTicks / 500.0);
        }
        if (TemperatureData.ClientCache.stuffyLevel > 55) {
            x = effIcon(gfx, x, y, SPR_NAUSEA, 0xFFFFFF, alpha, 0xB8C2CC,
                    (TemperatureData.ClientCache.stuffyLevel - 55) / 45.0);
            anyDebuff = true;
        }
        if (TemperatureData.ClientCache.fireResActive && displayTemp >= 37.6) {
            x = effIcon(gfx, x, y, SPR_FIRE, 0xFFFFFF, alpha, 0xF2C84B, -1.0);
        }
        if (TemperatureData.ClientCache.conduitActive) {
            x = effIcon(gfx, x, y, SPR_CONDUIT, 0xFFFFFF, alpha, 0x5CE0FF, -1.0);
        }
        if (TemperatureData.ClientCache.foodBuffKind > 0 && TemperatureData.ClientCache.foodBuffTicks > 0) {
            int kind = TemperatureData.ClientCache.foodBuffKind;
            int maxT = Math.max(1, TemperatureData.ClientCache.foodBuffMaxTicks);
            int bar = (kind == 2 || kind == 5) ? 0x5CE0FF : (kind == 4 ? 0xF05A3E : 0xF0B25A);
            x = effIcon(gfx, x, y, SPR_SAT, 0xFFFFFF, alpha, bar,
                    TemperatureData.ClientCache.foodBuffTicks / (double) maxT);
        }

        // ---- One-line explanation (server's own hint) ----
        String key = TemperatureData.ClientCache.effectHintKey;
        if (x > startX && key != null && !key.isEmpty()) {
            int rgb = anyDebuff ? TemperatureState.lerpRgb(stateRgb, 0xFFFFFF, 0.25) : 0xC6D2E0;
            gfx.drawString(font, Component.translatable(key), x + 2, y + 1, argb(255, alpha, rgb), false);
        }
    }

    /** 9x9 effect sprite + 1px underline (full = permanent, partial = time left). Returns next x. */
    private static int effIcon(GuiGraphics gfx, int x, int y, ResourceLocation sprite, int tintRgb,
                               double alpha, int underRgb, double frac) {
        float r = ((tintRgb >> 16) & 0xFF) / 255.0f;
        float g = ((tintRgb >> 8) & 0xFF) / 255.0f;
        float b = (tintRgb & 0xFF) / 255.0f;
        gfx.setColor(r, g, b, (float) alpha);
        gfx.blitSprite(sprite, x, y, 9, 9);
        gfx.setColor(1.0f, 1.0f, 1.0f, 1.0f);
        int w = frac < 0.0 ? 9 : Math.max(1, (int) Math.ceil(Mth.clamp(frac, 0.0, 1.0) * 9.0));
        gfx.fill(x, y + 9, x + 9, y + 10, argb(160, alpha, 0x0A0C10));
        gfx.fill(x, y + 9, x + w, y + 10, argb(240, alpha, underRgb));
        return x + 11;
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
