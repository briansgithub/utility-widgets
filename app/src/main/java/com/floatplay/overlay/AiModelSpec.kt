package com.floatplay.overlay

import android.content.Context
import java.net.URI
import java.util.Locale

enum class AiFamily(val key: String) {
    GEMINI("gemini"),
    ANTIGRAVITY_APP("antigravity_app"),
    ANTIGRAVITY_WEB("antigravity_web"),
}

enum class AiSurface(val family: AiFamily, val displayName: String) {
    GEMINI_APP(AiFamily.GEMINI, "Gemini app"),
    GEMINI_WEB(AiFamily.GEMINI, "Gemini web"),
    ANTIGRAVITY_APP(AiFamily.ANTIGRAVITY_APP, "Antigravity app"),
    ANTIGRAVITY_WEB(AiFamily.ANTIGRAVITY_WEB, "Antigravity web"),
    ANTIGRAVITY_PWA(AiFamily.ANTIGRAVITY_WEB, "Antigravity PWA"),
}

data class AiModelOption(
    val displayName: String,
    val matchKey: String = displayName,
    val supportsThinking: Boolean = true,
    val locked: Boolean = false,
    val thinkingLevels: List<String> = emptyList(),
)

data class AiCatalog(
    val models: List<AiModelOption>,
    val thinkingLevels: List<String>,
    val discoveredAtMs: Long = 0L,
)

data class AiSelectionTarget(
    val model: String,
    val thinking: String,
)

data class AiCurrentState(
    val model: String?,
    val thinking: String?,
    val rawLabel: String,
)

/** Pure parsers & matching helpers for all 5 AI interfaces (JVM-testable). */
object AiModelParsing {
    private val geminiHeaderRegex = Regex(
        """^(?:Open mode picker,\s*currently\s+)?(?:(Gemini)(?:\s+(Auto|Helium|Neon|Carbon|[A-Z][a-z]+))?|(Helium|Neon|Carbon|[A-Z][a-z]+)\s+(Low|Medium|High|Extra(?:\s+High)?|XHigh))$""",
        RegexOption.IGNORE_CASE,
    )

    private val thinkingTokens = setOf("low", "medium", "high", "extra", "extra high", "xhigh")

    private val agyEffortSubtitles = setOf(
        "quickest replies, light thinking",
        "balanced for most tasks",
        "thinks longer on hard problems",
        "thinks even longer on tough problems",
        "higher effort thinks longer before answering.",
    )

    /** Extracts lowercase hostname from full URLs or bare browser address bar text (e.g. `gemini.google.com/app`). */
    fun extractBrowserHost(rawUrl: String?): String? {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return null
        val candidate = if ("://" in trimmed) trimmed else "https://$trimmed"
        val uri = runCatching { URI(candidate) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return null
        if ('.' !in host || host.startsWith('.') || host.contains("..")) return null
        return host
    }

    fun canonicalThinking(raw: String?): String {
        val cleaned = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return when (cleaned) {
            "low" -> "low"
            "medium", "med" -> "medium"
            "high" -> "high"
            "extra", "extra high", "xhigh", "extra_high" -> "extra_high"
            else -> cleaned
        }
    }

    fun thinkingMatches(a: String?, b: String?): Boolean {
        val ca = canonicalThinking(a)
        val cb = canonicalThinking(b)
        return ca.isNotEmpty() && ca == cb
    }

    fun canonicalModel(raw: String?): String {
        val trimmed = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return trimmed.removePrefix("gemini ").trim()
    }

    fun modelMatches(current: String?, target: String?): Boolean {
        val a = current?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val b = target?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (a.isEmpty() || b.isEmpty()) return false
        if (a == b) return true
        // Treat "Neon" and "Gemini Neon" as equivalent, but never conflate "Orchestrator (Neon)" with "Neon".
        if ("orchestrator" in a || "orchestrator" in b) return false
        return canonicalModel(a) == canonicalModel(b)
    }

    /**
     * Reorders model options for the Edge Tree Gemini branch so Neon sits in the center,
     * with Helium directly above Neon, Hydrogen directly above Helium, and Carbon directly below Neon.
     * Remaining models are balanced above and below to keep Neon centered.
     */
    fun orderForEdgeTree(models: List<AiModelOption>): List<AiModelOption> {
        val neon = models.firstOrNull { modelMatches(it.displayName, "Neon") } ?: return models
        val hydrogen = models.firstOrNull { modelMatches(it.displayName, "Hydrogen") }
        val helium = models.firstOrNull { modelMatches(it.displayName, "Helium") }
        val carbon = models.firstOrNull { modelMatches(it.displayName, "Carbon") }

        val coreSet = setOfNotNull(hydrogen, helium, neon, carbon)
        val coreAbove = listOfNotNull(hydrogen, helium)
        val coreBelow = listOfNotNull(carbon)
        val others = models.filter { it !in coreSet }

        val targetNeonIndex = models.size / 2
        val othersAboveCount = (targetNeonIndex - coreAbove.size).coerceIn(0, others.size)
        return buildList(models.size) {
            addAll(others.subList(0, othersAboveCount))
            addAll(coreAbove)
            add(neon)
            addAll(coreBelow)
            addAll(others.subList(othersAboveCount, others.size))
        }
    }

    fun parseGeminiHeader(raw: String?): AiCurrentState? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        val match = geminiHeaderRegex.matchEntire(text) ?: return null
        val geminiPrefix = match.groupValues[1]
        val geminiModel = match.groupValues[2]
        val explicitModel = match.groupValues[3]
        val explicitThinking = match.groupValues[4]
        return when {
            explicitModel.isNotEmpty() -> AiCurrentState(
                model = explicitModel,
                thinking = explicitThinking.ifEmpty { null },
                rawLabel = text,
            )
            geminiPrefix.isNotEmpty() -> {
                val model = geminiModel.ifEmpty { null }
                val thinking = when {
                    model == null -> null
                    model.equals("Auto", ignoreCase = true) -> null
                    else -> "Low"
                }
                AiCurrentState(model = model, thinking = thinking, rawLabel = text)
            }
            else -> null
        }
    }

    fun parseAntigravityWebTrigger(raw: String?): AiCurrentState? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        if (text.equals("No Model Selected", ignoreCase = true)) {
            return AiCurrentState(model = null, thinking = null, rawLabel = text)
        }
        val prefix = "Select model, current:"
        if (!text.startsWith(prefix, ignoreCase = true)) return null
        val body = text.substring(prefix.length).trim()
            .substringBefore(". ")
            .trimEnd('.')
            .trim()
        if (body.isEmpty()) return AiCurrentState(null, null, text)
        return splitModelAndTrailingEffort(body, text)
    }

    fun parseAntigravityAppPill(raw: String?): AiCurrentState? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        // Remove leading "Model:", decorative sparkle prefixes, commas, and trailing quota percentage like "11%".
        val cleaned = text
            .replace(Regex("""^\p{So}+\s*"""), "")
            .replace(Regex("""^Model:\s*""", RegexOption.IGNORE_CASE), "")
            .replace(",", " ")
            .replace(Regex("""\s+\d{1,3}%\s*$"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
        if (cleaned.isEmpty()) return null
        return splitModelAndTrailingEffort(cleaned, text)
    }

    private fun splitModelAndTrailingEffort(body: String, raw: String): AiCurrentState {
        val lower = body.lowercase(Locale.ROOT)
        val suffixPatterns = listOf(
            " extra high" to "Extra High",
            " xhigh" to "Extra High",
            " extra" to "Extra",
            " high" to "High",
            " medium" to "Medium",
            " low" to "Low",
        )
        for ((suffix, label) in suffixPatterns) {
            if (lower.endsWith(suffix)) {
                val modelPart = body.substring(0, body.length - suffix.length).trim()
                if (modelPart.isNotEmpty()) {
                    return AiCurrentState(model = modelPart, thinking = label, rawLabel = raw)
                }
            }
        }
        return AiCurrentState(model = body, thinking = null, rawLabel = raw)
    }

    /**
     * Parses visible text entries from a Gemini popup/menu (both native app & gemini.google.com).
     * Returns extracted models and/or thinking levels if the menu structure is recognized.
     */
    fun scrapeGeminiMenu(entries: List<String>, lockedEntries: Set<String> = emptySet()): Pair<List<AiModelOption>?, List<String>?> {
        val cleaned = entries.map { it.trim() }.filter { it.isNotEmpty() }
        val hasMenuMarker = cleaned.any {
            it.startsWith("Auto", ignoreCase = true) ||
                it.contains("Adapts to your needs", ignoreCase = true) ||
                it.contains("Everyday help", ignoreCase = true) ||
                it.contains("Deeper analysis", ignoreCase = true) ||
                it.equals("Thinking level", ignoreCase = true)
        }
        if (!hasMenuMarker) return null to null

        val models = mutableListOf<AiModelOption>()
        val thinking = mutableListOf<String>()
        val seenModels = mutableSetOf<String>()
        val seenThinking = mutableSetOf<String>()

        fun addModel(name: String, supportsThinking: Boolean = true, locked: Boolean = false) {
            val key = name.lowercase(Locale.ROOT)
            if (key in seenModels) return
            seenModels.add(key)
            models.add(AiModelOption(displayName = name, matchKey = name, supportsThinking = supportsThinking, locked = locked))
        }

        fun addThinking(level: String) {
            val key = canonicalThinking(level)
            if (key in seenThinking) return
            seenThinking.add(key)
            thinking.add(level)
        }

        // Handle combined web text nodes (e.g. "Selected Deeper analysis Neon", "Low Fast and efficient")
        // AND split native Compose text pairs (e.g. "Deeper analysis", "Neon").
        val splitTitleLabels = setOf(
            "everyday help",
            "deeper analysis",
            "code & complex work",
        )

        var inThinkingSection = false
        var i = 0
        while (i < cleaned.size) {
            val raw = cleaned[i]
            val item = raw.removePrefix("Selected ").trim()
            val lower = item.lowercase(Locale.ROOT)
            val isLocked = raw in lockedEntries || item in lockedEntries

            if (lower == "adapts to your needs") {
                i++
                continue
            }

            if (lower.startsWith("thinking level")) {
                inThinkingSection = true
                // Web sometimes combines the whole accordion into one container text; skip combined container.
                i++
                continue
            }

            if (inThinkingSection) {
                when {
                    lower == "low" || lower.startsWith("low ") -> addThinking("Low")
                    lower == "medium" || lower.startsWith("medium ") -> addThinking("Medium")
                    lower == "high" || lower.startsWith("high ") -> addThinking("High")
                    lower == "extra" || lower.startsWith("extra high") || lower == "xhigh" -> addThinking("High")
                }
                i++
                continue
            }

            // Combined web item: "Auto Adapts to your needs", "Everyday help Helium", "Deeper analysis Neon", etc.
            when {
                lower == "auto" || lower.startsWith("auto ") -> {
                    addModel("Auto", supportsThinking = false, locked = isLocked)
                }
                lower.startsWith("everyday help ") -> {
                    val modelName = item.substring("Everyday help ".length).trim()
                    if (modelName.isNotEmpty()) addModel(modelName, supportsThinking = true, locked = isLocked)
                }
                lower.startsWith("deeper analysis ") -> {
                    val modelName = item.substring("Deeper analysis ".length).trim()
                    if (modelName.isNotEmpty()) addModel(modelName, supportsThinking = true, locked = isLocked)
                }
                lower.startsWith("code & complex work ") -> {
                    val modelName = item.substring("Code & complex work ".length).trim()
                    if (modelName.isNotEmpty()) addModel(modelName, supportsThinking = true, locked = isLocked)
                }
                lower in splitTitleLabels -> {
                    // Split pair in native Compose: title node followed by model name node.
                    val next = cleaned.getOrNull(i + 1)?.removePrefix("Selected ")?.trim()
                    if (next != null && !next.equals("Thinking level", ignoreCase = true) &&
                        next.lowercase(Locale.ROOT) !in splitTitleLabels &&
                        next.length in 2..32
                    ) {
                        addModel(next, supportsThinking = true, locked = isLocked || next in lockedEntries)
                        i++
                    }
                }
                // Standalone model name in native popup after skipping subtitle
                lower == "helium" || lower == "neon" || lower == "carbon" -> {
                    addModel(item, supportsThinking = true, locked = isLocked)
                }
            }
            i++
        }

        return models.takeIf { it.isNotEmpty() } to thinking.takeIf { it.isNotEmpty() }
    }

    /** Parses visible text nodes from Antigravity native app `Select model` or `Effort` bottom sheets. */
    fun scrapeAntigravityAppSheet(entries: List<String>): Pair<List<AiModelOption>?, List<String>?> {
        val cleaned = entries.map { it.trim() }.filter { it.isNotEmpty() }
        val isModelSheet = cleaned.any { it.equals("Select model", ignoreCase = true) }
        val isEffortSheet = !isModelSheet && cleaned.any { it.equals("Higher effort thinks longer before answering.", ignoreCase = true) }

        if (isModelSheet) {
            val models = mutableListOf<AiModelOption>()
            val seen = mutableSetOf<String>()
            var hitEffortRow = false
            for (item in cleaned) {
                val lower = item.lowercase(Locale.ROOT)
                if (lower == "effort") {
                    hitEffortRow = true
                    break
                }
                if (lower == "select model" || lower == "close" || lower == "close sheet" ||
                    lower == "drag handle" || lower == "retry" || lower in agyEffortSubtitles ||
                    lower.startsWith("couldn't ") || lower.startsWith("resets ") ||
                    lower.endsWith(".")
                ) continue
                if (Regex("""^\d{1,3}%$""").matches(item)) continue
                if (lower in thinkingTokens) continue
                if (item.length > 48) continue
                if (!isPlausibleAgyModelName(item)) continue
                if (seen.add(lower)) {
                    val supportsThinking = !lower.startsWith("orchestrator")
                    models.add(AiModelOption(displayName = item, matchKey = item, supportsThinking = supportsThinking))
                }
            }
            if (!hitEffortRow && models.size < 2) return null to null
            return models.takeIf { it.isNotEmpty() } to null
        }

        if (isEffortSheet) {
            val levels = mutableListOf<String>()
            val seen = mutableSetOf<String>()
            for (item in cleaned) {
                val lower = item.lowercase(Locale.ROOT)
                if (lower == "close sheet" || lower == "drag handle" || lower == "back") continue
                if (lower in agyEffortSubtitles) continue
                if (lower in setOf("low", "medium", "high", "extra", "extra high", "xhigh")) {
                    if (seen.add(canonicalThinking(item))) levels.add(item)
                }
            }
            return null to levels.takeIf { it.isNotEmpty() }
        }

        return null to null
    }

    /** Parses visible text nodes from Antigravity web / PWA `Model` or `Thinking effort` bottom sheets. */
    fun scrapeAntigravityWebSheet(entries: List<String>): Pair<List<AiModelOption>?, List<String>?> {
        val cleaned = entries.map { it.trim() }.filter { it.isNotEmpty() }
        val effortIdx = cleaned.indexOfFirst { it.equals("Thinking effort", ignoreCase = true) }
        if (effortIdx >= 0) {
            val levels = mutableListOf<String>()
            val seen = mutableSetOf<String>()
            for (idx in (effortIdx + 1) until cleaned.size) {
                val item = cleaned[idx]
                val lower = item.lowercase(Locale.ROOT)
                if (lower.contains("about thinking effort")) continue
                if (lower in setOf("low", "medium", "high", "extra", "extra high", "xhigh")) {
                    if (seen.add(canonicalThinking(item))) levels.add(item)
                }
            }
            return null to levels.takeIf { it.isNotEmpty() }
        }

        val modelIdx = cleaned.indexOfFirst { it.equals("Model", ignoreCase = true) }
        val hasFooter = cleaned.any {
            it.startsWith("View Usage", ignoreCase = true) ||
                it.startsWith("Google AI ", ignoreCase = true) ||
                it.startsWith("Upgrade to ", ignoreCase = true)
        }
        if (modelIdx >= 0 && hasFooter) {
            val models = mutableListOf<AiModelOption>()
            val seen = mutableSetOf<String>()
            for (idx in (modelIdx + 1) until cleaned.size) {
                val item = cleaned[idx]
                val lower = item.lowercase(Locale.ROOT)
                if (lower.startsWith("view usage") || lower.startsWith("google ai ") || lower.startsWith("upgrade to ")) {
                    break
                }
                if (lower == "plugins" || lower == "automations" || lower == "remote control" || lower == "projects") continue
                val parsedName = extractAntigravityWebModelName(item) ?: continue
                if (!isPlausibleAgyModelName(parsedName)) continue
                val key = parsedName.lowercase(Locale.ROOT)
                if (seen.add(key)) {
                    val supportsThinking = !key.startsWith("orchestrator")
                    models.add(AiModelOption(displayName = parsedName, matchKey = parsedName, supportsThinking = supportsThinking))
                }
            }
            return models.takeIf { it.size >= 2 } to null
        }

        return null to null
    }

    /** Strips trailing effort badge, "New" tag, and subtitle copy from Antigravity web model row text. */
    private val agyModelPrefixes = listOf("gemini ", "claude ", "orchestrator", "gpt", "llama", "mistral", "grok", "deepseek", "qwen")

    /** True only for names that look like real model rows (rejects chat titles, banners, buttons). */
    fun isPlausibleAgyModelName(name: String): Boolean {
        val lower = name.trim().lowercase(Locale.ROOT)
        if (lower.isEmpty() || lower.length > 40) return false
        if (lower.endsWith(".") || lower.contains(" script") || lower.contains("quota")) return false
        return agyModelPrefixes.any { lower.startsWith(it) }
    }

    fun extractAntigravityWebModelName(rawRow: String): String? {
        var text = rawRow.trim()
        if (text.isEmpty()) return null
        // Cut off known trailing badges/effort words + any description following them.
        val cutRegex = Regex(
            """\s+(?:Extra\s+High|XHigh|Extra|High|Medium|Low|New)(?:\s+.*)?$""",
            RegexOption.IGNORE_CASE,
        )
        text = cutRegex.replace(text, "").trim()
        if (text.isEmpty() || text.length > 48) return null
        return text
    }

    fun fallbackCatalog(family: AiFamily): AiCatalog = when (family) {
        AiFamily.GEMINI -> AiCatalog(
            models = listOf(
                AiModelOption("Auto", "Auto", supportsThinking = false),
                AiModelOption("Helium", "Helium", supportsThinking = true),
                AiModelOption("Neon", "Neon", supportsThinking = true),
                AiModelOption("Carbon", "Carbon", supportsThinking = true),
            ),
            thinkingLevels = listOf("Low", "Medium", "High"),
        )
        AiFamily.ANTIGRAVITY_APP -> AiCatalog(
            models = listOf(
                AiModelOption("Gemini Neon", "Gemini Neon", supportsThinking = true),
                AiModelOption("Gemini Carbon", "Gemini Carbon", supportsThinking = true),
                AiModelOption("Gemini Helium", "Gemini Helium", supportsThinking = true),
                AiModelOption("Gemini Hydrogen", "Gemini Hydrogen", supportsThinking = true),
                AiModelOption("Orchestrator", "Orchestrator", supportsThinking = false),
                AiModelOption("Claude Opus 5.5", "Claude Opus 5.5", supportsThinking = true),
                AiModelOption("Claude Sonnet 5.5", "Claude Sonnet 5.5", supportsThinking = true),
            ),
            thinkingLevels = listOf("Low", "Medium", "High", "Extra"),
        )
        AiFamily.ANTIGRAVITY_WEB -> AiCatalog(
            models = listOf(
                AiModelOption("Gemini Neon", "Gemini Neon", supportsThinking = true),
                AiModelOption("Gemini Carbon", "Gemini Carbon", supportsThinking = true, thinkingLevels = listOf("Low", "Medium", "High")),
                AiModelOption("Gemini Helium", "Gemini Helium", supportsThinking = true),
                AiModelOption("Gemini Hydrogen", "Gemini Hydrogen", supportsThinking = true),
                AiModelOption("Orchestrator (Neon)", "Orchestrator (Neon)", supportsThinking = false),
                AiModelOption("Orchestrator (Carbon)", "Orchestrator (Carbon)", supportsThinking = false),
                AiModelOption("Claude Opus 5.5", "Claude Opus 5.5", supportsThinking = true),
                AiModelOption("Claude Sonnet 5.5", "Claude Sonnet 5.5", supportsThinking = true),
            ),
            thinkingLevels = listOf("Low", "Medium", "High", "Extra High"),
        )
    }

    fun defaultSelection(family: AiFamily): AiSelectionTarget = when (family) {
        AiFamily.GEMINI -> AiSelectionTarget(model = "Neon", thinking = "High")
        AiFamily.ANTIGRAVITY_APP -> AiSelectionTarget(model = "Gemini Neon", thinking = "High")
        AiFamily.ANTIGRAVITY_WEB -> AiSelectionTarget(model = "Gemini Neon", thinking = "High")
    }

    private fun cleanField(s: String): String = s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim()

    fun serializeCatalog(catalog: AiCatalog): String = buildString {
        append("v2\t").append(catalog.discoveredAtMs).append('\n')
        for (m in catalog.models) {
            append("M\t")
                .append(cleanField(m.displayName)).append('\t')
                .append(cleanField(m.matchKey)).append('\t')
                .append(if (m.supportsThinking) '1' else '0').append('\t')
                .append(if (m.locked) '1' else '0').append('\t')
                .append(m.thinkingLevels.joinToString("|") { cleanField(it) }).append('\n')
        }
        for (lvl in catalog.thinkingLevels) {
            append("L\t").append(cleanField(lvl)).append('\n')
        }
    }

    fun deserializeCatalog(raw: String?): AiCatalog? {
        if (raw.isNullOrBlank()) return null
        val lines = raw.lineSequence().map { it.trimEnd('\r') }.filter { it.isNotEmpty() }.toList()
        if (lines.isEmpty() || !lines.first().startsWith("v2\t")) return null
        val discoveredAtMs = lines.first().substringAfter("v2\t").toLongOrNull() ?: 0L
        val models = mutableListOf<AiModelOption>()
        val levels = mutableListOf<String>()
        for (line in lines.drop(1)) {
            val parts = line.split('\t')
            when (parts.firstOrNull()) {
                "M" -> {
                    val name = parts.getOrNull(1)?.trim().orEmpty()
                    if (name.isEmpty()) continue
                    val matchKey = parts.getOrNull(2)?.trim().orEmpty().ifEmpty { name }
                    val supportsThinking = parts.getOrNull(3) != "0"
                    val locked = parts.getOrNull(4) == "1"
                    val perModelLevels = parts.getOrNull(5)
                        ?.split('|')
                        ?.map { it.trim() }
                        ?.filter { it.isNotEmpty() }
                        .orEmpty()
                    models.add(AiModelOption(name, matchKey, supportsThinking, locked, perModelLevels))
                }
                "L" -> {
                    val lvl = parts.getOrNull(1)?.trim().orEmpty()
                    if (lvl.isNotEmpty()) levels.add(lvl)
                }
            }
        }
        if (models.isEmpty() && levels.isEmpty()) return null
        return AiCatalog(models = models, thinkingLevels = levels, discoveredAtMs = discoveredAtMs)
    }
}

/** SharedPreferences-backed cache for passively discovered catalogs, presets, and auto-apply state. */
object AiModelCatalogStore {
    private const val KEY_AUTO_APPLY = "ai_model_auto_apply"
    private const val KEY_CATALOG_PREFIX = "ai_model_catalog_"
    private const val KEY_DEFAULT_MODEL_PREFIX = "ai_model_default_model_"
    private const val KEY_DEFAULT_THINKING_PREFIX = "ai_model_default_thinking_"

    fun autoApplyEnabled(context: Context): Boolean =
        ToolSettings.prefs(context).getBoolean(KEY_AUTO_APPLY, true)

    fun setAutoApplyEnabled(context: Context, enabled: Boolean) {
        ToolSettings.prefs(context).edit().putBoolean(KEY_AUTO_APPLY, enabled).apply()
    }

    fun defaultTarget(context: Context, family: AiFamily): AiSelectionTarget {
        val fallback = AiModelParsing.defaultSelection(family)
        val prefs = ToolSettings.prefs(context)
        val model = prefs.getString("$KEY_DEFAULT_MODEL_PREFIX${family.key}", null)
            ?.takeIf { it.isNotBlank() } ?: fallback.model
        val thinking = prefs.getString("$KEY_DEFAULT_THINKING_PREFIX${family.key}", null)
            ?.takeIf { it.isNotBlank() } ?: fallback.thinking
        return AiSelectionTarget(model = model, thinking = thinking)
    }

    fun setDefaultTarget(context: Context, family: AiFamily, target: AiSelectionTarget) {
        ToolSettings.prefs(context).edit()
            .putString("$KEY_DEFAULT_MODEL_PREFIX${family.key}", target.model)
            .putString("$KEY_DEFAULT_THINKING_PREFIX${family.key}", target.thinking)
            .apply()
    }

    fun catalog(context: Context, family: AiFamily): AiCatalog {
        val fallback = AiModelParsing.fallbackCatalog(family)
        val raw = ToolSettings.prefs(context).getString("$KEY_CATALOG_PREFIX${family.key}", null)
        val cached = AiModelParsing.deserializeCatalog(raw)?.let { c ->
            if (family == AiFamily.GEMINI) c else {
                val clean = c.models.filter { AiModelParsing.isPlausibleAgyModelName(it.displayName) }
                val sanitized = c.copy(models = if (clean.size >= 2) clean else emptyList())
                if (sanitized.models.isNotEmpty() && sanitized.models != c.models) {
                    ToolSettings.prefs(context).edit()
                        .putString("$KEY_CATALOG_PREFIX${family.key}", AiModelParsing.serializeCatalog(sanitized))
                        .apply()
                }
                sanitized
            }
        } ?: return fallback
        val mergedModels = if (cached.models.isEmpty()) {
            fallback.models
        } else {
            cached.models.map { opt ->
                if (opt.supportsThinking && opt.thinkingLevels.isEmpty()) {
                    val fb = fallback.models.firstOrNull { AiModelParsing.modelMatches(it.displayName, opt.displayName) }
                    if (fb != null && fb.thinkingLevels.isNotEmpty()) opt.copy(thinkingLevels = fb.thinkingLevels) else opt
                } else {
                    opt
                }
            }
        }
        return AiCatalog(
            models = mergedModels,
            thinkingLevels = cached.thinkingLevels.ifEmpty { fallback.thinkingLevels },
            discoveredAtMs = cached.discoveredAtMs,
        )
    }

    fun mergeDiscovered(
        context: Context,
        family: AiFamily,
        models: List<AiModelOption>?,
        thinkingLevels: List<String>?,
        forModelName: String? = null,
        replaceAll: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): AiCatalog {
        val current = catalog(context, family)
        val acceptModels = models != null && (replaceAll || models.size >= 2)
        val acceptThinking = thinkingLevels != null && (replaceAll || thinkingLevels.size >= current.thinkingLevels.size)
        var mergedModels = if (acceptModels) {
            // Preserve previously discovered per-model thinking levels when refreshing the model list.
            models!!.map { fresh ->
                val prev = current.models.firstOrNull { AiModelParsing.modelMatches(it.displayName, fresh.displayName) }
                if (fresh.thinkingLevels.isEmpty() && prev != null && prev.thinkingLevels.isNotEmpty()) {
                    fresh.copy(thinkingLevels = prev.thinkingLevels)
                } else {
                    fresh
                }
            }
        } else {
            current.models
        }
        var perModelUpdated = false
        if (!forModelName.isNullOrBlank() && !thinkingLevels.isNullOrEmpty()) {
            mergedModels = mergedModels.map { opt ->
                if (AiModelParsing.modelMatches(opt.displayName, forModelName) && opt.thinkingLevels != thinkingLevels) {
                    perModelUpdated = true
                    opt.copy(thinkingLevels = thinkingLevels)
                } else {
                    opt
                }
            }
        }
        val mergedThinking = if (acceptThinking) {
            thinkingLevels!!
        } else if (thinkingLevels != null && thinkingLevels.isNotEmpty()) {
            // Preserve superset order so inspecting a model with fewer levels (e.g. Carbon) never drops Extra High.
            val existingCanon = current.thinkingLevels.map { AiModelParsing.canonicalThinking(it) }.toMutableSet()
            val combined = current.thinkingLevels.toMutableList()
            for (lvl in thinkingLevels) {
                if (existingCanon.add(AiModelParsing.canonicalThinking(lvl))) combined.add(lvl)
            }
            combined
        } else {
            current.thinkingLevels
        }
        val changed = acceptModels || acceptThinking || perModelUpdated || mergedThinking != current.thinkingLevels
        val updated = AiCatalog(
            models = mergedModels,
            thinkingLevels = mergedThinking,
            discoveredAtMs = if (changed) nowMs else current.discoveredAtMs,
        )
        if (changed) {
            ToolSettings.prefs(context).edit()
                .putString("$KEY_CATALOG_PREFIX${family.key}", AiModelParsing.serializeCatalog(updated))
                .apply()
        }
        return updated
    }
}
