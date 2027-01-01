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
        fun fromName(raw: String?, fallback: HandlebarControlMode = AA_CURSOR): HandlebarControlMode {
            if (raw.equals("MEDIA_SKIP", ignoreCase = true)) return AA_CURSOR
            return entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: fallback
        }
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
    JUMP_RIGHT_DOCK,
    BACK,
}

/**
 * Distinguishes single-press, double-press, and (on `+`) triple-press on the two Yamaha handlebar
 * buttons (`+` / `-`) with immediate flush when the opposite button is pressed:
 * - Single `+` / `-`: `MOVE_PREV` / `MOVE_NEXT` (native AA rotary `-1` / `+1`)
 * - Double `-`: immediate `SELECT` (`DPAD_CENTER`)
 * - Double `+`: `JUMP_RIGHT_DOCK` (`DPAD_RIGHT`, jumps AA focus into the right-hand dock rail)
 * - Triple `+`: immediate `BACK` (`KEYCODE_BACK`)
 */
class HandlebarDoubleTapDetector(
    private val scope: CoroutineScope,
    private val doubleTapWindowMs: Long = DEFAULT_DOUBLE_TAP_WINDOW_MS,
    private val onAction: (HandlebarCursorAction) -> Unit,
) {
    private val lock = Any()
    private var pendingButton: HandlebarButton? = null
    private var pendingCount: Int = 0
    private var pendingJob: Job? = null

    fun onPress(rawButton: HandlebarButton, swapped: Boolean = false): String {
        val button = if (swapped) {
            if (rawButton == HandlebarButton.UP_PLUS) HandlebarButton.DOWN_MINUS else HandlebarButton.UP_PLUS
        } else {
            rawButton
        }

        var immediateAction: HandlebarCursorAction? = null
        var summary: String

        synchronized(lock) {
            val prev = pendingButton
            if (prev == button) {
                val newCount = pendingCount + 1
                pendingJob?.cancel()
                pendingJob = null
                if (button == HandlebarButton.DOWN_MINUS && newCount >= 2) {
                    // Double-press DOWN (-) -> immediate SELECT
                    pendingButton = null
                    pendingCount = 0
                    immediateAction = HandlebarCursorAction.SELECT
                    summary = "AA Cursor -> SELECT (double-tap)"
                } else if (button == HandlebarButton.UP_PLUS && newCount >= 3) {
                    // Triple-press UP (+) -> immediate BACK
                    pendingButton = null
                    pendingCount = 0
                    immediateAction = HandlebarCursorAction.BACK
                    summary = "AA Cursor -> BACK (triple-tap)"
                } else {
                    // Double-press UP (+): wait briefly for optional 3rd press (BACK), else fire JUMP_RIGHT_DOCK
                    pendingCount = newCount
                    val expectedCount = newCount
                    val actionToFire = actionFor(button, expectedCount)
                    pendingJob = scope.launch {
                        delay(doubleTapWindowMs)
                        val toFire = synchronized(lock) {
                            if (pendingButton == button && pendingCount == expectedCount) {
                                pendingButton = null
                                pendingCount = 0
                                pendingJob = null
                                actionToFire
                            } else {
                                null
                            }
                        }
                        if (toFire != null) {
                            onAction(toFire)
                        }
                    }
                    summary = "AA Cursor -> ${actionToFire.name} (awaiting triple-tap)"
                }
            } else {
                if (prev != null && pendingCount > 0) {
                    // Opposite button pressed while waiting: flush previous pending press(es) immediately
                    pendingJob?.cancel()
                    pendingJob = null
                    immediateAction = actionFor(prev, pendingCount)
                    pendingButton = null
                    pendingCount = 0
                }
                pendingButton = button
                pendingCount = 1
                val single = actionFor(button, 1)
                pendingJob = scope.launch {
                    delay(doubleTapWindowMs)
                    val toFire = synchronized(lock) {
                        if (pendingButton == button && pendingCount == 1) {
                            pendingButton = null
                            pendingCount = 0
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
                    "AA Cursor -> ${single.name} (awaiting multi-tap)"
                }
            }
        }

        immediateAction?.let(onAction)
        return summary
    }

    fun cancel() {
        synchronized(lock) {
            pendingJob?.cancel()
            pendingJob = null
            pendingButton = null
            pendingCount = 0
        }
    }

    private fun actionFor(button: HandlebarButton, count: Int): HandlebarCursorAction = when (button) {
        HandlebarButton.UP_PLUS -> when {
            count >= 3 -> HandlebarCursorAction.BACK
            count == 2 -> HandlebarCursorAction.JUMP_RIGHT_DOCK
            else -> HandlebarCursorAction.MOVE_PREV
        }
        HandlebarButton.DOWN_MINUS -> when {
            count >= 2 -> HandlebarCursorAction.SELECT
            else -> HandlebarCursorAction.MOVE_NEXT
        }
    }

    companion object {
        const val DEFAULT_DOUBLE_TAP_WINDOW_MS = 350L
    }
}
