package tk.glucodata.ui

import android.app.Application
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class KeepAliveLifecycleTests {
    @get:Rule val compose = createComposeRule()

    @Test
    fun scopedLifecycleOwnerClampsInactiveToCreatedAndRestoresOnActivate() {
        val owner = ScopedLifecycleOwner(
            initialParentState = Lifecycle.State.RESUMED,
            initialActive = true,
            enforceMainThread = false,
        )
        assertEquals(Lifecycle.State.RESUMED, owner.lifecycle.currentState)

        owner.updateActive(false)
        assertEquals(Lifecycle.State.CREATED, owner.lifecycle.currentState)

        // Parent lifecycle changes while inactive stay clamped to CREATED.
        owner.updateParentState(Lifecycle.State.STARTED)
        assertEquals(Lifecycle.State.CREATED, owner.lifecycle.currentState)

        owner.updateParentState(Lifecycle.State.RESUMED)
        assertEquals(Lifecycle.State.CREATED, owner.lifecycle.currentState)

        // Re-activating immediately mirrors the current parent state.
        owner.updateActive(true)
        assertEquals(Lifecycle.State.RESUMED, owner.lifecycle.currentState)

        // When parent is only CREATED, activating does not exceed parent.
        owner.updateActive(false)
        owner.updateParentState(Lifecycle.State.CREATED)
        owner.updateActive(true)
        assertEquals(Lifecycle.State.CREATED, owner.lifecycle.currentState)

        owner.destroy()
        assertEquals(Lifecycle.State.DESTROYED, owner.lifecycle.currentState)
        owner.updateParentState(Lifecycle.State.RESUMED)
        assertEquals(Lifecycle.State.DESTROYED, owner.lifecycle.currentState)
    }

    @Test
    fun keepAliveLayerPreservesStatePausesLifecycleAndRestoresImmediately() {
        var active by mutableStateOf(true)
        var disposeCount = 0
        var latestChildOwner: androidx.lifecycle.LifecycleOwner? = null
        var clicks = 0

        compose.setContent {
            KeepAliveLayer(active = active, exitHandoffMs = 200L) { isActive ->
                latestChildOwner = LocalLifecycleOwner.current
                var counter by remember { mutableIntStateOf(0) }
                DisposableEffect(Unit) {
                    onDispose { disposeCount++ }
                }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable {
                            clicks++
                            counter++
                        }
                ) {
                    Text("count=$counter active=$isActive")
                }
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText("count=0 active=true").assertIsDisplayed().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("count=1 active=true").assertIsDisplayed()
        assertEquals(Lifecycle.State.RESUMED, latestChildOwner?.lifecycle?.currentState)

        // Leave: semantics are hidden immediately, lifecycle stays alive for handoff, then drops to CREATED.
        active = false
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodes(androidx.compose.ui.test.hasText("count=1 active=false")).fetchSemanticsNodes().size)

        compose.mainClock.advanceTimeBy(250L)
        compose.waitForIdle()
        assertEquals(Lifecycle.State.CREATED, latestChildOwner?.lifecycle?.currentState)
        assertEquals(0, disposeCount)

        // Return: composition state survived without disposal and lifecycle resumes immediately.
        active = true
        compose.waitForIdle()
        compose.onNodeWithText("count=1 active=true").assertIsDisplayed()
        assertEquals(Lifecycle.State.RESUMED, latestChildOwner?.lifecycle?.currentState)
        assertEquals(0, disposeCount)
        assertEquals(1, clicks)
    }

    @Test
    fun activeGatedOverlayDisposesImmediatelyWhenLayerBecomesInactive() {
        var active by mutableStateOf(true)
        var wizardOpen by mutableStateOf(true)
        var wizardDisposed = 0
        var retainedDisposed = 0

        compose.setContent {
            KeepAliveLayer(active = active, exitHandoffMs = 200L) { isActive ->
                DisposableEffect(Unit) {
                    onDispose { retainedDisposed++ }
                }
                if (isActive && wizardOpen) {
                    DisposableEffect(Unit) {
                        onDispose { wizardDisposed++ }
                    }
                    Text("setup-wizard")
                } else {
                    Text("retained-dashboard")
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("setup-wizard").assertIsDisplayed()
        assertEquals(0, wizardDisposed)

        // Becoming inactive disposes the active-gated setup wizard immediately without waiting
        // for exitHandoffMs, while keeping the retained dashboard subtree composed.
        active = false
        compose.waitForIdle()
        assertEquals(1, wizardDisposed)
        assertEquals(0, retainedDisposed)

        compose.mainClock.advanceTimeBy(250L)
        compose.waitForIdle()
        assertEquals(0, retainedDisposed)
    }
}
