package com.prakash.pmeeting.ui.transcript

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.prakash.pmeeting.data.model.TranscriptionSegment
import com.prakash.pmeeting.util.Formats

/**
 * Karaoke-style transcript shown under the audio player.
 *
 * Previous, current and upcoming sentences stay in one scrollable list. The
 * current sentence is highlighted and auto-scrolled into view; inside it each
 * word uses the real playback position to pick its spoken/current/upcoming
 * colour. Words without stored timings fall back to a whole-sentence highlight
 * rather than inventing per-word timings.
 */
@Composable
fun KaraokeTranscriptPanel(
    segments: List<TranscriptionSegment>,
    positionMs: Long,
    isPlaying: Boolean,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
    maxHeight: Dp = 240.dp
) {
    if (segments.isEmpty()) return

    val activeIndex = TranscriptSync.activeSegmentIndex(segments, positionMs)
    val listState = rememberLazyListState()

    // Follow the current sentence. The key is the sentence index, not the
    // playback position, so the list does not fight the user while paused or
    // scroll on every 250 ms position update.
    LaunchedEffect(activeIndex) {
        if (activeIndex in segments.indices) {
            listState.animateScrollToItem(activeIndex)
        }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "Live transcript",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
            Text(
                text = if (isPlaying) "Following audio" else "Paused",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = maxHeight),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            itemsIndexed(
                items = segments,
                key = { index, segment -> "${segment.startMs}:$index" }
            ) { index, segment ->
                val isActive = index == activeIndex &&
                    TranscriptSync.isSegmentActive(segment, positionMs)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            if (isActive) {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                            } else {
                                Color.Transparent
                            }
                        )
                        .clickable { onSeek(segment.startMs) }
                        .padding(horizontal = 10.dp, vertical = 7.dp)
                ) {
                    Text(
                        text = Formats.formatDuration(segment.startMs),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    KaraokeSentence(
                        segment = segment,
                        positionMs = positionMs,
                        isActive = isActive,
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
            }
        }
    }
}

/**
 * Renders one sentence with per-word colours. Reusable from the transcript
 * screen so both audio playback surfaces stay visually consistent.
 */
@Composable
fun KaraokeSentence(
    segment: TranscriptionSegment,
    positionMs: Long,
    isActive: Boolean,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.bodyMedium
) {
    val colors = KaraokeColors(
        spoken = MaterialTheme.colorScheme.onSurface,
        current = MaterialTheme.colorScheme.primary,
        upcoming = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
        currentBackground = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
    )

    // Rebuild the styled text only when a word boundary is crossed, not on
    // every 100 ms position tick. Long sentences therefore do not re-allocate
    // their AnnotatedString while a word is still being spoken.
    val activeWord = TranscriptSync.activeWordIndex(segment.words, positionMs)
    val spokenCount = segment.words.count { positionMs >= it.endMs }
    val sentenceState = when {
        positionMs >= segment.endMs -> SentenceState.SPOKEN
        positionMs >= segment.startMs -> SentenceState.CURRENT
        else -> SentenceState.UPCOMING
    }
    val annotated = remember(segment, activeWord, spokenCount, sentenceState, colors) {
        buildKaraokeString(segment, activeWord, spokenCount, sentenceState, colors)
    }

    Text(
        text = annotated,
        style = style.copy(
            fontWeight = if (isActive) FontWeight.Medium else FontWeight.Normal
        ),
        modifier = modifier
    )
}

private data class KaraokeColors(
    val spoken: Color,
    val current: Color,
    val upcoming: Color,
    val currentBackground: Color
)

private enum class SentenceState { SPOKEN, CURRENT, UPCOMING }

private fun buildKaraokeString(
    segment: TranscriptionSegment,
    activeWord: Int,
    spokenCount: Int,
    sentenceState: SentenceState,
    colors: KaraokeColors
): AnnotatedString = buildAnnotatedString {
    if (segment.words.isEmpty()) {
        // Older transcripts have no word rows: highlight the whole sentence.
        val color = when (sentenceState) {
            SentenceState.SPOKEN -> colors.spoken
            SentenceState.CURRENT -> colors.current
            SentenceState.UPCOMING -> colors.upcoming
        }
        withStyle(
            SpanStyle(
                color = color,
                fontWeight = if (sentenceState == SentenceState.CURRENT) {
                    FontWeight.SemiBold
                } else {
                    FontWeight.Normal
                }
            )
        ) {
            append(segment.text)
        }
        return@buildAnnotatedString
    }

    segment.words.forEachIndexed { index, word ->
        if (index > 0) append(" ")
        val span = when {
            index < spokenCount -> SpanStyle(color = colors.spoken)
            index == activeWord -> SpanStyle(
                color = colors.current,
                fontWeight = FontWeight.Bold,
                background = colors.currentBackground
            )
            else -> SpanStyle(color = colors.upcoming)
        }
        withStyle(span) { append(word.text) }
    }
}
