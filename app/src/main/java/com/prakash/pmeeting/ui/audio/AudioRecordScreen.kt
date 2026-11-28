package com.prakash.pmeeting.ui.audio

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.prakash.pmeeting.permissions.Permissions
import com.prakash.pmeeting.recording.RecorderStatus
import com.prakash.pmeeting.ui.components.TitleEditorDialog
import com.prakash.pmeeting.ui.theme.PausedAmber
import com.prakash.pmeeting.ui.theme.RecordingRed
import com.prakash.pmeeting.util.Formats

/** One bar per 50 ms microphone sample; matches the ViewModel's 100 samples. */
private const val WAVE_BAR_COUNT = 100

/** The waveform shows five seconds of audio before it starts scrolling. */
private const val WAVE_WINDOW_MS = 5_000L

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AudioRecordScreen(
    onDone: () -> Unit,
    viewModel: AudioRecordViewModel = viewModel()
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    var micGranted by rememberSaveable { mutableStateOf(Permissions.audioGranted(context)) }

    LaunchedEffect(micGranted) { viewModel.onMicPermissionResult(micGranted) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        micGranted = granted
        viewModel.onMicPermissionResult(granted)
    }

    // Leaving the screen mid-recording keeps the take: it is stopped and saved
    // with a default title. Locking the device does NOT leave the screen, so a
    // take keeps running behind the lock screen (the foreground service keeps
    // the microphone session valid).
    //
    // Back is routed through the same stop-and-save flow instead of calling
    // onDone() immediately: navigation can clear this screen-scoped ViewModel
    // before an in-flight save completes, which lost the take.
    val requestExit: () -> Unit = {
        if (!uiState.saving) viewModel.stopAndSaveAndExit()
    }

    // System back must not bypass the stop-and-save flow either. While a draft
    // dialog is open the dialog owns back (discard); while saving, back is
    // swallowed until the save finishes.
    BackHandler(enabled = !uiState.saving && uiState.draft == null) { requestExit() }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    // Re-read the grant: the launcher callback can be missed if
                    // the dialog is dismissed as the activity resumes.
                    micGranted = Permissions.audioGranted(context)
                }
                // ON_STOP is intentionally ignored: it fires when the screen is
                // locked, and stopping there cut recordings off at the display
                // timeout (often five minutes) instead of letting them run.
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            // The screen/ViewModel is really going away (not just backgrounded):
            // persist the take so nothing recorded is lost.
            viewModel.finishAndAutoSave()
        }
    }

    LaunchedEffect(Unit) {
        viewModel.events.collect { event ->
            when (event) {
                AudioRecordEvent.RecordingSaved -> onDone()
                AudioRecordEvent.SaveFailed -> Unit
                AudioRecordEvent.DraftDiscarded -> Unit
            }
        }
    }

    Scaffold(
        containerColor = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onBackground,
        topBar = {
            TopAppBar(
                title = { Text("Record audio") },
                navigationIcon = {
                    TextButton(
                        onClick = requestExit,
                        enabled = !uiState.saving
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back"
                        )
                    }
                },
                modifier = Modifier.statusBarsPadding()
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            StatusChip(status = uiState.status)

            // Live waveform, styled like a voice-recorder timeline: fine bars
            // scroll under a time ruler and react to the microphone in real time.
            LiveWaveform(
                bars = uiState.audioBars,
                elapsedMs = uiState.elapsedMs,
                status = uiState.status,
                modifier = Modifier.padding(top = 8.dp)
            )

            Text(
                text = Formats.formatDuration(uiState.elapsedMs),
                style = MaterialTheme.typography.displayLarge,
                modifier = Modifier.padding(vertical = 16.dp)
            )

            when (uiState.status) {
                RecorderStatus.IDLE -> RecorderButton(
                    active = false,
                    enabled = uiState.draft == null,
                    startLabel = "Start recording",
                    onClick = {
                        // Keep Start tappable even without the permission, and
                        // ask for it there instead of leaving a dead button.
                        if (micGranted) viewModel.startRecording()
                        else permissionLauncher.launch(Permissions.RECORD_AUDIO)
                    }
                )
                RecorderStatus.RECORDING -> {
                    RecorderButton(
                        active = false,
                        enabled = true,
                        startLabel = "Pause recording",
                        icon = Icons.Filled.Pause,
                        onClick = viewModel::pauseRecording
                    )
                    TextButton(onClick = viewModel::stopAndShowSave) {
                        Icon(Icons.Filled.Stop, contentDescription = null)
                        Text("Stop")
                    }
                }
                RecorderStatus.PAUSED -> {
                    RecorderButton(
                        active = false,
                        enabled = true,
                        startLabel = "Resume recording",
                        icon = Icons.Filled.PlayArrow,
                        onClick = viewModel::resumeRecording
                    )
                    TextButton(onClick = viewModel::stopAndShowSave) {
                        Icon(Icons.Filled.Stop, contentDescription = null)
                        Text("Stop")
                    }
                }
            }

            if (!micGranted) {
                Text(
                    text = "Microphone permission is required to record audio. " +
                        "If the prompt no longer appears, enable it in the system " +
                        "settings for P-Meeting.",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 16.dp)
                )
                TextButton(onClick = { permissionLauncher.launch(Permissions.RECORD_AUDIO) }) {
                    Text("Request permission")
                }
            }

            uiState.error?.let { error ->
                Text(
                    text = error,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(top = 16.dp)
                )
            }

            if (uiState.saving) {
                Text(
                    text = "Saving recording…",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(top = 16.dp)
                )
            }
        }
    }

    uiState.draft?.let { draft ->
        TitleEditorDialog(
            dialogTitle = "Save recording",
            initialValue = draft.suggestedTitle,
            onDismiss = viewModel::discardDraft,
            onConfirm = { title -> viewModel.saveDraft(title) }
        )
    }
}

@Composable
private fun StatusChip(status: RecorderStatus) {
    val (label, color) = when (status) {
        RecorderStatus.IDLE -> "Ready to record" to MaterialTheme.colorScheme.primary
        RecorderStatus.RECORDING -> "Recording" to RecordingRed
        RecorderStatus.PAUSED -> "Paused" to PausedAmber
    }
    AssistChip(
        onClick = {},
        enabled = false,
        label = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .background(color = color, shape = CircleShape)
                )
                Text(label, modifier = Modifier.padding(start = 6.dp))
            }
        }
    )
}

@Composable
private fun RecorderButton(
    active: Boolean,
    enabled: Boolean,
    startLabel: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector = Icons.Filled.Mic,
    onClick: () -> Unit
) {
    FilledIconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .size(84.dp)
            .semantics { contentDescription = startLabel },
        colors = IconButtonDefaults.filledIconButtonColors(
            containerColor = if (active) RecordingRed else MaterialTheme.colorScheme.primary
        )
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(36.dp))
    }
}

/**
 * Live recording waveform styled like a voice-recorder timeline.
 *
 * [bars] holds the most recent normalized levels (oldest first); each one is a
 * 50 ms sample. The wave grows left-to-right with the take, then scrolls under
 * the playhead once [WAVE_WINDOW_MS] of audio is on screen. The colours follow
 * the recorder state, and the height of every bar comes from the microphone, so
 * the shape changes with the actual sound rather than a fixed animation.
 */
@Composable
private fun LiveWaveform(
    bars: List<Float>,
    elapsedMs: Long,
    status: RecorderStatus,
    modifier: Modifier = Modifier
) {
    val waveColor = when (status) {
        RecorderStatus.RECORDING -> RecordingRed
        RecorderStatus.PAUSED -> PausedAmber
        RecorderStatus.IDLE -> MaterialTheme.colorScheme.primary
    }
    // Cyan -> blue -> violet gradient across the track.
    val waveCyan = Color(0xFF00E5FF)
    val waveBlue = Color(0xFF2979FF)
    val waveViolet = Color(0xFF7C4DFF)
    val axisColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.30f)
    val labelColor = MaterialTheme.colorScheme.onSurfaceVariant

    Column(modifier = modifier.fillMaxWidth()) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(128.dp)
        ) {
            val centerY = size.height / 2f
            val maxHalf = centerY - 6.dp.toPx()
            val topRule = 1.dp.toPx()

            // Thin rule above the wave, centre axis, then the live bars.
            drawLine(
                color = axisColor.copy(alpha = 0.55f),
                start = Offset(0f, topRule),
                end = Offset(size.width, topRule),
                strokeWidth = 1.dp.toPx()
            )
            drawLine(
                color = axisColor,
                start = Offset(0f, centerY),
                end = Offset(size.width, centerY),
                strokeWidth = 1.dp.toPx()
            )

            val slot = size.width / WAVE_BAR_COUNT
            val stroke = (slot * 0.6f).coerceIn(1.dp.toPx(), 3.dp.toPx())
            val minHalf = 1.dp.toPx()
            bars.forEachIndexed { index, raw ->
                if (index >= WAVE_BAR_COUNT) return@forEachIndexed
                val half = (raw.coerceIn(0f, 1f) * maxHalf).coerceAtLeast(minHalf)
                val x = slot * (index + 0.5f)
                val frac = (x / size.width).coerceIn(0f, 1f)
                val barColor = if (frac < 0.5f) {
                    lerp(waveCyan, waveBlue, frac / 0.5f)
                } else {
                    lerp(waveBlue, waveViolet, (frac - 0.5f) / 0.5f)
                }
                drawLine(
                    color = barColor.copy(alpha = 0.9f),
                    start = Offset(x, centerY - half),
                    end = Offset(x, centerY + half),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round
                )
            }

            // Playhead sits at the current sample, so it moves right as the take
            // fills the window and then stays at the right edge.
            val playheadX = (slot * bars.size.coerceAtMost(WAVE_BAR_COUNT))
                .coerceIn(topRule, size.width - topRule)
            drawLine(
                color = waveColor,
                start = Offset(playheadX, 0f),
                end = Offset(playheadX, size.height),
                strokeWidth = 1.5.dp.toPx()
            )
            drawCircle(
                color = waveColor,
                radius = 3.dp.toPx(),
                center = Offset(playheadX, centerY)
            )
        }

        WaveformTicks(color = axisColor)
        WaveformRuler(
            elapsedMs = elapsedMs,
            windowMs = WAVE_WINDOW_MS,
            color = labelColor
        )
    }
}

/** Small tick marks under the wave at one-second intervals. */
@Composable
private fun WaveformTicks(color: Color) {
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(6.dp)
    ) {
        val tickCount = 50
        for (index in 0..tickCount) {
            val x = size.width * index / tickCount
            val height = if (index % 10 == 0) size.height else size.height * 0.55f
            drawLine(
                color = color,
                start = Offset(x, 0f),
                end = Offset(x, height),
                strokeWidth = 1.dp.toPx()
            )
        }
    }
}

/**
 * Elapsed-time labels aligned with the wave. Until five seconds have been
 * recorded the future labels stay blank, exactly like a recorder timeline that
 * is still filling up.
 */
@Composable
private fun WaveformRuler(
    elapsedMs: Long,
    windowMs: Long,
    color: Color
) {
    val intervals = 5
    val start = (elapsedMs - windowMs).coerceAtLeast(0L)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        for (index in 0..intervals) {
            val time = start + windowMs * index / intervals
            Text(
                text = if (time <= elapsedMs) Formats.formatDuration(time) else "",
                style = MaterialTheme.typography.labelSmall,
                color = color,
                maxLines = 1
            )
        }
    }
}
