package com.orbitarium.ui.copilot

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.orbitarium.copilot.CopilotSession
import com.orbitarium.copilot.CopilotState
import com.orbitarium.engine.Activity
import com.orbitarium.engine.OrbitEngine
import com.orbitarium.engine.OrbitRuntime
import com.orbitarium.engine.ProposalInfo
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/** One entry in the tool rail: the app-registered tools the agent can call right now. */
data class ToolChip(val name: String, val available: Boolean, val active: Boolean)

data class CopilotUiState(
    val chat: CopilotState = CopilotState(),
    val tools: List<ToolChip> = emptyList(),
    val proposal: ProposalInfo? = null,
    val held: Boolean = false,
    val pendingLaunchIn: Double? = null,
    val activity: List<Activity> = emptyList(),
    val suggestions: List<String> = CopilotSession.SUGGESTIONS,
)

/** Shared state between the human and the Copilot: one instrument, two operators. */
class CopilotViewModel(private val engine: OrbitEngine, private val session: CopilotSession) : ViewModel() {
    val uiState: StateFlow<CopilotUiState> =
        combine(session.state, engine.state) { chat, eng ->
            CopilotUiState(
                chat = chat,
                // Availability depends on app state, so the rail updates as the world changes.
                tools = session.tools.map { ToolChip(it.name, session.isAvailable(it), it.name == chat.activeTool) },
                proposal = eng.proposal,
                held = eng.copilotHold,
                pendingLaunchIn = eng.pendingLaunchIn,
                activity = eng.activity,
            )
        }.stateIn(viewModelScope, SharingStarted.Eagerly, CopilotUiState())

    fun ask(text: String) {
        if (text.isNotBlank()) session.ask(text.trim())
    }

    fun stop() = session.stop()

    fun accept() = engine.acceptProposal()

    fun reject() = engine.rejectProposal()

    companion object {
        val Factory: ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    CopilotViewModel(OrbitRuntime.engine, OrbitRuntime.copilot) as T
            }
    }
}
