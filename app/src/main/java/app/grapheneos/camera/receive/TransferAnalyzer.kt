package app.grapheneos.camera.receive

import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicLong

class FrameReport(val timestampNanos: Long, val meanLuma: Float, val centers: FloatArray)

class TransferAnalyzer(
    private val workers: Int,
    private val client: DecoderClient,
    private val onCodes: (List<ByteArray>) -> Unit,
    private val onStats: (ReceiveSession.CaptureStats) -> Unit,
    private val onFrame: (FrameReport) -> Unit
) : ImageAnalysis.Analyzer {
    private val pool = Executors.newFixedThreadPool(workers) { task ->
        Thread(task, "qr-decode").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY + 1
        }
    }
    private val busy = AtomicIntegerArray(workers)
    @Volatile private var closed = false
    private var windowStart = 0L
    private var framesSeen = 0
    private var framesSkipped = 0
    private val decodes = AtomicInteger(0)
    private val decodeNanos = AtomicLong(0)
    private val codesFound = AtomicInteger(0)

    override fun analyze(image: ImageProxy) {
        if (closed) {
            image.close()
            return
        }
        framesSeen++
        reportStats(image.width, image.height)
        val slot = claimWorker()
        if (slot < 0) {
            framesSkipped++
            image.close()
            return
        }
        try {
            pool.execute { decode(slot, image) }
        } catch (_: RejectedExecutionException) {
            busy.set(slot, 0)
            image.close()
        }
    }

    fun shutdown() {
        closed = true
        pool.shutdown()
    }

    private fun claimWorker(): Int {
        for (index in 0 until workers) {
            if (busy.compareAndSet(index, 0, 1)) return index
        }
        return -1
    }

    private fun decode(slot: Int, image: ImageProxy) {
        try {
            if (closed) return
            val luma = meanLuma(image)
            val started = System.nanoTime()
            val result = client.decode(slot, image) ?: return
            if (closed) return
            decodeNanos.addAndGet(System.nanoTime() - started)
            decodes.incrementAndGet()
            codesFound.addAndGet(result.codes.size)
            onFrame(FrameReport(image.imageInfo.timestamp, luma, result.centers))
            if (result.codes.isNotEmpty()) onCodes(result.codes)
        } catch (_: Exception) {
            // A failed capture is expendable because the sender keeps emitting repair symbols.
        } finally {
            image.close()
            busy.set(slot, 0)
        }
    }

    private fun meanLuma(image: ImageProxy): Float {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val stride = plane.rowStride
        val w = image.width
        val h = image.height
        if (w < 32 || h < 32) return 0f
        var sum = 0L
        var n = 0
        var y = h / 64
        while (y < h) {
            var x = w / 64
            val row = y * stride
            while (x < w) {
                sum += buffer.get(row + x).toInt() and 0xFF
                n++
                x += w / 32
            }
            y += h / 32
        }
        return if (n == 0) 0f else sum.toFloat() / n
    }

    private fun reportStats(width: Int, height: Int) {
        val now = System.nanoTime()
        if (windowStart == 0L) {
            windowStart = now
            framesSeen = 0
            return
        }
        val elapsed = now - windowStart
        if (elapsed < STATS_WINDOW_NANOS) return
        val seconds = elapsed / 1e9f
        val n = decodes.getAndSet(0)
        val nanos = decodeNanos.getAndSet(0)
        val found = codesFound.getAndSet(0)
        onStats(
            ReceiveSession.CaptureStats(
                width = width,
                height = height,
                cameraFps = framesSeen / seconds,
                decodesPerSecond = n / seconds,
                decodeMillis = if (n > 0) nanos / n / 1e6f else 0f,
                codesPerCapture = if (n > 0) found.toFloat() / n else 0f,
                workers = workers,
                skipped = if (framesSeen > 0) framesSkipped.toFloat() / framesSeen else 0f
            )
        )
        windowStart = now
        framesSeen = 0
        framesSkipped = 0
    }

    private companion object {
        const val STATS_WINDOW_NANOS = 500_000_000L
    }
}
