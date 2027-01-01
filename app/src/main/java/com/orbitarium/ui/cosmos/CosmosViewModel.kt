package com.orbitarium.ui.cosmos

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.orbitarium.engine.OrbitEngine
import com.orbitarium.engine.OrbitRuntime
import com.orbitarium.ui.orrery.handle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn

class CosmosViewModel(private val engine: OrbitEngine) : ViewModel() {
    private val welcome = MutableStateFlow(true)

    val uiState: StateFlow<CosmosUiState> =
        combine(engine.state, welcome) { s, w -> CosmosUiState.from(s, w) }
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.Eagerly, CosmosUiState.from(engine.state.value, true))

    fun onEvent(event: CosmosEvent) {
        when (event) {
            is CosmosEvent.Hud -> engine.handle(event.event)
            CosmosEvent.DismissWelcome -> welcome.value = false
        }
    }

    fun onEnter() = engine.setImmersive(true)

    fun onExit() = engine.setImmersive(false)

    companion object {
        val Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = CosmosViewModel(OrbitRuntime.engine) as T
            }
    }
}
