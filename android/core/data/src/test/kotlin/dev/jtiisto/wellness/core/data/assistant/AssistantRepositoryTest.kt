package dev.jtiisto.wellness.core.data.assistant

import dev.jtiisto.wellness.core.data.WellnessJson
import dev.jtiisto.wellness.core.data.db.PayloadCacheDao
import dev.jtiisto.wellness.core.data.db.PayloadCacheEntity
import dev.jtiisto.wellness.core.data.network.ServerConfig
import dev.jtiisto.wellness.core.data.network.buildHttpClient
import dev.jtiisto.wellness.core.data.sync.DebugLog
import dev.jtiisto.wellness.core.data.sync.ServerSessionGate
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

@OptIn(ExperimentalCoroutinesApi::class)
class AssistantRepositoryTest {

    private val loggedMessages = mutableListOf<String>()
    private val debugLog = mockk<DebugLog>(relaxed = true).also { mock ->
        every { mock.log(any(), any(), any()) } answers {
            loggedMessages += secondArg<String>()
        }
    }

    private var nowMs: Long = 1_900_000_000_000L
    private val dao = FakeCacheDao()

    // ---- 1. Network-only reads: fetchLiveThread & fetchAttemptReceipt ------

    @Test
    @DisplayName("fetchLiveThread and fetchAttemptReceipt never write payload_cache on 200")
    fun fetchLiveThreadAndAttemptReceiptNeverWriteCacheOn200() = runTest {
        val repo = buildRepository { request ->
            when (request.url.encodedPath) {
                "/wellness/api/assistant/threads/42" -> respondJson(THREAD_42_DETAIL_JSON)
                "/wellness/api/assistant/attempts/att-42" -> respondJson(ATTEMPT_RECEIPT_JSON)
                "/wellness/api/assistant/active" -> respondJson(ACTIVE_RUNNING_JSON)
                else -> error("unexpected path: ${request.url.encodedPath}")
            }
        }

        val live = repo.fetchLiveThread(42L)
        assertEquals(42L, live.detail.id)
        assertEquals(THREAD_42_DETAIL_JSON, live.raw)

        val receipt = repo.fetchAttemptReceipt("att-42")
        assertEquals("att-42", receipt.attemptId)
        assertEquals(42L, receipt.threadId)
        assertTrue(receipt.coachMutated)

        val active = repo.active()
        assertNotNull(active)
        assertEquals(42L, active!!.threadId)

        assertTrue(dao.rows.isEmpty(), "live thread, receipt, and active probes must never populate payload_cache")
        assertEquals(0, dao.findCalls)
        assertEquals(0, dao.upsertCalls)
    }

    @Test
    @DisplayName("fetchLiveThread and fetchAttemptReceipt never read payload_cache on IOException or 503 even when thread_42 is cached")
    fun fetchLiveThreadAndAttemptReceiptNeverFallBackToCache() = runTest {
        seedCache(AssistantRepository.threadKey(42L), THREAD_42_DETAIL_JSON)

        val offlineRepo = throwingRepository(IOException("socket down"))
        assertThrows<IOException> { offlineRepo.fetchLiveThread(42L) }
        assertThrows<IOException> { offlineRepo.fetchAttemptReceipt("att-42") }
        assertEquals(0, dao.findCalls, "network-only endpoints must not consult payload_cache offline")

        val serverErrorRepo = failingRepository(
            status = HttpStatusCode.ServiceUnavailable,
            body = """{"detail":"Service temporarily unavailable"}""",
        )
        val thread503 = assertThrows<AssistantHttpException> { serverErrorRepo.fetchLiveThread(42L) }
        assertEquals(503, thread503.status)
        assertTrue(thread503.isServerError)

        val receipt503 = assertThrows<AssistantHttpException> { serverErrorRepo.fetchAttemptReceipt("att-42") }
        assertEquals(503, receipt503.status)
        assertTrue(receipt503.isServerError)

        assertEquals(0, dao.findCalls, "network-only endpoints must not consult payload_cache on 503")
    }

    // ---- 2. openThreadRead(id) ---------------------------------------------

    @Test
    @DisplayName("openThreadRead returns Live on 200 without writing payload_cache")
    fun openThreadReadReturnsLiveWithoutCaching() = runTest {
        val repo = okRepository(THREAD_42_DETAIL_JSON)

        val result = repo.openThreadRead(42L)

        assertTrue(result is OpenThreadReadResult.Live)
        val live = result as OpenThreadReadResult.Live
        assertEquals(42L, live.detail.id)
        assertEquals(THREAD_42_DETAIL_JSON, live.raw)
        assertNull(cached(AssistantRepository.threadKey(42L)), "terminal caching belongs to cacheAcceptedTerminalThread")
        assertEquals(0, dao.upsertCalls)
    }

    @Test
    @DisplayName("openThreadRead falls back to Cached on IOException and 503 when thread_42 is cached")
    fun openThreadReadFallsBackOnTransportAnd503() = runTest {
        seedCache(AssistantRepository.threadKey(42L), THREAD_42_DETAIL_JSON)

        val offlineResult = throwingRepository(IOException("timeout")).openThreadRead(42L)
        assertTrue(offlineResult is OpenThreadReadResult.Cached)
        assertEquals(42L, (offlineResult as OpenThreadReadResult.Cached).detail.id)

        val error503Result = failingRepository(
            status = HttpStatusCode.ServiceUnavailable,
            body = """{"detail":"Upstream unavailable"}""",
        ).openThreadRead(42L)
        assertTrue(error503Result is OpenThreadReadResult.Cached)
        assertEquals(42L, (error503Result as OpenThreadReadResult.Cached).detail.id)

        // Missing cache row rethrows original failure.
        assertThrows<IOException> {
            throwingRepository(IOException("timeout")).openThreadRead(999L)
        }
    }

    @Test
    @DisplayName("openThreadRead rethrows authoritative 404 thread_not_found even when thread_42 exists in payload_cache")
    fun openThreadReadNeverMasks404ThreadNotFoundWithCache() = runTest {
        seedCache(AssistantRepository.threadKey(42L), THREAD_42_DETAIL_JSON)

        val repo = failingRepository(
            status = HttpStatusCode.NotFound,
            body = """{"detail":"Thread not found.","error_code":"thread_not_found"}""",
        )

        val ex = assertThrows<AssistantHttpException> { repo.openThreadRead(42L) }
        assertEquals(404, ex.status)
        assertEquals(AssistantHttpException.ERROR_THREAD_NOT_FOUND, ex.errorCode)
        assertEquals("Thread not found.", ex.detail)
        assertTrue(ex.isAuthoritativeThreadNotFound)
        assertFalse(ex.isServerError)
        assertEquals(0, dao.findCalls, "4xx must throw before consulting payload_cache")
    }

    // ---- 3. history(keepIds) & numeric thread_<digits> cache pruning -------

    @Test
    @DisplayName("history caches thread_list under ServerSessionGate and prunes stale thread_99 while sparing metadata, kept thread_77, and fetched thread_42")
    fun historyPrunesOnlyStaleNumericThreadsAndSparesMetadataAndKeptIds() = runTest {
        seedCache(AssistantRepository.KEY_CONFIG, CONFIG_JSON)
        seedCache(AssistantRepository.KEY_STARTERS, STARTERS_JSON)
        seedCache(AssistantRepository.KEY_UI_PREFS, """{"provider":"claude","model":"sonnet"}""")
        seedCache(AssistantRepository.KEY_THREAD_LIST, "[]")
        seedCache(AssistantRepository.threadKey(42L), THREAD_42_DETAIL_JSON)
        seedCache(AssistantRepository.threadKey(77L), THREAD_77_DETAIL_JSON)
        seedCache(AssistantRepository.threadKey(99L), THREAD_99_DETAIL_JSON)

        val gate = ServerSessionGate()
        val repo = buildRepository(gate = gate) { respondJson(HISTORY_42_ONLY_JSON) }

        val summaries = repo.history(keepIds = setOf(77L))

        assertEquals(listOf(42L), summaries.map { it.id })
        assertEquals(0, gate.leaseCount, "write leases must be released after history commit and pruning")

        // Stale numeric thread_99 is pruned.
        assertNull(cached(AssistantRepository.threadKey(99L)))
        assertEquals(listOf("thread_99"), dao.deletedKeys)

        // All non-numeric keys, kept thread_77, and fetched thread_42 survive untouched.
        val cachedList = requireNotNull(cached(AssistantRepository.KEY_THREAD_LIST))
        assertEquals(HISTORY_42_ONLY_JSON, cachedList.payloadJson)
        assertEquals(nowMs, cachedList.fetchedAt)
        assertNotNull(cached(AssistantRepository.KEY_CONFIG))
        assertNotNull(cached(AssistantRepository.KEY_STARTERS))
        assertNotNull(cached(AssistantRepository.KEY_UI_PREFS))
        assertNotNull(cached(AssistantRepository.threadKey(77L)))
        assertNotNull(cached(AssistantRepository.threadKey(42L)))

        // Direct key classifier checks.
        assertTrue(AssistantRepository.isNumericThreadCacheKey("thread_42"))
        assertTrue(AssistantRepository.isNumericThreadCacheKey("thread_0"))
        assertFalse(AssistantRepository.isNumericThreadCacheKey("thread_"))
        assertFalse(AssistantRepository.isNumericThreadCacheKey("thread_list"))
        assertFalse(AssistantRepository.isNumericThreadCacheKey("thread_42a"))
        assertFalse(AssistantRepository.isNumericThreadCacheKey("config"))
        assertFalse(AssistantRepository.isNumericThreadCacheKey("starters"))
        assertFalse(AssistantRepository.isNumericThreadCacheKey("ui_prefs"))
    }

    @Test
    @DisplayName("history falls back to cached thread_list on IOException and 503 without pruning, and propagates 4xx")
    fun historyFallbackAndErrorMatrix() = runTest {
        seedCache(AssistantRepository.KEY_THREAD_LIST, HISTORY_42_AND_99_JSON)
        seedCache(AssistantRepository.threadKey(99L), THREAD_99_DETAIL_JSON)

        val offlineList = throwingRepository(IOException("offline")).history(deletedIds = setOf(99L))
        assertEquals(listOf(42L), offlineList.map { it.id })
        assertTrue(dao.deletedKeys.isEmpty(), "cached fallback must never prune thread_* rows")

        val server503List = failingRepository(
            status = HttpStatusCode.ServiceUnavailable,
            body = """{"detail":"Temporary outage"}""",
        ).history()
        assertEquals(listOf(42L, 99L), server503List.map { it.id })
        assertTrue(dao.deletedKeys.isEmpty())

        val client400 = assertThrows<AssistantHttpException> {
            failingRepository(
                status = HttpStatusCode.BadRequest,
                body = """{"detail":"Bad request","error_code":"validation_error"}""",
            ).history()
        }
        assertEquals(400, client400.status)
        assertEquals("validation_error", client400.errorCode)
    }

    @Test
    @DisplayName("closed ServerSessionGate prevents late history write and prune from mutating payload_cache")
    fun closedGateBlocksHistoryCacheMutations() = runTest {
        val gate = ServerSessionGate()
        val repo = buildRepository(gate = gate) {
            // Simulate server switch closing the gate while GET /threads was in flight.
            gate.close()
            dao.rows.clear()
            respondJson(HISTORY_42_ONLY_JSON)
        }

        val summaries = repo.history()

        assertEquals(listOf(42L), summaries.map { it.id })
        assertTrue(dao.rows.isEmpty(), "post-close write lease refusal must keep wiped cache empty")
    }

    // ---- 4. purgeDeletedThreadFromCache raw JsonArray filtering ------------

    @Test
    @DisplayName("purgeDeletedThreadFromCache deletes thread_99 and filters raw JsonArray while preserving explicit defaults and unknown fields verbatim")
    fun purgeDeletedThreadPreservesDefaultsAndUnknownFieldsInRawJsonArray() = runTest {
        val rawThreadListWithDefaultsAndUnknown = """
            [
              {
                "id": 42,
                "title": "Plan review 2030-01-15",
                "provider": "agy",
                "model": "gemini-4-carbon-high",
                "status": "completed",
                "resumable": true,
                "proposal_open": false,
                "coach_mutated": false,
                "created_at": "2030-01-15T10:00:00Z",
                "updated_at": "2030-01-15T10:01:00Z",
                "server_extra_badge": "beta"
              },
              {
                "id": 99,
                "title": "Obsolete session 2030-01-10",
                "provider": "claude",
                "status": "completed",
                "resumable": true,
                "proposal_open": false,
                "coach_mutated": false,
                "created_at": "2030-01-10T09:00:00Z",
                "updated_at": "2030-01-10T09:02:00Z"
              }
            ]
        """.trimIndent()

        seedCache(AssistantRepository.KEY_THREAD_LIST, rawThreadListWithDefaultsAndUnknown)
        seedCache(AssistantRepository.threadKey(42L), THREAD_42_DETAIL_JSON)
        seedCache(AssistantRepository.threadKey(99L), THREAD_99_DETAIL_JSON)

        val repo = okRepository("[]")
        repo.purgeDeletedThreadFromCache(threadId = 99L, deletedIds = setOf(99L))

        assertNull(cached(AssistantRepository.threadKey(99L)), "thread_99 detail row must be deleted")
        assertNotNull(cached(AssistantRepository.threadKey(42L)), "surviving thread_42 detail row must remain")

        val rewrittenJson = requireNotNull(cached(AssistantRepository.KEY_THREAD_LIST)).payloadJson
        assertFalse(rewrittenJson.contains("\"id\":99"))
        assertFalse(rewrittenJson.contains("Obsolete session"))
        assertTrue(rewrittenJson.contains("\"proposal_open\":false"))
        assertTrue(rewrittenJson.contains("\"resumable\":true"))
        assertTrue(rewrittenJson.contains("\"server_extra_badge\":\"beta\""))

        val parsedArray = WellnessJson.parseToJsonElement(rewrittenJson) as JsonArray
        assertEquals(1, parsedArray.size)
        val survivingObj = parsedArray.single() as JsonObject
        assertEquals(42L, (survivingObj.getValue("id") as JsonPrimitive).long)
        assertEquals(false, (survivingObj.getValue("proposal_open") as JsonPrimitive).boolean)
        assertEquals(true, (survivingObj.getValue("resumable") as JsonPrimitive).boolean)
        assertEquals("beta", (survivingObj.getValue("server_extra_badge") as JsonPrimitive).content)
    }

    // ---- 5. cacheAcceptedTerminalThread & historyMutex serialization -------

    @Test
    @DisplayName("concurrent history, cacheAcceptedTerminalThread, and purgeDeletedThreadFromCache serialize through historyMutex without corruption")
    fun concurrentHistoryCacheAndPurgeSerializeCleanlyThroughHistoryMutex() = runTest {
        seedCache(AssistantRepository.threadKey(88L), THREAD_99_DETAIL_JSON)
        seedCache(AssistantRepository.threadKey(99L), THREAD_99_DETAIL_JSON)

        val historyEnteredMutex = CompletableDeferred<Unit>()
        val releaseHistoryUpsert = CompletableDeferred<Unit>()
        var pausedOnce = false
        dao.beforeMutation = { key ->
            if (!pausedOnce && key == AssistantRepository.KEY_THREAD_LIST) {
                pausedOnce = true
                historyEnteredMutex.complete(Unit)
                releaseHistoryUpsert.await()
            }
        }

        val repo = okRepository(HISTORY_42_AND_99_JSON)
        val deletedIds = mutableSetOf<Long>()

        // 1. Start history refresh (fetches [42, 99], keeps 77, pauses inside historyMutex on thread_list write).
        val historyJob = async {
            repo.history(deletedIds = emptySet(), keepIds = setOf(77L))
        }
        historyEnteredMutex.await()
        assertTrue(repo.historyMutex.isLocked)

        // 2. While history holds historyMutex, thread 99 is tombstoned and three cache operations queue up:
        //    - terminal write for kept thread 77 (eligible)
        //    - late terminal write for tombstoned thread 99 (ineligible once lock is acquired!)
        //    - purgeDeletedThreadFromCache(99)
        deletedIds += 99L
        val cacheKept77Job = launch {
            repo.cacheAcceptedTerminalThread(
                threadId = 77L,
                rawJson = THREAD_77_DETAIL_JSON,
                stillEligible = { 77L !in deletedIds },
            )
        }
        val cacheDeleted99Job = launch {
            repo.cacheAcceptedTerminalThread(
                threadId = 99L,
                rawJson = THREAD_99_DETAIL_JSON,
                stillEligible = { 99L !in deletedIds },
            )
        }
        val purge99Job = launch {
            repo.purgeDeletedThreadFromCache(threadId = 99L, deletedIds = deletedIds)
        }
        runCurrent()

        assertFalse(cacheKept77Job.isCompleted, "must wait on historyMutex")
        assertFalse(cacheDeleted99Job.isCompleted, "must wait on historyMutex")
        assertFalse(purge99Job.isCompleted, "must wait on historyMutex")

        // 3. Release history's paused upsert so all queued operations run strictly one at a time.
        releaseHistoryUpsert.complete(Unit)
        historyJob.await()
        joinAll(cacheKept77Job, cacheDeleted99Job, purge99Job)

        assertEquals(1, dao.maxConcurrentMutations, "historyMutex must serialize all cache writes and deletes")
        assertNull(cached(AssistantRepository.threadKey(88L)), "stale thread_88 must be pruned by history")
        assertNull(cached(AssistantRepository.threadKey(99L)), "tombstoned thread_99 must be purged and not resurrected")
        assertEquals(
            THREAD_77_DETAIL_JSON,
            cached(AssistantRepository.threadKey(77L))?.payloadJson,
            "kept and newly cached thread_77 must survive",
        )

        val finalListJson = requireNotNull(cached(AssistantRepository.KEY_THREAD_LIST)).payloadJson
        val finalIds = (WellnessJson.parseToJsonElement(finalListJson) as JsonArray)
            .map { ((it as JsonObject).getValue("id") as JsonPrimitive).long }
        assertEquals(listOf(42L), finalIds)
    }

    @Test
    @DisplayName("delayed GET /threads released after purgeDeletedThreadFromCache(99) evaluates current tombstones & keepIds at commit time")
    fun delayedHistoryResponseAfterPurgeEvaluatesLiveTombstonesAndKeepIdsAtCommit() = runTest {
        val getEntered = CompletableDeferred<Unit>()
        val releaseGet = CompletableDeferred<Unit>()
        val repo = buildRepository { request ->
            when (request.url.encodedPath) {
                "/wellness/api/assistant/threads" -> {
                    getEntered.complete(Unit)
                    releaseGet.await()
                    respondJson(HISTORY_42_AND_99_JSON)
                }
                else -> error("unexpected path: ${request.url.encodedPath}")
            }
        }

        // Seed thread_list (with 42 and 99), thread_99, and thread_77 before GET /threads starts:
        seedCache(AssistantRepository.KEY_THREAD_LIST, HISTORY_42_AND_99_JSON)
        seedCache(AssistantRepository.threadKey(99L), THREAD_99_DETAIL_JSON)
        seedCache(AssistantRepository.threadKey(77L), THREAD_77_DETAIL_JSON)

        val liveDeleted = mutableSetOf<Long>()
        val liveKeep = mutableSetOf<Long>()

        val historyDeferred = async {
            repo.history(
                currentDeletedIds = { liveDeleted.toSet() },
                currentKeepIds = { liveKeep.toSet() },
            )
        }
        getEntered.await()

        // While GET /threads is in flight on the wire, DELETE 99 completes & purges cache, and user selects 77!
        liveDeleted += 99L
        liveKeep += 77L
        repo.purgeDeletedThreadFromCache(
            threadId = 99L,
            currentDeletedIds = { liveDeleted.toSet() },
        )
        assertNull(cached(AssistantRepository.threadKey(99L)))

        // Now release the stale GET /threads response (which still includes 99 and lacks 77):
        releaseGet.complete(Unit)
        val returned = historyDeferred.await()

        assertEquals(listOf(42L), returned.map { it.id }, "tombstoned 99 must be filtered at commit")
        val cachedListRaw = requireNotNull(cached(AssistantRepository.KEY_THREAD_LIST)).payloadJson
        val cachedIds = (WellnessJson.parseToJsonElement(cachedListRaw) as JsonArray)
            .map { ((it as JsonObject).getValue("id") as JsonPrimitive).long }
        assertEquals(listOf(42L), cachedIds, "delayed GET must NEVER restore purged 99 into cached thread_list")
        assertEquals(
            THREAD_77_DETAIL_JSON,
            cached(AssistantRepository.threadKey(77L))?.payloadJson,
            "newly selected thread_77 must NOT be pruned by stale pre-request keepIds",
        )
    }

    @Test
    @DisplayName("history rechecks keepIds after list upsert suspension and rejects older overlapping responses arriving out of order")
    fun historyRechecksKeepIdsDuringPruneAndRejectsOlderOverlappingResponse() = runTest {
        var requestNum = 0
        val req1Gate = CompletableDeferred<Unit>()
        val req2Gate = CompletableDeferred<Unit>()
        val repo = buildRepository { request ->
            when (request.url.encodedPath) {
                "/wellness/api/assistant/threads" -> {
                    requestNum += 1
                    if (requestNum == 1) {
                        req1Gate.await()
                        respondJson(HISTORY_42_AND_99_JSON)
                    } else {
                        req2Gate.await()
                        respondJson(HISTORY_42_ONLY_JSON)
                    }
                }
                else -> error("unexpected path: ${request.url.encodedPath}")
            }
        }

        seedCache(AssistantRepository.threadKey(42L), THREAD_42_DETAIL_JSON)
        seedCache(AssistantRepository.threadKey(77L), THREAD_77_DETAIL_JSON)
        seedCache(AssistantRepository.threadKey(99L), THREAD_99_DETAIL_JSON)

        val liveKeep = mutableSetOf<Long>()
        val upsertEntered = CompletableDeferred<Unit>()
        val releaseUpsert = CompletableDeferred<Unit>()
        dao.beforeMutation = { key ->
            if (key == AssistantRepository.KEY_THREAD_LIST && !upsertEntered.isCompleted) {
                upsertEntered.complete(Unit)
                releaseUpsert.await()
            }
        }

        // Launch older req1 (42, 99) and newer req2 (42 only); let req2 arrive FIRST!
        val call1 = async {
            repo.history(
                currentDeletedIds = { emptySet() },
                currentKeepIds = { liveKeep.toSet() },
            )
        }
        runCurrent()
        val call2 = async {
            repo.history(
                currentDeletedIds = { emptySet() },
                currentKeepIds = { liveKeep.toSet() },
            )
        }
        runCurrent()

        req2Gate.complete(Unit)
        upsertEntered.await()

        // While req2's writeCache(KEY_THREAD_LIST) is suspended, user selects offline-cached thread 77!
        liveKeep += 77L
        releaseUpsert.complete(Unit)
        val res2 = call2.await()
        assertEquals(listOf(42L), res2.map { it.id })
        assertEquals(
            THREAD_77_DETAIL_JSON,
            cached(AssistantRepository.threadKey(77L))?.payloadJson,
            "thread_77 selected during thread_list upsert must be spared by live keepIds recheck",
        )
        assertNull(cached(AssistantRepository.threadKey(99L)), "thread_99 pruned by newer req2")

        // Now release older req1 (which carried [42, 99]): must NOT overwrite thread_list with 99!
        dao.beforeMutation = null
        req1Gate.complete(Unit)
        val res1 = call1.await()
        assertEquals(listOf(42L), res1.map { it.id }, "superseded response must yield newer committed list")

        val cachedListRaw = requireNotNull(cached(AssistantRepository.KEY_THREAD_LIST)).payloadJson
        val cachedIds = (WellnessJson.parseToJsonElement(cachedListRaw) as JsonArray)
            .map { ((it as JsonObject).getValue("id") as JsonPrimitive).long }
        assertEquals(listOf(42L), cachedIds, "older out-of-order history response must not overwrite newer thread_list")

        // 2. Selection changing DURING a suspended DAO delete restores the selected row before historyMutex releases,
        //    and a failed Room upsert followed by a 503 serves the fresher committed in-memory list!
        seedCache(AssistantRepository.KEY_THREAD_LIST, HISTORY_42_ONLY_JSON)
        seedCache(AssistantRepository.threadKey(99L), THREAD_99_DETAIL_JSON)
        liveKeep.clear()

        val deleteEntered = CompletableDeferred<Unit>()
        val releaseDelete = CompletableDeferred<Unit>()
        var failListUpsert = false
        var return503 = false
        val repo2 = buildRepository { request ->
            when (request.url.encodedPath) {
                "/wellness/api/assistant/threads" -> {
                    if (return503) {
                        respondJson("""{"detail":"Unavailable"}""", status = HttpStatusCode.ServiceUnavailable)
                    } else {
                        respondJson(HISTORY_42_AND_99_JSON)
                    }
                }
                "/wellness/api/assistant/threads/99" ->
                    respondJson("""{"detail":"Unavailable"}""", status = HttpStatusCode.ServiceUnavailable)
                else -> error("unexpected path: ${request.url.encodedPath}")
            }
        }

        // First test suspended delete restoration on a [42]-only fetch while 99 is cached:
        val pruneOnlyRepo = buildRepository { request ->
            when (request.url.encodedPath) {
                "/wellness/api/assistant/threads" -> respondJson(HISTORY_42_ONLY_JSON)
                "/wellness/api/assistant/threads/99" ->
                    respondJson("""{"detail":"Unavailable"}""", status = HttpStatusCode.ServiceUnavailable)
                else -> error("unexpected path: ${request.url.encodedPath}")
            }
        }
        dao.beforeMutation = { key ->
            if (key == AssistantRepository.threadKey(99L) && !deleteEntered.isCompleted) {
                deleteEntered.complete(Unit)
                releaseDelete.await()
            }
        }
        val pruneJob = async {
            pruneOnlyRepo.history(
                currentDeletedIds = { emptySet() },
                currentKeepIds = { liveKeep.toSet() },
            )
        }
        deleteEntered.await()
        // User selects thread 99 while cacheDao.delete("thread_99") is already suspended in Room!
        liveKeep += 99L
        val open99Job = async { pruneOnlyRepo.openThreadRead(99L) }
        runCurrent()
        assertFalse(open99Job.isCompleted, "offline openThreadRead must wait for historyMutex")

        dao.beforeMutation = null
        releaseDelete.complete(Unit)
        pruneJob.await()
        val opened99 = open99Job.await()
        assertTrue(opened99 is OpenThreadReadResult.Cached)
        assertEquals(THREAD_99_DETAIL_JSON, cached(AssistantRepository.threadKey(99L))?.payloadJson)

        // Second: live [42, 99] response whose Room upsert fails still serves [42, 99] on a subsequent 503!
        dao.beforeMutation = { key ->
            if (failListUpsert && key == AssistantRepository.KEY_THREAD_LIST) {
                error("disk full")
            }
        }
        failListUpsert = true
        val committedLive = repo2.history(
            currentDeletedIds = { emptySet() },
            currentKeepIds = { emptySet() },
        )
        assertEquals(listOf(42L, 99L), committedLive.map { it.id })

        return503 = true
        val fallback503 = repo2.history(
            currentDeletedIds = { emptySet() },
            currentKeepIds = { emptySet() },
        )
        assertEquals(
            listOf(42L, 99L),
            fallback503.map { it.id },
            "503 fallback must prefer fresher committed in-memory list over stale Room row",
        )
        dao.beforeMutation = null
    }

    // ---- 6. config(), starters(), readUiPrefs(), and writeUiPrefs() --------

    @Test
    @DisplayName("config() and starters() cache on 200, fall back on IOException and 503, and propagate 404")
    fun configAndStartersCacheAndFallbackBehavior() = runTest {
        val liveRepo = buildRepository { request ->
            when (request.url.encodedPath) {
                "/wellness/api/assistant/config" -> respondJson(CONFIG_JSON)
                "/wellness/api/assistant/starters" -> respondJson(STARTERS_JSON)
                else -> error("unexpected path: ${request.url.encodedPath}")
            }
        }

        val config = liveRepo.config()
        assertEquals("agy", config.defaultProvider)
        assertEquals(360, config.turnTimeoutSec)
        assertEquals(2, config.providers.size)
        assertEquals(CONFIG_JSON, cached(AssistantRepository.KEY_CONFIG)?.payloadJson)

        val starters = liveRepo.starters()
        assertEquals(listOf("move_workout", "workout_feedback"), starters.map { it.id })
        assertEquals(STARTERS_JSON, cached(AssistantRepository.KEY_STARTERS)?.payloadJson)

        // Offline fallback serves cached config and starters.
        val offlineRepo = throwingRepository(IOException("network unreachable"))
        assertEquals(config, offlineRepo.config())
        assertEquals(starters, offlineRepo.starters())

        // 503 server error also falls back to cached config and starters.
        val server503Repo = failingRepository(HttpStatusCode.ServiceUnavailable)
        assertEquals(config, server503Repo.config())
        assertEquals(starters, server503Repo.starters())

        // Authoritative 404 (e.g. module unmounted/disabled on server) propagates despite cache.
        val unmounted404Repo = failingRepository(
            status = HttpStatusCode.NotFound,
            body = """{"detail":"Not Found"}""",
        )
        assertEquals(404, assertThrows<AssistantHttpException> { unmounted404Repo.config() }.status)
        assertEquals(404, assertThrows<AssistantHttpException> { unmounted404Repo.starters() }.status)
    }

    @Test
    @DisplayName("readUiPrefs and writeUiPrefs round-trip cleanly, omit nulls, and swallow corrupt or unreadable cache rows")
    fun uiPrefsRoundTripAndFaultTolerance() = runTest {
        val repo = okRepository("{}")

        assertNull(repo.readUiPrefs(), "absent ui_prefs returns null")

        val selected = AssistantUiPrefsDto(provider = "claude", model = "sonnet")
        repo.writeUiPrefs(selected)
        assertEquals(selected, repo.readUiPrefs())

        val providerOnly = AssistantUiPrefsDto(provider = "codex", model = null)
        repo.writeUiPrefs(providerOnly)
        val rawPrefsJson = requireNotNull(cached(AssistantRepository.KEY_UI_PREFS)).payloadJson
        assertFalse(rawPrefsJson.contains("model"), "explicitNulls=false must omit null model")
        assertEquals(providerOnly, repo.readUiPrefs())

        // Corrupt JSON returns null without crashing.
        seedCache(AssistantRepository.KEY_UI_PREFS, "{corrupt-json")
        assertNull(repo.readUiPrefs())

        // DAO read failure returns null without crashing.
        dao.readFailure = IllegalStateException("disk error")
        assertNull(repo.readUiPrefs())
    }

    @Test
    @DisplayName("request encoders omit nulls and mutation wrappers delegate to AssistantApi paths")
    fun requestEncodersAndMutationDelegation() = runTest {
        val recorded = mutableListOf<Pair<HttpMethod, String>>()
        val bodies = mutableListOf<String>()
        val repo = buildRepository { request ->
            recorded += request.method to request.url.encodedPath
            bodies += request.body.toByteArray().decodeToString()
            when {
                request.method == HttpMethod.Delete -> respondJson("""{"deleted":true}""")
                request.url.encodedPath.endsWith("/stop") ->
                    respondJson("""{"status":"cancelled","attempt_id":"att-1","coach_mutated":false}""")
                request.url.encodedPath.endsWith("/dismiss-proposal") ->
                    respondJson("""{"proposal_open":false}""")
                else -> respondJson(
                    body = """{"thread_id":42,"message_id":12,"attempt_id":"att-1","attempt_num":1,""" +
                        """"started_at":"2030-01-15T18:30:00Z","status":"pending"}""",
                    status = HttpStatusCode.Created,
                )
            }
        }

        val createBody = repo.encodeCreateThread(
            CreateThreadRequestDto(clientRequestId = "req-1", provider = "agy", message = "Check 2030-01-16"),
        )
        assertFalse(createBody.contains("sync_note"), "omitted optional fields must not serialize as null")
        assertEquals(42L, repo.createThreadRaw(createBody).threadId)

        val msgBody = repo.encodePostMessage(
            PostMessageRequestDto(clientRequestId = "req-2", action = "message", message = "Reply"),
        )
        assertEquals(42L, repo.sendMessageRaw(42L, msgBody).threadId)

        val retryBody = repo.encodeRetryTurn(
            RetryTurnRequestDto(clientRequestId = "req-3", expectedAttemptId = "att-0"),
        )
        assertEquals("att-1", repo.retryTurnRaw(42L, retryBody).attemptId)

        val forkBody = repo.encodeForkThread(
            ForkThreadRequestDto(provider = "claude", action = "recover", expectedAttemptId = "att-0"),
        )
        assertEquals(42L, repo.forkThreadRaw(42L, forkBody).threadId)

        assertEquals("cancelled", repo.stopTurn(42L, "att-1").status)
        assertFalse(repo.dismissProposal(42L, 12L).proposalOpen)
        assertTrue(repo.deleteThread(42L).deleted)

        assertEquals(
            listOf(
                HttpMethod.Post to "/wellness/api/assistant/threads",
                HttpMethod.Post to "/wellness/api/assistant/threads/42/messages",
                HttpMethod.Post to "/wellness/api/assistant/threads/42/retry",
                HttpMethod.Post to "/wellness/api/assistant/threads/42/fork",
                HttpMethod.Post to "/wellness/api/assistant/threads/42/stop",
                HttpMethod.Post to "/wellness/api/assistant/threads/42/dismiss-proposal",
                HttpMethod.Delete to "/wellness/api/assistant/threads/42",
            ),
            recorded,
        )
    }

    @Test
    @DisplayName("consumed-proposal fence strips consumed proposal_message_id from pre-admission history and cached thread detail while preserving newer proposals and unknown fields")
    fun consumedProposalFenceSanitizesHistoryAndCachedThreadDetailPreservingNewerProposals() = runTest {
        val rawHistoryWithProposals = """
            [
              {
                "id": 42,
                "title": "Consumed proposal thread",
                "provider": "agy",
                "status": "completed",
                "resumable": true,
                "proposal_open": true,
                "proposal_message_id": 12,
                "coach_mutated": false,
                "created_at": "2030-01-15T18:30:00Z",
                "updated_at": "2030-01-15T18:31:00Z",
                "extra_flag": "keep-me"
              },
              {
                "id": 99,
                "title": "Newer proposal thread",
                "provider": "claude",
                "status": "completed",
                "resumable": true,
                "proposal_open": true,
                "proposal_message_id": 18,
                "coach_mutated": false,
                "created_at": "2030-01-16T09:00:00Z",
                "updated_at": "2030-01-16T09:02:00Z"
              }
            ]
        """.trimIndent()
        val rawDetailWithProposal12 = """
            {
              "id": 42,
              "title": "Consumed proposal thread",
              "provider": "agy",
              "status": "completed",
              "resumable": true,
              "proposal_open": true,
              "proposal_message_id": 12,
              "coach_mutated": false,
              "created_at": "2030-01-15T18:30:00Z",
              "updated_at": "2030-01-15T18:31:00Z",
              "extra_detail_key": 7,
              "messages": []
            }
        """.trimIndent()

        seedCache(AssistantRepository.threadKey(42L), rawDetailWithProposal12)

        val repo = okRepository(rawHistoryWithProposals)
        val rows = repo.history(
            currentDeletedIds = { emptySet() },
            currentKeepIds = { setOf(42L, 99L) },
            currentConsumedProposals = { mapOf(42L to setOf(12L), 99L to setOf(12L)) },
        )

        val row42 = rows.first { it.id == 42L }
        assertFalse(row42.proposalOpen)
        assertNull(row42.proposalMessageId)

        val row99 = rows.first { it.id == 99L }
        assertTrue(row99.proposalOpen, "Newer proposal ID 18L must NOT be cleared by consumed fence for 12L")
        assertEquals(18L, row99.proposalMessageId)

        val cachedListJson = requireNotNull(cached(AssistantRepository.KEY_THREAD_LIST)).payloadJson
        val cachedListArr = WellnessJson.parseToJsonElement(cachedListJson) as JsonArray
        val obj42 = cachedListArr.first() as JsonObject
        assertEquals(false, (obj42.getValue("proposal_open") as JsonPrimitive).boolean)
        assertFalse(obj42.containsKey("proposal_message_id"))
        assertEquals("keep-me", (obj42.getValue("extra_flag") as JsonPrimitive).content)

        // markProposalConsumedInCache also strips proposal 12 from cached `thread_42` detail while preserving unknown keys:
        repo.markProposalConsumedInCache(threadId = 42L, consumedProposalId = 12L)
        val cachedDetail42 = requireNotNull(cached(AssistantRepository.threadKey(42L))).payloadJson
        val detailObj42 = WellnessJson.parseToJsonElement(cachedDetail42) as JsonObject
        assertEquals(false, (detailObj42.getValue("proposal_open") as JsonPrimitive).boolean)
        assertFalse(detailObj42.containsKey("proposal_message_id"))
        assertEquals(7L, (detailObj42.getValue("extra_detail_key") as JsonPrimitive).long)

        // M4-R3-05: cacheAcceptedTerminalThread performs ONE single sanitized upsert when consumedProposalsForThread
        // matches `proposal_message_id` (so even an immediate cancellation/exit after the write never leaves the
        // consumed proposal in Room!), while preserving newer proposal IDs and unknown fields:
        val upsertsBeforeAtomic = dao.upsertCalls
        repo.cacheAcceptedTerminalThread(
            threadId = 42L,
            rawJson = rawDetailWithProposal12,
            stillEligible = { true },
            currentConsumedProposalsForThread = { setOf(12L) },
        )
        assertEquals(upsertsBeforeAtomic + 1, dao.upsertCalls, "Terminal detail cache write must be a single atomic upsert")
        val atomicObj42 = WellnessJson.parseToJsonElement(
            requireNotNull(cached(AssistantRepository.threadKey(42L))).payloadJson,
        ) as JsonObject
        assertEquals(false, (atomicObj42.getValue("proposal_open") as JsonPrimitive).boolean)
        assertFalse(atomicObj42.containsKey("proposal_message_id"))
        assertEquals(7L, (atomicObj42.getValue("extra_detail_key") as JsonPrimitive).long)

        // Newer proposal ID 19 on thread 42 is preserved verbatim:
        val rawDetailWithProposal19 = rawDetailWithProposal12.replace("\"proposal_message_id\": 12", "\"proposal_message_id\": 19")
        repo.cacheAcceptedTerminalThread(
            threadId = 42L,
            rawJson = rawDetailWithProposal19,
            stillEligible = { true },
            currentConsumedProposalsForThread = { setOf(12L) },
        )
        val newerObj42 = WellnessJson.parseToJsonElement(
            requireNotNull(cached(AssistantRepository.threadKey(42L))).payloadJson,
        ) as JsonObject
        assertEquals(true, (newerObj42.getValue("proposal_open") as JsonPrimitive).boolean)
        assertEquals(19L, (newerObj42.getValue("proposal_message_id") as JsonPrimitive).long)

        // M4-R3-03: historyWithProvenance reports `isLive = true` on 200 and `isLive = false` on offline fallback:
        val liveProv = repo.historyWithProvenance({ emptySet() }, { emptySet() }, { emptyMap() })
        assertTrue(liveProv.isLive)
        val offlineProv = throwingRepository(IOException("offline")).historyWithProvenance({ emptySet() }, { emptySet() }, { emptyMap() })
        assertFalse(offlineProv.isLive)
    }

    // ---- Test helpers & FakeCacheDao ---------------------------------------

    private fun okRepository(body: String): AssistantRepository =
        buildRepository { respondJson(body) }

    private fun failingRepository(
        status: HttpStatusCode,
        body: String = "{}",
    ): AssistantRepository = buildRepository { respondJson(body, status) }

    private fun throwingRepository(error: Throwable): AssistantRepository =
        buildRepository { throw error }

    private fun buildRepository(
        gate: ServerSessionGate = ServerSessionGate(),
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): AssistantRepository {
        val config = ServerConfig(BASE_URL)
        val engine = MockEngine { request -> handler(request) }
        val api = AssistantApi(
            client = buildHttpClient(engine, config, WellnessJson, debugLog),
            config = config,
            session = gate,
            json = WellnessJson,
            debugLog = debugLog,
        )
        return AssistantRepository(
            api = api,
            cacheDao = dao,
            debugLog = debugLog,
            session = gate,
            json = WellnessJson,
            clock = { nowMs },
        )
    }

    private fun seedCache(key: String, payload: String, fetchedAt: Long = 100L) {
        dao.rows[AssistantRepository.MODULE to key] =
            PayloadCacheEntity(AssistantRepository.MODULE, key, payload, fetchedAt)
    }

    private fun cached(key: String): PayloadCacheEntity? =
        dao.rows[AssistantRepository.MODULE to key]

    private class FakeCacheDao : PayloadCacheDao {
        val rows = linkedMapOf<Pair<String, String>, PayloadCacheEntity>()
        val deletedKeys = mutableListOf<String>()

        var findCalls: Int = 0
        var upsertCalls: Int = 0
        var readFailure: Throwable? = null
        var beforeMutation: (suspend (key: String) -> Unit)? = null

        private var inFlightMutations: Int = 0
        var maxConcurrentMutations: Int = 0
            private set

        override suspend fun upsert(entry: PayloadCacheEntity) {
            upsertCalls++
            inFlightMutations++
            maxConcurrentMutations = maxOf(maxConcurrentMutations, inFlightMutations)
            try {
                beforeMutation?.invoke(entry.key)
                rows[entry.module to entry.key] = entry
            } finally {
                inFlightMutations--
            }
        }

        override suspend fun find(module: String, key: String): PayloadCacheEntity? {
            findCalls++
            readFailure?.let { throw it }
            return rows[module to key]
        }

        override fun observe(module: String, key: String): Flow<PayloadCacheEntity?> =
            flow { emit(find(module, key)) }

        override suspend fun delete(module: String, key: String) {
            inFlightMutations++
            maxConcurrentMutations = maxOf(maxConcurrentMutations, inFlightMutations)
            try {
                beforeMutation?.invoke(key)
                deletedKeys += key
                rows.remove(module to key)
            } finally {
                inFlightMutations--
            }
        }

        override suspend fun listKeys(module: String): List<String> =
            rows.keys.filter { it.first == module }.map { it.second }

        override suspend fun clearModule(module: String) {
            rows.keys.removeIf { it.first == module }
        }
    }

    private companion object {
        const val BASE_URL = "http://fixture.invalid/wellness"

        const val CONFIG_JSON =
            """{"default_provider":"agy","turn_timeout_sec":360,"providers":[""" +
                """{"id":"agy","label":"Antigravity","available":true,""" +
                """"default_model":"gemini-4-carbon-high","models":["gemini-4-carbon-high"]},""" +
                """{"id":"claude","label":"Claude","available":true,""" +
                """"default_model":"sonnet","models":["sonnet","opus"]}]}"""

        const val STARTERS_JSON =
            """[{"id":"move_workout","label":"Move workout",""" +
                """"description":"Move an unworked scheduled workout to a free date",""" +
                """"icon":"calendar","requires_input":true},""" +
                """{"id":"workout_feedback","label":"Workout feedback",""" +
                """"description":"Review latest completed workout","requires_input":false}]"""

        const val ACTIVE_RUNNING_JSON =
            """{"active":{"thread_id":42,"message_id":12,"attempt_id":"att-42","attempt_num":1,""" +
                """"status":"running","action":"message","started_at":"2030-01-15T18:40:00Z"}}"""

        const val ATTEMPT_RECEIPT_JSON =
            """{"attempt_id":"att-42","thread_id":42,"message_id":12,""" +
                """"status":"completed","coach_mutated":true}"""

        const val HISTORY_42_ONLY_JSON =
            """[{"id":42,"title":"Move session 2030-01-16","provider":"agy","model":"gemini-4-carbon-high",""" +
                """"status":"completed","resumable":true,"proposal_open":false,"coach_mutated":false,""" +
                """"created_at":"2030-01-15T18:30:00Z","updated_at":"2030-01-15T18:31:00Z"}]"""

        const val HISTORY_42_AND_99_JSON =
            """[{"id":42,"title":"Move session 2030-01-16","provider":"agy","model":"gemini-4-carbon-high",""" +
                """"status":"completed","resumable":true,"proposal_open":false,"coach_mutated":false,""" +
                """"created_at":"2030-01-15T18:30:00Z","updated_at":"2030-01-15T18:31:00Z"},""" +
                """{"id":99,"title":"Old session 2030-01-10","provider":"claude","model":"sonnet",""" +
                """"status":"completed","resumable":true,"proposal_open":false,"coach_mutated":false,""" +
                """"created_at":"2030-01-10T09:00:00Z","updated_at":"2030-01-10T09:02:00Z"}]"""

        const val THREAD_42_DETAIL_JSON =
            """{"id":42,"title":"Move session 2030-01-16","provider":"agy","model":"gemini-4-carbon-high",""" +
                """"status":"completed","resumable":true,"proposal_open":false,"coach_mutated":false,""" +
                """"created_at":"2030-01-15T18:30:00Z","updated_at":"2030-01-15T18:31:00Z",""" +
                """"messages":[{"id":11,"ordinal":0,"role":"user","action":"message",""" +
                """"display_text":"Move 2030-01-16 session to 2030-01-18","attempt_id":"","attempt_num":1,""" +
                """"status":"completed","coach_mutated":false,"created_at":"2030-01-15T18:30:00Z",""" +
                """"started_at":"2030-01-15T18:30:00Z","completed_at":"2030-01-15T18:30:00Z"},""" +
                """{"id":12,"ordinal":1,"role":"assistant","action":"message","display_text":"",""" +
                """"response_markdown":"[ok] Proposed move from `2030-01-16` to `2030-01-18`.",""" +
                """"attempt_id":"att-42","attempt_num":1,"status":"completed","coach_mutated":false,""" +
                """"created_at":"2030-01-15T18:30:00Z","started_at":"2030-01-15T18:30:00Z",""" +
                """"completed_at":"2030-01-15T18:31:00Z"}]}"""

        const val THREAD_77_DETAIL_JSON =
            """{"id":77,"title":"Active session 2030-01-17","provider":"claude","model":"sonnet",""" +
                """"status":"completed","resumable":true,"proposal_open":false,"coach_mutated":false,""" +
                """"created_at":"2030-01-17T08:00:00Z","updated_at":"2030-01-17T08:02:00Z","messages":[]}"""

        const val THREAD_99_DETAIL_JSON =
            """{"id":99,"title":"Old session 2030-01-10","provider":"claude","model":"sonnet",""" +
                """"status":"completed","resumable":true,"proposal_open":false,"coach_mutated":false,""" +
                """"created_at":"2030-01-10T09:00:00Z","updated_at":"2030-01-10T09:02:00Z","messages":[]}"""
    }
}

private fun MockRequestHandleScope.respondJson(
    body: String,
    status: HttpStatusCode = HttpStatusCode.OK,
): HttpResponseData = respond(
    content = body,
    status = status,
    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
)
