package tk.glucodata.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay

internal const val KEEP_ALIVE_EXIT_HANDOFF_MS = 220L

/**
 * Child [LifecycleOwner] that clamps its state to [Lifecycle.State.CREATED] while
 * inactive, pausing `collectAsStateWithLifecycle`, `repeatOnLifecycle`, and
 * `LifecycleResumeEffect` inside a warm off-screen route while keeping its composition
 * and scroll state alive.
 */
internal class ScopedLifecycleOwner(
    initialParentState: Lifecycle.State,
    initialActive: Boolean,
    enforceMainThread: Boolean = true,
) : LifecycleOwner {
    private val registry = if (enforceMainThread) {
        LifecycleRegistry(this)
    } else {
        LifecycleRegistry.createUnsafe(this)
    }
    private var parentState: Lifecycle.State = initialParentState
    private var active: Boolean = initialActive
    private var destroyed: Boolean = false

    override val lifecycle: Lifecycle
        get() = registry

    init {
        if (initialParentState == Lifecycle.State.DESTROYED) {
            destroyed = true
            registry.currentState = Lifecycle.State.CREATED
            registry.currentState = Lifecycle.State.DESTROYED
        } else {
            registry.currentState = computeTargetState()
        }
    }

    fun updateParentState(state: Lifecycle.State) {
        if (destroyed) return
        parentState = state
        applyTargetState()
    }

    fun updateActive(isActive: Boolean) {
        if (destroyed || active == isActive) return
        active = isActive
        applyTargetState()
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        if (registry.currentState == Lifecycle.State.INITIALIZED) {
            registry.currentState = Lifecycle.State.CREATED
        }
        registry.currentState = Lifecycle.State.DESTROYED
    }

    private fun computeTargetState(): Lifecycle.State {
        if (destroyed || parentState == Lifecycle.State.DESTROYED) return Lifecycle.State.DESTROYED
        if (parentState == Lifecycle.State.INITIALIZED) return Lifecycle.State.INITIALIZED
        return if (active) parentState else minOf(parentState, Lifecycle.State.CREATED)
    }

    private fun applyTargetState() {
        val target = computeTargetState()
        if (target == Lifecycle.State.DESTROYED) {
            destroy()
            return
        }
        if (registry.currentState != target) {
            registry.currentState = target
        }
    }
}

/**
 * Keeps an expensive top-level route composed behind [androidx.navigation.compose.NavHost]
 * so returning to it skips full tree re-inflation. While inactive, semantics and focus are
 * disabled immediately, and after [exitHandoffMs] (so the incoming route's fade-in finishes
 * smoothly over it) placement is skipped and the child lifecycle drops to `CREATED`.
 */
@Composable
internal fun KeepAliveLayer(
    active: Boolean,
    exitHandoffMs: Long = KEEP_ALIVE_EXIT_HANDOFF_MS,
    modifier: Modifier = Modifier,
    content: @Composable (isActive: Boolean) -> Unit,
) {
    val parentOwner = LocalLifecycleOwner.current
    var keepRenderedForExit by remember { mutableStateOf(active) }
    LaunchedEffect(active, exitHandoffMs) {
        if (active) {
            keepRenderedForExit = true
        } else {
            if (exitHandoffMs > 0L) delay(exitHandoffMs)
            keepRenderedForExit = false
        }
    }
    val rendered = active || keepRenderedForExit

    val scopedOwner = remember(parentOwner) {
        ScopedLifecycleOwner(
            initialParentState = parentOwner.lifecycle.currentState,
            initialActive = rendered,
        )
    }
    DisposableEffect(parentOwner, scopedOwner) {
        val observer = LifecycleEventObserver { _, _ ->
            scopedOwner.updateParentState(parentOwner.lifecycle.currentState)
        }
        parentOwner.lifecycle.addObserver(observer)
        scopedOwner.updateParentState(parentOwner.lifecycle.currentState)
        onDispose {
            parentOwner.lifecycle.removeObserver(observer)
            scopedOwner.destroy()
        }
    }
    SideEffect {
        scopedOwner.updateActive(rendered)
    }

    val layerModifier = Modifier
        .layout { measurable, constraints ->
            val placeable = measurable.measure(constraints)
            layout(placeable.width, placeable.height) {
                if (rendered) {
                    placeable.place(0, 0)
                }
            }
        }
        .then(
            if (active) {
                Modifier
            } else {
                Modifier
                    .clearAndSetSemantics { hideFromAccessibility() }
                    .focusProperties { canFocus = false }
            }
        )

    CompositionLocalProvider(LocalLifecycleOwner provides scopedOwner) {
        Box(modifier = modifier.fillMaxSize().then(layerModifier)) {
            content(active)
            if (!active) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                                }
                            }
                        }
                )
            }
        }
    }
}
