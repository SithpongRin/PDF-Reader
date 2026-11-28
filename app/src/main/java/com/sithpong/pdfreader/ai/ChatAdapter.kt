package com.sithpong.pdfreader.ai

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.RecyclerView
import com.sithpong.pdfreader.R

/** Chat bubbles: the user's questions on the right, Gemini's answers (Markdown) on the left. */
class ChatAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    class Message(val fromUser: Boolean, var text: String = "") {
        var progress: String? = null   // "Reading the document…", "Thinking…"
        var error: String? = null
        var done = false
    }

    val messages = ArrayList<Message>()

    override fun getItemViewType(position: Int) = if (messages[position].fromUser) 0 else 1
    override fun getItemCount() = messages.size

    class UserHolder(v: View) : RecyclerView.ViewHolder(v) {
        val text: TextView = v.findViewById(R.id.text)
    }

    class AiHolder(v: View) : RecyclerView.ViewHolder(v) {
        val progressRow: View = v.findViewById(R.id.progressRow)
        val progressText: TextView = v.findViewById(R.id.progressText)
        val text: TextView = v.findViewById(R.id.text)
        val error: TextView = v.findViewById(R.id.error)
        val copy: View = v.findViewById(R.id.copy)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inf = LayoutInflater.from(parent.context)
        return if (viewType == 0) UserHolder(inf.inflate(R.layout.item_chat_user, parent, false))
        else AiHolder(inf.inflate(R.layout.item_chat_ai, parent, false))
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val m = messages[position]
        if (holder is UserHolder) {
            holder.text.text = m.text
            return
        }
        val h = holder as AiHolder
        val ctx = h.itemView.context
        h.progressRow.visibility = if (m.progress != null && m.text.isEmpty() && m.error == null) View.VISIBLE else View.GONE
        h.progressText.text = m.progress ?: ""
        h.text.visibility = if (m.text.isNotEmpty()) View.VISIBLE else View.GONE
        h.text.text = Markdown.render(m.text, ctx.getColor(R.color.code_bg), ctx.resources.displayMetrics.density)
        h.error.visibility = if (m.error != null) View.VISIBLE else View.GONE
        h.error.text = m.error
        h.copy.visibility = if (m.done && m.text.isNotEmpty()) View.VISIBLE else View.GONE
        h.copy.setOnClickListener { copy(ctx, h.text.text.toString()) }
    }

    private fun copy(ctx: Context, text: String) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("AI answer", text))
        Toast.makeText(ctx, R.string.copied, Toast.LENGTH_SHORT).show()
    }
}
