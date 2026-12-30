package tk.glucodata

/**
 * The calibration profile export/import, as the JNI bridge needs it
 * (plan P1/Q1).
 *
 * Registered from each flavor's `Specific.registerBridges`. Wear relays the exact
 * phone profile but does not accept independent Clone imports.
 *
 * [CalibrationProfileAccess] itself stays a JNI contract (its statics are found
 * by name from `javacurve.cpp`); it delegates here instead of reflecting.
 */
interface CalibrationProfileBridge {
    /** Capture legacy units before a preference change; refresh display rows afterward. */
    fun onDisplayUnitChanged() {}

    /** Sensors with a manual profile, including an empty profile after deletion. */
    fun mirrorProfileSensorIds(): Array<String>

    /** JSON profile for [sensorId], or null when it cannot be produced. */
    fun exportProfileForSensorAsJson(sensorId: String): String?

    /** Exact standalone-Wear source profile, or null if its calibration cannot be relayed safely. */
    fun exportWearCloneProfileForSensorAsJson(sensorId: String): String? = null

    /** True when the mirror import was applied (the policy gate may reject it). */
    fun importMirrorProfileFromJson(json: String, overrideSensorId: String?): Boolean
}
