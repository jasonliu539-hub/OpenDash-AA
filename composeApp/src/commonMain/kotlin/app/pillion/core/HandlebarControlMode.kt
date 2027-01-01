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
        const val DEFAULT_DOUBLE_TAP_WINDOW_MS = 420L
    }
}
