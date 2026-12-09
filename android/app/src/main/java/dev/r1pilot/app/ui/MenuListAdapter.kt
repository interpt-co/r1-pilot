package dev.r1pilot.app.ui

import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import dev.r1pilot.app.R

data class MenuRow(
    val id: String,
    val badge: String,
    val badgeColor: Int,
    val title: String,
    val subtitle: String,
    val preview: String = "",
    val countLabel: String,
    val dotColor: Int,
)

/**
 * Reusable industrial card list adapter for R1's Machines menu & Agent Type (Claude / Antigravity) menu.
 * Supports analog scroll-wheel focus + configurable font scaling.
 */
class MenuListAdapter(
    private val onClick: (MenuRow, Int) -> Unit,
) : RecyclerView.Adapter<MenuListAdapter.Holder>() {

    private var items: List<MenuRow> = emptyList()
    private var fontScale: Float = 1.0f
    var focusedIndex: Int = 0
        private set

    fun setFontScale(scale: Float) {
        if (fontScale == scale) return
        fontScale = scale
        notifyDataSetChanged()
    }

    fun submit(newItems: List<MenuRow>, preserveFocus: Boolean = true) {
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

    fun focusedItem(): MenuRow? = items.getOrNull(focusedIndex)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_menu_card, parent, false)
        return Holder(v)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        holder.bind(item, position == focusedIndex, fontScale)
        holder.itemView.setOnClickListener {
            val prev = focusedIndex
            focusedIndex = position
            notifyItemChanged(prev)
            notifyItemChanged(position)
            onClick(item, position)
        }
    }

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val root: View = view.findViewById(R.id.menuCardRoot)
        private val dot: View = view.findViewById(R.id.menuDot)
        private val badge: TextView = view.findViewById(R.id.txtMenuBadge)
        private val title: TextView = view.findViewById(R.id.txtMenuTitle)
        private val count: TextView = view.findViewById(R.id.txtMenuCount)
        private val sub: TextView = view.findViewById(R.id.txtMenuSub)
        private val preview: TextView = view.findViewById(R.id.txtMenuPreview)

        fun bind(item: MenuRow, focused: Boolean, fontScale: Float) {
            root.setBackgroundResource(if (focused) R.drawable.bg_card_focused else R.drawable.bg_card)
            (dot.background.mutate() as? GradientDrawable)?.setColor(item.dotColor)

            badge.text = item.badge
            badge.setTextColor(item.badgeColor)
            badge.textSize = 8.5f * fontScale

            title.text = item.title
            title.textSize = 12.0f * fontScale

            count.text = "${item.countLabel}  ›"
            count.textSize = 10.0f * fontScale

            sub.text = item.subtitle
            sub.textSize = 9.5f * fontScale

            if (item.preview.isNotBlank()) {
                preview.visibility = View.VISIBLE
                preview.text = item.preview
                preview.textSize = 9.5f * fontScale
            } else {
                preview.visibility = View.GONE
            }
        }
    }
}
