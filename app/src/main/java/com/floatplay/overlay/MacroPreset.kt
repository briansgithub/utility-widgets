package com.floatplay.overlay

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.UUID

internal data class MacroSelector(
    val id: String = "",
    val role: String = "",
    val label: String = "",
    val parentId: String = "",
) {
    val identifiable get() = id.isNotEmpty() || label.isNotEmpty()
    val name get() = label.ifEmpty { id.substringAfterLast('/') }.ifEmpty { role.substringAfterLast('.') }

    fun matches(candidate: MacroSelector): Boolean =
        (identifiable || role.isNotEmpty()) && (id.isEmpty() || id == candidate.id) &&
            (role.isEmpty() || role == candidate.role) &&
            (label.isEmpty() || label == candidate.label) &&
            (parentId.isEmpty() || parentId == candidate.parentId)
}

internal enum class MacroAction(val display: String) {
    TAP("Tap"), HOLD("Long press"), UP("Scroll up"), DOWN("Scroll down"),
    LEFT("Scroll left"), RIGHT("Scroll right"), GESTURE("Gesture"),
}

internal data class MacroPoint(val x: Float, val y: Float)
internal data class MacroStroke(val points: List<MacroPoint>, val durationMs: Long)

internal data class MacroStep(
    val action: MacroAction,
    val target: MacroSelector,
    val insideItem: Boolean = false,
    val pane: MacroSelector? = null,
    val stroke: MacroStroke? = null,
    val useItem: Boolean = false,
) {
    val summary get() = "${action.display} · ${target.name}"
}

internal data class MacroScope(val app: String, val origin: String? = null, val browser: Boolean = false) {
    fun matchesAutomatically(current: MacroScope): Boolean = when {
        !browser -> app == current.app
        origin != null -> current.browser && origin == current.origin
        else -> false
    }

    fun canChoose(current: MacroScope): Boolean =
        browser && current.browser && app == current.app && (origin == null || current.origin == null)
}

internal data class MacroItem(
    val shape: MacroSelector,
    val title: String,
    val details: List<String>,
    val persistentId: String? = null,
) {
    fun matches(candidate: MacroItem): Boolean =
        shape == candidate.shape && if (persistentId != null) {
            persistentId == candidate.persistentId && title == candidate.title
        } else {
            title == candidate.title && details == candidate.details
        }
}

internal data class MacroRecording(
    val scope: MacroScope,
    val steps: List<MacroStep>,
    val itemShape: MacroSelector? = null,
    val list: MacroSelector? = null,
    val itemDepth: Int? = null,
)

internal data class MacroPreset(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val recordings: List<MacroRecording>,
) {
    fun automatic(scope: MacroScope): MacroRecording? {
        val usable = recordings.filter { it.scope.matchesAutomatically(scope) }
        return usable.singleOrNull { it.scope.app == scope.app } ?: usable.singleOrNull()
    }

    fun withRecording(recording: MacroRecording): MacroPreset =
        copy(recordings = recordings.filterNot { it.scope == recording.scope } + recording)
}

internal data class MacroSnippet(val name: String, val text: String)

internal data class MacroInsertion(val text: String, val caret: Int, val appended: Boolean)

internal fun insertMacroSnippet(original: String, start: Int, end: Int, snippet: String): MacroInsertion {
    val selectionKnown = start in 0..original.length && end in 0..original.length
    val first = if (selectionKnown) minOf(start, end) else original.length
    val last = if (selectionKnown) maxOf(start, end) else original.length
    return MacroInsertion(original.replaceRange(first, last, snippet), first + snippet.length,
        appended = original.isNotEmpty() && !selectionKnown)
}

internal fun macroWebOrigin(address: String): String? {
    val raw = address.trim()
    if ("://" !in raw || raw.any { it.isWhitespace() }) return null
    val uri = runCatching { URI(raw) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase()
    val host = uri.host?.lowercase() ?: return null
    if (uri.userInfo != null || scheme !in listOf("http", "https") || '.' !in host) return null
    val port = uri.port.takeIf { it != -1 && !(scheme == "https" && it == 443) && !(scheme == "http" && it == 80) }
    return "$scheme://$host" + (port?.let { ":$it" } ?: "")
}

internal class MacroStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "macro_presets.json"))
    private val snippetsFile = AtomicFile(File(context.noBackupFilesDir, "macro_snippets.json"))
    private val prefs = ToolSettings.prefs(context)

    fun load(): List<MacroPreset> {
        if (!file.baseFile.exists()) return emptyList()
        val root = JSONObject(file.readFully().decodeToString())
        if (root.getInt("version") != 1) throw IOException("Unsupported macro preset version")
        return root.getJSONArray("presets").mapObjects { preset ->
            MacroPreset(preset.getString("id"), preset.getString("name"),
                preset.getJSONArray("recordings").mapObjects(::decodeRecording))
        }
    }

    fun save(presets: List<MacroPreset>) {
        val root = JSONObject().put("version", 1).put("presets", JSONArray(presets.map { preset ->
            JSONObject().put("id", preset.id).put("name", preset.name)
                .put("recordings", JSONArray(preset.recordings.map(::encodeRecording)))
        }))
        write(file, root)
    }

    fun loadSnippets(): List<MacroSnippet> {
        if (!snippetsFile.baseFile.exists()) return listOf(MacroSnippet("Phased plan",
            "Please develop the plan in a phased approach. When the plan is ready, we will proceed with phase 1"))
        val root = JSONObject(snippetsFile.readFully().decodeToString())
        if (root.getInt("version") != 1) throw IOException("Unsupported macro snippets version")
        return root.getJSONArray("snippets").mapObjects { MacroSnippet(it.getString("name"), it.getString("text")) }
    }

    fun saveSnippets(snippets: List<MacroSnippet>) {
        val root = JSONObject().put("version", 1).put("snippets", JSONArray(snippets.map {
            JSONObject().put("name", it.name).put("text", it.text)
        }))
        write(snippetsFile, root)
        prefs.edit().putLong(SNIPPETS_REVISION, prefs.getLong(SNIPPETS_REVISION, 0L) + 1L).apply()
    }

    companion object {
        const val SNIPPETS_REVISION = "snippets_revision"
    }

    private fun write(destination: AtomicFile, root: JSONObject) {
        val output = destination.startWrite()
        try {
            output.write(root.toString().encodeToByteArray())
            destination.finishWrite(output)
        } catch (error: IOException) {
            destination.failWrite(output)
            throw error
        }
    }

    private fun encodeRecording(recording: MacroRecording) = JSONObject().apply {
        put("app", recording.scope.app)
        put("origin", recording.scope.origin)
        put("browser", recording.scope.browser)
        put("item", recording.itemShape?.let(::encodeSelector))
        put("list", recording.list?.let(::encodeSelector))
        put("itemDepth", recording.itemDepth)
        put("steps", JSONArray(recording.steps.map { step ->
            JSONObject().apply {
                put("action", step.action.name)
                put("target", encodeSelector(step.target))
                put("insideItem", step.insideItem)
                put("useItem", step.useItem)
                put("pane", step.pane?.let(::encodeSelector))
                step.stroke?.let { stroke ->
                    put("duration", stroke.durationMs)
                    put("points", JSONArray(stroke.points.map { point ->
                        JSONObject().put("x", point.x.toDouble()).put("y", point.y.toDouble())
                    }))
                }
            }
        }))
    }

    private fun decodeRecording(value: JSONObject) = MacroRecording(
        MacroScope(value.getString("app"), value.optString("origin").ifEmpty { null }, value.optBoolean("browser")),
        value.getJSONArray("steps").mapObjects { step ->
            MacroStep(
                MacroAction.valueOf(step.getString("action")), decodeSelector(step.getJSONObject("target")),
                step.optBoolean("insideItem"), step.optJSONObject("pane")?.let(::decodeSelector),
                step.optJSONArray("points")?.let { points ->
                    MacroStroke(points.mapObjects { MacroPoint(it.getDouble("x").toFloat(), it.getDouble("y").toFloat()) },
                        step.getLong("duration"))
                },
                step.optBoolean("useItem"),
            )
        },
        value.optJSONObject("item")?.let(::decodeSelector),
        value.optJSONObject("list")?.let(::decodeSelector),
        value.optInt("itemDepth", -1).takeIf { it >= 0 },
    )

    private fun encodeSelector(selector: MacroSelector) = JSONObject()
        .put("id", selector.id).put("role", selector.role)
        .put("label", selector.label).put("parent", selector.parentId)

    private fun decodeSelector(value: JSONObject) =
        MacroSelector(value.optString("id"), value.optString("role"), value.optString("label"), value.optString("parent"))

    private fun <T> JSONArray.mapObjects(transform: (JSONObject) -> T): List<T> =
        List(length()) { transform(getJSONObject(it)) }
}
