package fr.eande.witmotion

import android.content.Context
import com.google.common.truth.Truth.assertThat
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Covers the mid-session reconnect behavior added to close the gap where an unexpected BLE
 * drop (out of range, low battery, sensor sleep) left the sensor disconnected until the app
 * was restarted -- ImuAutoConnector.tryAutoConnect() previously ran only once, from
 * MainActivity.onCreate.
 *
 * ImuAutoConnector is constructed on `backgroundScope`: its init block starts a collector on
 * ImuSensorManager.unexpectedDisconnects that runs for the connector's whole lifetime by
 * design, which runTest's own scope would otherwise flag as an uncompleted coroutine.
 *
 * Notable gotcha, found by tracing an actual stuck test rather than assumed: advanceUntilIdle()
 * does NOT reliably drive a delay() inside a backgroundScope coroutine once the main test body
 * has no more of its own work queued -- it can return while that coroutine is still parked
 * inside delay(). advanceTimeBy(duration) + runCurrent() does drive it, and is what every test
 * here uses instead.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ImuAutoConnectorTest {

    private lateinit var store: RegisteredImuStore
    private lateinit var sensorManager: ImuSensorManager
    private lateinit var unexpectedDisconnects: MutableSharedFlow<LinkDrop>
    private val connectionState = MutableStateFlow(ImuSensorManager.ConnectionState.DISCONNECTED)
    private val connectedDevice = MutableStateFlow<ImuSensorDevice?>(null)
    private var pendingWaiting = true
    private var scanOn = false
    private var generation = 0
    private val discovered = MutableStateFlow<List<ImuSensorDevice>>(emptyList())
    private val scanStarts = mutableListOf<Pair<Long, Long>>()
    private var virtualNow: () -> Long = { 0L }
    private val kept = "DD:55:8A:E4:85:B9"
    private val onDeviceDiscoveredSlot = slot<(ImuSensorDevice) -> Unit>()

    // Covers every attempt's scan delay plus the backoff between them; see MAX_RECONNECT_ATTEMPTS
    // / RECONNECT_BACKOFF_MS in ImuAutoConnector -- 3 attempts of 5s scans + (3s + 6s) backoff.
    private val fullRetrySequenceMs = 30_000L

    @Before
    fun setUp() {
        val prefs = RuntimeEnvironment.getApplication()
            .getSharedPreferences("test_prefs", Context.MODE_PRIVATE)
        prefs.edit().clear().apply()
        store = RegisteredImuStore(prefs)

        unexpectedDisconnects = MutableSharedFlow(extraBufferCapacity = 1)
        sensorManager = mockk(relaxed = true) {
            every { unexpectedDisconnects } returns this@ImuAutoConnectorTest.unexpectedDisconnects
            every { onDeviceDiscovered = capture(onDeviceDiscoveredSlot) } just Runs
            every { connectionState } returns this@ImuAutoConnectorTest.connectionState
            every { pendingConnectWaiting } answers { pendingWaiting }
            every { connectedDevice } returns this@ImuAutoConnectorTest.connectedDevice
            every { scanning } answers { scanOn }
            every { discoveredDevices } returns discovered
            every { scanGeneration } answers { generation }
            every { scanFor(any(), any()) } answers {
                scanOn = true
                generation++
                discovered.value = emptyList()
                scanStarts.add(virtualNow() to secondArg())
            }
            every { stopScan() } answers { scanOn = false }
            every { connectByAddress(any(), any(), any()) } answers {
                scanOn = false
                this@ImuAutoConnectorTest.connectionState.value = ImuSensorManager.ConnectionState.CONNECTING
            }
            every { connect(any()) } answers { this@ImuAutoConnectorTest.connectionState.value = ImuSensorManager.ConnectionState.CONNECTING }
        }
    }

    @Test
    fun `retryAfterUnexpectedDisconnect does nothing when already connected`() = runTest {
        every { sensorManager.isConnected() } returns true
        store.register("AA:BB:CC:DD:EE:FF", "WT9011DCL")
        val connector = ImuAutoConnector(sensorManager, store, backgroundScope)

        connector.retryAfterUnexpectedDisconnect()
        advanceTimeBy(fullRetrySequenceMs)
        runCurrent()

        verify(exactly = 0) { sensorManager.startScan(any()) }
    }

    @Test
    fun `retryAfterUnexpectedDisconnect does nothing with no registered devices`() = runTest {
        every { sensorManager.isConnected() } returns false
        val connector = ImuAutoConnector(sensorManager, store, backgroundScope)

        connector.retryAfterUnexpectedDisconnect()
        advanceTimeBy(fullRetrySequenceMs)
        runCurrent()

        verify(exactly = 0) { sensorManager.startScan(any()) }
    }

    @Test
    fun `retryAfterUnexpectedDisconnect gives up after the bounded number of attempts`() = runTest {
        every { sensorManager.isConnected() } returns false
        store.register("AA:BB:CC:DD:EE:FF", "WT9011DCL")
        val connector = ImuAutoConnector(sensorManager, store, backgroundScope)
        val events = mutableListOf<ImuAutoConnector.ReconnectEvent>()
        backgroundScope.launch { connector.reconnectEvents.collect { events.add(it) } }

        connector.retryAfterUnexpectedDisconnect()
        // Discovery is never simulated, so every attempt fails -- the loop must stop on its
        // own rather than scanning forever.
        advanceTimeBy(fullRetrySequenceMs)
        runCurrent()

        verify(exactly = 3) { sensorManager.startScan(any()) }
        assertThat(events).containsExactly(
            ImuAutoConnector.ReconnectEvent.Started,
            ImuAutoConnector.ReconnectEvent.Exhausted
        ).inOrder()
    }

    @Test
    fun `retryAfterUnexpectedDisconnect succeeds when a registered device is discovered`() = runTest {
        every { sensorManager.isConnected() } returns false
        store.register("AA:BB:CC:DD:EE:FF", "WT9011DCL")
        val connector = ImuAutoConnector(sensorManager, store, backgroundScope)
        val events = mutableListOf<ImuAutoConnector.ReconnectEvent>()
        backgroundScope.launch { connector.reconnectEvents.collect { events.add(it) } }

        connector.retryAfterUnexpectedDisconnect()
        runCurrent() // let the first attempt run up to its scan delay, capturing onDeviceDiscovered
        onDeviceDiscoveredSlot.captured.invoke(ImuSensorDevice("AA:BB:CC:DD:EE:FF", "WT9011DCL", rssi = -50))
        advanceTimeBy(300)
        connectionState.value = ImuSensorManager.ConnectionState.CONNECTED
        advanceTimeBy(fullRetrySequenceMs)
        runCurrent()

        verify(exactly = 1) { sensorManager.connect(match { it.address == "AA:BB:CC:DD:EE:FF" }) }
        assertThat(events).containsExactly(
            ImuAutoConnector.ReconnectEvent.Started,
            ImuAutoConnector.ReconnectEvent.Succeeded
        ).inOrder()
    }

    @Test
    fun `an unexpected disconnect from ImuSensorManager triggers a reconnect attempt`() = runTest {
        every { sensorManager.isConnected() } returns false
        store.register("AA:BB:CC:DD:EE:FF", "WT9011DCL")
        ImuAutoConnector(sensorManager, store, backgroundScope)
        runCurrent() // let the init-block collector actually subscribe before emitting

        unexpectedDisconnects.tryEmit(LinkDrop(null, DropCause.LINK_LOST, null))
        advanceTimeBy(fullRetrySequenceMs)
        runCurrent()

        verify(atLeast = 1) { sensorManager.startScan(any()) }
    }

    @Test
    fun `tryAutoConnect onlyIfSingle connects the only registered device that answered, after the scan`() = runTest {
        every { sensorManager.isConnected() } returns false
        store.register("AA:BB:CC:DD:EE:FF", "WT9011DCL")
        val connector = ImuAutoConnector(sensorManager, store, backgroundScope)

        connector.tryAutoConnect(onlyIfSingle = true)
        runCurrent()
        onDeviceDiscoveredSlot.captured.invoke(ImuSensorDevice("AA:BB:CC:DD:EE:FF", "WT9011DCL", rssi = -50))
        onDeviceDiscoveredSlot.captured.invoke(ImuSensorDevice("11:22:33:44:55:66", "WT901BLE67", rssi = -60))
        runCurrent()
        verify(exactly = 0) { sensorManager.connect(any()) }
        advanceTimeBy(6_000)
        runCurrent()

        verify(exactly = 1) { sensorManager.connect(match { it.address == "AA:BB:CC:DD:EE:FF" }) }
    }

    @Test
    fun `tryAutoConnect onlyIfSingle does not replace a link that came up or is being set up during its scan`() = runTest {
        var up = false
        var settingUp = false
        every { sensorManager.isConnected() } answers { up }
        every { sensorManager.isConnecting() } answers { settingUp }
        store.register("AA:BB:CC:DD:EE:FF", "WT9011DCL")
        val connector = ImuAutoConnector(sensorManager, store, backgroundScope)

        connector.tryAutoConnect(onlyIfSingle = true)
        runCurrent()
        onDeviceDiscoveredSlot.captured.invoke(ImuSensorDevice("AA:BB:CC:DD:EE:FF", "WT9011DCL", rssi = -50))
        up = true
        advanceTimeBy(6_000)
        runCurrent()
        verify(exactly = 0) { sensorManager.connect(any()) }

        up = false
        connector.tryAutoConnect(onlyIfSingle = true)
        runCurrent()
        onDeviceDiscoveredSlot.captured.invoke(ImuSensorDevice("AA:BB:CC:DD:EE:FF", "WT9011DCL", rssi = -50))
        settingUp = true
        pendingWaiting = false
        advanceTimeBy(6_000)
        runCurrent()
        verify(exactly = 0) { sensorManager.connect(any()) }
    }

    @Test
    fun `tryAutoConnect onlyIfSingle may replace a pending connect that still waits`() = runTest {
        var connecting = false
        every { sensorManager.isConnected() } returns false
        every { sensorManager.isConnecting() } answers { connecting }
        store.register("AA:BB:CC:DD:EE:FF", "WT9011DCL")
        val connector = ImuAutoConnector(sensorManager, store, backgroundScope)

        connector.tryAutoConnect(onlyIfSingle = true)
        runCurrent()
        onDeviceDiscoveredSlot.captured.invoke(ImuSensorDevice("AA:BB:CC:DD:EE:FF", "WT9011DCL", rssi = -50))
        connecting = true
        pendingWaiting = true
        advanceTimeBy(6_000)
        runCurrent()

        verify(exactly = 1) { sensorManager.connect(match { it.address == "AA:BB:CC:DD:EE:FF" }) }
    }

    @Test
    fun `a retry does not connect over a link that came up before its device was seen`() = runTest {
        var up = false
        every { sensorManager.isConnected() } answers { up }
        store.register("AA:BB:CC:DD:EE:FF", "WT9011DCL")
        val connector = ImuAutoConnector(sensorManager, store, backgroundScope)

        connector.retryAfterUnexpectedDisconnect()
        runCurrent()
        up = true
        onDeviceDiscoveredSlot.captured.invoke(ImuSensorDevice("AA:BB:CC:DD:EE:FF", "WT9011DCL", rssi = -50))
        runCurrent()

        verify(exactly = 0) { sensorManager.connect(any()) }
    }

    @Test
    fun `a retry whose last attempt sees its device while a link came up succeeds, not exhausted`() = runTest {
        var up = false
        every { sensorManager.isConnected() } answers { up }
        store.register("AA:BB:CC:DD:EE:FF", "WT9011DCL")
        val connector = ImuAutoConnector(sensorManager, store, backgroundScope)
        val events = mutableListOf<ImuAutoConnector.ReconnectEvent>()
        backgroundScope.launch { connector.reconnectEvents.collect { events.add(it) } }

        connector.retryAfterUnexpectedDisconnect()
        advanceTimeBy(19_500) // attempts 1 and 2 (5 s scans, 3 s and 6 s back-offs) found nothing; attempt 3 is scanning
        runCurrent()
        up = true
        onDeviceDiscoveredSlot.captured.invoke(ImuSensorDevice("AA:BB:CC:DD:EE:FF", "WT9011DCL", rssi = -50))
        advanceTimeBy(fullRetrySequenceMs)
        runCurrent()

        verify(exactly = 3) { sensorManager.startScan(any()) }
        verify(exactly = 0) { sensorManager.connect(any()) }
        assertThat(events).containsExactly(ImuAutoConnector.ReconnectEvent.Started, ImuAutoConnector.ReconnectEvent.Succeeded).inOrder()
    }

    @Test
    fun `tryAutoConnect onlyIfSingle does not pick between two registered devices`() = runTest {
        every { sensorManager.isConnected() } returns false
        store.register("AA:BB:CC:DD:EE:FF", "WT9011DCL")
        store.register("11:22:33:44:55:66", "WT901BLE67")
        val connector = ImuAutoConnector(sensorManager, store, backgroundScope)

        connector.tryAutoConnect(onlyIfSingle = true)
        runCurrent()
        onDeviceDiscoveredSlot.captured.invoke(ImuSensorDevice("AA:BB:CC:DD:EE:FF", "WT9011DCL", rssi = -50))
        onDeviceDiscoveredSlot.captured.invoke(ImuSensorDevice("11:22:33:44:55:66", "WT901BLE67", rssi = -60))
        onDeviceDiscoveredSlot.captured.invoke(ImuSensorDevice("AA:BB:CC:DD:EE:FF", "WT9011DCL", rssi = -48))
        advanceTimeBy(6_000)
        runCurrent()

        verify(exactly = 0) { sensorManager.connect(any()) }
        verify { sensorManager.stopScan() }
    }

    @Test
    fun `tryAutoConnect leaves an attempt in flight alone`() = runTest {
        every { sensorManager.isConnected() } returns false
        store.register("AA:BB:CC:DD:EE:FF", "WT9011DCL")
        val connector = ImuAutoConnector(sensorManager, store, backgroundScope)

        connector.tryAutoConnect()
        runCurrent()
        connector.tryAutoConnect(onlyIfSingle = true)
        runCurrent()

        verify(exactly = 1) { sensorManager.startScan(any()) }
    }

    @Test
    fun `auto-connect scans only for the registered sensors, so it works with the screen off`() = runTest {
        every { sensorManager.isConnected() } returns false
        store.register("AA:BB:CC:DD:EE:FF", "WT9011DCL")
        store.register("11:22:33:44:55:66", "WT901BLE67")
        val connector = ImuAutoConnector(sensorManager, store, backgroundScope)

        connector.tryAutoConnect()
        runCurrent()

        verify(exactly = 1) { sensorManager.startScan(match { it?.toSet() == setOf("AA:BB:CC:DD:EE:FF", "11:22:33:44:55:66") }) }
    }

    @Test
    fun `tryAutoConnect returns the attempt for a caller to wait on`() = runTest {
        every { sensorManager.isConnected() } returns false
        store.register("AA:BB:CC:DD:EE:FF", "WT9011DCL")
        val connector = ImuAutoConnector(sensorManager, store, backgroundScope)

        val attempt = connector.tryAutoConnect()
        runCurrent()
        assertThat(attempt!!.isActive).isTrue()
        assertThat(connector.tryAutoConnect()).isSameInstanceAs(attempt)
        advanceTimeBy(6_000)
        runCurrent()

        assertThat(attempt.isCompleted).isTrue()
        every { sensorManager.isConnected() } returns true
        assertThat(connector.tryAutoConnect()).isNull()
    }

    @Test
    fun `tryAutoConnect does nothing while a connection is being set up`() = runTest {
        every { sensorManager.isConnected() } returns false
        every { sensorManager.isConnecting() } returns true
        store.register("AA:BB:CC:DD:EE:FF", "WT9011DCL")
        val connector = ImuAutoConnector(sensorManager, store, backgroundScope)

        assertThat(connector.tryAutoConnect(onlyIfSingle = true)).isNull()
        runCurrent()

        verify(exactly = 0) { sensorManager.startScan(any()) }
    }

    private fun TestScope.reconnectWithDiscovery(): List<ImuAutoConnector.ReconnectEvent> {
        every { sensorManager.isConnected() } returns false
        store.register("AA:BB:CC:DD:EE:FF", "WT9011DCL")
        val connector = ImuAutoConnector(sensorManager, store, backgroundScope)
        val events = mutableListOf<ImuAutoConnector.ReconnectEvent>()
        backgroundScope.launch { connector.reconnectEvents.collect { events.add(it) } }
        connector.retryAfterUnexpectedDisconnect()
        runCurrent()
        onDeviceDiscoveredSlot.captured.invoke(ImuSensorDevice("AA:BB:CC:DD:EE:FF", "WT9011DCL", rssi = -50))
        return events
    }

    @Test
    fun `a reconnect succeeds as soon as the link is up, not after the scan duration`() = runTest {
        val events = reconnectWithDiscovery()

        advanceTimeBy(300)
        connectionState.value = ImuSensorManager.ConnectionState.CONNECTED
        runCurrent()

        assertThat(events).containsExactly(
            ImuAutoConnector.ReconnectEvent.Started,
            ImuAutoConnector.ReconnectEvent.Succeeded
        ).inOrder()
        verify { sensorManager.stopScan() }
    }

    @Test
    fun `a connect that fails after connect() was called is not reported as a success`() = runTest {
        val events = reconnectWithDiscovery()

        advanceTimeBy(1_000)
        connectionState.value = ImuSensorManager.ConnectionState.DISCONNECTED
        advanceTimeBy(5_000)
        runCurrent()

        assertThat(events).containsExactly(ImuAutoConnector.ReconnectEvent.Started)
        verify(exactly = 2) { sensorManager.startScan(any()) }
    }

    @Test
    fun `a connect that never completes is given up after 25 s`() = runTest {
        val events = reconnectWithDiscovery()

        advanceTimeBy(24_000)
        runCurrent()
        verify(exactly = 1) { sensorManager.startScan(any()) }
        advanceTimeBy(2_000) // 25 s timeout, then 3 s backoff before the next scan
        advanceTimeBy(3_000)
        runCurrent()

        assertThat(events).containsExactly(ImuAutoConnector.ReconnectEvent.Started)
        verify(exactly = 2) { sensorManager.startScan(any()) }
    }

    @Test
    fun `cancelling an attempt stops its scan`() = runTest {
        every { sensorManager.isConnected() } returns false
        store.register("AA:BB:CC:DD:EE:FF", "WT9011DCL")
        val connector = ImuAutoConnector(sensorManager, store, backgroundScope)

        connector.tryAutoConnect()
        runCurrent()
        verify(exactly = 0) { sensorManager.stopScan() }
        connector.cancel()
        runCurrent()

        verify(exactly = 1) { sensorManager.stopScan() }
    }

    @Test
    fun `repeated drops during a retry end in Exhausted after 3 attempts, the budget is not reset`() = runTest {
        every { sensorManager.isConnected() } returns false
        store.register("AA:BB:CC:DD:EE:FF", "WT9011DCL")
        val connector = ImuAutoConnector(sensorManager, store, backgroundScope)
        val events = mutableListOf<ImuAutoConnector.ReconnectEvent>()
        backgroundScope.launch { connector.reconnectEvents.collect { events.add(it) } }
        runCurrent()

        connector.retryAfterUnexpectedDisconnect()
        for (backoff in listOf(3_000L, 6_000L, 0L)) {
            runCurrent()
            onDeviceDiscoveredSlot.captured.invoke(ImuSensorDevice("AA:BB:CC:DD:EE:FF", "WT9011DCL", rssi = -50))
            advanceTimeBy(500)
            connectionState.value = ImuSensorManager.ConnectionState.DISCONNECTED
            unexpectedDisconnects.tryEmit(LinkDrop(null, DropCause.LINK_LOST, null))
            runCurrent()
            advanceTimeBy(backoff)
        }
        runCurrent()

        verify(exactly = 3) { sensorManager.startScan(any()) }
        assertThat(events).containsExactly(
            ImuAutoConnector.ReconnectEvent.Started,
            ImuAutoConnector.ReconnectEvent.Exhausted
        ).inOrder()
    }

    @Test
    fun `an external connect that fails after Exhausted gets its own retry`() = runTest {
        every { sensorManager.isConnected() } returns false
        store.register("AA:BB:CC:DD:EE:FF", "WT9011DCL")
        val connector = ImuAutoConnector(sensorManager, store, backgroundScope)
        val events = mutableListOf<ImuAutoConnector.ReconnectEvent>()
        backgroundScope.launch { connector.reconnectEvents.collect { events.add(it) } }
        runCurrent()
        connector.retryAfterUnexpectedDisconnect()
        advanceTimeBy(fullRetrySequenceMs)
        runCurrent()
        assertThat(events).containsExactly(ImuAutoConnector.ReconnectEvent.Started, ImuAutoConnector.ReconnectEvent.Exhausted).inOrder()

        connectionState.value = ImuSensorManager.ConnectionState.CONNECTING // SensorPresenceService.connectByAddress
        runCurrent()
        connectionState.value = ImuSensorManager.ConnectionState.DISCONNECTED
        unexpectedDisconnects.tryEmit(LinkDrop(null, DropCause.LINK_LOST, null))
        runCurrent()

        assertThat(events.last()).isEqualTo(ImuAutoConnector.ReconnectEvent.Started)
        verify(exactly = 4) { sensorManager.startScan(any()) }
    }

    private val drop = LinkDrop(kept, DropCause.LINK_LOST, null)

    private fun TestScope.keeping(): Pair<ImuAutoConnector, MutableList<ImuAutoConnector.ReconnectEvent>> {
        every { sensorManager.isConnected() } returns true
        virtualNow = { testScheduler.currentTime }
        val connector = ImuAutoConnector(sensorManager, store, backgroundScope) { testScheduler.currentTime }
        val events = mutableListOf<ImuAutoConnector.ReconnectEvent>()
        backgroundScope.launch { connector.reconnectEvents.collect { events.add(it) } }
        connector.keep(kept, "WT9011DCL")
        every { sensorManager.isConnected() } returns false
        connectionState.value = ImuSensorManager.ConnectionState.DISCONNECTED
        return connector to events
    }

    @Test
    fun `while keeping, a drop issues a pending connect to the kept address, never a scan-based retry`() = runTest {
        store.register("AA:BB:CC:DD:EE:FF", "WT9011DCL")
        val (_, events) = keeping()
        runCurrent()

        unexpectedDisconnects.emit(drop)
        runCurrent()

        verify(exactly = 1) { sensorManager.connectByAddress(kept, "WT9011DCL", true) }
        verify(exactly = 0) { sensorManager.connect(any()) }
        verify(exactly = 0) { sensorManager.startScan(any()) }
        assertThat(events).containsExactly(ImuAutoConnector.ReconnectEvent.Started)
    }

    @Test
    fun `ten failed pending connects lead to ten more, 2 s apart, never Exhausted`() = runTest {
        val (_, events) = keeping()
        runCurrent()
        unexpectedDisconnects.emit(drop)
        runCurrent()

        repeat(10) { i ->
            connectionState.value = ImuSensorManager.ConnectionState.DISCONNECTED
            runCurrent()
            advanceTimeBy(ImuAutoConnector.KEEP_RETRY_MS - 1)
            runCurrent()
            verify(exactly = i + 1) { sensorManager.connectByAddress(kept, "WT9011DCL", true) }
            advanceTimeBy(1)
            runCurrent()
        }

        verify(exactly = 11) { sensorManager.connectByAddress(kept, "WT9011DCL", true) }
        assertThat(events).containsExactly(ImuAutoConnector.ReconnectEvent.Started)
    }

    @Test
    fun `Started on the drop, Succeeded when the link is back`() = runTest {
        val (_, events) = keeping()
        runCurrent()

        unexpectedDisconnects.emit(drop)
        runCurrent()
        connectionState.value = ImuSensorManager.ConnectionState.CONNECTED
        runCurrent()

        assertThat(events).containsExactly(
            ImuAutoConnector.ReconnectEvent.Started,
            ImuAutoConnector.ReconnectEvent.Succeeded
        ).inOrder()
    }

    @Test
    fun `a pending connect still waiting is renewed every 30 s`() = runTest {
        keeping()
        runCurrent()
        unexpectedDisconnects.emit(drop)
        runCurrent()

        advanceTimeBy(61_000)
        runCurrent()

        verify(exactly = 3) { sensorManager.connectByAddress(kept, "WT9011DCL", true) }
    }

    @Test
    fun `a second drop while the loop runs is ignored`() = runTest {
        val (_, events) = keeping()
        runCurrent()

        unexpectedDisconnects.emit(drop)
        runCurrent()
        unexpectedDisconnects.emit(drop)
        runCurrent()

        verify(exactly = 1) { sensorManager.connectByAddress(kept, "WT9011DCL", true) }
        assertThat(events).containsExactly(ImuAutoConnector.ReconnectEvent.Started)
    }

    @Test
    fun `stopKeeping cancels the keeper's pending connect and issues nothing after`() = runTest {
        val (connector, _) = keeping()
        runCurrent()
        unexpectedDisconnects.emit(drop)
        runCurrent()

        connector.stopKeeping()
        connectionState.value = ImuSensorManager.ConnectionState.DISCONNECTED
        advanceTimeBy(60_000)
        runCurrent()

        verify { sensorManager.cancelPendingConnect() }
        verify(exactly = 1) { sensorManager.connectByAddress(any(), any(), any()) }
    }

    @Test
    fun `a sensor connected by hand while keeping becomes the kept one`() = runTest {
        keeping()
        runCurrent()

        connectedDevice.value = ImuSensorDevice("11:22:33:44:55:66", "WT901BLE67")
        runCurrent()
        connectionState.value = ImuSensorManager.ConnectionState.DISCONNECTED
        unexpectedDisconnects.emit(LinkDrop("99:99:99:99:99:99", DropCause.LINK_LOST, null))
        runCurrent()

        verify(exactly = 1) { sensorManager.connectByAddress("11:22:33:44:55:66", "WT901BLE67", true) }
    }

    @Test
    fun `keep with no link up or coming up issues a pending connect at once`() = runTest {
        every { sensorManager.isConnected() } returns false
        val connector = ImuAutoConnector(sensorManager, store, backgroundScope)

        connector.keep(kept, "WT9011DCL")
        runCurrent()

        verify(exactly = 1) { sensorManager.connectByAddress(kept, "WT9011DCL", true) }
    }

    @Test
    fun `retryAfterUnexpectedDisconnect returns at once while keeping`() = runTest {
        store.register("AA:BB:CC:DD:EE:FF", "WT9011DCL")
        val (connector, _) = keeping()
        runCurrent()

        connector.retryAfterUnexpectedDisconnect()
        advanceTimeBy(fullRetrySequenceMs)
        runCurrent()

        verify(exactly = 0) { sensorManager.startScan(any()) }
        verify(exactly = 0) { sensorManager.scanFor(any(), any()) }
        verify(exactly = 0) { sensorManager.connect(any()) }
    }

    @Test
    fun `a renewal falling during GATT setup issues no new connect`() = runTest {
        keeping()
        runCurrent()
        unexpectedDisconnects.emit(drop)
        runCurrent()

        pendingWaiting = false
        advanceTimeBy(61_000)
        runCurrent()

        verify(exactly = 1) { sensorManager.connectByAddress(kept, "WT9011DCL", true) }
    }

    @Test
    fun `a link that came up by another path during the back-off is not replaced`() = runTest {
        val (_, events) = keeping()
        runCurrent()
        unexpectedDisconnects.emit(drop)
        runCurrent()
        connectionState.value = ImuSensorManager.ConnectionState.DISCONNECTED
        runCurrent()

        every { sensorManager.isConnected() } returns true
        advanceTimeBy(ImuAutoConnector.KEEP_RETRY_MS)
        runCurrent()

        verify(exactly = 1) { sensorManager.connectByAddress(any(), any(), any()) }
        assertThat(events).containsExactly(
            ImuAutoConnector.ReconnectEvent.Started,
            ImuAutoConnector.ReconnectEvent.Succeeded
        ).inOrder()
    }

    @Test
    fun `a link another path is setting up when the back-off ends is waited for, not replaced`() = runTest {
        var settingUp = false
        every { sensorManager.isConnecting() } answers { settingUp }
        keeping()
        runCurrent()
        unexpectedDisconnects.emit(drop)
        runCurrent()
        connectionState.value = ImuSensorManager.ConnectionState.DISCONNECTED
        runCurrent()

        settingUp = true
        pendingWaiting = false
        connectionState.value = ImuSensorManager.ConnectionState.CONNECTING
        advanceTimeBy(ImuAutoConnector.KEEP_RETRY_MS + 5_000)
        runCurrent()
        verify(exactly = 1) { sensorManager.connectByAddress(any(), any(), any()) }

        settingUp = false
        connectionState.value = ImuSensorManager.ConnectionState.DISCONNECTED
        runCurrent()
        verify(exactly = 2) { sensorManager.connectByAddress(kept, "WT9011DCL", true) }
    }

    @Test
    fun `keep again while the keeper's pending connect waits goes on renewing it`() = runTest {
        every { sensorManager.isConnecting() } answers { connectionState.value == ImuSensorManager.ConnectionState.CONNECTING }
        val (connector, _) = keeping()
        runCurrent()
        unexpectedDisconnects.emit(drop)
        runCurrent()

        connector.keep(kept, "WT9011DCL")
        advanceTimeBy(ImuAutoConnector.KEEP_RENEW_MS + 1_000)
        runCurrent()

        verify(exactly = 3) { sensorManager.connectByAddress(kept, "WT9011DCL", true) }
    }

    @Test
    fun `keep with no link is renewed every 30 s, with no Started`() = runTest {
        every { sensorManager.isConnected() } returns false
        val connector = ImuAutoConnector(sensorManager, store, backgroundScope)
        val events = mutableListOf<ImuAutoConnector.ReconnectEvent>()
        backgroundScope.launch { connector.reconnectEvents.collect { events.add(it) } }

        connector.keep(kept, "WT9011DCL")
        advanceTimeBy(61_000)
        runCurrent()

        verify(exactly = 3) { sensorManager.connectByAddress(kept, "WT9011DCL", true) }
        assertThat(events).isEmpty()
    }

    @Test
    fun `stopKeeping with nothing kept cancels no pending connect`() = runTest {
        val connector = ImuAutoConnector(sensorManager, store, backgroundScope)

        connector.stopKeeping()

        verify(exactly = 0) { sensorManager.cancelPendingConnect() }
    }

    @Test
    fun `after stopKeeping a drop goes through the scan-based retry again`() = runTest {
        store.register("AA:BB:CC:DD:EE:FF", "WT9011DCL")
        val (connector, _) = keeping()
        runCurrent()
        connector.stopKeeping()

        unexpectedDisconnects.emit(drop)
        runCurrent()

        verify(exactly = 1) { sensorManager.startScan(any()) }
        verify(exactly = 0) { sensorManager.connectByAddress(any(), any(), any()) }
    }

    private fun TestScope.dropped(): ImuAutoConnector {
        val (connector, _) = keeping()
        runCurrent()
        unexpectedDisconnects.tryEmit(drop)
        runCurrent()
        return connector
    }

    private val keptDevice get() = ImuSensorDevice(kept, "WT901BLE67")

    @Test
    fun `while the pending connect waits, a scan for the kept sensor runs, seeing it connects directly`() = runTest {
        dropped()
        verify(exactly = 1) { sensorManager.scanFor(listOf(kept), ImuAutoConnector.KEEP_RENEW_MS) }

        discovered.value = listOf(keptDevice)
        runCurrent()

        verifyOrder {
            sensorManager.stopScan()
            sensorManager.connectByAddress(kept, "WT9011DCL", false)
        }
        connectionState.value = ImuSensorManager.ConnectionState.CONNECTED
        runCurrent()
        verify(exactly = 1) { sensorManager.connectByAddress(any(), any(), eq(false)) }
    }

    @Test
    fun `a direct connect that fails goes back to a pending connect and the scan`() = runTest {
        dropped()
        discovered.value = listOf(keptDevice)
        runCurrent()
        connectionState.value = ImuSensorManager.ConnectionState.DISCONNECTED
        runCurrent()

        advanceTimeBy(ImuAutoConnector.KEEP_RETRY_MS - 1)
        runCurrent()
        verify(exactly = 1) { sensorManager.connectByAddress(kept, "WT9011DCL", true) }
        advanceTimeBy(1)
        runCurrent()

        verify(exactly = 2) { sensorManager.connectByAddress(kept, "WT9011DCL", true) }
        verify(exactly = 1) { sensorManager.scanFor(listOf(kept), any()) }

        advanceTimeBy(ImuAutoConnector.KEEP_RENEW_MS)
        runCurrent()
        verify(exactly = 2) { sensorManager.scanFor(listOf(kept), any()) }
    }

    @Test
    fun `another device seen by the scan changes nothing`() = runTest {
        dropped()

        discovered.value = listOf(ImuSensorDevice("11:22:33:44:55:66", "WT901BLE99"))
        runCurrent()

        verify(exactly = 0) { sensorManager.connectByAddress(any(), any(), eq(false)) }
        verify(exactly = 0) { sensorManager.stopScan() }
    }

    @Test
    fun `after two minutes the scan runs only 10 s per renewal`() = runTest {
        dropped()

        advanceTimeBy(181_000)
        runCurrent()

        assertThat(scanStarts).containsExactly(
            0L to ImuAutoConnector.KEEP_RENEW_MS,
            30_000L to ImuAutoConnector.KEEP_RENEW_MS,
            60_000L to ImuAutoConnector.KEEP_RENEW_MS,
            90_000L to ImuAutoConnector.KEEP_RENEW_MS,
            120_000L to ImuAutoConnector.KEEP_SCAN_WINDOW_MS,
            150_000L to ImuAutoConnector.KEEP_SCAN_WINDOW_MS,
            180_000L to ImuAutoConnector.KEEP_SCAN_WINDOW_MS
        ).inOrder()
    }

    @Test
    fun `at most 4 keeper scans start in any 30 s window whatever the pending failures`() = runTest {
        dropped()

        repeat(40) {
            connectionState.value = ImuSensorManager.ConnectionState.DISCONNECTED
            runCurrent()
            advanceTimeBy(ImuAutoConnector.KEEP_RETRY_MS)
            runCurrent()
        }

        val starts = scanStarts.map { it.first }
        assertThat(starts.size).isAtLeast(5)
        for (from in 0L..60_000L step 1_000L) {
            assertThat(starts.count { it in from until from + 30_000L }).isAtMost(4)
        }
    }

    @Test
    fun `a pending connect that comes up at link level then fails is re-issued with a scan, and a sighting connects directly`() = runTest {
        dropped()
        pendingWaiting = false
        advanceTimeBy(2_500)
        connectionState.value = ImuSensorManager.ConnectionState.DISCONNECTED
        runCurrent()
        pendingWaiting = true
        advanceTimeBy(ImuAutoConnector.KEEP_RETRY_MS)
        runCurrent()

        verify(exactly = 2) { sensorManager.connectByAddress(kept, "WT9011DCL", true) }
        verify(exactly = 2) { sensorManager.scanFor(listOf(kept), any()) }

        discovered.value = listOf(keptDevice)
        runCurrent()

        verify(exactly = 1) { sensorManager.connectByAddress(kept, "WT9011DCL", false) }
    }

    @Test
    fun `direct connects failing fast cost at most 4 scan starts per 30 s and close the pending request once per renewal`() = runTest {
        dropped()
        every { sensorManager.connectByAddress(any(), any(), any()) } answers {
            scanOn = false
            connectionState.value = ImuSensorManager.ConnectionState.CONNECTING
            if (!thirdArg<Boolean>()) backgroundScope.launch {
                delay(1_600)
                connectionState.value = ImuSensorManager.ConnectionState.DISCONNECTED
            }
        }
        backgroundScope.launch {
            while (true) {
                delay(100)
                if (scanOn && testScheduler.currentTime - scanStarts.last().first >= 6_000) discovered.value = listOf(keptDevice)
            }
        }

        advanceTimeBy(95_000)
        runCurrent()

        val starts = scanStarts.map { it.first }
        assertThat(starts.size).isAtLeast(2)
        for (from in 0L..65_000L step 1_000L) {
            assertThat(starts.count { it in from until from + 30_000L }).isAtMost(4)
        }
        verify(atMost = 3) { sensorManager.connectByAddress(any(), any(), eq(false)) }
    }

    @Test
    fun `stopKeeping stops the keeper's scan`() = runTest {
        val connector = dropped()
        assertThat(scanOn).isTrue()

        connector.stopKeeping()

        assertThat(scanOn).isFalse()
        verify(exactly = 1) { sensorManager.stopScan() }
    }

    @Test
    fun `a scan the keeper did not start is left alone`() = runTest {
        val (connector, _) = keeping()
        runCurrent()
        every { sensorManager.connectByAddress(any(), any(), any()) } answers {
            connectionState.value = ImuSensorManager.ConnectionState.CONNECTING
        }
        scanOn = true
        unexpectedDisconnects.tryEmit(drop)
        runCurrent()

        discovered.value = listOf(keptDevice)
        runCurrent()
        connector.stopKeeping()

        verify(exactly = 0) { sensorManager.scanFor(any(), any()) }
        verify(exactly = 0) { sensorManager.stopScan() }
        verify(exactly = 0) { sensorManager.connectByAddress(any(), any(), eq(false)) }
    }

    @Test
    fun `a scan another component starts after the keeper's timed out is left alone and never read as a sighting`() = runTest {
        val connector = dropped()
        scanOn = false
        generation++
        scanOn = true
        generation++

        discovered.value = listOf(keptDevice)
        runCurrent()
        connector.stopKeeping()

        verify(exactly = 0) { sensorManager.stopScan() }
        verify(exactly = 0) { sensorManager.connectByAddress(any(), any(), eq(false)) }
        assertThat(scanOn).isTrue()
    }

    @Test
    fun `a sighting while the pending connect no longer waits does not connect`() = runTest {
        dropped()

        pendingWaiting = false
        discovered.value = listOf(keptDevice)
        runCurrent()

        verify(exactly = 0) { sensorManager.connectByAddress(any(), any(), eq(false)) }
    }

    @Test
    fun `the keeper's scan stops when the pending connect brings the link up`() = runTest {
        dropped()
        assertThat(scanOn).isTrue()

        connectionState.value = ImuSensorManager.ConnectionState.CONNECTED
        runCurrent()

        assertThat(scanOn).isFalse()
        verify(exactly = 1) { sensorManager.stopScan() }
    }

    @Test
    fun `stopKeeping cancels a direct connect still in flight`() = runTest {
        val connector = dropped()
        discovered.value = listOf(keptDevice)
        runCurrent()

        connector.stopKeeping()

        verify(exactly = 1) { sensorManager.disconnect() }
    }

    @Test
    fun `stopKeeping never disconnects an established link`() = runTest {
        val connector = dropped()
        discovered.value = listOf(keptDevice)
        runCurrent()
        every { sensorManager.isConnected() } returns true

        connector.stopKeeping()

        verify(exactly = 0) { sensorManager.disconnect() }
    }
}
