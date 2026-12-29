package tk.glucodata.drivers.sibionics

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
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import tk.glucodata.Applic
import tk.glucodata.NativeHistoryTestApplication
import tk.glucodata.SibionicsExportNative

/** Which probe is on a Sibionics 2 transmitter, from setup to the driver, and the first hour. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class, shadows = [SibionicsExportNative::class, RecordingGatt::class])
@ConscryptMode(ConscryptMode.Mode.OFF)
class SibionicsProbeSetupTest {
    private val variant = SibionicsConstants.Variant.SIBIONICS2
    private val transmitter = "P225043JMV"
    private val address = "AA:BB:CC:DD:EE:FF"
    private val oldProbe = "EU2VCZUQPSHD5Q" // 1.73
    private val newProbe = "P2250671014ATR89" // 1.35
    private var previousApp: Applic? = null
    private val app get() = Applic.app
    private val drivers = mutableListOf<SibionicsBleManager>()

    @Before
    fun setUp() {
        previousApp = Applic.app
        Applic.app = RuntimeEnvironment.getApplication() as Applic
    }

    @After
    fun tearDown() {
        drivers.forEach { it.close() }
        Applic.app = previousApp
    }

    @Test
    fun aNewSensorUsesItsScannedNumberFromItsFirstPage() {
        val driver = start(add(newProbe, newSensor = true))
        assertFalse("already scanned, only waiting", snapshotNeedsScan(driver))
        assertTrue(telemetry(driver).startsWith("qrSens=%.2f (waiting) ".format(1.35f)))
        assertFalse("no number in use before the session", telemetry(driver).contains("fallbackSens"))
        page(driver, startMs = now() - 5 * MINUTE, indices = 1..5)
        assertEquals(1.35f, driver.getAlgorithmSensitivity(), 0.00001f)
        assertNull(SibionicsRegistry.pendingProbeScannedAtMs(app, driver.SerialNumber))
        assertTrue(telemetry(driver).startsWith("qrSens=%.2f ".format(1.35f)))
        assertFalse(telemetry(driver).contains("waiting"))
    }

    @Test
    fun theNumberInUseStaysVisibleWhileTheNextProbeWaits() {
        val id = add(oldProbe, newSensor = false).sensorId
        add(newProbe, newSensor = true)
        val driver = start(SibionicsRegistry.findRecord(app, id)!!)
        field("startTimeMs").set(driver, now() - 10 * DAY)
        assertTrue(telemetry(driver).startsWith("qrSens=%.2f (waiting) • qrSens=%.2f".format(1.35f, 1.73f)))
    }

    private fun telemetry(driver: SibionicsBleManager): String =
        SibionicsBleManager::class.java.getDeclaredMethod("detailTelemetry").apply { isAccessible = true }
            .invoke(driver) as String

    @Test
    fun theNextProbeWaitsForItsOwnSessionAndDropsTheHandSetNumber() {
        val id = add(oldProbe, newSensor = false).sensorId
        SibionicsRegistry.saveAlgorithmSensitivityOverride(app, id, 2f)
        add(newProbe, newSensor = true)
        SibionicsRegistry.clearNewSensorReset(app, id)
        val driver = start(SibionicsRegistry.findRecord(app, id)!!)
        val oldStart = now() - 10 * DAY
        field("startTimeMs").set(driver, oldStart)
        field("lastIndex").set(driver, 14_400)

        accept(driver, oldStart, 14_400)
        assertEquals("the old session keeps its number", 2f, driver.getAlgorithmSensitivity(), 0.00001f)

        accept(driver, now() - MINUTE, 1)
        assertEquals(1.35f, driver.getAlgorithmSensitivity(), 0.00001f)
        assertFalse(driver.hasAlgorithmSensitivityOverride())
    }

    @Test
    fun aTransmitterThatRefusesItsResetStillGetsTheProbeBeingWorn() {
        val id = add(oldProbe, newSensor = false).sensorId
        add(newProbe, newSensor = true)
        repeat(SibionicsSessionPolicy.NEW_SENSOR_MAX_RESETS) { SibionicsRegistry.noteNewSensorResetSent(app, id) }
        val driver = start(SibionicsRegistry.findRecord(app, id)!!)
        val oldStart = now() - 10 * DAY
        field("startTimeMs").set(driver, oldStart)
        field("lastIndex").set(driver, 14_400)
        accept(driver, oldStart, 14_400)
        assertFalse(SibionicsRegistry.isNewSensorResetRequested(app, id))
        idle(driver)
        assertEquals(1.35f, driver.getAlgorithmSensitivity(), 0.00001f)
    }

    @Test
    fun readingsShowAtOnceWhenTheTransmitterStartsLate() {
        val driver = start(add(newProbe, newSensor = false))
        page(driver, now() - 1223 * MINUTE, 1024..1223)
        assertEquals(false, field("algorithmRehydrating").get(driver))
        assertTrue(field("latestReadingTimeMs").get(driver) as Long > 0L)
        assertTrue(field("latestGlucoseMgdl").get(driver) as Float > 0f)
    }

    @Test
    fun scanningTheBoxReplacesAHandSetNumber() {
        val record = add(null, newSensor = false)
        val driver = start(record)
        driver.setAlgorithmSensitivityOverride(2f)
        assertTrue(SibionicsRegistry.attachProbe(app, record.sensorId, newProbe))
        driver.refreshProbeCalibration(app)
        idle(driver)
        assertEquals(1.35f, driver.getAlgorithmSensitivity(), 0.00001f)
        assertFalse(driver.hasAlgorithmSensitivityOverride())
    }

    @Test
    fun aNewProbeLeavesTheCalibrationsOfTheOldOneBehind() {
        val id = add(oldProbe, newSensor = false).sensorId
        assertEquals("the same probe keeps its own", 0L, SibionicsRegistry.calibrationCutoffMs(app, id))
        val driver = start(add(newProbe, newSensor = true))
        assertEquals("not before the new session", 0L, SibionicsRegistry.calibrationCutoffMs(app, id))
        val startMs = now() - 5 * MINUTE
        page(driver, startMs, 1..5)
        assertEquals(startMs, SibionicsRegistry.calibrationCutoffMs(app, id))
    }

    @Test
    fun takingTheSameTransmitterUpAgainRestoresItsProbe() {
        val id = add(oldProbe, newSensor = false).sensorId
        SibionicsRegistry.removeSensor(app, id, preserveResumeState = true)
        val driver = start(add(null, newSensor = false))
        assertEquals(id, driver.SerialNumber)
        assertEquals(1.73f, driver.getAlgorithmSensitivity(), 0.00001f)
        assertFalse(snapshotNeedsScan(driver))
    }

    @Test
    fun aCardNamedAfterItsProbeKeepsItsIdentityWhenNotNew() {
        val qr = "\u001D0106972831641476112602081727080710LT46260201C\u001D21$oldProbe"
        val card = SibionicsRegistry.ensureSensorRecord(app, qr, address, null, variant, bleNameOverride = transmitter)
        assertEquals(card.sensorId, add(null, newSensor = false).sensorId)
        assertEquals(1, SibionicsRegistry.persistedRecords(app).size)
        assertEquals("SIBI:$transmitter", add(newProbe, newSensor = true).sensorId)
        assertEquals(1, SibionicsRegistry.persistedRecords(app).size)
    }

    @Test
    fun scanningTheBoxOnTheCardKeepsTheCard() {
        val record = add(null, newSensor = false)
        val driver = start(record)
        assertEquals(1.44f, driver.getAlgorithmSensitivity(), 0.00001f)
        assertTrue(snapshotNeedsScan(driver))
        assertFalse(SibionicsRegistry.attachProbe(app, record.sensorId, "EU2VCZUQPSHD5R"))
        assertTrue(SibionicsRegistry.attachProbe(app, record.sensorId, newProbe))
        driver.refreshProbeCalibration(app)
        idle(driver)
        assertEquals(1.35f, driver.getAlgorithmSensitivity(), 0.00001f)
        assertFalse(snapshotNeedsScan(driver))
        assertEquals(listOf(record), SibionicsRegistry.persistedRecords(app))
        assertFalse(SibionicsRegistry.isNewSensorResetRequested(app, record.sensorId))
    }

    @Test
    fun noTransmitterNameIsMistakenForAProbeNumber() {
        for (number in 0..999) for (letter in 'A'..'Z') {
            val name = "P225%03d%sMV".format(number, letter)
            val short = name.padStart(11, '0').take(8)
            assertEquals(name, 1.44f, SibionicsSensitivity.sensitivityFor(short, variant), 0.00001f)
        }
        val misread = "P225%03d%sMV"
        val bad = (0..999).firstNotNullOf { n ->
            ('A'..'Z').map { misread.format(n, it) }.firstOrNull { SibionicsSensitivity.tryDecode(it.take(8)) != null }
        }
        val record = SibionicsRegistry.addSibionics2(app, bad, address, null, newSensor = false)
        assertTrue(bad, snapshotNeedsScan(start(record)))
    }

    @Test
    fun theFirstHourIsCalculatedButNotGivenOut() {
        val driver = start(add(newProbe, newSensor = true))
        page(driver, startMs = now() - 58 * MINUTE, indices = 1..58)
        assertEquals("nothing shown", 0L, field("latestReadingTimeMs").get(driver))
        assertEquals("nothing saved", 0L, SibionicsRegistry.loadLastReading(app, driver.SerialNumber).first)
        assertEquals("the algorithm moved on", 59, field("lastIndex").get(driver))
        assertEquals("the link counts as live", 58, field("lastLiveIndexSeen").get(driver))
        assertEquals("Warming up • 2 min left", warmupText(driver))
    }

    @Test
    fun theMinutesLeftStayUpWhileTheLinkComesAndGoes() {
        val driver = start(add(newProbe, newSensor = true))
        org.robolectric.Shadows.shadowOf(android.bluetooth.BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
        SibionicsRegistry.clearNewSensorReset(app, driver.SerialNumber)
        page(driver, startMs = now() - 58 * MINUTE, indices = 1..58)
        for (phase in SibionicsLinkPhase.entries - SibionicsLinkPhase.ERROR) {
            field("phase").set(driver, phase)
            assertEquals("$phase", "Warming up • 2 min left", driver.getDetailedBleStatus())
        }
        field("phase").set(driver, SibionicsLinkPhase.CONNECTING)
        assertEquals("the sensor's own card still says what the link is doing",
            app.getString(tk.glucodata.R.string.connecting), driver.getManagedUiSnapshot().subtitleStatus)
        field("phase").set(driver, SibionicsLinkPhase.ERROR)
        assertFalse(driver.getDetailedBleStatus().startsWith("Warming up"))
        driver.softDisconnect()
        assertEquals("disconnected by the user",
            app.getString(tk.glucodata.R.string.status_disconnected), driver.getDetailedBleStatus())
    }

    @Test
    fun readingsStartAtMinuteSixty() {
        val driver = start(add(newProbe, newSensor = true))
        val startMs = now() - 60 * MINUTE
        page(driver, startMs, 1..60)
        assertEquals(startMs + 60 * MINUTE, field("latestReadingTimeMs").get(driver))
        assertNull(warmupText(driver))
    }

    @Test
    fun aSensorPastItsFirstHourIsUntouchedAfterARestartOfTheApp() {
        val record = add(oldProbe, newSensor = false)
        SibionicsRegistry.saveStartTimeMs(app, record.sensorId, now() - 5 * 60 * MINUTE)
        assertNull(warmupText(start(record)))
    }

    private fun add(probe: String?, newSensor: Boolean) =
        SibionicsRegistry.addSibionics2(app, transmitter, address, probe, newSensor)

    private fun start(record: SibionicsRegistry.SensorRecord) =
        SibionicsBleManager(record.sensorId, 0L).also {
            it.restoreFromPersistence(app)
            drivers += it
        }

    private fun page(driver: SibionicsBleManager, startMs: Long, indices: IntRange) {
        val entries = indices.map {
            SibionicsProtocol.V120Entry(
                index = it, eventTimeMs = startMs + it * MINUTE, rawTemperature = 330, rawImpedance = 1000,
                rawGlucose = 60, trend = SibionicsProtocol.Trend.entries.first(), reindex = indices.last - it,
            )
        }
        driver.javaClass.getDeclaredMethod("processV120Entries", List::class.java)
            .apply { isAccessible = true }.invoke(driver, entries)
    }

    private fun accept(driver: SibionicsBleManager, startMs: Long, index: Int) {
        val sample = SibionicsSessionPolicy.SessionSample(index, startMs + index * MINUTE, true)
        driver.javaClass.getDeclaredMethod("checkSessionRestart", List::class.java)
            .apply { isAccessible = true }.invoke(driver, listOf(sample))
    }

    private fun idle(driver: SibionicsBleManager) {
        val looper = (field("handler").get(driver) as android.os.Handler).looper
        org.robolectric.Shadows.shadowOf(looper).idle()
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private fun snapshotNeedsScan(driver: SibionicsBleManager) =
        driver.javaClass.getDeclaredMethod("probeScanNeeded").apply { isAccessible = true }.invoke(driver) as Boolean

    private fun warmupText(driver: SibionicsBleManager) =
        driver.javaClass.getDeclaredMethod("warmupStatus").apply { isAccessible = true }.invoke(driver) as String?

    private fun field(name: String) = SibionicsBleManager::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun now() = System.currentTimeMillis()

    private companion object {
        const val MINUTE = 60_000L
        const val DAY = 24 * 60 * MINUTE
    }
}
