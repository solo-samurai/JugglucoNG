package tk.glucodata.drivers.sibionics

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.os.Handler
import android.os.Looper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import tk.glucodata.Applic
import tk.glucodata.NativeHistoryTestApplication
import tk.glucodata.SibionicsExportNative
import tk.glucodata.SuperGattCallback

/** Scanning the probe's box on the card of a sensor worn for days recalculates; it starts no session. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class, shadows = [SibionicsExportNative::class, RecordingGatt::class])
@ConscryptMode(ConscryptMode.Mode.OFF)
class SibionicsProbeScanSessionTest {
    private val reset = SibionicsProtocol.toHex(SibionicsProtocol.buildResetPacket(0))
    private var previousApp: Applic? = null
    private val app get() = Applic.app
    private lateinit var driver: SibionicsBleManager
    private val wornMinutes = 3 * 24 * 60
    private var startMs = 0L

    @Before
    fun setUp() {
        previousApp = Applic.app
        Applic.app = RuntimeEnvironment.getApplication() as Applic
        RecordingGatt.writes.clear()
        startMs = System.currentTimeMillis() / 1000L * 1000L - wornMinutes * MINUTE
    }

    @After
    fun tearDown() {
        if (::driver.isInitialized) driver.close()
        Applic.app = previousApp
    }

    @Test
    fun withTheWholeSessionOnThePhone() = scanKeepsTheSession(journalFrom = 1)

    @Test
    fun withEarlierSamplesMissingFromThePhone() = scanKeepsTheSession(journalFrom = 2_000)

    private fun scanKeepsTheSession(journalFrom: Int) {
        val record = SibionicsRegistry.addSibionics2(app, "P225043JMV", "AA:BB:CC:DD:EE:FF", null, newSensor = false)
        driver = SibionicsBleManager(record.sensorId, 0L)
        driver.restoreFromPersistence(app)
        link()
        setPhase("STREAMING")
        for (first in 1..wornMinutes step PAGE) page(first)
        if (journalFrom > 1) {
            val journal = field("sampleJournal").get(driver) as SibionicsSampleJournal
            val kept = journal.snapshot().filter { it.index >= journalFrom }
            journal.clear()
            journal.appendAll(kept)
        }
        assertEquals(startMs, field("startTimeMs").get(driver))
        assertEquals(wornMinutes + 1, field("lastIndex").get(driver))

        assertTrue(SibionicsRegistry.attachProbe(app, record.sensorId, "P2250671014ATR89"))
        driver.refreshProbeCalibration(app)
        settle()
        assertEquals(1.35f, driver.getAlgorithmSensitivity(), 0.00001f)

        val asked = mutableListOf<Int>()
        repeat(80) {
            link()
            setPhase("SYNCING_TIME")
            handshake(SibionicsProtocol.ResponseType.DATA_REQUESTED)
            val index = (0..wornMinutes + 1).first {
                SibionicsProtocol.toHex(SibionicsProtocol.buildDataRequestPacket(it)) == RecordingGatt.writes.last()
            }
            asked += index
            page(index.coerceIn(1, wornMinutes))
            settle()
            assertEquals("start after asking for $index", startMs, field("startTimeMs").get(driver))
            assertNull(warmupText())
        }
        println("SCAN journalFrom=$journalFrom asked=${asked.distinct().take(12)} lastIndex=${field("lastIndex").get(driver)}")
        assertEquals("no reset sent", 0, RecordingGatt.writes.count { it == reset })
        assertFalse(SibionicsRegistry.isNewSensorResetRequested(app, record.sensorId))
        assertEquals(startMs, SibionicsRegistry.loadStartTimeMs(app, record.sensorId))
    }

    private fun page(first: Int) {
        val last = minOf(first + PAGE - 1, wornMinutes)
        val entries = (first..last).map {
            SibionicsProtocol.V120Entry(
                index = it, eventTimeMs = startMs + it * MINUTE, rawTemperature = 330, rawImpedance = 1000,
                rawGlucose = 60, trend = SibionicsProtocol.Trend.entries.first(), reindex = last - it,
            )
        }
        driver.javaClass.getDeclaredMethod("processV120Entries", List::class.java)
            .apply { isAccessible = true }.invoke(driver, entries)
    }

    private fun link() {
        val gatt = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:FF")
            .connectGatt(app, false, object : BluetoothGattCallback() {})
        SuperGattCallback::class.java.getDeclaredField("mBluetoothGatt").apply { isAccessible = true }.set(driver, gatt)
        field("writeChar").set(
            driver,
            BluetoothGattCharacteristic(SibionicsConstants.CHAR_WRITE_FF32, BluetoothGattCharacteristic.PROPERTY_WRITE, 0),
        )
    }

    private fun setPhase(name: String) {
        val type = field("phase").type
        driver.javaClass.getDeclaredMethod("setPhase", type).apply { isAccessible = true }
            .invoke(driver, type.enumConstants!!.first { (it as Enum<*>).name == name })
    }

    private fun handshake(type: SibionicsProtocol.ResponseType) {
        driver.javaClass.getDeclaredMethod("handleV120Handshake", type.javaClass)
            .apply { isAccessible = true }.invoke(driver, type)
    }

    /** Lets the posted work and the local recalculation finish. */
    private fun settle() {
        val looper = (field("handler").get(driver) as Handler).looper
        repeat(3) {
            shadowOf(looper).idle()
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
    }

    private fun warmupText() =
        driver.javaClass.getDeclaredMethod("warmupStatus").apply { isAccessible = true }.invoke(driver) as String?

    private fun field(name: String) = SibionicsBleManager::class.java.getDeclaredField(name).apply { isAccessible = true }

    private companion object {
        const val MINUTE = 60_000L
        const val PAGE = 60
    }
}
