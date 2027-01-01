package app.pillion

import app.pillion.core.AaCursorZone
import app.pillion.core.AaDockFocusController
import app.pillion.core.AaNavigationEffect
import app.pillion.core.ByteChannel
import app.pillion.core.DashSize
import app.pillion.core.HandlebarButton
import app.pillion.core.HandlebarCursorAction
import app.pillion.core.HandlebarDoubleTapDetector
import app.pillion.core.MirrorEngine
import app.pillion.core.ScreenSource
import app.pillion.core.encodeRoadNameUtf8
import app.pillion.core.display.BikeVendor
import app.pillion.core.display.DashProtocolKind
import app.pillion.core.display.DashViewportSpec
import app.pillion.core.display.DisplaySafeArea
import app.pillion.core.display.IntPixelRect
import app.pillion.core.display.MotorcycleFleetRegistry
import app.pillion.core.display.MotorcycleModelSpec
import app.pillion.core.display.ViewportResolutionStrategy
import app.pillion.core.i18n.AppLanguage
import app.pillion.core.i18n.stringsFor
import app.pillion.core.nowMs
import app.pillion.core.sleepMs
import app.pillion.protocol.NaviLiteCodec
import app.pillion.protocol.ServiceType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlin.concurrent.Volatile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DisplaySafeAreaFleetTest {

    @Test
    fun usable_content_rect_avoids_yamaha_left_zoom_overlay_and_outer_insets() {
        val safeArea = DisplaySafeArea(
            topInset = 4,
            bottomInset = 6,
            leftInset = 0,
            rightInset = 2,
            leftOverlayExclusionRect = IntPixelRect(0, 52, 54, 182),
        )
        val rect = safeArea.usableContentRect(viewportWidth = 480, viewportHeight = 234)
        assertEquals(54, rect.left)
        assertEquals(4, rect.top)
        assertEquals(478, rect.right)
        assertEquals(228, rect.bottom)
        assertEquals(424, rect.width)
        assertEquals(224, rect.height)

        // Visual focal center shifts right so vehicle chevron centers inside unobstructed area
        val (cx, cy) = safeArea.visualFocalCenterPx(480, 234)
        assertEquals(54 + 424 / 2, cx)
        assertEquals(4 + 224 / 2, cy)
    }

    @Test
    fun left_safe_area_snaps_within_0_to_64_px_with_2px_step_and_zero_vertical_padding() {
        assertEquals(54, DisplaySafeArea.DEFAULT_LEFT_SAFE_PX)
        assertEquals(0, DisplaySafeArea.snapLeftSafePx(-10))
        assertEquals(0, DisplaySafeArea.snapLeftSafePx(0))
        assertEquals(20, DisplaySafeArea.snapLeftSafePx(20))
        assertEquals(36, DisplaySafeArea.snapLeftSafePx(36))
        assertEquals(46, DisplaySafeArea.snapLeftSafePx(45))
        assertEquals(48, DisplaySafeArea.snapLeftSafePx(48))
        assertEquals(54, DisplaySafeArea.snapLeftSafePx(54))
        assertEquals(64, DisplaySafeArea.snapLeftSafePx(64))
        assertEquals(64, DisplaySafeArea.snapLeftSafePx(90))

        val fullMap = DisplaySafeArea().withLeftSafeWidth(0)
        val fullRect = fullMap.usableContentRect(viewportWidth = 480, viewportHeight = 234)
        assertEquals(0, fullMap.effectiveLeftSafePx)
        assertEquals(0, fullRect.left)
        assertEquals(480, fullRect.width)
        assertEquals(234, fullRect.height)

        val tuned = DisplaySafeArea().withLeftSafeWidth(46)
        val rect = tuned.usableContentRect(viewportWidth = 480, viewportHeight = 234)
        assertEquals(46, tuned.effectiveLeftSafePx)
        assertEquals(0, tuned.topInset)
        assertEquals(0, tuned.bottomInset)
        assertEquals(46, rect.left)
        assertEquals(0, rect.top)
        assertEquals(480, rect.right)
        assertEquals(234, rect.bottom)
    }

    @Test
    fun fleet_registry_resolves_xmax_234_and_mt_240_natively_and_accepts_third_party_vendors() {
        assertEquals(
            DashViewportSpec.YAMAHA_XMAX_480x234,
            MotorcycleFleetRegistry.resolveYamahaViewport("006-B3952-03"),
        )
        assertEquals(
            DashViewportSpec.YAMAHA_MT_480x240,
            MotorcycleFleetRegistry.resolveYamahaViewport("006-B4160-00"),
        )
        assertEquals(
            DashViewportSpec.YAMAHA_MT_480x240,
            MotorcycleFleetRegistry.resolveYamahaViewport("006-B4920-00"),
        )

        // Extensibility check: registering a future vendor (e.g. Honda / BMW) works dynamically
        val futureHonda = MotorcycleModelSpec(
            id = "honda-tft-test",
            vendor = BikeVendor.Honda,
            protocol = DashProtocolKind.ExtensibleCustom,
            nameZhTw = "Honda 測試車型",
            nameEn = "Honda Test Model",
            subtitleZhTw = "800×480 原生面板",
            subtitleEn = "800×480 Native Panel",
            viewportStrategy = ViewportResolutionStrategy.Fixed(DashViewportSpec(800, 480)),
            defaultSafeArea = DisplaySafeArea.NONE,
        )
        MotorcycleFleetRegistry.register(futureHonda)
        assertEquals(futureHonda, MotorcycleFleetRegistry.byIdOrDefault("honda-tft-test"))
    }

    @Test
    fun bilingual_strings_resolve_traditional_chinese_and_english_accurately() {
        val zh = stringsFor(AppLanguage.ZH_TW, systemIsChinese = false)
        val en = stringsFor(AppLanguage.EN, systemIsChinese = true)
        val sysZh = stringsFor(AppLanguage.SYSTEM, systemIsChinese = true)
        val sysEn = stringsFor(AppLanguage.SYSTEM, systemIsChinese = false)

        assertTrue(zh.isZh)
        assertFalse(en.isZh)
        assertTrue(sysZh.isZh)
        assertFalse(sysEn.isZh)
        assertTrue(zh.btnStartAa.contains("啟動"))
        assertTrue(en.btnStartAa.contains("Start"))
    }

    @Test
    fun handshake_first_configures_xmax_480x234_before_screen_start_and_forwards_handlebar_zoom() {
        val secDataRaw = "006-B3952-03".encodeToByteArray() + byteArrayOf(1, 2, 3, 4)
        val secDataPayload = ByteArray(secDataRaw.size) { i -> (secDataRaw[i].toInt() xor 0x0a).toByte() }
        val inbound =
            NaviLiteCodec.build(6, ServiceType.ESN_UPDATE, 0, byteArrayOf()) +
            NaviLiteCodec.build(6, ServiceType.SEC_DATA, 1, secDataPayload) +
            // Simulate rider pressing Yamaha handlebar [+] zoom (svc 51) before ACK of frame #1
            NaviLiteCodec.build(6, 51, 0, byteArrayOf()) +
            NaviLiteCodec.build(6, ServiceType.IMAGE_ACK, 0, byteArrayOf(1, 0))

        var closed = false
        var offset = 0
        val outboundServiceTypes = mutableListOf<Int>()
        val channel = object : ByteChannel {
            override fun open() {}
            override fun write(bytes: ByteArray) {
                if (NaviLiteCodec.hasMagicAt(bytes, 0) && bytes.size >= NaviLiteCodec.HEADER_SIZE) {
                    synchronized(outboundServiceTypes) {
                        outboundServiceTypes += NaviLiteCodec.serviceTypeAt(bytes, 0)
                    }
                }
            }
            override fun read(buffer: ByteArray): Int {
                if (closed) return -1
                if (offset < inbound.size) {
                    val n = minOf(buffer.size, inbound.size - offset)
                    inbound.copyInto(buffer, 0, offset, offset + n)
                    offset += n
                    return n
                }
                while (!closed) sleepMs(10)
                return -1
            }
            override fun close() {
                closed = true
            }
        }

        val events = mutableListOf<String>()
        val probe = object : ScreenSource {
            @Volatile var startedWidth = 0
            @Volatile var startedHeight = 0
            @Volatile var framesRequested = 0
            @Volatile var resolvedInfo = ""
            @Volatile var receivedZoomSvc = -1
            private var w = 480
            private var h = 240
            override fun resizeOutput(width: Int, height: Int) {
                w = width
                h = height
                events += "resize:${width}x${height}"
            }
            override fun start() {
                startedWidth = w
                startedHeight = h
                events += "start:${w}x${h}"
            }
            override fun latestFrame(): ByteArray? {
                framesRequested++
                return if (framesRequested == 1) byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()) else null
            }
            override fun stop() {}
        }

        val job = Job()
        val engine = MirrorEngine(
            channel = channel,
            screen = probe,
            startScreenAfterHandshake = true,
            onViewportResolved = { size: DashSize, part: String ->
                probe.resolvedInfo = "${size.width}x${size.height}:$part"
            },
            onDashCommand = { svc, _ ->
                probe.receivedZoomSvc = svc
            },
        )
        try {
            engine.start(CoroutineScope(job))
            val deadline = nowMs() + 4000
            while ((probe.receivedZoomSvc != 51 || probe.framesRequested < 2) && nowMs() < deadline) {
                sleepMs(15)
            }
            assertEquals("480x234:006-B3952-03", probe.resolvedInfo)
            assertEquals(480, probe.startedWidth)
            assertEquals(234, probe.startedHeight)
            assertEquals(listOf("resize:480x234", "start:480x234"), events.take(2))
            assertEquals(51, probe.receivedZoomSvc)
            val zoomCount = synchronized(outboundServiceTypes) {
                outboundServiceTypes.count { it == ServiceType.ZOOM }
            }
            assertTrue(zoomCount >= 2, "Expected MAP_ZOOM_LEVEL_UPDATE reply after svc=51, got $zoomCount")
        } finally {
            engine.stop()
            job.cancel()
        }
    }

    @Test
    fun encodeRoadNameUtf8_handles_traditional_chinese_and_truncates_on_utf8_boundaries() {
        val shortName = "彰162 卦山路15巷"
        assertEquals(shortName, encodeRoadNameUtf8(shortName).decodeToString())

        // 30 Chinese chars = 90 UTF-8 bytes; capped at 64 bytes -> 21 chars = 63 bytes, zero broken bytes.
        val longChinese = "中".repeat(30)
        val encoded = encodeRoadNameUtf8(longChinese, maxBytes = 64)
        assertTrue(encoded.size <= 64)
        assertEquals(63, encoded.size)
        val decoded = encoded.decodeToString()
        assertEquals("中".repeat(21), decoded)
        assertFalse(decoded.contains('\uFFFD'))
    }

    @Test
    fun handlebar_double_tap_detector_maps_nconnect_cursor_actions_and_flushes_opposite() {
        val job = Job()
        val scope = CoroutineScope(job)
        val actions = mutableListOf<HandlebarCursorAction>()
        val detector = HandlebarDoubleTapDetector(
            scope = scope,
            doubleTapWindowMs = 80L,
            onAction = { synchronized(actions) { actions.add(it) } },
        )
        try {
            // Double press DOWN (-) -> SELECT
            detector.onPress(HandlebarButton.DOWN_MINUS)
            sleepMs(20L)
            detector.onPress(HandlebarButton.DOWN_MINUS)
            assertEquals(listOf(HandlebarCursorAction.SELECT), synchronized(actions) { actions.toList() })

            // Double press UP (+) -> BACK
            synchronized(actions) { actions.clear() }
            detector.onPress(HandlebarButton.UP_PLUS)
            sleepMs(20L)
            detector.onPress(HandlebarButton.UP_PLUS)
            assertEquals(listOf(HandlebarCursorAction.BACK), synchronized(actions) { actions.toList() })

            // Opposite press flushes previous single immediately, then fires second after window
            synchronized(actions) { actions.clear() }
            detector.onPress(HandlebarButton.UP_PLUS)
            sleepMs(15L)
            detector.onPress(HandlebarButton.DOWN_MINUS)
            assertEquals(listOf(HandlebarCursorAction.MOVE_PREV), synchronized(actions) { actions.toList() })
            sleepMs(140L)
            assertEquals(
                listOf(HandlebarCursorAction.MOVE_PREV, HandlebarCursorAction.MOVE_NEXT),
                synchronized(actions) { actions.toList() },
            )
        } finally {
            detector.cancel()
            job.cancel()
        }
    }

    @Test
    fun aa_dock_focus_controller_locks_to_right_dock_and_switches_to_drawer_on_slot_2() {
        val ctrl = AaDockFocusController(dockSlotCount = 4, drawerSlotIndex = 2, highlightTimeoutMs = 5_000L)
        assertEquals(AaCursorZone.RIGHT_DOCK, ctrl.currentZone)
        assertEquals(null, ctrl.activeHighlightSlot(nowMs = 1_000L))

        // First MOVE_NEXT wakes slot 0, then 1, then 2 (All Apps), then 3 (Gemini)
        assertEquals(AaNavigationEffect.HighlightDockSlot(0), ctrl.onAction(HandlebarCursorAction.MOVE_NEXT, 1_000L))
        assertEquals(AaNavigationEffect.HighlightDockSlot(1), ctrl.onAction(HandlebarCursorAction.MOVE_NEXT, 1_100L))
        assertEquals(AaNavigationEffect.HighlightDockSlot(2), ctrl.onAction(HandlebarCursorAction.MOVE_NEXT, 1_200L))
        assertEquals(AaNavigationEffect.HighlightDockSlot(3), ctrl.onAction(HandlebarCursorAction.MOVE_NEXT, 1_250L))
        // Tapping slot 3 (Gemini) stays in RIGHT_DOCK
        assertEquals(
            AaNavigationEffect.TapDockSlot(slotIndex = 3, enterAppDrawer = false),
            ctrl.onAction(HandlebarCursorAction.SELECT, 1_280L),
        )
        assertEquals(AaCursorZone.RIGHT_DOCK, ctrl.currentZone)

        // Move to slot 2 (All Apps) and select -> transitions into APP_DRAWER
        assertEquals(AaNavigationEffect.HighlightDockSlot(0), ctrl.onAction(HandlebarCursorAction.MOVE_NEXT, 1_300L))
        assertEquals(AaNavigationEffect.HighlightDockSlot(1), ctrl.onAction(HandlebarCursorAction.MOVE_NEXT, 1_310L))
        assertEquals(AaNavigationEffect.HighlightDockSlot(2), ctrl.onAction(HandlebarCursorAction.MOVE_NEXT, 1_320L))
        assertEquals(
            AaNavigationEffect.TapDockSlot(slotIndex = 2, enterAppDrawer = true),
            ctrl.onAction(HandlebarCursorAction.SELECT, 1_340L),
        )
        assertEquals(AaCursorZone.APP_DRAWER, ctrl.currentZone)
        assertEquals(null, ctrl.activeHighlightSlot(1_350L))

        // Inside APP_DRAWER: +/- emits rotary steps
        assertEquals(AaNavigationEffect.RotaryStep(+1), ctrl.onAction(HandlebarCursorAction.MOVE_NEXT, 1_400L))
        assertEquals(AaNavigationEffect.RotaryStep(-1), ctrl.onAction(HandlebarCursorAction.MOVE_PREV, 1_500L))

        // Confirming an app in APP_DRAWER selects it and automatically returns to RIGHT_DOCK
        assertEquals(
            AaNavigationEffect.DrawerSelectAndReturnToDock,
            ctrl.onAction(HandlebarCursorAction.SELECT, 1_600L),
        )
        assertEquals(AaCursorZone.RIGHT_DOCK, ctrl.currentZone)

        // Back inside an app: +/- again controls only the right dock (slot 0..3)
        assertEquals(AaNavigationEffect.HighlightDockSlot(0), ctrl.onAction(HandlebarCursorAction.MOVE_NEXT, 2_000L))
        assertEquals(
            AaNavigationEffect.TapDockSlot(slotIndex = 0, enterAppDrawer = false),
            ctrl.onAction(HandlebarCursorAction.SELECT, 2_100L),
        )
        assertEquals(AaCursorZone.RIGHT_DOCK, ctrl.currentZone)
    }
}
