package dev.r1pilot.app.ui

import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import dev.r1pilot.app.R
import dev.r1pilot.app.net.AgentSummary

class AgentListAdapter(
    private val onClick: (AgentSummary, Int) -> Unit,
) : RecyclerView.Adapter<AgentListAdapter.Holder>() {

    private var items: List<AgentSummary> = emptyList()
    private var fontScale: Float = 1.0f
    var focusedIndex: Int = 0
        private set

    fun setFontScale(scale: Float) {
        if (fontScale == scale) return
        fontScale = scale
        notifyDataSetChanged()
    }

    fun submit(newItems: List<AgentSummary>, preserveFocus: Boolean = true) {
        items = newItems
        if (!preserveFocus || focusedIndex >= items.size) {
            focusedIndex = (items.size - 1).coerceAtLeast(0).coerceAtMost(focusedIndex)
        }
        notifyDataSetChanged()
    }

    fun moveFocus(delta: Int): Int {
        if (items.isEmpty()) return -1
        val prev = focusedIndex
        focusedIndex = (focusedIndex + delta).coerceIn(0, items.lastIndex)
        if (prev != focusedIndex) {
            notifyItemChanged(prev)
            notifyItemChanged(focusedIndex)
        }
        return focusedIndex
    }

    fun focusedAgent(): AgentSummary? = items.getOrNull(focusedIndex)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_agent, parent, false)
        return Holder(v)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        val focused = position == focusedIndex
        holder.bind(item, focused, fontScale)
        holder.itemView.setOnClickListener {
            val prev = focusedIndex
            focusedIndex = position
            notifyItemChanged(prev)
            notifyItemChanged(position)
            onClick(item, position)
        }
    }

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val root: View = view.findViewById(R.id.cardRoot)
        private val dot: View = view.findViewById(R.id.agentDot)
        private val providerTag: TextView = view.findViewById(R.id.txtProviderTag)
        private val name: TextView = view.findViewById(R.id.txtAgentName)
        private val badge: TextView = view.findViewById(R.id.txtAgentBadge)
        private val sub: TextView = view.findViewById(R.id.txtAgentSub)
        private val preview: TextView = view.findViewById(R.id.txtAgentPreview)

        fun bind(item: AgentSummary, focused: Boolean, fontScale: Float) {
            root.setBackgroundResource(if (focused) R.drawable.bg_card_focused else R.drawable.bg_card)
            providerTag.textSize = 8.5f * fontScale
            name.textSize = 11.5f * fontScale
            badge.textSize = 8.5f * fontScale
            sub.textSize = 9.0f * fontScale
            preview.textSize = 10.0f * fontScale
            val (tagText, tagColor) = when (item.provider) {
                "claude_code" -> "CLAUDE" to 0xFFE07A5F.toInt()
                "antigravity" -> "ANTIGRAVITY" to 0xFF38BDF8.toInt()
                "generic_cli" -> "CLI" to 0xFFA78BFA.toInt()
                "webhook" -> "HOOK" to 0xFFF59E0B.toInt()
                else -> item.provider.uppercase() to 0xFF8E95A8.toInt()
            }
            providerTag.text = tagText
            providerTag.setTextColor(tagColor)
            name.text = item.name
            sub.text = item.subtitle
            preview.text = if (!item.activeCommand.isNullOrBlank()) {
                "▶ ${item.activeCommand}"
            } else {
                item.lastMessage
            }
            badge.text = when (item.status) {
                "needs_approval" -> "APPROVE!"
                "running" -> "RUN"
                "error" -> "ERR"
                else -> "IDLE"
            }

            val ctx = itemView.context
            val dotColor = when (item.status) {
                "running" -> ContextCompat.getColor(ctx, R.color.r1_status_running)
                "needs_approval" -> ContextCompat.getColor(ctx, R.color.r1_status_approval)
                "error" -> ContextCompat.getColor(ctx, R.color.r1_status_error)
                else -> ContextCompat.getColor(ctx, R.color.r1_status_idle)
            }
            (dot.background.mutate() as? GradientDrawable)?.setColor(dotColor)
            badge.setTextColor(dotColor)
        }
    }
}
