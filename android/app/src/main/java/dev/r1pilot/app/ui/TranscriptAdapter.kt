package dev.r1pilot.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.text.TextUtils
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import dev.r1pilot.app.R
import dev.r1pilot.app.net.AgentMessage
import dev.r1pilot.app.net.BridgeClient
import dev.r1pilot.app.net.MediaAttachment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class TranscriptAdapter(
    private val bridge: BridgeClient,
    private val scope: CoroutineScope,
    private val onMediaTap: (MediaAttachment) -> Unit,
    private val onCommandTap: (title: String, detail: String, output: String) -> Unit,
) : RecyclerView.Adapter<TranscriptAdapter.Holder>() {

    private var messages: List<AgentMessage> = emptyList()
    private var lastSignature: String = ""
    private var fontScale: Float = 1.0f

    fun setFontScale(scale: Float) {
        if (fontScale == scale) return
        fontScale = scale
        notifyDataSetChanged()
    }

    // Small 6 MB bitmap cache tailored for MT6765 RAM
    private val bitmapCache = object : LruCache<String, Bitmap>(6 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    fun submit(newMessages: List<AgentMessage>): Boolean {
        val sig = newMessages.joinToString("|") { "${it.id}:${it.text.length}:${it.media.size}:${it.isRunning}" }
        if (sig == lastSignature) return false
        lastSignature = sig
        messages = newMessages
        notifyDataSetChanged()
        return true
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_message, parent, false)
        return Holder(v)
    }

    override fun getItemCount(): Int = messages.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(messages[position], bridge, scope, bitmapCache, onMediaTap, onCommandTap, fontScale)
    }

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val container: View = view.findViewById(R.id.bubbleContainer)
        private val role: TextView = view.findViewById(R.id.txtMsgRole)
        private val runningBadge: TextView = view.findViewById(R.id.txtMsgRunningBadge)
        private val toolsContainer: LinearLayout = view.findViewById(R.id.toolsContainer)
        private val body: TextView = view.findViewById(R.id.txtMsgBody)
        private val mediaContainer: LinearLayout = view.findViewById(R.id.mediaContainer)

        fun bind(
            msg: AgentMessage,
            bridge: BridgeClient,
            scope: CoroutineScope,
            bitmapCache: LruCache<String, Bitmap>,
            onMediaTap: (MediaAttachment) -> Unit,
            onCommandTap: (title: String, detail: String, output: String) -> Unit,
            fontScale: Float,
        ) {
            val ctx = itemView.context
            val isUser = msg.role == "user"
            val isToolOnly = msg.role == "tool"

            // Compact 1-line clickable row for command/task outputs (like Antigravity's collapsed step row)
            if (isToolOnly) {
                val primaryTool = msg.tools.firstOrNull()
                val title = primaryTool?.title ?: msg.text.ifBlank { "Command output" }
                val detail = primaryTool?.detail.orEmpty()
                val fullOutput = primaryTool?.output?.ifBlank { msg.text } ?: msg.text
                val mark = if (primaryTool?.running == true || msg.isRunning) "▶" else "✓"

                container.setBackgroundResource(R.drawable.bg_card)
                container.setPadding(12, 8, 12, 8)
                role.visibility = View.GONE
                runningBadge.visibility = View.GONE
                toolsContainer.visibility = View.GONE
                mediaContainer.visibility = View.GONE

                body.visibility = View.VISIBLE
                body.maxLines = 1
                body.ellipsize = TextUtils.TruncateAt.END
                body.textSize = 10.0f * fontScale
                body.setTextColor(
                    ContextCompat.getColor(
                        ctx,
                        if (primaryTool?.running == true) R.color.r1_orange else R.color.r1_text_secondary
                    )
                )
                val suffix = if (detail.isNotBlank()) " · $detail" else ""
                body.text = "$mark $title$suffix  ›"
                container.setOnClickListener { onCommandTap(title, detail, fullOutput) }
                return
            }

            // Reset normal chat bubble state (ViewHolder recycling safety)
            container.setOnClickListener(null)
            container.isClickable = false
            container.setPadding(16, 12, 16, 12)
            role.visibility = View.VISIBLE
            role.textSize = 9.0f * fontScale
            body.maxLines = Int.MAX_VALUE
            body.ellipsize = null
            body.textSize = 11.5f * fontScale
            body.setTextColor(ContextCompat.getColor(ctx, R.color.r1_text_primary))

            container.setBackgroundResource(
                when {
                    isUser -> R.drawable.bg_bubble_user
                    msg.isRunning -> R.drawable.bg_card_focused
                    else -> R.drawable.bg_bubble_agent
                }
            )

            role.text = when {
                isUser && msg.media.any { it.kind == "image" } -> "YOU · PHOTO"
                isUser -> "YOU"
                isToolOnly -> "ACTIVITY"
                else -> "AGENT"
            }
            role.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    when {
                        isUser -> R.color.r1_orange
                        isToolOnly -> R.color.r1_status_approval
                        else -> R.color.r1_status_idle
                    }
                )
            )
            runningBadge.visibility = if (msg.isRunning) View.VISIBLE else View.GONE

            // 1. Render tool activity pills (ongoing & completed commands)
            toolsContainer.removeAllViews()
            if (msg.tools.isNotEmpty()) {
                toolsContainer.visibility = View.VISIBLE
                for (tool in msg.tools.take(5)) {
                    val chip = TextView(ctx).apply {
                        val icon = if (tool.running) "▶" else "✓"
                        val line = if (tool.detail.isNotBlank()) "$icon ${tool.title}: ${tool.detail}" else "$icon ${tool.title}"
                        text = line
                        textSize = 9.5f
                        maxLines = 2
                        setTextColor(
                            ContextCompat.getColor(
                                ctx,
                                if (tool.running) R.color.r1_orange else R.color.r1_text_secondary
                            )
                        )
                        setBackgroundResource(if (tool.running) R.drawable.bg_card_focused else R.drawable.bg_card)
                        setPadding(12, 6, 12, 6)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = 5 }
                    }
                    toolsContainer.addView(chip)
                }
            } else {
                toolsContainer.visibility = View.GONE
            }

            // 2. Render clean Markdown body adapted for 2.88" R1 screen
            if (msg.text.isNotBlank()) {
                body.visibility = View.VISIBLE
                body.text = if (isUser) msg.text else R1MarkdownRenderer.render(msg.text)
            } else {
                body.visibility = View.GONE
            }

            // 3. Render inline images & rich media chips (audio, video, PDF, file)
            mediaContainer.removeAllViews()
            if (msg.media.isNotEmpty()) {
                mediaContainer.visibility = View.VISIBLE
                for (att in msg.media) {
                    if (att.kind == "image") {
                        addImageThumbnail(att, bridge, scope, bitmapCache, onMediaTap)
                    } else {
                        addMediaChip(att, onMediaTap)
                    }
                }
            } else {
                mediaContainer.visibility = View.GONE
            }
        }

        private fun addImageThumbnail(
            att: MediaAttachment,
            bridge: BridgeClient,
            scope: CoroutineScope,
            bitmapCache: LruCache<String, Bitmap>,
            onMediaTap: (MediaAttachment) -> Unit,
        ) {
            val ctx = itemView.context
            val imgView = ImageView(ctx).apply {
                adjustViewBounds = true
                maxHeight = 260
                scaleType = ImageView.ScaleType.FIT_CENTER
                setBackgroundResource(R.drawable.bg_card)
                setPadding(4, 4, 4, 4)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 6 }
                tag = att.id
                setOnClickListener { onMediaTap(att) }
            }
            mediaContainer.addView(imgView)

            val caption = TextView(ctx).apply {
                text = "🖼 ${att.name} (tap to zoom)"
                textSize = 9f
                setTextColor(ContextCompat.getColor(ctx, R.color.r1_text_secondary))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 6 }
                setOnClickListener { onMediaTap(att) }
            }
            mediaContainer.addView(caption)

            val cached = bitmapCache.get(att.id)
            if (cached != null) {
                imgView.setImageBitmap(cached)
                return
            }

            val fetchPath = att.thumbUrl ?: att.url
            scope.launch {
                val bmp = withContext(Dispatchers.IO) {
                    runCatching {
                        val bytes = bridge.downloadMedia(fetchPath)
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    }.getOrNull()
                }
                if (bmp != null) {
                    bitmapCache.put(att.id, bmp)
                    if (imgView.tag == att.id) {
                        imgView.setImageBitmap(bmp)
                    }
                }
            }
        }

        private fun addMediaChip(att: MediaAttachment, onMediaTap: (MediaAttachment) -> Unit) {
            val ctx = itemView.context
            val icon = when (att.kind) {
                "audio" -> "♪ PLAY AUDIO"
                "video" -> "▶ PLAY VIDEO"
                "pdf" -> "📄 PDF"
                else -> "📎 FILE"
            }
            val chip = TextView(ctx).apply {
                text = "$icon · ${att.name}"
                textSize = 10f
                setTextColor(ContextCompat.getColor(ctx, R.color.r1_text_primary))
                setBackgroundResource(R.drawable.bg_card_focused)
                setPadding(14, 10, 14, 10)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 6 }
                setOnClickListener { onMediaTap(att) }
            }
            mediaContainer.addView(chip)
        }
    }
}
