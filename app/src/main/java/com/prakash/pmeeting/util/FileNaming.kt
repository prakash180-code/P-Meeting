package com.prakash.pmeeting.util

/**
 * Pure filename helpers for files received from other apps or picked by the
 * user. Keeping this free of Android types makes the edge cases (missing
 * names, path-like names, unsupported characters) unit-testable.
 */
object FileNaming {

    private val ILLEGAL_FILE_CHARS = Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]")
    private const val MAX_FILE_NAME_LENGTH = 120

    /**
     * Picks the most useful name available for a shared file.
     *
     * [metadataName] is the provider's `DISPLAY_NAME`; [lastPathSegment] is the
     * URI fallback. Opaque numeric segments (typical for MediaStore ids) are
     * ignored so the UI never shows a meaningless number.
     */
    fun displayName(metadataName: String?, lastPathSegment: String?): String {
        val meta = metadataName?.let(::stripPath)?.takeIf { it.isNotBlank() }
        if (meta != null) return meta
        val segment = lastPathSegment?.let(::stripPath)?.takeIf { it.isNotBlank() }
        if (segment != null && !segment.all { it.isDigit() }) return segment
        return "Shared recording"
    }

    /** Human title for the library: the filename without its extension. */
    fun title(displayName: String, isVideo: Boolean): String {
        val base = displayName.substringBeforeLast('.', displayName).trim()
        return base.ifBlank { if (isVideo) "Shared video" else "Shared audio" }
    }

    /**
     * Makes a name safe for the app's private storage. The original file is
     * never renamed; this only names the imported copy.
     */
    fun safeFileName(name: String): String {
        val cleaned = stripPath(name)
            .replace(ILLEGAL_FILE_CHARS, "_")
            .trim()
            .trim('.')
            .take(MAX_FILE_NAME_LENGTH)
        return cleaned.ifBlank { "shared_recording" }
    }

    private fun stripPath(name: String): String =
        name.trim().substringAfterLast('/').substringAfterLast('\\')
}
