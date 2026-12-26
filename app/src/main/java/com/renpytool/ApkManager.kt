package com.renpytool

import android.content.Context
import android.util.Log
import com.android.apksig.ApkSigner
import com.android.apksig.ApkVerifier
import com.renpytool.keystore.KeystoreManager
import com.renpytool.keystore.SigningOption
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.Time
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.OutputStream
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Handles Ren'Py APK inspection, asset extraction, repacking, proper byte-offset
 * zip alignment (4-byte for resources.arsc / stored files, 16KB for native libs
 * on Android 15+), and v1/v2/v3 signing via existing KeystoreManager.
 */
class ApkManager(private val context: Context) {

    companion object {
        private const val TAG = "ApkManager"
        private const val RENPY_ASSET_PREFIX = "x-"
        private const val ASSETS_PATH = "assets/"
    }

    data class ExtractedApkLayout(
        val extractedFiles: List<File>,
        val usesXPrefix: Boolean,
        val gameDir: File,
    )

    /**
     * Output stream wrapper that tracks exact cumulative bytes written so zipalign
     * padding can align STORED entry payloads accurately relative to file start.
     */
    private class CountingOutputStream(out: OutputStream) : FilterOutputStream(out) {
        var bytesWritten: Long = 0L
            private set

        override fun write(b: Int) {
            out.write(b)
            bytesWritten++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            bytesWritten += len
        }
    }

    /**
     * Check whether the APK has enough free space in workDir to extract, repack, and align.
     */
    fun getRequiredWorkspaceBytes(apkFile: File): Long = (apkFile.length() * 2.5).toLong() + (64L * 1024L * 1024L)

    /**
     * Detect if an APK is a Ren'Py game by checking for assets/x-game/ or assets/game/.
     */
    fun detectRenpyApk(apkFile: File): Boolean {
        return try {
            ZipFile(apkFile).use { zip ->
                zip.entries().asSequence().any { entry ->
                    !entry.isDirectory && isGameAssetEntry(entry.name)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error detecting Ren'Py APK", e)
            false
        }
    }

    /**
     * Check whether the APK uses Ren'Py's `x-` asset path prefixing scheme for game assets.
     */
    fun usesRenpyXPrefix(apkFile: File): Boolean {
        return try {
            ZipFile(apkFile).use { zip ->
                zip.entries().asSequence().any { entry ->
                    !entry.isDirectory && isXPrefixedGameEntry(entry.name)
                }
            }
        } catch (e: Exception) {
            false
        }
    }

    private fun isXPrefixedGameEntry(entryName: String): Boolean {
        val parts = entryName.split("/")
        return parts.size >= 3 &&
            parts[0].equals("assets", ignoreCase = true) &&
            parts[1].equals("${RENPY_ASSET_PREFIX}game", ignoreCase = true)
    }

    private fun isPlainGameEntry(entryName: String): Boolean {
        val parts = entryName.split("/")
        return parts.size >= 3 &&
            parts[0].equals("assets", ignoreCase = true) &&
            parts[1].equals("game", ignoreCase = true)
    }

    private fun isGameAssetEntry(entryName: String): Boolean =
        isXPrefixedGameEntry(entryName) || isPlainGameEntry(entryName)

    /**
     * Inspect the APK in-memory to detect the Ren'Py engine version (e.g. "8.2.1" or "7.4.11")
     * from game/script_version.txt or renpy/__init__.py without extracting engine files.
     */
    fun readRenpyVersionFromApk(apkFile: File): String? {
        val regex = Regex("""\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)""")
        return try {
            ZipFile(apkFile).use { zip ->
                val candidates = zip.entries().asSequence()
                    .filter { !it.isDirectory }
                    .filter { entry ->
                        val lower = entry.name.lowercase()
                        lower == "assets/x-game/x-script_version.txt" ||
                            lower == "assets/game/script_version.txt" ||
                            lower == "assets/x-renpy/x-__init__.py" ||
                            lower == "assets/renpy/__init__.py"
                    }
                    .sortedBy { if (it.name.lowercase().contains("script_version")) 0 else 1 }
                    .toList()

                for (entry in candidates) {
                    val text = zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use {
                        val buf = CharArray(4096)
                        val n = it.read(buf)
                        if (n > 0) String(buf, 0, n) else ""
                    }
                    val match = regex.find(text)
                    if (match != null) {
                        return@use "${match.groupValues[1]}.${match.groupValues[2]}.${match.groupValues[3]}"
                    }
                }
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to read Ren'Py version from APK", e)
            null
        }
    }

    /**
     * Extract ONLY Ren'Py game assets (`assets/x-game/` or `assets/game/`), normalizing
     * `x-` prefixes so Python tools (rpatool, unrpyc, localizer) operate on standard paths.
     * Engine folders like `assets/x-renpy/` and `assets/private.mp3` stay untouched in the APK.
     */
    fun extractApkAssets(apkFile: File, outputDir: File): ExtractedApkLayout {
        val extractedFiles = mutableListOf<File>()
        val hasXPrefix = usesRenpyXPrefix(apkFile)

        ZipFile(apkFile).use { zip ->
            zip.entries().asSequence()
                .filter { !it.isDirectory }
                .filter { entry ->
                    if (hasXPrefix) isXPrefixedGameEntry(entry.name)
                    else isPlainGameEntry(entry.name)
                }
                .forEach { entry ->
                    val normalizedPath = if (hasXPrefix) {
                        normalizeRenpyPath(entry.name)
                    } else {
                        entry.name.removePrefix(ASSETS_PATH)
                    }
                    val outputFile = File(outputDir, normalizedPath)

                    // Guard against ZipSlip
                    val canonicalBase = outputDir.canonicalPath + File.separator
                    if (!outputFile.canonicalPath.startsWith(canonicalBase)) {
                        Log.w(TAG, "Skipping unsafe zip entry: ${entry.name}")
                        return@forEach
                    }

                    outputFile.parentFile?.mkdirs()
                    zip.getInputStream(entry).use { input ->
                        FileOutputStream(outputFile).use { output ->
                            input.copyTo(output)
                        }
                    }
                    extractedFiles.add(outputFile)
                }
        }

        // Locate the Ren'Py game/ directory inside extracted assets
        val gameDirCandidate = File(outputDir, "game")
        val gameDir = if (gameDirCandidate.exists() && gameDirCandidate.isDirectory) {
            gameDirCandidate
        } else {
            outputDir
        }

        Log.i(TAG, "Extracted ${extractedFiles.size} game assets (usesXPrefix=$hasXPrefix, gameDir=${gameDir.absolutePath})")
        return ExtractedApkLayout(extractedFiles, hasXPrefix, gameDir)
    }

    /**
     * Repackage APK with modified/localized game assets while keeping ALL engine files,
     * native libs, manifest, resources, and non-game assets untouched byte-for-byte.
     * Old META-INF signature entries are stripped so the APK can be cleanly re-signed.
     */
    fun repackageApk(
        originalApk: File,
        modifiedAssetsDir: File,
        outputApk: File,
        usesXPrefix: Boolean,
        onProgress: ((done: Int, total: Int) -> Unit)? = null,
        isCanceled: (() -> Boolean)? = null,
    ) {
        val copyBuf = ByteArray(65536)
        val newFiles = modifiedAssetsDir.walkTopDown()
            .filter { it.isFile }
            .filter { file ->
                val rel = file.relativeTo(modifiedAssetsDir).path.replace(File.separatorChar, '/')
                !rel.contains(".rentool_backup/") &&
                    !rel.endsWith(".rentool_translation_checkpoint.db") &&
                    !rel.endsWith(".rentool_translation_checkpoint.db-wal") &&
                    !rel.endsWith(".rentool_translation_checkpoint.db-shm")
            }
            .toList()

        ZipFile(originalApk).use { zip ->
            val keepEntries = zip.entries().asSequence()
                .filter { entry ->
                    val isReplacedGameAsset = if (usesXPrefix) {
                        isXPrefixedGameEntry(entry.name)
                    } else {
                        isPlainGameEntry(entry.name)
                    }
                    val isOldSignature = isSignatureEntry(entry.name)
                    !entry.isDirectory && !isReplacedGameAsset && !isOldSignature
                }
                .toList()

            val totalEntries = keepEntries.size + newFiles.size
            val seenEntries = HashSet<String>(totalEntries)
            var done = 0
            var lastReportMs = 0L

            fun reportProgress(force: Boolean = false) {
                if (onProgress == null) return
                val now = System.currentTimeMillis()
                if (force || now - lastReportMs >= 250L) {
                    lastReportMs = now
                    onProgress(done, totalEntries)
                }
            }

            reportProgress(force = true)
            ZipOutputStream(BufferedOutputStream(FileOutputStream(outputApk), 65536)).use { out ->
                for (entry in keepEntries) {
                    if (isCanceled?.invoke() == true) throw InterruptedException("Paused by user")
                    if (!seenEntries.add(entry.name)) {
                        Log.w(TAG, "Skipping duplicate APK entry: ${entry.name}")
                        done++
                        continue
                    }
                    copyZipEntry(zip, entry, out, copyBuf)
                    done++
                    reportProgress()
                }

                // Add all localized game assets
                for (file in newFiles) {
                    if (isCanceled?.invoke() == true) throw InterruptedException("Paused by user")
                    val relPath = file.relativeTo(modifiedAssetsDir).path.replace(File.separatorChar, '/')
                    val apkEntryPath = if (usesXPrefix) {
                        restoreRenpyPrefix(relPath)
                    } else {
                        ASSETS_PATH + relPath
                    }
                    if (!seenEntries.add(apkEntryPath)) {
                        Log.w(TAG, "Skipping duplicate asset entry: $apkEntryPath")
                        done++
                        continue
                    }
                    addZipEntry(out, apkEntryPath, file, copyBuf)
                    done++
                    reportProgress()
                }
            }
            reportProgress(force = true)
        }
    }

    /**
     * Align APK entries properly using exact cumulative stream offsets.
     * - resources.arsc and other STORED entries: 4-byte aligned
     * - uncompressed native .so libraries: 16KB aligned (Android 15+ page size)
     */
    fun alignApk(
        inputApk: File,
        outputApk: File,
        onProgress: ((done: Int, total: Int) -> Unit)? = null,
        isCanceled: (() -> Boolean)? = null,
    ) {
        try {
            val copyBuf = ByteArray(65536)
            BufferedOutputStream(FileOutputStream(outputApk), 65536).use { bos ->
                val counting = CountingOutputStream(bos)
                ZipOutputStream(counting).use { outZip ->
                    ZipFile(inputApk).use { zipFile ->
                        val entries = zipFile.entries().asSequence().filter { !it.isDirectory }.toList()
                        val totalEntries = entries.size
                        var done = 0
                        var lastReportMs = 0L

                        onProgress?.invoke(0, totalEntries)
                        for (entry in entries) {
                            if (isCanceled?.invoke() == true) throw InterruptedException("Paused by user")

                            val nameBytes = entry.name.toByteArray(Charsets.UTF_8)
                            val forceStored = entry.name == "resources.arsc" && entry.method != ZipEntry.STORED
                            val targetMethod = if (forceStored) ZipEntry.STORED else entry.method
                            var arscBytes: ByteArray? = null
                            var arscCrc = 0L

                            if (forceStored) {
                                val data = zipFile.getInputStream(entry).use { it.readBytes() }
                                val crcCalc = CRC32().apply { update(data) }
                                arscBytes = data
                                arscCrc = crcCalc.value
                            }

                            val newEntry = ZipEntry(entry.name).apply {
                                time = entry.time
                                comment = entry.comment
                                method = targetMethod

                                if (targetMethod == ZipEntry.STORED) {
                                    val entrySize = if (forceStored) arscBytes!!.size.toLong() else entry.size
                                    size = entrySize
                                    compressedSize = entrySize
                                    crc = if (forceStored) arscCrc else entry.crc

                                    val alignment = if (entry.name.endsWith(".so")) 16384L else 4L
                                    // Local file header size = 30 bytes + filename bytes + extra bytes
                                    val dataStartWithoutExtra = counting.bytesWritten + 30L + nameBytes.size
                                    val remainder = dataStartWithoutExtra % alignment
                                    val padding = if (remainder == 0L) 0 else (alignment - remainder).toInt()
                                    if (padding > 0) {
                                        extra = ByteArray(padding)
                                    }
                                } else {
                                    extra = entry.extra
                                }
                            }

                            outZip.putNextEntry(newEntry)
                            if (forceStored && arscBytes != null) {
                                outZip.write(arscBytes)
                            } else {
                                zipFile.getInputStream(entry).use { input ->
                                    var read: Int
                                    while (input.read(copyBuf).also { read = it } != -1) {
                                        outZip.write(copyBuf, 0, read)
                                    }
                                }
                            }
                            outZip.closeEntry()
                            done++
                            val now = System.currentTimeMillis()
                            if (onProgress != null && (done == totalEntries || now - lastReportMs >= 250L)) {
                                lastReportMs = now
                                onProgress(done, totalEntries)
                            }
                        }
                    }
                }
            }
            Log.i(TAG, "APK aligned successfully")
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "APK alignment failed", e)
            throw Exception("Failed to align APK: ${e.message}", e)
        }
    }

    /**
     * Execute a block with default Locale forced to US (synchronized) so BouncyCastle
     * ASN.1 date formatting/parsing never emits Arabic-Indic digits on Arabic devices.
     */
    private fun <T> withUsLocale(block: () -> T): T {
        synchronized(ApkManager::class.java) {
            val previous = Locale.getDefault()
            return try {
                Locale.setDefault(Locale.US)
                block()
            } finally {
                Locale.setDefault(previous)
            }
        }
    }

    /**
     * Sign APK using v1, v2, and v3 signature schemes with either a persistent keystore
     * or a temporary random RSA key.
     */
    fun signApk(unsignedApk: File, signedApk: File, signingOption: SigningOption?) {
        try {
            withUsLocale {
                val (privateKey, certificate) = when (signingOption) {
                    is SigningOption.CreateNew -> {
                        val keystoreManager = KeystoreManager(context)
                        val result = keystoreManager.createKeystore(signingOption.keystoreName, signingOption.password)
                        if (result.isFailure) {
                            throw Exception("Failed to create keystore: ${result.exceptionOrNull()?.message}")
                        }
                        val loadResult = keystoreManager.loadKeystore(result.getOrThrow())
                        if (loadResult.isFailure) {
                            throw Exception("Failed to load created keystore: ${loadResult.exceptionOrNull()?.message}")
                        }
                        loadResult.getOrThrow()
                    }

                    is SigningOption.UseExisting -> {
                        val keystoreManager = KeystoreManager(context)
                        val loadResult = keystoreManager.loadKeystore(signingOption.keystoreInfo)
                        if (loadResult.isFailure) {
                            throw Exception("Failed to load keystore: ${loadResult.exceptionOrNull()?.message}")
                        }
                        loadResult.getOrThrow()
                    }

                    else -> generateRandomKey()
                }

                signedApk.parentFile?.mkdirs()
                if (signedApk.exists()) {
                    signedApk.delete()
                }

                val signerConfig = ApkSigner.SignerConfig.Builder(
                    "rentool",
                    privateKey,
                    listOf(certificate)
                ).build()

                ApkSigner.Builder(listOf(signerConfig))
                    .setInputApk(unsignedApk)
                    .setOutputApk(signedApk)
                    .setV1SigningEnabled(true)
                    .setV2SigningEnabled(true)
                    .setV3SigningEnabled(true)
                    .setV4SigningEnabled(false)
                    .setDebuggableApkPermitted(true)
                    .build()
                    .sign()

                // Verify the signed APK immediately so broken output is caught before install
                val verifyResult = ApkVerifier.Builder(signedApk).build().verify()
                if (!verifyResult.isVerified) {
                    val details = verifyResult.errors.joinToString("; ") { it.toString() }
                        .ifEmpty { "Unknown verification failure" }
                    throw Exception("Signed APK verification failed: $details")
                }
                Log.i(
                    TAG,
                    "APK verified (v1=${verifyResult.isVerifiedUsingV1Scheme}, " +
                        "v2=${verifyResult.isVerifiedUsingV2Scheme}, " +
                        "v3=${verifyResult.isVerifiedUsingV3Scheme})"
                )
            }

            Log.i(TAG, "APK signed successfully: ${signedApk.absolutePath}")
        } catch (e: Exception) {
            Log.e(TAG, "APK signing failed", e)
            throw Exception("Failed to sign APK: ${e.message}", e)
        }
    }

    private fun isSignatureEntry(name: String): Boolean {
        val upper = name.uppercase(Locale.ROOT)
        if (upper == "STAMP-CERT-SHA256") return true
        if (!upper.startsWith("META-INF/")) return false
        return upper == "META-INF/MANIFEST.MF" ||
            upper.endsWith(".SF") ||
            upper.endsWith(".RSA") ||
            upper.endsWith(".DSA") ||
            upper.endsWith(".EC")
    }

    private fun hasRenpyPrefix(path: String): Boolean {
        return path.split("/").any { it.startsWith(RENPY_ASSET_PREFIX) }
    }

    private fun normalizeRenpyPath(path: String): String {
        return path
            .removePrefix(ASSETS_PATH)
            .split("/")
            .joinToString("/") { part ->
                if (part.startsWith(RENPY_ASSET_PREFIX)) {
                    part.removePrefix(RENPY_ASSET_PREFIX)
                } else {
                    part
                }
            }
    }

    private fun restoreRenpyPrefix(path: String): String {
        return ASSETS_PATH + path.split("/").joinToString("/") { part ->
            if (part.startsWith(RENPY_ASSET_PREFIX)) part else "$RENPY_ASSET_PREFIX$part"
        }
    }

    private fun copyZipEntry(zip: ZipFile, entry: ZipEntry, out: ZipOutputStream, copyBuf: ByteArray) {
        val newEntry = ZipEntry(entry.name).apply {
            time = entry.time
            comment = entry.comment
            method = entry.method
            extra = entry.extra
            if (entry.method == ZipEntry.STORED) {
                size = entry.size
                compressedSize = entry.size
                crc = entry.crc
            }
        }
        out.putNextEntry(newEntry)
        zip.getInputStream(entry).use { input ->
            var read: Int
            while (input.read(copyBuf).also { read = it } != -1) {
                out.write(copyBuf, 0, read)
            }
        }
        out.closeEntry()
    }

    private fun addZipEntry(out: ZipOutputStream, entryName: String, file: File, copyBuf: ByteArray) {
        // Keep font files and media uncompressed/STORED if needed for direct mmap; scripts deflated
        val ext = file.extension.lowercase(Locale.ROOT)
        val storeUncompressed = ext in listOf("ttf", "otf", "ogg", "mp3", "opus", "webm", "mp4")
        val entry = ZipEntry(entryName)
        if (storeUncompressed) {
            val crc = CRC32()
            var size = 0L
            FileInputStream(file).use { input ->
                var read: Int
                while (input.read(copyBuf).also { read = it } != -1) {
                    crc.update(copyBuf, 0, read)
                    size += read
                }
            }
            entry.method = ZipEntry.STORED
            entry.size = size
            entry.compressedSize = size
            entry.crc = crc.value
        }
        out.putNextEntry(entry)
        FileInputStream(file).use { input ->
            var read: Int
            while (input.read(copyBuf).also { read = it } != -1) {
                out.write(copyBuf, 0, read)
            }
        }
        out.closeEntry()
    }

    private fun generateRandomKey(): Pair<PrivateKey, X509Certificate> = withUsLocale {
        val keyPairGenerator = KeyPairGenerator.getInstance("RSA")
        keyPairGenerator.initialize(2048)
        val keyPair = keyPairGenerator.generateKeyPair()

        val utc = TimeZone.getTimeZone("UTC")
        val calendar = Calendar.getInstance(utc, Locale.US)
        val now = calendar.time
        calendar.add(Calendar.YEAR, 25)
        val expiry = calendar.time

        val issuer = X500Name("CN=Rentool, OU=Localization, O=Rentool, C=US")
        val serialNumber = BigInteger.valueOf(System.currentTimeMillis())

        val certBuilder = JcaX509v3CertificateBuilder(
            issuer,
            serialNumber,
            Time(now, Locale.US),
            Time(expiry, Locale.US),
            issuer,
            keyPair.public
        )
        val signer = JcaContentSignerBuilder("SHA256withRSA").build(keyPair.private)
        val certificate = JcaX509CertificateConverter().getCertificate(certBuilder.build(signer))
        Pair(keyPair.private, certificate)
    }
}
