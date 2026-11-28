package com.filecourier.app.viewmodel

import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.util.Log
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.filecourier.app.data.AppDatabase
import com.filecourier.app.data.SettingsRepository
import com.filecourier.app.data.TransferHistoryRecord
import com.filecourier.app.service.TransferForegroundService
import com.filecourier.network.TransferManager
import com.filecourier.network.models.TransferRequestHeader
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

sealed class IncomingRequestState {
    object Idle : IncomingRequestState()
    data class Pending(
        val header: TransferRequestHeader,
        val isAutoAccepted: Boolean,
        val onRespond: (Boolean) -> Unit,
    ) : IncomingRequestState()
}

sealed class TransferProgressState {
    object Idle : TransferProgressState()
    data class Active(
        val transferId: String = "",
        val direction: String, // "Sending" or "Receiving"
        val currentFileName: String,
        val currentFileIndex: Int = 1,
        val totalFiles: Int = 1,
        val bytesTransferred: Long = 0L,
        val totalBytes: Long = 0L,
        val progress: Float = 0f,
    ) : TransferProgressState()
}

class TransferViewModel(application: Application) : AndroidViewModel(application) {
    private val transferManager = TransferManager()
    private val settingsRepo = SettingsRepository(application)
    private val historyDao = AppDatabase.getDatabase(application).historyDao()

    private val _incomingRequest = MutableStateFlow<IncomingRequestState>(IncomingRequestState.Idle)
    val incomingRequest: StateFlow<IncomingRequestState> = _incomingRequest.asStateFlow()

    private val _transferProgress = MutableStateFlow<TransferProgressState>(TransferProgressState.Idle)
    val transferProgress: StateFlow<TransferProgressState> = _transferProgress.asStateFlow()

    private var currentReceivingFile: File? = null
    private var currentOutputStream: FileOutputStream? = null
    private var currentTransferId: String? = null
    private var currentReceivingSenderId: String? = null
    private var currentSendJob: Job? = null

    // Map to track active transfer IDs by SenderId to handle concurrent requests
    private val activeTransfers = mutableMapOf<String, String>()
    private val cancelledIncomingSenders = ConcurrentHashMap.newKeySet<String>()
    private var activeTransferCount = 0

    private fun incrementActiveTransfers() {
        activeTransferCount++
        if (activeTransferCount == 1) {
            TransferForegroundService.startService(getApplication())
        }
    }

    private fun decrementActiveTransfers() {
        activeTransferCount--
        if (activeTransferCount <= 0) {
            activeTransferCount = 0
            TransferForegroundService.stopService(getApplication())
        }
    }

    init {
        startListeningForTransfers()
    }

    fun cancelTransfer() {
        viewModelScope.launch {
            val activeState = _transferProgress.value
            val tid = (activeState as? TransferProgressState.Active)?.transferId ?: currentTransferId
            val isReceiving = activeState is TransferProgressState.Active && activeState.direction == "Receiving"

            if (isReceiving) {
                currentReceivingSenderId?.let { senderId ->
                    cancelledIncomingSenders.add(senderId)
                    transferManager.cancelIncomingTransfer(senderId)
                }
            }

            currentSendJob?.cancel()
            currentSendJob = null

            if (!isReceiving) {
                try {
                    currentOutputStream?.close()
                } catch (e: Exception) {
                    Log.e("TransferViewModel", "Error closing stream on cancel", e)
                }
                currentOutputStream = null
                currentReceivingFile = null
            }

            _transferProgress.value = TransferProgressState.Idle

            if (tid != null) {
                historyDao.updateStatus(tid, "Cancelled")
            }
        }
    }

    private fun startListeningForTransfers() {
        viewModelScope.launch {
            var receivingTotalBytes = 0L
            var receivingTotalFiles = 1
            var receivingAccumulatedBytes = 0L
            var receivingCurrentFileIndex = 1
            var receivingHeaderFiles: List<com.filecourier.network.models.FileItem>? = null

            transferManager.startListening(
                port = 45455,
                onIncomingRequest = { header ->
                    val tid = UUID.randomUUID().toString()
                    activeTransfers[header.SenderId] = tid
                    
                    val files = header.Files.orEmpty()
                    val initialPath = if (files.isNotEmpty()) {
                        File(File(settingsRepo.getDefaultSaveLocationPath()), files.first().FileName).absolutePath
                    } else ""

                    val record = TransferHistoryRecord(
                        transferId = tid,
                        counterpartyId = header.SenderId,
                        counterpartyName = header.SenderName,
                        direction = "Received",
                        itemName = if (files.isNotEmpty()) files.first().FileName else (header.TextPayload ?: "Text Message"),
                        itemPath = initialPath,
                        totalFiles = if (files.isNotEmpty()) files.size else 1,
                        totalSize = if (files.isNotEmpty()) files.sumOf { it.FileSize } else header.TextPayload?.length?.toLong() ?: 0L,
                        timestamp = System.currentTimeMillis(),
                        status = "InProgress",
                    )
                    historyDao.insertOrUpdate(record)

                    // Permission dialog logic
                    val isTrusted = settingsRepo.isDeviceTrusted(header.SenderId)
                    val deferred = CompletableDeferred<Boolean>()
                    
                    // Push to UI to prompt user
                    _incomingRequest.value = IncomingRequestState.Pending(header, isAutoAccepted = isTrusted) { result ->
                        deferred.complete(result)
                    }
                    
                    // Wait for user action (Accept/Allow or Decline/Reject)
                    val accepted = deferred.await()
                    if (accepted) {
                        currentTransferId = tid
                        currentReceivingSenderId = header.SenderId
                        cancelledIncomingSenders.remove(header.SenderId)
                        incrementActiveTransfers()

                        if (files.isNotEmpty()) {
                            receivingHeaderFiles = files
                            receivingTotalBytes = files.sumOf { it.FileSize }
                            receivingTotalFiles = files.size
                            receivingAccumulatedBytes = 0L
                            receivingCurrentFileIndex = 1

                            _transferProgress.value = TransferProgressState.Active(
                                transferId = tid,
                                direction = "Receiving",
                                currentFileName = files.first().FileName,
                                currentFileIndex = 1,
                                totalFiles = receivingTotalFiles,
                                bytesTransferred = 0L,
                                totalBytes = receivingTotalBytes,
                                progress = 0f,
                            )
                        }
                    } else {
                        historyDao.updateStatus(tid, "Cancelled")
                    }
                    accepted
                },
                onFileChunkReceived = chunk@{ header, fileName, chunk ->
                    if (header.SenderId in cancelledIncomingSenders) {
                        return@chunk
                    }
                    withContext(Dispatchers.IO) {
                        if (header.SenderId in cancelledIncomingSenders) {
                            return@withContext
                        }
                        try {
                            if (currentReceivingFile?.name != fileName) {
                                currentOutputStream?.close()
                                val baseDir = settingsRepo.getDefaultSaveLocationPath()
                                var downloadDir = File(baseDir)
                                
                                // Attempt to create the directory
                                if (!downloadDir.exists()) {
                                    val created = downloadDir.mkdirs()
                                    if (!created && !downloadDir.exists()) {
                                        // If custom location fails, fallback to app-specific directory which is guaranteed writable
                                        Log.w("TransferViewModel", "Failed to create custom directory: $baseDir. Falling back.")
                                        downloadDir = File(getApplication<Application>().getExternalFilesDir(null), "Downloads")
                                        downloadDir.mkdirs()
                                    }
                                }
                                
                                val file = File(downloadDir, fileName)
                                Log.d("TransferViewModel", "Saving file to: ${file.absolutePath}")
                                currentReceivingFile = file
                                try {
                                    currentOutputStream = FileOutputStream(file, true)
                                } catch (e: Exception) {
                                    Log.e("TransferViewModel", "Primary stream open failed, attempting fallback save location", e)
                                    // Final fallback to internal cache if external storage is completely blocked
                                    val fallbackFile = File(getApplication<Application>().cacheDir, fileName)
                                    currentReceivingFile = fallbackFile
                                    currentOutputStream = FileOutputStream(fallbackFile, true)
                                }
                                
                                // Update history record with actual absolute path
                                currentTransferId?.let { tid ->
                                    historyDao.updateItemPath(tid, currentReceivingFile?.absolutePath ?: "")
                                }
                            }
                            currentOutputStream?.write(chunk)
                            currentOutputStream?.flush()
                        } catch (e: Exception) {
                            Log.e("TransferViewModel", "CRITICAL: Error writing chunk for $fileName", e)
                            viewModelScope.launch(Dispatchers.Main) {
                                Toast.makeText(getApplication(), "Error saving $fileName: ${e.localizedMessage}", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                },
                onFileComplete = fileComplete@{ header, fileName ->
                    if (header.SenderId in cancelledIncomingSenders) {
                        return@fileComplete
                    }
                    val savedFile = currentReceivingFile
                    Log.d("TransferViewModel", "Completed receiving $fileName. Saved to: ${savedFile?.absolutePath}")
                    
                    val streamToClose = currentOutputStream
                    currentOutputStream = null
                    currentReceivingFile = null
                    
                    try {
                        streamToClose?.let { 
                            withContext(Dispatchers.IO) {
                                it.close()
                            }
                        }
                        
                        val completedFile = receivingHeaderFiles?.find { it.FileName == fileName }
                        if (completedFile != null) {
                            receivingAccumulatedBytes += completedFile.FileSize
                            if (receivingCurrentFileIndex < receivingTotalFiles) {
                                receivingCurrentFileIndex++
                            }
                        }

                        // Trigger media scan to make file visible in Gallery/File Managers
                        savedFile?.let { file ->
                            MediaScannerConnection.scanFile(
                                getApplication(),
                                arrayOf(file.absolutePath),
                                null
                            ) { path, uri ->
                                Log.d("TransferViewModel", "Media scan complete for $path: $uri")
                            }
                        }
                        
                        // Show confirmation toast
                        viewModelScope.launch(Dispatchers.Main) {
                            Toast.makeText(
                                getApplication(),
                                "Saved: $fileName",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    } catch (e: Exception) {
                        Log.e("TransferViewModel", "Error closing stream for $fileName", e)
                    }
                },
                onProgress = progress@{ header, fileName, bytesReceived, _ ->
                    if (header.SenderId in cancelledIncomingSenders) {
                        return@progress
                    }
                    val overallTransferred = receivingAccumulatedBytes + bytesReceived
                    val totalSize = receivingTotalBytes
                    val progress = if (totalSize > 0) (overallTransferred.toFloat() / totalSize).coerceIn(0f, 1f) else 0f

                    _transferProgress.value = TransferProgressState.Active(
                        transferId = currentTransferId ?: "",
                        direction = "Receiving",
                        currentFileName = fileName,
                        currentFileIndex = receivingCurrentFileIndex,
                        totalFiles = receivingTotalFiles,
                        bytesTransferred = overallTransferred,
                        totalBytes = totalSize,
                        progress = progress,
                    )
                },
                onTransferFailed = { header, error ->
                    Log.w("TransferViewModel", "Transfer failed or cancelled by remote sender", error)
                    val senderId = header?.SenderId
                    val tid = if (senderId != null) activeTransfers.remove(senderId) else currentTransferId
                    if (tid != null) {
                        viewModelScope.launch {
                            historyDao.updateStatus(tid, "Cancelled")
                            decrementActiveTransfers()
                        }
                    }
                    if (senderId != null) {
                        cancelledIncomingSenders.remove(senderId)
                        if (currentReceivingSenderId == senderId) {
                            currentReceivingSenderId = null
                            if (currentTransferId == tid) currentTransferId = null
                        }
                    }

                    try {
                        currentOutputStream?.close()
                    } catch (ex: Exception) {
                        Log.e("TransferViewModel", "Error closing output stream on failure", ex)
                    }
                    currentOutputStream = null
                    currentReceivingFile = null

                    _transferProgress.value = TransferProgressState.Idle
                },
            ) { header ->
                Log.d("TransferViewModel", "Transfer session completed for ${header.SenderName}")
                val tid = activeTransfers.remove(header.SenderId)
                cancelledIncomingSenders.remove(header.SenderId)
                if (currentReceivingSenderId == header.SenderId) {
                    currentReceivingSenderId = null
                    if (currentTransferId == tid) currentTransferId = null
                }
                tid?.let {
                    viewModelScope.launch {
                        historyDao.updateStatus(it, "Completed")
                        decrementActiveTransfers()
                    }
                }
                _transferProgress.value = TransferProgressState.Idle
            }
        }
    }

    fun copyToClipboard(text: String) {
        val context = getApplication<Application>()
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = android.content.ClipData.newPlainText("FileCourier Message", text)
        clipboard.setPrimaryClip(clip)
    }

    fun respondToRequest(accept: Boolean, alwaysAccept: Boolean = false) {
        val state = _incomingRequest.value
        if (state is IncomingRequestState.Pending) {
            if (alwaysAccept) {
                viewModelScope.launch {
                    settingsRepo.addTrustedDevice(state.header.SenderId, state.header.SenderName)
                }
            }
            state.onRespond(accept)
            _incomingRequest.value = IncomingRequestState.Idle
        }
    }

    fun sendTextPayload(host: String, port: Int, targetId: String, text: String) {
        viewModelScope.launch {
            incrementActiveTransfers()
            val tid = UUID.randomUUID().toString()
            val header = TransferRequestHeader(
                SenderId = settingsRepo.deviceId,
                SenderName = settingsRepo.deviceName,
                TextPayload = text,
            )
            
            val record = TransferHistoryRecord(
                transferId = tid,
                counterpartyId = targetId,
                counterpartyName = "Remote Device",
                direction = "Sent",
                itemName = "Text Message",
                itemPath = "",
                totalFiles = 1,
                totalSize = text.length.toLong(),
                timestamp = System.currentTimeMillis(),
                status = "InProgress",
            )
            historyDao.insertOrUpdate(record)

            val success = transferManager.sendPayload(
                host = host,
                port = port,
                header = header,
                filesToTransfer = emptyList(),
                onProgress = { _, _, _ -> },
                onFileComplete = { },
            ) { }
            
            historyDao.updateStatus(tid, if (success) "Completed" else "Failed")
            decrementActiveTransfers()
        }
    }

    fun sendFilePayload(host: String, port: Int, targetId: String, uris: List<Uri>) {
        currentSendJob = viewModelScope.launch {
            val context = getApplication<Application>()
            val tempFiles = mutableListOf<File>()
            val tid = UUID.randomUUID().toString()
            
            try {
                incrementActiveTransfers()
                Log.d("TransferViewModel", "Starting file payload send to $host for ${uris.size} files")
                // Copy Uris to temp files because TransferManager expects java.io.File
                uris.forEach { uri ->
                    try {
                        val fileName = getFileNameFromUri(uri) ?: "unknown_file_${UUID.randomUUID()}"
                        val tempFile = File(context.cacheDir, fileName)
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            FileOutputStream(tempFile).use { output ->
                                input.copyTo(output)
                            }
                        }
                        if (tempFile.exists()) {
                            tempFiles.add(tempFile)
                        }
                    } catch (e: Exception) {
                        Log.e("TransferViewModel", "Failed to process URI: $uri", e)
                    }
                }

                if (tempFiles.isEmpty()) {
                    Log.w("TransferViewModel", "No files were successfully processed from URIs")
                    return@launch
                }

                val totalSize = tempFiles.sumOf { it.length() }
                val totalFilesCount = tempFiles.size
                var sendingAccumulatedBytes = 0L
                var sendingCurrentFileIndex = 1

                _transferProgress.value = TransferProgressState.Active(
                    transferId = tid,
                    direction = "Sending",
                    currentFileName = tempFiles.first().name,
                    currentFileIndex = 1,
                    totalFiles = totalFilesCount,
                    bytesTransferred = 0L,
                    totalBytes = totalSize,
                    progress = 0f,
                )

                val record = TransferHistoryRecord(
                    transferId = tid,
                    counterpartyId = targetId,
                    counterpartyName = "Remote Device",
                    direction = "Sent",
                    itemName = tempFiles.first().name,
                    itemPath = tempFiles.first().absolutePath,
                    totalFiles = tempFiles.size,
                    totalSize = totalSize,
                    timestamp = System.currentTimeMillis(),
                    status = "InProgress",
                )
                historyDao.insertOrUpdate(record)

                val header = TransferRequestHeader(
                    SenderId = settingsRepo.deviceId,
                    SenderName = settingsRepo.deviceName,
                    Files = tempFiles.map { 
                        com.filecourier.network.models.FileItem(
                            FileName = it.name,
                            RelativePath = it.name,
                            FileSize = it.length(),
                        )
                    },
                )

                Log.d("TransferViewModel", "Triggering sendPayload via TransferManager")
                val success = transferManager.sendPayload(
                    host = host,
                    port = port,
                    header = header,
                    filesToTransfer = tempFiles,
                    onProgress = { fileName, sent, _ ->
                        val overallTransferred = sendingAccumulatedBytes + sent
                        val progress = if (totalSize > 0) (overallTransferred.toFloat() / totalSize).coerceIn(0f, 1f) else 0f

                        _transferProgress.value = TransferProgressState.Active(
                            transferId = tid,
                            direction = "Sending",
                            currentFileName = fileName,
                            currentFileIndex = sendingCurrentFileIndex,
                            totalFiles = totalFilesCount,
                            bytesTransferred = overallTransferred,
                            totalBytes = totalSize,
                            progress = progress,
                        )
                    },
                    onFileComplete = { fileName ->
                        Log.d("TransferViewModel", "Completed: $fileName")
                        val finishedFile = tempFiles.find { it.name == fileName }
                        if (finishedFile != null) {
                            sendingAccumulatedBytes += finishedFile.length()
                            if (sendingCurrentFileIndex < totalFilesCount) {
                                sendingCurrentFileIndex++
                            }
                        }
                    },
                ) { fileName ->
                    Log.e("TransferViewModel", "Failed: $fileName")
                }
                
                historyDao.updateStatus(tid, if (success) "Completed" else "Failed")
                Log.d("TransferViewModel", "Transfer result: $success")
            } catch (e: Exception) {
                Log.e("TransferViewModel", "Unexpected error in sendFilePayload", e)
                historyDao.updateStatus(tid, "Failed")
            } finally {
                _transferProgress.value = TransferProgressState.Idle
                decrementActiveTransfers()
            }
        }
    }

    private fun getFileNameFromUri(uri: Uri): String? {
        val context = getApplication<Application>()
        var name: String? = null
        try {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (index != -1) {
                        name = cursor.getString(index)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("TransferViewModel", "Error querying filename for URI: $uri", e)
        }
        return name ?: uri.path?.substringAfterLast('/')
    }
}
