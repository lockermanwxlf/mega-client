package dev.megaclient.sdk

import android.os.SystemClock
import dev.megaclient.settings.MediaPolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File

/**
 * Every preview fetch goes through here, so they share one speed limit and the ones the user is
 * looking at go first. Screens say which previews they'd like with [want]; a lower priority
 * number is fetched sooner, and within an owner's list, earlier handles first. Previews don't
 * count toward transfer quota (measured), but they do use data, hence the limit.
 */
class PreviewQueue(
    private val previews: NodeAttributeLoader,
    private val policy: StateFlow<MediaPolicy>,
    scope: CoroutineScope,
    /** Suspends until the account's nodes are loaded; before then every fetch would fail. */
    private val awaitReady: suspend () -> Unit,
) {
    private class Wish(val priority: Int, val handles: List<Long>)

    private val lock = Any()
    private val wishes = LinkedHashMap<Any, Wish>()
    private val inFlight = HashSet<Long>()
    // Nodes without a preview, or whose fetch failed; not retried until the network changes.
    private val failed = HashSet<Long>()
    private val waiters = HashMap<Long, MutableList<CompletableDeferred<dev.megaclient.crypto.SealedFile?>>>()
    private val poke = Channel<Unit>(Channel.CONFLATED)

    // Token bucket: when the next fetch may start. Each fetch pushes it back by its size divided
    // by the speed limit, so the average stays under the limit with a short burst allowed.
    private var readyAt = 0L

    init {
        scope.launch {
            var last = policy.value
            policy.collect {
                if (it != last) synchronized(lock) { failed.clear() }
                last = it
                poke.trySend(Unit)
            }
        }
        repeat(WORKERS) { scope.launch { work() } }
    }

    fun cached(handle: Long): dev.megaclient.crypto.SealedFile? = previews.cached(handle)

    /** Replaces what [owner] wants fetched. */
    fun want(owner: Any, priority: Int, handles: List<Long>) {
        synchronized(lock) { wishes[owner] = Wish(priority, handles) }
        poke.trySend(Unit)
    }

    fun drop(owner: Any) {
        synchronized(lock) { wishes.remove(owner) }
    }

    /**
     * The preview of [handle], fetched ahead of anything wanted at a lower priority. Suspends
     * while previews are turned off; null if the node has none or the fetch failed.
     */
    suspend fun get(handle: Long, priority: Int = NOW): dev.megaclient.crypto.SealedFile? {
        previews.cached(handle)?.let { return it }
        val owner = Any()
        val waiter = CompletableDeferred<dev.megaclient.crypto.SealedFile?>()
        synchronized(lock) {
            if (handle in failed) return null
            waiters.getOrPut(handle) { mutableListOf() } += waiter
            wishes[owner] = Wish(priority, listOf(handle))
        }
        poke.trySend(Unit)
        try {
            return waiter.await()
        } finally {
            synchronized(lock) {
                wishes.remove(owner)
                waiters[handle]?.remove(waiter)
            }
        }
    }

    /** Forgets failures, for after the cache is cleared or the user retries. */
    fun reset() {
        synchronized(lock) { failed.clear() }
        poke.trySend(Unit)
    }

    private suspend fun work() {
        while (true) {
            val current = policy.value
            val next = if (current.previews) take() else null
            if (next == null) {
                poke.receive()
                continue
            }
            // Let an idle worker look for the next one.
            poke.trySend(Unit)
            try {
                awaitReady()
                pace(current.previewSpeedLimit)
                val file = runCatching { previews.get(next) }.getOrNull()
                if (current.previewSpeedLimit > 0 && file != null) charge(file.file.length(), current.previewSpeedLimit)
                val done = synchronized(lock) {
                    if (file == null) failed += next
                    waiters.remove(next).orEmpty()
                }
                done.forEach { it.complete(file) }
            } finally {
                synchronized(lock) { inFlight -= next }
            }
            // Another worker may be waiting for work this one skipped over.
            poke.trySend(Unit)
        }
    }

    /** The most wanted handle that isn't cached, failed or being fetched; marks it in flight. */
    private fun take(): Long? = synchronized(lock) {
        for (wish in wishes.values.sortedBy { it.priority }) {
            for (handle in wish.handles) {
                if (handle in inFlight || handle in failed) continue
                if (previews.cached(handle) != null) {
                    waiters.remove(handle)?.forEach { it.complete(previews.cached(handle)) }
                    continue
                }
                inFlight += handle
                return handle
            }
        }
        null
    }

    private suspend fun pace(limit: Long) {
        if (limit <= 0) return
        val wait = synchronized(lock) { readyAt } - SystemClock.elapsedRealtime()
        if (wait > 0) delay(wait)
    }

    private fun charge(bytes: Long, limit: Long) = synchronized(lock) {
        val now = SystemClock.elapsedRealtime()
        readyAt = maxOf(readyAt, now - BURST_MS) + bytes * 1000 / limit
    }

    companion object {
        /** The photo on screen. */
        const val NOW = 0
        /** Photos a swipe or two away in the viewer. */
        const val NEAR = 1
        /** Photos in a list on screen. */
        const val LIST = 2

        private const val WORKERS = 2
        private const val BURST_MS = 1000L
    }
}
