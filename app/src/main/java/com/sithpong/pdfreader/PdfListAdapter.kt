package com.sithpong.pdfreader

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

class PdfListAdapter(
    private val onClick: (Item) -> Unit,
    private val onLongClick: (Item) -> Unit,
) : RecyclerView.Adapter<PdfListAdapter.Holder>() {

    data class Item(
        val key: String,
        val title: String,
        val subtitle: String,
        val uri: String,
        val page: Int,
        val bookmark: Boolean = false,
        val payload: Any? = null,
    )

    var items: List<Item> = emptyList()
        set(value) {
            field = value
            @Suppress("NotifyDataSetChanged")
            notifyDataSetChanged()
        }

    class Holder(v: View) : RecyclerView.ViewHolder(v) {
        val icon: ImageView = v.findViewById(R.id.icon)
        val title: TextView = v.findViewById(R.id.title)
        val subtitle: TextView = v.findViewById(R.id.subtitle)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_pdf, parent, false))

    override fun getItemCount() = items.size

    override fun onBindViewHolder(h: Holder, position: Int) {
        val item = items[position]
        h.title.text = item.title
        h.subtitle.text = item.subtitle
        h.icon.setImageResource(if (item.bookmark) R.drawable.ic_bookmark else R.drawable.ic_pdf)
        h.itemView.setOnClickListener { onClick(item) }
        h.itemView.setOnLongClickListener { onLongClick(item); true }
    }
}
