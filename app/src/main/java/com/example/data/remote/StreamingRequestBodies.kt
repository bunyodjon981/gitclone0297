package com.example.data.remote

import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.IOException
import java.io.InputStream

object StreamingBase64Encoder {
    private val JSON_PREFIX = """{"encoding":"base64","content":"""".toByteArray(Charsets.UTF_8)
    private val JSON_SUFFIX = """"}""".toByteArray(Charsets.UTF_8)

    private val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toByteArray(Charsets.US_ASCII)

    fun exactEncodedLength(rawLength: Long): Long {
        if (rawLength <= 0L) return 0L
        return ((rawLength + 2L) / 3L) * 4L
    }

    fun exactBlobJsonLength(rawLength: Long): Long {
        return JSON_PREFIX.size.toLong() + exactEncodedLength(rawLength) + JSON_SUFFIX.size.toLong()
    }

    /**
     * Streams RFC-4648 Base64 (no line wraps) from [input] into [writeChunk]
     * using only a constant 12 KB input buffer and 16 KB output buffer.
     * Safe for multi-hundred-MB files on low-memory Android devices.
     */
    fun encodeStream(
        input: InputStream,
        onRawBytesRead: ((Long) -> Unit)? = null,
        writeChunk: (ByteArray, Int) -> Unit
    ) {
        val inBuf = ByteArray(12 * 1024) // exact multiple of 3 (12288)
        val outBuf = ByteArray(16 * 1024) // exact multiple of 4 (16384)
        var pending = 0
        var totalRead = 0L

        while (true) {
            val read = input.read(inBuf, pending, inBuf.size - pending)
            if (read == -1) {
                break
            }
            if (read == 0) continue
            pending += read
            totalRead += read
            onRawBytesRead?.invoke(read.toLong())

            val fullTriplesLen = (pending / 3) * 3
            if (fullTriplesLen > 0) {
                val encodedLen = encodeTriples(inBuf, 0, fullTriplesLen, outBuf)
                writeChunk(outBuf, encodedLen)
                val remainder = pending - fullTriplesLen
                if (remainder > 0) {
                    System.arraycopy(inBuf, fullTriplesLen, inBuf, 0, remainder)
                }
                pending = remainder
            }
        }

        if (pending > 0) {
            val encodedLen = encodeTail(inBuf, pending, outBuf)
            writeChunk(outBuf, encodedLen)
        }
    }

    fun writeBlobJson(
        input: InputStream,
        sink: BufferedSink,
        onRawBytesRead: ((Long) -> Unit)? = null
    ) {
        sink.write(JSON_PREFIX)
        encodeStream(
            input = input,
            onRawBytesRead = onRawBytesRead,
            writeChunk = { buf, len -> sink.write(buf, 0, len) }
        )
        sink.write(JSON_SUFFIX)
    }

    private fun encodeTriples(src: ByteArray, offset: Int, length: Int, dst: ByteArray): Int {
        var i = offset
        val end = offset + length
        var o = 0
        while (i < end) {
            val b0 = src[i++].toInt() and 0xFF
            val b1 = src[i++].toInt() and 0xFF
            val b2 = src[i++].toInt() and 0xFF
            val triple = (b0 shl 16) or (b1 shl 8) or b2
            dst[o++] = ALPHABET[(triple ushr 18) and 0x3F]
            dst[o++] = ALPHABET[(triple ushr 12) and 0x3F]
            dst[o++] = ALPHABET[(triple ushr 6) and 0x3F]
            dst[o++] = ALPHABET[triple and 0x3F]
        }
        return o
    }

    private fun encodeTail(src: ByteArray, remaining: Int, dst: ByteArray): Int {
        return when (remaining) {
            1 -> {
                val b0 = src[0].toInt() and 0xFF
                dst[0] = ALPHABET[(b0 ushr 2) and 0x3F]
                dst[1] = ALPHABET[(b0 shl 4) and 0x3F]
                dst[2] = '='.code.toByte()
                dst[3] = '='.code.toByte()
                4
            }
            2 -> {
                val b0 = src[0].toInt() and 0xFF
                val b1 = src[1].toInt() and 0xFF
                dst[0] = ALPHABET[(b0 ushr 2) and 0x3F]
                dst[1] = ALPHABET[((b0 shl 4) or (b1 ushr 4)) and 0x3F]
                dst[2] = ALPHABET[(b1 shl 2) and 0x3F]
                dst[3] = '='.code.toByte()
                4
            }
            else -> 0
        }
    }
}

/**
 * Streams a GitHub Git Blob JSON request straight from disk/SAF URI without buffering in RAM.
 */
class StreamingGitBlobRequestBody(
    private val rawSizeBytes: Long,
    private val openStream: () -> InputStream,
    private val onProgressDelta: ((Long) -> Unit)? = null
) : RequestBody() {
    override fun contentType(): MediaType = "application/json; charset=utf-8".toMediaType()

    override fun contentLength(): Long {
        return if (rawSizeBytes >= 0L) {
            StreamingBase64Encoder.exactBlobJsonLength(rawSizeBytes)
        } else {
            -1L
        }
    }

    override fun writeTo(sink: BufferedSink) {
        var bytesThisAttempt = 0L
        openStream().use { input ->
            StreamingBase64Encoder.writeBlobJson(
                input = input,
                sink = sink,
                onRawBytesRead = { delta ->
                    bytesThisAttempt += delta
                    onProgressDelta?.invoke(delta)
                }
            )
        }
    }
}

/**
 * Streams raw binary bytes (or a specific byte slice for multi-GB auto-splitting)
 * straight to GitHub Releases `uploads.github.com` with constant 64 KB memory usage.
 */
class StreamingBinarySliceRequestBody(
    private val mediaTypeString: String = "application/octet-stream",
    private val offsetBytes: Long = 0L,
    private val sliceLengthBytes: Long,
    private val openStream: () -> InputStream,
    private val onProgressBytes: ((Long) -> Unit)? = null
) : RequestBody() {
    override fun contentType(): MediaType = mediaTypeString.toMediaType()

    override fun contentLength(): Long = sliceLengthBytes

    override fun writeTo(sink: BufferedSink) {
        val buf = ByteArray(64 * 1024)
        openStream().use { input ->
            skipFully(input, offsetBytes)
            var remaining = sliceLengthBytes
            var written = 0L
            while (remaining > 0L) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val read = input.read(buf, 0, toRead)
                if (read == -1) break
                sink.write(buf, 0, read)
                remaining -= read
                written += read
                onProgressBytes?.invoke(written)
            }
        }
    }

    private fun skipFully(input: InputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        val discard = ByteArray(32 * 1024)
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val read = input.read(discard, 0, minOf(discard.size.toLong(), remaining).toInt())
                if (read == -1) {
                    throw IOException("Fayl kutilganidan qisqaroq (skip error).")
                }
                remaining -= read
            }
        }
    }
}
