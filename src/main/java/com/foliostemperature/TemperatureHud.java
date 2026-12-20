package com.foliostemperature;

import com.foliostemperature.FoliosTemperature.HudAnchor;
import com.foliostemperature.FoliosTemperature.HudChipStyle;
import com.foliostemperature.FoliosTemperature.HudMode;
import com.foliostemperature.FoliosTemperature.ItemTempTag;
import com.foliostemperature.FoliosTemperature.TemperatureConfig;
import com.foliostemperature.FoliosTemperature.TemperatureState;
import com.foliostemperature.FoliosTemperature.WhisperMode;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.ChatFormatting;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.PlayerFaceRenderer;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffectInstance;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterGuiLayersEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.neoforge.client.gui.ConfigurationScreen;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.neoforged.neoforge.client.gui.VanillaGuiLayers;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.player.ItemTooltipEvent;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static com.foliostemperature.TemperatureData.*;

/**
 * Clean expressive temperature HUD (Protocol "9"):
 * - LOCKED core geometry: 18x18 avatar (16px face), 4x18 twin bars, 1.0f C/F readout at +35px, 0.72f sub-label
 * - Multi-color 9x9 palette pixel-art icons inside 11x11 pills (zero duplicate icons, zero external PNGs)
 * - Collision guards (HOTBAR_LEFT off-hand, HOTBAR_RIGHT Hunger/Air, TOP_RIGHT potion boxes, FULL_TEXT +N)
 * - Whisper translucent backdrop pill (+3px gap, 7.0s action tips, 1px critical accent bar)
 * - Outward side-tick target caret, rapid-shift lag tip & breathing balanced stub
 * - Grace buffer chip, exact hunger drain intervals, rich ChatScreen hover inspector & Drag-to-Move HUD
 * - Smooth fadeWhenBalanced calm mode & clinical <31.2C / >=40.8C avatar clarity
 */
@EventBusSubscriber(modid = FoliosTemperature.MODID, value = Dist.CLIENT)
public final class TemperatureHud {
    // ===== LOCKED CORE GEOMETRY (DO NOT CHANGE!) =====
    private static final int FACE_SIZE = 16;
    private static final int AVATAR_BOX = 18;
    private static final int GAP_AVATAR_BARS = 3;
    private static final int LINE_OUTER_W = 4;
    private static final int LINE_GAP = 1;
    private static final int BARS_H = 18;
    private static final int BAR_INNER_H = 16;
    private static final int GAP_BARS_TEXT = 5;

    private static final float DESC_SCALE = 0.72f;
    private static final float CHIP_SCALE = 0.66f;
    private static final float WHISPER_SCALE = 0.68f;
    // ==================================================

    private static final int PILL_SIZE = 11; // 9x9 multi-color icon canvas + 1px border!
    private static final double SIGNIFICANT_RATE = 0.025;
    private static final double URGENT_RATE = 0.20;

    public static final KeyMapping HUD_MODE_KEY = new KeyMapping(
            "foliostemperature.key.cycle_hud",
            InputConstants.Type.KEYSYM,
            InputConstants.UNKNOWN.getValue(),
            "foliostemperature.key.category"
    );

    private static double displayTemp = TemperatureState.NEUTRAL_C;
    private static double lagTemp = TemperatureState.NEUTRAL_C;
    private static double smoothAlpha = 1.0;
    private static long lastFrameNanos;
    private static double activeClockSec;
    private static TemperatureState lastShownState = TemperatureState.BALANCED;
    private static double stageBannerUntilSec;

    private static long lastSeenWhisperSeq;
    private static String activeWhisperKey = "";
    private static int activeWhisperColorRgb = 0xDCE4EC;
    private static double activeWhisperStartSec;
    private static double activeWhisperDurSec = 4.2;
    private static boolean activeWhisperPriority;
    private static boolean activeWhisperEasterEgg;

    private static int prevShockTicks;
    private static double shockJoltUntilSec;
    private static int prevCauseFlags;
    private static double secondWindSweepStartSec = -99.0;
    private static final Map<String, Double> chipAppearTimes = new HashMap<>();
    private static final Set<String> activeChipIds = new HashSet<>();
    private static final List<HoverBox> hoverBoxes = new ArrayList<>();

    // Drag-to-Move HUD state (active strictly inside ChatScreen!)
    private static int lastHudX, lastHudY, lastHudW, lastHudH;
    private static boolean draggingHud;
    private static double dragStartMouseX, dragStartMouseY;
    private static int dragStartOffX, dragStartOffY;

    private record HoverBox(int x, int y, int w, int h, List<Component> lines) {}
    private record StatusChip(String id, int priority, boolean negative, String[] icon,
                              int iconRgb, int accentRgb, String text, double progress,
                              String tooltipTitle, String tooltipHint) {}

    public static void registerClientHooks(ModContainer container) {
        container.registerExtensionPoint(IConfigScreenFactory.class, ConfigurationScreen::new);
        NeoForge.EVENT_BUS.addListener((ClientPlayerNetworkEvent.LoggingOut e) -> resetClientState());
        NeoForge.EVENT_BUS.addListener((ClientPlayerNetworkEvent.LoggingIn e) -> resetClientState());
        NeoForge.EVENT_BUS.addListener(TemperatureHud::onItemTooltip);
        NeoForge.EVENT_BUS.addListener(TemperatureHud::onClientTick);
        NeoForge.EVENT_BUS.addListener(TemperatureHud::onScreenRenderPost);
        NeoForge.EVENT_BUS.addListener(TemperatureHud::onMousePressed);
        NeoForge.EVENT_BUS.addListener(TemperatureHud::onMouseDragged);
        NeoForge.EVENT_BUS.addListener(TemperatureHud::onMouseReleased);
    }

    private static void resetClientState() {
        ClientCache.reset();
        displayTemp = TemperatureState.NEUTRAL_C;
        lagTemp = TemperatureState.NEUTRAL_C;
        smoothAlpha = 1.0;
        lastFrameNanos = 0L;
        activeClockSec = 0.0;
        lastShownState = TemperatureState.BALANCED;
        stageBannerUntilSec = 0.0;
        lastSeenWhisperSeq = 0L;
        activeWhisperKey = "";
        activeWhisperColorRgb = 0xDCE4EC;
        activeWhisperStartSec = 0.0;
        activeWhisperDurSec = 4.2;
        activeWhisperPriority = false;
        activeWhisperEasterEgg = false;
        prevShockTicks = 0;
        shockJoltUntilSec = 0.0;
        prevCauseFlags = 0;
        secondWindSweepStartSec = -99.0;
        draggingHud = false;
        chipAppearTimes.clear();
        activeChipIds.clear();
        hoverBoxes.clear();
    }

    private static void onClientTick(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return;
        while (HUD_MODE_KEY.consumeClick()) {
            HudMode cur = TemperatureConfig.CLIENT.hudMode.get();
            HudMode next = switch (cur) {
                case FULL -> HudMode.MINIMAL;
                case MINIMAL -> HudMode.HIDDEN;
                case HIDDEN -> HudMode.FULL;
            };
            TemperatureConfig.CLIENT.hudMode.set(next);
            TemperatureConfig.CLIENT_SPEC.save();
            mc.player.displayClientMessage(
                    Component.translatable("foliostemperature.hud_mode." + next.name().toLowerCase(Locale.ROOT)), true);
        }
    }

    private static void onItemTooltip(ItemTooltipEvent event) {
        if (!TemperatureConfig.CLIENT.enableItemTooltips.get()) return;
        if (ClientCache.received && !ClientCache.serverModEnabled) return;
        ItemTempTag tag = FoliosTemperature.classifyItemTag(event.getItemStack());
        if (tag == ItemTempTag.NONE) return;

        Component line = switch (tag) {
            case WARMING -> Component.translatable("foliostemperature.tooltip.warming").withStyle(ChatFormatting.GOLD);
            case COOLING -> Component.translatable("foliostemperature.tooltip.cooling").withStyle(ChatFormatting.AQUA);
            case SPICY -> Component.translatable("foliostemperature.tooltip.spicy").withStyle(ChatFormatting.RED);
            case ALCOHOL -> Component.translatable("foliostemperature.tooltip.alcohol").withStyle(ChatFormatting.YELLOW);
            case INSULATED -> Component.translatable("foliostemperature.tooltip.insulated").withStyle(ChatFormatting.GREEN);
            case HEAT_TRAPPING -> Component.translatable("foliostemperature.tooltip.heat_trapping").withStyle(ChatFormatting.GRAY);
            case NETHER_WARD -> Component.translatable("foliostemperature.tooltip.nether_ward").withStyle(ChatFormatting.LIGHT_PURPLE);
            case SUN_SHADE -> Component.translatable("foliostemperature.tooltip.sun_shade").withStyle(ChatFormatting.GREEN);
            case POCKET_WARMER -> Component.translatable("foliostemperature.tooltip.pocket_warmer").withStyle(ChatFormatting.GOLD);
            case COOL_PACK -> Component.translatable("foliostemperature.tooltip.cool_pack").withStyle(ChatFormatting.AQUA);
            case SOUL_COOL -> Component.translatable("foliostemperature.tooltip.soul_cool").withStyle(ChatFormatting.AQUA);
            case DIVING_GEAR -> Component.translatable("foliostemperature.tooltip.diving_gear").withStyle(ChatFormatting.AQUA);
            case FROST_GEAR -> Component.translatable("foliostemperature.tooltip.frost_gear").withStyle(ChatFormatting.AQUA);
            case HEAT_GEAR -> Component.translatable("foliostemperature.tooltip.heat_gear").withStyle(ChatFormatting.GOLD);
            default -> null;
        };
        if (line != null) event.getToolTip().add(line);
    }

    // ==================== DRAG-TO-MOVE HUD & CHAT HOVER INSPECTOR ====================

    private static boolean insideMainHud(double mx, double my) {
        return lastHudW > 0 && mx >= lastHudX - 2 && mx <= lastHudX + lastHudW + 2
                && my >= lastHudY - 2 && my <= lastHudY + lastHudH + 2;
    }

    private static void onMousePressed(ScreenEvent.MouseButtonPressed.Pre event) {
        if (!(event.getScreen() instanceof ChatScreen)) return;
        if (!TemperatureConfig.CLIENT.hudEnabled.get() || TemperatureConfig.CLIENT.hudMode.get() == HudMode.HIDDEN) return;
        if (!insideMainHud(event.getMouseX(), event.getMouseY())) return;

        if (event.getButton() == 0) {
            draggingHud = true;
            dragStartMouseX = event.getMouseX();
            dragStartMouseY = event.getMouseY();
            dragStartOffX = TemperatureConfig.CLIENT.hudXOffset.get();
            dragStartOffY = TemperatureConfig.CLIENT.hudYOffset.get();
            event.setCanceled(true);
        } else if (event.getButton() == 1) {
            TemperatureConfig.CLIENT.hudXOffset.set(0);
            TemperatureConfig.CLIENT.hudYOffset.set(0);
            TemperatureConfig.CLIENT_SPEC.save();
            event.setCanceled(true);
        }
    }

    private static void onMouseDragged(ScreenEvent.MouseDragged.Pre event) {
        if (!draggingHud) return;
        if (!(event.getScreen() instanceof ChatScreen)) {
            draggingHud = false;
            return;
        }
        int nx = Mth.clamp(dragStartOffX + (int) Math.round(event.getMouseX() - dragStartMouseX), -500, 500);
        int ny = Mth.clamp(dragStartOffY + (int) Math.round(event.getMouseY() - dragStartMouseY), -500, 500);
        TemperatureConfig.CLIENT.hudXOffset.set(nx);
        TemperatureConfig.CLIENT.hudYOffset.set(ny);
        event.setCanceled(true);
    }

    private static void onMouseReleased(ScreenEvent.MouseButtonReleased.Pre event) {
        if (draggingHud && event.getButton() == 0) {
            draggingHud = false;
            TemperatureConfig.CLIENT_SPEC.save();
            event.setCanceled(true);
        }
    }

    private static void onScreenRenderPost(ScreenEvent.Render.Post event) {
        if (!(event.getScreen() instanceof ChatScreen)) {
            draggingHud = false;
            return;
        }
        if (!TemperatureConfig.CLIENT.hudEnabled.get()) return;
        if (TemperatureConfig.CLIENT.hudMode.get() == HudMode.HIDDEN) return;

        Minecraft mc = Minecraft.getInstance();
        int mx = event.getMouseX();
        int my = event.getMouseY();
        GuiGraphics gfx = event.getGuiGraphics();

        // Subtle drag frame when hovering or dragging the main HUD inside Chat
        if (draggingHud || insideMainHud(mx, my)) {
            int outlineCol = draggingHud ? 0xD07ED4FF : 0x70DCE8F2;
            int bx = lastHudX - 2, by = lastHudY - 2, bw = lastHudW + 4, bh = lastHudH + 4;
            gfx.fill(bx, by, bx + bw, by + 1, outlineCol);
            gfx.fill(bx, by + bh - 1, bx + bw, by + bh, outlineCol);
            gfx.fill(bx, by, bx + 1, by + bh, outlineCol);
            gfx.fill(bx + bw - 1, by, bx + bw, by + bh, outlineCol);
        }

        if (draggingHud || !TemperatureConfig.CLIENT.enableHudHoverTooltips.get() || hoverBoxes.isEmpty()) return;
        for (HoverBox box : hoverBoxes) {
            if (mx >= box.x() && mx <= box.x() + box.w() && my >= box.y() && my <= box.y() + box.h()) {
                gfx.renderComponentTooltip(mc.font, box.lines(), mx, my);
                return;
            }
        }
    }

    @SubscribeEvent
    public static void onRegisterKeyMappings(RegisterKeyMappingsEvent event) {
        event.register(HUD_MODE_KEY);
    }

    @SubscribeEvent
    public static void onRegisterGuiLayers(RegisterGuiLayersEvent event) {
        event.registerAbove(
                VanillaGuiLayers.HOTBAR,
                ResourceLocation.fromNamespaceAndPath(FoliosTemperature.MODID, "temperature_bar"),
                TemperatureHud::render
        );
    }

    // ==================== MAIN RENDER ====================

    private static void render(GuiGraphics gfx, DeltaTracker deltaTracker) {
        Minecraft mc = Minecraft.getInstance();
        hoverBoxes.clear();
        if (mc.player == null || mc.options.hideGui) {
            lastHudW = 0;
            return;
        }
        if (!TemperatureConfig.CLIENT.hudEnabled.get()) {
            lastHudW = 0;
            return;
        }
        HudMode mode = TemperatureConfig.CLIENT.hudMode.get();
        if (mode == HudMode.HIDDEN) {
            lastHudW = 0;
            return;
        }
        if (ClientCache.received && !ClientCache.serverModEnabled) {
            lastHudW = 0;
            return;
        }
        if (mc.player.isCreative() || mc.player.isSpectator()) {
            lastHudW = 0;
            return;
        }

        long now = System.nanoTime();
        boolean paused = mc.isPaused();
        double dt = 0.0;
        if (!paused && lastFrameNanos != 0L) {
            dt = Mth.clamp((now - lastFrameNanos) / 1_000_000_000.0, 0.001, 0.1);
        }
        lastFrameNanos = now;
        activeClockSec += dt;

        // Incoming whisper — NEVER overwrite a live priority danger alert!
        long seq = ClientCache.whisperSeq;
        if (seq != lastSeenWhisperSeq) {
            lastSeenWhisperSeq = seq;
            String incoming = ClientCache.whisperKey;
            boolean incPri = ClientCache.whisperPriority;
            boolean livePriority = activeWhisperPriority && (activeClockSec - activeWhisperStartSec) < activeWhisperDurSec;
            if (incoming != null && !incoming.isEmpty() && (!livePriority || incPri)) {
                activeWhisperKey = incoming;
                activeWhisperColorRgb = ClientCache.whisperColorRgb;
                activeWhisperPriority = incPri;
                activeWhisperEasterEgg = ClientCache.whisperEasterEgg;
                activeWhisperStartSec = activeClockSec;
                activeWhisperDurSec = incoming.startsWith("foliostemperature.tip.") ? 7.0 : (incPri ? 6.0 : 4.2);
            }
        }

        int curShock = ClientCache.shockTicks;
        if (curShock > prevShockTicks + 40) shockJoltUntilSec = activeClockSec + 0.18;
        prevShockTicks = curShock;

        int cf = ClientCache.causeFlags;
        if ((cf & CF_SECOND_WIND) != 0 && (prevCauseFlags & CF_SECOND_WIND) == 0) {
            secondWindSweepStartSec = activeClockSec;
        }
        prevCauseFlags = cf;

        double targetServerTemp = ClientCache.serverBodyTemp;
        if (!Double.isFinite(targetServerTemp)) targetServerTemp = TemperatureState.NEUTRAL_C;
        if (!Double.isFinite(displayTemp)) displayTemp = TemperatureState.NEUTRAL_C;
        if (!Double.isFinite(lagTemp)) lagTemp = displayTemp;

        double rate = Double.isFinite(ClientCache.ratePerSec) ? ClientCache.ratePerSec : 0.0;
        double serverGoal = Double.isFinite(ClientCache.serverTargetTemp) ? ClientCache.serverTargetTemp : targetServerTemp;

        if (!paused && ClientCache.received && ClientCache.lastUpdateNanos > 0L) {
            double ageSec = Mth.clamp((now - ClientCache.lastUpdateNanos) / 1_000_000_000.0, 0.0, 1.0);
            double predicted = targetServerTemp + rate * ageSec;
            targetServerTemp = rate >= 0.0
                    ? Math.min(predicted, Math.max(targetServerTemp, serverGoal))
                    : Math.max(predicted, Math.min(targetServerTemp, serverGoal));
        }

        if (Math.abs(targetServerTemp - displayTemp) > 2.0) {
            displayTemp = targetServerTemp;
            lagTemp = targetServerTemp;
            lastShownState = TemperatureState.fromCelsius(displayTemp);
            stageBannerUntilSec = 0.0;
        } else if (dt > 0.0) {
            displayTemp += (targetServerTemp - displayTemp) * (1.0 - Math.exp(-8.5 * dt));
            lagTemp += (displayTemp - lagTemp) * (1.0 - Math.exp(-1.4 * dt));
        }
        displayTemp = Mth.clamp(displayTemp, TemperatureState.MIN_DISPLAY_C - 2.0, TemperatureState.MAX_DISPLAY_C + 2.0);
        lagTemp = Mth.clamp(lagTemp, TemperatureState.MIN_DISPLAY_C - 2.0, TemperatureState.MAX_DISPLAY_C + 2.0);

        TemperatureState state = TemperatureState.fromCelsius(displayTemp);
        if (state != lastShownState) {
            boolean meaningful = state == TemperatureState.BALANCED
                    || state.isDangerPulse()
                    || state.isColdStress() != lastShownState.isColdStress()
                    || state.isHeatStress() != lastShownState.isHeatStress()
                    || Math.abs(state.ordinal() - lastShownState.ordinal()) >= 2;
            lastShownState = state;
            stageBannerUntilSec = activeClockSec + (meaningful ? 3.2 : 1.1);
        }
        boolean bannerActive = activeClockSec < stageBannerUntilSec;

        boolean extremeBlink = TemperatureConfig.CLIENT.enableExtremeHudBlink.get() && state.isDangerPulse();
        boolean blinkOn = extremeBlink && ((((long) (activeClockSec / 0.28)) % 2) == 0);

        boolean calmAndSteady = state == TemperatureState.BALANCED
                && Math.abs(rate) < 0.015
                && ClientCache.wetness < 0.15
                && ClientCache.shockTicks == 0
                && ClientCache.stuffyLevel <= 55
                && ClientCache.graceTicks == 0;

        double targetAlpha = 1.0;
        double dangerPulse = 0.0;
        if (state.isDangerPulse() || ClientCache.shockTicks > 0) {
            dangerPulse = 0.5 + 0.5 * Math.sin(activeClockSec / 0.16);
            targetAlpha = blinkOn ? 1.0 : (0.78 + 0.22 * dangerPulse);
        } else if (TemperatureConfig.CLIENT.fadeWhenBalanced.get() && calmAndSteady && !(mc.screen instanceof ChatScreen)) {
            targetAlpha = 0.46;
        }
        if (dt > 0.0) {
            smoothAlpha += (targetAlpha - smoothAlpha) * (1.0 - Math.exp(-7.0 * dt));
        } else {
            smoothAlpha = targetAlpha;
        }
        double alphaFactor = Mth.clamp(smoothAlpha, 0.35, 1.0);

        // Pre-compute EXACT rendered readout & sub-label width (for locked layout + collision guards!)
        boolean isExtreme = state.isDangerPulse()
                || state.ordinal() <= TemperatureState.FREEZING.ordinal()
                || state.ordinal() >= TemperatureState.HEAT_EXHAUSTION.ordinal();
        boolean showSubLabel = (mode == HudMode.FULL);
        boolean showStage = isExtreme || bannerActive || TemperatureConfig.CLIENT.alwaysShowStageName.get();
        String scenarioKey = ClientCache.scenarioKey == null ? "" : ClientCache.scenarioKey;
        boolean hasScenario = TemperatureConfig.CLIENT.showScenarioTag.get() && !scenarioKey.isEmpty();

        Component subLabelComp = null;
        int subLabelRgb = 0xCED6DE;
        if (showSubLabel) {
            if (showStage || !hasScenario) {
                subLabelComp = Component.translatable(state.getHudTranslationKey());
                subLabelRgb = blinkOn ? 0xFFFFFF
                        : ((isExtreme || bannerActive) ? TemperatureState.lerpRgb(state.getColorRgb(), 0xFFFFFF, 0.28) : 0xCED6DE);
            } else {
                subLabelComp = Component.translatable("foliostemperature.scenario." + scenarioKey);
            }
        }

        boolean useF = TemperatureConfig.CLIENT.showFahrenheit.get();
        String tempText = useF
                ? String.format(Locale.ROOT, "%.1f\u00B0F", TemperatureState.toFahrenheit(displayTemp))
                : String.format(Locale.ROOT, "%.1f\u00B0C", displayTemp);
        int readoutTopW = 0;
        if (TemperatureConfig.CLIENT.showCelsius.get()) {
            readoutTopW = mc.font.width(tempText);
            if (TemperatureConfig.CLIENT.showTrendArrow.get() && Math.abs(rate) >= SIGNIFICANT_RATE) readoutTopW += 10;
            if (extremeBlink) readoutTopW += 7;
        }
        int subLabelW = subLabelComp != null ? Math.round(mc.font.width(subLabelComp) * DESC_SCALE) : 0;
        int hudTotalW = AVATAR_BOX + GAP_AVATAR_BARS + (LINE_OUTER_W * 2 + LINE_GAP) + GAP_BARS_TEXT
                + Math.max(readoutTopW, subLabelW);

        int sw = gfx.guiWidth();
        int sh = gfx.guiHeight();
        int xOff = TemperatureConfig.CLIENT.hudXOffset.get();
        int yOff = TemperatureConfig.CLIENT.hudYOffset.get();
        HudAnchor anchor = TemperatureConfig.CLIENT.hudAnchor.get();

        int avatarX;
        int baseY;
        boolean topAnchored = (anchor == HudAnchor.TOP_LEFT || anchor == HudAnchor.TOP_RIGHT);
        boolean rightAnchored = (anchor == HudAnchor.HOTBAR_RIGHT || anchor == HudAnchor.TOP_RIGHT || anchor == HudAnchor.BOTTOM_RIGHT);
        switch (anchor) {
            case HOTBAR_LEFT -> {
                int offhandPad = mc.player.getOffhandItem().isEmpty() ? 6 : 33;
                int leftEdge = (sw / 2) - 91 - offhandPad;
                avatarX = Math.min(leftEdge - hudTotalW, (sw / 2) - 91 - 96) + xOff;
                baseY = sh - BARS_H - 2 + yOff;
            }
            case TOP_LEFT -> { avatarX = 6 + xOff; baseY = 6 + yOff; }
            case TOP_RIGHT -> {
                int potionPush = computeTopRightPotionPush(mc);
                avatarX = sw - Math.max(96, hudTotalW + 6) + xOff;
                baseY = 6 + potionPush + yOff;
            }
            case BOTTOM_LEFT -> { avatarX = 6 + xOff; baseY = sh - BARS_H - 4 + yOff; }
            case BOTTOM_RIGHT -> { avatarX = sw - Math.max(96, hudTotalW + 6) + xOff; baseY = sh - BARS_H - 4 + yOff; }
            default -> {
                // LOCKED default HOTBAR_RIGHT anchor — zero shift on normal screens!
                avatarX = (sw / 2) + 91 + 6 + xOff;
                baseY = sh - BARS_H - 2 + yOff;
            }
        }

        avatarX = Mth.clamp(avatarX, 2, Math.max(2, sw - hudTotalW - 2));
        baseY = Mth.clamp(baseY, 2, Math.max(2, sh - BARS_H - 2));

        lastHudX = avatarX;
        lastHudY = baseY;
        lastHudW = hudTotalW;
        lastHudH = BARS_H;

        int barsX = avatarX + AVATAR_BOX + GAP_AVATAR_BARS;
        int textX = barsX + (LINE_OUTER_W * 2 + LINE_GAP) + GAP_BARS_TEXT;
        int stateRgb = state.getColorRgb();
        boolean burningNow = mc.player.isOnFire() || ClientCache.burningNow;

        renderAvatar(gfx, mc, avatarX, baseY, state, stateRgb, dangerPulse, blinkOn, alphaFactor, burningNow, cf);
        renderTwinBars(gfx, barsX, baseY, serverGoal, state, rate, dangerPulse, blinkOn, alphaFactor);
        renderReadout(gfx, mc.font, textX, baseY, tempText, state, stateRgb, rate, blinkOn, extremeBlink,
                alphaFactor, subLabelComp, subLabelRgb);

        // Rich ChatScreen hover inspector (uses already-synced unused fields: graceTicks, effectHintKey, depth, comfort!)
        List<Component> mainTip = new ArrayList<>(8);
        mainTip.add(Component.translatable(state.getTranslationKey()).withColor(stateRgb));
        String cBody = String.format(Locale.ROOT, "%.1f\u00B0C", displayTemp);
        String fBody = String.format(Locale.ROOT, "%.1f\u00B0F", TemperatureState.toFahrenheit(displayTemp));
        String goalStr = useF
                ? String.format(Locale.ROOT, "%.1f\u00B0F", TemperatureState.toFahrenheit(serverGoal))
                : String.format(Locale.ROOT, "%.1f\u00B0C", serverGoal);
        String rateStr = Math.abs(rate) < 0.01 ? "Steady" : String.format(Locale.ROOT, "%+.2f\u00B0C/s", rate);
        mainTip.add(Component.literal(cBody + " / " + fBody + " \u2192 " + goalStr + " (" + rateStr + ")")
                .withStyle(ChatFormatting.GRAY));
        if (!scenarioKey.isEmpty()) {
            mainTip.add(Component.translatable("foliostemperature.scenario." + scenarioKey)
                    .withStyle(ChatFormatting.DARK_AQUA));
        }
        String hintKey = ClientCache.effectHintKey;
        if (hintKey != null && !hintKey.isEmpty()) {
            mainTip.add(Component.translatable(hintKey).withStyle(ChatFormatting.YELLOW));
        }
        int wetPct = (int) Math.round(Mth.clamp(ClientCache.wetness, 0.0, 1.0) * 100.0);
        if (wetPct >= 10 || ClientCache.inSwim || Math.abs(ClientCache.acclimation) >= 0.25) {
            StringBuilder statLine = new StringBuilder();
            if (ClientCache.inSwim && ClientCache.waterDepth > 0) statLine.append("Depth: ").append(ClientCache.waterDepth).append("m  ");
            else if (wetPct >= 10) statLine.append("Wet: ").append(wetPct).append("%  ");
            if (ClientCache.acclimation <= -0.25) {
                statLine.append("Cold-Hardy ").append((int) Math.round(-ClientCache.acclimation * 100.0)).append("%");
            } else if (ClientCache.acclimation >= 0.25) {
                statLine.append("Heat-Hardy ").append((int) Math.round(ClientCache.acclimation * 100.0)).append("%");
            }
            mainTip.add(Component.literal(statLine.toString().trim()).withStyle(ChatFormatting.AQUA));
        }
        if (ClientCache.comfortScore > 0 || ClientCache.stuffyLevel > 40) {
            StringBuilder roomLine = new StringBuilder();
            if (ClientCache.comfortScore > 0) roomLine.append("Home ").append(ClientCache.comfortScore).append("/11  ");
            if (ClientCache.stuffyLevel > 40) roomLine.append("Stuffy ").append(ClientCache.stuffyLevel).append("%");
            mainTip.add(Component.literal(roomLine.toString().trim()).withStyle(ChatFormatting.GOLD));
        }
        if (ClientCache.graceTicks > 0) {
            mainTip.add(Component.literal("Grace buffer: " + formatSec(ClientCache.graceTicks))
                    .withStyle(ChatFormatting.GREEN));
        }
        mainTip.add(Component.literal("Drag in chat to move (Right-click resets)").withStyle(ChatFormatting.DARK_GRAY));
        hoverBoxes.add(new HoverBox(avatarX, baseY, hudTotalW, BARS_H, mainTip));

        int chipY = topAnchored ? baseY + BARS_H + 4 : baseY - PILL_SIZE - 2;
        int chipRows = 0;
        if (mode == HudMode.FULL && TemperatureConfig.CLIENT.showBuffBadges.get()) {
            chipRows = renderStatusChips(gfx, mc, sw, avatarX, chipY, topAnchored,
                    anchor == HudAnchor.HOTBAR_RIGHT, rightAnchored, state, serverGoal, rate, alphaFactor, cf);
        }

        if (mode == HudMode.FULL) {
            int whisperY = topAnchored
                    ? baseY + BARS_H + 5 + chipRows * (PILL_SIZE + 2)
                    : (chipRows == 0 ? baseY - 12 : baseY - 14 - chipRows * (PILL_SIZE + 2));
            renderWhisper(gfx, mc.font, sw, avatarX, whisperY);
        }
    }

    private static int computeTopRightPotionPush(Minecraft mc) {
        if (mc.player == null) return 0;
        boolean anyGood = false;
        boolean anyBad = false;
        for (MobEffectInstance inst : mc.player.getActiveEffects()) {
            if (!inst.showIcon()) continue;
            if (inst.getEffect().value().isBeneficial()) anyGood = true;
            else anyBad = true;
        }
        if (anyGood && anyBad) return 53;
        if (anyGood || anyBad) return 27;
        return 0;
    }

    // ==================== 1. EXPRESSIVE 18x18 AVATAR (LOCKED BOX & FACE!) ====================

    private static void renderAvatar(GuiGraphics gfx, Minecraft mc, int ax, int ay,
                                     TemperatureState state, int stateRgb, double dangerPulse,
                                     boolean blinkOn, double alpha, boolean burningNow, int cf) {
        boolean expr = TemperatureConfig.CLIENT.enableAvatarExpressions.get();
        boolean adrenaline = (cf & CF_ADRENALINE) != 0;
        boolean soulCool = (cf & CF_SOUL_COOL) != 0;
        boolean sauna = (cf & CF_SAUNA) != 0;
        boolean hydro = (cf & CF_HYDRO_VENT) != 0;
        boolean aquifer = (cf & CF_AQUIFER) != 0;
        boolean diving = (cf & CF_DIVING_INSUL) != 0;
        boolean rested = (cf & CF_RESTED) != 0;
        boolean hotMeal = (cf & CF_HOT_MEAL_FRESH) != 0;
        boolean windChill = (cf & CF_WIND_CHILL) != 0;
        boolean sunArmor = (cf & CF_SUN_ARMOR) != 0;

        int shake = 0;
        if (expr) {
            if (activeClockSec < shockJoltUntilSec) {
                shake = ((((long) (activeClockSec / 0.045)) % 2) == 0) ? 1 : -1;
            } else if (!adrenaline && state.isActivelyShivering() && ((((long) (activeClockSec / 0.085)) % 2) == 0)) {
                shake = ((((long) (activeClockSec / 0.170)) % 2) == 0) ? 1 : -1;
            }
        }
        int x = ax + shake;
        int y = ay;

        // Primary rim accent (distinct clinical cues for <31.2C stillness & >=40.8C dry heatstroke!)
        int rimRgb;
        if (blinkOn) {
            rimRgb = TemperatureState.lerpRgb(stateRgb, 0xFFFFFF, 0.55);
        } else if (burningNow) {
            rimRgb = TemperatureState.lerpRgb(0x6E2010, 0xFF8C2A, 0.55 + 0.45 * Math.sin(activeClockSec / 0.095));
        } else if (ClientCache.shockTicks > 0) {
            int shockRgb = ClientCache.shockSign < 0 ? 0x62C8FF : 0xFF7B38;
            rimRgb = TemperatureState.lerpRgb(0x26303E, shockRgb, 0.5 + 0.5 * dangerPulse);
        } else if (displayTemp < 31.2) {
            double slowFrostPulse = 0.5 + 0.5 * Math.sin(activeClockSec / 0.72);
            rimRgb = TemperatureState.lerpRgb(0x4E88B8, 0xDDF7FF, 0.45 + 0.45 * slowFrostPulse);
        } else if (state.isAnhidrotic()) {
            rimRgb = TemperatureState.lerpRgb(0x68141C, 0xFF4238, 0.45 + 0.55 * dangerPulse);
        } else if (adrenaline) {
            rimRgb = TemperatureState.lerpRgb(0x4A3210, 0xFFC242, 0.55 + 0.45 * Math.sin(activeClockSec / 0.18));
        } else if (state.isDangerPulse()) {
            rimRgb = TemperatureState.lerpRgb(0x26303E, stateRgb, 0.55 + 0.35 * dangerPulse);
        } else if (soulCool && !ClientCache.inSwim) {
            rimRgb = TemperatureState.lerpRgb(0x1E3240, 0x5EE8FF, 0.55 + 0.35 * Math.sin(activeClockSec / 0.35));
        } else if (rested) {
            rimRgb = TemperatureState.lerpRgb(0x3A3224, 0xF5CE78, 0.35 + 0.35 * (0.5 + 0.5 * Math.sin(activeClockSec / 0.65)));
        } else if (!state.isComfortable()) {
            rimRgb = TemperatureState.lerpRgb(0x26303E, stateRgb, 0.35);
        } else if (ClientCache.comfortStreakActive) {
            rimRgb = TemperatureState.lerpRgb(0x26303E, 0x68D88A, 0.35);
        } else {
            rimRgb = 0x26303E;
        }

        int rimCol = argb(blinkOn ? 255 : (state.isComfortable() && ClientCache.shockTicks == 0 ? 165 : 215), alpha, rimRgb);
        gfx.fill(x + 1, y, x + AVATAR_BOX - 1, y + 1, rimCol);
        gfx.fill(x + 1, y + AVATAR_BOX - 1, x + AVATAR_BOX - 1, y + AVATAR_BOX, rimCol);
        gfx.fill(x, y + 1, x + 1, y + AVATAR_BOX - 1, rimCol);
        gfx.fill(x + AVATAR_BOX - 1, y + 1, x + AVATAR_BOX, y + AVATAR_BOX - 1, rimCol);

        // Diving brass porthole corner brackets
        if (expr && ClientCache.inSwim && diving) {
            int pCol = argb(235, alpha, 0xD2A868);
            gfx.fill(x, y, x + 2, y + 1, pCol); gfx.fill(x, y, x + 1, y + 2, pCol);
            gfx.fill(x + AVATAR_BOX - 2, y, x + AVATAR_BOX, y + 1, pCol); gfx.fill(x + AVATAR_BOX - 1, y, x + AVATAR_BOX, y + 2, pCol);
            gfx.fill(x, y + AVATAR_BOX - 1, x + 2, y + AVATAR_BOX, pCol); gfx.fill(x, y + AVATAR_BOX - 2, x + 1, y + AVATAR_BOX, pCol);
            gfx.fill(x + AVATAR_BOX - 2, y + AVATAR_BOX - 1, x + AVATAR_BOX, y + AVATAR_BOX, pCol); gfx.fill(x + AVATAR_BOX - 1, y + AVATAR_BOX - 2, x + AVATAR_BOX, y + AVATAR_BOX, pCol);
        }

        if (blinkOn) {
            int halo = argb(190, 1.0, stateRgb);
            gfx.fill(x + 1, y - 1, x + AVATAR_BOX - 1, y, halo);
            gfx.fill(x + 1, y + AVATAR_BOX, x + AVATAR_BOX - 1, y + AVATAR_BOX + 1, halo);
            gfx.fill(x - 1, y + 1, x, y + AVATAR_BOX - 1, halo);
            gfx.fill(x + AVATAR_BOX, y + 1, x + AVATAR_BOX + 1, y + AVATAR_BOX - 1, halo);
        }

        int fx = x + 1;
        int fy = y + 1;
        gfx.setColor(1.0f, 1.0f, 1.0f, (float) alpha);
        PlayerFaceRenderer.draw(gfx, mc.player.getSkin(), fx, fy, FACE_SIZE);
        gfx.setColor(1.0f, 1.0f, 1.0f, 1.0f);

        if (!expr) return;

        // Mood wash
        if (burningNow) {
            int heatWash = (int) (30 + 22 * Math.sin(activeClockSec / 0.090));
            gfx.fill(fx, fy, fx + FACE_SIZE, fy + FACE_SIZE, argb(heatWash, alpha, 0xFF5A18));
        } else if (state.isAnhidrotic()) {
            int dryRed = (int) (36 + 22 * dangerPulse);
            gfx.fill(fx, fy, fx + FACE_SIZE, fy + FACE_SIZE, argb(dryRed, alpha, 0xE62E2E));
        } else if (displayTemp < 31.2) {
            double p = 0.5 + 0.5 * Math.sin(activeClockSec / 0.72);
            gfx.fill(fx, fy, fx + FACE_SIZE, fy + FACE_SIZE, argb((int) (42 + 16 * p), alpha, 0xAEE4FF));
        } else if (ClientCache.inSwim) {
            double depthTint = Mth.clamp(ClientCache.waterDepth / 26.0, 0.0, 1.0);
            int wRgb = aquifer ? 0x243B5C : (hydro ? 0x2A787A : 0x2A80A8);
            gfx.fill(fx, fy, fx + FACE_SIZE, fy + FACE_SIZE, argb((int) (22 + 34 * depthTint), alpha, wRgb));
            if (diving) {
                // Subtle top-left porthole glass sheen (never covers center eyes!)
                gfx.fill(fx + 1, fy + 1, fx + 3, fy + 2, argb(105, alpha, 0xE8FCFF));
                gfx.fill(fx + 1, fy + 2, fx + 2, fy + 3, argb(80, alpha, 0xC8F4FF));
            }
        } else if (displayTemp < 35.0) {
            double coldFrac = Mth.clamp((35.0 - displayTemp) / 4.0, 0.0, 1.0);
            gfx.fill(fx, fy, fx + FACE_SIZE, fy + FACE_SIZE, argb((int) (14 + 26 * coldFrac), alpha, 0x4DA8FF));
        } else if (displayTemp >= 38.4) {
            double hotFrac = Mth.clamp((displayTemp - 38.4) / 2.4, 0.0, 1.0);
            gfx.fill(fx, fy, fx + FACE_SIZE, fy + FACE_SIZE, argb((int) (14 + 24 * hotFrac + 8 * dangerPulse), alpha, 0xFF4B2B));
        } else if (sauna || ClientCache.inHotSpring) {
            gfx.fill(fx, fy, fx + FACE_SIZE, fy + FACE_SIZE, argb(18, alpha, 0xFFC0A0));
        }

        double swElapsed = activeClockSec - secondWindSweepStartSec;
        if (swElapsed >= 0.0 && swElapsed < 0.65) {
            int sy = fy + FACE_SIZE - 1 - (int) ((swElapsed / 0.65) * FACE_SIZE);
            gfx.fill(fx, sy, fx + FACE_SIZE, sy + 1, argb((int) (180 * (1.0 - swElapsed / 0.65)), alpha, 0xA8FFDE));
        }

        if (ClientCache.armorStatus == 6 && !ClientCache.inSwim) {
            gfx.fill(fx, fy, fx + FACE_SIZE, fy + 2, argb(72, alpha, 0x101812));
        } else if (sunArmor) {
            int gStep = (int) (((long) (activeClockSec / 0.22)) % 12);
            if (gStep < 6) {
                gfx.fill(fx + 10 + (gStep / 2), fy + (gStep / 3), fx + 12 + (gStep / 2), fy + 1 + (gStep / 3), argb(165, alpha, 0xFFF2A8));
            }
        }

        if (soulCool && !ClientCache.inSwim) {
            gfx.fill(fx + 2, fy + FACE_SIZE - 1, fx + FACE_SIZE - 2, fy + FACE_SIZE, argb(115, alpha, 0x5EE8FF));
        } else if (hotMeal && displayTemp < 37.8 && !ClientCache.inSwim) {
            gfx.fill(fx + 3, fy + FACE_SIZE - 1, fx + FACE_SIZE - 3, fy + FACE_SIZE, argb(105, alpha, 0xFFB058));
        }

        // Frost corners (<36C, growing crisper when <31.2C stillness!)
        if (displayTemp < 36.0 && !ClientCache.inSwim) {
            double frost = Mth.clamp((36.0 - displayTemp) / 5.0, 0.0, 1.0);
            int frostCol = argb((int) (115 + 130 * frost), alpha, 0xE6F8FF);
            int frostDim = argb((int) (75 + 105 * frost), alpha, 0x8AD4FF);
            gfx.fill(fx, fy, fx + 1, fy + 1, frostCol);
            gfx.fill(fx + 15, fy, fx + 16, fy + 1, frostCol);
            gfx.fill(fx, fy + 15, fx + 1, fy + 16, frostCol);
            gfx.fill(fx + 15, fy + 15, fx + 16, fy + 16, frostCol);
            if (frost > 0.30) {
                gfx.fill(fx + 1, fy, fx + 2, fy + 1, frostDim);
                gfx.fill(fx, fy + 1, fx + 1, fy + 2, frostDim);
                gfx.fill(fx + 14, fy, fx + 15, fy + 1, frostDim);
                gfx.fill(fx + 15, fy + 1, fx + 16, fy + 2, frostDim);
            }
            if (displayTemp < 31.2) {
                gfx.fill(fx + 1, fy + 15, fx + 2, fy + 16, frostDim);
                gfx.fill(fx, fy + 14, fx + 1, fy + 15, frostDim);
                gfx.fill(fx + 14, fy + 15, fx + 15, fy + 16, frostDim);
                gfx.fill(fx + 15, fy + 14, fx + 16, fy + 15, frostDim);
            }
        }

        // Edge particle layers (max 2, face center protected!)
        int edgeLayers = 0;
        if (burningNow) {
            int f1 = (int) (((long) (activeClockSec / 0.120)) % 3);
            int f2 = (int) ((((long) (activeClockSec / 0.100)) + 1) % 3);
            drawMiniFlame(gfx, fx + 1, fy + 13 - f1, alpha);
            drawMiniFlame(gfx, fx + 12, fy + 13 - f2, alpha);
            edgeLayers = 2;
        } else if (ClientCache.inSwim) {
            int b1 = (int) (((long) (activeClockSec / 0.28)) % 8);
            int b2 = (int) ((((long) (activeClockSec / 0.34)) + 4) % 8);
            int bCol = hydro ? 0xFFE2A8 : 0xB8F0FF;
            gfx.fill(fx + 1, fy + 13 - b1, fx + 2, fy + 14 - b1, argb(200 - b1 * 18, alpha, bCol));
            gfx.fill(fx + 14, fy + 14 - b2, fx + 15, fy + 15 - b2, argb(200 - b2 * 18, alpha, bCol));
            edgeLayers = 2;
        }

        if (edgeLayers < 2 && ClientCache.stuffyLevel > 55) {
            int sm = (int) (((long) (activeClockSec / 0.38)) % 5);
            gfx.fill(fx + 2 + sm, fy, fx + 4 + sm, fy + 1, argb(150, alpha, 0xC8D2DC));
            gfx.fill(fx + 12 - sm, fy + 1, fx + 14 - sm, fy + 2, argb(120, alpha, 0xB0BCC8));
            edgeLayers++;
        }

        if (edgeLayers < 2 && (sauna || ClientCache.inHotSpring || (ClientCache.wetness > 0.25 && displayTemp >= 39.2))) {
            int st = (int) (((long) (activeClockSec / 0.280)) % 5);
            int sa = 185 - st * 32;
            if (sa > 30) {
                gfx.fill(fx + 4 + (st % 2), fy - Math.min(st, 2), fx + 6 + (st % 2), fy + 1 - Math.min(st, 2),
                        argb(sa, alpha, 0xEEF6FF));
                edgeLayers++;
            }
        }

        if (edgeLayers < 2 && windChill) {
            int ws = (int) (((long) (activeClockSec / 0.14)) % 6);
            gfx.fill(x - 1 + ws, y + 3, x + 2 + ws, y + 4, argb(155, alpha, 0xD8F2FF));
            gfx.fill(x + 12 - ws, y + 14, x + 15 - ws, y + 15, argb(135, alpha, 0xC4E8FF));
            edgeLayers++;
        }

        // Dry anhidrotic rising amber heat shimmer (signals sweating STOPPED!)
        if (edgeLayers < 2 && state.isAnhidrotic()) {
            int rise = (int) (((long) (activeClockSec / 0.210)) % 5);
            gfx.fill(fx + 3 + (rise % 2), fy + 1 - Math.min(rise, 2), fx + 5 + (rise % 2), fy + 2 - Math.min(rise, 2),
                    argb(225 - rise * 35, alpha, 0xFFC04D));
            gfx.fill(fx + 11 - (rise % 2), fy - Math.min(rise / 2, 2), fx + 13 - (rise % 2), fy + 1 - Math.min(rise / 2, 2),
                    argb(190 - rise * 30, alpha, 0xFF7038));
            edgeLayers++;
        } else if (edgeLayers < 2 && displayTemp >= (ClientCache.acclimation > 0.35 ? 38.75 : 39.15)) {
            int step = (int) (((long) (activeClockSec / (displayTemp >= 40.2 ? 0.210 : 0.310))) % 6);
            int dy = Math.min(step, 4);
            int dropAlpha = step >= 5 ? 90 : 235;
            gfx.fill(fx + 13, fy + 2 + dy, fx + 15, fy + 4 + dy, argb(dropAlpha, alpha, 0x52B8FF));
            gfx.fill(fx + 13, fy + 4 + dy, fx + 14, fy + 5 + dy, argb(dropAlpha, alpha, 0x3A98F0));
            edgeLayers++;
        }

        if (edgeLayers < 2 && ClientCache.inRain) {
            int rp = (int) (((long) (activeClockSec / 0.180)) % 4);
            gfx.fill(fx + 2 + rp * 4, fy, fx + 3 + rp * 4, fy + 2, argb(200, alpha, 0x76C4FF));
            edgeLayers++;
        } else if (edgeLayers < 2 && ClientCache.inSnow) {
            int sp = (int) (((long) (activeClockSec / 0.34)) % 5);
            int dx = windChill ? sp : 0;
            gfx.fill(fx + 2 + sp * 2 + dx, fy, fx + 3 + sp * 2 + dx, fy + 1, argb(225, alpha, 0xF4FAFF));
            gfx.fill(fx + 13 - sp * 2, fy + 1, fx + 14 - sp * 2, fy + 2, argb(190, alpha, 0xDCEEFF));
            edgeLayers++;
        }

        if (edgeLayers < 2 && displayTemp < 34.8 && state.isActivelyShivering() && !adrenaline) {
            int phase = (int) (((long) (activeClockSec / 0.360)) % 6);
            if (phase < 4) {
                gfx.fill(fx + 10 + phase, fy + 12 - (phase / 2), fx + 12 + phase, fy + 13 - (phase / 2),
                        argb(205 - phase * 45, alpha, 0xEDF8FF));
                edgeLayers++;
            }
        }

        if (edgeLayers < 2 && (rested || ClientCache.homeHearth) && !state.isDangerPulse()) {
            int pulse = (int) (135 + 85 * (0.5 + 0.5 * Math.sin(activeClockSec / 0.52)));
            gfx.fill(fx + 1, fy + 1, fx + 2, fy + 2, argb(pulse, alpha, 0xFFD478));
        }
    }

    private static void drawMiniFlame(GuiGraphics gfx, int x, int y, double alpha) {
        gfx.fill(x + 1, y, x + 2, y + 1, argb(235, alpha, 0xFF7020));
        gfx.fill(x, y + 1, x + 3, y + 3, argb(245, alpha, 0xFF9428));
        gfx.fill(x + 1, y + 2, x + 2, y + 3, argb(255, alpha, 0xFFE866));
    }

    // ==================== 2. TWIN 4x18 BARS (OUTWARD TARGET CARET + LAG TIP!) ====================

    private static void renderTwinBars(GuiGraphics gfx, int bx, int by, double serverGoal,
                                       TemperatureState state, double rate, double dangerPulse,
                                       boolean blinkOn, double alpha) {
        int coldX = bx;
        int hotX = bx + LINE_OUTER_W + LINE_GAP;

        double coldFrac = Mth.clamp((TemperatureState.NEUTRAL_C - displayTemp)
                / (TemperatureState.NEUTRAL_C - TemperatureState.MIN_DISPLAY_C), 0.0, 1.0);
        double hotFrac = Mth.clamp((displayTemp - TemperatureState.NEUTRAL_C)
                / (TemperatureState.MAX_DISPLAY_C - TemperatureState.NEUTRAL_C), 0.0, 1.0);

        boolean isBalanced = state == TemperatureState.BALANCED;
        boolean coldDanger = state.isDangerPulse() && displayTemp < TemperatureState.NEUTRAL_C;
        boolean hotDanger = state.isDangerPulse() && displayTemp > TemperatureState.NEUTRAL_C;
        boolean cozyPulse = ClientCache.restedTicks > 0 || ClientCache.comfortStreakActive;

        int coldBorder = argb((coldDanger && blinkOn) ? 255 : (coldDanger ? 215 : 155), alpha,
                coldDanger ? (blinkOn ? 0xFFFFFF : TemperatureState.lerpRgb(0x1B2B3C, 0x8EDBFF, 0.55 * dangerPulse)) : 0x1A2633);
        int hotBorder = argb((hotDanger && blinkOn) ? 255 : (hotDanger ? 215 : 155), alpha,
                hotDanger ? (blinkOn ? 0xFFFFFF : TemperatureState.lerpRgb(0x36201B, 0xFF5A42, 0.55 * dangerPulse)) : 0x2E1E1B);

        drawThinSlot(gfx, coldX, by, LINE_OUTER_W, BARS_H, coldBorder, argb(170, alpha, 0x101A26));
        drawThinSlot(gfx, hotX, by, LINE_OUTER_W, BARS_H, hotBorder, argb(170, alpha, 0x1E1311));

        // Faint rapid-shift ghost lag trail (shows visceral water plunges / campfire bursts!)
        if (Math.abs(rate) >= 0.10 || Math.abs(lagTemp - displayTemp) >= 0.35) {
            if (lagTemp < 36.85) {
                double lf = Mth.clamp((TemperatureState.NEUTRAL_C - lagTemp)
                        / (TemperatureState.NEUTRAL_C - TemperatureState.MIN_DISPLAY_C), 0.0, 1.0);
                int lagLit = Math.max(1, (int) Math.round(lf * BAR_INNER_H));
                int topY = by + BARS_H - 1 - lagLit;
                gfx.fill(coldX + 1, topY, coldX + 3, by + BARS_H - 1, argb(85, alpha, 0xB8F0FF));
            }
            if (lagTemp > 37.15) {
                double lf = Mth.clamp((lagTemp - TemperatureState.NEUTRAL_C)
                        / (TemperatureState.MAX_DISPLAY_C - TemperatureState.NEUTRAL_C), 0.0, 1.0);
                int lagLit = Math.max(1, (int) Math.round(lf * BAR_INNER_H));
                int topY = by + BARS_H - 1 - lagLit;
                gfx.fill(hotX + 1, topY, hotX + 3, by + BARS_H - 1, argb(85, alpha, 0xFFD0A0));
            }
        }

        if (displayTemp < 36.85) {
            int lit = Math.max(1, (int) Math.round(coldFrac * BAR_INNER_H));
            for (int r = 0; r < lit; r++) {
                double f = r / (double) Math.max(1, BAR_INNER_H - 1);
                int colRgb = sampleColdGradient(f);
                int py = by + BARS_H - 2 - r;
                if (r == lit - 1 || (coldDanger && blinkOn)) colRgb = TemperatureState.lerpRgb(colRgb, 0xFFFFFF, 0.45);
                gfx.fill(coldX + 1, py, coldX + 3, py + 1, argb(250, alpha, colRgb));
            }
        } else if (isBalanced) {
            int stubRgb = cozyPulse ? TemperatureState.lerpRgb(0x3AD46B, 0xC8FFE0, 0.35 + 0.35 * Math.sin(activeClockSec / 0.55)) : 0x3AD46B;
            gfx.fill(coldX + 1, by + BARS_H - 3, coldX + 3, by + BARS_H - 1, argb(225, alpha, stubRgb));
        }

        if (displayTemp > 37.15) {
            int lit = Math.max(1, (int) Math.round(hotFrac * BAR_INNER_H));
            for (int r = 0; r < lit; r++) {
                double f = r / (double) Math.max(1, BAR_INNER_H - 1);
                int colRgb = sampleHotGradient(f);
                int py = by + BARS_H - 2 - r;
                if (r == lit - 1 || (hotDanger && blinkOn)) colRgb = TemperatureState.lerpRgb(colRgb, 0xFFFFFF, 0.42);
                gfx.fill(hotX + 1, py, hotX + 3, py + 1, argb(250, alpha, colRgb));
            }
        } else if (isBalanced) {
            int stubRgb = cozyPulse ? TemperatureState.lerpRgb(0x3AD46B, 0xFFF0B0, 0.35 + 0.35 * Math.sin(activeClockSec / 0.55)) : 0x3AD46B;
            gfx.fill(hotX + 1, by + BARS_H - 3, hotX + 3, by + BARS_H - 1, argb(225, alpha, stubRgb));
        }

        // Crisp outward side-tick caret (never lost inside pale fills, never moves textX!)
        if (TemperatureConfig.CLIENT.showTargetPip.get() && Math.abs(serverGoal - displayTemp) >= 0.4) {
            if (serverGoal < 36.6) {
                double gf = Mth.clamp((TemperatureState.NEUTRAL_C - serverGoal)
                        / (TemperatureState.NEUTRAL_C - TemperatureState.MIN_DISPLAY_C), 0.0, 1.0);
                int gy = by + BARS_H - 2 - Math.round((float) (gf * (BAR_INNER_H - 1)));
                gfx.fill(coldX - 2, gy, coldX, gy + 1, argb(240, alpha, 0xA8ECFF));
            } else if (serverGoal > 37.4) {
                double gf = Mth.clamp((serverGoal - TemperatureState.NEUTRAL_C)
                        / (TemperatureState.MAX_DISPLAY_C - TemperatureState.NEUTRAL_C), 0.0, 1.0);
                int gy = by + BARS_H - 2 - Math.round((float) (gf * (BAR_INNER_H - 1)));
                gfx.fill(hotX + LINE_OUTER_W, gy, hotX + LINE_OUTER_W + 2, gy + 1, argb(240, alpha, 0xFFC278));
            }
        }
    }

    private static int sampleColdGradient(double f) {
        if (f < 0.4) return TemperatureState.lerpRgb(0x22C8A8, 0x2B92FF, f / 0.4);
        if (f < 0.8) return TemperatureState.lerpRgb(0x2B92FF, 0x7ED4FF, (f - 0.4) / 0.4);
        return TemperatureState.lerpRgb(0x7ED4FF, 0xEBFBFF, (f - 0.8) / 0.2);
    }

    private static int sampleHotGradient(double f) {
        if (f < 0.35) return TemperatureState.lerpRgb(0xC6DC38, 0xF5C22E, f / 0.35);
        if (f < 0.72) return TemperatureState.lerpRgb(0xF5C22E, 0xFF7A1F, (f - 0.35) / 0.37);
        return TemperatureState.lerpRgb(0xFF7A1F, 0xEB2828, (f - 0.72) / 0.28);
    }

    private static void drawThinSlot(GuiGraphics gfx, int x, int y, int w, int h, int borderCol, int bgCol) {
        gfx.fill(x + 1, y + 1, x + w - 1, y + h - 1, bgCol);
        gfx.fill(x + 1, y, x + w - 1, y + 1, borderCol);
        gfx.fill(x + 1, y + h - 1, x + w - 1, y + h, borderCol);
        gfx.fill(x, y + 1, x + 1, y + h - 1, borderCol);
        gfx.fill(x + w - 1, y + 1, x + w, y + h - 1, borderCol);
    }

    // ==================== 3. LOCKED READOUT (EXACT 1.0f FONT & 0.72f SUB-LABEL!) ====================

    private static void renderReadout(GuiGraphics gfx, Font font, int tx, int baseY, String tempText,
                                      TemperatureState state, int stateRgb, double rate, boolean blinkOn,
                                      boolean extremeBlink, double alpha, Component subLabelComp, int subLabelRgb) {
        int nextY = subLabelComp != null ? baseY + 1 : baseY + 5;

        if (TemperatureConfig.CLIENT.showCelsius.get()) {
            boolean isExtreme = state.isDangerPulse()
                    || state.ordinal() <= TemperatureState.FREEZING.ordinal()
                    || state.ordinal() >= TemperatureState.HEAT_EXHAUSTION.ordinal();
            int tempRgb = blinkOn
                    ? TemperatureState.lerpRgb(stateRgb, 0xFFFFFF, 0.75)
                    : (state.isComfortable()
                    ? 0xFFFFFF
                    : TemperatureState.lerpRgb(0xFFFFFF, stateRgb, isExtreme ? 0.50 : 0.28));
            drawSoftText(gfx, font, tempText, tx, nextY, tempRgb, alpha);

            int afterX = tx + font.width(tempText) + 3;
            if (TemperatureConfig.CLIENT.showTrendArrow.get() && Math.abs(rate) >= SIGNIFICANT_RATE) {
                boolean rising = rate > 0.0;
                boolean urgent = Math.abs(rate) >= URGENT_RATE;
                int arrowRgb = rising ? (urgent ? 0xFF7836 : 0xFFB062) : (urgent ? 0x5CC8FF : 0x82DAFF);
                drawArrow(gfx, afterX, nextY + 1, rising, urgent, arrowRgb, alpha);
                afterX += 7;
            }
            if (extremeBlink && blinkOn) {
                drawMask5(gfx, afterX + 1, nextY + 2, ICON5_WARN, argb(120, 1.0, 0x05080D));
                drawMask5(gfx, afterX, nextY + 1, ICON5_WARN, argb(255, 1.0, stateRgb));
            }
            nextY = baseY + 11;
        }

        if (subLabelComp == null) return;

        gfx.pose().pushPose();
        gfx.pose().translate(tx, nextY, 0.0f);
        gfx.pose().scale(DESC_SCALE, DESC_SCALE, 1.0f);
        drawSoftText(gfx, font, subLabelComp, 0, 0, subLabelRgb, alpha);
        gfx.pose().popPose();
    }

    private static void drawArrow(GuiGraphics gfx, int x, int y, boolean up, boolean urgent, int rgb, double alpha) {
        String[] mask = up
                ? (urgent ? ICON5_UP_DOUBLE : ICON5_UP_ARROW)
                : (urgent ? ICON5_DOWN_DOUBLE : ICON5_DOWN_ARROW);
        drawMask5(gfx, x + 1, y + 1, mask, argb(120, alpha, 0x05080D));
        drawMask5(gfx, x, y, mask, argb(245, alpha, rgb));
    }

    // ==================== 4. 11x11 CHIPS + UNIQUE 9x9 MULTI-COLOR PIXEL ART ====================

    private static String tr(String key) {
        return Component.translatable("foliostemperature.chip." + key).getString();
    }

    private static String trOr(String fullKey, String fallback) {
        return I18n.exists(fullKey) ? Component.translatable(fullKey).getString() : fallback;
    }

    private static String formatSec(int ticks) {
        int sec = Math.max(0, ticks / 20);
        return sec >= 60 ? (sec / 60) + "m" + String.format(Locale.ROOT, "%02d", sec % 60) + "s" : sec + "s";
    }

    private static int renderStatusChips(GuiGraphics gfx, Minecraft mc, int sw, int startX, int y,
                                         boolean topAnchored, boolean hotbarRight, boolean rightAnchored,
                                         TemperatureState state, double serverGoal, double rate, double alpha, int cf) {
        Font font = mc.font;
        List<StatusChip> chips = new ArrayList<>(12);
        boolean exact = TemperatureConfig.CLIENT.enableExactDrainMetrics.get();
        boolean activelyCooling = serverGoal <= 37.8 && rate < -0.02;
        boolean suppressColdDrain = ClientCache.warmingSuppressesDrain;
        int comfort = ClientCache.comfortType;
        boolean dangerous = ClientCache.burningNow || state.isAnhidrotic()
                || state == TemperatureState.CRITICAL_HYPOTHERMIA || state == TemperatureState.SEVERE_HYPOTHERMIA;
        boolean cozyHearth = (comfort == 3 || comfort == 4) && ClientCache.comfortTicks > 0 && !dangerous;
        double acclim = ClientCache.acclimation;
        double sweatStart = acclim > 0.35 ? 38.75 : 39.15;
        int wetPct = (int) Math.round(Mth.clamp(ClientCache.wetness, 0.0, 1.0) * 100.0);

        // P0: Lethal / Shock / Grace Buffer
        if (ClientCache.periodicDamageEnabled
                && (state == TemperatureState.CRITICAL_HYPOTHERMIA
                || (state == TemperatureState.CRITICAL_HYPERTHERMIA && !ClientCache.fireResActive))) {
            chips.add(new StatusChip("hurt", 0, true, P9_SKULL, 0xFF4C5E, 0xFFB0B8, tr("hurt"), -1,
                    trOr("foliostemperature.chip_tip.hurt.title", tr("hurt")),
                    trOr("foliostemperature.chip_tip.hurt.hint", "Seek immediate shelter, fire, or cooling water.")));
        }
        if (ClientCache.shockTicks > 0) {
            int col = ClientCache.shockSign < 0 ? 0x62C8FF : 0xFF8C42;
            chips.add(new StatusChip("shock", 0, true, P9_BOLT, col, 0xFFE8C8, tr("shock"),
                    Mth.clamp(ClientCache.shockTicks / 560.0, 0.0, 1.0),
                    trOr("foliostemperature.chip_tip.shock.title", tr("shock")),
                    trOr("foliostemperature.chip_tip.shock.hint", "Sudden climate shift (" + formatSec(ClientCache.shockTicks) + ").")));
        }

        // P1: Active Cause Badges
        boolean wetCauseShown = false;
        if ((cf & CF_WET_CHILL) != 0 && !ClientCache.inSwim) {
            wetCauseShown = true;
            String wt = TemperatureConfig.CLIENT.enableWetnessChip.get() ? (wetPct + "%") : tr("wet");
            chips.add(new StatusChip("wet_chill", 1, true, P9_WET_CHILL, 0x6ED4FF, 0xCCE8FF, wt, wetPct / 100.0,
                    "Wet Chill (" + wetPct + "%)",
                    trOr("foliostemperature.chip_tip.wet_chill.hint", "Dry off near fire, sun, or indoors.")));
        }
        if ((cf & CF_AQUIFER) != 0) {
            chips.add(new StatusChip("aquifer", 1, true, P9_AQUIFER, 0x72A8E8, 0xD2E8FF, tr("aquifer"), -1,
                    trOr("foliostemperature.chip_tip.aquifer.title", "Flooded Cave"),
                    trOr("foliostemperature.chip_tip.aquifer.hint", "Dark cold underground water. Surface or gear up.")));
        } else if ((cf & CF_DEEP_DIVE) != 0) {
            chips.add(new StatusChip("deep_dive", 1, true, P9_DEEP_WAVE, 0x58C4F0, 0xC8F0FF, tr("deep"), -1,
                    "Deep Ocean (" + ClientCache.waterDepth + "m)",
                    trOr("foliostemperature.chip_tip.deep_dive.hint", "Surface, wear diving gear, or find magma vents.")));
        }
        if ((cf & CF_SUN_ARMOR) != 0) {
            chips.add(new StatusChip("sun_armor", 1, true, P9_SUN_ARMOR, 0xFFA23E, 0xFFE2B8, tr("sun_gear"), -1,
                    trOr("foliostemperature.chip_tip.sun_armor.title", "Sun-Heated Armor"),
                    trOr("foliostemperature.chip_tip.sun_armor.hint", "Step into shade/water or remove metal armor.")));
        }
        if ((cf & CF_WIND_CHILL) != 0) {
            chips.add(new StatusChip("wind_chill", 1, true, P9_WIND, 0x9CD8FF, 0xD8F0FF, tr("wind"), -1,
                    trOr("foliostemperature.chip_tip.wind_chill.title", "Wind Chill"),
                    trOr("foliostemperature.chip_tip.wind_chill.hint", "Duck behind a windward wall or crouch.")));
        }
        if (ClientCache.stuffyLevel > 55) {
            boolean needVent = ClientCache.stuffyLevel > 72;
            chips.add(new StatusChip("stuffy", 1, true, P9_SMOKE, needVent ? 0xFFB86E : 0xC0CCD8, 0xFFE8D0,
                    needVent ? tr("vent") : tr("stuffy"), ClientCache.stuffyLevel / 100.0,
                    trOr(needVent ? "foliostemperature.chip_tip.stuffy_hi.title" : "foliostemperature.chip_tip.stuffy.title",
                            needVent ? "Stuffy Room!" : "Room Warming Up"),
                    trOr("foliostemperature.chip_tip.stuffy.hint", "Open a door, window, trapdoor, or copper grate.")));
        }

        // P2: Soft Escalation Friction & EXACT Hunger Drains (matching TemperatureEffects.java!)
        if (displayTemp < 32.8 || displayTemp >= 40.8) {
            chips.add(new StatusChip("low_heal", 2, true, P9_BROKEN_HEART, 0xF05868, 0xFFC2CA,
                    exact ? "-50%" : tr("low_heal"), -1,
                    trOr("foliostemperature.chip_tip.low_heal.title", "Reduced Regen (-50%)"),
                    trOr("foliostemperature.chip_tip.low_heal.hint", "Natural regeneration is halved.")));
        }
        if ((cf & CF_STIFF_FINGERS) != 0) {
            String m = ClientCache.escalationStage >= 3 ? "-20%" : "-10%";
            chips.add(new StatusChip("stiff", 2, true, P9_PICKAXE, 0x8ED0FF, 0xD8ECFF, m, -1,
                    "Stiff Fingers (" + m + " Mine)",
                    trOr("foliostemperature.chip_tip.stiff.hint", "Warm hands by a fire or fight through it.")));
        }
        if ((cf & CF_APPETITE_LOSS) != 0) {
            chips.add(new StatusChip("appetite", 2, true, P9_APPETITE, 0xF08C58, 0xFFE0C8, "-15%", -1,
                    trOr("foliostemperature.chip_tip.appetite.title", "Heat Appetite Loss"),
                    trOr("foliostemperature.chip_tip.appetite.hint", "Eat melons, berries, soups, or drink water.")));
        }
        if (state.isColdStress() && !suppressColdDrain && !cozyHearth) {
            double cdFactor = Mth.clamp(ClientCache.coldDrainFactor, 0.70, 1.0);
            double exhPerTick = ClientCache.escalationStage >= 3 ? 0.014
                    : (ClientCache.escalationStage == 2 ? 0.010 : (mc.player != null && mc.player.isSprinting() ? 0.008 : 0.004));
            int sec = (int) Math.round(4.0 / (exhPerTick * 20.0 * cdFactor));
            chips.add(new StatusChip("hunger_cold", 2, true, P9_DRUMSTICK, 0xD4824E, 0xF5D8B8,
                    exact ? ("-1/" + sec + "s") : tr("hunger"), -1,
                    trOr("foliostemperature.chip_tip.hunger_cold.title", "Cold Energy Drain"),
                    trOr("foliostemperature.chip_tip.hunger_cold.hint", "Warm up to stop extra hunger loss.")));
        } else if (displayTemp >= sweatStart && !activelyCooling && !state.isAnhidrotic()) {
            double exhPerTick = ClientCache.escalationStage >= 5 ? 0.008 : 0.005;
            int sec = (int) Math.round(4.0 / (exhPerTick * 20.0));
            chips.add(new StatusChip("hunger_hot", 2, true, P9_DRUMSTICK, 0xD4824E, 0xF5D8B8,
                    exact ? ("-1/" + sec + "s") : tr("hunger"), -1,
                    trOr("foliostemperature.chip_tip.hunger_hot.title", "Sweating Drain"),
                    trOr("foliostemperature.chip_tip.hunger_hot.hint", "Cool down in shade, water, or with drinks.")));
            if (ClientCache.thirstLoaded && !ClientCache.fireResActive) {
                chips.add(new StatusChip("thirst", 2, true, P9_DROP_HOLLOW, 0x5CC8FF, 0xCCF0FF, tr("thirst"), -1,
                        trOr("foliostemperature.chip_tip.thirst.title", "Heat Thirst"),
                        trOr("foliostemperature.chip_tip.thirst.hint", "Drink water or seek shade.")));
            }
        }
        if (state.ordinal() <= TemperatureState.HYPOTHERMIA.ordinal() && ClientCache.escalationStage >= 2 && !suppressColdDrain) {
            chips.add(new StatusChip("slow", 2, true, P9_BOOT, 0x7BC4FF, 0xD4ECFF, tr("slow"), -1,
                    trOr("foliostemperature.chip_tip.slow.title", "Slowed by Cold"),
                    trOr("foliostemperature.chip_tip.slow.hint", "Get warm by fire or indoors.")));
        } else if (ClientCache.escalationStage >= 5) {
            chips.add(new StatusChip("weak", 2, true, P9_SWORD, 0xFFA25A, 0xFFE2BE, tr("weak"), -1,
                    trOr("foliostemperature.chip_tip.weak.title", "Heat Weakness"),
                    trOr("foliostemperature.chip_tip.weak.hint", "Cool off immediately.")));
        }

        // P3: Hero Buffs, Grace Buffer & Environment Perks
        if (ClientCache.graceTicks > 0) {
            chips.add(new StatusChip("grace", 3, false, P9_GRACE, 0x7ED8A8, 0xD8FFE8,
                    formatSec(ClientCache.graceTicks), Mth.clamp(ClientCache.graceTicks / 400.0, 0.0, 1.0),
                    trOr("foliostemperature.chip_tip.grace.title", "Grace Buffer"),
                    trOr("foliostemperature.chip_tip.grace.hint", "Softens thermal shifts until expired or touching a hazard.")));
        }
        if ((cf & CF_ADRENALINE) != 0) {
            chips.add(new StatusChip("adrenaline", 3, false, P9_CHEVRONS, 0xFFC242, 0xFFF0B8, tr("rush"), -1,
                    trOr("foliostemperature.chip_tip.adrenaline.title", "Adrenaline Rush"),
                    trOr("foliostemperature.chip_tip.adrenaline.hint", "Combat suppresses stiff cold fingers temporarily.")));
        }
        if ((cf & CF_SECOND_WIND) != 0) {
            chips.add(new StatusChip("second_wind", 3, false, P9_WING, 0x7CE8C0, 0xDCFFF2, tr("second_wind"), -1,
                    trOr("foliostemperature.chip_tip.second_wind.title", "Second Wind (+8% Spd)"),
                    trOr("foliostemperature.chip_tip.second_wind.hint", "Brief recovery burst.")));
        }
        if ((cf & CF_HYDRO_VENT) != 0) {
            chips.add(new StatusChip("hydro", 3, false, P9_VENT, 0x7CE8DE, 0xFFE2BA, tr("vent_warm"), -1,
                    trOr("foliostemperature.chip_tip.hydro.title", "Hydrothermal Vent"),
                    trOr("foliostemperature.chip_tip.hydro.hint", "Magma bubble column warms deep water.")));
        }
        if ((cf & CF_SAUNA) != 0) {
            chips.add(new StatusChip("sauna", 3, false, P9_SAUNA, 0xF5D8B8, 0xFFF2DC, tr("sauna"), -1,
                    trOr("foliostemperature.chip_tip.sauna.title", "Steam Sauna"),
                    trOr("foliostemperature.chip_tip.sauna.hint", "Dries gear gently and clears thermal shock.")));
        } else if ((cf & CF_SPA) != 0 || ClientCache.inHotSpring) {
            chips.add(new StatusChip("spa", 3, false, P9_SPA, 0x7CE0E8, 0xFFECC8, tr("hot_spring"), -1,
                    trOr("foliostemperature.chip_tip.spa.title", "Hot Spring Spa"),
                    trOr("foliostemperature.chip_tip.spa.hint", "Cozy warm bath clears chill and shock.")));
        }
        if ((cf & CF_SOUL_COOL) != 0) {
            chips.add(new StatusChip("soul_ac", 3, false, P9_SOUL_FLAME, 0x5EE8FF, 0xD2F8FF, tr("soul_ac"), -1,
                    trOr("foliostemperature.chip_tip.soul_ac.title", "Soul Cooling"),
                    trOr("foliostemperature.chip_tip.soul_ac.hint", "Eerie blue flame cools hot air and water.")));
        }
        if ((cf & CF_RESIDUAL_WARM) != 0) {
            chips.add(new StatusChip("res_warm", 3, false, P9_EMBER, 0xFFB058, 0xFFE8C8, tr("res_warm"),
                    Mth.clamp(ClientCache.residualTicks / 400.0, 0.0, 1.0),
                    trOr("foliostemperature.chip_tip.res_warm.title", "Residual Warmth"),
                    "Lingering warmth (" + formatSec(ClientCache.residualTicks) + ")."));
        } else if ((cf & CF_RESIDUAL_COOL) != 0) {
            chips.add(new StatusChip("res_cool", 3, false, P9_ICE_SHARD, 0x7CE0FF, 0xDCF6FF, tr("res_cool"),
                    Mth.clamp(ClientCache.residualTicks / 300.0, 0.0, 1.0),
                    trOr("foliostemperature.chip_tip.res_cool.title", "Residual Coolth"),
                    "Lingering shade coolth (" + formatSec(ClientCache.residualTicks) + ")."));
        }
        if (ClientCache.huddleActive) {
            chips.add(new StatusChip("huddle", 3, false, P9_CAMPFIRE, 0xFFA85C, 0xFFE2BC, tr("huddle"), -1,
                    trOr("foliostemperature.chip_tip.huddle.title", "Campfire Huddle"),
                    trOr("foliostemperature.chip_tip.huddle.hint", "Faster recovery beside company.")));
        }
        if (ClientCache.freshAirTicks > 0 && ClientCache.stuffyLevel <= 55) {
            chips.add(new StatusChip("fresh_air", 3, false, P9_FRESH_LEAF, 0x86ECE2, 0xD4FFF9, tr("fresh_air"), -1,
                    trOr("foliostemperature.chip_tip.fresh_air.title", "Fresh Air"),
                    trOr("foliostemperature.chip_tip.fresh_air.hint", "Vented room bonus.")));
        }
        if (ClientCache.alcoholTicks > 0) {
            chips.add(new StatusChip("tipsy", 3, true, P9_MUG, 0xE89EFF, 0xF5DCFF, tr("tipsy"), -1,
                    trOr("foliostemperature.chip_tip.tipsy.title", "Tipsy"),
                    trOr("foliostemperature.chip_tip.tipsy.hint", "False warmth. Loses heat faster in cold.")));
        }
        if (ClientCache.fireResActive && displayTemp >= 37.6) {
            chips.add(new StatusChip("ward", 3, false, P9_FIRE_SHIELD, 0xFF9436, 0xFFD8A8, tr("ward"), -1,
                    trOr("foliostemperature.chip_tip.ward.title", "Fire Resistance"),
                    trOr("foliostemperature.chip_tip.ward.hint", "Caps heat stress safely.")));
        } else if (ClientCache.conduitActive) {
            chips.add(new StatusChip("calm", 3, false, P9_CONDUIT, 0x5CE0FF, 0xCCF8FF, tr("calm"), -1,
                    trOr("foliostemperature.chip_tip.calm.title", "Conduit Power"),
                    trOr("foliostemperature.chip_tip.calm.hint", "Stabilizes underwater temperature.")));
        }

        // P4: Home / Rested / Gear / Food
        if ((cf & CF_RESTED) != 0) {
            chips.add(new StatusChip("rested", 4, false, P9_CABIN, 0xFFD478, 0xFFF2C8,
                    tr("rested_home"), Mth.clamp(ClientCache.restedTicks / (double) Math.max(1, ClientCache.restedMaxTicks), 0.0, 1.0),
                    "Rested (" + formatSec(ClientCache.restedTicks) + ")",
                    trOr("foliostemperature.chip_tip.rested.hint", "-15% hunger exhaustion & +5% mining speed.")));
        } else if (!dangerous && !state.isColdStress() && ClientCache.stuffyLevel <= 72) {
            if (ClientCache.homeHearth) {
                chips.add(new StatusChip("home", 4, false, P9_CABIN, 0xFFC25E, 0xFFE8B8, tr("home"), -1,
                        "Home Hearth (" + ClientCache.comfortScore + "/11)",
                        trOr("foliostemperature.chip_tip.home.hint", "Gentle cozy regen & faster drying.")));
            } else if ((comfort == 1 || cozyHearth) && ClientCache.comfortTicks > 0) {
                chips.add(new StatusChip("regen", 4, false, P9_HEART, 0xFF8A5C, 0xFFD8B8,
                        exact ? "+1HP/4s" : tr("regen"),
                        Mth.clamp(ClientCache.comfortTicks / (double) Math.max(1, ClientCache.comfortMaxTicks), 0.0, 1.0),
                        trOr("foliostemperature.chip_tip.regen.title", "Hearth Warmth"),
                        trOr("foliostemperature.chip_tip.regen.hint", "Gentle healing while cozy.")));
            } else if (comfort == 2 && ClientCache.comfortTicks > 0) {
                chips.add(new StatusChip("fresh", 4, false, P9_SPARKLE, 0x52E8D0, 0xC8FFF6, tr("fresh"), -1,
                        trOr("foliostemperature.chip_tip.fresh.title", "Refreshed (+8% Spd)"),
                        trOr("foliostemperature.chip_tip.fresh.hint", "Recovered from heat stress.")));
            } else if (ClientCache.comfortStreakActive) {
                chips.add(new StatusChip("thriving", 4, false, P9_STAR, 0x7EE89E, 0xDCFFE4, tr("thriving"), -1,
                        trOr("foliostemperature.chip_tip.thriving.title", "Thriving"),
                        trOr("foliostemperature.chip_tip.thriving.hint", "Balanced streak reduces hunger drain.")));
            } else if (ClientCache.bedWarmthTicks > 0) {
                chips.add(new StatusChip("bed_warm", 4, false, P9_BED, 0xF0B0A8, 0xFFE2DC, tr("rested"), -1,
                        trOr("foliostemperature.chip_tip.bed_warm.title", "Bed Warmth"),
                        trOr("foliostemperature.chip_tip.bed_warm.hint", "Woke up warm and dry.")));
            }
        }

        int armorStatus = ClientCache.armorStatus;
        if (armorStatus == 8) chips.add(new StatusChip("diving", 4, false, P9_DIVE_HELM, 0xD2A868, 0xC8F4FF, tr("diving"), -1,
                trOr("foliostemperature.chip_tip.diving.title", "Diving Suit"),
                trOr("foliostemperature.chip_tip.diving.hint", "Insulates against deep ocean cold.")));
        else if (armorStatus == 1) chips.add(new StatusChip("insulated", 4, false, P9_TUNIC, 0xC99862, 0xF5E0C2, tr("insulated"), -1,
                trOr("foliostemperature.chip_tip.insulated.title", "Insulated Gear"),
                trOr("foliostemperature.chip_tip.insulated.hint", "Buffers cold wind & air (weaker wet).")));
        else if (armorStatus == 3) chips.add(new StatusChip("nether_ward", 4, false, P9_NETHER_SHIELD, 0xB88CE8, 0xE6D8FF, tr("nether_ward"), -1,
                trOr("foliostemperature.chip_tip.nether_ward.title", "Nether Ward"),
                trOr("foliostemperature.chip_tip.nether_ward.hint", "Resists Nether & lava heat.")));
        else if (armorStatus == 4) chips.add(new StatusChip("frost_gear", 4, false, P9_SNOWFLAKE, 0x7ED8FF, 0xD8F4FF, tr("frost_gear"), -1,
                trOr("foliostemperature.chip_tip.frost_gear.title", "Frost Gear"),
                trOr("foliostemperature.chip_tip.frost_gear.hint", "Stays cool in heat.")));
        else if (armorStatus == 5) chips.add(new StatusChip("heat_gear", 4, false, P9_SUN, 0xF0B85A, 0xFFECC8, tr("heat_gear"), -1,
                trOr("foliostemperature.chip_tip.heat_gear.title", "Heat Gear"),
                trOr("foliostemperature.chip_tip.heat_gear.hint", "Cools desert & badlands heat.")));
        else if (armorStatus == 6) chips.add(new StatusChip("sun_shade", 4, false, P9_HAT, 0x92E2A0, 0xDCFFE4, tr("sun_shade"), -1,
                trOr("foliostemperature.chip_tip.sun_shade.title", "Sun Shade"),
                trOr("foliostemperature.chip_tip.sun_shade.hint", "Blocks harsh overhead sunlight.")));
        else if (armorStatus == 7) chips.add(new StatusChip("soggy", 4, true, P9_SOGGY_BOX, 0x8CA2B8, 0xD4E2EE, tr("soggy"), -1,
                trOr("foliostemperature.chip_tip.soggy.title", "Soggy Cardboard!"),
                trOr("foliostemperature.chip_tip.soggy.hint", "Dry off! Wet cardboard chills you.")));

        if (Math.abs(acclim) >= 0.45) {
            boolean cold = acclim < 0;
            chips.add(new StatusChip("acclim", 4, false, cold ? P9_THERM_DOWN : P9_THERM_UP,
                    cold ? 0x8CE0FF : 0xFFC25C, cold ? 0xDAF4FF : 0xFFECC8,
                    tr(cold ? "cold_hardy" : "heat_hardy"), -1,
                    cold ? "Cold-Hardy" : "Heat-Hardy",
                    trOr("foliostemperature.chip_tip.acclim.hint", "Adapted to climate over time.")));
        }

        if (!wetCauseShown && TemperatureConfig.CLIENT.enableWetnessChip.get() && wetPct >= 15 && !ClientCache.inSwim) {
            chips.add(new StatusChip("wet_pct", 4, false, P9_DROP_FULL, 0x52B4FF, 0xCCE8FF, wetPct + "%", wetPct / 100.0,
                    "Wet (" + wetPct + "%)",
                    trOr("foliostemperature.chip_tip.wet_pct.hint", "Evaporating moisture cools you.")));
        }

        int foodKind = ClientCache.foodBuffKind;
        if ((cf & CF_HOT_MEAL_FRESH) != 0) {
            chips.add(new StatusChip("hot_meal", 4, false, P9_HOT_BOWL, 0xFFB85E, 0xFFF0C8, tr("hot_meal"),
                    Mth.clamp(ClientCache.mealTicks / 3600.0, 0.0, 1.0),
                    "Fresh Hot Meal (" + formatSec(ClientCache.mealTicks) + ")",
                    trOr("foliostemperature.chip_tip.hot_meal.hint", "+0.9C cold cushion (never overheats).")));
        } else if (foodKind > 0 && ClientCache.foodBuffTicks > 0) {
            String fKey = switch (foodKind) {
                case 1 -> "hot";
                case 2, 5 -> "cool";
                case 4 -> "spicy";
                default -> "meal";
            };
            String[] fIcon = foodKind == 4 ? P9_SPICY : (foodKind == 2 || foodKind == 5 ? P9_COOL_GLASS : P9_HOT_BOWL);
            int fCol = (foodKind == 2 || foodKind == 5) ? 0x5CE0FF : (foodKind == 4 ? 0xF06842 : 0xF0B85A);
            chips.add(new StatusChip("food_" + fKey, 4, false, fIcon, fCol, 0xF5E6CC, tr(fKey),
                    Mth.clamp(ClientCache.foodBuffTicks / (double) Math.max(1, ClientCache.foodBuffMaxTicks), 0.0, 1.0),
                    tr(fKey) + " (" + formatSec(ClientCache.foodBuffTicks) + ")",
                    trOr("foliostemperature.chip_tip.food.hint", "Active food or drink thermal effect.")));
        } else if (ClientCache.mealTicks > 0) {
            chips.add(new StatusChip("meal", 4, false, P9_PLAIN_BOWL, 0xE8C48C, 0xF5E6CC, tr("meal"),
                    Mth.clamp(ClientCache.mealTicks / 520.0, 0.0, 1.0),
                    trOr("foliostemperature.chip_tip.meal.title", "Hearty Meal"),
                    trOr("foliostemperature.chip_tip.meal.hint", "Mild cold comfort.")));
        }

        if (chips.isEmpty()) {
            activeChipIds.clear();
            chipAppearTimes.clear();
            return 0;
        }

        chips.sort(Comparator.comparingInt(StatusChip::priority));

        Set<String> nowIds = new HashSet<>();
        for (StatusChip c : chips) {
            nowIds.add(c.id());
            if (!activeChipIds.contains(c.id())) chipAppearTimes.put(c.id(), activeClockSec);
        }
        chipAppearTimes.keySet().retainAll(nowIds);
        activeChipIds.clear();
        activeChipIds.addAll(nowIds);

        HudChipStyle style = TemperatureConfig.CLIENT.hudChipStyle.get();
        int maxText = switch (style) {
            case ICONS_ONLY -> 0;
            case FULL_TEXT -> chips.size();
            case COMPACT -> 3;
            default -> 2;
        };
        int maxIconOverflow = (style == HudChipStyle.COMPACT) ? 0 : (style == HudChipStyle.ICONS_ONLY ? 9 : 6);
        int shownTotal = Math.min(chips.size(), maxText + maxIconOverflow);

        // HARD GUARD: HOTBAR_RIGHT chips never shift left over Hunger / Air / Health!
        int minAllowedX = hotbarRight ? Math.max(2, startX) : 2;
        int maxAllowedX = sw - 4;
        int availW = Math.max(PILL_SIZE + 14, maxAllowedX - minAllowedX);

        int x = startX;
        if (!hotbarRight && rightAnchored) {
            int singleRowW = 0;
            for (int i = 0; i < shownTotal; i++) {
                boolean withText = i < maxText;
                singleRowW += withText ? (PILL_SIZE + 2 + Math.round(font.width(chips.get(i).text()) * CHIP_SCALE)) : PILL_SIZE;
                if (i < shownTotal - 1) singleRowW += 3;
            }
            if (startX + singleRowW > maxAllowedX && style != HudChipStyle.FULL_TEXT) {
                x = Math.max(2, maxAllowedX - singleRowW);
            }
        }
        x = Math.max(minAllowedX, x);
        int rowStartX = x;
        int curY = y;
        int rowsUsed = 1;
        int drawn = 0;

        for (int i = 0; i < shownTotal; i++) {
            StatusChip chip = chips.get(i);
            boolean withText = i < maxText;
            int chipW = withText ? (PILL_SIZE + 2 + Math.round(font.width(chip.text()) * CHIP_SCALE)) : PILL_SIZE;

            if (i > 0 && x + chipW > maxAllowedX) {
                if (rowsUsed >= 2 || (style != HudChipStyle.FULL_TEXT && chipW > availW)) {
                    break; // stop cleanly and display exact +N overflow!
                }
                x = rowStartX;
                curY += topAnchored ? (PILL_SIZE + 2) : -(PILL_SIZE + 2);
                rowsUsed++;
            }

            // Reserve space on final row if more chips remain so +N never clips
            boolean hasMoreAfter = (i < chips.size() - 1);
            int reserveN = (rowsUsed >= 2 && hasMoreAfter) ? 14 : 0;
            if (i > 0 && x + chipW + reserveN > maxAllowedX && rowsUsed >= 2) {
                break;
            }

            double age = activeClockSec - chipAppearTimes.getOrDefault(chip.id(), -10.0);
            boolean popping = age >= 0.0 && age < 1.5;
            int drawY = curY - (age >= 0.0 && age < 0.25 ? 1 : 0);

            int borderRgb = popping
                    ? TemperatureState.lerpRgb(chip.iconRgb(), 0xFFFFFF, 0.45)
                    : (chip.negative() ? TemperatureState.lerpRgb(0x3A2024, chip.iconRgb(), 0.45)
                    : TemperatureState.lerpRgb(0x28342E, chip.iconRgb(), 0.35));
            int bgCol = argb(popping ? 185 : 140, alpha, 0x0D131C);
            int brdCol = argb(popping ? 245 : 190, alpha, borderRgb);

            if (chip.negative()) {
                gfx.fill(x, drawY, x + PILL_SIZE, drawY + PILL_SIZE, brdCol);
                gfx.fill(x + 1, drawY + 1, x + PILL_SIZE - 1, drawY + PILL_SIZE - 1, bgCol);
            } else {
                gfx.fill(x + 1, drawY, x + PILL_SIZE - 1, drawY + PILL_SIZE, brdCol);
                gfx.fill(x, drawY + 1, x + PILL_SIZE, drawY + PILL_SIZE - 1, brdCol);
                gfx.fill(x + 1, drawY + 1, x + PILL_SIZE - 1, drawY + PILL_SIZE - 1, bgCol);
            }

            // Crisp 9x9 multi-color pixel art icon centered inside 11x11 pill!
            drawPalette9(gfx, x + 1, drawY + 1, chip.icon(), chip.iconRgb(), alpha);

            if (chip.progress() >= 0.0) {
                int barW = Math.max(1, (int) Math.round(Mth.clamp(chip.progress(), 0.0, 1.0) * (PILL_SIZE - 2)));
                gfx.fill(x + 1, drawY + PILL_SIZE - 1, x + 1 + barW, drawY + PILL_SIZE, argb(230, alpha, chip.iconRgb()));
            }

            if (withText) {
                gfx.pose().pushPose();
                gfx.pose().translate(x + PILL_SIZE + 2.0f, drawY + 3.0f, 0.0f);
                gfx.pose().scale(CHIP_SCALE, CHIP_SCALE, 1.0f);
                drawSoftText(gfx, font, chip.text(), 0, 0, chip.accentRgb(), alpha);
                gfx.pose().popPose();
            }

            hoverBoxes.add(new HoverBox(x, drawY, chipW, PILL_SIZE, List.of(
                    Component.literal(chip.tooltipTitle()).withColor(chip.iconRgb()),
                    Component.literal(chip.tooltipHint()).withStyle(ChatFormatting.GRAY)
            )));

            x += chipW + 3;
            drawn++;
        }

        int overflow = chips.size() - drawn;
        if (overflow > 0) {
            String overflowText = "+" + overflow;
            gfx.pose().pushPose();
            gfx.pose().translate(Math.min(x, maxAllowedX - 12), curY + 3.0f, 0.0f);
            gfx.pose().scale(CHIP_SCALE, CHIP_SCALE, 1.0f);
            drawSoftText(gfx, font, overflowText, 0, 0, 0xB8C8D8, alpha);
            gfx.pose().popPose();
        }
        return rowsUsed;
    }

    // ==================== 5. WHISPERS (TRANSLUCENT PILL + 1px DANGER BAR!) ====================

    private static void renderWhisper(GuiGraphics gfx, Font font, int sw, int x, int y) {
        WhisperMode mode = TemperatureConfig.CLIENT.whisperMode.get();
        if (mode == WhisperMode.OFF) return;
        if (mode == WhisperMode.IMPORTANT_ONLY && !activeWhisperPriority) return;
        if (activeWhisperEasterEgg && !TemperatureConfig.CLIENT.enableEasterEggs.get()) return;
        if (activeWhisperKey.isEmpty()) return;

        double elapsed = activeClockSec - activeWhisperStartSec;
        double dur = activeWhisperDurSec;
        if (elapsed >= dur || elapsed < 0.0) return;
        double fade = Math.min(Mth.clamp(elapsed / 0.2, 0.0, 1.0), Mth.clamp(dur - elapsed, 0.0, 1.0));
        if (fade <= 0.02) return;

        Component text = Component.translatable(activeWhisperKey);
        int scaledW = Math.round(font.width(text) * WHISPER_SCALE);
        int pillPadL = activeWhisperPriority ? 4 : 3;
        int pillW = scaledW + pillPadL + 3;
        int pillH = 9;
        int wx = (x + pillW <= sw - 4) ? x : Math.max(2, sw - 4 - pillW);
        int wy = Math.max(2, y);

        int bgAlpha = activeWhisperPriority ? 175 : 108;
        int brdRgb = activeWhisperPriority ? TemperatureState.lerpRgb(0x2A1A1E, activeWhisperColorRgb, 0.55) : 0x26303E;
        gfx.fill(wx + 1, wy, wx + pillW - 1, wy + pillH, argb(bgAlpha, fade, 0x0D131C));
        gfx.fill(wx, wy + 1, wx + pillW, wy + pillH - 1, argb(bgAlpha, fade, 0x0D131C));
        gfx.fill(wx + 1, wy, wx + pillW - 1, wy + 1, argb(150, fade, brdRgb));
        gfx.fill(wx + 1, wy + pillH - 1, wx + pillW - 1, wy + pillH, argb(150, fade, brdRgb));
        if (activeWhisperPriority) {
            gfx.fill(wx + 1, wy + 1, wx + 2, wy + pillH - 1, argb(245, fade, activeWhisperColorRgb));
        }

        gfx.pose().pushPose();
        gfx.pose().translate(wx + pillPadL, wy + 2.0f, 0.0f);
        gfx.pose().scale(WHISPER_SCALE, WHISPER_SCALE, 1.0f);
        drawSoftText(gfx, font, text, 0, 0, activeWhisperColorRgb, fade);
        gfx.pose().popPose();
    }

    // ==================== DRAWING HELPERS ====================

    private static void drawSoftText(GuiGraphics gfx, Font font, String text, int x, int y, int rgb, double alpha) {
        gfx.drawString(font, text, x + 1, y + 1, argb(120, alpha, 0x05080D), false);
        gfx.drawString(font, text, x, y, argb(255, alpha, rgb), false);
    }

    private static void drawSoftText(GuiGraphics gfx, Font font, Component text, int x, int y, int rgb, double alpha) {
        gfx.drawString(font, text, x + 1, y + 1, argb(120, alpha, 0x05080D), false);
        gfx.drawString(font, text, x, y, argb(255, alpha, rgb), false);
    }

    private static void drawMask5(GuiGraphics gfx, int x, int y, String[] shape, int argbCol) {
        for (int row = 0; row < 5; row++) {
            String line = shape[row];
            for (int col = 0; col < 5; col++) {
                if (line.charAt(col) == '#') gfx.fill(x + col, y + row, x + col + 1, y + row + 1, argbCol);
            }
        }
    }

    /** Multi-color 9x9 pixel-art renderer (zero PNGs, crisp highlights/shadows/dual-materials!). */
    private static void drawPalette9(GuiGraphics gfx, int x, int y, String[] art, int fallbackRgb, double alpha) {
        for (int row = 0; row < 9; row++) {
            String line = art[row];
            for (int col = 0; col < 9; col++) {
                char c = line.charAt(col);
                if (c == '.') continue;
                int rgb = switch (c) {
                    case 'W' -> 0xF4FAFF; // pure highlight / glint / steam
                    case 'B' -> 0x4FC4FF; // bright water / aqua
                    case 'D' -> 0x1E6EB8; // deep blue / water shadow
                    case 'C' -> 0xB8F0FF; // pale frost / ice glass
                    case 'O' -> 0xFF9428; // warm orange
                    case 'Y' -> 0xFFE266; // bright yellow / brass / gold
                    case 'R' -> 0xFF4C5E; // danger crimson / chili red
                    case 'K' -> 0x2E2A32; // dark outline / bronze / eye hole
                    case 'G' -> 0xCBD5DF; // light silver / stone / rim
                    case 'S' -> 0x708090; // shaded stone / iron
                    case 'L' -> 0xC28448; // leather / wood / cardboard
                    case 'E' -> 0x7B4B24; // dark wood / leather shadow
                    case 'M' -> 0x6CE89E; // fresh mint / leaf green
                    case 'P' -> 0xC692F2; // amethyst / nether ward
                    case 'N' -> 0x4B3A5C; // obsidian / netherite body
                    case 'U' -> 0x3A2424; // deep roasted red shadow
                    case 'T' -> 0x389A9A; // prismarine teal
                    default -> fallbackRgb;
                };
                gfx.fill(x + col, y + row, x + col + 1, y + row + 1, argb(255, alpha, rgb));
            }
        }
    }

    private static int argb(int alpha255, double factor, int rgb) {
        int a = (int) Math.round(Mth.clamp(alpha255 * factor, 0.0, 255.0));
        return (a << 24) | (rgb & 0xFFFFFF);
    }

    // 5x5 readout arrows & warning (unchanged!)
    private static final String[] ICON5_WARN        = {"..#..", "..#..", "..#..", ".....", "..#.."};
    private static final String[] ICON5_UP_ARROW    = {"..#..", ".###.", "#.#.#", "..#..", "..#.."};
    private static final String[] ICON5_DOWN_ARROW  = {"..#..", "..#..", "#.#.#", ".###.", "..#.."};
    private static final String[] ICON5_UP_DOUBLE   = {"..#..", ".#.#.", "#.#.#", ".#.#.", "#...#"};
    private static final String[] ICON5_DOWN_DOUBLE = {"#...#", ".#.#.", "#.#.#", ".#.#.", "..#.."};

    // ==================== UNIQUE 9x9 MULTI-COLOR PIXEL ART (ALL STRICTLY 9x9!) ====================

    private static final String[] P9_SKULL = {
            "..WWWWW..",
            ".WWWWWWW.",
            ".WWWWWGG.",
            ".WKWWKWG.",
            ".WWWWGGG.",
            "..WWKGG..",
            "..GGGGG..",
            "...G.G...",
            "........."
    };
    private static final String[] P9_BOLT = {
            "....YYY..",
            "...YWY...",
            "..YWWY...",
            ".YYYYYY..",
            "...YOY...",
            "..YOO....",
            ".OO......",
            "O........",
            "........."
    };
    private static final String[] P9_WET_CHILL = {
            "......W..",
            "..B..WCW.",
            ".BBB..W..",
            ".BWBB....",
            "BWBBBB...",
            "BBBBDD...",
            ".BBDD....",
            "..DD.....",
            "........."
    };
    private static final String[] P9_AQUIFER = {
            "SSSSSSSSS",
            "SSGSSSSGS",
            "S...SSS..",
            ".........",
            "..BB..BB.",
            ".BCBBCBCB",
            "BBBBBBBBB",
            "DDDDDDDDD",
            "DDDDDDDDD"
    };
    private static final String[] P9_DEEP_WAVE = {
            ".........",
            "..BC..BB.",
            ".BWBBBWBB",
            "BB.BBBB.B",
            "...B.....",
            ".BCBB.BCB",
            "BWWB.BWWB",
            "DDDDDDDDD",
            "DDDDDDDDD"
    };
    private static final String[] P9_SUN_ARMOR = {
            "GG...GG.Y",
            "GGGSGGG..",
            "GGWGGWGG.",
            ".GGGGGG..",
            ".GWGGSG..",
            ".GGSSSG..",
            ".GSSSSG..",
            "..SSSS...",
            "........."
    };
    private static final String[] P9_WIND = {
            ".....WW..",
            ".WWWWC.W.",
            "......WW.",
            ".........",
            "..CWWWWW.",
            "CWWC.....",
            "......CW.",
            ".....C.W.",
            "........."
    };
    private static final String[] P9_SMOKE = {
            "..GG.....",
            ".GWWG.GG.",
            "GGWWGGWWG",
            ".SSGGGGGG",
            "..SSGGSS.",
            ".GGGGGG..",
            "SSSSSS...",
            ".........",
            "........."
    };
    private static final String[] P9_BROKEN_HEART = {
            ".RR...RR.",
            "RWRR.RRRR",
            "RRRKRURRR",
            "RRRKRRUUR",
            ".RRKRRUR.",
            "..RRKRU..",
            "...RKU...",
            "....U....",
            "........."
    };
    private static final String[] P9_PICKAXE = {
            "..CCCCCW.",
            ".CCWBBBC.",
            "...BBBLB.",
            "....BL...",
            "...L.L...",
            "..L......",
            ".E.......",
            "E........",
            "........."
    };
    private static final String[] P9_APPETITE = {
            "R..LLL...",
            ".RLLLLL..",
            "..RLLLE..",
            "..GRRGE..",
            "..GGGR...",
            "...G..R..",
            "..W....R.",
            ".........",
            "........."
    };
    private static final String[] P9_DRUMSTICK = {
            "...LLLL..",
            "..LLWWLL.",
            "..LLLLLE.",
            "..LLLLEE.",
            "..LEEEE..",
            "...GG....",
            "..GG.....",
            ".WW......",
            "........."
    };
    private static final String[] P9_DROP_FULL = {
            "....B....",
            "...BBB...",
            "...BBB...",
            "..BWWBB..",
            "..BWBBB..",
            ".BWBBBBB.",
            ".BBBBBDD.",
            "..BBDDD..",
            "...DDD..."
    };
    private static final String[] P9_DROP_HOLLOW = {
            "....B....",
            "...B.B...",
            "...B.B...",
            "..BW..B..",
            "..B...B..",
            ".B.....B.",
            ".B.....D.",
            "..D...D..",
            "...DDD..."
    };
    private static final String[] P9_BOOT = {
            ".CCC.....",
            ".BBB.....",
            ".BBD.....",
            ".BBDD....",
            ".BBDDDD..",
            ".BDDDDDD.",
            ".DDDDDDD.",
            ".SSSSSSS.",
            "........."
    };
    private static final String[] P9_SWORD = {
            "......GWW",
            ".....GWWG",
            "....GSWG.",
            "...GSWG..",
            ".YGSWG...",
            "..YYS....",
            ".E.Y.....",
            "E........",
            "........."
    };
    private static final String[] P9_GRACE = {
            "..CCCCC..",
            ".CMMMWMC.",
            ".CMMWMMC.",
            ".CMWMMMC.",
            "..CMMMC..",
            "..CMMMC..",
            "...CMC...",
            "....C....",
            "........."
    };
    private static final String[] P9_CHEVRONS = {
            "....Y....",
            "...YWY...",
            "..YO.OY..",
            ".O.....O.",
            "....Y....",
            "...YWY...",
            "..YO.OY..",
            ".O.....O.",
            "........."
    };
    private static final String[] P9_WING = {
            ".....MWW.",
            "...MMMMW.",
            "..MWMMMW.",
            ".MMMMMM..",
            ".MTMMM...",
            "..TMM....",
            ".T.T.....",
            "T........",
            "........."
    };
    private static final String[] P9_VENT = {
            "...W..W..",
            "....WW...",
            "..Y.OO...",
            "...OOOO..",
            "..SSOOSS.",
            ".SSSOSSSS",
            "SSSSSSSSS",
            ".........",
            "........."
    };
    private static final String[] P9_SAUNA = {
            ".W..W..W.",
            "..W..W..W",
            ".W..W..W.",
            ".........",
            "LLLLLLLLL",
            "LEELLLLE.",
            "EEEEEEEE.",
            ".........",
            "........."
    };
    private static final String[] P9_SPA = {
            "..W...W..",
            "...W.W...",
            "..W...W..",
            ".SSSSSSS.",
            "SSBCBCBSS",
            "SBBWWBBBS",
            "SSDDDDDSS",
            ".SSSSSSS.",
            "........."
    };
    private static final String[] P9_SOUL_FLAME = {
            "....C....",
            "...CCC...",
            "..CBBBC..",
            "..BWWBB..",
            ".BBWWWBB.",
            ".BBWWWBB.",
            "..BBBBB..",
            "...DDD...",
            "........."
    };
    private static final String[] P9_EMBER = {
            "...O.O...",
            "..OYOO...",
            ".OOYYOO..",
            ".ROYYOR..",
            ".RROORR..",
            "..RRRR...",
            "..UUUU...",
            ".........",
            "........."
    };
    private static final String[] P9_ICE_SHARD = {
            "....W....",
            "...WCC...",
            "..WWCCB..",
            "..WCCBB..",
            ".WWCBDBD.",
            "..WBBDD..",
            "...BDD...",
            "....D....",
            "........."
    };
    private static final String[] P9_CAMPFIRE = {
            "....O....",
            "...OYO...",
            "..OYYYO..",
            "..OYYYO..",
            "...OOO...",
            ".L.....L.",
            "..LEELL..",
            ".E.....E.",
            "........."
    };
    private static final String[] P9_FRESH_LEAF = {
            ".....MMW.",
            "....MMMM.",
            "...MWMM..",
            "..MMTM...",
            ".MTTT....",
            "....WW...",
            ".CWWWC.W.",
            "......WW.",
            "........."
    };
    private static final String[] P9_MUG = {
            ".WWWWWW..",
            ".WGGGGGG.",
            ".GPPLP.G.",
            ".GPPLP.G.",
            ".GPPLP.G.",
            ".GPPPPGG.",
            ".GNNNN...",
            ".GGGGGG..",
            "........."
    };
    private static final String[] P9_FIRE_SHIELD = {
            ".YYYYYYY.",
            "YYOOYOOYY",
            "YOOOYOOOY",
            "YOOYWOYOY",
            "YOOWWWOOY",
            ".YOOOOOY.",
            "..YOOOY..",
            "...YOY...",
            "....Y...."
    };
    private static final String[] P9_CONDUIT = {
            ".TTTTTTT.",
            "T.TTTTT.T",
            "TT.CCC.TT",
            "TTCWWCCTT",
            "TTCBKBCTT",
            "TTCCCCC.T",
            "TT.TTT.TT",
            "T.TTTTT.T",
            ".TTTTTTT."
    };
    private static final String[] P9_CABIN = {
            "....E....",
            "...ELE...",
            "..ELLLE..",
            ".ELLLLLE.",
            "ELYYYYYLE",
            ".LLYYYL..",
            ".LLYYYL..",
            ".LLEELL..",
            "........."
    };
    private static final String[] P9_HEART = {
            ".........",
            ".RR...RR.",
            "RWRR.RRRR",
            "RRRRRRRRR",
            "RRRRRRRRU",
            ".RRRRRRU.",
            "..RRRRU..",
            "...RRT...",
            "........."
    };
    private static final String[] P9_SPARKLE = {
            "....W....",
            "....M....",
            "...MMM...",
            "..MWMMM..",
            "WMMMMMMMW",
            "..MWMMM..",
            "...MMM...",
            "....M....",
            "....W...."
    };
    private static final String[] P9_STAR = {
            "....Y....",
            "...YWY...",
            "...YYY...",
            "YYYYYYYYY",
            ".YOWWWOY.",
            "..YOOOY..",
            ".YY...YY.",
            "Y.......Y",
            "........."
    };
    private static final String[] P9_BED = {
            "E........",
            "E........",
            "EWW.RRRRR",
            "EWWRRRRRR",
            "ELLLLLLLL",
            "EL......E",
            "E.......E",
            ".........",
            "........."
    };
    private static final String[] P9_DIVE_HELM = {
            "...YYY...",
            "..YYYYY..",
            ".YWCWWYY.",
            ".YCCCCCY.",
            ".YCCCCCY.",
            "..EEEEE..",
            "..YYYYY..",
            ".........",
            "........."
    };
    private static final String[] P9_TUNIC = {
            "LL.WW..LL",
            "LLLLLLLLL",
            "LLWLLLLLL",
            ".LLLLLLL.",
            ".LLLELLL.",
            ".LLLEELL.",
            ".LEEEEEE.",
            "..EEEEE..",
            "........."
    };
    private static final String[] P9_NETHER_SHIELD = {
            ".PPPPPPP.",
            "PPNNNNNPP",
            "PNNPNNNPP",
            "PNPPWNNNP",
            "PNNNNNNNP",
            ".PNNNNNP.",
            "..PNNNP..",
            "...PNP...",
            "....P...."
    };
    private static final String[] P9_SNOWFLAKE = {
            "..W.C.W..",
            ".C..C..C.",
            "..C.W.C..",
            "...CWC...",
            "CCWWWWWCC",
            "...CWC...",
            "..C.W.C..",
            ".C..C..C.",
            "..W.C.W.."
    };
    private static final String[] P9_SUN = {
            ".Y..Y..Y.",
            "....Y....",
            "..YYYYY..",
            ".YOWWOYY.",
            "YYOOOOOYY",
            ".YOOOOOY.",
            "..YYYYY..",
            "....Y....",
            ".Y..Y..Y."
    };
    private static final String[] P9_HAT = {
            ".........",
            "...LLL...",
            "..LWWLL..",
            "..LLLLL..",
            "..EEEEE..",
            ".LLLLLLL.",
            "LLLLLLLEE",
            ".........",
            "........."
    };
    private static final String[] P9_SOGGY_BOX = {
            ".LLLLLL..",
            "LLWWLLLL.",
            "LLLEELLL.",
            "LLLEELB..",
            "LEEEE.BBB",
            "LEEEE.BWB",
            "......DDD",
            ".......D.",
            "........."
    };
    private static final String[] P9_THERM_DOWN = {
            "...GGG...",
            "...GWG...",
            "...G.G...",
            "...GBG...",
            "...GBG...",
            "..GBBBG..",
            "..GBDBG..",
            "...GGG...",
            "........."
    };
    private static final String[] P9_THERM_UP = {
            "...GGG...",
            "...GRG...",
            "...GRG...",
            "...GRG...",
            "...GRG...",
            "..GRRRG..",
            "..GRURG..",
            "...GGG...",
            "........."
    };
    private static final String[] P9_HOT_BOWL = {
            "..W..W...",
            "...W..W..",
            "..W..W...",
            "GGGGGGGGG",
            "GOOOYOOOG",
            ".GLLLLLG.",
            "..GEEEG..",
            "...GGG...",
            "........."
    };
    private static final String[] P9_PLAIN_BOWL = {
            ".........",
            ".........",
            ".........",
            "LLLLLLLLL",
            "LLOOOOLLL",
            ".LLLEELL.",
            "..LEEEEL.",
            "...EEEE..",
            "........."
    };
    private static final String[] P9_COOL_GLASS = {
            "......W..",
            ".....W...",
            ".GGGGGGG.",
            ".GCCCCCG.",
            ".GCWCCCG.",
            ".GCCCCBG.",
            "..GBBBG..",
            "..GGGGG..",
            "........."
    };
    private static final String[] P9_SPICY = {
            ".....MM..",
            "....MM...",
            "....RR...",
            "...RWRR..",
            "..RRRRO..",
            "..RRRO...",
            ".RRR.....",
            ".UU......",
            "........."
    };
}
