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

        // Server-lag-immune client interpolation
        double targetServerTemp = TemperatureData.ClientCache.serverBodyTemp;
        if (TemperatureData.ClientCache.received && TemperatureData.ClientCache.lastUpdateNanos > 0L) {
            double ageSec = Math.min(1.0, (now - TemperatureData.ClientCache.lastUpdateNanos) / 1_000_000_000.0);
            double predicted = targetServerTemp + TemperatureData.ClientCache.ratePerSec * ageSec;
            double goal = TemperatureData.ClientCache.serverTargetTemp;
            targetServerTemp = TemperatureData.ClientCache.ratePerSec >= 0
                    ? Math.min(predicted, Math.max(targetServerTemp, goal))
                    : Math.max(predicted, Math.min(targetServerTemp, goal));
        }

        displayTemp += (targetServerTemp - displayTemp) * (1.0 - Math.exp(-8.5 * dt));
        double cursorNorm = TemperatureState.toNormalized(displayTemp);

        // Deeper zoom (~2.0°C full stem span) so even 0.1°C visibly moves the liquid!
        double distFromCenter = Math.abs(cursorNorm - 0.5) * 2.0;
        double halfSpan = Mth.lerp(distFromCenter, 0.085, 0.068);

        // Wide deadzone: liquid rises/drops freely across 21%..79% before camera pans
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

        double alphaFactor = 1.0;
        if (state.isDangerPulse()) {
            alphaFactor = 0.76 + 0.24 * Math.sin(now / 150_000_000.0);
        } else if (TemperatureConfig.CLIENT.fadeWhenBalanced.get()
                && state == TemperatureState.BALANCED
                && Math.abs(TemperatureData.ClientCache.ratePerSec) < 0.015) {
            alphaFactor = 0.55;
        }

        // Thermometer total height includes top cap (1px) + stem + bulb (5px)
        int sw = gfx.guiWidth();
        int sh = gfx.guiHeight();
        int totalH = TemperatureConfig.CLIENT.barHeight.get();
        int stemH = Math.max(22, totalH - 6);
        int trackW = 3;
        int trackX = (sw / 2) + 91 + 6 + TemperatureConfig.CLIENT.hudXOffset.get();
        int bulbBottomY = sh - 2 + TemperatureConfig.CLIENT.hudYOffset.get();
        int bulbY = bulbBottomY - 4;
        int stemBottom = bulbY;
        int stemTop = stemBottom - stemH;

        // Compute adaptive 1px glass rim color:
        // Frosted white glass normally; smoothly switches to thin dark slate if liquid inside is bright icy-white!
        int liquidRgb = TemperatureState.sampleMasterGradient(cursorNorm);
        double lum = relativeLuminance(liquidRgb);
        double darkBlend = Mth.clamp((lum - 0.62) / 0.22, 0.0, 1.0);
        int rimMainRgb = state.isDangerPulse()
                ? state.getColorRgb()
                : TemperatureState.lerpRgb(0xEEF6FF, 0x263547, darkBlend);
        int rimShadeRgb = state.isDangerPulse()
                ? TemperatureState.lerpRgb(state.getColorRgb(), 0x10141A, 0.30)
                : TemperatureState.lerpRgb(0xB8CBE0, 0x18222E, darkBlend);
        int rimMain = ((int) Math.round(212 * alphaFactor) << 24) | rimMainRgb;
        int rimShade = ((int) Math.round(192 * alphaFactor) << 24) | rimShadeRgb;

        // Compute exact meniscus height inside the glass stem
        double cursorFrac = Mth.clamp((cursorNorm - winMin) / Math.max(0.0001, winMax - winMin), 0.0, 1.0);
        int cursorY = (int) Math.round(stemBottom - 1 - cursorFrac * (stemH - 1));
        if (displayTemp < 33.5 && ((now / 90_000_000L) % 2 == 0)) {
            cursorY = Mth.clamp(cursorY + (((now / 180_000_000L) % 2 == 0) ? 1 : -1), stemTop, stemBottom - 1);
        }

        // 1. Draw rounded 1px glass thermometer frame (matching Hearts/Hunger thinness!)
        drawGlassFrame(gfx, trackX, stemTop, trackW, stemH, bulbY, rimMain, rimShade);

        // 2. Draw glossy bottom bulb filled with current live liquid color
        drawLiquidBulb(gfx, trackX, bulbY, liquidRgb, alphaFactor);

        // 3. Draw Lit Liquid BELOW meniscus + Dimmed Translucent Hollow Glass ABOVE meniscus
        for (int py = 0; py < stemH; py++) {
            int rowY = stemTop + py;
            double frac = 1.0 - (py / (double) Math.max(1, stemH - 1));
            int baseRgb = TemperatureState.sampleMasterGradient(Mth.lerp(frac, winMin, winMax));

            if (rowY > cursorY) {
                // Lit vivid liquid column with subtle cylindrical glass shine
                int leftRgb = TemperatureState.lerpRgb(baseRgb, 0xFFFFFF, 0.30);
                int rightRgb = TemperatureState.lerpRgb(baseRgb, 0x090C12, 0.16);
                int a = (int) (235 * alphaFactor) << 24;
                gfx.fill(trackX, rowY, trackX + 1, rowY + 1, a | leftRgb);
                gfx.fill(trackX + 1, rowY, trackX + 2, rowY + 1, a | baseRgb);
                gfx.fill(trackX + 2, rowY, trackX + 3, rowY + 1, a | rightRgb);
            } else if (rowY < cursorY) {
                // Dimmed hollow glass chamber (subtle whisper of upcoming color + frosted left streak)
                int glassRgb = TemperatureState.lerpRgb(0x101620, baseRgb, 0.24);
                int aGlass = (int) (120 * alphaFactor) << 24;
                gfx.fill(trackX, rowY, trackX + trackW, rowY + 1, aGlass | glassRgb);
                int aShine = (int) (72 * alphaFactor) << 24;
                gfx.fill(trackX, rowY, trackX + 1, rowY + 1, aShine | 0xFFFFFF);
            } else {
                // Crisp bright white meniscus liquid surface
                int aMeniscus = (int) (245 * alphaFactor) << 24;
                gfx.fill(trackX, rowY, trackX + trackW, rowY + 1, aMeniscus | 0xFFFFFF);
            }
        }

        // 4. Scrolling frosted-white 0.2°C & 1.0°C glass graduation ticks
        if (TemperatureConfig.CLIENT.showScrollingRuler.get()) {
            for (int step = 280; step <= 430; step += 2) {
                double c = step / 10.0;
                double tNorm = TemperatureState.toNormalized(c);
                if (tNorm <= winMin || tNorm >= winMax) continue;
                double f = (tNorm - winMin) / Math.max(0.0001, winMax - winMin);
                int ry = (int) Math.round(stemBottom - 1 - f * (stemH - 1));
                if (ry == cursorY) continue;
                boolean major = (step % 10 == 0);
                int tickRgb = (ry > cursorY && relativeLuminance(TemperatureState.sampleMasterGradient(tNorm)) > 0.65)
                        ? 0x1E2A38 : 0xFFFFFF;
                if (major) {
                    int a = (int) ((ry < cursorY ? 125 : 95) * alphaFactor) << 24;
                    gfx.fill(trackX + 1, ry, trackX + trackW, ry + 1, a | tickRgb);
                } else {
                    int a = (int) ((ry < cursorY ? 68 : 50) * alphaFactor) << 24;
                    gfx.fill(trackX + trackW - 1, ry, trackX + trackW, ry + 1, a | tickRgb);
                }
            }
        }

        // 5. Faint target ghost line (shows where temperature is heading)
        if (TemperatureConfig.CLIENT.showTargetPip.get()) {
            double targetNorm = TemperatureState.toNormalized(TemperatureData.ClientCache.serverTargetTemp);
            double pipFrac = Mth.clamp((targetNorm - winMin) / Math.max(0.0001, winMax - winMin), 0.0, 1.0);
            int pipY = (int) Math.round(stemBottom - 1 - pipFrac * (stemH - 1));
            if (Math.abs(pipY - cursorY) >= 2) {
                int pipRgb = TemperatureState.fromCelsius(TemperatureData.ClientCache.serverTargetTemp).getColorRgb();
                gfx.fill(trackX, pipY, trackX + trackW, pipY + 1, ((int) (145 * alphaFactor) << 24) | pipRgb);
            }
        }

        // 6. Sleek 1px glass collar pinch marks hugging the tube (zero clunky white triangle!)
        int pinchMain = ((int) (245 * alphaFactor) << 24) | 0xFFFFFF;
        int pinchShadow = ((int) (140 * alphaFactor) << 24) | 0x10131A;
        gfx.fill(trackX - 2, cursorY + 1, trackX - 1, cursorY + 2, pinchShadow);
        gfx.fill(trackX - 2, cursorY, trackX - 1, cursorY + 1, pinchMain);
        gfx.fill(trackX + trackW + 1, cursorY + 1, trackX + trackW + 3, cursorY + 2, pinchShadow);
        gfx.fill(trackX + trackW + 1, cursorY, trackX + trackW + 3, cursorY + 1, pinchMain);

        // 7. Clean floating text (NO black box!) positioned beside the middle of the stem
        renderFloatingReadout(gfx, mc.font, trackX + trackW + 5, stemTop + (stemH / 2), state, alphaFactor, now);
    }

    private static void drawGlassFrame(GuiGraphics gfx, int x, int stemTop, int w, int stemH,
                                       int bulbY, int rimMain, int rimShade) {
        // Top rounded 1px glass tip
        gfx.fill(x, stemTop - 1, x + w, stemTop, rimMain);

        // Stem 1px thin side outlines
        gfx.fill(x - 1, stemTop, x, stemTop + stemH, rimMain);
        gfx.fill(x + w, stemTop, x + w + 1, stemTop + stemH, rimShade);

        // Rounded 7x5 glass bulb outline (1px thin, centered symmetrically under 3px stem!)
        // Shoulder & widest rows
        gfx.fill(x - 2, bulbY, x - 1, bulbY + 3, rimMain);
        gfx.fill(x + w + 1, bulbY, x + w + 2, bulbY + 3, rimShade);
        // Bottom taper
        gfx.fill(x - 1, bulbY + 3, x, bulbY + 4, rimMain);
        gfx.fill(x + w, bulbY + 3, x + w + 1, bulbY + 4, rimShade);
        // Bottom cap
        gfx.fill(x, bulbY + 4, x + w, bulbY + 5, rimShade);
    }

    private static void drawLiquidBulb(GuiGraphics gfx, int x, int bulbY, int rgb, double alpha) {
        int a = (int) (240 * alpha) << 24;
        int darkRgb = TemperatureState.lerpRgb(rgb, 0x090C12, 0.20);
        int softHiRgb = TemperatureState.lerpRgb(rgb, 0xFFFFFF, 0.28);

        // Interior 5x3 + bottom 3x1
        gfx.fill(x - 1, bulbY, x + 4, bulbY + 3, a | rgb);
        gfx.fill(x, bulbY + 3, x + 3, bulbY + 4, a | darkRgb);

        // Subtle right/bottom curve shadow
        gfx.fill(x + 3, bulbY + 1, x + 4, bulbY + 3, a | darkRgb);
        gfx.fill(x + 2, bulbY + 2, x + 3, bulbY + 3, a | darkRgb);

        // Glossy glass bottle specular highlight (top-left of bulb)
        gfx.fill(x - 1, bulbY, x + 1, bulbY + 1, a | softHiRgb);
        gfx.fill(x - 1, bulbY, x, bulbY + 2, ((int) (215 * alpha) << 24) | 0xFFFFFF);
    }

    private static void renderFloatingReadout(GuiGraphics gfx, Font font, int x, int midY,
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
                ? (((int) (250 * alpha) << 24) | 0xF7FAFF)
                : state.getColorArgb((int) (255 * alpha));
        int stageColor = state.getColorArgb((int) (255 * alpha));

        int totalH = (showC && showName) ? 12 : 5;
        int cy = midY - (totalH / 2);

        if (showC) {
            if (TemperatureConfig.CLIENT.usePixelBitmapFont.get()) {
                PixelFont.drawOutlined(gfx, tempStr, x, cy, tempColor, alpha);
                int ax = x + PixelFont.measure(tempStr) + 2;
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
                gfx.drawString(font, tempStr, x, cy - 1, tempColor, true);
            }
            cy += 7;
        }

        if (showName) {
            if (usePixel) {
                PixelFont.drawOutlined(gfx, stageStr.toUpperCase(Locale.ROOT), x, cy, stageColor, alpha);
            } else {
                gfx.pose().pushPose();
                gfx.pose().translate(x, cy, 0);
                gfx.pose().scale(0.5f, 0.5f, 1.0f);
                gfx.drawString(font, stageComp, 0, 0, stageColor, true);
                gfx.pose().popPose();
            }
        }
    }

    private static double relativeLuminance(int rgb) {
        double r = ((rgb >> 16) & 0xFF) / 255.0;
        double g = ((rgb >> 8) & 0xFF) / 255.0;
        double b = (rgb & 0xFF) / 255.0;
        return 0.2126 * r + 0.7152 * g + 0.0722 * b;
    }

    private static void drawPixelArrow(GuiGraphics gfx, int x, int y, boolean up, int rgb, double alpha) {
        int col = ((int) (255 * alpha) << 24) | rgb;
        int out = ((int) (200 * alpha) << 24) | 0x0C0E14;
        if (up) {
            gfx.fill(x + 1, y - 1, x + 4, y + 4, out);
            gfx.fill(x - 1, y + 2, x + 6, y + 4, out);
            gfx.fill(x + 2, y, x + 3, y + 1, col);
            gfx.fill(x + 1, y + 1, x + 4, y + 2, col);
            gfx.fill(x, y + 2, x + 5, y + 3, col);
        } else {
            gfx.fill(x - 1, y - 1, x + 6, y + 1, out);
            gfx.fill(x + 1, y - 1, x + 4, y + 4, out);
            gfx.fill(x, y, x + 5, y + 1, col);
            gfx.fill(x + 1, y + 1, x + 4, y + 2, col);
            gfx.fill(x + 2, y + 2, x + 3, y + 3, col);
        }
    }

    private static void drawWetDroplet(GuiGraphics gfx, int x, int y, double alpha) {
        int dark = ((int) (220 * alpha) << 24) | 0x164E8A;
        int light = ((int) (250 * alpha) << 24) | 0x66CCFF;
        gfx.fill(x + 1, y, x + 2, y + 1, light);
        gfx.fill(x, y + 1, x + 3, y + 3, dark);
        gfx.fill(x + 1, y + 1, x + 2, y + 3, light);
        gfx.fill(x + 1, y + 3, x + 2, y + 4, dark);
    }

    private static void drawComfortSpark(GuiGraphics gfx, int x, int y, int rgb, double alpha) {
        int out = ((int) (185 * alpha) << 24) | 0x0C0E14;
        int col = ((int) (250 * alpha) << 24) | rgb;
        gfx.fill(x, y, x + 3, y + 3, out);
        gfx.fill(x + 1, y, x + 2, y + 3, col);
        gfx.fill(x, y + 1, x + 3, y + 2, col);
    }

    // ==================== 1:1 RAZOR-SHARP 3x5 PIXEL FONT (4-WAY OUTLINE) ====================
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

        static void drawOutlined(GuiGraphics gfx, String s, int x, int y, int argb, double alpha) {
            int out = ((int) (200 * alpha) << 24) | 0x0C0E14;
            int cx = x;
            // Pass 1: Crisp 4-way 1px dark outline (readable on snow/sand with zero black box!)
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
                                gfx.fill(px - 1, py, px, py + 1, out);
                                gfx.fill(px + 1, py, px + 2, py + 1, out);
                                gfx.fill(px, py - 1, px + 1, py, out);
                                gfx.fill(px, py + 1, px + 1, py + 2, out);
                            }
                        }
                    }
                }
                cx += w + 1;
            }
            // Pass 2: Sharp foreground pixels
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
