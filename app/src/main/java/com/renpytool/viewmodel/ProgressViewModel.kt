package com.renpytool.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.renpytool.ProgressData
import com.renpytool.ProgressTracker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

data class ProgressUiState(
    val operationType: String = "جاري التجهيز...",
    val percentage: Int = 0,
    val fileCount: String = "0/0",
    val currentFile: String = "جاري التجهيز...",
    val speed: String = "جاري الحساب...",
    val eta: String = "جاري الحساب...",
    val isIndeterminate: Boolean = true,
    val isCompleted: Boolean = false,
    val isFailed: Boolean = false,
    val errorMessage: String? = null,
    val extractPath: String? = null,
    val rpycCount: Int = 0,
    val totalFiles: Int = 0,
    val elapsedMs: Long = 0,
    val operation: String = "",
    // Output metadata fields
    val originalSizeBytes: Long = 0,
    val compressedSizeBytes: Long = 0,
    val outputPath: String = ""
)

class ProgressViewModel(application: Application) : AndroidViewModel(application) {
    private val _uiState = MutableStateFlow(ProgressUiState())
    val uiState: StateFlow<ProgressUiState> = _uiState.asStateFlow()

    private val tracker = ProgressTracker(application)
    private var pollingJob: Job? = null

    // Batch information
    private var isBatchMode = false
    private var batchTotal = 0
    private var batchFileNames: List<String>? = null
    private var currentBatchIndex = 1

    private companion object {
        const val POLL_INTERVAL_MS = 500L
    }

    fun initialize(
        batchMode: Boolean,
        batchTotal: Int,
        batchFiles: List<String>?,
        extractPath: String?,
        operationType: String? = null
    ) {
        // Clear any old progress data from previous operations
        tracker.clearProgress()

        // Reset UI state to initial values
        _uiState.value = ProgressUiState()

        isBatchMode = batchMode
        this.batchTotal = batchTotal
        batchFileNames = batchFiles
        currentBatchIndex = 1
        startProgressPolling(extractPath)
    }

    private fun startProgressPolling(extractPath: String?) {
        pollingJob = viewModelScope.launch(Dispatchers.IO) {
            // Longer delay to ensure operation has written initial progress data
            // The operation clears the file and writes initial data before starting Python
            delay(500L)

            while (true) {
                // Read progress on IO thread
                val data = tracker.readProgress()

                if (data != null) {
                    // Update UI state (will switch to main thread internally)
                    // Rely on clearProgress() and job cancellation to prevent stale data
                    updateUiState(data, extractPath)

                    if (data.isCompleted() || data.isFailed()) {
                        // Operation complete, stop polling
                        break
                    }
                }

                delay(POLL_INTERVAL_MS)
            }
        }
    }

    private suspend fun updateUiState(data: ProgressData, extractPath: String?) {
        // Use batch index directly from ProgressData (Python now includes it)
        if (isBatchMode && batchTotal > 0 && data.currentBatchIndex > 0) {
            currentBatchIndex = data.currentBatchIndex
        }

        // Determine operation type
        val isCopyingPhase = data.currentFile?.lowercase(Locale.ROOT)?.let {
            it.contains("copy") || it.contains("starting copy")
        } ?: false

        var operationType = when {
            isCopyingPhase -> {
                if (data.operation == "extract") {
                    "جاري نسخ الملفات..."
                } else {
                    "جاري نسخ الأرشيف..."
                }
            }
            data.operation == "extract" -> "جاري فك أرشيف RPA"
            data.operation == "extract_rpa" -> "جاري فك أرشيفات RPA"
            data.operation == "decompile" || data.operation == "decompile_rpyc" -> "جاري تفكيك ملفات RPYC"
            data.operation == "extract_dialogues" -> "جاري استخراج الحوارات"
            data.operation == "translate_ai" -> "جاري الترجمة بالذكاء الاصطناعي"
            data.operation == "apply_translations" -> "جاري تطبيق الترجمات"
            data.operation == "inject_arabic" -> "جاري حقن الخط العربي و RTL"
            data.operation == "extract_apk" -> "جاري استخراج ملفات APK"
            data.operation == "repackage_apk" -> "جاري إعادة حزم ملف APK"
            data.operation == "align_apk" -> "جاري محاذاة ملف APK"
            data.operation == "sign_apk" -> "جاري توقيع ملف APK"
            data.operation == "save_apk" -> "جاري حفظ الملف النهائي"
            data.operation == "localize_apk" -> "جاري تعريب ملف APK"
            data.operation == "localize_game" -> "جاري تعريب اللعبة"
            else -> "جاري المعالجة..."
        }

        // Add batch information using our tracked counter
        if (isBatchMode && batchTotal > 0) {
            val batchInfo = String.format(Locale.US, " (%d/%d)", currentBatchIndex, batchTotal)
            operationType += batchInfo

            if (batchFileNames != null && currentBatchIndex > 0 && currentBatchIndex <= batchFileNames!!.size) {
                operationType += "\n" + batchFileNames!![currentBatchIndex - 1]
            }
        }

        val isCompleted = data.isCompleted()
        val isFailed = data.isFailed()
        val isIndeterminate = !isCompleted && !isFailed && (data.totalFiles <= 0 || data.operation == "sign_apk")

        val percentage = if (isCompleted) 100 else data.getPercentage().coerceIn(0, 100)
        val fileCount = when {
            isIndeterminate -> "—"
            data.operation == "save_apk" -> String.format(Locale.US, "%d/%d MB", data.processedFiles, data.totalFiles)
            else -> String.format(Locale.US, "%d/%d", data.processedFiles, data.totalFiles)
        }
        val currentFile = data.currentFile?.takeIf { it.isNotEmpty() } ?: "جاري التجهيز..."

        val speed = when {
            isIndeterminate -> "—"
            data.filesPerSecond > 0 -> {
                val unit = when (data.operation) {
                    "translate_ai" -> "line/s"
                    "save_apk" -> "MB/s"
                    else -> "file/s"
                }
                String.format(Locale.US, "%.1f %s", data.filesPerSecond, unit)
            }
            else -> "جاري الحساب..."
        }

        val eta = when {
            isIndeterminate -> "—"
            data.etaMs > 0 && data.processedFiles > 0 -> "~" + ProgressData.formatTime(data.etaMs)
            else -> "جاري الحساب..."
        }

        // Handle completion - count RPYC files on IO thread
        val rpycCount = if (isCompleted && "extract".equals(data.operation, ignoreCase = true) && extractPath != null) {
            // Already on Dispatchers.IO, safe to do file I/O
            countRpycFiles(File(extractPath))
        } else {
            0
        }

        // Update UI state on Main thread
        withContext(Dispatchers.Main) {
            _uiState.update {
                ProgressUiState(
                    operationType = operationType,
                    percentage = percentage,
                    fileCount = fileCount,
                    currentFile = currentFile,
                    speed = speed,
                    eta = eta,
                    isIndeterminate = isIndeterminate,
                    isCompleted = isCompleted,
                    isFailed = isFailed,
                    errorMessage = data.errorMessage?.takeIf { it.isNotEmpty() },
                    extractPath = extractPath,
                    rpycCount = rpycCount,
                    totalFiles = data.totalFiles,
                    elapsedMs = data.getElapsedMs(),
                    operation = data.operation,
                    originalSizeBytes = data.originalSizeBytes,
                    compressedSizeBytes = data.compressedSizeBytes,
                    outputPath = data.outputPath ?: ""
                )
            }
        }
    }

    private fun countRpycFiles(directory: File): Int {
        if (!directory.exists() || !directory.isDirectory) {
            return 0
        }

        var count = 0
        directory.listFiles()?.forEach { file ->
            count += when {
                file.isDirectory -> countRpycFiles(file)
                file.name.lowercase().endsWith(".rpyc") -> 1
                else -> 0
            }
        }
        return count
    }

    override fun onCleared() {
        super.onCleared()
        pollingJob?.cancel()
    }
}
