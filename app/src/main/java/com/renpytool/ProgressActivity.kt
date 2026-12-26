package com.renpytool

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.renpytool.ui.ProgressScreen
import com.renpytool.ui.theme.RenpytoolTheme
import com.renpytool.viewmodel.ProgressViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream

/**
 * Activity that displays real-time progress during RPA operations using Compose UI
 * Polls progress file every 500ms and updates UI via ViewModel
 */
class ProgressActivity : ComponentActivity() {

    private companion object {
        const val ACTION_INSTALL_STATUS = "com.renpytool.INSTALL_STATUS"
    }

    private sealed class InstallDialogState {
        data class Installing(val fileName: String) : InstallDialogState()
        data class Success(val packageName: String?) : InstallDialogState()
        data class Failure(
            val title: String,
            val statusCode: String,
            val message: String,
            val apkPath: String,
            val conflictPackage: String?,
        ) : InstallDialogState()
    }

    private val viewModel: ProgressViewModel by viewModels()
    private var currentThemeMode: MainViewModel.ThemeMode? = null
    private val installDialogState = mutableStateOf<InstallDialogState?>(null)
    private var lastAttemptedApkPath: String? = null
    private var lastAttemptedPackage: String? = null

    private val installReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_INSTALL_STATUS) return
            val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
            val statusMessage = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
            val pkgName = intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME) ?: lastAttemptedPackage

            when (status) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    val confirmIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(Intent.EXTRA_INTENT)
                    }
                    if (confirmIntent != null) {
                        confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        try {
                            startActivity(confirmIntent)
                        } catch (e: Exception) {
                            installDialogState.value = InstallDialogState.Failure(
                                title = "تعذّر فتح شاشة التثبيت",
                                statusCode = "CONFIRM_INTENT_ERROR",
                                message = e.message ?: "Unknown error",
                                apkPath = lastAttemptedApkPath.orEmpty(),
                                conflictPackage = null,
                            )
                        }
                    }
                }

                PackageInstaller.STATUS_SUCCESS -> {
                    installDialogState.value = InstallDialogState.Success(pkgName)
                }

                PackageInstaller.STATUS_FAILURE_ABORTED -> {
                    installDialogState.value = null
                    Toast.makeText(this@ProgressActivity, "تم إلغاء التثبيت", Toast.LENGTH_SHORT).show()
                }

                else -> {
                    val (title, code) = mapInstallFailure(status)
                    val detail = buildString {
                        append(code)
                        if (statusMessage.isNotBlank()) {
                            append(": ")
                            append(statusMessage)
                        }
                        if (!pkgName.isNullOrBlank()) {
                            append("\nPackage: ")
                            append(pkgName)
                        }
                    }
                    installDialogState.value = InstallDialogState.Failure(
                        title = title,
                        statusCode = code,
                        message = detail,
                        apkPath = lastAttemptedApkPath.orEmpty(),
                        conflictPackage = if (status == PackageInstaller.STATUS_FAILURE_CONFLICT) pkgName else null,
                    )
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        ContextCompat.registerReceiver(
            this,
            installReceiver,
            IntentFilter(ACTION_INSTALL_STATUS),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        // Enable edge-to-edge display
        enableEdgeToEdge()

        // Keep screen on during operations
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Get intent extras
        val batchMode = intent.getBooleanExtra("BATCH_MODE", false)
        val batchTotal = intent.getIntExtra("BATCH_TOTAL", 0)
        val batchFiles = intent.getStringArrayListExtra("BATCH_FILES")
        val extractPath = intent.getStringExtra("EXTRACT_PATH")
        val expectedOperation = intent.getStringExtra("OPERATION_TYPE")

        // Initialize ViewModel
        viewModel.initialize(batchMode, batchTotal, batchFiles, extractPath, expectedOperation)

        // Store initial theme mode
        currentThemeMode = ThemeUtils.getThemeMode(this)

        setContent {
            val themeMode = ThemeUtils.getThemeMode(this)
            val darkTheme = ThemeUtils.shouldUseDarkTheme(themeMode)

            RenpytoolTheme(darkTheme = darkTheme) {
                val uiState by viewModel.uiState.collectAsState()
                val dialogState = installDialogState.value

                ProgressScreen(
                    uiState = uiState,
                    onDecompileClick = {
                        // Pass extraction path back to MainActivity for chaining
                        val resultIntent = Intent()
                        resultIntent.putExtra("CHAIN_OPERATION", "decompile")
                        resultIntent.putExtra("CHAIN_PATH", extractPath)
                        setResult(Activity.RESULT_OK, resultIntent)
                        finish()
                    },
                    onDoneClick = {
                        setResult(if (uiState.isFailed) Activity.RESULT_CANCELED else Activity.RESULT_OK)
                        finish()
                    },
                    onCancelClick = {
                        // Stop the background service
                        val stopIntent = Intent(this, OperationService::class.java).apply {
                            action = OperationService.ACTION_STOP
                        }
                        startService(stopIntent)

                        // Cancel the operation and close activity
                        setResult(Activity.RESULT_CANCELED)
                        finish()
                    },
                    onInstallApkClick = { path -> installApkWithPackageInstaller(path) },
                    onShareApkClick = { path -> shareApk(path) }
                )

                when (dialogState) {
                    is InstallDialogState.Installing -> {
                        AlertDialog(
                            onDismissRequest = { installDialogState.value = null },
                            title = { Text("جاري تجهيز التثبيت...") },
                            text = {
                                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Text("جاري إرسال \u2066${dialogState.fileName}\u2069 إلى مثبّت أندرويد...")
                                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                }
                            },
                            confirmButton = {
                                TextButton(onClick = { installDialogState.value = null }) {
                                    Text("إخفاء")
                                }
                            }
                        )
                    }

                    is InstallDialogState.Success -> {
                        AlertDialog(
                            onDismissRequest = { installDialogState.value = null },
                            title = { Text("تم تثبيت اللعبة بنجاح!") },
                            text = { Text("اللعبة المعرّبة جاهزة للتشغيل الآن.") },
                            confirmButton = {
                                val launchPkg = dialogState.packageName
                                if (!launchPkg.isNullOrBlank()) {
                                    TextButton(
                                        onClick = {
                                            installDialogState.value = null
                                            launchInstalledApp(launchPkg)
                                        }
                                    ) {
                                        Text("تشغيل اللعبة")
                                    }
                                }
                            },
                            dismissButton = {
                                TextButton(onClick = { installDialogState.value = null }) {
                                    Text("إغلاق")
                                }
                            }
                        )
                    }

                    is InstallDialogState.Failure -> {
                        AlertDialog(
                            onDismissRequest = { installDialogState.value = null },
                            title = { Text(dialogState.title) },
                            text = {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(
                                        text = "سبب الرفض من نظام أندرويد:",
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                        Text(
                                            text = dialogState.message,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.error
                                        )
                                    }
                                    if (!dialogState.conflictPackage.isNullOrBlank()) {
                                        Button(
                                            onClick = {
                                                uninstallPackage(dialogState.conflictPackage)
                                                installDialogState.value = null
                                            },
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Text("حذف النسخة القديمة")
                                        }
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            copyToClipboard("Rentool Install Error", dialogState.message)
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text("نسخ رسالة الخطأ")
                                    }
                                    if (dialogState.apkPath.isNotBlank()) {
                                        OutlinedButton(
                                            onClick = {
                                                installDialogState.value = null
                                                installApkFallbackView(dialogState.apkPath)
                                            },
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Text("تجربة المثبّت العادي")
                                        }
                                    }
                                }
                            },
                            confirmButton = {
                                TextButton(onClick = { installDialogState.value = null }) {
                                    Text("حسناً")
                                }
                            }
                        )
                    }

                    null -> Unit
                }
            }
        }
    }

    private fun mapInstallFailure(status: Int): Pair<String, String> = when (status) {
        PackageInstaller.STATUS_FAILURE_BLOCKED ->
            "تم حظر التثبيت (Play Protect أو النظام)" to "STATUS_FAILURE_BLOCKED"
        PackageInstaller.STATUS_FAILURE_CONFLICT ->
            "تعارض مع نسخة مثبّتة" to "STATUS_FAILURE_CONFLICT"
        PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
            "ملف الـ APK غير متوافق مع الهاتف" to "STATUS_FAILURE_INCOMPATIBLE"
        PackageInstaller.STATUS_FAILURE_INVALID ->
            "ملف الـ APK غير صالح أو تالف" to "STATUS_FAILURE_INVALID"
        PackageInstaller.STATUS_FAILURE_STORAGE ->
            "المساحة غير كافية للتثبيت" to "STATUS_FAILURE_STORAGE"
        PackageInstaller.STATUS_FAILURE_TIMEOUT ->
            "انتهت مهلة التثبيت" to "STATUS_FAILURE_TIMEOUT"
        else ->
            "فشل التثبيت" to "STATUS_FAILURE ($status)"
    }

    private fun installApkWithPackageInstaller(apkPath: String) {
        val file = File(apkPath)
        if (!file.exists()) {
            Toast.makeText(this, "الملف غير موجود: $apkPath", Toast.LENGTH_LONG).show()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:$packageName")
            )
            startActivity(permIntent)
            Toast.makeText(
                this,
                "اسمح بتثبيت التطبيقات غير المعروفة ثم اضغط تثبيت الـ APK مجدداً",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        lastAttemptedApkPath = apkPath
        val archiveInfo = try {
            packageManager.getPackageArchiveInfo(apkPath, 0)
        } catch (_: Exception) {
            null
        }
        if (archiveInfo == null) {
            installDialogState.value = InstallDialogState.Failure(
                title = "ملف الـ APK غير قابل للقراءة",
                statusCode = "ARCHIVE_INFO_NULL",
                message = "ARCHIVE_INFO_NULL: getPackageArchiveInfo returned null for ${file.name} (${file.length()} bytes)",
                apkPath = apkPath,
                conflictPackage = null,
            )
            return
        }
        lastAttemptedPackage = archiveInfo.packageName
        installDialogState.value = InstallDialogState.Installing(file.name)

        lifecycleScope.launch(Dispatchers.IO) {
            var session: PackageInstaller.Session? = null
            var sessionId = -1
            try {
                val installer = packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(archiveInfo.packageName)
                    setSize(file.length())
                }
                sessionId = installer.createSession(params)
                session = installer.openSession(sessionId)

                val buf = ByteArray(65536)
                FileInputStream(file).use { input ->
                    session.openWrite("localized.apk", 0, file.length()).use { out ->
                        var read: Int
                        while (input.read(buf).also { read = it } != -1) {
                            out.write(buf, 0, read)
                        }
                        session.fsync(out)
                    }
                }

                val callbackIntent = Intent(ACTION_INSTALL_STATUS).apply {
                    setPackage(packageName)
                }
                val pendingIntent = PendingIntent.getBroadcast(
                    this@ProgressActivity,
                    sessionId,
                    callbackIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                session.commit(pendingIntent.intentSender)
                session.close()
                session = null
            } catch (e: Exception) {
                try {
                    session?.abandon()
                } catch (_: Exception) {
                }
                try {
                    session?.close()
                } catch (_: Exception) {
                }
                if (sessionId >= 0) {
                    try {
                        packageManager.packageInstaller.abandonSession(sessionId)
                    } catch (_: Exception) {
                    }
                }
                withContext(Dispatchers.Main) {
                    installDialogState.value = InstallDialogState.Failure(
                        title = "تعذّر بدء التثبيت",
                        statusCode = "SESSION_ERROR",
                        message = "SESSION_ERROR: ${e.javaClass.simpleName}: ${e.message}",
                        apkPath = apkPath,
                        conflictPackage = null,
                    )
                }
            }
        }
    }

    private fun installApkFallbackView(apkPath: String) {
        val file = File(apkPath)
        if (!file.exists()) {
            Toast.makeText(this, "الملف غير موجود: $apkPath", Toast.LENGTH_LONG).show()
            return
        }
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(installIntent)
        } catch (e: Exception) {
            Toast.makeText(this, "Install failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun uninstallPackage(pkgName: String) {
        try {
            val delIntent = Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkgName")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(delIntent)
        } catch (e: Exception) {
            Toast.makeText(this, "تعذّر فتح شاشة الحذف: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun launchInstalledApp(pkgName: String) {
        try {
            val launchIntent = packageManager.getLaunchIntentForPackage(pkgName)
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(launchIntent)
            } else {
                Toast.makeText(this, "ابحث عن اللعبة في قائمة التطبيقات لتشغيلها", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            Toast.makeText(this, "تعذّر التشغيل: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, "تم نسخ رسالة الخطأ", Toast.LENGTH_SHORT).show()
    }

    private fun shareApk(apkPath: String) {
        val file = File(apkPath)
        if (!file.exists()) {
            Toast.makeText(this, "الملف غير موجود: $apkPath", Toast.LENGTH_LONG).show()
            return
        }
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/vnd.android.package-archive"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(shareIntent, "مشاركة ملف اللعبة المترجم"))
        } catch (e: Exception) {
            Toast.makeText(this, "Share failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onResume() {
        super.onResume()
        checkThemeChange()
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(installReceiver)
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    private fun checkThemeChange() {
        val newThemeMode = ThemeUtils.getThemeMode(this)
        if (currentThemeMode != null && currentThemeMode != newThemeMode) {
            recreate()
        }
        currentThemeMode = newThemeMode
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // Ignore back button during progress - user must wait for completion
    }
}
