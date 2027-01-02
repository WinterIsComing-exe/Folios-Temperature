package com.foliostemperature;

import com.foliostemperature.FoliosTemperature.HudAnchor;
import com.foliostemperature.FoliosTemperature.HudChipStyle;
import com.foliostemperature.FoliosTemperature.HudMode;
import com.foliostemperature.FoliosTemperature.ItemTempTag;
import com.foliostemperature.FoliosTemperature.TemperatureConfig;
import com.foliostemperature.FoliosTemperature.TemperatureState;
import com.foliostemperature.FoliosTemperature.WhisperMode;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.ChatFormatting;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.PlayerFaceRenderer;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.Screen;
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
 * Clean Minecraft-native temperature HUD (Protocol "10"):
 * - Locked compact geometry: 18x18 avatar (16px face), 4x18 twin bars, 1.0f readout, 0.72f sub-label
 * - 35 crisp native 12x12 JAPPA-style RGBA PNG sprites (1:1 blit, baked 1px hue-shifted outlines)
 * - Single clean bare icon row with 1px duration bar drawn UNDER timed sprites
 * - Floating soft-shadowed whispers (NO black box/border!)
 * - Soft radial frost (<33C) & heat (>40C) screen-edge vignettes behind hotbar
 * - Authoritative server shiver sync, Diving Helmet-only brass visor, Shift+drag Chat reposition
 * - Rich ChatScreen hover inspector showing Core/Skin/Target/WaterTemp & top warm/cool causes
 */
@EventBusSubscriber(modid = FoliosTemperature.MODID, value = Dist.CLIENT)
public final class TemperatureHud {
    // Locked core geometry
    private static final int FACE_SIZE = 16;
    private static final int AVATAR_BOX = 18;
    private static final int GAP_AVATAR_BARS = 3; // same 3px on both sides of the bars
    private static final int LINE_OUTER_W = 5; // 1px frame + 3px fill + 1px frame
    private static final int LINE_GAP = 1;
    private static final int BARS_H = 18;
    private static final int BAR_INNER_H = 16;
    private static final int GAP_BARS_TEXT = 3;

    private static final float DESC_SCALE = 0.72f;
    private static final float CHIP_SCALE = 0.66f;
    private static final float WHISPER_SCALE = 0.68f;

    private static final int ICON_SIZE = 9; // same size as vanilla hearts, blitted 1:1
    private static final double SIGNIFICANT_RATE = 0.012;
    private static final double URGENT_RATE = 0.08;

    private static final ResourceLocation FROST_VIGNETTE =
            ResourceLocation.fromNamespaceAndPath(FoliosTemperature.MODID, "textures/gui/frost_vignette.png");
    private static final ResourceLocation HEAT_VIGNETTE =
            ResourceLocation.fromNamespaceAndPath(FoliosTemperature.MODID, "textures/gui/heat_vignette.png");

    private static final Map<String, ResourceLocation> SPRITE_CACHE = new HashMap<>();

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
    private static final Map<String, Double> chipAppearTimes = new HashMap<>();
    private static final Set<String> activeChipIds = new HashSet<>();
    private static final List<HoverBox> hoverBoxes = new ArrayList<>();

    // Shift+Drag-to-Move HUD inside ChatScreen (never steals normal chat link clicks!)
    private static int lastHudX, lastHudY, lastHudW, lastHudH;
    private static boolean draggingHud;
    private static double dragStartMouseX, dragStartMouseY;
    private static int dragStartOffX, dragStartOffY;

    private record HoverBox(int x, int y, int w, int h, List<Component> lines) {}
    private record StatusChip(String id, int priority, String sprite, int accentRgb, int barRgb,
                              String text, double progress, String tooltipTitle, String tooltipHint) {}

    private static ResourceLocation sprite(String name) {
        return SPRITE_CACHE.computeIfAbsent(name,
                n -> ResourceLocation.fromNamespaceAndPath(FoliosTemperature.MODID, "textures/gui/sprites/" + n + ".png"));
    }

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

    // ==================== SHIFT+DRAG & CHAT HOVER INSPECTOR ====================

    private static boolean insideMainHud(double mx, double my) {
        return lastHudW > 0 && mx >= lastHudX - 2 && mx <= lastHudX + lastHudW + 2
                && my >= lastHudY - 2 && my <= lastHudY + lastHudH + 2;
    }

    private static void onMousePressed(ScreenEvent.MouseButtonPressed.Pre event) {
        if (!(event.getScreen() instanceof ChatScreen)) return;
        if (!TemperatureConfig.CLIENT.hudEnabled.get() || TemperatureConfig.CLIENT.hudMode.get() == HudMode.HIDDEN) return;
        if (!insideMainHud(event.getMouseX(), event.getMouseY())) return;

        if (event.getButton() == 0 && Screen.hasShiftDown()) {
            draggingHud = true;
            dragStartMouseX = event.getMouseX();
            dragStartMouseY = event.getMouseY();
            dragStartOffX = TemperatureConfig.CLIENT.hudXOffset.get();
            dragStartOffY = TemperatureConfig.CLIENT.hudYOffset.get();
            event.setCanceled(true);
        } else if (event.getButton() == 1 && Screen.hasShiftDown()) {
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
        TemperatureConfig.CLIENT.hudXOffset.set(
                Mth.clamp(dragStartOffX + (int) Math.round(event.getMouseX() - dragStartMouseX), -500, 500));
        TemperatureConfig.CLIENT.hudYOffset.set(
                Mth.clamp(dragStartOffY + (int) Math.round(event.getMouseY() - dragStartMouseY), -500, 500));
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
        if (!TemperatureConfig.CLIENT.hudEnabled.get() || TemperatureConfig.CLIENT.hudMode.get() == HudMode.HIDDEN) return;

        Minecraft mc = Minecraft.getInstance();
        int mx = event.getMouseX();
        int my = event.getMouseY();
        GuiGraphics gfx = event.getGuiGraphics();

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
        event.registerBelow(
                VanillaGuiLayers.HOTBAR,
                ResourceLocation.fromNamespaceAndPath(FoliosTemperature.MODID, "temperature_vignette"),
                TemperatureHud::renderVignettes
        );
        event.registerAbove(
                VanillaGuiLayers.HOTBAR,
                ResourceLocation.fromNamespaceAndPath(FoliosTemperature.MODID, "temperature_bar"),
                TemperatureHud::render
        );
    }

    // ==================== SOFT RADIAL EDGE VIGNETTES (<33C / >40C) ====================

    private static void renderVignettes(GuiGraphics gfx, DeltaTracker deltaTracker) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || !mc.player.isAlive() || mc.player.isDeadOrDying() || mc.options.hideGui) return;
        if (mc.player.isCreative() || mc.player.isSpectator()) return;
        if (ClientCache.received && !ClientCache.serverModEnabled) return;
        if (!TemperatureConfig.CLIENT.enableScreenVignettes.get()) return;

        float maxAlpha = TemperatureConfig.CLIENT.vignetteMaxOpacity.get().floatValue();
        if (maxAlpha <= 0.01f) return;

        float alpha = 0.0f;
        ResourceLocation tex = null;

        if (displayTemp < 33.0) {
            float strength = Mth.clamp((float) ((33.0 - displayTemp) / 3.5), 0.0f, 1.0f);
            // Mute smoothly against vanilla powder-snow frost so overlays never double-stack darkly
            float vanillaFrost = Mth.clamp(mc.player.getPercentFrozen(), 0.0f, 1.0f);
            alpha = strength * maxAlpha * (1.0f - vanillaFrost);
            tex = FROST_VIGNETTE;
        } else if (displayTemp > 40.0 && !ClientCache.fireResActive) {
            float strength = Mth.clamp((float) ((displayTemp - 40.0) / 2.0), 0.0f, 1.0f);
            float pulse = displayTemp >= 40.8 ? (float) (0.85 + 0.15 * Math.sin(activeClockSec / 0.35)) : 1.0f;
            alpha = strength * maxAlpha * pulse;
            tex = HEAT_VIGNETTE;
        }

        if (tex == null || alpha <= 0.01f) return;

        int sw = gfx.guiWidth();
        int sh = gfx.guiHeight();
        RenderSystem.disableDepthTest();
        RenderSystem.depthMask(false);
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, alpha);
        gfx.blit(tex, 0, 0, -90, 0.0f, 0.0f, sw, sh, sw, sh);
        RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
        RenderSystem.disableBlend();
        RenderSystem.depthMask(true);
        RenderSystem.enableDepthTest();
    }

    // ==================== MAIN HUD RENDER ====================

    private static void render(GuiGraphics gfx, DeltaTracker deltaTracker) {
        Minecraft mc = Minecraft.getInstance();
        hoverBoxes.clear();
        if (mc.player == null || !mc.player.isAlive() || mc.player.isDeadOrDying() || mc.options.hideGui) {
            lastHudW = 0;
            return;
        }
        if (!TemperatureConfig.CLIENT.hudEnabled.get() || mc.player.isCreative() || mc.player.isSpectator()) {
            lastHudW = 0;
            return;
        }
        HudMode mode = TemperatureConfig.CLIENT.hudMode.get();
        if (mode == HudMode.HIDDEN || (ClientCache.received && !ClientCache.serverModEnabled)) {
            lastHudW = 0;
            return;
        }

        HudAnchor anchor = TemperatureConfig.CLIENT.hudAnchor.get();
        if ((anchor == HudAnchor.TOP_LEFT || anchor == HudAnchor.TOP_RIGHT) && mc.getDebugOverlay().showDebugScreen()) {
            lastHudW = 0;
            return;
        }

        long now = System.nanoTime();
        boolean paused = mc.isPaused();
        double dt = (!paused && lastFrameNanos != 0L) ? Mth.clamp((now - lastFrameNanos) / 1_000_000_000.0, 0.001, 0.1) : 0.0;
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

        double targetServerTemp = Double.isFinite(ClientCache.serverCoreTemp) ? ClientCache.serverCoreTemp : TemperatureState.NEUTRAL_C;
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
            boolean meaningful = state.isDangerPulse()
                    || state.isColdStress() != lastShownState.isColdStress()
                    || state.isHeatStress() != lastShownState.isHeatStress()
                    || Math.abs(state.ordinal() - lastShownState.ordinal()) >= 2;
            lastShownState = state;
            stageBannerUntilSec = activeClockSec + (meaningful ? 3.0 : 0.0);
        }
        boolean bannerActive = activeClockSec < stageBannerUntilSec;

        boolean extremeBlink = TemperatureConfig.CLIENT.enableExtremeHudBlink.get() && state.isDangerPulse();
        boolean blinkOn = extremeBlink && ((((long) (activeClockSec / 0.28)) % 2) == 0);

        boolean calmAndSteady = state == TemperatureState.BALANCED
                && Math.abs(rate) < 0.01
                && ClientCache.externalWetness < 0.15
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
        smoothAlpha = dt > 0.0 ? smoothAlpha + (targetAlpha - smoothAlpha) * (1.0 - Math.exp(-7.0 * dt)) : targetAlpha;
        double alphaFactor = Mth.clamp(smoothAlpha, 0.35, 1.0);

        boolean isExtreme = state.isDangerPulse()
                || state.ordinal() <= TemperatureState.FREEZING.ordinal()
                || state.ordinal() >= TemperatureState.HEAT_EXHAUSTION.ordinal();
        boolean isStressed = state.isColdStress() || state.isHeatStress();
        boolean showSubLabel = (mode == HudMode.FULL);
        boolean showStage = isExtreme || bannerActive || TemperatureConfig.CLIENT.alwaysShowStageName.get();
        String scenarioKey = ClientCache.scenarioKey == null ? "" : ClientCache.scenarioKey;
        boolean hasScenario = TemperatureConfig.CLIENT.showScenarioTag.get() && !scenarioKey.isEmpty();

        Component subLabelComp = null;
        int subLabelRgb = 0xCED6DE;
        if (showSubLabel) {
            if (showStage || !hasScenario) {
                subLabelComp = Component.translatable(state.getHudTranslationKey());
            } else {
                subLabelComp = Component.translatable("foliostemperature.scenario." + scenarioKey);
            }
            if (blinkOn) subLabelRgb = 0xFFFFFF;
            else if (isExtreme || bannerActive) subLabelRgb = TemperatureState.lerpRgb(state.getColorRgb(), 0xFFFFFF, 0.28);
            else if (isStressed) subLabelRgb = TemperatureState.lerpRgb(0xCED6DE, state.getColorRgb(), 0.55);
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

        int avatarX;
        int baseY;
        boolean topAnchored = (anchor == HudAnchor.TOP_LEFT || anchor == HudAnchor.TOP_RIGHT);
        boolean rightAnchored = (anchor == HudAnchor.HOTBAR_RIGHT || anchor == HudAnchor.TOP_RIGHT || anchor == HudAnchor.BOTTOM_RIGHT);
        switch (anchor) {
            case HOTBAR_LEFT -> {
                int offhandPad = mc.player.getOffhandItem().isEmpty() ? 6 : 33;
                avatarX = Math.min((sw / 2) - 91 - offhandPad - hudTotalW, (sw / 2) - 91 - 96) + xOff;
                baseY = sh - BARS_H - 2 + yOff;
            }
            case TOP_LEFT -> { avatarX = 6 + xOff; baseY = 6 + yOff; }
            case TOP_RIGHT -> {
                avatarX = sw - Math.max(96, hudTotalW + 6) + xOff;
                baseY = 6 + computeTopRightPotionPush(mc) + yOff;
            }
            case BOTTOM_LEFT -> { avatarX = 6 + xOff; baseY = sh - BARS_H - 4 + yOff; }
            case BOTTOM_RIGHT -> { avatarX = sw - Math.max(96, hudTotalW + 6) + xOff; baseY = sh - BARS_H - 4 + yOff; }
            default -> {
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
        int cf = ClientCache.causeFlags;

        renderAvatar(gfx, mc, avatarX, baseY, state, stateRgb, dangerPulse, blinkOn, alphaFactor, burningNow, cf);
        renderTwinBars(gfx, barsX, baseY, serverGoal, state, rate, dangerPulse, blinkOn, alphaFactor);
        renderReadout(gfx, mc.font, textX, baseY, tempText, state, stateRgb, rate, blinkOn, extremeBlink,
                alphaFactor, subLabelComp, subLabelRgb);

        // Rich ChatScreen hover inspector (Core, Skin, Target, Water Temp, top Warm/Cool causes!)
        List<Component> mainTip = new ArrayList<>(10);
        mainTip.add(Component.translatable(state.getTranslationKey()).withColor(stateRgb));
        String bodyStr = useF
                ? String.format(Locale.ROOT, "%.1f\u00B0F", TemperatureState.toFahrenheit(displayTemp))
                : String.format(Locale.ROOT, "%.1f\u00B0C", displayTemp);
        String skinStr = useF
                ? String.format(Locale.ROOT, "%.1f\u00B0F", TemperatureState.toFahrenheit(ClientCache.serverSkinTemp))
                : String.format(Locale.ROOT, "%.1f\u00B0C", ClientCache.serverSkinTemp);
        String goalStr = useF
                ? String.format(Locale.ROOT, "%.1f\u00B0F", TemperatureState.toFahrenheit(serverGoal))
                : String.format(Locale.ROOT, "%.1f\u00B0C", serverGoal);
        String rateStr = Math.abs(rate) < 0.008 ? "Steady" : String.format(Locale.ROOT, "%+.2f\u00B0C/s", rate);
        mainTip.add(Component.literal("Core " + bodyStr + " (Skin " + skinStr + ") \u2192 " + goalStr + " (" + rateStr + ")")
                .withStyle(ChatFormatting.GRAY));
        if (!scenarioKey.isEmpty()) {
            mainTip.add(Component.translatable("foliostemperature.scenario." + scenarioKey)
                    .withStyle(ChatFormatting.DARK_AQUA));
        }
        if (ClientCache.topWarmCause != CAUSE_NONE || ClientCache.topCoolCause != CAUSE_NONE) {
            StringBuilder cb = new StringBuilder();
            if (ClientCache.topWarmCause != CAUSE_NONE) cb.append("+ ").append(causeLabel(ClientCache.topWarmCause));
            if (ClientCache.topWarmCause != CAUSE_NONE && ClientCache.topCoolCause != CAUSE_NONE) cb.append("  |  ");
            if (ClientCache.topCoolCause != CAUSE_NONE) cb.append("- ").append(causeLabel(ClientCache.topCoolCause));
            mainTip.add(Component.literal(cb.toString()).withStyle(ChatFormatting.WHITE));
        }
        String hintKey = ClientCache.effectHintKey;
        if (hintKey != null && !hintKey.isEmpty()) {
            mainTip.add(Component.translatable(hintKey).withStyle(ChatFormatting.YELLOW));
        }
        if (ClientCache.inSwim) {
            String wt = useF
                    ? String.format(Locale.ROOT, "%.1f\u00B0F", TemperatureState.toFahrenheit(ClientCache.waterTempC))
                    : String.format(Locale.ROOT, "%.1f\u00B0C", ClientCache.waterTempC);
            String dStr = ClientCache.waterDepth > 0 ? " (" + ClientCache.waterDepth + "m)" : "";
            mainTip.add(Component.literal("Water: " + wt + dStr).withStyle(ChatFormatting.AQUA));
        } else if (ClientCache.externalWetness >= 0.12 || Math.abs(ClientCache.acclimation) >= 0.25) {
            StringBuilder stat = new StringBuilder();
            int wetPct = (int) Math.round(Mth.clamp(ClientCache.externalWetness, 0.0, 1.0) * 100.0);
            if (wetPct >= 12) stat.append("Wet: ").append(wetPct).append("%  ");
            if (ClientCache.acclimation <= -0.25) stat.append("Cold-Hardy ").append((int) Math.round(-ClientCache.acclimation * 100.0)).append("%");
            else if (ClientCache.acclimation >= 0.25) stat.append("Heat-Hardy ").append((int) Math.round(ClientCache.acclimation * 100.0)).append("%");
            mainTip.add(Component.literal(stat.toString().trim()).withStyle(ChatFormatting.AQUA));
        }
        if (ClientCache.graceTicks > 0) {
            mainTip.add(Component.literal("Grace buffer: " + formatSec(ClientCache.graceTicks)).withStyle(ChatFormatting.GREEN));
        }
        mainTip.add(Component.literal("Shift+drag in chat to move (Right-click resets)").withStyle(ChatFormatting.DARK_GRAY));
        hoverBoxes.add(new HoverBox(avatarX, baseY, hudTotalW, BARS_H, mainTip));

        int chipY = topAnchored ? baseY + BARS_H + 2 : baseY - ICON_SIZE - 2;
        boolean hasChips = false;
        if (mode == HudMode.FULL && TemperatureConfig.CLIENT.showBuffBadges.get()) {
            hasChips = renderStatusChips(gfx, mc, sw, avatarX, chipY,
                    anchor == HudAnchor.HOTBAR_RIGHT, rightAnchored, state, serverGoal, rate, alphaFactor, cf);
        }

        if (mode == HudMode.FULL) {
            int whisperY = topAnchored
                    ? baseY + BARS_H + (hasChips ? ICON_SIZE + 8 : 4)
                    : (hasChips ? baseY - ICON_SIZE - 15 : baseY - 12);
            renderWhisper(gfx, mc.font, sw, avatarX, whisperY);
        }
    }

    private static String causeLabel(byte id) {
        String key = "foliostemperature.cause." + id;
        return I18n.exists(key) ? Component.translatable(key).getString() : "";
    }

    private static int computeTopRightPotionPush(Minecraft mc) {
        if (mc.player == null) return 0;
        boolean anyGood = false, anyBad = false;
        for (MobEffectInstance inst : mc.player.getActiveEffects()) {
            if (!inst.showIcon()) continue;
            if (inst.getEffect().value().isBeneficial()) anyGood = true;
            else anyBad = true;
        }
        return (anyGood && anyBad) ? 53 : ((anyGood || anyBad) ? 27 : 0);
    }

    // ==================== 1. EXPRESSIVE 18x18 AVATAR ====================

    private static int avatarRimCol; // bars reuse the avatar frame colour

    private static void renderAvatar(GuiGraphics gfx, Minecraft mc, int ax, int ay,
                                     TemperatureState state, int stateRgb, double dangerPulse,
                                     boolean blinkOn, double alpha, boolean burningNow, int cf) {
        boolean expr = TemperatureConfig.CLIENT.enableAvatarExpressions.get();
        boolean serverShivering = (cf & CF_SHIVERING) != 0 && (cf & CF_SHIVER_SUPPR) == 0;
        boolean soulCool = (cf & CF_SOUL_COOL) != 0;
        boolean sauna = (cf & CF_SAUNA) != 0;
        boolean hydro = (cf & CF_HYDRO_VENT) != 0;
        boolean aquifer = (cf & CF_AQUIFER) != 0;
        boolean divingHelmet = (cf & CF_DIVING_HELMET) != 0;
        boolean windChill = (cf & CF_WIND_CHILL) != 0;
        boolean sunArmor = (cf & CF_SUN_ARMOR) != 0;
        boolean serverSweat = (cf & CF_SWEATING) != 0;

        int shake = 0;
        if (expr) {
            if (activeClockSec < shockJoltUntilSec) {
                shake = ((((long) (activeClockSec / 0.045)) % 2) == 0) ? 1 : -1;
            } else if (serverShivering && ((((long) (activeClockSec / 0.085)) % 2) == 0)) {
                shake = ((((long) (activeClockSec / 0.170)) % 2) == 0) ? 1 : -1;
            }
        }
        int x = ax + shake;
        int y = ay;

        int rimRgb;
        if (blinkOn) {
            rimRgb = TemperatureState.lerpRgb(stateRgb, 0xFFFFFF, 0.55);
        } else if (burningNow) {
            rimRgb = TemperatureState.lerpRgb(0x6E2010, 0xFF8C2A, 0.55 + 0.45 * Math.sin(activeClockSec / 0.095));
        } else if (ClientCache.shockTicks > 0) {
            int shockRgb = ClientCache.shockSign < 0 ? 0x62C8FF : 0xFF7B38;
            rimRgb = TemperatureState.lerpRgb(0x26303E, shockRgb, 0.5 + 0.5 * dangerPulse);
        } else if (displayTemp < 31.2) {
            rimRgb = TemperatureState.lerpRgb(0x4E88B8, 0xDDF7FF, 0.45 + 0.45 * (0.5 + 0.5 * Math.sin(activeClockSec / 0.72)));
        } else if (state.isAnhidrotic()) {
            rimRgb = TemperatureState.lerpRgb(0x68141C, 0xFF4238, 0.45 + 0.55 * dangerPulse);
        } else if (state.isDangerPulse()) {
            rimRgb = TemperatureState.lerpRgb(0x26303E, stateRgb, 0.55 + 0.35 * dangerPulse);
        } else if (soulCool && !ClientCache.inSwim) {
            rimRgb = TemperatureState.lerpRgb(0x1E3240, 0x5EE8FF, 0.55 + 0.35 * Math.sin(activeClockSec / 0.35));
        } else if (!state.isComfortable()) {
            rimRgb = TemperatureState.lerpRgb(0x26303E, stateRgb, 0.35);
        } else {
            rimRgb = 0x26303E;
        }

        int rimCol = argb(blinkOn ? 255 : (state.isComfortable() && ClientCache.shockTicks == 0 ? 165 : 215), alpha, rimRgb);
        avatarRimCol = rimCol;
        gfx.fill(x + 1, y, x + AVATAR_BOX - 1, y + 1, rimCol);
        gfx.fill(x + 1, y + AVATAR_BOX - 1, x + AVATAR_BOX - 1, y + AVATAR_BOX, rimCol);
        gfx.fill(x, y + 1, x + 1, y + AVATAR_BOX - 1, rimCol);
        gfx.fill(x + AVATAR_BOX - 1, y + 1, x + AVATAR_BOX, y + AVATAR_BOX - 1, rimCol);

        // Brass diving porthole brackets strictly for Create Diving Helmet (HEAD slot)
        if (expr && ClientCache.inSwim && divingHelmet) {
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

        if (burningNow) {
            gfx.fill(fx, fy, fx + FACE_SIZE, fy + FACE_SIZE, argb((int) (30 + 22 * Math.sin(activeClockSec / 0.090)), alpha, 0xFF5A18));
        } else if (state.isAnhidrotic()) {
            gfx.fill(fx, fy, fx + FACE_SIZE, fy + FACE_SIZE, argb((int) (36 + 22 * dangerPulse), alpha, 0xE62E2E));
        } else if (displayTemp < 31.2) {
            gfx.fill(fx, fy, fx + FACE_SIZE, fy + FACE_SIZE, argb((int) (42 + 16 * (0.5 + 0.5 * Math.sin(activeClockSec / 0.72))), alpha, 0xAEE4FF));
        } else if (ClientCache.inSwim) {
            double depthTint = Mth.clamp(ClientCache.waterDepth / 26.0, 0.0, 1.0);
            int wRgb = aquifer ? 0x243B5C : (hydro ? 0x2A787A : 0x2A80A8);
            gfx.fill(fx, fy, fx + FACE_SIZE, fy + FACE_SIZE, argb((int) (22 + 34 * depthTint), alpha, wRgb));
            if (divingHelmet) {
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

        if (ClientCache.armorStatus == 6 && !ClientCache.inSwim) {
            gfx.fill(fx, fy, fx + FACE_SIZE, fy + 2, argb(72, alpha, 0x101812));
        } else if (sunArmor) {
            int gStep = (int) (((long) (activeClockSec / 0.22)) % 12);
            if (gStep < 6) {
                gfx.fill(fx + 10 + (gStep / 2), fy + (gStep / 3), fx + 12 + (gStep / 2), fy + 1 + (gStep / 3), argb(165, alpha, 0xFFF2A8));
            }
        }

        // Subtle bottom-edge feedback tint for active drinks / Soul AC / Fresh Hot Meal
        if (soulCool && !ClientCache.inSwim) {
            gfx.fill(fx + 2, fy + FACE_SIZE - 1, fx + FACE_SIZE - 2, fy + FACE_SIZE, argb(120, alpha, 0x5EE8FF));
        } else if (ClientCache.spicyTicks > 0 && !ClientCache.inSwim) {
            int spRgb = ClientCache.spicyPhase == 2 ? 0x64E2F5 : 0xFF8432;
            gfx.fill(fx + 3, fy + FACE_SIZE - 1, fx + FACE_SIZE - 3, fy + FACE_SIZE, argb(125, alpha, spRgb));
        } else if (ClientCache.coolFoodTicks > 0 && !ClientCache.inSwim) {
            gfx.fill(fx + 3, fy + FACE_SIZE - 1, fx + FACE_SIZE - 3, fy + FACE_SIZE, argb(115, alpha, 0x62DAFF));
        } else if ((ClientCache.warmFoodTicks > 0 || (cf & CF_HOT_MEAL_FRESH) != 0) && !ClientCache.inSwim) {
            gfx.fill(fx + 3, fy + FACE_SIZE - 1, fx + FACE_SIZE - 3, fy + FACE_SIZE, argb(115, alpha, 0xFFB058));
        }

        // Corner frost crystals (<36C)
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

        // Max 2 edge particle layers (never covers eyes!)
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

        if (edgeLayers < 2 && ClientCache.stuffyLevel > 60) {
            int sm = (int) (((long) (activeClockSec / 0.38)) % 5);
            gfx.fill(fx + 2 + sm, fy, fx + 4 + sm, fy + 1, argb(150, alpha, 0xC8D2DC));
            gfx.fill(fx + 12 - sm, fy + 1, fx + 14 - sm, fy + 2, argb(120, alpha, 0xB0BCC8));
            edgeLayers++;
        }
        if (edgeLayers < 2 && (sauna || ClientCache.inHotSpring || (ClientCache.externalWetness > 0.25 && displayTemp >= 39.2))) {
            int st = (int) (((long) (activeClockSec / 0.280)) % 5);
            int sa = 185 - st * 32;
            if (sa > 30) {
                gfx.fill(fx + 4 + (st % 2), fy - Math.min(st, 2), fx + 6 + (st % 2), fy + 1 - Math.min(st, 2), argb(sa, alpha, 0xEEF6FF));
                edgeLayers++;
            }
        }
        if (edgeLayers < 2 && windChill) {
            int ws = (int) (((long) (activeClockSec / 0.14)) % 6);
            gfx.fill(x - 1 + ws, y + 3, x + 2 + ws, y + 4, argb(155, alpha, 0xD8F2FF));
            gfx.fill(x + 12 - ws, y + 14, x + 15 - ws, y + 15, argb(135, alpha, 0xC4E8FF));
            edgeLayers++;
        }
        if (edgeLayers < 2 && state.isAnhidrotic()) {
            int rise = (int) (((long) (activeClockSec / 0.210)) % 5);
            gfx.fill(fx + 3 + (rise % 2), fy + 1 - Math.min(rise, 2), fx + 5 + (rise % 2), fy + 2 - Math.min(rise, 2),
                    argb(225 - rise * 35, alpha, 0xFFC04D));
            gfx.fill(fx + 11 - (rise % 2), fy - Math.min(rise / 2, 2), fx + 13 - (rise % 2), fy + 1 - Math.min(rise / 2, 2),
                    argb(190 - rise * 30, alpha, 0xFF7038));
            edgeLayers++;
        } else if (edgeLayers < 2 && serverSweat && !ClientCache.inSwim) {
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
            gfx.fill(fx + 2 + sp * 2 + (windChill ? sp : 0), fy, fx + 3 + sp * 2 + (windChill ? sp : 0), fy + 1, argb(225, alpha, 0xF4FAFF));
            gfx.fill(fx + 13 - sp * 2, fy + 1, fx + 14 - sp * 2, fy + 2, argb(190, alpha, 0xDCEEFF));
            edgeLayers++;
        }
        if (edgeLayers < 2 && serverShivering && !ClientCache.inSwim) {
            int phase = (int) (((long) (activeClockSec / 0.360)) % 6);
            if (phase < 4) {
                gfx.fill(fx + 10 + phase, fy + 12 - (phase / 2), fx + 12 + phase, fy + 13 - (phase / 2),
                        argb(205 - phase * 45, alpha, 0xEDF8FF));
            }
        }
    }

    private static void drawMiniFlame(GuiGraphics gfx, int x, int y, double alpha) {
        gfx.fill(x + 1, y, x + 2, y + 1, argb(235, alpha, 0xFF7020));
        gfx.fill(x, y + 1, x + 3, y + 3, argb(245, alpha, 0xFF9428));
        gfx.fill(x + 1, y + 2, x + 2, y + 3, argb(255, alpha, 0xFFE866));
    }

    // ==================== 2. TWIN 4x18 BARS (+ EMERALD COMFORT CARET!) ====================

    private static void renderTwinBars(GuiGraphics gfx, int bx, int by, double serverGoal,
                                       TemperatureState state, double rate, double dangerPulse,
                                       boolean blinkOn, double alpha) {
        int coldX = bx;
        int hotX = bx + LINE_OUTER_W + LINE_GAP;

        double coldFrac = barFrac((TemperatureState.NEUTRAL_C - displayTemp)
                / (TemperatureState.NEUTRAL_C - TemperatureState.MIN_DISPLAY_C));
        double hotFrac = barFrac((displayTemp - TemperatureState.NEUTRAL_C)
                / (TemperatureState.MAX_DISPLAY_C - TemperatureState.NEUTRAL_C));

        boolean isBalanced = state == TemperatureState.BALANCED;
        boolean coldDanger = state.isDangerPulse() && displayTemp < TemperatureState.NEUTRAL_C;
        boolean hotDanger = state.isDangerPulse() && displayTemp > TemperatureState.NEUTRAL_C;

        int barRimCol = argb((avatarRimCol >>> 24) & 0xFF, 0.80, avatarRimCol);
        drawThinSlot(gfx, coldX, by, LINE_OUTER_W, BARS_H, barRimCol, argb(70, alpha, 0x101418));
        drawThinSlot(gfx, hotX, by, LINE_OUTER_W, BARS_H, barRimCol, argb(70, alpha, 0x3A1012));
        // Unlit segments stay see-through so the world shows behind them
        for (int r = 0; r < BAR_INNER_H; r++) {
            int py = by + BARS_H - 2 - r;
            double f = r / (double) (BAR_INNER_H - 1);
            drawBarRow(gfx, coldX + 1, py, r, sampleColdGradient(f), alpha * 0.22);
            drawBarRow(gfx, hotX + 1, py, r, sampleHotGradient(f), alpha * 0.22);
        }

        // Faint rapid-shift ghost lag trail
        if (Math.abs(rate) >= 0.08 || Math.abs(lagTemp - displayTemp) >= 0.30) {
            if (lagTemp < 36.85) {
                double lf = barFrac((TemperatureState.NEUTRAL_C - lagTemp)
                        / (TemperatureState.NEUTRAL_C - TemperatureState.MIN_DISPLAY_C));
                int lagLit = Math.max(1, (int) Math.round(lf * BAR_INNER_H));
                gfx.fill(coldX + 1, by + BARS_H - 1 - lagLit, coldX + 4, by + BARS_H - 1, argb(85, alpha, 0xB8F0FF));
            }
            if (lagTemp > 37.15) {
                double lf = barFrac((lagTemp - TemperatureState.NEUTRAL_C)
                        / (TemperatureState.MAX_DISPLAY_C - TemperatureState.NEUTRAL_C));
                int lagLit = Math.max(1, (int) Math.round(lf * BAR_INNER_H));
                gfx.fill(hotX + 1, by + BARS_H - 1 - lagLit, hotX + 4, by + BARS_H - 1, argb(85, alpha, 0xFFD0A0));
            }
        }

        if (displayTemp < 36.85) {
            int lit = Math.max(1, (int) Math.round(coldFrac * BAR_INNER_H));
            for (int r = 0; r < lit; r++) {
                int colRgb = sampleColdGradient(r / (double) Math.max(1, BAR_INNER_H - 1));
                int py = by + BARS_H - 2 - r;
                if (r == lit - 1 || (coldDanger && blinkOn)) colRgb = TemperatureState.lerpRgb(colRgb, 0xFFFFFF, 0.45);
                drawBarRow(gfx, coldX + 1, py, r, colRgb, alpha);
            }
        } else if (isBalanced) {
            drawBarRow(gfx, coldX + 1, by + BARS_H - 2, 0, 0x3AD46B, alpha);
            drawBarRow(gfx, coldX + 1, by + BARS_H - 3, 1, 0x3AD46B, alpha);
        }

        if (displayTemp > 37.15) {
            int lit = Math.max(1, (int) Math.round(hotFrac * BAR_INNER_H));
            for (int r = 0; r < lit; r++) {
                int colRgb = sampleHotGradient(r / (double) Math.max(1, BAR_INNER_H - 1));
                int py = by + BARS_H - 2 - r;
                if (r == lit - 1 || (hotDanger && blinkOn)) colRgb = TemperatureState.lerpRgb(colRgb, 0xFFFFFF, 0.42);
                drawBarRow(gfx, hotX + 1, py, r, colRgb, alpha);
            }
        } else if (isBalanced) {
            drawBarRow(gfx, hotX + 1, by + BARS_H - 2, 0, 0x3AD46B, alpha);
            drawBarRow(gfx, hotX + 1, by + BARS_H - 3, 1, 0x3AD46B, alpha);
        }

        // Target cursor: a shaded bar in the colour of the level it points at
        if (TemperatureConfig.CLIENT.showTargetPip.get() && Math.abs(serverGoal - displayTemp) >= 0.4) {
            if (serverGoal >= 36.5 && serverGoal <= 37.4) {
                drawTargetCursor(gfx, displayTemp < 36.5 ? coldX : hotX, by + BARS_H - 3, 0x6FE07A, alpha);
            } else {
                boolean cold = serverGoal < 36.5;
                double span = cold ? TemperatureState.NEUTRAL_C - TemperatureState.MIN_DISPLAY_C
                        : TemperatureState.MAX_DISPLAY_C - TemperatureState.NEUTRAL_C;
                double gf = barFrac(Math.abs(serverGoal - TemperatureState.NEUTRAL_C) / span);
                int gy = by + BARS_H - 2 - Math.round((float) (gf * (BAR_INNER_H - 1)));
                drawTargetCursor(gfx, cold ? coldX : hotX, Mth.clamp(gy, by + 2, by + BARS_H - 3),
                        cold ? sampleColdGradient(gf) : sampleHotGradient(gf), alpha);
            }
        }
    }

    /** One 3px row of a bar: highlight, base, shade; a notch every 4th row. */
    private static void drawBarRow(GuiGraphics gfx, int x, int y, int row, int rgb, double alpha) {
        if (row % 4 == 3) rgb = TemperatureState.lerpRgb(rgb, 0x000000, 0.28);
        gfx.fill(x, y, x + 1, y + 1, argb(255, alpha, TemperatureState.lerpRgb(rgb, 0xFFFFFF, 0.42)));
        gfx.fill(x + 1, y, x + 2, y + 1, argb(255, alpha, rgb));
        gfx.fill(x + 2, y, x + 3, y + 1, argb(255, alpha, TemperatureState.lerpRgb(rgb, 0x200830, 0.30)));
    }

    /** Drawn in half-GUI-pixel steps: outline, highlight, colour, shade, outline. */
    private static void drawTargetCursor(GuiGraphics gfx, int barX, int y, int rgb, double alpha) {
        double scale = Math.max(1.0, Minecraft.getInstance().getWindow().getGuiScale());
        int px = Math.max(1, (int) Math.round(scale / 2.0));
        int left = (int) Math.round(barX * scale) - px;
        int right = (int) Math.round((barX + LINE_OUTER_W) * scale) + px;
        int top = (int) Math.round((y + 0.5) * scale - 2.5 * px);
        int outline = argb(255, alpha, TemperatureState.lerpRgb(rgb, 0x05080D, 0.82));

        gfx.pose().pushPose();
        gfx.pose().scale((float) (1.0 / scale), (float) (1.0 / scale), 1.0f);
        gfx.fill(left + px, top, right - px, top + 5 * px, outline);
        gfx.fill(left, top + px, right, top + 4 * px, outline);
        int[] tones = {TemperatureState.lerpRgb(rgb, 0xFFFFFF, 0.65), TemperatureState.lerpRgb(rgb, 0xFFFFFF, 0.20),
                TemperatureState.lerpRgb(rgb, 0x200830, 0.25)};
        for (int row = 0; row < tones.length; row++) {
            gfx.fill(left + px, top + (row + 1) * px, right - px, top + (row + 2) * px, argb(255, alpha, tones[row]));
        }
        gfx.pose().popPose();
    }

    /** Widens small changes around 37 C so the bars visibly move in normal play. */
    private static double barFrac(double linear) {
        return Math.pow(Mth.clamp(linear, 0.0, 1.0), 0.55);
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

    // ==================== 3. LOCKED READOUT ====================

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
                    : (state.isComfortable() ? 0xFFFFFF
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

    // ==================== 4. SINGLE BARE ROW OF 12x12 JAPPA PNG ICONS ====================

    private static String tr(String key) {
        return Component.translatable("foliostemperature.chip." + key).getString();
    }

    private static String trTip(String key, String suffix, String fallback) {
        String full = "foliostemperature.chip_tip." + key + "." + suffix;
        return I18n.exists(full) ? Component.translatable(full).getString() : fallback;
    }

    /** Ceiling seconds so a live grace/timer pill displays 15s..1s (never 0s!). */
    private static String formatSec(int ticks) {
        int sec = Math.max(0, (ticks + 19) / 20);
        return sec >= 60 ? (sec / 60) + "m" + String.format(Locale.ROOT, "%02d", sec % 60) + "s" : sec + "s";
    }

    private static boolean renderStatusChips(GuiGraphics gfx, Minecraft mc, int sw, int startX, int y,
                                             boolean hotbarRight, boolean rightAnchored,
                                             TemperatureState state, double serverGoal, double rate, double alpha, int cf) {
        Font font = mc.font;
        List<StatusChip> chips = new ArrayList<>(10);
        boolean exact = TemperatureConfig.CLIENT.enableExactDrainMetrics.get();
        boolean activelyCooling = serverGoal <= 37.8 && rate < -0.012;
        boolean suppressColdDrain = ClientCache.suppressColdDrain;
        double acclim = ClientCache.acclimation;
        double sweatStart = acclim > 0.35 ? 38.75 : 39.15;
        int wetPct = (int) Math.round(Mth.clamp(ClientCache.externalWetness, 0.0, 1.0) * 100.0);

        // P0: Critical / Shock
        if (ClientCache.periodicDamageEnabled
                && (state == TemperatureState.CRITICAL_HYPOTHERMIA
                || (state == TemperatureState.CRITICAL_HYPERTHERMIA && !ClientCache.fireResActive))) {
            chips.add(new StatusChip("hurt", 0, "critical_danger", 0xFFB0B8, 0xFF4C5E, tr("hurt"), -1,
                    trTip("hurt", "title", tr("hurt")), trTip("hurt", "hint", "Seek immediate shelter, fire, or cooling water.")));
        }
        if (ClientCache.shockTicks > 0) {
            int col = ClientCache.shockSign < 0 ? 0x62C8FF : 0xFF8C42;
            chips.add(new StatusChip("shock", 0, "thermal_shock", 0xFFE8C8, col, tr("shock"),
                    Mth.clamp(ClientCache.shockTicks / 520.0, 0.0, 1.0),
                    trTip("shock", "title", tr("shock")),
                    trTip("shock", "hint", "Sudden climate shift.") + " (" + formatSec(ClientCache.shockTicks) + ")"));
        }

        // P1: Active Causes
        boolean wetCauseShown = false;
        if ((cf & CF_WET_CHILL) != 0 && !ClientCache.inSwim) {
            wetCauseShown = true;
            String wt = TemperatureConfig.CLIENT.enableWetnessChip.get() ? (wetPct + "%") : tr("wet");
            chips.add(new StatusChip("wet_chill", 1, "wet_chill", 0xCCE8FF, 0x6ED4FF, wt, wetPct / 100.0,
                    "Wet Chill (" + wetPct + "%)", trTip("wet_chill", "hint", "Dry off near fire, sun, or indoors.")));
        }
        if ((cf & CF_AQUIFER) != 0) {
            chips.add(new StatusChip("aquifer", 1, "aquifer", 0xD2E8FF, 0x72A8E8, tr("aquifer"), -1,
                    trTip("aquifer", "title", "Flooded Cave"), trTip("aquifer", "hint", "Cold underground water.")));
        } else if ((cf & CF_DEEP_DIVE) != 0) {
            chips.add(new StatusChip("deep_dive", 1, "deep_water", 0xC8F0FF, 0x58C4F0, tr("deep"), -1,
                    "Deep Ocean (" + ClientCache.waterDepth + "m)", trTip("deep_dive", "hint", "Surface or wear diving gear.")));
        }
        if ((cf & CF_SUN_ARMOR) != 0) {
            chips.add(new StatusChip("sun_armor", 1, "sun_armor", 0xFFE2B8, 0xFFA23E, tr("sun_gear"), -1,
                    trTip("sun_armor", "title", "Sun-Heated Armor"), trTip("sun_armor", "hint", "Find shade or drop metal armor.")));
        }
        if ((cf & CF_WIND_CHILL) != 0) {
            chips.add(new StatusChip("wind_chill", 1, "wind_chill", 0xD8F0FF, 0x9CD8FF, tr("wind"), -1,
                    trTip("wind_chill", "title", "Wind Chill"), trTip("wind_chill", "hint", "Duck behind a wall or crouch.")));
        }
        if (ClientCache.stuffyLevel > 60) {
            boolean needVent = ClientCache.stuffyLevel > 72;
            chips.add(new StatusChip("stuffy", 1, "stuffy", 0xFFE8D0, needVent ? 0xFFB86E : 0xC0CCD8,
                    needVent ? tr("vent") : tr("stuffy"), ClientCache.stuffyLevel / 100.0,
                    trTip(needVent ? "stuffy_hi" : "stuffy", "title", needVent ? "Stuffy Room!" : "Room Warming Up"),
                    trTip("stuffy", "hint", "Open a door, window, trapdoor, or copper grate.")));
        }

        // P2: Debuffs (distinct cold_hunger vs heat_hunger sprites!)
        if (displayTemp < 32.8 || displayTemp >= 40.8) {
            chips.add(new StatusChip("low_heal", 2, "low_heal", 0xFFC2CA, 0xF05868,
                    exact ? "-50%" : tr("low_heal"), -1,
                    trTip("low_heal", "title", "Reduced Regen (-50%)"), trTip("low_heal", "hint", "Natural healing is halved.")));
        }
        if ((cf & CF_STIFF_FINGERS) != 0) {
            String m = ClientCache.escalationStage >= 3 ? "-20%" : "-10%";
            chips.add(new StatusChip("stiff", 2, "stiff_fingers", 0xD8ECFF, 0x8ED0FF, m, -1,
                    "Stiff Fingers (" + m + " Mine)", trTip("stiff", "hint", "Warm hands by fire or shelter.")));
        }
        if (state.isColdStress() && !suppressColdDrain) {
            double cdFactor = Mth.clamp(ClientCache.coldDrainFactor, 0.70, 1.0);
            double exhPerTick = ClientCache.escalationStage >= 3 ? 0.014
                    : (ClientCache.escalationStage == 2 ? 0.010 : (mc.player != null && mc.player.isSprinting() ? 0.008 : 0.004));
            int sec = (int) Math.round(4.0 / (exhPerTick * 20.0 * cdFactor));
            chips.add(new StatusChip("hunger_cold", 2, "cold_hunger", 0xCCE8FF, 0x62B8FF,
                    exact ? ("-1/" + sec + "s") : tr("hunger"), -1,
                    trTip("hunger_cold", "title", "Cold Energy Drain"), trTip("hunger_cold", "hint", "Warm up to stop extra hunger loss.")));
        } else if (displayTemp >= sweatStart && !activelyCooling && !state.isAnhidrotic()) {
            double exhPerTick = ClientCache.escalationStage >= 5 ? 0.008 : 0.005;
            int sec = (int) Math.round(4.0 / (exhPerTick * 20.0));
            chips.add(new StatusChip("hunger_hot", 2, "heat_hunger", 0xFFE2BE, 0xFF9436,
                    exact ? ("-1/" + sec + "s") : tr("hunger"), -1,
                    trTip("hunger_hot", "title", "Sweating Drain"), trTip("hunger_hot", "hint", "Cool down in shade or water.")));
            if (ClientCache.thirstLoaded && !ClientCache.fireResActive) {
                chips.add(new StatusChip("thirst", 2, "thirst", 0xCCF0FF, 0x5CC8FF, tr("thirst"), -1,
                        trTip("thirst", "title", "Heat Thirst"), trTip("thirst", "hint", "Drink water or seek shade.")));
            }
        }
        if (state.ordinal() <= TemperatureState.HYPOTHERMIA.ordinal() && ClientCache.escalationStage >= 2 && !suppressColdDrain) {
            chips.add(new StatusChip("slow", 2, "cold_slow", 0xD4ECFF, 0x7BC4FF, tr("slow"), -1,
                    trTip("slow", "title", "Slowed by Cold"), trTip("slow", "hint", "Get warm by fire or indoors.")));
        } else if (ClientCache.escalationStage >= 5) {
            chips.add(new StatusChip("weak", 2, "heat_weak", 0xFFE2BE, 0xFFA25A, tr("weak"), -1,
                    trTip("weak", "title", "Heat Weakness"), trTip("weak", "hint", "Cool off immediately.")));
        }

        // P3: Protections, Sauna/Spa, Soul AC & Grace
        if (ClientCache.graceTicks > 0) {
            chips.add(new StatusChip("grace", 3, "grace", 0xD8FFE8, 0x7ED8A8,
                    formatSec(ClientCache.graceTicks), Mth.clamp(ClientCache.graceTicks / 300.0, 0.0, 1.0),
                    trTip("grace", "title", "Grace Buffer"), trTip("grace", "hint", "Softens shift until expired or touching a hazard.")));
        }
        if ((cf & CF_HYDRO_VENT) != 0) {
            chips.add(new StatusChip("hydro", 3, "hydro_vent", 0xFFE2BA, 0x7CE8DE, tr("vent_warm"), -1,
                    trTip("hydro", "title", "Hydrothermal Vent"), trTip("hydro", "hint", "Magma plume warms deep water.")));
        }
        if ((cf & CF_SAUNA) != 0) {
            chips.add(new StatusChip("sauna", 3, "sauna_spa", 0xFFF2DC, 0xF5D8B8, tr("sauna"), -1,
                    trTip("sauna", "title", "Steam Sauna"), trTip("sauna", "hint", "Dries gear gently and clears thermal shock.")));
        } else if ((cf & CF_SPA) != 0 || ClientCache.inHotSpring) {
            chips.add(new StatusChip("spa", 3, "sauna_spa", 0xFFECC8, 0x7CE0E8, tr("hot_spring"), -1,
                    trTip("spa", "title", "Hot Spring"), trTip("spa", "hint", "Warm bath clears chill and shock.")));
        }
        if ((cf & CF_SOUL_COOL) != 0) {
            chips.add(new StatusChip("soul_ac", 3, "soul_cool", 0xD2F8FF, 0x5EE8FF, tr("soul_ac"), -1,
                    trTip("soul_ac", "title", "Soul Cooling"), trTip("soul_ac", "hint", "Eerie blue flame cools hot air and water.")));
        }
        if ((cf & CF_ALCOHOL_TIPS) != 0) {
            chips.add(new StatusChip("tipsy", 3, "alcohol_tipsy", 0xF5DCFF, 0xE89EFF, tr("tipsy"),
                    Mth.clamp(ClientCache.alcoholTicks / (double) Math.max(1, ClientCache.alcoholMaxTicks), 0.0, 1.0),
                    trTip("tipsy", "title", "Tipsy (False Warmth)"), trTip("tipsy", "hint", "Hides shivering, loses core heat faster in cold.")));
        }
        if ((cf & CF_HEARTH_WARMTH) != 0) {
            chips.add(new StatusChip("hearth", 3, "hearth_warmth", 0xFFE4B8, 0xFFAC46,
                    exact ? "+1HP/8s" : tr("hearth"), -1,
                    trTip("hearth", "title", "Hearth Warmth"), trTip("hearth", "hint", "Gentle recovery while sheltered and warming.")));
        } else if (ClientCache.bedWarmthTicks > 0) {
            chips.add(new StatusChip("bed_warm", 3, "bed_warmth", 0xFFE2DC, 0xF0B0A8, tr("bed_warm"),
                    Mth.clamp(ClientCache.bedWarmthTicks / (double) Math.max(1, ClientCache.bedWarmthMaxTicks), 0.0, 1.0),
                    trTip("bed_warm", "title", "Bed Warmth"), trTip("bed_warm", "hint", "Morning cold buffer.")));
        }

        // P4: Gear, Adaptation, Wetness & Independent Food Channels
        int armorStatus = ClientCache.armorStatus;
        if (armorStatus == 8) chips.add(new StatusChip("diving", 4, "armor_diving", 0xC8F4FF, 0xD2A868, tr("diving"), -1,
                trTip("diving", "title", "Diving Suit"), trTip("diving", "hint", "Insulates against cold ocean water.")));
        else if (armorStatus == 1) chips.add(new StatusChip("insulated", 4, "armor_insulated", 0xF5E0C2, 0xC99862, tr("insulated"), -1,
                trTip("insulated", "title", "Insulated Gear"), trTip("insulated", "hint", "Buffers cold wind & air (weaker wet).")));
        else if (armorStatus == 3) chips.add(new StatusChip("nether_ward", 4, "armor_nether_ward", 0xE6D8FF, 0xB88CE8, tr("nether_ward"), -1,
                trTip("nether_ward", "title", "Nether Ward"), trTip("nether_ward", "hint", "Consistent heat shield everywhere.")));
        else if (armorStatus == 4) chips.add(new StatusChip("frost_gear", 4, "armor_frost", 0xD8F4FF, 0x7ED8FF, tr("frost_gear"), -1,
                trTip("frost_gear", "title", "Frost Gear"), trTip("frost_gear", "hint", "Stays cool in heat.")));
        else if (armorStatus == 5) chips.add(new StatusChip("heat_gear", 4, "armor_heat", 0xFFECC8, 0xF0B85A, tr("heat_gear"), -1,
                trTip("heat_gear", "title", "Heat Gear"), trTip("heat_gear", "hint", "Cools desert & badlands heat.")));
        else if (armorStatus == 6) chips.add(new StatusChip("sun_shade", 4, "armor_sun_shade", 0xDCFFE4, 0x92E2A0, tr("sun_shade"), -1,
                trTip("sun_shade", "title", "Sun Shade"), trTip("sun_shade", "hint", "Blocks harsh overhead sunlight.")));
        else if (armorStatus == 7) chips.add(new StatusChip("soggy", 4, "armor_soggy", 0xD4E2EE, 0x8CA2B8, tr("soggy"), -1,
                trTip("soggy", "title", "Soggy Cardboard!"), trTip("soggy", "hint", "Dry off! Wet cardboard chills you.")));

        if (Math.abs(acclim) >= 0.45) {
            boolean cold = acclim < 0;
            chips.add(new StatusChip("acclim", 4, cold ? "acclim_cold" : "acclim_heat",
                    cold ? 0xDAF4FF : 0xFFECC8, cold ? 0x8CE0FF : 0xFFC25C,
                    tr(cold ? "cold_hardy" : "heat_hardy"), -1,
                    cold ? "Cold-Hardy" : "Heat-Hardy", trTip("acclim", "hint", "Adapted to climate over time.")));
        }
        if (!wetCauseShown && TemperatureConfig.CLIENT.enableWetnessChip.get() && wetPct >= 22 && !ClientCache.inSwim) {
            chips.add(new StatusChip("wet_pct", 4, "wet", 0xCCE8FF, 0x52B4FF, wetPct + "%", wetPct / 100.0,
                    "Wet (" + wetPct + "%)", trTip("wet_pct", "hint", "Evaporating moisture cools you.")));
        }
        if (ClientCache.spicyTicks > 0) {
            boolean phase2 = ClientCache.spicyPhase == 2;
            chips.add(new StatusChip("spicy", 4, "food_spicy", 0xFFE6CC, phase2 ? 0x64E2F5 : 0xFF8432,
                    tr("spicy"), Mth.clamp(ClientCache.spicyTicks / (double) Math.max(1, ClientCache.spicyMaxTicks), 0.0, 1.0),
                    phase2 ? "Spicy Sweat (" + formatSec(ClientCache.spicyTicks) + ")" : "Spicy Flush (" + formatSec(ClientCache.spicyTicks) + ")",
                    phase2 ? trTip("spicy_cool", "hint", "Sweating cools best in dry air.") : trTip("spicy_warm", "hint", "Brief warm flush before sweating.")));
        }
        if (ClientCache.coolFoodTicks > 0) {
            chips.add(new StatusChip("food_cool", 4, "food_cool", 0xDCF6FF, 0x5CE0FF, tr("cool"),
                    Mth.clamp(ClientCache.coolFoodTicks / (double) Math.max(1, ClientCache.coolFoodMaxTicks), 0.0, 1.0),
                    tr("cool") + " (" + formatSec(ClientCache.coolFoodTicks) + ")", trTip("food", "hint", "Active drink or food cooling.")));
        }
        if (ClientCache.warmFoodTicks > 0) {
            chips.add(new StatusChip("food_warm", 4, "food_warm", 0xFFF0C8, 0xF0B85A, tr("hot"),
                    Mth.clamp(ClientCache.warmFoodTicks / (double) Math.max(1, ClientCache.warmFoodMaxTicks), 0.0, 1.0),
                    tr("hot") + " (" + formatSec(ClientCache.warmFoodTicks) + ")", trTip("food", "hint", "Active warm food or drink.")));
        } else if (ClientCache.mealTicks > 0) {
            boolean fresh = (cf & CF_HOT_MEAL_FRESH) != 0;
            chips.add(new StatusChip("meal", 4, "food_warm", 0xF5E6CC, fresh ? 0xFFB85E : 0xE8C48C,
                    tr(fresh ? "hot_meal" : "meal"), Mth.clamp(ClientCache.mealTicks / (double) Math.max(1, ClientCache.mealMaxTicks), 0.0, 1.0),
                    tr(fresh ? "hot_meal" : "meal") + " (" + formatSec(ClientCache.mealTicks) + ")",
                    trTip(fresh ? "hot_meal" : "meal", "hint", "Mild cold comfort from a hearty meal.")));
        }

        // Conditions already shown as status effects don't need a second icon here.
        if (mc.player != null) {
            chips.removeIf(chip -> (chip.id().equals("stiff") && mc.player.hasEffect(FoliosTemperature.STIFF_FINGERS_EFFECT))
                    || (chip.id().equals("shock") && mc.player.hasEffect(FoliosTemperature.THERMAL_SHOCK_EFFECT))
                    || (chip.id().equals("slow") && mc.player.hasEffect(net.minecraft.world.effect.MobEffects.MOVEMENT_SLOWDOWN))
                    || (chip.id().equals("weak") && mc.player.hasEffect(net.minecraft.world.effect.MobEffects.WEAKNESS)));
        }

        if (chips.isEmpty()) {
            activeChipIds.clear();
            chipAppearTimes.clear();
            return false;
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
            default -> 1; // 1 clean word + crisp bare icon row (fits 1280x720 @ scale 3!)
        };

        int minAllowedX = hotbarRight ? Math.max(2, startX) : 2;
        int maxAllowedX = sw - 4;
        int x = Math.max(minAllowedX, startX);
        if (!hotbarRight && rightAnchored) {
            int estW = 0;
            for (int i = 0; i < Math.min(chips.size(), 7); i++) {
                estW += (i < maxText ? (ICON_SIZE + 1 + Math.round(font.width(chips.get(i).text()) * CHIP_SCALE)) : ICON_SIZE) + 3;
            }
            if (startX + estW > maxAllowedX && style != HudChipStyle.FULL_TEXT) {
                x = Math.max(0, maxAllowedX - estW);
            }
        }

        int drawn = 0;
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        for (int i = 0; i < chips.size(); i++) {
            StatusChip chip = chips.get(i);
            boolean withText = i < maxText;
            int chipW = withText ? (ICON_SIZE + 1 + Math.round(font.width(chip.text()) * CHIP_SCALE)) : ICON_SIZE;
            int reserveN = (i < chips.size() - 1) ? 14 : 0;
            if (i > 0 && x + chipW + reserveN > maxAllowedX) break;

            double age = activeClockSec - chipAppearTimes.getOrDefault(chip.id(), -10.0);
            int drawY = y - (age >= 0.0 && age < 0.22 ? 1 : 0);

            // Crisp 1:1 native 12x12 JAPPA PNG sprite (zero box soup!)
            gfx.setColor(1.0f, 1.0f, 1.0f, (float) alpha);
            gfx.blit(sprite(chip.sprite()), x, drawY, 0.0f, 0.0f, ICON_SIZE, ICON_SIZE, ICON_SIZE, ICON_SIZE);
            gfx.setColor(1.0f, 1.0f, 1.0f, 1.0f);

            // Thin 1px duration bar drawn 1px BELOW sprite (never clips bottom pixel outline!)
            if (chip.progress() >= 0.0) {
                int barW = Math.max(1, (int) Math.round(Mth.clamp(chip.progress(), 0.0, 1.0) * ICON_SIZE));
                gfx.fill(x, drawY + ICON_SIZE, x + ICON_SIZE, drawY + ICON_SIZE + 1, argb(145, alpha, 0x0A0E14));
                gfx.fill(x, drawY + ICON_SIZE, x + barW, drawY + ICON_SIZE + 1, argb(235, alpha, chip.barRgb()));
            }

            if (withText) {
                gfx.pose().pushPose();
                gfx.pose().translate(x + ICON_SIZE + 1.0f, drawY + 4.5f - 4.0f * CHIP_SCALE, 0.0f);
                gfx.pose().scale(CHIP_SCALE, CHIP_SCALE, 1.0f);
                drawSoftText(gfx, font, chip.text(), 0, 0, chip.accentRgb(), alpha);
                gfx.pose().popPose();
            }

            hoverBoxes.add(new HoverBox(x, drawY, chipW, ICON_SIZE + 2, List.of(
                    Component.literal(chip.tooltipTitle()).withColor(chip.barRgb()),
                    Component.literal(chip.tooltipHint()).withStyle(ChatFormatting.GRAY)
            )));

            x += chipW + 3;
            drawn++;
        }
        RenderSystem.disableBlend();

        int overflow = chips.size() - drawn;
        if (overflow > 0) {
            gfx.pose().pushPose();
            gfx.pose().translate(Math.min(x, maxAllowedX - 12), y + 9.0f - 4.0f * CHIP_SCALE, 0.0f);
            gfx.pose().scale(CHIP_SCALE, CHIP_SCALE, 1.0f);
            drawSoftText(gfx, font, "+" + overflow, 0, 0, 0xB8C8D8, alpha);
            gfx.pose().popPose();
        }
        return true;
    }

    // ==================== 5. CLEAN FLOATING WHISPERS (NO BLACK BOX!) ====================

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
        int wx = Mth.clamp(x, 4, Math.max(4, sw - 4 - scaledW));
        int wy = Math.max(2, y);

        int col = activeWhisperPriority
                ? TemperatureState.lerpRgb(activeWhisperColorRgb, 0xFFFFFF, 0.20 + 0.20 * Math.sin(activeClockSec / 0.22))
                : activeWhisperColorRgb;

        gfx.pose().pushPose();
        gfx.pose().translate(wx, wy, 0.0f);
        gfx.pose().scale(WHISPER_SCALE, WHISPER_SCALE, 1.0f);
        gfx.drawString(font, text, 1, 1, argb(150, fade, 0x05080D), false);
        gfx.drawString(font, text, 0, 0, argb(255, fade, col), false);
        gfx.pose().popPose();
    }

    // ==================== HELPERS ====================

    private static void drawSoftText(GuiGraphics gfx, Font font, String text, int x, int y, int rgb, double alpha) {
        gfx.drawString(font, text, x + 1, y + 1, argb(135, alpha, 0x05080D), false);
        gfx.drawString(font, text, x, y, argb(255, alpha, rgb), false);
    }

    private static void drawSoftText(GuiGraphics gfx, Font font, Component text, int x, int y, int rgb, double alpha) {
        gfx.drawString(font, text, x + 1, y + 1, argb(135, alpha, 0x05080D), false);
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

    private static int argb(int alpha255, double factor, int rgb) {
        int a = (int) Math.round(Mth.clamp(alpha255 * factor, 0.0, 255.0));
        return (a << 24) | (rgb & 0xFFFFFF);
    }

    private static final String[] ICON5_WARN        = {"..#..", "..#..", "..#..", ".....", "..#.."};
    private static final String[] ICON5_UP_ARROW    = {"..#..", ".###.", "#.#.#", "..#..", "..#.."};
    private static final String[] ICON5_DOWN_ARROW  = {"..#..", "..#..", "#.#.#", ".###.", "..#.."};
    private static final String[] ICON5_UP_DOUBLE   = {"..#..", ".#.#.", "#.#.#", ".#.#.", "#...#"};
    private static final String[] ICON5_DOWN_DOUBLE = {"#...#", ".#.#.", "#.#.#", ".#.#.", "..#.."};
}
