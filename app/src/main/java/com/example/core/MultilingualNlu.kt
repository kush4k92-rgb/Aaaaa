package com.example.core

import java.util.Locale

sealed class NluIntent {
    data object Interrupt : NluIntent()
    data class NegatedAction(val rawText: String, val reason: String) : NluIntent()
    data class QuotedOrTranslation(val rawText: String) : NluIntent()
    data class QuestionOnly(val rawText: String, val detectedLanguage: String) : NluIntent()
    data class SelectReferent(val index: Int, val resolvedItem: String) : NluIntent()
    data class OpenApp(val appQuery: String, val actionQuery: String? = null) : NluIntent()
    data class SendMessage(val appQuery: String, val contactName: String, val messageText: String) : NluIntent()
    data class CallContact(val contactName: String) : NluIntent()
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
 * Hardened multilingual NLU pre-parser supporting Hindi, Hinglish, Roman Hindi, Bhojpuri, and English.
 * - Highest priority: "Ruko" / "Stop" interrupts active TTS, streaming, and running tasks immediately.
 * - Strictly separates quotes, translations ("Translate 'open YouTube'"), questions, and negations
 *   ("YouTube mat kholo") from device tool dispatch -> ZERO app launches.
 * - Safely manages referent lists (e.g. "dusra wala") without acting on stale or cleared lists.
 * - Deterministic local math & currency/GST parser (no eval).
 */
object MultilingualNlu {
    private val interruptTokens = setOf(
        "ruko", "ruk ja", "ruk jao", "stop", "chup", "band karo", "bas karo",
        "pause", "wait", "halt", "cancel", "thamo", "ruka", "रुको", "रुक जाओ", "बंद करो", "बस"
    )

    private val negationPatterns = listOf(
        Regex("\\bmat\\b", RegexOption.IGNORE_CASE),
        Regex("\\bna\\s+(kholo|kholi|kholna|chalao|bajao|karo|bhejo)\\b", RegexOption.IGNORE_CASE),
        Regex("\\bnahi\\s+(kholna|kholo|chahiye|karna|chala)\\b", RegexOption.IGNORE_CASE),
        Regex("\\bdon'?t\\s+(open|launch|start|turn|play|send|call)\\b", RegexOption.IGNORE_CASE),
        Regex("\\bdo not\\s+(open|launch|start|turn|play|send|call)\\b", RegexOption.IGNORE_CASE),
        Regex("\\bnever\\s+(open|launch|start)\\b", RegexOption.IGNORE_CASE),
        Regex("मत\\s*(खोलो|खोलना|चलाओ|करो|बजाओ)"),
        Regex("नहीं\\s*(खोलना|चाहिए|करना)"),
        Regex("ना\\s*(खोली|खोलो)")
    )

    private val quoteTranslationPatterns = listOf(
        Regex("[\"“'][^\"”']+[\"”']"),
        Regex("\\b(translate|anuvad|translation|matlab|arth|meaning of|how do you say|bolte hain)\\b", RegexOption.IGNORE_CASE),
        Regex("(अनुवाद|मतलब|अर्थ|कैसे बोलते)")
    )

    private val questionPatterns = listOf(
        Regex("\\?\\s*$"),
        Regex("^(what|why|how|when|where|who|which|is|are|can|could|should|do|does|did|kya|kaise|kyon|kab|kahan|kaun|kaha)\\b", RegexOption.IGNORE_CASE),
        Regex("^(क्या|कैसे|क्यों|कब|कहाँ|कौन)\\b")
    )

    private val devanagariAppAliases = mapOf(
        "यूट्यूब" to "youtube",
        "यू ट्यूब" to "youtube",
        "व्हाट्सएप" to "whatsapp",
        "व्हाट्सऐप" to "whatsapp",
        "वाट्सएप" to "whatsapp",
        "कैमरा" to "camera",
        "कैलकुलेटर" to "calculator",
        "गूगल" to "google",
        "क्रोम" to "chrome",
        "जीमेल" to "gmail",
        "मैप्स" to "maps",
        "सेटिंग्स" to "settings"
    )

    private val romanAliasNorm = mapOf(
        "yt" to "youtube",
        "utube" to "youtube",
        "youtbe" to "youtube",
        "yutube" to "youtube",
        "you tube" to "youtube",
        "wa" to "whatsapp",
        "wtsp" to "whatsapp",
        "whtsp" to "whatsapp",
        "whatsap" to "whatsapp",
        "watsapp" to "whatsapp",
        "wathapp" to "whatsapp",
        "whastapp" to "whatsapp",
        "whats app" to "whatsapp",
        "whatsup" to "whatsapp",
        "wathap" to "whatsapp",
        "calc" to "calculator",
        "cam" to "camera",
        "insta" to "instagram",
        "instgram" to "instagram",
        "fb" to "facebook",
        "tele" to "telegram",
        "telgram" to "telegram"
    )

    private val sendMessageRegex = listOf(
        // e.g. "open wathapp Vinay He message karo" / "open whatsapp Rahul Hello msg karo"
        Regex("^(?:open|launch|start|kholo)\\s+(\\S+)\\s+([A-Za-z][A-Za-z0-9]*)\\s+(.+?)\\s+(?:message|msg|text)\\s+(?:karo|bhejo|send karo|send|kar do|bhej do)$", RegexOption.IGNORE_CASE),
        // e.g. "whatsapp par Vinay ko He message karo" / "whatsapp pe Rahul ko Hello bhejo"
        Regex("^(\\S+)\\s+(?:par|pe|per|mein|me|on|in)\\s+([A-Za-z][A-Za-z0-9]*)\\s+(?:ko|to)\\s+(.+?)\\s+(?:message|msg|text)\\s+(?:karo|bhejo|send karo|send|kar do|bhej do)$", RegexOption.IGNORE_CASE),
        // e.g. "send message to Vinay on whatsapp saying Hello"
        Regex("^(?:send|message|msg|text)\\s+(?:a\\s+)?(?:message|msg|text)?\\s*(?:to\\s+)?([A-Za-z][A-Za-z0-9]*)\\s+(?:on|via|in)\\s+(\\S+)\\s+(?:saying|text|:)?\\s*(.+)$", RegexOption.IGNORE_CASE),
        // e.g. "Vinay ko whatsapp par He message karo"
        Regex("^([A-Za-z][A-Za-z0-9]*)\\s+ko\\s+(\\S+)\\s+(?:par|pe|per|mein|me)\\s+(.+?)\\s+(?:message|msg|text|bhejo|karo|send)(?:\\s+(?:karo|bhejo|kar do))?$", RegexOption.IGNORE_CASE)
    )

    private val callContactRegex = listOf(
        Regex("^(?:call|dial|phone)\\s+([A-Za-z][A-Za-z0-9 ]{1,28})$", RegexOption.IGNORE_CASE),
        Regex("^([A-Za-z][A-Za-z0-9 ]{1,28})\\s+ko\\s+(?:call|phone)\\s+(?:karo|lagao|kar do)$", RegexOption.IGNORE_CASE)
    )

    private val openAppRegex = listOf(
        Regex("^(?:open|launch|start|kholo|chalu karo|khol do|kholi|khol|खोलो|खोल दो|चलाओ)\\s+(.+?)$", RegexOption.IGNORE_CASE),
        Regex("^(.+?)\\s+(?:open karo|open kar|kholo|khol do|chalu karo|kholi|khol|खोलो|खोल दो|चलाओ)$", RegexOption.IGNORE_CASE)
    )

    private val compoundAppActionRegex = listOf(
        // e.g. "YouTube par short video chalao" / "YouTube pe lo-fi music play karo" / "YouTube me cricket search karo"
        Regex("^(.+?)\\s+(?:par|pe|per|mein|me|on|in|पर|में)\\s+(.+?)\\s+(?:chalao|chala do|bajao|play karo|play|search karo|dhundho|dikhao|dekhna|kholo|चलाओ|सर्च करो|दिखाओ|बजाओ)$", RegexOption.IGNORE_CASE),
        // e.g. "open YouTube and play short video" / "open YouTube play short video" / "open YouTube search lo-fi"
        Regex("^(?:open|launch|start|kholo|खोलो)\\s+(youtube|yt|यूट्यूब|spotify|chrome|google|instagram|insta|maps|music|whatsapp|wa|telegram|browser)(?:\\s+(?:and|aur|,|then|par|pe|on|in))?\\s+(?:play|search|watch|find|open|show|chalao|dikhao|bajao|dhundho)?\\s*(.+)$", RegexOption.IGNORE_CASE)
    )

    private val taskRegex = listOf(
        Regex("^(?:add task|create task|remind me to|task add karo|yaad dila dena|kaam jod do)[:\\s]+(.+)$", RegexOption.IGNORE_CASE)
    )

    private val webSearchRegex = listOf(
        Regex("^(?:search for|google|web search|search karo|dhundho)[:\\s]+(.+)$", RegexOption.IGNORE_CASE)
    )

    private val ordinalMap = mapOf(
        "first" to 0, "1st" to 0, "pehla" to 0, "pehla wala" to 0, "1" to 0, "एक" to 0, "पहला" to 0,
        "second" to 1, "2nd" to 1, "dusra" to 1, "doosra" to 1, "dusra wala" to 1, "doosra wala" to 1, "2" to 1, "दो" to 1, "दूसरा" to 1,
        "third" to 2, "3rd" to 2, "tisra" to 2, "teesra" to 2, "tisra wala" to 2, "3" to 2, "तीन" to 2, "तीसरा" to 2,
        "fourth" to 3, "4th" to 3, "chautha" to 3, "chautha wala" to 3, "4" to 3
    )

    // Referent state guarded by epoch & TTL so stale/cleared lists are never acted on
    private var activeReferents: List<String> = emptyList()
    private var referentCreatedAtMs: Long = 0L
    private const val REFERENT_TTL_MS = 120_000L

    fun setReferentList(items: List<String>, nowMs: Long = System.currentTimeMillis()) {
        activeReferents = items.toList()
        referentCreatedAtMs = nowMs
    }

    fun clearReferents() {
        activeReferents = emptyList()
        referentCreatedAtMs = 0L
    }

    fun currentReferents(nowMs: Long = System.currentTimeMillis()): List<String> {
        if (activeReferents.isEmpty()) return emptyList()
        if (nowMs - referentCreatedAtMs > REFERENT_TTL_MS) {
            clearReferents()
            return emptyList()
        }
        return activeReferents
    }

    fun detectLanguage(input: String): String {
        val text = input.trim()
        val hasDevanagari = text.any { it in '\u0900'..'\u097F' }
        val lower = text.lowercase(Locale.ROOT)
        val bhojpuriHints = listOf("hamar", "tohar", "baani", "kahi", "kaisan", "rauwa", "na kholi", "hamaar", "ka haal ba")
        val hinglishHints = listOf("kholo", "ruko", "mat ", "karo", "mera", "kaise", "hai", "kya", "nahi", "chalu", "band", "yaad", "awaz", "batao", "wala")
        return when {
            hasDevanagari && (text.contains("बा") || text.contains("रउआ") || text.contains("का हाल")) -> "Bhojpuri"
            hasDevanagari -> "Hindi"
            bhojpuriHints.any { lower.contains(it) } -> "Bhojpuri"
            hinglishHints.any { lower.contains(it) } -> "Hinglish"
            else -> "English"
        }
    }

    fun normalizeAppQuery(raw: String): String {
        var cleaned = raw.trim().trimEnd('.', '?', '!', '।')
        devanagariAppAliases.forEach { (dev, latin) ->
            if (cleaned.contains(dev)) {
                cleaned = cleaned.replace(dev, latin)
            }
        }
        val lower = cleaned.lowercase(Locale.ROOT)
        return romanAliasNorm[lower] ?: lower
    }

    fun parse(rawInput: String, nowMs: Long = System.currentTimeMillis()): NluIntent {
        val text = rawInput.trim()
        if (text.isEmpty()) return NluIntent.Conversation("English")
        val lower = text.lowercase(Locale.ROOT)
        val cleanInterrupt = lower.trimEnd('.', '!', '?', ',', '।', ';', ':').trim()

        // 1. Interruption check (highest priority)
        if (interruptTokens.any {
                cleanInterrupt == it ||
                    cleanInterrupt == "$it jarvis" ||
                    cleanInterrupt == "jarvis $it" ||
                    cleanInterrupt.startsWith("$it ")
            }
        ) {
            return NluIntent.Interrupt
        }

        // 2. Quoted or translation check (MUST NOT execute quoted actions)
        if (quoteTranslationPatterns.any { it.containsMatchIn(text) }) {
            return NluIntent.QuotedOrTranslation(text)
        }

        // 3. Negation safety gate (e.g. "YouTube mat kholo", "यूट्यूब मत खोलो")
        if (negationPatterns.any { it.containsMatchIn(text) }) {
            return NluIntent.NegatedAction(
                rawText = text,
                reason = "Negation detected locally — action blocked before tool dispatch."
            )
        }

        // 4. Question check (questions like "kya youtube kholu?" or "should I open youtube?" do not auto-launch)
        if (questionPatterns.any { it.containsMatchIn(text) } && !looksLikePureMath(text)) {
            return NluIntent.QuestionOnly(text, detectLanguage(text))
        }

        // 5. Referent selection ("dusra wala", "second one") — ONLY when valid non-stale list exists
        val refs = currentReferents(nowMs)
        val ordinalMatch = ordinalMap.entries.firstOrNull { (k, _) ->
            lower == k || lower == "$k wala" || lower == "$k open karo" || lower == "open $k"
        }
        if (ordinalMatch != null && refs.isNotEmpty() && ordinalMatch.value in refs.indices) {
            val chosen = refs[ordinalMatch.value]
            clearReferents()
            return NluIntent.SelectReferent(ordinalMatch.value, chosen)
        }

        // 6. Flashlight / Torch
        if (lower.contains("torch on") || lower.contains("flashlight on") || lower.contains("light chalu") || lower.contains("flash on") || lower.contains("torch chalu")) {
            return NluIntent.ToggleTorch(true)
        }
        if (lower.contains("torch off") || lower.contains("flashlight off") || lower.contains("light band") || lower.contains("flash off") || lower.contains("torch band")) {
            return NluIntent.ToggleTorch(false)
        }

        // 7. Volume controls
        if (lower.contains("volume up") || lower.contains("awaz badhao") || lower.contains("sound badhao") || lower.contains("increase volume")) {
            return NluIntent.AdjustVolume(VolumeDirection.UP)
        }
        if (lower.contains("volume down") || lower.contains("awaz kam") || lower.contains("sound kam") || lower.contains("decrease volume")) {
            return NluIntent.AdjustVolume(VolumeDirection.DOWN)
        }
        if (lower == "mute" || lower.contains("awaz band") || lower.contains("mute volume") || lower.contains("silent media")) {
            return NluIntent.AdjustVolume(VolumeDirection.MUTE)
        }

        // 8. System Settings Panels
        when {
            lower.contains("wifi setting") || lower.contains("open wifi") || lower.contains("wifi kholo") -> return NluIntent.OpenSystemSetting("wifi")
            lower.contains("bluetooth setting") || lower.contains("open bluetooth") || lower.contains("bluetooth kholo") -> return NluIntent.OpenSystemSetting("bluetooth")
            lower.contains("dnd setting") || lower.contains("do not disturb") -> return NluIntent.OpenSystemSetting("dnd")
            lower.contains("display setting") || lower.contains("brightness setting") -> return NluIntent.OpenSystemSetting("display")
            lower.contains("sound setting") -> return NluIntent.OpenSystemSetting("sound")
        }

        // 9. Create Task
        for (regex in taskRegex) {
            val match = regex.find(text)
            if (match != null) {
                val title = match.groupValues[1].trim()
                if (title.isNotEmpty()) return NluIntent.CreateTask(title)
            }
        }

        // 10. Pure Math / Currency / Percentage Expression (e.g. "₹2,500 - 20% + 18% GST")
        if (looksLikePureMath(text) && evaluateMath(text) != null) {
            return NluIntent.MathQuery(text)
        }

        // 11. Web Search
        for (regex in webSearchRegex) {
            val match = regex.find(text)
            if (match != null) {
                val q = match.groupValues[1].trim()
                if (q.isNotEmpty()) return NluIntent.WebSearch(q)
            }
        }

        // 11b. Compound Messaging Intent (e.g. "open wathapp Vinay He message karo")
        sendMessageRegex[0].find(text)?.let { m ->
            val app = normalizeAppQuery(m.groupValues[1])
            val contact = m.groupValues[2].trim()
            val msg = m.groupValues[3].trim()
            if (app.isNotEmpty() && contact.isNotEmpty() && msg.isNotEmpty()) {
                return NluIntent.SendMessage(app, contact, msg)
            }
        }
        sendMessageRegex[1].find(text)?.let { m ->
            val app = normalizeAppQuery(m.groupValues[1])
            val contact = m.groupValues[2].trim()
            val msg = m.groupValues[3].trim()
            if (app.isNotEmpty() && contact.isNotEmpty() && msg.isNotEmpty()) {
                return NluIntent.SendMessage(app, contact, msg)
            }
        }
        sendMessageRegex[2].find(text)?.let { m ->
            val contact = m.groupValues[1].trim()
            val app = normalizeAppQuery(m.groupValues[2])
            val msg = m.groupValues[3].trim()
            if (app.isNotEmpty() && contact.isNotEmpty() && msg.isNotEmpty()) {
                return NluIntent.SendMessage(app, contact, msg)
            }
        }
        sendMessageRegex[3].find(text)?.let { m ->
            val contact = m.groupValues[1].trim()
            val app = normalizeAppQuery(m.groupValues[2])
            val msg = m.groupValues[3].trim()
            if (app.isNotEmpty() && contact.isNotEmpty() && msg.isNotEmpty()) {
                return NluIntent.SendMessage(app, contact, msg)
            }
        }

        // 11c. Call Contact Intent
        for (regex in callContactRegex) {
            val m = regex.find(text)
            if (m != null) {
                val contact = m.groupValues[1].trim().trimEnd('.', '?', '!')
                if (contact.isNotEmpty() && !contact.equals("me", ignoreCase = true)) {
                    return NluIntent.CallContact(contact)
                }
            }
        }

        // 12a. Compound app + action command (e.g. "open YouTube play short video", "YouTube par short video chalao")
        for (regex in compoundAppActionRegex) {
            val match = regex.find(text)
            if (match != null) {
                val appTarget = normalizeAppQuery(match.groupValues[1])
                val rawAction = match.groupValues[2].trim().trimEnd('.', '?', '!', '।')
                val cleanAction = rawAction
                    .replace(Regex("^(?:play|search|watch|find|for|and|aur)\\s+", RegexOption.IGNORE_CASE), "")
                    .trim()
                if (appTarget.isNotEmpty() && appTarget.length <= 32) {
                    return NluIntent.OpenApp(appTarget, cleanAction.ifBlank { null })
                }
            }
        }

        // 12b. Open App intent (also separates trailing action keywords from known app names)
        for (regex in openAppRegex) {
            val match = regex.find(text)
            if (match != null) {
                val rawTarget = match.groupValues[1].trim()
                val (appPart, actionPart) = splitAppAndAction(rawTarget)
                val normalizedTarget = normalizeAppQuery(appPart)
                if (normalizedTarget.isNotEmpty() && normalizedTarget.length <= 40) {
                    return NluIntent.OpenApp(normalizedTarget, actionPart)
                }
            }
        }

        return NluIntent.Conversation(detectLanguage(text))
    }

    private val knownAppPrefixes = listOf(
        "youtube", "yt", "यूट्यूब", "whatsapp", "wa", "instagram", "insta",
        "spotify", "chrome", "google", "maps", "gmail", "camera", "calculator",
        "telegram", "facebook", "fb", "settings"
    )

    private fun splitAppAndAction(raw: String): Pair<String, String?> {
        val cleaned = raw.trim().trimEnd('.', '?', '!', '।')
        val lower = cleaned.lowercase(Locale.ROOT)
        for (prefix in knownAppPrefixes) {
            if (lower.startsWith("$prefix ")) {
                val tail = cleaned.substring(prefix.length).trim()
                    .replace(Regex("^(?:and|aur|par|pe|on|in|me|mein)\\s+", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("^(?:play|search|watch|find|open|show|chalao|dikhao|bajao)\\s+", RegexOption.IGNORE_CASE), "")
                    .trim()
                return cleaned.substring(0, prefix.length) to tail.ifBlank { null }
            }
        }
        return cleaned to null
    }

    private fun looksLikePureMath(text: String): Boolean {
        val cleaned = sanitizeMathString(text)
        return cleaned.isNotEmpty() &&
            cleaned.any { it.isDigit() } &&
            cleaned.any { it in "+-*/^%" } &&
            cleaned.all { it.isDigit() || it in "+-*/().^%" }
    }

    private fun sanitizeMathString(raw: String): String {
        return raw
            .replace("₹", "")
            .replace("$", "")
            .replace("€", "")
            .replace(",", "")
            .replace("×", "*")
            .replace("÷", "/")
            .replace(Regex("\\b(gst|tax|discount|off|rs|inr|equals|=)\\b", RegexOption.IGNORE_CASE), "")
            .replace(" ", "")
            .trim()
    }

    /**
     * Safe recursive-descent math evaluator supporting currency & sequential percentage adjustments
     * (e.g. "₹2,500 - 20% + 18% GST" -> 2360.0) without any eval/script engine.
     */
    fun evaluateMath(raw: String): Double? {
        val expr = sanitizeMathString(raw)
        if (expr.isEmpty()) return null
        return runCatching {
            val parser = MathParser(expr)
            val result = parser.parseExpression()
            if (parser.pos != expr.length || result.isNaN() || result.isInfinite()) null else result
        }.getOrNull()
    }

    private data class TermResult(val value: Double, val isPercent: Boolean)

    private class MathParser(private val expr: String) {
        var pos = 0

        private fun peek(): Char? = expr.getOrNull(pos)

        fun parseExpression(): Double {
            val first = parseTerm()
            var x = if (first.isPercent) first.value / 100.0 else first.value
            while (peek() == '+' || peek() == '-') {
                val op = expr[pos++]
                val rhs = parseTerm()
                x = if (rhs.isPercent) {
                    val delta = x * (rhs.value / 100.0)
                    if (op == '+') x + delta else x - delta
                } else {
                    if (op == '+') x + rhs.value else x - rhs.value
                }
            }
            return x
        }

        private fun parseTerm(): TermResult {
            var x = parseFactor()
            while (peek() == '*' || peek() == '/') {
                val op = expr[pos++]
                val rhs = parseFactor()
                val lhsVal = if (x.isPercent) x.value / 100.0 else x.value
                val rhsVal = if (rhs.isPercent) rhs.value / 100.0 else rhs.value
                x = TermResult(if (op == '*') lhsVal * rhsVal else lhsVal / rhsVal, false)
            }
            return x
        }

        private fun parseFactor(): TermResult {
            if (peek() == '+') { pos++; return parseFactor() }
            if (peek() == '-') {
                pos++
                val inner = parseFactor()
                return TermResult(-inner.value, inner.isPercent)
            }
            if (peek() == '(') {
                pos++
                val v = parseExpression()
                if (peek() == ')') pos++
                val isPct = if (peek() == '%') { pos++; true } else false
                return TermResult(v, isPct)
            }
            val start = pos
            while (peek()?.isDigit() == true || peek() == '.') pos++
            if (start == pos) error("Invalid token")
            var base = expr.substring(start, pos).toDouble()
            if (peek() == '^') {
                pos++
                val exp = parseFactor()
                base = Math.pow(base, if (exp.isPercent) exp.value / 100.0 else exp.value)
            }
            val isPct = if (peek() == '%') { pos++; true } else false
            return TermResult(base, isPct)
        }
    }
}
