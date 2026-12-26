package com.example.core.voice

/**
 * Shared transport-agnostic declarations for the 7 core JARVIS 2.0 real-time voice tools.
 * Used identically by Gemini Live, OpenAI Realtime, and future WebRTC transports.
 */
object LiveToolCatalog {
    fun coreDeclarations(): List<TransportToolDeclaration> = listOf(
        TransportToolDeclaration(
            name = "open_app",
            description = "Open an installed Android app by name or alias (e.g., YouTube, WhatsApp, Chrome, Play Store, Settings).",
            parametersJson = """{"type":"OBJECT","properties":{"app_name":{"type":"STRING","description":"Target app name or alias"},"action_query":{"type":"STRING","description":"Optional in-app search or media query"}},"required":["app_name"]}"""
        ),
        TransportToolDeclaration(
            name = "universal_app_automation",
            description = "Perform multi-step actions inside any Android app or browser.",
            parametersJson = """{"type":"OBJECT","properties":{"app_name":{"type":"STRING","description":"Target app or URL"},"goal":{"type":"STRING","description":"Step-by-step goal to accomplish inside the app"}},"required":["app_name","goal"]}"""
        ),
        TransportToolDeclaration(
            name = "phone_control",
            description = "Control real Android hardware and system settings (flashlight, media/ring/alarm/call volume, ringer silent/vibrate/ring, speakerphone, brightness, auto-rotate, DND, alarm, timer, screenshot, split screen, settings panels, battery/storage/network status, notifications, SMS, direct calls).",
            parametersJson = """{"type":"OBJECT","properties":{"action":{"type":"STRING","description":"One of: torch_on, torch_off, volume_up, volume_down, volume_mute, volume_set, ringer_mode, speakerphone_on, speakerphone_off, brightness_set, auto_rotate_on, auto_rotate_off, dnd_on, dnd_off, set_alarm, set_timer, screenshot, split_screen, battery_status, storage_status, network_status, read_notifications, clear_notifications, reply_notification, open_settings, read_sms, send_sms, call_contact, go_home"},"value":{"type":"STRING","description":"Optional numeric value (0-100), ringer mode (silent/vibrate/normal), time HH:MM, timer seconds, or settings target (wifi/data/hotspot/airplane/battery/location/bluetooth/dnd/display/sound)"},"stream":{"type":"STRING","description":"Optional audio stream: media, ring, alarm, call"},"target":{"type":"STRING","description":"Optional contact name, phone number, notification sender, or alarm/timer label"},"message":{"type":"STRING","description":"Optional SMS or notification reply text"}},"required":["action"]}"""
        ),
        TransportToolDeclaration(
            name = "make_ai_call",
            description = "Stage an AI-assisted phone call to a contact with an instruction for what to ask or say.",
            parametersJson = """{"type":"OBJECT","properties":{"contact_name":{"type":"STRING","description":"Contact name or phone number"},"instruction":{"type":"STRING","description":"What to ask or communicate on the call"}},"required":["contact_name","instruction"]}"""
        ),
        TransportToolDeclaration(
            name = "web_search",
            description = "Search the web via the Android browser.",
            parametersJson = """{"type":"OBJECT","properties":{"query":{"type":"STRING","description":"Search query"}},"required":["query"]}"""
        ),
        TransportToolDeclaration(
            name = "generate_image",
            description = "Generate an image in JARVIS Image Studio using the user's configured AI provider.",
            parametersJson = """{"type":"OBJECT","properties":{"prompt":{"type":"STRING","description":"Visual prompt to generate"},"aspect_ratio":{"type":"STRING","description":"Aspect ratio such as 1:1, 16:9, or 9:16"}},"required":["prompt"]}"""
        ),
        TransportToolDeclaration(
            name = "notes_and_tasks",
            description = "Create a task, save a personal memory/note, or list active tasks.",
            parametersJson = """{"type":"OBJECT","properties":{"action":{"type":"STRING","description":"One of: add_task, save_memory, list_tasks"},"title":{"type":"STRING","description":"Task title or memory label"},"notes":{"type":"STRING","description":"Optional notes or memory value"}},"required":["action"]}"""
        )
    )
}
