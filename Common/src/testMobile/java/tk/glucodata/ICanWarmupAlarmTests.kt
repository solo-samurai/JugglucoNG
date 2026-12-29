package tk.glucodata

import android.content.Context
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
import org.robolectric.shadow.api.Shadow
import tk.glucodata.SibionicsWarmupAlarmTests.AlarmSink
import tk.glucodata.SibionicsWarmupAlarmTests.NativeSource
import tk.glucodata.alerts.AlertRuntimeManager
import tk.glucodata.alerts.AlertType
import tk.glucodata.drivers.icanhealth.ICanHealthBleManager
import tk.glucodata.drivers.icanhealth.ICanHealthConstants
import tk.glucodata.ui.DisplayValues

/**
 * Feejig: an iCan gives out no reading for its first two hours. As for a Sibionics, the alarms must
 * not take that for a lost sensor, and must still report one that really goes silent.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class, shadows = [
    NativeSource::class,
    AlarmSink::class,
    SibionicsWarmupAlarmTests.AlarmClock::class,
    SibionicsWarmupAlarmTests.AlarmsWithoutStartup::class,
    SibionicsWarmupAlarmTests.ConfigSource::class,
    SibionicsWarmupAlarmTests.DisplaySource::class,
])
@ConscryptMode(ConscryptMode.Mode.OFF)
class ICanWarmupAlarmTests {
    private val sensor = "7BF00099C663AABB"
    private var driver: ICanHealthBleManager? = null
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
        NativeSource.main = sensor
        NativeSource.lastReadingMs = 0L
        SuperGattCallback.lastfoundL = 0L
        Notify.onenot = Shadow.newInstanceOf(Notify::class.java)
    }

    @After
    fun tearDown() {
        assertTrue(AlertRuntimeManager.resetForTests())
        SensorBluetooth.gattcallbacks.clear()
        driver?.destroy()
        Notify.onenot = null
        NativeSource.main = null
        SensorIdentity.invalidateCaches()
        SuperGattCallback.lastfoundL = previousLastFound
        Applic.app = previousApp
    }

    @Test
    fun aWarmingSensorThatKeepsSendingIsNotLost() {
        previousSensorEnded(minutesAgo = 105)
        appStarted(sensorStartedMinutesAgo = 100, lastMinuteReceived = 99)
        checkForLoss()
        assertEquals(0, AlarmSink.lossAlarms)
    }

    @Test
    fun reopeningTheAppDuringTheWarmupDoesNotReportALoss() {
        appStarted(sensorStartedMinutesAgo = 12, lastMinuteReceived = 9)
        checkForLoss()
        assertEquals(0, AlarmSink.lossAlarms)
    }

    @Test
    fun aSensorThatGoesSilentDuringItsWarmupIsStillReported() {
        previousSensorEnded(minutesAgo = 105)
        appStarted(sensorStartedMinutesAgo = 100, lastMinuteReceived = 60)
        checkForLoss()
        assertEquals(1, AlarmSink.lossAlarms)
    }

    @Test
    fun aSensorPastItsWarmupIsReportedAsBefore() {
        // Its saved last sample is a recovered one: only a warm-up sample may stand in for a reading.
        previousSensorEnded(minutesAgo = 31)
        appStarted(sensorStartedMinutesAgo = 24 * 60, lastMinuteReceived = 24 * 60 - 3)
        checkForLoss()
        assertEquals(1, AlarmSink.lossAlarms)
    }

    @Test
    fun theLastValueOfThePreviousSensorDoesNotAlarmDuringTheWarmup() {
        val now = System.currentTimeMillis()
        lastValue(60f, now - 40 * MINUTE)
        appStarted(sensorStartedMinutesAgo = 35, lastMinuteReceived = 33)
        evaluate(now)
        assertEquals(emptyList<Int>(), AlarmSink.fired)
    }

    @Test
    fun anotherSensorStillGivingReadingsKeepsItsAlarms() {
        val now = System.currentTimeMillis()
        lastValue(60f, now - MINUTE)
        appStarted(sensorStartedMinutesAgo = 35, lastMinuteReceived = 33)
        evaluate(now)
        assertEquals(listOf(AlertType.LOW.id), AlarmSink.fired)
    }

    private fun previousSensorEnded(minutesAgo: Int) {
        SuperGattCallback.lastfoundL = System.currentTimeMillis() - minutesAgo * MINUTE
        NativeSource.lastReadingMs = SuperGattCallback.lastfoundL
    }

    /** The driver as the app builds it at start, from the last sample it saved. */
    private fun appStarted(sensorStartedMinutesAgo: Int, lastMinuteReceived: Int) {
        val startMs = System.currentTimeMillis() - sensorStartedMinutesAgo * MINUTE
        Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).edit()
            .putInt(ICanHealthConstants.PREF_HISTORY_EDGE_SEQUENCE_PREFIX + sensor, lastMinuteReceived)
            .putLong(ICanHealthConstants.PREF_HISTORY_EDGE_TIMESTAMP_PREFIX + sensor,
                startMs + lastMinuteReceived * MINUTE)
            .commit()
        driver = ICanHealthBleManager(sensor, 0L).also {
            it.sensorstartmsec = startMs
            SensorBluetooth.gattcallbacks.add(it)
        }
    }

    private fun checkForLoss() = MobileGlucoseAlarms(Applic.app).handlealarm()

    private fun lastValue(mgdl: Float, timeMs: Long) {
        val snapshot = CurrentDisplaySource.Snapshot(
            timeMs, 0f, sensor, 0, 0, 0, "test", mgdl, Float.NaN, mgdl, mgdl.toInt(), false,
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

    private fun runtimeField(name: String) =
        AlertRuntimeManager::class.java.getDeclaredField(name).apply { isAccessible = true }

    private companion object {
        const val MINUTE = 60_000L
    }
}
