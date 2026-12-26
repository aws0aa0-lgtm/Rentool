package com.renpytool

import android.content.Context
import android.util.Log
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.renpytool.keystore.SigningOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * Orchestrates the complete Ren'Py Arabic localization pipeline for both APKs
 * and standalone game folders:
 *   1. (APK only) Extract game assets
 *   2. Extract .rpa / .arc archives (with optional custom key override)
 *   3. Decompile .rpyc / .rpymc scripts via unrpyc v2
 *   4. Extract dialogue/UI, translate via Gemini AI with SQLite checkpointing
 *   5. Apply translations & inject Arabic font + auto-activation + RTL/shaping
 *   6. (APK only) Repackage, align, and sign APK with user's keystore
 */
class LocalizationManager(private val context: Context) {

    companion object {
        private const val TAG = "LocalizationManager"
        private const val BUNDLED_REGULAR_FONT = "fonts/NotoSansArabic-Regular.ttf"
        private const val BUNDLED_BOLD_FONT = "fonts/NotoSansArabic-Bold.ttf"
    }

    data class LocalizationResult(
        val success: Boolean,
        val paused: Boolean = false,
        val message: String,
        val translatedCount: Int = 0,
        val totalLines: Int = 0,
        val cachedCount: Int = 0,
        val newlyTranslated: Int = 0,
        val filesModified: Int = 0,
        val renpyVersion: String = "unknown",
        val arabicMode: String = "auto",
        val outputPath: String = "",
    )

    private val python: Python by lazy { Python.getInstance() }
    private val rpaModule: PyObject by lazy { python.getModule("rpa_wrapper") }
    private val decompileModule: PyObject by lazy { python.getModule("decompile_wrapper") }
    private val localizerModule: PyObject by lazy { python.getModule("localizer_wrapper") }

    /**
     * Deterministic checkpoint DB path so re-running localization on the same APK
     * or folder automatically resumes from previously translated lines.
     */
    fun getCheckpointDbFile(sourceFile: File): File {
        val dir = File(context.filesDir, "checkpoints").apply { mkdirs() }
        val key = "${sourceFile.absolutePath}_${sourceFile.name}"
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray(Charsets.UTF_8))
            .take(8)
            .joinToString("") { "%02x".format(it) }
        val safeName = sourceFile.nameWithoutExtension.replace(Regex("[^A-Za-z0-9_-]"), "_").take(24)
        return File(dir, "${safeName}_${hash}.db")
    }

    fun getCancelFlagFile(): File {
        return File(context.cacheDir, "localize_cancel.flag")
    }

    /**
     * Copy bundled Arabic fonts from APK assets to internal storage so Python can inject them.
     */
    private fun ensureBundledFonts(): Pair<String?, String?> {
        val fontDir = File(context.filesDir, "arabic_fonts").apply { mkdirs() }
        val regularOut = File(fontDir, "NotoSansArabic-Regular.ttf")
        val boldOut = File(fontDir, "NotoSansArabic-Bold.ttf")

        fun copyAsset(assetPath: String, dest: File): String? {
            return try {
                if (!dest.exists() || dest.length() == 0L) {
                    context.assets.open(assetPath).use { input ->
                        FileOutputStream(dest).use { output ->
                            input.copyTo(output)
                        }
                    }
                }
                dest.absolutePath
            } catch (e: Exception) {
                Log.w(TAG, "Failed to unpack bundled font $assetPath", e)
                null
            }
        }

        return Pair(
            copyAsset(BUNDLED_REGULAR_FONT, regularOut),
            copyAsset(BUNDLED_BOLD_FONT, boldOut),
        )
    }

    private fun writeStepProgress(
        tracker: ProgressTracker,
        operation: String,
        message: String,
        startTime: Long,
        processed: Int = 0,
        total: Int = 0,
    ) {
        val progress = ProgressData().apply {
            this.operation = operation
            status = "in_progress"
            this.startTime = startTime
            lastUpdateTime = System.currentTimeMillis()
            currentFile = message
            totalFiles = total
            processedFiles = processed
        }
        tracker.writeProgress(progress)
    }

    /**
     * Copy the signed APK sequentially from internal cache to the requested destination
     * (using a sibling temp file + rename when possible), falling back to app external files
     * if the target directory is not writable under scoped storage.
     */
    private fun copySignedApkToDestination(
        tempSignedApk: File,
        requestedOutput: File,
        tracker: ProgressTracker,
        startTime: Long,
    ): File {
        fun streamCopy(src: File, dest: File) {
            val totalBytes = maxOf(1L, src.length())
            val totalMb = maxOf(1, (totalBytes / (1024L * 1024L)).toInt())
            val buf = ByteArray(65536)
            var copied = 0L
            var lastReportMs = 0L

            dest.parentFile?.mkdirs()
            val tmpDest = File(dest.parentFile, "${dest.name}.part")
            try {
                FileInputStream(src).use { input ->
                    BufferedOutputStream(FileOutputStream(tmpDest), 65536).use { out ->
                        var read: Int
                        while (input.read(buf).also { read = it } != -1) {
                            out.write(buf, 0, read)
                            copied += read
                            val now = System.currentTimeMillis()
                            if (now - lastReportMs >= 250L) {
                                lastReportMs = now
                                val doneMb = (copied / (1024L * 1024L)).toInt().coerceIn(0, totalMb)
                                writeStepProgress(
                                    tracker = tracker,
                                    operation = "save_apk",
                                    message = "جاري حفظ الملف النهائي: ${dest.name}",
                                    startTime = startTime,
                                    processed = doneMb,
                                    total = totalMb,
                                )
                            }
                        }
                    }
                }
                if (dest.exists()) dest.delete()
                if (!tmpDest.renameTo(dest)) {
                    tmpDest.copyTo(dest, overwrite = true)
                    tmpDest.delete()
                }
            } catch (e: Exception) {
                tmpDest.delete()
                throw e
            }
        }

        return try {
            streamCopy(tempSignedApk, requestedOutput)
            requestedOutput
        } catch (primaryError: Exception) {
            Log.w(TAG, "Primary output path not writable (${requestedOutput.absolutePath}), falling back", primaryError)
            val fallbackDir = context.getExternalFilesDir(null) ?: context.filesDir
            val fallbackFile = File(fallbackDir, requestedOutput.name)
            streamCopy(tempSignedApk, fallbackFile)
            fallbackFile
        }
    }

    private fun isCanceled(cancelFlag: File): Boolean = cancelFlag.exists()

    private fun clearStaleBytecodeCaches(gameDir: File) {
        val cacheDir = File(gameDir, "cache")
        if (!cacheDir.isDirectory) return
        cacheDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.lowercase().endsWith(".rpyb")) {
                Log.d(TAG, "Removing stale Ren'Py cache: ${file.name}")
                file.delete()
            }
        }
    }

    /**
     * Extract all .rpa / .arc archives found inside gameDir.
     * When removeAfterExtract is true (recommended for localization), successfully extracted
     * archives are deleted (in temp APK dir) or backed up (in folder mode) so Ren'Py loads
     * the translated .rpy scripts instead of shadowed archive contents.
     * If a single archive fails (e.g. an obfuscated media-only archive), it is left untouched
     * so game assets remain intact as long as scripts are still available.
     */
    private fun extractArchivesInGameDir(
        gameDir: File,
        settings: LocalizationSettings,
        tracker: ProgressTracker,
        startTime: Long,
        backupDir: File?,
        cancelFlag: File,
    ) {
        val archives = gameDir.walkTopDown()
            .filter { it.isFile }
            .filter { file ->
                val ext = file.extension.lowercase()
                ext == "rpa" || ext == "arc"
            }
            .filter { !it.absolutePath.contains(".rentool_backup") }
            .toList()

        if (archives.isEmpty()) return

        val customKey = settings.customRpaKey.trim().ifEmpty { null }
        var firstError: String? = null
        var extractedAny = false

        for ((idx, archive) in archives.withIndex()) {
            if (isCanceled(cancelFlag)) throw InterruptedException("Paused by user")
            writeStepProgress(
                tracker,
                "extract_rpa",
                "Extracting ${archive.name} (${idx + 1}/${archives.size})...",
                startTime,
                processed = idx,
                total = archives.size,
            )

            val extractTarget = archive.parentFile ?: gameDir
            val result = rpaModule.callAttr(
                "extract_rpa",
                archive.absolutePath,
                extractTarget.absolutePath,
                tracker.progressFilePath,
                idx + 1,
                archives.size,
                archive.name,
                customKey,
            )

            val success = result?.callAttr("__getitem__", "success")?.toJava(Boolean::class.java) ?: false
            if (!success) {
                val msg = result?.callAttr("__getitem__", "message")?.toString() ?: "Unknown RPA error"
                Log.w(TAG, "Skipping archive ${archive.name}: $msg")
                if (firstError == null) firstError = "${archive.name}: $msg"
                continue
            }

            extractedAny = true
            if (settings.removeExtractedRpa) {
                if (backupDir != null) {
                    val rel = archive.relativeTo(gameDir)
                    val target = File(File(backupDir, "rpa"), rel.path)
                    target.parentFile?.mkdirs()
                    if (!target.exists()) {
                        archive.copyTo(target, overwrite = false)
                    }
                }
                archive.delete()
            }
        }

        // Only fail hard if no archive extracted and no loose scripts exist at all
        if (!extractedAny && firstError != null) {
            val hasScripts = gameDir.walkTopDown().any {
                it.isFile && !it.absolutePath.contains(".rentool_backup") &&
                    it.extension.lowercase() in listOf("rpy", "rpyc", "rpym", "rpymc")
            }
            if (!hasScripts) {
                throw Exception("Failed to extract RPA archives ($firstError). Try setting a custom hex key.")
            }
        }
    }

    /**
     * Localize a Ren'Py APK end-to-end: extract -> RPA -> decompile -> translate -> inject -> repack -> align -> sign.
     */
    suspend fun localizeApk(
        apkFile: File,
        outputApk: File,
        settings: LocalizationSettings,
        tracker: ProgressTracker,
        signingOption: SigningOption?,
    ): LocalizationResult = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        val cancelFlag = getCancelFlagFile().apply { delete() }
        val checkpointDb = getCheckpointDbFile(apkFile)

        val runId = System.currentTimeMillis()
        val tempExtractDir = File(context.cacheDir, "loc_apk_extract_$runId")
        val tempUnsignedApk = File(context.cacheDir, "loc_unsigned_$runId.apk")
        val tempAlignedApk = File(context.cacheDir, "loc_aligned_$runId.apk")
        val tempSignedApk = File(context.cacheDir, "loc_signed_$runId.apk")

        try {
            val apkManager = ApkManager(context)
            if (!apkManager.detectRenpyApk(apkFile)) {
                throw Exception("Not a recognized Ren'Py APK (missing assets/x-game or assets/game)")
            }

            // Pre-flight storage validation
            val requiredBytes = apkManager.getRequiredWorkspaceBytes(apkFile)
            val usableBytes = context.cacheDir.usableSpace
            if (usableBytes in 1 until requiredBytes) {
                val reqMb = requiredBytes / (1024 * 1024)
                val freeMb = usableBytes / (1024 * 1024)
                throw Exception("Insufficient free storage (need ~${reqMb} MB, available ${freeMb} MB)")
            }

            val detectedApkVersion = apkManager.readRenpyVersionFromApk(apkFile)
            Log.i(TAG, "Detected Ren'Py version from APK: ${detectedApkVersion ?: "unknown"}")

            // 1. Extract ONLY game assets (assets/x-game or assets/game)
            writeStepProgress(tracker, "extract_apk", "جاري استخراج ملفات اللعبة...", startTime)
            val layout = apkManager.extractApkAssets(apkFile, tempExtractDir)
            if (layout.extractedFiles.isEmpty()) {
                throw Exception("No Ren'Py game assets found inside APK")
            }
            if (isCanceled(cancelFlag)) throw InterruptedException("Paused by user")

            // 2. Extract RPA/ARC archives inside extracted game dir
            extractArchivesInGameDir(
                gameDir = layout.gameDir,
                settings = settings,
                tracker = tracker,
                startTime = startTime,
                backupDir = null, // Original APK is already untouched
                cancelFlag = cancelFlag,
            )
            if (isCanceled(cancelFlag)) throw InterruptedException("Paused by user")

            // 3. Decompile .rpyc / .rpymc files
            writeStepProgress(tracker, "decompile_rpyc", "جاري تفكيك ملفات السكربت (.rpyc)...", startTime)
            val hasRpyc = layout.gameDir.walkTopDown().any {
                it.isFile && (it.extension.equals("rpyc", true) || it.extension.equals("rpymc", true))
            }
            if (hasRpyc) {
                decompileModule.callAttr(
                    "decompile_directory",
                    layout.gameDir.absolutePath,
                    tracker.progressFilePath,
                    settings.decompileTryHarder,
                )
            }
            if (isCanceled(cancelFlag)) throw InterruptedException("Paused by user")

            // 4. Extract dialogues, translate with checkpointing, apply, and inject Arabic support
            val (bundledRegular, bundledBold) = ensureBundledFonts()
            val pyResult = localizerModule.callAttr(
                "localize_game",
                layout.gameDir.absolutePath,
                settings.geminiApiKey,
                checkpointDb.absolutePath,
                tracker.progressFilePath,
                cancelFlag.absolutePath,
                settings.geminiModel,
                settings.batchSize,
                settings.requestDelayMs,
                settings.maxRetries,
                settings.outputMode.pyValue,
                settings.arabicMode.pyValue,
                settings.glossary,
                settings.translateUi,
                settings.translateCharacterNames,
                settings.injectFont,
                settings.autoActivateArabic,
                bundledRegular,
                bundledBold,
                settings.customFontPath.ifEmpty { null },
                false, // No backup inside temp APK extraction dir
                settings.removeStaleRpyc,
                settings.skipTranslation,
                detectedApkVersion,
                settings.apiProvider.pyValue,
                settings.customApiBaseUrl,
            )

            val parsed = parsePythonResult(pyResult, outputApk.absolutePath)
            if (!parsed.success) {
                return@withContext parsed
            }

            // Clear stale Ren'Py bytecode caches so translated .rpy files recompile on launch
            if (settings.removeStaleRpyc && settings.outputMode == LocalizationSettings.OutputMode.IN_PLACE) {
                clearStaleBytecodeCaches(layout.gameDir)
            }

            if (isCanceled(cancelFlag)) throw InterruptedException("Paused by user")

            // 5. Repackage APK with translated scripts, fonts, and Arabic support
            writeStepProgress(tracker, "repackage_apk", "جاري إعادة حزم ملف APK...", startTime)
            apkManager.repackageApk(
                originalApk = apkFile,
                modifiedAssetsDir = tempExtractDir,
                outputApk = tempUnsignedApk,
                usesXPrefix = layout.usesXPrefix,
                onProgress = { done, total ->
                    writeStepProgress(
                        tracker = tracker,
                        operation = "repackage_apk",
                        message = "إعادة حزم الملفات داخل APK",
                        startTime = startTime,
                        processed = done,
                        total = total,
                    )
                },
                isCanceled = { isCanceled(cancelFlag) },
            )
            // Free extracted game assets immediately after repacking
            tempExtractDir.deleteRecursively()
            if (isCanceled(cancelFlag)) throw InterruptedException("Paused by user")

            // 6. Properly align APK (4-byte resources.arsc / 16KB .so)
            writeStepProgress(tracker, "align_apk", "جاري محاذاة APK (16KB)...", startTime)
            apkManager.alignApk(
                inputApk = tempUnsignedApk,
                outputApk = tempAlignedApk,
                onProgress = { done, total ->
                    writeStepProgress(
                        tracker = tracker,
                        operation = "align_apk",
                        message = "محاذاة ملفات APK (4B / 16KB)",
                        startTime = startTime,
                        processed = done,
                        total = total,
                    )
                },
                isCanceled = { isCanceled(cancelFlag) },
            )
            tempUnsignedApk.delete()
            if (isCanceled(cancelFlag)) throw InterruptedException("Paused by user")

            // 7. Sign APK inside fast internal cacheDir with a live elapsed heartbeat
            val signStartTime = System.currentTimeMillis()
            val apkSizeMb = maxOf(1L, tempAlignedApk.length() / (1024L * 1024L))
            writeStepProgress(
                tracker = tracker,
                operation = "sign_apk",
                message = "جاري توقيع APK ($apkSizeMb MB) — قد يستغرق دقيقة للألعاب الكبيرة",
                startTime = signStartTime,
                processed = 0,
                total = 0,
            )
            val heartbeatJob = launch(Dispatchers.IO) {
                while (isActive) {
                    delay(1000L)
                    if (!isActive) break
                    writeStepProgress(
                        tracker = tracker,
                        operation = "sign_apk",
                        message = "جاري توقيع APK ($apkSizeMb MB) — قد يستغرق دقيقة للألعاب الكبيرة",
                        startTime = signStartTime,
                        processed = 0,
                        total = 0,
                    )
                }
            }
            try {
                apkManager.signApk(tempAlignedApk, tempSignedApk, signingOption)
            } finally {
                heartbeatJob.cancelAndJoin()
            }
            tempAlignedApk.delete()

            // 8. Save sequentially to destination (with fallback if primary path is read-only)
            val finalOutputApk = copySignedApkToDestination(tempSignedApk, outputApk, tracker, startTime)
            val savedElsewhere = finalOutputApk.absolutePath != outputApk.absolutePath

            val finalProgress = ProgressData().apply {
                operation = "localize_apk"
                status = "completed"
                this.startTime = startTime
                lastUpdateTime = System.currentTimeMillis()
                totalFiles = maxOf(1, parsed.totalLines)
                processedFiles = totalFiles
                currentFile = "اكتمل: ${finalOutputApk.name}"
                originalSizeBytes = apkFile.length()
                compressedSizeBytes = finalOutputApk.length()
                outputPath = finalOutputApk.absolutePath
            }
            tracker.writeProgress(finalProgress)

            val suffix = if (savedElsewhere) {
                " → ${finalOutputApk.name} (تم الحفظ في مجلد التطبيق لعدم توفر صلاحية الكتابة للمجلد الأصلي)"
            } else {
                " → ${finalOutputApk.name}"
            }
            parsed.copy(
                message = "${parsed.message}$suffix",
                outputPath = finalOutputApk.absolutePath,
            )
        } catch (e: InterruptedException) {
            val pausedMsg = e.message ?: "Paused by user (checkpoint saved)"
            writeFailedProgress(tracker, "localize_apk", pausedMsg, startTime)
            LocalizationResult(success = false, paused = true, message = pausedMsg)
        } catch (e: Exception) {
            Log.e(TAG, "APK localization failed", e)
            val errMsg = e.message ?: "Unknown error"
            writeFailedProgress(tracker, "localize_apk", errMsg, startTime)
            LocalizationResult(success = false, message = errMsg)
        } finally {
            cancelFlag.delete()
            tempExtractDir.deleteRecursively()
            tempUnsignedApk.delete()
            tempAlignedApk.delete()
            tempSignedApk.delete()
        }
    }

    /**
     * Localize a Ren'Py game folder in place (with optional backup into .rentool_backup/).
     */
    suspend fun localizeFolder(
        gameDir: File,
        settings: LocalizationSettings,
        tracker: ProgressTracker,
    ): LocalizationResult = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        val cancelFlag = getCancelFlagFile().apply { delete() }
        val checkpointDb = getCheckpointDbFile(gameDir)
        val backupDir = if (settings.backupOriginals) File(gameDir, ".rentool_backup") else null

        try {
            if (!gameDir.exists() || !gameDir.isDirectory) {
                throw Exception("Selected folder does not exist: ${gameDir.absolutePath}")
            }

            // 1. Extract RPA/ARC archives if present
            extractArchivesInGameDir(
                gameDir = gameDir,
                settings = settings,
                tracker = tracker,
                startTime = startTime,
                backupDir = backupDir,
                cancelFlag = cancelFlag,
            )
            if (isCanceled(cancelFlag)) throw InterruptedException("Paused by user")

            // 2. Decompile .rpyc / .rpymc files
            writeStepProgress(tracker, "decompile_rpyc", "Decompiling .rpyc scripts...", startTime)
            val hasRpyc = gameDir.walkTopDown().any {
                it.isFile &&
                    !it.absolutePath.contains(".rentool_backup") &&
                    (it.extension.equals("rpyc", true) || it.extension.equals("rpymc", true))
            }
            if (hasRpyc) {
                decompileModule.callAttr(
                    "decompile_directory",
                    gameDir.absolutePath,
                    tracker.progressFilePath,
                    settings.decompileTryHarder,
                )
            }
            if (isCanceled(cancelFlag)) throw InterruptedException("Paused by user")

            // 3. Extract dialogues, translate with checkpointing, apply, and inject Arabic support
            val (bundledRegular, bundledBold) = ensureBundledFonts()
            val pyResult = localizerModule.callAttr(
                "localize_game",
                gameDir.absolutePath,
                settings.geminiApiKey,
                checkpointDb.absolutePath,
                tracker.progressFilePath,
                cancelFlag.absolutePath,
                settings.geminiModel,
                settings.batchSize,
                settings.requestDelayMs,
                settings.maxRetries,
                settings.outputMode.pyValue,
                settings.arabicMode.pyValue,
                settings.glossary,
                settings.translateUi,
                settings.translateCharacterNames,
                settings.injectFont,
                settings.autoActivateArabic,
                bundledRegular,
                bundledBold,
                settings.customFontPath.ifEmpty { null },
                settings.backupOriginals,
                settings.removeStaleRpyc,
                settings.skipTranslation,
                null,
                settings.apiProvider.pyValue,
                settings.customApiBaseUrl,
            )

            parsePythonResult(pyResult, gameDir.absolutePath)
        } catch (e: InterruptedException) {
            val pausedMsg = e.message ?: "Paused by user (checkpoint saved)"
            writeFailedProgress(tracker, "localize_game", pausedMsg, startTime)
            LocalizationResult(success = false, paused = true, message = pausedMsg)
        } catch (e: Exception) {
            Log.e(TAG, "Folder localization failed", e)
            val errMsg = e.message ?: "Unknown error"
            writeFailedProgress(tracker, "localize_game", errMsg, startTime)
            LocalizationResult(success = false, message = errMsg)
        } finally {
            cancelFlag.delete()
        }
    }

    private fun parsePythonResult(pyResult: PyObject?, outputPath: String): LocalizationResult {
        if (pyResult == null) {
            return LocalizationResult(success = false, message = "Python localizer returned null")
        }
        fun bool(key: String): Boolean =
            pyResult.callAttr("get", key, false)?.toJava(Boolean::class.java) ?: false
        fun int(key: String): Int =
            pyResult.callAttr("get", key, 0)?.toJava(Int::class.java) ?: 0
        fun str(key: String, default: String = ""): String =
            pyResult.callAttr("get", key, default)?.toString() ?: default

        return LocalizationResult(
            success = bool("success"),
            paused = bool("paused"),
            message = str("message", "Unknown result"),
            translatedCount = int("translatedCount"),
            totalLines = int("totalLines"),
            cachedCount = int("cachedCount"),
            newlyTranslated = int("newlyTranslated"),
            filesModified = int("filesModified"),
            renpyVersion = str("renpyVersion", "unknown"),
            arabicMode = str("arabicMode", "auto"),
            outputPath = outputPath,
        )
    }

    private fun writeFailedProgress(
        tracker: ProgressTracker,
        operation: String,
        message: String,
        startTime: Long,
    ) {
        val errorProgress = ProgressData().apply {
            this.operation = operation
            status = "failed"
            this.startTime = startTime
            lastUpdateTime = System.currentTimeMillis()
            errorMessage = message
        }
        tracker.writeProgress(errorProgress)
    }
}
