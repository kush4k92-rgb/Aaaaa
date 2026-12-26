package com.example.core

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

data class LaunchableApp(
    val label: String,
    val packageName: String,
    val activityName: String
)

data class AppResolution(
    val exactMatch: LaunchableApp?,
    val candidates: List<LaunchableApp>
)

data class ActionOutcome(
    val status: String, // "Dispatched", "HandedOff", "Completed", "NeedsChoice", "PendingLaunch", "Error"
    val message: String,
    val target: String = "",
    val candidates: List<String> = emptyList()
)

data class PendingLaunchAction(
    val packageName: String,
    val label: String,
    val reason: String
)

/**
 * Executes real Android native actions via PackageManager, Intent, AudioManager, and CameraManager.
 * - Ranks app candidates: exact -> alias/transliterated -> normalized prefix -> fuzzy.
 * - Returns NeedsChoice on ambiguous matches instead of launching a random app.
 * - Registers CameraManager.TorchCallback to observe real hardware torch state.
 * - Handles Android 12+ background activity launch restrictions gracefully by saving PendingLaunchAction.
 */
class NativeDeviceController(private val context: Context) {
    private val packageManager: PackageManager = context.packageManager
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager

    private val _torchState = MutableStateFlow(false)
    val torchState: StateFlow<Boolean> = _torchState.asStateFlow()

    private val _pendingLaunch = MutableStateFlow<PendingLaunchAction?>(null)
    val pendingLaunch: StateFlow<PendingLaunchAction?> = _pendingLaunch.asStateFlow()

    private val aliasMap = mapOf(
        "yt" to listOf("youtube"),
        "youtube" to listOf("youtube", "yt"),
        "wa" to listOf("whatsapp"),
        "whatsapp" to listOf("whatsapp", "whatsapp business"),
        "calc" to listOf("calculator"),
        "cam" to listOf("camera"),
        "msg" to listOf("messages", "messaging"),
        "dialer" to listOf("phone", "dialer"),
        "browser" to listOf("chrome", "browser", "firefox", "brave"),
        "mail" to listOf("gmail", "email", "mail"),
        "maps" to listOf("maps", "google maps"),
        "play store" to listOf("play store", "google play")
    )

    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            _torchState.value = enabled
        }

        override fun onTorchModeUnavailable(cameraId: String) {
            _torchState.value = false
        }
    }

    init {
        runCatching {
            cameraManager?.registerTorchCallback(torchCallback, null)
        }
    }

    fun release() {
        runCatching { cameraManager?.unregisterTorchCallback(torchCallback) }
    }

    @Suppress("DEPRECATION")
    fun discoverLaunchableApps(): List<LaunchableApp> {
        val intent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            packageManager.queryIntentActivities(intent, 0)
        }
        val dedupByPackage = resolved.mapNotNull { info ->
            val ai = info.activityInfo ?: return@mapNotNull null
            val label = info.loadLabel(packageManager).toString().trim()
            if (label.isEmpty() || ai.packageName == context.packageName) return@mapNotNull null
            LaunchableApp(label = label, packageName = ai.packageName, activityName = ai.name)
        }.distinctBy { it.packageName }

        // Deduplicate identical normalized labels (prefer canonical official package if duplicated)
        val canonicalPackages = setOf(
            "com.google.android.youtube",
            "com.whatsapp",
            "com.android.chrome",
            "com.google.android.apps.maps",
            "com.google.android.gm"
        )
        return dedupByPackage
            .groupBy { it.label.lowercase(Locale.ROOT).trim() }
            .values
            .map { group ->
                group.firstOrNull { it.packageName in canonicalPackages }
                    ?: group.minByOrNull { it.packageName.length }!!
            }
            .sortedBy { it.label.lowercase(Locale.ROOT) }
    }

    fun resolveAppCandidates(query: String): AppResolution {
        val apps = discoverLaunchableApps()
        val normalized = MultilingualNlu.normalizeAppQuery(query).lowercase(Locale.ROOT)
        if (normalized.isBlank()) return AppResolution(null, emptyList())

        // 1. Exact label match
        val exact = apps.filter { it.label.lowercase(Locale.ROOT) == normalized }
        if (exact.size == 1) return AppResolution(exact.first(), emptyList())
        if (exact.size > 1) return AppResolution(null, exact)

        // 2. Alias match
        val aliases = aliasMap[normalized].orEmpty()
        if (aliases.isNotEmpty()) {
            val aliasHits = apps.filter { app ->
                val l = app.label.lowercase(Locale.ROOT)
                aliases.any { l == it }
            }
            if (aliasHits.size == 1) return AppResolution(aliasHits.first(), emptyList())
            if (aliasHits.size > 1) return AppResolution(null, aliasHits)
        }

        // 3. Normalized prefix / contains match
        val prefixHits = apps.filter { app ->
            val l = app.label.lowercase(Locale.ROOT)
            val p = app.packageName.lowercase(Locale.ROOT)
            l.startsWith(normalized) || p.contains(".$normalized")
        }
        if (prefixHits.size == 1) return AppResolution(prefixHits.first(), emptyList())
        if (prefixHits.size > 1) return AppResolution(null, prefixHits.take(5))

        // 4. High-confidence fuzzy match (guard short queries against unrelated matches)
        val fuzzyHits = if (normalized.length < 3) {
            emptyList()
        } else {
            val maxDist = if (normalized.length >= 6) 2 else 1
            apps.filter { app ->
                val l = app.label.lowercase(Locale.ROOT)
                (normalized.length >= 4 && l.contains(normalized)) || levenshtein(l, normalized) <= maxDist
            }
        }
        if (fuzzyHits.size == 1 && levenshtein(fuzzyHits.first().label.lowercase(Locale.ROOT), normalized) <= 2) {
            return AppResolution(fuzzyHits.first(), emptyList())
        }
        return AppResolution(null, fuzzyHits.take(5))
    }

    private fun isProcessForeground(): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return true
        val procs = am.runningAppProcesses ?: return true
        val myPkg = context.packageName
        return procs.any {
            it.processName == myPkg &&
                it.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        }
    }

    fun launchAppByPackage(packageName: String, label: String): ActionOutcome {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
            ?: return ActionOutcome("Error", "No launchable entry found for $label.", packageName)
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        // Android 12+ background activity launch restriction handling
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !isProcessForeground()) {
            _pendingLaunch.value = PendingLaunchAction(
                packageName = packageName,
                label = label,
                reason = "Android blocked background activity start. Tap Continue to open $label."
            )
            return ActionOutcome(
                status = "PendingLaunch",
                message = "Launch queued for $label — tap Continue in JARVIS to open safely.",
                target = packageName
            )
        }

        return runCatching {
            context.startActivity(launchIntent)
            _pendingLaunch.value = null
            ActionOutcome("Dispatched", "Launch intent dispatched for $label ($packageName). Verify on screen.", packageName)
        }.getOrElse { e ->
            _pendingLaunch.value = PendingLaunchAction(packageName, label, e.localizedMessage ?: "Launch blocked")
            ActionOutcome("PendingLaunch", "Launch paused by OS (${e.localizedMessage ?: "restricted"}). Tap Continue to open $label.", packageName)
        }
    }

    fun clearPendingLaunch() {
        _pendingLaunch.value = null
    }

    fun findAndLaunchApp(query: String, actionQuery: String? = null): ActionOutcome {
        val normalizedQuery = MultilingualNlu.normalizeAppQuery(query).lowercase(Locale.ROOT)
        val cleanAction = actionQuery?.trim().orEmpty()

        // Compound YouTube action (e.g. "open YouTube play short video", "YouTube par short video chalao")
        if ((normalizedQuery == "youtube" || normalizedQuery == "yt") && cleanAction.isNotEmpty()) {
            return launchYouTubeAction(cleanAction)
        }

        // Exact package-name match launches immediately
        val apps = discoverLaunchableApps()
        val exactPkg = apps.firstOrNull { it.packageName.equals(query.trim(), ignoreCase = true) }
        if (exactPkg != null) {
            return launchAppByPackage(exactPkg.packageName, exactPkg.label)
        }

        val resolution = resolveAppCandidates(query)
        return when {
            resolution.exactMatch != null -> {
                if (resolution.exactMatch.packageName == "com.google.android.youtube" && cleanAction.isNotEmpty()) {
                    launchYouTubeAction(cleanAction)
                } else {
                    launchAppByPackage(resolution.exactMatch.packageName, resolution.exactMatch.label)
                }
            }
            resolution.candidates.isNotEmpty() -> {
                val uniqueCandidates = resolution.candidates.distinctBy { it.label.lowercase(Locale.ROOT) }
                if (uniqueCandidates.size == 1) {
                    launchAppByPackage(uniqueCandidates.first().packageName, uniqueCandidates.first().label)
                } else {
                    val labels = uniqueCandidates.map { it.label }
                    MultilingualNlu.setReferentList(labels)
                    ActionOutcome(
                        status = "NeedsChoice",
                        message = "Multiple apps match \"$query\": ${labels.mapIndexed { i, s -> "${i + 1}. $s" }.joinToString(", ")}. Say \"dusra wala\" or tap one.",
                        candidates = uniqueCandidates.map { "${it.label}|${it.packageName}" }
                    )
                }
            }
            else -> ActionOutcome("Error", "App \"$query\" was not found among installed launcher apps.")
        }
    }

    private fun launchYouTubeAction(actionQuery: String): ActionOutcome {
        val lower = actionQuery.lowercase(Locale.ROOT)
        val isShorts = lower == "shorts" || lower == "short" || lower.contains("short video") || lower.contains("shorts video")
        val targetUrl = if (isShorts) {
            "https://www.youtube.com/shorts"
        } else {
            "https://www.youtube.com/results?search_query=${Uri.encode(actionQuery)}"
        }
        val ytInstalled = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo("com.google.android.youtube", PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo("com.google.android.youtube", 0)
            }
            true
        }.getOrDefault(false)

        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)).apply {
                if (ytInstalled) setPackage("com.google.android.youtube")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            ActionOutcome(
                status = "Dispatched",
                message = if (isShorts) "Opened YouTube Shorts." else "Opened YouTube search for \"$actionQuery\".",
                target = if (ytInstalled) "com.google.android.youtube" else targetUrl
            )
        }.getOrElse { e ->
            // Fallback to plain YouTube app launch if deep link failed
            if (ytInstalled) {
                launchAppByPackage("com.google.android.youtube", "YouTube")
            } else {
                ActionOutcome("Error", "Unable to open YouTube action: ${e.localizedMessage}")
            }
        }
    }

    fun goToAndroidHome(): ActionOutcome {
        return runCatching {
            val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(homeIntent)
            ActionOutcome("Dispatched", "Dispatched Android System Home intent.", "android.intent.category.HOME")
        }.getOrElse { e ->
            ActionOutcome("Error", "Unable to return to Android Home: ${e.localizedMessage}")
        }
    }

    fun setTorch(enabled: Boolean): ActionOutcome {
        val cm = cameraManager ?: return ActionOutcome("Error", "CameraManager unavailable on this device.")
        return runCatching {
            val flashCamId = cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return ActionOutcome("Error", "No camera flash hardware detected on this device.")
            cm.setTorchMode(flashCamId, enabled)
            _torchState.value = enabled
            ActionOutcome("Completed", if (enabled) "Device flashlight turned ON." else "Device flashlight turned OFF.", flashCamId)
        }.getOrElse { e ->
            ActionOutcome("Error", "Flashlight control failed: ${e.localizedMessage ?: "camera in use or unavailable"}")
        }
    }

    fun getMediaVolumePercent(): Int {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val current = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        return ((current * 100f) / max).toInt()
    }

    fun setMediaVolumePercent(percent: Int): ActionOutcome {
        return runCatching {
            val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val target = ((percent.coerceIn(0, 100) / 100f) * max).toInt()
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
            ActionOutcome("Completed", "Media volume set to ${getMediaVolumePercent()}%.")
        }.getOrElse { e ->
            ActionOutcome("Error", "Unable to adjust media volume: ${e.localizedMessage}")
        }
    }

    fun adjustVolume(direction: VolumeDirection): ActionOutcome {
        return runCatching {
            when (direction) {
                VolumeDirection.UP -> audioManager.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI
                )
                VolumeDirection.DOWN -> audioManager.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI
                )
                VolumeDirection.MUTE -> audioManager.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI
                )
            }
            ActionOutcome("Completed", "Media volume updated (${getMediaVolumePercent()}%).")
        }.getOrElse { e ->
            ActionOutcome("Error", "Volume control failed: ${e.localizedMessage}")
        }
    }

    fun dispatchMediaAction(action: MediaAction): ActionOutcome {
        val keyCode = when (action) {
            MediaAction.PLAY -> android.view.KeyEvent.KEYCODE_MEDIA_PLAY
            MediaAction.PAUSE -> android.view.KeyEvent.KEYCODE_MEDIA_PAUSE
            MediaAction.NEXT -> android.view.KeyEvent.KEYCODE_MEDIA_NEXT
            MediaAction.PREVIOUS -> android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS
        }
        val label = when (action) {
            MediaAction.PLAY -> "Resumed playback."
            MediaAction.PAUSE -> "Playback paused."
            MediaAction.NEXT -> "Next track."
            MediaAction.PREVIOUS -> "Previous track."
        }
        return runCatching {
            val now = android.os.SystemClock.uptimeMillis()
            audioManager.dispatchMediaKeyEvent(android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_DOWN, keyCode, 0))
            audioManager.dispatchMediaKeyEvent(android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_UP, keyCode, 0))
            ActionOutcome("Completed", label)
        }.getOrElse { e ->
            ActionOutcome("Error", "Media key dispatch failed: ${e.localizedMessage}")
        }
    }

    fun openSystemSettings(target: String): ActionOutcome {
        val action = when (target.lowercase(Locale.ROOT)) {
            "wifi" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Settings.Panel.ACTION_WIFI else Settings.ACTION_WIFI_SETTINGS
            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "dnd" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS else Settings.ACTION_SOUND_SETTINGS
            "display" -> Settings.ACTION_DISPLAY_SETTINGS
            "sound" -> Settings.ACTION_SOUND_SETTINGS
            "app_details" -> Settings.ACTION_APPLICATION_DETAILS_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        return runCatching {
            val intent = Intent(action).apply {
                if (action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS) {
                    data = Uri.fromParts("package", context.packageName, null)
                }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            ActionOutcome("HandedOff", "Opened system $target panel.", action)
        }.getOrElse { e ->
            ActionOutcome("Error", "Unable to open $target settings: ${e.localizedMessage}")
        }
    }

    fun openWebSearch(query: String): ActionOutcome {
        return runCatching {
            val encoded = Uri.encode(query)
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=$encoded")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            ActionOutcome("HandedOff", "Handed off web search for \"$query\" to browser.", query)
        }.getOrElse { e ->
            ActionOutcome("Error", "No browser available for web search: ${e.localizedMessage}")
        }
    }

    fun lookupContactNumber(nameQuery: String): Pair<String, String>? {
        val hasPerm = androidx.core.content.ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm) return null
        val needle = nameQuery.trim()
        if (needle.isEmpty()) return null
        return runCatching {
            val projection = arrayOf(
                android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER
            )
            context.contentResolver.query(
                android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                "${android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
                arrayOf("%$needle%"),
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0) to cursor.getString(1)
                } else null
            }
        }.getOrNull()
    }

    fun callContact(target: String): ActionOutcome {
        val resolved = if (target.any { it.isDigit() } && target.count { it.isDigit() } >= 5) {
            target to target
        } else {
            lookupContactNumber(target)
        }
        val number = resolved?.second?.replace(" ", "")?.trim()
            ?: return ActionOutcome(
                "Error",
                "Could not find \"$target\" in Contacts. Grant Contacts permission in Permission Control Center or provide a phone number."
            )
        val hasCallPerm = androidx.core.content.ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.CALL_PHONE
        ) == PackageManager.PERMISSION_GRANTED
        val action = if (hasCallPerm) Intent.ACTION_CALL else Intent.ACTION_DIAL
        return runCatching {
            val intent = Intent(action, Uri.parse("tel:$number")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            ActionOutcome(
                if (hasCallPerm) "Dispatched" else "HandedOff",
                if (hasCallPerm) "Calling ${resolved.first} ($number)." else "Opened dialer for ${resolved.first} ($number).",
                number
            )
        }.getOrElse { e ->
            ActionOutcome("Error", "Unable to start call: ${e.localizedMessage}")
        }
    }

    fun sendSms(target: String, message: String): ActionOutcome {
        val hasSmsPerm = androidx.core.content.ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.SEND_SMS
        ) == PackageManager.PERMISSION_GRANTED
        val resolved = if (target.any { it.isDigit() } && target.count { it.isDigit() } >= 5) {
            target to target
        } else {
            lookupContactNumber(target)
        }
        val number = resolved?.second?.trim()
            ?: return ActionOutcome("Error", "Could not resolve phone number for \"$target\".")
        return if (hasSmsPerm) {
            runCatching {
                val sms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    context.getSystemService(android.telephony.SmsManager::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    android.telephony.SmsManager.getDefault()
                }
                sms?.sendTextMessage(number, null, message, null, null)
                ActionOutcome("Completed", "SMS sent to ${resolved.first} ($number).", number)
            }.getOrElse { e ->
                ActionOutcome("Error", "SMS failed: ${e.localizedMessage}")
            }
        } else {
            runCatching {
                val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$number")).apply {
                    putExtra("sms_body", message)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                ActionOutcome("HandedOff", "Opened SMS app for ${resolved.first}. Grant SEND_SMS to send directly.", number)
            }.getOrElse { e ->
                ActionOutcome("Error", "Could not open SMS app: ${e.localizedMessage}")
            }
        }
    }

    fun setScreenBrightnessPercent(percent: Int): ActionOutcome {
        if (!Settings.System.canWrite(context)) {
            return ActionOutcome("Error", "Modify System Settings permission is not granted. Enable it in Permission Control Center.")
        }
        return runCatching {
            val value = ((percent.coerceIn(1, 100) / 100f) * 255f).toInt().coerceIn(1, 255)
            Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, value)
            ActionOutcome("Completed", "Screen brightness set to ${percent.coerceIn(1, 100)}%.")
        }.getOrElse { e ->
            ActionOutcome("Error", "Could not update brightness: ${e.localizedMessage}")
        }
    }

    fun setAutoRotate(enabled: Boolean): ActionOutcome {
        if (!Settings.System.canWrite(context)) {
            return ActionOutcome("Error", "Modify System Settings permission is not granted. Enable it in Permission Control Center.")
        }
        return runCatching {
            Settings.System.putInt(
                context.contentResolver,
                Settings.System.ACCELEROMETER_ROTATION,
                if (enabled) 1 else 0
            )
            ActionOutcome("Completed", "Auto-rotate turned ${if (enabled) "ON" else "OFF"}.")
        }.getOrElse { e ->
            ActionOutcome("Error", "Could not update auto-rotate: ${e.localizedMessage}")
        }
    }

    fun setDndMode(enabled: Boolean): ActionOutcome {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
            ?: return ActionOutcome("Error", "NotificationManager unavailable.")
        if (!nm.isNotificationPolicyAccessGranted) {
            return openSystemSettings("dnd")
        }
        return runCatching {
            nm.setInterruptionFilter(
                if (enabled) android.app.NotificationManager.INTERRUPTION_FILTER_NONE
                else android.app.NotificationManager.INTERRUPTION_FILTER_ALL
            )
            ActionOutcome("Completed", "Do Not Disturb turned ${if (enabled) "ON" else "OFF"}.")
        }.getOrElse { e ->
            ActionOutcome("Error", "Could not update DND mode: ${e.localizedMessage}")
        }
    }

    fun readRecentSms(limit: Int = 8): ActionOutcome {
        val hasPerm = androidx.core.content.ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.READ_SMS
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm) {
            return ActionOutcome("Error", "READ_SMS permission is not granted. Enable it in Permission Control Center.")
        }
        return runCatching {
            val uri = Uri.parse("content://sms/inbox")
            val projection = arrayOf("address", "body", "date")
            val rows = mutableListOf<String>()
            context.contentResolver.query(uri, projection, null, null, "date DESC")?.use { c ->
                while (c.moveToNext() && rows.size < limit.coerceIn(1, 20)) {
                    val sender = c.getString(0).orEmpty()
                    val body = c.getString(1).orEmpty().replace('\n', ' ').take(120)
                    rows.add("• $sender: $body")
                }
            }
            if (rows.isEmpty()) ActionOutcome("Completed", "No recent SMS messages found.")
            else ActionOutcome("Completed", "Recent SMS (${rows.size}):\n${rows.joinToString("\n")}")
        }.getOrElse { e ->
            ActionOutcome("Error", "Could not read SMS inbox: ${e.localizedMessage}")
        }
    }

    fun openUrlInBrowser(url: String): ActionOutcome {
        return runCatching {
            val safeUrl = if (url.startsWith("http://") || url.startsWith("https://")) url else "https://$url"
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(safeUrl)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            ActionOutcome("HandedOff", "Opened $safeUrl in browser.", safeUrl)
        }.getOrElse { e ->
            ActionOutcome("Error", "Unable to open URL: ${e.localizedMessage}")
        }
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = dp[0]
            dp[0] = i
            for (j in 1..b.length) {
                val cur = dp[j]
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + cost)
                prev = cur
            }
        }
        return dp[b.length]
    }
}
