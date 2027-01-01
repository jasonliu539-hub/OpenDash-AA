package app.pillion.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pillion.core.AppInfo
import app.pillion.core.HandlebarControlMode
import app.pillion.core.MirrorSettings
import app.pillion.core.ThemeMode
import app.pillion.core.display.DashCommandLogEntry
import app.pillion.core.display.DisplaySafeArea
import app.pillion.core.display.MotorcycleFleetRegistry
import app.pillion.core.i18n.AppLanguage
import app.pillion.core.i18n.LocalAppStrings
import app.pillion.resources.Res
import app.pillion.resources.app_icon
import org.jetbrains.compose.resources.painterResource
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsScreen(
    isDevBuild: Boolean = false,
    appLanguage: AppLanguage,
    onAppLanguage: (AppLanguage) -> Unit,
    themeMode: ThemeMode,
    onThemeMode: (ThemeMode) -> Unit,
    bikeModelId: String,
    onBikeModelId: (String) -> Unit,
    safeArea: DisplaySafeArea,
    onSafeArea: (DisplaySafeArea) -> Unit,
    handlebarControlMode: HandlebarControlMode,
    onHandlebarControlMode: (HandlebarControlMode) -> Unit,
    swapHandlebarMedia: Boolean,
    onSwapHandlebarMedia: (Boolean) -> Unit,
    aaDpi: Int,
    onAaDpi: (Int) -> Unit,
    autoStartAaServer: Boolean,
    onAutoStartAaServer: (Boolean) -> Unit,
    autoStopAaServer: Boolean,
    onAutoStopAaServer: (Boolean) -> Unit,
    accessibilityEnabled: Boolean,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenAaDeveloperSettings: () -> Unit,
    staticJpegQuality: Int,
    onStaticJpegQuality: (Int) -> Unit,
    dynamicJpegQuality: Int,
    onDynamicJpegQuality: (Int) -> Unit,
    onQualityPreset: ((staticQ: Int, dynamicQ: Int) -> Unit)? = null,
    maxFps: Int,
    onMaxFps: (Int) -> Unit,
    simulatorEnabled: Boolean,
    simulatorHost: String,
    simulatorPort: Int,
    isSessionActive: Boolean,
    onSimulatorEnabled: (Boolean) -> Unit,
    onSimulatorHost: (String) -> Unit,
    onTriggerSimIgnitionOff: (() -> Boolean)?,
    dashCommandLogs: List<DashCommandLogEntry>,
    onClearDashCommandLogs: (() -> Unit)?,
    onShareLogs: (() -> Unit)?,
    onBack: () -> Unit,
) {
    val s = LocalAppStrings.current
    var choosingBikeModel by remember { mutableStateOf(false) }
    val currentModel = remember(bikeModelId) { MotorcycleFleetRegistry.byIdOrDefault(bikeModelId) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp),
    ) {
        // Top App Bar
        Row(
            Modifier.fillMaxWidth().padding(bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back",
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
            Spacer(Modifier.width(4.dp))
            Text(s.settingsTitle, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        }

        // 1. Language & Appearance
        SectionHeader(s.sectionLanguageAndTheme)
        SettingsGroup {
            Column(Modifier.padding(vertical = 8.dp)) {
                Text(s.labelLanguage, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    val langs = AppLanguage.entries
                    langs.forEachIndexed { idx, lang ->
                        SegmentedButton(
                            selected = appLanguage == lang,
                            onClick = { onAppLanguage(lang) },
                            shape = SegmentedButtonDefaults.itemShape(idx, langs.size),
                        ) {
                            Text(
                                when (lang) {
                                    AppLanguage.SYSTEM -> s.themeSystem
                                    AppLanguage.ZH_TW -> "繁體中文"
                                    AppLanguage.EN -> "English"
                                },
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                }
            }
            GroupDivider()
            Column(Modifier.padding(vertical = 8.dp)) {
                Text(s.labelTheme, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    val themes = listOf(
                        ThemeMode.SYSTEM to s.themeSystem,
                        ThemeMode.LIGHT to s.themeLight,
                        ThemeMode.DARK to s.themeDark,
                    )
                    themes.forEachIndexed { idx, (mode, label) ->
                        SegmentedButton(
                            selected = themeMode == mode,
                            onClick = { onThemeMode(mode) },
                            shape = SegmentedButtonDefaults.itemShape(idx, themes.size),
                        ) {
                            Text(label, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(22.dp))

        // 2. Motorcycle Model & OEM Overlay Safe Area (Zero Secondary Scaling)
        SectionHeader(s.sectionBikeAndVendor)
        SettingsGroup {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { choosingBikeModel = true }
                    .padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(s.labelSelectBikeModel, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = if (s.isZh) currentModel.nameZhTw else currentModel.nameEn,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = if (s.isZh) currentModel.subtitleZhTw else currentModel.subtitleEn,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    text = s.btnChange,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (isDevBuild) {
                GroupDivider()
                Text(
                    text = s.labelCanvasGeometryInfo,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
                GroupDivider()
                StepperSliderRow(
                    label = s.labelLeftOverlaySafePx,
                    valueText = "${DisplaySafeArea.snapLeftSafePx(safeArea.effectiveLeftSafePx)} px",
                    current = DisplaySafeArea.snapLeftSafePx(safeArea.effectiveLeftSafePx),
                    min = DisplaySafeArea.MIN_LEFT_SAFE_PX,
                    max = DisplaySafeArea.MAX_LEFT_SAFE_PX,
                    step = DisplaySafeArea.LEFT_SAFE_STEP_PX,
                    onChange = { onSafeArea(safeArea.withLeftSafeWidth(it)) },
                )
            }
        }
        if (isDevBuild) {
            HintCaption(s.safeAreaHint)
        }

        Spacer(Modifier.height(22.dp))

        // 2b. Left Handlebar Button Control (AA Cursor / Media Skip / Off)
        SectionHeader(s.sectionHandlebarMedia)
        SettingsGroup {
            Column(Modifier.padding(vertical = 8.dp)) {
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    val modes = listOf(
                        HandlebarControlMode.AA_CURSOR to s.labelHandlebarModeAaCursor,
                        HandlebarControlMode.MEDIA_SKIP to s.labelHandlebarModeMediaSkip,
                        HandlebarControlMode.OFF to s.labelHandlebarModeOff,
                    )
                    modes.forEachIndexed { idx, (mode, label) ->
                        SegmentedButton(
                            selected = handlebarControlMode == mode,
                            onClick = { onHandlebarControlMode(mode) },
                            shape = SegmentedButtonDefaults.itemShape(idx, modes.size),
                        ) {
                            Text(label, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    text = when (handlebarControlMode) {
                        HandlebarControlMode.AA_CURSOR -> s.descHandlebarModeAaCursor
                        HandlebarControlMode.MEDIA_SKIP -> s.descHandlebarModeMediaSkip
                        HandlebarControlMode.OFF -> s.descHandlebarModeOff
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (handlebarControlMode != HandlebarControlMode.OFF) {
                GroupDivider()
                SwitchRow(
                    title = s.labelSwapHandlebarMedia,
                    subtitle = s.descSwapHandlebarMedia,
                    checked = swapHandlebarMedia,
                    onCheckedChange = onSwapHandlebarMedia,
                )
            }
        }

        Spacer(Modifier.height(22.dp))

        // 3. Android Auto Engine & Head Unit Server Automation
        SectionHeader(s.sectionAaEngine)
        SettingsGroup {
            if (isDevBuild) {
                StepperSliderRow(
                    label = s.labelAaDpi,
                    valueText = "$aaDpi DPI (720p)",
                    current = aaDpi,
                    min = MirrorSettings.MIN_AA_DPI,
                    max = MirrorSettings.MAX_AA_DPI,
                    step = 4,
                    onChange = onAaDpi,
                )
                GroupDivider()
            }
            SwitchRow(
                title = s.labelAutoToggleAaServer,
                subtitle = s.descAutoToggleAaServer,
                checked = autoStartAaServer,
                onCheckedChange = onAutoStartAaServer,
            )
            GroupDivider()
            SwitchRow(
                title = s.labelAutoStopAaServer,
                subtitle = s.descAutoStopAaServer,
                checked = autoStopAaServer,
                onCheckedChange = onAutoStopAaServer,
            )
            GroupDivider()
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(s.labelAccessibilityStatus, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = if (accessibilityEnabled) s.accessibilityGranted else s.accessibilityNotGranted,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (accessibilityEnabled) Color(0xFF2ED573) else MaterialTheme.colorScheme.error,
                    )
                }
                Spacer(Modifier.width(8.dp))
                if (accessibilityEnabled) {
                    OutlinedButton(onClick = onOpenAccessibilitySettings, shape = RoundedCornerShape(10.dp)) {
                        Text(s.btnChange, style = MaterialTheme.typography.labelMedium)
                    }
                } else {
                    Button(onClick = onOpenAccessibilitySettings, shape = RoundedCornerShape(10.dp)) {
                        Text(s.btnGrantAccessibility, style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
            GroupDivider()
            LinkRow(s.btnOpenAaSettingsManual, onClick = onOpenAaDeveloperSettings)
        }
        if (isDevBuild) {
            HintCaption(s.aaDpiHint)
        }

        Spacer(Modifier.height(22.dp))

        if (isDevBuild) {
            // 4. Adaptive Static/Dynamic JPEG & FPS (Dev only)
            SectionHeader(s.sectionJpegAndFps)
            SettingsGroup {
                StepperSliderRow(
                    label = s.labelStaticJpegQuality,
                    valueText = "Q = $staticJpegQuality",
                    current = staticJpegQuality,
                    min = 65,
                    max = 95,
                    step = 1,
                    onChange = onStaticJpegQuality,
                )
                GroupDivider()
                StepperSliderRow(
                    label = s.labelDynamicJpegQuality,
                    valueText = "Q = $dynamicJpegQuality",
                    current = dynamicJpegQuality,
                    min = 30,
                    max = 80,
                    step = 2,
                    onChange = onDynamicJpegQuality,
                )
                GroupDivider()
                StepperSliderRow(
                    label = s.labelMaxFps,
                    valueText = "$maxFps FPS",
                    current = maxFps,
                    min = 5,
                    max = 15,
                    step = 1,
                    onChange = onMaxFps,
                )
            }
            HintCaption(s.adaptiveJpegHint)

            Spacer(Modifier.height(22.dp))
        } else {
            // 4. Simple 3-tier Image Quality Preset (Standard edition)
            val selectedTier = when {
                staticJpegQuality <= 78 -> 0 // Smooth
                staticJpegQuality >= 91 -> 2 // High
                else -> 1 // Balanced (default 88 / 48)
            }
            val tierLabels = if (s.isZh) {
                listOf("流暢", "均衡", "高畫質")
            } else {
                listOf("Smooth", "Balanced", "High")
            }
            val tierHint = if (s.isZh) {
                when (selectedTier) {
                    0 -> "優先提升 FPS（檔案較小，適合同時連藍牙耳機聽歌）"
                    2 -> "優先畫面與路名清晰度（單幀較大，FPS 會略降）"
                    else -> "預設建議：兼顧導航字體清晰度與流暢度"
                }
            } else {
                when (selectedTier) {
                    0 -> "Prioritizes higher FPS (smaller frames, ideal with a Bluetooth headset)"
                    2 -> "Prioritizes maximum sharpness (larger frames, slightly lower FPS)"
                    else -> "Recommended default: balanced clarity and smoothness"
                }
            }
            SectionHeader(if (s.isZh) "畫面品質" else "Image Quality")
            SettingsGroup {
                Column(Modifier.padding(vertical = 10.dp)) {
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        tierLabels.forEachIndexed { idx, label ->
                            SegmentedButton(
                                selected = selectedTier == idx,
                                onClick = {
                                    val (sq, dq) = when (idx) {
                                        0 -> 72 to 38
                                        2 -> 94 to 68
                                        else -> 88 to 48
                                    }
                                    if (onQualityPreset != null) {
                                        onQualityPreset(sq, dq)
                                    } else {
                                        onStaticJpegQuality(sq)
                                        onDynamicJpegQuality(dq)
                                    }
                                },
                                shape = SegmentedButtonDefaults.itemShape(idx, tierLabels.size),
                            ) {
                                Text(label, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
            HintCaption(tierHint)

            Spacer(Modifier.height(22.dp))
        }

        if (isDevBuild) {
            // 5. 2026 XMAX Desktop Simulator (receiver.py — Dev only)
            SectionHeader(s.sectionSimulator)
            SettingsGroup {
                SwitchRow(
                    title = s.labelConnectPcSimulator,
                    subtitle = s.descConnectPcSimulator,
                    checked = simulatorEnabled,
                    onCheckedChange = onSimulatorEnabled,
                )
                if (simulatorEnabled) {
                    GroupDivider()
                    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                        OutlinedTextField(
                            value = simulatorHost,
                            onValueChange = onSimulatorHost,
                            label = { Text("${s.labelSimulatorHost} (Port $simulatorPort)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { onSimulatorHost("127.0.0.1") },
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Text(s.btnPresetUsb, style = MaterialTheme.typography.labelMedium)
                            }
                            OutlinedButton(
                                onClick = { onSimulatorHost("10.0.2.2") },
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Text(s.btnPresetEmulator, style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        if (onTriggerSimIgnitionOff != null) {
                            Spacer(Modifier.height(12.dp))
                            Button(
                                onClick = { onTriggerSimIgnitionOff() },
                                enabled = isSessionActive,
                                shape = RoundedCornerShape(10.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error,
                                    contentColor = MaterialTheme.colorScheme.onError,
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(s.btnSimIgnitionOff, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = s.descSimIgnitionOff,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            HintCaption(s.simulatorHint)

            Spacer(Modifier.height(22.dp))
        }

        // 6. Diagnostics & About (Packet sniffer is Dev-only; Share Logs stays in Standard!)
        SectionHeader(s.sectionDiagnostics)
        SettingsGroup {
            if (isDevBuild) {
                Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = s.labelDashPacketSniffer,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        if (dashCommandLogs.isNotEmpty() && onClearDashCommandLogs != null) {
                            TextButton(onClick = onClearDashCommandLogs) {
                                Text(s.btnClearPacketLog, style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                    Text(
                        text = s.descDashPacketSniffer,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF0B0F17))
                            .padding(10.dp),
                    ) {
                        if (dashCommandLogs.isEmpty()) {
                            Text(
                                text = s.emptyDashPacketLog,
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = Color(0xFF94A3B8),
                            )
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                dashCommandLogs.take(15).forEach { item ->
                                    Text(
                                        text = "[${item.timestampText}] svc=${item.serviceId} (${item.payloadSize}B: ${item.payloadHex}) -> ${item.actionSummary}",
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = Color(0xFF7DD3FC),
                                    )
                                }
                            }
                        }
                    }
                }
                GroupDivider()
            }
            Row(
                Modifier.fillMaxWidth().padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Image(
                    painter = painterResource(Res.drawable.app_icon),
                    contentDescription = s.appTitle,
                    modifier = Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)),
                )
                Spacer(Modifier.width(12.dp))
                Column {
                    val title = if (isDevBuild) "${s.appTitle} Dev" else s.appTitle
                    val subtitle = if (isDevBuild) {
                        "v${AppInfo.VERSION}-dev · 160 DPI Native Pipeline"
                    } else {
                        "v${AppInfo.VERSION}"
                    }
                    Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (onShareLogs != null) {
                GroupDivider()
                LinkRow(s.labelShareLogs, onClick = onShareLogs)
            }
        }

        Spacer(Modifier.height(24.dp))
    }

    if (choosingBikeModel) {
        val models = remember { MotorcycleFleetRegistry.all() }
        AlertDialog(
            onDismissRequest = { choosingBikeModel = false },
            title = { Text(s.labelSelectBikeModel) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    models.forEachIndexed { idx, spec ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    onBikeModelId(spec.id)
                                    choosingBikeModel = false
                                }
                                .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = if (s.isZh) spec.nameZhTw else spec.nameEn,
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = if (spec.id == bikeModelId) FontWeight.Bold else FontWeight.Medium,
                                    color = if (spec.id == bikeModelId) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = if (s.isZh) spec.subtitleZhTw else spec.subtitleEn,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (spec.id == bikeModelId) {
                                Spacer(Modifier.width(8.dp))
                                Icon(
                                    Icons.Filled.Check,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                        if (idx < models.lastIndex) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { choosingBikeModel = false }) {
                    Text(s.btnCancel)
                }
            },
        )
    }
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text = text.uppercase(),
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary,
        letterSpacing = 0.6.sp,
        modifier = Modifier.padding(start = 6.dp, top = 6.dp, bottom = 8.dp),
    )
}

@Composable
private fun HintCaption(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 6.dp, top = 6.dp, end = 6.dp),
    )
}

@Composable
private fun SettingsGroup(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), content = content)
    }
}

@Composable
private fun GroupDivider() {
    HorizontalDivider(
        color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f),
        modifier = Modifier.padding(vertical = 2.dp),
    )
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(8.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun StepperSliderRow(
    label: String,
    valueText: String,
    current: Int,
    min: Int,
    max: Int,
    step: Int,
    onChange: (Int) -> Unit,
) {
    val clamped = current.coerceIn(min, max)
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Text(
                valueText,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(
                onClick = { onChange((clamped - step).coerceAtLeast(min)) },
                enabled = clamped > min,
                modifier = Modifier.size(36.dp),
            ) {
                Icon(Icons.Filled.Remove, contentDescription = "Decrease")
            }
            Slider(
                value = clamped.toFloat(),
                onValueChange = { raw ->
                    val snapped = (((raw.roundToInt() - min) + step / 2) / step) * step + min
                    onChange(snapped.coerceIn(min, max))
                },
                valueRange = min.toFloat()..max.toFloat(),
                modifier = Modifier.weight(1f),
            )
            IconButton(
                onClick = { onChange((clamped + step).coerceAtMost(max)) },
                enabled = clamped < max,
                modifier = Modifier.size(36.dp),
            ) {
                Icon(Icons.Filled.Add, contentDescription = "Increase")
            }
        }
    }
}

@Composable
private fun LinkRow(title: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(title, style = MaterialTheme.typography.bodyMedium)
        Icon(
            Icons.AutoMirrored.Filled.OpenInNew,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
    }
}
