package com.prakash.pmeeting.data.local

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Room row for one word inside a [TranscriptionSegmentEntity].
 *
 * The foreign key cascades, so deleting a segment or its transcription removes
 * the word rows automatically. Word rows are written only when whisper.cpp
 * produced real DTW timings; a segment with no rows simply falls back to
 * sentence-level highlighting.
 */
@Entity(
    tableName = "transcription_words",
    foreignKeys = [
        ForeignKey(
            entity = TranscriptionSegmentEntity::class,
            parentColumns = ["id"],
            childColumns = ["segmentId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("segmentId")]
)
data class TranscriptionWordEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val segmentId: Long,
    val startMs: Long,
    val endMs: Long,
    val text: String,
    /** Position of the word inside its segment, preserving sentence order. */
    val ordinal: Int
)
