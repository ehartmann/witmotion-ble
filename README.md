# witmotion-ble

Android library for the **WitMotion WT9011DCL** Bluetooth LE IMU, used by
Witness (archery training app).

| Module | Package | Content |
|---|---|---|
| `:ble` | `fr.eande.witmotion` | Scan, connect, auto-reconnect, registered sensors, frame parser, commands (output rate, calibration) |
| `:archery` | `fr.eande.witmotion.archery` | Shot phase detection, shot cycle detection and boundaries, release jump and rotation, detection diagnostics |

## Usage

Each `vX.Y.Z` tag publishes a GitHub Release with the AARs attached (Ivy descriptor,
sources jar and checksums alongside). Read them through an Ivy repository on the
release download URLs; the repository is public, so no token is needed:

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        ivy {
            name = "witmotion-ble releases"
            url = uri("https://github.com/ehartmann/witmotion-ble/releases/download")
            patternLayout {
                artifact("v[revision]/[module]-[revision](-[classifier]).[ext]")
                ivy("v[revision]/[module]-[revision].[ext]")
            }
            metadataSources { ivyDescriptor() }
            content { includeGroup("fr.eande.witmotion") }
        }
    }
}

// app/build.gradle.kts
implementation("fr.eande.witmotion:archery:0.10.4") // pulls :ble; or fr.eande.witmotion:ble alone
```

To develop an app against a local checkout instead, add to its `settings.gradle.kts`
`if (providers.gradleProperty("witmotion.local").isPresent) includeBuild("../witmotion-ble")`
and build with `-Pwitmotion.local`; the included build then needs the same AGP version.

### Releasing

```bash
git tag v0.10.4 && git push origin v0.10.4
```

The Release workflow runs the unit tests and lint, builds the AARs with that version and creates
the release, its notes listing the commits since the previous tag. Locally:
`./gradlew publishAllPublicationsToReleaseRepository -PlibVersion=0.10.4` writes the same
files to `build/release-repo/`.

### API

```kotlin
val sensor = ImuSensorManager(context)
sensor.addSampleListener { sample -> /* BLE thread */ }
sensor.startScan()                      // discoveredDevices: StateFlow
sensor.startScan(addresses)             // only these sensors: Android pauses an unfiltered scan, screen off
sensor.connect(device)                  // connectionState, batteryLevel, lastSample
sensor.batteryVolts                     // StateFlow<Float?>: the battery in volts, with batteryLevel
sensor.outputRate = OutputRate.HZ_100   // set on every connect, at once if connected
sensor.installation = Installation.VERTICAL  // likewise: standing sensor, Y arrow up
sensor.bandwidth = Bandwidth.suggestedFor(100)  // likewise: filter cut-off (register 0x1F), 20 Hz by default
                                        // linkStats: frame counts, negotiated interval, rate read back
val info = sensor.readInfo()            // suspend: firmware, temperature, calibration offsets; null where no reply
sensor.saveConfig()                     // suspend: the live registers to flash
sensor.forceInstallation()              // suspend: installation saved to flash, restartNeeded raised
sensor.factoryReset()                   // suspend: factory configuration, then the link-up settings again
sensor.writeName("WT-Arc")              // suspend: the advertised name, expected to be taken at the sensor's next boot; see ImuSensorManager.isValidName
val check = sensor.runClockCheck()      // suspend, 30 s: sensor clock rate, drift against the phone, lost frames

val connector = ImuAutoConnector(sensor, RegisteredImuStore(prefs), scope)
connector.tryAutoConnect()                     // first registered sensor that answers a 5 s scan
connector.tryAutoConnect(onlyIfSingle = true)  // only when a single registered sensor answers
                                               // returns the attempt (or the one in flight), null when
                                               // connected, connecting or nothing is registered
connector.keep(address, name)                  // during a session: reconnect to this sensor after any drop,
                                               // by pending connects with no limit, plus a scan on that address:
                                               // a direct connect as soon as the scan sees it
connector.stopKeeping()                        // ends it; a link that is up stays up
sensor.connectByAddress(address, pending = true)  // Android auto connect: waits for the sensor, no 20 s limit
sensor.pendingConnectWaiting                   // true while that pending connect waits; false once the link is up (still CONNECTING while set up)
sensor.unexpectedDisconnects                   // SharedFlow<LinkDrop>: address, cause (LINK_LOST, STREAM_SILENT), lastSampleAt
```

`runClockCheck` switches the 0x61 frames to the sensor's millisecond counter (register `0x96` = 2)
for the duration, which **replaces the Euler angles**: samples carry `sensorTimeMs` and no `euler`,
and the angles stay absent for about half a second after the end. The manager cannot tell which
listener records, so the app must not record during a check. The angles are restored in a
`finally` (error, cancellation) and `0x96` = 0 is written on every connect, so a check cut short
never leaves the sensor without angles. A disconnect or a new connect during a check ends it at
once, with `aborted` set in the result. The timestamp frame length (18 bytes in the protocol
table, maybe 20) is detected and logged (`Timestamp frames are N bytes`).

```kotlin
val detector = ShotCycleDetector(
    onPhase = { live -> /* LivePhase(phase, sinceTimestamp): once per change */ },
    onShotLostInGap = { lost -> /* LostShot: a release may have been in a link gap; offer to add the arrow */ },
    onShotDetected = { shot -> /* DetectedShot: samples from RAISE_LEAD_MS (1 s) before the raise, boundary timestamps */ }
)
val b = analyzer.shotBoundaries(samples)        // ShotBoundaries: raise, draw, hold, release indices; null without them
val rot = analyzer.releaseRotation(samples, releaseIndex)  // ReleaseRotation: amplitude, peak, stop time
ShotCycleDetector.RAISE_LOOK_BACK_MS             // 10 s: how far before the draw start the raise's rest is looked for; the default idleKeepMs
analyzer.raiseEndTiltDeg                        // 10°: within this tilt of the aim, the bow is up (a raise ends there)
```

`ShotPhase.RAISE` is never returned by `detectPhases`; `shotBoundaries` finds the raise. `onPhase`
(`LivePhase`) runs outside the detector lock, like `onShotDetected` and before it. Deliveries from
two threads (`onSample`, `flush`) may arrive out of order: after `flush` the detector is IDLE, but the
last delivery may be an older phase (a HOLD from the BLE thread), so reset the consumer's state when
recording stops. HOLD means calm after a movement, not aiming: a lowered bow at rest also reads HOLD,
so check the tilt. A twitch in a HOLD (over 20°/s, back under 5°/s within `twitchMaxMs`, 200 ms, after at least 500 ms
of calm) reads DRAW until the bow is calm again, then the same HOLD with its start unchanged.

**Limitation, long holds:** with the default `maxDrawMs` (30 s, counted from the first draw of the
window), a draw and hold that together last longer is abandoned and gives no shot, for example a 2.5 s
draw then a 28 s hold. A caller may pass a larger `maxDrawMs`, at the cost of more work per sample while
a window is open (each sample detects the phases over the whole window).

`ImuAutoConnector` also reconnects, up to three times, after an unexpected disconnect, unless `keep` is active: then it issues pending connects to the kept sensor without limit, with a scan filtered on its address that turns into a direct connect as soon as the sensor is seen (continuous for 2 minutes after a drop, then 10 s after each renewal; a scan another component starts meanwhile returns early and sees only the kept sensor until the keeper's scan ends), and `reconnectEvents` reports `Started` on each drop and `Succeeded` when the link is back, never `Exhausted`. Its
scans are filtered on the registered sensors, so they keep running with the screen off.

The app requests the runtime permissions (`BLUETOOTH_SCAN`/`BLUETOOTH_CONNECT` on
API 31+, `ACCESS_FINE_LOCATION` below); the library manifest declares them.

### Why a shot was not detected

`DetectionDiagnostics.explain(samples)` runs the shot detector over a recording (any `Sequence<ImuSample>`,
streamed) and returns a `DetectionReport`: the `shots` the detector emits (the same ones as
`ShotCycleDetector.detectAll`, as `drawStartMs` / `releaseMs` / `endMs`), the `nearMisses` (draws that did
not become a shot, with a `Reason` and the figures behind it) and the `weakSpikes` (acceleration jumps
from `weakSpikeG`, 1 g by default, up to the release threshold, outside the release of a detected shot).
It uses the analyzer's own thresholds and math, so a tuned `BowMovementAnalyzer` is explained as it detects.

| Reason | Meaning (default thresholds) |
|---|---|
| `DRAW_TOO_LONG` | The detector gave up on the window (30 s from its first draw, so the attempt can be shorter) and the attempt never held for 500 ms |
| `HOLD_TOO_SHORT` | A jump over 2 g (or movement over 20 deg/s with such a jump just ahead) came before a hold reached 500 ms |
| `SPIKE_TOO_WEAK` | A hold reached 500 ms, the largest jump stayed under 2 g but reached `weakSpikeG` |
| `NO_SPIKE` | A hold reached 500 ms and no jump reached `weakSpikeG` |
| `MOVED_DURING_HOLD` | No hold ever reached 500 ms and no jump over 2 g came, after holds (gyro under 5 deg/s) broken by movement over 20 deg/s |

An attempt starts at a draw and runs through the holds shorter than 500 ms, until a hold of 500 ms or more
ends by movement, or the detector gives up on the window, or the recording ends. When several reasons fit,
the first of the table wins. `HOLD_TOO_SHORT` ends the attempt where it happens, even when a shot follows:
a premature release is always reported. `MOVED_DURING_HOLD` is reported only when the attempt ends without a
confirmed hold, a let-down or the end of the recording; the short broken holds before a real shot are normal
aiming and are not listed. With a confirmed hold the reason is `SPIKE_TOO_WEAK` or `NO_SPIKE`.

A `NearMiss` also carries `maxDrawGyroDps`, `holdMs`, `holdMeanGyroDps` and `maxAccelJumpG`: the largest jump
from the sample after the longest hold's start to the hold's exit plus 200 ms (the analyzer's look-ahead for a
release whose gyro crosses first) when movement ended it, or to the cut of the window or recording otherwise.
`afterReleaseMs` must equal the value given to `ShotCycleDetector.detectAll` for `shots` to agree.

`BowMovementAnalyzer.releaseJumpG(samples, releaseIndex)` returns the largest 20 ms acceleration jump, in g, from a release start over `releaseWindowMs` (200 ms by default): the per-shot release shock.

## Sensor protocol

| Frame | Layout |
|---|---|
| BLE 5.0 default, 20 bytes | `55 61` + ax ay az wx wy wz roll pitch yaw (int16 LE) |
| Legacy, 11 bytes | `55 <type>` + 4 × int16 LE + checksum (`51` acc, `52` gyro, `53` angle, `54` mag, `59` quaternion) |

Scales: acceleration `raw / 32768 × 16` g, angular velocity `raw / 32768 × 2000` °/s,
angles `raw / 32768 × 180` °. GATT: service `FFE5`, notify `FFE4`, write `FFE9`.

Reference: WT9011DCL-BT50 Communication Protocol v25-04-06 and WitMotion's Python SDK.

Commands are `FF AA <register> <low> <high>`, preceded by the unlock `FF AA 69 88 B5`
and sent 100 ms apart, as the SDK does. On connect the library sets register `0x03`
(output rate) to `outputRate` (`0x08`, 50 Hz, by default) and register `0x23`
(installation) to `installation` (`0`, horizontal, by default; `1`, vertical, needs the Y
axis arrow up) and register `0x24` (algorithm) to `algorithm` (`0`, 9-axis, magnetometer
heading, by default; `1`, 6-axis, heading integrated from the gyroscope), without saving to
flash, then reads them back (`FF AA 27 03 00`, `FF AA 27 23 00`, `FF AA 27 24 00`) into
`linkStats`. Register `0x1F` (accelerometer and gyroscope filter cut-off: 256, 188, 98, 42, 20,
10 or 5 Hz, `20` by default, `FF AA 1F <0-6> 00`) is written the same way from `bandwidth`;
the protocol does not document reading it back, so `linkStats.bandwidthCode` may stay null.

Writing the installation did not change the reported accelerations: lying flat,
the sensor read gravity on Z with register `0x23` read back as `1` (2026-10-21); keep the
default and interpret the axes in the app when only raw data is used. The installation and
the algorithm are written even at their defaults: the sensor keeps the last value written, even by another app. Register `0x24` is not in the
WT9011DCL-BT50 protocol at hand; its values come from WitMotion's standard protocol
(see References) and are confirmed by the read-back on the sensor. Calibration uses register
`0x01` (`1` accelerometer, `7` magnetic field, `0` end) followed by a save
(`FF AA 00 00 00`). The battery level is register `0x64`, read every minute with
`FF AA 27 64 00` (no unlock); the `55 71` reply carries the voltage in 0.01 V, mapped to a
percentage with the protocol's table. `batteryVolts` gives that voltage itself. The sensor has no GATT Battery Service.

`readInfo()` sends, with no unlock and 100 ms apart:

- `FF AA 27 2E 00`: registers `0x2E`/`0x2F`, the version `Version1.Version2H.Version2L` (section 2.11), so `0x0116`/`0x89D8` reads `278.137.216`;
- `FF AA 27 40 00`: `0x40`, the temperature, signed, in 0.01 °C (section 2.10);
- `FF AA 27 05 00` and `FF AA 27 0D 00`: `0x05` to `0x0D`, the accelerometer, gyroscope and magnetometer zero biases (section 4), as signed raw values. Their scale, and which calibration writes which, are not documented;
- the battery read (`FF AA 27 64 00`), so `batteryLevel` and `batteryVolts` can update.

Each reply carries 8 registers (section 3.1). Not checked on a WT9011DCL.

`saveConfig()` sends the unlock and the save (`FF AA 00 00 00`, section 3.3). The save stores every live register in the flash: rate, bandwidth, algorithm, installation, output content and calibration. Both send bytes 0.8.3 already sends, at link-up and in the calibration. `forceInstallation()` sends what the link-up save sends (the installation, the save, a read of `0x23`). It raises `restartNeeded` for the sensor's address. Both, and the writers below, wait up to 2 s for the link-up read, and refuse (`false`, nothing written) while disconnected or during a clock check, since a save then would store the timestamp output content. `true` means queued, not taken: `forceInstallation()` reads `0x23` back, `saveConfig()` reads nothing back. Not checked on a WT9011DCL: the effect of the forced installation.

`factoryReset()` sends `FF AA 00 01 00` (register `0x00` SAVE = 1, « restore the default configuration and save », section 3.3). Then it sends the unlock, the link-up settings and their read-backs again, and re-arms the rate rewrite. It raises no restart flag. Not checked on a WT9011DCL: which registers the default configuration covers (calibration offsets, name), and whether the sensor reboots or drops the link.

`writeName(name)` sends the unlock, then the text `WT` + `name` + `\r\n` (section 3.12): the first `WT` is the protocol header, and the name keeps its own `WT`, without which the library's scans drop the sensor. `isValidName` accepts `WT` followed by 1 to 14 of `A-Z a-z 0-9 _ -` (the manual's 14 changeable bytes), so the command fits one 20-byte write. Not checked on a WT9011DCL: whether the unlock or a save is needed, and when the new name takes effect (expected: at the next boot).

All GATT writes and reads go through `GattOpQueue`: Android rejects an operation
issued while another one is in flight.

### Packed frames and sample timestamps

From 50 Hz on, the sensor sends a notification about every 40 ms and packs the frames
sampled meanwhile into it: 2 at 50 Hz, 4 at 100 Hz (the manual: "50Hz~200Hz data package
transmission"; the MTU of 247 the sensor requests leaves room for them, and the library
asks for 247 too once the notifications are enabled, going on without it when the stack
refuses or does not answer within 2 s, and not asking when the sensor's exchange was already reported). A frame cut by the
end of a notification is kept, up to 19 bytes from its header, and completed by the next
notification of the same link; it is taken only when a header or the end of that notification
follows it. The library makes one sample per `55 61` frame and dates it on a regular clock: the previous sample plus one
sampling period, pulled an eighth of the way toward the time its arrival implies (the last
frame of a notification at reception, each earlier one a period before), at least half a
period after the previous sample, and restarted at the arrival times after a link gap of over
250 ms. Arrival jitter does not show and the clock still follows the sensor's actual rate.
Up to 0.2.5 the last frame was dated at reception, which repeated timestamps (1 to 18 % of
the samples at 50 to 200 Hz). Up to 0.2.3 it merged a
notification into a single sample, so every rate from 50 Hz up gave 25 Hz (measured on a
Galaxy S22, 2026-10-20).

About 4 s after connecting, the sensor sets the connection interval to 30 ms with a
peripheral latency of 10, overriding `CONNECTION_PRIORITY_HIGH`; with packing, that interval
is enough (RGu0/WT901 measured 198 Hz at 200 Hz). `linkStats` exposes the interval and
latency the stack reports through the hidden `BluetoothGattCallback.onConnectionUpdated`
(as Nordic's Android-BLE-Library does) and the rate register read back.

## Changelog

### 0.10.4

- **Fix, behaviour change (`detectPhases`, so every hold, and the shots detected):** a twitch in the aim no longer starts the hold again. A movement over `drawThreshold` in a hold, back under `holdThreshold` within 200 ms (`twitchMaxMs`) and after at least `minHoldMs` of calm since the hold's start or the last twitch, leaves the HOLD as it is; a longer one is a draw as before, and so is any in a hold that a link gap cut. Before, the hold counted from the twitch and the draw took the aim before it, and **a release less than `minHoldMs` after a twitch gave no shot at all**. Live, `onPhase` reports DRAW during the twitch, then HOLD with the `sinceTimestamp` it had. Replayed on 31 recordings (25.7 million samples), 9 shots are found that were missed, none is lost, and 19 of the 2,324 others change: their hold gets longer (median 1.0 s) and gives that time back to the draw (17 shorter draws; the 2 that started at the twitch get longer). Any limit from 100 to 300 ms finds the same number of shots.
- **Known limitation:** when the window opened after an idle gap across which the bow turned, a hold, a twitch and a release now give a `LostShot`, as a hold and a release already did; before, the twitch read as a draw and the shot was kept.

### 0.10.3

- **Fix, behaviour change (`shotBoundaries`, so `DetectedShot.drawStartTimestamp`, `raiseStartTimestamp` and the start of `samples`):** the draw starts after the last pause before it, not at the last DRAW segment. Before, one sample under `holdThreshold` inside a draw cut it in two and only its last piece was kept, a twitch over `drawThreshold` during the aim read as a new draw, and a draw that tipped the bow over `raiseEndTiltDeg` (10°) by itself started only once the bow was back; the time lost by the draw went to the raise. The pause is 100 ms under 8°/s (`pauseMinMs`, `pauseThreshold`) and within `raiseEndTiltDeg` of the aim, then a movement over `drawThreshold`, both read on the gyro averaged over 100 ms, that starts at least 300 ms before the hold (`drawMinMs`: what starts later is a correction of the aim). With no such pause (the raise runs into the draw), nothing changes. The `samples` of a shot without a raise start at that draw start when it comes before the last DRAW segment. On 2,323 recorded arrows, 1,013 draws move (median 0.4 s), the draws under 0.3 s go from 124 to 24 and the spread of the draw inside a session (median absolute deviation) from 242 to 179 ms. `detectPhases`, the hold and the release do not change.
- **Known limitations:** after a twitch over `drawThreshold` during the aim, the hold still starts again at the twitch, as documented (HOLD goes back to DRAW), so the draw then runs up to that new hold, or starts at the twitch when no pause precedes the draw. A movement in the aim that starts 300 ms or more before the hold, after a pause, still reads as the draw. The `samples` of a shot without a raise do not hold the pause before its draw, so `shotBoundaries` run on them can give a later draw start: use the shot's timestamps.

### 0.10.2

- **Fix, behaviour change (more `LostShot` reports, and some shots that were lost):** a link gap that cuts a DRAW before any release, or a gap while idle across which the bow's gravity turned by `raiseMinTiltDeg` (20°) or more, is now watched too; 0.10.0 watched only a gap that cut a HOLD, so a release inside a gap that began in a draw, or a release seen after an idle gap, was lost with no report. After a turned idle gap, the window opens at the first sample after the gap as a DRAW. A hold and a release seen straight after it (the link back during the aim) are reported as a `LostShot` and give no shot, and that arrow's samples are not kept: a bow resting at its new attitude and then jolted over 2 g reads the same, and a banner the archer can dismiss is preferred to a ghost arrow (before, nothing was reported). A draw seen after the gap gives a shot as usual. A bow that did not turn across an idle gap stays idle as before, so a jolt on a bow at rest after a reconnect is still not a shot. Such a gap is judged when a release follows it: it is reported if the bow over the last second before the gap was within `raiseEndTiltDeg` (10°) of that release's aim and the bow in the 100 ms after the gap was not, so a raise cut by the gap is not reported when its shot follows. With no release, it is reported when the gap leaves the window, at `flush()` or when the window is dropped, unless the bow after the gap is within 10° of its attitude before it; this can come up to about 30 s after the gap. A draw gap whose last second before it was dropped by a long draw's restart is reported, its attitude being unknown. A gap still open when another one comes is judged then, as at a reset, before the new one replaces it (before, any open gap was dropped silently). For these gaps `LostShot.holdStartTimestamp` is where that last second starts. Expect more `LostShot` reports: a raise cut by a gap then let down, or a bow lowered during an idle gap, now reports one. A shot whose release was in a gap that cut its draw and whose bow is back within 10° of the aim 100 ms after the gap, or whose draw was blended with the raise in the last second before the gap, is still lost silently.
- **Fix:** after its 2 s back-off, the keeper no longer replaces a connect another path started meanwhile (a direct connect from a scan or the app) while that connect is still being set up: it waits for that connect to end (CONNECTED or DISCONNECTED, bounded by the manager's 20 s watchdog) and issues its pending connect only if the link did not come up. Before, the replacement could cost 10 to 17 s more of outage.
- **Fix:** `keep()` called while the keeper's own pending connect waits (a second `keep()` during an outage) no longer stops the keeper: before, it cancelled the loop and started none, so there were no more renewals and no scan until the next drop. `keep()` now starts the loop whenever no link is up; the loop renews a waiting pending connect at once and waits for a connect another path is setting up.
- **Fix:** the stream watchdog no longer counts the time the sample listeners take as silence: while samples are being delivered, it waits instead of probing. Before, a listener that blocked the BLE thread for about 1.5 s made it probe, and the probe's answer, queued behind that thread, came too late, so a healthy link was dropped as `LINK_LOST`. A listener that never returns now never trips the watchdog either.
- **Fix:** a late `STATE_DISCONNECTED` or write answer from a GATT that `connect()` already replaced is ignored. Before, a late drop marked the new link DISCONNECTED, cleared its device, its write characteristic (so every setting write, the rate included, was skipped silently) and its watchdogs, and emitted a `LinkDrop`; a late write answer released the new link's next write before its own answer. `connect()` now lets go of the old GATT before it closes it, and a `STATE_DISCONNECTED` is acted on only for the GATT the manager holds, so a drop the old GATT reports while it is being closed no longer ends the new attempt either. Only a callback already in flight when the old GATT was closed can do this.
- **Fix:** after skipped bytes, a `55 71` register reply is taken only when a header or the end of the notification follows it, as a `55 61` frame already was. Before, a `55 71` inside a payload could be read as a reply and set `rateMismatch`, raise `restartNeeded` or give a wrong battery value. The odds were negligible (about 2⁻³² per position).
- **Fix:** a `disconnect()` on another thread can no longer fall between a posted connect's check and the assignment of its GATT, which left a link opening after the disconnect. Witness calls both on Main, where this cannot happen.
- **For callers:** `flush()` empties the window, so a consumer that flushes on every link drop never shows the detector the gap and gets no `LostShot` for it, whatever phase the gap cut. Flush on a drop only when a release is pending (the last `onPhase` was RELEASE or FOLLOW_THROUGH).
- **Known limitation:** after a gap while idle across which the bow turned 20° or more, with no shot after it (a bow lowered, put down or picked up while the link was out), a `LostShot` is reported when the gap leaves the window, at `flush()` or at a reset, unless the bow is back within 10° of its attitude before the gap. Expect such false banners after an outage at rest; the archer dismisses them.
- **Known limitation:** `connect()`, `connectByAddress()` and the GATT callbacks are meant for Main. Called on another thread, `connect()` still changes the manager's link, flags and watchdogs with no lock against a callback running at the same time; only the posted GATT opening is guarded against `disconnect()`. A callback that would come in the microseconds between `connectGatt` returning and its GATT being stored is taken for a stranger's. Witness calls them on Main.
- **Not changed:** frames delayed rather than lost (a burst after a stall) are still dated by their arrival, so a release inside such a burst can be dated up to the stall late. Whether the WT9011DCL queues frames through a fade needs a device measurement first (`runClockCheck` near the edge of range).

### 0.10.1

- **Performance:** from a draw on, the detector resumes the phase detection where the previous sample left it instead of running it again over the whole window: a sample costs the samples of the release look-ahead (200 ms), not the window (up to `maxDrawMs` plus `idleKeepMs`). Deliveries are unchanged: the 0.9.1 golden streams give the same deliveries, and the resumed phases equal a full detection at every length of 300 seeded streams.
- **Fix:** an answer to the MTU request that comes after the request was given up (2 s) no longer releases the next settings write while the one in flight is unanswered: only an answer while the request itself is in flight advances the write queue. An exchange the sensor starts while our request is in flight still cannot be told from our answer.
- **Fix:** a HOLD cut by a link gap and still open when the timestamps restart (`resetRecordingTimestamp`) is dropped instead of reported as a `LostShot`: its timestamps belong to the recording that ended.
- **Behaviour change:** `LinkStats.listenerFailures` counts runs of failures: a sample listener that throws counts once, until a call to it succeeds (or the next link-up). Before, it counted every failed call, so a listener throwing on every sample updated `linkStats` on every sample. The log stays at most every 10 s per listener.

### 0.10.0

Drops the `:archery` API no app uses: Witness is the only consumer. **Breaking:** the removed symbols below fail to compile; code that used none of them only needs a recompile (`BowMovementMetrics` and the `ShotCycleDetector` constructor change shape, so this release is **not binary-compatible**). Adds `onShotLostInGap`.

- **Removed:** `ShotErrorClassifier` (with `ShotError` and `ClassificationResult`), `ShotComparison` (with `Summary`), `ShotComparisonView` (with `ShotTrace`), `LiveAim` (with `Point`), `LiveAimView` and `ShotTraceView` (with `TracePoint`, `samplesToTrace`, `setTrace`, `startReplay`, `stopReplay`).
- **Removed:** the movement scores: `BowMovementAnalyzer.analyze`, `BowMovementAnalyzer.computeMetrics`, `BowMovementAnalyzer.ShotAnalysis`, and the `BowMovementMetrics` fields `holdScore`, `releaseScore`, `followThroughScore`, `totalScore`, `cantAngle` and `holdStdDev`. `BowMovementMetrics` keeps `holdTimeMs`, unchanged, and `DetectedShot.metrics` is still null exactly when it was.
- **New:** `ShotCycleDetector(onShotLostInGap = ...)` and `ShotCycleDetector.LostShot(holdStartTimestamp, gapStartTimestamp, gapEndTimestamp)`. A link gap (over 1 s without samples) that cuts a HOLD before any release, when that HOLD then ends in movement rather than a release, is dropped with its window, or is still open when the window is dropped or `flush()` runs, is reported once, unless the bow in the 100 ms after the gap is within `raiseEndTiltDeg` (10°) of its attitude over the first second of that HOLD (still up: the pause between a raise and the draw; a release whose bow is back near that attitude by the gap's end is therefore not reported). A movement after the gap is judged only once it is older than the 200 ms release look-ahead, so a release whose gyro crosses before its spike stays a shot. The release may have been in the gap, and the detector, as before, emits no shot for it. A let-down during the gap reads the same. The new parameter comes before `onShotDetected` and defaults to nothing, so calls by name or with a trailing lambda compile unchanged. The callback runs after `onPhase` and before `onShotDetected`, outside the lock; each runs even if an earlier one throws. Phase and shot deliveries are unchanged.
- **New:** `LinkStats.listenerFailures`, the calls to a sample listener that threw on this link. A failing listener is now logged again at most every 10 s with that count, where before only its first failure was logged and the later ones went unseen. A throwing listener still does not stop the others.
- **Build:** AGP 9.5.3, as the app, so `-Pwitmotion.local` can include this build again.
- **Known limitation, unchanged:** with the default `maxDrawMs` (30 s from the window's first draw), a draw and hold longer than that is abandoned and gives no shot (for example a 2.5 s draw then a 28 s hold, measured on 0.9.1: 27 s still gives the shot). Not fixed: a lowered bow at rest also reads HOLD, so keeping the window open through a hold would leave it unbounded. A caller may pass a larger `maxDrawMs`, at the cost of more work per sample while a window is open.
- **Performance:** an idle sample (no draw in progress) no longer reruns the phase detection over the 10 s buffer: it costs O(1). From a draw on, each sample still detects the phases over the window (at most `maxDrawMs` plus `idleKeepMs`). Deliveries are unchanged, checked against 0.9.1 on long seeded streams.
- **Fix:** a frame split across two notifications is reassembled instead of dropped: the parser keeps the cut frame's start (under 20 bytes, from its `0x55` header) and completes it with the next notification of the same link, taking it only when a header or the end of the data follows. `linkStats.skippedBytes` no longer counts a cut frame that the next notification completes.
- **Behaviour change:** after enabling the notifications, the manager requests an MTU of 247 (the size the sensor asks for itself), so a stack that missed the sensor's request still gets packed frames whole. The settings writes wait for the answer; a refused request is skipped at once and an unanswered one after 2 s, without dropping the link. When the stack already reported an MTU on this link (the sensor's own exchange), nothing is requested. Otherwise an MTU exchange the sensor starts itself does not advance the write queue, except one that lands while our request is in flight, which cannot be told from our answer.

### 0.9.1

Fixes a stale battery value. Public API unchanged.

- **Fix:** `batteryLevel` (back to -1) and `batteryVolts` (back to null) now clear when the link drops, on `disconnect()` and at every link-up, so a new sensor never shows the previous one's battery until its own first reply. Before, they were never reset: after switching sensors the battery line kept the old volts and percentage for 1 to 2 s.

### 0.9.0

Adds the sensor info and the actions on the sensor. Public API: `SensorInfo`, `readInfo`, `batteryVolts`, `saveConfig`, `forceInstallation`, `factoryReset`, `writeName`, `isValidName`; binary-compatible with 0.8.3 otherwise. The link-up sequence is unchanged. Not yet checked on hardware: the effect of `forceInstallation`, `factoryReset` (what the default configuration covers, whether the sensor reboots or the link drops), `writeName` (whether the unlock or a save is needed, when the name changes) and the reads of `readInfo` (and the offsets' scale).

- **New:** `batteryVolts`, register 0x64 in volts (`StateFlow<Float?>`, null until the first reply), updated with `batteryLevel`.
- **New:** `readInfo()` and `SensorInfo`: the firmware version, the temperature and the calibration offsets, read on demand (the link-up does not change); it also requests the battery (`0x64`), so `batteryLevel` and `batteryVolts` can update. A field is null when its reply did not come within the timeout. Not checked on a WT9011DCL.
- **New:** `saveConfig()` (the current registers to the flash) and `forceInstallation()` (`installation` saved, read back, `restartNeeded` raised until `acknowledgeRestart()`). Both wait for the link-up read, and they return `false` with nothing written while disconnected or during a clock check. Both send the save bytes 0.8.3 already sends at link-up and in the calibration. Not checked on a WT9011DCL: the effect of the forced installation.
- **New:** `factoryReset()`: the sensor's default configuration, expected to be saved, then the link-up settings and read-backs again. It re-arms the rate rewrite and raises no restart flag. Not checked on a WT9011DCL.
- **New:** `writeName(name)` and `ImuSensorManager.isValidName(name)`. The name is « WT » followed by 1 to 14 letters, digits, `-` or `_`, so the library's scans still see the sensor. It is expected to be taken at the sensor's next boot, which is not checked; it raises no restart flag. Not checked on a WT9011DCL.

### 0.8.3

Keeps the sensor's saved installation as set: the installation is read at link-up, saved when it differs, and a restart flag tells when the sensor must be switched off and on. Public API: two `LinkStats` fields and `acknowledgeRestart()`, binary-compatible with 0.8.2 otherwise.

- **Behaviour change:** at every link-up the manager reads the installation register (0x23) before it writes the settings. The sensor applies the installation saved in its flash at boot (in vertical, its raw accelerations and rotation rates are turned a quarter turn about X), and the read-back after the write always matches, so only this read shows the boot state.
- **Behaviour change:** when the boot value differs from `installation` (an unknown code counts as different), the manager writes `installation`, saves the configuration to the flash and reads the register again, once per link. When it matches, nothing extra is written or saved.
- **New:** `LinkStats.installationAtLinkUp` (register 0x23 read at link-up before the manager writes anything: the boot value, unless something wrote it since the sensor started) and `LinkStats.restartNeeded` (true after such a save: the sensor applies it at its next boot, and its raw accelerations and rotation rates keep the old installation until then). The flag stays true for that sensor address on every later link-up, because the register read is the live one, until the new `acknowledgeRestart()` or the end of the process.
- **Behaviour change:** `runClockCheck` waits up to 2 s for the link-up read to be answered before it writes anything, so the save cannot store its output-content write.

### 0.8.2

Fixes three rare connect cases. Public API unchanged: binary-compatible with 0.8.1.

- **Behaviour change:** every refusal of a pending connect (`connectByAddress(..., pending = true)`) that cannot be opened ends as `DISCONNECTED` with `LinkDrop(null, LINK_LOST, null)`. This covers no adapter, an invalid address, a `SecurityException` and no GATT. Before, only the no-GATT refusal emitted the drop. A direct connect's refusals are unchanged.
- **Fix:** a connect called off the main thread posts its GATT open. That post now opens nothing when a `disconnect()` or a newer connect runs first. Before, it still opened a GATT over the newer one, or, when refused, cleared the newer request's `pendingConnectWaiting`.
- **Fix:** an auto-connect attempt (`tryAutoConnect`, `retryAfterUnexpectedDisconnect`) never replaces a link that is up or being set up when it would connect. This holds both during its scan and after it. The attempt then returns whether the link is up, so a retry no longer ends `Exhausted` on a live link. A pending connect that still waits may still be replaced, as before.

### 0.8.1

Makes the keeper's return faster. Public API unchanged: binary-compatible with 0.8.0.

- **Behaviour change:** while its pending connect waits, `ImuAutoConnector.keep` also runs a scan filtered on the kept address and connects directly as soon as the scan sees the sensor, instead of waiting for Android's own auto connect to notice it (the field test's 15 to 25 s return). The manager's 20 s connect watchdog bounds the direct connect.
- **Behaviour change:** the keeper scans continuously for the first 2 minutes of a loss (restarted at each pending connect issue), then 10 s per 30 s renewal. At most 4 keeper scans start in any 30 s window (Android allows 5).
- **Behaviour change:** after a failed direct connect the keeper goes back to the pending connect and starts no scan until the next renewal.
- **Behaviour change:** the keeper stops only a scan it started, and starts none while another runs. A scan another component starts while the keeper's runs returns early and sees only the kept sensor until the keeper's scan ends.
- **Behaviour change:** `stopKeeping()` also drops the keeper's own direct connect still in flight.

### 0.8.0

Adds drop causes, a stream watchdog, pending connects with a keeper, and a raise that starts at the last calm rest. **Breaking:** `ImuSensorManager.unexpectedDisconnects` changes type, and `BowMovementAnalyzer` loses `raisePauseMaxMs`. **Not binary-compatible** for code that calls the constructor of `BowMovementAnalyzer` (parameters removed and added), even `BowMovementAnalyzer()`, or `ImuSensorManager.connectByAddress` (new `pending` parameter, no `@JvmOverloads`): it fails with `NoSuchMethodError` until recompiled.

- **Breaking:** `ImuSensorManager.unexpectedDisconnects` is a `SharedFlow<LinkDrop>` (was `SharedFlow<Unit>`): collectors of `Unit` must change.
- **Breaking:** `BowMovementAnalyzer`'s `raisePauseMaxMs` parameter is removed (callers naming it no longer compile); it gains `raiseMinMs` and `raiseLookBackMs`. Callers passing arguments by position shift into the wrong parameters (`raisePauseMaxMs` sat before `raiseMaxMs`): pass them by name. A calm stretch at the aim no longer ends the raise.
- **New:** `LinkDrop(address, cause, lastSampleAt)` and `DropCause` (`LINK_LOST`, `STREAM_SILENT`).
- **New:** a 1.5 s stream watchdog: a link with no sample for 1.5 s is probed by a CCCD read. An answered read means `STREAM_SILENT`; no answer or a failed read means `LINK_LOST`. The link is then closed and the drop emitted.
- **New:** `connectByAddress(address, name, pending = true)`: an Android auto connect that waits for the sensor with no 20 s limit, random static addresses included (Android 13+). Source-compatible, but recompile (the JVM method `connectByAddress(String, String)` is gone). The stack ending the request emits a `LINK_LOST` drop; a request the stack refuses with no GATT emits `LinkDrop(null, LINK_LOST, null)` at once, and any refused request (no GATT, `SecurityException`, no adapter, invalid address) clears `pendingConnectWaiting`; all but the no-GATT case leave the state `DISCONNECTED` with no drop (the keeper retries on `DISCONNECTED` either way).
- **New:** `ImuSensorManager.pendingConnectWaiting` is public: true while a pending connect waits, so a caller can tell it from a link that is up and being set up (both report `CONNECTING`). Android can end a request silently: the flag then stays true, so callers renew.
- **New:** `ImuAutoConnector.keep(address, name)` and `stopKeeping()`: after any drop the kept sensor is reconnected without limit by pending connects (again 2 s after a failure), never by scan, never `Exhausted`. A request is renewed every 30 s only while it still waits; `keep` never replaces a link that is up or being set up. A sensor connected by other means becomes the kept one, and `retryAfterUnexpectedDisconnect()` returns at once while keeping.
- **New:** `ShotCycleDetector.RAISE_LOOK_BACK_MS` (10 s).
- **Behaviour change:** the raise starts at the last calm rest at least 20 degrees off the aim, within `RAISE_LOOK_BACK_MS` of the draw start. `raiseMaxMs` (6 s) bounds the raise from its start to the draw start, and a raise shorter than 0.5 s is not one.
- **Behaviour change:** the walk back to the rest ends at a release-grade jump: a calm release jolt is not taken for a rest.
- **Behaviour change:** `idleKeepMs` defaults to `RAISE_LOOK_BACK_MS` (was 6 s), so a raise keeps its 1 s lead. The idle buffer grows from 300 to 500 samples at 50 Hz.
- **Build:** AGP 9.5.1, as the app, so `-Pwitmotion.local` can include this build.

### 0.7.0

Adds the raise, phase boundaries, a live phase and the release rotation. Source-compatible except an exhaustive `when` over `ShotPhase`, which needs a `RAISE` branch; **not binary-compatible** for code that calls the constructors of `DetectedShot` (constructor, `copy`), `BowMovementAnalyzer` (new parameters) or `ShotCycleDetector` (`onPhase` sits before `onShotDetected`): such code fails with `NoSuchMethodError` until recompiled. `detectPhases` is unchanged.

- **New:** `ShotPhase.RAISE`, appended (`detectPhases` never emits it).
- **New:** `BowMovementAnalyzer.shotBoundaries` returns `ShotBoundaries` (raise, draw, hold and release indices), with the constructor parameters `raiseMinTiltDeg`, `raiseEndTiltDeg`, `raisePauseMaxMs` and `raiseMaxMs` (6 s; a longer movement is bow handling). A raise's rest is a calm gyro over 100 ms, not one still sample. A raise across a link gap (over 1 s without samples) is unknown.
- **New:** `DetectedShot` carries `raiseStartTimestamp`, `drawStartTimestamp`, `holdStartTimestamp` and `releaseTimestamp`, null by default; `ShotCycleDetector.RAISE_LEAD_MS` (1 s).
- **New:** `ShotCycleDetector` `onPhase` reports a `LivePhase` once per change. It runs outside the lock, before `onShotDetected`, which runs even if `onPhase` throws. Deliveries from two threads may arrive out of order: after `flush` the detector is IDLE, but the last delivery may be an older HOLD, so reset the consumer's state when recording stops. HOLD means calm after movement, not aiming: a lowered bow at rest also reads HOLD.
- **New:** `BowMovementAnalyzer.raiseEndTiltDeg` is public (10° by default), for callers checking that the bow is at the aim.
- **New:** `BowMovementAnalyzer.releaseRotation` returns `ReleaseRotation` (amplitude, peak speed, stop time).
- **Behaviour change:** `idleKeepMs` defaults to 6 s (was 2 s), enough for a raise and its pause. A raise too slow to read as a draw (under about 20°/s) must fit in it with its pause and the rest before it: a longer one reads unknown, and one within 1 s of that limit has its samples start at the buffer's start. A negative `idleKeepMs` throws `IllegalArgumentException`.
- **Behaviour change:** a shot's samples start 1 s before its raise (`RAISE_LEAD_MS`), when one is found.
- **Behaviour change:** `DetectedShot.equals`/`hashCode` include the boundary timestamps: two shots that differ only in their boundaries are no longer equal.
- **Behaviour change:** re-analysis (`analyze`/`computeMetrics`, `ShotErrorClassifier.classify`, `samplesToTrace`) reads the aim's HOLD, the one before the release, not the first HOLD; `samplesToTrace` labels any other HOLD as IDLE.
- **Behaviour change:** `DetectedWindow.drawStartMs` is now the shot's sample start (see `DetectionDiagnostics`).
- `ShotCycleDetector`: with no release within `maxDrawMs`, detection restarts at the latest draw and keeps `idleKeepMs` before it, so the raise of the shot in progress stays and the live phase is unchanged; with no newer draw in the last `maxDrawMs`, all is dropped and the phase turns IDLE. A timestamp restart whose first sample moves reports DRAW with no IDLE first; at low rates a transient DRAW of up to `releaseWindowMs` can come before RELEASE.

### 0.6.1

Fixes and small clean-ups; no API change.

- **`ShotCycleDetector` callback contract.** `onShotDetected` now runs outside the detector lock, on the thread that completed the shot (the BLE thread for `onSample`, the caller's for `flush`). A slow consumer still delays that thread, but the callback is no longer mutually exclusive with other detector calls: it may call the detector from another thread, and `onSample`/`flush` can run while it executes.
- A `ShotCycleDetector` reused across `resetRecordingTimestamp` (timestamps restarting from 0) now resets instead of keeping every old sample; a draw pending at that moment is reported to the diagnostics as a dropped window.
- Parser: after lost bytes, a `55 61` found inside a payload is no longer taken for a frame (they carry no checksum); a combined frame found after skipped bytes must be followed by a header or end the notification. Fewer phantom samples on a damaged link.
- `RegisteredImuStore.register` and `remove` are synchronized: concurrent calls no longer lose entries.
- `ImuAutoConnector` scan state (`isScanning`, `onDeviceDiscovered`) is visible across threads.
- `LiveAim.trail` only reads the samples inside the window instead of filtering the whole list on every frame.
- The rate register read-back updates `outputRateCode` and `rateMismatch` together; internal clean-ups (register read-back table, dead code).
- Release workflow: `checkout` and `upload-artifact` pinned by SHA, lint runs before publishing.

### 0.6.0

Scores change with L5, the API changes with L6 and L9; the rest are fixes.

- L1: the sample clock no longer runs ahead of real time when the sensor is faster than `outputRate`. The manager compares the rate register read back with `outputRate`, writes the rate again once per connect on a mismatch, and `LinkStats.rateMismatch` (new) tells an app to flag the session.
- L2: a scan no longer overwrites the state of a live link (`connectionState`, `isConnected()`, `runClockCheck`, auto-reconnect).
- L3: `CONNECTED` is reported once the notification enable succeeds or the first notification arrives, whichever comes first (the settings are written then, so a setter called while connecting is not lost); no notification within 5 s of the enable callback, a lost GATT callback (2 s per queued operation) or a connect that never completes (20 s) ends in a disconnect and the usual reconnect instead of a frozen link.
- L4: one failing sample listener no longer starves the others or `lastSample`.
- L5: **behaviour change.** `BowMovementMetrics.releaseScore` counts the milliseconds above the release threshold with the rate-independent `accelJump` (10 points per 20 ms, as before at 50 Hz) and `ShotErrorClassifier` takes its flinch spike from `accelJump`: the same release now scores within about 15 points at 50, 100 and 200 Hz, where it varied by 60 points. Scores and flinch detection change for recordings not sampled at 50 Hz.
- L6: **API change.** `ShotErrorClassifier` returns `CLEAN` with confidence 0.3 and details `No release`, `No follow-through` or `No euler angles` when no error is found and an input is missing, instead of `CLEAN` at 0.9. `ShotError.PUSHING` and `ShotError.HEELING`, never returned, are removed.
- L7: `ImuAutoConnector` reports success as soon as the link is up (waits for `CONNECTED` or `DISCONNECTED`, 25 s) instead of a fixed 5 s, and always stops its scan. A drop during a retry no longer restarts its 3-attempt budget, so `Exhausted` is reachable; after it, auto-reconnect resumes at the next `CONNECTING`, `CONNECTED` or `tryAutoConnect()`.
- L8: tests cover the notification and connect pipeline.
- L9: **API change.** Both modules build with `explicitApi()`. `ImuDataParser`, `GattOpQueue` and `ImuSensorManager.onDeviceDiscovered` are internal. The command byte arrays (`UNLOCK`, `SAVE_CONFIG`, `READ_*`, `ImuCalibrationHelper.*`) are getters returning a fresh array, source-compatible. `ImuSample.equals` compares every field instead of the timestamp only.
- L10: `cantAngle` and the breaking-wrist check average the roll across the +/-180 wrap (`circularMean`).

## Build & test

```bash
./gradlew testDebugUnitTest lintDebug
```

JDK 21, AGP 9.5.3, Kotlin 2.4.21, compileSdk 36, minSdk 26.

## References

- WT9011DCL-BT50 Communication Protocol, manual v25-04-06 (WitMotion PDF, not published
  online) — frames `55 61` / `55 71`, commands, register table, output rates `0x01`–`0x0B`
  (section 3.4), "the maximum amount of data uploaded via Bluetooth is 20 Bytes each time"
  (section 1), which no longer holds from 50 Hz on, where notifications pack several frames.
- WT9011DCL-BT5.0 Datasheet v23-0608 (WitMotion PDF) — 0.2–200 Hz output, 10 Hz by
  default, 115200 baud internal data interface.
- [WITMOTION/WitBluetooth_BWT901BLE5_0](https://github.com/WITMOTION/WitBluetooth_BWT901BLE5_0)
  — WitMotion's BLE 5.0 SDKs (Android, iOS, C#, Python, Unity); the Python SDK gives the
  UUIDs, register reads without unlock and the 100 ms spacing.
- [`DeviceModel.java` (Android SDK)](https://github.com/WITMOTION/WitBluetooth_BWT901BLE5_0/blob/9efaab0fdd6a06dc807bf80402e58aa91b431c6f/Android_Java/wit-example-ble5/WitSDK/src/main/java/com/wit/witsdk/Device/DeviceModel.java#L362-L388)
  — rates 1–200 Hz, 200 Hz = 11 (`0x0B`); `SendData` writes the rate then saves
  (`FF AA 00 00 00`) 100 ms later, without unlock; the SDK never calls
  `requestConnectionPriority`.
- [`Bwt901bleProcessor.cs` (C# SDK)](https://github.com/WITMOTION/WitBluetooth_BWT901BLE5_0/blob/9efaab0fdd6a06dc807bf80402e58aa91b431c6f/Windows_C%23/Wit.Example_BWT901BLE/ble5/Components/Bwt901bleProcessor.cs#L80-L107)
  — WitMotion's own clients poll registers `0x3A` (magnetic field), `0x51` (quaternion),
  `0x30` (time), and `0x64` / `0x40` (battery, temperature) in a loop.
- [WIT standard communication protocol (gitbook)](https://wit-motion.gitbook.io/witmotion-sdk/wit-standard-protocol/wit-standard-communication-protocol)
  — register `0x24` AXIS6: `0` 9-axis (magnetic heading, absolute), `1` 6-axis (integrated
  heading, relative), example `FF AA 24 01 00`; register `0x23` ORIENT as used here.
- [WitMotion BLE 5.0 protocol (gitbook)](https://wit-motion.gitbook.io/witmotion-sdk/ble-5.0-protocol/bluetooth-5.0-communication-protocol.md)
  — register read `FF AA 27 XX 00`, `55 71` reply (start register + 8 registers).
- [RGu0/WT901](https://github.com/RGu0/WT901) — Python library tested on a WT901BLE67:
  49.45 / 99.26 / 198.43 Hz measured at 50 / 100 / 200 Hz; `0x0A` gives 99.29 Hz.
- [RGu0/WT901, `docs/protocol.md`](https://github.com/RGu0/WT901/blob/main/docs/protocol.md)
  — "50 Hz 以上一次 BLE 通知可能携带多帧" (above 50 Hz one notification may carry several
  frames), 4 frames per notification at 100 Hz, firmware `10080.1.22` in registers
  `0x2E`/`0x2F`, a connection interval of about 30 ms there too.
- [FreecityDong/WT9011DCL](https://github.com/FreecityDong/WT9011DCL) — WT901BLE67 on macOS:
  about 195 Hz received at 200 Hz; unlock, rate write and save.
- [BWT901BLECL5.0 manual (Manuals+)](https://manuals.plus/wit-motion/bwt901blecl5-0-9-axis-imu-sensor-manual)
  — "Data output frequency: 0.2Hz~200Hz, 50Hz~200Hz data package transmission, default
  10HZ."
- [WitBluetooth_BWT901BLE5_0 issue #6](https://github.com/WITMOTION/WitBluetooth_BWT901BLE5_0/issues/6)
  — a WT9011DCL-BT50 on firmware `10080.1.6` at 100 Hz, with a timestamped output content
  selected through register `0x96`. No firmware is published; none is needed for packing.
- [WT901BLECL datasheet](https://cdn.robotshop.com/rbm/f83835f4-5e29-4ee0-9cc2-e49300031503/b/bf5c1f59-3b36-40a4-a5f0-e5a0eea52565/a8cd29da_wt901blecl-datasheet.pdf)
  — sister model: up to 200 Hz, 20 bytes per BLE upload; lists 200 Hz as `0x0A`, unlike
  the WT9011DCL protocol and SDK (`0x0B`).
- [Nordic Android-BLE-Library, `BleManagerHandler.java`](https://github.com/NordicSemiconductor/Android-BLE-Library/blob/da698f297c75784ca3932bc19777cde93ec7c975/ble/src/main/java/no/nordicsemi/android/ble/BleManagerHandler.java#L2915-L2922)
  — overrides the hidden `onConnectionUpdated(gatt, interval, latency, timeout, status)`
  with `@Keep` to learn the negotiated connection parameters.
- [`BluetoothGatt.requestConnectionPriority`](https://developer.android.com/reference/android/bluetooth/BluetoothGatt#requestConnectionPriority(int))
  — the Android API used; the 9–12 × 1.25 ms it requests comes from the S22's Bluetooth
  stack log.
- [WITMOTION/WitStandardProtocol_JY901 issue #14](https://github.com/WITMOTION/WitStandardProtocol_JY901/issues/14)
  — anecdote on a wired unit: 100 Hz set, about 70 Hz received, unsteady.
- [ctroncozo/witmotion_ble](https://github.com/ctroncozo/witmotion_ble) — third-party
  Python BLE client supporting 20/50/100 Hz; no measured rates.
- [Changing WT901BLECL settings (Zenn)](https://zenn.dev/fastriver/articles/wt901blecl_change_settings)
  — writes the rate to `FFE9` without unlock or save, 0.2 s between register reads.
