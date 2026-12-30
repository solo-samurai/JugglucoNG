package tk.glucodata

import android.content.Context
import tk.glucodata.drivers.ManagedSensorRuntime
import java.util.Locale

/** Actual source lifecycle, never a storage origin or a negotiated capacity. */
internal data class ManagedPresentationLifecycle private constructor(
    val startMs: Long,
    val officialEndMs: Long,
    val expectedEndMs: Long,
    val familyCode: Int,
) {
    companion object {
        // info.dat uses uint32 Unix seconds. Keep the same bounds on both sides.
        private const val MAX_MS = 4_294_967_295_999L
        private const val MAX_LIFETIME_SEC = 60L * 24L * 3600L
        fun validated(startMs: Long, officialEndMs: Long, expectedEndMs: Long, familyCode: Int): ManagedPresentationLifecycle? {
            if (familyCode !in 1..15 || startMs !in 1000L..MAX_MS ||
                officialEndMs !in 0L..MAX_MS || expectedEndMs !in 0L..MAX_MS ||
                (officialEndMs == 0L && expectedEndMs == 0L) ||
                (officialEndMs != 0L && officialEndMs / 1000 - startMs / 1000 !in 1L..MAX_LIFETIME_SEC) ||
                (expectedEndMs != 0L && expectedEndMs / 1000 - startMs / 1000 !in 1L..MAX_LIFETIME_SEC)) return null
            return ManagedPresentationLifecycle(startMs, officialEndMs, expectedEndMs, familyCode)
        }
    }
}

/**
 * A paired phone can provide the exact same presentation data to its watch
 * that a local managed driver supplies. Keep it until the watch's history
 * shell is present; a detached local driver is not the phone's authority.
 */
internal object ManagedPresentationLifecycleSync {
    private const val PREFS = "wear_managed_presentation_lifecycle_v1"

    private fun localSnapshot(serial: String): ManagedPresentationLifecycle? {
        val managed = ManagedSensorRuntime.resolveUiSnapshot(serial, serial) ?: return null
        if (!SensorIdentity.matches(managed.serial, serial)) return null
        return ManagedPresentationLifecycle.validated(
            managed.startTimeMs, managed.officialEndMs, managed.expectedEndMs, managed.uiFamily.nativeCode,
        )
    }

    fun phoneSnapshot(serial: String): ManagedPresentationLifecycle? = runCatching {
        if (Applic.isWearable || SensorOwnershipRuntime.hasStoodDown(serial) ||
            CloneSensorRegistry.isCloneSensor(serial)) return null
        localSnapshot(serial)
    }.getOrNull()

    private fun key(serial: String): String? = serial.trim()
        .takeIf { SensorIdentity.isUsableSensorId(it) }?.lowercase(Locale.ROOT)

    // The sender already canonicalizes the wire identity. Never normalize a
    // received full key to a lossy short alias. A native writer may map its own
    // full name through the normal identity matcher only when this identifies
    // a single stored source record unambiguously.
    internal fun storedKey(
        serial: String, candidates: Set<String>, matches: (String, String) -> Boolean = SensorIdentity::matches,
    ): String? {
        val exact = key(serial) ?: return null
        return candidates.filter { it == exact || matches(it, serial) }.singleOrNull()
    }

    fun lookup(context: Context?, serial: String): ManagedPresentationLifecycle? = runCatching {
        val prefs = context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE) ?: return null
        val id = storedKey(serial, prefs.all.keys) ?: return null
        val fields = prefs.getString(id, null)?.split('|') ?: return null
        if (fields.size != 4) return null
        ManagedPresentationLifecycle.validated(
            fields[0].toLongOrNull() ?: return null, fields[1].toLongOrNull() ?: return null,
            fields[2].toLongOrNull() ?: return null, fields[3].toIntOrNull() ?: return null,
        )
    }.getOrNull()

    /** Called only for an accepted snapshot from the current authenticated phone. */
    fun acceptPhoneSnapshot(context: Context?, serial: String, snapshot: ManagedPresentationLifecycle): Boolean = runCatching {
        if (!Applic.isWearable || SensorOwnershipRuntime.readsLocally(serial)) return false
        val prefs = context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE) ?: return false
        val id = key(serial) ?: return false
        val payload = "${snapshot.startMs}|${snapshot.officialEndMs}|${snapshot.expectedEndMs}|${snapshot.familyCode}"
        val changed = prefs.getString(id, null) != payload
        if (changed) prefs.edit().putString(id, payload).apply()
        // Only stamp the exact wire name here. If the receiver uses a different
        // native spelling, refreshNative will resolve the sole stored record
        // using that full native name when it actually sends the lane.
        changed or stampNative(serial, snapshot)
    }.getOrDefault(false)

    fun clear(context: Context?, serial: String) {
        runCatching {
            // Explicit removal: clear exact native name only. The native roster
            // removal also clears by its known index, never by a short alias.
            Natives.clearManagedPresentationLifecycle(serial)
        }
        runCatching {
            val prefs = context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE) ?: return
            val id = key(serial)?.takeIf { it in prefs.all.keys } ?: storedKey(serial, prefs.all.keys) ?: return
            prefs.edit().remove(id).apply()
        }
    }

    private fun stampNative(exactName: String, snapshot: ManagedPresentationLifecycle): Boolean = runCatching {
        Natives.setManagedPresentationLifecycle(exactName, snapshot.familyCode,
            snapshot.startMs, snapshot.officialEndMs, snapshot.expectedEndMs)
    }.getOrDefault(false)

    /** Source sender passes the exact native full name, never a short alias. */
    fun refreshNative(serial: String?) {
        if (serial == null || !SensorIdentity.isUsableSensorId(serial)) return
        val snapshot = if (!Applic.isWearable) phoneSnapshot(serial)
        else if (SensorOwnershipRuntime.readsLocally(serial)) localSnapshot(serial)
        else lookup(Applic.app, serial)
        if (snapshot != null) stampNative(serial, snapshot)
    }
}
