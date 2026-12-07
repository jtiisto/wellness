package dev.jtiisto.wellness.core.data.assistant

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// ---- Response DTOs (required wire fields have NO defaults; omitted optionals = null) ----

@Serializable
data class AssistantConfigDto(
    @SerialName("default_provider") val defaultProvider: String,
    @SerialName("turn_timeout_sec") val turnTimeoutSec: Int,
    val providers: List<AssistantProviderDto>,
)

@Serializable
data class AssistantProviderDto(
    val id: String,
    val label: String,
    val available: Boolean,
    @SerialName("default_model") val defaultModel: String? = null,
    val models: List<String>,
)

@Serializable
data class AssistantStarterDto(
    val id: String,
    val label: String,
    val description: String,
    val icon: String? = null,
    @SerialName("requires_input") val requiresInput: Boolean,
    val placeholder: String? = null,
)

@Serializable
data class ActiveTurnInfoDto(
    @SerialName("thread_id") val threadId: Long,
    @SerialName("message_id") val messageId: Long,
    @SerialName("attempt_id") val attemptId: String,
    @SerialName("attempt_num") val attemptNum: Int,
    val status: String,
    val action: String,
    @SerialName("started_at") val startedAt: String,
)

@Serializable
data class ActiveTurnEnvelopeDto(
    val active: ActiveTurnInfoDto? = null,
)

@Serializable
data class AttemptReceiptDto(
    @SerialName("attempt_id") val attemptId: String,
    @SerialName("thread_id") val threadId: Long,
    @SerialName("message_id") val messageId: Long,
    val status: String,
    @SerialName("coach_mutated") val coachMutated: Boolean,
)

@Serializable
data class ThreadSummaryDto(
    val id: Long,
    val title: String,
    val provider: String,
    val model: String? = null,
    @SerialName("forked_from_id") val forkedFromId: Long? = null,
    val status: String,
    val resumable: Boolean,
    @SerialName("proposal_open") val proposalOpen: Boolean,
    @SerialName("proposal_message_id") val proposalMessageId: Long? = null,
    @SerialName("coach_mutated") val coachMutated: Boolean,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
)

@Serializable
data class ThreadDetailDto(
    val id: Long,
    val title: String,
    val provider: String,
    val model: String? = null,
    @SerialName("forked_from_id") val forkedFromId: Long? = null,
    val status: String,
    val resumable: Boolean,
    @SerialName("proposal_open") val proposalOpen: Boolean,
    @SerialName("proposal_message_id") val proposalMessageId: Long? = null,
    @SerialName("coach_mutated") val coachMutated: Boolean,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
    val messages: List<AssistantMessageDto>,
)

@Serializable
data class AssistantMessageDto(
    val id: Long,
    val ordinal: Int,
    val role: String,
    val action: String,
    @SerialName("display_text") val displayText: String,
    @SerialName("response_markdown") val responseMarkdown: String? = null,
    @SerialName("attempt_id") val attemptId: String,
    @SerialName("attempt_num") val attemptNum: Int,
    val status: String,
    @SerialName("progress_step") val progressStep: String? = null,
    @SerialName("coach_mutated") val coachMutated: Boolean,
    @SerialName("error_message") val errorMessage: String? = null,
    @SerialName("created_at") val createdAt: String,
    @SerialName("started_at") val startedAt: String,
    @SerialName("completed_at") val completedAt: String? = null,
)

@Serializable
data class TurnAdmissionResponseDto(
    @SerialName("thread_id") val threadId: Long,
    @SerialName("message_id") val messageId: Long,
    @SerialName("attempt_id") val attemptId: String,
    @SerialName("attempt_num") val attemptNum: Int,
    @SerialName("started_at") val startedAt: String,
    val status: String,
)

@Serializable
data class StopTurnResponseDto(
    val status: String,
    @SerialName("attempt_id") val attemptId: String,
    @SerialName("coach_mutated") val coachMutated: Boolean,
)

@Serializable
data class DismissProposalResponseDto(
    @SerialName("proposal_open") val proposalOpen: Boolean,
)

@Serializable
data class DeleteThreadResponseDto(
    val deleted: Boolean,
)

enum class TurnStatus {
    PENDING,
    RUNNING,
    COMPLETED,
    FAILED,
    CANCELLED,
    UNKNOWN,
    ;

    val isTerminal: Boolean
        get() = this == COMPLETED || this == FAILED || this == CANCELLED

    companion object {
        fun fromWire(raw: String): TurnStatus = when (raw) {
            "pending" -> PENDING
            "running" -> RUNNING
            "completed" -> COMPLETED
            "failed" -> FAILED
            "cancelled" -> CANCELLED
            else -> UNKNOWN
        }
    }
}

// ---- Request DTOs (serialized with WellnessJson explicitNulls = false) ----

@Serializable
data class CreateThreadRequestDto(
    @SerialName("client_request_id") val clientRequestId: String? = null,
    val provider: String? = null,
    val model: String? = null,
    @SerialName("starter_id") val starterId: String? = null,
    @SerialName("sync_note") val syncNote: String? = null,
    val message: String? = null,
)

@Serializable
data class PostMessageRequestDto(
    @SerialName("client_request_id") val clientRequestId: String? = null,
    val action: String? = null,
    @SerialName("proposal_message_id") val proposalMessageId: Long? = null,
    @SerialName("sync_note") val syncNote: String? = null,
    val message: String? = null,
)

@Serializable
data class StopTurnRequestDto(
    @SerialName("attempt_id") val attemptId: String,
)

@Serializable
data class RetryTurnRequestDto(
    @SerialName("client_request_id") val clientRequestId: String? = null,
    @SerialName("expected_attempt_id") val expectedAttemptId: String,
    @SerialName("sync_note") val syncNote: String? = null,
)

@Serializable
data class ForkThreadRequestDto(
    @SerialName("client_request_id") val clientRequestId: String? = null,
    val provider: String,
    val model: String? = null,
    val action: String,
    @SerialName("proposal_message_id") val proposalMessageId: Long? = null,
    @SerialName("expected_attempt_id") val expectedAttemptId: String? = null,
    @SerialName("sync_note") val syncNote: String? = null,
    val message: String? = null,
)

@Serializable
data class DismissProposalRequestDto(
    @SerialName("proposal_message_id") val proposalMessageId: Long,
)
