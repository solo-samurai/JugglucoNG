package tk.glucodata.drivers.sibionics

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import tk.glucodata.Applic
import tk.glucodata.NativeHistoryTestApplication
import tk.glucodata.SibionicsExportNative
import tk.glucodata.SuperGattCallback

/** Setup's "yes, new sensor" on a reused Sibionics 2 transmitter. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class, shadows = [SibionicsExportNative::class, RecordingGatt::class])
@ConscryptMode(ConscryptMode.Mode.OFF)
class SibionicsNewSensorResetTest {
    private val reset = SibionicsProtocol.toHex(SibionicsProtocol.buildResetPacket(0))
    private var previousApp: Applic? = null
    private val app get() = Applic.app
    private lateinit var driver: SibionicsBleManager
    private lateinit var sensor: String

    @Before
    fun setUp() {
        previousApp = Applic.app
        Applic.app = RuntimeEnvironment.getApplication() as Applic
        RecordingGatt.writes.clear()
        sensor = SibionicsRegistry.ensureSensorRecord(
            context = app,
            rawInput = "P225043JMV",
            address = "AA:BB:CC:DD:EE:FF",
            displayName = "P225043JMV",
            variant = SibionicsConstants.Variant.SIBIONICS2,
            variantIsUserChoice = true,
        ).sensorId
    }

    @After
    fun tearDown() {
        if (::driver.isInitialized) driver.close()
        Applic.app = previousApp
    }

    @Test
    fun theResetWaitsForAuthenticationAndReplacesTheDataRequest() {
        SibionicsRegistry.requestNewSensorReset(app, sensor)
        link()

        val descriptor = BluetoothGattDescriptor(SibionicsConstants.CCCD, 0)
        field(BluetoothGattDescriptor::class.java, "mCharacteristic").set(
            descriptor,
            BluetoothGattCharacteristic(SibionicsConstants.CHAR_NOTIFY_FF31, 0, 0),
        )
        driver.onDescriptorWrite(gatt(), descriptor, BluetoothGatt.GATT_SUCCESS)
        assertEquals("nothing resets before auth", 0, resets())

        handshake(SibionicsProtocol.ResponseType.DATA_REQUESTED)
        assertEquals(listOf(reset), RecordingGatt.writes.takeLast(1))
        assertEquals(1, SibionicsRegistry.newSensorResetsSent(app, sensor))
        assertTrue("kept until the transmitter shows a new session", SibionicsRegistry.isNewSensorResetRequested(app, sensor))
    }

    @Test
    fun aResetAskedForMidHandshakeIsQueued() {
        link()
        setPhase("AUTHENTICATING")
        driver.resetSensor()
        assertEquals(0, resets())
        handshake(SibionicsProtocol.ResponseType.DATA_REQUESTED)
        assertEquals(1, resets())
    }

    @Test
    fun anIgnoredResetIsRepeatedAndTheOldDeadlineIsNotAdopted() {
        SibionicsRegistry.requestNewSensorReset(app, sensor)
        SibionicsRegistry.noteNewSensorResetSent(app, sensor)
        link()
        setPhase("STREAMING")

        assertFalse(accepts(index = 20_000, eventMs = System.currentTimeMillis()))

        assertEquals(1, resets())
        assertEquals(2, SibionicsRegistry.newSensorResetsSent(app, sensor))
        assertEquals("old start not taken", 0L, SibionicsRegistry.loadStartTimeMs(app, sensor))
    }

    @Test
    fun theNewSessionEndsTheRequest() {
        SibionicsRegistry.requestNewSensorReset(app, sensor)
        SibionicsRegistry.noteNewSensorResetSent(app, sensor)
        link()
        setPhase("STREAMING")
        assertTrue(accepts(index = 1, eventMs = System.currentTimeMillis()))
        assertEquals(0, resets())
        assertFalse(SibionicsRegistry.isNewSensorResetRequested(app, sensor))
    }

    @Test
    fun aSensorThatIsNotNewIsNeverResetForItsAge() {
        link()
        setPhase("STREAMING")
        assertTrue(accepts(index = 14_000, eventMs = System.currentTimeMillis()))
        assertEquals(0, resets())
    }

    @Test
    fun aLeftoverCardFromAProbesBoxTakesNobodysTransmitter() {
        SibionicsRegistry.removeSensor(app, sensor)
        val card = SibionicsRegistry.ensureSensorRecord(
            context = app,
            rawInput = "\u001D0106972831641476112602081727080710LT46260201C\u001D21EU2VCZUQPSHD5Q",
            address = null,
            displayName = null,
            variant = SibionicsConstants.Variant.SIBIONICS2,
            variantIsUserChoice = true,
        )
        SibionicsRegistry.requestNewSensorReset(app, card.sensorId)
        driver = SibionicsBleManager(card.sensorId, 0L)
        driver.restoreFromPersistence(app)
        assertFalse(driver.matchDeviceName("P225043JMV", "AA:BB:CC:DD:EE:FF"))
    }

    @Test
    fun aCardWaitingForItsNamedTransmitterStillFindsIt() {
        SibionicsRegistry.removeSensor(app, sensor)
        val card = SibionicsRegistry.addSibionics2(app, "P225043JMV", null, "EU2VCZUQPSHD5Q", newSensor = true)
        assertEquals("", card.address)
        driver = SibionicsBleManager(card.sensorId, 0L)
        driver.restoreFromPersistence(app)
        assertFalse(driver.matchDeviceName("P225044KTX", "AA:BB:CC:DD:EE:00"))
        assertTrue(driver.matchDeviceName("P225043JMV", "AA:BB:CC:DD:EE:FF"))
    }

    private fun resets() = RecordingGatt.writes.count { it == reset }

    private fun link() {
        driver = SibionicsBleManager(sensor, 0L)
        driver.restoreFromPersistence(app)
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:FF")
        val gatt = device.connectGatt(app, false, object : BluetoothGattCallback() {})
        field(SuperGattCallback::class.java, "mBluetoothGatt").set(driver, gatt)
        field(driver.javaClass, "writeChar").set(
            driver,
            BluetoothGattCharacteristic(
                SibionicsConstants.CHAR_WRITE_FF32, BluetoothGattCharacteristic.PROPERTY_WRITE, 0,
            ),
        )
    }

    private fun gatt() = field(SuperGattCallback::class.java, "mBluetoothGatt").get(driver) as BluetoothGatt

    private fun setPhase(name: String) {
        // Through the setter, which records progress: without it the link counts as stalled.
        val type = field(driver.javaClass, "phase").type
        driver.javaClass.getDeclaredMethod("setPhase", type).apply { isAccessible = true }
            .invoke(driver, type.enumConstants!!.first { (it as Enum<*>).name == name })
    }

    private fun handshake(type: SibionicsProtocol.ResponseType) {
        driver.javaClass.getDeclaredMethod("handleV120Handshake", type.javaClass)
            .apply { isAccessible = true }.invoke(driver, type)
    }

    private fun accepts(index: Int, eventMs: Long): Boolean =
        driver.javaClass.getDeclaredMethod("checkSessionRestart", List::class.java)
            .apply { isAccessible = true }
            .invoke(driver, listOf(SibionicsSessionPolicy.SessionSample(index, eventMs, true))) as Boolean

    private fun field(owner: Class<*>, name: String) = owner.getDeclaredField(name).apply { isAccessible = true }
}

@Implements(BluetoothGatt::class)
class RecordingGatt : org.robolectric.shadows.ShadowBluetoothGatt() {
    @Suppress("DEPRECATION")
    @Implementation
    override fun writeCharacteristic(characteristic: BluetoothGattCharacteristic): Boolean {
        writes += SibionicsProtocol.toHex(characteristic.value)
        return true
    }

    companion object {
        val writes = mutableListOf<String>()
    }
}
