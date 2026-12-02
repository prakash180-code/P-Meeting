package com.prakash.pmeeting.ui

import android.app.Application
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.prakash.pmeeting.sharing.SharedImportManager
import com.prakash.pmeeting.ui.actionitem.ActionItemScreen
import com.prakash.pmeeting.ui.audio.AudioRecordScreen
import com.prakash.pmeeting.ui.detail.DetailScreen
import com.prakash.pmeeting.ui.email.EmailDraftScreen
import com.prakash.pmeeting.ui.home.HomeScreen
import com.prakash.pmeeting.ui.minutes.MinutesScreen
import com.prakash.pmeeting.ui.rename.RenameRecordingScreen
import com.prakash.pmeeting.ui.settings.SettingsScreen
import com.prakash.pmeeting.ui.share.ShareImportScreen
import com.prakash.pmeeting.ui.transcript.TranscriptScreen
import com.prakash.pmeeting.ui.video.VideoRecordScreen
import kotlinx.coroutines.flow.StateFlow

object Routes {
    const val HOME = "home"
    const val AUDIO_RECORD = "audioRecord"
    const val VIDEO_RECORD = "videoRecord"
    const val RENAME = "rename/{recordingId}"
    const val SHARE_IMPORT = "shareImport"
    const val DETAIL = "detail/{recordingId}"
    const val TRANSCRIPT = "transcript/{recordingId}"
    const val MINUTES = "minutes/{recordingId}"
    const val ACTION_ITEMS = "actionItems/{recordingId}"
    const val EMAIL_DRAFT = "emailDraft/{recordingId}"
    const val SETTINGS = "settings"

    fun detail(id: Long): String = "detail/$id"
    fun rename(id: Long): String = "rename/$id"
    fun transcript(id: Long): String = "transcript/$id"
    fun minutes(id: Long): String = "minutes/$id"
    fun actionItems(id: Long): String = "actionItems/$id"
    fun emailDraft(id: Long): String = "emailDraft/$id"
    fun settings(): String = "settings"
}

fun NavController.backToLibrary() {
    popBackStack(Routes.HOME, inclusive = false)
}

/**
 * @param sharedImportManager imports sharesheets files; null in previews/tests.
 * @param pendingShareSession emits a new session id each time the activity
 *   receives a share, which opens the share-import screen once.
 */
@Composable
fun PMeetingApp(
    sharedImportManager: SharedImportManager? = null,
    pendingShareSession: StateFlow<Long?>? = null,
    onShareHandled: () -> Unit = {}
) {
    val navController = rememberNavController()

    if (pendingShareSession != null) {
        val shareSessionId by pendingShareSession.collectAsStateWithLifecycle()
        LaunchedEffect(shareSessionId) {
            if (shareSessionId != null) {
                navController.navigate(Routes.SHARE_IMPORT) { launchSingleTop = true }
                onShareHandled()
            }
        }
    }

    NavHost(navController = navController, startDestination = Routes.HOME) {
        composable(Routes.HOME) {
            HomeScreen(
                onOpenAudioRecorder = { navController.navigate(Routes.AUDIO_RECORD) },
                onOpenVideoRecorder = { navController.navigate(Routes.VIDEO_RECORD) },
                onOpenRecording = { id -> navController.navigate(Routes.detail(id)) },
                onOpenSettings = { navController.navigate(Routes.settings()) },
                onOpenTranscript = { id -> navController.navigate(Routes.transcript(id)) }
            )
        }

        composable(Routes.SHARE_IMPORT) {
            if (sharedImportManager != null) {
                ShareImportScreen(
                    manager = sharedImportManager,
                    onOpenLibrary = { navController.backToLibrary() },
                    onOpenRecording = { id -> navController.navigate(Routes.detail(id)) }
                )
            } else {
                // Should not happen in the app; keep the destination safe.
                LaunchedEffect(Unit) { navController.backToLibrary() }
            }
        }

        composable(Routes.AUDIO_RECORD) {
            AudioRecordScreen(
                onDone = { navController.popBackStack() },
                onSaved = { id ->
                    navController.navigate(Routes.rename(id)) {
                        // The take is saved; the recorder screen must not remain
                        // behind the rename screen.
                        popUpTo(Routes.AUDIO_RECORD) { inclusive = true }
                    }
                }
            )
        }

        composable(Routes.VIDEO_RECORD) {
            VideoRecordScreen(
                onDone = { navController.popBackStack() },
                onSaved = { id ->
                    navController.navigate(Routes.rename(id)) {
                        popUpTo(Routes.VIDEO_RECORD) { inclusive = true }
                    }
                }
            )
        }

        composable(
            route = Routes.RENAME,
            arguments = listOf(navArgument("recordingId") { type = NavType.LongType })
        ) { backStackEntry ->
            val id = backStackEntry.arguments?.getLong("recordingId") ?: -1L
            RenameRecordingScreen(
                recordingId = id,
                onDone = { navController.backToLibrary() }
            )
        }

        composable(
            route = Routes.DETAIL,
            arguments = listOf(navArgument("recordingId") { type = NavType.LongType })
        ) { backStackEntry ->
            val id = backStackEntry.arguments?.getLong("recordingId") ?: -1L
            DetailScreen(
                onBack = { navController.popBackStack() },
                recordingId = id,
                onViewTranscript = { navController.navigate(Routes.transcript(id)) },
                onViewMinutes = { navController.navigate(Routes.minutes(id)) },
                onManageActionItems = { navController.navigate(Routes.actionItems(id)) },
                onViewEmailDraft = { navController.navigate(Routes.emailDraft(id)) }
            )
        }

        composable(
            route = Routes.TRANSCRIPT,
            arguments = listOf(navArgument("recordingId") { type = NavType.LongType })
        ) { backStackEntry ->
            val id = backStackEntry.arguments?.getLong("recordingId") ?: -1L
            TranscriptScreen(
                onBack = { navController.popBackStack() },
                recordingId = id
            )
        }

        composable(
            route = Routes.MINUTES,
            arguments = listOf(navArgument("recordingId") { type = NavType.LongType })
        ) { backStackEntry ->
            val id = backStackEntry.arguments?.getLong("recordingId") ?: -1L
            MinutesScreen(
                onBack = { navController.popBackStack() },
                recordingId = id
            )
        }

        composable(
            route = Routes.ACTION_ITEMS,
            arguments = listOf(navArgument("recordingId") { type = NavType.LongType })
        ) { backStackEntry ->
            val id = backStackEntry.arguments?.getLong("recordingId") ?: -1L
            ActionItemScreen(
                onBack = { navController.popBackStack() },
                recordingId = id
            )
        }

        composable(
            route = Routes.EMAIL_DRAFT,
            arguments = listOf(navArgument("recordingId") { type = NavType.LongType })
        ) { backStackEntry ->
            val id = backStackEntry.arguments?.getLong("recordingId") ?: -1L
            EmailDraftScreen(
                onBack = { navController.popBackStack() },
                recordingId = id
            )
        }

        composable(Routes.SETTINGS) {
            SettingsScreen(onBack = { navController.popBackStack() })
        }
    }
}

/**
 * Returns to the meeting library from anywhere in the graph. Sharing opens the
 * import screen on top of whatever was visible, so a plain pop would return to
 * an unrelated detail screen instead of the library.
 */
private fun NavHostController.backToLibrary() {
    if (!popBackStack(Routes.HOME, inclusive = false)) {
        navigate(Routes.HOME) { launchSingleTop = true }
    }
}
