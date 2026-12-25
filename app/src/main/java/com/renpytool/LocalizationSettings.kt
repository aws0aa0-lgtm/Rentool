package com.renpytool

import android.content.Context
import android.content.SharedPreferences

/**
 * Configuration settings for Ren'Py Arabic localization & Gemini AI translation.
 */
data class LocalizationSettings(
    // AI Translation settings
    val geminiApiKey: String = "",
    val geminiModel: String = DEFAULT_MODEL,
    val apiProvider: ApiProvider = ApiProvider.AUTO,
    val customApiBaseUrl: String = "",
    val batchSize: Int = 30,
    val requestDelayMs: Int = 350,
    val maxRetries: Int = 4,

    // Localization output & Arabic rendering
    val outputMode: OutputMode = OutputMode.IN_PLACE,
    val arabicMode: ArabicMode = ArabicMode.AUTO,
    val injectFont: Boolean = true,
    val customFontPath: String = "",
    val autoActivateArabic: Boolean = true,
    val translateUi: Boolean = true,
    val translateCharacterNames: Boolean = true,
    val glossary: String = "",
    val skipTranslation: Boolean = false, // Inject Arabic font & RTL only

    // Archive & decompilation options
    val customRpaKey: String = "", // Optional hex key override (e.g. 0xDEADBEEF)
    val decompileTryHarder: Boolean = false,
    val backupOriginals: Boolean = true,
    val removeExtractedRpa: Boolean = true,
    val removeStaleRpyc: Boolean = true,
) {
    enum class ApiProvider(val pyValue: String, val label: String) {
        AUTO("auto", "Auto"),
        GEMINI("gemini", "Gemini"),
        OPENROUTER("openrouter", "OpenRouter"),
        OPENAI("openai", "OpenAI"),
        GROQ("groq", "Groq"),
        DEEPSEEK("deepseek", "DeepSeek");

        companion object {
            fun fromString(value: String?): ApiProvider =
                values().find { it.name == value || it.pyValue == value } ?: AUTO
        }
    }

    enum class OutputMode(val pyValue: String, val label: String) {
        IN_PLACE("in_place", "Direct in-place (Recommended for APK)"),
        TL_ARABIC("tl_arabic", "game/tl/arabic/ folder (Keep originals)");

        companion object {
            fun fromString(value: String?): OutputMode =
                values().find { it.name == value || it.pyValue == value } ?: IN_PLACE
        }
    }

    enum class ArabicMode(val pyValue: String, val label: String) {
        AUTO("auto", "Auto (Detect Ren'Py version)"),
        HARFBUZZ_RTL("harfbuzz_rtl", "Modern HarfBuzz RTL (Ren'Py 7.5+ / 8.x)"),
        LEGACY_RESHAPE("legacy_reshape", "Legacy Reshape + BiDi (Ren'Py < 7.5)");

        companion object {
            fun fromString(value: String?): ArabicMode =
                values().find { it.name == value || it.pyValue == value } ?: AUTO
        }
    }

    companion object {
        const val DEFAULT_MODEL = "gemini-2.5-flash"
        val PRESET_MODELS = listOf(
            "gemini-2.5-flash",
            "gemini-2.5-pro",
            "gemini-2.0-flash",
        )

        /**
         * Remove invisible Unicode BiDi/zero-width/control characters, whitespace,
         * surrounding quotes, and accidental prefixes pasted on Arabic Android keyboards.
         */
        fun sanitizeApiKey(raw: String): Pair<String, Int> {
            var removed = 0
            val sb = StringBuilder()
            for (ch in raw) {
                val type = Character.getType(ch)
                if (ch.isWhitespace() ||
                    type == Character.FORMAT.toInt() ||
                    type == Character.CONTROL.toInt() ||
                    type == Character.SPACE_SEPARATOR.toInt() ||
                    type == Character.LINE_SEPARATOR.toInt() ||
                    type == Character.PARAGRAPH_SEPARATOR.toInt()
                ) {
                    removed++
                } else {
                    sb.append(ch)
                }
            }
            var s = sb.toString()
            while (s.length >= 2 && (s.first() == '"' || s.first() == '\'' || s.first() == '`') && s.last() == s.first()) {
                s = s.substring(1, s.length - 1)
                removed += 2
            }
            val prefixes = listOf("Bearer", "GEMINI_API_KEY=", "GOOGLE_API_KEY=", "OPENAI_API_KEY=", "API_KEY=", "KEY=")
            for (p in prefixes) {
                if (s.startsWith(p)) {
                    s = s.removePrefix(p)
                    removed += p.length
                    break
                }
            }
            s = s.trim('"', '\'', '`')
            val ascii = s.filter { it.code in 33..126 }
            removed += s.length - ascii.length
            return ascii to removed
        }

        private const val PREFS_NAME = "RentoolLocalizationPrefs"
        private const val KEY_API_KEY = "gemini_api_key"
        private const val KEY_MODEL = "gemini_model"
        private const val KEY_PROVIDER = "api_provider"
        private const val KEY_CUSTOM_BASE_URL = "custom_api_base_url"
        private const val KEY_BATCH_SIZE = "batch_size"
        private const val KEY_DELAY_MS = "request_delay_ms"
        private const val KEY_RETRIES = "max_retries"
        private const val KEY_OUTPUT_MODE = "output_mode"
        private const val KEY_ARABIC_MODE = "arabic_mode"
        private const val KEY_INJECT_FONT = "inject_font"
        private const val KEY_CUSTOM_FONT = "custom_font_path"
        private const val KEY_AUTO_ACTIVATE = "auto_activate_arabic"
        private const val KEY_TRANSLATE_UI = "translate_ui"
        private const val KEY_TRANSLATE_NAMES = "translate_character_names"
        private const val KEY_GLOSSARY = "glossary"
        private const val KEY_SKIP_TRANSLATION = "skip_translation"
        private const val KEY_CUSTOM_RPA_KEY = "custom_rpa_key"
        private const val KEY_TRY_HARDER = "decompile_try_harder"
        private const val KEY_BACKUP = "backup_originals"
        private const val KEY_REMOVE_RPA = "remove_extracted_rpa"
        private const val KEY_REMOVE_RPYC = "remove_stale_rpyc"

        private fun prefs(context: Context): SharedPreferences =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        fun load(context: Context): LocalizationSettings {
            val p = prefs(context)
            return LocalizationSettings(
                geminiApiKey = sanitizeApiKey(p.getString(KEY_API_KEY, "") ?: "").first,
                geminiModel = p.getString(KEY_MODEL, DEFAULT_MODEL) ?: DEFAULT_MODEL,
                apiProvider = ApiProvider.fromString(p.getString(KEY_PROVIDER, ApiProvider.AUTO.name)),
                customApiBaseUrl = p.getString(KEY_CUSTOM_BASE_URL, "") ?: "",
                batchSize = p.getInt(KEY_BATCH_SIZE, 30).coerceIn(5, 80),
                requestDelayMs = p.getInt(KEY_DELAY_MS, 350).coerceIn(0, 5000),
                maxRetries = p.getInt(KEY_RETRIES, 4).coerceIn(1, 10),
                outputMode = OutputMode.fromString(p.getString(KEY_OUTPUT_MODE, OutputMode.IN_PLACE.name)),
                arabicMode = ArabicMode.fromString(p.getString(KEY_ARABIC_MODE, ArabicMode.AUTO.name)),
                injectFont = p.getBoolean(KEY_INJECT_FONT, true),
                customFontPath = p.getString(KEY_CUSTOM_FONT, "") ?: "",
                autoActivateArabic = p.getBoolean(KEY_AUTO_ACTIVATE, true),
                translateUi = p.getBoolean(KEY_TRANSLATE_UI, true),
                translateCharacterNames = p.getBoolean(KEY_TRANSLATE_NAMES, true),
                glossary = p.getString(KEY_GLOSSARY, "") ?: "",
                skipTranslation = p.getBoolean(KEY_SKIP_TRANSLATION, false),
                customRpaKey = p.getString(KEY_CUSTOM_RPA_KEY, "") ?: "",
                decompileTryHarder = p.getBoolean(KEY_TRY_HARDER, false),
                backupOriginals = p.getBoolean(KEY_BACKUP, true),
                removeExtractedRpa = p.getBoolean(KEY_REMOVE_RPA, true),
                removeStaleRpyc = p.getBoolean(KEY_REMOVE_RPYC, true),
            )
        }

        fun getCustomRpaKey(context: Context): String =
            prefs(context).getString(KEY_CUSTOM_RPA_KEY, "")?.trim() ?: ""

        fun saveCustomRpaKey(context: Context, key: String) {
            prefs(context).edit().putString(KEY_CUSTOM_RPA_KEY, key.trim()).apply()
        }
    }

    fun save(context: Context) {
        val cleanedKey = sanitizeApiKey(geminiApiKey).first
        prefs(context).edit().apply {
            putString(KEY_API_KEY, cleanedKey)
            putString(KEY_MODEL, geminiModel.trim().ifEmpty { DEFAULT_MODEL })
            putString(KEY_PROVIDER, apiProvider.name)
            putString(KEY_CUSTOM_BASE_URL, customApiBaseUrl.trim())
            putInt(KEY_BATCH_SIZE, batchSize.coerceIn(5, 80))
            putInt(KEY_DELAY_MS, requestDelayMs.coerceIn(0, 5000))
            putInt(KEY_RETRIES, maxRetries.coerceIn(1, 10))
            putString(KEY_OUTPUT_MODE, outputMode.name)
            putString(KEY_ARABIC_MODE, arabicMode.name)
            putBoolean(KEY_INJECT_FONT, injectFont)
            putString(KEY_CUSTOM_FONT, customFontPath.trim())
            putBoolean(KEY_AUTO_ACTIVATE, autoActivateArabic)
            putBoolean(KEY_TRANSLATE_UI, translateUi)
            putBoolean(KEY_TRANSLATE_NAMES, translateCharacterNames)
            putString(KEY_GLOSSARY, glossary)
            putBoolean(KEY_SKIP_TRANSLATION, skipTranslation)
            putString(KEY_CUSTOM_RPA_KEY, customRpaKey.trim())
            putBoolean(KEY_TRY_HARDER, decompileTryHarder)
            putBoolean(KEY_BACKUP, backupOriginals)
            putBoolean(KEY_REMOVE_RPA, removeExtractedRpa)
            putBoolean(KEY_REMOVE_RPYC, removeStaleRpyc)
            apply()
        }
    }
}
