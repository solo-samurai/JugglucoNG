package tk.glucodata.data.calibration

import android.content.Context
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import tk.glucodata.Applic
import tk.glucodata.SensorIdentity

/** Finger-pricks on a Sibionics 2, whose transmitter id is shared by every probe worn on it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = CalibrationArchiveTestApplication::class,
    shadows = [MirrorCalibrationTransferNatives::class])
@ConscryptMode(ConscryptMode.Mode.OFF)
class SibionicsProbeCalibrationTest {
    private val sensor = "SIBI:P225043JMV"
    private val hour = 3_600_000L
    private val now = System.currentTimeMillis()

    @Before
    fun setUp() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Applic
        Applic.app = context
        SensorIdentity.invalidateCaches()
        CalibrationManager.init(context)
        CalibrationManager.clearAll()
        context.getSharedPreferences("calibration_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        CalibrationManager.init(context)
        CalibrationManager.resetLoadedStateForTests(keepBoundaries = false)
        CalibrationManager.loadCalibrations()
    }

    private fun useUnit(unit: Int) {
        Applic.unit = unit
        MirrorCalibrationTransferNatives.savedUnit = unit
    }

    private suspend fun stick(at: Long, sensorValue: Float, finger: Float) = CalibrationManager.addCalibration(
        at, sensorValue, 0f, finger, sensorId = sensor, sensorValueStock = sensorValue,
    )

    private fun shown(vararg samples: Pair<Long, Float>) = CalibrationManager.getIntegratedCalibratedSeries(
        FloatArray(samples.size) { samples[it].second }, LongArray(samples.size) { samples[it].first }, false, sensor,
    ).last()

    /** One test: the calibration database does not outlive a Robolectric application. */
    @Test
    fun correctionsBelongToTheirProbeAndItsNumber() = runBlocking {
        for ((unit, scale) in listOf(0 to 1f, 1 to 1f / 18.0182f)) {
            useUnit(unit)
            CalibrationManager.clearAll()
            stick(now - hour, 200f * scale, 250f * scale)
            assertEquals("before the scan", 250f * scale, shown(now to 200f * scale), 0.6f * scale)
            // The box was scanned: the recalculated sensor is right by itself.
            assertEquals("corrected once", 250f * scale,
                shown(now - hour to 250f * scale, now to 250f * scale), 0.6f * scale)
            assertEquals("and for the next reading", 250f * scale, shown(now to 250f * scale), 0.6f * scale)
            assertEquals("no recalculated value at the finger-prick", 250f * scale,
                shown(now - 1 to 200f * scale, now to 200f * scale), 0.6f * scale)

            CalibrationManager.clearAll()
            stick(now - 100 * hour, 110f * scale, 170f * scale)
            assertEquals("the old probe", 160f * scale, shown(now to 100f * scale), 0.6f * scale)
            val cutoff = now - 2 * hour
            CalibrationManager.declareSessionBoundary(sensor, "$sensor@$cutoff", cutoff)
            assertEquals("the new probe", 100f * scale, shown(now to 100f * scale), 0.01f)
            assertEquals(1, CalibrationManager.archiveSensorCalibrations(sensor, "$sensor@$cutoff", cutoff))
            assertEquals("after the move", 100f * scale, shown(now to 100f * scale), 0.01f)
            assertEquals("kept, not deleted", 1, CalibrationManager.calibrations.value.size)
            stick(now - hour / 2, 100f * scale, 120f * scale)
            assertEquals("its own finger-prick counts", 120f * scale, shown(now to 100f * scale), 0.6f * scale)
        }
    }
}
