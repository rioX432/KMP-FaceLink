@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink.sample.experimental

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.kmpfacelink.ExperimentalFaceLinkApi
import io.github.kmpfacelink.experimental.ExperimentalPacketStatus
import io.github.kmpfacelink.experimental.ExperimentalProcessingMode
import io.github.kmpfacelink.experimental.ExperimentalTemporalAlgorithm
import io.github.kmpfacelink.sample.ui.FaceCameraPreview
import io.github.kmpfacelink.sample.ui.FaceLandmarkOverlay
import io.github.kmpfacelink.sample.ui.SampleColors
import kotlinx.coroutines.launch

/**
 * Explicitly opted-in diagnostic route. One collector feeds one [DiagnosticFrame], and the preview overlay, the
 * channel table and the readiness text all read that same frame.
 */
@Composable
public fun ExperimentalDiagnosticScreen(
    session: ExperimentalSampleSession,
    onExit: () -> Unit,
) {
    val frame by session.frame.collectAsState()
    val settings by session.settings.collectAsState()
    val running by session.running.collectAsState()
    val tracker by session.tracker.collectAsState()
    val error by session.error.collectAsState()
    val scope = rememberCoroutineScope()

    Box(modifier = Modifier.fillMaxSize()) {
        tracker?.let { FaceCameraPreview(faceTracker = it, modifier = Modifier.fillMaxSize()) }
        frame?.packet?.raw?.takeIf { it.isTracking && !it.landmarks.isNullOrEmpty() }?.let { raw ->
            FaceLandmarkOverlay(
                landmarks = checkNotNull(raw.landmarks),
                sourceImageWidth = raw.sourceImageWidth,
                sourceImageHeight = raw.sourceImageHeight,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(SampleColors.OverlayLight)
                .padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            SessionControls(
                running = running,
                onStart = { scope.launch { session.start() } },
                onStop = { scope.launch { session.stop() } },
                onExit = onExit,
            )
            SettingsChips(settings) { next -> scope.launch { session.configure(next) } }
            error?.let { Label("Error: $it. Press Start to restart.") }
            frame?.let { DiagnosticReadout(it) } ?: Label("No packet yet")
            frame?.let { current ->
                EnrollmentControls(
                    current.enrollment,
                    session,
                    onApply = { scope.launch { session.applyProfile() } },
                )
            }
        }
    }
}

@Composable
private fun SessionControls(running: Boolean, onStart: () -> Unit, onStop: () -> Unit, onExit: () -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = if (running) onStop else onStart) { Text(if (running) "Stop" else "Start") }
        TextButton(onClick = onExit) { Text("Exit diagnostics") }
    }
}

@Composable
private fun SettingsChips(settings: SessionSettings, onChange: (SessionSettings) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        ExperimentalProcessingMode.entries.forEach { mode ->
            FilterChip(
                selected = settings.mode == mode,
                onClick = { onChange(settings.copy(mode = mode)) },
                label = { Text(mode.name) },
            )
        }
        listOf(ExperimentalTemporalAlgorithm.NONE, ExperimentalTemporalAlgorithm.TIMESTAMP_CATEGORY_V1)
            .forEach { algorithm ->
                FilterChip(
                    selected = settings.temporal == algorithm,
                    onClick = { onChange(settings.copy(temporal = algorithm)) },
                    label = { Text(algorithm.name) },
                )
            }
    }
}

@Composable
private fun DiagnosticReadout(frame: DiagnosticFrame) {
    val packet = frame.packet
    Label("run ${frame.runId} · seq ${packet.observationSequence} · ${packet.status} ${packet.rejection ?: ""}")
    Label("source: ${frame.sourceSummary}")
    Label("mode ${packet.processing.mode} · algorithm ${frame.algorithmId} · profile ${packet.processing.profileTag}")
    if (packet.status != ExperimentalPacketStatus.ACCEPTED) return
    frame.rows.forEach { row ->
        Label(
            "${row.channel}  raw ${fmt(row.raw)}  trial ${fmt(row.trial)}  published ${fmt(row.published)}",
        )
        Label(
            "  candidate ${fmt(row.candidate)} (${row.candidateReadiness ?: "no candidate"})" +
                (row.candidateProducerId?.let { " · $it" } ?: ""),
        )
    }
}

@Composable
private fun EnrollmentControls(snapshot: EnrollmentSnapshot, session: ExperimentalSampleSession, onApply: () -> Unit) {
    Label(
        "enrollment ${snapshot.state} · capturing ${snapshot.capturing} · buffered " +
            "${snapshot.bufferedCount}/${EnrollmentController.MAX_BUFFERED_INPUTS} · failure ${snapshot.failure ?: "-"}",
    )
    if (snapshot.readyChannels.isNotEmpty() || snapshot.insufficientChannels.isNotEmpty()) {
        Label("ready ${snapshot.readyChannels} · insufficient ${snapshot.insufficientChannels}")
    }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        TextButton(onClick = session::beginNeutral) { Text("Neutral start") }
        TextButton(onClick = session::finishNeutral) { Text("Neutral done") }
        EnrollmentChannel.entries.forEach { channel ->
            TextButton(onClick = { session.beginActivation(channel) }) { Text(channel.name) }
        }
        TextButton(onClick = session::finishActivation) { Text("Take done") }
        TextButton(onClick = session::finishProfile) { Text("Fit") }
        TextButton(onClick = onApply) { Text("Apply") }
        TextButton(onClick = session::cancelEnrollment) { Text("Cancel") }
    }
}

@Composable
private fun Label(text: String) {
    Text(
        text = text,
        color = SampleColors.TextPrimary,
        fontSize = 12.sp,
        modifier = Modifier.fillMaxWidth(),
    )
}

private fun fmt(value: Float?): String =
    if (value == null) "—" else ((value * 1000).toInt() / 1000f).toString()
