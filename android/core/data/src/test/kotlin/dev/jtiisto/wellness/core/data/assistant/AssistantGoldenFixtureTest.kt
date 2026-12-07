package dev.jtiisto.wellness.core.data.assistant

import dev.jtiisto.wellness.core.data.WellnessJson
import dev.jtiisto.wellness.core.data.network.ServerConfig
import dev.jtiisto.wellness.core.data.network.buildHttpClient
import dev.jtiisto.wellness.core.data.sync.DebugLog
import dev.jtiisto.wellness.core.data.sync.ServerSessionClosedException
import dev.jtiisto.wellness.core.data.sync.ServerSessionGate
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Assistant wire-contract tests against the 32 SHARED golden fixtures staged
 * from `../test/assistant/golden/` onto `/golden/assistant/<name>.json` by
 * `stageSharedAssistantGoldens` in `:core:data`.
 */
class AssistantGoldenFixtureTest {

    private val json = WellnessJson
    private val config = ServerConfig("http://localhost:9001/wellness")

    private val debugLog = mockk<DebugLog>(relaxed = true).also {
        every { it.log(any(), any(), any()) } returns Unit
    }

    private fun fixture(name: String): String {
        val stream = javaClass.getResourceAsStream("/golden/assistant/$name")
        assertNotNull(stream, "missing staged golden fixture /golden/assistant/$name")
        return requireNotNull(stream).use { it.readBytes().decodeToString() }
    }

    private fun buildApi(
        engine: MockEngine,
        gate: ServerSessionGate = ServerSessionGate(),
        log: DebugLog = debugLog,
    ): AssistantApi = AssistantApi(
        client = buildHttpClient(engine, config, json, log),
        config = config,
        session = gate,
        json = json,
        debugLog = log,
    )

    private fun MockRequestHandleScope.respondJson(
        body: String,
        status: HttpStatusCode = HttpStatusCode.OK,
    ) = respond(
        content = body,
        status = status,
        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
    )

    private fun assertNoStoreGet(request: HttpRequestData, expectedPath: String) {
        assertEquals(HttpMethod.Get, request.method)
        assertEquals(expectedPath, request.url.encodedPath)
        assertEquals("no-store", request.headers[HttpHeaders.CacheControl])
        assertEquals("no-cache", request.headers[HttpHeaders.Pragma])
    }

    // ---- 1. Classpath staging verification ---------------------------------

    @Test
    @DisplayName("all 32 shared assistant golden fixtures are staged onto /golden/assistant/ and parse as JSON")
    fun all32StagedGoldenFixturesLoadAsValidJson() {
        assertEquals(32, ALL_GOLDEN_FIXTURES.size)
        for (name in ALL_GOLDEN_FIXTURES) {
            val raw = fixture(name)
            assertTrue(raw.isNotBlank(), "fixture $name should not be blank")
            assertNotNull(json.parseToJsonElement(raw), "fixture $name should parse as JSON")
        }
    }

    // ---- 2. Request DTO round-trip & omit-never-null tests -----------------

    @Test
    @DisplayName("create-thread-request.json decodes to CreateThreadRequestDto and re-encodes identically without null sync_note")
    fun createThreadRequestRoundTripsAndOmitsNullOptionals() {
        val raw = fixture("create-thread-request.json")
        val dto = json.decodeFromString(CreateThreadRequestDto.serializer(), raw)

        assertEquals("11111111-2222-4333-8444-555555555551", dto.clientRequestId)
        assertEquals("agy", dto.provider)
        assertEquals("gemini-4-carbon-high", dto.model)
        assertEquals("move_workout", dto.starterId)
        assertNull(dto.syncNote)
        assertEquals("Move 2030-01-16 strength session to 2030-01-18", dto.message)

        val reEncoded = json.encodeToString(CreateThreadRequestDto.serializer(), dto)
        assertEquals(json.parseToJsonElement(raw), json.parseToJsonElement(reEncoded))
        assertFalse(reEncoded.contains("sync_note"))
        assertFalse(reEncoded.contains("null"))
    }

    @Test
    @DisplayName("post-message-request.json and post-apply-request.json round-trip through PostMessageRequestDto")
    fun postMessageAndApplyRequestsRoundTripAndOmitNullOptionals() {
        val messageRaw = fixture("post-message-request.json")
        val messageDto = json.decodeFromString(PostMessageRequestDto.serializer(), messageRaw)

        assertEquals("11111111-2222-4333-8444-555555555552", messageDto.clientRequestId)
        assertEquals("message", messageDto.action)
        assertNull(messageDto.proposalMessageId)
        assertEquals("HR strap session still recording locally", messageDto.syncNote)
        assertEquals("Also check if 2030-01-19 is free instead", messageDto.message)

        val messageReEncoded = json.encodeToString(PostMessageRequestDto.serializer(), messageDto)
        assertEquals(json.parseToJsonElement(messageRaw), json.parseToJsonElement(messageReEncoded))
        assertFalse(messageReEncoded.contains("proposal_message_id"))
        assertFalse(messageReEncoded.contains("null"))

        val applyRaw = fixture("post-apply-request.json")
        val applyDto = json.decodeFromString(PostMessageRequestDto.serializer(), applyRaw)

        assertEquals("11111111-2222-4333-8444-555555555553", applyDto.clientRequestId)
        assertEquals("apply", applyDto.action)
        assertEquals(12L, applyDto.proposalMessageId)
        assertNull(applyDto.syncNote)
        assertNull(applyDto.message)

        val applyReEncoded = json.encodeToString(PostMessageRequestDto.serializer(), applyDto)
        assertEquals(json.parseToJsonElement(applyRaw), json.parseToJsonElement(applyReEncoded))
        assertFalse(applyReEncoded.contains("sync_note"))
        assertFalse(applyReEncoded.contains("\"message\""))
        assertFalse(applyReEncoded.contains("null"))
    }

    @Test
    @DisplayName("stop, retry, fork, and dismiss request goldens round-trip through their request DTOs")
    fun stopRetryForkAndDismissRequestsRoundTripAndOmitNullOptionals() {
        val stopRaw = fixture("stop-turn-request.json")
        val stopDto = json.decodeFromString(StopTurnRequestDto.serializer(), stopRaw)
        assertEquals("22222222-3333-4444-8555-666666666663", stopDto.attemptId)
        val stopReEncoded = json.encodeToString(StopTurnRequestDto.serializer(), stopDto)
        assertEquals(json.parseToJsonElement(stopRaw), json.parseToJsonElement(stopReEncoded))

        val retryRaw = fixture("retry-turn-request.json")
        val retryDto = json.decodeFromString(RetryTurnRequestDto.serializer(), retryRaw)
        assertEquals("11111111-2222-4333-8444-555555555554", retryDto.clientRequestId)
        assertEquals("22222222-3333-4444-8555-666666666662", retryDto.expectedAttemptId)
        assertNull(retryDto.syncNote)
        val retryReEncoded = json.encodeToString(RetryTurnRequestDto.serializer(), retryDto)
        assertEquals(json.parseToJsonElement(retryRaw), json.parseToJsonElement(retryReEncoded))
        assertFalse(retryReEncoded.contains("sync_note"))
        assertFalse(retryReEncoded.contains("null"))

        val forkRaw = fixture("fork-thread-request.json")
        val forkDto = json.decodeFromString(ForkThreadRequestDto.serializer(), forkRaw)
        assertEquals("11111111-2222-4333-8444-555555555555", forkDto.clientRequestId)
        assertEquals("claude", forkDto.provider)
        assertEquals("sonnet", forkDto.model)
        assertEquals("recover", forkDto.action)
        assertNull(forkDto.proposalMessageId)
        assertEquals("22222222-3333-4444-8555-666666666662", forkDto.expectedAttemptId)
        assertNull(forkDto.syncNote)
        assertNull(forkDto.message)
        val forkReEncoded = json.encodeToString(ForkThreadRequestDto.serializer(), forkDto)
        assertEquals(json.parseToJsonElement(forkRaw), json.parseToJsonElement(forkReEncoded))
        assertFalse(forkReEncoded.contains("proposal_message_id"))
        assertFalse(forkReEncoded.contains("sync_note"))
        assertFalse(forkReEncoded.contains("\"message\""))
        assertFalse(forkReEncoded.contains("null"))

        val dismissRaw = fixture("dismiss-proposal-request.json")
        val dismissDto = json.decodeFromString(DismissProposalRequestDto.serializer(), dismissRaw)
        assertEquals(12L, dismissDto.proposalMessageId)
        val dismissReEncoded = json.encodeToString(DismissProposalRequestDto.serializer(), dismissDto)
        assertEquals(json.parseToJsonElement(dismissRaw), json.parseToJsonElement(dismissReEncoded))
    }

    @Test
    @DisplayName("explicit null optional fields on request DTOs are omitted by WellnessJson and never serialized as null")
    fun optionalNullRequestFieldsAreOmittedNeverEncodedAsNull() {
        val emptyCreate = json.encodeToString(
            CreateThreadRequestDto.serializer(),
            CreateThreadRequestDto(
                clientRequestId = null,
                provider = null,
                model = null,
                starterId = null,
                syncNote = null,
                message = null,
            ),
        )
        assertEquals("{}", emptyCreate)

        val partialCreate = json.encodeToString(
            CreateThreadRequestDto.serializer(),
            CreateThreadRequestDto(
                clientRequestId = "11111111-2222-4333-8444-555555555599",
                provider = "agy",
                model = null,
                starterId = null,
                syncNote = null,
                message = null,
            ),
        )
        assertFalse(partialCreate.contains("null"))
        assertFalse(partialCreate.contains("model"))
        assertFalse(partialCreate.contains("starter_id"))
        assertFalse(partialCreate.contains("sync_note"))
        assertFalse(partialCreate.contains("message"))

        val minimalPost = json.encodeToString(
            PostMessageRequestDto.serializer(),
            PostMessageRequestDto(
                clientRequestId = null,
                action = "message",
                proposalMessageId = null,
                syncNote = null,
                message = null,
            ),
        )
        assertEquals("""{"action":"message"}""", minimalPost)

        val minimalRetry = json.encodeToString(
            RetryTurnRequestDto.serializer(),
            RetryTurnRequestDto(
                clientRequestId = null,
                expectedAttemptId = "22222222-3333-4444-8555-666666666662",
                syncNote = null,
            ),
        )
        assertEquals("""{"expected_attempt_id":"22222222-3333-4444-8555-666666666662"}""", minimalRetry)

        val minimalFork = json.encodeToString(
            ForkThreadRequestDto.serializer(),
            ForkThreadRequestDto(
                clientRequestId = null,
                provider = "claude",
                model = null,
                action = "continue",
                proposalMessageId = null,
                expectedAttemptId = null,
                syncNote = null,
                message = null,
            ),
        )
        assertEquals("""{"provider":"claude","action":"continue"}""", minimalFork)
    }

    // ---- 3. All 13 AssistantApi endpoints end-to-end via MockEngine --------

    @Test
    @DisplayName("config() and starters() send no-store GETs and decode config-response.json and starters-response.json")
    fun configAndStartersReadEndpointsSendNoStoreAndDecodeGoldens() = runTest {
        val captured = mutableListOf<HttpRequestData>()
        val engine = MockEngine { request ->
            captured += request
            when (request.url.encodedPath) {
                "/wellness/api/assistant/config" -> respondJson(fixture("config-response.json"))
                "/wellness/api/assistant/starters" -> respondJson(fixture("starters-response.json"))
                else -> error("unexpected path ${request.url.encodedPath}")
            }
        }
        val api = buildApi(engine)

        val configDto = json.decodeFromString(AssistantConfigDto.serializer(), api.config())
        val starters = json.decodeFromString(ListSerializer(AssistantStarterDto.serializer()), api.starters())

        assertEquals(2, captured.size)
        assertNoStoreGet(captured[0], "/wellness/api/assistant/config")
        assertNoStoreGet(captured[1], "/wellness/api/assistant/starters")

        assertEquals("agy", configDto.defaultProvider)
        assertEquals(360, configDto.turnTimeoutSec)
        assertEquals(3, configDto.providers.size)
        assertEquals("agy", configDto.providers[0].id)
        assertEquals("Antigravity", configDto.providers[0].label)
        assertTrue(configDto.providers[0].available)
        assertEquals("gemini-4-carbon-high", configDto.providers[0].defaultModel)
        assertEquals(
            listOf("gemini-4-carbon-high", "gemini-4-carbon-medium", "gemini-4-neon-high"),
            configDto.providers[0].models,
        )
        assertEquals("claude", configDto.providers[1].id)
        assertEquals("sonnet", configDto.providers[1].defaultModel)
        assertEquals("codex", configDto.providers[2].id)
        assertFalse(configDto.providers[2].available)
        assertNull(configDto.providers[2].defaultModel)
        assertTrue(configDto.providers[2].models.isEmpty())

        assertEquals(6, starters.size)
        assertEquals("weekly_summary", starters[0].id)
        assertFalse(starters[0].requiresInput)
        assertNull(starters[0].icon)
        assertNull(starters[0].placeholder)
        assertEquals("recovery_check", starters[1].id)
        assertEquals("heart", starters[1].icon)
        assertNull(starters[1].placeholder)
        assertEquals("move_workout", starters[2].id)
        assertTrue(starters[2].requiresInput)
        assertEquals("calendar", starters[2].icon)
        assertEquals("e.g., Move tomorrow's strength session to Saturday", starters[2].placeholder)
    }

    @Test
    @DisplayName("active() handles both idle and running envelopes and attemptReceipt() decodes attempt-receipt-response.json")
    fun activeAndAttemptReceiptReadEndpointsSendNoStoreAndDecodeGoldens() = runTest {
        val captured = mutableListOf<HttpRequestData>()
        var activeCalls = 0
        val receiptAttemptId = "22222222-3333-4444-8555-666666666664"
        val engine = MockEngine { request ->
            captured += request
            when (request.url.encodedPath) {
                "/wellness/api/assistant/active" -> {
                    activeCalls++
                    val body = if (activeCalls == 1) {
                        fixture("active-idle-response.json")
                    } else {
                        fixture("active-running-response.json")
                    }
                    respondJson(body)
                }
                "/wellness/api/assistant/attempts/$receiptAttemptId" ->
                    respondJson(fixture("attempt-receipt-response.json"))
                else -> error("unexpected path ${request.url.encodedPath}")
            }
        }
        val api = buildApi(engine)

        val idleEnvelope = json.decodeFromString(ActiveTurnEnvelopeDto.serializer(), api.active())
        val runningEnvelope = json.decodeFromString(ActiveTurnEnvelopeDto.serializer(), api.active())
        val receipt = json.decodeFromString(
            AttemptReceiptDto.serializer(),
            api.attemptReceipt(receiptAttemptId),
        )

        assertEquals(3, captured.size)
        assertNoStoreGet(captured[0], "/wellness/api/assistant/active")
        assertNoStoreGet(captured[1], "/wellness/api/assistant/active")
        assertNoStoreGet(captured[2], "/wellness/api/assistant/attempts/$receiptAttemptId")

        assertNull(idleEnvelope.active)
        val running = requireNotNull(runningEnvelope.active)
        assertEquals(7L, running.threadId)
        assertEquals(16L, running.messageId)
        assertEquals("22222222-3333-4444-8555-666666666663", running.attemptId)
        assertEquals(1, running.attemptNum)
        assertEquals("running", running.status)
        assertEquals(TurnStatus.RUNNING, TurnStatus.fromWire(running.status))
        assertFalse(TurnStatus.fromWire(running.status).isTerminal)
        assertEquals("message", running.action)
        assertEquals("2030-01-15T18:40:00.123456Z", running.startedAt)

        assertEquals(receiptAttemptId, receipt.attemptId)
        assertEquals(8L, receipt.threadId)
        assertEquals(18L, receipt.messageId)
        assertEquals("completed", receipt.status)
        assertEquals(TurnStatus.COMPLETED, TurnStatus.fromWire(receipt.status))
        assertTrue(receipt.coachMutated)
    }

    @Test
    @DisplayName("threads() and thread(42) decode summaries, messages, proposal state, active attempt, and TurnStatus values")
    fun threadsListAndThreadDetailReadEndpointsDecodeSummariesMessagesAndTurnStatuses() = runTest {
        val captured = mutableListOf<HttpRequestData>()
        val engine = MockEngine { request ->
            captured += request
            when (request.url.encodedPath) {
                "/wellness/api/assistant/threads" -> respondJson(fixture("threads-list-response.json"))
                "/wellness/api/assistant/threads/42" -> respondJson(fixture("thread-detail-response.json"))
                else -> error("unexpected path ${request.url.encodedPath}")
            }
        }
        val api = buildApi(engine)

        val summaries = json.decodeFromString(ListSerializer(ThreadSummaryDto.serializer()), api.threads())
        val detail = json.decodeFromString(ThreadDetailDto.serializer(), api.thread(42L))

        assertEquals(2, captured.size)
        assertNoStoreGet(captured[0], "/wellness/api/assistant/threads")
        assertNoStoreGet(captured[1], "/wellness/api/assistant/threads/42")

        assertEquals(2, summaries.size)
        assertEquals(8L, summaries[0].id)
        assertEquals("claude", summaries[0].provider)
        assertEquals("sonnet", summaries[0].model)
        assertEquals(7L, summaries[0].forkedFromId)
        assertTrue(summaries[0].resumable)
        assertFalse(summaries[0].proposalOpen)
        assertNull(summaries[0].proposalMessageId)
        assertTrue(summaries[0].coachMutated)

        assertEquals(7L, summaries[1].id)
        assertEquals("codex", summaries[1].provider)
        assertNull(summaries[1].model)
        assertNull(summaries[1].forkedFromId)
        assertTrue(summaries[1].proposalOpen)
        assertEquals(12L, summaries[1].proposalMessageId)
        assertFalse(summaries[1].coachMutated)

        assertEquals(7L, detail.id)
        assertEquals("Move workout: Move 2030-01-16 strength session to 2030-01-18", detail.title)
        assertEquals("agy", detail.provider)
        assertEquals("gemini-4-carbon-high", detail.model)
        assertNull(detail.forkedFromId)
        assertEquals("running", detail.status)
        assertEquals(TurnStatus.RUNNING, TurnStatus.fromWire(detail.status))
        assertTrue(detail.resumable)
        assertTrue(detail.proposalOpen)
        assertEquals(12L, detail.proposalMessageId)
        assertFalse(detail.coachMutated)
        assertEquals(6, detail.messages.size)

        // Completed proposal message (id = 12)
        val proposalMsg = detail.messages[1]
        assertEquals(12L, proposalMsg.id)
        assertEquals("assistant", proposalMsg.role)
        assertEquals(TurnStatus.COMPLETED, TurnStatus.fromWire(proposalMsg.status))
        assertTrue(TurnStatus.fromWire(proposalMsg.status).isTerminal)
        assertTrue(requireNotNull(proposalMsg.responseMarkdown).contains("2030-01-18"))
        assertEquals("2030-01-15T18:31:05.654321Z", proposalMsg.completedAt)

        // Failed attempt message (id = 14, attemptNum = 2)
        val failedMsg = detail.messages[3]
        assertEquals(14L, failedMsg.id)
        assertEquals(2, failedMsg.attemptNum)
        assertEquals(TurnStatus.FAILED, TurnStatus.fromWire(failedMsg.status))
        assertTrue(TurnStatus.fromWire(failedMsg.status).isTerminal)
        assertEquals("Assistant turn timed out after 360s", failedMsg.errorMessage)

        // Active running attempt at tail (id = 16)
        val activeAttempt = detail.messages.last()
        assertEquals(16L, activeAttempt.id)
        assertEquals(5, activeAttempt.ordinal)
        assertEquals("22222222-3333-4444-8555-666666666663", activeAttempt.attemptId)
        assertEquals(TurnStatus.RUNNING, TurnStatus.fromWire(activeAttempt.status))
        assertFalse(TurnStatus.fromWire(activeAttempt.status).isTerminal)
        assertEquals(
            "Running coach-localdb · get_workout_plan (2030-01-19)",
            activeAttempt.progressStep,
        )
        assertNull(activeAttempt.completedAt)

        // Remaining TurnStatus wire mappings
        assertEquals(TurnStatus.PENDING, TurnStatus.fromWire("pending"))
        assertFalse(TurnStatus.PENDING.isTerminal)
        assertEquals(TurnStatus.CANCELLED, TurnStatus.fromWire("cancelled"))
        assertTrue(TurnStatus.CANCELLED.isTerminal)
        assertEquals(TurnStatus.UNKNOWN, TurnStatus.fromWire("future_server_state"))
        assertFalse(TurnStatus.UNKNOWN.isTerminal)
    }

    @Test
    @DisplayName("createThread, sendMessage (message + apply), retryTurn, and forkThread POST golden payloads and decode turn-admission-response.json")
    fun admissionMutationEndpointsPostGoldenRequestsAndDecodeTurnAdmission() = runTest {
        data class CapturedPost(
            val method: HttpMethod,
            val path: String,
            val contentType: ContentType?,
            val body: String,
        )

        val posts = mutableListOf<CapturedPost>()
        val admissionJson = fixture("turn-admission-response.json")
        val engine = MockEngine { request ->
            posts += CapturedPost(
                method = request.method,
                path = request.url.encodedPath,
                contentType = request.body.contentType?.withoutParameters(),
                body = request.body.toByteArray().decodeToString(),
            )
            respondJson(admissionJson, status = HttpStatusCode.Created)
        }
        val api = buildApi(engine)

        val createRaw = fixture("create-thread-request.json")
        val postMessageRaw = fixture("post-message-request.json")
        val postApplyRaw = fixture("post-apply-request.json")
        val retryRaw = fixture("retry-turn-request.json")
        val forkRaw = fixture("fork-thread-request.json")

        val createRes = api.createThread(json.decodeFromString(CreateThreadRequestDto.serializer(), createRaw))
        val messageRes = api.sendMessage(
            42L,
            json.decodeFromString(PostMessageRequestDto.serializer(), postMessageRaw),
        )
        val applyRes = api.sendMessage(
            42L,
            json.decodeFromString(PostMessageRequestDto.serializer(), postApplyRaw),
        )
        val retryRes = api.retryTurn(
            42L,
            json.decodeFromString(RetryTurnRequestDto.serializer(), retryRaw),
        )
        val forkRes = api.forkThread(
            42L,
            json.decodeFromString(ForkThreadRequestDto.serializer(), forkRaw),
        )

        val expectedAdmission = TurnAdmissionResponseDto(
            threadId = 7L,
            messageId = 12L,
            attemptId = "22222222-3333-4444-8555-666666666660",
            attemptNum = 1,
            startedAt = "2030-01-15T18:30:00.123456Z",
            status = "pending",
        )
        assertEquals(expectedAdmission, createRes)
        assertEquals(expectedAdmission, messageRes)
        assertEquals(expectedAdmission, applyRes)
        assertEquals(expectedAdmission, retryRes)
        assertEquals(expectedAdmission, forkRes)

        assertEquals(5, posts.size)
        val expectedCalls = listOf(
            "/wellness/api/assistant/threads" to createRaw,
            "/wellness/api/assistant/threads/42/messages" to postMessageRaw,
            "/wellness/api/assistant/threads/42/messages" to postApplyRaw,
            "/wellness/api/assistant/threads/42/retry" to retryRaw,
            "/wellness/api/assistant/threads/42/fork" to forkRaw,
        )
        for ((index, expected) in expectedCalls.withIndex()) {
            val (expectedPath, expectedFixtureRaw) = expected
            val actual = posts[index]
            assertEquals(HttpMethod.Post, actual.method)
            assertEquals(expectedPath, actual.path)
            assertEquals(ContentType.Application.Json, actual.contentType)
            assertFalse(actual.body.contains("null"))
            assertEquals(
                json.parseToJsonElement(expectedFixtureRaw),
                json.parseToJsonElement(actual.body),
            )
        }
    }

    @Test
    @DisplayName("stopTurn, dismissProposal, and deleteThread send expected requests, decode responses, and respect ServerSessionGate")
    fun stopDismissAndDeleteMutationEndpointsSendExpectedRequestsAndDecodeGoldens() = runTest {
        data class CapturedCall(
            val method: HttpMethod,
            val path: String,
            val contentType: ContentType?,
            val body: String,
        )

        val calls = mutableListOf<CapturedCall>()
        val engine = MockEngine { request ->
            val body = request.body.toByteArray().decodeToString()
            calls += CapturedCall(
                method = request.method,
                path = request.url.encodedPath,
                contentType = request.body.contentType?.withoutParameters(),
                body = body,
            )
            when {
                request.method == HttpMethod.Post &&
                    request.url.encodedPath == "/wellness/api/assistant/threads/42/stop" ->
                    respondJson(fixture("stop-turn-response.json"))
                request.method == HttpMethod.Post &&
                    request.url.encodedPath == "/wellness/api/assistant/threads/42/dismiss-proposal" ->
                    respondJson(fixture("dismiss-proposal-response.json"))
                request.method == HttpMethod.Delete &&
                    request.url.encodedPath == "/wellness/api/assistant/threads/42" ->
                    respondJson(fixture("delete-thread-response.json"))
                else -> error("unexpected ${request.method.value} ${request.url.encodedPath}")
            }
        }
        val gate = ServerSessionGate()
        val api = buildApi(engine, gate = gate)

        val stopRaw = fixture("stop-turn-request.json")
        val dismissRaw = fixture("dismiss-proposal-request.json")

        val stopRes = api.stopTurn(42L, json.decodeFromString(StopTurnRequestDto.serializer(), stopRaw))
        val dismissRes = api.dismissProposal(
            42L,
            json.decodeFromString(DismissProposalRequestDto.serializer(), dismissRaw),
        )
        val deleteRes = api.deleteThread(42L)

        assertEquals(
            StopTurnResponseDto(
                status = "cancelled",
                attemptId = "22222222-3333-4444-8555-666666666663",
                coachMutated = false,
            ),
            stopRes,
        )
        assertEquals(DismissProposalResponseDto(proposalOpen = false), dismissRes)
        assertEquals(DeleteThreadResponseDto(deleted = true), deleteRes)

        assertEquals(3, calls.size)
        assertEquals(HttpMethod.Post, calls[0].method)
        assertEquals("/wellness/api/assistant/threads/42/stop", calls[0].path)
        assertEquals(ContentType.Application.Json, calls[0].contentType)
        assertEquals(json.parseToJsonElement(stopRaw), json.parseToJsonElement(calls[0].body))

        assertEquals(HttpMethod.Post, calls[1].method)
        assertEquals("/wellness/api/assistant/threads/42/dismiss-proposal", calls[1].path)
        assertEquals(ContentType.Application.Json, calls[1].contentType)
        assertEquals(json.parseToJsonElement(dismissRaw), json.parseToJsonElement(calls[1].body))

        assertEquals(HttpMethod.Delete, calls[2].method)
        assertEquals("/wellness/api/assistant/threads/42", calls[2].path)

        // Closing ServerSessionGate blocks subsequent mutations before touching HTTP
        gate.markClosed()
        assertThrows<ServerSessionClosedException> { api.deleteThread(42L) }
        assertEquals(3, calls.size)
    }

    // ---- 4. All 14 error golden fixtures through MockEngine + AssistantApi --

    @Test
    @DisplayName("all 14 error golden fixtures map to exact AssistantHttpException status, errorCode, detail, and busy fields")
    fun all14ErrorGoldenFixturesNormalizeStatusErrorCodeDetailAndBusyMetadata() = runTest {
        var currentCase = ERROR_CASES.first()
        val engine = MockEngine {
            respondJson(fixture(currentCase.fixtureName), status = currentCase.httpStatus)
        }
        val api = buildApi(engine)

        assertEquals(14, ERROR_CASES.size)
        for (testCase in ERROR_CASES) {
            currentCase = testCase
            val thrown = assertThrows<AssistantHttpException>(
                "expected AssistantHttpException for ${testCase.fixtureName}",
            ) {
                api.thread(42L)
            }

            assertEquals(testCase.httpStatus.value, thrown.status, testCase.fixtureName)
            assertEquals(testCase.expectedErrorCode, thrown.errorCode, testCase.fixtureName)
            assertEquals(testCase.expectedDetail, thrown.detail, testCase.fixtureName)
            assertEquals(
                testCase.expectedAuthoritativeThreadNotFound,
                thrown.isAuthoritativeThreadNotFound,
                testCase.fixtureName,
            )
            assertFalse(thrown.isServerError, testCase.fixtureName)
            assertEquals(testCase.expectedActiveThreadId, thrown.activeThreadId, testCase.fixtureName)
            assertEquals(testCase.expectedActiveAttemptId, thrown.activeAttemptId, testCase.fixtureName)
        }

        // Verify 5xx server error classification and non-JSON fallback
        val serverErrorEngine = MockEngine {
            respond(
                content = "Service Unavailable",
                status = HttpStatusCode.ServiceUnavailable,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Text.Plain.toString()),
            )
        }
        val serverError = assertThrows<AssistantHttpException> {
            buildApi(serverErrorEngine).config()
        }
        assertEquals(503, serverError.status)
        assertTrue(serverError.isServerError)
        assertFalse(serverError.isAuthoritativeThreadNotFound)
        assertNull(serverError.errorCode)
        assertNull(serverError.detail)
        assertNull(serverError.activeThreadId)
        assertNull(serverError.activeAttemptId)
    }

    // ---- 5. DebugLog privacy across all error responses --------------------

    @Test
    @DisplayName("DebugLog records only HTTP status and machine errorCode on errors — never detail text from any error fixture")
    fun debugLogOnErrorResponsesLogsOnlyStatusAndErrorCodeNeverDetailText() = runTest {
        data class CapturedLog(
            val tag: String,
            val message: String,
            val data: JsonElement?,
        )

        val capturedLogs = mutableListOf<CapturedLog>()
        val capturingDebugLog = mockk<DebugLog>(relaxed = true).also { mock ->
            every { mock.log(any(), any(), any()) } answers {
                capturedLogs += CapturedLog(
                    tag = firstArg(),
                    message = secondArg(),
                    data = thirdArg<JsonElement?>(),
                )
            }
        }

        var currentCase = ERROR_CASES.first()
        val engine = MockEngine {
            respondJson(fixture(currentCase.fixtureName), status = currentCase.httpStatus)
        }
        val api = buildApi(engine, log = capturingDebugLog)

        for (testCase in ERROR_CASES) {
            currentCase = testCase
            assertThrows<AssistantHttpException> {
                api.sendMessage(
                    42L,
                    PostMessageRequestDto(
                        clientRequestId = "11111111-2222-4333-8444-555555555552",
                        action = "message",
                        message = "Move 2030-01-16 strength session to 2030-01-18",
                    ),
                )
            }
        }

        val assistantErrorLogs = capturedLogs.filter { it.tag == "assistant-http" }
        assertEquals(14, assistantErrorLogs.size)

        // Exact payload check: AssistantApi logs strictly status + optional errorCode.
        for ((index, testCase) in ERROR_CASES.withIndex()) {
            val entry = assistantErrorLogs[index]
            assertEquals("assistant http error", entry.message)
            val expectedData = buildJsonObject {
                put("status", testCase.httpStatus.value)
                testCase.expectedErrorCode?.let { put("errorCode", it) }
            }
            assertEquals(expectedData, entry.data, "unexpected logged data for ${testCase.fixtureName}")
        }

        // Across assistant-http entries, NONE of the detail texts (including "Not Found",
        // normalized "Invalid request", and schema array "Field required") may appear.
        val allDetailTextsIncluding404Phrase = DOMAIN_AND_SCHEMA_DETAIL_STRINGS + "Not Found"
        for (entry in assistantErrorLogs) {
            val serializedData = entry.data?.let { json.encodeToString(JsonElement.serializer(), it) }.orEmpty()
            val combined = "${entry.message} $serializedData"
            for (forbiddenDetail in allDetailTextsIncluding404Phrase) {
                assertFalse(
                    combined.contains(forbiddenDetail),
                    "assistant-http DebugLog leaked detail '$forbiddenDetail' in: $combined",
                )
            }
        }

        // Across ALL DebugLog calls of every tag (including Ktor's INFO-level "http" logger),
        // neither request user message nor any error fixture detail body or JSON key ever appears.
        val allSerializedLogs = capturedLogs.joinToString("\n") { entry ->
            val dataText = entry.data?.let { json.encodeToString(JsonElement.serializer(), it) }.orEmpty()
            "[${entry.tag}] ${entry.message} $dataText"
        }
        val forbiddenEverywhere = DOMAIN_AND_SCHEMA_DETAIL_STRINGS + listOf(
            "Move 2030-01-16 strength session to 2030-01-18",
            "\"detail\"",
            "\"error_code\"",
            "active_attempt_id",
        )
        for (forbidden in forbiddenEverywhere) {
            assertFalse(
                allSerializedLogs.contains(forbidden),
                "DebugLog leaked '$forbidden':\n$allSerializedLogs",
            )
        }
    }

    @Test
    @DisplayName("malformed 2xx mutation bodies fail outside Ktor's receive pipeline so private excerpts never enter DebugLog")
    fun malformedMutationResponsesDecodeOutsideKtorLoggerAndNeverLeakPrivateExcerpt() = runTest {
        val capturedMessages = mutableListOf<String>()
        val capturingDebugLog = mockk<DebugLog>(relaxed = true).also { mock ->
            every { mock.log(any(), any(), any()) } answers {
                val tag = firstArg<String>()
                val msg = secondArg<String>()
                val data = thirdArg<JsonElement?>()
                    ?.let { json.encodeToString(JsonElement.serializer(), it) }
                    .orEmpty()
                capturedMessages += "[$tag] $msg $data"
            }
        }

        val secretMarker = "PRIVATE_CONVERSATION_EXCERPT_2030_01_19"
        val malformedBody = """{"unexpected_html":"<div>$secretMarker</div>"}"""
        val engine = MockEngine {
            respondJson(malformedBody, status = HttpStatusCode.Created)
        }
        val api = buildApi(engine, log = capturingDebugLog)

        assertThrows<SerializationException> {
            api.createThread(
                CreateThreadRequestDto(
                    clientRequestId = "req-malformed-1",
                    provider = "agy",
                    message = "Check 2030-01-19 plan",
                ),
            )
        }

        val joined = capturedMessages.joinToString("\n")
        assertFalse(
            joined.contains(secretMarker),
            "Ktor HTTP receive logger leaked response excerpt:\n$joined",
        )
    }

    private data class ErrorFixtureCase(
        val fixtureName: String,
        val httpStatus: HttpStatusCode,
        val expectedErrorCode: String?,
        val expectedDetail: String?,
        val expectedAuthoritativeThreadNotFound: Boolean = false,
        val expectedActiveThreadId: Long? = null,
        val expectedActiveAttemptId: String? = null,
    )

    private companion object {
        val ALL_GOLDEN_FIXTURES = listOf(
            // 7 request fixtures
            "create-thread-request.json",
            "post-message-request.json",
            "post-apply-request.json",
            "stop-turn-request.json",
            "retry-turn-request.json",
            "fork-thread-request.json",
            "dismiss-proposal-request.json",
            // 11 response fixtures
            "config-response.json",
            "starters-response.json",
            "active-idle-response.json",
            "active-running-response.json",
            "attempt-receipt-response.json",
            "threads-list-response.json",
            "thread-detail-response.json",
            "turn-admission-response.json",
            "stop-turn-response.json",
            "dismiss-proposal-response.json",
            "delete-thread-response.json",
            // 14 error fixtures
            "error-404-thread-not-found.json",
            "error-404-starter-not-found.json",
            "error-404-attempt-not-found.json",
            "error-404-unmounted.json",
            "error-409-busy.json",
            "error-409-stale-proposal.json",
            "error-409-unresumable-thread.json",
            "error-409-invalid-retry-state.json",
            "error-409-attempt-mismatch.json",
            "error-409-stop-in-progress.json",
            "error-409-request-id-conflict.json",
            "error-409-thread-active.json",
            "error-422-validation-error.json",
            "error-422-schema-array.json",
        )

        val ERROR_CASES = listOf(
            ErrorFixtureCase(
                fixtureName = "error-404-thread-not-found.json",
                httpStatus = HttpStatusCode.NotFound,
                expectedErrorCode = AssistantHttpException.ERROR_THREAD_NOT_FOUND,
                expectedDetail = "Thread not found.",
                expectedAuthoritativeThreadNotFound = true,
            ),
            ErrorFixtureCase(
                fixtureName = "error-404-starter-not-found.json",
                httpStatus = HttpStatusCode.NotFound,
                expectedErrorCode = AssistantHttpException.ERROR_STARTER_NOT_FOUND,
                expectedDetail = "Unknown starter_id: 'unknown_starter'",
            ),
            ErrorFixtureCase(
                fixtureName = "error-404-attempt-not-found.json",
                httpStatus = HttpStatusCode.NotFound,
                expectedErrorCode = AssistantHttpException.ERROR_ATTEMPT_NOT_FOUND,
                expectedDetail = "Attempt not found.",
            ),
            ErrorFixtureCase(
                fixtureName = "error-404-unmounted.json",
                httpStatus = HttpStatusCode.NotFound,
                expectedErrorCode = null,
                expectedDetail = "Not Found",
                expectedAuthoritativeThreadNotFound = false,
            ),
            ErrorFixtureCase(
                fixtureName = "error-409-busy.json",
                httpStatus = HttpStatusCode.Conflict,
                expectedErrorCode = AssistantHttpException.ERROR_BUSY,
                expectedDetail = "A turn is already in progress.",
                expectedActiveThreadId = 7L,
                expectedActiveAttemptId = "22222222-3333-4444-8555-666666666663",
            ),
            ErrorFixtureCase(
                fixtureName = "error-409-stale-proposal.json",
                httpStatus = HttpStatusCode.Conflict,
                expectedErrorCode = AssistantHttpException.ERROR_STALE_PROPOSAL,
                expectedDetail = "Open proposal does not match proposal_message_id.",
            ),
            ErrorFixtureCase(
                fixtureName = "error-409-unresumable-thread.json",
                httpStatus = HttpStatusCode.Conflict,
                expectedErrorCode = AssistantHttpException.ERROR_UNRESUMABLE_THREAD,
                expectedDetail = "Thread does not have a resumable provider session.",
            ),
            ErrorFixtureCase(
                fixtureName = "error-409-invalid-retry-state.json",
                httpStatus = HttpStatusCode.Conflict,
                expectedErrorCode = AssistantHttpException.ERROR_INVALID_RETRY_STATE,
                expectedDetail = "Only failed or cancelled turns can be retried.",
            ),
            ErrorFixtureCase(
                fixtureName = "error-409-attempt-mismatch.json",
                httpStatus = HttpStatusCode.Conflict,
                expectedErrorCode = AssistantHttpException.ERROR_ATTEMPT_MISMATCH,
                expectedDetail = "expected_attempt_id does not match the thread's latest attempt.",
            ),
            ErrorFixtureCase(
                fixtureName = "error-409-stop-in-progress.json",
                httpStatus = HttpStatusCode.Conflict,
                expectedErrorCode = AssistantHttpException.ERROR_STOP_IN_PROGRESS,
                expectedDetail = "Turn termination is still in progress.",
            ),
            ErrorFixtureCase(
                fixtureName = "error-409-request-id-conflict.json",
                httpStatus = HttpStatusCode.Conflict,
                expectedErrorCode = AssistantHttpException.ERROR_REQUEST_ID_CONFLICT,
                expectedDetail = "client_request_id was already used with different request parameters.",
            ),
            ErrorFixtureCase(
                fixtureName = "error-409-thread-active.json",
                httpStatus = HttpStatusCode.Conflict,
                expectedErrorCode = AssistantHttpException.ERROR_THREAD_ACTIVE,
                expectedDetail = "Cannot delete a thread while a turn is running.",
            ),
            ErrorFixtureCase(
                fixtureName = "error-422-validation-error.json",
                httpStatus = HttpStatusCode.UnprocessableEntity,
                expectedErrorCode = AssistantHttpException.ERROR_VALIDATION_ERROR,
                expectedDetail = "message must not be blank.",
            ),
            ErrorFixtureCase(
                fixtureName = "error-422-schema-array.json",
                httpStatus = HttpStatusCode.UnprocessableEntity,
                expectedErrorCode = AssistantHttpException.ERROR_SCHEMA_VALIDATION,
                expectedDetail = "Invalid request",
            ),
        )

        val DOMAIN_AND_SCHEMA_DETAIL_STRINGS = listOf(
            "Thread not found.",
            "Unknown starter_id: 'unknown_starter'",
            "Attempt not found.",
            "A turn is already in progress.",
            "Open proposal does not match proposal_message_id.",
            "Thread does not have a resumable provider session.",
            "Only failed or cancelled turns can be retried.",
            "expected_attempt_id does not match the thread's latest attempt.",
            "Turn termination is still in progress.",
            "client_request_id was already used with different request parameters.",
            "Cannot delete a thread while a turn is running.",
            "message must not be blank.",
            "Field required",
            "Invalid request",
        )
    }
}
