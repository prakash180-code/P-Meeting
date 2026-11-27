package com.prakash.pmeeting

import com.prakash.pmeeting.util.FileNaming
import org.junit.Assert.assertEquals
import org.junit.Test

class FileNamingTest {

    @Test
    fun displayName_prefersProviderMetadata() {
        assertEquals(
            "Board meeting.m4a",
            FileNaming.displayName("Board meeting.m4a", "12345")
        )
    }

    @Test
    fun displayName_stripsPathFromMetadata() {
        assertEquals(
            "Interview.mp3",
            FileNaming.displayName("/storage/emulated/0/Download/Interview.mp3", null)
        )
    }

    @Test
    fun displayName_ignoresOpaqueMediaStoreId() {
        assertEquals(
            "Shared recording",
            FileNaming.displayName(null, "1000000123")
        )
    }

    @Test
    fun displayName_fallsBackToReadableUriSegment() {
        assertEquals(
            "recording.wav",
            FileNaming.displayName(null, "recording.wav")
        )
    }

    @Test
    fun displayName_blankMetadataFallsBackToUri() {
        assertEquals(
            "clip.ogg",
            FileNaming.displayName("   ", "clip.ogg")
        )
    }

    @Test
    fun title_removesExtension() {
        assertEquals("Team sync", FileNaming.title("Team sync.mp4", isVideo = true))
        assertEquals("Team sync", FileNaming.title("Team sync.m4a", isVideo = false))
    }

    @Test
    fun title_fallsBackWhenNameHasNoStem() {
        assertEquals("Shared video", FileNaming.title(".mp4", isVideo = true))
        assertEquals("Shared audio", FileNaming.title(".mp3", isVideo = false))
    }

    @Test
    fun safeFileName_replacesIllegalCharacters() {
        assertEquals(
            "c_d_e_f_g_h_i_j",
            FileNaming.safeFileName("a/b\\c:d*e?f\"g<h>i|j")
        )
    }

    @Test
    fun safeFileName_stripsLeadingAndTrailingDots() {
        assertEquals("name", FileNaming.safeFileName("...name..."))
    }

    @Test
    fun safeFileName_neverBlank() {
        assertEquals("shared_recording", FileNaming.safeFileName("   "))
    }
}
