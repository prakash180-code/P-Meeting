package com.prakash.pmeeting.sharing

import android.content.Context

/**
 * Prevents the same Sharesheet intent from being imported twice when Android
 * re-delivers it after an activity or process recreation.
 *
 * A deliberate re-share of the same file later is still allowed: only an
 * identical delivery inside [WINDOW_MS] is ignored.
 */
object SharedIntakeGuard {

    private const val PREFS = "shared_import_intake"
    private const val KEY_SIGNATURE = "last_signature"
    private const val KEY_TIME = "last_time"
    private const val WINDOW_MS = 20_000L

    @Synchronized
    fun claim(context: Context, signature: String): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val previous = prefs.getString(KEY_SIGNATURE, null)
        val previousAt = prefs.getLong(KEY_TIME, 0L)
        if (previous == signature && now - previousAt in 0..WINDOW_MS) {
            return false
        }
        prefs.edit()
            .putString(KEY_SIGNATURE, signature)
            .putLong(KEY_TIME, now)
            .apply()
        return true
    }
}
