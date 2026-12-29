package tk.glucodata.drivers

import tk.glucodata.SensorBluetooth
import tk.glucodata.SensorIdentity

/**
 * What the alarms need to know about a main sensor that is heard but gives out no readings yet.
 * Everything here is 0 for a sensor whose driver does not withhold its warm-up.
 */
object ManagedSensorWarmup {
    /** Start of the warm-up the main sensor is in, or 0. */
    @JvmStatic
    fun mainSensorStartMs(nowMs: Long): Long = ofMainSensor { it.warmupStartMs(nowMs) }

    /**
     * When the main sensor was last heard, for alarms about silence: [lastReadingMs], or a
     * later warm-up sample. A sensor that goes silent during its warm-up still gets reported.
     */
    @JvmStatic
    fun lastHeardMs(lastReadingMs: Long): Long =
        maxOf(lastReadingMs, ofMainSensor { it.lastWarmupSampleMs() })

    private inline fun ofMainSensor(time: (ManagedBluetoothSensorDriver) -> Long): Long {
        for (callback in SensorBluetooth.mygatts()) {
            val driver = callback as? ManagedBluetoothSensorDriver ?: continue
            val timeMs = runCatching { time(driver) }.getOrDefault(0L)
            // Asked last: it reads native state, and most sensors have nothing to say here.
            if (timeMs > 0L && runCatching {
                    driver.matchesManagedSensorId(SensorIdentity.resolveMainSensor())
                }.getOrDefault(false)
            ) return timeMs
        }
        return 0L
    }
}
