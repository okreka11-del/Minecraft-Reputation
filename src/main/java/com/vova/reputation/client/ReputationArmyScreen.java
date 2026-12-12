package com.vova.reputation.client;

import com.vova.reputation.ReputationNetwork;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.network.PacketDistributor;
import org.lwjgl.glfw.GLFW;

/**
 * First server-controlled squad orders: only the player's own nearby tamed wolves.
 * This deliberately does not claim to implement villager/illager recruitment.
 */
public final class ReputationArmyScreen extends Screen {
    private int available;
    private final java.util.List<Button> orderButtons = new java.util.ArrayList<>();
    // Reuse the navigation buffer for keyboard, controller and mouse-wheel input.
    // A menu with seven controls should not allocate a fresh list on every gesture.
    private final java.util.List<Button> selectableControls = new java.util.ArrayList<>(7);
    private Button closeButton;
    private double pendingWheelScroll;
    // Prevent held R / key repeat from flooding the server with squad scans.
    // The server response recreates this screen; keep the cooldown across instances.
    // Otherwise holding R rebuilds the screen and resets its per-instance throttle.
    private static int lastRefreshTick = Integer.MIN_VALUE;
    // The cooldown belongs to a specific local player, not the entire client.
    // A reconnect or respawn may start a new tick clock at the same value.
    private static net.minecraft.client.player.LocalPlayer refreshCooldownOwner;
    private int lastAutomaticRefreshTick = Integer.MIN_VALUE;
    private boolean resumeScanAfterFocusLoss;
    // Distinguish a confirmed server snapshot from a stale count when periodic
    // requests receive no replies (for example during connection lag).
    private int lastSquadResponseTick = Integer.MIN_VALUE;
    // A manual refresh keeps the last confirmed count visible but marks it as
    // pending until the server replies (or the short status timeout expires).
    private int manualRefreshDeadlineTick = Integer.MIN_VALUE;
    // A timed-out manual refresh must not silently present the old squad count as fresh.
    private boolean manualRefreshTimedOut;
    // The squad overview belongs to the dimension where it was opened. Do not
    // display or refresh an old squad after a portal transfer or world change.
    private net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> openedDimension;
    // A respawn can replace LocalPlayer without changing the dimension or
    // resetting tickCount. Bind this screen to the exact player instance.
    private net.minecraft.client.player.LocalPlayer openedPlayer;
    private boolean lastOrdersEnabled;
    private boolean lastRetreatEnabled;
    private Component lastUnavailableReason;
    // Unavailable help uses shared immutable Components. Compare their identity
    // instead of allocating a localized String every render frame while G is open.
    // Reuse these labels instead of allocating a new array every rendered frame.
    // Mouse hover takes precedence over keyboard focus, so the tactical hint
    // always describes the command the player is currently pointing at.
    private static final String[] ORDER_PREVIEWS = {
        "За мной · следовать за игроком",
        "Охранять · удерживать позицию",
        "Собрать · вернуться к игроку",
        "Отступить · Backspace: прекратить бой",
        "Атаковать · отмеченная цель",
        "К точке · идти к блоку взгляда"
    };
    // Reuse the same immutable tooltips when server snapshots enable or disable
    // orders. Avoid rebuilding six long components on every state transition.
    private static final Tooltip[] ORDER_TOOLTIPS = {
        Tooltip.create(Component.literal("За мной — волки следуют за вами и выходят из режима охраны.")),
        Tooltip.create(Component.literal("Охранять позицию — волки остаются охранять текущую позицию.")),
        Tooltip.create(Component.literal("Собрать рядом — позвать принадлежащих вам волков к себе.")),
        Tooltip.create(Component.literal("Отступить ко мне (Backspace) — волки прекращают бой и возвращаются к вам. Волки на поводке или в транспорте прекращают атаку, но не могут двигаться до освобождения.")),
        Tooltip.create(Component.literal("Атаковать — ударьте монстра не более 10 секунд назад. Цель должна быть видна в радиусе 24 блоков. Волки с 25% здоровья или меньше не атакуют; союзников, криперов, Хранителя и Иссушителя атаковать нельзя. Вода и опасные подходы также блокируют приказ.")),
        Tooltip.create(Component.literal("К точке взгляда — наведите прицел на блок в радиусе 24 блоков до открытия панели G. Волки идут только по безопасному доступному пути; тяжело раненые (25% здоровья или меньше) остаются на месте. Для экстренного возврата используйте «Отступить»."))
    };
    // Sending a packet is not an acknowledgement from the server. Give players
    // immediate, accurate feedback without claiming that a unit obeyed it.
    // Cache components to avoid allocating text for every tactical command.
    private static final Component[] ORDER_SENT_MESSAGES = {
        Component.literal("Приказ «За мной» отправлен серверу"),
        Component.literal("Приказ «Охранять» отправлен серверу"),
        Component.literal("Приказ «Собрать» отправлен серверу"),
        Component.literal("Приказ «Отступить» отправлен серверу"),
        Component.literal("Приказ «Атаковать» отправлен серверу"),
        Component.literal("Приказ «К точке» отправлен серверу")
    };
    private static final Component NO_SQUAD_HELP = Component.literal("Нет волков рядом: приручите волка или подойдите к своим питомцам. 0/R/F5, средняя кнопка мыши или заголовок — проверить отряд; 4/Backspace — экстренно прекратить бой у доступных волков.");
    private static final Component STALE_SQUAD_HELP = Component.literal("Состав отряда устарел. 0/R/F5, средняя кнопка мыши или заголовок — проверить снова; 4/Backspace — экстренное отступление.");
    private static final Component PENDING_SQUAD_HELP = Component.literal("Проверяем отряд: обычные приказы ждут сервер. Экстренное отступление доступно по 4/Backspace.");
    private static final Component INACTIVE_PLAYER_HELP = Component.literal("Приказы недоступны: игрок неактивен или мир изменился. Закройте панель и откройте её снова.");
    // Disabled commands share immutable status tooltips. Reusing one instance per
    // state avoids six allocations whenever a verification starts or times out.
    private static final Tooltip NO_SQUAD_TOOLTIP = Tooltip.create(NO_SQUAD_HELP);
    private static final Tooltip STALE_SQUAD_TOOLTIP = Tooltip.create(STALE_SQUAD_HELP);
    private static final Tooltip PENDING_SQUAD_TOOLTIP = Tooltip.create(PENDING_SQUAD_HELP);
    private static final Tooltip INACTIVE_PLAYER_TOOLTIP = Tooltip.create(INACTIVE_PLAYER_HELP);
    private static final Tooltip CLOSE_TOOLTIP = Tooltip.create(Component.literal("7 — Закрыть панель приказов без отправки команды. G или Esc также закрывают панель."));

    private Tooltip unavailableTooltip() {
        if (!isOriginalDimension() || !isPlayerClockValid()
                || (minecraft != null && minecraft.player != null
                    && (!minecraft.player.isAlive() || minecraft.player.isSpectator()))) {
            return INACTIVE_PLAYER_TOOLTIP;
        }
        if (isManualRefreshPending()) return PENDING_SQUAD_TOOLTIP;
        if (manualRefreshTimedOut || hasManualRefreshExpired() || isSquadSnapshotStale()) {
            return STALE_SQUAD_TOOLTIP;
        }
        return NO_SQUAD_TOOLTIP;
    }


    // Show how long the server-confirmed squad count remains actionable.
    // Uses the existing player tick clock; no extra polling or render allocations.
    private int squadSnapshotSecondsRemaining() {
        if (minecraft == null || minecraft.player == null
                || lastSquadResponseTick == Integer.MIN_VALUE) return 0;
        long elapsed = (long) minecraft.player.tickCount - lastSquadResponseTick;
        if (elapsed < 0 || elapsed >= 120) return 0;
        return (int) ((120 - elapsed + 19) / 20);
    }

    private boolean isSquadSnapshotStale() {
        if (minecraft == null || minecraft.player == null || lastSquadResponseTick == Integer.MIN_VALUE) return true;
        int now = minecraft.player.tickCount;
        // A snapshot is valid for strictly less than six seconds. At the exact
        // 120-tick boundary the countdown reaches zero, so commands must
        // already be disabled rather than remaining usable for one extra tick.
        return now < lastSquadResponseTick || (long) now - lastSquadResponseTick >= 120;
    }

    private boolean hasManualRefreshExpired() {
        return minecraft != null && minecraft.player != null
            && manualRefreshDeadlineTick != Integer.MIN_VALUE
            // The 40-tick deadline is exclusive: a response arriving at the
            // exact boundary is already timed out, matching the zero countdown.
            && minecraft.player.tickCount >= manualRefreshDeadlineTick;
    }

    // Display a whole-second countdown using the player's existing tick clock.
    // No extra packets or timers: the number updates during normal screen rendering.
    private int manualRefreshSecondsRemaining() {
        if (!isManualRefreshPending()) return 0;
        int ticksLeft = Math.max(0, manualRefreshDeadlineTick - minecraft.player.tickCount);
        return (ticksLeft + 19) / 20;
    }

    private boolean isManualRefreshPending() {
        return minecraft != null && minecraft.player != null
            && manualRefreshDeadlineTick != Integer.MIN_VALUE
            && minecraft.player.tickCount < manualRefreshDeadlineTick;
    }

    private boolean isOriginalDimension() {
        // Input can arrive between a dimension transfer and the next screen tick.
        // Reject stale orders immediately instead of relying on tick() to close us.
        return minecraft != null && minecraft.player != null && minecraft.player == openedPlayer
            && openedDimension != null && openedDimension.equals(minecraft.player.level().dimension());
    }

    // A respawn or client world replacement can reset the player tick counter
    // while an old tactical screen is still open. Never trust its old snapshot.
    private boolean isPlayerClockValid() {
        return minecraft != null && minecraft.player != null
            && (lastSquadResponseTick == Integer.MIN_VALUE
                || minecraft.player.tickCount >= lastSquadResponseTick);
    }

    // Retreat is an emergency safety action: it must remain clickable even
    // when the squad snapshot is stale, just like the Backspace shortcut.
    private boolean canRetreat() {
        return isOriginalDimension() && isPlayerClockValid()
            && minecraft.player.isAlive() && !minecraft.player.isSpectator();
    }

    private boolean canIssueOrders() {
        return isPlayerClockValid() && isOriginalDimension()
            // Keep commands locked until the server actually replies, even if
            // the deadline passed between two client ticks. The tick handler
            // will turn that pending request into a visible timeout warning.
            && manualRefreshDeadlineTick == Integer.MIN_VALUE && !manualRefreshTimedOut
            && !isSquadSnapshotStale() && available > 0
            && minecraft.player.isAlive() && !minecraft.player.isSpectator();
    }

    private Component unavailableHelp() {
        return !isOriginalDimension() || !isPlayerClockValid()
            || (minecraft != null && minecraft.player != null
                && (!minecraft.player.isAlive() || minecraft.player.isSpectator()))
            ? INACTIVE_PLAYER_HELP : isManualRefreshPending() ? PENDING_SQUAD_HELP
            : manualRefreshTimedOut || hasManualRefreshExpired() || isSquadSnapshotStale() ? STALE_SQUAD_HELP : NO_SQUAD_HELP;
    }

    public ReputationArmyScreen(int available) {
        super(Component.literal("Отряд — приказы"));
        this.available = Math.max(0, available);
    }

    /** Update the authoritative count without recreating the menu or losing focus. */
    public void updateSquadCount(int count) {
        // A delayed reply may arrive after another GUI replaces this panel.
        // Do not close that newer screen or revive the obsolete squad overview.
        if (minecraft == null || minecraft.screen != this) return;
        // A delayed server reply can arrive after a portal transfer or respawn,
        // before the next screen tick has closed this old menu. Never let that
        // reply overwrite the old timestamp and re-enable stale commands.
        if (!isOriginalDimension() || !isPlayerClockValid()
                || !minecraft.player.isAlive() || minecraft.player.isSpectator()) {
            onClose();
            return;
        }
        // A reply to an expired manual verification is not proof of a fresh
        // squad snapshot. Keep the timeout visible and orders disabled until
        // the player explicitly retries with R, middle-click or the heading.
        // Without this guard, a delayed packet could silently clear the error.
        if (hasManualRefreshExpired()) {
            manualRefreshDeadlineTick = Integer.MIN_VALUE;
            manualRefreshTimedOut = true;
            refreshOrderAvailability();
            return;
        }
        if (manualRefreshTimedOut && manualRefreshDeadlineTick == Integer.MIN_VALUE) return;
        available = Math.max(0, count);
        if (minecraft != null && minecraft.player != null) {
            lastSquadResponseTick = minecraft.player.tickCount;
        }
        manualRefreshDeadlineTick = Integer.MIN_VALUE;
        manualRefreshTimedOut = false;
        refreshOrderAvailability();
    }

    private boolean initialized;

    @Override protected void init() {
        // Screen.init also runs on window resize / GUI-scale changes. Preserve
        // pending server verification and stale-response timing across relayouts:
        // otherwise resizing could falsely unlock orders using an old count.
        if (!initialized) {
            openedPlayer = minecraft != null ? minecraft.player : null;
            openedDimension = openedPlayer != null ? openedPlayer.level().dimension() : null;
            // Do not inherit a previous world's scan throttle when G is opened
            // immediately after reconnecting or respawning. Keep it across
            // ordinary screen reopenings for the same player instance.
            if (refreshCooldownOwner != openedPlayer) {
                refreshCooldownOwner = openedPlayer;
                lastRefreshTick = Integer.MIN_VALUE;
            }
            lastAutomaticRefreshTick = minecraft != null && minecraft.player != null
                ? minecraft.player.tickCount : Integer.MIN_VALUE;
            lastSquadResponseTick = lastAutomaticRefreshTick;
            initialized = true;
        }
        // Preserve keyboard/controller selection across GUI-scale and window resizes.
        // Recreating widgets otherwise jumps focus back to the first command,
        // potentially selecting a different order just before Enter is pressed.
        int previousFocus = orderButtons.indexOf(getFocused());
        boolean closeWasFocused = closeButton != null && getFocused() == closeButton;
        orderButtons.clear();
        pendingWheelScroll = 0;
        closeButton = null;
        lastOrdersEnabled = canIssueOrders();
        lastRetreatEnabled = canRetreat();
        lastUnavailableReason = unavailableHelp();
        int w = Math.max(1, Math.min(238, width - 16));
        int x = (width - w) / 2;
        // Even at extreme GUI scales, vanilla Button requires a positive width.
        // Keep its hitbox inside the panel instead of passing a negative width.
        int buttonWidth = Math.max(1, w - 16);
        int buttonX = x + Math.min(8, w - buttonWidth);
        int y = panelTop();
        int buttonHeight = commandButtonHeight();
        int buttonGap = commandButtonGap();
        int firstButtonY = y + headerHeight();
        Button follow = Button.builder(commandLabel(1, "За мной", buttonWidth), b -> issue(0))
            .bounds(buttonX, firstButtonY, buttonWidth, buttonHeight).build();
        follow.setTooltip(ORDER_TOOLTIPS[0]);
        if (!canIssueOrders()) follow.setTooltip(unavailableTooltip());
        follow.active = canIssueOrders();
        orderButtons.add(addRenderableWidget(follow));
        Button guard = Button.builder(commandLabel(2, "Охранять позицию", buttonWidth), b -> issue(1))
            .bounds(buttonX, firstButtonY + buttonHeight + buttonGap, buttonWidth, buttonHeight).build();
        guard.setTooltip(ORDER_TOOLTIPS[1]);
        if (!canIssueOrders()) guard.setTooltip(unavailableTooltip());
        guard.active = canIssueOrders();
        orderButtons.add(addRenderableWidget(guard));
        Button rally = Button.builder(commandLabel(3, "Собрать рядом", buttonWidth), b -> issue(2))
            .bounds(buttonX, firstButtonY + 2 * (buttonHeight + buttonGap), buttonWidth, buttonHeight).build();
        rally.setTooltip(ORDER_TOOLTIPS[2]);
        if (!canIssueOrders()) rally.setTooltip(unavailableTooltip());
        rally.active = canIssueOrders();
        orderButtons.add(addRenderableWidget(rally));
        Button disengage = Button.builder(commandLabel(4, "Отступить ко мне", buttonWidth), b -> issue(3))
            .bounds(buttonX, firstButtonY + 3 * (buttonHeight + buttonGap), buttonWidth, buttonHeight).build();
        disengage.setTooltip(ORDER_TOOLTIPS[3]);
        if (!canRetreat()) disengage.setTooltip(unavailableTooltip());
        disengage.active = canRetreat();
        orderButtons.add(addRenderableWidget(disengage));
        Button attack = Button.builder(commandLabel(5, "Атаковать отмеченного монстра", buttonWidth), b -> issue(4))
            .bounds(buttonX, firstButtonY + 4 * (buttonHeight + buttonGap), buttonWidth, buttonHeight).build();
        attack.setTooltip(ORDER_TOOLTIPS[4]);
        if (!canIssueOrders()) attack.setTooltip(unavailableTooltip());
        attack.active = canIssueOrders();
        orderButtons.add(addRenderableWidget(attack));
        Button waypoint = Button.builder(commandLabel(6, "К точке взгляда", buttonWidth), b -> issue(5))
            .bounds(buttonX, firstButtonY + 5 * (buttonHeight + buttonGap), buttonWidth, buttonHeight).build();
        waypoint.setTooltip(ORDER_TOOLTIPS[5]);
        if (!canIssueOrders()) waypoint.setTooltip(unavailableTooltip());
        waypoint.active = canIssueOrders();
        orderButtons.add(addRenderableWidget(waypoint));
        closeButton = addRenderableWidget(Button.builder(commandLabel(7, "Закрыть", buttonWidth), b -> onClose())
            .bounds(buttonX, firstButtonY + 6 * (buttonHeight + buttonGap), buttonWidth, buttonHeight).build());
        // Compact GUI scales may show only the numeric shortcut. Keep the full
        // meaning of Close discoverable via the same vanilla tooltip system as
        // the six squad orders, without scaling text or drawing another overlay.
        closeButton.setTooltip(CLOSE_TOOLTIP);
        // Keyboard/controller navigation should start on an actionable control.
        // When the squad is unavailable, focus Close instead of a disabled order.
        if (closeWasFocused && closeButton != null) {
            setInitialFocus(closeButton);
        } else if (previousFocus >= 0 && previousFocus < orderButtons.size()
                && orderButtons.get(previousFocus).active) {
            setInitialFocus(orderButtons.get(previousFocus));
        } else {
            // Opening or rebuilding the panel must not arm a combat command.
            // Explicit navigation or a numbered shortcut selects an order;
            // Backspace remains available for emergency retreat.
            setInitialFocus(closeButton);
        }
    }

    // Player state can change while this non-pausing screen is open (death, spectator
    // switch). Refresh button availability instead of retaining the init-time snapshot.
    private void refreshOrderAvailability() {
        boolean enabled = canIssueOrders();
        Component reason = unavailableHelp();
        // A disabled panel may change from no wolves to spectator/death without
        // ever becoming enabled. Refresh the explanation as well as the buttons.
        boolean retreatEnabled = canRetreat();
        if (enabled == lastOrdersEnabled && retreatEnabled == lastRetreatEnabled
                && reason == lastUnavailableReason) return;
        boolean availabilityChanged = enabled != lastOrdersEnabled || retreatEnabled != lastRetreatEnabled;
        lastOrdersEnabled = enabled;
        lastRetreatEnabled = retreatEnabled;
        lastUnavailableReason = reason;
        for (int i = 0; i < orderButtons.size(); i++) {
            orderButtons.get(i).active = i == 3 ? retreatEnabled : enabled;
        }
        // Never leave keyboard/controller focus on a disabled order after death or
        // a spectator switch. Restore the first command when control returns.
        if (availabilityChanged) {
            // The selectable list changed. A partial trackpad gesture from the
            // previous list must never select a different tactical command.
            pendingWheelScroll = 0;
            // Preserve explicit active selections, including Close. If focus
            // was lost or disabled, recover to a non-command control.
            if (closeButton != null
                    && (!(getFocused() instanceof Button focused) || !focused.active)) {
                setFocused(closeButton);
            }
        }
        if (!enabled) {
            Tooltip statusTooltip = unavailableTooltip();
            for (int i = 0; i < orderButtons.size(); i++) {
                orderButtons.get(i).setTooltip(i == 3 && retreatEnabled ? ORDER_TOOLTIPS[3] : statusTooltip);
            }
        } else {
            // Restore the individual command explanations when the player becomes active.
            for (int i = 0; i < orderButtons.size(); i++) {
                orderButtons.get(i).setTooltip(ORDER_TOOLTIPS[i]);
            }
        }
    }

    // Full action names remain readable in tooltips even when narrow GUI scales
    // truncate button labels with an ellipsis.
    // Numbered actions make the keyboard shortcuts discoverable without a separate
    // tooltip. Fit labels into narrow GUI-scaled windows at native pixel resolution.
    private Component commandLabel(int shortcut, String name, int buttonWidth) {
        String prefix = shortcut + " · ";
        int availableWidth = Math.max(0, buttonWidth - 12);
        // At extreme GUI scales the numeric prefix itself can exceed the button.
        // Show only the shortcut (or no glyph if even that cannot fit) rather than
        // allowing the label to bleed into adjacent controls or outside the panel.
        if (font.width(prefix) + font.width("…") > availableWidth) {
            String digit = Integer.toString(shortcut);
            return Component.literal(font.width(digit) <= availableWidth ? digit : "");
        }
        int textWidth = availableWidth - font.width(prefix);
        // Reserve the ellipsis inside the available width so long order names do not
        // silently appear complete at large GUI scales or narrow windows.
        if (font.width(name) <= textWidth) return Component.literal(prefix + name);
        String ellipsis = "…";
        int ellipsisWidth = font.width(ellipsis);
        if (textWidth < ellipsisWidth) {
            // Preserve the shortcut and any readable part of the command on narrow screens.
            return Component.literal(prefix + font.plainSubstrByWidth(name, textWidth));
        }
        return Component.literal(prefix + font.plainSubstrByWidth(name, textWidth - ellipsisWidth) + ellipsis);
    }

    // Fit all six commands into short GUI-scaled windows without fractional font scaling.
    private int headerHeight() { return height < 105 ? 12 : height < 120 ? 26 : height < 165 ? 37 : 48; }
    private int commandButtonGap() { return height < 80 ? 0 : height < 165 ? 1 : height < 240 ? 2 : 6; }
    private int commandButtonHeight() {
        // Reserve room for all six orders, Close and the frame at medium GUI heights.
        // Fixed 20px buttons previously pushed Close off-screen at heights 165-235.
        int space = height - 12 - headerHeight() - 6 * commandButtonGap();
        // Very short GUI-scaled windows need smaller buttons rather than clipping Close.
        // Keep integer pixel sizes; normal windows retain their existing dimensions.
        return Math.max(1, Math.min(20, space / 7));
    }

    // A tiny GUI-scaled viewport may be narrower than the old 24px minimum.
    // Keep the tactical frame inside the screen rather than forcing it off-screen.
    // Normal-sized viewports retain the original 238px maximum.
    private int panelTop() {
        int buttonHeight = commandButtonHeight();
        int buttonGap = commandButtonGap();
        int contentHeight = headerHeight() + 7 * buttonHeight + 6 * buttonGap + 8;
        return Math.max(1, (height - contentHeight) / 2);
    }

    private void issue(int order) {
        // A queued click or key event can outlive this overlay when another screen
        // replaces it (for example on disconnect or dimension transition). Never
        // send a combat order from an inactive tactical screen.
        if (minecraft == null || minecraft.screen != this || !minecraft.isWindowActive()) return;
        if (order < 0 || order >= ORDER_SENT_MESSAGES.length) return;
        // Retreat (Backspace) is a safety override. The server independently
        // checks ownership, range, player state and the destination, so an
        // expired overview cannot strand wolves in combat during network lag.
        // Other commands still require a fresh server-confirmed snapshot.
        boolean emergencyRetreat = order == 3;
        if ((!emergencyRetreat && !canIssueOrders())
                || (emergencyRetreat && (!isOriginalDimension() || !isPlayerClockValid()
                    || minecraft.player == null || !minecraft.player.isAlive()
                    || minecraft.player.isSpectator()))) {
            if (minecraft != null && minecraft.player != null) minecraft.player.displayClientMessage(unavailableHelp(), true);
            return;
        }
        PacketDistributor.sendToServer(new ReputationNetwork.ArmyOrder(order));
        // Show a short action-bar receipt even though the menu closes immediately.
        // The server still independently validates ownership, range and safety.
        minecraft.player.displayClientMessage(ORDER_SENT_MESSAGES[order], true);
        onClose();
    }

    // Keep the tactical overview current while the player is looking at it.
    // Wolves can walk into range, leave it or dismount without another key press.
    // Scan at most once every two seconds; the server still validates and throttles.
    @Override public void tick() {
        // A queued tick from an old screen must never close a replacement GUI.
        if (minecraft == null || minecraft.screen != this) return;
        super.tick();
        // Portal travel can leave this client-side Screen alive briefly while
        // the server switches levels. Close instead of showing stale orders.
        if (!isPlayerClockValid() || !isOriginalDimension()
                || !minecraft.player.isAlive() || minecraft.player.isSpectator()) {
            onClose();
            return;
        }
        // Expire manual verification during the game tick, not during rendering.
        // Input events can arrive before the next frame; commands must already
        // be disabled when a pending server confirmation has timed out.
        if (hasManualRefreshExpired()) {
            manualRefreshDeadlineTick = Integer.MIN_VALUE;
            manualRefreshTimedOut = true;
            refreshOrderAvailability();
        }
        // Update controls on the game tick even when rendering is throttled.
        // In particular, death/spectator transitions and expired snapshots must
        // not leave keyboard focus on an unavailable command.
        refreshOrderAvailability();
        if (minecraft.player == null || !minecraft.player.isAlive()
                || minecraft.player.isSpectator()) return;
        int now = minecraft.player.tickCount;
        // Do not scan squads while the player is using another application.
        // Reset fractional wheel input and restart the polling interval on return,
        // while still processing snapshot expiry and world changes above.
        if (!minecraft.isWindowActive()) {
            pendingWheelScroll = 0;
            lastAutomaticRefreshTick = now;
            resumeScanAfterFocusLoss = true;
            return;
        }
        // A manual verification is already waiting for the server. Do not issue
        // a competing automatic scan that could overwrite its pending result.
        // Automatic polling resumes normally after the reply or timeout.
        if (manualRefreshDeadlineTick != Integer.MIN_VALUE) return;
        // Once an explicit verification times out, do not let background polling
        // silently clear the warning with an unrelated late reply. The player
        // must request a fresh scan with R/F5, middle-click or the panel heading.
        // This also avoids wasting packets while the connection is unresponsive.
        if (manualRefreshTimedOut) {
            resumeScanAfterFocusLoss = false;
            return;
        }
        // A long Alt-Tab can expire an otherwise healthy snapshot. Allow one
        // bounded verification on return, not endless polling of a stale server.
        if (resumeScanAfterFocusLoss) {
            if (lastRefreshTick != Integer.MIN_VALUE && now >= lastRefreshTick
                    && now - lastRefreshTick < 10) return;
            resumeScanAfterFocusLoss = false;
            if (isSquadSnapshotStale()) {
                requestManualRefresh();
                return;
            }
        }
        // Stop unattended polling after the last server-confirmed squad count
        // becomes stale. A disconnected or overloaded server must not receive
        // repeated scans forever while this overlay remains open. Keep the
        // existing manual refresh action available for explicit recovery.
        if (isSquadSnapshotStale()) return;
        if (lastAutomaticRefreshTick == Integer.MIN_VALUE || now < lastAutomaticRefreshTick) {
            lastAutomaticRefreshTick = now;
            return;
        }
        if (now - lastAutomaticRefreshTick < 40) return;
        // A recent manual scan must not postpone the next automatic scan by
        // another full interval. Advance the polling clock only when sending.
        if (lastRefreshTick != Integer.MIN_VALUE && now >= lastRefreshTick
            && now - lastRefreshTick < 10) return;
        lastAutomaticRefreshTick = now;
        lastRefreshTick = now;
        PacketDistributor.sendToServer(new ReputationNetwork.ArmyRequest());
    }

    // Vanilla Screen.renderBackground applies the menu blur to the world. This
    // tactical overlay intentionally leaves the scene readable so players can
    // see threats while choosing an order. The panel itself is drawn in render().
    @Override public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        // No fullscreen darkening or post-processing blur.
    }

    @Override public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        // A queued render from a replaced screen must not paint a ghost panel
        // over the book, trading screen or another active interface.
        if (minecraft == null || minecraft.screen != this) return;
        // Do not paint the previous dimension's squad during the frame before tick closes it.
        if (!isOriginalDimension() || !isPlayerClockValid()
                || !minecraft.player.isAlive() || minecraft.player.isSpectator()) return;
        refreshOrderAvailability();
        // Keep the world fully visible behind squad commands; no fullscreen dim layer.
        int w = Math.max(1, Math.min(238, width - 16));
        int x = (width - w) / 2, y = panelTop();
        int buttonHeight = commandButtonHeight();
        int buttonGap = commandButtonGap();
        int firstButtonY = y + headerHeight();
        // Include all six orders AND the Close button in the panel frame.
        int panelBottom = Math.min(height - 2, firstButtonY + 7 * buttonHeight + 6 * buttonGap + 8);
        // Clip the frame to the actual viewport. With an unusually small GUI
        // width/height, the old decorative offsets could draw beyond the window
        // or reverse a fill rectangle, even though the buttons were clamped.
        int frameLeft = Math.max(0, x - 3);
        int frameRight = Math.min(width, x + w + 3);
        int frameTop = Math.max(0, y - 3);
        int frameBottom = Math.min(height, panelBottom);
        if (frameRight > frameLeft && frameBottom > frameTop) {
            g.fill(frameLeft, frameTop, frameRight, frameBottom, 0xFF30251A);
        }
        int innerBottom = Math.min(height, panelBottom - 3);
        if (x + w > x && innerBottom > y) {
            g.fill(x, y, x + w, innerBottom, 0xFFE2C796);
        }
        // Skip decorative strokes that cannot fit: they must never overlap
        // controls or produce reversed rectangles at extreme GUI scales.
        if (w > 4 && y + 4 < innerBottom) {
            g.fill(x + 2, y + 2, x + w - 2, y + 4, 0xFFD4A64E);
        }
        if (w > 6 && panelBottom - 5 > y + 4) {
            g.fill(x + 3, panelBottom - 7, x + w - 3, panelBottom - 5, 0xFF8B6334);
        }
        // The heading is a real refresh target: expose its hit area visually on
        // hover, including compact GUI layouts where the text hint is hidden.
        // Use integer pixel fills so GUI scaling stays crisp and inexpensive.
        boolean headerHovered = mouseX >= x && mouseX < x + w
            && mouseY >= y && mouseY < y + headerHeight();
        if (headerHovered && w > 8) {
            // Compact windows can be narrower than the decorative 8px inset.
            // Never draw reversed rectangles or highlight outside the header.
            int highlightLeft = x + 4;
            int highlightRight = x + w - 4;
            int headerBottom = Math.min(height, y + headerHeight());
            if (y + 6 <= headerBottom) {
                g.fill(highlightLeft, y + 5, highlightRight, y + 6, 0xFF8B6334);
            }
            if (headerBottom - 2 > y + 6) {
                g.fill(highlightLeft, headerBottom - 3, highlightRight,
                    headerBottom - 2, 0xFF8B6334);
            }
        }
        // Windows below 165 GUI pixels cannot fit the secondary squad-count line: show the
        // actionable squad state in the heading instead of silently hiding it.
        // Show why commands are disabled directly in the panel, not only in tooltips.
        // Spectators and dead players may still have a nonzero cached squad count.
        boolean playerInactive = minecraft != null && minecraft.player != null
            && (!minecraft.player.isAlive() || minecraft.player.isSpectator());
        // Compact layouts omit the secondary status row, so surface pending and
        // failed server refreshes in the heading instead of hiding the feedback.
        boolean refreshing = isManualRefreshPending();
        boolean staleSquad = !playerInactive && !refreshing && (isSquadSnapshotStale() || hasManualRefreshExpired());
        boolean refreshFailed = manualRefreshTimedOut || hasManualRefreshExpired();
        String headingText = playerInactive
            ? (minecraft.player.isSpectator() ? "Режим наблюдателя" : "Игрок погиб")
            : height < 165
                ? (refreshing ? "4: отступить · проверка " + manualRefreshSecondsRemaining() + " с"
                    : refreshFailed ? "4: отступить · R: повторить"
                    : staleSquad ? "4: отступить · R: обновить"
                     : available == 0 ? "4: отступить · 0: проверить" : "Отряд: " + available + " · " + squadSnapshotSecondsRemaining() + " с")
                : title.getString();
        // Preserve the actionable refresh shortcut even at very large GUI scales.
        // Truncate the explanation after the shortcut, never the shortcut itself.
        int headingWidth = Math.max(1, w - 16);
        String heading = font.plainSubstrByWidth(headingText, headingWidth);
        // On very narrow screens retain the retry shortcut rather than clipping it
        // behind the emergency retreat explanation.
        if (height < 165 && !playerInactive && !refreshing
                && (refreshFailed || staleSquad || available == 0)
                && font.width(headingText) > headingWidth) {
            String compact = refreshFailed || staleSquad ? "R: обновить · 4" : "0: проверить · 4";
            heading = font.plainSubstrByWidth(compact, headingWidth);
        }
        // Compact GUI scales hide the secondary status row. Keep critical
        // server/time-out feedback visible in the heading itself, using the
        // same accessible status palette as the full-size panel.
        // Warn before a confirmed squad snapshot expires. The countdown is
        // already visible, but a low-time amber cue helps players refresh
        // before a combat command becomes unavailable mid-selection.
        boolean snapshotExpiring = !refreshing && !refreshFailed && !staleSquad
            && !playerInactive && available > 0 && squadSnapshotSecondsRemaining() <= 3;
        int headingColor = height < 165
            ? (playerInactive || refreshFailed || staleSquad ? 0xFF9E3030
                : refreshing || snapshotExpiring ? 0xFF956019
                : available > 0 ? 0xFF28613C : 0xFF45301B)
            : 0xFF45301B;
        g.drawString(font, heading, x + (w - font.width(heading)) / 2, y + (height < 105 ? 1 : 8), headingColor, false);
        String count = playerInactive ? "Приказы временно недоступны"
            : refreshing ? "Проверка " + manualRefreshSecondsRemaining() + " с · 4/Backspace: отступить"
            : refreshFailed ? "Backspace/4 · отступить · R: повторить"
            : staleSquad ? "Backspace/4 · отступить · R: обновить"
            : available == 0 ? "Нет волков рядом · 4: отступить · R: проверить" : "Волки: " + available + " · проверено, ещё " + squadSnapshotSecondsRemaining() + " с";
        if (height >= 165) {
            // Show server verification status without blur, overlays or extra render passes.
            // Red = unavailable/stale, amber = pending, green = confirmed squad.
            int statusColor = playerInactive || refreshFailed || staleSquad
                ? 0xFF9E3030 : refreshing || snapshotExpiring ? 0xFF956019
                : available > 0 ? 0xFF28613C : 0xFF705438;
            // Keep retry and emergency shortcuts visible on narrow windows even
            // when the full-height layout has room for the secondary status row.
            int statusWidth = Math.max(0, w - 16);
            if (!playerInactive && font.width(count) > statusWidth) {
                if (refreshing) {
                    count = "4: отступить · " + manualRefreshSecondsRemaining() + " с";
                } else if (refreshFailed || staleSquad || available == 0) {
                    count = "R: обновить · 4: отступить";
                } else {
                    count = "Волки: " + available + " · " + squadSnapshotSecondsRemaining() + " с";
                }
            }
            g.drawString(font, font.plainSubstrByWidth(count, statusWidth), x + 8, y + 25, statusColor, false);
        }
        // Keep the verification progress visible even on compact GUI scales:
        // previously the entire bar disappeared below 165px, leaving only text.
        // Use a single pixel on short headers so the bar cannot cover commands.
        // Integer fills remain sharp and require no shaders or extra packets.
        if (refreshing) {
            int barLeft = x + 8;
            int barRight = x + w - 8;
            int barHeight = height < 165 ? 1 : 2;
            int barY = y + headerHeight() - barHeight;
            int totalWidth = Math.max(0, barRight - barLeft);
            // Fill left-to-right as the verification deadline approaches. The
            // previous shrinking bar looked like the request was being undone.
            // Clamp the elapsed fraction to keep the bar inside its frame even
            // when a frame arrives just after the timeout.
            int ticksRemaining = Math.max(0, manualRefreshDeadlineTick - minecraft.player.tickCount);
            int elapsedTicks = 40 - Math.min(40, ticksRemaining);
            int filledWidth = totalWidth * elapsedTicks / 40;
            // At extreme GUI scales the panel can be narrower than the 16px
            // status-bar insets. Never submit a reversed rectangle to GuiGraphics.
            // A zero-width bar is intentionally omitted; the countdown remains
            // available in the heading without covering command hitboxes.
            if (totalWidth > 0 && barY >= 0 && barY + barHeight <= height) {
                g.fill(barLeft, barY, barRight, barY + barHeight, 0xFF9D825A);
                if (filledWidth > 0) {
                    g.fill(barLeft, barY, barLeft + filledWidth, barY + barHeight, 0xFF956019);
                }
            }
        }
        // A confirmed squad snapshot expires after 120 ticks. Show its remaining
        // validity as a thin, shrinking pixel bar so players can refresh before
        // their next order is disabled. This is purely client-side: no extra
        // polling, packets, textures or frame-dependent animations.
        if (!refreshing && !refreshFailed && !staleSquad && !playerInactive
                && available > 0 && lastSquadResponseTick != Integer.MIN_VALUE
                && minecraft != null && minecraft.player != null) {
            int elapsed = minecraft.player.tickCount - lastSquadResponseTick;
            if (elapsed >= 0 && elapsed < 120) {
                int left = x + 8;
                int right = x + w - 8;
                int barWidth = Math.max(0, right - left);
                int barHeight = height < 165 ? 1 : 2;
                int barY = y + headerHeight() - barHeight;
                if (barWidth > 0 && barY >= 0 && barY + barHeight <= height) {
                    int remainingWidth = barWidth * (120 - elapsed) / 120;
                    g.fill(left, barY, right, barY + barHeight, 0xFF9D825A);
                    if (remainingWidth > 0) {
                        int color = snapshotExpiring ? 0xFF956019 : 0xFF28613C;
                        g.fill(left, barY, left + remainingWidth, barY + barHeight, color);
                    }
                }
            }
        }
        // Only taller GUI heights have room for the optional range hint.
        // Omit this optional hint rather than drawing text over a clickable command.
        // The compact 37px header (GUI heights 165-239) has no room for a
        // third text row: its 9px glyphs would overlap the first order button.
        // Reserve the range hint for the 48px header on taller windows.
        if (height >= 240) {
            // Keyboard and wheel users need to understand the focused order
            // without hovering a tooltip. Reuse the spare header row as a
            // contextual command preview; no extra widgets or render passes.
            int selectedOrder = orderButtons.indexOf(getFocused());
            boolean hoveringClose = closeButton != null && closeButton.isMouseOver(mouseX, mouseY);
            // Hovering a command should describe that command even when a
            // different button still owns keyboard/controller focus.
            for (int i = 0; i < orderButtons.size(); i++) {
                Button orderButton = orderButtons.get(i);
                // Vanilla hover checks can exclude inactive widgets. Use the
                // visible bounds so disabled orders also explain their state.
                if (orderButton.visible && mouseX >= orderButton.getX()
                        && mouseX < orderButton.getX() + orderButton.getWidth()
                        && mouseY >= orderButton.getY()
                        && mouseY < orderButton.getY() + orderButton.getHeight()) {
                    selectedOrder = i;
                    break;
                }
            }
            // A focused but disabled order must explain why it cannot be used,
            // not advertise an action that the server will reject.
            String range = !hoveringClose && selectedOrder >= 0
                && selectedOrder < orderButtons.size()
                // Match the actual per-command availability, including retreat.
                && !orderButtons.get(selectedOrder).active
                ? (playerInactive || !canRetreat() ? "Приказы сейчас недоступны"
                    : refreshing ? "4/Backspace: отступить · ждём сервер"
                    : refreshFailed || staleSquad ? "4/Backspace: отступить · R: обновить"
                    : "0/R/F5 · проверить волков рядом")
                : hoveringClose ? "Закрыть · вернуться в игру"
                : selectedOrder >= 0 && selectedOrder < ORDER_PREVIEWS.length
                    ? ORDER_PREVIEWS[selectedOrder]
                    : getFocused() == closeButton ? "Закрыть · вернуться в игру"
                    : "1–7 · 0/R/F5: обновить";
            g.drawString(font, font.plainSubstrByWidth(range, Math.max(0, w - 16)), x + 8, y + 35, 0xFF705438, false);
        }
        super.render(g, mouseX, mouseY, partialTick);
        // Keyboard and wheel navigation must have an unmistakable selection cue.
        // Draw a crisp one-pixel outline outside the focused button, without
        // scaling fonts, adding blur or covering the button's readable label.
        if (getFocused() instanceof Button focused && focused.visible && focused.active) {
            int left = focused.getX() - 2;
            int top = focused.getY() - 2;
            int right = focused.getX() + focused.getWidth() + 2;
            int bottom = focused.getY() + focused.getHeight() + 2;
            int accent = 0xFFFFD66B;
            // Clip the focus outline to the viewport as well as the panel.
            // Tiny GUI windows can put the first/last button against an edge.
            int clippedLeft = Math.max(0, left);
            int clippedTop = Math.max(0, top);
            int clippedRight = Math.min(width, right);
            int clippedBottom = Math.min(height, bottom);
            if (clippedRight > clippedLeft && clippedBottom > clippedTop) {
                if (top >= 0 && top < height) {
                    g.fill(clippedLeft, top, clippedRight, top + 1, accent);
                }
                if (bottom > 0 && bottom <= height) {
                    g.fill(clippedLeft, bottom - 1, clippedRight, bottom, accent);
                }
                if (left >= 0 && left < width && clippedBottom - clippedTop > 2) {
                    g.fill(left, clippedTop + 1, left + 1, clippedBottom - 1, accent);
                }
                if (right > 0 && right <= width && clippedBottom - clippedTop > 2) {
                    g.fill(right - 1, clippedTop + 1, right, clippedBottom - 1, accent);
                }
            }
        }
    }

    // Number row and numeric keypad mirror all seven visible panel actions.
    // Disabled commands must never send packets when no owned squad is nearby.
    // One shared refresh path keeps keyboard and mouse input subject to the
    // same client cooldown and server-authoritative response handling.
    private void requestManualRefresh() {
        // Ignore late input delivered after this screen has been replaced.
        // Otherwise a stale heading click could request a squad scan in a new UI.
        if (minecraft == null || minecraft.screen != this || !minecraft.isWindowActive()) return;
        // A refresh packet from the old dimension could produce a misleading
        // squad snapshot after portal travel; wait for the new panel instead.
        // A respawn may reset the player clock before the next screen tick.
        // Do not request a new snapshot through an old tactical screen: close
        // it and let the player reopen G in the new life instead.
        if (!isOriginalDimension() || !isPlayerClockValid()) {
            onClose();
            return;
        }
        if (!minecraft.player.isAlive() || minecraft.player.isSpectator()) {
            minecraft.player.displayClientMessage(INACTIVE_PLAYER_HELP, true);
            return;
        }
        // Keep one authoritative manual scan in flight. Repeated R presses or
        // middle-clicks must not queue competing responses that can overwrite
        // the result of a later scan. A timed-out request remains retryable.
        if (isManualRefreshPending()) {
            minecraft.player.displayClientMessage(PENDING_SQUAD_HELP, true);
            return;
        }
        // A click can arrive after the deadline but before tick() processes it.
        // Retire the expired request before accepting another manual scan.
        if (hasManualRefreshExpired()) {
            manualRefreshDeadlineTick = Integer.MIN_VALUE;
            manualRefreshTimedOut = true;
            refreshOrderAvailability();
        }
        int now = minecraft.player.tickCount;
        if (lastRefreshTick != Integer.MIN_VALUE && now >= lastRefreshTick
                && now - lastRefreshTick < 10) {
            // An automatic scan may have just used the shared rate limit.
            // Tell the player why R/click did nothing instead of silently
            // ignoring an explicit request, especially after a timeout.
            minecraft.player.displayClientMessage(Component.literal(
                "Проверка отряда доступна через " + (10 - (now - lastRefreshTick)) + " тиков."), true);
            return;
        }
        lastRefreshTick = now;
        // A manual scan also satisfies the periodic polling schedule. Without
        // resetting its clock, the next screen tick can send a redundant
        // automatic request immediately after the manual reply, potentially
        // racing the next player-initiated verification on a slow connection.
        lastAutomaticRefreshTick = now;
        manualRefreshDeadlineTick = now + 40;
        manualRefreshTimedOut = false;
        pendingWheelScroll = 0;
        // Disable order buttons immediately, even before the next render frame.
        refreshOrderAvailability();
        PacketDistributor.sendToServer(new ReputationNetwork.ArmyRequest());
    }

    /** Rebuild the small navigation view in visual order, skipping unavailable controls. */
    private java.util.List<Button> selectableControls() {
        selectableControls.clear();
        for (Button button : orderButtons) {
            if (button.active && button.visible) selectableControls.add(button);
        }
        if (closeButton != null && closeButton.active && closeButton.visible) {
            selectableControls.add(closeButton);
        }
        return selectableControls;
    }

    @Override public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        // Stale queued input must not dismiss a newer screen after replacement.
        if (minecraft == null || minecraft.screen != this || !minecraft.isWindowActive()) return true;
        // A portal transfer or respawn can happen before the next screen tick.
        // Reject input on the old tactical panel immediately.
        if (!isOriginalDimension() || !isPlayerClockValid()
                || !minecraft.player.isAlive() || minecraft.player.isSpectator()) {
            onClose();
            return true;
        }
        // Synchronize widget hitboxes and focus before processing input between ticks.
        refreshOrderAvailability();
        // Escape must remain a reliable cancel action even when the army binding
        // or a focused widget changes. Never route it through command activation.
        if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
            onClose();
            return true;
        }
        // The configurable army key takes precedence over numeric shortcuts.
        // Otherwise remapping G to 1-7 would accidentally issue an order instead
        // of closing the panel (and a remapped navigation key would move focus).
        // A remapped G key can overlap Ctrl/Alt/Super shortcuts used by the
        // operating system or accessibility tools. Never dismiss the tactical
        // panel because a modified shortcut happens to share its base key.
        // Shift remains usable for layouts that require it to type the binding.
        // Reserve Backspace for emergency retreat even when the army key is remapped to it.
        if (keyCode != GLFW.GLFW_KEY_BACKSPACE
                && ReputationKeys.ARMY.matches(keyCode, scanCode)
                && (modifiers & (GLFW.GLFW_MOD_CONTROL | GLFW.GLFW_MOD_ALT
                    | GLFW.GLFW_MOD_SUPER)) == 0) {
            onClose();
            return true;
        }
        // Backspace is a dedicated emergency disengage shortcut while this panel
        // is open. It never depends on which order has keyboard focus, so a
        // player can stop a fight without navigating through attack commands.
        // Ignore modified Backspace to preserve accessibility/system shortcuts.
        if (keyCode == GLFW.GLFW_KEY_BACKSPACE
                && (modifiers & (GLFW.GLFW_MOD_SHIFT | GLFW.GLFW_MOD_CONTROL
                    | GLFW.GLFW_MOD_ALT | GLFW.GLFW_MOD_SUPER)) == 0) {
            pendingWheelScroll = 0;
            // Emergency disengage is always server-validated. A stale or timed-out
            // squad overview must not prevent the owner from stopping a fight.
            // Unlike ordinary orders this sends no movement command unless the
            // server confirms eligible owned wolves and a safe rally point.
            issue(3);
            return true;
        }
        // Refresh with R or F5 without closing the panel. F5 is useful when R is
        // reserved by a custom key binding. The middle mouse button
        // offers the same action for players navigating the menu by mouse.
        // Lock-key state must not disable the manual squad refresh shortcut.
        // Only held Shift/Ctrl/Alt/Super should reserve R for another binding.
        int heldModifiers = modifiers & (GLFW.GLFW_MOD_SHIFT | GLFW.GLFW_MOD_CONTROL
            | GLFW.GLFW_MOD_ALT | GLFW.GLFW_MOD_SUPER);
        if ((keyCode == GLFW.GLFW_KEY_R || keyCode == GLFW.GLFW_KEY_F5
                || keyCode == GLFW.GLFW_KEY_0 || keyCode == GLFW.GLFW_KEY_KP_0)
                && heldModifiers == 0) {
            requestManualRefresh();
            return true;
        }
        int order = -1;
        // Only unmodified number keys are squad orders. Ctrl/Alt/Shift plus a
        // digit may be reserved by accessibility tools, key remaps or overlays;
        // never turn those combinations into an unintended attack/retreat.
        // GLFW may include Caps Lock / Num Lock state in modifiers when lock-key
        // reporting is enabled. Those are not held shortcut modifiers: allow
        // numeric orders while either lock is on, including keypad orders.
        int shortcutModifiers = heldModifiers;
        if (shortcutModifiers == 0 && keyCode >= GLFW.GLFW_KEY_1 && keyCode <= GLFW.GLFW_KEY_7) {
            order = keyCode - GLFW.GLFW_KEY_1;
        } else if (shortcutModifiers == 0 && keyCode >= GLFW.GLFW_KEY_KP_1 && keyCode <= GLFW.GLFW_KEY_KP_7) {
            order = keyCode - GLFW.GLFW_KEY_KP_1;
        }
        // Respect system/accessibility shortcuts that combine Ctrl, Alt or Super
        // with navigation keys. They must not silently change a combat selection.
        // Shift remains available for reverse Tab navigation.
        boolean reservedNavigationModifier = (heldModifiers & (GLFW.GLFW_MOD_CONTROL
            | GLFW.GLFW_MOD_ALT | GLFW.GLFW_MOD_SUPER)) != 0;
        if (reservedNavigationModifier && (keyCode == GLFW.GLFW_KEY_TAB
                || keyCode == GLFW.GLFW_KEY_UP || keyCode == GLFW.GLFW_KEY_DOWN
                || keyCode == GLFW.GLFW_KEY_LEFT || keyCode == GLFW.GLFW_KEY_RIGHT
                || keyCode == GLFW.GLFW_KEY_HOME || keyCode == GLFW.GLFW_KEY_END
                || keyCode == GLFW.GLFW_KEY_PAGE_UP || keyCode == GLFW.GLFW_KEY_PAGE_DOWN)) {
            pendingWheelScroll = 0;
            // Screen's default focus traversal may still act on modified Tab or
            // arrow keys. Consume reserved system/accessibility combinations
            // here instead of allowing a combat order to become selected.
            return true;
        }
        // Enter/Space activate the focused vanilla Button. With Ctrl/Alt/Super
        // held, these keys are commonly used by accessibility tools and OS
        // shortcuts; do not let Screen forward them into a combat order.
        // Plain Enter/Space (and Shift+Space for keyboard users) retain vanilla
        // activation. This guard is local: it never sends a network packet.
        if ((keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER
                || keyCode == GLFW.GLFW_KEY_SPACE)
                && (heldModifiers & (GLFW.GLFW_MOD_CONTROL | GLFW.GLFW_MOD_ALT
                    | GLFW.GLFW_MOD_SUPER)) != 0) {
            pendingWheelScroll = 0;
            return true;
        }
        // Tab and Shift+Tab cycle through enabled commands and Close in a stable
        // visual order. Never activate a command while navigating, and skip
        // disabled orders when the player has no available squad.
        if (keyCode == GLFW.GLFW_KEY_TAB) {
            pendingWheelScroll = 0; // A later wheel gesture must start fresh after keyboard navigation.
            java.util.List<Button> selectable = selectableControls();
            if (!selectable.isEmpty()) {
                int direction = (modifiers & GLFW.GLFW_MOD_SHIFT) != 0 ? -1 : 1;
                int current = selectable.indexOf(getFocused());
                int next = current < 0 ? (direction > 0 ? 0 : selectable.size() - 1)
                    : Math.floorMod(current + direction, selectable.size());
                setFocused(selectable.get(next));
            }
            return true;
        }
        // Arrow keys navigate the tactical list without activating orders.
        // Left/Right work too, supporting keyboard layouts and controller-style input.
        // This mirrors the mouse wheel and keeps the menu usable without a mouse.
        // Disabled squad actions are skipped; Close remains keyboard-accessible.
        if (keyCode == GLFW.GLFW_KEY_UP || keyCode == GLFW.GLFW_KEY_DOWN
            || keyCode == GLFW.GLFW_KEY_LEFT || keyCode == GLFW.GLFW_KEY_RIGHT) {
            pendingWheelScroll = 0;
            java.util.List<Button> selectable = selectableControls();
            if (!selectable.isEmpty()) {
                int direction = (keyCode == GLFW.GLFW_KEY_DOWN || keyCode == GLFW.GLFW_KEY_RIGHT) ? 1 : -1;
                int current = selectable.indexOf(getFocused());
                int next = current < 0 ? (direction > 0 ? 0 : selectable.size() - 1)
                    : Math.floorMod(current + direction, selectable.size());
                setFocused(selectable.get(next));
            }
            return true;
        }
        // Home/End jump to the first/last available control without sending an
        // order. Keep Close reachable when the player dies or has no squad.
        if (keyCode == GLFW.GLFW_KEY_HOME || keyCode == GLFW.GLFW_KEY_END) {
            pendingWheelScroll = 0;
            java.util.List<Button> selectable = selectableControls();
            if (!selectable.isEmpty()) {
                setFocused(selectable.get(keyCode == GLFW.GLFW_KEY_HOME ? 0 : selectable.size() - 1));
            }
            return true;
        }
        // Page Up / Page Down jump three available controls at a time, stopping
        // at the list boundary just like mouse-wheel navigation. This
        // lets keyboard-only players reach the opposite end with one gesture,
        // without activating a command or sending a network packet.
        if (keyCode == GLFW.GLFW_KEY_PAGE_UP || keyCode == GLFW.GLFW_KEY_PAGE_DOWN) {
            pendingWheelScroll = 0;
            java.util.List<Button> selectable = selectableControls();
            if (!selectable.isEmpty()) {
                int current = selectable.indexOf(getFocused());
                int direction = keyCode == GLFW.GLFW_KEY_PAGE_DOWN ? 1 : -1;
                // With no focused control, start just outside the corresponding
                // edge. Page Up should reach the last available control, not
                // unexpectedly land several commands into the list.
                int next = current < 0
                    ? (direction > 0 ? 0 : selectable.size() - 1)
                    : Math.max(0, Math.min(selectable.size() - 1, current + direction * 3));
                setFocused(selectable.get(next));
            }
            return true;
        }
        if (order >= 0) {
            // Shift+number also selects alternate hotbar actions in some key layouts.
            // Require unmodified number presses to avoid accidental attack/move orders.
            if ((modifiers & (GLFW.GLFW_MOD_SHIFT | GLFW.GLFW_MOD_CONTROL | GLFW.GLFW_MOD_ALT | GLFW.GLFW_MOD_SUPER)) != 0) {
                return super.keyPressed(keyCode, scanCode, modifiers);
            }
            if (order == 6) {
                // Closing the tactical overlay must remain possible without a squad.
                onClose();
            } else if (order == 3 ? canRetreat() : canIssueOrders()) {
                // Number 4 is the same emergency action as Backspace and the
                // retreat button: a stale squad snapshot must not block it.
                issue(order);
            } else if (minecraft != null && minecraft.player != null) {
                // Keyboard shortcuts need the same guidance as disabled buttons.
                // Keep the order server-authoritative: never send an empty-squad packet.
                minecraft.player.displayClientMessage(unavailableHelp(), true);
            }
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    // Right-click outside the tactical overlay dismisses it without issuing an order.
    // This is especially useful when the player spots a threat behind the
    // blur-free panel and needs to return to normal camera control quickly.
    // Only left-click activates ordinary orders; retreat is an emergency exception.
    @Override public boolean mouseClicked(double mouseX, double mouseY, int button) {
        // Invalid pointer coordinates must not activate orders or dismiss the panel.
        if (!Double.isFinite(mouseX) || !Double.isFinite(mouseY)) {
            pendingWheelScroll = 0;
            return true;
        }
        // Ignore delayed clicks after a different GUI has become active.
        if (minecraft == null || minecraft.screen != this || !minecraft.isWindowActive()) return true;
        if (!isOriginalDimension() || !isPlayerClockValid()
                || !minecraft.player.isAlive() || minecraft.player.isSpectator()) {
            onClose();
            return true;
        }
        // A mouse-bound army key toggles the panel, except for primary clicks:
        // binding the army key to left mouse must not make every command and
        // the Close button unusable. Outside-panel primary clicks already close.
        if (button != GLFW.GLFW_MOUSE_BUTTON_LEFT && ReputationKeys.ARMY.matchesMouse(button)) {
            onClose();
            return true;
        }
        // Synchronize widget hitboxes and focus before processing input between ticks.
        refreshOrderAvailability();
        // Do not carry a partial trackpad gesture into a mouse-selected command.
        pendingWheelScroll = 0;
        if (button == GLFW.GLFW_MOUSE_BUTTON_MIDDLE) {
            // Middle-click refresh is a panel action, not a global click trap.
            // Dismiss clicks on the visible world instead of sending a server
            // scan the player did not intend. This mirrors left-click outside.
            int panelWidth = Math.max(1, Math.min(238, width - 16));
            int panelX = (width - panelWidth) / 2;
            int panelY = panelTop();
            int panelBottom = Math.min(height - 2, panelY + headerHeight()
                + 7 * commandButtonHeight() + 6 * commandButtonGap() + 8);
            if (mouseX < panelX - 3 || mouseX >= panelX + panelWidth + 3
                    || mouseY < panelY - 3 || mouseY >= panelBottom) {
                onClose();
            } else {
                requestManualRefresh();
            }
            return true;
        }
        if (button == GLFW.GLFW_MOUSE_BUTTON_RIGHT) {
            // The heading is a refresh target for both mouse buttons. Players
            // using a touchpad can retry a timed-out squad scan without a
            // middle button or keyboard, while right-clicking the world still
            // dismisses the tactical overlay immediately.
            int panelWidth = Math.max(1, Math.min(238, width - 16));
            int panelX = (width - panelWidth) / 2;
            int panelY = panelTop();
            if (mouseX >= panelX && mouseX < panelX + panelWidth
                    && mouseY >= panelY && mouseY < panelY + headerHeight()) {
                requestManualRefresh();
                return true;
            }
            // Secondary clicks inspect every command, including retreat.
            // Keep execution on primary click or explicit keyboard shortcuts so
            // inspecting the emergency action cannot accidentally cancel combat.
            // A disabled command is still a visible control. Explain why it
            // cannot run rather than closing the tactical panel on right-click.
            // After a squad verification timeout the player can retry immediately.
            for (Button orderButton : orderButtons) {
                if (orderButton.visible && !orderButton.active
                        && mouseX >= orderButton.getX()
                        && mouseX < orderButton.getX() + orderButton.getWidth()
                        && mouseY >= orderButton.getY()
                        && mouseY < orderButton.getY() + orderButton.getHeight()) {
                    if (minecraft.player != null) {
                        minecraft.player.displayClientMessage(unavailableHelp(), true);
                    }
                    return true;
                }
            }
            // Right-clicking an enabled command should not discard the tactical
            // panel. Show its purpose without dispatching a combat order; only
            // left-click or the numbered shortcut can execute it. This is useful
            // for touchpad users who inspect commands with a secondary click.
            for (int i = 0; i < orderButtons.size(); i++) {
                Button orderButton = orderButtons.get(i);
                if (orderButton.visible && orderButton.active
                        && mouseX >= orderButton.getX()
                        && mouseX < orderButton.getX() + orderButton.getWidth()
                        && mouseY >= orderButton.getY()
                        && mouseY < orderButton.getY() + orderButton.getHeight()) {
                    if (minecraft.player != null) {
                        minecraft.player.displayClientMessage(Component.literal(ORDER_PREVIEWS[i]), true);
                    }
                    return true;
                }
            }
            // Secondary clicks on empty space inside the panel are harmless.
            // Keep the overview open when inspecting gaps or its status area;
            // the explicit Close control and clicks on the world still dismiss it.
            int panelBottom = Math.min(height - 2, panelY + headerHeight()
                + 7 * commandButtonHeight() + 6 * commandButtonGap() + 8);
            if (closeButton != null && closeButton.isMouseOver(mouseX, mouseY)) {
                onClose();
            } else if (mouseX < panelX - 3 || mouseX >= panelX + panelWidth + 3
                    || mouseY < panelY - 3 || mouseY >= panelBottom) {
                onClose();
            }
            return true;
        }
        // A click on the visible world outside the tactical panel dismisses it
        // without issuing an order. Keep clicks within the frame (including its
        // border) for the actual buttons so compact GUI scales remain usable.
        if (button == GLFW.GLFW_MOUSE_BUTTON_LEFT) {
            int panelWidth = Math.max(1, Math.min(238, width - 16));
            int panelX = (width - panelWidth) / 2;
            int panelY = panelTop();
            int panelBottom = Math.min(height - 2, panelY + headerHeight()
                + 7 * commandButtonHeight() + 6 * commandButtonGap() + 8);
            if (mouseX < panelX - 3 || mouseX >= panelX + panelWidth + 3
                    || mouseY < panelY - 3 || mouseY >= panelBottom) {
                onClose();
                return true;
            }
            // The squad heading doubles as a refresh target. Players using a
            // mouse or touch-style controls can verify their squad without R
            // or a middle mouse button. Keep the hit area above all orders.
            if (mouseX >= panelX && mouseX < panelX + panelWidth
                    && mouseY >= panelY && mouseY < panelY + headerHeight()) {
                requestManualRefresh();
                return true;
            }
        }
        // Vanilla ignores clicks on inactive buttons without explaining why.
        // Give mouse users the same actionable server/status feedback that the
        // numbered keyboard shortcuts already provide, without sending an order.
        if (button == GLFW.GLFW_MOUSE_BUTTON_LEFT) {
            for (Button orderButton : orderButtons) {
                if (orderButton.visible && !orderButton.active
                        && mouseX >= orderButton.getX()
                        && mouseX < orderButton.getX() + orderButton.getWidth()
                        && mouseY >= orderButton.getY()
                        && mouseY < orderButton.getY() + orderButton.getHeight()) {
                    if (minecraft != null && minecraft.player != null) {
                        minecraft.player.displayClientMessage(unavailableHelp(), true);
                    }
                    return true;
                }
            }
        }
        // Extra mouse buttons may be bound to other actions. Do not forward
        // them to widgets: only an explicit primary click may execute an order.
        if (button != GLFW.GLFW_MOUSE_BUTTON_LEFT) return true;
        return super.mouseClicked(mouseX, mouseY, button);
    }

    // Mouse wheel moves keyboard focus through the tactical commands without
    // sending any order. This allows quick one-handed selection while preserving
    // Enter/Space activation and the existing numbered shortcuts.
    @Override public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        // An old wheel event must not close the replacement screen.
        if (minecraft == null || minecraft.screen != this || !minecraft.isWindowActive()) return true;
        // Invalid pointer coordinates must not bypass panel bounds or carry a partial gesture.
        if (!Double.isFinite(mouseX) || !Double.isFinite(mouseY)) {
            pendingWheelScroll = 0;
            return true;
        }
        if (!isOriginalDimension() || !isPlayerClockValid()
                || !minecraft.player.isAlive() || minecraft.player.isSpectator()) {
            onClose();
            return true;
        }
        // Synchronize widget hitboxes and focus before processing input between ticks.
        refreshOrderAvailability();
        // Wheel navigation is local to the tactical panel. Scrolling over the
        // visible world must not silently change the selected combat order.
        // Discard a partial trackpad gesture on exit so returning to the panel
        // cannot complete an old scroll and unexpectedly select another order.
        int panelWidth = Math.max(1, Math.min(238, width - 16));
        int panelX = (width - panelWidth) / 2;
        int panelY = panelTop();
        int panelBottom = Math.min(height - 2, panelY + headerHeight()
            + 7 * commandButtonHeight() + 6 * commandButtonGap() + 8);
        if (mouseX < panelX - 3 || mouseX >= panelX + panelWidth + 3
                || mouseY < panelY - 3 || mouseY >= panelBottom) {
            pendingWheelScroll = 0;
            // The world is visible but this is still a modal tactical screen.
            // Do not delegate outside-panel wheel events to focused widgets:
            // they could change the selected combat command unexpectedly.
            return true;
        }
        // Only vertical scrolling changes the selected combat order. Horizontal
        // trackpad swipes are often used for navigation between desktops/pages;
        // treating them as squad input could leave a dangerous attack command
        // focused without the player intending to select it.
        // Diagonal touchpad gestures are common. If horizontal movement
        // dominates or ties vertical movement, treat the gesture as horizontal navigation rather than
        // selecting a potentially dangerous attack or retreat order.
        // Also discard malformed horizontal deltas from input devices: they
        // must not turn an ambiguous gesture into a combat-order selection.
        // Clear the accumulated fraction so a later vertical scroll starts
        // cleanly instead of completing a discarded diagonal gesture.
        if (!Double.isFinite(scrollX) || !Double.isFinite(scrollY) || scrollY == 0
                || Math.abs(scrollX) >= Math.abs(scrollY)) {
            pendingWheelScroll = 0;
            // A horizontal or horizontal-dominant gesture must not fall through
            // to vanilla focus navigation, which may select a combat order.
            return true;
        }
        // Reject non-finite input before it can poison the accumulated fraction.
        double delta = scrollY;
        if (!Double.isFinite(delta)) {
            pendingWheelScroll = 0;
            return true;
        }
        // Trackpads send fractional deltas. Accumulate them so a tiny gesture
        // does not skip an entire command, while preserving fast wheel input.
        // Opposite fractional gestures cancel one another instead of discarding
        // the earlier fraction. Otherwise a 0.6 up / 0.6 down gesture could
        // unexpectedly advance focus despite zero net scrolling.
        // Bound each event BEFORE adding it to the accumulator. A finite but
        // enormous trackpad delta could otherwise overflow the sum to Infinity,
        // leaving the menu's wheel navigation permanently unresponsive.
        double boundedDelta = Math.max(-3.0, Math.min(3.0, delta));
        pendingWheelScroll += boundedDelta;
        if (Math.abs(pendingWheelScroll) < 1.0) return true;
        int direction = pendingWheelScroll > 0 ? -1 : 1;
        int wholeSteps = (int) Math.floor(Math.abs(pendingWheelScroll));
        pendingWheelScroll -= Math.copySign(wholeSteps, pendingWheelScroll);
        // Limit a single gesture to three controls. Huge scroll bursts should
        // not wrap all the way around and appear to have done nothing.
        java.util.List<Button> selectable = selectableControls();
        if (selectable.isEmpty()) {
            // Never carry an unconsumed wheel gesture into a later menu state.
            // A server refresh may temporarily remove every selectable control;
            // otherwise the next available command could receive stale input.
            pendingWheelScroll = 0;
            return true;
        }
        int current = selectable.indexOf(getFocused());
        // A single event may contain several wheel notches. Honour each notch
        // rather than silently dropping fast wheel/trackpad input; cap the
        // number of steps to keep unusually large deltas predictable.
        int steps = Math.min(3, wholeSteps);
        // Without keyboard focus, begin at the edge matching the wheel direction.
        // One notch selects the edge action; a multi-notch wheel event advances
        // the remaining steps rather than silently discarding them.
        // When nothing is focused, the first wheel gesture must select the
        // nearest edge action regardless of how many notches the device bundles.
        // Otherwise a three-notch burst can skip straight into a combat order
        // before the player has seen which command received focus.
        int next = current < 0
            ? (direction > 0 ? Math.min(steps - 1, selectable.size() - 1)
                : Math.max(0, selectable.size() - steps))
            // Stop at the first/last control instead of wrapping from Close
            // to Attack. Further wheel notches at the edge are harmless.
            : Math.max(0, Math.min(selectable.size() - 1, current + direction * steps));
        setFocused(selectable.get(next));
        return true;
    }

    @Override public boolean isPauseScreen() { return false; }
}
