package dev.r1pilot.app.ui

import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.QuoteSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan

/**
 * Lightweight, zero-dependency native Markdown renderer tailored for the Rabbit R1's
 * 2.88" (480x640) portrait display.
 *
 * Handles headings, fenced code blocks, inline code chips, bold/italic/strikethrough,
 * bullet & numbered lists with hanging indents, blockquotes, horizontal rules, links,
 * and narrow-screen-friendly stacked tables.
 */
object R1MarkdownRenderer {

    private const val COLOR_ORANGE = 0xFFFF4D00.toInt()
    private const val COLOR_HEADING = 0xFFFFFFFF.toInt()
    private const val COLOR_MUTED = 0xFF94A3B8.toInt()
    private const val COLOR_CODE_TEXT = 0xFFFDBA74.toInt()
    private const val COLOR_CODE_BG = 0xFF232734.toInt()
    private const val COLOR_BLOCK_TEXT = 0xFFA5F3FC.toInt()
    private const val COLOR_BLOCK_BG = 0xFF0A0B0E.toInt()
    private const val COLOR_LINK = 0xFF38BDF8.toInt()

    private val HEADER_RE = Regex("^(#{1,4})\\s+(.+)$")
    private val BULLET_RE = Regex("^(\\s*)[-*+]\\s+(.+)$")
    private val NUMBERED_RE = Regex("^(\\s*)(\\d+)\\.\\s+(.+)$")
    private val QUOTE_RE = Regex("^>\\s?(.*)$")
    private val HR_RE = Regex("^\\s*([-*_]){3,}\\s*$")
    private val TABLE_SEP_RE = Regex("^\\|?\\s*:?-+:?\\s*(\\|\\s*:?-+:?\\s*)+\\|?$")

    fun render(raw: String): CharSequence {
        if (raw.isBlank()) return ""
        val sb = SpannableStringBuilder()
        val lines = raw.replace("\r\n", "\n").split("\n")

        var i = 0
        var inCodeBlock = false
        var codeLang = ""
        val codeLines = mutableListOf<String>()

        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()

            // 1. Fenced code block start/end
            if (trimmed.startsWith("```")) {
                if (!inCodeBlock) {
                    inCodeBlock = true
                    codeLang = trimmed.removePrefix("```").trim()
                    codeLines.clear()
                } else {
                    appendCodeBlock(sb, codeLang, codeLines)
                    inCodeBlock = false
                    codeLang = ""
                    codeLines.clear()
                }
                i++
                continue
            }
            if (inCodeBlock) {
                codeLines.add(line)
                i++
                continue
            }

            // 2. Horizontal rule
            if (HR_RE.matches(trimmed)) {
                appendDivider(sb)
                i++
                continue
            }

            // 3. Markdown Table -> compact stacked rows adapted for 2.88" width
            if (trimmed.contains("|") && i + 1 < lines.size && TABLE_SEP_RE.matches(lines[i + 1].trim())) {
                val headers = parseTableRow(trimmed)
                i += 2
                while (i < lines.size && lines[i].trim().contains("|") && lines[i].trim().isNotEmpty()) {
                    val cells = parseTableRow(lines[i].trim())
                    appendTableCardRow(sb, headers, cells)
                    i++
                }
                continue
            }

            // 4. Headings (#, ##, ###)
            val hMatch = HEADER_RE.matchEntire(trimmed)
            if (hMatch != null) {
                val level = hMatch.groupValues[1].length
                val title = hMatch.groupValues[2].trim()
                if (sb.isNotEmpty() && !sb.endsWith("\n")) sb.append("\n")
                val start = sb.length
                appendInline(sb, title)
                val end = sb.length
                sb.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                val scale = when (level) {
                    1 -> 1.22f
                    2 -> 1.14f
                    else -> 1.06f
                }
                sb.setSpan(RelativeSizeSpan(scale), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(
                    ForegroundColorSpan(if (level <= 2) COLOR_ORANGE else COLOR_HEADING),
                    start,
                    end,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                sb.append("\n")
                i++
                continue
            }

            // 5. Blockquote (> ...)
            val qMatch = QUOTE_RE.matchEntire(trimmed)
            if (qMatch != null) {
                if (sb.isNotEmpty() && !sb.endsWith("\n")) sb.append("\n")
                val start = sb.length
                appendInline(sb, qMatch.groupValues[1])
                val end = sb.length
                sb.setSpan(QuoteSpan(COLOR_ORANGE), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(ForegroundColorSpan(COLOR_MUTED), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.append("\n")
                i++
                continue
            }

            // 6. Bullet list (- / * / +)
            val bMatch = BULLET_RE.matchEntire(line)
            if (bMatch != null) {
                val indentLevel = (bMatch.groupValues[1].length / 2).coerceIn(0, 2)
                if (sb.isNotEmpty() && !sb.endsWith("\n")) sb.append("\n")
                val start = sb.length
                val bulletStart = sb.length
                sb.append("• ")
                sb.setSpan(ForegroundColorSpan(COLOR_ORANGE), bulletStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(StyleSpan(Typeface.BOLD), bulletStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                appendInline(sb, bMatch.groupValues[2])
                val end = sb.length
                val lead = 10 + indentLevel * 14
                sb.setSpan(LeadingMarginSpan.Standard(lead, lead + 14), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.append("\n")
                i++
                continue
            }

            // 7. Numbered list (1. ...)
            val nMatch = NUMBERED_RE.matchEntire(line)
            if (nMatch != null) {
                val indentLevel = (nMatch.groupValues[1].length / 2).coerceIn(0, 2)
                if (sb.isNotEmpty() && !sb.endsWith("\n")) sb.append("\n")
                val start = sb.length
                val numStart = sb.length
                sb.append("${nMatch.groupValues[2]}. ")
                sb.setSpan(ForegroundColorSpan(COLOR_ORANGE), numStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(StyleSpan(Typeface.BOLD), numStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                appendInline(sb, nMatch.groupValues[3])
                val end = sb.length
                val lead = 6 + indentLevel * 14
                sb.setSpan(LeadingMarginSpan.Standard(lead, lead + 18), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.append("\n")
                i++
                continue
            }

            // 8. Blank line (compact paragraph break)
            if (trimmed.isEmpty()) {
                if (sb.isNotEmpty() && !sb.endsWith("\n\n")) {
                    sb.append(if (sb.endsWith("\n")) "\n" else "\n\n")
                }
                i++
                continue
            }

            // 9. Regular prose line
            if (sb.isNotEmpty() && !sb.endsWith("\n")) sb.append("\n")
            appendInline(sb, trimmed)
            sb.append("\n")
            i++
        }

        // Flush unclosed fenced code block (e.g. while streaming!)
        if (inCodeBlock && codeLines.isNotEmpty()) {
            appendCodeBlock(sb, codeLang, codeLines)
        }

        // Trim trailing newlines cleanly
        while (sb.isNotEmpty() && sb.last() == '\n') {
            sb.delete(sb.length - 1, sb.length)
        }
        return sb
    }

    private fun appendCodeBlock(sb: SpannableStringBuilder, lang: String, lines: List<String>) {
        if (sb.isNotEmpty() && !sb.endsWith("\n")) sb.append("\n")
        if (lang.isNotBlank()) {
            val lStart = sb.length
            sb.append(" ${lang.uppercase()} \n")
            sb.setSpan(ForegroundColorSpan(COLOR_ORANGE), lStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(RelativeSizeSpan(0.82f), lStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(StyleSpan(Typeface.BOLD), lStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val start = sb.length
        val content = lines.joinToString("\n").trimEnd()
        sb.append(if (content.isEmpty()) " " else content)
        val end = sb.length
        sb.setSpan(TypefaceSpan("monospace"), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(RelativeSizeSpan(0.88f), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(ForegroundColorSpan(COLOR_BLOCK_TEXT), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(BackgroundColorSpan(COLOR_BLOCK_BG), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(LeadingMarginSpan.Standard(10, 10), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.append("\n")
    }

    private fun appendDivider(sb: SpannableStringBuilder) {
        if (sb.isNotEmpty() && !sb.endsWith("\n")) sb.append("\n")
        val start = sb.length
        sb.append("──────────────────\n")
        sb.setSpan(ForegroundColorSpan(0xFF272B36.toInt()), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun parseTableRow(line: String): List<String> {
        return line.trim().removePrefix("|").removeSuffix("|").split("|").map { it.trim() }
    }

    private fun appendTableCardRow(sb: SpannableStringBuilder, headers: List<String>, cells: List<String>) {
        if (sb.isNotEmpty() && !sb.endsWith("\n")) sb.append("\n")
        val rowStart = sb.length
        for (idx in cells.indices) {
            val cell = cells[idx]
            if (cell.isEmpty()) continue
            val hdr = headers.getOrNull(idx).orEmpty()
            if (idx > 0) sb.append(" · ")
            if (hdr.isNotBlank()) {
                val hStart = sb.length
                sb.append("$hdr: ")
                sb.setSpan(ForegroundColorSpan(COLOR_MUTED), hStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            appendInline(sb, cell)
        }
        sb.setSpan(LeadingMarginSpan.Standard(8, 8), rowStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.append("\n")
    }

    /**
     * Inline formatting parser: `code`, **bold**, *italic*, ~~strike~~, [label](url).
     */
    private fun appendInline(sb: SpannableStringBuilder, text: String) {
        var idx = 0
        val n = text.length
        while (idx < n) {
            // Inline code: `...`
            if (text[idx] == '`') {
                val end = text.indexOf('`', idx + 1)
                if (end > idx + 1) {
                    val code = text.substring(idx + 1, end)
                    val s = sb.length
                    sb.append(" $code ")
                    val e = sb.length
                    sb.setSpan(TypefaceSpan("monospace"), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(ForegroundColorSpan(COLOR_CODE_TEXT), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(BackgroundColorSpan(COLOR_CODE_BG), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(RelativeSizeSpan(0.92f), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    idx = end + 1
                    continue
                }
            }

            // Bold: **...**
            if (idx + 1 < n && text[idx] == '*' && text[idx + 1] == '*') {
                val end = text.indexOf("**", idx + 2)
                if (end > idx + 2) {
                    val inner = text.substring(idx + 2, end)
                    val s = sb.length
                    appendInline(sb, inner)
                    sb.setSpan(StyleSpan(Typeface.BOLD), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(ForegroundColorSpan(COLOR_HEADING), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    idx = end + 2
                    continue
                }
            }

            // Strikethrough: ~~...~~
            if (idx + 1 < n && text[idx] == '~' && text[idx + 1] == '~') {
                val end = text.indexOf("~~", idx + 2)
                if (end > idx + 2) {
                    val inner = text.substring(idx + 2, end)
                    val s = sb.length
                    appendInline(sb, inner)
                    sb.setSpan(StrikethroughSpan(), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(ForegroundColorSpan(COLOR_MUTED), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    idx = end + 2
                    continue
                }
            }

            // Italic: *...* (single asterisk, not followed by space)
            if (text[idx] == '*' && idx + 1 < n && text[idx + 1] != ' ' && text[idx + 1] != '*') {
                val end = text.indexOf('*', idx + 1)
                if (end > idx + 1) {
                    val inner = text.substring(idx + 1, end)
                    val s = sb.length
                    appendInline(sb, inner)
                    sb.setSpan(StyleSpan(Typeface.ITALIC), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    idx = end + 1
                    continue
                }
            }

            // Markdown link: [label](url)
            if (text[idx] == '[') {
                val closeBracket = text.indexOf(']', idx + 1)
                if (closeBracket > idx + 1 && closeBracket + 1 < n && text[closeBracket + 1] == '(') {
                    val closeParen = text.indexOf(')', closeBracket + 2)
                    if (closeParen > closeBracket + 2) {
                        val label = text.substring(idx + 1, closeBracket)
                        val s = sb.length
                        sb.append(label)
                        sb.setSpan(ForegroundColorSpan(COLOR_LINK), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        sb.setSpan(UnderlineSpan(), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        idx = closeParen + 1
                        continue
                    }
                }
            }

            sb.append(text[idx])
            idx++
        }
    }
}
