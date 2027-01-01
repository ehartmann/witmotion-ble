package fr.eande.witmotion.archery

import fr.eande.witmotion.ImuSample

/**
 * Detects individual shot cycles from a stream of IMU samples.
 *
 * A shot runs from [RAISE_LEAD_MS] before the raise of the bow, when
 * [BowMovementAnalyzer.shotBoundaries] finds one, or else from the start of the draw before the
 * release (earlier draw/hold back and forth, handling the bow, is left out), to [afterReleaseMs]
 * after the release (a typical shot: about 6 s of draw and aim, then 3 s of follow-through), and is
 * emitted as soon as that follow-through time has elapsed. [BowMovementAnalyzer] finds the phases
 * (DRAW -> HOLD -> RELEASE -> FOLLOW_THROUGH) over the buffered samples.
 *
 * All limits are durations, so the behaviour does not depend on the sensor rate. While no draw is
 * in progress only the last [idleKeepMs] are kept, by default [RAISE_LOOK_BACK_MS]: the raise is looked
 * for that far before the draw start, and the shot keeps [RAISE_LEAD_MS] before it. This bounds memory over a
 * long session. An idle sample costs no phase detection; from a draw on, the phase detection resumes where the
 * previous sample left it, so a sample costs the look-ahead (`lookAheadMs`, 200 ms), not the window, which is at
 * most [maxDrawMs] plus [idleKeepMs] long. A raise too slow to read as a draw (under about 20°/s)
 * must fit in [idleKeepMs] with its pause and the rest before it: a longer one reads unknown, and one
 * within [RAISE_LEAD_MS] of that limit has its samples start at the buffer's start.
 * When no release comes within [maxDrawMs] of the first draw (the bow handled without shooting, or
 * lowered after the previous shot), detection restarts at the latest draw and keeps [idleKeepMs] before
 * it, so the raise of the shot in progress stays; with no newer draw in the last [maxDrawMs], all is dropped.
 *
 * `onPhase` reports the [LivePhase] once, when it changes: a HOLD once the bow stayed calm for the
 * analyzer's `minHoldMs` (DRAW until then), and IDLE after a reset (a shot emitted, [flush], timestamps
 * restarting, all dropped past [maxDrawMs]) or a link gap (over 1 s without samples). A HOLD begun before
 * such a gap is never reported. A restart at the latest draw leaves the live phase unchanged. When
 * timestamps restart and the first new sample is already moving, DRAW is reported with no IDLE before it.
 * At low sample rates a transient DRAW of up to `releaseWindowMs` can be reported before RELEASE. A twitch in a HOLD,
 * after at least `minHoldMs` of calm, reads DRAW until the bow is calm again (at most `twitchMaxMs`), then the same HOLD,
 * its start unchanged.
 *
 * `onShotLostInGap` reports a [LostShot]: a link gap cut a HOLD before any release, and the HOLD did not
 * end in a release (movement followed, the window was dropped, or recording stopped), and the bow just after the
 * gap is more than `raiseEndTiltDeg` off its attitude in that HOLD. The release may have been in the gap, so the app
 * can offer to add the arrow by hand; a let-down during the gap reads the same. A bow still up after the gap (the
 * pause between a raise and the draw) is not reported, nor a release whose bow is back within that angle by then.
 * A gap that cuts a DRAW before any release, or a gap while idle across which the gravity turned by
 * `raiseMinTiltDeg` or more (the window then opens at the first sample after it, as a DRAW), is judged later:
 * when a release follows, it is reported if the bow over the last second before the gap was within
 * `raiseEndTiltDeg` of that release's aim and the bow just after the gap was not (a raise cut by the gap is not
 * reported, as it was not at the aim); with no release, when the gap leaves the buffer or at a reset, it is reported
 * unless the bow just after the gap is within `raiseEndTiltDeg` of its attitude over that last second. A hold and a
 * release straight after a turned idle gap are reported as a [LostShot] and give no shot: a bow resting at its new
 * attitude and jolted reads the same, so the archer adds the arrow by hand.
 * One still open when the timestamps restart is dropped: its timestamps belong to the recording that ended.
 *
 * Thread safety: [onSample] and [flush] are synchronized to allow safe calls from
 * BLE callback and main threads respectively. `onPhase`, then `onShotLostInGap`, then `onShotDetected`, are
 * called on the thread that made the change (the BLE thread for [onSample]), after the lock is released: a slow
 * consumer delays that thread but may call back into the detector from another thread. Each runs even if an
 * earlier one throws. Deliveries from two threads may arrive out of order: after [flush] the
 * detector is IDLE, but the consumer's last delivery may be an older phase, such as a HOLD computed on the
 * BLE thread just before, so reset the consumer's state when recording stops.
 */
public class ShotCycleDetector(
    private val analyzer: BowMovementAnalyzer = BowMovementAnalyzer(),
    private val afterReleaseMs: Long = 3_000,
    private val maxDrawMs: Long = 30_000,
    private val idleKeepMs: Long = RAISE_LOOK_BACK_MS,
    private val onPhase: (LivePhase) -> Unit = {},
    private val onShotLostInGap: (LostShot) -> Unit = {},
    private val onShotDetected: (DetectedShot) -> Unit
) {
    init {
        require(idleKeepMs >= 0) { "idleKeepMs must not be negative: $idleKeepMs" }
    }

    /**
     * A shot's samples, from [RAISE_LEAD_MS] before its raise when it has one, else from its draw start or its last
     * DRAW segment, whichever comes first, and its metrics, measured from that last segment. The timestamps are where
     * [BowMovementAnalyzer.shotBoundaries] puts the shot's raise, draw, hold and release, null when not found: read over
     * more than [samples], which without a raise do not hold the pause before the draw, so use them rather than
     * [BowMovementAnalyzer.shotBoundaries] on [samples].
     */
    public data class DetectedShot(
        val samples: List<ImuSample>,
        val metrics: BowMovementMetrics?,
        val raiseStartTimestamp: Long? = null,
        val drawStartTimestamp: Long? = null,
        val holdStartTimestamp: Long? = null,
        val releaseTimestamp: Long? = null
    )

    /**
     * A HOLD that a link gap cut, from [gapStartTimestamp] (the last sample before it) to [gapEndTimestamp]
     * (the first after), and that did not end in a release: the release may have been in the gap. For a gap that cut
     * a DRAW or an idle stretch, [holdStartTimestamp] is where the last second before the gap starts, or the DRAW's
     * start when later.
     */
    public data class LostShot(val holdStartTimestamp: Long, val gapStartTimestamp: Long, val gapEndTimestamp: Long)

    public companion object {
        /** A shot's samples start this long before its raise, or at the oldest sample kept. */
        public const val RAISE_LEAD_MS: Long = 1_000

        /**
         * How far before the draw start the raise's rest is looked for. Readers of stored samples read this far.
         */
        public const val RAISE_LOOK_BACK_MS: Long = 10_000

        /**
         * A longer silence between two samples is a link gap: the live phase restarts from IDLE, and
         * [BowMovementAnalyzer.shotBoundaries] does not date a raise across it.
         */
        internal const val MAX_GAP_MS: Long = 1_000

        /**
         * Runs detection over a finished recording, including a shot cut short by its end.
         * A Sequence lets callers stream a long recording instead of loading it whole.
         */
        public fun detectAll(
            samples: Sequence<ImuSample>,
            analyzer: BowMovementAnalyzer = BowMovementAnalyzer(),
            afterReleaseMs: Long = 3_000
        ): List<DetectedShot> {
            val shots = mutableListOf<DetectedShot>()
            val detector = ShotCycleDetector(analyzer = analyzer, afterReleaseMs = afterReleaseMs) { shots += it }
            samples.forEach(detector::onSample)
            detector.flush()
            return shots
        }
    }

    /** Sees the buffer when a draw window closes, so [DetectionDiagnostics] can explain it; never changes the detection. */
    internal interface Observer {
        /** A shot is emitted from buffer index [from]. */
        fun shot(buffer: List<ImuSample>, from: Int)

        /** The window is dropped up to buffer index [upTo] (exclusive); [stuck] when it gave up for [maxDrawMs]. */
        fun dropped(buffer: List<ImuSample>, upTo: Int, stuck: Boolean)
    }

    internal var observer: Observer? = null

    private val lock = Any()
    private val buffer = ArrayDeque<ImuSample>()
    /** The phase detection over [buffer] so far; replaced whenever samples leave its front. */
    private var scan = PhaseScan()
    private var shotStartIndex: Int? = null
    private var releaseSeen = false
    private var livePhase = ShotPhase.IDLE
    private var liveSince = 0L
    private var reported = LivePhase(ShotPhase.IDLE, 0L)
    /** A HOLD begun before this time, the first sample after a link gap, is not live. */
    private var floorT = Long.MIN_VALUE
    /** A HOLD a link gap cut, while it is not yet known whether a release or movement follows it. */
    private var gapHold: LostShot? = null
    /** [gapHold] cut a DRAW, or an idle stretch across which the bow turned. */
    private var gapInDraw = false
    /** The idle gap across which the bow turned that opened the window, its first sample after the gap a DRAW. */
    private var gapWindow: LostShot? = null
    /** A lost shot to deliver once the lock is released. */
    private var lost: LostShot? = null

    /** How many times the phases were detected over the buffer; for tests of the per-sample cost. */
    internal var phaseRuns = 0
        private set

    /** How many samples the phase detection went through, over all its runs; for tests of the per-sample cost. */
    internal var phaseSteps = 0L
        private set

    /** Samples held right now; for tests of the memory bound. */
    internal val bufferedSamples: Int get() = synchronized(lock) { buffer.size }

    public fun onSample(sample: ImuSample): Unit = locked { process(sample) }

    /** Runs [step] under the lock, then the callbacks outside it; each is delivered even if an earlier one throws. */
    private inline fun locked(step: () -> DetectedShot?) {
        var phase: LivePhase? = null
        var lostShot: LostShot? = null
        val shot = synchronized(lock) {
            step().also {
                phase = phaseChange()
                lostShot = lost
                lost = null
            }
        }
        // The shot has already left the buffer: it would be lost for good
        try {
            phase?.let(onPhase)
        } finally {
            try {
                lostShot?.let(onShotLostInGap)
            } finally {
                shot?.let(onShotDetected)
            }
        }
    }

    /** The live phase to report, null when it did not change (a HOLD changes with its start too). */
    private fun phaseChange(): LivePhase? {
        if (livePhase == reported.phase && (livePhase != ShotPhase.HOLD || liveSince == reported.sinceTimestamp)) return null
        return LivePhase(livePhase, liveSince).also { reported = it }
    }

    private fun updateLivePhase(sample: ImuSample, phases: List<BowMovementAnalyzer.PhaseSegment>, gap: Boolean) {
        val last = phases.last()
        val start = buffer[last.startIndex].timestamp
        livePhase = when {
            gap -> ShotPhase.IDLE
            last.phase != ShotPhase.HOLD -> last.phase
            start < floorT -> ShotPhase.IDLE
            sample.timestamp - start < analyzer.minHoldMs -> ShotPhase.DRAW
            else -> ShotPhase.HOLD
        }
        liveSince = if (livePhase == ShotPhase.HOLD) start else sample.timestamp
    }

    private fun process(sample: ImuSample): DetectedShot? {
        // timestamps restart from 0 after ImuSensorManager.resetRecordingTimestamp
        if (buffer.isNotEmpty() && sample.timestamp < buffer.last().timestamp) {
            if (shotStartIndex != null) observer?.dropped(buffer, buffer.size, stuck = false)
            // its timestamps belong to the recording that just ended
            gapHold = null
            reset()
        }
        val gap = buffer.isNotEmpty() && sample.timestamp - buffer.last().timestamp > MAX_GAP_MS
        if (gap) floorT = sample.timestamp
        buffer.add(sample)
        if (shotStartIndex == null) {
            val g = if (gap) buffer[buffer.size - 2].timestamp.let { LostShot(it - 999, it, sample.timestamp) } else null
            val turned = g != null && analyzer.gravityAngleDeg(buffer, reference(g), listOf(buffer.lastIndex)) >= analyzer.raiseMinTiltDeg
            while (sample.timestamp - buffer.first().timestamp > idleKeepMs) buffer.removeFirst()
            if (turned) {
                // The bow turned in the gap: unknown movement, so the first sample after it is a DRAW
                scan = PhaseScan.drawAt(buffer.lastIndex)
                gapHold = g
                gapInDraw = true
                gapWindow = g
            } else if (analyzer.gyroMagnitude(sample) <= analyzer.drawThreshold) {
                // Idle, every buffered sample stayed under the draw threshold: the phases are one IDLE until one does not
                livePhase = ShotPhase.IDLE
                liveSince = sample.timestamp
                return null
            } else {
                scan = PhaseScan()
            }
        }

        phaseSteps += buffer.size - scan.next
        val phases = analyzer.detectPhases(buffer, scan).also { phaseRuns++ }
        updateLivePhase(sample, phases, gap)
        val start = shotStartIndex
            ?: phases.firstOrNull { it.phase == ShotPhase.DRAW }?.startIndex?.also { shotStartIndex = it }
            ?: return null
        watchGapHold(phases, gap)

        val release = phases.firstOrNull { it.phase == ShotPhase.RELEASE && it.startIndex >= start }
        if (release == null) {
            if (sample.timestamp - buffer[start].timestamp > maxDrawMs) restartAtLatestDraw(phases, start)
            return null
        }
        val w = gapWindow
        if (w != null && buffer[lastDrawStart(phases, release) ?: start].timestamp == w.gapEndTimestamp) {
            // A hold then a release straight after the gap: a bow resting at its new attitude, jolted, reads the same
            lost = w
            gapHold = null
            observer?.dropped(buffer, buffer.size, stuck = false)
            reset()
            return null
        }
        releaseSeen = true
        if (sample.timestamp - buffer[release.startIndex].timestamp >= afterReleaseMs) {
            return emitShot(lastDrawStart(phases, release) ?: start, phases)
        }
        return null
    }

    /**
     * Notes a HOLD that a link gap cuts before any release, and reports it lost once the segment after it is not
     * a RELEASE (a DRAW only once it is older than `lookAheadMs`, as it may still read RELEASE or HOLD), or once the HOLD
     * has left the buffer; [reset] reports one still open, except on a timestamp restart. A DRAW that a gap cuts is
     * watched by [watchGapDraw].
     */
    private fun watchGapHold(phases: List<BowMovementAnalyzer.PhaseSegment>, gap: Boolean) {
        if (gap && !releaseSeen) {
            val before = phases.first { it.endIndex >= buffer.size - 2 }
            // A segment starting at the sample after the gap follows an idle stretch, which the gap did not cut
            if (before.startIndex <= buffer.size - 2 && (before.phase == ShotPhase.HOLD || before.phase == ShotPhase.DRAW)) {
                val gapStart = buffer[buffer.size - 2].timestamp
                val from = buffer[before.startIndex].timestamp
                // a gap still open is judged now, before this one replaces it
                gapHold?.let(::reportUnlessStillUp)
                gapInDraw = before.phase == ShotPhase.DRAW
                gapHold = LostShot(if (gapInDraw) maxOf(from, gapStart - 999) else from, gapStart, buffer.last().timestamp)
            }
        }
        val g = gapHold ?: return
        if (gapInDraw) return watchGapDraw(phases, g)
        val i = phases.indexOfFirst { buffer[it.endIndex].timestamp >= g.gapStartTimestamp }
        val cut = i < 0 || buffer[phases[i].startIndex].timestamp > g.gapStartTimestamp
        val next = phases.getOrNull(i + 1)
        if (!cut && next == null) return
        // Within the analyzer's look-ahead a movement can still turn into a RELEASE or a twitch
        if (!cut && next!!.phase == ShotPhase.DRAW &&
            buffer.last().timestamp - buffer[next.startIndex].timestamp <= analyzer.lookAheadMs
        ) return
        if (cut || next?.phase != ShotPhase.RELEASE) reportUnlessStillUp(g)
        gapHold = null
    }

    /**
     * Judges a DRAW that gap [g] cut (or an idle stretch across which the bow turned) once a RELEASE follows the gap:
     * lost when the bow was at that release's aim before the gap and was not in the 100 ms after it, the attitude of
     * a shot already gone. A raise cut by the gap was not at the aim, and a draw at the aim that goes on after the gap
     * is still there, so neither is reported. With no release, it is judged as a cut HOLD when it leaves the buffer
     * or at [reset].
     */
    private fun watchGapDraw(phases: List<BowMovementAnalyzer.PhaseSegment>, g: LostShot) {
        val r = phases.indexOfFirst { it.phase == ShotPhase.RELEASE && buffer[it.startIndex].timestamp >= g.gapEndTimestamp }
        if (r < 0) {
            if (buffer.first().timestamp > g.gapEndTimestamp) {
                reportUnlessStillUp(g)
                gapHold = null
            }
            return
        }
        val hold = phases[r - 1]
        val aim = (hold.startIndex..hold.endIndex).filter { buffer[it].timestamp - buffer[hold.startIndex].timestamp < 1_000 }
        fun atAim(indices: List<Int>) = analyzer.gravityAngleDeg(buffer, indices, aim) <= analyzer.raiseEndTiltDeg
        val before = reference(g)
        // its last second trimmed by a long draw: the bow's attitude before the gap is unknown
        if (before.isEmpty() || atAim(before) && !atAim(after(g))) lost = g
        gapHold = null
    }

    /** The samples [g]'s bow is judged against: the first second of its cut HOLD, or the last second before the gap. */
    private fun reference(g: LostShot) =
        buffer.indices.filter { buffer[it].timestamp in g.holdStartTimestamp..minOf(g.gapStartTimestamp, g.holdStartTimestamp + 999) }

    /** The samples of the 100 ms after [g]. */
    private fun after(g: LostShot) = buffer.indices.filter { buffer[it].timestamp in g.gapEndTimestamp until g.gapEndTimestamp + 100 }

    /**
     * Reports [g] lost unless the bow, in the 100 ms after the gap, is within `raiseEndTiltDeg` of its attitude over
     * the first second of the cut HOLD (or the last second before a cut DRAW): still up, as in the pause between a
     * raise and the draw, it was not shot. Without those samples, it is reported.
     */
    private fun reportUnlessStillUp(g: LostShot) {
        if (!(analyzer.gravityAngleDeg(buffer, reference(g), after(g)) <= analyzer.raiseEndTiltDeg)) lost = g
    }

    /**
     * Call when stopping recording: emits the shot in progress if its release was seen, with
     * whatever follow-through was recorded.
     */
    public fun flush(): Unit = locked { finish() }

    private fun finish(): DetectedShot? {
        val start = shotStartIndex
        if (start == null || !releaseSeen) {
            if (start != null) observer?.dropped(buffer, buffer.size, stuck = false)
            reset()
            return null
        }
        val phases = analyzer.detectPhases(buffer)
        val release = phases.firstOrNull { it.phase == ShotPhase.RELEASE && it.startIndex >= start }
        return emitShot(release?.let { lastDrawStart(phases, it) } ?: start, phases)
    }

    /**
     * The shot clock starts at the first movement after the previous shot, often the bow being
     * lowered; a slow archer then releases more than [maxDrawMs] later. Rather than dropping the
     * draw in progress, the clock restarts at the latest movement, keeping [idleKeepMs] before it as
     * while idle (the latest movement is often the raise, which needs its rest); with none recent, all
     * is dropped.
     */
    private fun restartAtLatestDraw(phases: List<BowMovementAnalyzer.PhaseSegment>, start: Int) {
        val latest = phases.lastOrNull { it.phase == ShotPhase.DRAW }?.startIndex
        if (latest != null && latest > start && buffer.last().timestamp - buffer[latest].timestamp <= maxDrawMs) {
            val keepFrom = buffer.indexOfFirst { it.timestamp >= buffer[latest].timestamp - idleKeepMs }
            observer?.dropped(buffer, latest, stuck = true)
            buffer.subList(0, keepFrom).clear()
            scan = PhaseScan()
            shotStartIndex = latest - keepFrom
            releaseSeen = false
        } else {
            observer?.dropped(buffer, buffer.size, stuck = true)
            reset()
        }
    }

    /** Start of the DRAW segment right before the HOLD that ends with [release]. */
    private fun lastDrawStart(phases: List<BowMovementAnalyzer.PhaseSegment>, release: BowMovementAnalyzer.PhaseSegment): Int? {
        val r = phases.indexOf(release)
        val hold = phases.getOrNull(r - 1)?.takeIf { it.phase == ShotPhase.HOLD } ?: return null
        return phases.getOrNull(phases.indexOf(hold) - 1)?.takeIf { it.phase == ShotPhase.DRAW }?.startIndex
    }

    private fun emitShot(drawStart: Int, phases: List<BowMovementAnalyzer.PhaseSegment>): DetectedShot {
        val b = analyzer.shotBoundaries(buffer, phases)
        fun time(i: Int?) = i?.let { buffer[it].timestamp }
        val raise = time(b?.raiseStartIndex)
        val start = raise?.let { r -> buffer.indexOfFirst { it.timestamp >= r - RAISE_LEAD_MS } } ?: minOf(drawStart, b?.drawStartIndex ?: drawStart)
        observer?.shot(buffer, start)
        val shot = DetectedShot(
            samples = buffer.subList(start, buffer.size).toList(),
            // From the last draw: a still pause between the raise and the draw is not the aim's hold
            metrics = analyzer.metrics(buffer.subList(drawStart, buffer.size)),
            raiseStartTimestamp = raise,
            drawStartTimestamp = time(b?.drawStartIndex),
            holdStartTimestamp = time(b?.holdStartIndex),
            releaseTimestamp = time(b?.releaseIndex)
        )
        reset()
        return shot
    }

    private fun reset() {
        gapHold?.let(::reportUnlessStillUp)
        gapHold = null
        gapInDraw = false
        gapWindow = null
        livePhase = ShotPhase.IDLE
        if (buffer.isNotEmpty()) liveSince = buffer.last().timestamp
        floorT = Long.MIN_VALUE
        buffer.clear()
        scan = PhaseScan()
        shotStartIndex = null
        releaseSeen = false
    }
}
