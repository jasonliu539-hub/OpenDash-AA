package app.pillion.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * How Yamaha left-handlebar `+` (svc=51) / `-` (svc=52) buttons behave while streaming:
 * - [AA_CURSOR]: NConnect-style Android Auto rotary focus control (single `+`/`-` moves focus ring,
 *   double `-` selects / enters, double `+` goes back).
 * - [MEDIA_SKIP]: System media track skip (`+` next track, `-` previous track).
 * - [OFF]: Ignore handlebar button packets.
 */
enum class HandlebarControlMode {
    AA_CURSOR,
    MEDIA_SKIP,
    OFF;

    companion object {
        fun fromName(raw: String?, fallback: HandlebarControlMode = AA_CURSOR): HandlebarControlMode =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: fallback
    }
}

enum class HandlebarButton {
    UP_PLUS,
    DOWN_MINUS,
}

enum class HandlebarCursorAction {
    MOVE_PREV,
    MOVE_NEXT,
    SELECT,
    BACK,
}

enum class AaCursorZone {
    /** Locked to the 3 right-hand dock icons (App 1, App 2, All Apps / Drawer). */
    RIGHT_DOCK,
    /** Inside the All Apps drawer: full AA rotary navigation until Select or Back returns to RIGHT_DOCK. */
    APP_DRAWER,
}

sealed class AaNavigationEffect {
    /** Move/show the cyan highlight box on right-dock [slotIndex] (0=top app, 1=middle app, 2=all apps). */
    data class HighlightDockSlot(val slotIndex: Int) : AaNavigationEffect()
    /** Tap right-dock [slotIndex] (and hide the highlight box). If [enterAppDrawer] is true, switch to rotary drawer mode. */
    data class TapDockSlot(val slotIndex: Int, val enterAppDrawer: Boolean) : AaNavigationEffect()
    /** Move native AA rotary focus inside the All Apps drawer (`delta = -1` or `+1`). */
    data class RotaryStep(val delta: Int) : AaNavigationEffect()
    /** Press DPAD_CENTER inside the All Apps drawer and return to RIGHT_DOCK mode. */
    data object DrawerSelectAndReturnToDock : AaNavigationEffect()
    /** Press BACK and return to RIGHT_DOCK mode (hiding any dock highlight). */
    data object BackAndReturnToDock : AaNavigationEffect()
}

/**
 * Pure state machine implementing rider-requested 2-zone Android Auto handlebar control:
 * - In [AaCursorZone.RIGHT_DOCK] (default inside any app): `▲`/`▼` only cycles the 4 right-hand dock icons
 *   (0 = top app, 1 = middle app, 2 = all apps / split-screen, 3 = Gemini voice); double-press `▼` confirms
 *   (taps that icon); confirming slot 2 enters [AaCursorZone.APP_DRAWER].
 * - In [AaCursorZone.APP_DRAWER]: `▲`/`▼` drives native AA rotary focus across all apps / cards;
 *   double-press `▼` confirms (`DPAD_CENTER`) and immediately returns to [AaCursorZone.RIGHT_DOCK];
 *   double-press `▲` sends `BACK` and immediately returns to [AaCursorZone.RIGHT_DOCK].
 */
class AaDockFocusController(
    private val dockSlotCount: Int = DEFAULT_DOCK_SLOT_COUNT,
    private val drawerSlotIndex: Int = DEFAULT_DRAWER_SLOT_INDEX,
    private val highlightTimeoutMs: Long = DEFAULT_HIGHLIGHT_TIMEOUT_MS,
) {
    private val lock = Any()
    private var zone: AaCursorZone = AaCursorZone.RIGHT_DOCK
    private var selectedSlot: Int = 0
    private var lastHighlightAtMs: Long = 0L

    val currentZone: AaCursorZone
        get() = synchronized(lock) { zone }

    /** Returns the active dock slot `0..2` if the highlight should be drawn right now, or `null` if hidden. */
    fun activeHighlightSlot(nowMs: Long = nowMs()): Int? = synchronized(lock) {
        if (zone != AaCursorZone.RIGHT_DOCK || lastHighlightAtMs == 0L) return null
        if (nowMs - lastHighlightAtMs > highlightTimeoutMs) {
            lastHighlightAtMs = 0L
            return null
        }
        selectedSlot
    }

    fun onAction(action: HandlebarCursorAction, nowMs: Long = nowMs()): AaNavigationEffect = synchronized(lock) {
        when (zone) {
            AaCursorZone.RIGHT_DOCK -> {
                val visible = lastHighlightAtMs != 0L && (nowMs - lastHighlightAtMs <= highlightTimeoutMs)
                when (action) {
                    HandlebarCursorAction.MOVE_NEXT -> {
                        selectedSlot = if (!visible) 0 else (selectedSlot + 1) % dockSlotCount
                        lastHighlightAtMs = nowMs
                        AaNavigationEffect.HighlightDockSlot(selectedSlot)
                    }
                    HandlebarCursorAction.MOVE_PREV -> {
                        selectedSlot = if (!visible) dockSlotCount - 1 else (selectedSlot - 1 + dockSlotCount) % dockSlotCount
                        lastHighlightAtMs = nowMs
                        AaNavigationEffect.HighlightDockSlot(selectedSlot)
                    }
                    HandlebarCursorAction.SELECT -> {
                        val slot = selectedSlot.coerceIn(0, dockSlotCount - 1)
                        lastHighlightAtMs = 0L
                        val enterDrawer = slot == drawerSlotIndex
                        if (enterDrawer) {
                            zone = AaCursorZone.APP_DRAWER
                        }
                        AaNavigationEffect.TapDockSlot(slotIndex = slot, enterAppDrawer = enterDrawer)
                    }
                    HandlebarCursorAction.BACK -> {
                        lastHighlightAtMs = 0L
                        AaNavigationEffect.BackAndReturnToDock
                    }
                }
            }
            AaCursorZone.APP_DRAWER -> {
                when (action) {
                    HandlebarCursorAction.MOVE_PREV -> AaNavigationEffect.RotaryStep(-1)
                    HandlebarCursorAction.MOVE_NEXT -> AaNavigationEffect.RotaryStep(+1)
                    HandlebarCursorAction.SELECT -> {
                        zone = AaCursorZone.RIGHT_DOCK
                        lastHighlightAtMs = 0L
                        AaNavigationEffect.DrawerSelectAndReturnToDock
                    }
                    HandlebarCursorAction.BACK -> {
                        zone = AaCursorZone.RIGHT_DOCK
                        lastHighlightAtMs = 0L
                        AaNavigationEffect.BackAndReturnToDock
                    }
                }
            }
        }
    }

    fun reset() {
        synchronized(lock) {
            zone = AaCursorZone.RIGHT_DOCK
            selectedSlot = 0
            lastHighlightAtMs = 0L
        }
    }

    companion object {
        const val DEFAULT_DOCK_SLOT_COUNT = 4
        const val DEFAULT_DRAWER_SLOT_INDEX = 2
        const val DEFAULT_HIGHLIGHT_TIMEOUT_MS = 5_000L
    }
}

/**
 * Distinguishes single-press vs double-press on the two Yamaha handlebar buttons (`+` / `-`)
 * with immediate flush when the opposite button is pressed so alternating navigation stays snappy.
 */
class HandlebarDoubleTapDetector(
    private val scope: CoroutineScope,
    private val doubleTapWindowMs: Long = DEFAULT_DOUBLE_TAP_WINDOW_MS,
    private val onAction: (HandlebarCursorAction) -> Unit,
) {
    private val lock = Any()
    private var pendingButton: HandlebarButton? = null
    private var pendingJob: Job? = null

    fun onPress(rawButton: HandlebarButton, swapped: Boolean = false): String {
        val button = if (swapped) {
            if (rawButton == HandlebarButton.UP_PLUS) HandlebarButton.DOWN_MINUS else HandlebarButton.UP_PLUS
        } else {
            rawButton
        }

        var immediateAction: HandlebarCursorAction? = null
        var secondaryAction: HandlebarCursorAction? = null
        var summary: String

        synchronized(lock) {
            val prev = pendingButton
            if (prev == button) {
                // Double press on the same button within the window -> SELECT (-) or BACK (+)
                pendingJob?.cancel()
                pendingJob = null
                pendingButton = null
                val action = when (button) {
                    HandlebarButton.DOWN_MINUS -> HandlebarCursorAction.SELECT
                    HandlebarButton.UP_PLUS -> HandlebarCursorAction.BACK
                }
                immediateAction = action
                summary = "AA Cursor -> ${action.name} (double-tap)"
            } else {
                if (prev != null) {
                    // Opposite button pressed while waiting: flush previous single press immediately
                    pendingJob?.cancel()
                    pendingJob = null
                    pendingButton = null
                    immediateAction = singleActionFor(prev)
                }
                pendingButton = button
                val single = singleActionFor(button)
                pendingJob = scope.launch {
                    delay(doubleTapWindowMs)
                    val toFire = synchronized(lock) {
                        if (pendingButton == button) {
                            pendingButton = null
                            pendingJob = null
                            single
                        } else {
                            null
                        }
                    }
                    if (toFire != null) {
                        onAction(toFire)
                    }
                }
                summary = if (immediateAction != null) {
                    "AA Cursor -> ${immediateAction.name} + pending ${single.name}"
                } else {
                    "AA Cursor -> ${single.name} (awaiting double-tap)"
                }
            }
        }

        immediateAction?.let(onAction)
        secondaryAction?.let(onAction)
        return summary
    }

    fun cancel() {
        synchronized(lock) {
            pendingJob?.cancel()
            pendingJob = null
            pendingButton = null
        }
    }

    private fun singleActionFor(button: HandlebarButton): HandlebarCursorAction = when (button) {
        HandlebarButton.UP_PLUS -> HandlebarCursorAction.MOVE_PREV
        HandlebarButton.DOWN_MINUS -> HandlebarCursorAction.MOVE_NEXT
    }

    companion object {
        const val DEFAULT_DOUBLE_TAP_WINDOW_MS = 600L
    }
}
