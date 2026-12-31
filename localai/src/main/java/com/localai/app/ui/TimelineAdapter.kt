package com.localai.app.ui

import android.graphics.Typeface
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.localai.app.R
import com.localai.app.agent.TimelineEntry
import com.localai.app.agent.TimelineRole

class TimelineAdapter(
    private val onCopy: (String) -> Unit,
    private val onPreviewApp: () -> Unit
) : RecyclerView.Adapter<TimelineAdapter.Holder>() {

    private val items = mutableListOf<TimelineEntry>()

    fun submitAppend(entry: TimelineEntry) {
        items.add(entry)
        notifyItemInserted(items.lastIndex)
    }

    fun upsertById(entry: TimelineEntry) {
        val idx = items.indexOfFirst { it.id == entry.id }
        if (idx >= 0) {
            items[idx] = entry
            notifyItemChanged(idx)
        } else {
            items.add(entry)
            notifyItemInserted(items.lastIndex)
        }
    }

    fun clearAll() {
        val count = items.size
        items.clear()
        if (count > 0) notifyItemRangeRemoved(0, count)
    }

    fun lastIndex(): Int = (items.size - 1).coerceAtLeast(0)

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val v = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_timeline_entry, parent, false)
        return Holder(v)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        val ctx = holder.itemView.context

        holder.tvTitle.text = item.title
        holder.tvMeta.text = item.meta
        holder.tvBody.text = item.body

        when (item.role) {
            TimelineRole.USER -> {
                holder.container.setBackgroundResource(R.drawable.bg_user_bubble)
                holder.tvTitle.setTextColor(ContextCompat.getColor(ctx, R.color.accent_secondary))
                holder.tvBody.typeface = Typeface.DEFAULT
            }
            TimelineRole.ASSISTANT -> {
                holder.container.setBackgroundResource(R.drawable.bg_card)
                holder.tvTitle.setTextColor(ContextCompat.getColor(ctx, R.color.accent_primary))
                holder.tvBody.typeface = Typeface.DEFAULT
            }
            TimelineRole.TOOL -> {
                holder.container.setBackgroundResource(R.drawable.bg_tool_card)
                holder.tvTitle.setTextColor(ContextCompat.getColor(ctx, R.color.accent_secondary))
                holder.tvBody.typeface = Typeface.MONOSPACE
            }
            TimelineRole.SYSTEM -> {
                holder.container.setBackgroundResource(R.drawable.bg_input)
                holder.tvTitle.setTextColor(ContextCompat.getColor(ctx, R.color.accent_purple))
                holder.tvBody.typeface = Typeface.DEFAULT
            }
        }

        if (item.reasoning.isNotBlank()) {
            holder.tvReasoning.visibility = View.VISIBLE
            holder.tvReasoning.text = "Thought: ${item.reasoning.take(500)}"
        } else {
            holder.tvReasoning.visibility = View.GONE
        }

        val showActions = item.role == TimelineRole.ASSISTANT || item.hasPreviewAction
        holder.rowActions.visibility = if (showActions) View.VISIBLE else View.GONE
        holder.btnPreview.visibility = if (item.hasPreviewAction) View.VISIBLE else View.GONE

        holder.btnCopy.setOnClickListener { onCopy(item.body) }
        holder.btnPreview.setOnClickListener { onPreviewApp() }
    }

    class Holder(v: View) : RecyclerView.ViewHolder(v) {
        val container: LinearLayout = v.findViewById(R.id.cardContainer)
        val tvTitle: TextView = v.findViewById(R.id.tvEntryTitle)
        val tvMeta: TextView = v.findViewById(R.id.tvEntryMeta)
        val tvReasoning: TextView = v.findViewById(R.id.tvReasoning)
        val tvBody: TextView = v.findViewById(R.id.tvEntryBody)
        val rowActions: LinearLayout = v.findViewById(R.id.rowActions)
        val btnPreview: Button = v.findViewById(R.id.btnPreviewEntry)
        val btnCopy: Button = v.findViewById(R.id.btnCopyEntry)
    }
}
