package fr.eande.witmotion.archery

import fr.eande.witmotion.ImuSample
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.sqrt

/**
 * Analyzes bow movement from IMU samples to detect shot phases.
 *
 * Phase detection uses gyroscope magnitude:
 * - DRAW:   |gyro| > drawThreshold (bow being drawn)
 * - HOLD:   |gyro| < holdThreshold for > minHoldMs (stable aiming); a twitch (see twitchMaxMs) does not end it
 * - RELEASE: |accel_spike| > releaseThreshold (string departure)
 * - FOLLOW_THROUGH: releaseDetectedMs + followThroughMs
 */
public class BowMovementAnalyzer(
    internal val holdThreshold: Float = 5f,        // °/s — below this = hold
    internal val drawThreshold: Float = 20f,        // °/s — above this = drawing
    internal val releaseAccelThreshold: Float = 2f, // g — spike above this = release
    internal val minHoldMs: Long = 500,             // minimum hold time to confirm
    private val followThroughMs: Long = 500,       // ms after release
    // At release the gyro often crosses drawThreshold one or two samples before the accel spike
    // (seen on the WT9011DCL at ~25 Hz): look this far ahead for the spike before calling it a draw
    internal val releaseWindowMs: Long = 200,
    /** The acceleration jump of a release is measured over this window, whatever the rate (see [accelJump]). */
    internal val jumpWindowMs: Long = 20,
    /** A raise starts from a rest with the gravity at least this far from the aim (°), see [shotBoundaries]. */
    internal val raiseMinTiltDeg: Float = 20f,
    /** A raise ends when the gravity comes within this angle of the aim (°). */
    public val raiseEndTiltDeg: Float = 10f,
    /** Longest raise, from its start to the draw start; a longer one is bow handling, and its start is unknown. */
    internal val raiseMaxMs: Long = 6_000,
    /** Shortest raise, from its start to the draw start; a shorter one is a twitch, not a raise. */
    internal val raiseMinMs: Long = 500,
    /** How far before the draw start the raise's rest is looked for. */
    internal val raiseLookBackMs: Long = ShotCycleDetector.RAISE_LOOK_BACK_MS,
    /** The pause between the raise and the draw turns slower than this (°/s), see [shotBoundaries]. */
    internal val pauseThreshold: Float = 8f,
    /** Shortest pause between the raise and the draw. */
    internal val pauseMinMs: Long = 100,
    /** Shortest time from the draw start to the hold: a movement that starts later is a correction of the aim. */
    internal val drawMinMs: Long = 300,
    /**
     * A movement over [drawThreshold] in a hold, back under [holdThreshold] within this time and after at least
     * [minHoldMs] of calm, is a twitch: the hold goes on. A longer one is a draw, and so is any in a hold that a link
     * gap cut.
     */
    internal val twitchMaxMs: Long = 200
) {
    /** How far after a sample another one can still change its phase. */
    internal val lookAheadMs: Long = maxOf(releaseWindowMs, twitchMaxMs)

    public data class PhaseSegment(
        val phase: ShotPhase,
        val startIndex: Int,
        val endIndex: Int
    )

    /** The metrics of a shot's [samples], sorted by timestamp; null under 10 samples or without a HOLD. */
    internal fun metrics(samples: List<ImuSample>): BowMovementMetrics? {
        if (samples.size < 10) return null
        val hold = aimHold(detectPhases(samples)) ?: return null
        return BowMovementMetrics(holdTimeMs = samples[hold.endIndex].timestamp - samples[hold.startIndex].timestamp)
    }

    /**
     * Detect shot phases from gyroscope and accelerometer data.
     */
    public fun detectPhases(samples: List<ImuSample>): List<PhaseSegment> = detectPhases(samples, PhaseScan())

    /**
     * [detectPhases] resumed from [scan], which then stands at the first sample whose phase a later sample could still
     * change (within [lookAheadMs] of the last). [samples] must be the list [scan] went through, grown at its end only.
     */
    internal fun detectPhases(samples: List<ImuSample>, scan: PhaseScan): List<PhaseSegment> {
        if (samples.isEmpty()) return emptyList()
        val last = samples.last().timestamp
        while (scan.next < samples.size && last - samples[scan.next].timestamp > lookAheadMs) step(samples, scan)
        val tail = scan.copy()
        while (tail.next < samples.size) step(samples, tail)
        tail.segments.add(PhaseSegment(tail.phase, tail.phaseStart, samples.size - 1))
        return tail.segments
    }

    private fun step(samples: List<ImuSample>, scan: PhaseScan) {
        val i = scan.next++
        val s = samples[i]
        val gyroMag = gyroMagnitude(s)
        val newPhase: ShotPhase

        when (scan.phase) {
            ShotPhase.IDLE, ShotPhase.RAISE -> {
                newPhase = if (gyroMag > drawThreshold) ShotPhase.DRAW else ShotPhase.IDLE
            }
            ShotPhase.DRAW -> {
                if (gyroMag < holdThreshold) {
                    scan.holdStartTime = s.timestamp
                    scan.calmSince = s.timestamp
                    newPhase = ShotPhase.HOLD
                } else {
                    newPhase = ShotPhase.DRAW
                }
            }
            ShotPhase.HOLD -> {
                // A release is only accepted once the hold has been sustained for
                // at least minHoldMs. This is what the class doc always promised
                // ("HOLD: |gyro| < holdThreshold for > minHoldMs") but the code
                // never enforced: previously a momentary mid-draw pause (one
                // sub-threshold sample) followed by any >releaseAccel jolt flipped
                // straight to RELEASE, emitting a bogus shot cycle.
                val holdStartTime = scan.holdStartTime
                // The bow may have moved in a link gap
                if (s.timestamp - samples[i - 1].timestamp > ShotCycleDetector.MAX_GAP_MS) scan.calmSince = null
                val calmSince = scan.calmSince
                val holdConfirmed = holdStartTime != null &&
                    s.timestamp - holdStartTime >= minHoldMs
                if (holdConfirmed && isReleaseStart(samples, i)) {
                    scan.releaseTime = s.timestamp
                    newPhase = ShotPhase.RELEASE
                } else if (gyroMag > drawThreshold && (calmSince == null || s.timestamp >= calmSince)) {
                    val confirmed = calmSince != null && s.timestamp - calmSince >= minHoldMs
                    val twitchEnd = if (confirmed) calmWithin(samples, i, twitchMaxMs) else null
                    if (twitchEnd != null) {
                        scan.calmSince = twitchEnd
                        newPhase = ShotPhase.HOLD
                    } else {
                        // Movement resumed — false hold, back to draw
                        scan.holdStartTime = null
                        newPhase = ShotPhase.DRAW
                    }
                } else {
                    // Still holding (settling while within minHoldMs); ignore any
                    // acceleration spike until the hold is confirmed.
                    newPhase = ShotPhase.HOLD
                }
            }
            ShotPhase.RELEASE -> {
                val releaseTime = scan.releaseTime
                newPhase = if (releaseTime != null && s.timestamp - releaseTime > followThroughMs) {
                    ShotPhase.FOLLOW_THROUGH
                } else {
                    ShotPhase.RELEASE
                }
            }
            ShotPhase.FOLLOW_THROUGH -> {
                newPhase = ShotPhase.FOLLOW_THROUGH
            }
        }

        if (newPhase != scan.phase) {
            if (scan.phase != ShotPhase.IDLE || scan.segments.isNotEmpty()) {
                scan.segments.add(PhaseSegment(scan.phase, scan.phaseStart, i - 1))
            }
            scan.phase = newPhase
            scan.phaseStart = i
        }
    }

    /**
     * Where the shot of [samples] starts its raise, draw, hold and release; null without a DRAW, a
     * HOLD and then a RELEASE. The tilt of a sample is the angle between its gravity (the mean
     * acceleration over the 100 ms ending at it) and the aim (the gravity over the first second of
     * the hold). The bow rests where its gyro, averaged over the same 100 ms, is under [holdThreshold], so
     * one still sample halfway up a raise or one twitch in the pause before the draw changes nothing.
     * A raise starts after the last rest at least [raiseMinTiltDeg] off the aim (the rest's last
     * sample, so a jolt starting the movement does not count), looking back from the draw start at most
     * [raiseLookBackMs]. The calm at the aim between the raise and the draw does not stop that walk. The
     * raise lasts from there to the draw start, at least [raiseMinMs] and at most [raiseMaxMs]; a longer
     * one is bow handling, and its start is unknown. So is the start when the walk finds no such rest in
     * time, reaches the first sample, crosses a link gap (over 1 s without samples), or meets a release
     * (an acceleration jump over [releaseAccelThreshold] in the 100 ms window of a sample): a raise never
     * contains one, and the jolt of a premature release reads as a calm sample off the aim.
     *
     * The draw starts at the first sample over [drawThreshold] after the last pause before it: [pauseMinMs] under
     * [pauseThreshold] and within [raiseEndTiltDeg] of the aim, followed by a movement over [drawThreshold], both
     * read on the gyro averaged over 100 ms, and at least [drawMinMs] before the hold. A DRAW segment alone does not tell it: one sample under [holdThreshold]
     * cuts a draw in two, one over [drawThreshold] in the aim makes another, and a draw can tip the bow over
     * [raiseEndTiltDeg] itself. With no such pause (the raise runs into the draw), the draw start is the last DRAW
     * segment's; when that one begins more than [raiseEndTiltDeg] off the aim, it is where the tilt comes within it,
     * and there is no raise unless that happens. The draw start does not depend on the raise.
     */
    public fun shotBoundaries(samples: List<ImuSample>, phases: List<PhaseSegment> = detectPhases(samples)): ShotBoundaries? {
        val r = phases.indexOfFirst { it.phase == ShotPhase.RELEASE }
        val hold = phases.getOrNull(r - 1)?.takeIf { it.phase == ShotPhase.HOLD } ?: return null
        val draw = phases.getOrNull(r - 2)?.takeIf { it.phase == ShotPhase.DRAW } ?: return null

        val holdStartMs = samples[hold.startIndex].timestamp
        val aim = accelSum(samples, (hold.startIndex..hold.endIndex).takeWhile { samples[it].timestamp - holdStartMs < 1_000 }, unit = true)
        fun window(i: Int) = (i downTo 0).takeWhile { samples[i].timestamp - samples[it].timestamp < 100 }
        fun tilt(i: Int) = angleDeg(accelSum(samples, window(i), unit = false), aim)
        fun speed(i: Int) = window(i).map { gyroMagnitude(samples[it]) }.average()
        fun t(i: Int) = samples[i].timestamp
        /** Whether the walk back from [from] stops at [i]: too far, across a link gap, or at a release. */
        fun lost(from: Int, i: Int) = t(from) - t(i) > raiseLookBackMs || t(i + 1) - t(i) > ShotCycleDetector.MAX_GAP_MS ||
            window(i).any { accelJump(samples, it) > releaseAccelThreshold }
        fun resting(i: Int) = speed(i) < holdThreshold && tilt(i) >= raiseMinTiltDeg

        fun afterPause(): Int? {
            var moved = false
            var end: Int? = null
            for (i in hold.startIndex - 1 downTo 0) {
                if (lost(hold.startIndex, i) || resting(i)) return null
                val speed = speed(i)
                if (speed >= drawThreshold) moved = true
                if (!moved || speed >= pauseThreshold || tilt(i) > raiseEndTiltDeg) { end = null; continue }
                val last = end ?: i.also { end = it }
                // The averaged speed lags: the draw's first sample may already be in the window that ends the pause
                if (t(last) - t(i) >= pauseMinMs) {
                    val start = (window(last + 1).last() until hold.startIndex).firstOrNull { gyroMagnitude(samples[it]) > drawThreshold }
                    if (start != null && t(hold.startIndex) - t(start) >= drawMinMs) return start
                    moved = false
                    end = null
                }
            }
            return null
        }

        val paused = afterPause()
        val blended = paused == null && tilt(draw.startIndex) > raiseEndTiltDeg
        val raiseEnd = if (blended) (draw.startIndex until hold.startIndex).firstOrNull { tilt(it) <= raiseEndTiltDeg } else null
        val drawStart = paused ?: raiseEnd ?: draw.startIndex
        val rest = (drawStart - 1 downTo 0).asSequence().takeWhile { !lost(drawStart, it) }.firstOrNull(::resting)
        val raiseStart = rest?.plus(1)
        val raised = raiseStart != null && (!blended || raiseEnd != null) &&
            t(drawStart) - t(raiseStart) in raiseMinMs..raiseMaxMs

        return ShotBoundaries(
            raiseStartIndex = raiseStart.takeIf { raised },
            drawStartIndex = drawStart,
            holdStartIndex = hold.startIndex,
            releaseIndex = phases[r].startIndex
        )
    }

    // --- Utilities ---

    /** Whether sample [i] starts a release: a spike now, or movement with a spike just ahead. */
    internal fun isReleaseStart(samples: List<ImuSample>, i: Int): Boolean =
        accelJump(samples, i) > releaseAccelThreshold ||
            (gyroMagnitude(samples[i]) > drawThreshold && spikeWithin(samples, i, releaseWindowMs))

    /** When the bow is first back under [holdThreshold] from sample [from] to [windowMs] after it; null when it is not. */
    private fun calmWithin(samples: List<ImuSample>, from: Int, windowMs: Long): Long? {
        var j = from
        while (j < samples.size && samples[j].timestamp - samples[from].timestamp <= windowMs) {
            if (gyroMagnitude(samples[j]) < holdThreshold) return samples[j].timestamp
            j++
        }
        return null
    }

    /** Whether an acceleration spike happens from sample [from] to [windowMs] after it. */
    private fun spikeWithin(samples: List<ImuSample>, from: Int, windowMs: Long): Boolean =
        maxJumpWithin(samples, from, windowMs) > releaseAccelThreshold

    /** Largest 20 ms acceleration jump, in g, from [releaseIndex] over [releaseWindowMs]: the release shock of a shot. */
    public fun releaseJumpG(samples: List<ImuSample>, releaseIndex: Int): Float =
        maxJumpWithin(samples, releaseIndex, releaseWindowMs)

    /**
     * The bow's rotation over ([skipMs], [windowMs]] after the release at [releaseIndex], or null when no gyroscope
     * sample falls there. The angle is integrated from the release with the samples' own timestamps.
     */
    public fun releaseRotation(
        samples: List<ImuSample>,
        releaseIndex: Int,
        windowMs: Long = 3_000,
        skipMs: Long = 100
    ): ReleaseRotation? {
        val t0 = samples[releaseIndex].timestamp
        val angle = FloatArray(3)
        var amplitude = 0f
        var peak = -1f
        var peakTime = 0L
        val times = ArrayList<Long>()
        val means = ArrayList<Float>()
        var prev: ImuSample? = null
        for (i in releaseIndex until samples.size) {
            val s = samples[i]
            if (s.timestamp - t0 > windowMs) break
            val g = s.gyroscope ?: continue
            prev?.let { p ->
                val dt = (s.timestamp - p.timestamp) / 1000f
                for (k in 0..2) angle[k] += (g[k] + p.gyroscope!![k]) / 2f * dt
            }
            prev = s
            if (s.timestamp - t0 <= skipMs) continue
            amplitude = maxOf(amplitude, sqrt(angle[0] * angle[0] + angle[1] * angle[1] + angle[2] * angle[2]))
            val speed = gyroMagnitude(s)
            if (speed > peak) {
                peak = speed
                peakTime = s.timestamp
            }
            times.add(s.timestamp)
            means.add(meanSpeed(samples, i))
        }
        if (peak < 0f) return null
        val from = times.indexOfFirst { it >= peakTime }
        val t50 = (from until times.size).firstOrNull { means[it] <= peak * 0.5f }
        val t10 = t50?.let { a -> (a until times.size).firstOrNull { means[it] <= peak * 0.1f } }
        return ReleaseRotation(amplitude, peak, t10?.let { times[it] - times[t50] })
    }

    /** Mean rotation speed over the 40 ms up to sample [i]. */
    private fun meanSpeed(samples: List<ImuSample>, i: Int): Float {
        var sum = 0f
        var n = 0
        var j = i
        while (j >= 0 && samples[i].timestamp - samples[j].timestamp <= 40) {
            if (samples[j].gyroscope != null) { sum += gyroMagnitude(samples[j]); n++ }
            j--
        }
        return sum / n
    }

    /** Largest [accelJump] of the samples from [from] to [windowMs] after it. */
    internal fun maxJumpWithin(samples: List<ImuSample>, from: Int, windowMs: Long): Float {
        val start = samples[from].timestamp
        var largest = 0f
        var j = from
        while (j < samples.size && samples[j].timestamp - start <= windowMs) {
            largest = maxOf(largest, accelJump(samples, j))
            j++
        }
        return largest
    }

    /**
     * Largest change of the acceleration vector between sample [i] and any sample of the
     * [jumpWindowMs] before it. Between consecutive samples the jump shrinks with the rate (at
     * 200 Hz a release that ramps over 10 ms never jumps 2 g in 5 ms); over a fixed window it
     * does not.
     */
    internal fun accelJump(samples: List<ImuSample>, i: Int): Float {
        val current = samples[i]
        var largest = 0f
        var j = i - 1
        while (j >= 0 && current.timestamp - samples[j].timestamp <= jumpWindowMs) {
            largest = maxOf(largest, accelSpikeMagnitude(current, samples[j]))
            j--
        }
        // The previous sample counts even past the window, as before: a gap in the link must not hide a release
        if (j == i - 1 && i > 0) largest = accelSpikeMagnitude(current, samples[i - 1])
        return largest
    }

    internal fun gyroMagnitude(sample: ImuSample): Float {
        val g = sample.gyroscope ?: return 0f
        return sqrt(g[0] * g[0] + g[1] * g[1] + g[2] * g[2])
    }

    private fun accelSpikeMagnitude(current: ImuSample, previous: ImuSample?): Float {
        val a = current.acceleration ?: return 0f
        val p = previous?.acceleration ?: return 0f
        val dx = a[0] - p[0]
        val dy = a[1] - p[1]
        val dz = a[2] - p[2]
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    /** Sum of the accelerations of [indices], each scaled to 1 g when [unit]; samples without one add nothing. */
    private fun accelSum(samples: List<ImuSample>, indices: List<Int>, unit: Boolean): FloatArray {
        val sum = FloatArray(3)
        for (i in indices) {
            val a = samples[i].acceleration ?: continue
            val n = if (unit) norm(a) else 1f
            if (n == 0f) continue
            for (k in 0..2) sum[k] += a[k] / n
        }
        return sum
    }

    /** Angle between the mean gravity of samples [a] and of samples [b], in degrees; NaN when either has no acceleration. */
    internal fun gravityAngleDeg(samples: List<ImuSample>, a: List<Int>, b: List<Int>): Float =
        angleDeg(accelSum(samples, a, unit = true), accelSum(samples, b, unit = true))

    /** Angle between [a] and [b], in degrees; NaN when either is zero. */
    private fun angleDeg(a: FloatArray, b: FloatArray): Float {
        val cos = (a[0] * b[0] + a[1] * b[1] + a[2] * b[2]) / (norm(a) * norm(b))
        return acos(cos.coerceIn(-1f, 1f)) * 180f / PI.toFloat()
    }

    private fun norm(v: FloatArray) = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
}

/** The aim's HOLD: the one right before the first RELEASE, else the first HOLD (a pause after a raise is a HOLD too). */
internal fun aimHold(phases: List<BowMovementAnalyzer.PhaseSegment>): BowMovementAnalyzer.PhaseSegment? {
    val r = phases.indexOfFirst { it.phase == ShotPhase.RELEASE }
    return phases.getOrNull(r - 1)?.takeIf { it.phase == ShotPhase.HOLD } ?: phases.find { it.phase == ShotPhase.HOLD }
}

/** Where [BowMovementAnalyzer.detectPhases] stands after its first [next] samples. */
internal class PhaseScan {
    val segments = mutableListOf<BowMovementAnalyzer.PhaseSegment>()
    var phase = ShotPhase.IDLE
    var phaseStart = 0
    var holdStartTime: Long? = null
    /** In a HOLD, since when the bow is calm: the hold's start or the end of its last twitch, in the future during one; null once a link gap cut the hold. */
    var calmSince: Long? = null
    var releaseTime: Long? = null
    var next = 0

    companion object {
        /** A scan whose sample [i] starts a DRAW, the samples before it idle. */
        fun drawAt(i: Int) = PhaseScan().apply { phase = ShotPhase.DRAW; phaseStart = i; next = i + 1 }
    }

    fun copy() = PhaseScan().also {
        it.segments += segments
        it.phase = phase
        it.phaseStart = phaseStart
        it.holdStartTime = holdStartTime
        it.calmSince = calmSince
        it.releaseTime = releaseTime
        it.next = next
    }
}
