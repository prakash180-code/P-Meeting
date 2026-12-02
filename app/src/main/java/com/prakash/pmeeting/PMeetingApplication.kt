package com.prakash.pmeeting

import android.app.Application
import com.prakash.pmeeting.playback.WaveformBackfill
import com.prakash.pmeeting.transcription.AutoTranscription
import com.prakash.pmeeting.transcription.TranscriptionNotifications
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * P-Meeting is local-first: recordings, database and transcripts never leave
 * the device. The only network access is the optional Whisper model download in
 * Settings.
 */
class PMeetingApplication : Application() {

    lateinit var container: AppContainer
        private set

    /**
     * Process-wide scope for work that must survive a screen or ViewModel being
     * torn down (for example finalizing and saving a recording while the user
     * navigates back). Cancellation never reaches this scope, so a pending save
     * is not lost when the recorder screen leaves composition.
     */
    val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this, applicationScope)
        TranscriptionNotifications.ensureChannel(this)

        // Startup recovery, then transcription and waveform preparation:
        // 1. Restore recordings whose file was finalized but whose database row
        //    was lost (for example a crash between Stop and the insert).
        // 2. Queue automatic transcription for those recovered takes.
        // 3. Resume jobs interrupted by process death.
        // 4. Precompute waveforms (after recovery so new rows get one too).
        applicationScope.launch {
            val recovered = runCatching {
                container.recordingRepository.recoverOrphanedRecordings()
            }.getOrDefault(emptyList())
            recovered.forEach { id ->
                runCatching {
                    AutoTranscription.enqueue(
                        context = this@PMeetingApplication,
                        repository = container.recordingRepository,
                        recordingId = id
                    )
                }
            }
            runCatching {
                AutoTranscription.recover(
                    context = this@PMeetingApplication,
                    repository = container.recordingRepository,
                    modelReady = container.modelManager.hasAnyModelFile()
                )
            }
            runCatching {
                WaveformBackfill.run(
                    context = this@PMeetingApplication,
                    repository = container.recordingRepository,
                    cache = container.waveformCache
                )
            }
        }
    }
}
