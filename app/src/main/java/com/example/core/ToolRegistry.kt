package com.example.core

import com.example.data.db.SkillEntity

/**
 * Canonical ToolRegistry powering automatic agent execution across Chat, Voice, and Live Vision
 * plus the Skills Status registry in Settings > Intelligence & Mind.
 */
object ToolRegistry {
    val builtInSkills: List<SkillEntity> = listOf(
        SkillEntity("app_launcher", "App Launcher", "Dynamic PackageManager discovery & Intent dispatch with phonetic/alias matching.", "Device", "Open YouTube, WhatsApp kholo"),
        SkillEntity("phone_controls", "Phone Controls", "Hardware flashlight toggle, media volume control, and Android Settings panels.", "Device", "Torch on, Awaz badhao, Open WiFi settings"),
        SkillEntity("multilingual_nlu", "Multilingual NLU", "Local Hindi, Hinglish, Bhojpuri & English parser with negation and interruption gates.", "Intelligence", "Ruko, YouTube mat kholo"),
        SkillEntity("math_engine", "Math Evaluator", "Safe deterministic local arithmetic expression evaluator.", "Tools", "245 * 18 / 3"),
        SkillEntity("task_manager", "Task Manager", "Create and track local Room tasks synced with the Active Tasks progress ring.", "Productivity", "Add task: Review pitch deck"),
        SkillEntity("knowledge_rag", "Knowledge Citation", "Local keyword index and excerpt citation over imported TXT/MD/PDF/ZIP docs.", "Intelligence", "Search my docs for pricing"),
        SkillEntity("memory_vault", "Memory Recall", "Stores and retrieves user preferences and context locally.", "Intelligence", "Remember my preferred language"),
        SkillEntity("web_search", "Web Search", "Dispatches verified browser search queries via Android Intent.", "Research", "Search for Jetpack Compose animations"),
        SkillEntity("doc_creator", "Document Creator", "Drafts structured Markdown notes, summaries, and reports inside Chat.", "Research", "Summarize these notes"),
        SkillEntity("translator", "Translator", "Detects quote/translation intents safely without triggering device actions.", "Language", "Translate to Hindi"),
        SkillEntity("code_helper", "Coding Assistant", "Generates Kotlin, Web, and script snippets routed through your AI provider.", "Engineering", "Build a Compose card"),
        SkillEntity("data_analysis", "Data & Spreadsheets", "Structures CSV/tabular summaries and calculations.", "Research", "Analyze sales table"),
        SkillEntity("diagram_maker", "Diagram Structurer", "Creates ASCII/Mermaid flowcharts and architecture specs.", "Engineering", "Draw auth flow diagram"),
        SkillEntity("workflow_runner", "Workflow Runner", "Chains multi-step agent tasks locally with truthful execution status.", "Automation", "Run morning brief"),
        SkillEntity("vision_ocr", "Vision & OCR", "Live CameraX object tracking chips and frame OCR Q&A.", "Vision", "Read text in front of me"),
        SkillEntity("studio_router", "Creative Studios", "Links Image, Video, Audio, and App & Web Studio workflows.", "Studios", "Design a landing page")
    )
}
