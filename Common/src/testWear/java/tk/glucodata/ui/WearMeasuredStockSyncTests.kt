package tk.glucodata.ui

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import tk.glucodata.*
import tk.glucodata.wear.WearHistoryRepair
import kotlin.math.roundToLong

/** Exercise the real v1 decoder and display calibration; only native persistence is shadowed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = WearMeasuredStockSyncTests.TestApplication::class,
    shadows = [WearMeasuredStockSyncTests.NativeStore::class])
class WearMeasuredStockSyncTests {
    class TestApplication : Applic() { override fun onCreate() {} }

    @Implements(value = Natives::class, callThroughByDefault = false)
    class NativeStore {
        companion object {
            val rows = mutableMapOf<String, LongArray>()
            @JvmStatic @Implementation fun activeSensors(): Array<String> = rows.keys.toTypedArray()
            @JvmStatic @Implementation fun getGlucoseHistoryForSensor(serial: String, fromSec: Long): LongArray? = rows[serial]
            @JvmStatic @Implementation fun importWearGlucoseStreamBatchWithRawTemp(
                times: LongArray, glucose: FloatArray, raws: FloatArray, temps: FloatArray, serial: String,
                localOwner: Boolean, sourceOrigin: Long, repairOnly: Boolean,
            ): Int {
                // JNI expects glucose / 10; native Wear precision exports the original tenths.
                rows[serial] = LongArray(times.size * 3) { i -> when (i % 3) {
                    0 -> times[i / 3]
                    1 -> (glucose[i / 3] * 100).roundToLong()
                    else -> (raws[i / 3] * 10).roundToLong()
                } }
                return times.size
            }
        }
    }

    private var oldApp: Applic? = null
    private var oldUnit = 0
    @Before fun setup() {
        oldApp = Applic.app; oldUnit = Applic.unit
        Applic.app = RuntimeEnvironment.getApplication() as TestApplication
        Applic.unit = 0
        NativeStore.rows.clear()
        SensorIdentity.invalidateCaches()
        WearGlucoseStore.clearCalibrationCachesForTests()
        CalibrationAccess.register(SyncedWearCalibrationProvider)
    }
    @After fun reset() {
        CalibrationAccess.unregisterForTests()
        WearGlucoseStore.clearCalibrationCachesForTests()
        NativeStore.rows.clear()
        Applic.app = oldApp; Applic.unit = oldUnit
        SensorIdentity.invalidateCaches()
    }

    @Test fun v1FollowingHistoryStoresExactLowStockAndCalibratesOnceWithoutLocalReceipt() {
        val sensor = "TESTSTOCK1"
        val now = System.currentTimeMillis() / 1000L
        val ts = (now - 60L) * 1000L
        val peer = "test-stock-phone"
        val profile = WearCalibrationPayload(
            sensorId = sensor, revision = now, valuesPrecalibrated = false,
            hideInitialWhenCalibrated = true,
            auto = WearCalibrationMode(doubleArrayOf(14.4, 84.4, (ts - 60_000L).toDouble())),
            raw = WearCalibrationMode(DoubleArray(0)), sourceUnitMgdlPerUnit = 1.0,
        )
        WearSync2.onCalibration(WearCalibrationPayload.encode(profile))
        assertTrue(CalibrationAccess.hasActiveCalibration(false, sensor))
        // Ordinary v1 (no new flags/trailer/capability), just like released peers.
        val chunk = WearSync2.encodeChunk(sensor, longArrayOf(now - 60L, 144L, 115570L), 0, 1,
            true, 0L, false, false, null, null)
        WearSync2.handleChunkNow(chunk, readsLocallyOverride = false, nodeId = peer)
        val point = NotificationHistorySource.getRawHistory(ts - 1L, sensor).single()
        assertEquals(ts, point.timestamp)
        assertEquals(14.4f, point.value, 0.001f)
        assertEquals(0f, point.rawValue, 0.001f) // still strips non-glucose diagnostic raw values
        val displayed = WearGlucoseStore.calibrate(listOf(point), sensor, false, false).single()
        assertEquals(84.4f, displayed.value, 0.01f)
        val current = requireNotNull(CurrentDisplaySource.resolveIncomingReading(
            LiveReadingLanes.stock(point.value, Float.NaN), 0f, point.timestamp, sensor, preferIncomingSample = true,
        ))
        assertEquals(84.4f, current.primaryValue, 0.01f)
        assertEquals(setOf(now - 60L), WearSync2.storedStamps(sensor, WearHistoryRepair.Window(now - 120L, now)))
        val receipt = requireNotNull(WearReceipts.decode(WearReceipts.reply(peer)))
        assertTrue(receipt.history > 0L)
        assertEquals(0L, receipt.alarms)
        assertFalse(SensorOwnershipRuntime.hasRecentLocalReadingAtWireTime(sensor, now - 60L, Notify.glucosetimeout))
    }
}
