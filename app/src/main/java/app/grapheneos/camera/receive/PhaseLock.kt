package app.grapheneos.camera.receive

import java.util.TreeMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

class PhaseLock(private val nominalNanos: Long) {
    enum class Mode { IDLE, ACQUIRE, LOCKED }

    var mode: Mode = Mode.IDLE
        private set

    var frameDurationNanos: Long = nominalNanos
        private set

    var periodNanos: Long = nominalNanos
        private set

    private enum class Seen { BOTH, FIRST_ONLY, SECOND_ONLY, NONE, UNKNOWN }

    private enum class Start { LOCK, WRAP, STEP }

    private val pending = TreeMap<Long, FloatArray>()
    private var lastTimestamp = 0L

    private var elapsed = 1

    private var interval = 0L

    private var sepX = 0f
    private var sepY = 0f
    private var midX = 0.5f
    private var midY = 0.5f
    private var pairsSeen = 0
    private var framesWithCodes = 0

    private val last = arrayOfNulls<Seen>(3)
    private var lastIndex = 0
    private var smoothed = Seen.UNKNOWN

    private var acquireStart = 0L
    private var retryAt = 0L
    private var pairsAtScanStart = 0
    private var needPairsAbove = -1
    private var scanFrames = 0
    private var scanBoth = 0
    private var scanIntervalSum = 0L
    private var scanIntervalCount = 0
    private var lastSingle: Seen? = null
    private var singleRun = 0
    private var sinceSingle = 0
    private var bothRun = 0
    private var bothRunStart = 0L
    private var bothRunFrom: Seen? = null
    private var entries = 0
    private var firstEntryAt = 0L
    private var firstLowSide: Seen? = null
    private var lowSide: Seen? = null
    private var highSide: Seen? = null

    private var jumping = false
    private var jumpLeft = 0
    private var settling = false
    private var settleLeft = 0
    private var sawLong = false
    private var jumpAdvance = 0L
    private var plannedAdvance = 0L

    private var glideStart = Start.LOCK
    private var glideStartAdvance = 0L
    private var glideFromEdge = false
    private var glideFrames = 0
    private var glideBoth = 0
    private var glideIntervalSum = 0L
    private var glideIntervalCount = 0
    private var landDepth = LAND_DEPTH_NANOS
    private var stepsWithoutBoth = 0
    private var noneRun = 0
    private var bothSinceJump = false
    private var holding = false

    private val recentBoth = BooleanArray(LOSS_WINDOW_FRAMES)
    private var recentIndex = 0
    private var recentCount = 0

    fun onFrame(timestampNanos: Long, centers: FloatArray): Long {
        pending[timestampNanos] = centers
        while (pending.size > REORDER_FRAMES) {
            val entry = pending.pollFirstEntry() ?: break
            process(entry.key, entry.value)
        }
        return frameDurationNanos
    }

    fun reset() {
        mode = Mode.IDLE
        frameDurationNanos = nominalNanos
        pending.clear()
        jumping = false
        settling = false
    }

    private fun process(t: Long, centers: FloatArray) {
        if (t <= lastTimestamp) return
        val gap = if (lastTimestamp == 0L) 0L else t - lastTimestamp
        lastTimestamp = t
        elapsed = if (gap == 0L) 1 else
            max(1L, (gap.toDouble() / nominalNanos).roundToLong()).toInt()
        interval = gap / elapsed
        val seen = classify(centers)
        push(seen)
        if (centers.isNotEmpty()) framesWithCodes++
        when (mode) {

            Mode.IDLE -> if (
                framesWithCodes >= MIN_FRAMES_TO_START && t >= retryAt && pairsSeen > needPairsAbove
            ) {
                startAcquire(t)
            }
            Mode.ACQUIRE -> acquire(t)
            Mode.LOCKED -> lock(t, seen)
        }
    }

    private fun classify(c: FloatArray): Seen {
        val n = c.size / 2
        if (n >= 2) {
            sepX += (abs(c[0] - c[2]) - sepX) * 0.1f
            sepY += (abs(c[1] - c[3]) - sepY) * 0.1f
            midX += ((c[0] + c[2]) / 2 - midX) * 0.1f
            midY += ((c[1] + c[3]) / 2 - midY) * 0.1f
            pairsSeen++
            return Seen.BOTH
        }
        if (n == 0) return Seen.NONE
        if (pairsSeen < MIN_PAIRS) return Seen.UNKNOWN
        val first = if (sepY >= sepX) c[1] < midY else c[0] < midX
        return if (first) Seen.FIRST_ONLY else Seen.SECOND_ONLY
    }

    private fun push(s: Seen) {
        last[lastIndex] = s
        lastIndex = (lastIndex + 1) % last.size
        for (candidate in Seen.entries) {
            if (last.count { it == candidate } >= 2) {
                smoothed = candidate
                return
            }
        }
    }

    private fun startAcquire(t: Long) {
        mode = Mode.ACQUIRE
        acquireStart = t
        pairsAtScanStart = pairsSeen
        scanFrames = 0
        scanBoth = 0
        scanIntervalSum = 0
        scanIntervalCount = 0
        entries = 0
        lastSingle = null
        singleRun = 0
        sinceSingle = MAX_SINCE_SINGLE + 1
        bothRun = 0
        jumping = false
        settling = false
        frameDurationNanos = nominalNanos + SCAN_NANOS
    }

    private fun acquire(t: Long) {
        val s = smoothed
        scanFrames++
        if (s == Seen.BOTH) scanBoth++

        if (scanFrames > LOOP_DELAY_FRAMES &&
            interval in (nominalNanos + SCAN_NANOS / 2)..(nominalNanos + SCAN_NANOS * 2)) {
            scanIntervalSum += interval
            scanIntervalCount++
        }
        if (s == Seen.FIRST_ONLY || s == Seen.SECOND_ONLY) {
            if (s == lastSingle) singleRun++ else {
                lastSingle = s
                singleRun = 1
            }
            sinceSingle = 0
        } else {
            sinceSingle++
        }
        if (s == Seen.BOTH) {
            if (bothRun == 0) {
                bothRunStart = t

                bothRunFrom = lastSingle?.takeIf {
                    singleRun >= MIN_SIDE_FRAMES && sinceSingle <= MAX_SINCE_SINGLE
                }
            }
            bothRun++
            if (bothRun == MIN_BOTH_FRAMES) {
                singleRun = 0
                onEnterBoth()
            }
        } else {
            bothRun = 0
        }

        if (mode == Mode.ACQUIRE && t - acquireStart > ACQUIRE_TIMEOUT_NANOS) {

            val alwaysBoth = scanFrames > 0 && scanBoth * 10 >= scanFrames * 9
            if (!alwaysBoth && pairsSeen > pairsAtScanStart) {

                startAcquire(t)
                return
            }
            mode = Mode.IDLE
            frameDurationNanos = nominalNanos
            retryAt = t + if (alwaysBoth) RETRY_ALWAYS_BOTH_NANOS else RETRY_AFTER_NANOS

            if (pairsSeen == pairsAtScanStart) needPairsAbove = pairsSeen
        }
    }

    private fun onEnterBoth() {
        val from = bothRunFrom ?: return
        val t = bothRunStart
        entries++
        if (entries == 1 || from != firstLowSide) {
            entries = 1
            firstEntryAt = t
            firstLowSide = from
            return
        }

        val sweepInterval = if (scanIntervalCount > 0)
            scanIntervalSum.toDouble() / scanIntervalCount
        else (nominalNanos + SCAN_NANOS).toDouble()
        val frames = (t - firstEntryAt) / sweepInterval
        val period = (frames * sweepInterval / (frames + 1)).roundToLong()
        if (frames < MIN_CYCLE_FRAMES) {

            entries = 1
            return
        }
        if (period >= sweepInterval || period !in periodRange()) {
            entries = 1
            firstEntryAt = t
            return
        }

        periodNanos = period
        lowSide = firstLowSide
        highSide = if (firstLowSide == Seen.FIRST_ONLY) Seen.SECOND_ONLY else Seen.FIRST_ONLY
        enterLock()
    }

    private fun periodRange() =
        (nominalNanos - MAX_BELOW_NOMINAL_NANOS)..(nominalNanos + SCAN_NANOS / 2)

    private fun enterLock() {
        mode = Mode.LOCKED
        jumping = false
        settling = false
        glideStart = Start.LOCK
        glideFromEdge = false
        landDepth = LAND_DEPTH_NANOS
        stepsWithoutBoth = 0
        startGlide()
        recentBoth.fill(true)
        recentCount = 0
    }

    private fun startGlide() {
        frameDurationNanos = max(nominalNanos, periodNanos + GLIDE_NANOS)
        resetGlide()
    }

    private fun resetGlide() {
        glideFrames = 0
        glideBoth = 0
        glideIntervalSum = 0
        glideIntervalCount = 0
        noneRun = 0
    }

    private fun glidedThroughWindow() = glideBoth >= MIN_GLIDE_BOTH

    private fun lock(t: Long, seen: Seen) {
        val long = interval > periodNanos + LONG_INTERVAL_NANOS
        if (seen == Seen.BOTH) bothSinceJump = true
        if (jumping) {

            jumpLeft -= elapsed
            if (jumpLeft <= 0) {
                jumping = false
                settleLeft = SETTLE_TIMEOUT_FRAMES
                startGlide()
            }
        } else if (settling) {
            settleLeft -= elapsed
        }
        if (settling) {
            if (long) {
                sawLong = true
                jumpAdvance += (interval - periodNanos) * elapsed
            }
            if (!jumping && ((!long && sawLong) || settleLeft <= 0)) {

                settling = false

                glideStartAdvance = if (sawLong) jumpAdvance else plannedAdvance
                resetGlide()
            }
        }

        if (!jumping && !settling) {
            glideFrames += elapsed
            if (elapsed == 1) {
                glideIntervalSum += interval
                glideIntervalCount++
            }
            if (seen == Seen.BOTH) {
                glideBoth++
                stepsWithoutBoth = 0
            }
            noneRun = if (seen == Seen.NONE) noneRun + elapsed else 0
            val edge = confirmedSingle()
            when {
                edge != null && edge == highSide -> if (!suspectLateEdge()) onLateEdge()
                edge != null && edge == lowSide -> if (!suspectEarlyEdge()) onEarlyEdge()

                noneRun >= NONE_FRAMES -> step(periodNanos / 2)
            }
        }

        recentBoth[recentIndex] = holding || seen == Seen.BOTH
        recentIndex = (recentIndex + 1) % recentBoth.size
        recentCount++
        if (recentCount >= recentBoth.size && recentBoth.count { it } < recentBoth.size / 4) {
            startAcquire(t)
        }
    }

    private fun suspectLateEdge(): Boolean {
        val suspect =
            glideStart == Start.WRAP && !bothSinceJump && glideFrames < SUSPECT_HOLD_FRAMES
        holding = suspect
        return suspect
    }

    private fun onLateEdge() {
        val healthy = glideFromEdge && glideStart == Start.WRAP && glidedThroughWindow()
        learn(late = true)
        if (healthy) landDepth = min(LAND_DEPTH_NANOS, landDepth + LAND_RECOVER_NANOS)
        jump(periodNanos - landDepth, Start.WRAP)
    }

    private fun onEarlyEdge() {
        if (glideStart == Start.WRAP && !glidedThroughWindow()) {

            landDepth = max(MIN_LAND_DEPTH_NANOS, landDepth - LAND_SHORTEN_NANOS)
        } else {
            learn(late = false)
        }

        step(if (stepsWithoutBoth == 0) STEP_NANOS else BIG_STEP_NANOS)
    }

    private fun suspectEarlyEdge(): Boolean {
        val suspect =
            stepsWithoutBoth >= MAX_STEPS && !bothSinceJump && glideFrames < SUSPECT_HOLD_FRAMES
        holding = suspect
        return suspect
    }

    private fun step(advance: Long) {
        stepsWithoutBoth++
        jump(advance, Start.STEP)
    }

    private fun learn(late: Boolean) {
        if (!glidedThroughWindow() || glideIntervalCount < MIN_LEARN_FRAMES) return
        val meanInterval = glideIntervalSum.toDouble() / glideIntervalCount

        val frames = (glideFrames + EDGE_LAG_FRAMES).toDouble()
        val measured = when {
            !glideFromEdge -> null
            late && glideStart == Start.WRAP ->
                meanInterval - (periodNanos - glideStartAdvance) / frames
            !late && glideStart == Start.STEP -> meanInterval + glideStartAdvance / frames
            else -> null
        }
        val target = when {
            measured != null -> measured
            late || glideIntervalCount < MIN_GLIDE_FRAMES -> return
            else -> periodNanos + LEARN_NANOS.toDouble()
        }
        val change = ((target - periodNanos) * LEARN_GAIN).roundToLong()
            .coerceIn(-MAX_LEARN_NANOS, MAX_LEARN_NANOS)
        val range = periodRange()
        periodNanos = (periodNanos + change).coerceIn(range.first, range.last)
    }

    private fun jump(advance: Long, start: Start) {
        glideFromEdge = glidedThroughWindow()
        glideStart = start
        bothSinceJump = false
        holding = false

        val frames = ((advance + JUMP_RATE_NANOS - 1) / JUMP_RATE_NANOS).toInt()
            .coerceAtLeast(MIN_JUMP_FRAMES)
        frameDurationNanos = periodNanos + advance / frames
        plannedAdvance = advance
        jumping = true
        jumpLeft = frames
        settling = true
        sawLong = false
        jumpAdvance = 0
    }

    private fun confirmedSingle(): Seen? {
        val newest = last[(lastIndex + last.size - 1) % last.size]
        val previous = last[(lastIndex + last.size - 2) % last.size]
        if (newest != Seen.FIRST_ONLY && newest != Seen.SECOND_ONLY) return null
        return if (previous == newest) newest else null
    }

    private companion object {

        const val REORDER_FRAMES = 2
        const val MIN_PAIRS = 20
        const val MIN_FRAMES_TO_START = 10
        const val MIN_SIDE_FRAMES = 3
        const val MAX_SINCE_SINGLE = 3
        const val MIN_BOTH_FRAMES = 4

        const val SCAN_NANOS = 250_000L

        const val MIN_CYCLE_FRAMES = 40

        const val MAX_BELOW_NOMINAL_NANOS = 60_000L
        const val ACQUIRE_TIMEOUT_NANOS = 8_000_000_000L
        const val RETRY_AFTER_NANOS = 10_000_000_000L
        const val RETRY_ALWAYS_BOTH_NANOS = 60_000_000_000L

        const val LOOP_DELAY_FRAMES = 10

        const val EDGE_LAG_FRAMES = 7

        const val GLIDE_NANOS = 3_000L
        const val MIN_GLIDE_BOTH = 5
        const val MIN_LEARN_FRAMES = 15
        const val MIN_GLIDE_FRAMES = 60
        const val LEARN_GAIN = 0.5
        const val LEARN_NANOS = 3_000L
        const val MAX_LEARN_NANOS = 25_000L

        const val LAND_DEPTH_NANOS = 4_500_000L
        const val MIN_LAND_DEPTH_NANOS = 2_000_000L
        const val LAND_SHORTEN_NANOS = 500_000L
        const val LAND_RECOVER_NANOS = 50_000L

        const val STEP_NANOS = 1_500_000L
        const val BIG_STEP_NANOS = 2_500_000L
        const val MAX_STEPS = 3
        const val NONE_FRAMES = 6

        const val JUMP_RATE_NANOS = 1_000_000L
        const val MIN_JUMP_FRAMES = 3

        const val LONG_INTERVAL_NANOS = 200_000L
        const val SETTLE_TIMEOUT_FRAMES = 30
        const val SUSPECT_HOLD_FRAMES = 60
        const val LOSS_WINDOW_FRAMES = 120
    }
}
