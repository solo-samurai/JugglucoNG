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

    @JvmStatic
    fun applyOnFirstInstall(context: Context) {
        if (!isFirstInstall(context)) return
        RestrictedMode.applyFirstRunDefaults(context, CHILD_MODE, DEFAULT_PIN)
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
