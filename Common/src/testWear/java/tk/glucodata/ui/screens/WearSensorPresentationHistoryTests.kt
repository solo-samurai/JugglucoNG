package tk.glucodata.ui.screens

import android.content.Context
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tk.glucodata.Applic
import tk.glucodata.AutoSensorSwitch
import tk.glucodata.NativeHistoryNames
import tk.glucodata.NativeHistoryTestApplication
import tk.glucodata.NotificationHistorySource
import tk.glucodata.Notify
import tk.glucodata.R
import tk.glucodata.SensorBluetooth
import tk.glucodata.SensorIdentity
import tk.glucodata.SensorOwnershipRuntime
import tk.glucodata.SuperGattCallback
import tk.glucodata.drivers.ManagedBluetoothSensorDriver
import tk.glucodata.drivers.ManagedSensorCurrentSnapshot
import tk.glucodata.drivers.ManagedSensorUiSnapshot

/** Actual Wear presentation and history selection, no storage mutation or radio. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class, shadows = [NativeHistoryNames::class])
class WearSensorPresentationHistoryTests {
    private val now = System.currentTimeMillis() / 1000L * 1000L

    @Before fun init() {
        Applic.app = RuntimeEnvironment.getApplication() as NativeHistoryTestApplication
        Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).edit()
            .putBoolean(AutoSensorSwitch.PREF_KEY, false).commit()
        Applic.app.getSharedPreferences("wear_direct_set", Context.MODE_PRIVATE).edit().clear().commit()
        SensorBluetooth.gattcallbacks.clear()
        NativeHistoryNames.histories.clear()
        SensorIdentity.invalidateCaches()
    }

    @After fun finish() {
        SensorBluetooth.gattcallbacks.clear()
        NativeHistoryNames.histories.clear()
        SensorIdentity.invalidateCaches()
    }

    private fun history(id: String, vararg times: Long) {
        NativeHistoryNames.histories[id] = times.flatMap { listOf(it / 1000L, 1100L, 1000L) }.toLongArray()
    }

    @Test fun retainedFutureRowCannotHideFreshPhoneHistory() {
        val id = "PRESENTATION-PHONE-HISTORY"
        val fresh = now - 20_000L
        history(id, fresh, now + 60_000L)
        SensorOwnershipRuntime.onPeerReport(SensorOwnershipRuntime.encode(id, true, fresh), "presentation-phone")
        assertTrue(SensorOwnershipRuntime.peerPhoneCollects(id))
        val presentation = loadWearSensorPresentation(id, now)
        assertEquals(fresh, presentation.lastReadingMs)
        assertEquals(Applic.app.getString(R.string.wear_route_via_phone), presentation.connectionStatus)
        assertEquals("", presentation.detailedStatus)
        // Presentation excludes future rows but does not erase or retime them.
        assertEquals(now + 60_000L, NotificationHistorySource.getRawHistory(0L, id).last().timestamp)

        history(id, fresh, now + 15_000L, now + 16_000L)
        val edge = loadWearSensorPresentation(id, now)
        assertEquals(now + 15_000L, edge.lastReadingMs)
        assertEquals("", edge.detailedStatus)

        history(id, now - Notify.glucosetimeout, now + 60_000L)
        val stale = loadWearSensorPresentation(id, now)
        assertEquals(now - Notify.glucosetimeout, stale.lastReadingMs)
        assertEquals(Applic.app.getString(R.string.lossofsignal), stale.detailedStatus)
    }

    @Test fun unusableManagedCurrentFallsBackToValidHistoryForLocalOwner() {
        val id = "PRESENTATION-LOCAL-HISTORY"
        val fresh = now - 20_000L
        var managedTime = now + 60_000L
        val driver = object : SuperGattCallback(id, 0L, 0), ManagedBluetoothSensorDriver {
            override fun connectsPerReading() = true
            override var viewMode = 0
            override fun matchesManagedSensorId(sensorId: String?) = sensorId == id
            override fun getManagedCurrentSnapshot(maxAgeMillis: Long) = ManagedSensorCurrentSnapshot(managedTime, 110f)
            override fun getManagedUiSnapshot(activeSensorId: String?) = ManagedSensorUiSnapshot(id, id, "", connectionStatus = "connected")
        }
        SensorBluetooth.gattcallbacks.add(driver)
        history(id, fresh, now + 60_000L)
        SensorOwnershipRuntime.noteLocalReading(id, fresh)
        assertTrue(SensorOwnershipRuntime.readsLocally(id))
        val presentation = loadWearSensorPresentation(id, now)
        assertEquals(fresh, presentation.lastReadingMs)
        assertEquals("connected", presentation.connectionStatus)
        // A usable local accepted snapshot still outranks the stored lane.
        managedTime = now - 80_000L
        assertEquals(managedTime, loadWearSensorPresentation(id, now).lastReadingMs)
    }
}
