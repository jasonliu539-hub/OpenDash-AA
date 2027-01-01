package app.pillion.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pillion.core.UpdateInfo
import app.pillion.core.i18n.LocalAppStrings

/** Shown on every launch — a safety acknowledgement for experimental, ride-time software. */
@Composable
internal fun ExperimentalDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Filled.Warning, contentDescription = null) },
        title = { Text("Experimental software") },
        text = {
            Text(
                "OpenDash-AA is experimental and provided as-is — use it entirely at your own risk. " +
                    "Set your route before you ride and keep your eyes on the road; never interact " +
                    "with your phone while moving. Not affiliated with, or endorsed by, Yamaha or Garmin.",
            )
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("I understand") }
        },
    )
}

/** Shown once per launch when a newer release is available. */
@Composable
internal fun UpdateDialog(update: UpdateInfo, onUpdate: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Filled.SystemUpdate, contentDescription = null) },
        title = { Text("Update available") },
        text = {
            Column {
                Text("OpenDash-AA ${update.version} is available.")
                if (update.notes.isNotBlank()) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        update.notes,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onUpdate) { Text("Get update") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Later") } },
    )
}

/**
 * Guided setup dialog for Android 13+ / Samsung One UI 7–8.5 Restricted Settings
 * so sideloaded users can jump directly between Accessibility Settings and App Info
 * without returning to the home screen to long-press the app icon.
 */
@Composable
internal fun AccessibilityGuideDialog(
    onOpenAccessibilitySettings: () -> Unit,
    onOpenAppDetailsSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    val s = LocalAppStrings.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(s.a11yGuideTitle, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = s.a11yGuideIntro,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(text = s.a11yGuideStep1, style = MaterialTheme.typography.bodySmall)
                Text(text = s.a11yGuideStep2, style = MaterialTheme.typography.bodySmall)
                Text(text = s.a11yGuideStep3, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(4.dp))
                Button(
                    onClick = onOpenAccessibilitySettings,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(s.btnOpenA11ySettings)
                }
                OutlinedButton(
                    onClick = onOpenAppDetailsSettings,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(s.btnOpenAppInfo)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(s.btnClose) }
        },
    )
}
