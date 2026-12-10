package tk.glucodata.drivers.sibionics

import android.content.ContextWrapper
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Test

class SibionicsTransmitterFirstSeenTest {
    private val day = 24L * 60L * 60L * 1000L
    private val now = SibionicsRegistry.TRANSMITTER_FIRST_SEEN_FLOOR_MS + 600L * day

    @Test
    fun firstConnectionWithoutASessionRecordsNow() {
        assertEquals(now, SibionicsRegistry.mergeTransmitterFirstSeen(0L, 0L, now))
    }

    @Test
    fun anEarlierSessionStartMovesTheDateBack() {
        val start = now - 9L * day
        assertEquals(start, SibionicsRegistry.mergeTransmitterFirstSeen(now, start, now))
    }

    @Test
    fun laterConnectionsAndNewSensorsKeepTheFirstDate() {
        val first = now - 200L * day
        assertEquals(first, SibionicsRegistry.mergeTransmitterFirstSeen(first, now - 2L * day, now))
    }

    @Test
    fun clockErrorsAreNotBelieved() {
        val first = now - 30L * day
        // A session start before Sibionics 2 existed, or one in the future.
        assertEquals(first, SibionicsRegistry.mergeTransmitterFirstSeen(first, 1_000L, now))
        assertEquals(first, SibionicsRegistry.mergeTransmitterFirstSeen(first, now + day, now))
        // A stored date in the future (the clock was ahead, then corrected) gives way to now.
        assertEquals(now, SibionicsRegistry.mergeTransmitterFirstSeen(now + 5L * day, 0L, now))
    }

    @Test
    fun theDateFollowsTheTransmitterAddressAcrossSensors() {
        val context = PrefsContext(FakePreferences())
        val address = "AA:BB:CC:DD:EE:FF"
        val first = now - 100L * day
        SibionicsRegistry.noteTransmitterSeen(context, address, first, first + day)
        // A new sensor on the same transmitter, months later, starts a new session.
        SibionicsRegistry.noteTransmitterSeen(context, address, now - day, now)
        assertEquals(first, SibionicsRegistry.transmitterFirstSeenMs(context, "aa:bb:cc:dd:ee:ff"))
        assertEquals(0L, SibionicsRegistry.transmitterFirstSeenMs(context, "11:22:33:44:55:66"))
        assertEquals(0L, SibionicsRegistry.transmitterFirstSeenMs(context, null))
    }

    private class PrefsContext(private val prefs: SharedPreferences) : ContextWrapper(null) {
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
    }

    private class FakePreferences : SharedPreferences {
        val values = HashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = HashMap(values)
        override fun getString(key: String?, defValue: String?) = values[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            @Suppress("UNCHECKED_CAST") (values[key] as? MutableSet<String>) ?: defValues
        override fun getInt(key: String?, defValue: Int) = values[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long) = values[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float) = values[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean) = values[key] as? Boolean ?: defValue
        override fun contains(key: String?) = values.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val puts = HashMap<String, Any?>()
            private val removes = HashSet<String>()
            private fun put(key: String?, value: Any?) = apply { puts[key!!] = value; removes.remove(key) }
            override fun putString(key: String?, value: String?) = put(key, value)
            override fun putStringSet(key: String?, values: MutableSet<String>?) = put(key, values)
            override fun putInt(key: String?, value: Int) = put(key, value)
            override fun putLong(key: String?, value: Long) = put(key, value)
            override fun putFloat(key: String?, value: Float) = put(key, value)
            override fun putBoolean(key: String?, value: Boolean) = put(key, value)
            override fun remove(key: String?) = apply { removes += key!!; puts.remove(key) }
            override fun clear() = apply { values.clear() }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                removes.forEach(values::remove)
                values.putAll(puts)
            }
        }
    }
}
