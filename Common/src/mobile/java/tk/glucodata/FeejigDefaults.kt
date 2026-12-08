package tk.glucodata

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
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

    /**
     * Feejig never resets a Sibionics sensor by itself: at 15 days it is replaced. The
     * auto-reset switch is not shown, in full mode either.
     */
    const val SHOW_SIBIONICS_AUTO_RESET = false

    /** Days the auto-reset stepper starts at, if it is ever shown: the sensor's 15-day life. */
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
        }
        prefs.edit().putBoolean(KEY_APPLIED, true).apply()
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
