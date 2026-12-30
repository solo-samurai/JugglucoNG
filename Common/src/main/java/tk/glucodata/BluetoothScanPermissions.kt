package tk.glucodata

import android.Manifest.permission
import android.os.Build

/** Foreground permissions used both to start a sensor scan and to report its readiness. */
object BluetoothScanPermissions {
    @JvmStatic
    fun foreground(): Array<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        arrayOf(permission.BLUETOOTH_SCAN, permission.BLUETOOTH_ADVERTISE, permission.BLUETOOTH_CONNECT)
    } else {
        arrayOf(permission.ACCESS_COARSE_LOCATION, permission.ACCESS_FINE_LOCATION)
    }
}
