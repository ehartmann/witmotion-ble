package fr.eande.witmotion

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothProfile
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.concurrent.thread
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ImuSensorManagerConnectTest {
    private lateinit var h: GattHarness
    private val opened = mutableListOf<Pair<String, Boolean>>()
    private val types = mutableListOf<Int>()
    private val drops = mutableListOf<LinkDrop>()
    private val device = ImuSensorDevice(address = "3C:A3:08:12:34:56", name = "WT9011DCL")

    @Before
    fun setUp() {
        h = GattHarness()
        h.manager.openGatt = { d, auto -> opened += d.address to auto; types += d.addressType; h.gatt }
        CoroutineScope(Dispatchers.Unconfined).launch { h.manager.unexpectedDisconnects.collect { drops += it } }
    }

    @Test fun `isRandomStatic reads the top two bits`() {
        assertThat(isRandomStatic("DD:55:8A:E4:85:B9")).isTrue()
        assertThat(isRandomStatic("C0:00:00:00:00:01")).isTrue()
        assertThat(isRandomStatic("BF:FF:FF:FF:FF:FF")).isFalse()
        assertThat(isRandomStatic("3C:A3:08:12:34:56")).isFalse()
    }

    @Test fun `a pending connect asks for an auto connect and is not dropped at 20 s`() {
        h.manager.connectByAddress(device.address, pending = true)
        assertThat(opened.single()).isEqualTo("3C:A3:08:12:34:56" to true)
        h.idle(25_000)
        assertThat(h.manager.connectionState.value).isEqualTo(ImuSensorManager.ConnectionState.CONNECTING)
        assertThat(drops).isEmpty()
    }

    @Test fun `a pending connect to a random static address opens that address`() {
        h.manager.connectByAddress("DD:55:8A:E4:85:B9", pending = true)
        assertThat(opened.single().first).isEqualTo("DD:55:8A:E4:85:B9")
        assertThat(opened.single().second).isTrue()
        assertThat(types.single()).isEqualTo(BluetoothDevice.ADDRESS_TYPE_RANDOM)
    }

    @Test fun `a pending connect to a public address and a direct connect to a random one use the public lookup`() {
        h.manager.connectByAddress(device.address, pending = true)
        h.manager.connectByAddress("DD:55:8A:E4:85:B9")
        assertThat(types).containsExactly(BluetoothDevice.ADDRESS_TYPE_PUBLIC, BluetoothDevice.ADDRESS_TYPE_PUBLIC)
    }

    @Test fun `a pending connect that cannot open a gatt is dropped at once`() {
        h.manager.openGatt = { _, _ -> null }
        h.manager.connectByAddress(device.address, pending = true)
        assertThat(drops).containsExactly(LinkDrop(null, DropCause.LINK_LOST, null))
        assertThat(h.manager.connectionState.value).isEqualTo(ImuSensorManager.ConnectionState.DISCONNECTED)
    }

    @Test fun `a pending connect refused by a SecurityException is dropped at once, a direct one is not`() {
        h.manager.openGatt = { _, _ -> throw SecurityException("no BLUETOOTH_CONNECT") }
        h.manager.connectByAddress(device.address, pending = true)
        assertThat(drops).containsExactly(LinkDrop(null, DropCause.LINK_LOST, null))
        assertThat(h.manager.connectionState.value).isEqualTo(ImuSensorManager.ConnectionState.DISCONNECTED)
        assertThat(h.manager.pendingConnectWaiting).isFalse()

        drops.clear()
        h.manager.connectByAddress(device.address)
        h.idle(25_000)
        assertThat(drops).isEmpty()
        assertThat(h.manager.connectionState.value).isEqualTo(ImuSensorManager.ConnectionState.DISCONNECTED)
    }

    @Test fun `a connect posted from another thread opens nothing once a disconnect or a newer connect came first`() {
        var refused = 0
        h.manager.openGatt = { _, _ -> refused++; throw SecurityException("no BLUETOOTH_CONNECT") }
        thread { h.manager.connectByAddress(device.address, pending = true) }.join()
        h.manager.disconnect()
        h.idle(1)
        assertThat(refused).isEqualTo(0)
        assertThat(drops).isEmpty()

        thread { h.manager.connectByAddress(device.address, pending = true) }.join()
        h.manager.openGatt = { d, auto -> opened += d.address to auto; h.gatt }
        h.manager.connectByAddress(device.address, pending = true)
        h.idle(1)
        assertThat(refused).isEqualTo(0)
        assertThat(drops).isEmpty()
        assertThat(h.manager.pendingConnectWaiting).isTrue()
        assertThat(h.manager.connectionState.value).isEqualTo(ImuSensorManager.ConnectionState.CONNECTING)
    }

    @Test fun `a disconnect off Main while a posted connect opens its GATT closes that GATT`() {
        val opened = io.mockk.mockk<BluetoothGatt>(relaxed = true)
        var other: Thread? = null
        h.manager.openGatt = { _, _ ->
            other = thread { h.manager.disconnect() }.also { it.join(200) }
            opened
        }
        thread { h.manager.connectByAddress(device.address, pending = true) }.join()
        h.idle(1)
        other!!.join()

        io.mockk.verify { opened.close() }
        assertThat(h.manager.connectionState.value).isEqualTo(ImuSensorManager.ConnectionState.DISCONNECTED)
    }

    @Test fun `a pending connect to an invalid address is dropped at once`() {
        h.manager.connectByAddress("not an address", pending = true)
        assertThat(drops).containsExactly(LinkDrop(null, DropCause.LINK_LOST, null))
        assertThat(h.manager.connectionState.value).isEqualTo(ImuSensorManager.ConnectionState.DISCONNECTED)
        assertThat(h.manager.pendingConnectWaiting).isFalse()
    }

    @Test fun `the stack ending a waiting pending connect is one drop and nothing is left to cancel`() {
        h.manager.connectByAddress(device.address, pending = true)
        h.manager.gattCallback.onConnectionStateChange(h.gatt, 133, BluetoothProfile.STATE_DISCONNECTED)
        assertThat(drops).containsExactly(LinkDrop("AA:BB:CC:DD:EE:FF", DropCause.LINK_LOST, null))
        assertThat(h.manager.connectionState.value).isEqualTo(ImuSensorManager.ConnectionState.DISCONNECTED)
        assertThat(h.manager.cancelPendingConnect()).isFalse()
    }

    @Test fun `connecting to another sensor clears the battery values before any callback of the new link`() {
        h.manager.connect(device)
        h.connect()
        h.notify(GattHarness.registerReply(0x64, 392))
        assertThat(h.manager.batteryVolts.value).isNotNull()

        h.manager.connect(ImuSensorDevice(address = "3C:A3:08:65:43:21", name = "WT9011DCL"))

        assertThat(h.manager.batteryVolts.value).isNull()
        assertThat(h.manager.batteryLevel.value).isEqualTo(-1)
    }

    @Test fun `a late drop of the replaced link leaves the new link's battery values`() {
        h.manager.connect(device)
        h.connect()
        val gattB = io.mockk.mockk<BluetoothGatt>(relaxed = true)
        h.manager.openGatt = { _, _ -> gattB }
        h.manager.connect(ImuSensorDevice(address = "3C:A3:08:65:43:21", name = "WT9011DCL"))
        h.notify(GattHarness.registerReply(0x64, 410))

        h.manager.gattCallback.onConnectionStateChange(h.gatt, 8, BluetoothProfile.STATE_DISCONNECTED)

        assertThat(h.manager.batteryVolts.value).isWithin(1e-4f).of(4.10f)
        assertThat(h.manager.batteryLevel.value).isEqualTo(100)
    }

    @Test fun `a late drop or write answer of the replaced link leaves the new link up and writing`() {
        h.manager.connect(device)
        h.connect()
        val b = GattHarness(h.manager)
        h.manager.openGatt = { _, _ -> b.gatt }
        h.manager.connect(ImuSensorDevice(address = "3C:A3:08:65:43:21", name = "WT9011DCL"))
        b.connect()
        b.notify(GattHarness.frame())
        b.forgetWrites()
        h.manager.configureRate()
        val inFlight = b.written.size

        h.manager.gattCallback.onCharacteristicWrite(h.gatt, io.mockk.mockk(relaxed = true), BluetoothGatt.GATT_SUCCESS)
        h.idle(200)
        assertThat(b.written).hasSize(inFlight)
        h.manager.gattCallback.onConnectionStateChange(h.gatt, 8, BluetoothProfile.STATE_DISCONNECTED)

        assertThat(h.manager.connectionState.value).isEqualTo(ImuSensorManager.ConnectionState.CONNECTED)
        assertThat(h.manager.connectedDevice.value).isNotNull()
        assertThat(drops).isEmpty()
        b.drain()
        assertThat(b.written.size).isGreaterThan(inFlight)
    }

    @Test fun `the replaced link's drop reported while connect closes it leaves the new attempt connecting`() {
        h.manager.connect(device)
        h.connect()
        io.mockk.every { h.gatt.disconnect() } answers {
            h.manager.gattCallback.onConnectionStateChange(h.gatt, 8, BluetoothProfile.STATE_DISCONNECTED)
        }
        val b = GattHarness(h.manager)
        h.injectGatt()
        h.manager.openGatt = { _, _ -> b.gatt }
        h.manager.connect(ImuSensorDevice(address = "3C:A3:08:65:43:21", name = "WT9011DCL"))

        assertThat(h.manager.connectionState.value).isEqualTo(ImuSensorManager.ConnectionState.CONNECTING)
        assertThat(drops).isEmpty()
        b.connect()
        assertThat(h.manager.connectionState.value).isEqualTo(ImuSensorManager.ConnectionState.CONNECTED)
        assertThat(drops).isEmpty()
    }

    @Test fun `a pending link that came up is not cancelled`() {
        h.manager.connectByAddress(device.address, pending = true)
        h.connect()
        assertThat(h.manager.cancelPendingConnect()).isFalse()
        assertThat(h.manager.connectionState.value).isEqualTo(ImuSensorManager.ConnectionState.CONNECTED)
        assertThat(drops).isEmpty()
    }

    @Test fun `a pending connect's watchdog starts when the link comes up`() {
        h.manager.connectByAddress(device.address, pending = true)
        h.manager.gattCallback.onConnectionStateChange(h.gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        h.idle(19_999)
        assertThat(drops).isEmpty()
        h.idle(1)
        assertThat(drops.map { it.cause }).containsExactly(DropCause.LINK_LOST)
    }

    @Test fun `pendingConnectWaiting is true while waiting and false once the link is up`() {
        h.manager.connectByAddress(device.address, pending = true)
        assertThat(h.manager.pendingConnectWaiting).isTrue()
        h.manager.gattCallback.onConnectionStateChange(h.gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        assertThat(h.manager.connectionState.value).isEqualTo(ImuSensorManager.ConnectionState.CONNECTING)
        assertThat(h.manager.pendingConnectWaiting).isFalse()
    }

    @Test fun `pendingConnectWaiting is false after a direct connect, a disconnect or a refused request`() {
        h.manager.connectByAddress(device.address, pending = true)
        h.manager.connectByAddress(device.address)
        assertThat(h.manager.pendingConnectWaiting).isFalse()

        h.manager.connectByAddress(device.address, pending = true)
        h.manager.disconnect()
        assertThat(h.manager.pendingConnectWaiting).isFalse()

        h.manager.openGatt = { _, _ -> null }
        h.manager.connectByAddress(device.address, pending = true)
        assertThat(h.manager.pendingConnectWaiting).isFalse()
        assertThat(h.manager.connectionState.value).isEqualTo(ImuSensorManager.ConnectionState.DISCONNECTED)
    }

    @Test fun `a direct connect still asks for a direct link`() {
        h.manager.connectByAddress(device.address)
        assertThat(opened.single().second).isFalse()
    }

    @Test fun `cancelPendingConnect cancels only the keeper's pending connect`() {
        h.manager.connectByAddress(device.address, pending = true)
        assertThat(h.manager.cancelPendingConnect()).isTrue()
        assertThat(h.manager.connectionState.value).isEqualTo(ImuSensorManager.ConnectionState.DISCONNECTED)
        assertThat(drops).isEmpty()

        h.manager.connect(device)
        assertThat(h.manager.cancelPendingConnect()).isFalse()
        assertThat(h.manager.connectionState.value).isEqualTo(ImuSensorManager.ConnectionState.CONNECTING)
    }
}
