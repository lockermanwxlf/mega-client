package dev.megaclient.privatefiles

import android.util.Log
import dev.megaclient.crypto.SegmentedFile
import kotlinx.coroutines.delay
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Writes downloads into private storage, encrypted as their bytes arrive, so a file is never on
 * the device unencrypted.
 *
 * Downloads from MEGA go through the SDK's transfer queue like any other download (parallel
 * connections, retries, speed limit, the file's MAC check), with [PrivateFiles.sinkFolder] as the
 * target: the SDK hands each block it would write to [write] instead (see the download-sink SDK
 * patch), and reports the end through [finish].
 *
 * Blocks don't line up with the 64 KB segments the file is encrypted in. A segment is encrypted
 * once all its bytes are in; until then its bytes wait in memory, and in an encrypted side file
 * so they survive the app being stopped. The SDK resumes from what it was given, so everything it
 * was given has to be kept before [write] returns.
 */
class PrivateSink(private val files: PrivateFiles) {

    /** A download being written. Used under its own lock. */
    private class Open(val writer: SegmentedFile.Writer, val partialFile: File, val partialKey: ByteArray) {
        /** Segments with only some bytes in, by index. */
        val partials = HashMap<Long, Partial>()
    }

    /** Part of segment: its bytes so far and which ranges of it they cover. */
    private class Partial(val bytes: ByteArray) {
        /** Covered ranges, sorted, as [start, end) pairs that don't touch. */
        val ranges = ArrayList<IntArray>()

        fun cover(start: Int, end: Int) {
            var s = start
            var e = end
            val kept = ArrayList<IntArray>(ranges.size + 1)
            for (r in ranges) {
                if (r[1] < s || r[0] > e) kept += r else {
                    s = minOf(s, r[0])
                    e = maxOf(e, r[1])
                }
            }
            kept += intArrayOf(s, e)
            kept.sortBy { it[0] }
            ranges.clear()
            ranges += kept
        }

        val full get() = ranges.size == 1 && ranges[0][0] == 0 && ranges[0][1] == bytes.size
    }

    private val open = ConcurrentHashMap<String, Open>()

    /**
     * Stores [data] at [position] in [id]'s file, or with [position] -1 starts the file over.
     * Called on the SDK thread. False fails the download.
     */
    fun write(id: String, position: Long, data: ByteArray): Boolean = try {
        if (position < 0) {
            restart(id)
        } else {
            val sink = open[id] ?: openSink(id)
            synchronized(sink) { put(sink, position, data) }
        }
        true
    } catch (e: Exception) {
        Log.e(TAG, "Storing a private download failed", e)
        false
    }

    /**
     * Ends [id]'s download: when [ok], checks every segment is written and moves the file into
     * place; otherwise deletes it. Returns whether it's stored.
     */
    fun finish(id: String, ok: Boolean): Boolean {
        val sink = open.remove(id)
        if (!ok) {
            sink?.let { synchronized(it) { runCatching { it.writer.close() } } }
            files.delete(listOf(id))
            return false
        }
        return try {
            val done = sink ?: openSink(id).also { open.remove(id) }
            synchronized(done) {
                done.writer.use { writer ->
                    // Leftover pieces are only of segments that were also written whole.
                    if (!writer.isWhole()) throw IOException("Part of $id is missing")
                    writer.sync()
                }
            }
            files.completed(id)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Finishing a private download failed", e)
            files.delete(listOf(id))
            false
        }
    }

    /** Copies [input] (a copy already on the device) into [entry]'s file. False if cancelled. */
    suspend fun copy(entry: PrivateEntry, input: InputStream, control: Control): Boolean = try {
        copyIn(entry, input, control)
    } catch (e: Exception) {
        finish(entry.id, false)
        throw e
    }

    private suspend fun copyIn(entry: PrivateEntry, input: InputStream, control: Control): Boolean {
        restart(entry.id)
        val sink = open[entry.id] ?: openSink(entry.id)
        val buffer = ByteArray(SegmentedFile.SEGMENT)
        var done = 0L
        input.use { stream ->
            while (done < entry.size) {
                if (control.cancelled) {
                    finish(entry.id, false)
                    return false
                }
                while (control.paused && !control.cancelled) delay(PAUSE_POLL_MS)
                val want = minOf(SegmentedFile.SEGMENT.toLong(), entry.size - done).toInt()
                var filled = 0
                while (filled < want) {
                    val n = stream.read(buffer, filled, want - filled)
                    if (n < 0) throw IOException("The copy on the device ended early")
                    filled += n
                }
                synchronized(sink) { sink.writer.writeSegment(done / SegmentedFile.SEGMENT, buffer, filled) }
                done += filled
                control.progress(done)
            }
        }
        if (!finish(entry.id, true)) throw IOException("Couldn't store ${entry.name}")
        return true
    }

    /** What a copy is told by the transfer engine: whether to stop or wait, and where it's got to. */
    interface Control {
        val cancelled: Boolean
        val paused: Boolean
        fun progress(doneBytes: Long)
    }

    /** Starts [id]'s file over: nothing of the old one is kept or written to again. */
    private fun restart(id: String) {
        open.remove(id)?.let { synchronized(it) { runCatching { it.writer.close() } } }
        files.sinkFile(id).delete()
        files.partialFile(id).delete()
    }

    /** Opens [id]'s file where it was left (or a new one), with the pieces kept from before. */
    private fun openSink(id: String): Open = synchronized(open) {
        open[id]?.let { return it }
        val entry = files.byId(id) ?: throw IOException("$id isn't in private storage")
        val file = files.sinkFile(id)
        val key = files.key()
        val writer = (if (file.exists()) runCatching { SegmentedFile.reopen(file, key) }.getOrNull() else null)
            ?.takeIf { it.length == entry.size }
            ?: SegmentedFile.create(file, key, entry.size)
        val sink = Open(writer, files.partialFile(id), files.partialKey())
        loadPartials(sink)
        open[id] = sink
        sink
    }

    /** Caller holds [sink]'s lock. */
    private fun put(sink: Open, position: Long, data: ByteArray) {
        val length = sink.writer.length
        if (position + data.size > length) throw IOException("${data.size} bytes at $position is past the end ($length)")
        var at = 0
        var pos = position
        var changed = false
        while (at < data.size) {
            val index = pos / SegmentedFile.SEGMENT
            val size = sink.writer.segmentSize(index)
            val within = (pos - index * SegmentedFile.SEGMENT).toInt()
            val n = minOf(size - within, data.size - at)
            if (within == 0 && n == size) {
                sink.writer.writeSegment(index, data, size, at)
                if (sink.partials.remove(index) != null) changed = true
            } else {
                val partial = sink.partials.getOrPut(index) { Partial(ByteArray(size)) }
                System.arraycopy(data, at, partial.bytes, within, n)
                partial.cover(within, within + n)
                if (partial.full) {
                    sink.writer.writeSegment(index, partial.bytes, size)
                    sink.partials.remove(index)
                }
                changed = true
            }
            at += n
            pos += n
        }
        if (changed) savePartials(sink)
    }

    private fun savePartials(sink: Open) {
        if (sink.partials.isEmpty()) {
            sink.partialFile.delete()
            return
        }
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(sink.partials.size)
            for ((index, partial) in sink.partials) {
                out.writeLong(index)
                out.writeInt(partial.bytes.size)
                out.writeInt(partial.ranges.size)
                for (r in partial.ranges) {
                    out.writeInt(r[0])
                    out.writeInt(r[1])
                    out.write(partial.bytes, r[0], r[1] - r[0])
                }
            }
        }
        // Not forced to disk, like the file's own segments: it survives the app stopping.
        SegmentedFile.writeSmall(sink.partialFile, sink.partialKey, bytes.toByteArray(), sync = false)
    }

    private fun loadPartials(sink: Open) {
        if (!sink.partialFile.exists()) return
        try {
            DataInputStream(SegmentedFile.readSmall(sink.partialFile, sink.partialKey).inputStream()).use { input ->
                repeat(input.readInt()) {
                    val index = input.readLong()
                    val partial = Partial(ByteArray(input.readInt()))
                    repeat(input.readInt()) {
                        val start = input.readInt()
                        val end = input.readInt()
                        input.readFully(partial.bytes, start, end - start)
                        partial.cover(start, end)
                    }
                    sink.partials[index] = partial
                }
            }
        } catch (e: Exception) {
            // Whatever is missing shows when the download finishes, which then fails.
            Log.e(TAG, "Kept pieces of a private download can't be read", e)
        }
    }

    private companion object {
        const val TAG = "PrivateSink"
        const val PAUSE_POLL_MS = 500L
    }
}
