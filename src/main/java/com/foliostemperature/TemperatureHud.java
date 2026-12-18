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
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.RegisterGuiLayersEvent;
import net.neoforged.neoforge.client.gui.ConfigurationScreen;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.neoforged.neoforge.client.gui.VanillaGuiLayers;
import net.neoforged.neoforge.common.NeoForge;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

@EventBusSubscriber(modid = FoliosTemperature.MODID, value = Dist.CLIENT, bus = EventBusSubscriber.Bus.MOD)
public final class TemperatureHud {
    private static double displayTemp = TemperatureState.NEUTRAL_C;
    private static double displayZoomCenter = 0.5;
    private static long lastFrameNanos = 0L;
    private static TemperatureState lastShownState = TemperatureState.BALANCED;
    private static long stageBannerUntilNanos = 0L;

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

        displayTemp += (targetServerTemp - displayTemp) * (1.0 - Math.exp(-8.0 * dt));
        double cursorNorm = TemperatureState.toNormalized(displayTemp);
        double halfSpan = TemperatureState.computeHalfSpan(cursorNorm);

        // Deadzone camera: cursor glides freely across 24%..76% before camera pans!
        double deadzone = halfSpan * 0.52;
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
            stageBannerUntilNanos = now + 3_500_000_000L; // 3.5s stage change banner
        }

        double alphaFactor = 1.0;
        if (state.isDangerPulse()) {
            alphaFactor = 0.72 + 0.28 * Math.sin(now / 150_000_000.0);
        } else if (TemperatureConfig.CLIENT.fadeWhenBalanced.get()
                && state == TemperatureState.BALANCED
                && Math.abs(TemperatureData.ClientCache.ratePerSec) < 0.015) {
            alphaFactor = 0.55;
        }

        int sw = gfx.guiWidth();
        int sh = gfx.guiHeight();
        int trackW = 3; // Slim 3px glass channel (5px housing, 7px end-caps)
        int trackH = TemperatureConfig.CLIENT.barHeight.get();
        int trackX = (sw / 2) + 91 + 6 + TemperatureConfig.CLIENT.hudXOffset.get();
        int capBottomY = sh - 2 + TemperatureConfig.CLIENT.hudYOffset.get();
        int trackBottom = capBottomY - 2;
        int trackTop = trackBottom - trackH;

        drawStarcatcherGaugeFrame(gfx, trackX, trackTop, trackW, trackH, state, alphaFactor);

        // Draw 3D glass-shaded zoomed gradient inside the 3px channel
        for (int py = 0; py < trackH; py++) {
            double frac = 1.0 - (py / (double) Math.max(1, trackH - 1));
            int baseRgb = TemperatureState.sampleMasterGradient(Mth.lerp(frac, winMin, winMax));
            int leftRgb = TemperatureState.lerpRgb(baseRgb, 0xFFFFFF, 0.16);
            int rightRgb = TemperatureState.lerpRgb(baseRgb, 0x080A0E, 0.20);
            int a = (int) (235 * alphaFactor) << 24;
            gfx.fill(trackX, trackTop + py, trackX + 1, trackTop + py + 1, a | leftRgb);
            gfx.fill(trackX + 1, trackTop + py, trackX + 2, trackTop + py + 1, a | baseRgb);
            gfx.fill(trackX + 2, trackTop + py, trackX + 3, trackTop + py + 1, a | rightRgb);
        }

        // Scrolling translucent 0.2°C & 1.0°C ruler lines
        if (TemperatureConfig.CLIENT.showScrollingRuler.get()) {
            for (int step = 280; step <= 430; step += 2) {
                double c = step / 10.0;
                double tNorm = TemperatureState.toNormalized(c);
                if (tNorm <= winMin || tNorm >= winMax) continue;
                double f = (tNorm - winMin) / Math.max(0.0001, winMax - winMin);
                int ry = (int) Math.round(trackBottom - 1 - f * (trackH - 1));
                boolean major = (step % 10 == 0);
                if (major) {
                    int tickCol = ((int) (110 * alphaFactor) << 24) | 0x101318;
                    gfx.fill(trackX, ry, trackX + trackW, ry + 1, tickCol);
                } else {
                    int tickCol = ((int) (68 * alphaFactor) << 24) | 0x101318;
                    gfx.fill(trackX + trackW - 1, ry, trackX + trackW, ry + 1, tickCol);
                }
            }
        }

        // Faint Ghost Target Pip (shows where temperature is heading)
        if (TemperatureConfig.CLIENT.showTargetPip.get()) {
            double targetNorm = TemperatureState.toNormalized(TemperatureData.ClientCache.serverTargetTemp);
            double pipFrac = Mth.clamp((targetNorm - winMin) / Math.max(0.0001, winMax - winMin), 0.0, 1.0);
            int pipY = (int) Math.round(trackBottom - 1 - pipFrac * (trackH - 1));
            int cursorYCheck = (int) Math.round(trackBottom - 1 - Mth.clamp((cursorNorm - winMin) / Math.max(0.0001, winMax - winMin), 0.0, 1.0) * (trackH - 1));
            if (Math.abs(pipY - cursorYCheck) >= 2) {
                int pipRgb = TemperatureState.fromCelsius(TemperatureData.ClientCache.serverTargetTemp).getColorRgb();
                gfx.fill(trackX, pipY, trackX + trackW, pipY + 1, ((int) (145 * alphaFactor) << 24) | pipRgb);
            }
        }

        // Crisp Starcatcher 5x5 Pixel Chevron Pointer + 1px inner hairline
        double cursorFrac = Mth.clamp((cursorNorm - winMin) / Math.max(0.0001, winMax - winMin), 0.0, 1.0);
        int cursorY = (int) Math.round(trackBottom - 1 - cursorFrac * (trackH - 1));
        if (displayTemp < 33.5 && ((now / 90_000_000L) % 2 == 0)) {
            cursorY = Mth.clamp(cursorY + (((now / 180_000_000L) % 2 == 0) ? 1 : -1), trackTop, trackBottom - 1);
        }
        drawPointer(gfx, trackX, trackW, cursorY, alphaFactor);

        // Bottom-anchored compact mini readout badge (never floats into player hand!)
        renderBottomBadge(gfx, mc.font, trackX + trackW + 4, capBottomY, state, alphaFactor, now);
    }

    private static void drawStarcatcherGaugeFrame(GuiGraphics gfx, int x, int top, int w, int h,
                                                  TemperatureState state, double alpha) {
        int a255 = (int) Math.round(240 * alpha) << 24;
        int outline = a255 | (state.isDangerPulse() ? state.getColorRgb() : 0x141118);
        int bevelHi = a255 | 0x5B6070;
        int bevelMid = a255 | 0x363945;
        int bevelDark = a255 | 0x1E2028;

        // Vertical rail housing (1px bevel + 1px outer outline)
        gfx.fill(x - 2, top, x - 1, top + h, outline);
        gfx.fill(x - 1, top, x, top + h, bevelMid);
        gfx.fill(x + w, top, x + w + 1, top + h, bevelDark);
        gfx.fill(x + w + 1, top, x + w + 2, top + h, outline);

        // Top chamfered end-cap (width w + 4 = 7px)
        int cx = x - 2;
        int cw = w + 4;
        gfx.fill(cx + 1, top - 3, cx + cw - 1, top - 2, outline);
        gfx.fill(cx, top - 2, cx + 1, top, outline);
        gfx.fill(cx + cw - 1, top - 2, cx + cw, top, outline);
        gfx.fill(cx + 1, top - 2, cx + cw - 1, top - 1, bevelHi);
        gfx.fill(cx + 1, top - 1, cx + cw - 1, top, bevelDark);

        // Bottom chamfered weighted end-cap
        int by = top + h;
        gfx.fill(cx, by, cx + 1, by + 2, outline);
        gfx.fill(cx + cw - 1, by, cx + cw, by + 2, outline);
        gfx.fill(cx + 1, by, cx + cw - 1, by + 1, bevelMid);
        gfx.fill(cx + 1, by + 1, cx + cw - 1, by + 2, bevelDark);
        gfx.fill(cx + 1, by + 2, cx + cw - 1, by + 3, outline);
    }

    private static void drawPointer(GuiGraphics gfx, int trackX, int trackW, int cy, double alpha) {
        int aLine = ((int) (140 * alpha) << 24) | 0xFFF8EB;
        gfx.fill(trackX, cy, trackX + trackW, cy + 1, aLine);

        // 5x5 left-pointing pixel chevron riding cleanly on right rail
        int px = trackX + trackW;
        int aFull = ((int) (255 * alpha) << 24);
        int out = aFull | 0x141118;
        int core = aFull | 0xFFF8EB;
        int shade = aFull | 0xB8C0CC;

        gfx.fill(px + 1, cy - 2, px + 4, cy + 3, out);
        gfx.fill(px, cy - 1, px + 1, cy + 2, out);
        gfx.fill(px + 1, cy, px + 3, cy + 1, core);
        gfx.fill(px + 2, cy - 1, px + 3, cy, core);
        gfx.fill(px + 2, cy + 1, px + 3, cy + 2, shade);
    }

    private static void renderBottomBadge(GuiGraphics gfx, Font font, int x, int bottomY,
                                          TemperatureState state, double alpha, long now) {
        boolean showC = TemperatureConfig.CLIENT.showCelsius.get();
        boolean showName = TemperatureConfig.CLIENT.alwaysShowStageName.get()
                || state != TemperatureState.BALANCED
                || now < stageBannerUntilNanos;

        if (!showC && !showName) return;

        double rate = TemperatureData.ClientCache.ratePerSec;
        int arrowDir = rate > 0.012 ? 1 : (rate < -0.012 ? -1 : 0);
        boolean wetIcon = TemperatureData.ClientCache.wetness > 0.25;
        int comfort = TemperatureData.ClientCache.comfortType;

        String tempStr = String.format(Locale.US, "%.1f°C", displayTemp);
        Component stageComp = Component.translatable(state.getHudTranslationKey());
        String stageStr = stageComp.getString();
        boolean canPixelStage = PixelFont.isSupported(stageStr);
        boolean usePixel = TemperatureConfig.CLIENT.usePixelBitmapFont.get() && canPixelStage;

        int tempColor = state.isComfortable()
                ? (((int) (245 * alpha) << 24) | 0xF2F5F8)
                : state.getColorArgb((int) (255 * alpha));
        int stageColor = state.getColorArgb((int) (255 * alpha));

        int line1W = showC ? (PixelFont.measure(tempStr) + (arrowDir != 0 && TemperatureConfig.CLIENT.showTrendArrow.get() ? 7 : 0)) : 0;
        if (wetIcon) line1W += 5;
        if (comfort > 0) line1W += 5;

        int line2W = 0;
        if (showName) {
            line2W = usePixel ? PixelFont.measure(stageStr.toUpperCase(Locale.ROOT)) : (int) Math.ceil(font.width(stageComp) * 0.5f);
        }

        int contentW = Math.max(line1W, line2W);
        int contentH = (showC && showName) ? 12 : 5;
        int padX = 3, padY = 2;
        int pillW = contentW + padX * 2;
        int pillH = contentH + padY * 2;
        int py = bottomY - pillH + 1;

        // Chamfered dark Starcatcher-style mini pill
        int outCol = ((int) (210 * alpha) << 24) | 0x141118;
        int bgCol = ((int) (175 * alpha) << 24) | 0x181B24;
        int rimCol = ((int) (180 * alpha) << 24) | 0x353947;

        gfx.fill(x + 1, py, x + pillW - 1, py + 1, outCol);
        gfx.fill(x + 1, py + pillH - 1, x + pillW - 1, py + pillH, outCol);
        gfx.fill(x, py + 1, x + 1, py + pillH - 1, outCol);
        gfx.fill(x + pillW - 1, py + 1, x + pillW, py + pillH - 1, outCol);
        gfx.fill(x + 1, py + 1, x + pillW - 1, py + pillH - 1, bgCol);
        gfx.fill(x + 1, py + 1, x + pillW - 1, py + 2, rimCol);

        int cx = x + padX;
        int cy = py + padY;

        if (showC) {
            if (TemperatureConfig.CLIENT.usePixelBitmapFont.get()) {
                PixelFont.draw(gfx, tempStr, cx, cy, tempColor, alpha);
                int ax = cx + PixelFont.measure(tempStr) + 2;
                if (arrowDir != 0 && TemperatureConfig.CLIENT.showTrendArrow.get()) {
                    drawPixelArrow(gfx, ax, cy + 1, arrowDir > 0, arrowDir > 0 ? 0xFFA64D : 0x62C8FF, alpha);
                    ax += 7;
                }
                if (wetIcon) {
                    drawWetDroplet(gfx, ax, cy, alpha);
                    ax += 5;
                }
                if (comfort > 0) {
                    drawComfortSpark(gfx, ax, cy + 1, comfort == 1 ? 0xFFB84D : 0x6EEBD8, alpha);
                }
            } else {
                gfx.drawString(font, tempStr, cx, cy - 1, tempColor, true);
            }
            cy += 7;
        }

        if (showName) {
            if (usePixel) {
                PixelFont.draw(gfx, stageStr.toUpperCase(Locale.ROOT), cx, cy, stageColor, alpha);
            } else {
                gfx.pose().pushPose();
                gfx.pose().translate(cx, cy, 0);
                gfx.pose().scale(0.5f, 0.5f, 1.0f);
                gfx.drawString(font, stageComp, 0, 0, stageColor, true);
                gfx.pose().popPose();
            }
        }
    }

    private static void drawPixelArrow(GuiGraphics gfx, int x, int y, boolean up, int rgb, double alpha) {
        int col = ((int) (255 * alpha) << 24) | rgb;
        int shd = ((int) (180 * alpha) << 24) | 0x101218;
        if (up) {
            gfx.fill(x + 2, y + 1, x + 3, y + 2, shd);
            gfx.fill(x + 1, y + 2, x + 4, y + 3, shd);
            gfx.fill(x + 2, y, x + 3, y + 1, col);
            gfx.fill(x + 1, y + 1, x + 4, y + 2, col);
            gfx.fill(x, y + 2, x + 5, y + 3, col);
        } else {
            gfx.fill(x + 1, y + 1, x + 4, y + 2, shd);
            gfx.fill(x + 2, y + 2, x + 3, y + 3, shd);
            gfx.fill(x, y, x + 5, y + 1, col);
            gfx.fill(x + 1, y + 1, x + 4, y + 2, col);
            gfx.fill(x + 2, y + 2, x + 3, y + 3, col);
        }
    }

    private static void drawWetDroplet(GuiGraphics gfx, int x, int y, double alpha) {
        int dark = ((int) (210 * alpha) << 24) | 0x185B9E;
        int light = ((int) (245 * alpha) << 24) | 0x5CC4FF;
        gfx.fill(x + 1, y, x + 2, y + 1, light);
        gfx.fill(x, y + 1, x + 3, y + 3, dark);
        gfx.fill(x + 1, y + 1, x + 2, y + 3, light);
        gfx.fill(x + 1, y + 3, x + 2, y + 4, dark);
    }

    private static void drawComfortSpark(GuiGraphics gfx, int x, int y, int rgb, double alpha) {
        int col = ((int) (245 * alpha) << 24) | rgb;
        gfx.fill(x + 1, y, x + 2, y + 3, col);
        gfx.fill(x, y + 1, x + 3, y + 2, col);
    }

    // ==================== 1:1 RAZOR-SHARP 3x5 PIXEL FONT ====================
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
            add('°', 2, 0b11, 0b11, 0b00, 0b00, 0b00);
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

        static void draw(GuiGraphics gfx, String s, int x, int y, int argb, double alpha) {
            int shadow = ((int) (185 * alpha) << 24) | 0x0B0D12;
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
                                gfx.fill(cx + rx + 1, y + ry + 1, cx + rx + 2, y + ry + 2, shadow);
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
