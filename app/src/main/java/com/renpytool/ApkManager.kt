package com.renpytool

import android.content.Context
import android.util.Log
import com.android.apksig.ApkSigner
import com.renpytool.keystore.KeystoreManager
import com.renpytool.keystore.SigningOption
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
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
     * Detect if an APK is a Ren'Py game by checking for x- prefixed assets
     * or standard assets/game/ layout.
     */
    fun detectRenpyApk(apkFile: File): Boolean {
        return try {
            ZipFile(apkFile).use { zip ->
                zip.entries().asSequence().any { entry ->
                    !entry.isDirectory &&
                        entry.name.startsWith(ASSETS_PATH) &&
                        (entry.name.contains("/$RENPY_ASSET_PREFIX") ||
                            entry.name.startsWith("${ASSETS_PATH}x-game/") ||
                            entry.name.startsWith("${ASSETS_PATH}game/"))
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error detecting Ren'Py APK", e)
            false
        }
    }

    /**
     * Check whether the APK uses Ren'Py's `x-` asset path prefixing scheme.
     */
    fun usesRenpyXPrefix(apkFile: File): Boolean {
        return try {
            ZipFile(apkFile).use { zip ->
                zip.entries().asSequence().any { entry ->
                    !entry.isDirectory &&
                        entry.name.startsWith(ASSETS_PATH) &&
                        hasRenpyPrefix(entry.name)
                }
            }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Extract Ren'Py game assets from an APK, normalizing `x-` prefixes so Python tools
     * (rpatool, unrpyc, localizer) operate on standard directory structures.
     */
    fun extractApkAssets(apkFile: File, outputDir: File): ExtractedApkLayout {
        val extractedFiles = mutableListOf<File>()
        val hasXPrefix = usesRenpyXPrefix(apkFile)

        ZipFile(apkFile).use { zip ->
            zip.entries().asSequence()
                .filter { !it.isDirectory }
                .filter { it.name.startsWith(ASSETS_PATH) }
                .filter { entry ->
                    if (hasXPrefix) {
                        hasRenpyPrefix(entry.name)
                    } else {
                        entry.name.startsWith("${ASSETS_PATH}game/")
                    }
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

        Log.i(TAG, "Extracted ${extractedFiles.size} assets (usesXPrefix=$hasXPrefix, gameDir=${gameDir.absolutePath})")
        return ExtractedApkLayout(extractedFiles, hasXPrefix, gameDir)
    }

    /**
     * Repackage APK with modified/localized game assets while stripping old META-INF
     * signatures and properly restoring `x-` prefixes on modified and newly added files
     * (e.g., game/fonts/NotoSansArabic-Regular.ttf, game/tl/arabic/...).
     */
    fun repackageApk(
        originalApk: File,
        modifiedAssetsDir: File,
        outputApk: File,
        usesXPrefix: Boolean,
    ) {
        ZipOutputStream(FileOutputStream(outputApk)).use { out ->
            ZipFile(originalApk).use { zip ->
                zip.entries().asSequence()
                    .filter { entry ->
                        val isRenpyAsset = entry.name.startsWith(ASSETS_PATH) && (
                            if (usesXPrefix) hasRenpyPrefix(entry.name)
                            else entry.name.startsWith("${ASSETS_PATH}game/")
                        )
                        val isOldSignature = isSignatureEntry(entry.name)
                        !entry.isDirectory && !isRenpyAsset && !isOldSignature
                    }
                    .forEach { entry ->
                        copyZipEntry(zip, entry, out)
                    }
            }

            // Add all localized assets (skip internal backup/checkpoint artifacts)
            modifiedAssetsDir.walkTopDown()
                .filter { it.isFile }
                .filter { file ->
                    val rel = file.relativeTo(modifiedAssetsDir).path.replace(File.separatorChar, '/')
                    !rel.contains(".rentool_backup/") && !rel.endsWith(".rentool_translation_checkpoint.db")
                }
                .forEach { file ->
                    val relPath = file.relativeTo(modifiedAssetsDir).path.replace(File.separatorChar, '/')
                    val apkEntryPath = if (usesXPrefix) {
                        restoreRenpyPrefix(relPath)
                    } else {
                        ASSETS_PATH + relPath
                    }
                    addZipEntry(out, apkEntryPath, file)
                }
        }
    }

    /**
     * Align APK entries properly using exact cumulative stream offsets.
     * - resources.arsc and other STORED entries: 4-byte aligned
     * - uncompressed native .so libraries: 16KB aligned (Android 15+ page size)
     */
    fun alignApk(inputApk: File, outputApk: File) {
        try {
            FileOutputStream(outputApk).use { fos ->
                val counting = CountingOutputStream(fos)
                ZipOutputStream(counting).use { outZip ->
                    ZipFile(inputApk).use { zipFile ->
                        val entries = zipFile.entries().toList()
                        for (entry in entries) {
                            if (entry.isDirectory) continue

                            val nameBytes = entry.name.toByteArray(Charsets.UTF_8)
                            val newEntry = ZipEntry(entry.name).apply {
                                time = entry.time
                                comment = entry.comment
                                method = entry.method

                                if (entry.method == ZipEntry.STORED) {
                                    size = entry.size
                                    compressedSize = entry.size
                                    crc = entry.crc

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
                            zipFile.getInputStream(entry).use { input ->
                                input.copyTo(outZip)
                            }
                            outZip.closeEntry()
                        }
                    }
                }
            }
            Log.i(TAG, "APK aligned successfully")
        } catch (e: Exception) {
            Log.e(TAG, "APK alignment failed", e)
            throw Exception("Failed to align APK: ${e.message}", e)
        }
    }

    /**
     * Sign APK using v1, v2, and v3 signature schemes with either a persistent keystore
     * or a temporary random RSA key.
     */
    fun signApk(unsignedApk: File, signedApk: File, signingOption: SigningOption?) {
        try {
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
                .build()
                .sign()

            Log.i(TAG, "APK signed successfully: ${signedApk.absolutePath}")
        } catch (e: Exception) {
            Log.e(TAG, "APK signing failed", e)
            throw Exception("Failed to sign APK: ${e.message}", e)
        }
    }

    private fun isSignatureEntry(name: String): Boolean {
        val upper = name.uppercase()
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

    private fun copyZipEntry(zip: ZipFile, entry: ZipEntry, out: ZipOutputStream) {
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
            input.copyTo(out)
        }
        out.closeEntry()
    }

    private fun addZipEntry(out: ZipOutputStream, entryName: String, file: File) {
        // Keep font files and media uncompressed/STORED if needed for direct mmap; scripts deflated
        val ext = file.extension.lowercase()
        val storeUncompressed = ext in listOf("ttf", "otf", "ogg", "mp3", "opus", "webm", "mp4")
        val entry = ZipEntry(entryName)
        if (storeUncompressed) {
            val crc = CRC32()
            var size = 0L
            FileInputStream(file).use { input ->
                val buf = ByteArray(8192)
                var read: Int
                while (input.read(buf).also { read = it } != -1) {
                    crc.update(buf, 0, read)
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
            input.copyTo(out)
        }
        out.closeEntry()
    }

    private fun generateRandomKey(): Pair<PrivateKey, X509Certificate> {
        val keyPairGenerator = KeyPairGenerator.getInstance("RSA")
        keyPairGenerator.initialize(2048)
        val keyPair = keyPairGenerator.generateKeyPair()

        val now = Date()
        val calendar = Calendar.getInstance().apply {
            time = now
            add(Calendar.YEAR, 25)
        }
        val issuer = X500Name("CN=Rentool, OU=Localization, O=Rentool, C=US")
        val serialNumber = BigInteger.valueOf(System.currentTimeMillis())

        val certBuilder = JcaX509v3CertificateBuilder(
            issuer,
            serialNumber,
            now,
            calendar.time,
            issuer,
            keyPair.public
        )
        val signer = JcaContentSignerBuilder("SHA256withRSA").build(keyPair.private)
        val certificate = JcaX509CertificateConverter().getCertificate(certBuilder.build(signer))
        return Pair(keyPair.private, certificate)
    }
}
