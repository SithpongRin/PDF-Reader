package com.sithpong.pdfreader.ai

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.sithpong.pdfreader.R
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Chat with Gemini about one PDF: quick actions (summary, key points, …) and free questions. */
class AiActivity : Activity() {

    private lateinit var prefs: AiPrefs
    private lateinit var list: RecyclerView
    private lateinit var input: EditText
    private lateinit var send: ImageButton
    private lateinit var emptyState: View
    private lateinit var modelLabel: TextView
    private val adapter = ChatAdapter(onRetry = { retry(it) }, onChangeModel = { chooseModel() })
    private val main = Handler(Looper.getMainLooper())

    private lateinit var docUri: Uri
    private var docName = "Document"
    @Volatile private var fileUri: String? = null
    private var busy = false
    private val cancelled = AtomicBoolean(false)
    @Volatile private var activeClient: GeminiClient? = null
    private var fetchingModels = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_ai)
        prefs = AiPrefs(this)
        docUri = Uri.parse(intent.getStringExtra(EXTRA_URI) ?: run { finish(); return })
        docName = intent.getStringExtra(EXTRA_NAME) ?: docName
        textFile = intent.getStringExtra(EXTRA_TEXT_FILE)?.let { java.io.File(it) }

        list = findViewById(R.id.messages)
        input = findViewById(R.id.input)
        send = findViewById(R.id.send)
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) = updateSendButton()
        })
        emptyState = findViewById(R.id.emptyState)
        modelLabel = findViewById(R.id.modelLabel)
        findViewById<TextView>(R.id.docName).text = docName

        list.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        list.adapter = adapter
        adapter.modelLabel = { prefs.label(it) }
        list.itemAnimator = null

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.updatePadding(top = bars.top, left = bars.left, right = bars.right, bottom = maxOf(bars.bottom, ime.bottom))
            insets
        }

        findViewById<View>(R.id.back).setOnClickListener { finish() }
        findViewById<View>(R.id.modelChip).setOnClickListener { chooseModel() }
        findViewById<View>(R.id.addKeyButton).setOnClickListener { AiSettingsActivity.open(this) }
        send.setOnClickListener {
            if (busy) stop() else {
                val q = input.text.toString().trim()
                if (q.isNotEmpty()) ask(q, q, fromInput = true)
            }
        }
        setupAction(R.id.actSummarize, R.drawable.ic_summary, R.string.act_summarize, PROMPT_SUMMARY)
        setupAction(R.id.actKeyPoints, R.drawable.ic_list, R.string.act_key_points, PROMPT_KEY_POINTS)
        setupAction(R.id.actExplain, R.drawable.ic_bulb, R.string.act_explain, PROMPT_EXPLAIN)
        setupAction(R.id.actQuiz, R.drawable.ic_quiz, R.string.act_quiz, PROMPT_QUIZ)
        updateSendButton()
    }

    override fun onResume() {
        super.onResume()
        refreshState()
        prefetch()
    }

    private fun setupAction(id: Int, icon: Int, label: Int, prompt: String) {
        val v = findViewById<View>(id)
        v.findViewById<ImageView>(R.id.actionIcon).setImageResource(icon)
        v.findViewById<TextView>(R.id.actionLabel).setText(label)
        v.setOnClickListener { ask(getString(label), prompt) }
    }

    /** Show "add key" or the quick actions, and the current model. */
    private fun refreshState() {
        val hasKey = SecretStore.has(this)
        // Lists saved by older versions had every model: keep only the best three.
        if (prefs.models.size > 3) prefs.models = GeminiClient.curate(prefs.models, prefs.unavailable)
        if (hasKey && prefs.models.isNotEmpty() && prefs.models.none { it.name == prefs.model }) prefs.model = null
        if (hasKey && prefs.model == null) {
            AiSettingsActivity.defaultModel(prefs.models)?.let { prefs.model = it.name }
        }
        modelLabel.text = if (hasKey) prefs.modelLabel() else getString(R.string.choose_model)
        findViewById<TextView>(R.id.emptyTitle).setText(if (hasKey) R.string.ai_empty_title else R.string.ai_no_key_title)
        findViewById<TextView>(R.id.emptySubtitle).setText(
            when {
                !hasKey -> R.string.ai_no_key_subtitle
                textFile != null -> R.string.ai_empty_subtitle_office
                else -> R.string.ai_empty_subtitle
            }
        )
        findViewById<View>(R.id.addKeyButton).visibility = if (hasKey) View.GONE else View.VISIBLE
        findViewById<View>(R.id.actions).visibility = if (hasKey) View.VISIBLE else View.GONE
        findViewById<View>(R.id.inputBar).visibility = if (hasKey) View.VISIBLE else View.GONE
        emptyState.visibility = if (adapter.messages.isEmpty()) View.VISIBLE else View.GONE
    }

    // ------------------------------------------------------------------ asking

    /** [shown] is what appears in the chat; [prompt] is what Gemini receives. */
    private fun ask(shown: String, prompt: String, fromInput: Boolean = false) {
        if (busy) return
        val key = SecretStore.load(this) ?: return AiSettingsActivity.open(this)
        val model = prefs.model ?: run { chooseModel(); return }
        if (fromInput) input.setText("") // only once we know the question will be sent
        hideKeyboard()
        emptyState.visibility = View.GONE

        // Conversation so far (buildTurns keeps only complete question/answer pairs).
        val turns = buildTurns(adapter.messages.toList(), prompt)
        val user = ChatAdapter.Message(fromUser = true, text = shown).apply { done = true }
        val answer = ChatAdapter.Message(fromUser = false).apply {
            progress = getString(if (fileUri == null && textFile == null) R.string.reading_document else R.string.thinking)
            retryShown = shown
            retryPrompt = prompt
        }
        prompts[user] = prompt
        adapter.messages.add(user)
        adapter.messages.add(answer)
        adapter.notifyItemRangeInserted(adapter.messages.size - 2, 2)
        scrollToEnd()
        setBusy(true)
        cancelled.set(false)

        val client = GeminiClient(key)
        activeClient = client
        thread(name = "gemini-chat") {
            val text = StringBuilder()
            val pending = AtomicBoolean(false)
            val result = runCatching {
                var attempt = 0
                while (true) {
                    try {
                        val uri = ensureUploaded(client)
                        main.post { if (!isDestroyed) { answer.progress = getString(R.string.thinking); update(answer) } }
                        // Chosen model first; if it is out of quota, busy or not available, the
                        // others take over automatically (Pro is never used as a fallback: tiny free quota).
                        val chain = listOf(model) + prefs.models.map { it.name }
                            .filter { it != model && GeminiClient.roleOf(it) != GeminiClient.Role.PRO }
                        for ((i, m) in chain.withIndex()) {
                            try {
                                client.streamChat(m, systemPrompt(), contents(turns, uri), { cancelled.get() }) { piece ->
                                    synchronized(text) { text.append(piece) }
                                    if (pending.compareAndSet(false, true)) {
                                        main.postDelayed({
                                            pending.set(false)
                                            if (!isDestroyed) {
                                                answer.text = synchronized(text) { text.toString() }
                                                update(answer)
                                            }
                                        }, 60)
                                    }
                                }
                                answer.model = m
                                break
                            } catch (e: GeminiClient.ApiException) {
                                val missing = e.code == 404 && e.message?.contains("file", true) != true
                                if (missing) prefs.markUnavailable(m)
                                val switchable = (e.code == 429 || e.code == 503 || missing) &&
                                    synchronized(text) { text.isEmpty() } && !cancelled.get()
                                if (!switchable || i == chain.lastIndex) throw e
                                val next = prefs.label(chain[i + 1])
                                main.post {
                                    if (!isDestroyed) {
                                        answer.progress = getString(R.string.switching_model, next)
                                        update(answer)
                                        refreshState()
                                    }
                                }
                            }
                        }
                        break
                    } catch (e: GeminiClient.ApiException) {
                        // An old upload may have expired (files live 48 h): upload again once.
                        val fileProblem = e.code in listOf(400, 403, 404) && e.message?.contains("file", true) == true
                        if (fileProblem && attempt == 0) {
                            attempt++
                            client.forgetUpload(this, docUri, prefs)
                            fileUri = null
                            // Start the answer over and show that the document is read again.
                            synchronized(text) { text.setLength(0) }
                            main.post {
                                if (!isDestroyed) {
                                    answer.text = ""
                                    answer.progress = getString(R.string.reading_document)
                                    update(answer)
                                }
                            }
                            continue
                        }
                        throw e
                    }
                }
            }
            main.post {
                if (isDestroyed) return@post
                answer.text = synchronized(text) { text.toString() }
                answer.done = true
                answer.progress = null
                result.onFailure { e ->
                    if (!cancelled.get()) {
                        answer.error = GeminiClient.friendlyError(e)
                        answer.quota = e is GeminiClient.ApiException && e.code == 429
                    }
                }
                if (answer.text.isEmpty() && answer.error == null && cancelled.get()) answer.error = "Stopped."
                update(answer)
                setBusy(false)
                if (activeClient === client) activeClient = null
            }
        }
    }

    /** The real prompts behind the chat bubbles (quick actions show a short label). */
    private val prompts = HashMap<ChatAdapter.Message, String>()

    // ------------------------------------------------------------------ upload (once)

    private val uploadLock = Any()
    @Volatile private var prefetchClient: GeminiClient? = null
    private var prefetching = false

    /** Word/Excel: the document's text (Gemini can't read those files directly). Null for PDFs. */
    private var textFile: java.io.File? = null

    /** Uploads the PDF once; a question asked meanwhile simply waits for the same upload. */
    private fun ensureUploaded(client: GeminiClient): String = synchronized(uploadLock) {
        if (textFile != null) return@synchronized TEXT_DOC
        fileUri ?: client.uploadPdf(this, docUri, docName, prefs) { cancelled.get() && client !== prefetchClient }
            .also { fileUri = it }
    }

    /** The document as the first part of the conversation: the uploaded PDF, or the text itself. */
    private fun documentPart(uploaded: String): JSONObject {
        val tf = textFile
        if (tf == null || uploaded != TEXT_DOC) {
            return JSONObject().put("file_data", JSONObject().put("mime_type", "application/pdf").put("file_uri", uploaded))
        }
        val text = runCatching { tf.readText() }.getOrDefault("")
        return JSONObject().put("text", "Content of the document \"$docName\" (converted to plain text; table cells are separated by tabs):\n\n$text")
    }

    /** Start reading the document as soon as the screen opens, so the first answer comes sooner. */
    private fun prefetch() {
        if (textFile != null) return
        if (prefetching || fileUri != null || prefs.model == null) return
        val key = SecretStore.load(this) ?: return
        prefetching = true
        val client = GeminiClient(key)
        prefetchClient = client
        thread(name = "gemini-prefetch") {
            runCatching { ensureUploaded(client) } // errors show up when a question is asked
            main.post { prefetching = false }
        }
    }

    /** Error card buttons. */
    private fun retry(answer: ChatAdapter.Message) {
        if (busy) return
        val i = adapter.messages.indexOf(answer)
        if (i < 1) return
        adapter.messages.removeAt(i)
        adapter.messages.removeAt(i - 1)
        adapter.notifyItemRangeRemoved(i - 1, 2)
        ask(answer.retryShown, answer.retryPrompt)
    }

    private class Turn(val user: Boolean, val text: String)

    private fun buildTurns(history: List<ChatAdapter.Message>, newPrompt: String): List<Turn> {
        val turns = ArrayList<Turn>()
        var i = 0
        while (i < history.size) {
            val m = history[i]
            val next = history.getOrNull(i + 1)
            // Keep only complete question/answer pairs.
            if (m.fromUser && next != null && !next.fromUser && next.done && next.error == null && next.text.isNotEmpty()) {
                turns.add(Turn(true, prompts[m] ?: m.text))
                turns.add(Turn(false, next.text))
                i += 2
            } else i++
        }
        turns.add(Turn(true, newPrompt))
        return turns.takeLast(21) // keep requests small: last 10 exchanges + the new question
    }

    private fun contents(turns: List<Turn>, fileUri: String): JSONArray {
        val arr = JSONArray()
        turns.forEachIndexed { index, t ->
            val parts = JSONArray()
            if (index == 0) parts.put(documentPart(fileUri))
            parts.put(JSONObject().put("text", t.text))
            arr.put(JSONObject().put("role", if (t.user) "user" else "model").put("parts", parts))
        }
        return arr
    }

    private fun systemPrompt(): String {
        val language = when (prefs.language) {
            AiPrefs.Language.KHMER -> "Always answer in Khmer (ភាសាខ្មែរ), even if the question is in another language."
            AiPrefs.Language.ENGLISH -> "Always answer in English."
            AiPrefs.Language.AUTO -> "Answer in the same language as the user's question. " +
                "For the summary, key points, explanation and quiz requests, answer in the main language of the document."
        }
        return "You are a helpful reading assistant. The user is reading the attached document \"$docName\". " +
            "Answer using the document. If something is not in the document, say so briefly and then give your best general answer. " +
            "Be concise: start with the direct answer in the first sentence, and keep it short unless the user asks for detail " +
            "or asks for a summary, explanation or quiz. " +
            "Mention page numbers when it helps. Use clear Markdown: short paragraphs, bullet points, **bold** for key terms. " +
            "Write every mathematical expression in LaTeX: inline as \$...\$ and larger formulas on their own line as \$\$...\$\$. $language"
    }

    // ------------------------------------------------------------------ ui helpers

    private fun update(m: ChatAdapter.Message) {
        val i = adapter.messages.indexOf(m)
        if (i >= 0) adapter.notifyItemChanged(i)
        scrollToEnd()
    }

    private fun scrollToEnd() {
        list.post { if (adapter.itemCount > 0) list.scrollToPosition(adapter.itemCount - 1) }
    }

    private fun setBusy(b: Boolean) {
        busy = b
        send.setImageResource(if (b) R.drawable.ic_stop else R.drawable.ic_arrow_up)
        updateSendButton()
    }

    /** Send looks disabled while the box is empty (Stop is always active). */
    private fun updateSendButton() {
        val active = busy || input.text.isNotBlank()
        send.alpha = if (active) 1f else 0.35f
    }

    private fun stop() {
        cancelled.set(true)
        // Closing the connection also ends a read that is waiting for the first words.
        thread(name = "gemini-stop") { activeClient?.cancel() }
    }

    private fun hideKeyboard() {
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(input.windowToken, 0)
    }

    private fun chooseModel() {
        val key = SecretStore.load(this) ?: return AiSettingsActivity.open(this)
        val models = prefs.models
        if (models.isEmpty()) {
            if (fetchingModels) return
            fetchingModels = true
            modelLabel.text = getString(R.string.key_checking)
            thread(name = "gemini-models") {
                val r = runCatching { GeminiClient.curate(GeminiClient(key).listModels(), prefs.unavailable) }
                runOnUiThread {
                    fetchingModels = false
                    if (isDestroyed || isFinishing) return@runOnUiThread
                    r.onSuccess {
                        prefs.models = it
                        if (prefs.model == null) prefs.model = AiSettingsActivity.defaultModel(it)?.name
                        refreshState()
                        if (it.isNotEmpty()) chooseModel()
                    }.onFailure {
                        refreshState()
                        AlertDialog.Builder(this).setMessage(GeminiClient.friendlyError(it))
                            .setPositiveButton(R.string.ai_settings) { _, _ -> AiSettingsActivity.open(this) }
                            .setNegativeButton(R.string.cancel, null).show()
                    }
                }
            }
            return
        }
        val current = models.indexOfFirst { it.name == prefs.model }
        AlertDialog.Builder(this)
            .setTitle(R.string.choose_model)
            .setSingleChoiceItems(models.map { modelChoice(it) }.toTypedArray(), current) { d, which ->
                prefs.model = models[which].name
                refreshState()
                d.dismiss()
            }
            .setNeutralButton(R.string.ai_settings) { _, _ -> AiSettingsActivity.open(this) }
            .show()
    }

    /** "Gemini 3.8 Flash" + a small grey line saying what it is good for. */
    private fun modelChoice(m: GeminiClient.Model): CharSequence {
        val note = GeminiClient.roleOf(m.name)?.note ?: return m.displayName
        val s = android.text.SpannableStringBuilder(m.displayName).append('\n')
        val start = s.length
        s.append(note)
        s.setSpan(android.text.style.RelativeSizeSpan(0.82f), start, s.length, 0)
        s.setSpan(android.text.style.ForegroundColorSpan(getColor(R.color.text_secondary)), start, s.length, 0)
        return s
    }

    override fun onDestroy() {
        cancelled.set(true)
        main.removeCallbacksAndMessages(null)
        activeClient?.let { c -> thread(name = "gemini-stop") { c.cancel() } }
        prefetchClient?.let { c -> thread(name = "gemini-stop") { c.cancel() } }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URI = "uri"
        const val EXTRA_NAME = "name"
        const val EXTRA_TEXT_FILE = "text_file"
        private const val TEXT_DOC = "text"

        fun open(activity: Activity, uri: String, name: String) {
            activity.startActivity(Intent(activity, AiActivity::class.java).putExtra(EXTRA_URI, uri).putExtra(EXTRA_NAME, name))
        }

        /** Word/Excel: chat about the document's extracted text (in [textFile]). */
        fun openText(activity: Activity, uri: String, name: String, textFile: String) {
            activity.startActivity(
                Intent(activity, AiActivity::class.java)
                    .putExtra(EXTRA_URI, uri).putExtra(EXTRA_NAME, name).putExtra(EXTRA_TEXT_FILE, textFile)
            )
        }

        private const val PROMPT_SUMMARY =
            "Summarize this document. Start with a one-sentence overview, then list the main points as bullets."
        private const val PROMPT_KEY_POINTS =
            "List the most important key points, facts, numbers, names and dates in this document as short bullets."
        private const val PROMPT_EXPLAIN =
            "Explain this document in simple words, as if to a student. Use short paragraphs and an example if helpful."
        private const val PROMPT_QUIZ =
            "Create 5 multiple-choice questions (A–D) that test understanding of this document. Put the answer key at the end."
    }
}
