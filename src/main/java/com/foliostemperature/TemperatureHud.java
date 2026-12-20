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
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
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
 * - 18px avatar with layered, readable expressions (protected face center!)
 * - Twin Cold/Hot bars + readout (C/F) + arrows + translatable scenario
 * - Unique 7x7 silhouettes in 9x9 pills (square=bad/cause, rounded=good/buff)
 * - SMART overflow (top chips with text + compact icon-only pills — kills blind +N!)
 * - 1px depleting bottom timer bar + 1.5s transition pop
 * - Chat-open hover tooltips via ScreenEvent.Render.Post
 * - Priority danger alert overwrite protection + narrow-screen clamping
 */
@EventBusSubscriber(modid = FoliosTemperature.MODID, value = Dist.CLIENT, bus = EventBusSubscriber.Bus.MOD)
public final class TemperatureHud {
    private static final int FACE_SIZE = 16;
    private static final int AVATAR_BOX = 18;
    private static final int GAP_AVATAR_BARS = 3;
    private static final int LINE_OUTER_W = 4;
    private static final int LINE_GAP = 1;
    private static final int BARS_H = 18;
    private static final int BAR_INNER_H = 16;
    private static final int GAP_BARS_TEXT = 5;

    private static final int PILL_SIZE = 9;
    private static final float DESC_SCALE = 0.72f;
    private static final float CHIP_SCALE = 0.66f;
    private static final float WHISPER_SCALE = 0.68f;
    private static final double SIGNIFICANT_RATE = 0.025;
    private static final double URGENT_RATE = 0.20;

    public static final KeyMapping HUD_MODE_KEY = new KeyMapping(
            "foliostemperature.key.cycle_hud",
            InputConstants.Type.KEYSYM,
            InputConstants.UNKNOWN.getValue(),
            "foliostemperature.key.category"
    );

    private static double displayTemp = TemperatureState.NEUTRAL_C;
    private static long lastFrameNanos;
    private static double activeClockSec;
    private static TemperatureState lastShownState = TemperatureState.BALANCED;
    private static double stageBannerUntilSec;

    private static long lastSeenWhisperSeq;
    private static String activeWhisperKey = "";
    private static int activeWhisperColorRgb = 0xDCE4EC;
    private static double activeWhisperStartSec;
    private static boolean activeWhisperPriority;
    private static boolean activeWhisperEasterEgg;

    private static int prevShockTicks;
    private static double shockJoltUntilSec;
    private static int prevCauseFlags;
    private static double secondWindSweepStartSec = -99.0;
    private static final Map<String, Double> chipAppearTimes = new HashMap<>();
    private static final Set<String> activeChipIds = new HashSet<>();
    private static final List<HoverBox> hoverBoxes = new ArrayList<>();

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
    }

    private static void resetClientState() {
        ClientCache.reset();
        displayTemp = TemperatureState.NEUTRAL_C;
        lastFrameNanos = 0L;
        activeClockSec = 0.0;
        lastShownState = TemperatureState.BALANCED;
        stageBannerUntilSec = 0.0;
        lastSeenWhisperSeq = 0L;
        activeWhisperKey = "";
        activeWhisperColorRgb = 0xDCE4EC;
        activeWhisperStartSec = 0.0;
        activeWhisperPriority = false;
        activeWhisperEasterEgg = false;
        prevShockTicks = 0;
        shockJoltUntilSec = 0.0;
        prevCauseFlags = 0;
        secondWindSweepStartSec = -99.0;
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

    private static void onScreenRenderPost(ScreenEvent.Render.Post event) {
        if (!(event.getScreen() instanceof ChatScreen)) return;
        if (!TemperatureConfig.CLIENT.enableHudHoverTooltips.get()) return;
        if (!TemperatureConfig.CLIENT.hudEnabled.get() || hoverBoxes.isEmpty()) return;
        Minecraft mc = Minecraft.getInstance();
        int mx = event.getMouseX();
        int my = event.getMouseY();
        for (HoverBox box : hoverBoxes) {
            if (mx >= box.x() && mx <= box.x() + box.w() && my >= box.y() && my <= box.y() + box.h()) {
                event.getGuiGraphics().renderComponentTooltip(mc.font, box.lines(), mx, my);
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

    private static void render(GuiGraphics gfx, DeltaTracker deltaTracker) {
        Minecraft mc = Minecraft.getInstance();
        hoverBoxes.clear();
        if (mc.player == null || mc.options.hideGui) return;
        if (!TemperatureConfig.CLIENT.hudEnabled.get()) return;
        HudMode mode = TemperatureConfig.CLIENT.hudMode.get();
        if (mode == HudMode.HIDDEN) return;
        if (ClientCache.received && !ClientCache.serverModEnabled) return;
        if (mc.player.isCreative() || mc.player.isSpectator()) return;

        long now = System.nanoTime();
        boolean paused = mc.isPaused();
        double dt = 0.0;
        if (!paused && lastFrameNanos != 0L) {
            dt = Mth.clamp((now - lastFrameNanos) / 1_000_000_000.0, 0.001, 0.1);
        }
        lastFrameNanos = now;
        activeClockSec += dt;

        // Incoming whisper — NEVER let mundane whisper overwrite a live priority danger alert!
        long seq = ClientCache.whisperSeq;
        if (seq != lastSeenWhisperSeq) {
            lastSeenWhisperSeq = seq;
            String incoming = ClientCache.whisperKey;
            boolean incPri = ClientCache.whisperPriority;
            boolean livePriority = activeWhisperPriority && (activeClockSec - activeWhisperStartSec) < 6.0;
            if (incoming != null && !incoming.isEmpty() && (!livePriority || incPri)) {
                activeWhisperKey = incoming;
                activeWhisperColorRgb = ClientCache.whisperColorRgb;
                activeWhisperPriority = incPri;
                activeWhisperEasterEgg = ClientCache.whisperEasterEgg;
                activeWhisperStartSec = activeClockSec;
            }
        }

        // One-shot transition triggers for shock jolt & second wind sweep
        int curShock = ClientCache.shockTicks;
        if (curShock > prevShockTicks + 40) {
            shockJoltUntilSec = activeClockSec + 0.18;
        }
        prevShockTicks = curShock;

        int cf = ClientCache.causeFlags;
        if ((cf & CF_SECOND_WIND) != 0 && (prevCauseFlags & CF_SECOND_WIND) == 0) {
            secondWindSweepStartSec = activeClockSec;
        }
        prevCauseFlags = cf;

        double targetServerTemp = ClientCache.serverBodyTemp;
        if (!Double.isFinite(targetServerTemp)) targetServerTemp = TemperatureState.NEUTRAL_C;
        if (!Double.isFinite(displayTemp)) displayTemp = TemperatureState.NEUTRAL_C;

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
            lastShownState = TemperatureState.fromCelsius(displayTemp);
            stageBannerUntilSec = 0.0;
        } else if (dt > 0.0) {
            displayTemp += (targetServerTemp - displayTemp) * (1.0 - Math.exp(-8.5 * dt));
        }
        displayTemp = Mth.clamp(displayTemp, TemperatureState.MIN_DISPLAY_C - 2.0, TemperatureState.MAX_DISPLAY_C + 2.0);

        TemperatureState state = TemperatureState.fromCelsius(displayTemp);
        if (state != lastShownState) {
            lastShownState = state;
            stageBannerUntilSec = activeClockSec + 3.2;
        }
        boolean bannerActive = activeClockSec < stageBannerUntilSec;

        boolean extremeBlink = TemperatureConfig.CLIENT.enableExtremeHudBlink.get() && state.isDangerPulse();
        boolean blinkOn = extremeBlink && ((((long) (activeClockSec / 0.28)) % 2) == 0);

        double alphaFactor = 1.0;
        double dangerPulse = 0.0;
        if (state.isDangerPulse() || ClientCache.shockTicks > 0) {
            dangerPulse = 0.5 + 0.5 * Math.sin(activeClockSec / 0.16);
            alphaFactor = blinkOn ? 1.0 : (0.78 + 0.22 * dangerPulse);
        } else if (TemperatureConfig.CLIENT.fadeWhenBalanced.get()
                && state == TemperatureState.BALANCED && Math.abs(rate) < 0.015) {
            alphaFactor = 0.84;
        }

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
            case HOTBAR_LEFT -> { avatarX = (sw / 2) - 91 - 96 + xOff; baseY = sh - BARS_H - 2 + yOff; }
            case TOP_LEFT -> { avatarX = 6 + xOff; baseY = 6 + yOff; }
            case TOP_RIGHT -> { avatarX = sw - 96 + xOff; baseY = 6 + yOff; }
            case BOTTOM_LEFT -> { avatarX = 6 + xOff; baseY = sh - BARS_H - 4 + yOff; }
            case BOTTOM_RIGHT -> { avatarX = sw - 96 + xOff; baseY = sh - BARS_H - 4 + yOff; }
            default -> { avatarX = (sw / 2) + 91 + 6 + xOff; baseY = sh - BARS_H - 2 + yOff; }
        }
        // Narrow-screen safety clamp so readout never clips off right edge!
        avatarX = Mth.clamp(avatarX, 2, Math.max(2, sw - 82));
        baseY = Mth.clamp(baseY, 2, Math.max(2, sh - BARS_H - 2));

        int barsX = avatarX + AVATAR_BOX + GAP_AVATAR_BARS;
        int textX = barsX + (LINE_OUTER_W * 2 + LINE_GAP) + GAP_BARS_TEXT;

        int stateRgb = state.getColorRgb();
        boolean isExtreme = state.isDangerPulse()
                || state.ordinal() <= TemperatureState.FREEZING.ordinal()
                || state.ordinal() >= TemperatureState.HEAT_EXHAUSTION.ordinal();
        String scenarioKey = ClientCache.scenarioKey == null ? "" : ClientCache.scenarioKey;
        boolean burningNow = mc.player.isOnFire() || ClientCache.burningNow;

        renderAvatar(gfx, mc, avatarX, baseY, state, stateRgb, dangerPulse, blinkOn, alphaFactor, burningNow, cf);
        renderTwinBars(gfx, barsX, baseY, serverGoal, state, dangerPulse, blinkOn, alphaFactor);
        renderReadout(gfx, mc.font, textX, baseY, state, stateRgb, rate, blinkOn, extremeBlink, alphaFactor,
                bannerActive, isExtreme, mode == HudMode.FULL, scenarioKey);

        // Hover box on main avatar+bars block (for ChatScreen inspection)
        boolean useF = TemperatureConfig.CLIENT.showFahrenheit.get();
        String bodyStr = useF
                ? String.format(Locale.ROOT, "%.1f\u00B0F", TemperatureState.toFahrenheit(displayTemp))
                : String.format(Locale.ROOT, "%.1f\u00B0C", displayTemp);
        String goalStr = useF
                ? String.format(Locale.ROOT, "%.1f\u00B0F", TemperatureState.toFahrenheit(serverGoal))
                : String.format(Locale.ROOT, "%.1f\u00B0C", serverGoal);
        hoverBoxes.add(new HoverBox(avatarX, baseY, 78, BARS_H, List.of(
                Component.translatable(state.getTranslationKey()).withColor(stateRgb),
                Component.literal(bodyStr + " -> " + goalStr).withStyle(ChatFormatting.GRAY),
                scenarioKey.isEmpty() ? Component.empty()
                        : Component.translatable("foliostemperature.scenario." + scenarioKey).withStyle(ChatFormatting.DARK_AQUA)
        )));

        int chipY = topAnchored ? baseY + BARS_H + 3 : baseY - PILL_SIZE - 2;
        int chipRows = 0;
        if (mode == HudMode.FULL && TemperatureConfig.CLIENT.showBuffBadges.get()) {
            chipRows = renderStatusChips(gfx, mc.font, sw, avatarX, chipY, topAnchored, rightAnchored, state, serverGoal, rate, alphaFactor, cf);
        }

        if (mode == HudMode.FULL) {
            int whisperY = topAnchored
                    ? baseY + BARS_H + 3 + chipRows * (PILL_SIZE + 2)
                    : baseY - 10 - chipRows * (PILL_SIZE + 2);
            renderWhisper(gfx, mc.font, sw, avatarX, whisperY);
        }
    }

    // ==================== 1. EXPRESSIVE 18x18 AVATAR (WAVE 10b STRICT LAYERING) ====================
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

        // Layer 1 Motion: Adrenaline holds steady > Active Shiver (31.2..35.0C) > Shock jolt > Still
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

        // Layer 2 Primary Rim Accent
        int rimRgb;
        if (blinkOn) {
            rimRgb = TemperatureState.lerpRgb(stateRgb, 0xFFFFFF, 0.55);
        } else if (burningNow) {
            rimRgb = TemperatureState.lerpRgb(0x6E2010, 0xFF8C2A, 0.55 + 0.45 * Math.sin(activeClockSec / 0.095));
        } else if (ClientCache.shockTicks > 0) {
            int shockRgb = ClientCache.shockSign < 0 ? 0x62C8FF : 0xFF7B38;
            rimRgb = TemperatureState.lerpRgb(0x26303E, shockRgb, 0.5 + 0.5 * dangerPulse);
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

        // Diving porthole brass/aqua corner brackets when submerged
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

        // Layer 3 Single Winning Mood Wash (subtle translucent — face center stays recognizable!)
        if (burningNow) {
            int heatWash = (int) (30 + 22 * Math.sin(activeClockSec / 0.090));
            gfx.fill(fx, fy, fx + FACE_SIZE, fy + FACE_SIZE, argb(heatWash, alpha, 0xFF5A18));
        } else if (state.isAnhidrotic()) {
            int dryRed = (int) (36 + 20 * dangerPulse);
            gfx.fill(fx, fy, fx + FACE_SIZE, fy + FACE_SIZE, argb(dryRed, alpha, 0xE62E2E));
        } else if (displayTemp < 31.2) {
            gfx.fill(fx, fy, fx + FACE_SIZE, fy + FACE_SIZE, argb(46, alpha, 0x9CD8FF));
        } else if (ClientCache.inSwim) {
            double depthTint = Mth.clamp(ClientCache.waterDepth / 26.0, 0.0, 1.0);
            int wRgb = aquifer ? 0x243B5C : (hydro ? 0x2A787A : 0x2A80A8);
            gfx.fill(fx, fy, fx + FACE_SIZE, fy + FACE_SIZE, argb((int) (22 + 34 * depthTint), alpha, wRgb));
        } else if (displayTemp < 35.0) {
            double coldFrac = Mth.clamp((35.0 - displayTemp) / 4.0, 0.0, 1.0);
            gfx.fill(fx, fy, fx + FACE_SIZE, fy + FACE_SIZE, argb((int) (14 + 26 * coldFrac), alpha, 0x4DA8FF));
        } else if (displayTemp >= 38.4) {
            double hotFrac = Mth.clamp((displayTemp - 38.4) / 2.4, 0.0, 1.0);
            gfx.fill(fx, fy, fx + FACE_SIZE, fy + FACE_SIZE, argb((int) (14 + 24 * hotFrac + 8 * dangerPulse), alpha, 0xFF4B2B));
        } else if (sauna || ClientCache.inHotSpring) {
            gfx.fill(fx, fy, fx + FACE_SIZE, fy + FACE_SIZE, argb(18, alpha, 0xFFC0A0));
        }

        // Second Wind one-shot upward mint shimmer sweep
        double swElapsed = activeClockSec - secondWindSweepStartSec;
        if (swElapsed >= 0.0 && swElapsed < 0.65) {
            int sy = fy + FACE_SIZE - 1 - (int) ((swElapsed / 0.65) * FACE_SIZE);
            gfx.fill(fx, sy, fx + FACE_SIZE, sy + 1, argb((int) (180 * (1.0 - swElapsed / 0.65)), alpha, 0xA8FFDE));
        }

        // Sun-shade brim shadow / Sun-armor diagonal glint
        if (ClientCache.armorStatus == 6 && !ClientCache.inSwim) {
            gfx.fill(fx, fy, fx + FACE_SIZE, fy + 2, argb(72, alpha, 0x101812));
        } else if (sunArmor) {
            int gStep = (int) (((long) (activeClockSec / 0.22)) % 12);
            if (gStep < 6) {
                gfx.fill(fx + 10 + (gStep / 2), fy + (gStep / 3), fx + 12 + (gStep / 2), fy + 1 + (gStep / 3), argb(165, alpha, 0xFFF2A8));
            }
        }

        // Subtle warm/soul bottom edge glow
        if (soulCool && !ClientCache.inSwim) {
            gfx.fill(fx + 2, fy + FACE_SIZE - 1, fx + FACE_SIZE - 2, fy + FACE_SIZE, argb(115, alpha, 0x5EE8FF));
        } else if (hotMeal && displayTemp < 37.8 && !ClientCache.inSwim) {
            gfx.fill(fx + 3, fy + FACE_SIZE - 1, fx + FACE_SIZE - 3, fy + FACE_SIZE, argb(105, alpha, 0xFFB058));
        }

        // Frost corners (<36C)
        if (displayTemp < 36.0 && !ClientCache.inSwim) {
            double frost = Mth.clamp((36.0 - displayTemp) / 5.0, 0.0, 1.0);
            int frostCol = argb((int) (115 + 120 * frost), alpha, 0xDCF5FF);
            int frostDim = argb((int) (75 + 90 * frost), alpha, 0x8AD4FF);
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
        }

        // Layer 4: Max 2 clean edge particle layers (face center protected!)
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

        if (edgeLayers < 2 && state.isAnhidrotic()) {
            int rise = (int) (((long) (activeClockSec / 0.240)) % 5);
            gfx.fill(fx + 3 + (rise % 2), fy + 1 - Math.min(rise, 2), fx + 4 + (rise % 2), fy + 2 - Math.min(rise, 2),
                    argb(215 - rise * 35, alpha, 0xFFB84D));
            edgeLayers++;
        } else if (edgeLayers < 2 && displayTemp >= (ClientCache.acclimation > 0.35 ? 38.85 : 39.2)) {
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

    // ==================== 2. TWIN THIN COLD / HOT BARS ====================
    private static void renderTwinBars(GuiGraphics gfx, int bx, int by, double serverGoal,
                                       TemperatureState state, double dangerPulse, boolean blinkOn, double alpha) {
        int coldX = bx;
        int hotX = bx + LINE_OUTER_W + LINE_GAP;

        double coldFrac = Mth.clamp((TemperatureState.NEUTRAL_C - displayTemp)
                / (TemperatureState.NEUTRAL_C - TemperatureState.MIN_DISPLAY_C), 0.0, 1.0);
        double hotFrac = Mth.clamp((displayTemp - TemperatureState.NEUTRAL_C)
                / (TemperatureState.MAX_DISPLAY_C - TemperatureState.NEUTRAL_C), 0.0, 1.0);

        boolean isBalanced = state == TemperatureState.BALANCED;
        boolean coldDanger = state.isDangerPulse() && displayTemp < TemperatureState.NEUTRAL_C;
        boolean hotDanger = state.isDangerPulse() && displayTemp > TemperatureState.NEUTRAL_C;

        int coldBorder = argb((coldDanger && blinkOn) ? 255 : (coldDanger ? 215 : 155), alpha,
                coldDanger ? (blinkOn ? 0xFFFFFF : TemperatureState.lerpRgb(0x1B2B3C, 0x8EDBFF, 0.55 * dangerPulse)) : 0x1A2633);
        int hotBorder = argb((hotDanger && blinkOn) ? 255 : (hotDanger ? 215 : 155), alpha,
                hotDanger ? (blinkOn ? 0xFFFFFF : TemperatureState.lerpRgb(0x36201B, 0xFF5A42, 0.55 * dangerPulse)) : 0x2E1E1B);

        drawThinSlot(gfx, coldX, by, LINE_OUTER_W, BARS_H, coldBorder, argb(170, alpha, 0x101A26));
        drawThinSlot(gfx, hotX, by, LINE_OUTER_W, BARS_H, hotBorder, argb(170, alpha, 0x1E1311));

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
            gfx.fill(coldX + 1, by + BARS_H - 3, coldX + 3, by + BARS_H - 1, argb(225, alpha, 0x3AD46B));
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
            gfx.fill(hotX + 1, by + BARS_H - 3, hotX + 3, by + BARS_H - 1, argb(225, alpha, 0x3AD46B));
        }

        if (TemperatureConfig.CLIENT.showTargetPip.get() && Math.abs(serverGoal - displayTemp) >= 0.4) {
            if (serverGoal < 36.6) {
                double gf = Mth.clamp((TemperatureState.NEUTRAL_C - serverGoal)
                        / (TemperatureState.NEUTRAL_C - TemperatureState.MIN_DISPLAY_C), 0.0, 1.0);
                int gy = by + BARS_H - 2 - Math.round((float) (gf * (BAR_INNER_H - 1)));
                gfx.fill(coldX + 1, gy, coldX + 3, gy + 1, argb(200, alpha, 0xFFFFFF));
            } else if (serverGoal > 37.4) {
                double gf = Mth.clamp((serverGoal - TemperatureState.NEUTRAL_C)
                        / (TemperatureState.MAX_DISPLAY_C - TemperatureState.NEUTRAL_C), 0.0, 1.0);
                int gy = by + BARS_H - 2 - Math.round((float) (gf * (BAR_INNER_H - 1)));
                gfx.fill(hotX + 1, gy, hotX + 3, gy + 1, argb(200, alpha, 0xFFFFFF));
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

    // ==================== 3. TEMP READOUT (°C / °F) + ARROWS + SCENARIO ====================
    private static void renderReadout(GuiGraphics gfx, Font font, int tx, int baseY, TemperatureState state,
                                      int stateRgb, double rate, boolean blinkOn, boolean extremeBlink,
                                      double alpha, boolean banner, boolean isExtreme, boolean showSubLabel,
                                      String scenarioKey) {
        int nextY = showSubLabel ? baseY + 1 : baseY + 5;

        if (TemperatureConfig.CLIENT.showCelsius.get()) {
            boolean useF = TemperatureConfig.CLIENT.showFahrenheit.get();
            String temp = useF
                    ? String.format(Locale.ROOT, "%.1f\u00B0F", TemperatureState.toFahrenheit(displayTemp))
                    : String.format(Locale.ROOT, "%.1f\u00B0C", displayTemp);
            int tempRgb = blinkOn
                    ? TemperatureState.lerpRgb(stateRgb, 0xFFFFFF, 0.75)
                    : (state.isComfortable()
                    ? 0xFFFFFF
                    : TemperatureState.lerpRgb(0xFFFFFF, stateRgb, isExtreme ? 0.50 : 0.28));
            drawSoftText(gfx, font, temp, tx, nextY, tempRgb, alpha);

            int afterX = tx + font.width(temp) + 3;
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

        if (!showSubLabel) return;

        boolean showStage = isExtreme || banner || TemperatureConfig.CLIENT.alwaysShowStageName.get();
        boolean hasScenario = TemperatureConfig.CLIENT.showScenarioTag.get() && !scenarioKey.isEmpty();

        Component label;
        int labelRgb;
        if (showStage || !hasScenario) {
            label = Component.translatable(state.getHudTranslationKey());
            labelRgb = blinkOn ? 0xFFFFFF
                    : ((isExtreme || banner) ? TemperatureState.lerpRgb(stateRgb, 0xFFFFFF, 0.28) : 0xCED6DE);
        } else {
            label = Component.translatable("foliostemperature.scenario." + scenarioKey);
            labelRgb = 0xCED6DE;
        }

        gfx.pose().pushPose();
        gfx.pose().translate(tx, nextY, 0.0f);
        gfx.pose().scale(DESC_SCALE, DESC_SCALE, 1.0f);
        drawSoftText(gfx, font, label, 0, 0, labelRgb, alpha);
        gfx.pose().popPose();
    }

    private static void drawArrow(GuiGraphics gfx, int x, int y, boolean up, boolean urgent, int rgb, double alpha) {
        String[] mask = up
                ? (urgent ? ICON5_UP_DOUBLE : ICON5_UP_ARROW)
                : (urgent ? ICON5_DOWN_DOUBLE : ICON5_DOWN_ARROW);
        drawMask5(gfx, x + 1, y + 1, mask, argb(120, alpha, 0x05080D));
        drawMask5(gfx, x, y, mask, argb(245, alpha, rgb));
    }

    // ==================== 4. WAVE 10 SMART CHIPS + UNIQUE 7x7 SILHOUETTES ====================
    private static String tr(String key) {
        return Component.translatable("foliostemperature.chip." + key).getString();
    }

    private static String formatSec(int ticks) {
        int sec = Math.max(0, ticks / 20);
        return sec >= 60 ? (sec / 60) + "m" + String.format(Locale.ROOT, "%02d", sec % 60) + "s" : sec + "s";
    }

    private static int renderStatusChips(GuiGraphics gfx, Font font, int sw, int startX, int y,
                                         boolean topAnchored, boolean rightAnchored,
                                         TemperatureState state, double serverGoal, double rate, double alpha, int cf) {
        List<StatusChip> chips = new ArrayList<>(12);
        boolean exact = TemperatureConfig.CLIENT.enableExactDrainMetrics.get();
        boolean activelyCooling = serverGoal <= 37.8 && rate < -0.02;
        boolean suppressColdDrain = ClientCache.warmingSuppressesDrain;
        int comfort = ClientCache.comfortType;
        boolean dangerous = ClientCache.burningNow || state.isAnhidrotic()
                || state == TemperatureState.CRITICAL_HYPOTHERMIA || state == TemperatureState.SEVERE_HYPOTHERMIA;
        boolean cozyHearth = (comfort == 3 || comfort == 4) && ClientCache.comfortTicks > 0 && !dangerous;
        double acclim = ClientCache.acclimation;
        double sweatStart = acclim > 0.35 ? 38.85 : 39.2;
        int wetPct = (int) Math.round(Mth.clamp(ClientCache.wetness, 0.0, 1.0) * 100.0);

        // P0: Lethal / Shock
        if (ClientCache.periodicDamageEnabled
                && (state == TemperatureState.CRITICAL_HYPOTHERMIA
                || (state == TemperatureState.CRITICAL_HYPERTHERMIA && !ClientCache.fireResActive))) {
            chips.add(new StatusChip("hurt", 0, true, I7_SKULL, 0xFF4C5E, 0xFFB0B8, tr("hurt"), -1,
                    tr("hurt"), "Seek immediate shelter, fire, or cooling water."));
        }
        if (ClientCache.shockTicks > 0) {
            int col = ClientCache.shockSign < 0 ? 0x62C8FF : 0xFF8C42;
            chips.add(new StatusChip("shock", 0, true, I7_BOLT, col, 0xFFE8C8, tr("shock"),
                    Mth.clamp(ClientCache.shockTicks / 560.0, 0.0, 1.0),
                    tr("shock"), "Sudden climate shift (" + formatSec(ClientCache.shockTicks) + ")."));
        }

        // P1: Active Cause Badges (MERGED Wet Chill + Wet%!)
        boolean wetCauseShown = false;
        if ((cf & CF_WET_CHILL) != 0 && !ClientCache.inSwim) {
            wetCauseShown = true;
            String wt = TemperatureConfig.CLIENT.enableWetnessChip.get() ? (wetPct + "%") : tr("wet");
            chips.add(new StatusChip("wet_chill", 1, true, I7_WET_CHILL, 0x6ED4FF, 0xCCE8FF, wt, wetPct / 100.0,
                    "Wet Chill (" + wetPct + "%)", "Dry off near fire, sun, or indoors."));
        }
        if ((cf & CF_AQUIFER) != 0) {
            chips.add(new StatusChip("aquifer", 1, true, I7_AQUIFER, 0x72A8E8, 0xD2E8FF, tr("aquifer"), -1,
                    "Flooded Cave", "Dark cold underground water. Surface or gear up."));
        } else if ((cf & CF_DEEP_DIVE) != 0) {
            chips.add(new StatusChip("deep_dive", 1, true, I7_DEEP_WAVE, 0x58C4F0, 0xC8F0FF, tr("deep"), -1,
                    "Deep Ocean (" + ClientCache.waterDepth + "m)", "Surface, wear diving gear, or find magma vents."));
        }
        if ((cf & CF_SUN_ARMOR) != 0) {
            chips.add(new StatusChip("sun_armor", 1, true, I7_SUN_ARMOR, 0xFFA23E, 0xFFE2B8, tr("sun_gear"), -1,
                    "Sun-Heated Armor", "Step into shade/water or remove metal armor."));
        }
        if ((cf & CF_WIND_CHILL) != 0) {
            chips.add(new StatusChip("wind_chill", 1, true, I7_WIND, 0x9CD8FF, 0xD8F0FF, tr("wind"), -1,
                    "Wind Chill", "Duck behind a windward wall or crouch."));
        }
        if (ClientCache.stuffyLevel > 55) {
            boolean needVent = ClientCache.stuffyLevel > 72;
            chips.add(new StatusChip("stuffy", 1, true, I7_SMOKE, needVent ? 0xFFB86E : 0xC0CCD8, 0xFFE8D0,
                    needVent ? tr("vent") : tr("stuffy"), ClientCache.stuffyLevel / 100.0,
                    needVent ? "Stuffy Room!" : "Room Warming Up", "Open a door, window, trapdoor, or copper grate."));
        }

        // P2: Soft Escalation Friction & Drains
        if (displayTemp < 32.8 || displayTemp >= 40.8) {
            chips.add(new StatusChip("low_heal", 2, true, I7_BROKEN_HEART, 0xF05868, 0xFFC2CA,
                    exact ? "-50%" : tr("low_heal"), -1, "Reduced Regen (-50%)", "Natural regeneration is halved."));
        }
        if ((cf & CF_STIFF_FINGERS) != 0) {
            String m = ClientCache.escalationStage >= 3 ? "-20%" : "-10%";
            chips.add(new StatusChip("stiff", 2, true, I7_PICKAXE, 0x8ED0FF, 0xD8ECFF, m, -1,
                    "Stiff Fingers (" + m + " Mine)", "Warm hands by a fire or fight through it."));
        }
        if ((cf & CF_APPETITE_LOSS) != 0) {
            chips.add(new StatusChip("appetite", 2, true, I7_APPETITE, 0xF08C58, 0xFFE0C8, "-15%", -1,
                    "Heat Appetite Loss", "Eat melons, berries, soups, or drink water."));
        }
        if (state.isColdStress() && !suppressColdDrain && !cozyHearth) {
            double cdFactor = Mth.clamp(ClientCache.coldDrainFactor, 0.70, 1.0);
            int sec = ClientCache.escalationStage >= 3 ? (int) Math.round(14.3 / cdFactor) : (int) Math.round(20.0 / cdFactor);
            chips.add(new StatusChip("hunger_cold", 2, true, I7_DRUMSTICK, 0xC97A4A, 0xF5D8B8,
                    exact ? ("-1/" + sec + "s") : tr("hunger"), -1, "Cold Energy Drain", "Warm up to stop extra hunger loss."));
        } else if (displayTemp >= sweatStart && !activelyCooling && !state.isAnhidrotic()) {
            String drain = !exact ? tr("hunger") : (ClientCache.escalationStage >= 5 ? "-1/25s" : "-1/33s");
            chips.add(new StatusChip("hunger_hot", 2, true, I7_DRUMSTICK, 0xC97A4A, 0xF5D8B8, drain, -1,
                    "Sweating Drain", "Cool down in shade, water, or with drinks."));
            if (ClientCache.thirstLoaded && !ClientCache.fireResActive) {
                chips.add(new StatusChip("thirst", 2, true, I7_DROP_HOLLOW, 0x5CC8FF, 0xCCF0FF, tr("thirst"), -1,
                        "Heat Thirst", "Drink water or seek shade."));
            }
        }
        if (state.ordinal() <= TemperatureState.HYPOTHERMIA.ordinal() && ClientCache.escalationStage >= 2 && !suppressColdDrain) {
            chips.add(new StatusChip("slow", 2, true, I7_BOOT, 0x7BC4FF, 0xD4ECFF, tr("slow"), -1,
                    "Slowed by Cold", "Get warm by fire or indoors."));
        } else if (ClientCache.escalationStage >= 5) {
            chips.add(new StatusChip("weak", 2, true, I7_SWORD, 0xFFA25A, 0xFFE2BE, tr("weak"), -1,
                    "Heat Weakness", "Cool off immediately."));
        }

        // P3: Hero Buffs & Environment Perks
        if ((cf & CF_ADRENALINE) != 0) {
            chips.add(new StatusChip("adrenaline", 3, false, I7_CHEVRONS, 0xFFC242, 0xFFF0B8, tr("rush"), -1,
                    "Adrenaline Rush", "Combat suppresses stiff cold fingers temporarily."));
        }
        if ((cf & CF_SECOND_WIND) != 0) {
            chips.add(new StatusChip("second_wind", 3, false, I7_WING, 0x7CE8C0, 0xDCFFF2, tr("second_wind"), -1,
                    "Second Wind (+8% Spd)", "Brief recovery burst."));
        }
        if ((cf & CF_HYDRO_VENT) != 0) {
            chips.add(new StatusChip("hydro", 3, false, I7_VENT, 0x7CE8DE, 0xFFE2BA, tr("vent_warm"), -1,
                    "Hydrothermal Vent", "Magma bubble column warms deep water."));
        }
        if ((cf & CF_SAUNA) != 0) {
            chips.add(new StatusChip("sauna", 3, false, I7_SAUNA, 0xF5D8B8, 0xFFF2DC, tr("sauna"), -1,
                    "Steam Sauna", "Dries gear gently and clears thermal shock."));
        } else if ((cf & CF_SPA) != 0 || ClientCache.inHotSpring) {
            chips.add(new StatusChip("spa", 3, false, I7_SPA, 0x7CE0E8, 0xFFECC8, tr("hot_spring"), -1,
                    "Hot Spring Spa", "Cozy warm bath clears chill and shock."));
        }
        if ((cf & CF_SOUL_COOL) != 0) {
            chips.add(new StatusChip("soul_ac", 3, false, I7_SOUL_FLAME, 0x5EE8FF, 0xD2F8FF, tr("soul_ac"), -1,
                    "Soul Cooling", "Eerie blue flame cools hot air."));
        }
        if ((cf & CF_RESIDUAL_WARM) != 0) {
            chips.add(new StatusChip("res_warm", 3, false, I7_EMBER, 0xFFB058, 0xFFE8C8, tr("res_warm"),
                    Mth.clamp(ClientCache.residualTicks / 400.0, 0.0, 1.0),
                    "Residual Warmth", "Lingering warmth (" + formatSec(ClientCache.residualTicks) + ")."));
        } else if ((cf & CF_RESIDUAL_COOL) != 0) {
            chips.add(new StatusChip("res_cool", 3, false, I7_CRYSTAL, 0x7CE0FF, 0xDCF6FF, tr("res_cool"),
                    Mth.clamp(ClientCache.residualTicks / 300.0, 0.0, 1.0),
                    "Residual Coolth", "Lingering shade coolth (" + formatSec(ClientCache.residualTicks) + ")."));
        }
        if (ClientCache.huddleActive) {
            chips.add(new StatusChip("huddle", 3, false, I7_CAMPFIRE, 0xFFA85C, 0xFFE2BC, tr("huddle"), -1,
                    "Campfire Huddle", "Faster recovery beside company."));
        }
        if (ClientCache.freshAirTicks > 0 && ClientCache.stuffyLevel <= 55) {
            chips.add(new StatusChip("fresh_air", 3, false, I7_BREEZE, 0x86ECE2, 0xD4FFF9, tr("fresh_air"), -1,
                    "Fresh Air", "Vented room bonus."));
        }
        if (ClientCache.alcoholTicks > 0) {
            chips.add(new StatusChip("tipsy", 3, true, I7_MUG, 0xE89EFF, 0xF5DCFF, tr("tipsy"), -1,
                    "Tipsy", "False warmth — loses heat faster in cold!"));
        }
        if (ClientCache.fireResActive && displayTemp >= 37.6) {
            chips.add(new StatusChip("ward", 3, false, I7_DIAMOND_SHIELD, 0xFF9436, 0xFFD8A8, tr("ward"), -1,
                    "Fire Resistance", "Caps heat stress safely."));
        } else if (ClientCache.conduitActive) {
            chips.add(new StatusChip("calm", 3, false, I7_DIAMOND_SHIELD, 0x5CE0FF, 0xCCF8FF, tr("calm"), -1,
                    "Conduit Power", "Stabilizes underwater temperature."));
        }

        // P4: Home / Rested / Gear / Food (MERGED to eliminate duplicates!)
        if ((cf & CF_RESTED) != 0) {
            chips.add(new StatusChip("rested", 4, false, I7_CABIN, 0xFFD478, 0xFFF2C8,
                    tr("rested_home"), Mth.clamp(ClientCache.restedTicks / (double) Math.max(1, ClientCache.restedMaxTicks), 0.0, 1.0),
                    "Rested (" + formatSec(ClientCache.restedTicks) + ")", "-15% hunger exhaustion & +5% mining speed."));
        } else if (!dangerous && !state.isColdStress() && ClientCache.stuffyLevel <= 72) {
            if (ClientCache.homeHearth) {
                chips.add(new StatusChip("home", 4, false, I7_CABIN, 0xFFC25E, 0xFFE8B8, tr("home"), -1,
                        "Home Hearth (" + ClientCache.comfortScore + "/11)", "Gentle cozy regen & warmth."));
            } else if ((comfort == 1 || cozyHearth) && ClientCache.comfortTicks > 0) {
                chips.add(new StatusChip("regen", 4, false, I7_HEART, 0xFF8A5C, 0xFFD8B8,
                        exact ? "+1HP/4s" : tr("regen"),
                        Mth.clamp(ClientCache.comfortTicks / (double) Math.max(1, ClientCache.comfortMaxTicks), 0.0, 1.0),
                        "Hearth Warmth", "Gentle healing while cozy."));
            } else if (comfort == 2 && ClientCache.comfortTicks > 0) {
                chips.add(new StatusChip("fresh", 4, false, I7_BREEZE, 0x52E8D0, 0xC8FFF6, tr("fresh"), -1,
                        "Refreshed (+8% Spd)", "Recovered from heat stress."));
            } else if (ClientCache.comfortStreakActive) {
                chips.add(new StatusChip("thriving", 4, false, I7_STAR, 0x7EE89E, 0xDCFFE4, tr("thriving"), -1,
                        "Thriving", "Balanced streak reduces hunger drain."));
            } else if (ClientCache.bedWarmthTicks > 0) {
                chips.add(new StatusChip("bed_warm", 4, false, I7_BED, 0xF0B0A8, 0xFFE2DC, tr("rested"), -1,
                        "Bed Warmth", "Woke up warm and dry."));
            }
        }

        int armorStatus = ClientCache.armorStatus;
        if (armorStatus == 8) chips.add(new StatusChip("diving", 4, false, I7_DIVE_HELM, 0xD2A868, 0xC8F4FF, tr("diving"), -1,
                "Diving Suit", "Insulates against deep ocean cold."));
        else if (armorStatus == 1) chips.add(new StatusChip("insulated", 4, false, I7_TUNIC, 0xC99862, 0xF5E0C2, tr("insulated"), -1,
                "Insulated Gear", "Buffers cold wind & air (weaker wet)."));
        else if (armorStatus == 3) chips.add(new StatusChip("nether_ward", 4, false, I7_DIAMOND_SHIELD, 0xB88CE8, 0xE6D8FF, tr("nether_ward"), -1,
                "Nether Ward", "Resists Nether & lava heat."));
        else if (armorStatus == 4) chips.add(new StatusChip("frost_gear", 4, false, I7_CRYSTAL, 0x7ED8FF, 0xD8F4FF, tr("frost_gear"), -1,
                "Frost Gear", "Stays cool in heat."));
        else if (armorStatus == 5) chips.add(new StatusChip("heat_gear", 4, false, I7_SUN, 0xF0B85A, 0xFFECC8, tr("heat_gear"), -1,
                "Heat Gear", "Cools desert & badlands heat."));
        else if (armorStatus == 6) chips.add(new StatusChip("sun_shade", 4, false, I7_HAT, 0x92E2A0, 0xDCFFE4, tr("sun_shade"), -1,
                "Sun Shade", "Blocks harsh overhead sunlight."));
        else if (armorStatus == 7) chips.add(new StatusChip("soggy", 4, true, I7_SOGGY_BOX, 0x8CA2B8, 0xD4E2EE, tr("soggy"), -1,
                "Soggy Cardboard!", "Dry off — wet cardboard chills you!"));

        if (Math.abs(acclim) >= 0.45) {
            boolean cold = acclim < 0;
            chips.add(new StatusChip("acclim", 4, false, cold ? I7_THERM_DOWN : I7_THERM_UP,
                    cold ? 0x8CE0FF : 0xFFC25C, cold ? 0xDAF4FF : 0xFFECC8,
                    tr(cold ? "cold_hardy" : "heat_hardy"), -1,
                    cold ? "Cold-Hardy" : "Heat-Hardy", "Adapted to climate over time."));
        }

        if (!wetCauseShown && TemperatureConfig.CLIENT.enableWetnessChip.get() && wetPct >= 15 && !ClientCache.inSwim) {
            chips.add(new StatusChip("wet_pct", 4, false, I7_DROP_FULL, 0x52B4FF, 0xCCE8FF, wetPct + "%", wetPct / 100.0,
                    "Wet (" + wetPct + "%)", "Evaporating moisture cools you."));
        }

        // Unified food/meal slot (HotMeal > FoodBuff > Meal)
        int foodKind = ClientCache.foodBuffKind;
        if ((cf & CF_HOT_MEAL_FRESH) != 0) {
            chips.add(new StatusChip("hot_meal", 4, false, I7_HOT_BOWL, 0xFFB85E, 0xFFF0C8, tr("hot_meal"),
                    Mth.clamp(ClientCache.mealTicks / 3600.0, 0.0, 1.0),
                    "Fresh Hot Meal (" + formatSec(ClientCache.mealTicks) + ")", "+0.9C cold cushion (never overheats)."));
        } else if (foodKind > 0 && ClientCache.foodBuffTicks > 0) {
            String fKey = switch (foodKind) {
                case 1 -> "hot";
                case 2, 5 -> "cool";
                case 4 -> "spicy";
                default -> "meal";
            };
            String[] fIcon = foodKind == 4 ? I7_SPICY : (foodKind == 2 || foodKind == 5 ? I7_COOL_GLASS : I7_HOT_BOWL);
            int fCol = (foodKind == 2 || foodKind == 5) ? 0x5CE0FF : (foodKind == 4 ? 0xF06842 : 0xF0B85A);
            chips.add(new StatusChip("food_" + fKey, 4, false, fIcon, fCol, 0xF5E6CC, tr(fKey),
                    Mth.clamp(ClientCache.foodBuffTicks / (double) Math.max(1, ClientCache.foodBuffMaxTicks), 0.0, 1.0),
                    tr(fKey) + " (" + formatSec(ClientCache.foodBuffTicks) + ")", "Active food/drink thermal effect."));
        } else if (ClientCache.mealTicks > 0) {
            chips.add(new StatusChip("meal", 4, false, I7_PLAIN_BOWL, 0xE8C48C, 0xF5E6CC, tr("meal"),
                    Mth.clamp(ClientCache.mealTicks / 520.0, 0.0, 1.0),
                    "Hearty Meal", "Mild cold comfort."));
        }

        if (chips.isEmpty()) {
            activeChipIds.clear();
            chipAppearTimes.clear();
            return 0;
        }

        chips.sort(Comparator.comparingInt(StatusChip::priority));

        // Update transition appear timestamps (1.5s gentle pop!)
        Set<String> nowIds = new HashSet<>();
        for (StatusChip c : chips) {
            nowIds.add(c.id());
            if (!activeChipIds.contains(c.id())) {
                chipAppearTimes.put(c.id(), activeClockSec);
            }
        }
        chipAppearTimes.keySet().retainAll(nowIds);
        activeChipIds.clear();
        activeChipIds.addAll(nowIds);

        HudChipStyle style = TemperatureConfig.CLIENT.hudChipStyle.get();
        int maxText = switch (style) {
            case ICONS_ONLY -> 0;
            case FULL_TEXT -> chips.size();
            case COMPACT -> 3;
            default -> 2; // SMART: 2 urgent text chips + up to 6 icon-only pills!
        };
        int maxIconOverflow = (style == HudChipStyle.COMPACT) ? 0 : (style == HudChipStyle.ICONS_ONLY ? 9 : 6);

        int shownTotal = Math.min(chips.size(), maxText + maxIconOverflow);
        int overflow = chips.size() - shownTotal;
        String overflowText = overflow > 0 ? "+" + overflow : "";

        // Compute width for single-row styles
        int rowW = 0;
        if (style != HudChipStyle.FULL_TEXT) {
            for (int i = 0; i < shownTotal; i++) {
                boolean withText = i < maxText;
                rowW += withText ? (PILL_SIZE + 2 + Math.round(font.width(chips.get(i).text()) * CHIP_SCALE)) : PILL_SIZE;
                if (i < shownTotal - 1) rowW += 3;
            }
            if (overflow > 0) rowW += 3 + Math.round(font.width(overflowText) * CHIP_SCALE);
        }

        int x = rightAnchored && (startX + rowW > sw - 4) ? Math.max(2, sw - 4 - rowW) : Math.min(startX, Math.max(2, sw - 4 - rowW));
        int curY = y;
        int rowsUsed = 1;

        for (int i = 0; i < shownTotal; i++) {
            StatusChip chip = chips.get(i);
            boolean withText = i < maxText;
            int chipW = withText ? (PILL_SIZE + 2 + Math.round(font.width(chip.text()) * CHIP_SCALE)) : PILL_SIZE;

            if (style == HudChipStyle.FULL_TEXT && i > 0 && x + chipW > sw - 4) {
                x = Math.min(startX, Math.max(2, sw - 4 - chipW));
                curY += topAnchored ? (PILL_SIZE + 2) : -(PILL_SIZE + 2);
                rowsUsed++;
                if (rowsUsed >= 2 && i < shownTotal - 1) break;
            }

            double age = activeClockSec - chipAppearTimes.getOrDefault(chip.id(), -10.0);
            boolean popping = age >= 0.0 && age < 1.5;
            int drawY = curY - (age >= 0.0 && age < 0.25 ? 1 : 0);

            int borderRgb = popping
                    ? TemperatureState.lerpRgb(chip.iconRgb(), 0xFFFFFF, 0.45)
                    : (chip.negative() ? TemperatureState.lerpRgb(0x3A2024, chip.iconRgb(), 0.45)
                    : TemperatureState.lerpRgb(0x28342E, chip.iconRgb(), 0.35));
            int bgCol = argb(popping ? 175 : 130, alpha, 0x0D131C);
            int brdCol = argb(popping ? 245 : 185, alpha, borderRgb);

            // Color-blind-safe shape grammar: SQUARE = debuff/cause, ROUNDED = buff/reward
            if (chip.negative()) {
                gfx.fill(x, drawY, x + PILL_SIZE, drawY + PILL_SIZE, brdCol);
                gfx.fill(x + 1, drawY + 1, x + PILL_SIZE - 1, drawY + PILL_SIZE - 1, bgCol);
            } else {
                gfx.fill(x + 1, drawY, x + PILL_SIZE - 1, drawY + PILL_SIZE, brdCol);
                gfx.fill(x, drawY + 1, x + PILL_SIZE, drawY + PILL_SIZE - 1, brdCol);
                gfx.fill(x + 1, drawY + 1, x + PILL_SIZE - 1, drawY + PILL_SIZE - 1, bgCol);
            }

            drawMask7(gfx, x + 1, drawY + 1, chip.icon(), argb(255, alpha, chip.iconRgb()));

            // 1px bottom depleting progress bar for timed buffs/statuses
            if (chip.progress() >= 0.0) {
                int barW = Math.max(1, (int) Math.round(Mth.clamp(chip.progress(), 0.0, 1.0) * (PILL_SIZE - 2)));
                gfx.fill(x + 1, drawY + PILL_SIZE - 1, x + 1 + barW, drawY + PILL_SIZE, argb(225, alpha, chip.iconRgb()));
            }

            if (withText) {
                gfx.pose().pushPose();
                gfx.pose().translate(x + PILL_SIZE + 1.5f, drawY + 2.0f, 0.0f);
                gfx.pose().scale(CHIP_SCALE, CHIP_SCALE, 1.0f);
                drawSoftText(gfx, font, chip.text(), 0, 0, chip.accentRgb(), alpha);
                gfx.pose().popPose();
            }

            hoverBoxes.add(new HoverBox(x, drawY, chipW, PILL_SIZE, List.of(
                    Component.literal(chip.tooltipTitle()).withColor(chip.iconRgb()),
                    Component.literal(chip.tooltipHint()).withStyle(ChatFormatting.GRAY)
            )));

            x += chipW + 3;
        }

        if (overflow > 0) {
            gfx.pose().pushPose();
            gfx.pose().translate(x, curY + 2.0f, 0.0f);
            gfx.pose().scale(CHIP_SCALE, CHIP_SCALE, 1.0f);
            drawSoftText(gfx, font, overflowText, 0, 0, 0xA8B8C8, alpha);
            gfx.pose().popPose();
        }
        return rowsUsed;
    }

    // ==================== 5. WHISPERS ====================
    private static void renderWhisper(GuiGraphics gfx, Font font, int sw, int x, int y) {
        WhisperMode mode = TemperatureConfig.CLIENT.whisperMode.get();
        if (mode == WhisperMode.OFF) return;
        if (mode == WhisperMode.IMPORTANT_ONLY && !activeWhisperPriority) return;
        if (activeWhisperEasterEgg && !TemperatureConfig.CLIENT.enableEasterEggs.get()) return;
        if (activeWhisperKey.isEmpty()) return;

        double elapsed = activeClockSec - activeWhisperStartSec;
        double dur = activeWhisperPriority ? 6.0 : 4.2;
        if (elapsed >= dur || elapsed < 0.0) return;
        double fade = Math.min(Mth.clamp(elapsed / 0.2, 0.0, 1.0), Mth.clamp(dur - elapsed, 0.0, 1.0));
        if (fade <= 0.02) return;

        Component text = Component.translatable(activeWhisperKey);
        int scaledW = Math.round(font.width(text) * WHISPER_SCALE);
        int wx = (x + scaledW <= sw - 4) ? x : Math.max(2, sw - 4 - scaledW);

        gfx.pose().pushPose();
        gfx.pose().translate(wx, y, 0.0f);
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

    private static void drawMask7(GuiGraphics gfx, int x, int y, String[] shape, int argbCol) {
        for (int row = 0; row < 7; row++) {
            String line = shape[row];
            for (int col = 0; col < 7; col++) {
                if (line.charAt(col) == '#') gfx.fill(x + col, y + row, x + col + 1, y + row + 1, argbCol);
            }
        }
    }

    private static int argb(int alpha255, double factor, int rgb) {
        int a = (int) Math.round(Mth.clamp(alpha255 * factor, 0.0, 255.0));
        return (a << 24) | (rgb & 0xFFFFFF);
    }

    // 5x5 arrow & warning glyphs
    private static final String[] ICON5_WARN        = {"..#..", "..#..", "..#..", ".....", "..#.."};
    private static final String[] ICON5_UP_ARROW    = {"..#..", ".###.", "#.#.#", "..#..", "..#.."};
    private static final String[] ICON5_DOWN_ARROW  = {"..#..", "..#..", "#.#.#", ".###.", "..#.."};
    private static final String[] ICON5_UP_DOUBLE   = {"..#..", ".#.#.", "#.#.#", ".#.#.", "#...#"};
    private static final String[] ICON5_DOWN_DOUBLE = {"#...#", ".#.#.", "#.#.#", ".#.#.", "..#.."};

    // Unique 7x7 silhouettes — zero confusing reuse!
    private static final String[] I7_SKULL          = {".#####.", "#.#.#.#", "#######", "#.#.#.#", ".#####.", ".#.#.#.", "......."};
    private static final String[] I7_BOLT           = {"...###.", "..###..", ".####..", "#####..", "..###..", ".##....", "#......"};
    private static final String[] I7_BROKEN_HEART   = {".##.##.", "###.###", "##.#.##", ".##.##.", "..#.#..", "...#...", "......."};
    private static final String[] I7_WET_CHILL      = {"...#...", "..###..", ".##.##.", "#..#..#", "#.###.#", ".#.#.#.", "..###.."};
    private static final String[] I7_DEEP_WAVE      = {"##.##.#", "..#..#.", "###.###", "...#...", "..###..", "...#...", "......."};
    private static final String[] I7_AQUIFER        = {"#######", "#######", ".......", "##.##.#", "..#..#.", ".#.##.#", "......."};
    private static final String[] I7_SUN_ARMOR      = {"#..#..#", ".#####.", "..###..", ".#.#.#.", ".#####.", ".#####.", "..###.."};
    private static final String[] I7_WIND           = {"#####..", ".....#.", ".#####.", "......#", "######.", ".......", "......."};
    private static final String[] I7_SMOKE          = {"..##...", ".###...", "..##.#.", ".##.###", "..##.#.", "####.##", "#######"};
    private static final String[] I7_PICKAXE        = {".#####.", "####.##", "..###..", "..##...", ".##....", "##.....", "#......"};
    private static final String[] I7_APPETITE       = {"#....#.", ".####..", "##.###.", "######.", "#..###.", ".#..#..", "......."};
    private static final String[] I7_DRUMSTICK      = {".####..", "######.", "#####..", "###....", "..#....", "...#.#.", "....#.."};
    private static final String[] I7_DROP_FULL      = {"...#...", "..###..", ".#####.", "#######", "#######", ".#####.", "..###.."};
    private static final String[] I7_DROP_HOLLOW    = {"...#...", "..#.#..", ".#...#.", "#.....#", "#..#..#", ".#...#.", "..###.."};
    private static final String[] I7_BOOT           = {".##....", ".##....", ".##....", ".###...", ".#####.", ".######", ".######"};
    private static final String[] I7_SWORD          = {".....##", "....###", "...###.", "#.###..", ".###...", ".##.#..", "#......"};
    private static final String[] I7_CHEVRONS       = {"...#...", "..###..", ".#.#.#.", "...#...", "..###..", ".#.#.#.", "......."};
    private static final String[] I7_WING           = {"....###", "..#####", ".####..", "####...", ".###...", "..##...", "......."};
    private static final String[] I7_VENT           = {"..#.#..", ".#...#.", "...#...", "..###..", ".#####.", "###.###", "#..#..#"};
    private static final String[] I7_SAUNA          = {".#.#.#.", "..#.#..", ".#.#.#.", ".......", "#######", ".#####.", "..###.."};
    private static final String[] I7_SPA            = {"..#.#..", "...#...", "..#.#..", ".......", ".#####.", "##.#.##", ".#####."};
    private static final String[] I7_SOUL_FLAME     = {"...#...", "..###..", ".##.##.", ".#...#.", "##...##", ".#.#.#.", "..###.."};
    private static final String[] I7_EMBER          = {".......", "..###..", ".#####.", ".#####.", ".#####.", "..###..", "......."};
    private static final String[] I7_CRYSTAL        = {"...#...", "..###..", ".#####.", "###.###", ".#####.", "..###..", "...#..."};
    private static final String[] I7_CAMPFIRE       = {"...#...", "..###..", ".#####.", ".##.##.", "#..#..#", ".#####.", "#.....#"};
    private static final String[] I7_BREEZE         = {"######.", ".......", ".######", ".......", "#####..", ".......", "......."};
    private static final String[] I7_MUG            = {"####...", "#..###.", "#..#.#.", "#..###.", "#..#...", "####...", "......."};
    private static final String[] I7_DIAMOND_SHIELD = {"...#...", "..###..", ".#####.", "#######", ".#####.", "..###..", "...#..."};
    private static final String[] I7_CABIN          = {"...#...", "..###..", ".#####.", "#######", ".#.#.#.", ".#####.", ".#####."};
    private static final String[] I7_HEART          = {".##.##.", "#######", "#######", ".#####.", "..###..", "...#...", "......."};
    private static final String[] I7_STAR           = {"...#...", "...#...", ".#####.", "..###..", ".##.##.", "#.....#", "......."};
    private static final String[] I7_BED            = {"#......", "#.#####", "#######", "#######", "#.....#", "#.....#", "......."};
    private static final String[] I7_DIVE_HELM      = {"..###..", ".#.#.#.", "#.###.#", "#.#.#.#", "#.###.#", ".#####.", "..###.."};
    private static final String[] I7_TUNIC          = {"##.#.##", "#######", ".#####.", ".#####.", ".#####.", ".#####.", ".#####."};
    private static final String[] I7_SUN            = {"#..#..#", "..###..", ".#####.", "##.#.##", ".#####.", "..###..", "#..#..#"};
    private static final String[] I7_HAT            = {"..###..", ".#####.", ".#####.", "#######", "#######", ".......", "......."};
    private static final String[] I7_SOGGY_BOX      = {".#####.", "#.#.#.#", "###.###", "#.....#", "#.###.#", "#.#.#.#", ".#####."};
    private static final String[] I7_THERM_DOWN     = {"..###..", "..#.#..", "..#.#..", "..###..", "..###..", ".#.#.#.", "...#..."};
    private static final String[] I7_THERM_UP       = {"...#...", ".#.#.#.", "..###..", "..#.#..", "..#.#..", "..###..", "..###.."};
    private static final String[] I7_HOT_BOWL       = {".#.#.#.", "..#.#..", ".......", "#######", ".#####.", "..###..", "......."};
    private static final String[] I7_PLAIN_BOWL     = {".......", ".......", "#######", "#######", ".#####.", "..###..", "......."};
    private static final String[] I7_COOL_GLASS     = {".#####.", ".#...#.", ".#.#.#.", ".#####.", ".#####.", ".#####.", "..###.."};
    private static final String[] I7_SPICY          = {"..#....", "..###..", ".##.##.", ".#####.", "##.###.", ".#####.", "..###.."};
}
