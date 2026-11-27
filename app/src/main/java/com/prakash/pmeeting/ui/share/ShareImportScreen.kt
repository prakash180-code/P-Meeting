package com.prakash.pmeeting.ui.share

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.prakash.pmeeting.sharing.SharedImportItem
import com.prakash.pmeeting.sharing.SharedImportManager
import com.prakash.pmeeting.sharing.SharedImportSession
import com.prakash.pmeeting.sharing.SharedImportStatus
import com.prakash.pmeeting.ui.components.EmptyState
import com.prakash.pmeeting.util.Formats

/**
 * Progress and per-file results for files delivered through the Android
 * Sharesheet. The import itself runs in [SharedImportManager], so leaving this
 * screen never cancels an import and never starts a recording.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShareImportScreen(
    manager: SharedImportManager,
    onOpenLibrary: () -> Unit,
    onOpenRecording: (Long) -> Unit
) {
    val session by manager.session.collectAsStateWithLifecycle()

    Scaffold(
        containerColor = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onBackground,
        topBar = {
            TopAppBar(
                title = { Text("Shared files") },
                navigationIcon = {
                    IconButton(onClick = onOpenLibrary) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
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
                .padding(horizontal = 16.dp)
        ) {
            if (session == null) {
                EmptyState(
                    title = "Nothing shared",
                    message = "Share an audio or video file from another app to import " +
                        "it into your library.",
                    modifier = Modifier.weight(1f)
                )
            } else {
                ShareContent(
                    session = requireNotNull(session),
                    onOpenRecording = onOpenRecording,
                    modifier = Modifier.weight(1f)
                )
            }

            Button(
                onClick = onOpenLibrary,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 16.dp)
            ) {
                Text("Open library")
            }
        }
    }
}

@Composable
private fun ShareContent(
    session: SharedImportSession,
    onOpenRecording: (Long) -> Unit,
    modifier: Modifier = Modifier
) {
    val items = session.items
    val imported = items.count { it.status == SharedImportStatus.IMPORTED }
    val failed = items.count { it.status == SharedImportStatus.FAILED }
    val done = imported + failed
    val summary = when {
        session.finished && failed == 0 && imported > 0 ->
            "Imported ${countLabel(imported)} into your library."
        session.finished && imported == 0 ->
            "None of the ${countLabel(items.size)} could be imported."
        session.finished ->
            "Imported $imported of ${items.size} files. " +
                "$failed could not be imported."
        else -> "Importing shared files…"
    }

    Column(modifier = modifier.fillMaxWidth()) {
        Text(
            text = summary,
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(top = 8.dp)
        )
        Text(
            text = "Files are copied into P-Meeting; the originals are left untouched. " +
                "Transcription uses your selected language.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp, bottom = 12.dp)
        )

        if (!session.finished) {
            LinearProgressIndicator(
                progress = { done.toFloat() / items.size.coerceAtLeast(1) },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp)
            )
            Text(
                text = "$done of ${items.size} finished",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 8.dp)
            )
        }

        LazyColumn(modifier = Modifier.fillMaxWidth().weight(1f)) {
            items(items, key = { it.id }) { item ->
                SharedFileRow(item = item, onOpenRecording = onOpenRecording)
                HorizontalDivider()
            }
        }
    }
}

@Composable
private fun SharedFileRow(
    item: SharedImportItem,
    onOpenRecording: (Long) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.size(40.dp)
        ) {
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    imageVector = if (item.isVideo == true) Icons.Filled.Videocam else Icons.Filled.Mic,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 12.dp)
        ) {
            Text(
                text = item.fileName,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 2.dp)
            ) {
                StatusIcon(item.status)
                Text(
                    text = statusText(item),
                    style = MaterialTheme.typography.bodySmall,
                    color = statusColor(item.status),
                    modifier = Modifier.padding(start = 4.dp)
                )
            }
            item.sizeBytes?.takeIf { it > 0L }?.let { size ->
                Text(
                    text = Formats.formatFileSize(size),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (item.status == SharedImportStatus.IMPORTED && item.recordingId != null) {
            TextButton(onClick = { onOpenRecording(requireNotNull(item.recordingId)) }) {
                Text("Open")
            }
        }
    }
}

@Composable
private fun StatusIcon(status: SharedImportStatus) {
    when (status) {
        SharedImportStatus.IMPORTED -> Icon(
            Icons.Filled.CheckCircle,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(16.dp)
        )
        SharedImportStatus.FAILED -> Icon(
            Icons.Filled.Warning,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(16.dp)
        )
        SharedImportStatus.IMPORTING -> CircularProgressIndicator(
            modifier = Modifier.size(14.dp),
            strokeWidth = 2.dp
        )
        SharedImportStatus.WAITING -> Icon(
            Icons.Filled.Schedule,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp)
        )
    }
}

@Composable
private fun statusColor(status: SharedImportStatus): Color = when (status) {
    SharedImportStatus.IMPORTED -> MaterialTheme.colorScheme.primary
    SharedImportStatus.FAILED -> MaterialTheme.colorScheme.error
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

private fun statusText(item: SharedImportItem): String = when (item.status) {
    SharedImportStatus.WAITING -> "Waiting…"
    SharedImportStatus.IMPORTING -> "Importing…"
    SharedImportStatus.IMPORTED -> item.message ?: "Imported"
    SharedImportStatus.FAILED -> item.message ?: "Import failed"
}

private fun countLabel(count: Int): String =
    if (count == 1) "1 file" else "$count files"
