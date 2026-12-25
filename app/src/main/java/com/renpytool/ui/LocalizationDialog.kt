package com.renpytool.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.renpytool.LocalizationSettings

/**
 * Material 3 Compose dialog for configuring Ren'Py Arabic Localization (APK or folder).
 */
@Composable
fun LocalizationDialog(
    sourceName: String,
    isApk: Boolean,
    cachedCheckpointLines: Int,
    initialSettings: LocalizationSettings,
    onTestConnection: (apiKey: String, model: String, onResult: (Boolean, String) -> Unit) -> Unit,
    onConfirm: (LocalizationSettings) -> Unit,
    onDismiss: () -> Unit,
) {
    var apiKey by remember { mutableStateOf(initialSettings.geminiApiKey) }
    var showApiKey by remember { mutableStateOf(false) }
    var model by remember { mutableStateOf(initialSettings.geminiModel) }
    var batchSizeText by remember { mutableStateOf(initialSettings.batchSize.toString()) }
    var outputMode by remember { mutableStateOf(initialSettings.outputMode) }
    var arabicMode by remember { mutableStateOf(initialSettings.arabicMode) }
    var injectFont by remember { mutableStateOf(initialSettings.injectFont) }
    var autoActivate by remember { mutableStateOf(initialSettings.autoActivateArabic) }
    var translateUi by remember { mutableStateOf(initialSettings.translateUi) }
    var translateNames by remember { mutableStateOf(initialSettings.translateCharacterNames) }
    var skipTranslation by remember { mutableStateOf(initialSettings.skipTranslation) }
    var customRpaKey by remember { mutableStateOf(initialSettings.customRpaKey) }
    var tryHarder by remember { mutableStateOf(initialSettings.decompileTryHarder) }
    var backupOriginals by remember { mutableStateOf(initialSettings.backupOriginals) }
    var removeExtractedRpa by remember { mutableStateOf(initialSettings.removeExtractedRpa) }
    var glossary by remember { mutableStateOf(initialSettings.glossary) }

    var testing by remember { mutableStateOf(false) }
    var testMessage by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .fillMaxHeight(0.88f),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Header
                Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp)) {
                    Text(
                        text = if (isApk) "Localize APK (تعريب)" else "Localize Folder (تعريب)",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = sourceName,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (cachedCheckpointLines > 0) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.secondaryContainer,
                        ) {
                            Text(
                                text = "Checkpoint found: $cachedCheckpointLines translated lines ready to resume",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            )
                        }
                    }
                }

                HorizontalDivider()

                // Scrollable Body
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    // Quick toggle: Inject Arabic only vs AI translation
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Checkbox(
                            checked = skipTranslation,
                            onCheckedChange = { skipTranslation = it },
                        )
                        Column {
                            Text(
                                text = "Inject Arabic font & RTL only (skip AI)",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                text = "Useful if scripts are already translated",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    if (!skipTranslation) {
                        // Gemini API Key
                        Text(
                            text = "Gemini AI Translation",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )

                        OutlinedTextField(
                            value = apiKey,
                            onValueChange = {
                                apiKey = it
                                testMessage = null
                            },
                            label = { Text("Gemini API Key") },
                            placeholder = { Text("AIza...") },
                            singleLine = true,
                            visualTransformation = if (showApiKey) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = {
                                IconButton(onClick = { showApiKey = !showApiKey }) {
                                    Icon(
                                        imageVector = if (showApiKey) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                        contentDescription = "Toggle key visibility",
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )

                        OutlinedTextField(
                            value = model,
                            onValueChange = { model = it },
                            label = { Text("Gemini Model") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            LocalizationSettings.PRESET_MODELS.forEach { preset ->
                                FilterChip(
                                    selected = model == preset,
                                    onClick = { model = preset },
                                    label = {
                                        Text(
                                            text = preset.removePrefix("gemini-"),
                                            style = MaterialTheme.typography.labelSmall,
                                        )
                                    },
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            OutlinedTextField(
                                value = batchSizeText,
                                onValueChange = { v -> batchSizeText = v.filter { it.isDigit() } },
                                label = { Text("Batch size") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.weight(1f),
                            )

                            OutlinedButton(
                                enabled = apiKey.isNotBlank() && !testing,
                                onClick = {
                                    testing = true
                                    testMessage = null
                                    onTestConnection(apiKey.trim(), model.trim()) { ok, msg ->
                                        testing = false
                                        testMessage = ok to msg
                                    }
                                },
                            ) {
                                Text(if (testing) "Testing..." else "Test API")
                            }
                        }

                        testMessage?.let { (ok, msg) ->
                            Text(
                                text = msg,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                            )
                        }

                        OutlinedTextField(
                            value = glossary,
                            onValueChange = { glossary = it },
                            label = { Text("Glossary (optional, one per line)") },
                            placeholder = { Text("Alice=أليس\nBob=بوب") },
                            minLines = 2,
                            maxLines = 4,
                            modifier = Modifier.fillMaxWidth(),
                        )

                        // Scope checkboxes
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = translateUi, onCheckedChange = { translateUi = it })
                            Text("Translate UI, menus & buttons", style = MaterialTheme.typography.bodyMedium)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = translateNames, onCheckedChange = { translateNames = it })
                            Text("Translate character names", style = MaterialTheme.typography.bodyMedium)
                        }
                    }

                    HorizontalDivider()

                    // Arabic rendering mode
                    Text(
                        text = "Arabic Support & Rendering",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )

                    LocalizationSettings.ArabicMode.values().forEach { mode ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            RadioButton(
                                selected = arabicMode == mode,
                                onClick = { arabicMode = mode },
                            )
                            Text(
                                text = mode.label,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = injectFont, onCheckedChange = { injectFont = it })
                        Text(
                            text = if (initialSettings.customFontPath.isNotEmpty()) {
                                "Inject Arabic font (custom font selected)"
                            } else {
                                "Inject bundled Noto Sans Arabic (.ttf)"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = autoActivate, onCheckedChange = { autoActivate = it })
                        Text("Auto-activate Arabic language in game", style = MaterialTheme.typography.bodyMedium)
                    }

                    HorizontalDivider()

                    // Output mode
                    Text(
                        text = "Script Output Mode",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )

                    LocalizationSettings.OutputMode.values().forEach { mode ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            RadioButton(
                                selected = outputMode == mode,
                                onClick = { outputMode = mode },
                            )
                            Text(text = mode.label, style = MaterialTheme.typography.bodyMedium)
                        }
                    }

                    HorizontalDivider()

                    // Archive & decompile options
                    Text(
                        text = "Archive & Decompile Options",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )

                    OutlinedTextField(
                        value = customRpaKey,
                        onValueChange = { customRpaKey = it },
                        label = { Text("Custom RPA Hex Key (optional)") },
                        placeholder = { Text("Auto-detect (e.g. 0xDEADBEEF)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = tryHarder, onCheckedChange = { tryHarder = it })
                        Text("Try Harder decompile (obfuscated .rpyc)", style = MaterialTheme.typography.bodyMedium)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = removeExtractedRpa, onCheckedChange = { removeExtractedRpa = it })
                        Text("Disable extracted .rpa so translations load", style = MaterialTheme.typography.bodyMedium)
                    }
                    if (!isApk) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = backupOriginals, onCheckedChange = { backupOriginals = it })
                            Text("Backup original scripts (.rentool_backup)", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }

                HorizontalDivider()

                // Footer buttons
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = onDismiss) {
                        Text("Cancel")
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(
                        enabled = skipTranslation || apiKey.isNotBlank() || cachedCheckpointLines > 0,
                        onClick = {
                            val parsedBatch = batchSizeText.toIntOrNull()?.coerceIn(5, 80) ?: 30
                            onConfirm(
                                initialSettings.copy(
                                    geminiApiKey = apiKey.trim(),
                                    geminiModel = model.trim().ifEmpty { LocalizationSettings.DEFAULT_MODEL },
                                    batchSize = parsedBatch,
                                    outputMode = outputMode,
                                    arabicMode = arabicMode,
                                    injectFont = injectFont,
                                    autoActivateArabic = autoActivate,
                                    translateUi = translateUi,
                                    translateCharacterNames = translateNames,
                                    skipTranslation = skipTranslation,
                                    customRpaKey = customRpaKey.trim(),
                                    decompileTryHarder = tryHarder,
                                    backupOriginals = backupOriginals,
                                    removeExtractedRpa = removeExtractedRpa,
                                    glossary = glossary,
                                )
                            )
                        },
                    ) {
                        Text(if (cachedCheckpointLines > 0 && !skipTranslation) "Resume / Start" else "Start")
                    }
                }
            }
        }
    }
}
