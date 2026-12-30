package tk.glucodata.alerts

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import tk.glucodata.Applic
import tk.glucodata.WearAlertConfigSync

/**
 * Watch-specific sound and vibration settings owned by the phone and applied when
 * encoding [WearAlertConfigSync] snapshots.
 *
 * When independent delivery is disabled (default), the watch mirrors the phone's sound
 * and vibration flags as before. When enabled, thresholds, enablement, schedules, DND
 * overrides, and all other alert conditions stay synchronized from the phone while sound
 * and vibration are resolved independently for Wear OS.
 */
data class WearAlertDelivery(
    val soundEnabled: Boolean,
    val vibrationEnabled: Boolean,
)

object WearAlertDeliveryPreferences {
    private const val PREFS_NAME = "tk.glucodata.alerts"
    private const val KEY_INDEPENDENT = "wear_alert_delivery_independent"

    private val prefs: SharedPreferences
        get() = Applic.app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun keySound(type: AlertType) = "wear_alert_${type.id}_sound"
    private fun keyVibration(type: AlertType) = "wear_alert_${type.id}_vibration"

    fun isMmolDisplayUnit(): Boolean = runCatching { Applic.unit == 1 }.getOrDefault(false)

    fun isIndependentEnabled(): Boolean = prefs.getBoolean(KEY_INDEPENDENT, false)

    fun setIndependentEnabled(enabled: Boolean) {
        if (enabled) {
            seedMissingFromPhone()
        }
        prefs.edit {
            putBoolean(KEY_INDEPENDENT, enabled)
        }
        pushToWatch()
    }

    fun loadForType(
        type: AlertType,
        phoneConfig: AlertConfig = AlertRepository.loadConfig(type),
    ): WearAlertDelivery = WearAlertDelivery(
        soundEnabled = if (prefs.contains(keySound(type))) {
            prefs.getBoolean(keySound(type), phoneConfig.soundEnabled)
        } else {
            phoneConfig.soundEnabled
        },
        vibrationEnabled = if (prefs.contains(keyVibration(type))) {
            prefs.getBoolean(keyVibration(type), phoneConfig.vibrationEnabled)
        } else {
            phoneConfig.vibrationEnabled
        },
    )

    fun loadAll(
        phoneConfigs: Map<AlertType, AlertConfig> = AlertType.settingsEntries.associateWith {
            AlertRepository.loadConfig(it)
        },
    ): Map<AlertType, WearAlertDelivery> = AlertType.settingsEntries.associateWith { type ->
        val phone = phoneConfigs[type] ?: AlertRepository.loadConfig(type)
        loadForType(type, phone)
    }

    fun saveForType(type: AlertType, delivery: WearAlertDelivery) {
        prefs.edit {
            putBoolean(keySound(type), delivery.soundEnabled)
            putBoolean(keyVibration(type), delivery.vibrationEnabled)
        }
        if (isIndependentEnabled()) {
            pushToWatch()
        }
    }

    fun setAllSound(enabled: Boolean) {
        prefs.edit {
            AlertType.settingsEntries.forEach { type ->
                putBoolean(keySound(type), enabled)
            }
        }
        if (isIndependentEnabled()) {
            pushToWatch()
        }
    }

    fun setAllVibration(enabled: Boolean) {
        prefs.edit {
            AlertType.settingsEntries.forEach { type ->
                putBoolean(keyVibration(type), enabled)
            }
        }
        if (isIndependentEnabled()) {
            pushToWatch()
        }
    }

    /**
     * Resolves the effective [AlertConfig] to send to Wear OS.
     *
     * Never mutates phone storage and is a no-op on Wear or while independent watch
     * sound/vibration is disabled.
     */
    fun resolveForWatch(phoneConfig: AlertConfig): AlertConfig {
        if (Applic.isWearable || !isIndependentEnabled()) {
            return phoneConfig
        }
        val delivery = loadForType(phoneConfig.type, phoneConfig)
        return phoneConfig.copy(
            soundEnabled = delivery.soundEnabled,
            vibrationEnabled = delivery.vibrationEnabled,
        )
    }

    private fun seedMissingFromPhone() {
        val current = prefs
        val missing = AlertType.settingsEntries.filter { type ->
            !current.contains(keySound(type)) || !current.contains(keyVibration(type))
        }
        if (missing.isEmpty()) return
        val phoneConfigs = missing.associateWith { AlertRepository.loadConfig(it) }
        current.edit {
            phoneConfigs.forEach { (type, config) ->
                if (!current.contains(keySound(type))) {
                    putBoolean(keySound(type), config.soundEnabled)
                }
                if (!current.contains(keyVibration(type))) {
                    putBoolean(keyVibration(type), config.vibrationEnabled)
                }
            }
        }
    }

    private fun pushToWatch() {
        if (!Applic.isWearable) {
            runCatching { WearAlertConfigSync.push() }
        }
    }
}
