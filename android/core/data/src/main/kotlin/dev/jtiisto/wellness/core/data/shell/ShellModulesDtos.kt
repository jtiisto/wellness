package dev.jtiisto.wellness.core.data.shell

import kotlinx.serialization.Serializable

/** Wire entry returned by `GET /api/modules?client=android`. */
@Serializable
data class EnabledModuleDto(
    val id: String,
    val name: String,
    val icon: String,
    val color: String,
)

/** Outcome of reading the cached `shell` / `enabled_modules` entry from Room. */
sealed interface CachedModulesRead {
    data class Hit(val ids: List<String>) : CachedModulesRead
    data object AbsentOrCorrupt : CachedModulesRead
    data object ReadFailed : CachedModulesRead
}

/** Validated live `/api/modules?client=android` response before Room persistence. */
data class FetchedModulesPayload(
    val ids: List<String>,
    val rawJson: String,
)

/**
 * Snapshot of the navigation shell's module list.
 *
 * [isAuthoritative] is `false` only during the fail-safe `[Tools]` fallback when
 * Room timed out (`2s`) or threw a transient read error before either Room or
 * `/api/modules?client=android` has resolved. While `false`, the shell renders
 * a standalone selected `[Tools]` screen without mutating or purging the
 * retained `NavController`'s restored backstacks.
 */
data class ShellModulesState(
    val ids: List<String>,
    val isAuthoritative: Boolean,
)
