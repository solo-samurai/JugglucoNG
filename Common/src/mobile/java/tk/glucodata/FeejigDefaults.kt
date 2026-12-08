package tk.glucodata

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import tk.glucodata.alerts.AlertDefaults
import tk.glucodata.alerts.AlertRepository
import tk.glucodata.alerts.AlertType
import tk.glucodata.ui.components.SensorType

/**
 * Feejig's out-of-the-box setup: a new install starts in child (restricted) mode with the
 * 1234 PIN and face/fingerprint unlock, and a child may add only Sibionics and Sinocare
 * (iCan) sensors. An adult changes all of it under Settings › Restricted mode.
 *
 * Only a first install is set up this way: an update over an existing installation keeps
 * whatever restricted-mode configuration it had, or none.
 */
object FeejigDefaults {
    const val DEFAULT_PIN = "1234"

    val CHILD_SENSOR_FAMILIES: Set<String> = setOf(SensorType.SIBIONICS.name, SensorType.ICANHEALTH.name)

    val CHILD_MODE = RestrictedModeConfig(
        enabled = true,
        allowSensorChange = true,
        allowedSensorTypes = CHILD_SENSOR_FAMILIES,
        biometricUnlock = true,
    )

    /** Days the Sibionics 2 auto-reset stepper starts at (the switch itself starts off). */
    const val SIBIONICS_AUTO_RESET_DEFAULT_DAYS = 15

    /** mg/dL, as Settings › Unit stores it. */
    const val UNIT_MGDL = 2

    private const val PREFS = "feejig_defaults"
    private const val KEY_APPLIED = "applied"

    /** Runs once per installation; later launches and updates leave every choice alone. */
    @JvmStatic
    fun applyOnFirstInstall(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_APPLIED, false)) return
        if (isFirstInstall(context)) {
            RestrictedMode.applyFirstRunDefaults(context, CHILD_MODE, DEFAULT_PIN)
            // The same as picking mg/dL in Settings › Unit.
            (context as? Applic ?: Applic.app)?.setunit(UNIT_MGDL)
            turnOnAlerts()
        }
        prefs.edit().putBoolean(KEY_APPLIED, true).apply()
    }

    /**
     * Alerts a first install turns on, at the app's own default thresholds. The native
     * settings start every alert off, and restricted mode closes the alert settings, so
     * without this a child's phone would never alert.
     */
    val FIRST_INSTALL_ALERTS: List<AlertType> = listOf(
        AlertType.LOW,
        AlertType.VERY_LOW,
        AlertType.HIGH,
        AlertType.VERY_HIGH,
        AlertType.LOSS,
    )

    /** Saved the same way as switching each alert on in the alert settings, in mg/dL. */
    private fun turnOnAlerts() {
        for (type in FIRST_INSTALL_ALERTS) {
            runCatching {
                AlertRepository.saveConfig(AlertDefaults.defaultConfig(type, isMmol = false).copy(enabled = true))
            }.onFailure { Log.stack("FeejigDefaults", "turn on ${type.name} alert", it) }
        }
    }

    /** Installed and never updated: the install and update times are the same. */
    private fun isFirstInstall(context: Context): Boolean = runCatching {
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= 33) {
            pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(context.packageName, 0)
        }
        info.firstInstallTime == info.lastUpdateTime
    }.getOrDefault(false)
}
