package app.pillion.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pillion.core.AppInfo
import app.pillion.core.CastMode
import app.pillion.core.MirrorState
import app.pillion.core.display.DashContentMode
import app.pillion.core.display.DisplaySafeArea
import app.pillion.core.display.IntPixelRect
import app.pillion.core.i18n.LocalAppStrings
import app.pillion.resources.Res
import app.pillion.resources.app_icon
import org.jetbrains.compose.resources.painterResource
import kotlin.math.roundToInt

/** Android `KeyEvent` constants used for AA quick-control buttons in commonMain. */
private const val AA_KEYCODE_HOME = 3
private const val AA_KEYCODE_BACK = 4

/** Android `MotionEvent` action constants forwarded to [onMultiTouch]. */
private const val TOUCH_ACTION_DOWN = 0
private const val TOUCH_ACTION_UP = 1
private const val TOUCH_ACTION_MOVE = 2
private const val TOUCH_ACTION_POINTER_DOWN = 5
private const val TOUCH_ACTION_POINTER_UP = 6

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HomeScreen(
    isDevBuild: Boolean = false,
    state: MirrorState,
    castMode: CastMode,
    homeResetVersion: Long = 0L,
    bikeSummary: String,
    resolvedViewport: String?,
    aaStatusText: String?,
    contentMode: DashContentMode,
    onContentModeChange: (DashContentMode) -> Unit,
    safeArea: DisplaySafeArea,
    onSafeAreaChange: ((DisplaySafeArea) -> Unit)? = null,
    showDashSimOverlay: Boolean = true,
    onShowDashSimOverlayChange: ((Boolean) -> Unit)? = null,
    simulatorEnabled: Boolean = false,
    onTriggerSimIgnitionOff: (() -> Boolean)? = null,
    previewImage: ImageBitmap?,
    onPreviewTouch: ((action: Int, normX: Float, normY: Float) -> Unit)?,
    onMultiTouch: ((croppedActiveOnly: Boolean, actionCode: Int, actionIndex: Int, pointers: List<Triple<Int, Float, Float>>) -> Unit)? = null,
    onAaKey: ((keycode: Int) -> Unit)? = null,
    onSetFullscreenLandscape: ((Boolean) -> Unit)? = null,
    accessibilityEnabled: Boolean,
    autoStartAaServer: Boolean,
    onOpenSettings: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    val s = LocalAppStrings.current
    val isActive = castMode != CastMode.NONE ||
        state is MirrorState.Connecting ||
        state is MirrorState.Streaming ||
        state is MirrorState.Broadcasting

    // Never display a residual or stale frame once the projection session has stopped
    val activePreview = if (isActive) previewImage else null

    // Crop out the dead left Yamaha +/- black margin when simulated bezel overlay is turned off
    var cropActiveAaOnly by rememberSaveable { mutableStateOf(true) }
    var fullscreenAa by rememberSaveable { mutableStateOf(false) }
    var isTouchingPreview by remember { mutableStateOf(false) }

    // Automatically collapse fullscreen controller & clear touch lock when session stops or returns home
    LaunchedEffect(homeResetVersion, isActive) {
        if (!isActive || homeResetVersion > 0L) {
            if (!isActive) {
                fullscreenAa = false
                isTouchingPreview = false
            }
        }
    }

    // Automatically exit fullscreen controller if user switches away from AA mode
    if (fullscreenAa && contentMode != DashContentMode.ANDROID_AUTO) {
        fullscreenAa = false
    }

    DisposableEffect(fullscreenAa) {
        onSetFullscreenLandscape?.invoke(fullscreenAa)
        onDispose {
            if (fullscreenAa) {
                onSetFullscreenLandscape?.invoke(false)
            }
        }
    }

    BackHandler(enabled = fullscreenAa) {
        fullscreenAa = false
    }

    // Fullscreen Landscape Android Auto Touchpad Controller (fills 6.8" phone height with non-overlapping side rail)
    if (fullscreenAa && contentMode == DashContentMode.ANDROID_AUTO) {
        FullscreenAaTouchController(
            state = state,
            isActive = isActive,
            aaStatusText = aaStatusText,
            safeArea = safeArea,
            previewImage = activePreview,
            onPreviewTouch = onPreviewTouch,
            onMultiTouch = onMultiTouch,
            onAaKey = onAaKey,
            onStart = onStart,
            onStop = {
                fullscreenAa = false
                onStop()
            },
            onExitFullscreen = { fullscreenAa = false },
        )
        return
    }

    val scrollState = rememberScrollState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // 1. Header Bar
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Image(
                painter = painterResource(Res.drawable.app_icon),
                contentDescription = s.appTitle,
                modifier = Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)),
            )
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = s.appTitle,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(Modifier.width(6.dp))
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                    ) {
                        Text(
                            text = "v${AppInfo.VERSION}",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
                Text(
                    text = s.appSubtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onOpenSettings) {
                Icon(
                    Icons.Filled.Settings,
                    contentDescription = s.settingsTitle,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Spacer(Modifier.height(8.dp))

        // Active Bike & Native Viewport Badge
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.fillMaxWidth().clickable(onClick = onOpenSettings),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = bikeSummary,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f),
                )
                if (isDevBuild && !resolvedViewport.isNullOrBlank()) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = resolvedViewport,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        // 2. Output Mode Segmented Selector (Android Auto vs 1:1 Calibration Grid — Dev only)
        if (isDevBuild) {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                val modes = listOf(
                    DashContentMode.ANDROID_AUTO to s.modeAndroidAuto,
                    DashContentMode.CALIBRATION_GRID to s.modeCalibration,
                )
                modes.forEachIndexed { idx, (mode, label) ->
                    SegmentedButton(
                        selected = contentMode == mode,
                        onClick = { onContentModeChange(mode) },
                        shape = SegmentedButtonDefaults.itemShape(idx, modes.size),
                    ) {
                        Text(label, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
        }

        // 3. Scrollable Center Content (verticalScroll disabled while finger is touching AA canvas!)
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(scrollState, enabled = !isTouchingPreview),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (contentMode == DashContentMode.ANDROID_AUTO && autoStartAaServer && !accessibilityEnabled) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    modifier = Modifier.fillMaxWidth().clickable(onClick = onOpenSettings),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = s.labelAccessibilityStatus,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                            )
                            Text(
                                text = s.accessibilityNotGranted,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = s.btnGrantAccessibility,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }

            // Live Interactive Dashboard Preview Card
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(horizontal = 8.dp, vertical = 10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = s.previewCardTitle,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        if (isDevBuild && !showDashSimOverlay && contentMode == DashContentMode.ANDROID_AUTO && safeArea.effectiveLeftSafePx > 0) {
                            Spacer(Modifier.width(6.dp))
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                modifier = Modifier.clickable { cropActiveAaOnly = !cropActiveAaOnly },
                            ) {
                                Text(
                                    text = if (cropActiveAaOnly) s.btnCropActiveAaOnly else s.btnShowFullDashFrame,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                )
                            }
                        }
                    }

                    // Pure-UI Simulated Yamaha 480x272 Bezel Toggle + Live Left Safe-Area Quick Stepper (Dev only)
                    if (isDevBuild) {
                        Spacer(Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { onShowDashSimOverlayChange?.invoke(!showDashSimOverlay) }
                                    .padding(end = 6.dp),
                            ) {
                                Switch(
                                    checked = showDashSimOverlay,
                                    onCheckedChange = { onShowDashSimOverlayChange?.invoke(it) },
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = s.labelShowDashSimOverlay,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }

                            if (onSafeAreaChange != null) {
                                val curLeft = DisplaySafeArea.snapLeftSafePx(safeArea.effectiveLeftSafePx)
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = MaterialTheme.colorScheme.surface,
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                                    ) {
                                        Text(
                                            text = " − ",
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.Bold,
                                            color = if (curLeft > DisplaySafeArea.MIN_LEFT_SAFE_PX) {
                                                MaterialTheme.colorScheme.primary
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                                            },
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(6.dp))
                                                .clickable(enabled = curLeft > DisplaySafeArea.MIN_LEFT_SAFE_PX) {
                                                    onSafeAreaChange(
                                                        safeArea.withLeftSafeWidth(curLeft - DisplaySafeArea.LEFT_SAFE_STEP_PX),
                                                    )
                                                }
                                                .padding(horizontal = 6.dp, vertical = 4.dp),
                                        )
                                        Text(
                                            text = "${curLeft}px",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontFamily = FontFamily.Monospace,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.padding(horizontal = 4.dp),
                                        )
                                        Text(
                                            text = " + ",
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.Bold,
                                            color = if (curLeft < DisplaySafeArea.MAX_LEFT_SAFE_PX) {
                                                MaterialTheme.colorScheme.primary
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                                            },
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(6.dp))
                                                .clickable(enabled = curLeft < DisplaySafeArea.MAX_LEFT_SAFE_PX) {
                                                    onSafeAreaChange(
                                                        safeArea.withLeftSafeWidth(curLeft + DisplaySafeArea.LEFT_SAFE_STEP_PX),
                                                    )
                                                }
                                                .padding(horizontal = 6.dp, vertical = 4.dp),
                                        )
                                    }
                                }
                            }
                        }

                        if (contentMode == DashContentMode.ANDROID_AUTO && !aaStatusText.isNullOrBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = aaStatusText,
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 4.dp),
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))

                    if (showDashSimOverlay) {
                        // Full 480x272 Yamaha XMAX 4.2" TFT Simulation Assembly (Pure UI ONLY — zero effect on 480x234 JPEG!)
                        val activeW = (activePreview?.width ?: DisplaySafeArea.XMAX_FULL_PANEL_WIDTH).coerceAtLeast(1)
                        val activeH = (activePreview?.height ?: DisplaySafeArea.XMAX_ACTIVE_CANVAS_HEIGHT).coerceAtLeast(1)
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .border(1.5.dp, Color(0xFF2B3A4E), RoundedCornerShape(10.dp))
                                .background(Color(0xFF05070B)),
                        ) {
                            // Top 38px Simulated Yamaha Native Status Bar (480x38 -> restores 480x234 to 480x272 visual panel)
                            SimulatedYamahaTopStatusBar(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(
                                        DisplaySafeArea.XMAX_FULL_PANEL_WIDTH.toFloat() /
                                            DisplaySafeArea.XMAX_TOP_STATUS_BAR_PX.toFloat(),
                                    ),
                            )
                            // Bottom 480x234 Active NaviLite Canvas + Left 0~45px +/- Overlay & Safe-Area Dashed Line
                            AaPreviewCanvasBox(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(activeW.toFloat() / activeH.toFloat()),
                                state = state,
                                isActive = isActive,
                                contentMode = contentMode,
                                aaStatusText = aaStatusText,
                                safeArea = safeArea,
                                previewImage = activePreview,
                                croppedActiveOnly = false,
                                showSimLeftOverlay = true,
                                clipCorners = false,
                                onTouchActiveChanged = { active -> isTouchingPreview = active },
                                onPreviewTouch = onPreviewTouch,
                                onMultiTouch = onMultiTouch,
                            )
                        }
                    } else {
                        val useCroppedAa = contentMode == DashContentMode.ANDROID_AUTO && cropActiveAaOnly
                        val usableRect: IntPixelRect? = if (activePreview != null && useCroppedAa) {
                            safeArea.usableContentRect(activePreview.width, activePreview.height)
                        } else {
                            null
                        }
                        val aspect = when {
                            usableRect != null && usableRect.height > 0 ->
                                usableRect.width.toFloat() / usableRect.height.toFloat()
                            activePreview != null && activePreview.height > 0 ->
                                activePreview.width.toFloat() / activePreview.height.toFloat()
                            useCroppedAa -> {
                                val u = safeArea.usableContentRect(480, 234)
                                u.width.toFloat() / u.height.coerceAtLeast(1).toFloat()
                            }
                            else -> 480f / 234f
                        }

                        AaPreviewCanvasBox(
                            modifier = Modifier
                                .fillMaxWidth()
                                .aspectRatio(aspect),
                            state = state,
                            isActive = isActive,
                            contentMode = contentMode,
                            aaStatusText = aaStatusText,
                            safeArea = safeArea,
                            previewImage = activePreview,
                            croppedActiveOnly = useCroppedAa,
                            showSimLeftOverlay = false,
                            clipCorners = true,
                            onTouchActiveChanged = { active -> isTouchingPreview = active },
                            onPreviewTouch = onPreviewTouch,
                            onMultiTouch = onMultiTouch,
                        )
                    }

                    // Quick AA Hardware Keys & 1-Tap Fullscreen Landscape Touchpad Button (Zoom buttons removed)
                    if (contentMode == DashContentMode.ANDROID_AUTO) {
                        Spacer(Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            OutlinedButton(
                                onClick = { onAaKey?.invoke(AA_KEYCODE_BACK) },
                                enabled = isActive,
                                modifier = Modifier.weight(1f).height(38.dp),
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Text(s.btnAaBack, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                            }
                            OutlinedButton(
                                onClick = { onAaKey?.invoke(AA_KEYCODE_HOME) },
                                enabled = isActive,
                                modifier = Modifier.weight(1f).height(38.dp),
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Text(s.btnAaHome, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        FilledTonalButton(
                            onClick = {
                                if (!isActive) onStart()
                                fullscreenAa = true
                            },
                            modifier = Modifier.fillMaxWidth().height(42.dp),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Text(
                                text = s.btnExpandFullscreenAa,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }

                    // Simulator / Test Page "Simulate Ignition Off" Button (Dev only)
                    if (isDevBuild && simulatorEnabled && isActive && onTriggerSimIgnitionOff != null) {
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = { onTriggerSimIgnitionOff() },
                            modifier = Modifier.fillMaxWidth().height(40.dp),
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = MaterialTheme.colorScheme.error,
                            ),
                        ) {
                            Text(
                                text = s.btnSimIgnitionOff,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }

                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = s.previewTouchHint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
            }

            // Live Stream Telemetry OR Quick Guide
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.fillMaxWidth(),
            ) {
                when (state) {
                    is MirrorState.Streaming -> {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.size(10.dp).clip(CircleShape).background(Color(0xFF2ED573)))
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = if (contentMode == DashContentMode.ANDROID_AUTO) s.statusStreamingAa else s.statusStreamingCalibration,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = "${state.kbPerFrame} KB / frame · ${resolvedViewport ?: "1:1 Native"}",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                Text(
                                    text = formatFps(state.fps),
                                    fontSize = 30.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                Text(
                                    text = "FPS",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    is MirrorState.Error -> {
                        Column(Modifier.fillMaxWidth().padding(16.dp)) {
                            Text(
                                text = s.statusDisconnected,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.error,
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = state.message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                    else -> {
                        Column(Modifier.fillMaxWidth().padding(16.dp)) {
                            Text(
                                text = s.quickGuideTitle,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                            )
                            Spacer(Modifier.height(8.dp))
                            s.quickGuideSteps.forEachIndexed { index, step ->
                                StepRow(index + 1, step)
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        // 4. Primary Start / Stop Button
        val buttonLabel = when {
            isActive && contentMode == DashContentMode.CALIBRATION_GRID -> s.btnStopCalibration
            isActive -> s.btnStopAa
            contentMode == DashContentMode.CALIBRATION_GRID -> s.btnStartCalibration
            else -> s.btnStartAa
        }
        Button(
            onClick = if (isActive) onStop else onStart,
            modifier = Modifier.fillMaxWidth().height(54.dp),
            shape = RoundedCornerShape(16.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isActive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            ),
        ) {
            Text(
                text = buttonLabel,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

/**
 * Fullscreen Landscape Android Auto Touchpad Controller:
 * - Fills 100% of the phone's landscape height with the active Android Auto canvas (cropping out the
 *   dead left Yamaha black band so every pixel is interactive AA UI).
 * - Places a dedicated non-overlapping control rail on the right (`✕ 收合`, `◀ 返回`, `● 首頁`, `+`, `−`, FPS).
 */
@Composable
private fun FullscreenAaTouchController(
    state: MirrorState,
    isActive: Boolean,
    aaStatusText: String?,
    safeArea: DisplaySafeArea,
    previewImage: ImageBitmap?,
    onPreviewTouch: ((action: Int, normX: Float, normY: Float) -> Unit)?,
    onMultiTouch: ((croppedActiveOnly: Boolean, actionCode: Int, actionIndex: Int, pointers: List<Triple<Int, Float, Float>>) -> Unit)?,
    onAaKey: ((keycode: Int) -> Unit)?,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onExitFullscreen: () -> Unit,
) {
    val s = LocalAppStrings.current
    val usableAspect = if (previewImage != null && previewImage.height > 0) {
        val u = safeArea.usableContentRect(previewImage.width, previewImage.height)
        u.width.toFloat() / u.height.coerceAtLeast(1).toFloat()
    } else {
        val u = safeArea.usableContentRect(480, 234)
        u.width.toFloat() / u.height.coerceAtLeast(1).toFloat()
    }

    Row(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF05070A))
            .safeDrawingPadding()
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Giant AA Touch Canvas taking all available space on the left
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
            contentAlignment = Alignment.Center,
        ) {
            AaPreviewCanvasBox(
                modifier = Modifier
                    .fillMaxHeight()
                    .aspectRatio(usableAspect, matchHeightConstraintsFirst = true),
                state = state,
                isActive = isActive,
                contentMode = DashContentMode.ANDROID_AUTO,
                aaStatusText = aaStatusText,
                safeArea = safeArea,
                previewImage = previewImage,
                croppedActiveOnly = true,
                showSimLeftOverlay = false,
                clipCorners = true,
                onTouchActiveChanged = {},
                onPreviewTouch = onPreviewTouch,
                onMultiTouch = onMultiTouch,
            )
        }

        Spacer(Modifier.width(8.dp))

        // Dedicated non-overlapping right control rail
        Column(
            modifier = Modifier
                .width(78.dp)
                .fillMaxHeight()
                .clip(RoundedCornerShape(14.dp))
                .background(Color(0xFF141922))
                .padding(6.dp),
            verticalArrangement = Arrangement.SpaceBetween,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            RailButton(
                label = s.btnExitFullscreenAa,
                bgColor = Color(0xFF2B3545),
                textColor = Color.White,
                onClick = onExitFullscreen,
            )

            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (!isActive) {
                    RailButton(
                        label = "▶ Start",
                        bgColor = MaterialTheme.colorScheme.primary,
                        textColor = MaterialTheme.colorScheme.onPrimary,
                        onClick = onStart,
                    )
                } else {
                    RailButton(
                        label = s.btnAaHome,
                        bgColor = Color(0xFF1F2735),
                        textColor = Color(0xFFE2E8F0),
                        onClick = { onAaKey?.invoke(AA_KEYCODE_HOME) },
                    )
                    RailButton(
                        label = s.btnAaBack,
                        bgColor = Color(0xFF1F2735),
                        textColor = Color(0xFFE2E8F0),
                        onClick = { onAaKey?.invoke(AA_KEYCODE_BACK) },
                    )
                    RailButton(
                        label = s.btnStopAa,
                        bgColor = Color(0xFF6B1D28),
                        textColor = Color(0xFFFFD6DB),
                        onClick = onStop,
                    )
                }
            }

            // Live FPS / Status pill at bottom of rail
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (state is MirrorState.Streaming) {
                    Text(
                        text = "${formatFps(state.fps)} FPS",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF2ED573),
                    )
                    Text(
                        text = "${state.kbPerFrame} KB",
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Color(0xFF94A3B8),
                    )
                } else {
                    Text(
                        text = "AA Live",
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Color(0xFF94A3B8),
                    )
                }
            }
        }
    }
}

@Composable
private fun RailButton(
    label: String,
    bgColor: Color,
    textColor: Color,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = bgColor,
        modifier = Modifier
            .fillMaxWidth()
            .height(40.dp)
            .clickable(onClick = onClick),
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 4.dp)) {
            Text(
                text = label,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = textColor,
                textAlign = TextAlign.Center,
                maxLines = 1,
            )
        }
    }
}

/**
 * Pure-UI Simulated Yamaha XMAX 300 `480×38` Top Status Bar (restores `480×234` active canvas to full `480×272` visual ratio).
 * Drawn strictly in Compose UI — NEVER written to any Bitmap, GL Pbuffer, or outgoing JPEG stream.
 */
@Composable
private fun SimulatedYamahaTopStatusBar(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .background(Color(0xFF06090F)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "12:30",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    color = Color(0xFFE2E8F0),
                )
                Spacer(Modifier.width(8.dp))
                // Signal bars schematic
                Canvas(Modifier.size(width = 14.dp, height = 10.dp)) {
                    val barW = size.width / 5.5f
                    for (i in 0..3) {
                        val frac = (i + 1) / 4f
                        val bh = size.height * frac
                        drawRect(
                            color = Color(0xFF7DD3FC),
                            topLeft = Offset(i * (barW * 1.4f), size.height - bh),
                            size = Size(barW, bh),
                        )
                    }
                }
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "BT",
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    color = Color(0xFF38BDF8),
                )
            }

            // Yamaha [APP] icon schematic + 38px OEM caption
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .border(1.dp, Color(0xFF38BDF8), RoundedCornerShape(3.dp))
                        .padding(horizontal = 4.dp, vertical = 1.dp),
                ) {
                    Text(
                        text = "APP",
                        fontSize = 8.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        color = Color(0xFF7DD3FC),
                    )
                }
                Spacer(Modifier.width(8.dp))
                // Battery icon schematic
                Canvas(Modifier.size(width = 18.dp, height = 10.dp)) {
                    val bodyW = size.width * 0.85f
                    drawRoundRect(
                        color = Color(0xFF94A3B8),
                        topLeft = Offset.Zero,
                        size = Size(bodyW, size.height),
                        cornerRadius = CornerRadius(2f, 2f),
                        style = Stroke(width = 1.4f),
                    )
                    drawRect(
                        color = Color(0xFF94A3B8),
                        topLeft = Offset(bodyW, size.height * 0.25f),
                        size = Size(size.width - bodyW, size.height * 0.5f),
                    )
                    drawRect(
                        color = Color(0xFF4ADE80),
                        topLeft = Offset(2f, 2f),
                        size = Size((bodyW - 4f).coerceAtLeast(1f), (size.height - 4f).coerceAtLeast(1f)),
                    )
                }
            }
        }
        // Subtle bottom separator between top 38px OEM status bar and 480x234 NaviLite canvas
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(1.dp)
                .background(Color(0xFF1E3A5F)),
        )
    }
}

/**
 * Interactive AA / Calibration render surface supporting:
 * - 1-finger tap, drag, list scroll, and map pan (with parent `verticalScroll` suppression!)
 * - 2-finger pinch-to-zoom (`ACTION_POINTER_DOWN` / `ACTION_MOVE` / `ACTION_POINTER_UP`)
 * - Optional active-AA-only cropping (`croppedActiveOnly = true`) OR pure-UI simulated Yamaha left `0~45px`
 *   `+` / `-` button boxes & dashed safe-area boundary line (`showSimLeftOverlay = true`).
 */
@Composable
private fun AaPreviewCanvasBox(
    modifier: Modifier,
    state: MirrorState,
    isActive: Boolean,
    contentMode: DashContentMode,
    aaStatusText: String?,
    safeArea: DisplaySafeArea,
    previewImage: ImageBitmap?,
    croppedActiveOnly: Boolean,
    showSimLeftOverlay: Boolean = false,
    clipCorners: Boolean = true,
    onTouchActiveChanged: (Boolean) -> Unit,
    onPreviewTouch: ((action: Int, normX: Float, normY: Float) -> Unit)?,
    onMultiTouch: ((croppedActiveOnly: Boolean, actionCode: Int, actionIndex: Int, pointers: List<Triple<Int, Float, Float>>) -> Unit)?,
) {
    val s = LocalAppStrings.current
    val shapeMod = if (clipCorners) {
        modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFF0A0C10))
            .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f), RoundedCornerShape(10.dp))
    } else {
        modifier.background(Color(0xFF0A0C10))
    }
    Box(
        modifier = shapeMod
            .pointerInput(contentMode, croppedActiveOnly, onMultiTouch, onPreviewTouch) {
                if (contentMode != DashContentMode.ANDROID_AUTO || (onMultiTouch == null && onPreviewTouch == null)) {
                    return@pointerInput
                }
                awaitEachGesture {
                    // Map arbitrary Compose PointerId Long values to compact Android pointer slots 0..9
                    val slotMap = LinkedHashMap<Long, Int>()
                    var lastPointers: List<Triple<Int, Float, Float>> = emptyList()
                    onTouchActiveChanged(true)
                    try {
                        while (true) {
                            // Intercept in Initial pass & consume so parent verticalScroll never steals vertical map pans!
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val w = size.width.coerceAtLeast(1).toFloat()
                            val h = size.height.coerceAtLeast(1).toFloat()

                            fun allocateSlot(): Int {
                                for (candidate in 0..9) {
                                    if (!slotMap.containsValue(candidate)) return candidate
                                }
                                return 0
                            }

                            // 1. Detect newly pressed pointers before building snapshot
                            val newlyDown = event.changes.filter { it.pressed && !it.previousPressed }
                            for (ch in newlyDown) {
                                if (!slotMap.containsKey(ch.id.value)) {
                                    slotMap[ch.id.value] = allocateSlot()
                                }
                            }

                            // Current pressed pointers ordered consistently
                            val activeChanges = event.changes.filter { it.pressed || it.previousPressed }
                            val currentPressed = event.changes.filter { it.pressed }

                            fun buildPointerList(changes: List<androidx.compose.ui.input.pointer.PointerInputChange>): List<Triple<Int, Float, Float>> =
                                changes.mapNotNull { c ->
                                    val slot = slotMap[c.id.value] ?: return@mapNotNull null
                                    val nx = (c.position.x / w).coerceIn(0f, 1f)
                                    val ny = (c.position.y / h).coerceIn(0f, 1f)
                                    Triple(slot, nx, ny)
                                }

                            fun dispatch(actionCode: Int, actionIdx: Int, list: List<Triple<Int, Float, Float>>) {
                                if (list.isEmpty()) return
                                lastPointers = list
                                if (onMultiTouch != null) {
                                    onMultiTouch(croppedActiveOnly, actionCode, actionIdx.coerceIn(0, list.lastIndex), list)
                                } else if (onPreviewTouch != null && list.size == 1) {
                                    val first = list.first()
                                    if (actionCode == TOUCH_ACTION_DOWN || actionCode == TOUCH_ACTION_MOVE || actionCode == TOUCH_ACTION_UP) {
                                        onPreviewTouch(actionCode, first.second, first.third)
                                    }
                                }
                            }

                            // Emit DOWN / POINTER_DOWN
                            if (newlyDown.isNotEmpty()) {
                                val list = buildPointerList(currentPressed)
                                for (ch in newlyDown) {
                                    val slot = slotMap[ch.id.value] ?: 0
                                    val idx = list.indexOfFirst { it.first == slot }.coerceAtLeast(0)
                                    val action = if (list.size == 1) TOUCH_ACTION_DOWN else TOUCH_ACTION_POINTER_DOWN
                                    dispatch(action, idx, list)
                                }
                            }

                            // Emit MOVE if any still-pressed pointer moved
                            val moved = currentPressed.any { !it.previousPressed.not() && it.position != it.previousPosition }
                            if (moved && currentPressed.isNotEmpty()) {
                                val list = buildPointerList(currentPressed)
                                dispatch(TOUCH_ACTION_MOVE, 0, list)
                            }

                            // Emit POINTER_UP / UP for released pointers
                            val newlyUp = event.changes.filter { !it.pressed && it.previousPressed }
                            if (newlyUp.isNotEmpty()) {
                                var workingChanges = activeChanges.filter { slotMap.containsKey(it.id.value) }.toMutableList()
                                for (ch in newlyUp) {
                                    val slot = slotMap[ch.id.value] ?: continue
                                    val listBeforeRemove = buildPointerList(workingChanges)
                                    val idx = listBeforeRemove.indexOfFirst { it.first == slot }.coerceAtLeast(0)
                                    val action = if (listBeforeRemove.size <= 1) TOUCH_ACTION_UP else TOUCH_ACTION_POINTER_UP
                                    dispatch(action, idx, listBeforeRemove)
                                    workingChanges.removeAll { it.id == ch.id }
                                    slotMap.remove(ch.id.value)
                                }
                            }

                            event.changes.forEach { it.consume() }
                            if (currentPressed.isEmpty()) {
                                lastPointers = emptyList()
                                break
                            }
                        }
                    } finally {
                        // Safety release if gesture was cancelled mid-drag so AA never holds a stuck pointer
                        if (lastPointers.isNotEmpty()) {
                            val first = lastPointers.first()
                            onMultiTouch?.invoke(croppedActiveOnly, TOUCH_ACTION_UP, 0, listOf(first))
                        }
                        onTouchActiveChanged(false)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        if (previewImage == null) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(16.dp),
            ) {
                if (state is MirrorState.Connecting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(28.dp),
                        strokeWidth = 3.dp,
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = aaStatusText?.takeIf { it.isNotBlank() } ?: s.statusConnectingDash,
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color(0xFFD0D7E2),
                        textAlign = TextAlign.Center,
                    )
                } else {
                    Text(
                        text = aaStatusText?.takeIf { it.isNotBlank() && isActive } ?: s.previewHiddenScreenOffOk,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF9AA5B4),
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }

        if (previewImage != null || showSimLeftOverlay) {
            Canvas(Modifier.fillMaxSize()) {
                if (previewImage != null) {
                    if (croppedActiveOnly && contentMode == DashContentMode.ANDROID_AUTO) {
                        val u = safeArea.usableContentRect(previewImage.width, previewImage.height)
                        drawImage(
                            image = previewImage,
                            srcOffset = IntOffset(u.left, u.top),
                            srcSize = IntSize(u.width, u.height),
                            dstOffset = IntOffset.Zero,
                            dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()),
                            filterQuality = FilterQuality.Low,
                        )
                    } else {
                        drawImage(
                            image = previewImage,
                            dstOffset = IntOffset.Zero,
                            dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()),
                            filterQuality = FilterQuality.None,
                        )
                    }
                }

                // Pure-UI Simulated Yamaha Left 0~45px +/- OEM Buttons & Safe-Area Dashed Guide Line
                // (Strictly drawn on Compose UI layer ONLY — NEVER touches OffscreenGlSurfaceRenderer or JPEG bytes!)
                if (showSimLeftOverlay && !croppedActiveOnly) {
                    val refW = (previewImage?.width ?: DisplaySafeArea.XMAX_FULL_PANEL_WIDTH).coerceAtLeast(1).toFloat()
                    val refH = (previewImage?.height ?: DisplaySafeArea.XMAX_ACTIVE_CANVAS_HEIGHT).coerceAtLeast(1).toFloat()
                    val sx = size.width / refW
                    val sy = size.height / refH

                    // 1. Simulated Yamaha OEM [+] & [-] zoom button boxes inside x = 0..45 px mid-section
                    val btnLeft = 2f * sx
                    val btnWidth = (DisplaySafeArea.XMAX_OEM_BUTTON_VISUAL_RIGHT_PX - 2).toFloat() * sx
                    val btnCorner = CornerRadius(6f * sx, 6f * sy)

                    val plusTop = 52f * sy
                    val plusH = 56f * sy
                    drawRoundRect(
                        color = Color(0x9E101826),
                        topLeft = Offset(btnLeft, plusTop),
                        size = Size(btnWidth, plusH),
                        cornerRadius = btnCorner,
                    )
                    drawRoundRect(
                        color = Color(0xCC64B5F6),
                        topLeft = Offset(btnLeft, plusTop),
                        size = Size(btnWidth, plusH),
                        cornerRadius = btnCorner,
                        style = Stroke(width = 1.5f),
                    )
                    val plusCx = btnLeft + btnWidth / 2f
                    val plusCy = plusTop + plusH / 2f
                    val symHalf = 5.5f * sx
                    drawLine(
                        color = Color(0xF0FFFFFF),
                        start = Offset(plusCx - symHalf, plusCy),
                        end = Offset(plusCx + symHalf, plusCy),
                        strokeWidth = 2.2f,
                    )
                    drawLine(
                        color = Color(0xF0FFFFFF),
                        start = Offset(plusCx, plusCy - symHalf),
                        end = Offset(plusCx, plusCy + symHalf),
                        strokeWidth = 2.2f,
                    )

                    val minusTop = 126f * sy
                    val minusH = 56f * sy
                    drawRoundRect(
                        color = Color(0x9E101826),
                        topLeft = Offset(btnLeft, minusTop),
                        size = Size(btnWidth, minusH),
                        cornerRadius = btnCorner,
                    )
                    drawRoundRect(
                        color = Color(0xCC64B5F6),
                        topLeft = Offset(btnLeft, minusTop),
                        size = Size(btnWidth, minusH),
                        cornerRadius = btnCorner,
                        style = Stroke(width = 1.5f),
                    )
                    val minusCx = btnLeft + btnWidth / 2f
                    val minusCy = minusTop + minusH / 2f
                    drawLine(
                        color = Color(0xF0FFFFFF),
                        start = Offset(minusCx - symHalf, minusCy),
                        end = Offset(minusCx + symHalf, minusCy),
                        strokeWidth = 2.2f,
                    )

                    // 2. Fine vertical dashed safety guide line at x = safeArea.effectiveLeftSafePx (36..64 px, default 54 px)
                    val safeLineX = safeArea.effectiveLeftSafePx.toFloat() * sx
                    drawLine(
                        color = Color(0xFFFFD54F),
                        start = Offset(safeLineX, 0f),
                        end = Offset(safeLineX, size.height),
                        strokeWidth = 2f,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 7f), 0f),
                    )
                } else if (!croppedActiveOnly && previewImage != null &&
                    contentMode == DashContentMode.ANDROID_AUTO && safeArea.effectiveLeftSafePx > 0
                ) {
                    val safeLineX = size.width * (safeArea.effectiveLeftSafePx.toFloat() / previewImage.width.coerceAtLeast(1))
                    drawLine(
                        color = Color(0xAAFFD54F),
                        start = Offset(safeLineX, 0f),
                        end = Offset(safeLineX, size.height),
                        strokeWidth = 1.8f,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 7f), 0f),
                    )
                }
            }
        }
    }
}

@Composable
private fun StepRow(number: Int, text: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier.size(22.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "$number",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onPrimary,
            )
        }
        Spacer(Modifier.width(10.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
    }
}

private fun formatFps(fps: Double): String {
    val rounded = (fps * 10).toInt()
    return "${rounded / 10}.${rounded % 10}"
}
