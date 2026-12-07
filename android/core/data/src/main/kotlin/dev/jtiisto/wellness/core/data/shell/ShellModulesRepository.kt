package dev.jtiisto.wellness.core.data.shell

import dev.jtiisto.wellness.core.data.WellnessJson
import dev.jtiisto.wellness.core.data.db.PayloadCacheDao
import dev.jtiisto.wellness.core.data.db.PayloadCacheEntity
import dev.jtiisto.wellness.core.data.sync.DebugLog
import dev.jtiisto.wellness.core.data.sync.ServerSessionGate
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * Reads and updates the cached list of enabled server modules in `payload_cache`
 * (`module = "shell"`, `key = "enabled_modules"`).
 */
class ShellModulesRepository(
    private val api: ShellModulesApi,
    private val cacheDao: PayloadCacheDao,
    private val debugLog: DebugLog,
    private val session: ServerSessionGate,
    private val json: Json = WellnessJson,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    /**
     * Reads `payload_cache("shell", "enabled_modules")`, decodes
     * `List<EnabledModuleDto>`, and distinguishes [CachedModulesRead.Hit],
     * [CachedModulesRead.AbsentOrCorrupt], and [CachedModulesRead.ReadFailed].
     */
    suspend fun readCachedIds(): CachedModulesRead {
        val row = try {
            cacheDao.find(MODULE, KEY_ENABLED_MODULES)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            debugLog.log(TAG, "cache read failed (${error.javaClass.simpleName})")
            return CachedModulesRead.ReadFailed
        } ?: return CachedModulesRead.AbsentOrCorrupt

        return try {
            val dtos = json.decodeFromString(MODULE_LIST, row.payloadJson)
            CachedModulesRead.Hit(dtos.map { it.id })
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            debugLog.log(TAG, "cached enabled_modules failed to decode (${error.javaClass.simpleName})")
            CachedModulesRead.AbsentOrCorrupt
        }
    }

    /**
     * Calls `/api/modules?client=android` and decodes `List<EnabledModuleDto>`
     * **without** touching Room, so validated live IDs can publish to the UI
     * even when Room is stalled.
     */
    suspend fun fetchLivePayload(): FetchedModulesPayload {
        val raw = api.modules()
        val dtos = json.decodeFromString(MODULE_LIST, raw)
        return FetchedModulesPayload(ids = dtos.map { it.id }, rawJson = raw)
    }

    /**
     * Best-effort Room cache write guarded by [ServerSessionGate.withWriteLease].
     */
    suspend fun persistCachedPayload(rawJson: String) {
        try {
            session.withWriteLease {
                cacheDao.upsert(PayloadCacheEntity(MODULE, KEY_ENABLED_MODULES, rawJson, clock()))
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            debugLog.log(TAG, "cache write failed (${error.javaClass.simpleName})")
        }
    }

    /** Fetches, validates, and caches the live module list. */
    suspend fun fetchLiveIds(): List<String> {
        val payload = fetchLivePayload()
        persistCachedPayload(payload.rawJson)
        return payload.ids
    }

    companion object {
        const val MODULE = "shell"
        const val KEY_ENABLED_MODULES = "enabled_modules"
        const val TAG = "shell"

        private val MODULE_LIST = ListSerializer(EnabledModuleDto.serializer())
    }
}
