package com.sithpong.pdfreader.ai

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Minimal client for the Gemini API (generativelanguage.googleapis.com).
 * The API key is sent in a header (never in the URL). All calls are blocking.
 */
class GeminiClient(private val apiKey: String) {

    data class Model(val name: String, val displayName: String, val description: String)

    /** The three kinds of model offered to the user. */
    enum class Role(val note: String) {
        FLASH("Fast and accurate · recommended"),
        LITE("Fastest · most free quota"),
        PRO("Most accurate · small free quota"),
    }

    /** An error from the API, with a message the user can understand. */
    class ApiException(val code: Int, val status: String, message: String) : IOException(message)

    /** The connection in use, so [cancel] can stop a blocked read or upload at once. */
    @Volatile private var active: HttpURLConnection? = null
    @Volatile private var cancelled = false

    /** Stop whatever this client is doing (safe from any thread). */
    fun cancel() {
        cancelled = true
        runCatching { active?.disconnect() }
    }

    // ------------------------------------------------------------------ models

    /** Text models that support generateContent, newest first. */
    fun listModels(): List<Model> {
        val out = ArrayList<Model>()
        var pageToken: String? = null
        do {
            val url = "$BASE/models?pageSize=200" +
                (pageToken?.let { "&pageToken=" + java.net.URLEncoder.encode(it, "UTF-8") } ?: "")
            val json = JSONObject(request("GET", url))
            val arr = json.optJSONArray("models") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val m = arr.getJSONObject(i)
                val name = m.optString("name")
                val methods = m.optJSONArray("supportedGenerationMethods")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()
                if ("generateContent" !in methods) continue
                if (!name.contains("gemini")) continue
                if (EXCLUDE.any { name.contains(it) }) continue
                out.add(Model(name, m.optString("displayName", name.removePrefix("models/")), m.optString("description")))
            }
            pageToken = json.optString("nextPageToken").takeIf { it.isNotEmpty() }
        } while (pageToken != null)
        return out.sortedWith(compareByDescending<Model> { versionOf(it.name) }.thenBy { it.name })
    }

    // ------------------------------------------------------------------ files

    /**
     * Uploads the PDF once (Gemini keeps it 48 h) and returns its file URI. Reuses an earlier
     * upload of the same document while it is still valid.
     */
    fun uploadPdf(context: Context, uri: Uri, displayName: String, prefs: AiPrefs, isCancelled: () -> Boolean): String {
        val size = sizeOf(context, uri)
        val cacheKey = sha1("$uri|$size|${sha1(apiKey)}")
        prefs.cachedUpload(cacheKey)?.let { return it }

        var temp: File? = null
        val stop = { cancelled || isCancelled() }
        try {
            // The upload must send exactly the announced number of bytes. Only a real file's length
            // is exact; content providers may report a stale size, so copy those to a temp file.
            val source: File = if (uri.scheme == "file") File(uri.path!!) else {
                val t = File.createTempFile("ai-", ".pdf", context.cacheDir)
                temp = t
                openStream(context, uri).use { input -> t.outputStream().use { input.copyTo(it) } }
                t
            }
            val length = source.length()
            if (length <= 0) throw IOException("The document is empty")

            // 1. Start a resumable upload.
            val start = connect("POST", "$UPLOAD/files").apply {
                setRequestProperty("X-Goog-Upload-Protocol", "resumable")
                setRequestProperty("X-Goog-Upload-Command", "start")
                setRequestProperty("X-Goog-Upload-Header-Content-Length", length.toString())
                setRequestProperty("X-Goog-Upload-Header-Content-Type", "application/pdf")
                setRequestProperty("Content-Type", "application/json")
                doOutput = true
            }
            val uploadUrl = try {
                val meta = JSONObject().put("file", JSONObject().put("display_name", displayName.take(120))).toString()
                start.outputStream.use { it.write(meta.toByteArray()) }
                checkOk(start)
                start.getHeaderField("X-Goog-Upload-URL") ?: throw IOException("Upload failed")
            } finally {
                start.disconnect()
            }
            if (URL(uploadUrl).protocol != "https") throw IOException("Upload failed")

            // 2. Send the bytes and finalize.
            val up = (URL(uploadUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 20_000
                readTimeout = 120_000
                doOutput = true
                setFixedLengthStreamingMode(length)
                setRequestProperty("X-Goog-Upload-Offset", "0")
                setRequestProperty("X-Goog-Upload-Command", "upload, finalize")
            }
            active = up
            val file = try {
                source.inputStream().use { input ->
                    up.outputStream.use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            if (stop()) throw IOException("Cancelled")
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                        }
                    }
                }
                JSONObject(readBody(up)).getJSONObject("file")
            } finally {
                up.disconnect()
                active = null
            }

            // 3. Wait until Gemini has processed it (must be ACTIVE before it can be used).
            var state = file.optString("state")
            val name = file.getString("name")
            var waited = 0
            while (state == "PROCESSING" && waited < 90) {
                if (stop()) throw IOException("Cancelled")
                Thread.sleep(1500)
                waited++
                state = JSONObject(request("GET", "$BASE/$name")).optString("state")
            }
            if (state == "FAILED") throw ApiException(0, "FAILED", "Gemini could not read this PDF.")
            if (state.isNotEmpty() && state != "ACTIVE") throw ApiException(0, state, "Gemini is still reading this PDF. Please try again in a minute.")
            val fileUri = file.getString("uri")
            prefs.cacheUpload(cacheKey, fileUri)
            return fileUri
        } finally {
            temp?.delete()
        }
    }

    fun forgetUpload(context: Context, uri: Uri, prefs: AiPrefs) {
        prefs.forgetUpload(sha1("$uri|${sizeOf(context, uri)}|${sha1(apiKey)}"))
    }

    // ------------------------------------------------------------------ chat

    /**
     * Streams an answer. [contents] is the whole conversation in Gemini format.
     * [onText] receives each new piece of text. Returns the full answer.
     */
    fun streamChat(
        model: String,
        system: String,
        contents: JSONArray,
        isCancelled: () -> Boolean,
        onText: (String) -> Unit,
    ): String {
        // Ask the model to think as little as possible: answers start much sooner. Models that
        // don't accept a setting reply 400; then try the next one, and finally none at all.
        // What worked is remembered, so later questions don't pay for the rejected tries.
        val options: List<JSONObject?> = workingThinking[model]?.let { listOf(it.takeIf { c -> c !== NO_THINKING_CONFIG }) }
            ?: (fastThinking(model) + listOf(null))
        for ((i, thinking) in options.withIndex()) {
            try {
                val answer = streamOnce(model, system, contents, thinking, isCancelled, onText)
                workingThinking[model] = thinking ?: NO_THINKING_CONFIG
                return answer
            } catch (e: ApiException) {
                val rejected = e.code == 400 && e.message?.contains("think", ignoreCase = true) == true
                if (rejected) workingThinking.remove(model)
                if (!rejected || i == options.lastIndex) throw e
            }
        }
        throw IllegalStateException("unreachable")
    }

    private fun streamOnce(
        model: String,
        system: String,
        contents: JSONArray,
        thinking: JSONObject?,
        isCancelled: () -> Boolean,
        onText: (String) -> Unit,
    ): String {
        val config = JSONObject().put("temperature", 0.4)
        if (thinking != null) config.put("thinkingConfig", thinking)
        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("contents", contents)
            .put("generationConfig", config)
        val conn = connect("POST", "$BASE/$model:streamGenerateContent?alt=sse").apply {
            setRequestProperty("Content-Type", "application/json")
            readTimeout = 180_000
            doOutput = true
        }
        val stop = { cancelled || isCancelled() }
        active = conn
        val full = StringBuilder()
        var blocked: String? = null
        try {
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            checkOk(conn)
            conn.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (stop()) break
                    if (!line.startsWith("data:")) continue
                    val json = runCatching { JSONObject(line.removePrefix("data:").trim()) }.getOrNull() ?: continue
                    json.optJSONObject("error")?.let { throw ApiException(it.optInt("code"), it.optString("status"), it.optString("message")) }
                    // The question itself was blocked: no candidates at all.
                    json.optJSONObject("promptFeedback")?.optString("blockReason")?.takeIf { it.isNotEmpty() }?.let { blocked = it }
                    val cand = json.optJSONArray("candidates")?.optJSONObject(0) ?: continue
                    val parts = cand.optJSONObject("content")?.optJSONArray("parts") ?: JSONArray()
                    for (i in 0 until parts.length()) {
                        val p = parts.getJSONObject(i)
                        if (p.optBoolean("thought")) continue
                        val t = p.optString("text")
                        if (t.isNotEmpty()) {
                            full.append(t)
                            onText(t)
                        }
                    }
                    val reason = cand.optString("finishReason")
                    if (reason in BLOCK_REASONS) blocked = reason
                }
            }
        } catch (e: IOException) {
            if (stop()) return full.toString() // Stop pressed: the disconnect ends the read
            throw e
        } finally {
            conn.disconnect()
            active = null
        }
        if (full.isEmpty() && !stop()) {
            throw if (blocked != null) ApiException(0, blocked!!, "Gemini declined to answer this ($blocked). Try asking differently.")
            else ApiException(0, "EMPTY", "Gemini returned no answer. Please try again.")
        }
        return full.toString()
    }

    // ------------------------------------------------------------------ http

    private fun connect(method: String, url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 20_000
            readTimeout = 60_000
            setRequestProperty("x-goog-api-key", apiKey)
        }

    private fun request(method: String, url: String): String {
        val c = connect(method, url)
        try {
            return readBody(c)
        } finally {
            c.disconnect()
        }
    }

    private fun readBody(c: HttpURLConnection): String {
        checkOk(c)
        return c.inputStream.bufferedReader().use { it.readText() }
    }

    private fun checkOk(c: HttpURLConnection) {
        val code = c.responseCode
        if (code in 200..299) return
        val text = runCatching { c.errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull() ?: ""
        val err = runCatching { JSONObject(text).getJSONObject("error") }.getOrNull()
        throw ApiException(code, err?.optString("status") ?: "", err?.optString("message") ?: "HTTP $code")
    }

    companion object {
        private const val BASE = "https://generativelanguage.googleapis.com/v1beta"
        private const val UPLOAD = "https://generativelanguage.googleapis.com/upload/v1beta"
        private val BLOCK_REASONS = setOf("SAFETY", "PROHIBITED_CONTENT", "RECITATION", "BLOCKLIST", "SPII", "OTHER")
        private val EXCLUDE = listOf("embedding", "aqa", "tts", "image-generation", "-image", "imagen", "live", "audio", "robotics")

        fun roleOf(name: String): Role? = when {
            name.contains("flash-lite") -> Role.LITE
            name.contains("flash") -> Role.FLASH
            name.contains("pro") -> Role.PRO
            else -> null
        }

        /**
         * From everything the API lists, keep only the newest Flash, Flash-Lite and Pro.
         * Stable models are preferred: preview/experimental ones are often not available on
         * free keys. Order: Flash, Flash-Lite, Pro.
         */
        fun curate(all: List<Model>, unavailable: Set<String> = emptySet()): List<Model> {
            val usable = all.filter { it.name !in unavailable && roleOf(it.name) != null && versionOf(it.name) >= 2.0 }
            fun unstable(n: String) = n.contains("preview") || n.contains("exp") || n.contains("latest")
            return Role.entries.mapNotNull { role ->
                val family = usable.filter { roleOf(it.name) == role }
                val pool = family.filter { !unstable(it.name) }.ifEmpty { family }
                // Newest version; among equals the plain name (no "-001" style suffix).
                pool.sortedWith(compareByDescending<Model> { versionOf(it.name) }.thenBy { it.name.length }).firstOrNull()
            }
        }

        /** Thinking setting that worked per model, so a rejected one isn't sent again. */
        private val workingThinking = java.util.concurrent.ConcurrentHashMap<String, JSONObject>()
        private val NO_THINKING_CONFIG = JSONObject() // stands for "send none" (the map can't hold null)

        /**
         * Fastest thinking settings to try, best first. Gemini 3+ Flash / Flash-Lite: "minimal"
         * (almost no thinking), else "low"; Pro only allows "low". 2.5 uses a token budget
         * (Flash can turn thinking off, Pro needs at least 128). Older models: none.
         */
        fun fastThinking(model: String): List<JSONObject> {
            val v = versionOf(model)
            val pro = model.contains("pro")
            return when {
                v >= 3.0 && !pro -> listOf(JSONObject().put("thinkingLevel", "minimal"), JSONObject().put("thinkingLevel", "low"))
                v >= 3.0 -> listOf(JSONObject().put("thinkingLevel", "low"))
                v >= 2.5 && pro -> listOf(JSONObject().put("thinkingBudget", 128))
                v >= 2.5 -> listOf(JSONObject().put("thinkingBudget", 0))
                else -> emptyList()
            }
        }

        /** "models/gemini-2.5-flash" -> 2.5 for sorting. */
        private fun versionOf(name: String): Double =
            Regex("""gemini-(\d+(?:\.\d+)?)""").find(name)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0

        fun sizeOf(context: Context, uri: Uri): Long {
            if (uri.scheme == "file") return uri.path?.let { File(it).length() } ?: -1
            return try {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
                    if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else -1L
                } ?: -1L
            } catch (_: Exception) {
                -1L
            }
        }

        private fun openStream(context: Context, uri: Uri): InputStream =
            if (uri.scheme == "file") File(uri.path!!).inputStream()
            else context.contentResolver.openInputStream(uri) ?: throw IOException("Cannot read the document")

        fun sha1(s: String): String =
            MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

        /** Turns any error into one short sentence for the user. */
        fun friendlyError(e: Throwable): String = when {
            e is ApiException && e.message?.contains("API key", ignoreCase = true) == true ->
                "Your API key is not valid. Check it in AI settings."
            e is ApiException && e.code == 429 ->
                "Gemini quota reached for this model. Wait a minute or choose another model."
            e is ApiException && e.code == 404 -> "This model is not available. Choose another model."
            e is ApiException && e.code == 403 -> "Your API key is not allowed to use this. Check it in Google AI Studio."
            e is ApiException && e.code == 413 -> "This PDF is too large for Gemini."
            e is ApiException && e.code in 500..599 -> "Gemini is busy right now. Please try again."
            e is ApiException -> e.message ?: "Gemini error."
            e is java.net.UnknownHostException || e is java.net.SocketTimeoutException || e is java.net.ConnectException ->
                "No internet connection."
            else -> e.message ?: "Something went wrong."
        }
    }
}
