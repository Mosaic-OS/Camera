package app.grapheneos.camera.receive.raptorq

import kotlin.math.min

internal class RaptorQParams private constructor(

    val k: Int,
    val kPrime: Int,
    val j: Int,
    val s: Int,
    val h: Int,
    val w: Int
) {
    val l: Int = kPrime + s + h
    val p: Int = l - w
    val p1: Int = smallestPrimeAtLeast(p)
    val b: Int = w - s

    val hdpcStart: Int get() = kPrime + s

    fun isiForEsi(esi: Int): Long =
        if (esi < k) esi.toLong() else esi.toLong() + (kPrime - k)

    fun columns(isi: Long, out: IntArray): Int {
        var aa = 53591L + j * 997L
        if (aa % 2 == 0L) aa++
        val bb = 10267L * (j + 1)
        val y = (bb + isi * aa) and 0xFFFFFFFFL
        val v = rand(y, 0, 1 shl 20)
        val d = deg(v)
        val a = 1 + rand(y, 1, w - 1)
        var b = rand(y, 2, w)
        val d1 = if (d < 4) 2 + rand(isi, 3, 2) else 2
        val a1 = 1 + rand(isi, 4, p1 - 1)
        var b1 = rand(isi, 5, p1)

        var n = 0
        out[n++] = b
        for (x in 1 until d) {
            b = (b + a) % w
            out[n++] = b
        }
        while (b1 >= p) b1 = (b1 + a1) % p1
        out[n++] = w + b1
        for (x in 1 until d1) {
            b1 = (b1 + a1) % p1
            while (b1 >= p) b1 = (b1 + a1) % p1
            out[n++] = w + b1
        }
        return n
    }

    private fun deg(v: Int): Int {
        var d = 1
        while (DEGREE_CDF[d] <= v) d++
        return min(d, w - 2)
    }

    companion object {

        const val MAX_SOURCE_SYMBOLS = 56403

        const val MAX_ROW_COLUMNS = 33

        private val DEGREE_CDF = intArrayOf(
            0, 5243, 529531, 704294, 791675, 844104, 879057, 904023, 922747, 937311,
            948962, 958494, 966438, 973160, 978921, 983914, 988283, 992138, 995565, 998631,
            1001391, 1003887, 1006157, 1008229, 1010129, 1011876, 1013490, 1014983, 1016370,
            1017662, 1048576
        )

        fun forSourceSymbols(k: Int): RaptorQParams {
            require(k in 1..MAX_SOURCE_SYMBOLS) { "K must be in 1..$MAX_SOURCE_SYMBOLS, was $k" }
            val table = RaptorQTables.SYSTEMATIC
            val columns = RaptorQTables.SYSTEMATIC_COLUMNS

            var lo = 0
            var hi = table.size / columns - 1
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (table[mid * columns] >= k) hi = mid else lo = mid + 1
            }
            val row = lo * columns
            return RaptorQParams(
                k = k,
                kPrime = table[row],
                j = table[row + 1],
                s = table[row + 2],
                h = table[row + 3],
                w = table[row + 4]
            )
        }

        fun rand(y: Long, i: Int, m: Int): Int {
            val x0 = ((y + i) and 0xFF).toInt()
            val x1 = (((y ushr 8) + i) and 0xFF).toInt()
            val x2 = (((y ushr 16) + i) and 0xFF).toInt()
            val x3 = (((y ushr 24) + i) and 0xFF).toInt()
            val v = RaptorQTables.V0[x0] xor RaptorQTables.V1[x1] xor
                RaptorQTables.V2[x2] xor RaptorQTables.V3[x3]
            return ((v.toLong() and 0xFFFFFFFFL) % m).toInt()
        }

        private fun smallestPrimeAtLeast(n: Int): Int {
            var candidate = maxOf(n, 2)
            while (!isPrime(candidate)) candidate++
            return candidate
        }

        private fun isPrime(n: Int): Boolean {
            if (n < 2) return false
            var d = 2
            while (d * d <= n) {
                if (n % d == 0) return false
                d++
            }
            return true
        }
    }
}
