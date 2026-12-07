package dev.jtiisto.wellness.core.data.assistant

import dev.jtiisto.wellness.core.data.WellnessJson
import dev.jtiisto.wellness.core.data.db.PayloadCacheDao
import dev.jtiisto.wellness.core.data.db.PayloadCacheEntity
import dev.jtiisto.wellness.core.data.network.isNetworkError
import dev.jtiisto.wellness.core.data.sync.DebugLog
import dev.jtiisto.wellness.core.data.sync.ServerSessionGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.util.concurrent.atomic.AtomicLong

/** Live network fetch of one thread detail, carrying verbatim wire JSON for terminal caching. */
data class FetchedAssistantThread(
    val detail: ThreadDetailDto,
    val raw: String,
)

/** Result of [AssistantRepository.openThreadRead] (`Live` network vs offline `Cached`). */
sealed interface OpenThreadReadResult {
    data class Live(val detail: ThreadDetailDto, val raw: String) : OpenThreadReadResult
    data class Cached(val detail: ThreadDetailDto) : OpenThreadReadResult
}

data class AssistantHistoryReadResult(
    val rows: List<ThreadSummaryDto>,
    val isLive: Boolean,
)

/** Sticky device-local provider/model selection stored in `payload_cache("assistant", "ui_prefs")`. */
@Serializable
data class AssistantUiPrefsDto(
    val provider: String? = null,
    val model: String? = null,
)

/**
 * Network + `payload_cache` repository for the Assistant module (`specs/assistant.md` §2).
 *
 * Invariants:
 * - [fetchLiveThread] and [fetchAttemptReceipt] are strictly **network-only** (never read cache).
 * - [openThreadRead] falls back to cached `thread_$id` **only** on transport errors or `5xx`
 *   (`4xx` such as `404 thread_not_found` always propagates).
 * - [historyMutex] serializes history list commits, numeric `thread_<digits>` cache pruning,
 *   accepted terminal thread writes, and thread deletion cache rewrites.
 * - Cached `thread_list` deletion filtering operates on the raw [JsonArray] of [JsonObject]s so
 *   explicit default values (`proposal_open: false`) and unknown future server fields round-trip
 *   verbatim without DTO re-encoding loss.
 */
class AssistantRepository(
    private val api: AssistantApi,
    private val cacheDao: PayloadCacheDao,
    private val debugLog: DebugLog,
    private val session: ServerSessionGate,
    private val json: Json = WellnessJson,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Shared mutex serializing history list writes, pruning, terminal thread caching, and deletes. */
    val historyMutex = Mutex()
    private val historyRequestSeq = AtomicLong(0L)
    private var highestCommittedHistorySeq = 0L
    private var latestCommittedHistoryDtos: List<ThreadSummaryDto>? = null

    suspend fun config(): AssistantConfigDto =
        fetchCachedMetadata(KEY_CONFIG, AssistantConfigDto.serializer()) { api.config() }

    suspend fun starters(): List<AssistantStarterDto> =
        fetchCachedMetadata(KEY_STARTERS, STARTER_LIST) { api.starters() }

    /** Network-only active-turn probe (`GET /api/assistant/active`). */
    suspend fun active(): ActiveTurnInfoDto? =
        json.decodeFromString(ActiveTurnEnvelopeDto.serializer(), api.active()).active

    /** Network-only live thread fetch (`GET /api/assistant/threads/{id}`). Never reads or writes cache. */
    suspend fun fetchLiveThread(id: Long): FetchedAssistantThread {
        val raw = api.thread(id)
        val detail = json.decodeFromString(ThreadDetailDto.serializer(), raw)
        return FetchedAssistantThread(detail = detail, raw = raw)
    }

    /** Network-only attempt receipt lookup (`GET /api/assistant/attempts/{attemptId}`). */
    suspend fun fetchAttemptReceipt(attemptId: String): AttemptReceiptDto =
        json.decodeFromString(AttemptReceiptDto.serializer(), api.attemptReceipt(attemptId))

    /**
     * Network-first thread open: returns [OpenThreadReadResult.Live] on 200 (leaving cache
     * persistence to `AssistantStore` after its revision fence), or [OpenThreadReadResult.Cached]
     * on transport/`5xx` failure when `thread_$id` is cached.
     */
    suspend fun openThreadRead(id: Long): OpenThreadReadResult {
        val raw = try {
            api.thread(id)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            val cached = historyMutex.withLock {
                serveCached(threadKey(id), ThreadDetailDto.serializer(), error)
            }
            return OpenThreadReadResult.Cached(cached)
        }
        val detail = json.decodeFromString(ThreadDetailDto.serializer(), raw)
        return OpenThreadReadResult.Live(detail = detail, raw = raw)
    }

    /**
     * Fetch thread history, filter tombstoned IDs, rewrite `thread_list` raw [JsonArray], and prune
     * numeric `thread_<digits>` cache rows outside `fetchedIds union keepIds` — all serialized
     * under [historyMutex] with [currentDeletedIds] and [currentKeepIds] evaluated **at commit time**
     * inside [historyMutex] so an in-flight `DELETE` or selection change cannot be overwritten by
     * a stale pre-request snapshot.
     */
    suspend fun history(
        deletedIds: Set<Long> = emptySet(),
        keepIds: Set<Long> = emptySet(),
        consumedProposals: Map<Long, Set<Long>> = emptyMap(),
    ): List<ThreadSummaryDto> = history(
        currentDeletedIds = { deletedIds },
        currentKeepIds = { keepIds },
        currentConsumedProposals = { consumedProposals },
    )

    suspend fun history(
        currentDeletedIds: suspend () -> Set<Long>,
        currentKeepIds: suspend () -> Set<Long>,
    ): List<ThreadSummaryDto> = history(
        currentDeletedIds = currentDeletedIds,
        currentKeepIds = currentKeepIds,
        currentConsumedProposals = { emptyMap() },
    )

    suspend fun history(
        currentDeletedIds: suspend () -> Set<Long>,
        currentKeepIds: suspend () -> Set<Long>,
        currentConsumedProposals: suspend () -> Map<Long, Set<Long>>,
    ): List<ThreadSummaryDto> = historyWithProvenance(
        currentDeletedIds = currentDeletedIds,
        currentKeepIds = currentKeepIds,
        currentConsumedProposals = currentConsumedProposals,
    ).rows

    suspend fun historyWithProvenance(
        currentDeletedIds: suspend () -> Set<Long>,
        currentKeepIds: suspend () -> Set<Long>,
        currentConsumedProposals: suspend () -> Map<Long, Set<Long>>,
    ): AssistantHistoryReadResult {
        val mySeq = historyRequestSeq.incrementAndGet()
        val raw = try {
            api.threads()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            return historyMutex.withLock {
                val activeDeleted = currentDeletedIds()
                val activeConsumed = currentConsumedProposals()
                val serverError = (error as? AssistantHttpException)?.isServerError == true
                val inMemory = latestCommittedHistoryDtos
                val base = if (inMemory != null && (isNetworkError(error) || serverError)) {
                    inMemory
                } else {
                    serveCached(KEY_THREAD_LIST, SUMMARY_LIST, error)
                }
                AssistantHistoryReadResult(
                    rows = sanitizeSummaryRows(base, activeDeleted, activeConsumed),
                    isLive = false,
                )
            }
        }

        val fetched = json.decodeFromString(SUMMARY_LIST, raw)
        return historyMutex.withLock {
            val activeDeleted = currentDeletedIds()
            val activeConsumed = currentConsumedProposals()
            if (mySeq < highestCommittedHistorySeq) {
                // Superseded by a newer overlapping history fetch that already committed:
                // never overwrite `thread_list` or prune against stale fetched IDs!
                return@withLock AssistantHistoryReadResult(
                    rows = sanitizeSummaryRows(
                        latestCommittedHistoryDtos ?: fetched,
                        activeDeleted,
                        activeConsumed,
                    ),
                    isLive = false,
                )
            }
            highestCommittedHistorySeq = mySeq

            val filteredDtos = sanitizeSummaryRows(fetched, activeDeleted, activeConsumed)
            latestCommittedHistoryDtos = filteredDtos
            val needsJsonRewrite = filteredDtos.size != fetched.size ||
                fetched.any { row ->
                    row.proposalMessageId != null &&
                        activeConsumed[row.id]?.contains(row.proposalMessageId) == true
                }
            val payloadToCache = if (!needsJsonRewrite) {
                raw
            } else {
                sanitizeRawThreadListJson(raw, activeDeleted, activeConsumed)
            }
            writeCache(KEY_THREAD_LIST, payloadToCache)

            val fetchedIdSet = fetched.mapTo(HashSet()) { it.id }
            pruneCachedThreadsLocked(
                fetchedIds = fetchedIdSet,
                currentDeletedIds = currentDeletedIds,
                currentKeepIds = currentKeepIds,
            )
            val postPruneDeleted = currentDeletedIds()
            val postPruneConsumed = currentConsumedProposals()
            AssistantHistoryReadResult(
                rows = sanitizeSummaryRows(filteredDtos, postPruneDeleted, postPruneConsumed),
                isLive = true,
            )
        }
    }

    /**
     * Marks [consumedProposalId] on [threadId] consumed inside cached `thread_list`
     * and cached `thread_$threadId` under [historyMutex] so offline or unselected
     * reads never expose an already-consumed proposal.
     */
    suspend fun markProposalConsumedInCache(threadId: Long, consumedProposalId: Long) {
        val consumedMap = mapOf(threadId to setOf(consumedProposalId))
        historyMutex.withLock {
            latestCommittedHistoryDtos = latestCommittedHistoryDtos?.let { rows ->
                sanitizeSummaryRows(rows, emptySet(), consumedMap)
            }
            val existingList = runCatching { cacheDao.find(MODULE, KEY_THREAD_LIST)?.payloadJson }.getOrNull()
            if (!existingList.isNullOrBlank()) {
                runCatching { sanitizeRawThreadListJson(existingList, emptySet(), consumedMap) }
                    .getOrNull()
                    ?.let { sanitized ->
                        if (sanitized != existingList) writeCache(KEY_THREAD_LIST, sanitized)
                    }
            }
            val detailKey = threadKey(threadId)
            val existingDetail = runCatching { cacheDao.find(MODULE, detailKey)?.payloadJson }.getOrNull()
            if (!existingDetail.isNullOrBlank()) {
                runCatching { sanitizeRawThreadObjectJson(existingDetail, setOf(consumedProposalId)) }
                    .getOrNull()
                    ?.let { sanitized ->
                        if (sanitized != existingDetail) writeCache(detailKey, sanitized)
                    }
            }
        }
    }

    /**
     * Persist an accepted terminal thread snapshot under [historyMutex] + [ServerSessionGate.withWriteLease],
     * evaluating [stillEligible] and [currentConsumedProposalsForThread] inside [historyMutex] and sanitizing
     * any consumed proposal IDs in a single atomic `writeCache` (`M4-R3-05`).
     */
    suspend fun cacheAcceptedTerminalThread(
        threadId: Long,
        rawJson: String,
        stillEligible: suspend () -> Boolean,
    ) = cacheAcceptedTerminalThread(
        threadId = threadId,
        rawJson = rawJson,
        stillEligible = stillEligible,
        currentConsumedProposalsForThread = { emptySet() },
    )

    suspend fun cacheAcceptedTerminalThread(
        threadId: Long,
        rawJson: String,
        stillEligible: suspend () -> Boolean,
        currentConsumedProposalsForThread: suspend () -> Set<Long>,
    ) {
        historyMutex.withLock {
            if (!stillEligible()) return@withLock
            val consumedForThread = currentConsumedProposalsForThread()
            val payloadToWrite = if (consumedForThread.isEmpty()) {
                rawJson
            } else {
                runCatching { sanitizeRawThreadObjectJson(rawJson, consumedForThread) }.getOrDefault(rawJson)
            }
            writeCache(threadKey(threadId), payloadToWrite)
        }
    }

    /**
     * Purge `thread_$threadId` and filter `deletedIds` out of cached `thread_list` raw [JsonArray]
     * under [historyMutex] + [ServerSessionGate.withWriteLease].
     */
    suspend fun purgeDeletedThreadFromCache(
        threadId: Long,
        deletedIds: Set<Long>,
    ) = purgeDeletedThreadFromCache(
        threadId = threadId,
        currentDeletedIds = { deletedIds },
    )

    suspend fun purgeDeletedThreadFromCache(
        threadId: Long,
        currentDeletedIds: suspend () -> Set<Long>,
    ) {
        historyMutex.withLock {
            val activeDeleted = currentDeletedIds() + threadId
            deleteCached(threadKey(threadId))
            val existingList = try {
                cacheDao.find(MODULE, KEY_THREAD_LIST)?.payloadJson
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Throwable) {
                debugLog.log(TAG, "cached thread_list read failed (${error.javaClass.simpleName})")
                null
            }
            if (existingList != null) {
                val filteredRaw = try {
                    filterRawThreadListJson(existingList, activeDeleted)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (error: Throwable) {
                    debugLog.log(TAG, "cached thread_list filter failed (${error.javaClass.simpleName})")
                    null
                }
                if (filteredRaw != null) {
                    writeCache(KEY_THREAD_LIST, filteredRaw)
                }
            }
        }
    }

    suspend fun readUiPrefs(): AssistantUiPrefsDto? = try {
        cacheDao.find(MODULE, KEY_UI_PREFS)?.let {
            json.decodeFromString(AssistantUiPrefsDto.serializer(), it.payloadJson)
        }
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: Throwable) {
        null
    }

    suspend fun writeUiPrefs(prefs: AssistantUiPrefsDto) {
        writeCache(KEY_UI_PREFS, json.encodeToString(AssistantUiPrefsDto.serializer(), prefs))
    }

    // ---- Mutations (delegated to AssistantApi's withDispatchTicket methods) ----

    fun encodeCreateThread(request: CreateThreadRequestDto): String =
        json.encodeToString(CreateThreadRequestDto.serializer(), request)

    fun encodePostMessage(request: PostMessageRequestDto): String =
        json.encodeToString(PostMessageRequestDto.serializer(), request)

    fun encodeRetryTurn(request: RetryTurnRequestDto): String =
        json.encodeToString(RetryTurnRequestDto.serializer(), request)

    fun encodeForkThread(request: ForkThreadRequestDto): String =
        json.encodeToString(ForkThreadRequestDto.serializer(), request)

    suspend fun createThreadRaw(encodedJsonBody: String): TurnAdmissionResponseDto =
        api.createThreadRaw(encodedJsonBody)

    suspend fun sendMessageRaw(threadId: Long, encodedJsonBody: String): TurnAdmissionResponseDto =
        api.sendMessageRaw(threadId, encodedJsonBody)

    suspend fun stopTurn(threadId: Long, attemptId: String): StopTurnResponseDto =
        api.stopTurn(threadId, StopTurnRequestDto(attemptId = attemptId))

    suspend fun retryTurnRaw(threadId: Long, encodedJsonBody: String): TurnAdmissionResponseDto =
        api.retryTurnRaw(threadId, encodedJsonBody)

    suspend fun forkThreadRaw(threadId: Long, encodedJsonBody: String): TurnAdmissionResponseDto =
        api.forkThreadRaw(threadId, encodedJsonBody)

    suspend fun dismissProposal(threadId: Long, proposalMessageId: Long): DismissProposalResponseDto =
        api.dismissProposal(threadId, DismissProposalRequestDto(proposalMessageId = proposalMessageId))

    suspend fun deleteThread(threadId: Long): DeleteThreadResponseDto =
        api.deleteThread(threadId)

    // ---- Internal cache helpers --------------------------------------------

    internal fun filterRawThreadListJson(rawJsonArray: String, deletedIds: Set<Long>): String =
        sanitizeRawThreadListJson(rawJsonArray, deletedIds, emptyMap())

    internal fun sanitizeRawThreadListJson(
        rawJsonArray: String,
        deletedIds: Set<Long>,
        consumedProposals: Map<Long, Set<Long>>,
    ): String {
        val parsed = json.parseToJsonElement(rawJsonArray) as JsonArray
        val transformed = buildList {
            for (element in parsed) {
                val obj = element as? JsonObject
                val id = (obj?.get("id") as? JsonPrimitive)?.longOrNull
                if (id != null && id in deletedIds) continue
                val propId = (obj?.get("proposal_message_id") as? JsonPrimitive)?.longOrNull
                val isConsumed = id != null && propId != null && consumedProposals[id]?.contains(propId) == true
                if (obj != null && isConsumed) {
                    val rewritten = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>(obj.size)
                    for ((k, v) in obj) {
                        if (k == "proposal_message_id") continue
                        rewritten[k] = if (k == "proposal_open") JsonPrimitive(false) else v
                    }
                    add(JsonObject(rewritten))
                } else {
                    add(element)
                }
            }
        }
        return json.encodeToString(JsonArray.serializer(), JsonArray(transformed))
    }

    private fun sanitizeRawThreadObjectJson(
        rawJsonObject: String,
        consumedProposalIds: Set<Long>,
    ): String {
        if (consumedProposalIds.isEmpty()) return rawJsonObject
        val obj = json.parseToJsonElement(rawJsonObject) as? JsonObject ?: return rawJsonObject
        val propId = (obj["proposal_message_id"] as? JsonPrimitive)?.longOrNull
        if (propId == null || propId !in consumedProposalIds) return rawJsonObject
        val rewritten = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>(obj.size)
        for ((k, v) in obj) {
            if (k == "proposal_message_id") continue
            rewritten[k] = if (k == "proposal_open") JsonPrimitive(false) else v
        }
        return json.encodeToString(JsonObject.serializer(), JsonObject(rewritten))
    }

    private fun sanitizeSummaryRows(
        rows: List<ThreadSummaryDto>,
        deletedIds: Set<Long>,
        consumedProposals: Map<Long, Set<Long>>,
    ): List<ThreadSummaryDto> = rows.mapNotNull { row ->
        if (row.id in deletedIds) return@mapNotNull null
        val propId = row.proposalMessageId
        if (propId != null && consumedProposals[row.id]?.contains(propId) == true) {
            row.copy(proposalOpen = false, proposalMessageId = null)
        } else {
            row
        }
    }

    private suspend fun pruneCachedThreadsLocked(
        fetchedIds: Set<Long>,
        currentDeletedIds: suspend () -> Set<Long>,
        currentKeepIds: suspend () -> Set<Long>,
    ) {
        val keys = try {
            cacheDao.listKeys(MODULE)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            debugLog.log(TAG, "cache listKeys failed (${error.javaClass.simpleName})")
            return
        }
        for (key in keys) {
            if (!isNumericThreadCacheKey(key)) continue
            val id = key.removePrefix(KEY_THREAD_PREFIX).toLongOrNull() ?: continue
            // Re-evaluate live tombstones and keepIds right before each destructive delete, and
            // snapshot the existing row so if selection claims `id` while `cacheDao.delete` is
            // suspended in Room, we restore the row before releasing [historyMutex]!
            val liveDeleted = currentDeletedIds()
            val liveKeep = currentKeepIds()
            val shouldRetain = id !in liveDeleted && (id in fetchedIds || id in liveKeep)
            if (!shouldRetain) {
                val snapshotBeforeDelete = if (id !in liveDeleted) {
                    runCatching { cacheDao.find(MODULE, key)?.payloadJson }.getOrNull()
                } else {
                    null
                }
                deleteCached(key)
                if (snapshotBeforeDelete != null &&
                    id !in currentDeletedIds() &&
                    id in currentKeepIds()
                ) {
                    writeCache(key, snapshotBeforeDelete)
                }
            }
        }
    }

    private suspend fun <T> fetchCachedMetadata(
        key: String,
        deserializer: DeserializationStrategy<T>,
        fetch: suspend () -> String,
    ): T {
        val raw = try {
            fetch()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            return serveCached(key, deserializer, error)
        }
        val value = json.decodeFromString(deserializer, raw)
        writeCache(key, raw)
        return value
    }

    private suspend fun <T> serveCached(
        key: String,
        deserializer: DeserializationStrategy<T>,
        error: Throwable,
    ): T {
        val serverError = (error as? AssistantHttpException)?.isServerError == true
        if (!isNetworkError(error) && !serverError) throw error

        val cached = try {
            cacheDao.find(MODULE, key)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (readFailure: Throwable) {
            debugLog.log(TAG, "cache read failed for $key (${readFailure.javaClass.simpleName})")
            throw error
        } ?: throw error

        return try {
            json.decodeFromString(deserializer, cached.payloadJson)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Throwable) {
            debugLog.log(TAG, "cached payload for $key failed to decode")
            throw error
        }
    }

    private suspend fun writeCache(key: String, payload: String) {
        try {
            session.withWriteLease {
                cacheDao.upsert(PayloadCacheEntity(MODULE, key, payload, clock()))
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            debugLog.log(TAG, "cache write failed for $key (${error.javaClass.simpleName})")
        }
    }

    private suspend fun deleteCached(key: String) {
        try {
            session.withWriteLease {
                cacheDao.delete(MODULE, key)
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            debugLog.log(TAG, "cache delete failed for $key (${error.javaClass.simpleName})")
        }
    }

    companion object {
        const val MODULE = "assistant"
        const val TAG = "assistant"

        const val KEY_CONFIG = "config"
        const val KEY_STARTERS = "starters"
        const val KEY_THREAD_LIST = "thread_list"
        const val KEY_UI_PREFS = "ui_prefs"
        const val KEY_THREAD_PREFIX = "thread_"

        fun threadKey(id: Long): String = "$KEY_THREAD_PREFIX$id"

        /**
         * Matches strictly `thread_<digits>` (`key.length > 7` and suffix is all ASCII digits),
         * sparing `thread_list`, `config`, `starters`, and `ui_prefs`.
         */
        fun isNumericThreadCacheKey(key: String): Boolean =
            key.length > KEY_THREAD_PREFIX.length &&
                key.startsWith(KEY_THREAD_PREFIX) &&
                key.removePrefix(KEY_THREAD_PREFIX).all { it in '0'..'9' }

        private val STARTER_LIST = ListSerializer(AssistantStarterDto.serializer())
        private val SUMMARY_LIST = ListSerializer(ThreadSummaryDto.serializer())
    }
}
