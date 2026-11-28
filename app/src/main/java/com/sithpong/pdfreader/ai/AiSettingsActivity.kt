package com.sithpong.pdfreader.ai

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.sithpong.pdfreader.R
import kotlin.concurrent.thread

/** Gemini API key, model choice and answer language. */
class AiSettingsActivity : Activity() {

    private lateinit var prefs: AiPrefs
    private lateinit var keyInput: EditText
    private lateinit var keyStatus: TextView
    private lateinit var modelList: LinearLayout
    private lateinit var modelsEmpty: TextView
    private lateinit var modelsLoading: View
    private var keyVisible = false
    /** Increases on every save/remove/load; answers from an older request are ignored. */
    private var loadToken = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_ai_settings)
        prefs = AiPrefs(this)

        keyInput = findViewById(R.id.keyInput)
        keyStatus = findViewById(R.id.keyStatus)
        modelList = findViewById(R.id.modelList)
        modelsEmpty = findViewById(R.id.modelsEmpty)
        modelsLoading = findViewById(R.id.modelsLoading)

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.updatePadding(top = bars.top, bottom = bars.bottom, left = bars.left, right = bars.right)
            insets
        }

        findViewById<View>(R.id.back).setOnClickListener { finish() }
        findViewById<View>(R.id.toggleKey).setOnClickListener { toggleKeyVisibility() }
        findViewById<View>(R.id.saveKey).setOnClickListener { saveKey() }
        findViewById<View>(R.id.removeKey).setOnClickListener { removeKey() }
        findViewById<View>(R.id.refreshModels).setOnClickListener { loadModels(showStatus = true) }
        findViewById<View>(R.id.getKey).setOnClickListener {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/apikey"))) }
        }

        SecretStore.load(this)?.let {
            keyInput.setText(it)
            findViewById<View>(R.id.removeKey).visibility = View.VISIBLE
        }
        buildLanguageTabs()
        showModels(prefs.models)
        if (SecretStore.has(this) && prefs.models.isEmpty()) loadModels(showStatus = true)
    }

    private fun toggleKeyVisibility() {
        keyVisible = !keyVisible
        keyInput.inputType = InputType.TYPE_CLASS_TEXT or
            (if (keyVisible) InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD else InputType.TYPE_TEXT_VARIATION_PASSWORD)
        keyInput.setSelection(keyInput.text.length)
    }

    private fun saveKey() {
        val key = keyInput.text.toString().trim()
        if (key.isEmpty()) {
            status(getString(R.string.key_empty), ok = false)
            return
        }
        SecretStore.save(this, key)
        prefs.clearUploads() // uploads belong to the old key
        findViewById<View>(R.id.removeKey).visibility = View.VISIBLE
        loadModels(showStatus = true)
    }

    private fun removeKey() {
        loadToken++ // drop any model list still loading for the old key
        modelsLoading.visibility = View.GONE
        SecretStore.clear(this)
        prefs.clearUploads()
        prefs.models = emptyList()
        prefs.model = null
        keyInput.setText("")
        findViewById<View>(R.id.removeKey).visibility = View.GONE
        status("", ok = false)
        showModels(emptyList())
    }

    private fun loadModels(showStatus: Boolean) {
        val key = SecretStore.load(this) ?: run {
            status(getString(R.string.key_empty), ok = false)
            return
        }
        val token = ++loadToken
        modelsLoading.visibility = View.VISIBLE
        if (showStatus) status(getString(R.string.key_checking), ok = false)
        thread(name = "gemini-models") {
            // Only the best three (Flash, Flash-Lite, Pro); models that failed before stay hidden.
            val result = runCatching { GeminiClient.curate(GeminiClient(key).listModels(), prefs.unavailable) }
            runOnUiThread {
                if (isDestroyed || token != loadToken) return@runOnUiThread
                modelsLoading.visibility = View.GONE
                result.onSuccess { models ->
                    prefs.models = models
                    if (prefs.model == null || models.none { it.name == prefs.model }) {
                        prefs.model = defaultModel(models)?.name
                    }
                    status(getString(R.string.key_ok, models.size), ok = true)
                    showModels(models)
                }.onFailure {
                    status(GeminiClient.friendlyError(it), ok = false)
                }
            }
        }
    }

    private fun status(text: String, ok: Boolean) {
        keyStatus.text = text
        keyStatus.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        keyStatus.setTextColor(getColor(if (ok) R.color.ok else R.color.text_secondary))
        keyStatus.setCompoundDrawablesRelativeWithIntrinsicBounds(if (ok) R.drawable.ic_check else 0, 0, 0, 0)
    }

    private fun showModels(models: List<GeminiClient.Model>) {
        modelList.removeAllViews()
        modelsEmpty.visibility = if (models.isEmpty()) View.VISIBLE else View.GONE
        val inflater = LayoutInflater.from(this)
        for (m in models) {
            val row = inflater.inflate(R.layout.item_model, modelList, false)
            row.findViewById<TextView>(R.id.modelName).text = m.displayName
            row.findViewById<TextView>(R.id.modelId).text = GeminiClient.roleOf(m.name)?.note ?: m.name.removePrefix("models/")
            row.findViewById<ImageView>(R.id.modelCheck).visibility =
                if (m.name == prefs.model) View.VISIBLE else View.INVISIBLE
            row.setOnClickListener {
                prefs.model = m.name
                showModels(models)
            }
            modelList.addView(row)
        }
    }

    private fun buildLanguageTabs() {
        val tabs = findViewById<LinearLayout>(R.id.langTabs)
        tabs.removeAllViews()
        for (lang in AiPrefs.Language.entries) {
            val selected = prefs.language == lang
            val tv = TextView(this).apply {
                text = lang.label
                textSize = 15f
                gravity = android.view.Gravity.CENTER
                setTextColor(getColor(if (selected) R.color.text else R.color.text_secondary))
                paint.isFakeBoldText = selected
                setBackgroundResource(if (selected) R.drawable.bg_tab_selected else 0)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                setOnClickListener {
                    prefs.language = lang
                    buildLanguageTabs()
                }
            }
            tabs.addView(tv)
        }
    }

    companion object {
        /** Prefer a fast, capable default: the newest "flash" model that is not "lite"/preview. */
        /** Flash is the best default: fast, accurate and a fair free quota. */
        fun defaultModel(models: List<GeminiClient.Model>): GeminiClient.Model? =
            models.firstOrNull { GeminiClient.roleOf(it.name) == GeminiClient.Role.FLASH } ?: models.firstOrNull()

        fun open(activity: Activity) {
            activity.startActivity(Intent(activity, AiSettingsActivity::class.java))
        }
    }
}
