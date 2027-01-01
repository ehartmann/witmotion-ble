package fr.eande.witmotion.archery

import com.google.common.truth.Truth.assertThat
import fr.eande.witmotion.ImuSample
import org.junit.Test
import java.security.MessageDigest
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/** The detector's deliveries over a long seeded stream, pinned to what 0.9.1 delivered, which had no twitch rule. */
class ShotCycleDetectorGoldenTest {

    /**
     * 100 Hz samples, seeded: rests, raises to shots, let-downs, handling, link gaps (some inside a hold)
     * and one timestamp restart.
     */
    private fun stream(seed: Int): List<ImuSample> {
        val rnd = Random(seed)
        val out = ArrayList<ImuSample>()
        var t = 0L
        fun noise(a: Float) = (rnd.nextFloat() * 2 - 1) * a
        fun add(ms: Long, gyro: () -> Float, tiltDeg: (Long) -> Double = { 0.0 }, accelJolt: Float = 0f) {
            val start = t
            while (t < start + ms) {
                val rad = Math.toRadians(tiltDeg(t - start))
                out += ImuSample(
                    timestamp = t,
                    acceleration = floatArrayOf(accelJolt + noise(0.02f), sin(rad).toFloat() + noise(0.02f), cos(rad).toFloat() + noise(0.02f)),
                    gyroscope = floatArrayOf(gyro(), noise(0.5f), noise(0.5f)),
                    euler = floatArrayOf(noise(2f), noise(2f), noise(2f))
                )
                t += 10
            }
        }
        fun gap() { t += 1_200L + rnd.nextLong(3_000) }
        repeat(60) { n ->
            when (rnd.nextInt(6)) {
                0, 1 -> {
                    add(500L + rnd.nextLong(4_000), { noise(1f) }, { 60.0 })
                    add(1_500L + rnd.nextLong(2_000), { 25f + noise(5f) }, { dt -> 60.0 * (1 - dt / 2_000.0).coerceAtLeast(0.0) })
                    add(1_000L + rnd.nextLong(2_000), { 30f + noise(8f) })
                    val hold = 800L + rnd.nextLong(5_000)
                    if (rnd.nextInt(4) == 0) {
                        add(hold / 2, { 1f + noise(1f) })
                        gap()
                        add(hold / 2, { 1f + noise(1f) })
                    } else {
                        add(hold, { 1f + noise(1f) })
                    }
                    add(30, { 2f }, accelJolt = 3f + rnd.nextFloat() * 4)
                    add(3_000L + rnd.nextLong(2_000), { if (rnd.nextInt(5) == 0) 40f else 3f + noise(2f) }, { dt -> minOf(70.0, dt / 30.0) })
                }
                2 -> {
                    add(1_000L + rnd.nextLong(2_000), { 30f + noise(5f) })
                    add(300L + rnd.nextLong(3_000), { 1f + noise(1f) })
                    add(1_500, { 25f + noise(5f) }, { dt -> dt / 25.0 })
                }
                3 -> add(2_000L + rnd.nextLong(20_000), { if (rnd.nextInt(30) == 0) 50f else noise(2f) }, { 70.0 })
                4 -> gap()
                else -> add(3_000L + rnd.nextLong(15_000), { noise(1.5f) }, { 80.0 })
            }
            if (n == 40) t = 0L
        }
        return out
    }

    private fun deliveries(samples: List<ImuSample>): List<String> {
        val out = mutableListOf<String>()
        val detector = ShotCycleDetector(BowMovementAnalyzer(twitchMaxMs = 0), onPhase = { out += "P ${it.phase} ${it.sinceTimestamp}" }) { s ->
            out += "S ${s.samples.first().timestamp}-${s.samples.last().timestamp} n=${s.samples.size} " +
                "raise=${s.raiseStartTimestamp} draw=${s.drawStartTimestamp} hold=${s.holdStartTimestamp} " +
                "release=${s.releaseTimestamp} holdMs=${s.metrics?.holdTimeMs}"
        }
        samples.forEach(detector::onSample)
        detector.flush()
        return out
    }

    private fun sha(lines: List<String>) =
        MessageDigest.getInstance("SHA-256").digest(lines.joinToString("\n").toByteArray()).joinToString("") { "%02x".format(it) }

    @Test
    fun `a long mixed stream gives the deliveries of 0_9_1`() {
        val seed1 = deliveries(stream(1))
        val seed2 = deliveries(stream(2))

        assertThat(seed1.count { it.startsWith("S ") } to sha(seed1)).isEqualTo(19 to "c7223b44846abf824b1b3ceb439be2933c5ee022b950d8bb419ca78411d0d466")
        assertThat(seed2.count { it.startsWith("S ") } to sha(seed2)).isEqualTo(19 to "65b03033c232db73af5d582f4e2c055ee5ef55d7dd015b6b631816492b67907c")
    }
}
