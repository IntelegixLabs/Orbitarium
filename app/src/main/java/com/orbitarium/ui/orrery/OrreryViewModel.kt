package com.orbitarium.ui.orrery

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.orbitarium.engine.OrbitEngine
import com.orbitarium.engine.OrbitRuntime
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

class OrreryViewModel(private val engine: OrbitEngine) : ViewModel() {

    val uiState: StateFlow<OrreryUiState> =
        engine.state
            .map(OrreryUiState::from)
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.Eagerly, OrreryUiState.from(engine.state.value))

    fun onEvent(event: OrreryEvent) = engine.handle(event)

    companion object {
        val Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = OrreryViewModel(OrbitRuntime.engine) as T
            }
    }
}

/** Applies a HUD event to the engine. Shared by the tabletop and the immersive Stage. */
fun OrbitEngine.handle(event: OrreryEvent) {
    when (event) {
        OrreryEvent.StartMission -> startMission()
        OrreryEvent.TogglePause -> updateSettings { it.copy(paused = !it.paused) }
        OrreryEvent.CycleTimeScale -> updateSettings { it.copy(timeScale = nextTimeScale(it.timeScale), paused = false) }
        is OrreryEvent.Spawn -> {
            startMission()
            spawn(event.kind)
        }
        OrreryEvent.Restart -> restartMission()
        OrreryEvent.NextMission -> nextMission()
        OrreryEvent.ClearSelection -> selectedId?.let { select(it) }
        is OrreryEvent.DismissToast -> dismissToast(event.id)
    }
}

val TIME_STEPS = floatArrayOf(0.25f, 0.5f, 1f, 2f, 4f)

/** Next warp step strictly above [current], wrapping to the slowest. */
fun nextTimeScale(current: Float): Float = TIME_STEPS.firstOrNull { it > current + 1e-3f } ?: TIME_STEPS[0]
