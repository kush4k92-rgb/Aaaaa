package com.example.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.example.ui.theme.JarvisTheme

private sealed class MdBlock {
    data class Heading(val level: Int, val text: String) : MdBlock()
    data class Bullet(val text: String) : MdBlock()
    data class Numbered(val number: String, val text: String) : MdBlock()
    data class Code(val lang: String, val content: String) : MdBlock()
    data class Table(val headers: List<String>, val rows: List<List<String>>) : MdBlock()
    data class MathDisplay(val rendered: String) : MdBlock()
    data class Paragraph(val text: String) : MdBlock()
}

/**
 * Clean zero-dependency Markdown + Unicode Math renderer for JARVIS chat and Live Vision.
 * Supports:
 * - Headings (#, ##, ###, ####)
 * - Bold (**text**), italic (*text*), inline code (`code`)
 * - Bullet lists and numbered lists
 * - Fenced code blocks with language label & 1-tap Copy button
 * - Horizontally scrollable Markdown tables
 * - LaTeX/Math conversion ($...$, $$...$$, \frac, \sqrt, \mathbf, \times, \begin{vmatrix}, ^2, _1)
 *   so raw LaTeX tokens never leak into bubbles.
 */
@Composable
fun MarkdownText(
    markdown: String,
    color: Color = JarvisTheme.colors.textPrimary,
    baseStyle: TextStyle = MaterialTheme.typography.bodyMedium,
    modifier: Modifier = Modifier
) {
    val colors = JarvisTheme.colors
    val context = LocalContext.current
    val blocks = remember(markdown) { parseMarkdownBlocks(markdown) }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        blocks.forEach { block ->
            when (block) {
                is MdBlock.Heading -> {
                    val style = when (block.level) {
                        1 -> MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                        2 -> MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold)
                        else -> baseStyle.copy(fontWeight = FontWeight.Bold)
                    }
                    Text(
                        text = buildInlineMarkdown(block.text, colors.accent, colors.raised),
                        style = style,
                        color = if (block.level <= 2) colors.accent else color
                    )
                }

                is MdBlock.Bullet -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("•", style = baseStyle, color = colors.accent, fontWeight = FontWeight.Bold)
                        Text(
                            text = buildInlineMarkdown(block.text, colors.accent, colors.raised),
                            style = baseStyle,
                            color = color,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                    }
                }

                is MdBlock.Numbered -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("${block.number}.", style = baseStyle, color = colors.accent, fontWeight = FontWeight.Bold)
                        Text(
                            text = buildInlineMarkdown(block.text, colors.accent, colors.raised),
                            style = baseStyle,
                            color = color,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                    }
                }

                is MdBlock.MathDisplay -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(colors.raised.copy(alpha = 0.7f))
                            .border(1.dp, colors.accent.copy(alpha = 0.35f), RoundedCornerShape(8.dp))
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                    ) {
                        Text(
                            text = block.rendered,
                            style = baseStyle.copy(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium),
                            color = colors.accent
                        )
                    }
                }

                is MdBlock.Table -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .border(1.dp, colors.border, RoundedCornerShape(8.dp))
                            .horizontalScroll(rememberScrollState())
                    ) {
                        Column {
                            Row(
                                modifier = Modifier
                                    .background(colors.raised)
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                block.headers.forEach { h ->
                                    Text(
                                        text = formatLatexToReadable(h),
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                        color = colors.accent,
                                        modifier = Modifier.width(104.dp)
                                    )
                                }
                            }
                            block.rows.forEachIndexed { idx, row ->
                                Row(
                                    modifier = Modifier
                                        .background(if (idx % 2 == 0) colors.surface else colors.background.copy(alpha = 0.6f))
                                        .padding(horizontal = 10.dp, vertical = 6.dp),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    row.forEach { cell ->
                                        Text(
                                            text = buildInlineMarkdown(cell, colors.accent, colors.raised),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = color,
                                            modifier = Modifier.width(104.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                is MdBlock.Code -> {
                    var copied by remember(block.content) { mutableStateOf(false) }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(colors.background)
                            .border(1.dp, colors.border, RoundedCornerShape(8.dp))
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(colors.raised.copy(alpha = 0.8f))
                                .padding(horizontal = 10.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = block.lang.ifBlank { "code" }.uppercase(),
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.accent,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.weight(1f)
                            )
                            Row(
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable {
                                        val cm = context.getSystemService(ClipboardManager::class.java)
                                        cm?.setPrimaryClip(ClipData.newPlainText("JARVIS Code", block.content))
                                        copied = true
                                    }
                                    .padding(horizontal = 6.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Rounded.ContentCopy, "Copy code", tint = if (copied) colors.success else colors.textSecondary, modifier = Modifier.size(14.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    if (copied) "Copied" else "Copy",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (copied) colors.success else colors.textSecondary
                                )
                            }
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(10.dp)
                        ) {
                            Text(
                                text = block.content,
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                color = colors.textPrimary
                            )
                        }
                    }
                }

                is MdBlock.Paragraph -> {
                    Text(
                        text = buildInlineMarkdown(block.text, colors.accent, colors.raised),
                        style = baseStyle,
                        color = color
                    )
                }
            }
        }
    }
}

private fun parseMarkdownBlocks(raw: String): List<MdBlock> {
    val lines = raw.replace("\r\n", "\n").split('\n')
    val out = mutableListOf<MdBlock>()
    var inCode = false
    var codeLang = ""
    val codeBuf = StringBuilder()

    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        val trimmed = line.trim()

        if (trimmed.startsWith("```")) {
            if (inCode) {
                out.add(MdBlock.Code(codeLang, codeBuf.toString().trimEnd()))
                codeBuf.clear()
                inCode = false
                codeLang = ""
            } else {
                inCode = true
                codeLang = trimmed.removePrefix("```").trim()
            }
            i++
            continue
        }
        if (inCode) {
            codeBuf.append(line).append('\n')
            i++
            continue
        }
        if (trimmed.isEmpty()) {
            i++
            continue
        }

        // Display math block $$ ... $$
        if (trimmed.startsWith("$$")) {
            val mathBuf = StringBuilder()
            val afterOpen = trimmed.removePrefix("$$")
            if (afterOpen.contains("$$")) {
                mathBuf.append(afterOpen.substringBefore("$$"))
                i++
            } else {
                mathBuf.append(afterOpen).append('\n')
                i++
                while (i < lines.size) {
                    val ml = lines[i].trim()
                    if (ml.contains("$$")) {
                        mathBuf.append(ml.substringBefore("$$"))
                        i++
                        break
                    } else {
                        mathBuf.append(ml).append('\n')
                        i++
                    }
                }
            }
            out.add(MdBlock.MathDisplay(formatLatexToReadable(mathBuf.toString())))
            continue
        }

        // Markdown table detection
        if (trimmed.startsWith("|") && trimmed.endsWith("|") &&
            i + 1 < lines.size && Regex("^\\|[\\s:\\-|]+\\|$").matches(lines[i + 1].trim())
        ) {
            val headers = splitTableRow(trimmed)
            i += 2
            val rows = mutableListOf<List<String>>()
            while (i < lines.size) {
                val rl = lines[i].trim()
                if (rl.startsWith("|") && rl.endsWith("|")) {
                    rows.add(splitTableRow(rl))
                    i++
                } else break
            }
            out.add(MdBlock.Table(headers, rows))
            continue
        }

        val headingMatch = Regex("^(#{1,4})\\s+(.*)$").find(trimmed)
        if (headingMatch != null) {
            val cleaned = cleanHeading(headingMatch.groupValues[2])
            out.add(MdBlock.Heading(headingMatch.groupValues[1].length, cleaned))
            i++
            continue
        }

        val numberedMatch = Regex("^(\\d+)[.)]\\s+(.*)$").find(trimmed)
        if (numberedMatch != null) {
            out.add(MdBlock.Numbered(numberedMatch.groupValues[1], numberedMatch.groupValues[2].trim()))
            i++
            continue
        }

        val bulletMatch = Regex("^[-*•]\\s+(.*)$").find(trimmed)
        if (bulletMatch != null) {
            out.add(MdBlock.Bullet(bulletMatch.groupValues[1].trim()))
            i++
            continue
        }

        out.add(MdBlock.Paragraph(line.trimEnd()))
        i++
    }
    if (inCode && codeBuf.isNotEmpty()) {
        out.add(MdBlock.Code(codeLang, codeBuf.toString().trimEnd()))
    }
    return if (out.isEmpty() && raw.isNotBlank()) listOf(MdBlock.Paragraph(raw.trim())) else out
}

private fun cleanHeading(raw: String): String {
    var s = raw.trim()
    if (s.startsWith("**") && s.endsWith("**") && s.length > 4) {
        s = s.substring(2, s.length - 2).trim()
    }
    return s.replace("**", "").trim()
}

private fun splitTableRow(line: String): List<String> =
    line.trim().removePrefix("|").removeSuffix("|").split("|").map { it.trim() }

/**
 * Converts LaTeX math tokens into clean, human-readable Unicode notation
 * so raw \mathbf, \begin{vmatrix}, \frac, \sqrt never leak into bubbles.
 */
fun formatLatexToReadable(input: String): String {
    var s = input.trim()
    // Format determinant / matrix blocks into readable rows
    val matrixRegex = Regex("\\\\begin\\{(vmatrix|bmatrix|pmatrix|matrix)\\}([\\s\\S]*?)\\\\end\\{\\1\\}")
    s = matrixRegex.replace(s) { m ->
        val kind = m.groupValues[1]
        val open = if (kind == "vmatrix") "| " else "[ "
        val close = if (kind == "vmatrix") " |" else " ]"
        val rows = m.groupValues[2]
            .replace("\\\\", "\n")
            .split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n") { row ->
                open + row.split('&').joinToString("   ") { it.trim() } + close
            }
        rows
    }

    // \mathbf{x}, \vec{x}, \hat{x}, \text{x}, \mathrm{x} -> x
    repeat(2) {
        s = Regex("\\\\(?:mathbf|textbf|vec|hat|text|mathrm|mathit|boldsymbol)\\{([^{}]+)\\}").replace(s) { it.groupValues[1] }
    }
    // \sqrt{x} -> √(x)
    repeat(2) {
        s = Regex("\\\\sqrt\\{([^{}]+)\\}").replace(s) { "√(${it.groupValues[1]})" }
    }
    // \frac{a}{b} -> (a / b)
    repeat(2) {
        s = Regex("\\\\frac\\{([^{}]+)\\}\\{([^{}]+)\\}").replace(s) { "(${it.groupValues[1]} / ${it.groupValues[2]})" }
    }

    // Common LaTeX symbols -> Unicode
    val replacements = listOf(
        "\\times" to "×",
        "\\cdot" to "·",
        "\\div" to "÷",
        "\\pm" to "±",
        "\\leq" to "≤",
        "\\geq" to "≥",
        "\\neq" to "≠",
        "\\approx" to "≈",
        "\\infty" to "∞",
        "\\pi" to "π",
        "\\theta" to "θ",
        "\\alpha" to "α",
        "\\beta" to "β",
        "\\gamma" to "γ",
        "\\delta" to "δ",
        "\\Delta" to "Δ",
        "\\lambda" to "λ",
        "\\sigma" to "σ",
        "\\sum" to "∑",
        "\\int" to "∫",
        "\\rightarrow" to "→",
        "\\Rightarrow" to "⇒",
        "\\to" to "→",
        "\\left" to "",
        "\\right" to "",
        "\\," to " ",
        "\\;" to " ",
        "\\!" to "",
        "\\quad" to "  "
    )
    replacements.forEach { (k, v) -> s = s.replace(k, v) }

    // Superscripts & subscripts for single digits/simple exponents
    val supMap = mapOf('0' to '⁰', '1' to '¹', '2' to '²', '3' to '³', '4' to '⁴', '5' to '⁵', '6' to '⁶', '7' to '⁷', '8' to '⁸', '9' to '⁹', 'n' to 'ⁿ')
    val subMap = mapOf('0' to '₀', '1' to '₁', '2' to '₂', '3' to '₃', '4' to '₄', '5' to '₅', '6' to '₆', '7' to '₇', '8' to '₈', '9' to '₉')
    s = Regex("\\^\\{([0-9n])\\}|\\^([0-9n])").replace(s) { m ->
        val ch = (m.groupValues[1].ifEmpty { m.groupValues[2] }).firstOrNull()
        supMap[ch]?.toString() ?: m.value
    }
    s = Regex("_\\{([0-9])\\}|_([0-9])").replace(s) { m ->
        val ch = (m.groupValues[1].ifEmpty { m.groupValues[2] }).firstOrNull()
        subMap[ch]?.toString() ?: m.value
    }

    // Strip remaining inline dollar signs wrapping math
    return s.replace("$$", "").replace("$", "").trim()
}

private fun buildInlineMarkdown(raw: String, accentColor: Color, codeBg: Color): AnnotatedString {
    // Convert inline $...$ LaTeX segments first
    val text = Regex("\\$([^$]+)\\$").replace(raw) { m -> formatLatexToReadable(m.groupValues[1]) }
        .let { t -> if (t.contains("\\mathbf") || t.contains("\\frac") || t.contains("\\sqrt") || t.contains("\\times")) formatLatexToReadable(t) else t }

    return buildAnnotatedString {
        var i = 0
        while (i < text.length) {
            if (i + 1 < text.length && text[i] == '*' && text[i + 1] == '*') {
                val close = text.indexOf("**", startIndex = i + 2)
                if (close > i + 2) {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                        append(text.substring(i + 2, close))
                    }
                    i = close + 2
                    continue
                }
            }
            if (text[i] == '*' && (i == 0 || text[i - 1] != '*')) {
                val close = text.indexOf('*', startIndex = i + 1)
                if (close > i + 1 && !text.substring(i + 1, close).contains('\n')) {
                    withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                        append(text.substring(i + 1, close))
                    }
                    i = close + 1
                    continue
                }
            }
            if (text[i] == '`') {
                val close = text.indexOf('`', startIndex = i + 1)
                if (close > i + 1) {
                    withStyle(SpanStyle(fontFamily = FontFamily.Monospace, color = accentColor, background = codeBg)) {
                        append(text.substring(i + 1, close))
                    }
                    i = close + 1
                    continue
                }
            }
            append(text[i])
            i++
        }
    }
}
