package com.renpytool.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.renpytool.ProgressData
import com.renpytool.viewmodel.ProgressUiState
import java.util.Locale

/**
 * Format bytes to human-readable string
 */
private fun formatBytes(bytes: Long): String = ProgressData.formatFileSize(bytes)

/**
 * Main progress screen showing real-time operation progress
 */
@Composable
fun ProgressScreen(
    uiState: ProgressUiState,
    onDecompileClick: () -> Unit,
    onDoneClick: () -> Unit,
    onCancelClick: (() -> Unit)? = null,
    onInstallApkClick: ((String) -> Unit)? = null,
    onShareApkClick: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    var showCancelDialog by remember { mutableStateOf(false) }

    Surface(
        modifier = modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Operation type
            Text(
                text = uiState.operationType,
                style = MaterialTheme.typography.headlineSmall,
                fontSize = 22.sp,
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurface
            )

            Spacer(modifier = Modifier.height(8.dp))

            // Percentage display with pulse animation
            val infiniteTransition = rememberInfiniteTransition(label = "percentage_pulse")
            val pulseScale by infiniteTransition.animateFloat(
                initialValue = 0.98f,
                targetValue = 1.02f,
                animationSpec = infiniteRepeatable(
                    animation = tween(1000, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Reverse
                ),
                label = "pulse_scale"
            )

            if (uiState.isIndeterminate && !uiState.isCompleted && !uiState.isFailed) {
                androidx.compose.runtime.CompositionLocalProvider(
                    androidx.compose.ui.platform.LocalLayoutDirection provides androidx.compose.ui.unit.LayoutDirection.Ltr
                ) {
                    Text(
                        text = formatTime(uiState.elapsedMs),
                        style = MaterialTheme.typography.displayLarge,
                        fontSize = 56.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.scale(pulseScale)
                    )
                }

                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(12.dp),
                )
            } else {
                Text(
                    text = "${uiState.percentage}%",
                    style = MaterialTheme.typography.displayLarge,
                    fontSize = 72.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = if (!uiState.isCompleted && !uiState.isFailed) {
                        Modifier.scale(pulseScale)
                    } else {
                        Modifier
                    }
                )

                // Progress bar with animated progress
                val animatedProgress by animateFloatAsState(
                    targetValue = uiState.percentage / 100f,
                    animationSpec = tween(durationMillis = 300, easing = FastOutSlowInEasing),
                    label = "progress_animation"
                )

                LinearProgressIndicator(
                    progress = { animatedProgress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(12.dp),
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Current step / file
            ProgressInfoRow(
                label = "الحالي:",
                value = uiState.currentFile,
                maxLines = 2
            )

            if (uiState.isIndeterminate) {
                ProgressInfoRow(
                    label = "الوقت المنقضي:",
                    value = formatTime(uiState.elapsedMs),
                    forceLtrValue = true
                )
            } else {
                // File / line / MB count
                ProgressInfoRow(
                    label = when (uiState.operation) {
                        "translate_ai" -> "الأسطر:"
                        "save_apk" -> "الحجم:"
                        else -> "الملفات:"
                    },
                    value = uiState.fileCount,
                    forceLtrValue = true
                )

                // Speed
                ProgressInfoRow(
                    label = "السرعة:",
                    value = uiState.speed,
                    forceLtrValue = uiState.speed.firstOrNull()?.isDigit() == true
                )

                // ETA
                ProgressInfoRow(
                    label = "المتبقي:",
                    value = uiState.eta,
                    forceLtrValue = uiState.eta.startsWith("~")
                )
            }

            // Cancel / Pause button (only shown when operation is in progress)
            if (!uiState.isCompleted && !uiState.isFailed && onCancelClick != null) {
                Spacer(modifier = Modifier.height(8.dp))

                OutlinedButton(
                    onClick = { showCancelDialog = true },
                    modifier = Modifier.fillMaxWidth(0.7f)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(if (uiState.operation == "translate_ai") "إيقاف مؤقت وحفظ" else "إلغاء العملية")
                }
            }
        }

        // Cancel confirmation dialog
        if (showCancelDialog) {
            val isTranslating = uiState.operation == "translate_ai" || uiState.operation.startsWith("localize")
            AlertDialog(
                onDismissRequest = { showCancelDialog = false },
                title = { Text(if (isTranslating) "إيقاف التعريب مؤقتاً؟" else "إلغاء العملية؟") },
                text = {
                    Text(
                        if (isTranslating) {
                            "يتم حفظ الأسطر المترجمة تلقائياً ويمكنك الاستكمال لاحقاً من نفس النقطة."
                        } else {
                            "هل أنت متأكد من إلغاء هذه العملية؟"
                        }
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            showCancelDialog = false
                            onCancelClick?.invoke()
                        }
                    ) {
                        Text(if (isTranslating) "إيقاف وحفظ" else "إلغاء")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showCancelDialog = false }) {
                        Text("متابعة")
                    }
                }
            )
        }

        // Completion dialogs
        if (uiState.isCompleted) {
            if (uiState.operation == "extract" && uiState.rpycCount > 0 && uiState.extractPath != null) {
                ExtractCompletionDialog(
                    totalFiles = uiState.totalFiles,
                    extractPath = uiState.extractPath,
                    rpycCount = uiState.rpycCount,
                    onDecompileClick = onDecompileClick,
                    onDoneClick = onDoneClick
                )
            } else if (uiState.operation == "localize_apk" && uiState.outputPath.isNotEmpty()) {
                ApkLocalizedDialog(
                    outputPath = uiState.outputPath,
                    totalLines = uiState.totalFiles,
                    outputSizeBytes = uiState.compressedSizeBytes,
                    elapsedMs = uiState.elapsedMs,
                    onInstallClick = { onInstallApkClick?.invoke(uiState.outputPath) },
                    onShareClick = { onShareApkClick?.invoke(uiState.outputPath) },
                    onDoneClick = onDoneClick
                )
            } else {
                SuccessDialog(
                    totalFiles = uiState.totalFiles,
                    elapsedMs = uiState.elapsedMs,
                    onDoneClick = onDoneClick
                )
            }
        } else if (uiState.isFailed) {
            ErrorDialog(
                errorMessage = uiState.errorMessage ?: "فشلت العملية",
                onDoneClick = onDoneClick
            )
        }
        }
    }
}

@Composable
private fun ProgressInfoRow(
    label: String,
    value: String,
    maxLines: Int = 1,
    forceLtrValue: Boolean = false,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            fontSize = 16.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(120.dp),
            maxLines = 1
        )
        androidx.compose.runtime.CompositionLocalProvider(
            androidx.compose.ui.platform.LocalLayoutDirection provides
                if (forceLtrValue) androidx.compose.ui.unit.LayoutDirection.Ltr
                else androidx.compose.ui.platform.LocalLayoutDirection.current
        ) {
            Text(
                text = value,
                style = MaterialTheme.typography.bodyLarge,
                fontSize = 16.sp,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
                maxLines = maxLines
            )
        }
    }
}

@Composable
private fun ExtractCompletionDialog(
    totalFiles: Int,
    extractPath: String,
    rpycCount: Int,
    onDecompileClick: () -> Unit,
    onDoneClick: () -> Unit
) {
    AlertDialog(
        onDismissRequest = { },
        title = {
            Text("Extraction Complete")
        },
        text = {
            Text(
                String.format(
                    Locale.US,
                    "Extracted %d files successfully!\n\n📁 %s\n\nFound %d .rpyc files ready to decompile.",
                    totalFiles,
                    extractPath,
                    rpycCount
                )
            )
        },
        confirmButton = {
            TextButton(onClick = onDecompileClick) {
                Text("Decompile Now")
            }
        },
        dismissButton = {
            TextButton(onClick = onDoneClick) {
                Text("Done")
            }
        }
    )
}

@Composable
private fun ApkLocalizedDialog(
    outputPath: String,
    totalLines: Int,
    outputSizeBytes: Long,
    elapsedMs: Long,
    onInstallClick: () -> Unit,
    onShareClick: () -> Unit,
    onDoneClick: () -> Unit
) {
    val fileName = remember(outputPath) { java.io.File(outputPath).name }

    AlertDialog(
        onDismissRequest = { },
        title = {
            Text("اللعبة المترجمة جاهزة!")
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "تم تعريب اللعبة وإعادة حزمها وتوقيعها بنجاح (المدة: \u2066${formatTime(elapsedMs)}\u2069)",
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    text = "الملف: \u2066$fileName\u2069",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold
                )
                if (outputSizeBytes > 0) {
                    Text(
                        text = "الحجم: \u2066${formatBytes(outputSizeBytes)}\u2069 • الأسطر: \u2066$totalLines\u2069",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                androidx.compose.runtime.CompositionLocalProvider(
                    androidx.compose.ui.platform.LocalLayoutDirection provides androidx.compose.ui.unit.LayoutDirection.Ltr
                ) {
                    Text(
                        text = outputPath,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "ملاحظة: إذا كانت النسخة الأصلية مثبّتة، احذفها أولاً ثم ثبّت هذه النسخة.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(4.dp))
                Button(
                    onClick = onInstallClick,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("تثبيت الـ APK")
                }
                OutlinedButton(
                    onClick = onShareClick,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("مشاركة الملف")
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDoneClick) {
                Text("تم")
            }
        }
    )
}

@Composable
private fun SuccessDialog(
    totalFiles: Int,
    elapsedMs: Long,
    onDoneClick: () -> Unit
) {
    AlertDialog(
        onDismissRequest = { },
        title = {
            Text("Success")
        },
        text = {
            Text(
                String.format(
                    Locale.US,
                    "Operation completed successfully!\n\nProcessed %d files in %s",
                    totalFiles,
                    formatTime(elapsedMs)
                )
            )
        },
        confirmButton = {
            TextButton(onClick = onDoneClick) {
                Text("OK")
            }
        }
    )
}

@Composable
private fun ErrorDialog(
    errorMessage: String,
    onDoneClick: () -> Unit
) {
    val isLatin = errorMessage.firstOrNull()?.let { it.code < 128 } ?: false
    AlertDialog(
        onDismissRequest = { },
        title = {
            Text("حدث خطأ")
        },
        text = {
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalLayoutDirection provides
                    if (isLatin) androidx.compose.ui.unit.LayoutDirection.Ltr
                    else androidx.compose.ui.platform.LocalLayoutDirection.current
            ) {
                Text(errorMessage)
            }
        },
        confirmButton = {
            TextButton(onClick = onDoneClick) {
                Text("حسناً")
            }
        }
    )
}

private fun formatTime(ms: Long): String {
    val seconds = ms / 1000
    return when {
        seconds < 60 -> "${seconds}s"
        seconds < 3600 -> "${seconds / 60}m ${seconds % 60}s"
        else -> "${seconds / 3600}h ${(seconds % 3600) / 60}m"
    }
}
