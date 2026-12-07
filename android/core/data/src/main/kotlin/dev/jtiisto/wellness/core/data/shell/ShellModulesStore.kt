package dev.jtiisto.wellness.core.data.shell

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import dev.jtiisto.wellness.core.data.sync.DebugLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.CoroutineContext

/**
 * Owns the reactive [ShellModulesState] for the navigation shell.
 *
 * Cold-start & recovery contract (`specs/shell-modules.md` v3.2):
 * - [hydrateBlocking] runs in `bootWellness` before first composition with a
 *   bounded [hydrateTimeoutMs] (`2_000ms`) disk timeout.
 * - [refresh] runs a bounded async cache retry (if still unresolved) **in
 *   parallel** with `fetchLivePayload()`, publishes validated live IDs
 *   **immediately** before awaiting bounded Room persistence (`persistCachedPayload`),
 *   and enforces a monotonic `hasLiveCommit` guard.
 */
class ShellModulesStore(
    private val repository: ShellModulesRepository,
    private val debugLog: DebugLog,
    scope: CoroutineScope,
    controlContext: CoroutineContext,
    private val ioContext: CoroutineContext = Dispatchers.IO,
    private val hydrateTimeoutMs: Long = DEFAULT_HYDRATE_TIMEOUT_MS,
    private val observeForeground: (() -> Unit) -> Unit = ::registerProcessForegroundObserver,
) {
    private val controlJob = SupervisorJob(scope.coroutineContext[Job])
    private val control = scope + controlContext + controlJob

    private val stateLock = Any()
    private var hasLiveCommit = false
    private var hydratedFromDisk = false
    private var refreshJob: Job? = null
    private var lifecycleRegistered = false

    @Volatile
    private var stopped = false

    private val _state = MutableStateFlow(
        ShellModulesState(ids = COMPILED_DEFAULT_MODULE_IDS, isAuthoritative = true),
    )
    val state: StateFlow<ShellModulesState> = _state.asStateFlow()

    /** Convenience view of the current module IDs. */
    val enabledModuleIds: List<String> get() = _state.value.ids

    fun hydrateBlocking() {
        if (stopped) return
        if (synchronized(stateLock) { hasLiveCommit }) return

        val cached = runBlocking {
            withTimeoutOrNull(hydrateTimeoutMs) {
                withContext(ioContext) { repository.readCachedIds() }
            }
        }

        applyCacheOutcome(cached, logTimeout = true)
    }

    fun start() {
        if (stopped || lifecycleRegistered) return
        lifecycleRegistered = true
        observeForeground {
            if (!stopped) refresh()
        }
        refresh()
    }

    fun refresh() {
        if (stopped) return
        control.launch {
            if (stopped || refreshJob?.isActive == true) return@launch
            refreshJob = launch { runRefresh() }
        }
    }

    suspend fun stopAndJoin() {
        stopped = true
        controlJob.cancelAndJoin()
    }

    private suspend fun runRefresh() = supervisorScope {
        val needsDiskFallback = synchronized(stateLock) { !hydratedFromDisk && !hasLiveCommit }
        val cacheRetryJob = if (needsDiskFallback) {
            launch {
                val cached = try {
                    withTimeoutOrNull(hydrateTimeoutMs) {
                        withContext(ioContext) { repository.readCachedIds() }
                    }
                } catch (cancellation: CancellationException) {
                    throw cancellation
                }
                applyCacheOutcome(cached, logTimeout = false)
            }
        } else {
            null
        }

        val livePayload = try {
            repository.fetchLivePayload()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            debugLog.log(TAG, "live module refresh failed (${error.javaClass.simpleName})")
            cacheRetryJob?.join()
            return@supervisorScope
        }

        // Publish validated live IDs immediately, before touching Room, so a
        // wedged database connection can never hold the UI on the fallback bar.
        val committed = synchronized(stateLock) {
            if (stopped) {
                false
            } else {
                hasLiveCommit = true
                hydratedFromDisk = true
                _state.value = ShellModulesState(ids = livePayload.ids, isAuthoritative = true)
                true
            }
        }
        cacheRetryJob?.cancel()
        if (!committed) return@supervisorScope

        val persisted = withTimeoutOrNull(hydrateTimeoutMs) {
            withContext(ioContext) { repository.persistCachedPayload(livePayload.rawJson) }
        }
        if (persisted == null) {
            debugLog.log(TAG, "live module cache persist timed out after ${hydrateTimeoutMs}ms")
        }
    }

    private fun applyCacheOutcome(cached: CachedModulesRead?, logTimeout: Boolean) {
        synchronized(stateLock) {
            if (stopped || hasLiveCommit) return
            if (hydratedFromDisk && (cached == null || cached is CachedModulesRead.ReadFailed)) return
            when (cached) {
                is CachedModulesRead.Hit -> {
                    hydratedFromDisk = true
                    _state.value = ShellModulesState(ids = cached.ids, isAuthoritative = true)
                }
                CachedModulesRead.AbsentOrCorrupt -> {
                    hydratedFromDisk = true
                    _state.value = ShellModulesState(
                        ids = COMPILED_DEFAULT_MODULE_IDS,
                        isAuthoritative = true,
                    )
                }
                CachedModulesRead.ReadFailed -> {
                    hydratedFromDisk = false
                    _state.value = ShellModulesState(ids = emptyList(), isAuthoritative = false)
                }
                null -> {
                    hydratedFromDisk = false
                    _state.value = ShellModulesState(ids = emptyList(), isAuthoritative = false)
                    if (logTimeout) {
                        debugLog.log(TAG, "hydrateBlocking timed out after ${hydrateTimeoutMs}ms")
                    }
                }
            }
        }
    }

    companion object {
        const val TAG = "shell"
        const val DEFAULT_HYDRATE_TIMEOUT_MS = 2_000L

        val COMPILED_DEFAULT_MODULE_IDS: List<String> = listOf(
            "journal",
            "coach",
            "analysis",
            "trends",
            "assistant",
        )

        private fun registerProcessForegroundObserver(onForeground: () -> Unit) {
            ProcessLifecycleOwner.get().lifecycle.addObserver(
                object : DefaultLifecycleObserver {
                    override fun onStart(owner: LifecycleOwner) {
                        onForeground()
                    }
                },
            )
        }
    }
}
