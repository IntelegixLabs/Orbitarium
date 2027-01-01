package com.orbitarium.ui.control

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

class MissionControlViewModel(
    private val engine: OrbitEngine,
    private val setSound: (Boolean) -> Unit = { on -> engine.updateSettings { it.copy(soundOn = on) } },
) : ViewModel() {

    val uiState: StateFlow<MissionControlUiState> =
        engine.state
            .map(MissionControlUiState::from)
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.Eagerly, MissionControlUiState.from(engine.state.value))

    fun onEvent(event: MissionControlEvent) {
        when (event) {
            is MissionControlEvent.SelectMission -> engine.loadMission(event.id)
            MissionControlEvent.Start -> engine.startMission()
            MissionControlEvent.Restart -> engine.restartMission()
            MissionControlEvent.Next -> engine.nextMission()
            is MissionControlEvent.SetTimeScale -> engine.updateSettings { it.copy(timeScale = event.value.coerceIn(0.1f, 4f)) }
            is MissionControlEvent.SetPaused -> engine.updateSettings { it.copy(paused = event.paused) }
            is MissionControlEvent.SetTrails -> engine.updateSettings { it.copy(showTrails = event.on) }
            is MissionControlEvent.SetPrediction -> engine.updateSettings { it.copy(showPrediction = event.on) }
            is MissionControlEvent.SetAutoOrbit -> engine.updateSettings { it.copy(autoOrbit = event.on) }
            is MissionControlEvent.SetSound -> {
                engine.updateSettings { it.copy(soundOn = event.on) }
                setSound(event.on)
            }
            is MissionControlEvent.Spawn -> {
                engine.startMission()
                engine.spawn(event.kind)
            }
            MissionControlEvent.ClearBodies -> engine.clearPlayerBodies()
        }
    }

    companion object {
        val Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    MissionControlViewModel(OrbitRuntime.engine, OrbitRuntime::setSound) as T
            }
    }
}
