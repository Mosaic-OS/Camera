package app.grapheneos.camera.receive

import app.grapheneos.camera.receive.raptorq.RaptorQDecoder
import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Inflater

class ReceiveSession(
    private val solver: Executor,
    private val onState: (State) -> Unit,
    private val onFile: (ReceivedFile) -> Unit
) {
    data class CaptureStats(
        val width: Int = 0,
        val height: Int = 0,
        val cameraFps: Float = 0f,
        val decodesPerSecond: Float = 0f,
        val decodeMillis: Float = 0f,
        val codesPerCapture: Float = 0f,
        val workers: Int = 0,
        val skipped: Float = 0f
    )

    data class Completion(
        val fileName: String,
        val size: Int,
        val seconds: Double,
        val catchRate: Double
    )

    class ReceivedFile(val fileName: String, val bytes: ByteArray)

    data class Announcement(val fileName: String, val size: Int)

    data class State(
        val streamId: Int = -1,
        val blockCount: Int = 0,
        val fileName: String? = null,
        val originalSize: Int = 0,
        val compressed: Boolean = false,
        val codesNew: Long = 0,
        val codesRepeated: Long = 0,
        val bytesPerSecond: Double = 0.0,
        val solving: Boolean = false,
        val capture: CaptureStats = CaptureStats(),
        val done: Completion? = null,
        val error: Error? = null,
        val announced: Announcement? = null
    ) {
        val progress: Float
            get() = when {
                done != null -> 1f
                blockCount <= 0 -> 0f
                else -> (codesNew.toFloat() / blockCount).coerceAtMost(0.99f)
            }

        val hasStream: Boolean get() = blockCount > 0
    }

    enum class Error {
        MALFORMED_HEADER, CHECKSUM_MISMATCH, DECOMPRESSION_FAILED, DECODING_FAILED
    }

    private val lock = Any()
    private val deliveries = ArrayDeque<() -> Unit>()
    private var delivering = false
    private var closed = false
    private var decoder: RaptorQDecoder? = null
    private var header: Frame.Header? = null
    private var streamId = -1
    private var blockCount = 0
    private var blockSize = 0
    private var startedAtNanos = 0L
    private var codesNew = 0L
    private var codesRepeated = 0L
    private var solved: ByteArray? = null
    private var solving = false
    private var finalizing = false
    private var nextAttemptAt = 0
    private var generation = 0L
    private var capture = CaptureStats()
    private var done: Completion? = null
    private var error: Error? = null
    private var failedStream = -1
    private var announced: Announcement? = null
    private var lastPublishNanos = 0L
    private var urgent = false
    private var minEsi = Int.MAX_VALUE
    private var maxEsi = -1

    fun submit(codes: List<ByteArray>) = change {
        for (code in codes) {
            if (done != null) break
            accept(code)
        }
    }

    fun reportCapture(stats: CaptureStats) = change { capture = stats }

    fun reset() = change {
        dropStream()
        done = null
        error = null
        announced = null
        urgent = true
    }

    fun close() {
        synchronized(lock) {
            closed = true
            dropStream()
            deliveries.clear()
        }
        (solver as? ExecutorService)?.shutdownNow()
    }

    private fun change(action: () -> Unit) {
        synchronized(lock) {
            if (closed) return
            try {
                action()
            } catch (_: OutOfMemoryError) {
                fail(Error.DECODING_FAILED)
            }
            publish()
        }
        drain()
    }

    // The queue preserves event order without holding the session lock across client callbacks.
    private fun drain() {
        synchronized(lock) {
            if (delivering) return
            delivering = true
        }
        try {
            while (true) {
                val delivery = synchronized(lock) {
                    if (deliveries.isEmpty()) {
                        delivering = false
                        return
                    }
                    deliveries.removeFirst()
                }
                delivery()
            }
        } catch (failure: Throwable) {
            synchronized(lock) { delivering = false }
            throw failure
        }
    }

    private fun dropStream() {
        decoder = null
        header = null
        streamId = -1
        blockCount = 0
        blockSize = 0
        startedAtNanos = 0L
        codesNew = 0
        codesRepeated = 0
        solved = null
        solving = false
        finalizing = false
        nextAttemptAt = 0
        generation++
        minEsi = Int.MAX_VALUE
        maxEsi = -1
    }

    private fun fail(reason: Error) {
        failedStream = streamId
        dropStream()
        error = reason
        urgent = true
    }

    private fun validStream(count: Int, size: Int): Boolean =
        count in 1..RaptorQDecoder.MAX_SOURCE_SYMBOLS && size >= 1 &&
            count.toLong() * size <= MAX_FILE_BYTES.toLong() + size

    private fun validHeader(meta: Frame.Header): Boolean =
        validStream(meta.blockCount, meta.blockSize) &&
            meta.payloadSize.toLong() in 1..meta.blockCount.toLong() * meta.blockSize &&
            meta.originalSize in 1..MAX_FILE_BYTES &&
            (meta.isDeflated || meta.originalSize == meta.payloadSize)

    private fun accept(code: ByteArray) {
        when (val frame = FrameCodec.parse(code) ?: return) {
            is Frame.Header -> {
                if (frame.streamId == Protocol.ANNOUNCE_STREAM_ID) {
                    announce(frame)
                    return
                }
                val matches = frame.streamId != streamId ||
                    (frame.blockCount == blockCount && frame.blockSize == blockSize)
                if (!validHeader(frame) || !matches) {
                    if (frame.streamId == streamId && solved != null) fail(Error.MALFORMED_HEADER)
                    return
                }
                if (!adoptStream(frame.streamId, frame.blockCount, frame.blockSize)) return
                if (header != null || finalizing) return
                header = frame.copy(fileName = sanitize(frame.fileName))
                urgent = true
                finishIfReady()
            }

            is Frame.Data -> {
                if (frame.esi < 0 || frame.streamId == Protocol.ANNOUNCE_STREAM_ID) return
                if (!adoptStream(frame.streamId, frame.blockCount, frame.blockSize)) return
                if (solved != null || finalizing) return
                val active = decoder ?: return
                if (startedAtNanos == 0L) startedAtNanos = System.nanoTime()
                minEsi = minOf(minEsi, frame.esi)
                maxEsi = maxOf(maxEsi, frame.esi)
                if (active.contains(frame.esi)) {
                    codesRepeated++
                    return
                }
                if (active.receivedCount >= blockCount + MAX_SPARE_SYMBOLS) return
                if (!active.add(frame.esi, frame.payload, frame.payloadOffset)) return
                codesNew++
                startSolveIfReady()
            }
        }
    }

    private fun announce(frame: Frame.Header) {
        if (streamId != -1 || !validHeader(frame)) return
        val next = Announcement(sanitize(frame.fileName), frame.originalSize)
        if (next == announced) return
        announced = next
        urgent = true
    }

    private fun adoptStream(id: Int, count: Int, size: Int): Boolean {
        if (!validStream(count, size)) return false
        if (streamId != -1 && id != streamId) dropStream()
        if (streamId == -1) {
            decoder = RaptorQDecoder(count, size)
            streamId = id
            blockCount = count
            blockSize = size
            // Resending the same file must not hide why the last attempt failed.
            if (id != failedStream) error = null
            urgent = true
            return true
        }
        return blockCount == count && blockSize == size
    }

    private fun startSolveIfReady() {
        val active = decoder ?: return
        if (solving || solved != null || finalizing) return
        if (active.receivedCount < maxOf(blockCount, nextAttemptAt)) return
        val job = SolveJob(generation, active, active.snapshot())
        solving = true
        urgent = true
        publish()
        deliveries.add { execute(job.ticket) { job.run() } }
    }

    private inner class SolveJob(
        val ticket: Long,
        private var active: RaptorQDecoder?,
        private var snapshot: Map<Int, ByteArray>?
    ) {
        fun run() {
            if (!isCurrent(ticket)) {
                active = null
                snapshot = null
                return
            }
            val used = snapshot!!.size
            var failure: Error? = null
            val result = try {
                decode()
            } catch (_: OutOfMemoryError) {
                failure = Error.DECODING_FAILED
                null
            } catch (_: RuntimeException) {
                failure = Error.DECODING_FAILED
                null
            } finally {
                // No symbol snapshot or decoder may survive into the inflate task.
                active = null
                snapshot = null
            }
            change {
                if (ticket == generation) {
                    solving = false
                    urgent = true
                    when {
                        failure != null -> fail(failure)
                        result == null -> {
                            nextAttemptAt = used + 2
                            if (nextAttemptAt > blockCount + MAX_SPARE_SYMBOLS) {
                                fail(Error.DECODING_FAILED)
                            } else {
                                startSolveIfReady()
                            }
                        }
                        else -> {
                            decoder = null
                            solved = result
                            finishIfReady()
                        }
                    }
                }
            }
        }

        private fun decode(): ByteArray? = active!!.decode(snapshot!!)
    }

    private fun isCurrent(ticket: Long): Boolean = synchronized(lock) {
        !closed && ticket == generation
    }

    private fun execute(ticket: Long, task: () -> Unit) {
        if (!isCurrent(ticket)) return
        try {
            solver.execute(task)
        } catch (_: RejectedExecutionException) {
            change { if (ticket == generation) fail(Error.DECODING_FAILED) }
        } catch (_: OutOfMemoryError) {
            change { if (ticket == generation) fail(Error.DECODING_FAILED) }
        }
    }

    private fun finishIfReady() {
        val blocks = solved ?: return
        val meta = header ?: return
        val ticket = generation
        solved = null
        decoder = null
        finalizing = true
        solving = true
        urgent = true
        deliveries.add { execute(ticket) { finish(ticket, meta, blocks) } }
    }

    private fun finish(ticket: Long, meta: Frame.Header, blocks: ByteArray) {
        if (!isCurrent(ticket)) return
        var failure: Error? = null
        val bytes = try {
            when {
                !validHeader(meta) || meta.payloadSize > blocks.size -> {
                    failure = Error.MALFORMED_HEADER
                    null
                }
                CRC32().apply { update(blocks, 0, meta.payloadSize) }.value.toInt() !=
                    meta.payloadCrc32 -> {
                    failure = Error.CHECKSUM_MISMATCH
                    null
                }
                meta.isDeflated -> inflate(blocks, meta.payloadSize, meta.originalSize).also {
                    if (it == null) failure = Error.DECOMPRESSION_FAILED
                }
                meta.payloadSize == blocks.size -> blocks
                else -> blocks.copyOf(meta.payloadSize)
            }
        } catch (_: OutOfMemoryError) {
            failure = Error.DECOMPRESSION_FAILED
            null
        }
        change {
            if (ticket == generation) {
                if (bytes == null) {
                    fail(failure ?: Error.DECOMPRESSION_FAILED)
                } else {
                    val seconds = if (startedAtNanos == 0L) 0.0 else
                        (System.nanoTime() - startedAtNanos) / 1e9
                    val shown = if (maxEsi < minEsi) 0L else maxEsi.toLong() - minEsi + 1
                    val rate = if (shown == 0L) 0.0 else
                        (codesNew.toDouble() / shown).coerceAtMost(1.0)
                    done = Completion(meta.fileName, bytes.size, seconds, rate)
                    solving = false
                    finalizing = false
                    error = null
                    urgent = true
                    publish()
                    deliveries.add {
                        if (isCurrent(ticket)) onFile(ReceivedFile(meta.fileName, bytes))
                    }
                }
            }
        }
    }

    private fun publish() {
        val now = System.nanoTime()
        if (!urgent && now - lastPublishNanos < PUBLISH_INTERVAL_NANOS) return
        urgent = false
        lastPublishNanos = now
        val elapsed = if (startedAtNanos == 0L) 0.0 else (now - startedAtNanos) / 1e9
        val state = State(
            streamId, blockCount, header?.fileName, header?.originalSize ?: 0,
            header?.isDeflated ?: false, codesNew, codesRepeated,
            if (elapsed > 0.25) codesNew * blockSize / elapsed else 0.0,
            solving, capture, done, error, announced
        )
        deliveries.add { onState(state) }
    }

    private fun inflate(input: ByteArray, length: Int, expected: Int): ByteArray? {
        val inflater = Inflater()
        try {
            inflater.setInput(input, 0, length)
            val out = ByteArray(expected)
            var offset = 0
            while (offset < out.size && !inflater.finished()) {
                val count = inflater.inflate(out, offset, out.size - offset)
                if (count == 0) return null
                offset += count
            }
            if (offset != expected) return null
            if (!inflater.finished()) {
                if (inflater.inflate(ByteArray(1)) != 0 || !inflater.finished()) return null
            }
            return out
        } catch (_: DataFormatException) {
            return null
        } finally {
            inflater.end()
        }
    }

    companion object {
        const val MAX_FILE_BYTES = 32 * 1024 * 1024
        private const val PUBLISH_INTERVAL_NANOS = 125_000_000L
        private const val MAX_SPARE_SYMBOLS = 256
        private const val ILLEGAL = "\\/:*?\"<>|"

        fun newSolverThread(): ExecutorService = Executors.newSingleThreadExecutor { task ->
            Thread(task, "raptorq-solve").apply { isDaemon = true }
        }

        internal fun sanitize(name: String): String {
            val leaf = name.substringAfterLast('/').substringAfterLast('\\')
            val builder = StringBuilder(leaf.length)
            var index = 0
            while (index < leaf.length) {
                val code = leaf.codePointAt(index)
                val type = Character.getType(code)
                val illegal = Character.isISOControl(code) ||
                    type == Character.FORMAT.toInt() ||
                    type == Character.LINE_SEPARATOR.toInt() ||
                    type == Character.PARAGRAPH_SEPARATOR.toInt() ||
                    type == Character.SURROGATE.toInt() ||
                    (code <= Char.MAX_VALUE.code && ILLEGAL.indexOf(code.toChar()) >= 0)
                if (illegal) builder.append('_') else builder.appendCodePoint(code)
                index += Character.charCount(code)
            }
            val safe = builder.toString().trim { it.isWhitespace() || it == '.' }
            if (safe.length <= 120) return safe
            val dot = safe.lastIndexOf('.')
            val extension = if (dot > 0 && safe.length - dot < 120) safe.substring(dot) else ""
            var end = 120 - extension.length
            if (end > 0 && safe[end - 1].isHighSurrogate()) end--
            return safe.substring(0, end).trimEnd { it.isWhitespace() || it == '.' } + extension
        }
    }
}
