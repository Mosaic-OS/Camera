package app.grapheneos.camera.receive

import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.hardware.SyncFence
import android.media.Image
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.SharedMemory
import androidx.camera.common.ImagePlane
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageInfo
import androidx.camera.core.ImageProxy
import androidx.camera.core.impl.TagBundle
import androidx.camera.core.impl.utils.ExifData
import java.nio.ByteBuffer
import zxingcpp.BarcodeReader

class DecoderService : Service() {
    private class Slot {
        var memory: SharedMemory? = null
        var buffer: ByteBuffer? = null

        fun close() {
            buffer?.let { SharedMemory.unmap(it) }
            buffer = null
            memory?.close()
            memory = null
        }
    }

    private val slots = Array(DecoderProtocol.MAX_WORKERS) { Slot() }
    private val readers = object : ThreadLocal<BarcodeReader>() {
        override fun initialValue() = BarcodeReader(OPTIONS.copy())
    }

    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == IBinder.INTERFACE_TRANSACTION) {
                reply?.writeString(DecoderProtocol.TOKEN)
                return true
            }
            if (code != DecoderProtocol.SET_BUFFER && code != DecoderProtocol.DECODE) {
                return super.onTransact(code, data, reply, flags)
            }
            data.enforceInterface(DecoderProtocol.TOKEN)
            if (reply == null) return false
            try {
                val index = data.readInt()
                require(index in slots.indices)
                synchronized(slots[index]) {
                    when (code) {
                        DecoderProtocol.SET_BUFFER -> setBuffer(slots[index], data, reply)
                        DecoderProtocol.DECODE -> decode(slots[index], data, reply)
                    }
                }
            } catch (_: LinkageError) {
                reply.setDataSize(0)
                reply.setDataPosition(0)
                reply.writeInt(DecoderProtocol.UNAVAILABLE)
            } catch (_: Exception) {
                reply.setDataSize(0)
                reply.setDataPosition(0)
                reply.writeInt(DecoderProtocol.INVALID)
            } catch (_: OutOfMemoryError) {
                reply.setDataSize(0)
                reply.setDataPosition(0)
                reply.writeInt(DecoderProtocol.UNAVAILABLE)
            }
            return true
        }
    }

    private fun setBuffer(slot: Slot, data: Parcel, reply: Parcel) {
        val memory = SharedMemory.CREATOR.createFromParcel(data)
        var mapped: ByteBuffer? = null
        try {
            require(data.dataAvail() == 0)
            require(memory.size in 1..DecoderProtocol.MAX_BUFFER_BYTES)
            mapped = memory.mapReadOnly()
            slot.close()
            slot.memory = memory
            slot.buffer = mapped
        } catch (failure: Throwable) {
            mapped?.let { SharedMemory.unmap(it) }
            memory.close()
            throw failure
        }
        reply.writeInt(DecoderProtocol.OK)
    }

    private fun decode(slot: Slot, data: Parcel, reply: Parcel) {
        val width = data.readInt()
        val height = data.readInt()
        val stride = data.readInt()
        val rotation = data.readInt()
        require(data.dataAvail() == 0)
        val buffer = requireNotNull(slot.buffer)
        require(DecoderProtocol.validImage(width, height, stride, rotation, buffer.capacity()))
        val image = LumaImage(buffer.asReadOnlyBuffer(), width, height, stride, rotation)
        // A numeric code can exceed the limit, and an unrelated code must not reject the frame.
        val results = readers.get()!!.read(image).filter {
            val size = it.bytes?.size ?: 0
            it.error == null && size in 1..DecoderProtocol.MAX_CODE_BYTES
        }.take(DecoderProtocol.MAX_CODES)
        val sideways = rotation % 180 != 0
        val uprightWidth = if (sideways) height else width
        val uprightHeight = if (sideways) width else height
        reply.writeInt(DecoderProtocol.OK)
        reply.writeInt(results.size)
        for (result in results) {
            val bytes = result.bytes!!
            val p = result.position
            val x = (p.topLeft.x + p.topRight.x + p.bottomRight.x + p.bottomLeft.x) /
                4f / uprightWidth
            val y = (p.topLeft.y + p.topRight.y + p.bottomRight.y + p.bottomLeft.y) /
                4f / uprightHeight
            require(x.isFinite() && y.isFinite())
            reply.writeInt(bytes.size)
            reply.writeByteArray(bytes)
            reply.writeFloat(x)
            reply.writeFloat(y)
        }
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onUnbind(intent: Intent): Boolean {
        Process.killProcess(Process.myPid())
        return false
    }

    override fun onDestroy() {
        slots.forEach { synchronized(it) { it.close() } }
        super.onDestroy()
    }

    @SuppressLint("RestrictedApi")
    private class LumaImage(
        luma: ByteBuffer,
        imageWidth: Int,
        imageHeight: Int,
        stride: Int,
        rotation: Int
    ) : ImageProxy {
        private val rect = Rect(0, 0, imageWidth, imageHeight)
        private val plane = object : ImageProxy.PlaneProxy {
            override val buffer: ByteBuffer get() = luma
            override val rowStride: Int get() = stride
            override val pixelStride: Int get() = unsupported()
            override fun <T : Any?> unwrapAs(type: Class<T>): T = unsupported()
        }
        private val info = object : ImageInfo {
            override fun getRotationDegrees(): Int = rotation
            override fun getTimestamp(): Long = unsupported()
            override fun getTagBundle(): TagBundle = unsupported()
            override fun getSensorToBufferTransformMatrix(): Matrix = unsupported()
            override fun getFlashState(): Int = unsupported()
            override fun populateExifData(exifBuilder: ExifData.Builder): Unit = unsupported()
        }

        override val format: Int get() = ImageFormat.YUV_420_888
        override fun getPlanes(): Array<ImageProxy.PlaneProxy> = arrayOf(plane)
        override val cropRect: Rect get() = rect
        override fun getImageInfo(): ImageInfo = info
        override val width: Int get() = unsupported()
        override val height: Int get() = unsupported()
        override val timestamp: Long get() = unsupported()
        override val dataSpace: Int get() = unsupported()
        override val imagePlanes: List<ImagePlane> get() = unsupported()
        override val syncFence: SyncFence get() = unsupported()
        override val hardwareBuffer: HardwareBuffer get() = unsupported()
        @ExperimentalGetImage
        override fun getImage(): Image = unsupported()
        override fun toBitmap(): Bitmap = unsupported()
        override fun setCropRect(rect: Rect?): Unit = unsupported()
        override fun close(): Unit = unsupported()
        override fun <T : Any?> unwrapAs(type: Class<T>): T = unsupported()

        private fun unsupported(): Nothing = throw UnsupportedOperationException()
    }

    private companion object {
        val OPTIONS = BarcodeReader.Options(
            formats = setOf(BarcodeReader.Format.QR_CODE),
            tryHarder = true,
            tryRotate = false,
            tryInvert = false,
            tryDownscale = false,
            maxNumberOfSymbols = 4
        )
    }
}
