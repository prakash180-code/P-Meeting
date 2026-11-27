package com.prakash.pmeeting.sharing

import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat

/** A local file received through ACTION_SEND / ACTION_SEND_MULTIPLE. */
data class SharedFileInput(
    val uri: Uri,
    val declaredMimeType: String?
)

/**
 * Reads shared files from an intent without assuming filesystem paths.
 *
 * Share senders put URIs in `EXTRA_STREAM` and/or `ClipData`; some put them in
 * both and some only fill one. Both are collected, deduplicated by URI and the
 * per-item MIME type from `ClipData` is preferred over the intent-wide type.
 */
object SharedIntentParser {

    fun parse(intent: Intent): List<SharedFileInput> {
        val action = intent.action
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) {
            return emptyList()
        }
        val fallbackMime = intent.type
        val collected = LinkedHashMap<String, SharedFileInput>()

        // ClipData first: its description carries a more specific MIME type per
        // item, which matters for ACTION_SEND_MULTIPLE.
        intent.clipData?.let { clip ->
            for (index in 0 until clip.itemCount) {
                val uri = clip.getItemAt(index).uri ?: continue
                val mime = clip.description?.getMimeType(index)?.takeIf { it.isNotBlank() }
                    ?: fallbackMime
                collected.putIfAbsent(uri.toString(), SharedFileInput(uri, mime))
            }
        }

        if (action == Intent.ACTION_SEND) {
            IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                ?.let { uri ->
                    collected.putIfAbsent(uri.toString(), SharedFileInput(uri, fallbackMime))
                }
        } else {
            IntentCompat.getParcelableArrayListExtra(
                intent,
                Intent.EXTRA_STREAM,
                Uri::class.java
            )?.forEach { uri ->
                collected.putIfAbsent(uri.toString(), SharedFileInput(uri, fallbackMime))
            }
        }

        return collected.values.toList()
    }

    /**
     * Stable fingerprint of a delivered share. Used to ignore the same intent
     * being delivered again after an activity/process recreation.
     */
    fun signature(files: List<SharedFileInput>): String =
        files
            .map { "${it.uri}|${it.declaredMimeType.orEmpty()}" }
            .sorted()
            .joinToString("|")
}
