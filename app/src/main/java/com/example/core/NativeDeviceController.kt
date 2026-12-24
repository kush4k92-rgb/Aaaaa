package com.example.core

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import java.util.Locale

data class LaunchableApp(
    val label: String,
    val packageName: String,
    val activityName: String
)

data class ActionOutcome(
    val status: String, // "Dispatched", "HandedOff", "Completed", "Error"
    val message: String,
    val target: String = ""
)

/**
 * Executes real Android native actions via PackageManager, Intent, AudioManager, and CameraManager.
 * Truthfully reports Dispatched / HandedOff / Error rather than faking completion.
 */
class NativeDeviceController(private val context: Context) {
    private val packageManager: PackageManager = context.packageManager
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager

    private val aliasMap = mapOf(
        "yt" to listOf("youtube"),
        "wa" to listOf("whatsapp"),
        "calc" to listOf("calculator"),
        "cam" to listOf("camera"),
        "msg" to listOf("messages", "messaging"),
        "dialer" to listOf("phone", "dialer"),
        "browser" to listOf("chrome", "browser", "firefox", "brave"),
        "mail" to listOf("gmail", "email", "mail"),
        "maps" to listOf("maps", "google maps"),
        "play store" to listOf("play store", "google play")
    )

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
        return resolved.mapNotNull { info ->
            val ai = info.activityInfo ?: return@mapNotNull null
            val label = info.loadLabel(packageManager)?.toString()?.trim().orEmpty()
            if (label.isEmpty() || ai.packageName == context.packageName) return@mapNotNull null
            LaunchableApp(label = label, packageName = ai.packageName, activityName = ai.name)
        }.distinctBy { it.packageName }
            .sortedBy { it.label.lowercase(Locale.ROOT) }
    }

    fun launchAppByPackage(packageName: String, label: String): ActionOutcome {
        return runCatching {
            val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
                ?: return ActionOutcome("Error", "No launchable entry found for $label.", packageName)
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launchIntent)
            ActionOutcome("Dispatched", "Launch intent dispatched for $label ($packageName). Verify on screen.", packageName)
        }.getOrElse { e ->
            ActionOutcome("Error", "Unable to launch $label: ${e.localizedMessage ?: "unknown error"}", packageName)
        }
    }

    fun findAndLaunchApp(query: String): ActionOutcome {
        val apps = discoverLaunchableApps()
        val normalized = query.trim().lowercase(Locale.ROOT)
        val expandedTerms = buildList {
            add(normalized)
            aliasMap[normalized]?.let { addAll(it) }
        }
        val match = apps.firstOrNull { app ->
            val l = app.label.lowercase(Locale.ROOT)
            expandedTerms.any { l == it }
        } ?: apps.firstOrNull { app ->
            val l = app.label.lowercase(Locale.ROOT)
            val p = app.packageName.lowercase(Locale.ROOT)
            expandedTerms.any { l.contains(it) || p.contains(it) }
        } ?: return ActionOutcome("Error", "App \"$query\" was not found among installed launcher apps.")

        return launchAppByPackage(match.packageName, match.label)
    }

    fun setTorch(enabled: Boolean): ActionOutcome {
        val cm = cameraManager ?: return ActionOutcome("Error", "CameraManager unavailable on this device.")
        return runCatching {
            val flashCamId = cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return ActionOutcome("Error", "No camera flash hardware detected on this device.")
            cm.setTorchMode(flashCamId, enabled)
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

    fun openSystemSettings(target: String): ActionOutcome {
        val action = when (target.lowercase(Locale.ROOT)) {
            "wifi" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Settings.Panel.ACTION_WIFI else Settings.ACTION_WIFI_SETTINGS
            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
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
}
