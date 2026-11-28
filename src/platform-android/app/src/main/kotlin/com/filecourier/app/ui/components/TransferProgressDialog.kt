package com.filecourier.app.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.filecourier.app.viewmodel.TransferProgressState
import java.util.Locale

@Composable
fun TransferProgressDialog(
    progressState: TransferProgressState,
    onCancel: () -> Unit,
) {
    if (progressState is TransferProgressState.Active) {
        AlertDialog(
            onDismissRequest = { /* Modal dialog */ },
            title = {
                Text(
                    text = if (progressState.direction == "Sending") "Sending Files" else "Receiving Files",
                    style = MaterialTheme.typography.titleLarge,
                )
            },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    horizontalAlignment = Alignment.Start,
                ) {
                    Text(
                        text = "Please wait until transferring is done.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Spacer(modifier = Modifier.height(16.dp))

                    if (progressState.currentFileName.isNotEmpty()) {
                        val fileText = if (progressState.totalFiles > 1) {
                            "File (${progressState.currentFileIndex}/${progressState.totalFiles}): ${progressState.currentFileName}"
                        } else {
                            "File: ${progressState.currentFileName}"
                        }
                        Text(
                            text = fileText,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                    }

                    LinearProgressIndicator(
                        progress = progressState.progress,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp),
                        trackColor = MaterialTheme.colorScheme.surfaceVariant,
                        color = MaterialTheme.colorScheme.primary,
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        val formattedTransferred = formatBytes(progressState.bytesTransferred)
                        val formattedTotal = formatBytes(progressState.totalBytes)
                        val percentage = (progressState.progress * 100).toInt()

                        Text(
                            text = "$formattedTransferred / $formattedTotal",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.outline,
                        )
                        Text(
                            text = "$percentage%",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            },
            confirmButton = { },
            dismissButton = {
                TextButton(onClick = onCancel) {
                    Text("Cancel")
                }
            },
        )
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    val digitGroups = (kotlin.math.log10(bytes.toDouble()) / kotlin.math.log10(1024.0)).toInt().coerceIn(0, units.size - 1)
    return String.format(Locale.US, "%.1f %s", bytes / Math.pow(1024.0, digitGroups.toDouble()), units[digitGroups])
}
