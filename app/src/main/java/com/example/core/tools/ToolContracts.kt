package com.example.core.tools

/**
 * Capability readiness states reported truthfully in Permission Control Center and ToolRegistry.
 */
enum class CapabilityState(val label: String) {
    READY("Ready"),
    PERMISSION_NEEDED("PermissionNeeded"),
    SETUP_REQUIRED("SetupRequired"),
    SESSION_REQUIRED("SessionRequired"),
    RESTRICTED("Restricted"),
    UNSUPPORTED("Unsupported")
}

/**
 * Effect classification enforced outside the LLM so external side effects cannot be overstated.
 */
enum class ToolEffect {
    READ_ONLY,
    LOCAL_MUTATION,
    DEVICE_DISPATCH,
    EXTERNAL_HANDOFF,
    NETWORK_AI
}

enum class ApprovalRequirement {
    NONE,
    POINT_OF_USE_PERMISSION,
    USER_CONFIRMATION
}

enum class ExecutionStatus(val label: String) {
    COMPLETED("Completed"),
    DISPATCHED("Dispatched"),
    HANDED_OFF("HandedOff"),
    PENDING_LAUNCH("PendingLaunch"),
    NEEDS_CHOICE("NeedsChoice"),
    BLOCKED("Blocked"),
    ERROR("Error")
}

data class ToolParamSpec(
    val name: String,
    val type: String,
    val required: Boolean,
    val description: String
)

data class ToolSpec(
    val id: String,
    val name: String,
    val category: String,
    val description: String,
    val effect: ToolEffect,
    val approval: ApprovalRequirement = ApprovalRequirement.NONE,
    val requiresApiKey: Boolean = false,
    val params: List<ToolParamSpec> = emptyList()
)

data class PlanStep(
    val stepId: String,
    val toolId: String,
    val args: Map<String, String> = emptyMap(),
    val approvalGranted: Boolean = false
)

data class ToolResult(
    val toolId: String,
    val ok: Boolean,
    val status: ExecutionStatus,
    val summary: String,
    val data: Map<String, String> = emptyMap(),
    val candidates: List<String> = emptyList(),
    val contentUri: String? = null
)

interface ToolHandler {
    val spec: ToolSpec
    suspend fun execute(args: Map<String, String>): ToolResult
}
