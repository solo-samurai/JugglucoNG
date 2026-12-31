package tk.glucodata

import android.app.Application
import android.content.pm.PackageManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Emergency SMS is gone; entries an older version saved must not look as if they still work. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class OutboundApiSmsRemovedTests {
    private val context get() = RuntimeEnvironment.getApplication()

    private fun reset() {
        context.getSharedPreferences("outbound_api", 0).edit().clear().commit()
        OutboundApiSettings::class.java.getDeclaredField("cachedConfig").apply {
            isAccessible = true
            set(null, null)
        }
    }

    @Before fun setUp() = reset()

    @After fun tearDown() = reset()

    @Test
    fun aSavedSmsEntryLoadsSwitchedOffAndOtherDestinationsKeepWorking() {
        context.getSharedPreferences("outbound_api", 0).edit().putString(
            "destinations_json",
            """[
                {"id":"sms1","enabled":true,"name":"Emergency SMS","preset":"sms",
                 "smsPolicy":{"contacts":[{"number":"+3161111111","enabled":true}]}},
                {"id":"tg1","enabled":true,"name":"Telegram bot","preset":"telegram_bot",
                 "token":"t","chatId":"42"}
            ]"""
        ).commit()

        val config = OutboundApiSettings.load(context)
        val sms = config.findDestination("sms1")!!
        assertTrue("the entry stays, so the settings screen can explain it", sms.isSms())
        assertFalse(sms.enabled)
        assertFalse(sms.copy(enabled = true).isReady())
        assertEquals(listOf("tg1"), config.activeDestinations().map { it.id })
    }

    @Test
    fun theAppNoLongerAsksToSendTexts() {
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        assertFalse(info.requestedPermissions.orEmpty().any { it.contains("SMS") })
    }
}
