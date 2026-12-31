package tk.glucodata

import android.app.Application
import android.content.pm.PackageManager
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class FeejigDefaultsTests {
    private val context get() = RuntimeEnvironment.getApplication()

    private fun clearRestrictedFile() {
        context.getSharedPreferences(RestrictedMode.PREFS_NAME, 0).edit().clear().commit()
    }

    @Before fun fresh() = clearRestrictedFile()

    @After fun cleanUp() {
        RestrictedMode.setPin(context, null)
        RestrictedMode.update(context) { RestrictedModeConfig() }
        clearRestrictedFile()
    }

    @Test fun aNewInstallStartsLockedInChildModeWithPinAndBiometrics() {
        RestrictedMode.applyFirstRunDefaults(context, FeejigDefaults.CHILD_MODE, FeejigDefaults.DEFAULT_PIN)
        val state = RestrictedMode.current()
        assertTrue(state.locked)
        assertTrue(state.config.hasPin)
        assertTrue(state.config.biometricUnlock)
        assertEquals(setOf("SIBIONICS", "ICANHEALTH"), state.config.allowedSensorTypes)
        assertTrue(RestrictedMode.canAddSensorFamily("SIBIONICS"))
        assertTrue(RestrictedMode.canAddSensorFamily("ICANHEALTH"))
        assertFalse(RestrictedMode.canAddSensorFamily("LIBRE"))
        assertEquals(RestrictedMode.PinCheck.Accepted, RestrictedMode.checkPin(context, "1234"))
    }

    @Test fun fullModeOffersOnlyTheTwoFeejigSensorFamilies() {
        RestrictedMode.update(context) { it.copy(enabled = false) }
        assertFalse(RestrictedMode.current().locked)
        val addable = tk.glucodata.ui.components.SensorType.entries.filter { RestrictedMode.canAddSensorFamily(it.name) }
        assertEquals(setOf("SIBIONICS", "ICANHEALTH"), addable.map { it.name }.toSet())
        assertTrue(RestrictedMode.refusesNfcSensor(isLibre3 = true, serial = null))
    }

    @Test fun healthConnectIsGoneEvenWhereItWasSwitchedOn() {
        val saved = context.getSharedPreferences("tk.glucodata_preferences", 0)
        saved.edit()
            .putBoolean("dashboard_journal_health_connect_activity_enabled", true)
            .putBoolean("dashboard_journal_health_connect_blood_pressure_enabled", true)
            .putBoolean("dashboard_journal_health_connect_resting_heart_rate_enabled", true)
            .commit()
        try {
            assertFalse(HealthConnectStatus.isSupported)
            assertFalse(HealthConnectActivitySync.isAnyEnabled(context))
            assertFalse(HealthConnectActivitySync.isBloodPressureEnabled(context))
            assertFalse(HealthConnectActivitySync.isRestingHeartRateEnabled(context))
        } finally {
            saved.edit().clear().commit()
        }
        val requested = context.packageManager
            .getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty()
        assertEquals(emptyList<String>(), requested.filter { ".health." in it })
    }

    @Test fun anExistingConfigurationIsNeverOverwritten() {
        RestrictedMode.update(context) { it.copy(enabled = false) }
        RestrictedMode.applyFirstRunDefaults(context, FeejigDefaults.CHILD_MODE, FeejigDefaults.DEFAULT_PIN)
        assertFalse(RestrictedMode.current().config.enabled)
        assertFalse(RestrictedMode.current().config.hasPin)
    }

    @Test fun theDefaultsApplyOnlyOnce() {
        RestrictedMode.applyFirstRunDefaults(context, FeejigDefaults.CHILD_MODE, FeejigDefaults.DEFAULT_PIN)
        RestrictedMode.update(context) { it.copy(enabled = false) }
        RestrictedMode.applyFirstRunDefaults(context, FeejigDefaults.CHILD_MODE, FeejigDefaults.DEFAULT_PIN)
        assertFalse(RestrictedMode.current().config.enabled)
    }
}
