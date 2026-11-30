package app.grapheneos.camera.receive.raptorq

import kotlin.math.min

class RaptorQDecoder(val sourceSymbols: Int, val symbolSize: Int) {

    init {
        require(symbolSize > 0) { "symbol size must be positive" }
    }

    private val params = RaptorQParams.forSourceSymbols(sourceSymbols)
    private val symbols = HashMap<Int, ByteArray>()

    val receivedCount: Int get() = symbols.size

    fun add(esi: Int, payload: ByteArray, offset: Int): Boolean {
        if (esi < 0 || symbols.containsKey(esi)) return false
        symbols[esi] = payload.copyOfRange(offset, offset + symbolSize)
        return true
    }

    fun contains(esi: Int): Boolean = symbols.containsKey(esi)

    fun snapshot(): Map<Int, ByteArray> = HashMap(symbols)

    fun decode(snapshot: Map<Int, ByteArray>): ByteArray? {
        val k = sourceSymbols
        val t = symbolSize
        val out = ByteArray(k * t)

        var sourceHeld = 0
        for (esi in 0 until k) if (snapshot.containsKey(esi)) sourceHeld++
        if (sourceHeld == k) {
            for (esi in 0 until k) System.arraycopy(snapshot.getValue(esi), 0, out, esi * t, t)
            return out
        }
        if (snapshot.size < k) return null

        val budget = k + EXTRA_ROWS
        val chosen = ArrayList<Map.Entry<Int, ByteArray>>(min(snapshot.size, budget))
        for (entry in snapshot.entries) if (entry.key < k && chosen.size < budget) chosen.add(entry)
        for (entry in snapshot.entries)
            if (entry.key >= k && chosen.size < budget) chosen.add(entry)

        val padding = params.kPrime - k
        val isis = LongArray(chosen.size + padding)
        val values = arrayOfNulls<ByteArray>(chosen.size)
        for (i in chosen.indices) {
            isis[i] = params.isiForEsi(chosen[i].key)
            values[i] = chosen[i].value
        }

        for (i in 0 until padding) isis[chosen.size + i] = (k + i).toLong()

        val c = RaptorQSolver(params, t).solve(isis) { row, dst ->
            if (row < values.size) Symbols.xorPacked(values[row]!!, 0, t, dst)
        } ?: return null

        val columns = IntArray(RaptorQParams.MAX_ROW_COLUMNS)
        val symbol = LongArray(Symbols.words(t))
        for (esi in 0 until k) {
            val held = snapshot[esi]
            if (held != null) {
                System.arraycopy(held, 0, out, esi * t, t)
            } else {
                java.util.Arrays.fill(symbol, 0L)
                val n = params.columns(esi.toLong(), columns)
                for (i in 0 until n) Symbols.xorInto(symbol, c[columns[i]])
                Symbols.unpack(symbol, out, esi * t, t)
            }
        }
        return out
    }

    companion object {
        const val MAX_SOURCE_SYMBOLS = RaptorQParams.MAX_SOURCE_SYMBOLS
        private const val EXTRA_ROWS = 24
    }
}
