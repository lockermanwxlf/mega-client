package dev.megaclient.crypto

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * An encrypted file that can be written in any order and read from any position, so a download
 * can arrive over several streams at once and a video can seek without decrypting from the start.
 *
 * Layout: a 32-byte header (magic, segment size, plaintext length, random salt), then each
 * [SEGMENT] bytes of plaintext as AES-256-GCM ciphertext plus its 16-byte tag. Each file has its
 * own key, derived from the storage key and the salt; a segment's nonce is its index, so segments
 * can't be moved, and the header is authenticated with every segment, so the length can't be
 * changed. Nothing about the content is visible but its approximate size.
 */
object SegmentedFile {
    const val SEGMENT = 64 * 1024
    private const val TAG_BYTES = 16
    private const val HEADER = 32
    private val MAGIC = byteArrayOf('M'.code.toByte(), 'C'.code.toByte(), 'S'.code.toByte(), '1'.code.toByte())

    fun segmentCount(length: Long): Long = (length + SEGMENT - 1) / SEGMENT

    /** Size on disk of a file holding [length] bytes. */
    fun encryptedSize(length: Long): Long = HEADER + length + segmentCount(length) * TAG_BYTES

    /** Starts a new file for [length] bytes of plaintext, replacing any file at [file]. */
    fun create(file: File, key: ByteArray, length: Long): Writer {
        val salt = ByteArray(16).also(SecureRandom()::nextBytes)
        val header = ByteBuffer.allocate(HEADER).put(MAGIC).putInt(SEGMENT).putLong(length).put(salt).put(ByteArray(0)).array()
        file.parentFile?.mkdirs()
        val raf = RandomAccessFile(file, "rw")
        raf.setLength(0)
        raf.write(header)
        return Writer(raf, fileKey(key, salt), header, length)
    }

    /** Continues writing a file made by [create], e.g. after the app restarted mid-download. */
    fun reopen(file: File, key: ByteArray): Writer {
        val raf = RandomAccessFile(file, "rw")
        try {
            val header = ByteArray(HEADER).also { raf.readFully(it) }
            val (length, salt) = parseHeader(header)
            return Writer(raf, fileKey(key, salt), header, length)
        } catch (e: Exception) {
            raf.close()
            throw e
        }
    }

    fun open(file: File, key: ByteArray): Reader {
        val raf = RandomAccessFile(file, "r")
        val header = ByteArray(HEADER).also { raf.readFully(it) }
        val (length, salt) = parseHeader(header)
        if (raf.length() < encryptedSize(length)) {
            raf.close()
            throw IOException("Encrypted file is incomplete")
        }
        return Reader(raf, fileKey(key, salt), header, length)
    }

    private fun parseHeader(header: ByteArray): Pair<Long, ByteArray> {
        val buffer = ByteBuffer.wrap(header)
        val magic = ByteArray(4).also(buffer::get)
        if (!magic.contentEquals(MAGIC)) throw IOException("Not an encrypted file")
        if (buffer.int != SEGMENT) throw IOException("Unsupported segment size")
        val length = buffer.long
        val salt = ByteArray(16).also(buffer::get)
        return length to salt
    }

    private fun fileKey(key: ByteArray, salt: ByteArray) =
        SecretKeySpec(Hkdf.derive(key, salt, "segmented file".toByteArray()), "AES")

    private fun nonce(index: Long) = ByteBuffer.allocate(12).putInt(0).putLong(index).array()

    private fun offsetOf(index: Long) = HEADER + index * (SEGMENT + TAG_BYTES)

    // A Cipher isn't thread-safe; each thread doing segments gets its own.
    private val ciphers = ThreadLocal.withInitial { Cipher.getInstance("AES/GCM/NoPadding") }

    class Writer internal constructor(
        private val raf: RandomAccessFile,
        private val key: SecretKeySpec,
        private val header: ByteArray,
        val length: Long,
    ) : AutoCloseable {
        private val channel: FileChannel = raf.channel

        /**
         * Writes segment [index] from [plain] ([size] bytes from [offset]). Every segment but the
         * last must be exactly [SEGMENT] bytes. Safe to call from several threads for different
         * segments.
         */
        fun writeSegment(index: Long, plain: ByteArray, size: Int, offset: Int = 0) {
            require(size == segmentSize(index)) { "Segment $index has $size bytes, expected ${segmentSize(index)}" }
            val cipher = ciphers.get()!!
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, nonce(index)))
            cipher.updateAAD(header)
            val sealed = cipher.doFinal(plain, offset, size)
            val buffer = ByteBuffer.wrap(sealed)
            var at = offsetOf(index)
            while (buffer.hasRemaining()) at += channel.write(buffer, at)
        }

        /** Plaintext bytes in segment [index]: [SEGMENT], or fewer for the last. */
        fun segmentSize(index: Long): Int = minOf(SEGMENT.toLong(), length - index * SEGMENT).toInt()

        /**
         * Whether segment [index] has been written: its tag is on disk. A segment never written
         * reads as zeros (or past the end), and a real tag is never all zeros.
         */
        fun hasSegment(index: Long): Boolean {
            val tag = ByteBuffer.allocate(TAG_BYTES)
            var at = offsetOf(index) + segmentSize(index)
            while (tag.hasRemaining()) {
                val n = channel.read(tag, at)
                if (n < 0) return false
                at += n
            }
            return tag.array().any { it != 0.toByte() }
        }

        /** Whether every segment has been written. Reads each segment's tag. */
        fun isWhole(): Boolean = (0 until segmentCount(length)).all { hasSegment(it) }

        /** Makes everything written so far durable. */
        fun sync() = channel.force(false)

        override fun close() = raf.close()
    }

    class Reader internal constructor(
        private val raf: RandomAccessFile,
        private val key: SecretKeySpec,
        private val header: ByteArray,
        val length: Long,
    ) : AutoCloseable {
        private val channel: FileChannel = raf.channel
        private var cachedIndex = -1L
        private val plain = ByteArray(SEGMENT)
        private var plainSize = 0
        private val sealed = ByteArray(SEGMENT + TAG_BYTES)

        /** Reads up to [size] bytes at [position]; -1 at the end. Not thread-safe. */
        @Synchronized
        fun read(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position >= length) return -1
            val index = position / SEGMENT
            if (index != cachedIndex) load(index)
            val within = (position - index * SEGMENT).toInt()
            val n = minOf(size, plainSize - within)
            System.arraycopy(plain, within, buffer, offset, n)
            return n
        }

        private fun load(index: Long) {
            val size = minOf(SEGMENT.toLong(), length - index * SEGMENT).toInt()
            val bytes = ByteBuffer.wrap(sealed, 0, size + TAG_BYTES)
            var at = offsetOf(index)
            while (bytes.hasRemaining()) {
                val n = channel.read(bytes, at)
                if (n < 0) throw IOException("Encrypted file is truncated")
                at += n
            }
            val cipher = ciphers.get()!!
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, nonce(index)))
            cipher.updateAAD(header)
            plainSize = try {
                cipher.doFinal(sealed, 0, size + TAG_BYTES, plain, 0)
            } catch (e: AEADBadTagException) {
                cachedIndex = -1
                throw IOException("Encrypted file is damaged or the key is wrong", e)
            }
            cachedIndex = index
        }

        /** The whole file from [start], as a stream. */
        fun stream(start: Long = 0): InputStream = object : InputStream() {
            private var position = start

            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                val n = this@Reader.read(position, b, off, len)
                if (n > 0) position += n
                return n
            }

            override fun skip(n: Long): Long {
                val skipped = minOf(n, length - position).coerceAtLeast(0)
                position += skipped
                return skipped
            }

            override fun available(): Int = minOf(Int.MAX_VALUE.toLong(), length - position).toInt()

            override fun close() = this@Reader.close()
        }

        fun readAll(): ByteArray {
            require(length <= Int.MAX_VALUE) { "File too large to read at once" }
            val out = ByteArray(length.toInt())
            var at = 0
            while (at < out.size) {
                val n = read(at.toLong(), out, at, out.size - at)
                if (n < 0) break
                at += n
            }
            return out
        }

        override fun close() = raf.close()
    }

    /**
     * Encrypts a whole small file at once (index, thumbnails); see [readSmall]. It replaces any
     * earlier copy in one step. With [sync] false it isn't forced to disk before returning.
     */
    fun writeSmall(file: File, key: ByteArray, data: ByteArray, sync: Boolean = true) {
        val temp = File(file.parentFile, file.name + ".tmp")
        create(temp, key, data.size.toLong()).use { writer ->
            var index = 0L
            var at = 0
            while (at < data.size) {
                val n = minOf(SEGMENT, data.size - at)
                writer.writeSegment(index++, data, n, at)
                at += n
            }
            if (sync) writer.sync()
        }
        if (!temp.renameTo(file)) throw IOException("Couldn't save ${file.name}")
    }

    fun readSmall(file: File, key: ByteArray): ByteArray = open(file, key).use { it.readAll() }
}
