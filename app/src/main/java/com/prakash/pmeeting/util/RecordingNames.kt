package com.prakash.pmeeting.util

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Pure naming and validation rules for recorded media files.
 *
 * Recordings are always saved first with a timestamp name such as
 * `Recording_20261202_115200.m4a`; renaming afterwards is optional. Keeping
 * these rules free of Android types makes the tricky parts (invalid characters,
 * extension handling, duplicate names) unit-testable on the JVM.
 */
object RecordingNames {

    /** Prefix used for every new recording, as shown in the rename screen. */
    const val DEFAULT_PREFIX = "Recording_"

    private const val TIMESTAMP_PATTERN = "yyyyMMdd_HHmmss"
    private const val MAX_STEM_LENGTH = 100

    /**
     * Characters that are illegal on Android's file systems (FAT/exFAT and
     * FUSE-backed storage) plus control characters.
     */
    private val ILLEGAL_CHARS = Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]")

    /** Extensions the app or a picker may use for audio/video media. */
    private val MEDIA_EXTENSIONS = setOf(
        "m4a", "mp4", "aac", "3gp", "amr", "wav", "ogg", "mp3", "flac", "opus", "webm", "mkv"
    )

    /** Default name stem for a recording started at [date], without extension. */
    fun defaultStem(date: Date = Date()): String =
        DEFAULT_PREFIX + SimpleDateFormat(TIMESTAMP_PATTERN, Locale.US).format(date)

    /** Default file name for a recording, e.g. `Recording_20261202_115200.m4a`. */
    fun defaultFileName(extension: String, date: Date = Date()): String {
        val ext = normalizeExtension(extension)
        val stem = defaultStem(date)
        return if (ext.isEmpty()) stem else "$stem.$ext"
    }

    /** Lower-case extension without a leading dot. */
    fun normalizeExtension(extension: String): String =
        extension.trim().removePrefix(".").lowercase(Locale.US)

    /**
     * Returns a user-facing validation message, or null when [name] can be used
     * as a file name stem. Path separators and reserved characters are rejected
     * instead of being silently replaced so the rename screen can explain the
     * problem.
     */
    fun validationError(name: String): String? {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return "Enter a name for the recording."
        if (trimmed == "." || trimmed == "..") return "That name cannot be used."
        if (trimmed.startsWith(".")) return "Names cannot start with a dot."
        if (trimmed.endsWith(".")) return "Names cannot end with a dot."
        if (trimmed.length > MAX_STEM_LENGTH) {
            return "Use $MAX_STEM_LENGTH characters or fewer."
        }
        if (ILLEGAL_CHARS.containsMatchIn(trimmed)) {
            return "Names cannot contain \\ / : * ? \" < > |."
        }
        return null
    }

    /**
     * Removes the file extension from [name] when it matches [extension], or
     * when it is a known media extension the user typed (for example
     * `planning.mp3` for an `.m4a` recording). Other dots are kept, because
     * they are valid inside a display name.
     */
    fun stemOf(name: String, extension: String): String {
        val trimmed = name.trim()
        val ext = normalizeExtension(extension)
        if (ext.isNotEmpty()) {
            val suffix = ".$ext"
            if (trimmed.endsWith(suffix, ignoreCase = true)) {
                return trimmed.dropLast(suffix.length).trim()
            }
        }
        // The recording's real extension is always re-appended by the rename,
        // so a typed media extension is treated as part of the old name.
        val dot = trimmed.lastIndexOf('.')
        if (dot > 0 && trimmed.substring(dot + 1).lowercase(Locale.US) in MEDIA_EXTENSIONS) {
            return trimmed.substring(0, dot).trim()
        }
        return trimmed
    }

    /**
     * Returns [base], or `base (1)`, `base (2)`, ... until [exists] is false.
     * Used to avoid overwriting an existing file (or an existing library title)
     * without ever failing the rename.
     */
    fun uniqueStem(base: String, exists: (String) -> Boolean): String {
        if (!exists(base)) return base
        var counter = 1
        while (true) {
            val candidate = "$base ($counter)"
            if (!exists(candidate)) return candidate
            counter++
        }
    }
}
