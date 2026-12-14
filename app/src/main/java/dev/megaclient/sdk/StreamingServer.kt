package dev.megaclient.sdk

import java.util.concurrent.ConcurrentHashMap

/**
 * The SDK's local HTTP server, which streams nodes over loopback using the SDK's direct-read
 * path (not the transfer queue). It is started once per session, never per playback.
 */
class StreamingServer(private val sdk: SdkGateway) {
    private val links = ConcurrentHashMap<Long, String>()

    @Volatile
    private var started = false

    suspend fun start() = sdk.read { ensureStarted() }

    suspend fun linkFor(handle: Long): String? = sdk.read { linkBlocking(handle) }

    /** For player loader threads, which may block. Takes the SDK lock only on a cache miss. */
    fun linkBlocking(handle: Long): String? {
        links[handle]?.let { return it }
        ensureStarted()
        val api = sdk.api
        val node = api.getNodeByHandle(handle) ?: return null
        val link = api.httpServerGetLocalLink(node) ?: return null
        links[handle] = link
        return link
    }

    @Synchronized
    private fun ensureStarted() {
        if (started && sdk.api.httpServerIsRunning() != 0) return
        started = sdk.api.httpServerStart(true, PORT)
    }

    @Synchronized
    fun stop() {
        if (started) sdk.api.httpServerStop()
        started = false
        links.clear()
    }

    private companion object {
        const val PORT = 4443
    }
}
