package app.grapheneos.camera.receive

object Protocol {

    const val MAGIC: Byte = 0x51
    const val VERSION = 2

    // Senders never broadcast data under this id, it only announces the file before they start.
    const val ANNOUNCE_STREAM_ID = 0xFFFF

    const val TYPE_HEADER = 0
    const val TYPE_DATA = 1

    const val FLAG_DEFLATE = 0x01

    const val DATA_OVERHEAD = 1 + 1 + 2 + 4 + 4 + 2

    private const val HEADER_FIXED = 1 + 1 + 2 + 4 + 4 + 4 + 2 + 1 + 4 + 1 + 2

    fun frameLength(blockSize: Int): Int = blockSize + DATA_OVERHEAD

    fun maxNameBytes(blockSize: Int): Int = (frameLength(blockSize) - HEADER_FIXED).coerceAtLeast(0)
}

sealed class Frame {
    data class Header(
        val streamId: Int,
        val blockCount: Int,
        val payloadSize: Int,
        val payloadCrc32: Int,
        val blockSize: Int,
        val flags: Int,
        val originalSize: Int,
        val fileName: String
    ) : Frame() {
        val isDeflated: Boolean get() = flags and Protocol.FLAG_DEFLATE != 0
    }

    class Data(
        val streamId: Int,
        val blockCount: Int,
        val esi: Int,
        val payload: ByteArray,
        val payloadOffset: Int,
        val blockSize: Int
    ) : Frame()
}

object FrameCodec {

    fun parse(bytes: ByteArray): Frame? {
        if (bytes.size < Protocol.DATA_OVERHEAD + 1) return null
        if (bytes[0] != Protocol.MAGIC) return null

        val expected = Crc16.compute(bytes, 0, bytes.size - 2)
        if (expected != getShort(bytes, bytes.size - 2)) return null

        val verType = bytes[1].toInt() and 0xFF
        if ((verType ushr 4) != Protocol.VERSION) return null

        return when (verType and 0x0F) {
            Protocol.TYPE_DATA -> {
                val blockSize = bytes.size - Protocol.DATA_OVERHEAD
                if (blockSize <= 0) return null
                Frame.Data(
                    streamId = getShort(bytes, 2),
                    blockCount = getInt(bytes, 4),
                    esi = getInt(bytes, 8),
                    payload = bytes,
                    payloadOffset = 12,
                    blockSize = blockSize
                )
            }

            Protocol.TYPE_HEADER -> {
                if (bytes.size < 26) return null
                val nameLen = bytes[23].toInt() and 0xFF
                if (24 + nameLen > bytes.size - 2) return null
                val name = String(bytes, 24, nameLen, Charsets.UTF_8)
                Frame.Header(
                    streamId = getShort(bytes, 2),
                    blockCount = getInt(bytes, 4),
                    payloadSize = getInt(bytes, 8),
                    payloadCrc32 = getInt(bytes, 12),
                    blockSize = getShort(bytes, 16),
                    flags = bytes[18].toInt() and 0xFF,
                    originalSize = getInt(bytes, 19),
                    fileName = name
                )
            }

            else -> null
        }
    }

    private fun getShort(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    private fun getInt(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or
            ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or
            (b[off + 3].toInt() and 0xFF)
}
