package com.sithpong.pdfreader.ai

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** AI settings: chosen model, answer language, cached model list and uploaded-file cache. */
class AiPrefs(context: Context) {

    enum class Language(val label: String) { AUTO("Auto"), KHMER("ខ្មែរ"), ENGLISH("English") }

    private val prefs = context.applicationContext.getSharedPreferences("ai", Context.MODE_PRIVATE)

    /** Full model name, e.g. "models/gemini-2.5-flash". */
    var model: String?
        get() = prefs.getString("model", null)
        set(v) = prefs.edit().putString("model", v).apply()

    var language: Language
        get() = Language.entries.firstOrNull { it.name == prefs.getString("lang", null) } ?: Language.AUTO
        set(v) = prefs.edit().putString("lang", v.name).apply()

    var models: List<GeminiClient.Model>
        get() {
            val arr = JSONArray(prefs.getString("models", "[]"))
            return (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                GeminiClient.Model(o.getString("name"), o.optString("display"), o.optString("desc"))
            }
        }
        set(list) {
            val arr = JSONArray()
            list.forEach { arr.put(JSONObject().put("name", it.name).put("display", it.displayName).put("desc", it.description)) }
            prefs.edit().putString("models", arr.toString()).apply()
        }

    /** Short label for the current model, e.g. "Gemini 2.5 Flash". */
    fun modelLabel(): String = model?.let { label(it) } ?: "Choose model"

    fun label(name: String): String =
        models.firstOrNull { it.name == name }?.displayName?.takeIf { it.isNotBlank() } ?: name.removePrefix("models/")

    /** Models the API said don't exist / aren't allowed for this key: hidden from now on. */
    var unavailable: Set<String>
        get() = prefs.getStringSet("unavailable_models", emptySet()) ?: emptySet()
        set(v) = prefs.edit().putStringSet("unavailable_models", v).apply()

    fun markUnavailable(name: String) {
        unavailable = unavailable + name
        models = models.filter { it.name != name }
        if (model == name) model = models.firstOrNull()?.name
    }

    // ---------------- uploaded file cache (Gemini keeps files for 48 h) ----------------

    fun cachedUpload(key: String): String? {
        val o = prefs.getString("up_$key", null)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
        val uri = o.optString("uri").takeIf { it.isNotEmpty() }
        if (uri == null || o.optLong("expires") <= System.currentTimeMillis()) {
            forgetUpload(key)
            return null
        }
        return uri
    }

    fun cacheUpload(key: String, uri: String) {
        val now = System.currentTimeMillis()
        val e = prefs.edit()
        // Drop expired entries so the file doesn't grow forever.
        prefs.all.forEach { (k, v) ->
            if (k.startsWith("up_") && (runCatching { JSONObject(v as String).optLong("expires") }.getOrDefault(0L) <= now)) e.remove(k)
        }
        e.putString("up_$key", JSONObject().put("uri", uri).put("expires", now + 44 * 60 * 60 * 1000L).toString())
        e.apply()
    }

    fun forgetUpload(key: String) = prefs.edit().remove("up_$key").apply()

    fun clearUploads() {
        val e = prefs.edit()
        prefs.all.keys.filter { it.startsWith("up_") }.forEach { e.remove(it) }
        e.apply()
    }
}
