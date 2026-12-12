package io.github.kmpfacelink.sample

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.github.kmpfacelink.recording.TrackingSession
import io.github.kmpfacelink.sample.ui.SampleColors

@Composable
internal fun RecordingControls(
    isRecording: Boolean,
    session: TrackingSession?,
    onRecordToggle: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.padding(vertical = 4.dp),
    ) {
        Button(
            onClick = onRecordToggle,
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isRecording) SampleColors.ErrorRed else SampleColors.Primary,
            ),
        ) {
            Text(if (isRecording) "Stop Rec" else "Record")
        }
        session?.let { s ->
            Text(
                text = "${s.frameCount} frames, ${s.durationMs}ms, %.1f fps".format(s.averageFps),
                color = SampleColors.TextSecondary,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
            )
        }
    }
}
