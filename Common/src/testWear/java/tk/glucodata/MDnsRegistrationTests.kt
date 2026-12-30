package tk.glucodata

import android.app.Application
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Looper
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import tk.glucodata.util.MDnsManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, shadows = [MDnsRegistrationTests.Services::class])
class MDnsRegistrationTests {
    @Implements(NsdManager::class)
    class Services {
        companion object {
            val registered = mutableListOf<NsdManager.RegistrationListener>()
            val unregistered = mutableListOf<NsdManager.RegistrationListener>()
        }
        @Implementation fun registerService(info: NsdServiceInfo, protocol: Int, listener: NsdManager.RegistrationListener) {
            registered += listener
        }
        @Implementation fun unregisterService(listener: NsdManager.RegistrationListener) {
            unregistered += listener
        }
    }

    @Before fun reset() { Services.registered.clear(); Services.unregistered.clear() }
    private fun manager() = MDnsManager(RuntimeEnvironment.getApplication())
    private fun info() = NsdServiceInfo().apply { serviceName = "JugglucoNG-Test watch (2)" }

    @Test fun lateRegistrationAfterLeavingScreenIsUnregisteredAgainAndNeverShownAsActive() {
        val manager = manager()
        val announced = mutableListOf<String>()
        assertTrue(manager.registerService("Test watch", onRegistered = announced::add))
        val listener = Services.registered.single()
        manager.unregisterService()
        listener.onServiceRegistered(info())
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(listener, listener), Services.unregistered)
        assertTrue(announced.isEmpty())
    }

    @Test fun staleRegistrationDoesNotRetireReplacementOrPublishItsName() {
        val manager = manager()
        val announced = mutableListOf<String>()
        manager.registerService("first", onRegistered = announced::add)
        val old = Services.registered.single()
        manager.registerService("second", onRegistered = announced::add)
        val current = Services.registered.last()
        old.onServiceRegistered(info())
        current.onServiceRegistered(info())
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(old, old), Services.unregistered)
        assertEquals(listOf("Test watch (2)"), announced)
        manager.unregisterService()
        assertEquals(current, Services.unregistered.last())
    }

    @Test fun queuedRegistrationCallbackCannotResurfaceAfterCancellation() {
        val manager = manager()
        val announced = mutableListOf<String>()
        manager.registerService("watch", onRegistered = announced::add)
        Services.registered.single().onServiceRegistered(info())
        manager.unregisterService()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(announced.isEmpty())
    }
}
