package nl.marcel.peakping

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/** A backup message shown over the current screen. Not a data class: repeats must restart the timer. */
class BackupNotice(
    val text: String,
    val offerSetup: Boolean = false,
    /** Offers "Don't show again". */
    val canHide: Boolean = false,
)

/**
 * Backup setup dialog, file pickers and notices. Placed on top of [ElevationScreen] so they
 * work from every sub-screen.
 */
@Composable
fun BackupOverlay(viewModel: ElevationViewModel) {
    val notice by viewModel.backupNotice.collectAsState()
    val showSetup by viewModel.showBackupSetup.collectAsState()

    val createFile = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri -> uri?.let(viewModel::enableBackup) }
    val openFile = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let(viewModel::enableBackup) }

    if (showSetup) {
        AlertDialog(
            onDismissRequest = viewModel::dismissBackupSetup,
            title = { Text("Automatic backup") },
            text = {
                Text(
                    "Choose a file outside the app. PeakPing updates it whenever you add, rename " +
                        "or delete a location, and it stays there if you uninstall the app.\n\n" +
                        "Reinstalled PeakPing? Choose your existing backup to restore your locations."
                )
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    TextButton(onClick = {
                        viewModel.dismissBackupSetup()
                        createFile.launch(PinBackup.DEFAULT_FILE_NAME)
                    }) { Text("Create new backup") }
                    TextButton(onClick = {
                        viewModel.dismissBackupSetup()
                        // Some file providers don't recognise .json and report a generic type.
                        openFile.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
                    }) { Text("Use existing backup") }
                    TextButton(onClick = viewModel::dismissBackupSetup) { Text("Cancel") }
                }
            }
        )
    }

    notice?.let { current ->
        LaunchedEffect(current) {
            delay(if (current.offerSetup) 8000L else 4000L)
            viewModel.dismissBackupNotice(current)
        }
        Box(modifier = Modifier.fillMaxSize()) {
            Snackbar(
                // Clears the bottom bar, and the undo message on the Saved Locations screen.
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(start = 16.dp, end = 16.dp, bottom = 96.dp),
                containerColor = Color(0xFF1A2A3A),
                contentColor = Color.White,
                action = if (current.offerSetup) {
                    {
                        Row {
                            if (current.canHide) {
                                TextButton(onClick = { viewModel.hideBackupHint(current) }) {
                                    Text("Don't show again", color = Color.White)
                                }
                            }
                            TextButton(onClick = {
                                viewModel.dismissBackupNotice(current)
                                viewModel.requestBackupSetup()
                            }) {
                                Text("Set up", color = AccentGreen, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                } else null,
                actionOnNewLine = current.canHide,
                dismissAction = {
                    IconButton(onClick = { viewModel.dismissBackupNotice(current) }) {
                        Icon(Icons.Default.Close, contentDescription = "Dismiss", tint = Color.White)
                    }
                }
            ) {
                Text(current.text)
            }
        }
    }
}
