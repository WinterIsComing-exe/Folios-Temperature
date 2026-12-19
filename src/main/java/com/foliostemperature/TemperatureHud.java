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
 * Unconnected hotbar-adjacent temperature HUD:
 * [18x18 Avatar + soft 1px rim]  [6x25 6-segment gauge]  37.1°C  (^/v)
 *                                                        Indoors / Stage
 * Above (only when active): tiny code-drawn 5x5 icons + danger hint + whispers.
 */
@EventBusSubscriber(modid = FoliosTemperature.MODID, value = Dist.CLIENT, bus = EventBusSubscriber.Bus.MOD)
public final class TemperatureHud {
    private static final int AVATAR_FACE = 18;
    private static final int AVATAR_BOX = 20;   // 18x18 face + 1px soft rim
    private static final int GAP_AVATAR_BAR = 3;
    private static final int BAR_W = 6;         // 1px bevel + 4px track + 1px bevel
    private static final int BAR_H = 25;        // 1px + 6*(3px seg) + 5*(1px gap) + 1px
    private static final int GAP_BAR_TEXT = 5;
    private static final float TEMP_SCALE = 1.25f;

    private static double displayTemp = TemperatureState.NEUTRAL_C;
    private static long lastFrameNanos = 0L;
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
        if (mc.player == null || mc.options.hideGui) return;
        if (!TemperatureConfig.CLIENT.hudEnabled.get()) return;
        if (TemperatureData.ClientCache.received && !TemperatureData.ClientCache.serverModEnabled) return;
        if (mc.player.isCreative() || mc.player.isSpectator()) return;

        long now = System.nanoTime();
        double dt = lastFrameNanos == 0L ? 0.016 : Mth.clamp((now - lastFrameNanos) / 1_000_000_000.0, 0.001, 0.1);
        lastFrameNanos = now;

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

        // ---- Subtle breathing opacity ----
        double alphaFactor = 1.0;
        double dangerPulse = 0.0;
        if (state.isDangerPulse()) {
            dangerPulse = 0.5 + 0.5 * Math.sin(now / 150_000_000.0);
            alphaFactor = 0.88 + 0.12 * dangerPulse;
        } else if (TemperatureConfig.CLIENT.fadeWhenBalanced.get()
                && state == TemperatureState.BALANCED
                && Math.abs(rate) < 0.015) {
            alphaFactor = 0.68;
        }

        // ---- Layout next to Hotbar Slot 9 ----
        int sw = gfx.guiWidth();
        int sh = gfx.guiHeight();
        int xOff = TemperatureConfig.CLIENT.hudXOffset.get();
        int yOff = TemperatureConfig.CLIENT.hudYOffset.get();

        int avatarX = (sw / 2) + 91 + 6 + xOff;
        int barY = sh - BAR_H + yOff;
        int avatarY = barY + (BAR_H - AVATAR_BOX) + 0; // sits flush with hotbar bottom (sh - 20 .. sh)
        // Lift 1px off the absolute bottom edge only when bar bottom sits at sh
        avatarY = barY + 4; // rows sh-21 .. sh-1 (centered in 22px hotbar band)
        int barX = avatarX + AVATAR_BOX + GAP_AVATAR_BAR;
        int textX = barX + BAR_W + GAP_BAR_TEXT;

        int stateRgb = state.getColorRgb();
        boolean isExtreme = state.isDangerPulse()
                || state.ordinal() <= TemperatureState.FREEZING.ordinal()
                || state.ordinal() >= TemperatureState.HEAT_EXHAUSTION.ordinal();

        // 1. Standalone Avatar (clean raw skin when balanced; soft rim only when cold/warm/extreme)
        renderAvatar(gfx, mc, avatarX, avatarY, state, stateRgb, dangerPulse, alphaFactor, now);

        // 2. Standalone 6x25 segmented gauge bar
        renderGaugeBar(gfx, barX, barY, cursorNorm, targetNorm, state, stateRgb, dangerPulse, alphaFactor);

        // 3. Crisp big Celsius readout + quiet description underneath
        renderReadout(gfx, mc.font, textX, barY, state, stateRgb, rate, alphaFactor, bannerActive, isExtreme);

        // 4. Compact code-drawn mini icons (only when active; zero missing textures)
        int iconsShown = 0;
        if (TemperatureConfig.CLIENT.showBuffBadges.get()) {
            iconsShown = renderMiniIcons(gfx, avatarX, barY - 9, alphaFactor);
        }

        // 5. Critical/stuffy effect hint (only shown when actually notable so normal play stays clean)
        int nextLineY = iconsShown > 0 ? barY - 19 : barY - 11;
        String effectKey = TemperatureData.ClientCache.effectHintKey;
        boolean showEffectLine = effectKey != null && !effectKey.isEmpty()
                && (isExtreme || TemperatureData.ClientCache.stuffyLevel > 72);
        if (showEffectLine) {
            Component effectText = Component.translatable(effectKey);
            int effectColor = TemperatureData.ClientCache.stuffyLevel > 72 && !isExtreme ? 0xD8C496 : TemperatureState.lerpRgb(stateRgb, 0xFFFFFF, 0.25);
            drawSoftText(gfx, mc.font, effectText, avatarX, nextLineY, effectColor, alphaFactor);
            nextLineY -= 10;
        }

        // 6. Whisper line (automatically positioned above icons & hints so nothing overlaps)
        renderWhisper(gfx, mc.font, sw, avatarX, nextLineY, now);
    }

    // ==================== 1. AVATAR ====================
    private static void renderAvatar(GuiGraphics gfx, Minecraft mc, int ax, int ay,
                                     TemperatureState state, int stateRgb, double dangerPulse,
                                     double alpha, long now) {
        int shake = 0;
        if (displayTemp < 33.8 && ((now / 85_000_000L) % 2 == 0)) {
            shake = ((now / 170_000_000L) % 2 == 0) ? 1 : -1;
        }

        int drawX = ax + shake;
        int drawY = ay;

        // Soft translucent rim — subtle dark slate when balanced, gentle frost/heat glow when stressed
        boolean stressed = !state.isComfortable();
        int rimRgb = stressed
                ? TemperatureState.lerpRgb(0x2A3442, stateRgb, state.isDangerPulse() ? 0.55 + 0.35 * dangerPulse : 0.45)
                : 0x262E3B;
        int rimAlpha = stressed ? (state.isDangerPulse() ? 225 : 185) : 135;
        drawRoundedOutline(gfx, drawX, drawY, AVATAR_BOX, AVATAR_BOX, argb(rimAlpha, alpha, rimRgb));

        // Clean player face inside (no heavy glaze so dark skins & hat layers stay crisp)
        int fx = drawX + 1;
        int fy = drawY + 1;
        gfx.setColor(1.0f, 1.0f, 1.0f, (float) alpha);
        PlayerFaceRenderer.draw(gfx, mc.player.getSkin(), fx, fy, AVATAR_FACE);
        gfx.setColor(1.0f, 1.0f, 1.0f, 1.0f);

        // Very light corner tint ONLY during serious cold/heat extremes
        if (state.ordinal() <= TemperatureState.SHIVERING.ordinal() || state.ordinal() >= TemperatureState.SWEATING.ordinal()) {
            int wash = (int) (18 + 20 * dangerPulse);
            gfx.fill(fx, fy, fx + AVATAR_FACE, fy + AVATAR_FACE, argb(wash, alpha, stateRgb));
        }

        // Tiny subtle pixel cue off the cheek when shivering or sweating
        if (displayTemp < 34.5) {
            int bob = (int) ((now / 450_000_000L) % 2);
            gfx.fill(drawX + AVATAR_BOX - 1, drawY + 10 + bob, drawX + AVATAR_BOX + 1, drawY + 11 + bob,
                    argb(175, alpha, 0xDCEEFF));
        } else if (displayTemp >= 39.2) {
            int drip = (int) ((now / 360_000_000L) % 3);
            gfx.fill(drawX + AVATAR_BOX - 2, drawY + 5 + drip, drawX + AVATAR_BOX - 1, drawY + 7 + drip,
                    argb(220, alpha, 0x6EC8FF));
        }
    }

    // ==================== 2. 6-SEGMENT GAUGE BAR ====================
    private static void renderGaugeBar(GuiGraphics gfx, int x, int y, double cursorNorm, double targetNorm,
                                       TemperatureState state, int stateRgb, double dangerPulse, double alpha) {
        // Soft dark slate bevel casing (rounded corners, NOT solid wide black)
        int borderRgb = state.isDangerPulse()
                ? TemperatureState.lerpRgb(0x202834, stateRgb, 0.50 + 0.40 * dangerPulse)
                : 0x222B38;
        int topLeftBevel = argb(205, alpha, borderRgb);
        int bottomRightBevel = argb(205, alpha, TemperatureState.lerpRgb(borderRgb, 0x4A586B, 0.35));
        int innerBg = argb(185, alpha, 0x0E131A);

        // Background + rounded bevel frame
        gfx.fill(x + 1, y + 1, x + BAR_W - 1, y + BAR_H - 1, innerBg);
        gfx.fill(x + 1, y, x + BAR_W - 1, y + 1, topLeftBevel);
        gfx.fill(x, y + 1, x + 1, y + BAR_H - 1, topLeftBevel);
        gfx.fill(x + 1, y + BAR_H - 1, x + BAR_W - 1, y + BAR_H, bottomRightBevel);
        gfx.fill(x + BAR_W - 1, y + 1, x + BAR_W, y + BAR_H - 1, bottomRightBevel);

        // 6 chunky 3px segments with 1px separators (exact inner height: 6*3 + 5*1 = 23px)
        for (int i = 0; i < 6; i++) {
            double lo = i / 6.0;
            double hi = (i + 1) / 6.0;
            int segTop = y + 1 + (5 - i) * 4;
            int segRgb = TemperatureState.sampleMasterGradient((lo + hi) * 0.5);

            // Subtle tinted unlit segment track so the cold-to-hot scale reads immediately
            int unlitRgb = TemperatureState.lerpRgb(0x18202B, segRgb, 0.20);
            gfx.fill(x + 1, segTop, x + 5, segTop + 3, argb(195, alpha, unlitRgb));

            double fill = Mth.clamp((cursorNorm - lo) / (hi - lo), 0.0, 1.0);
            if (fill > 0.001) {
                int lit = fill >= 0.999 ? 3 : Math.max(1, (int) Math.ceil(fill * 3.0));
                int topLitRow = segTop + 3 - lit;

                // Subtle 3-tone shading across the 4px width (specular left, pure center, shaded right)
                int leftTone = TemperatureState.lerpRgb(segRgb, 0xFFFFFF, 0.22);
                int rightTone = TemperatureState.lerpRgb(segRgb, 0x05080D, 0.18);
                gfx.fill(x + 1, topLitRow, x + 2, segTop + 3, argb(248, alpha, leftTone));
                gfx.fill(x + 2, topLitRow, x + 4, segTop + 3, argb(252, alpha, segRgb));
                gfx.fill(x + 4, topLitRow, x + 5, segTop + 3, argb(248, alpha, rightTone));

                // Crisp bright cap on the active partial segment
                if (fill < 0.999) {
                    int capTone = TemperatureState.lerpRgb(segRgb, 0xFFFFFF, 0.55);
                    gfx.fill(x + 1, topLitRow, x + 5, topLitRow + 1, argb(255, alpha, capTone));
                }
            }

            // Hairline separator between segments (row y+12 is exact 37.0°C center)
            if (i > 0) {
                int gapY = segTop + 3;
                gfx.fill(x + 1, gapY, x + 5, gapY + 1, argb(170, alpha, 0x0A0E14));
            }
        }

        // Delicate 37.0°C neutral center notch on the outer bevel edges
        int midY = y + 12;
        int notchCol = argb(165, alpha, 0xC8F0D2);
        gfx.fill(x, midY, x + 1, midY + 1, notchCol);
        gfx.fill(x + BAR_W - 1, midY, x + BAR_W, midY + 1, notchCol);

        // Optional subtle target drift ghost pip on the right inner edge
        if (TemperatureConfig.CLIENT.showTargetPip.get() && Math.abs(targetNorm - cursorNorm) > 0.025) {
            int pipY = y + 1 + (int) Math.round((1.0 - Mth.clamp(targetNorm, 0.0, 1.0)) * 22.0);
            pipY = Mth.clamp(pipY, y + 1, y + BAR_H - 2);
            gfx.fill(x + 3, pipY, x + 5, pipY + 1, argb(195, alpha, 0xF5FAFF));
        }
    }

    // ==================== 3. TEXT READOUT ====================
    private static void renderReadout(GuiGraphics gfx, Font font, int tx, int barY, TemperatureState state,
                                      int stateRgb, double rate, double alpha, boolean banner, boolean isExtreme) {
        int nextY = barY + 2;

        if (TemperatureConfig.CLIENT.showCelsius.get()) {
            String temp = String.format(Locale.ROOT, "%.1f\u00B0C", displayTemp);
            // Crisp pure white when comfortable; softly tints toward state color outside comfort
            int tempRgb = state.isComfortable()
                    ? 0xFFFFFF
                    : TemperatureState.lerpRgb(0xFFFFFF, stateRgb, isExtreme ? 0.55 : 0.30);

            gfx.pose().pushPose();
            gfx.pose().translate(tx, nextY, 0.0f);
            gfx.pose().scale(TEMP_SCALE, TEMP_SCALE, 1.0f);
            drawSoftText(gfx, font, temp, 0, 0, tempRgb, alpha);
            gfx.pose().popPose();

            // Subtle 5x3 trend chevron beside Celsius only when actively shifting
            if (TemperatureConfig.CLIENT.showTrendArrow.get() && Math.abs(rate) >= 0.025) {
                int arrowX = tx + Math.round(font.width(temp) * TEMP_SCALE) + 3;
                int arrowY = nextY + 3;
                boolean rising = rate > 0.0;
                int arrowRgb = rising ? 0xFFB066 : 0x7CD4FF;
                drawChevron(gfx, arrowX, arrowY, rising, arrowRgb, alpha);
            }

            nextY = barY + 14;
        }

        // Description line: live scenario tag normally, stage name on transitions / extremes / config
        boolean showStage = isExtreme || banner || TemperatureConfig.CLIENT.alwaysShowStageName.get();
        String scenario = TemperatureData.ClientCache.scenarioTag;
        boolean hasScenario = TemperatureConfig.CLIENT.showScenarioTag.get() && scenario != null && !scenario.isEmpty();

        Component label;
        int labelRgb;
        if (showStage || !hasScenario) {
            label = Component.translatable(state.getHudTranslationKey());
            labelRgb = (isExtreme || banner)
                    ? TemperatureState.lerpRgb(stateRgb, 0xFFFFFF, 0.25)
                    : 0xC6CFD8;
        } else {
            label = Component.literal(scenario);
            labelRgb = 0xC6CFD8;
        }

        drawSoftText(gfx, font, label, tx, nextY, labelRgb, alpha * 0.92);
    }

    private static void drawChevron(GuiGraphics gfx, int x, int y, boolean up, int rgb, double alpha) {
        int shadow = argb(75, alpha, 0x05080D);
        int col = argb(235, alpha, rgb);
        if (up) {
            gfx.fill(x + 2, y + 1, x + 3, y + 2, shadow);
            gfx.fill(x + 1, y + 2, x + 4, y + 3, shadow);
            gfx.fill(x + 2, y, x + 3, y + 1, col);
            gfx.fill(x + 1, y + 1, x + 2, y + 2, col);
            gfx.fill(x + 3, y + 1, x + 4, y + 2, col);
            gfx.fill(x, y + 2, x + 1, y + 3, col);
            gfx.fill(x + 4, y + 2, x + 5, y + 3, col);
        } else {
            gfx.fill(x + 1, y + 1, x + 4, y + 2, shadow);
            gfx.fill(x + 2, y + 2, x + 3, y + 3, shadow);
            gfx.fill(x, y, x + 1, y + 1, col);
            gfx.fill(x + 4, y, x + 5, y + 1, col);
            gfx.fill(x + 1, y + 1, x + 2, y + 2, col);
            gfx.fill(x + 3, y + 1, x + 4, y + 2, col);
            gfx.fill(x + 2, y + 2, x + 3, y + 3, col);
        }
    }

    // ==================== 4. CODE-DRAWN MINI ICONS (7x7 chips, max 4) ====================
    private static int renderMiniIcons(GuiGraphics gfx, int startX, int y, double alpha) {
        int x = startX;
        int count = 0;

        // 1. Environment / wetness badge
        int envId = TemperatureData.ClientCache.envBadgeId;
        if (envId == 0 && TemperatureData.ClientCache.wetness > 0.18) {
            envId = 2; // water droplet
        }
        if (envId > 0 && count < 4) {
            drawEnvChip(gfx, x, y, envId, alpha);
            x += 9;
            count++;
        }

        // 2. Comfort / bed warmth
        int comfort = TemperatureData.ClientCache.comfortType;
        int comfortTicks = TemperatureData.ClientCache.comfortTicks;
        if (comfort > 0 && comfortTicks > 0 && count < 4) {
            if (comfort == 1) drawChip(gfx, x, y, 0xF2A84B, ICON_FLAME, alpha);
            else if (comfort == 2) drawChip(gfx, x, y, 0x4CE8D0, ICON_DROPLET, alpha);
            else if (comfort == 4) drawChip(gfx, x, y, 0x9BD8FF, ICON_SNOW, alpha);
            else drawChip(gfx, x, y, 0xE8B568, ICON_ROOF, alpha);
            x += 9;
            count++;
        } else if (TemperatureData.ClientCache.bedWarmthTicks > 0 && count < 4) {
            drawChip(gfx, x, y, 0xECA8A2, ICON_BED, alpha);
            x += 9;
            count++;
        }

        // 3. Stuffy room / Fire Res / Conduit
        if (TemperatureData.ClientCache.stuffyLevel > 55 && count < 4) {
            drawChip(gfx, x, y, 0xC8D0D8, ICON_SMOKE, alpha);
            x += 9;
            count++;
        } else if (TemperatureData.ClientCache.fireResActive && displayTemp >= 37.6 && count < 4) {
            drawChip(gfx, x, y, 0xFF9436, ICON_SHIELD, alpha);
            x += 9;
            count++;
        } else if (TemperatureData.ClientCache.conduitActive && count < 4) {
            drawChip(gfx, x, y, 0x5CE0FF, ICON_SHIELD, alpha);
            x += 9;
            count++;
        }

        // 4. Active food/drink buff
        int foodKind = TemperatureData.ClientCache.foodBuffKind;
        if (foodKind > 0 && TemperatureData.ClientCache.foodBuffTicks > 0 && count < 4) {
            int rgb = (foodKind == 2 || foodKind == 5) ? 0x5CE0FF : (foodKind == 4 ? 0xF05A3E : 0xF0B25A);
            drawChip(gfx, x, y, rgb, ICON_BOWL, alpha);
            count++;
        }

        return count;
    }

    private static void drawEnvChip(GuiGraphics gfx, int x, int y, int envId, double alpha) {
        switch (envId) {
            case 1 -> drawChip(gfx, x, y, 0xFF7828, ICON_FLAME, alpha);    // lava / wildfire
            case 2 -> drawChip(gfx, x, y, 0x58B8FF, ICON_DROPLET, alpha);  // wet / swimming
            case 3 -> drawChip(gfx, x, y, 0xC8D6E4, ICON_WIND, alpha);     // wind
            case 4 -> drawChip(gfx, x, y, 0x74D674, ICON_LEAF, alpha);     // tree shade
            case 5 -> drawChip(gfx, x, y, 0x9AA2AE, ICON_CAVE, alpha);     // cave
            case 6 -> drawChip(gfx, x, y, 0xE8BE78, ICON_ROOF, alpha);     // indoors
            case 7 -> drawChip(gfx, x, y, 0xDE5858, ICON_DIAMOND, alpha);  // nether
            case 8 -> drawChip(gfx, x, y, 0xC688F0, ICON_DIAMOND, alpha);  // end
            default -> { }
        }
    }

    private static void drawChip(GuiGraphics gfx, int x, int y, int rgb, String[] shape, double alpha) {
        // Soft translucent 7x7 chip (no harsh black box)
        gfx.fill(x + 1, y, x + 6, y + 7, argb(130, alpha, 0x121822));
        gfx.fill(x, y + 1, x + 7, y + 6, argb(130, alpha, 0x121822));
        int pxCol = argb(248, alpha, rgb);
        for (int row = 0; row < 5; row++) {
            String line = shape[row];
            for (int col = 0; col < 5; col++) {
                if (line.charAt(col) == '#') {
                    gfx.fill(x + 1 + col, y + 1 + row, x + 2 + col, y + 2 + row, pxCol);
                }
            }
        }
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
        drawSoftText(gfx, font, text, wx, y, activeWhisperColorRgb, fade);
    }

    // ==================== HELPERS ====================
    /** Soft 30%-opacity single drop shadow (zero heavy outline, legible on snow & caves). */
    private static void drawSoftText(GuiGraphics gfx, Font font, String text, int x, int y, int rgb, double alpha) {
        gfx.drawString(font, text, x + 1, y + 1, argb(76, alpha, 0x05080D), false);
        gfx.drawString(font, text, x, y, argb(255, alpha, rgb), false);
    }

    private static void drawSoftText(GuiGraphics gfx, Font font, Component text, int x, int y, int rgb, double alpha) {
        gfx.drawString(font, text, x + 1, y + 1, argb(76, alpha, 0x05080D), false);
        gfx.drawString(font, text, x, y, argb(255, alpha, rgb), false);
    }

    private static void drawRoundedOutline(GuiGraphics gfx, int x, int y, int w, int h, int argb) {
        gfx.fill(x + 1, y, x + w - 1, y + 1, argb);
        gfx.fill(x + 1, y + h - 1, x + w - 1, y + h, argb);
        gfx.fill(x, y + 1, x + 1, y + h - 1, argb);
        gfx.fill(x + w - 1, y + 1, x + w, y + h - 1, argb);
    }

    private static int argb(int alpha255, double factor, int rgb) {
        int a = (int) Math.round(Mth.clamp(alpha255 * factor, 0.0, 255.0));
        return (a << 24) | (rgb & 0xFFFFFF);
    }

    // Crisp 5x5 pixel icon masks (zero external texture files)
    private static final String[] ICON_DROPLET = {
            "..#..",
            ".###.",
            "#####",
            "#####",
            ".###."
    };
    private static final String[] ICON_FLAME = {
            "..#..",
            ".##..",
            ".###.",
            "#####",
            ".###."
    };
    private static final String[] ICON_SNOW = {
            "..#..",
            "#.#.#",
            "#####",
            "#.#.#",
            "..#.."
    };
    private static final String[] ICON_LEAF = {
            "..###",
            ".####",
            "####.",
            "###..",
            "#...."
    };
    private static final String[] ICON_WIND = {
            "####.",
            "....#",
            ".###.",
            ".....",
            "#####"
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
    private static final String[] ICON_ROOF = {
            "..#..",
            ".###.",
            "#####",
            "#...#",
            "#...#"
    };
    private static final String[] ICON_CAVE = {
            ".###.",
            "#...#",
            "#...#",
            "#...#",
            "##.##"
    };
    private static final String[] ICON_BED = {
            "#....",
            "##.##",
            "#####",
            "#####",
            "#...#"
    };
    private static final String[] ICON_DIAMOND = {
            "..#..",
            ".###.",
            "#####",
            ".###.",
            "..#.."
    };
    private static final String[] ICON_BOWL = {
            ".#.#.",
            ".....",
            "#####",
            "#####",
            ".###."
    };
}
