package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.example.ui.theme.JarvisTheme

private sealed class MdBlock {
    data class Heading(val level: Int, val text: String) : MdBlock()
    data class Bullet(val text: String) : MdBlock()
    data class Code(val lang: String, val content: String) : MdBlock()
    data class Paragraph(val text: String) : MdBlock()
}

/**
 * Lightweight, zero-dependency Markdown renderer for JARVIS chat and Live Vision bubbles.
 * Formats headings (#, ##, ###), **bold**, `inline code`, bullet points, and fenced code blocks cleanly.
 */
@Composable
fun MarkdownText(
    markdown: String,
    color: Color = JarvisTheme.colors.textPrimary,
    baseStyle: TextStyle = MaterialTheme.typography.bodyMedium,
    modifier: Modifier = Modifier
) {
    val colors = JarvisTheme.colors
    val blocks = remember(markdown) { parseMarkdownBlocks(markdown) }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(5.dp)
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

                is MdBlock.Code -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(colors.background)
                            .border(1.dp, colors.border, RoundedCornerShape(8.dp))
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

    for (line in lines) {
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
            continue
        }
        if (inCode) {
            codeBuf.append(line).append('\n')
            continue
        }
        if (trimmed.isEmpty()) continue

        val headingMatch = Regex("^(#{1,4})\\s+(.*)$").find(trimmed)
        if (headingMatch != null) {
            val cleaned = headingMatch.groupValues[2].trim().trimEnd('*').let {
                if (it.startsWith("**") && it.endsWith("**") && it.length > 4) it.substring(2, it.length - 2) else it
            }
            out.add(MdBlock.Heading(headingMatch.groupValues[1].length, cleaned))
            continue
        }
        val bulletMatch = Regex("^[-*•]\\s+(.*)$").find(trimmed)
        if (bulletMatch != null) {
            out.add(MdBlock.Bullet(bulletMatch.groupValues[1].trim()))
            continue
        }
        out.add(MdBlock.Paragraph(line.trimEnd()))
    }
    if (inCode && codeBuf.isNotEmpty()) {
        out.add(MdBlock.Code(codeLang, codeBuf.toString().trimEnd()))
    }
    return if (out.isEmpty() && raw.isNotBlank()) listOf(MdBlock.Paragraph(raw.trim())) else out
}

private fun buildInlineMarkdown(text: String, accentColor: Color, codeBg: Color): AnnotatedString {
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
