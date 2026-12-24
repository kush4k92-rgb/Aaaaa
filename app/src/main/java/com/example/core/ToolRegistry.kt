package com.example.core

import android.content.Context
import com.example.core.tools.AgentDocumentTools
import com.example.core.tools.ApprovalRequirement
import com.example.core.tools.ExecutionStatus
import com.example.core.tools.LocalToolHandlers
import com.example.core.tools.PlanStep
import com.example.core.tools.ToolHandler
import com.example.core.tools.ToolResult
import com.example.core.tools.ToolSpec
import com.example.data.db.JarvisDao
import com.example.data.db.SkillEntity

/**
 * Unified typed ToolRegistry with schema validation, duplicate-ID protection,
 * external effect-policy enforcement, and built-in skill projections.
 */
class ToolRegistry(
    handlers: List<ToolHandler> = emptyList()
) {
    private val handlerMap = linkedMapOf<String, ToolHandler>()

    init {
        handlers.forEach { register(it) }
    }

    fun register(handler: ToolHandler) {
        val id = handler.spec.id.trim()
        require(id.isNotEmpty()) { "ToolSpec id cannot be blank." }
        require(!handlerMap.containsKey(id)) { "Duplicate tool id registered: $id" }
        handlerMap[id] = handler
    }

    fun allSpecs(): List<ToolSpec> = handlerMap.values.map { it.spec }

    fun specFor(toolId: String): ToolSpec? = handlerMap[toolId]?.spec

    fun size(): Int = handlerMap.size

    fun validateArgs(spec: ToolSpec, args: Map<String, String>): String? {
        for (p in spec.params) {
            if (p.required && args[p.name].isNullOrBlank()) {
                return "Missing required parameter '${p.name}' for tool '${spec.id}'."
            }
        }
        return null
    }

    suspend fun execute(step: PlanStep): ToolResult {
        val handler = handlerMap[step.toolId]
            ?: return ToolResult(step.toolId, false, ExecutionStatus.ERROR, "Unknown tool: ${step.toolId}")

        val validationError = validateArgs(handler.spec, step.args)
        if (validationError != null) {
            return ToolResult(step.toolId, false, ExecutionStatus.ERROR, validationError)
        }

        // Enforce effect/approval policy outside the LLM
        if (handler.spec.approval == ApprovalRequirement.USER_CONFIRMATION && !step.approvalGranted) {
            return ToolResult(
                toolId = step.toolId,
                ok = false,
                status = ExecutionStatus.BLOCKED,
                summary = "User confirmation required before executing ${handler.spec.name}."
            )
        }

        return handler.execute(step.args)
    }

    companion object {
        fun createDefault(
            context: Context,
            deviceController: NativeDeviceController,
            dao: JarvisDao,
            backupManager: BackupManager,
            onCancelActiveWork: () -> Unit
        ): ToolRegistry {
            val local = LocalToolHandlers.buildAll(context, deviceController, dao, onCancelActiveWork)
            val agent = AgentDocumentTools.buildAll(context, dao, backupManager)
            return ToolRegistry(local + agent)
        }

        val builtInSkills: List<SkillEntity> = listOf(
            SkillEntity("app_launcher", "App Launcher", "Dynamic PackageManager discovery & Intent dispatch with phonetic/alias matching.", "Device", "Open YouTube, YT kholo"),
            SkillEntity("phone_controls", "Phone Controls", "Hardware flashlight toggle, media volume control, battery/storage telemetry & Settings panels.", "Device", "Torch on, Awaz badhao, Open WiFi settings"),
            SkillEntity("multilingual_nlu", "Multilingual NLU", "Local Hindi, Hinglish, Roman Hindi, Bhojpuri & English parser with negation and interruption gates.", "Intelligence", "Ruko, YouTube mat kholo"),
            SkillEntity("math_engine", "Math Evaluator", "Safe deterministic local arithmetic, currency & percentage/GST evaluator.", "Tools", "₹2,500 - 20% + 18% GST"),
            SkillEntity("task_manager", "Task Manager", "Create and track local Room tasks synced with the Active Tasks progress ring.", "Productivity", "Add task: Review pitch deck"),
            SkillEntity("knowledge_rag", "Knowledge Citation", "Local keyword index and excerpt citation over imported TXT/MD/PDF/ZIP docs.", "Intelligence", "Search my docs for pricing"),
            SkillEntity("memory_vault", "Memory Recall", "Stores and retrieves user preferences and context locally.", "Intelligence", "Remember my preferred language"),
            SkillEntity("web_search", "Web Search", "Dispatches verified browser search queries via Android Intent.", "Research", "Search for Jetpack Compose animations"),
            SkillEntity("doc_creator", "Document Creator", "Exports verified PDF, TXT, and MD documents via FileProvider.", "Research", "Export PDF report"),
            SkillEntity("translator", "Translator", "Detects quote/translation intents safely without triggering device actions.", "Language", "Translate 'open YouTube'"),
            SkillEntity("code_helper", "Coding Assistant", "Generates Kotlin, Web, and script snippets routed through your AI provider.", "Engineering", "Build a Compose card"),
            SkillEntity("data_analysis", "Data & Spreadsheets", "Structures CSV/tabular summaries and calculations.", "Research", "Analyze sales table"),
            SkillEntity("diagram_maker", "Diagram Structurer", "Creates ASCII/Mermaid flowcharts and architecture specs.", "Engineering", "Draw auth flow diagram"),
            SkillEntity("workflow_runner", "Workflow Runner", "Chains multi-step PlanStep tools locally with truthful execution status.", "Automation", "Run morning brief"),
            SkillEntity("vision_ocr", "Vision & OCR", "Live CameraX object tracking chips and frame OCR Q&A.", "Vision", "Read text in front of me"),
            SkillEntity("studio_router", "Creative Studios", "Links Image, Video, Audio, and App & Web Studio workflows.", "Studios", "Design a landing page"),
            SkillEntity("human_multilingual_nlu", "Human-Like Multilingual NLU", "Understands broken Hindi, Hinglish, Devanagari, Bhojpuri, typos, and voice-transcription errors without filler leaks.", "Intelligence", "playstor open karke free fire downlod karo, व्हाट्सएप ओपन करके विनय को हेलो मैसेज करो"),
            SkillEntity("universal_app_web_controller", "Universal App & Web Controller", "Observe-Plan-Act-Verify multi-step automation inside any installed Android app or browser (max 15 steps) with popup & loop recovery.", "Automation", "Open Play Store and install Free Fire, Search flights on Chrome"),
            SkillEntity("smart_phone_manager", "Smart Phone Manager", "Real device control for calls, contacts, SMS, notifications/replies, volume, torch, brightness, DND, auto-rotate, and settings panels.", "Device", "Call Vinay, Read notifications, Set brightness 70%"),
            SkillEntity("adaptive_answer_formatter", "Adaptive Answer Formatter", "Structures replies cleanly into concise facts, numbered guides, Markdown tables, Unicode math, or fenced code blocks.", "Intelligence", "Compare Kotlin vs Java in a table"),
            SkillEntity("creative_media_builder", "Creative Media & Builder", "Drives AI Image, Video, 100% API Voice/Audio, and App & Web code generation studios with verified exports.", "Studios", "Create a cyberpunk banner image, Build a portfolio page"),
            SkillEntity("background_task_runner", "Background Task Runner", "Runs continuous AI Voice-to-Voice and multi-step app automation reliably in the background via ForegroundService & Mini-Orb HUD.", "Automation", "Keep listening in background while switching apps")
        )
    }
}
