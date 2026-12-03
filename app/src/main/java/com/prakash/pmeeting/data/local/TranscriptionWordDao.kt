package com.prakash.pmeeting.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface TranscriptionWordDao {

    @Query(
        "SELECT w.* FROM transcription_words w " +
            "INNER JOIN transcription_segments s ON w.segmentId = s.id " +
            "WHERE s.transcriptionId = :transcriptionId " +
            "ORDER BY s.startMs ASC, w.ordinal ASC"
    )
    fun observeByTranscriptionId(transcriptionId: Long): Flow<List<TranscriptionWordEntity>>

    @Query(
        "SELECT w.* FROM transcription_words w " +
            "INNER JOIN transcription_segments s ON w.segmentId = s.id " +
            "WHERE s.transcriptionId = :transcriptionId " +
            "ORDER BY s.startMs ASC, w.ordinal ASC"
    )
    suspend fun getByTranscriptionId(transcriptionId: Long): List<TranscriptionWordEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(words: List<TranscriptionWordEntity>)

    @Query("DELETE FROM transcription_words WHERE segmentId = :segmentId")
    suspend fun deleteBySegmentId(segmentId: Long)

    @Query(
        "DELETE FROM transcription_words WHERE segmentId IN " +
            "(SELECT id FROM transcription_segments WHERE transcriptionId = :transcriptionId)"
    )
    suspend fun deleteByTranscriptionId(transcriptionId: Long)
}
