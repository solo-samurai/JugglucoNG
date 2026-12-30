package tk.glucodata

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.Bundle
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LibreNfcTests {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    // Android 14's test tag factory. Technology 5 is NFC-V, 1 is NFC-A.
    private fun tag(manufacturer: Byte, tech: Int = 5, size: Int = 8): Tag {
        val uid = byteArrayOf(1, 2, 3, 4, 5, 6, manufacturer, 0xe0.toByte()).copyOf(size)
        return Tag::class.java.getMethod(
            "createMockTag", ByteArray::class.java, IntArray::class.java,
            Array<Bundle>::class.java, Long::class.javaPrimitiveType,
        ).invoke(null, uid, intArrayOf(tech), arrayOf(Bundle()), 0L) as Tag
    }

    @Test fun onlySetupAdmitsLibre3EvenWhenGlobalIsEnabled() {
        for (global in listOf(false, true)) {
            assertFalse(LibreNfc.accepts(tag(4), setup = false, global))
            assertTrue(LibreNfc.accepts(tag(4), setup = true, global))
            assertTrue(LibreNfc.accepts(tag(7), setup = true, global))
            assertEquals(global, LibreNfc.accepts(tag(7), setup = false, global))
        }
        assertFalse(LibreNfc.accepts(tag(7, tech = 1), true, true))
        assertFalse(LibreNfc.accepts(tag(7, size = 7), true, true))
    }

    @Test fun backgroundDispatchFiltersBeforeLaunchingMainAndHonorsLegacyOverride() {
        val alias = ComponentName(app, "tk.glucodata.glucodata")
        val pm = app.packageManager
        val info = pm.getActivityInfo(alias, 0)
        assertTrue(info.enabled)
        assertEquals(SensorTagReceiverActivity::class.java.name, info.targetActivity)
        fun dispatch(tag: Tag, flags: Int = 0): Intent? {
            val intent = Intent(NfcAdapter.ACTION_TECH_DISCOVERED)
                .putExtra(NfcAdapter.EXTRA_TAG, tag).setFlags(flags)
            Robolectric.buildActivity(SensorTagReceiverActivity::class.java, intent).create()
            return shadowOf(app).nextStartedActivity
        }
        assertTrue(LibreNfc.globalEnabled(app))
        assertNull(dispatch(tag(4)))
        assertNull(dispatch(tag(7), Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY))
        assertEquals(MainActivity::class.java.name, dispatch(tag(7))?.component?.className)
        pm.setComponentEnabledSetting(alias, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, 0)
        assertFalse(LibreNfc.globalEnabled(app))
        assertNull(dispatch(tag(7)))
        LibreNfc.setGlobalEnabled(app, true)
        assertTrue(LibreNfc.globalEnabled(app))
        assertNull(dispatch(tag(4)))
    }

    @Test fun savedOptOutDoesNotHideSettingsBeforeAnyReaderHasStarted() {
        val pm = app.packageManager
        pm.setComponentEnabledSetting(ComponentName(app, "tk.glucodata.glucodata"),
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
        shadowOf(pm).setSystemFeature(PackageManager.FEATURE_NFC, true)
        assertFalse(LibreNfc.globalEnabled(app))
        assertTrue(LibreNfc.isSupported(app))
        shadowOf(pm).setSystemFeature(PackageManager.FEATURE_NFC, false)
        assertFalse(LibreNfc.isSupported(app))
    }

    @Test fun idleReaderReleasesNfcWithoutDisablingPensOrOttai() {
        assertEquals(0, LibreNfc.readerFlags(false, false, false))
        val pen = LibreNfc.readerFlags(false, false, true)
        assertEquals(0, pen and NfcAdapter.FLAG_READER_NFC_V)
        assertTrue(pen and NfcAdapter.FLAG_READER_NFC_A != 0)
        val ottai = LibreNfc.readerFlags(false, true, false)
        assertTrue(ottai and NfcAdapter.FLAG_READER_NFC_A != 0)
        assertTrue(ottai and NfcAdapter.FLAG_READER_NFC_V != 0)
        assertTrue(LibreNfc.readerFlags(true, false, false) and NfcAdapter.FLAG_READER_NFC_V != 0)
    }
}
