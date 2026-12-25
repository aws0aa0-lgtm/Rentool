package com.renpytool

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * ViewModel for MainActivity
 * Handles all business logic and state management using coroutines and StateFlow
 */
class MainViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        // Static reference to the current active ViewModel instance
        // This allows OperationService to cancel the operation when user clicks cancel
        private var activeInstance: MainViewModel? = null

        /**
         * Cancel the operation in the currently active ViewModel
         * Called from OperationService when user cancels
         */
        fun cancelActiveOperation() {
            activeInstance?.cancelCurrentOperation()
        }
    }

    private val context: Context = application.applicationContext
    private val prefs: SharedPreferences = context.getSharedPreferences("RentoolPrefs", Context.MODE_PRIVATE)

    // Python modules
    private val python: Python = Python.getInstance()
    private val rpaModule: PyObject = python.getModule("rpa_wrapper")
    private val decompileModule: PyObject = python.getModule("decompile_wrapper")
    private val localizerModule: PyObject = python.getModule("localizer_wrapper")

    // State flows for card statuses
    private val _extractStatus = MutableStateFlow("No files extracted yet")
    val extractStatus: StateFlow<String> = _extractStatus.asStateFlow()

    private val _createStatus = MutableStateFlow("No archive created yet")
    val createStatus: StateFlow<String> = _createStatus.asStateFlow()

    private val _decompileStatus = MutableStateFlow("No files decompiled yet")
    val decompileStatus: StateFlow<String> = _decompileStatus.asStateFlow()

    private val _editStatus = MutableStateFlow("No files edited yet")
    val editStatus: StateFlow<String> = _editStatus.asStateFlow()

    private val _localizeStatus = MutableStateFlow("No games localized yet")
    val localizeStatus: StateFlow<String> = _localizeStatus.asStateFlow()

    // Cards enabled state
    private val _cardsEnabled = MutableStateFlow(true)
    val cardsEnabled: StateFlow<Boolean> = _cardsEnabled.asStateFlow()

    // Track current operation job for cancellation
    private var currentOperationJob: Job? = null

    /**
     * Cancel/pause the current operation and signal Python localizer to stop cleanly
     * while keeping the SQLite checkpoint intact.
     */
    fun cancelCurrentOperation() {
        try {
            LocalizationManager(context).getCancelFlagFile().writeText("cancel")
        } catch (_: Exception) {
        }
        currentOperationJob?.cancel()
        currentOperationJob = null

        // Clear progress file to prevent stale data
        val tracker = ProgressTracker(context)
        tracker.clearProgress()

        Log.i("MainViewModel", "Paused/canceled current operation")
    }

    /**
     * Create a new ProgressData with operation ID set
     * This ensures all progress data has a unique ID to prevent stale data issues
     */
    private fun createProgressData(): ProgressData {
        return ProgressData().apply {
            operationId = System.currentTimeMillis()
        }
    }

    // Theme mode state
    enum class ThemeMode {
        SYSTEM, LIGHT, DARK;

        companion object {
            fun fromString(value: String): ThemeMode {
                return values().find { it.name == value } ?: SYSTEM
            }
        }
    }

    private val _themeMode = MutableStateFlow(
        ThemeMode.fromString(prefs.getString("theme_mode", ThemeMode.SYSTEM.name) ?: ThemeMode.SYSTEM.name)
    )
    val themeMode: StateFlow<ThemeMode> = _themeMode.asStateFlow()

    init {
        // Register this as the active instance for operation cancellation
        activeInstance = this

        // Load edit status from SharedPreferences
        updateEditStatus()
    }

    override fun onCleared() {
        super.onCleared()
        // Clear active instance when ViewModel is destroyed
        if (activeInstance == this) {
            activeInstance = null
        }
    }

    /**
     * Update edit status from SharedPreferences
     */
    fun updateEditStatus() {
        val lastFilePath = prefs.getString("last_rpy_edit_file", null)
        _editStatus.value = if (lastFilePath != null) {
            val file = File(lastFilePath)
            if (file.exists()) {
                "Last edited: ${file.name}"
            } else {
                "No files edited yet"
            }
        } else {
            "No files edited yet"
        }
    }

    /**
     * Start foreground service for background operation support
     */
    private fun startOperationService(action: String, sourcePath: String? = null, outputPath: String? = null) {
        try {
            val intent = Intent(context, OperationService::class.java).apply {
                this.action = action
                sourcePath?.let { putExtra(OperationService.EXTRA_SOURCE_PATH, it) }
                outputPath?.let { putExtra(OperationService.EXTRA_OUTPUT_PATH, it) }
            }
            ContextCompat.startForegroundService(context, intent)
            Log.i("MainViewModel", "Started foreground service for $action")
        } catch (e: Exception) {
            Log.e("MainViewModel", "Failed to start foreground service", e)
        }
    }

    /**
     * Perform batch extraction of RPA files
     */
    fun performBatchExtraction(rpaFilePaths: ArrayList<String>, extractDirPath: String) {
        // Cancel any existing operation first
        currentOperationJob?.cancel()

        currentOperationJob = viewModelScope.launch {
            withContext(Dispatchers.IO) {
                val tracker = ProgressTracker(context)
                tracker.clearProgress()

                // Write initial progress BEFORE starting service
                val initialData = createProgressData().apply {
                    operation = "extract"
                    status = "in_progress"
                    startTime = System.currentTimeMillis()
                    lastUpdateTime = System.currentTimeMillis()
                    totalFiles = 0
                    processedFiles = 0
                    currentFile = "Starting batch extraction..."
                    currentBatchIndex = 1
                }
                tracker.writeProgress(initialData)

                // NOW start foreground service
                withContext(Dispatchers.Main) {
                    startOperationService(OperationService.ACTION_START_EXTRACTION, extractDirPath, extractDirPath)
                }

                val totalFiles = rpaFilePaths.size
                var currentIndex = 1
                val batchStartTime = System.currentTimeMillis()

                val customKey = LocalizationSettings.getCustomRpaKey(context).ifEmpty { null }
                for (rpaFilePath in rpaFilePaths) {
                    try {
                        val fileName = File(rpaFilePath).name

                        // Call Python extraction with batch info and optional custom key
                        val result = rpaModule.callAttr(
                            "extract_rpa",
                            rpaFilePath,
                            extractDirPath,
                            tracker.progressFilePath,
                            currentIndex,
                            totalFiles,
                            fileName,
                            customKey
                        )

                        if (result == null) {
                            throw Exception("Python function returned null")
                        }

                        val successObj = result.callAttr("__getitem__", "success")
                        val success = successObj.toJava(Boolean::class.java)

                        if (!success) {
                            val messageObj = result.callAttr("__getitem__", "message")
                            val message = messageObj.toJava(String::class.java)
                            throw Exception(message)
                        }

                        currentIndex++

                    } catch (e: Exception) {
                        e.printStackTrace()

                        // Update progress with error
                        try {
                            val errorData = createProgressData().apply {
                                operation = "extract"
                                status = "failed"
                                errorMessage = "Error on file $currentIndex/$totalFiles: ${e.message}"
                                currentBatchIndex = currentIndex
                                totalBatchCount = totalFiles
                            }
                            tracker.writeProgress(errorData)
                        } catch (ex: Exception) {
                            ex.printStackTrace()
                        }
                        return@withContext
                    }
                }

                // Mark as completed
                try {
                    val completeData = createProgressData().apply {
                        operation = "extract"
                        status = "completed"
                        currentBatchIndex = totalFiles
                        totalBatchCount = totalFiles
                        this.totalFiles = totalFiles
                        processedFiles = totalFiles
                        currentFile = "Complete"
                        startTime = batchStartTime
                        lastUpdateTime = System.currentTimeMillis()
                    }
                    tracker.writeProgress(completeData)

                    _extractStatus.value = "Extracted $totalFiles archives"
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }
    }

    /**
     * Perform single file extraction
     */
    fun performExtraction(rpaFilePath: String, extractDirPath: String) {
        // Cancel any existing operation first
        currentOperationJob?.cancel()

        currentOperationJob = viewModelScope.launch {
            withContext(Dispatchers.IO) {
                val tracker = ProgressTracker(context)
                tracker.clearProgress()

                try {
                    // Initialize progress BEFORE starting service
                    val initialData = createProgressData().apply {
                        operation = "extract"
                        status = "in_progress"
                        startTime = System.currentTimeMillis()
                        lastUpdateTime = System.currentTimeMillis()
                        totalFiles = 0
                        processedFiles = 0
                        currentFile = "Starting extraction..."
                    }
                    tracker.writeProgress(initialData)

                    // NOW start foreground service (it will immediately see the progress)
                    withContext(Dispatchers.Main) {
                        startOperationService(OperationService.ACTION_START_EXTRACTION, rpaFilePath, extractDirPath)
                    }

                    // Call Python extraction with optional custom key override
                    val customKey = LocalizationSettings.getCustomRpaKey(context).ifEmpty { null }
                    val result = rpaModule.callAttr(
                        "extract_rpa",
                        rpaFilePath,
                        extractDirPath,
                        tracker.progressFilePath,
                        0,
                        0,
                        "",
                        customKey
                    )

                    if (result == null) {
                        throw Exception("Python function returned null")
                    }

                    val successObj = result.callAttr("__getitem__", "success")
                    val filesObj = result.callAttr("__getitem__", "files")

                    val success = successObj.toJava(Boolean::class.java)
                    val fileCount = filesObj.asList().size

                    _extractStatus.value = if (success) {
                        "Extracted $fileCount files"
                    } else {
                        "Extraction failed"
                    }

                } catch (e: Exception) {
                    e.printStackTrace()

                    // Update progress with error
                    try {
                        val errorData = createProgressData().apply {
                            operation = "extract"
                            status = "failed"
                            errorMessage = "Error: ${e.message}"
                        }
                        tracker.writeProgress(errorData)
                    } catch (ex: Exception) {
                        ex.printStackTrace()
                    }
                }
            }
        }
    }

    /**
     * Perform batch creation from multiple sources
     */
    fun performBatchCreation(sourcePaths: ArrayList<String>, outputFilePath: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                val tracker = ProgressTracker(context)
                tracker.clearProgress()

                var tempDir: File? = null
                try {
                    val batchStartTime = System.currentTimeMillis()

                    // Create temporary directory
                    tempDir = File(context.cacheDir, "rpa_batch_temp_$batchStartTime")
                    if (!tempDir.mkdir()) {
                        throw Exception("Failed to create temporary directory")
                    }

                    val totalItems = sourcePaths.size

                    // Copy all items to temp directory
                    for (i in sourcePaths.indices) {
                        val sourcePath = sourcePaths[i]
                        val sourceFile = File(sourcePath)
                        val itemName = sourceFile.name

                        // Update progress
                        val copyProgress = createProgressData().apply {
                            operation = "create"
                            currentBatchIndex = i + 1
                            totalBatchCount = totalItems
                            currentBatchFileName = itemName
                            status = "in_progress"
                            startTime = batchStartTime
                            lastUpdateTime = System.currentTimeMillis()
                            totalFiles = 0
                            processedFiles = 0
                            currentFile = "Copying to temp: $itemName"
                        }
                        tracker.writeProgress(copyProgress)

                        // Copy to temp
                        val destFile = File(tempDir, itemName)
                        if (sourceFile.isDirectory) {
                            copyDirectory(sourceFile, destFile)
                        } else {
                            copyFile(sourceFile, destFile)
                        }
                    }

                    // Update progress for RPA creation
                    val createProgress = createProgressData().apply {
                        operation = "create"
                        currentBatchIndex = totalItems
                        totalBatchCount = totalItems
                        currentBatchFileName = "Creating final archive..."
                        status = "in_progress"
                        startTime = batchStartTime
                        lastUpdateTime = System.currentTimeMillis()
                        totalFiles = 0
                        processedFiles = 0
                        currentFile = "Building RPA from $totalItems items"
                    }
                    tracker.writeProgress(createProgress)

                    // Call Python creation
                    val result = rpaModule.callAttr(
                        "create_rpa",
                        tempDir.absolutePath,
                        outputFilePath,
                        3,
                        0xDEADBEEF.toInt(),
                        tracker.progressFilePath
                    )

                    if (result == null) {
                        throw Exception("Python function returned null")
                    }

                    val successObj = result.callAttr("__getitem__", "success")
                    val filesObj = result.callAttr("__getitem__", "files")

                    val success = successObj.toJava(Boolean::class.java)
                    val fileCount = filesObj.asList().size

                    _createStatus.value = if (success) {
                        "Created archive with $fileCount files from $totalItems sources"
                    } else {
                        "Creation failed"
                    }

                } catch (e: Exception) {
                    e.printStackTrace()

                    // Update progress with error
                    try {
                        val errorData = createProgressData().apply {
                            operation = "create"
                            status = "failed"
                            errorMessage = "Error: ${e.message}"
                        }
                        tracker.writeProgress(errorData)
                    } catch (ex: Exception) {
                        ex.printStackTrace()
                    }
                } finally {
                    // Clean up temp directory
                    tempDir?.let { if (it.exists()) deleteRecursive(it) }
                }
            }
        }
    }

    /**
     * Perform single archive creation
     */
    fun performCreation(sourceDirPath: String, outputFilePath: String) {
        // Cancel any existing operation first
        currentOperationJob?.cancel()

        currentOperationJob = viewModelScope.launch {
            withContext(Dispatchers.IO) {
                val tracker = ProgressTracker(context)
                tracker.clearProgress()

                try {
                    // Initialize progress BEFORE starting service
                    val initialData = createProgressData().apply {
                        operation = "create"
                        status = "in_progress"
                        startTime = System.currentTimeMillis()
                        lastUpdateTime = System.currentTimeMillis()
                        totalFiles = 0
                        processedFiles = 0
                        currentFile = "Starting creation..."
                    }
                    tracker.writeProgress(initialData)

                    // NOW start foreground service
                    withContext(Dispatchers.Main) {
                        startOperationService(OperationService.ACTION_START_CREATION, sourceDirPath, outputFilePath)
                    }

                    // Call Python creation
                    val result = rpaModule.callAttr(
                        "create_rpa",
                        sourceDirPath,
                        outputFilePath,
                        3,
                        0xDEADBEEF.toInt(),
                        tracker.progressFilePath
                    )

                    if (result == null) {
                        throw Exception("Python function returned null")
                    }

                    val successObj = result.callAttr("__getitem__", "success")
                    val filesObj = result.callAttr("__getitem__", "files")

                    val success = successObj.toJava(Boolean::class.java)
                    val fileCount = filesObj.asList().size

                    _createStatus.value = if (success) {
                        "Created archive with $fileCount files"
                    } else {
                        "Creation failed"
                    }

                } catch (e: Exception) {
                    e.printStackTrace()

                    // Update progress with error
                    try {
                        val errorData = createProgressData().apply {
                            operation = "create"
                            status = "failed"
                            errorMessage = "Error: ${e.message}"
                        }
                        tracker.writeProgress(errorData)
                    } catch (ex: Exception) {
                        ex.printStackTrace()
                    }
                }
            }
        }
    }

    /**
     * Perform decompilation of RPYC files
     */
    fun performDecompile(sourceDirPath: String, tryHarder: Boolean = false) {
        // Cancel any existing operation first
        currentOperationJob?.cancel()

        currentOperationJob = viewModelScope.launch {
            withContext(Dispatchers.IO) {
                val tracker = ProgressTracker(context)
                tracker.clearProgress()

                try {
                    // Initialize progress BEFORE starting service
                    val initialData = createProgressData().apply {
                        operation = "decompile"
                        status = "in_progress"
                        startTime = System.currentTimeMillis()
                        lastUpdateTime = System.currentTimeMillis()
                        totalFiles = 0
                        processedFiles = 0
                        currentFile = "Starting decompilation..."
                    }
                    tracker.writeProgress(initialData)

                    // NOW start foreground service
                    withContext(Dispatchers.Main) {
                        startOperationService(OperationService.ACTION_START_DECOMPILATION, sourceDirPath)
                    }

                    // Call Python decompilation
                    val result = decompileModule.callAttr(
                        "decompile_directory",
                        sourceDirPath,
                        tracker.progressFilePath,
                        tryHarder
                    )

                    if (result == null) {
                        throw Exception("Python function returned null")
                    }

                    val successObj = result.callAttr("__getitem__", "success")
                    val messageObj = result.callAttr("__getitem__", "message")
                    val statsObj = result.callAttr("__getitem__", "stats")

                    val success = successObj.toJava(Boolean::class.java)
                    val message = messageObj.toJava(String::class.java)

                    // Extract stats
                    val totalObj = statsObj.callAttr("__getitem__", "total")
                    val successCountObj = statsObj.callAttr("__getitem__", "success")
                    val skippedObj = statsObj.callAttr("__getitem__", "skipped")
                    val failedObj = statsObj.callAttr("__getitem__", "failed")

                    val total = totalObj.toJava(Int::class.java)
                    val successCount = successCountObj.toJava(Int::class.java)
                    val skipped = skippedObj.toJava(Int::class.java)
                    val failed = failedObj.toJava(Int::class.java)

                    _decompileStatus.value = if (success) {
                        "Decompiled $total files ($successCount success, $skipped skipped, $failed failed)"
                    } else {
                        "Decompilation failed: $message"
                    }

                } catch (e: Exception) {
                    e.printStackTrace()

                    // Update progress with error
                    try {
                        val errorData = createProgressData().apply {
                            operation = "decompile"
                            status = "failed"
                            errorMessage = "Error: ${e.message}"
                        }
                        tracker.writeProgress(errorData)
                    } catch (ex: Exception) {
                        ex.printStackTrace()
                    }

                    _decompileStatus.value = "Decompilation error: ${e.message}"
                }
            }
        }
    }

    /**
     * Set cards enabled state
     */
    fun setCardsEnabled(enabled: Boolean) {
        _cardsEnabled.value = enabled
    }

    // Helper methods for file operations
    private fun copyFile(source: File, dest: File) {
        FileInputStream(source).use { fis ->
            FileOutputStream(dest).use { fos ->
                val buffer = ByteArray(8192)
                var length: Int
                while (fis.read(buffer).also { length = it } > 0) {
                    fos.write(buffer, 0, length)
                }
            }
        }
    }

    private fun copyDirectory(source: File, dest: File) {
        if (!dest.mkdir()) {
            throw Exception("Failed to create directory: ${dest.absolutePath}")
        }

        source.listFiles()?.forEach { file ->
            val destFile = File(dest, file.name)
            if (file.isDirectory) {
                copyDirectory(file, destFile)
            } else {
                copyFile(file, destFile)
            }
        }
    }

    private fun deleteRecursive(file: File) {
        if (file.isDirectory) {
            file.listFiles()?.forEach { child ->
                deleteRecursive(child)
            }
        }
        file.delete()
    }

    /**
     * Query how many unique lines are already cached in the checkpoint DB for a given APK or folder.
     */
    fun getCheckpointCount(sourcePath: String): Int {
        return try {
            val dbFile = LocalizationManager(context).getCheckpointDbFile(File(sourcePath))
            if (!dbFile.exists()) return 0
            val res = localizerModule.callAttr("get_checkpoint_status", dbFile.absolutePath)
            res?.callAttr("get", "translatedCount", 0)?.toJava(Int::class.java) ?: 0
        } catch (e: Exception) {
            Log.w("MainViewModel", "Checkpoint status lookup failed", e)
            0
        }
    }

    /**
     * Test Gemini API key & model connectivity asynchronously.
     */
    fun testGeminiConnection(
        apiKey: String,
        model: String,
        provider: String = "auto",
        apiBase: String = "",
        onResult: (Boolean, String) -> Unit
    ) {
        viewModelScope.launch {
            val (ok, msg) = withContext(Dispatchers.IO) {
                try {
                    val res = localizerModule.callAttr("test_gemini_connection", apiKey, model, provider, apiBase)
                    val success = res?.callAttr("get", "success", false)?.toJava(Boolean::class.java) ?: false
                    val message = res?.callAttr("get", "message", "")?.toString() ?: "No response"
                    success to message
                } catch (e: Exception) {
                    false to (e.message ?: "Connection failed")
                }
            }
            onResult(ok, msg)
        }
    }

    /**
     * Perform Arabic localization on either a Ren'Py APK (extract -> RPA -> decompile -> translate -> inject -> repack -> align -> sign)
     * or a Ren'Py game folder (with backup & checkpoint resume).
     */
    fun performLocalization(
        sourcePath: String,
        outputPath: String,
        settings: LocalizationSettings,
        signingOption: com.renpytool.keystore.SigningOption? = null
    ) {
        currentOperationJob?.cancel()

        currentOperationJob = viewModelScope.launch {
            withContext(Dispatchers.IO) {
                val tracker = ProgressTracker(context)
                tracker.clearProgress()

                val sourceFile = File(sourcePath)
                val isApk = sourceFile.isFile && sourceFile.name.lowercase().endsWith(".apk")
                val manager = LocalizationManager(context)

                val initialData = createProgressData().apply {
                    operation = if (isApk) "localize_apk" else "localize_game"
                    status = "in_progress"
                    startTime = System.currentTimeMillis()
                    lastUpdateTime = System.currentTimeMillis()
                    totalFiles = 0
                    processedFiles = 0
                    currentFile = if (isApk) "Preparing APK localization..." else "Preparing game localization..."
                }
                tracker.writeProgress(initialData)

                withContext(Dispatchers.Main) {
                    startOperationService(
                        OperationService.ACTION_START_LOCALIZATION,
                        sourcePath,
                        outputPath
                    )
                }

                val result = if (isApk) {
                    manager.localizeApk(
                        apkFile = sourceFile,
                        outputApk = File(outputPath),
                        settings = settings,
                        tracker = tracker,
                        signingOption = signingOption
                    )
                } else {
                    manager.localizeFolder(
                        gameDir = sourceFile,
                        settings = settings,
                        tracker = tracker
                    )
                }

                withContext(Dispatchers.Main) {
                    _localizeStatus.value = when {
                        result.success -> result.message
                        result.paused -> "Paused: ${result.message}"
                        else -> "Localization failed: ${result.message}"
                    }
                }
            }
        }
    }

    /**
     * Set the theme mode and save to preferences
     */
    fun setThemeMode(mode: ThemeMode) {
        _themeMode.value = mode
        prefs.edit().putString("theme_mode", mode.name).apply()
    }
}
