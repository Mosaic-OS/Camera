package app.grapheneos.camera.receive

object Crc16 {
    private val TABLE = IntArray(256).also { t ->
        for (i in 0 until 256) {
            var crc = i shl 8
            repeat(8) {
                crc = if (crc and 0x8000 != 0) (crc shl 1) xor 0x1021 else crc shl 1
            }
            t[i] = crc and 0xFFFF
        }
    }

    fun compute(data: ByteArray, offset: Int, length: Int): Int {
        var crc = 0xFFFF
        for (i in offset until offset + length) {
            val idx = ((crc ushr 8) xor (data[i].toInt() and 0xFF)) and 0xFF
            crc = ((crc shl 8) and 0xFFFF) xor TABLE[idx]
        }
        return crc and 0xFFFF
    }
}
