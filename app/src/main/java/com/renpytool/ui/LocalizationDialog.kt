package com.renpytool.ui

import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.renpytool.LocalizationSettings

/**
 * Material 3 Compose dialog for configuring Ren'Py Arabic Localization (APK or folder).
 * Forces LTR direction on API keys, URLs, model names, chips, and error messages so
 * they never scramble or reverse when the phone system language is Arabic.
 */
@Composable
fun LocalizationDialog(
    sourceName: String,
    isApk: Boolean,
    cachedCheckpointLines: Int,
    initialSettings: LocalizationSettings,
    onTestConnection: (
        apiKey: String,
        model: String,
        provider: String,
        baseUrl: String,
        onResult: (Boolean, String) -> Unit
    ) -> Unit,
    onConfirm: (LocalizationSettings) -> Unit,
    onDismiss: () -> Unit,
) {
    var apiKey by remember { mutableStateOf(initialSettings.geminiApiKey) }
    var showApiKey by remember { mutableStateOf(false) }
    var provider by remember { mutableStateOf(initialSettings.apiProvider) }
    var customBaseUrl by remember { mutableStateOf(initialSettings.customApiBaseUrl) }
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

    val (cleanedKey, strippedCount) = remember(apiKey) {
        LocalizationSettings.sanitizeApiKey(apiKey)
    }
    val detectedLabel = remember(cleanedKey, provider, customBaseUrl) {
        when {
            customBaseUrl.isNotBlank() -> "Custom URL"
            provider != LocalizationSettings.ApiProvider.AUTO -> provider.label
            cleanedKey.startsWith("sk-or-") -> "Auto → OpenRouter"
            cleanedKey.startsWith("gsk_") -> "Auto → Groq"
            cleanedKey.startsWith("sk-") -> "Auto → OpenAI"
            else -> "Auto → Google Gemini"
        }
    }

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
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Text(
                            text = sourceName,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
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
                        Text(
                            text = "AI Translation Provider",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )

                        // Force LTR for all technical API inputs, chips, and error messages
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                // Provider chips
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    LocalizationSettings.ApiProvider.values().forEach { p ->
                                        FilterChip(
                                            selected = provider == p,
                                            onClick = {
                                                provider = p
                                                testMessage = null
                                                // Smart default model when switching provider
                                                model = when (p) {
                                                    LocalizationSettings.ApiProvider.GEMINI -> LocalizationSettings.DEFAULT_MODEL
                                                    LocalizationSettings.ApiProvider.OPENROUTER -> "google/gemini-2.5-flash"
                                                    LocalizationSettings.ApiProvider.OPENAI -> "gpt-4o-mini"
                                                    LocalizationSettings.ApiProvider.GROQ -> "llama-3.3-70b-versatile"
                                                    LocalizationSettings.ApiProvider.DEEPSEEK -> "deepseek-chat"
                                                    LocalizationSettings.ApiProvider.AUTO -> model
                                                }
                                            },
                                            label = {
                                                Text(
                                                    text = p.label,
                                                    style = MaterialTheme.typography.labelSmall,
                                                )
                                            },
                                        )
                                    }
                                }

                                OutlinedTextField(
                                    value = apiKey,
                                    onValueChange = { raw ->
                                        // Automatically clean invisible BiDi/whitespace on paste
                                        apiKey = LocalizationSettings.sanitizeApiKey(raw).first
                                        testMessage = null
                                    },
                                    label = { Text("API Key (Gemini / OpenRouter / OpenAI / Groq)") },
                                    placeholder = { Text("AIza... or sk-or-... or sk-...") },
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

                                // Masked diagnostic preview so users can verify key prefix/length & provider
                                if (cleanedKey.isNotEmpty()) {
                                    val preview = if (cleanedKey.length > 10) {
                                        "${cleanedKey.take(4)}...${cleanedKey.takeLast(3)} (${cleanedKey.length} chars)"
                                    } else {
                                        "${cleanedKey.length} chars"
                                    }
                                    val strippedNote = if (strippedCount > 0) " • stripped $strippedCount hidden" else ""
                                    Text(
                                        text = "$preview • $detectedLabel$strippedNote",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }

                                OutlinedTextField(
                                    value = model,
                                    onValueChange = {
                                        model = it
                                        testMessage = null
                                    },
                                    label = { Text("Model") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )

                                if (provider == LocalizationSettings.ApiProvider.AUTO || provider == LocalizationSettings.ApiProvider.GEMINI) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        LocalizationSettings.PRESET_MODELS.forEach { preset ->
                                            FilterChip(
                                                selected = model == preset,
                                                onClick = {
                                                    model = preset
                                                    testMessage = null
                                                },
                                                label = {
                                                    Text(
                                                        text = preset,
                                                        style = MaterialTheme.typography.labelSmall,
                                                    )
                                                },
                                            )
                                        }
                                    }
                                }

                                OutlinedTextField(
                                    value = customBaseUrl,
                                    onValueChange = {
                                        customBaseUrl = it
                                        testMessage = null
                                    },
                                    label = { Text("Custom API Base URL (optional)") },
                                    placeholder = { Text("Leave empty for default endpoint") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )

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
                                        enabled = cleanedKey.isNotBlank() && !testing,
                                        onClick = {
                                            testing = true
                                            testMessage = null
                                            onTestConnection(
                                                cleanedKey,
                                                model.trim(),
                                                provider.pyValue,
                                                customBaseUrl.trim(),
                                            ) { ok, msg ->
                                                testing = false
                                                testMessage = ok to msg
                                            }
                                        },
                                    ) {
                                        Text(if (testing) "Testing..." else "Test API")
                                    }
                                }

                                testMessage?.let { (ok, msg) ->
                                    Surface(
                                        shape = MaterialTheme.shapes.small,
                                        color = if (ok) MaterialTheme.colorScheme.primaryContainer
                                        else MaterialTheme.colorScheme.errorContainer,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(
                                            text = msg,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = if (ok) MaterialTheme.colorScheme.onPrimaryContainer
                                            else MaterialTheme.colorScheme.onErrorContainer,
                                            modifier = Modifier.padding(10.dp),
                                        )
                                    }
                                }
                            }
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

                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        OutlinedTextField(
                            value = customRpaKey,
                            onValueChange = { customRpaKey = it },
                            label = { Text("Custom RPA Hex Key (optional)") },
                            placeholder = { Text("Auto-detect (e.g. 0xDEADBEEF)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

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
                        enabled = skipTranslation || cleanedKey.isNotBlank() || cachedCheckpointLines > 0,
                        onClick = {
                            val parsedBatch = batchSizeText.toIntOrNull()?.coerceIn(5, 80) ?: 30
                            onConfirm(
                                initialSettings.copy(
                                    geminiApiKey = cleanedKey,
                                    geminiModel = model.trim().ifEmpty { LocalizationSettings.DEFAULT_MODEL },
                                    apiProvider = provider,
                                    customApiBaseUrl = customBaseUrl.trim(),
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
