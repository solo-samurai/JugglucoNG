package tk.glucodata

import org.junit.After
import org.junit.Assert.assertEquals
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
import org.robolectric.shadow.api.Shadow
import tk.glucodata.alerts.AlertDefaults
import tk.glucodata.alerts.AlertRepository
import tk.glucodata.alerts.AlertRuntimeManager
import tk.glucodata.alerts.AlertType
import tk.glucodata.drivers.sibionics.SibionicsBleManager
import tk.glucodata.drivers.sibionics.SibionicsRegistry
import tk.glucodata.ui.DisplayValues

/**
 * Feejig: a Sibionics gives out no reading for its first hour. The alarms must neither take that
 * for a lost sensor nor go on about the previous sensor's last value, and a sensor that really
 * goes silent during the hour must still be reported.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class, shadows = [
    SibionicsWarmupAlarmTests.NativeSource::class,
    SibionicsWarmupAlarmTests.AlarmSink::class,
    SibionicsWarmupAlarmTests.AlarmClock::class,
    SibionicsWarmupAlarmTests.AlarmsWithoutStartup::class,
    SibionicsWarmupAlarmTests.ConfigSource::class,
    SibionicsWarmupAlarmTests.DisplaySource::class,
])
@ConscryptMode(ConscryptMode.Mode.OFF)
class SibionicsWarmupAlarmTests {
    @Implements(value = Natives::class, callThroughByDefault = false)
    class NativeSource {
        companion object {
            var main: String? = null
            var lastReadingMs = 0L
            @JvmStatic @Implementation fun lastsensorname(): String? = main
            @JvmStatic @Implementation fun activeSensors(): Array<String>? = main?.let { arrayOf(it) }
            @JvmStatic @Implementation fun hasalarmloss(): Boolean = true
            @JvmStatic @Implementation fun readalarmsuspension(kind: Int): Short = 30
            @JvmStatic @Implementation fun lastglucosetime(): Long = lastReadingMs
        }
    }

    @Implements(Notify::class)
    class AlarmSink {
        @Implementation fun lossalarm(time: Long): Boolean {
            lossAlarms++
            return true
        }

        companion object {
            var lossAlarms = 0
            val fired = mutableListOf<Int>()
            val cancelled = mutableSetOf<Int>()
            @JvmStatic @Implementation fun __staticInitializer__() {}
            @JvmStatic @Implementation fun stoplossalarm() {}
            @JvmStatic @Implementation fun refreshAfterDisplaySourcesChanged() {}
            @JvmStatic @Implementation fun scheduleStatusChangedRefresh() {}
            @JvmStatic @Implementation fun glucosestr(value: Float): String = value.toString()
            @JvmStatic @Implementation fun refreshRetryReading(kind: Int, value: Float, rate: Float, message: String, time: Long) {}
            @JvmStatic @Implementation fun cancelRetrySession(kind: Int, reason: String) { cancelled += kind }
            @JvmStatic @Implementation fun triggerSupplementalGlucoseAlert(kind: Int, value: Float, rate: Float, message: String): Boolean {
                fired += kind
                return true
            }
        }
    }

    @Implements(LossOfSensorAlarm::class)
    class AlarmClock {
        companion object {
            @JvmStatic @Implementation fun setalarm(context: android.content.Context?, time: Long) {}
        }
    }

    /** The scheduled check without the constructor, which starts the whole alert runtime. */
    @Implements(SuperGlucoseAlarms::class)
    class AlarmsWithoutStartup {
        @Implementation fun __constructor__(context: android.app.Application) {}
    }

    @Implements(AlertRepository::class)
    class ConfigSource {
        @Implementation
        fun loadConfig(type: AlertType) = AlertDefaults.defaultConfig(type, false)
            .copy(enabled = type == AlertType.LOW || type == AlertType.MISSED_READING)
    }

    @Implements(CurrentDisplaySource::class)
    class DisplaySource {
        companion object {
            @JvmStatic @Implementation
            fun resolveCurrent(maxAgeMillis: Long, preferredSensorId: String?, historyWindowMs: Long): CurrentDisplaySource.Snapshot? = null
        }
    }

    private lateinit var driver: SibionicsBleManager
    private var previousApp: Applic? = null
    private var previousLastFound = 0L

    @Before
    fun setUp() {
        previousApp = Applic.app
        previousLastFound = SuperGattCallback.lastfoundL
        Applic.app = RuntimeEnvironment.getApplication() as Applic
        SensorBluetooth.gattcallbacks.clear()
        SensorIdentity.invalidateCaches()
        assertTrue(AlertRuntimeManager.resetForTests())
        AlarmSink.lossAlarms = 0
        AlarmSink.fired.clear()
        AlarmSink.cancelled.clear()
        NativeSource.lastReadingMs = 0L
        SuperGattCallback.lastfoundL = 0L
        Notify.onenot = Shadow.newInstanceOf(Notify::class.java)
        val record = SibionicsRegistry.addSibionics2(Applic.app, "P225043JMV", "AA:BB:CC:DD:EE:FF", null, true)
        driver = SibionicsBleManager(record.sensorId, 0L)
        NativeSource.main = driver.SerialNumber
        SensorBluetooth.gattcallbacks.add(driver)
    }

    @After
    fun tearDown() {
        assertTrue(AlertRuntimeManager.resetForTests())
        SensorBluetooth.gattcallbacks.clear()
        driver.close()
        Notify.onenot = null
        NativeSource.main = null
        SensorIdentity.invalidateCaches()
        SuperGattCallback.lastfoundL = previousLastFound
        Applic.app = previousApp
    }

    @Test
    fun aWarmingSensorThatKeepsSendingIsNotLost() {
        previousSensorEnded(minutesAgo = 50)
        warmup(startedMinutesAgo = 45, lastMinuteReceived = 44)
        checkForLoss()
        assertEquals(0, AlarmSink.lossAlarms)
    }

    @Test
    fun reopeningTheAppDuringTheWarmupDoesNotReportALoss() {
        // Nothing is left in memory and this phone never stored a reading.
        warmup(startedMinutesAgo = 12, lastMinuteReceived = 11)
        checkForLoss()
        assertEquals(0, AlarmSink.lossAlarms)
    }

    @Test
    fun aSensorThatGoesSilentDuringItsWarmupIsStillReported() {
        previousSensorEnded(minutesAgo = 60)
        warmup(startedMinutesAgo = 50, lastMinuteReceived = 10)
        checkForLoss()
        assertEquals(1, AlarmSink.lossAlarms)
    }

    @Test
    fun aSensorPastItsWarmupIsReportedAsBefore() {
        previousSensorEnded(minutesAgo = 31)
        warmup(startedMinutesAgo = 24 * 60, lastMinuteReceived = 24 * 60 - 31)
        checkForLoss()
        assertEquals(1, AlarmSink.lossAlarms)
    }

    @Test
    fun theLastValueOfThePreviousSensorDoesNotAlarmDuringTheWarmup() {
        val now = System.currentTimeMillis()
        lastValue(60f, now - 40 * MINUTE)
        evaluate(now)
        assertEquals("before the new sensor starts nothing changes",
            setOf(AlertType.LOW.id, AlertType.MISSED_READING.id), AlarmSink.fired.toSet())

        AlarmSink.fired.clear()
        AlarmSink.cancelled.clear()
        warmup(startedMinutesAgo = 35, lastMinuteReceived = 34)
        // What a snooze that has just run out does: the low is due again.
        AlertRuntimeManager.onAlertSnoozed(AlertType.LOW)
        evaluate(now)
        assertEquals(emptyList<Int>(), AlarmSink.fired)
        assertTrue("a low still ringing stops", AlertType.LOW.id in AlarmSink.cancelled)
    }

    @Test
    fun anotherSensorStillGivingReadingsKeepsItsAlarms() {
        val now = System.currentTimeMillis()
        warmup(startedMinutesAgo = 35, lastMinuteReceived = 34)
        lastValue(60f, now - MINUTE)
        evaluate(now)
        assertEquals(listOf(AlertType.LOW.id), AlarmSink.fired)
    }

    private fun previousSensorEnded(minutesAgo: Int) {
        SuperGattCallback.lastfoundL = System.currentTimeMillis() - minutesAgo * MINUTE
        NativeSource.lastReadingMs = SuperGattCallback.lastfoundL
    }

    /** The state the driver restores when the app starts again: a start and the next minute to ask for. */
    private fun warmup(startedMinutesAgo: Int, lastMinuteReceived: Int) {
        driverField("startTimeMs").set(driver, System.currentTimeMillis() - startedMinutesAgo * MINUTE)
        driverField("lastIndex").set(driver, lastMinuteReceived + 1)
    }

    private fun checkForLoss() = MobileGlucoseAlarms(Applic.app).handlealarm()

    private fun lastValue(mgdl: Float, timeMs: Long) {
        val snapshot = CurrentDisplaySource.Snapshot(
            timeMs, 0f, driver.SerialNumber, 0, 0, 0, "test", mgdl, Float.NaN, mgdl, mgdl.toInt(), false,
            DisplayValues(mgdl, primaryStr = "$mgdl", fullFormatted = "$mgdl mg/dL"),
        )
        runtimeField("lastDisplaySnapshot").set(AlertRuntimeManager, snapshot)
        runtimeField("lastGlucoseValue").set(AlertRuntimeManager, mgdl)
        runtimeField("lastReadingTimeMs").set(AlertRuntimeManager, timeMs)
    }

    private fun evaluate(nowMs: Long) {
        AlertRuntimeManager::class.java.getDeclaredMethod("evaluateLocked", Long::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(AlertRuntimeManager, nowMs)
    }

    private fun driverField(name: String) =
        SibionicsBleManager::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun runtimeField(name: String) =
        AlertRuntimeManager::class.java.getDeclaredField(name).apply { isAccessible = true }

    private companion object {
        const val MINUTE = 60_000L
    }
}
