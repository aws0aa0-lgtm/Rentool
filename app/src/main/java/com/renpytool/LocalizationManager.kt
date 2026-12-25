package com.renpytool

import android.content.Context
import android.util.Log
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.renpytool.keystore.SigningOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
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
        processed: Int = 1,
        total: Int = 2,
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

        val tempExtractDir = File(context.cacheDir, "loc_apk_extract_${System.currentTimeMillis()}")
        val tempUnsignedApk = File(context.cacheDir, "loc_unsigned_${outputApk.name}")
        val tempAlignedApk = File(context.cacheDir, "loc_aligned_${outputApk.name}")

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
            writeStepProgress(tracker, "extract_apk", "Extracting APK game assets...", startTime)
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
            writeStepProgress(tracker, "decompile_rpyc", "Decompiling .rpyc scripts...", startTime)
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
            writeStepProgress(tracker, "repackage_apk", "Repackaging localized APK...", startTime)
            apkManager.repackageApk(
                originalApk = apkFile,
                modifiedAssetsDir = tempExtractDir,
                outputApk = tempUnsignedApk,
                usesXPrefix = layout.usesXPrefix,
            )

            // 6. Properly align APK (4-byte resources.arsc / 16KB .so)
            writeStepProgress(tracker, "align_apk", "Aligning APK (16KB)...", startTime)
            apkManager.alignApk(tempUnsignedApk, tempAlignedApk)

            // 7. Sign APK with chosen keystore or random key
            writeStepProgress(tracker, "sign_apk", "Signing localized APK...", startTime)
            apkManager.signApk(tempAlignedApk, outputApk, signingOption)

            val finalProgress = ProgressData().apply {
                operation = "localize_apk"
                status = "completed"
                this.startTime = startTime
                lastUpdateTime = System.currentTimeMillis()
                totalFiles = maxOf(1, parsed.totalLines)
                processedFiles = totalFiles
                currentFile = "Complete: ${outputApk.name}"
                originalSizeBytes = apkFile.length()
                compressedSizeBytes = outputApk.length()
                outputPath = outputApk.absolutePath
            }
            tracker.writeProgress(finalProgress)

            parsed.copy(
                message = "${parsed.message} → ${outputApk.name}",
                outputPath = outputApk.absolutePath,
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
