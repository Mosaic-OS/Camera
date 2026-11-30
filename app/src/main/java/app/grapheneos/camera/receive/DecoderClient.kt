package app.grapheneos.camera.receive

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SharedMemory
import android.system.ErrnoException
import android.system.OsConstants
import androidx.camera.core.ImageProxy
import java.nio.ByteBuffer

internal object DecoderProtocol {
    const val TOKEN = "app.grapheneos.camera.receive.Decoder"
    const val SET_BUFFER = IBinder.FIRST_CALL_TRANSACTION
    const val DECODE = IBinder.FIRST_CALL_TRANSACTION + 1
    const val OK = 0
    const val INVALID = 1
    const val UNAVAILABLE = 2
    const val MAX_WORKERS = 4
    const val MAX_CODES = 4
    const val MAX_CODE_BYTES = 2953
    const val MAX_BUFFER_BYTES = 32 * 1024 * 1024

    fun validImage(width: Int, height: Int, stride: Int, rotation: Int, capacity: Int): Boolean =
        width in 1..8192 && height in 1..8192 && stride >= width &&
            rotation in intArrayOf(0, 90, 180, 270) &&
            (height - 1L) * stride + width <= capacity.toLong() &&
            capacity in 1..MAX_BUFFER_BYTES
}

class DecoderClient(
    context: Context,
    workers: Int,
    private val onStatus: (Status) -> Unit
) : AutoCloseable {
    enum class Status { CONNECTING, READY, FAILED }
    class Result(val codes: List<ByteArray>, val centers: FloatArray)

    private class Connection(val binder: IBinder)

    private class UnavailableException : Exception()

    private class Slot {
        var memory: SharedMemory? = null
        var buffer: ByteBuffer? = null
        var sentTo: Connection? = null

        fun close() {
            buffer?.let { SharedMemory.unmap(it) }
            buffer = null
            memory?.close()
            memory = null
            sentTo = null
        }

        fun ensureCapacity(size: Int) {
            if ((buffer?.capacity() ?: 0) >= size) return
            close()
            val allocated = SharedMemory.create("qr-luma", size)
            var mapping: ByteBuffer? = null
            try {
                mapping = allocated.mapReadWrite()
                // Protection reduction preserves this mapping but denies new writable mappings.
                check(allocated.setProtect(OsConstants.PROT_READ))
                memory = allocated
                buffer = mapping
            } catch (failure: Throwable) {
                mapping?.let { SharedMemory.unmap(it) }
                allocated.close()
                throw failure
            }
        }
    }

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val slots = Array(workers.also { require(it in 1..DecoderProtocol.MAX_WORKERS) }) {
        Slot()
    }
    @Volatile private var remote: Connection? = null
    @Volatile private var closed = false
    private var binding: ServiceConnection? = null
    private var retries = 0
    private var reconnect: Runnable? = null
    private var timeout: Runnable? = null

    fun connect() {
        if (closed || binding != null || reconnect != null) return
        retries = 0
        bind()
    }

    fun release() = disconnect()

    fun retry() {
        disconnect()
        connect()
    }

    private fun bind() {
        if (closed || binding != null) return
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                if (closed || binding !== this) return
                cancelPending()
                remote = Connection(service)
                onStatus(Status.READY)
            }

            override fun onServiceDisconnected(name: ComponentName) = lost(this)
            override fun onBindingDied(name: ComponentName) = lost(this)
            override fun onNullBinding(name: ComponentName) = lost(this)
        }
        binding = connection
        onStatus(Status.CONNECTING)
        if (closed || binding !== connection) return
        val bound = try {
            app.bindService(
                Intent(app, DecoderService::class.java), connection,
                Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT
            )
        } catch (_: RuntimeException) {
            false
        }
        if (!bound) {
            lost(connection)
        } else {
            timeout = Runnable { if (remote == null) lost(connection) }
                .also { main.postDelayed(it, 5000) }
        }
    }

    private fun lost(connection: ServiceConnection) {
        if (closed || binding !== connection || reconnect != null) return
        remote = null
        timeout?.let { main.removeCallbacks(it) }
        timeout = null
        if (retries >= MAX_RETRIES) {
            disconnect()
            onStatus(Status.FAILED)
            return
        }
        retries++
        reconnect = Runnable {
            disconnect()
            bind()
        }.also { main.postDelayed(it, 500) }
        onStatus(Status.CONNECTING)
    }

    private fun failed(connection: Connection) {
        main.post {
            if (!closed && remote === connection) {
                disconnect()
                onStatus(Status.FAILED)
            }
        }
    }

    private fun died(connection: Connection) {
        main.post {
            if (!closed && remote === connection) binding?.let { lost(it) }
        }
    }

    fun decode(index: Int, image: ImageProxy): Result? {
        val connection = remote ?: return null
        if (closed || index !in slots.indices) return null
        val slot = slots[index]
        val plane = image.planes[0]
        val source = plane.buffer.duplicate()
        val width = image.width
        val height = image.height
        val stride = plane.rowStride
        val rotation = image.imageInfo.rotationDegrees
        if (plane.pixelStride != 1 ||
            !DecoderProtocol.validImage(width, height, stride, rotation, source.limit())
        ) return null
        val length = ((height - 1L) * stride + width).toInt()
        source.position(0)
        source.limit(length)
        try {
            synchronized(slot) {
                if (closed || remote !== connection) return null
                slot.ensureCapacity(length)
                val target = slot.buffer!!
                target.clear()
                target.put(source)
                if (slot.sentTo !== connection) {
                    transact(connection.binder, DecoderProtocol.SET_BUFFER, { data ->
                        data.writeInt(index)
                        slot.memory!!.writeToParcel(data, 0)
                    }) { reply ->
                        check(reply.readInt() == DecoderProtocol.OK && reply.dataAvail() == 0)
                    }
                    slot.sentTo = connection
                }
                return transact(connection.binder, DecoderProtocol.DECODE, { data ->
                    data.writeInt(index)
                    data.writeInt(width)
                    data.writeInt(height)
                    data.writeInt(stride)
                    data.writeInt(rotation)
                }) { reply -> readResult(reply) }
            }
        } catch (_: UnavailableException) {
            failed(connection)
        } catch (_: ErrnoException) {
            failed(connection)
        } catch (_: Exception) {
            died(connection)
        } catch (_: OutOfMemoryError) {
            failed(connection)
        }
        return null
    }

    private fun readResult(reply: Parcel): Result? {
        check(reply.dataSize() in 4..16_384)
        when (reply.readInt()) {
            DecoderProtocol.OK -> {}
            DecoderProtocol.INVALID -> return null
            DecoderProtocol.UNAVAILABLE -> throw UnavailableException()
            else -> error("Malformed reply")
        }
        val count = reply.readInt()
        check(count in 0..DecoderProtocol.MAX_CODES)
        val codes = ArrayList<ByteArray>(count)
        val centers = FloatArray(count * 2)
        repeat(count) { index ->
            check(reply.dataAvail() >= 4)
            val length = reply.readInt()
            check(length in 1..DecoderProtocol.MAX_CODE_BYTES)
            check(reply.dataAvail() >= 4 + ((length + 3) and -4) + 8)
            val bytes = ByteArray(length)
            reply.readByteArray(bytes)
            codes.add(bytes)
            val x = reply.readFloat()
            val y = reply.readFloat()
            check(x.isFinite() && y.isFinite())
            centers[index * 2] = x
            centers[index * 2 + 1] = y
        }
        check(reply.dataAvail() == 0)
        return Result(codes, centers)
    }

    private fun <T> transact(
        binder: IBinder,
        code: Int,
        write: (Parcel) -> Unit,
        read: (Parcel) -> T
    ): T {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DecoderProtocol.TOKEN)
            write(data)
            check(binder.transact(code, data, reply, 0))
            return read(reply)
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun cancelPending() {
        reconnect?.let { main.removeCallbacks(it) }
        timeout?.let { main.removeCallbacks(it) }
        reconnect = null
        timeout = null
    }

    private fun disconnect() {
        cancelPending()
        remote = null
        val connection = binding
        binding = null
        if (connection != null) runCatching { app.unbindService(connection) }
    }

    override fun close() {
        closed = true
        val release = Runnable {
            disconnect()
            slots.forEach { synchronized(it) { it.close() } }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) release.run() else main.post(release)
    }

    private companion object {
        const val MAX_RETRIES = 3
    }
}
