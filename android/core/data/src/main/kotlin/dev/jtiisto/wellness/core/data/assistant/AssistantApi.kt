package dev.jtiisto.wellness.core.data.assistant

import dev.jtiisto.wellness.core.data.network.ServerConfig
import dev.jtiisto.wellness.core.data.sync.DebugLog
import dev.jtiisto.wellness.core.data.sync.ServerSessionGate
import io.ktor.client.HttpClient
import io.ktor.client.plugins.ResponseException
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.content.TextContent
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Typed non-2xx error from `/api/assistant/` (`specs/assistant.md` §1).
 *
 * Callers branch strictly on [status] and [errorCode] — never by substring
 * matching [detail]. FastAPI `422` validation arrays normalize to
 * `errorCode = "schema_validation"`, `detail = "Invalid request"`.
 */
class AssistantHttpException(
    val status: Int,
    val errorCode: String?,
    val detail: String?,
    val activeThreadId: Long? = null,
    val activeAttemptId: String? = null,
    cause: Throwable? = null,
) : RuntimeException(detail ?: "HTTP $status", cause) {

    val isServerError: Boolean get() = status in 500..599

    val isAuthoritativeThreadNotFound: Boolean
        get() = status == 404 && errorCode == ERROR_THREAD_NOT_FOUND

    companion object {
        const val ERROR_THREAD_NOT_FOUND = "thread_not_found"
        const val ERROR_STARTER_NOT_FOUND = "starter_not_found"
        const val ERROR_ATTEMPT_NOT_FOUND = "attempt_not_found"
        const val ERROR_BUSY = "busy"
        const val ERROR_STALE_PROPOSAL = "stale_proposal"
        const val ERROR_UNRESUMABLE_THREAD = "unresumable_thread"
        const val ERROR_INVALID_RETRY_STATE = "invalid_retry_state"
        const val ERROR_ATTEMPT_MISMATCH = "attempt_mismatch"
        const val ERROR_STOP_IN_PROGRESS = "stop_in_progress"
        const val ERROR_REQUEST_ID_CONFLICT = "request_id_conflict"
        const val ERROR_THREAD_ACTIVE = "thread_active"
        const val ERROR_VALIDATION_ERROR = "validation_error"
        const val ERROR_SCHEMA_VALIDATION = "schema_validation"
    }
}

/**
 * Ktor client for all 13 `/api/assistant/` endpoints.
 *
 * Every HTTP mutation executes inside [ServerSessionGate.withDispatchTicket] so
 * a server switch (`gate.markClosed()`) atomically blocks new mutations and
 * awaits in-flight ones before wiping `payload_cache`.
 */
class AssistantApi(
    private val client: HttpClient,
    private val config: ServerConfig,
    private val session: ServerSessionGate,
    private val json: Json,
    private val debugLog: DebugLog? = null,
) {

    // ---- 6 read endpoints (no-store) ---------------------------------------

    suspend fun config(): String = guarded { getRaw(CONFIG_PATH) }

    suspend fun starters(): String = guarded { getRaw(STARTERS_PATH) }

    suspend fun active(): String = guarded { getRaw(ACTIVE_PATH) }

    suspend fun threads(): String = guarded { getRaw(THREADS_PATH) }

    suspend fun thread(id: Long): String = guarded { getRaw("$THREADS_PATH/$id") }

    suspend fun attemptReceipt(attemptId: String): String =
        guarded { getRaw("$ATTEMPTS_PATH/$attemptId") }

    // ---- 7 mutation endpoints (all fenced by session.withDispatchTicket) ---

    suspend fun createThread(request: CreateThreadRequestDto): TurnAdmissionResponseDto =
        createThreadRaw(json.encodeToString(CreateThreadRequestDto.serializer(), request))

    suspend fun createThreadRaw(encodedJsonBody: String): TurnAdmissionResponseDto =
        session.withDispatchTicket {
            val raw = guarded { postRawJson(THREADS_PATH, encodedJsonBody).bodyAsText() }
            json.decodeFromString(TurnAdmissionResponseDto.serializer(), raw)
        }

    suspend fun sendMessage(threadId: Long, request: PostMessageRequestDto): TurnAdmissionResponseDto =
        sendMessageRaw(threadId, json.encodeToString(PostMessageRequestDto.serializer(), request))

    suspend fun sendMessageRaw(threadId: Long, encodedJsonBody: String): TurnAdmissionResponseDto =
        session.withDispatchTicket {
            val raw = guarded {
                postRawJson("$THREADS_PATH/$threadId/messages", encodedJsonBody).bodyAsText()
            }
            json.decodeFromString(TurnAdmissionResponseDto.serializer(), raw)
        }

    suspend fun stopTurn(threadId: Long, request: StopTurnRequestDto): StopTurnResponseDto =
        session.withDispatchTicket {
            val encoded = json.encodeToString(StopTurnRequestDto.serializer(), request)
            val raw = guarded {
                postRawJson("$THREADS_PATH/$threadId/stop", encoded).bodyAsText()
            }
            json.decodeFromString(StopTurnResponseDto.serializer(), raw)
        }

    suspend fun retryTurn(threadId: Long, request: RetryTurnRequestDto): TurnAdmissionResponseDto =
        retryTurnRaw(threadId, json.encodeToString(RetryTurnRequestDto.serializer(), request))

    suspend fun retryTurnRaw(threadId: Long, encodedJsonBody: String): TurnAdmissionResponseDto =
        session.withDispatchTicket {
            val raw = guarded {
                postRawJson("$THREADS_PATH/$threadId/retry", encodedJsonBody).bodyAsText()
            }
            json.decodeFromString(TurnAdmissionResponseDto.serializer(), raw)
        }

    suspend fun forkThread(threadId: Long, request: ForkThreadRequestDto): TurnAdmissionResponseDto =
        forkThreadRaw(threadId, json.encodeToString(ForkThreadRequestDto.serializer(), request))

    suspend fun forkThreadRaw(threadId: Long, encodedJsonBody: String): TurnAdmissionResponseDto =
        session.withDispatchTicket {
            val raw = guarded {
                postRawJson("$THREADS_PATH/$threadId/fork", encodedJsonBody).bodyAsText()
            }
            json.decodeFromString(TurnAdmissionResponseDto.serializer(), raw)
        }

    suspend fun dismissProposal(
        threadId: Long,
        request: DismissProposalRequestDto,
    ): DismissProposalResponseDto =
        session.withDispatchTicket {
            val encoded = json.encodeToString(DismissProposalRequestDto.serializer(), request)
            val raw = guarded {
                postRawJson("$THREADS_PATH/$threadId/dismiss-proposal", encoded).bodyAsText()
            }
            json.decodeFromString(DismissProposalResponseDto.serializer(), raw)
        }

    suspend fun deleteThread(threadId: Long): DeleteThreadResponseDto =
        session.withDispatchTicket {
            val raw = guarded { client.delete(config.endpoint("$THREADS_PATH/$threadId")).bodyAsText() }
            json.decodeFromString(DeleteThreadResponseDto.serializer(), raw)
        }

    private suspend fun getRaw(path: String): String =
        client.get(config.endpoint(path)) {
            header(HttpHeaders.CacheControl, "no-store")
            header(HttpHeaders.Pragma, "no-cache")
        }.bodyAsText()

    private suspend fun postRawJson(path: String, encodedJsonBody: String) =
        client.post(config.endpoint(path)) {
            setBody(TextContent(encodedJsonBody, ContentType.Application.Json))
        }

    private suspend fun <T> guarded(block: suspend () -> T): T = try {
        block()
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (response: ResponseException) {
        val status = response.response.status.value
        val body = try {
            response.response.bodyAsText()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Throwable) {
            null
        }
        val parsed = parseAssistantError(json, status, body, response)
        // Privacy rule: log only HTTP status and machine error_code, never detail text.
        debugLog?.log(
            LOG_TAG,
            "assistant http error",
            buildJsonObject {
                put("status", parsed.status)
                parsed.errorCode?.let { put("errorCode", it) }
            },
        )
        throw parsed
    }

    companion object {
        const val BASE_PATH = "/api/assistant"
        const val CONFIG_PATH = "$BASE_PATH/config"
        const val STARTERS_PATH = "$BASE_PATH/starters"
        const val ACTIVE_PATH = "$BASE_PATH/active"
        const val THREADS_PATH = "$BASE_PATH/threads"
        const val ATTEMPTS_PATH = "$BASE_PATH/attempts"

        private const val LOG_TAG = "assistant-http"
        private const val DETAIL_KEY = "detail"
        private const val ERROR_CODE_KEY = "error_code"
        private const val ACTIVE_THREAD_ID_KEY = "active_thread_id"
        private const val ACTIVE_ATTEMPT_ID_KEY = "active_attempt_id"

        internal fun parseAssistantError(
            json: Json,
            status: Int,
            rawBody: String?,
            cause: Throwable? = null,
        ): AssistantHttpException {
            val obj = try {
                rawBody?.let { json.parseToJsonElement(it) as? JsonObject }
            } catch (_: Throwable) {
                null
            }

            if (obj == null) {
                return AssistantHttpException(status = status, errorCode = null, detail = null, cause = cause)
            }

            val rawDetail = obj[DETAIL_KEY]
            if (status == 422 && rawDetail is JsonArray) {
                return AssistantHttpException(
                    status = status,
                    errorCode = AssistantHttpException.ERROR_SCHEMA_VALIDATION,
                    detail = "Invalid request",
                    cause = cause,
                )
            }

            val errorCode = (obj[ERROR_CODE_KEY] as? JsonPrimitive)
                ?.takeIf { it.isString }
                ?.content
                ?.takeIf { it.isNotBlank() }

            val detail = (rawDetail as? JsonPrimitive)
                ?.takeIf { it.isString }
                ?.content
                ?.takeIf { it.isNotBlank() }

            val isBusy = status == 409 && errorCode == AssistantHttpException.ERROR_BUSY
            val activeThreadId = if (isBusy) {
                (obj[ACTIVE_THREAD_ID_KEY] as? JsonPrimitive)?.longOrNull
            } else {
                null
            }
            val activeAttemptId = if (isBusy) {
                (obj[ACTIVE_ATTEMPT_ID_KEY] as? JsonPrimitive)
                    ?.takeIf { it.isString }
                    ?.content
                    ?.takeIf { it.isNotBlank() }
            } else {
                null
            }

            return AssistantHttpException(
                status = status,
                errorCode = errorCode,
                detail = detail,
                activeThreadId = activeThreadId,
                activeAttemptId = activeAttemptId,
                cause = cause,
            )
        }
    }
}
