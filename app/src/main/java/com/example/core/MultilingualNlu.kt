package com.example.core

import java.util.Locale

sealed class NluIntent {
    data object Interrupt : NluIntent()
    data class NegatedAction(val rawText: String, val reason: String) : NluIntent()
    data class QuotedOrTranslation(val rawText: String) : NluIntent()
    data class OpenApp(val appQuery: String) : NluIntent()
    data class ToggleTorch(val enable: Boolean) : NluIntent()
    data class AdjustVolume(val direction: VolumeDirection) : NluIntent()
    data class OpenSystemSetting(val target: String) : NluIntent()
    data class CreateTask(val title: String) : NluIntent()
    data class MathQuery(val expression: String) : NluIntent()
    data class WebSearch(val query: String) : NluIntent()
    data class Conversation(val detectedLanguage: String) : NluIntent()
}

enum class VolumeDirection { UP, DOWN, MUTE }

/**
 * Local multilingual NLU pre-parser supporting Hindi, Hinglish, Roman Hindi, Bhojpuri, and English.
 * Handles interruptions ("Ruko"), negations ("YouTube mat kholo"), and quotes/translations
 * locally BEFORE any device tool can be triggered.
 */
object MultilingualNlu {
    private val interruptTokens = setOf(
        "ruko", "ruk ja", "ruk jao", "stop", "chup", "band karo", "bas karo",
        "pause", "wait", "halt", "cancel", "thamo", "ruka", "रुको", "बंद करो", "बस"
    )

    private val negationPatterns = listOf(
        Regex("\\bmat\\b", RegexOption.IGNORE_CASE),
        Regex("\\bna\\s+(kholo|kholi|chalao|bajao|karo|bhejo)\\b", RegexOption.IGNORE_CASE),
        Regex("\\bnahi\\s+(kholna|chahiye|karna|chala)\\b", RegexOption.IGNORE_CASE),
        Regex("\\bdon'?t\\s+(open|launch|start|turn|play|send|call)\\b", RegexOption.IGNORE_CASE),
        Regex("\\bdo not\\s+(open|launch|start|turn|play|send|call)\\b", RegexOption.IGNORE_CASE),
        Regex("\\bnever\\s+(open|launch|start)\\b", RegexOption.IGNORE_CASE),
        Regex("मत\\s*(खोलो|चलाओ|करो|बजाओ)"),
        Regex("नहीं\\s*(खोलना|चाहिए|करना)")
    )

    private val quoteTranslationPatterns = listOf(
        Regex("^[\"“'].+[\"”']$"),
        Regex("\\b(translate|anuvad|translation|matlab|arth|meaning of|how do you say)\\b", RegexOption.IGNORE_CASE),
        Regex("(अनुवाद|मतलब|अर्थ)")
    )

    private val openAppRegex = listOf(
        Regex("^(?:open|launch|start|kholo|chalu karo|khol do|kholi)\\s+(.+?)$", RegexOption.IGNORE_CASE),
        Regex("^(.+?)\\s+(?:open karo|kholo|khol do|chalu karo|kholi)$", RegexOption.IGNORE_CASE)
    )

    private val taskRegex = listOf(
        Regex("^(?:add task|create task|remind me to|task add karo|yaad dila dena|kaam jod do)[:\\s]+(.+)$", RegexOption.IGNORE_CASE)
    )

    private val webSearchRegex = listOf(
        Regex("^(?:search for|google|web search|search karo|dhundho)[:\\s]+(.+)$", RegexOption.IGNORE_CASE)
    )

    private val mathRegex = Regex("^[\\d\\s+\\-*/().^%]+$")

    fun detectLanguage(input: String): String {
        val text = input.trim()
        val hasDevanagari = text.any { it in '\u0900'..'\u097F' }
        val lower = text.lowercase(Locale.ROOT)
        val bhojpuriHints = listOf("hamar", "tohar", "baani", "kahi", "kaisan", "rauwa", "na kholi", "hamaar")
        val hinglishHints = listOf("kholo", "ruko", "mat ", "karo", "mera", "kaise", "hai", "kya", "nahi", "chalu", "band", "yaad", "awaz", "batao")
        return when {
            hasDevanagari && (text.contains("बा") || text.contains("रउआ") || text.contains("का हाल")) -> "Bhojpuri"
            hasDevanagari -> "Hindi"
            bhojpuriHints.any { lower.contains(it) } -> "Bhojpuri"
            hinglishHints.any { lower.contains(it) } -> "Hinglish"
            else -> "English"
        }
    }

    fun parse(rawInput: String): NluIntent {
        val text = rawInput.trim()
        if (text.isEmpty()) return NluIntent.Conversation("English")
        val lower = text.lowercase(Locale.ROOT)

        // 1. Interruption check (highest priority)
        if (interruptTokens.any { lower == it || lower == "$it jarvis" || lower == "jarvis $it" }) {
            return NluIntent.Interrupt
        }

        // 2. Quoted or translation check (never execute quoted actions)
        if (quoteTranslationPatterns.any { it.containsMatchIn(text) }) {
            return NluIntent.QuotedOrTranslation(text)
        }

        // 3. Negation safety gate (e.g. "YouTube mat kholo")
        if (negationPatterns.any { it.containsMatchIn(text) }) {
            return NluIntent.NegatedAction(
                rawText = text,
                reason = "Negation detected locally — action blocked before tool dispatch."
            )
        }

        // 4. Flashlight / Torch
        if (lower.contains("torch on") || lower.contains("flashlight on") || lower.contains("light chalu") || lower.contains("flash on") || lower.contains("torch chalu")) {
            return NluIntent.ToggleTorch(true)
        }
        if (lower.contains("torch off") || lower.contains("flashlight off") || lower.contains("light band") || lower.contains("flash off") || lower.contains("torch band")) {
            return NluIntent.ToggleTorch(false)
        }

        // 5. Volume controls
        if (lower.contains("volume up") || lower.contains("awaz badhao") || lower.contains("sound badhao") || lower.contains("increase volume")) {
            return NluIntent.AdjustVolume(VolumeDirection.UP)
        }
        if (lower.contains("volume down") || lower.contains("awaz kam") || lower.contains("sound kam") || lower.contains("decrease volume")) {
            return NluIntent.AdjustVolume(VolumeDirection.DOWN)
        }
        if (lower == "mute" || lower.contains("awaz band") || lower.contains("mute volume") || lower.contains("silent media")) {
            return NluIntent.AdjustVolume(VolumeDirection.MUTE)
        }

        // 6. System Settings Panels
        when {
            lower.contains("wifi setting") || lower.contains("open wifi") || lower.contains("wifi kholo") -> return NluIntent.OpenSystemSetting("wifi")
            lower.contains("bluetooth setting") || lower.contains("open bluetooth") || lower.contains("bluetooth kholo") -> return NluIntent.OpenSystemSetting("bluetooth")
            lower.contains("display setting") || lower.contains("brightness setting") -> return NluIntent.OpenSystemSetting("display")
            lower.contains("sound setting") -> return NluIntent.OpenSystemSetting("sound")
        }

        // 7. Create Task
        for (regex in taskRegex) {
            val match = regex.find(text)
            if (match != null) {
                val title = match.groupValues[1].trim()
                if (title.isNotEmpty()) return NluIntent.CreateTask(title)
            }
        }

        // 8. Pure Math Expression
        if (text.any { it in "+-*/^" } && mathRegex.matches(text) && text.length >= 3) {
            return NluIntent.MathQuery(text)
        }

        // 9. Web Search
        for (regex in webSearchRegex) {
            val match = regex.find(text)
            if (match != null) {
                val q = match.groupValues[1].trim()
                if (q.isNotEmpty()) return NluIntent.WebSearch(q)
            }
        }

        // 10. Open App intent
        for (regex in openAppRegex) {
            val match = regex.find(text)
            if (match != null) {
                val target = match.groupValues[1].trim().trimEnd('.', '?', '!')
                if (target.isNotEmpty() && target.length <= 40) {
                    return NluIntent.OpenApp(target)
                }
            }
        }

        return NluIntent.Conversation(detectLanguage(text))
    }

    /**
     * Safe recursive-descent math evaluator without eval/script engines.
     */
    fun evaluateMath(raw: String): Double? {
        val expr = raw.replace(" ", "").replace("×", "*").replace("÷", "/")
        return runCatching {
            val parser = MathParser(expr)
            val result = parser.parseExpression()
            if (parser.pos != expr.length || result.isNaN() || result.isInfinite()) null else result
        }.getOrNull()
    }

    private class MathParser(private val expr: String) {
        var pos = 0

        private fun peek(): Char? = expr.getOrNull(pos)

        fun parseExpression(): Double {
            var x = parseTerm()
            while (peek() == '+' || peek() == '-') {
                val op = expr[pos++]
                val rhs = parseTerm()
                x = if (op == '+') x + rhs else x - rhs
            }
            return x
        }

        private fun parseTerm(): Double {
            var x = parseFactor()
            while (peek() == '*' || peek() == '/' || peek() == '%') {
                val op = expr[pos++]
                val rhs = parseFactor()
                x = when (op) {
                    '*' -> x * rhs
                    '/' -> x / rhs
                    else -> x % rhs
                }
            }
            return x
        }

        private fun parseFactor(): Double {
            if (peek() == '+') { pos++; return parseFactor() }
            if (peek() == '-') { pos++; return -parseFactor() }
            if (peek() == '(') {
                pos++
                val v = parseExpression()
                if (peek() == ')') pos++
                return v
            }
            val start = pos
            while (peek()?.isDigit() == true || peek() == '.') pos++
            if (start == pos) error("Invalid token")
            var base = expr.substring(start, pos).toDouble()
            if (peek() == '^') {
                pos++
                base = Math.pow(base, parseFactor())
            }
            return base
        }
    }
}
