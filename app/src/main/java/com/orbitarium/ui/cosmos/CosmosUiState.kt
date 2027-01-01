package com.orbitarium.ui.cosmos

import com.orbitarium.engine.EngineState
import com.orbitarium.ui.orrery.OrreryEvent
import com.orbitarium.ui.orrery.OrreryUiState

/** State of the immersive Stage: the shared HUD plus Stage-only affordances. */
data class CosmosUiState(val hud: OrreryUiState = OrreryUiState(), val showWelcome: Boolean = true) {
    companion object {
        fun from(s: EngineState, showWelcome: Boolean) = CosmosUiState(OrreryUiState.from(s), showWelcome)
    }
}

sealed interface CosmosEvent {
    data class Hud(val event: OrreryEvent) : CosmosEvent

    data object DismissWelcome : CosmosEvent
}
