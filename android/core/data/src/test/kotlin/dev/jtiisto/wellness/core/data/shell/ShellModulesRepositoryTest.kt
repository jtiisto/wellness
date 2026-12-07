package dev.jtiisto.wellness.core.data.shell

import dev.jtiisto.wellness.core.data.WellnessJson
import dev.jtiisto.wellness.core.data.db.PayloadCacheDao
import dev.jtiisto.wellness.core.data.db.PayloadCacheEntity
import dev.jtiisto.wellness.core.data.network.ServerConfig
import dev.jtiisto.wellness.core.data.network.buildHttpClient
import dev.jtiisto.wellness.core.data.sync.DebugLog
import dev.jtiisto.wellness.core.data.sync.ServerSessionGate
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ShellModulesRepositoryTest {

    private val json = WellnessJson
    private val config = ServerConfig("http://localhost:9001/wellness")

    private val debugLog = mockk<DebugLog>(relaxed = true).also {
        every { it.log(any(), any(), any()) } returns Unit
    }

    private class FakeCacheDao : PayloadCacheDao {
        val rows = linkedMapOf<String, PayloadCacheEntity>()
        var failReads: Boolean = false

        override suspend fun upsert(entry: PayloadCacheEntity) {
            rows["${entry.module}|${entry.key}"] = entry
        }

        override suspend fun find(module: String, key: String): PayloadCacheEntity? {
            if (failReads) error("disk failure")
            return rows["$module|$key"]
        }

        override fun observe(module: String, key: String): Flow<PayloadCacheEntity?> =
            flow { emit(find(module, key)) }

        override suspend fun delete(module: String, key: String) {
            rows.remove("$module|$key")
        }

        override suspend fun listKeys(module: String): List<String> =
            rows.keys.filter { it.startsWith("$module|") }.map { it.removePrefix("$module|") }

        override suspend fun clearModule(module: String) {
            rows.keys.removeIf { it.startsWith("$module|") }
        }
    }

    @Test
    @DisplayName("fetchLiveIds requests /api/modules?client=android with no-store and caches raw JSON under ServerSessionGate")
    fun fetchLiveRequestsAndroidClientAndCachesRawJson() = runTest {
        val captured = mutableListOf<HttpRequestData>()
        val rawBody = """
            [
              {"id":"journal","name":"Journal","icon":"book-open","color":"#3b82f6","pwa":true},
              {"id":"coach","name":"Coach","icon":"dumbbell","color":"#ef4444","pwa":true},
              {"id":"trends","name":"Trends","icon":"trending-up","color":"#10b981","pwa":true},
              {"id":"assistant","name":"Assistant","icon":"message-square","color":"#6366f1","pwa":false}
            ]
        """.trimIndent()
        val engine = MockEngine { request ->
            captured += request
            respond(
                content = rawBody,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }
        val cacheDao = FakeCacheDao()
        val gate = ServerSessionGate()
        val api = ShellModulesApi(buildHttpClient(engine, config, json, debugLog), config)
        val repo = ShellModulesRepository(api, cacheDao, debugLog, gate, json, clock = { 1_900_000_000_000L })

        val ids = repo.fetchLiveIds()

        assertEquals(listOf("journal", "coach", "trends", "assistant"), ids)
        val req = captured.single()
        assertEquals("/wellness/api/modules", req.url.encodedPath)
        assertEquals("android", req.url.parameters["client"])
        assertEquals("no-store", req.headers[HttpHeaders.CacheControl])
        assertEquals("no-cache", req.headers[HttpHeaders.Pragma])

        val cached = cacheDao.find("shell", "enabled_modules")
        assertEquals(rawBody, cached?.payloadJson)
        assertEquals(1_900_000_000_000L, cached?.fetchedAt)
        assertEquals(CachedModulesRead.Hit(listOf("journal", "coach", "trends", "assistant")), repo.readCachedIds())
    }

    @Test
    @DisplayName("decode-before-cache preserves existing cache on malformed response and closed gate refuses late write")
    fun decodeBeforeCacheAndClosedGateRefusesWrite() = runTest {
        val priorRaw = """[{"id":"journal","name":"Journal","icon":"book","color":"#000"}]"""
        val cacheDao = FakeCacheDao().apply {
            rows["shell|enabled_modules"] = PayloadCacheEntity("shell", "enabled_modules", priorRaw, 100L)
        }
        val gate = ServerSessionGate()
        var responseBody = "not valid json"
        val engine = MockEngine {
            respond(
                content = responseBody,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }
        val api = ShellModulesApi(buildHttpClient(engine, config, json, debugLog), config)
        val repo = ShellModulesRepository(api, cacheDao, debugLog, gate, json, clock = { 200L })

        assertThrows<SerializationException> { repo.fetchLiveIds() }
        assertEquals(priorRaw, cacheDao.find("shell", "enabled_modules")?.payloadJson)

        // Now close the gate and clear cache (simulating server switch wipe): late response must not re-populate cache.
        gate.close()
        cacheDao.rows.clear()
        responseBody = """[{"id":"trends","name":"Trends","icon":"chart","color":"#111"}]"""

        val ids = repo.fetchLiveIds()
        assertEquals(listOf("trends"), ids)
        assertNull(cacheDao.find("shell", "enabled_modules"))
    }

    @Test
    @DisplayName("readCachedIds distinguishes Hit (including empty list) from AbsentOrCorrupt without throwing")
    fun readCachedIdsDistinguishesHitAndAbsentOrCorrupt() = runTest {
        val cacheDao = FakeCacheDao()
        val gate = ServerSessionGate()
        val engine = MockEngine { respond("[]") }
        val repo = ShellModulesRepository(
            api = ShellModulesApi(buildHttpClient(engine, config, json, debugLog), config),
            cacheDao = cacheDao,
            debugLog = debugLog,
            session = gate,
            json = json,
        )

        // Absent
        assertEquals(CachedModulesRead.AbsentOrCorrupt, repo.readCachedIds())

        // Valid empty array (all server modules disabled -> [Tools] only)
        cacheDao.upsert(PayloadCacheEntity("shell", "enabled_modules", "[]", 1L))
        assertEquals(CachedModulesRead.Hit(emptyList()), repo.readCachedIds())

        // Corrupt JSON logs and returns AbsentOrCorrupt
        cacheDao.upsert(PayloadCacheEntity("shell", "enabled_modules", "{corrupt", 2L))
        assertEquals(CachedModulesRead.AbsentOrCorrupt, repo.readCachedIds())
        verify { debugLog.log("shell", match { it.contains("failed to decode") }, any()) }

        // Disk read error logs and returns ReadFailed (never seeding compiled defaults)
        cacheDao.failReads = true
        assertEquals(CachedModulesRead.ReadFailed, repo.readCachedIds())
        verify { debugLog.log("shell", match { it.contains("cache read failed") }, any()) }
    }
}
