package fr.eande.witmotion.archery

import com.google.common.truth.Truth.assertThat
import fr.eande.witmotion.ImuSample
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class ShotCycleDetectorTest {

    private val detectedShots = mutableListOf<ShotCycleDetector.DetectedShot>()
    private var t = 0L

    /** Short phases for the edge-case tests; the realistic tests use the default analyzer. */
    private val quickAnalyzer = BowMovementAnalyzer(minHoldMs = 100, followThroughMs = 200, twitchMaxMs = 40)

    private fun detector(
        analyzer: BowMovementAnalyzer = quickAnalyzer,
        afterReleaseMs: Long = 400,
        maxDrawMs: Long = 30_000
    ) = ShotCycleDetector(analyzer, afterReleaseMs = afterReleaseMs, maxDrawMs = maxDrawMs) { detectedShots.add(it) }

    private fun sample(
        time: Long,
        gyro: Float = 0f,
        accel: FloatArray = floatArrayOf(0f, 0f, 1f)
    ) = ImuSample(timestamp = time, gyroscope = floatArrayOf(gyro, 0f, 0f), acceleration = accel, euler = floatArrayOf(2f, 0f, 0f))

    /** Feeds [durationMs] of samples every [stepMs] with the given angular velocity. */
    private fun ShotCycleDetector.feed(durationMs: Long, gyro: Float, stepMs: Long = 20) {
        val end = t + durationMs
        while (t < end) {
            onSample(sample(t, gyro))
            t += stepMs
        }
    }

    /** Like [feed], the bow tipped [deg] degrees off the aim. */
    private fun ShotCycleDetector.feedTipped(durationMs: Long, gyro: Float, deg: Double = 50.0) {
        val rad = Math.toRadians(deg)
        val end = t + durationMs
        while (t < end) {
            onSample(sample(t, gyro, accel = floatArrayOf(0f, sin(rad).toFloat(), cos(rad).toFloat())))
            t += 20
        }
    }

    private fun ShotCycleDetector.release(stepMs: Long = 20) {
        onSample(sample(t, 1f, accel = floatArrayOf(5f, 2f, 3f)))
        t += stepMs
    }

    /** Draw, hold, release and [followMs] of follow-through. */
    private fun ShotCycleDetector.shot(drawMs: Long = 200, holdMs: Long = 400, followMs: Long = 600, stepMs: Long = 20) {
        feed(drawMs, 30f, stepMs)
        feed(holdMs, 1f, stepMs)
        release(stepMs)
        feed(followMs, 2f, stepMs)
    }

    /** [ms] of 50 Hz samples from [start]: [gyro] °/s, gravity [tilt] degrees from the aim (+z), given the ms into the stretch. */
    private fun stretch(start: Long, ms: Long, gyro: Float, tilt: (Long) -> Double = { 0.0 }) =
        (0 until ms step 20).map { dt ->
            val rad = Math.toRadians(tilt(dt))
            ImuSample(start + dt, acceleration = floatArrayOf(0f, sin(rad).toFloat(), cos(rad).toFloat()), gyroscope = floatArrayOf(gyro, 0f, 0f))
        }

    /** From [start]: the bow rising 3 s from 60° off the aim, still [pauseMs], draw 2 s, hold 3 s, the release shock, 3.1 s of follow-through. */
    private fun raiseToShot(start: Long, pauseMs: Long = 0): List<ImuSample> {
        val draw = start + 3_000 + pauseMs
        return stretch(start, 3_000, 25f) { dt -> 60.0 * (1 - dt / 3_000.0) } + stretch(start + 3_000, pauseMs, 0f) +
            stretch(draw, 2_000, 25f) + stretch(draw + 2_000, 3_000, 1f) +
            ImuSample(draw + 5_000, acceleration = floatArrayOf(3f, 0f, 1f), gyroscope = floatArrayOf(1f, 0f, 0f)) +
            stretch(draw + 5_020, 3_100, 2f)
    }

    private fun detectRealistic(samples: List<ImuSample>, maxDrawMs: Long = 30_000): ShotCycleDetector.DetectedShot {
        val detector = detector(analyzer = BowMovementAnalyzer(), afterReleaseMs = 3_000, maxDrawMs = maxDrawMs)
        samples.forEach(detector::onSample)
        return detectedShots.single()
    }

    private val lost = mutableListOf<ShotCycleDetector.LostShot>()

    private fun gapDetector() = ShotCycleDetector(
        quickAnalyzer, afterReleaseMs = 400, onShotLostInGap = { lost.add(it) }, onShotDetected = { detectedShots.add(it) }
    )

    @Test
    fun `a release lost in a link gap during the hold is reported once, with no shot`() {
        val d = gapDetector()
        d.feed(1_000, 0f)
        d.feed(200, 30f)
        val holdStart = t
        d.feed(400, 1f)
        val gapStart = t - 20
        t += 1_500
        val gapEnd = t
        d.feedTipped(600, 40f)
        d.feedTipped(2_000, 0f)
        d.flush()

        assertThat(detectedShots).isEmpty()
        assertThat(lost).containsExactly(ShotCycleDetector.LostShot(holdStart, gapStart, gapEnd))
    }

    @Test
    fun `a gap in the pause between the raise and the draw is not a lost shot`() {
        val d = gapDetector()
        d.feedTipped(500, 0f, deg = 60.0)
        d.feed(1_000, 25f)
        d.feed(400, 0f)
        t += 1_500
        d.feed(300, 30f)
        d.feed(300, 1f)
        d.release()
        d.feed(600, 2f)
        d.flush()

        assertThat(detectedShots).hasSize(1)
        assertThat(lost).isEmpty()
    }

    @Test
    fun `a hold that goes on after a gap and ends in a release is a shot, not lost`() {
        val d = gapDetector()
        d.feed(200, 30f)
        d.feed(300, 1f)
        t += 1_500
        d.feed(300, 1f)
        d.release()
        d.feed(600, 2f)

        assertThat(detectedShots).hasSize(1)
        assertThat(lost).isEmpty()
    }

    @Test
    fun `a hold that goes on after a gap, then a release whose gyro crosses before its spike, is a shot, not lost`() {
        val d = gapDetector()
        d.feed(200, 30f)
        d.feed(300, 1f)
        t += 1_500
        d.feed(300, 1f)
        d.onSample(sample(t, 30f))
        t += 20
        d.release()
        d.feed(600, 2f)

        assertThat(detectedShots).hasSize(1)
        assertThat(lost).isEmpty()
    }

    @Test
    fun `a gap during the hold left unresolved is reported when recording stops`() {
        val d = gapDetector()
        d.feed(200, 30f)
        d.feed(300, 1f)
        t += 1_500
        d.feedTipped(300, 1f)
        d.flush()

        assertThat(lost).hasSize(1)
    }

    @Test
    fun `a gap during the hold left unresolved is dropped when the timestamps restart`() {
        val d = gapDetector()
        d.feed(200, 30f)
        d.feed(300, 1f)
        t += 1_500
        d.feedTipped(300, 1f)
        t = 0
        d.feed(500, 0f)
        d.flush()

        assertThat(lost).isEmpty()
    }

    @Test
    fun `a gap in the follow-through, in the draw or while idle reports nothing`() {
        val d = gapDetector()
        d.feed(500, 0f)
        t += 1_500
        d.feed(200, 30f)
        t += 1_500
        d.feed(200, 30f)
        d.feed(300, 1f)
        d.release()
        d.feed(100, 2f)
        t += 1_500
        d.feed(600, 2f)
        d.flush()

        assertThat(detectedShots).hasSize(1)
        assertThat(lost).isEmpty()
    }

    @Test
    fun `a gap whose first sample is the release shock is a shot, not lost`() {
        val d = gapDetector()
        d.feed(200, 30f)
        d.feed(300, 1f)
        t += 1_500
        d.release()
        d.feed(600, 2f)

        assertThat(detectedShots).hasSize(1)
        assertThat(lost).isEmpty()
    }

    /** 100 Hz samples over [[from], [until]): [gyro] °/s about x, acceleration ([ax], [ay], [az]) g. */
    private fun hz100(from: Long, until: Long, gyro: Float, ax: Float, ay: Float, az: Float) =
        (from until until step 10).map { ImuSample(it, acceleration = floatArrayOf(ax, ay, az), gyroscope = floatArrayOf(gyro, 0f, 0f)) }

    private fun realisticGapDetector() =
        ShotCycleDetector(onShotLostInGap = { lost.add(it) }, onShotDetected = { detectedShots.add(it) })

    @Test
    fun `a release inside a gap that cut the draw is reported lost`() {
        val d = realisticGapDetector()
        (hz100(0, 3_000, 1f, 0f, 0f, 1f) + hz100(3_000, 5_000, 25f, 0f, 0f, 1f) +
            hz100(10_000, 10_500, 30f, 0f, 0.5f, 0.866f) + hz100(10_500, 15_010, 1f, 0f, 0.5f, 0.866f)).forEach(d::onSample)
        d.flush()

        assertThat(detectedShots).isEmpty()
        assertThat(lost).containsExactly(ShotCycleDetector.LostShot(3_991, 4_990, 10_000))
    }

    @Test
    fun `a release inside a gap that cut the draw, then the next shot, reports the lost one first`() {
        val delivered = mutableListOf<String>()
        val d = ShotCycleDetector(onShotLostInGap = { delivered += "lost" }, onShotDetected = { delivered += "shot" })
        (hz100(0, 3_000, 1f, 0f, 0f, 1f) + hz100(3_000, 5_000, 25f, 0f, 0f, 1f) +
            hz100(8_000, 9_000, 1f, 0f, 0.5f, 0.866f) + hz100(9_000, 10_000, 30f, 0f, 0f, 1f) +
            hz100(10_000, 12_000, 1f, 0f, 0f, 1f) + hz100(12_000, 12_010, 1f, 3f, 0f, 1f) +
            hz100(12_010, 15_100, 2f, 0f, 0.5f, 0.866f)).forEach(d::onSample)

        assertThat(delivered).containsExactly("lost", "shot").inOrder()
    }

    @Test
    fun `a second gap does not drop the first gap's lost shot`() {
        val d = realisticGapDetector()
        (hz100(0, 3_000, 1f, 0f, 0f, 1f) + hz100(3_000, 5_000, 25f, 0f, 0f, 1f) +
            hz100(10_000, 10_500, 30f, 0f, 0.5f, 0.866f) + hz100(10_500, 14_000, 1f, 0f, 0.5f, 0.866f) +
            hz100(17_000, 20_000, 1f, 0f, 0.5f, 0.866f)).forEach(d::onSample)
        d.flush()

        assertThat(detectedShots).isEmpty()
        assertThat(lost).containsExactly(ShotCycleDetector.LostShot(3_991, 4_990, 10_000))
    }

    @Test
    fun `a draw gap whose last second before it was trimmed by a long draw is still reported`() {
        val d = realisticGapDetector()
        (hz100(0, 3_000, 1f, 0f, 0f, 1f) + hz100(3_000, 5_000, 25f, 0f, 0f, 1f) +
            hz100(25_000, 30_000, 1f, 0f, 0.5f, 0.866f) + hz100(30_000, 30_500, 30f, 0f, 0.5f, 0.866f) +
            hz100(30_500, 34_000, 1f, 0f, 0.5f, 0.866f) + hz100(34_000, 34_010, 1f, 3f, 0.5f, 0.866f) +
            hz100(34_010, 38_000, 1f, 0f, 0.5f, 0.866f)).forEach(d::onSample)
        d.flush()

        assertThat(lost).containsExactly(ShotCycleDetector.LostShot(3_991, 4_990, 25_000))
    }

    @Test
    fun `a gap that cut the raise, back in the pause before the draw, is a shot, not lost`() {
        val d = realisticGapDetector()
        (hz100(0, 2_000, 1f, 0f, 0.866f, 0.5f) + hz100(2_000, 3_000, 30f, 0f, 0.707f, 0.707f) +
            hz100(5_000, 5_800, 1f, 0f, 0f, 1f) + hz100(5_800, 7_000, 25f, 0f, 0f, 1f) +
            hz100(7_000, 9_000, 1f, 0f, 0f, 1f) + hz100(9_000, 9_010, 1f, 3f, 0f, 1f) +
            hz100(9_010, 12_100, 2f, 0f, 0.5f, 0.866f)).forEach(d::onSample)
        d.flush()

        assertThat(detectedShots).hasSize(1)
        assertThat(lost).isEmpty()
    }

    @Test
    fun `a gap while idle with the link back during the aim and the release seen is a lost shot, not a shot`() {
        // 4 s, and 12 s as a pending reconnect can take: longer than the idle buffer
        for (gapMs in listOf(4_000L, 12_000L)) {
            val back = 5_000 + gapMs
            val d = realisticGapDetector()
            (hz100(0, 5_000, 1f, 0f, 0.866f, 0.5f) + hz100(back, back + 2_000, 1f, 0f, 0f, 1f) +
                hz100(back + 2_000, back + 2_010, 1f, 3f, 0f, 1f) + hz100(back + 2_010, back + 2_410, 40f, 0f, 0f, 1f) +
                hz100(back + 2_410, back + 6_010, 1f, 0f, 0.5f, 0.866f)).forEach(d::onSample)
            d.flush()

            assertThat(detectedShots).isEmpty()
            assertThat(lost).containsExactly(ShotCycleDetector.LostShot(3_991, 4_990, back))
            lost.clear()
        }
    }

    @Test
    fun `a jolt on a bow resting at a new attitude after an idle gap is a lost shot, not a shot`() {
        val d = realisticGapDetector()
        (hz100(0, 5_000, 1f, 0f, 0.866f, 0.5f) + hz100(9_000, 11_000, 1f, 0f, 0f, 1f) +
            hz100(11_000, 11_010, 1f, 2.5f, 0f, 1f) + hz100(11_010, 15_010, 1f, 0f, 0f, 1f)).forEach(d::onSample)
        d.flush()

        assertThat(detectedShots).isEmpty()
        assertThat(lost).containsExactly(ShotCycleDetector.LostShot(3_991, 4_990, 9_000))
    }

    @Test
    fun `flush within 3 s of a release in a window a turned idle gap opened`() {
        val straight = realisticGapDetector()
        (hz100(0, 5_000, 1f, 0f, 0.866f, 0.5f) + hz100(9_000, 11_000, 1f, 0f, 0f, 1f) +
            hz100(11_000, 11_010, 1f, 3f, 0f, 1f) + hz100(11_010, 12_000, 2f, 0f, 0.5f, 0.866f)).forEach(straight::onSample)
        straight.flush()
        assertThat(detectedShots).isEmpty()
        assertThat(lost).hasSize(1)

        val drawn = realisticGapDetector()
        (hz100(0, 5_000, 1f, 0f, 0.866f, 0.5f) + hz100(9_000, 10_000, 1f, 0f, 0f, 1f) +
            hz100(10_000, 11_000, 30f, 0f, 0f, 1f) + hz100(11_000, 13_000, 1f, 0f, 0f, 1f) +
            hz100(13_000, 13_010, 1f, 3f, 0f, 1f) + hz100(13_010, 14_000, 2f, 0f, 0.5f, 0.866f)).forEach(drawn::onSample)
        drawn.flush()
        val shot = detectedShots.single()
        assertThat(listOf(shot.drawStartTimestamp, shot.holdStartTimestamp, shot.releaseTimestamp)).containsExactly(10_000L, 11_000L, 13_000L).inOrder()
    }

    @Test
    fun `a gap while idle on a bow that did not move reports nothing, even with a jolt after it`() {
        val d = realisticGapDetector()
        (hz100(0, 5_000, 1f, 0f, 0.866f, 0.5f) + hz100(9_000, 11_000, 1f, 0f, 0.866f, 0.5f) +
            hz100(11_000, 11_010, 1f, 2.5f, 0.866f, 0.5f) + hz100(11_010, 15_010, 1f, 0f, 0.866f, 0.5f)).forEach(d::onSample)
        d.flush()

        assertThat(detectedShots).isEmpty()
        assertThat(lost).isEmpty()
    }

    @Test
    fun `idle samples do not rerun the phase detection`() {
        val detector = ShotCycleDetector(onShotDetected = { detectedShots.add(it) })
        repeat(4_000) { detector.onSample(sample(it * 5L, gyro = if (it % 2 == 0) 19f else 0.5f)) }

        assertThat(detector.phaseRuns).isEqualTo(0)
        detector.onSample(sample(20_000, gyro = 25f))
        assertThat(detector.phaseRuns).isEqualTo(1)
    }

    @Test
    fun `a sample during a draw costs the phase detection of the release look-ahead, not of the window`() {
        val detector = ShotCycleDetector(onShotDetected = { detectedShots.add(it) })
        var n = 0
        repeat(20) {
            detector.feed(500, 30f)
            detector.feed(500, 1f)
            n += 50
        }

        assertThat(detectedShots).isEmpty()
        assertThat(detector.phaseSteps).isAtMost(n * 15L)
    }

    @Test
    fun `a shot with a raise starts a second before it and carries its boundaries`() {
        // ShotBoundariesTest's blended raise and draw, after 2 s at rest
        val stream = stretch(0, 2_000, 0f) { 60.0 } + raiseToShot(2_000)
        val b = BowMovementAnalyzer().shotBoundaries(stream)!!

        val shot = detectRealistic(stream)

        assertThat(shot.samples.first().timestamp).isEqualTo(2_000L - ShotCycleDetector.RAISE_LEAD_MS)
        assertThat(listOf(shot.raiseStartTimestamp, shot.drawStartTimestamp, shot.holdStartTimestamp, shot.releaseTimestamp))
            .containsExactlyElementsIn(listOf(b.raiseStartIndex!!, b.drawStartIndex, b.holdStartIndex, b.releaseIndex).map { stream[it].timestamp })
            .inOrder()
        assertThat(shot.raiseStartTimestamp).isEqualTo(2_000L)
        assertThat(shot.drawStartTimestamp).isIn(4_500L..4_600L)
        assertThat(shot.holdStartTimestamp).isEqualTo(7_000L)
        assertThat(shot.releaseTimestamp).isEqualTo(10_000L)
    }

    @Test
    fun `a 5 s raise under 20 deg per s and a 0_8 s pause keep their 1 s lead only with the 10 s buffer`() {
        val draw = 2_000L + 5_000 + 800
        val stream = stretch(0, 2_000, 0f) { 60.0 } + stretch(2_000, 5_000, 15f) { dt -> 60.0 * (1 - dt / 5_000.0) } +
            stretch(7_000, 800, 0f) + stretch(draw, 2_000, 25f) + stretch(draw + 2_000, 3_000, 1f) +
            ImuSample(draw + 5_000, acceleration = floatArrayOf(3f, 0f, 1f), gyroscope = floatArrayOf(1f, 0f, 0f)) +
            stretch(draw + 5_020, 3_100, 2f)

        val shot = detectRealistic(stream)
        assertThat(shot.raiseStartTimestamp).isNotNull()
        assertThat(shot.samples.first().timestamp).isEqualTo(shot.raiseStartTimestamp!! - 1_000)

        detectedShots.clear()
        val short = ShotCycleDetector(BowMovementAnalyzer(), afterReleaseMs = 3_000, idleKeepMs = 6_000) { detectedShots.add(it) }
        stream.forEach(short::onSample)
        val cut = detectedShots.single()
        assertThat(cut.raiseStartTimestamp).isNotNull()
        assertThat(cut.samples.first().timestamp).isGreaterThan(cut.raiseStartTimestamp!! - 1_000)
    }

    @Test
    fun `a raise, a pause, then a draw keeps the hold of the aim in the metrics, not the pause`() {
        val shot = detectRealistic(stretch(0, 2_000, 0f) { 60.0 } + raiseToShot(2_000, pauseMs = 1_000))

        assertThat(shot.samples.first().timestamp).isEqualTo(shot.raiseStartTimestamp!! - ShotCycleDetector.RAISE_LEAD_MS)
        assertThat(shot.metrics!!.holdTimeMs).isEqualTo(2_980L)
    }

    @Test
    fun `a stuck-draw restart keeps the raise of the shot in progress`() {
        // The bow lowered at 0 starts the clock, rests 24 s, rises at 24.7 s: the 30 s restart falls in the hold
        val stream = stretch(0, 700, 30f) { 60.0 } + stretch(700, 24_000, 0f) { 60.0 } + raiseToShot(24_700)

        val shot = detectRealistic(stream)

        assertThat(shot.raiseStartTimestamp).isEqualTo(24_700L)
        assertThat(shot.samples.first().timestamp).isEqualTo(24_700L - ShotCycleDetector.RAISE_LEAD_MS)
        assertThat(shot.drawStartTimestamp).isIn(27_200L..27_300L)
        assertThat(shot.releaseTimestamp).isEqualTo(32_700L)
    }

    @Test
    fun `a stuck-draw restart keeps exactly idleKeepMs before the latest draw and restarts the clock there`() {
        // As above, but the bow is held at the aim with no release
        val stream = stretch(0, 700, 30f) { 60.0 } + stretch(700, 24_000, 0f) { 60.0 } +
            stretch(24_700, 3_000, 25f) { dt -> 60.0 * (1 - dt / 3_000.0) } + stretch(27_700, 2_000, 25f) + stretch(29_700, 31_000, 1f)
        val detector = detector(analyzer = BowMovementAnalyzer(), afterReleaseMs = 3_000)
        val stuckDrops = mutableListOf<Long>()
        detector.observer = object : ShotCycleDetector.Observer {
            override fun shot(buffer: List<ImuSample>, from: Int) = Unit
            override fun dropped(buffer: List<ImuSample>, upTo: Int, stuck: Boolean) { if (stuck) stuckDrops += buffer.last().timestamp }
        }

        stream.filter { it.timestamp <= 30_020 }.forEach(detector::onSample)
        assertThat(detector.bufferedSamples).isEqualTo((30_020 - 14_700) / 20 + 1)   // from 24 700 - 10 000
        stream.filter { it.timestamp > 30_020 }.forEach(detector::onSample)

        // Restarted at 30 020; the clock then runs from the raise at 24 700, so all is dropped 30 s later
        assertThat(stuckDrops).containsExactly(30_020L, 54_720L).inOrder()
        assertThat(detectedShots).isEmpty()
    }

    @Test
    fun `a window cut inside a raise by a clock reset has no raise and a draw start at the aim`() {
        // The clock restarts from 0 halfway up the raise
        val reset = stretch(1_000_000, 1_000, 0f) { 60.0 } + raiseToShot(-1_500).filter { it.timestamp >= 0 }

        val shot = detectRealistic(reset, maxDrawMs = 9_000)

        assertThat(shot.raiseStartTimestamp).isNull()
        assertThat(shot.samples.first().timestamp).isEqualTo(0L)
        assertThat(shot.drawStartTimestamp).isIn(1_000L..1_100L)
    }

    @Test
    fun `a raise less than RAISE_LEAD_MS after the oldest sample starts the shot at that sample`() {
        val shot = detectRealistic(stretch(0, 500, 0f) { 60.0 } + raiseToShot(500))

        assertThat(shot.raiseStartTimestamp).isEqualTo(500L)
        assertThat(shot.samples.first().timestamp).isEqualTo(0L)
    }

    @Test
    fun `flush emits a shot cut short with its raise and boundaries`() {
        val detector = detector(analyzer = BowMovementAnalyzer(), afterReleaseMs = 3_000)
        (stretch(0, 2_000, 0f) { 60.0 } + raiseToShot(2_000)).filter { it.timestamp <= 11_000 }.forEach(detector::onSample)
        assertThat(detectedShots).isEmpty()

        detector.flush()

        val shot = detectedShots.single()
        assertThat(shot.samples.first().timestamp).isEqualTo(1_000L)
        assertThat(listOf(shot.raiseStartTimestamp, shot.holdStartTimestamp, shot.releaseTimestamp))
            .containsExactly(2_000L, 7_000L, 10_000L).inOrder()
        assertThat(shot.drawStartTimestamp).isIn(4_500L..4_600L)
    }

    @Test
    fun `a shot without a raise starts at its last draw as before`() {
        val detector = detector()
        detector.feed(200, 30f)                            // draw, let down
        detector.feed(400, 1f)
        val lastDrawAt = t
        detector.shot()

        val shot = detectedShots.single()
        assertThat(shot.samples.first().timestamp).isEqualTo(lastDrawAt)
        assertThat(shot.samples.last().timestamp).isEqualTo(lastDrawAt + 600 + 400)
        assertThat(shot.raiseStartTimestamp).isNull()
        assertThat(shot.drawStartTimestamp).isEqualTo(lastDrawAt)
        assertThat(shot.holdStartTimestamp).isEqualTo(lastDrawAt + 200)
        assertThat(shot.releaseTimestamp).isEqualTo(lastDrawAt + 600)
    }

    @Test
    fun `a shot without a raise holds the whole draw when a calm sample cuts it`() {
        val detector = detector()
        detector.feed(400, 1f)
        val drawAt = t
        detector.feed(400, 30f)
        detector.feed(20, 1f)
        detector.shot()

        val shot = detectedShots.single()
        assertThat(shot.raiseStartTimestamp).isNull()
        assertThat(shot.drawStartTimestamp).isEqualTo(drawAt)
        assertThat(shot.samples.first().timestamp).isEqualTo(drawAt)
    }

    @Test
    fun `a shot more than maxDraw after handling the bow is still found`() {
        // 2026-10-20, 100 Hz: the bow lowered after a shot started the clock, the next release came 30.2 s later
        val detector = detector(maxDrawMs = 30_000)
        detector.feed(700, 30f)    // bow lowered after the previous shot
        detector.feed(17_000, 6f)  // waiting, bow moving a little
        detector.feed(2_000, 1f)   // still
        detector.feed(2_500, 30f)  // raise and draw
        detector.feed(9_800, 1f)   // long aim: the release comes 32 s after the handling
        detector.release()
        detector.feed(600, 2f)

        assertThat(detectedShots).hasSize(1)
    }

    @Test
    fun `a typical 9 s shot is emitted 3 s after the release, draw included`() {
        val detector = detector(analyzer = BowMovementAnalyzer(), afterReleaseMs = 3_000)
        detector.feed(1_000, 0f)                           // idle
        detector.feed(1_000, 30f)                          // draw
        detector.feed(5_000, 1f)                           // aim
        val releaseAt = t
        detector.release()
        detector.feed(2_900, 2f)                           // follow-through so far
        assertThat(detectedShots).isEmpty()

        detector.feed(200, 2f)                             // 3 s after the release

        assertThat(detectedShots).hasSize(1)
        val shot = detectedShots[0]
        assertThat(shot.samples.first().gyroscope!![0]).isEqualTo(30f)   // starts at the draw
        assertThat(shot.samples.last().timestamp - releaseAt).isAtLeast(3_000L)
        assertThat(shot.samples.last().timestamp - shot.samples.first().timestamp).isAtLeast(9_000L)
        assertThat(shot.metrics).isNotNull()
    }

    @Test
    fun `limits are durations, so a 100 Hz sensor gives the same shot`() {
        val detector = detector(analyzer = BowMovementAnalyzer(), afterReleaseMs = 3_000)
        detector.shot(drawMs = 1_000, holdMs = 5_000, followMs = 3_100, stepMs = 10)

        assertThat(detectedShots).hasSize(1)
        assertThat(detectedShots[0].samples.size).isGreaterThan(900)
    }

    @Test
    fun `a 25 Hz shot whose gyro reacts before the spike is detected`() {
        val detector = detector(analyzer = BowMovementAnalyzer(), afterReleaseMs = 3_000)
        detector.feed(2_000, 30f, stepMs = 40)
        detector.feed(5_000, 1f, stepMs = 40)
        detector.onSample(sample(t, 40f)); t += 40         // the bow turns first...
        detector.release(stepMs = 40)                      // ...then the string jolt
        detector.feed(3_100, 2f, stepMs = 40)

        assertThat(detectedShots).hasSize(1)
    }

    @Test
    fun `a shot starts at the last draw, earlier bow handling left out`() {
        val detector = detector()
        detector.feed(200, 30f)                            // draw, let down
        detector.feed(400, 1f)
        val lastDrawAt = t
        detector.shot()

        assertThat(detectedShots).hasSize(1)
        assertThat(detectedShots[0].samples.first().timestamp).isEqualTo(lastDrawAt)
    }

    @Test
    fun `no shot without a release`() {
        val detector = detector()
        detector.feed(100, 0f)
        detector.feed(200, 30f)
        detector.feed(400, 1f)                             // hold, then let down
        detector.feed(300, 0f)

        assertThat(detectedShots).isEmpty()
    }

    @Test
    fun `detects two consecutive shots`() {
        val detector = detector()
        repeat(2) {
            detector.shot()
            detector.feed(200, 0f)
        }

        assertThat(detectedShots).hasSize(2)
        assertThat(detectedShots.map { it.metrics }).doesNotContain(null)
    }

    @Test
    fun `flush emits a shot whose follow-through was cut short`() {
        val detector = detector(afterReleaseMs = 3_000)
        detector.shot(followMs = 300)
        assertThat(detectedShots).isEmpty()

        detector.flush()

        assertThat(detectedShots).hasSize(1)
        assertThat(detectedShots[0].metrics).isNotNull()
    }

    @Test
    fun `a draw with no release within maxDrawMs is dropped, and the next shot still counts`() {
        val detector = detector(maxDrawMs = 2_000)
        detector.feed(2_200, 30f)                          // handled without shooting

        detector.feed(100, 0f)
        detector.shot()

        assertThat(detectedShots).hasSize(1)
        assertThat(detectedShots[0].samples.first().timestamp).isAtLeast(2_000L) // the stuck first 2 s are gone
    }

    @Test
    fun `a negative idleKeepMs is rejected at construction`() {
        val thrown = runCatching { ShotCycleDetector(idleKeepMs = -1) { } }.exceptionOrNull()

        assertThat(thrown).isInstanceOf(IllegalArgumentException::class.java)
        ShotCycleDetector(idleKeepMs = 0) { }
    }

    @Test
    fun `memory stays bounded while waiting for a draw`() {
        val detector = detector()
        detector.feed(600_000, 0f)                         // 10 minutes connected, at rest

        assertThat(detector.bufferedSamples).isEqualTo(10_000 / 20 + 1)    // the last 10 s, for a raise before the draw
    }

    @Test
    fun `detectAll finds every shot of a finished recording`() {
        val recording = mutableListOf<ImuSample>()
        fun add(durationMs: Long, gyro: Float, accel: FloatArray = floatArrayOf(0f, 0f, 1f)) {
            val end = t + durationMs
            while (t < end) {
                recording += sample(t, gyro, accel); t += 20
            }
        }
        repeat(2) { shot ->
            add(100, 0f)                                    // idle
            add(200, 30f)                                   // draw
            add(400, 1f)                                    // hold
            add(20, 1f, accel = floatArrayOf(5f, 2f, 3f))   // release
            add(if (shot == 0) 600 else 200, 2f)            // shot 2 is cut by the end
        }

        val shots = ShotCycleDetector.detectAll(recording.asSequence(), quickAnalyzer, afterReleaseMs = 400)

        assertThat(shots).hasSize(2)
        assertThat(shots.map { it.metrics }).doesNotContain(null)
    }

    @Test
    fun `detectAll on a recording without a shot returns nothing`() {
        val idle = List(100) { sample(it * 20L) }
        assertThat(ShotCycleDetector.detectAll(idle.asSequence())).isEmpty()
    }

    @Test
    fun `the shot callback runs outside the detector lock`() {
        var readFinishedInCallback = false
        lateinit var detector: ShotCycleDetector
        detector = ShotCycleDetector(quickAnalyzer, afterReleaseMs = 400) { shot ->
            detectedShots.add(shot)
            Thread { detector.bufferedSamples }.apply { start(); join(1_000); readFinishedInCallback = !isAlive }
        }
        detector.shot()

        assertThat(detectedShots).hasSize(1)
        assertThat(readFinishedInCallback).isTrue()
    }

    @Test
    fun `timestamps restarting from zero reset the buffer`() {
        val detector = detector()
        repeat(500) { detector.onSample(sample(1_000_000L + it * 20L)) }
        detector.onSample(sample(0))
        detector.onSample(sample(20))

        assertThat(detector.bufferedSamples).isEqualTo(2)
    }

    @Test
    fun `a clock restart with a draw pending reports the dropped window`() {
        val detector = detector()
        var dropped = 0
        detector.observer = object : ShotCycleDetector.Observer {
            override fun shot(buffer: List<ImuSample>, from: Int) = Unit
            override fun dropped(buffer: List<ImuSample>, upTo: Int, stuck: Boolean) { dropped++ }
        }
        detector.feed(400, 30f)
        detector.onSample(sample(0))

        assertThat(dropped).isEqualTo(1)
    }
}
