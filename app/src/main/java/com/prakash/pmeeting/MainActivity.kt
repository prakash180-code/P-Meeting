package com.prakash.pmeeting

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.prakash.pmeeting.sharing.SharedIntakeGuard
import com.prakash.pmeeting.sharing.SharedIntentParser
import com.prakash.pmeeting.ui.PMeetingApp
import com.prakash.pmeeting.ui.theme.AppBackground
import com.prakash.pmeeting.ui.theme.PMeetingTheme
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : ComponentActivity() {

    /**
     * Emits the id of each newly accepted share so the Compose graph can open
     * the import screen once. Kept in the activity because it is a one-shot UI
     * event; the import itself runs in the application container.
     */
    private val shareSessionRequest = MutableStateFlow<Long?>(null)

    private val container: AppContainer
        get() = (application as PMeetingApplication).container

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // A restored activity already had its chance to import this share. If
        // the process died mid-import, sharing again is safer than duplicating
        // an entry that may already be in the library.
        handleShareIntent(intent, restored = savedInstanceState != null)

        val themePreference = container.themePreference
        setContent {
            val darkOverride by themePreference.darkTheme.collectAsStateWithLifecycle()
            val darkTheme = darkOverride ?: isSystemInDarkTheme()
            // The app theme can differ from the system night setting. Re-derive
            // the system-bar icon colours from the resolved app theme so the
            // clock/status icons stay readable in both directions.
            SideEffect {
                enableEdgeToEdge(
                    statusBarStyle = SystemBarStyle.auto(
                        Color.TRANSPARENT,
                        Color.TRANSPARENT
                    ) { darkTheme }
                )
            }
            PMeetingTheme(darkTheme = darkTheme) {
                Box(modifier = Modifier.fillMaxSize()) {
                    AppBackground(dark = darkTheme)
                    PMeetingApp(
                        sharedImportManager = container.sharedImportManager,
                        pendingShareSession = shareSessionRequest,
                        onShareHandled = { shareSessionRequest.value = null }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent, restored = false)
    }

    /**
     * Parses ACTION_SEND / ACTION_SEND_MULTIPLE without assuming a filesystem
     * path. Nothing happens for other intents (launcher, text-only shares).
     */
    private fun handleShareIntent(intent: Intent?, restored: Boolean) {
        val incoming = intent ?: return
        val files = SharedIntentParser.parse(incoming)
        if (files.isEmpty() || restored) return

        // The same delivery can be handed to us twice (for example during an
        // activity recreation); a deliberate later re-share is still allowed.
        val accepted = SharedIntakeGuard.claim(this, SharedIntentParser.signature(files))
        // Strip the payload so a stale intent cannot import the files again if
        // this activity is ever recreated from it.
        consumeShareIntent(incoming)
        if (!accepted) return

        val sessionId = container.sharedImportManager.submit(files) ?: return
        shareSessionRequest.value = sessionId
    }

    private fun consumeShareIntent(intent: Intent) {
        intent.action = null
        intent.type = null
        intent.clipData = null
        intent.removeExtra(Intent.EXTRA_STREAM)
        setIntent(intent)
    }
}
