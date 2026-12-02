package com.prakash.pmeeting.ui.rename

import android.app.Application
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel

/**
 * Shown automatically after every successfully saved recording.
 *
 * The recording already has a library row and a timestamp file name before this
 * screen appears. Back, "Keep As It Is" and even killing the app all keep it;
 * "Save" is the only action that renames anything.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RenameRecordingScreen(
    recordingId: Long,
    onDone: () -> Unit
) {
    val context = LocalContext.current
    val viewModel: RenameRecordingViewModel = viewModel(
        factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return RenameRecordingViewModel(
                    context.applicationContext as Application,
                    recordingId
                ) as T
            }
        }
    )
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    LaunchedEffect(uiState.finished) {
        if (uiState.finished) onDone()
    }

    // Dismissing the screen is always safe: the recording is already saved.
    BackHandler { onDone() }

    Scaffold(
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onBackground,
        topBar = {
            TopAppBar(
                title = { Text("Rename Recording") },
                navigationIcon = {
                    TextButton(onClick = onDone) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back"
                        )
                    }
                },
                modifier = Modifier.statusBarsPadding()
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            when {
                uiState.loading -> {
                    Spacer(Modifier.height(48.dp))
                    CircularProgressIndicator()
                }

                uiState.missing -> {
                    Spacer(Modifier.height(48.dp))
                    Text(
                        text = "This recording is no longer in the library.",
                        style = MaterialTheme.typography.bodyLarge
                    )
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = onDone) { Text("Back to library") }
                }

                else -> {
                    Text(
                        text = "Your recording is saved. Rename it if you like, " +
                            "or keep the timestamp name.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(24.dp))

                    OutlinedTextField(
                        value = uiState.fileName,
                        onValueChange = viewModel::onFileNameChange,
                        label = { Text("Filename") },
                        singleLine = true,
                        isError = uiState.error != null,
                        supportingText = {
                            Text(
                                uiState.error
                                    ?: "Saved as .${uiState.extension}"
                            )
                        },
                        modifier = Modifier.fillMaxWidth()
                    )

                    Spacer(Modifier.height(24.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        OutlinedButton(
                            onClick = viewModel::keepAsIs,
                            enabled = !uiState.saving,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Keep As It Is")
                        }
                        Button(
                            onClick = viewModel::save,
                            enabled = !uiState.saving && uiState.fileName.isNotBlank(),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Save")
                        }
                    }

                    if (uiState.saving) {
                        Spacer(Modifier.height(16.dp))
                        Text(
                            text = "Renaming…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}
