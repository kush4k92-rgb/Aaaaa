package com.example.core

import java.util.Locale

sealed class NluIntent {
    data object Interrupt : NluIntent()
    data class NegatedAction(val rawText: String, val reason: String) : NluIntent()
    data class QuotedOrTranslation(val rawText: String) : NluIntent()
    data class QuestionOnly(val rawText: String, val detectedLanguage: String) : NluIntent()
    data class SelectReferent(val index: Int, val resolvedItem: String) : NluIntent()
    data class OpenApp(val appQuery: String, val actionQuery: String? = null) : NluIntent()
    data class AppAutomation(val appQuery: String, val goal: String, val rawCommand: String) : NluIntent()
    data class SendMessage(val appQuery: String, val contactName: String, val messageText: String) : NluIntent()
    data class CallContact(val contactName: String) : NluIntent()
    data class AiCallRequest(val contactName: String, val instruction: String, val rawCommand: String) : NluIntent()
    data class ToggleTorch(val enable: Boolean) : NluIntent()
    data class AdjustVolume(val direction: VolumeDirection) : NluIntent()
    data class SetVolumePercent(val percent: Int) : NluIntent()
    data class SetStreamVolume(val stream: String, val direction: VolumeDirection? = null, val percent: Int? = null) : NluIntent()
    data class SetRingerMode(val mode: String) : NluIntent()
    data class ToggleSpeakerphone(val enable: Boolean) : NluIntent()
    data class SetAlarm(val hour: Int, val minute: Int, val label: String = "") : NluIntent()
    data class SetTimer(val seconds: Int, val label: String = "") : NluIntent()
    data class DeviceStatusQuery(val target: String) : NluIntent()
    data class NotificationControl(val action: String, val target: String = "", val replyText: String = "") : NluIntent()
    data class AccessibilityControl(val action: String) : NluIntent()
    data class OpenSystemSetting(val target: String) : NluIntent()
    data class MediaControl(val action: MediaAction) : NluIntent()
    data class GlobalNav(val action: GlobalNavAction) : NluIntent()
    data class InAppSearch(val query: String) : NluIntent()
    data class InAppOpenSection(val section: String) : NluIntent()
    data class InAppSelectItem(val index: Int, val rawText: String) : NluIntent()
    data class CreateTask(val title: String) : NluIntent()
    data class MathQuery(val expression: String) : NluIntent()
    data class WebSearch(val query: String) : NluIntent()
    data class Conversation(val detectedLanguage: String) : NluIntent()
}

enum class VolumeDirection { UP, DOWN, MUTE }
enum class MediaAction { PLAY, PAUSE, NEXT, PREVIOUS }
enum class GlobalNavAction { BACK, HOME, RECENTS, NOTIFICATIONS, SCROLL_UP, SCROLL_DOWN, SWIPE_LEFT, SWIPE_RIGHT }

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
        Regex("\\bdon'?t\\s+(open|launch|start|turn|play|pause|stop|close|go|search|mute|skip|scroll|send|call)\\b", RegexOption.IGNORE_CASE),
        Regex("\\bdo not\\s+(open|launch|start|turn|play|pause|stop|close|go|search|mute|skip|scroll|send|call)\\b", RegexOption.IGNORE_CASE),
        Regex("\\bnever\\s+(open|launch|start|play|pause|go|send|call)\\b", RegexOption.IGNORE_CASE),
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
        "गूगल प्ले स्टोर" to "play store",
        "गूगल प्ले" to "play store",
        "प्ले स्टोर" to "play store",
        "प्लेस्टोर" to "play store",
        "यूट्यूब" to "youtube",
        "यू ट्यूब" to "youtube",
        "व्हाट्सएप" to "whatsapp",
        "व्हाट्सऐप" to "whatsapp",
        "वाट्सएप" to "whatsapp",
        "वॉट्सऐप" to "whatsapp",
        "इंस्टाग्राम" to "instagram",
        "इंस्टा" to "instagram",
        "टेलीग्राम" to "telegram",
        "फेसबुक" to "facebook",
        "स्पॉटिफाई" to "spotify",
        "कैमरा" to "camera",
        "कैलकुलेटर" to "calculator",
        "गूगल मैप्स" to "maps",
        "गूगल क्रोम" to "chrome",
        "गूगल" to "google",
        "क्रोम" to "chrome",
        "जीमेल" to "gmail",
        "मैप्स" to "maps",
        "सेटिंग्स" to "settings",
        "फाइल मैनेजर" to "files",
        "फ़ाइल मैनेजर" to "files",
        "फाइल" to "files",
        "फ़ाइल" to "files",
        "मैसेज" to "messages",
        "डायलर" to "phone"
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
        "whtsapp" to "whatsapp",
        "whatsaap" to "whatsapp",
        "wathsp" to "whatsapp",
        "whatsap" to "whatsapp",
        "watsapp" to "whatsapp",
        "watsap" to "whatsapp",
        "wathapp" to "whatsapp",
        "whastapp" to "whatsapp",
        "whasapp" to "whatsapp",
        "whatapp" to "whatsapp",
        "whats app" to "whatsapp",
        "whatsup" to "whatsapp",
        "wathap" to "whatsapp",
        "playstore" to "play store",
        "playstor" to "play store",
        "plystore" to "play store",
        "play stor" to "play store",
        "playstoe" to "play store",
        "googleplay" to "play store",
        "google play" to "play store",
        "google play store" to "play store",
        "gplay" to "play store",
        "utub" to "youtube",
        "calc" to "calculator",
        "cam" to "camera",
        "insta" to "instagram",
        "instgram" to "instagram",
        "instagrm" to "instagram",
        "fb" to "facebook",
        "tele" to "telegram",
        "telgram" to "telegram",
        "telegrm" to "telegram",
        "filemanager" to "files",
        "file manager" to "files",
        "chrom" to "chrome",
        "crome" to "chrome",
        "setings" to "settings",
        "setting" to "settings",
        "gamil" to "gmail",
        "calender" to "calendar",
        "chr" to "chrome"
    )

    private val leadingFillers = setOf(
        "ko", "se", "pe", "par", "per", "mein", "me", "to", "on", "in",
        "karke", "kar", "do", "karo", "bhejo", "bhej", "wala", "wali", "wale",
        "uski", "uske", "usko", "wahan", "yahan", "ye", "wo",
        "jara", "zara", "please", "pls", "bhai", "yaar", "ek", "and", "aur", "then",
        "जरा", "को", "से", "पर", "पे", "में", "करके", "वाला", "वाली", "वाले", "उसकी", "उसके", "वहाँ", "ओपन", "खोलकर"
    )

    private val trailingFillers = setOf(
        "ko", "se", "pe", "par", "per", "mein", "me",
        "karke", "kar", "do", "karo", "bhejo", "bhej", "bhejiye", "send", "wala", "wali", "wale",
        "uski", "uske", "usko", "wahan", "yahan",
        "message", "massege", "massge", "mesage", "maseg", "msg", "text", "sms", "please", "pls", "jara", "zara",
        "जरा", "को", "से", "पर", "पे", "में", "करके", "करो", "भेजो", "भेजिये", "कर", "दो", "मैसेज", "मेसेज", "संदेश", "वाला", "उसकी", "उसके", "वहाँ"
    )

    private val sendMessageRegex = listOf(
        // 0: "open wathapp Vinay ko hello message karo" / "open whatsaap Rahul Hello massege karo"
        Regex("^(?:open|launch|start|kholo|kholdo|खोलो)\\s+(\\S+)\\s+(?:and\\s+|aur\\s+|karke\\s+|करके\\s+)?([^\\s,]+)\\s+(?:ko\\s+|to\\s+|को\\s+)?(.+?)\\s+(?:message|massege|massge|mesage|maseg|msg|text|sms|मैसेज|मेसेज|संदेश)(?:\\s+(?:karo|bhejo|bhejiye|send\\s+karo|send|kar\\s+do|bhej\\s+do|करो|भेजो|भेजिये|कर\\s+दो|भेज\\s+दो))?$", RegexOption.IGNORE_CASE),
        // 1: "whatsapp open karke Vinay ko hello message karo" / "व्हाट्सएप ओपन करके विनय को हेलो मैसेज करो" / "whatsapp par Vinay ko Hello bhejo"
        Regex("^(.+?)\\s+(?:open\\s+karke|open\\s+kar\\s+ke|khol\\s*kar|kholke|khol\\s+karke|kholdo|ओपन\\s+करके|खोल\\s*कर|खोलकर|खोल\\s+के|par|pe|per|mein|me|on|in|पर|में|पे)\\s+([^\\s,]+)\\s+(?:ko|to|को)\\s+(.+?)\\s+(?:message|massege|massge|mesage|maseg|msg|text|sms|मैसेज|मेसेज|संदेश)(?:\\s+(?:karo|bhejo|bhejiye|send\\s+karo|send|kar\\s+do|bhej\\s+do|करो|भेजो|भेजिये|कर\\s+दो|भेज\\s+दो))?$", RegexOption.IGNORE_CASE),
        // 2: "send message to Vinay on whatsapp saying Hello"
        Regex("^(?:send|message|massege|msg|text)\\s+(?:a\\s+)?(?:message|massege|mesage|msg|text)?\\s*(?:to\\s+)?([^\\s,]+)\\s+(?:on|via|in)\\s+(.+?)\\s+(?:saying|text|:)\\s*(.+)$", RegexOption.IGNORE_CASE),
        // 3: "Vinay ko whatsapp par hello message karo" / "विनय को व्हाट्सएप पर हेलो मैसेज करो"
        Regex("^([^\\s,]+)\\s+(?:ko|को)\\s+(.+?)\\s+(?:par|pe|per|mein|me|पर|में|पे)\\s+(.+?)\\s+(?:message|massege|massge|mesage|maseg|msg|text|sms|bhejo|bhejiye|karo|send|मैसेज|मेसेज|संदेश|भेजो|भेजिये|करो)(?:\\s+(?:karo|bhejo|bhejiye|kar\\s+do|bhej\\s+do|करो|भेजो|भेजिये|कर\\s+दो|भेज\\s+दो))?$", RegexOption.IGNORE_CASE),
        // 4: "whatsapp open karke Vinay ko hello bhejo" (no explicit "message" word)
        Regex("^(.+?)\\s+(?:open\\s+karke|open\\s+kar\\s+ke|khol\\s*kar|kholke|ओपन\\s+करके|खोल\\s*कर|खोलकर|par|pe|per|mein|me|on|in|पर|में|पे)\\s+([^\\s,]+)\\s+(?:ko|to|को)\\s+(.+?)\\s+(?:bhejo|bhejiye|bhej\\s+do|send\\s+karo|भेजो|भेजिये|भेज\\s+दो)$", RegexOption.IGNORE_CASE)
    )

    private val aiCallRequestRegex = listOf(
        // "Vinay ko call karo aur pucho wo kab aayega" / "Papa ko call karke batao main 10 minute mein aa raha hun"
        Regex("^([A-Za-z\\u0900-\\u097F][A-Za-z0-9\\u0900-\\u097F ]{0,28})\\s+(?:ko|को)\\s+(?:call|phone|कॉल|फोन)\\s+(?:karo|karke|kar\\s+ke|lagao|laga\\s+ke|lagake|करो|करके|लगाओ|लगाकर)\\s*(?:aur|and|then|to|कि|और)?\\s*(.+)$", RegexOption.IGNORE_CASE),
        // "call Vinay and ask when he is coming" / "phone Papa to tell him I will be late"
        Regex("^(?:call|dial|phone|कॉल|फोन)\\s+([A-Za-z\\u0900-\\u097F][A-Za-z0-9\\u0900-\\u097F ]{0,28})\\s+(?:and|aur|to|karke|then|और|करके)\\s+(.+)$", RegexOption.IGNORE_CASE)
    )

    private val callContactRegex = listOf(
        Regex("^(?:call|dial|phone|कॉल|फोन)\\s+([A-Za-z\\u0900-\\u097F][A-Za-z0-9\\u0900-\\u097F ]{1,28})$", RegexOption.IGNORE_CASE),
        Regex("^([A-Za-z\\u0900-\\u097F][A-Za-z0-9\\u0900-\\u097F ]{1,28})\\s+(?:ko|को)\\s+(?:call|phone|कॉल|फोन)\\s+(?:karo|lagao|lagado|kar\\s+do|करो|लगाओ|लगा\\s+दो|कर\\s+दो)$", RegexOption.IGNORE_CASE)
    )

    private val inAppNavActionRegex = Regex(
        "\\b(profile|account|channel|settings|setting|history|library|subscription|subscriptions|playlist|notification|notifications|upload|comment|like|dislike|subscribe|share|download|downlod|dwnload|install|instoll|uninstall|scroll|back|tap|click|copy|paste|save|delete|edit|open|go to|jao|jaye|ja|dikhao|uski|uske|wahan)\\b|(प्रोफाइल|अकाउंट|चैनल|सेटिंग|सेटिंग्स|हिस्ट्री|लाइब्रेरी|नोटिफिकेशन|डाउनलोड|इंस्टॉल|लाइक|कमेंट|सब्सक्राइब|शेयर|अपलोड|स्क्रॉल|बैक|जाओ|जाइए|दिखाओ|उसकी|उसके|वहाँ)",
        RegexOption.IGNORE_CASE
    )

    private val explicitYoutubeMediaRegex = Regex(
        "\\b(search|dhundo|dhundho|play|song|gana|gaana|music|video|chalao|chala|bajao|baja|lagao|shorts|short|watch|reel|reels)\\b|(सर्च|चलाओ|बजाओ|गाना|वीडियो|ढूंढो|शॉर्ट्स|देखना|लगाओ)",
        RegexOption.IGNORE_CASE
    )

    private val appAutomationRegex = listOf(
        // "<app> open karke <goal>" / "YouTube open karke uski profile per jao" / "प्ले स्टोर ओपन करके फ्री फायर डाउनलोड करो"
        Regex("^(.+?)\\s+(?:open\\s+karke|open\\s+kar\\s+ke|open\\s+kar|khol\\s*kar|kholke|khol\\s+karke|kholdo|ओपन\\s+करके|खोल\\s*कर|खोलकर|खोल\\s+के)\\s+(.+)$", RegexOption.IGNORE_CASE),
        // "<app> jao aur <goal>" / "Play Store jao aur setting mein jakar dekho ki Play Protect on hai ya nahin"
        Regex("^(.+?)\\s+(?:jao|jaake|jakar|jaye|ja|mein\\s+jaake|mein\\s+jakar|me\\s+jakar|me\\s+jaake|pe\\s+jao|par\\s+jao|जाओ|जाकर|में\\s+जाकर)\\s+(?:aur|and|then|phir|फिर|और)\\s+(.+)$", RegexOption.IGNORE_CASE),
        // "open/turn on/torn on <app> and/aur/then/go to <multi-step goal>"
        Regex("^(?:open|launch|start|turn\\s+on|torn\\s+on|kholo|kholdo|खोलो)\\s+(play\\s*stor\\w*|google\\s*play|प्ले\\s*स्टोर|youtube|utube|utub|yt|यूट्यूब|spotify|chrome|crome|क्रोम|google|गूगल|instagram|insta|maps|music|whatsapp|whatsaap|wathapp|wathsp|whatsap|व्हाट्सएप|wa|telegram|browser|settings|setings|सेटिंग्स|files|file\\s*manager|gmail|gamil|जीमेल)\\s+(?:and|aur|then|karke|करके|go\\s+to|par|pe|per|mein|me|on|in|पर|में|पे)?\\s*(.+)$", RegexOption.IGNORE_CASE)
    )

    private val openAppRegex = listOf(
        Regex("^(?:open|launch|start|kholo|kholdo|chalu karo|khol do|kholi|khol|खोलो|खोल दो|चलाओ)\\s+(.+?)$", RegexOption.IGNORE_CASE),
        Regex("^(.+?)\\s+(?:open karo|open kar|kholo|kholdo|khol do|chalu karo|kholi|khol|खोलो|खोल दो|चलाओ)$", RegexOption.IGNORE_CASE)
    )

    private val compoundAppActionRegex = listOf(
        // e.g. "YouTube par short video chalao" / "playstor par free fire downlod karo"
        Regex("^(.+?)\\s+(?:par|pe|per|mein|me|on|in|पर|में|पे)\\s+(.+?)\\s+(?:chalao|chala do|bajao|play karo|play|search karo|dhundho|dikhao|dekhna|kholo|download karo|downlod karo|dwnload karo|install karo|instoll karo|download|downlod|dwnload|install|instoll|चलाओ|सर्च करो|दिखाओ|बजाओ|डाउनलोड करो|इंस्टॉल करो)$", RegexOption.IGNORE_CASE),
        // e.g. "open YouTube and play short video" / "open YouTube play short video" / "open YouTube search lo-fi"
        Regex("^(?:open|launch|start|kholo|kholdo|खोलो)\\s+(youtube|utube|utub|yt|यूट्यूब|spotify|chrome|crome|क्रोम|google|instagram|insta|maps|music|whatsapp|whatsaap|wathapp|wathsp|wa|telegram|browser|play\\s*stor\\w*|प्ले\\s*स्टोर)(?:\\s+(?:and|aur|,|then|par|pe|on|in))?\\s+(?:play|search|watch|find|open|show|download|downlod|dwnload|install|instoll|chalao|dikhao|bajao|dhundho)?\\s*(.+)$", RegexOption.IGNORE_CASE)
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
        var cleaned = raw.trim().trimEnd('.', '?', '!', '।', ',')
            .replace(Regex("\\s+"), " ")
        devanagariAppAliases.forEach { (dev, latin) ->
            if (cleaned.contains(dev)) {
                cleaned = cleaned.replace(dev, latin)
            }
        }
        cleaned = stripFillerParticles(cleaned)
        val lower = cleaned.lowercase(Locale.ROOT)
        return romanAliasNorm[lower] ?: lower
    }

    fun stripFillerParticles(raw: String): String {
        val tokens = raw.trim()
            .trim('"', '\'', '“', '”', '.', ',', '!', '?', '।')
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() }
            .toMutableList()
        while (tokens.isNotEmpty() && tokens.first().lowercase(Locale.ROOT) in leadingFillers) {
            tokens.removeAt(0)
        }
        while (tokens.isNotEmpty() && tokens.last().lowercase(Locale.ROOT) in trailingFillers) {
            tokens.removeAt(tokens.lastIndex)
        }
        return tokens.joinToString(" ").trim()
    }

    private val correctiveNahiRegex = Regex(
        "\\b(?:balki|instead|nahi|nahin)\\b|(?:नहीं|बल्कि)",
        RegexOption.IGNORE_CASE
    )

    internal fun extractCorrectiveAffirmativeClause(text: String): String? {
        val trimmed = text.trim()
        val hasNegOrCorrection = negationPatterns.any { it.containsMatchIn(trimmed) } ||
            correctiveNahiRegex.containsMatchIn(trimmed)
        if (!hasNegOrCorrection) return null
        // Case 1: comma-separated correction, e.g. "WhatsApp mat kholo, YouTube kholo" or "Don't open WhatsApp, open YouTube"
        val commaIdx = trimmed.lastIndexOf(',')
        if (commaIdx in 1 until trimmed.lastIndex) {
            val tail = trimmed.substring(commaIdx + 1).trim()
                .replace(Regex("^(?:balki|instead|but|please|sirf|only|बल्कि|सिर्फ)\\s+", RegexOption.IGNORE_CASE), "")
                .trim()
            if (tail.length >= 3 && !negationPatterns.any { it.containsMatchIn(tail) }) {
                return tail
            }
        }
        // Case 2: inline "nahi/nahin/balki/instead", e.g. "5 baje nahi 7 baje alarm lagao"
        val inlineMatch = Regex(
            "^.+?\\s+(?:nahi|nahin|not|balki|instead|नहीं|बल्कि)\\s+(?:mat\\s+)?(.+)$",
            RegexOption.IGNORE_CASE
        ).find(trimmed)
        if (inlineMatch != null) {
            val tail = inlineMatch.groupValues[1].trim()
                .replace(Regex("^(?:kholo|kholdo|open|karo|lagao|balki|sirf|only)\\s+(?=\\S+\\s+(?:kholo|open|karo|lagao))", RegexOption.IGNORE_CASE), "")
                .trim()
            // Avoid mistakenly treating pure negation like "YouTube nahi kholo" or "Play Protect on hai ya nahin" as a correction
            val tailLower = tail.lowercase(Locale.ROOT)
            val isPureTrailingNegation = tailLower in setOf("kholo", "kholna", "chahiye", "karna", "chala", "hai", "hain", "hua") ||
                tailLower.startsWith("kholna") || tailLower.startsWith("chahiye") ||
                Regex("\\bya\\s+nahi[n]?\\b", RegexOption.IGNORE_CASE).containsMatchIn(trimmed)
            if (!isPureTrailingNegation && tail.length >= 4 && !negationPatterns.any { it.containsMatchIn(tail) }) {
                return tail
            }
        }
        return null
    }

    /**
     * Heuristic detecting multi-step, broken-language, or action-heavy Hindi/Hinglish/English
     * commands that should consult the lightweight LLM JSON intent parser before plain chat.
     */
    fun looksLikeActionRequest(rawInput: String): Boolean {
        val lower = rawInput.trim().lowercase(Locale.ROOT)
        if (lower.isEmpty()) return false
        val effective = if (negationPatterns.any { it.containsMatchIn(rawInput) }) {
            extractCorrectiveAffirmativeClause(rawInput) ?: return false
        } else {
            rawInput
        }
        val effectiveLower = effective.trim().lowercase(Locale.ROOT)
        if (quoteTranslationPatterns.any { it.containsMatchIn(effective) }) return false
        if (questionPatterns.any { it.containsMatchIn(effective) }) return false
        val actionHints = listOf(
            "download", "downlod", "dwnload", "install", "instoll", "uninstall", "click", "tap", "scroll",
            "type", "send", "message", "massege", "massge", "mesage", "maseg", "msg", "call", "sms",
            "open", "turn on", "torn on", "go to", "profile", "account", "channel", "upload", "copy", "paste",
            "kholo", "kholdo", "khol", "karke", "bhejo", "bhejiye", "karo", "kar do", "lagado", "jao", "jaye",
            "brightness", "volume", "rotate", "dnd", "notification", "wifi", "bluetooth",
            "play store", "playstore", "playstor", "whatsapp", "whatsaap", "wathapp", "wathsp",
            "youtube", "utube", "utub", "chrome", "settings", "setings",
            "डाउनलोड", "इंस्टॉल", "ओपन", "खोल", "करके", "भेजो", "मैसेज", "कॉल", "प्ले स्टोर", "व्हाट्सएप", "प्रोफाइल", "जाओ"
        )
        return actionHints.any { effectiveLower.contains(it) }
    }

    fun parse(rawInput: String, nowMs: Long = System.currentTimeMillis()): NluIntent {
        val text = rawInput.trim()
        if (text.isEmpty()) return NluIntent.Conversation("English")
        val lower = text.lowercase(Locale.ROOT)
        val cleanInterrupt = lower.trimEnd('.', '!', '?', ',', '।', ';', ':').trim()

        // 1. Interruption check (highest priority; allow explicit "pause video/music/karo" -> MediaControl)
        val isMediaPauseCommand = Regex(
            "^pause\\s+(?:video|music|song|gaana|playback|track|karo|chalao|kar\\s+do)$",
            RegexOption.IGNORE_CASE
        ).matches(cleanInterrupt)
        if (!isMediaPauseCommand && interruptTokens.any {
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

        // 3. Negation safety gate + corrective negation resolution
        // Pure negations ("YouTube mat kholo") return NegatedAction;
        // Corrective clauses ("WhatsApp mat kholo, YouTube kholo" or "5 baje nahi 7 baje alarm lagao")
        // resolve cleanly to the trailing affirmative intent.
        if (negationPatterns.any { it.containsMatchIn(text) } || correctiveNahiRegex.containsMatchIn(text)) {
            val affirmative = extractCorrectiveAffirmativeClause(text)
            if (affirmative != null && !negationPatterns.any { it.containsMatchIn(affirmative) }) {
                return parse(affirmative, nowMs)
            }
            if (negationPatterns.any { it.containsMatchIn(text) }) {
                return NluIntent.NegatedAction(
                    rawText = text,
                    reason = "Negation detected locally — action blocked before tool dispatch."
                )
            }
        }

        // 3b. Explicit local device telemetry queries (battery %, free storage, network connectivity)
        parseDeviceStatusQuery(lower)?.let { return it }

        // 4. Question check (questions like "kya youtube kholu?" or "should I open youtube?" do not auto-launch)
        if (questionPatterns.any { it.containsMatchIn(text) } && !looksLikePureMath(text)) {
            return NluIntent.QuestionOnly(text, detectLanguage(text))
        }

        // 5. Referent selection ("dusra wala", "second one") — ONLY when valid non-stale list exists;
        //    otherwise parse explicit ordinal/in-app selection ("dusra wala chalao", "pehla kholo")
        val refs = currentReferents(nowMs)
        val ordinalMatch = ordinalMap.entries.firstOrNull { (k, _) ->
            lower == k || lower == "$k wala" || lower == "$k open karo" || lower == "open $k"
        }
        if (ordinalMatch != null && refs.isNotEmpty() && ordinalMatch.value in refs.indices) {
            val chosen = refs[ordinalMatch.value]
            clearReferents()
            return NluIntent.SelectReferent(ordinalMatch.value, chosen)
        }
        parseInAppOrdinal(lower)?.let { idx ->
            return NluIntent.InAppSelectItem(idx, text)
        }

        // 5b. Fast Media Controls (<300ms local)
        parseMediaControl(lower)?.let { action ->
            return NluIntent.MediaControl(action)
        }

        // 5c. Fast Global Navigation & Scroll/Swipe (<300ms local)
        parseGlobalNav(lower)?.let { nav ->
            return NluIntent.GlobalNav(nav)
        }

        // 5d. Accessibility Screenshot & Split-Screen
        parseAccessibilityControl(lower)?.let { return it }

        // 5e. Notifications Read / Clear / Reply
        parseNotificationControl(text, lower)?.let { return it }

        // 5f. Alarm & Timer intents
        parseAlarmIntent(lower)?.let { return it }
        parseTimerIntent(lower)?.let { return it }

        // 6. Flashlight / Torch
        if (lower.contains("torch on") || lower.contains("flashlight on") || lower.contains("light chalu") || lower.contains("flash on") || lower.contains("torch chalu")) {
            return NluIntent.ToggleTorch(true)
        }
        if (lower.contains("torch off") || lower.contains("flashlight off") || lower.contains("light band") || lower.contains("flash off") || lower.contains("torch band")) {
            return NluIntent.ToggleTorch(false)
        }

        // 6b. Ringer Mode & Speakerphone
        parseRingerMode(lower)?.let { return it }
        parseSpeakerphone(lower)?.let { return it }

        // 7. Stream-Specific Volume Controls (alarm/ring/call) then default media volume
        parseStreamVolume(lower)?.let { return it }
        Regex("(?:volume|awaz|sound)\\s*(?:to|ko|at)?\\s*(\\d{1,3})\\s*(?:%|percent|प्रतिशत)", RegexOption.IGNORE_CASE)
            .find(lower)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { pct ->
                return NluIntent.SetVolumePercent(pct.coerceIn(0, 100))
            }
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
            lower.contains("mobile data setting") || lower.contains("data setting") || lower.contains("internet setting") -> return NluIntent.OpenSystemSetting("data")
            lower.contains("hotspot setting") || lower.contains("open hotspot") || lower.contains("hotspot kholo") -> return NluIntent.OpenSystemSetting("hotspot")
            lower.contains("airplane mode") || lower.contains("flight mode") -> return NluIntent.OpenSystemSetting("airplane")
            lower.contains("battery setting") || lower.contains("battery saver") -> return NluIntent.OpenSystemSetting("battery")
            lower.contains("location setting") || lower.contains("gps setting") -> return NluIntent.OpenSystemSetting("location")
            lower.contains("bluetooth setting") || lower.contains("open bluetooth") || lower.contains("bluetooth kholo") -> return NluIntent.OpenSystemSetting("bluetooth")
            lower.contains("dnd setting") || lower.contains("do not disturb") -> return NluIntent.OpenSystemSetting("dnd")
            lower.contains("display setting") || lower.contains("brightness setting") -> return NluIntent.OpenSystemSetting("display")
            lower.contains("sound setting") -> return NluIntent.OpenSystemSetting("sound")
            lower.contains("phone setting") || lower.contains("system setting") || lower.contains("android setting") ->
                return NluIntent.OpenSystemSetting("general")
        }

        // 8b. In-App Fast Sections (<300ms local accessibility control without relaunching foreground app)
        parseInAppSection(lower)?.let { section ->
            return NluIntent.InAppOpenSection(section)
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

        // 11. Web Search (explicit browser/Google/web search)
        for (regex in webSearchRegex) {
            val match = regex.find(text)
            if (match != null) {
                val q = match.groupValues[1].trim()
                if (q.isNotEmpty()) return NluIntent.WebSearch(q)
            }
        }

        // 11a. Fast In-App Search (when user says "search lofi" or "music search karo" without naming another app/browser)
        parseInAppSearch(text, lower)?.let { query ->
            return NluIntent.InAppSearch(query)
        }

        // 11b. Compound Messaging Intent (Latin + Devanagari + Hinglish + typos)
        // Must run BEFORE generic app automation so "whatsapp open karke Vinay ko hello message karo" extracts SendMessage cleanly.
        sendMessageRegex[0].find(text)?.let { m ->
            val app = normalizeAppQuery(m.groupValues[1])
            val contact = stripFillerParticles(m.groupValues[2])
            val msg = stripFillerParticles(m.groupValues[3])
            if (app.isNotEmpty() && contact.isNotEmpty() && msg.isNotEmpty()) {
                return NluIntent.SendMessage(app, contact, msg)
            }
        }
        sendMessageRegex[1].find(text)?.let { m ->
            val app = normalizeAppQuery(m.groupValues[1])
            val contact = stripFillerParticles(m.groupValues[2])
            val msg = stripFillerParticles(m.groupValues[3])
            if (app.isNotEmpty() && contact.isNotEmpty() && msg.isNotEmpty()) {
                return NluIntent.SendMessage(app, contact, msg)
            }
        }
        sendMessageRegex[2].find(text)?.let { m ->
            val contact = stripFillerParticles(m.groupValues[1])
            val app = normalizeAppQuery(m.groupValues[2])
            val msg = stripFillerParticles(m.groupValues[3])
            if (app.isNotEmpty() && contact.isNotEmpty() && msg.isNotEmpty()) {
                return NluIntent.SendMessage(app, contact, msg)
            }
        }
        sendMessageRegex[3].find(text)?.let { m ->
            val contact = stripFillerParticles(m.groupValues[1])
            val app = normalizeAppQuery(m.groupValues[2])
            val msg = stripFillerParticles(m.groupValues[3])
            if (app.isNotEmpty() && contact.isNotEmpty() && msg.isNotEmpty()) {
                return NluIntent.SendMessage(app, contact, msg)
            }
        }
        sendMessageRegex[4].find(text)?.let { m ->
            val app = normalizeAppQuery(m.groupValues[1])
            val contact = stripFillerParticles(m.groupValues[2])
            val msg = stripFillerParticles(m.groupValues[3])
            if (app.isNotEmpty() && contact.isNotEmpty() && msg.isNotEmpty()) {
                return NluIntent.SendMessage(app, contact, msg)
            }
        }

        // 11c-0. Compound AI Call Assistant Intent (e.g. "Vinay ko call karo aur pucho wo kab aayega")
        for (regex in aiCallRequestRegex) {
            val m = regex.find(text)
            if (m != null) {
                val contact = stripFillerParticles(m.groupValues[1])
                val instruction = m.groupValues[2].trim().trimEnd('.', '?', '!', '।')
                    .replace(Regex("^(?:aur|and|then|कि|और)\\s+", RegexOption.IGNORE_CASE), "")
                    .trim()
                if (contact.isNotEmpty() && !contact.equals("me", ignoreCase = true) && instruction.length >= 3) {
                    return NluIntent.AiCallRequest(contact, instruction, text)
                }
            }
        }

        // 11c. Call Contact Intent
        for (regex in callContactRegex) {
            val m = regex.find(text)
            if (m != null) {
                val contact = stripFillerParticles(m.groupValues[1])
                if (contact.isNotEmpty() && !contact.equals("me", ignoreCase = true)) {
                    return NluIntent.CallContact(contact)
                }
            }
        }

        // 11d. Multi-step universal App Automation (e.g. "YouTube open karke uski profile per jao", "Play Store open karke free fire download karo")
        for (regex in appAutomationRegex) {
            val match = regex.find(text)
            if (match != null) {
                val appTarget = normalizeAppQuery(match.groupValues[1])
                val rawGoal = match.groupValues[2].trim().trimEnd('.', '?', '!', '।')
                val cleanGoal = cleanAutomationGoal(rawGoal)
                if (appTarget.isNotEmpty() && appTarget.length <= 36 && cleanGoal.isNotEmpty()) {
                    val isSimpleYoutubeMedia = appTarget == "youtube" &&
                        explicitYoutubeMediaRegex.containsMatchIn(rawGoal) &&
                        !inAppNavActionRegex.containsMatchIn(rawGoal)
                    return if (isSimpleYoutubeMedia) {
                        NluIntent.OpenApp(appTarget, cleanGoal)
                    } else {
                        NluIntent.AppAutomation(appTarget, cleanGoal, text)
                    }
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
                    val hasUiAction = inAppNavActionRegex.containsMatchIn(rawAction) ||
                        inAppNavActionRegex.containsMatchIn(text.substringAfter(match.groupValues[1], ""))
                    val isExplicitMedia = appTarget == "youtube" &&
                        explicitYoutubeMediaRegex.containsMatchIn(text) &&
                        !hasUiAction
                    val isMultiStep = hasUiAction ||
                        appTarget == "play store" ||
                        (appTarget == "youtube" && !isExplicitMedia)
                    return if (isMultiStep) {
                        NluIntent.AppAutomation(appTarget, cleanAutomationGoal(text.substringAfter(match.groupValues[1]).ifBlank { cleanAction }), text)
                    } else {
                        NluIntent.OpenApp(appTarget, cleanAction.ifBlank { null })
                    }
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
                    val shouldAutomate = actionPart != null && (
                        normalizedTarget == "play store" ||
                            inAppNavActionRegex.containsMatchIn(actionPart) ||
                            (normalizedTarget == "youtube" && !explicitYoutubeMediaRegex.containsMatchIn(rawTarget))
                        )
                    return if (shouldAutomate) {
                        NluIntent.AppAutomation(normalizedTarget, cleanAutomationGoal(actionPart), text)
                    } else {
                        NluIntent.OpenApp(normalizedTarget, actionPart)
                    }
                }
            }
        }

        return NluIntent.Conversation(detectLanguage(text))
    }

    private fun cleanAutomationGoal(raw: String): String {
        val cleaned = raw.trim().trimEnd('.', '?', '!', '।')
            .replace(Regex("\\btorn\\s+on\\b", RegexOption.IGNORE_CASE), "turn on")
            .replace(Regex("\\b(downlod|dwnload)\\b", RegexOption.IGNORE_CASE), "download")
            .replace(Regex("\\b(instoll)\\b", RegexOption.IGNORE_CASE), "install")
            .replace(Regex("\\b(per|pr)\\b", RegexOption.IGNORE_CASE), "par")
            .replace(Regex("\\b(ko|se|pe|par|mein|me|karke|kar do|karo|bhejo|bhejiye|bhej do|please|pls)\\b", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("(जरा|को|करके|करो|कर दो|ओपन|खोलकर)"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return cleaned.ifBlank { raw.trim() }
    }

    private val knownAppPrefixes = listOf(
        "google play store", "play store", "playstore", "playstor", "plystore", "प्ले स्टोर",
        "file manager", "files", "youtube", "utube", "utub", "yt", "यूट्यूब",
        "whatsapp", "whatsaap", "wathapp", "wathsp", "whatsap", "व्हाट्सएप", "wa",
        "instagram", "insta", "instagrm", "इंस्टाग्राम", "spotify", "chrome", "crome", "क्रोम",
        "google", "maps", "gmail", "gamil", "camera", "calculator",
        "telegram", "telegrm", "facebook", "fb", "settings", "setings", "सेटिंग्स"
    )

    private fun splitAppAndAction(raw: String): Pair<String, String?> {
        val cleaned = raw.trim().trimEnd('.', '?', '!', '।')
        val lower = cleaned.lowercase(Locale.ROOT)
        for (prefix in knownAppPrefixes) {
            if (lower.startsWith("$prefix ")) {
                val tail = cleaned.substring(prefix.length).trim()
                    .replace(Regex("^(?:and|aur|par|pe|on|in|me|mein|karke|ओपन करके)\\s+", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("^(?:play|search|watch|find|open|show|chalao|dikhao|bajao)\\s+", RegexOption.IGNORE_CASE), "")
                    .trim()
                return cleaned.substring(0, prefix.length) to tail.ifBlank { null }
            }
        }
        return cleaned to null
    }

    private fun parseMediaControl(lower: String): MediaAction? {
        val clean = lower.trimEnd('.', '!', '?', ',', '।').trim()
        return when {
            clean in setOf("pause karo", "pause video", "video pause", "pause music", "pause song", "gaana pause", "playback pause", "video roko", "pause kar do") ->
                MediaAction.PAUSE
            clean in setOf("play", "play karo", "play kar do", "play video", "resume", "resume karo", "wapas chalao", "fir se chalao", "chalao video", "music play") ->
                MediaAction.PLAY
            clean in setOf("next", "next video", "next song", "next track", "agla", "agla chalao", "agla video", "agla gana", "skip", "skip karo") ->
                MediaAction.NEXT
            clean in setOf("previous", "previous video", "previous song", "pichhla", "pichla", "pichhla chalao", "pichla video", "piche wala chalao") ->
                MediaAction.PREVIOUS
            else -> null
        }
    }

    private fun parseGlobalNav(lower: String): GlobalNavAction? {
        val clean = lower.trimEnd('.', '!', '?', ',', '।').trim()
        return when {
            clean in setOf("back", "go back", "back jao", "back karo", "piche jao", "peeche jao", "wapas jao", "वापस जाओ", "पीछे जाओ", "बैक जाओ") ->
                GlobalNavAction.BACK
            clean in setOf("home jao", "go home", "home screen", "home par jao", "होम जाओ") ->
                GlobalNavAction.HOME
            clean in setOf("recent apps", "recents", "recent kholo", "open recents") ->
                GlobalNavAction.RECENTS
            clean in setOf("notification panel kholo", "open notification panel", "open notifications", "notifications panel", "notification bar kholo") ->
                GlobalNavAction.NOTIFICATIONS
            clean in setOf("scroll down", "niche scroll karo", "neeche scroll karo", "niche jao", "neeche karo", "स्क्रॉल डाउन", "नीचे स्क्रॉल करो") ->
                GlobalNavAction.SCROLL_DOWN
            clean in setOf("scroll up", "upar scroll karo", "upar jao", "upar karo", "ऊपर स्क्रॉल", "ऊपर स्क्रॉल करो") ->
                GlobalNavAction.SCROLL_UP
            clean in setOf("swipe left", "left swipe", "left swipe karo") ->
                GlobalNavAction.SWIPE_LEFT
            clean in setOf("swipe right", "right swipe", "right swipe karo") ->
                GlobalNavAction.SWIPE_RIGHT
            else -> null
        }
    }

    private fun parseInAppOrdinal(lower: String): Int? {
        val clean = lower.trimEnd('.', '!', '?', ',', '।').trim()
        val direct = ordinalMap[clean]
        if (direct != null) return direct
        val itemPattern = Regex(
            "^(?:open|play|tap|click|select|chalao|kholo)?\\s*(first|1st|pehla|second|2nd|dusra|doosra|third|3rd|tisra|teesra|fourth|4th|chautha)\\s*(?:wala|wali|one|video|song|result|item|option)?\\s*(?:chalao|kholo|open|play|click|tap|karo)?$",
            RegexOption.IGNORE_CASE
        ).find(clean) ?: return null
        val ord = itemPattern.groupValues[1].lowercase(Locale.ROOT)
        return ordinalMap[ord]
    }

    private fun parseInAppSection(lower: String): String? {
        val clean = lower.trimEnd('.', '!', '?', ',', '।').trim()
        val hasAppPrefix = knownAppPrefixes.any { prefix ->
            prefix != "settings" && prefix != "setings" && prefix != "सेटिंग्स" &&
                (clean.startsWith("$prefix ") || clean.contains(" $prefix "))
        }
        if (hasAppPrefix) return null
        val sectionMap = mapOf(
            "settings" to "settings", "setting" to "settings", "app settings" to "settings",
            "app setting" to "settings", "setings" to "settings", "सेटिंग्स" to "settings",
            "profile" to "profile", "account" to "profile", "my channel" to "profile",
            "you" to "profile", "प्रोफाइल" to "profile",
            "shorts" to "shorts", "short" to "shorts",
            "library" to "library", "subscriptions" to "subscriptions", "subscription" to "subscriptions",
            "downloads" to "downloads", "download" to "downloads", "history" to "history"
        )
        for ((key, normalized) in sectionMap) {
            if (clean == key ||
                clean == "$key kholo" ||
                clean == "$key open" ||
                clean == "$key open karo" ||
                clean == "open $key" ||
                clean == "go to $key" ||
                clean == "$key par jao" ||
                clean == "$key pe jao" ||
                clean == "$key mein jao"
            ) {
                return normalized
            }
        }
        return null
    }

    private fun parseInAppSearch(rawText: String, lower: String): String? {
        val hasKnownApp = knownAppPrefixes.any { lower.contains(it) }
        if (hasKnownApp) return null
        val leading = Regex("^(?:search|dhundho|dhundo)\\s+(.+)$", RegexOption.IGNORE_CASE).find(rawText)
        if (leading != null) {
            val q = leading.groupValues[1].trim()
                .replace(Regex("\\s+(?:karo|kar|kar do)$", RegexOption.IGNORE_CASE), "")
                .trim()
            if (q.isNotBlank() && !q.startsWith("for ", ignoreCase = true)) return q
        }
        val trailing = Regex("^(.+?)\\s+(?:search karo|search kar do|dhundho|dhundo|सर्च करो)$", RegexOption.IGNORE_CASE).find(rawText)
        if (trailing != null) {
            val q = trailing.groupValues[1].trim()
            if (q.isNotBlank()) return q
        }
        return null
    }

    private fun parseDeviceStatusQuery(lower: String): NluIntent.DeviceStatusQuery? {
        val clean = lower.trimEnd('.', '!', '?', ',', '।').trim()
        return when {
            Regex("\\b(battery\\s+(?:percentage|percent|level|status|kitni|kitna)|check\\s+battery|battery\\s+kitni\\s+hai)\\b").containsMatchIn(clean) ->
                NluIntent.DeviceStatusQuery("battery")
            Regex("\\b(check\\s+storage|free\\s+storage|storage\\s+(?:kitna|kitni|baki|bacha|status)|free\\s+ram)\\b").containsMatchIn(clean) ->
                NluIntent.DeviceStatusQuery("storage")
            Regex("\\b(wifi\\s+connected\\s+hai|check\\s+wifi|network\\s+status|internet\\s+connected\\s+hai)\\b").containsMatchIn(clean) ->
                NluIntent.DeviceStatusQuery("network")
            else -> null
        }
    }

    private fun parseAccessibilityControl(lower: String): NluIntent.AccessibilityControl? {
        val clean = lower.trimEnd('.', '!', '?', ',', '।').trim()
        return when {
            clean in setOf("screenshot", "take screenshot", "take a screenshot", "screenshot lo", "screenshot le lo", "स्क्रीनशॉट लो") ->
                NluIntent.AccessibilityControl("screenshot")
            clean in setOf("split screen", "toggle split screen", "split screen kholo", "split screen on") ->
                NluIntent.AccessibilityControl("split_screen")
            else -> null
        }
    }

    private fun parseNotificationControl(rawText: String, lower: String): NluIntent.NotificationControl? {
        val clean = lower.trimEnd('.', '!', '?', ',', '।').trim()
        if (clean.contains("read notification") || clean.contains("notifications padho") ||
            clean.contains("notification padho") || clean.contains("check notifications")
        ) {
            return NluIntent.NotificationControl("read")
        }
        if (clean.contains("clear notification") || clean.contains("clear all notifications") ||
            clean.contains("dismiss notifications") || clean.contains("notification hatao") ||
            clean.contains("notifications saaf karo")
        ) {
            return NluIntent.NotificationControl("clear")
        }
        val replyMatch = Regex(
            "^reply\\s+(?:to\\s+(.+?)\\s+)?(?:notification\\s+)?(?:saying|with|:)\\s*(.+)$",
            RegexOption.IGNORE_CASE
        ).find(rawText.trim())
        if (replyMatch != null) {
            val target = replyMatch.groupValues[1].trim()
            val reply = replyMatch.groupValues[2].trim()
            if (reply.isNotEmpty()) {
                return NluIntent.NotificationControl("reply", target = target, replyText = reply)
            }
        }
        return null
    }

    private fun parseRingerMode(lower: String): NluIntent.SetRingerMode? {
        val clean = lower.trimEnd('.', '!', '?', ',', '।').trim()
        return when {
            clean.contains("silent mode") || clean.contains("phone silent") || clean.contains("mute ringer") || clean == "silent karo" ->
                NluIntent.SetRingerMode("silent")
            clean.contains("vibrate mode") || clean.contains("phone vibrate") || clean.contains("vibration mode") ->
                NluIntent.SetRingerMode("vibrate")
            clean.contains("normal ring") || clean.contains("ring mode") || clean.contains("ringer on") || clean.contains("unmute ringer") ->
                NluIntent.SetRingerMode("normal")
            else -> null
        }
    }

    private fun parseSpeakerphone(lower: String): NluIntent.ToggleSpeakerphone? {
        val clean = lower.trimEnd('.', '!', '?', ',', '।').trim()
        return when {
            clean.contains("speakerphone on") || clean.contains("speaker on") || clean.contains("speaker chalu") ->
                NluIntent.ToggleSpeakerphone(true)
            clean.contains("speakerphone off") || clean.contains("speaker off") || clean.contains("speaker band") ->
                NluIntent.ToggleSpeakerphone(false)
            else -> null
        }
    }

    private fun parseStreamVolume(lower: String): NluIntent.SetStreamVolume? {
        val stream = when {
            lower.contains("alarm volume") || lower.contains("alarm ki awaz") -> "alarm"
            lower.contains("ring volume") || lower.contains("ringtone volume") || lower.contains("ringer volume") -> "ring"
            lower.contains("call volume") -> "call"
            else -> return null
        }
        val pct = Regex("(\\d{1,3})\\s*(?:%|percent)?").find(lower)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (pct != null && (lower.contains("%") || lower.contains("percent") || lower.contains("to ") || lower.contains("at "))) {
            return NluIntent.SetStreamVolume(stream, percent = pct.coerceIn(0, 100))
        }
        val dir = when {
            lower.contains("up") || lower.contains("badhao") || lower.contains("increase") -> VolumeDirection.UP
            lower.contains("down") || lower.contains("kam") || lower.contains("decrease") -> VolumeDirection.DOWN
            lower.contains("mute") || lower.contains("band") -> VolumeDirection.MUTE
            else -> null
        }
        return dir?.let { NluIntent.SetStreamVolume(stream, direction = it) }
    }

    private fun parseAlarmIntent(lower: String): NluIntent.SetAlarm? {
        if (!lower.contains("alarm") && !lower.contains("अलार्म")) return null
        val match = Regex("(?:for|at|par|pe)?\\s*(\\d{1,2})(?:[:.](\\d{2}))?\\s*(am|pm|baje|बजे)?", RegexOption.IGNORE_CASE).find(lower)
            ?: return null
        var hour = match.groupValues[1].toIntOrNull() ?: return null
        val minute = match.groupValues[2].toIntOrNull()?.coerceIn(0, 59) ?: 0
        val amPm = match.groupValues[3].lowercase(Locale.ROOT)
        if (amPm == "pm" && hour in 1..11) hour += 12
        else if (amPm == "am" && hour == 12) hour = 0
        else if ((amPm == "baje" || amPm.isEmpty()) && (lower.contains("sham") || lower.contains("raat") || lower.contains("evening"))) {
            if (hour in 1..11) hour += 12
        }
        if (hour !in 0..23) return null
        return NluIntent.SetAlarm(hour, minute)
    }

    private fun parseTimerIntent(lower: String): NluIntent.SetTimer? {
        if (!lower.contains("timer") && !lower.contains("टाइमर")) return null
        val match = Regex("(\\d+)\\s*(sec|second|seconds|min|minute|minutes|hr|hour|hours|घंटा|मिनट|सेकंड)", RegexOption.IGNORE_CASE).find(lower)
            ?: return null
        val value = match.groupValues[1].toIntOrNull()?.coerceAtLeast(1) ?: return null
        val unit = match.groupValues[2].lowercase(Locale.ROOT)
        val seconds = when {
            unit.startsWith("hr") || unit.startsWith("hour") || unit.contains("घंटा") -> value * 3600
            unit.startsWith("min") || unit.contains("मिनट") -> value * 60
            else -> value
        }
        return NluIntent.SetTimer(seconds)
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
