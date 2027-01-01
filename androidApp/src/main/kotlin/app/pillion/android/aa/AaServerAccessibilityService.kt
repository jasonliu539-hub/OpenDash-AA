package app.pillion.android.aa

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import app.pillion.MainActivity
import app.pillion.core.Logger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Targeted AccessibilityService scoped strictly to `com.google.android.projection.gearhead` that
 * automates clicking:
 * - Taiwan `zh-TW`: `啟用資訊娛樂主機伺服器` / `中止資訊娛樂主機伺服器`
 * - HK/Other Chinese: `啟動車機伺服器` / `停止車機伺服器` / `启动车机服务器` / `停止车机服务器`
 * - English: `Start head unit server` / `Stop head unit server`
 *
 * IMPORTANT: Never probe `127.0.0.1:5277` with an empty TCP `Socket().connect() + close()`!
 * Android Auto's Head Unit Server hands every `accept()`ed socket to its car service with no timeout,
 * so any TCP probe that closes without speaking AAP wedges port 5277 deaf until restarted.
 * Also supports [TargetAction.RESTART_SERVER] (`中止` -> `啟用`) to automatically heal a wedged server!
 */
class AaServerAccessibilityService : AccessibilityService() {

    enum class TargetAction {
        START_SERVER,
        STOP_SERVER,
        /** Two-step Stop -> Start cycle to un-wedge a silent/deaf Android Auto Head Unit Server. */
        RESTART_SERVER,
    }

    private data class PendingTask(
        val action: TargetAction,
        val deadlineMs: Long,
        val returnToPillion: Boolean,
        var restartStoppedFirst: Boolean = false,
        var holdUntilMs: Long = 0L,
        var overflowClickedAtMs: Long = 0L,
        var overflowAttempts: Int = 0,
        var completing: Boolean = false,
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pollRunnable = object : Runnable {
        override fun run() {
            val task = pendingTask ?: return
            stepAutomation(task)
            if (pendingTask != null) {
                mainHandler.postDelayed(this, POLL_INTERVAL_MS)
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _serviceConnected.value = true
        Logger.d("aa-auto: AaServerAccessibilityService connected")
        if (pendingTask != null) {
            schedulePoll()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val task = pendingTask ?: return
        val pkg = event?.packageName?.toString()
        if (pkg != null && pkg != AA_PACKAGE && !pkg.startsWith("com.android.systemui")) return
        stepAutomation(task)
    }

    private fun schedulePoll() {
        mainHandler.removeCallbacks(pollRunnable)
        mainHandler.postDelayed(pollRunnable, 120L)
    }

    private fun stepAutomation(task: PendingTask) {
        if (task.completing) return
        val now = SystemClock.elapsedRealtime()
        if (now > task.deadlineMs) {
            Logger.d("aa-auto: task ${task.action} expired after timeout; disarming")
            pendingTask = null
            mainHandler.removeCallbacks(pollRunnable)
            return
        }
        if (now < task.holdUntilMs) return

        val roots = collectAaWindowRoots()
        if (roots.isEmpty()) return

        // For RESTART_SERVER: Phase 1 wants STOP_SERVER; once stopped (or already stopped), Phase 2 wants START_SERVER.
        val wantStartNow = when (task.action) {
            TargetAction.START_SERVER -> true
            TargetAction.STOP_SERVER -> false
            TargetAction.RESTART_SERVER -> task.restartStoppedFirst
        }

        // 1. Check if the overflow menu PopupWindow is open and shows either target or opposite item
        for (root in roots) {
            val targetNode = findServerMenuNode(root, wantStart = wantStartNow)
            if (targetNode != null) {
                val label = targetNode.text ?: targetNode.contentDescription ?: task.action.name
                if (clickNodeOrAncestor(targetNode)) {
                    Logger.d("aa-auto: clicked '$label' (action=${task.action}, wantStart=$wantStartNow)")
                    Log.i(TAG, "Clicked '$label' (action=${task.action}, wantStart=$wantStartNow)")
                    if (task.action == TargetAction.RESTART_SERVER && !task.restartStoppedFirst) {
                        // Phase 1 (Stop) done! Wait 650ms for AA HeadUnitServerService to tear down, then reopen overflow to Start!
                        task.restartStoppedFirst = true
                        task.overflowAttempts = 0
                        task.overflowClickedAtMs = 0L
                        task.holdUntilMs = now + 650L
                        return
                    }
                    finishTaskAfterDelay(task, dismissPopupFirst = false)
                    return
                }
            }

            val oppositeNode = findServerMenuNode(root, wantStart = !wantStartNow)
            if (oppositeNode != null) {
                val label = oppositeNode.text ?: oppositeNode.contentDescription ?: "opposite"
                if (task.action == TargetAction.RESTART_SERVER && !task.restartStoppedFirst) {
                    // Menu already shows "啟用資訊娛樂主機伺服器" (server was already stopped) — click it right now!
                    if (clickNodeOrAncestor(oppositeNode)) {
                        Logger.d("aa-auto: restart saw server already stopped; clicked '$label' directly")
                        task.restartStoppedFirst = true
                        finishTaskAfterDelay(task, dismissPopupFirst = false)
                        return
                    }
                } else {
                    Logger.d("aa-auto: server already in desired state for ${task.action} (menu shows '$label'); returning")
                    Log.i(TAG, "Server already in desired state for ${task.action} (menu shows '$label')")
                    finishTaskAfterDelay(task, dismissPopupFirst = true)
                    return
                }
            }
        }

        // 2. Otherwise find and click the top-right 3-dots "More options" / "更多選項" / "其他選項" button.
        // If we already opened the overflow menu MAX_OVERFLOW_ATTEMPTS times and still didn't find
        // the Head Unit Server item, AA Developer Mode is almost certainly not enabled yet — stop
        // immediately and return to OpenDash-AA instead of hijacking the screen!
        if (task.overflowAttempts >= MAX_OVERFLOW_ATTEMPTS && now - task.overflowClickedAtMs >= 900L) {
            Logger.d("aa-auto: Head Unit Server menu item missing after ${task.overflowAttempts} overflow opens (AA Developer Mode not enabled); disarming and returning")
            Log.w(TAG, "AA Developer Mode appears disabled (server menu item missing); aborting automation")
            onDeveloperModeMissing?.invoke()
            finishTaskAfterDelay(task, dismissPopupFirst = true)
            return
        }
        if (now - task.overflowClickedAtMs >= OVERFLOW_RETRY_MS && task.overflowAttempts < MAX_OVERFLOW_ATTEMPTS) {
            for (root in roots) {
                val overflow = findOverflowMenuButton(root)
                if (overflow != null && clickNodeOrAncestor(overflow)) {
                    task.overflowClickedAtMs = now
                    task.overflowAttempts++
                    Logger.d("aa-auto: opened overflow menu (attempt=${task.overflowAttempts}, desc='${overflow.contentDescription}')")
                    Log.i(TAG, "Opened overflow menu (attempt=${task.overflowAttempts}, desc='${overflow.contentDescription}')")
                    return
                }
            }
        }
    }

    private fun collectAaWindowRoots(): List<AccessibilityNodeInfo> {
        val result = ArrayList<AccessibilityNodeInfo>(4)
        runCatching {
            windows?.forEach { win ->
                val r = win.root ?: return@forEach
                val pkg = r.packageName?.toString().orEmpty()
                if (pkg == AA_PACKAGE) {
                    result.add(r)
                }
            }
        }
        rootInActiveWindow?.let { active ->
            val pkg = active.packageName?.toString().orEmpty()
            if (pkg == AA_PACKAGE && result.none { it == active }) {
                result.add(0, active)
            }
        }
        return result
    }

    private fun finishTaskAfterDelay(task: PendingTask, dismissPopupFirst: Boolean) {
        task.completing = true
        mainHandler.removeCallbacks(pollRunnable)
        // Give Android Auto ample time (~450ms) to dismiss its overflow popup and commit
        // starting/stopping HeadUnitServerService before navigating back to OpenDash-AA.
        mainHandler.postDelayed({
            pendingTask = null
            if (dismissPopupFirst) {
                performGlobalAction(GLOBAL_ACTION_BACK)
            }
            mainHandler.postDelayed({
                performGlobalAction(GLOBAL_ACTION_BACK)
                if (task.returnToPillion) {
                    // Wait for GLOBAL_ACTION_BACK animation to settle so Android 14+ does not
                    // drop or race the startActivity(MainActivity) transition.
                    mainHandler.postDelayed({
                        launchReturnToOpenDash(task.action)
                        // Safety verification: if still on AA Settings (or not back in our app),
                        // retry bringing MainActivity to front once after 550ms.
                        mainHandler.postDelayed({
                            val activePkg = rootInActiveWindow?.packageName?.toString().orEmpty()
                            if (activePkg != applicationContext.packageName) {
                                Logger.d("aa-auto: still in '$activePkg' after return; retrying MainActivity launch")
                                launchReturnToOpenDash(task.action)
                            }
                        }, 550L)
                    }, 380L)
                }
            }, if (dismissPopupFirst) 300L else 120L)
        }, 450L)
    }

    private fun launchReturnToOpenDash(action: TargetAction) {
        runCatching {
            val backIntent = Intent(applicationContext, MainActivity::class.java).apply {
                if (action == TargetAction.STOP_SERVER) {
                    this.action = app.pillion.android.CaptureService.ACTION_RETURN_HOME
                }
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP,
                )
            }
            startActivity(backIntent)
        }
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        mainHandler.removeCallbacks(pollRunnable)
        if (instance === this) {
            instance = null
            _serviceConnected.value = false
        }
        super.onDestroy()
    }

    /**
     * Matches any localized Android Auto Head Unit Server menu item:
     * - `zh-TW` (Google official): `啟用資訊娛樂主機伺服器` / `中止資訊娛樂主機伺服器`
     * - `zh-HK` / alt Traditional: `啟動車機伺服器` / `停止車機伺服器` / `啟動主機伺服器` / `停止主機伺服器`
     * - `zh-CN`: `启用资讯娱乐主机服务器` / `启动车机服务器` / `中止资讯娱乐主机服务器` / `停止车机服务器`
     * - `en`: `Start head unit server` / `Stop head unit server`
     */
    private fun findServerMenuNode(root: AccessibilityNodeInfo, wantStart: Boolean): AccessibilityNodeInfo? {
        val exactPhrases = if (wantStart) START_SERVER_PHRASES else STOP_SERVER_PHRASES
        for (phrase in exactPhrases) {
            val found = runCatching { root.findAccessibilityNodeInfosByText(phrase) }
                .getOrNull()
                ?.firstOrNull { node ->
                    matchesServerAction(combinedLabel(node), wantStart)
                }
            if (found != null) return found
        }
        return traverseFirst(root) { node ->
            matchesServerAction(combinedLabel(node), wantStart)
        }
    }

    private fun findOverflowMenuButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val byDescOrId = traverseFirst(root) { node ->
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val viewId = node.viewIdResourceName?.lowercase().orEmpty()
            val cls = node.className?.toString().orEmpty()
            val descMatch = desc.isNotEmpty() && OVERFLOW_DESCRIPTIONS.any {
                desc.equals(it, ignoreCase = true) || desc.contains(it, ignoreCase = true)
            }
            val idMatch = viewId.contains("overflow") || viewId.contains("more_button")
            val clsMatch = cls.contains("OverflowMenuButton", ignoreCase = true)
            (descMatch || idMatch || clsMatch) && hasClickableSelfOrAncestor(node)
        }
        if (byDescOrId != null) return byDescOrId

        // Geometric fallback: top-right Toolbar / ActionBar button
        val dm = resources.displayMetrics
        val minRightX = (dm.widthPixels * 0.80f).toInt()
        val maxTopY = (dm.heightPixels * 0.19f).toInt()
        val maxBtnSize = (dm.widthPixels * 0.24f).toInt()
        val rect = Rect()
        return traverseFirst(root) { node ->
            node.getBoundsInScreen(rect)
            if (rect.width() !in 24..maxBtnSize || rect.height() !in 24..maxBtnSize) {
                return@traverseFirst false
            }
            if (rect.centerX() < minRightX || rect.centerY() !in 16..maxTopY) {
                return@traverseFirst false
            }
            val cls = node.className?.toString().orEmpty()
            val looksLikeActionIcon = cls.contains("Image", ignoreCase = true) ||
                cls.contains("Button", ignoreCase = true) ||
                cls.contains("ActionMenu", ignoreCase = true) ||
                node.childCount == 0
            looksLikeActionIcon && hasClickableSelfOrAncestor(node)
        }
    }

    private fun combinedLabel(node: AccessibilityNodeInfo): String {
        val t = node.text?.toString()?.trim().orEmpty()
        val d = node.contentDescription?.toString()?.trim().orEmpty()
        return if (t.isNotEmpty() && d.isNotEmpty() && t != d) "$t $d" else t.ifEmpty { d }
    }

    private fun traverseFirst(
        node: AccessibilityNodeInfo?,
        predicate: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo? {
        if (node == null) return null
        if (predicate(node)) return node
        val count = node.childCount
        for (i in 0 until count) {
            val found = traverseFirst(node.getChild(i), predicate)
            if (found != null) return found
        }
        return null
    }

    private fun hasClickableSelfOrAncestor(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 5) {
            if (cur.isClickable) return true
            cur = cur.parent
            depth++
        }
        return false
    }

    private fun clickNodeOrAncestor(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 6) {
            if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            cur = cur.parent
            depth++
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    companion object {
        private const val TAG = "PillionAA-Auto"
        const val AA_PACKAGE = "com.google.android.projection.gearhead"
        private const val AA_SETTINGS_ACTIVITY =
            "com.google.android.projection.gearhead.companion.settings.DefaultSettingsActivity"
        private const val TASK_TIMEOUT_MS = 6_000L
        private const val POLL_INTERVAL_MS = 220L
        private const val OVERFLOW_RETRY_MS = 750L
        private const val MAX_OVERFLOW_ATTEMPTS = 2

        private val SERVER_NOUNS = listOf(
            "資訊娛樂主機伺服器",
            "资讯娱乐主机服务器",
            "車機伺服器",
            "主機伺服器",
            "车机服务器",
            "主机服务器",
            "head unit server",
            "headunit server",
        )

        private val START_VERBS = listOf(
            "啟用",
            "啟動",
            "開啟",
            "開始",
            "启用",
            "启动",
            "开启",
            "start",
            "enable",
        )

        private val STOP_VERBS = listOf(
            "中止",
            "停止",
            "停用",
            "關閉",
            "結束",
            "终止",
            "关闭",
            "stop",
            "halt",
            "disable",
        )

        private val START_SERVER_PHRASES = listOf(
            "啟用資訊娛樂主機伺服器",
            "啟動資訊娛樂主機伺服器",
            "啟動車機伺服器",
            "啟用車機伺服器",
            "開啟車機伺服器",
            "启动车机服务器",
            "启用资讯娱乐主机服务器",
            "Start head unit server",
        )

        private val STOP_SERVER_PHRASES = listOf(
            "中止資訊娛樂主機伺服器",
            "停止資訊娛樂主機伺服器",
            "停止車機伺服器",
            "中止車機伺服器",
            "關閉車機伺服器",
            "停止车机服务器",
            "中止资讯娱乐主机服务器",
            "Stop head unit server",
        )

        private val OVERFLOW_DESCRIPTIONS = listOf(
            "更多選項",
            "其他選項",
            "更多选项",
            "其他选项",
            "More options",
        )

        internal fun matchesServerAction(label: String, wantStart: Boolean): Boolean {
            if (label.isBlank()) return false
            val hasNoun = SERVER_NOUNS.any { label.contains(it, ignoreCase = true) }
            if (!hasNoun) return false
            val verbs = if (wantStart) START_VERBS else STOP_VERBS
            return verbs.any { label.contains(it, ignoreCase = true) }
        }

        @Volatile private var instance: AaServerAccessibilityService? = null
        @Volatile private var pendingTask: PendingTask? = null
        @Volatile var onDeveloperModeMissing: (() -> Unit)? = null

        private val _serviceConnected = MutableStateFlow(false)
        val serviceConnected: StateFlow<Boolean> = _serviceConnected.asStateFlow()

        val isAutomationInFlight: Boolean
            get() {
                val t = pendingTask ?: return false
                return SystemClock.elapsedRealtime() <= t.deadlineMs
            }

        /** Immediately disarm any pending AA settings automation so it never lingers in background. */
        fun cancelPendingTask() {
            val hadTask = pendingTask != null
            pendingTask = null
            instance?.mainHandler?.removeCallbacksAndMessages(null)
            if (hadTask) {
                Logger.d("aa-auto: pending task cancelled")
            }
        }

        /** Check Android system Settings.Secure in addition to live service connection. */
        fun isEnabledInSettings(context: Context): Boolean {
            if (_serviceConnected.value || instance != null) return true
            val expected = ComponentName(context, AaServerAccessibilityService::class.java).flattenToString()
            val expectedShort = ComponentName(context, AaServerAccessibilityService::class.java).flattenToShortString()
            val enabled = runCatching {
                Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            }.getOrNull().orEmpty()
            return enabled.split(':').any {
                it.equals(expected, ignoreCase = true) || it.equals(expectedShort, ignoreCase = true)
            }
        }

        /**
         * Arm the Accessibility automation and open Android Auto's `DefaultSettingsActivity` to click
         * Start (`啟用資訊娛樂主機伺服器`), Stop (`中止資訊娛樂主機伺服器`), or Restart (`中止` -> `啟用`).
         */
        fun requestToggleServer(
            context: Context,
            action: TargetAction,
            returnToPillion: Boolean,
        ): Boolean {
            if (!isEnabledInSettings(context)) {
                Logger.d("aa-auto: Accessibility service not enabled; skipping automated $action")
                return false
            }
            if (isAutomationInFlight) {
                Logger.d("aa-auto: automation already in flight; coalescing $action")
                return true
            }
            pendingTask = PendingTask(
                action = action,
                deadlineMs = SystemClock.elapsedRealtime() + TASK_TIMEOUT_MS,
                returnToPillion = returnToPillion,
            )
            instance?.schedulePoll()
            Logger.d("aa-auto: armed $action and launching AA settings")
            return openAaDeveloperSettings(context)
        }

        fun openAaDeveloperSettings(context: Context): Boolean {
            val aaIntent = Intent().apply {
                setClassName(AA_PACKAGE, AA_SETTINGS_ACTIVITY)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            return try {
                context.startActivity(aaIntent)
                true
            } catch (_: Throwable) {
                try {
                    val appInfo = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.parse("package:$AA_PACKAGE")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(appInfo)
                    false
                } catch (e: Throwable) {
                    Log.e(TAG, "Unable to launch Android Auto settings", e)
                    false
                }
            }
        }

        fun openSystemAccessibilitySettings(context: Context) {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
        }

        fun openOwnAppDetailsSettings(context: Context) {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
        }
    }
}
