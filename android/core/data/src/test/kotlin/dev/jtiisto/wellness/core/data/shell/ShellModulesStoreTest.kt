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
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ShellModulesStoreTest {

    private val debugLog = mockk<DebugLog>(relaxed = true).also {
        every { it.log(any(), any(), any()) } returns Unit
    }

    @Test
    @DisplayName("hydrateBlocking seeds authoritative Hit on warm start, defaults on AbsentOrCorrupt, and non-authoritative Tools fallback on ReadFailed")
    fun hydrateHitAbsentAndReadFailed() = runTest {
        val control = StandardTestDispatcher(testScheduler)
        val repo = mockk<ShellModulesRepository>()

        coEvery { repo.readCachedIds() } returns CachedModulesRead.AbsentOrCorrupt
        val firstLaunchStore = ShellModulesStore(
            repository = repo,
            debugLog = debugLog,
            scope = backgroundScope,
            controlContext = control,
            ioContext = Dispatchers.Unconfined,
            observeForeground = {},
        )
        firstLaunchStore.hydrateBlocking()
        assertEquals(
            ShellModulesState(ShellModulesStore.COMPILED_DEFAULT_MODULE_IDS, isAuthoritative = true),
            firstLaunchStore.state.value,
        )

        coEvery { repo.readCachedIds() } returns CachedModulesRead.Hit(listOf("journal", "coach", "trends"))
        val warmStore = ShellModulesStore(
            repository = repo,
            debugLog = debugLog,
            scope = backgroundScope,
            controlContext = control,
            ioContext = Dispatchers.Unconfined,
            observeForeground = {},
        )
        warmStore.hydrateBlocking()
        assertEquals(
            ShellModulesState(listOf("journal", "coach", "trends"), isAuthoritative = true),
            warmStore.state.value,
        )

        coEvery { repo.readCachedIds() } returns CachedModulesRead.ReadFailed
        val readFailStore = ShellModulesStore(
            repository = repo,
            debugLog = debugLog,
            scope = backgroundScope,
            controlContext = control,
            ioContext = Dispatchers.Unconfined,
            observeForeground = {},
        )
        readFailStore.hydrateBlocking()
        assertEquals(
            ShellModulesState(emptyList(), isAuthoritative = false),
            readFailStore.state.value,
        )
    }

    @Test
    @DisplayName("hydrateBlocking timeout marks non-authoritative emptyList and wedged Room read never blocks live network recovery")
    fun timeoutNonAuthoritativeAndConcurrentLiveRecoveryWhenRoomWedged() = runTest {
        val control = StandardTestDispatcher(testScheduler)
        val repo = mockk<ShellModulesRepository>()
        val wedgedDisk = CompletableDeferred<CachedModulesRead>()
        coEvery { repo.readCachedIds() } coAnswers { wedgedDisk.await() }
        coEvery { repo.fetchLivePayload() } returns FetchedModulesPayload(
            ids = listOf("journal", "coach", "trends"),
            rawJson = "[]",
        )
        coEvery { repo.persistCachedPayload(any()) } returns Unit

        val store = ShellModulesStore(
            repository = repo,
            debugLog = debugLog,
            scope = backgroundScope,
            controlContext = control,
            ioContext = Dispatchers.Default,
            hydrateTimeoutMs = 25L,
            observeForeground = {},
        )

        store.hydrateBlocking()
        assertEquals(emptyList<String>(), store.enabledModuleIds)
        assertFalse(store.state.value.isAuthoritative)

        // Room remains completely wedged, yet start() immediately fetches live IDs in parallel!
        store.start()
        runCurrent()
        assertEquals(
            ShellModulesState(listOf("journal", "coach", "trends"), isAuthoritative = true),
            store.state.value,
        )
        assertTrue(store.state.value.isAuthoritative)
    }

    @Test
    @DisplayName("offline timeout recovery populates cached IDs once Room responds before live fetch completes")
    fun offlinePostTimeoutCacheRecovery() = runTest {
        val control = StandardTestDispatcher(testScheduler)
        val repo = mockk<ShellModulesRepository>()
        var slowDisk = true
        coEvery { repo.readCachedIds() } coAnswers {
            if (slowDisk) {
                delay(500L)
                CachedModulesRead.Hit(listOf("journal", "trends"))
            } else {
                CachedModulesRead.Hit(listOf("journal", "trends"))
            }
        }
        val liveRelease = CompletableDeferred<FetchedModulesPayload>()
        coEvery { repo.fetchLivePayload() } coAnswers { liveRelease.await() }
        coEvery { repo.persistCachedPayload(any()) } returns Unit

        var foregroundTrigger: (() -> Unit)? = null
        val store = ShellModulesStore(
            repository = repo,
            debugLog = debugLog,
            scope = backgroundScope,
            controlContext = control,
            ioContext = Dispatchers.Default,
            hydrateTimeoutMs = 25L,
            observeForeground = { cb -> foregroundTrigger = cb },
        )

        store.hydrateBlocking()
        assertFalse(store.state.value.isAuthoritative)

        slowDisk = false
        store.start()
        store.start()
        foregroundTrigger?.invoke()
        runCurrent()

        val deadline = System.currentTimeMillis() + 1_000L
        while (!store.state.value.isAuthoritative && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L)
            runCurrent()
        }
        assertEquals(
            ShellModulesState(listOf("journal", "trends"), isAuthoritative = true),
            store.state.value,
        )

        liveRelease.complete(
            FetchedModulesPayload(
                ids = listOf("journal", "coach", "trends"),
                rawJson = "[]",
            ),
        )
        runCurrent()
        assertEquals(
            ShellModulesState(listOf("journal", "coach", "trends"), isAuthoritative = true),
            store.state.value,
        )
        coVerify(exactly = 1) { repo.fetchLivePayload() }
    }

    @Test
    @DisplayName("hasLiveCommit monotonic guard prevents later hydrateBlocking from overwriting live list, and offline refresh retains state")
    fun hasLiveCommitMonotonicAndOfflineRetention() = runTest {
        val control = StandardTestDispatcher(testScheduler)
        val repo = mockk<ShellModulesRepository>()
        coEvery { repo.readCachedIds() } returns CachedModulesRead.Hit(listOf("journal", "coach", "analysis", "trends"))
        coEvery { repo.fetchLivePayload() } returns FetchedModulesPayload(
            ids = listOf("journal", "coach", "trends"),
            rawJson = "[]",
        )
        coEvery { repo.persistCachedPayload(any()) } returns Unit

        var foregroundTrigger: (() -> Unit)? = null
        val store = ShellModulesStore(
            repository = repo,
            debugLog = debugLog,
            scope = backgroundScope,
            controlContext = control,
            ioContext = Dispatchers.Unconfined,
            observeForeground = { cb -> foregroundTrigger = cb },
        )

        store.hydrateBlocking()
        store.start()
        runCurrent()
        assertEquals(listOf("journal", "coach", "trends"), store.enabledModuleIds)

        store.hydrateBlocking()
        assertEquals(listOf("journal", "coach", "trends"), store.enabledModuleIds)

        coEvery { repo.fetchLivePayload() } throws IOException("offline")
        foregroundTrigger?.invoke()
        runCurrent()
        assertEquals(listOf("journal", "coach", "trends"), store.enabledModuleIds)
    }

    @Test
    @DisplayName("stopAndJoin cancels an in-flight refresh and ignores subsequent calls")
    fun stopAndJoinCancelsInFlightRefresh() = runTest {
        val control = StandardTestDispatcher(testScheduler)
        val repo = mockk<ShellModulesRepository>()
        coEvery { repo.readCachedIds() } returns CachedModulesRead.Hit(listOf("journal", "coach"))
        val neverFinishes = CompletableDeferred<FetchedModulesPayload>()
        coEvery { repo.fetchLivePayload() } coAnswers { neverFinishes.await() }

        val store = ShellModulesStore(
            repository = repo,
            debugLog = debugLog,
            scope = backgroundScope,
            controlContext = control,
            ioContext = Dispatchers.Unconfined,
            observeForeground = {},
        )
        store.hydrateBlocking()
        store.refresh()
        runCurrent()

        store.stopAndJoin()
        store.refresh()
        store.hydrateBlocking()
        runCurrent()

        assertEquals(listOf("journal", "coach"), store.enabledModuleIds)
    }

    @Test
    @DisplayName("M2-R2-04 regression: real ShellModulesRepository publishes live IDs immediately even while DAO upsert is suspended")
    fun liveIdsPublishImmediatelyWhileRoomUpsertSuspends() = runTest {
        val control = StandardTestDispatcher(testScheduler)
        val upsertEntered = CompletableDeferred<Unit>()
        val upsertRelease = CompletableDeferred<Unit>()
        val storedRows = linkedMapOf<String, PayloadCacheEntity>()
        val blockingDao = object : PayloadCacheDao {
            override suspend fun upsert(entry: PayloadCacheEntity) {
                upsertEntered.complete(Unit)
                upsertRelease.await()
                storedRows["${entry.module}|${entry.key}"] = entry
            }

            override suspend fun find(module: String, key: String): PayloadCacheEntity? {
                throw IOException("Room read unavailable")
            }

            override fun observe(module: String, key: String): Flow<PayloadCacheEntity?> =
                flow { emit(null) }

            override suspend fun listKeys(module: String): List<String> =
                storedRows.keys.filter { it.startsWith("$module|") }.map { it.removePrefix("$module|") }
            override suspend fun delete(module: String, key: String) = Unit
            override suspend fun clearModule(module: String) = Unit
        }
        val config = ServerConfig("http://localhost:9001/wellness")
        val engine = MockEngine {
            respond(
                content = """
                    [
                      {"id":"journal","name":"Journal","icon":"book","color":"#000"},
                      {"id":"trends","name":"Trends","icon":"chart","color":"#111"}
                    ]
                """.trimIndent(),
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }
        val realRepo = ShellModulesRepository(
            api = ShellModulesApi(buildHttpClient(engine, config, WellnessJson, debugLog), config),
            cacheDao = blockingDao,
            debugLog = debugLog,
            session = ServerSessionGate(),
            json = WellnessJson,
        )
        val store = ShellModulesStore(
            repository = realRepo,
            debugLog = debugLog,
            scope = backgroundScope,
            controlContext = control,
            ioContext = Dispatchers.Default,
            hydrateTimeoutMs = 2_000L,
            observeForeground = {},
        )

        store.hydrateBlocking()
        assertFalse(store.state.value.isAuthoritative)

        store.start()
        val enterDeadline = System.currentTimeMillis() + 1_500L
        while (!upsertEntered.isCompleted && System.currentTimeMillis() < enterDeadline) {
            Thread.sleep(10L)
            runCurrent()
        }
        assertTrue(upsertEntered.isCompleted, "DAO upsert should be reached and suspended")

        // DAO upsert is actively suspended right now, yet live IDs are already published and authoritative!
        assertNull(storedRows["shell|enabled_modules"])
        assertEquals(
            ShellModulesState(listOf("journal", "trends"), isAuthoritative = true),
            store.state.value,
        )

        upsertRelease.complete(Unit)
        val finishDeadline = System.currentTimeMillis() + 1_500L
        while (!storedRows.containsKey("shell|enabled_modules") && System.currentTimeMillis() < finishDeadline) {
            Thread.sleep(10L)
            runCurrent()
        }
        assertTrue(storedRows.containsKey("shell|enabled_modules"))
    }
}
