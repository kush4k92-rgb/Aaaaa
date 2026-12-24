package com.example.core.tools

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import com.example.core.MultilingualNlu
import com.example.core.NativeDeviceController
import com.example.core.VolumeDirection
import com.example.data.db.JarvisDao
import java.text.DecimalFormat

/**
 * Registers all local tools that MUST work without any external AI API key.
 */
object LocalToolHandlers {
    fun buildAll(
        context: Context,
        deviceController: NativeDeviceController,
        dao: JarvisDao,
        onCancelActiveWork: () -> Unit
    ): List<ToolHandler> = listOf(
        object : ToolHandler {
            override val spec = ToolSpec(
                id = "app.resolve",
                name = "Resolve App",
                category = "Device",
                description = "Resolves an app query against dynamically discovered launcher activities.",
                effect = ToolEffect.READ_ONLY,
                params = listOf(ToolParamSpec("query", "string", true, "App name or alias"))
            )
            override suspend fun execute(args: Map<String, String>): ToolResult {
                val q = args["query"].orEmpty().trim()
                if (q.isEmpty()) return ToolResult(spec.id, false, ExecutionStatus.ERROR, "Missing app query.")
                val resolution = deviceController.resolveAppCandidates(q)
                return when {
                    resolution.exactMatch != null -> ToolResult(
                        spec.id, true, ExecutionStatus.COMPLETED,
                        "Resolved ${resolution.exactMatch.label} (${resolution.exactMatch.packageName}).",
                        mapOf("packageName" to resolution.exactMatch.packageName, "label" to resolution.exactMatch.label)
                    )
                    resolution.candidates.isNotEmpty() -> ToolResult(
                        spec.id, true, ExecutionStatus.NEEDS_CHOICE,
                        "Multiple apps match \"$q\": ${resolution.candidates.joinToString { it.label }}",
                        candidates = resolution.candidates.map { "${it.label}|${it.packageName}" }
                    )
                    else -> ToolResult(spec.id, false, ExecutionStatus.ERROR, "No installed launcher app matched \"$q\".")
                }
            }
        },
        object : ToolHandler {
            override val spec = ToolSpec(
                id = "app.launch",
                name = "Launch App",
                category = "Device",
                description = "Dispatches a launcher intent for a resolved app or returns ambiguous choices.",
                effect = ToolEffect.DEVICE_DISPATCH,
                params = listOf(
                    ToolParamSpec("query", "string", true, "App name, alias, or package"),
                    ToolParamSpec("action", "string", false, "Optional in-app action or search query")
                )
            )
            override suspend fun execute(args: Map<String, String>): ToolResult {
                val q = args["query"].orEmpty().trim()
                val action = args["action"]?.trim()?.ifBlank { null }
                if (q.isEmpty()) return ToolResult(spec.id, false, ExecutionStatus.ERROR, "Missing app query.")
                val outcome = deviceController.findAndLaunchApp(q, action)
                return ToolResult(
                    toolId = spec.id,
                    ok = outcome.status == "Dispatched" || outcome.status == "Completed",
                    status = when (outcome.status) {
                        "Dispatched" -> ExecutionStatus.DISPATCHED
                        "PendingLaunch" -> ExecutionStatus.PENDING_LAUNCH
                        "NeedsChoice" -> ExecutionStatus.NEEDS_CHOICE
                        else -> ExecutionStatus.ERROR
                    },
                    summary = outcome.message,
                    data = mapOf("packageName" to outcome.target),
                    candidates = outcome.candidates
                )
            }
        },
        object : ToolHandler {
            override val spec = ToolSpec(
                id = "app.home",
                name = "Android System Home",
                category = "Device",
                description = "Dispatches Android System Home intent (distinct from JARVIS Home tab).",
                effect = ToolEffect.DEVICE_DISPATCH
            )
            override suspend fun execute(args: Map<String, String>): ToolResult {
                val outcome = deviceController.goToAndroidHome()
                return ToolResult(
                    spec.id,
                    outcome.status != "Error",
                    if (outcome.status == "Dispatched") ExecutionStatus.DISPATCHED else ExecutionStatus.ERROR,
                    outcome.message
                )
            }
        },
        object : ToolHandler {
            override val spec = ToolSpec(
                id = "math.evaluate",
                name = "Math Evaluator",
                category = "Tools",
                description = "Deterministic local arithmetic, currency, and percentage/GST evaluator.",
                effect = ToolEffect.READ_ONLY,
                params = listOf(ToolParamSpec("expression", "string", true, "Math or percentage expression"))
            )
            override suspend fun execute(args: Map<String, String>): ToolResult {
                val expr = args["expression"].orEmpty().trim()
                val result = MultilingualNlu.evaluateMath(expr)
                    ?: return ToolResult(spec.id, false, ExecutionStatus.ERROR, "Could not parse math expression: $expr")
                val formatted = DecimalFormat("#,##0.######").format(result)
                val prefix = if (expr.contains("₹")) "₹" else if (expr.contains("$")) "$" else ""
                return ToolResult(
                    spec.id, true, ExecutionStatus.COMPLETED,
                    "$expr = $prefix$formatted",
                    mapOf("value" to formatted, "numeric" to result.toString())
                )
            }
        },
        object : ToolHandler {
            override val spec = ToolSpec(
                id = "device.volume",
                name = "Device Volume",
                category = "Device",
                description = "Adjusts or inspects Android media volume via AudioManager.",
                effect = ToolEffect.LOCAL_MUTATION,
                params = listOf(ToolParamSpec("action", "string", true, "up, down, mute, or 0..100"))
            )
            override suspend fun execute(args: Map<String, String>): ToolResult {
                val action = args["action"].orEmpty().trim().lowercase()
                val pct = action.removeSuffix("%").toIntOrNull()
                val outcome = when {
                    pct != null -> deviceController.setMediaVolumePercent(pct)
                    action == "up" -> deviceController.adjustVolume(VolumeDirection.UP)
                    action == "down" -> deviceController.adjustVolume(VolumeDirection.DOWN)
                    action == "mute" -> deviceController.adjustVolume(VolumeDirection.MUTE)
                    else -> return ToolResult(spec.id, true, ExecutionStatus.COMPLETED, "Current media volume: ${deviceController.getMediaVolumePercent()}%")
                }
                return ToolResult(
                    spec.id,
                    outcome.status == "Completed",
                    if (outcome.status == "Completed") ExecutionStatus.COMPLETED else ExecutionStatus.ERROR,
                    outcome.message
                )
            }
        },
        object : ToolHandler {
            override val spec = ToolSpec(
                id = "device.torch",
                name = "Device Flashlight",
                category = "Device",
                description = "Controls hardware flashlight via CameraManager with TorchCallback verification.",
                effect = ToolEffect.LOCAL_MUTATION,
                params = listOf(ToolParamSpec("enabled", "boolean", true, "true or false"))
            )
            override suspend fun execute(args: Map<String, String>): ToolResult {
                val enable = args["enabled"]?.equals("true", ignoreCase = true) ?: true
                val outcome = deviceController.setTorch(enable)
                return ToolResult(
                    spec.id,
                    outcome.status == "Completed",
                    if (outcome.status == "Completed") ExecutionStatus.COMPLETED else ExecutionStatus.ERROR,
                    outcome.message
                )
            }
        },
        object : ToolHandler {
            override val spec = ToolSpec(
                id = "device.brightness",
                name = "Display Brightness",
                category = "Device",
                description = "Reads current screen brightness or opens Android Display settings panel.",
                effect = ToolEffect.DEVICE_DISPATCH
            )
            override suspend fun execute(args: Map<String, String>): ToolResult {
                val current = runCatching {
                    Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
                }.getOrDefault(-1)
                val pct = if (current >= 0) ((current / 255f) * 100).toInt() else -1
                val openPanel = args["openPanel"]?.equals("true", true) ?: true
                return if (openPanel) {
                    val outcome = deviceController.openSystemSettings("display")
                    ToolResult(
                        spec.id,
                        outcome.status != "Error",
                        ExecutionStatus.HANDED_OFF,
                        "${if (pct >= 0) "Current brightness: $pct%. " else ""}${outcome.message}"
                    )
                } else {
                    ToolResult(spec.id, true, ExecutionStatus.COMPLETED, if (pct >= 0) "Current brightness: $pct%." else "Brightness unavailable.")
                }
            }
        },
        object : ToolHandler {
            override val spec = ToolSpec(
                id = "device.battery",
                name = "Battery Telemetry",
                category = "Device",
                description = "Reads real Android BatteryManager charge level, charging state, and temperature.",
                effect = ToolEffect.READ_ONLY
            )
            override suspend fun execute(args: Map<String, String>): ToolResult {
                val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
                val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
                val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
                val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
                val summary = if (pct >= 0) "Battery: $pct% (${if (charging) "Charging" else "Discharging"})." else "Battery telemetry unavailable."
                return ToolResult(spec.id, pct >= 0, ExecutionStatus.COMPLETED, summary, mapOf("percent" to pct.toString()))
            }
        },
        object : ToolHandler {
            override val spec = ToolSpec(
                id = "device.storage",
                name = "Storage Telemetry",
                category = "Device",
                description = "Reads real available internal storage and RAM via StatFs and ActivityManager.",
                effect = ToolEffect.READ_ONLY
            )
            override suspend fun execute(args: Map<String, String>): ToolResult {
                val stat = StatFs(Environment.getDataDirectory().path)
                val availGb = stat.availableBytes / (1024.0 * 1024.0 * 1024.0)
                val totalGb = stat.totalBytes / (1024.0 * 1024.0 * 1024.0)
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                val memInfo = ActivityManager.MemoryInfo()
                am?.getMemoryInfo(memInfo)
                val availRamMb = memInfo.availMem / (1024 * 1024)
                val summary = "Internal storage: ${"%.1f".format(availGb)} GB free of ${"%.1f".format(totalGb)} GB • Free RAM: ${availRamMb} MB."
                return ToolResult(spec.id, true, ExecutionStatus.COMPLETED, summary)
            }
        },
        object : ToolHandler {
            override val spec = ToolSpec(
                id = "device.settings_panel",
                name = "System Settings Panel",
                category = "Device",
                description = "Hands off to Android Wi-Fi, Bluetooth, DND, Display, or Sound settings panels.",
                effect = ToolEffect.EXTERNAL_HANDOFF,
                params = listOf(ToolParamSpec("target", "string", true, "wifi, bluetooth, dnd, display, sound"))
            )
            override suspend fun execute(args: Map<String, String>): ToolResult {
                val target = args["target"].orEmpty().ifBlank { "all" }
                val outcome = deviceController.openSystemSettings(target)
                return ToolResult(
                    spec.id,
                    outcome.status != "Error",
                    if (outcome.status == "Error") ExecutionStatus.ERROR else ExecutionStatus.HANDED_OFF,
                    outcome.message
                )
            }
        },
        object : ToolHandler {
            override val spec = ToolSpec(
                id = "task.cancel",
                name = "Cancel Active Task",
                category = "Automation",
                description = "Immediately cancels active speech, streaming, or pending tasks.",
                effect = ToolEffect.LOCAL_MUTATION
            )
            override suspend fun execute(args: Map<String, String>): ToolResult {
                onCancelActiveWork()
                val taskId = args["taskId"]
                if (!taskId.isNullOrBlank()) dao.deleteTask(taskId)
                return ToolResult(spec.id, true, ExecutionStatus.COMPLETED, "Active audio, streaming, and foreground work stopped.")
            }
        }
    )
}
