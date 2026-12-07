package dev.jtiisto.wellness.core.data.sync

import kotlinx.coroutines.CompletableDeferred

/**
 * Thrown when a write or guarded mutation dispatch is attempted after the
 * session has closed. Not a failure to recover from: the process is on its way
 * out.
 */
class ServerSessionClosedException : IllegalStateException("the server session is closed")

/**
 * A one-way latch, **dispatch ticket fence**, and **writer lease**, process-wide,
 * guarding server-scoped mutation dispatches and Room writes across a server
 * switch.
 *
 * All acquisitions ([withDispatchTicket] and [withWriteLease]) share the same
 * [lock] and [open] flag:
 * - [markClosed] atomically flips `open = false` under [lock], refusing every
 *   subsequent dispatch ticket and Room write lease before the switch cancels
 *   feature scopes.
 * - [awaitDispatchesDrained] waits for any HTTP mutation that entered
 *   [withDispatchTicket] prior to [markClosed] to unwind after cancellation.
 * - [close] refuses new leases and waits for every outstanding Room write lease
 *   to finish before the wipe transaction opens.
 */
class ServerSessionGate {

    private val lock = Any()
    private var open = true
    private var outstanding = 0
    private var drained: CompletableDeferred<Unit>? = null
    private var inFlightDispatches = 0
    private var dispatchesDrained: CompletableDeferred<Unit>? = null

    val isOpen: Boolean get() = synchronized(lock) { open }

    /** Outstanding Room write leases. Diagnostics and tests only. */
    val leaseCount: Int get() = synchronized(lock) { outstanding }

    /** In-flight HTTP mutation dispatches. Diagnostics and tests only. */
    val dispatchCount: Int get() = synchronized(lock) { inFlightDispatches }

    /**
     * Atomically mark the session closed without waiting yet, so no new
     * [withDispatchTicket] or [withWriteLease] can be acquired while feature
     * scopes are being cancelled.
     */
    fun markClosed() {
        synchronized(lock) {
            open = false
        }
    }

    /**
     * Run [block] as the holder of a server mutation dispatch ticket.
     *
     * Throws [ServerSessionClosedException] if [markClosed] or [close] has
     * already begun; otherwise holds [awaitDispatchesDrained] until [block]
     * returns or unwinds from cancellation.
     */
    suspend fun <T> withDispatchTicket(block: suspend () -> T): T {
        acquireDispatch()
        try {
            return block()
        } finally {
            releaseDispatch()
        }
    }

    /**
     * Terminal and idempotent for dispatch tickets: marks the gate closed and
     * suspends until all already-admitted [withDispatchTicket] calls unwind.
     */
    suspend fun awaitDispatchesDrained() {
        val waiter = synchronized(lock) {
            open = false
            when {
                inFlightDispatches == 0 -> null
                else -> dispatchesDrained ?: CompletableDeferred<Unit>().also { dispatchesDrained = it }
            }
        }
        waiter?.await()
    }

    /**
     * Run [block] as the holder of a Room write lease.
     *
     * The lease has to be taken **before** the first suspension point of the
     * write it protects — including any read the write depends on, such as
     * `clientId()`.
     */
    suspend fun <T> withWriteLease(block: suspend () -> T): T {
        acquire()
        try {
            return block()
        } finally {
            release()
        }
    }

    /** Terminal and idempotent, and it does not return until the writers have. */
    suspend fun close() {
        val waiter = synchronized(lock) {
            open = false
            when {
                outstanding == 0 -> null
                else -> drained ?: CompletableDeferred<Unit>().also { drained = it }
            }
        }
        waiter?.await()
    }

    private fun acquire() {
        synchronized(lock) {
            if (!open) throw ServerSessionClosedException()
            outstanding++
        }
    }

    private fun release() {
        val finished = synchronized(lock) {
            outstanding--
            if (outstanding == 0) drained else null
        }
        finished?.complete(Unit)
    }

    private fun acquireDispatch() {
        synchronized(lock) {
            if (!open) throw ServerSessionClosedException()
            inFlightDispatches++
        }
    }

    private fun releaseDispatch() {
        val finished = synchronized(lock) {
            inFlightDispatches--
            if (inFlightDispatches == 0) dispatchesDrained else null
        }
        finished?.complete(Unit)
    }
}
