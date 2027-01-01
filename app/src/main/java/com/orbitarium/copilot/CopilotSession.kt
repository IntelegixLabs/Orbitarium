package com.orbitarium.copilot

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** One line of the copilot transcript. */
sealed interface ChatItem {
    val id: Long

    data class User(override val id: Long, val text: String) : ChatItem

    data class Agent(override val id: Long, val text: String) : ChatItem

    data class ToolCall(
        override val id: Long,
        val name: String,
        val args: String,
        val summary: String? = null,
        val isError: Boolean = false,
    ) : ChatItem {
        val running: Boolean
            get() = summary == null
    }

    data class Notice(override val id: Long, val text: String) : ChatItem
}

data class CopilotState(
    val items: List<ChatItem> = emptyList(),
    val busy: Boolean = false,
    /** Tool currently executing, highlighted in the tool rail. */
    val activeTool: String? = null,
    val brainLabel: String = "",
)

/** Receives a brain's progress so the UI can show each tool lighting up as it runs. */
interface CopilotListener {
    fun onToolStart(name: String, args: Map<String, Any?>): Long

    fun onToolEnd(handle: Long, result: ToolResult)

    fun onText(text: String)
}

/** Decides which tools to call for a request. Either Claude (online) or the on-device planner. */
interface CopilotBrain {
    val label: String

    suspend fun respond(request: String, toolbox: CopilotToolbox, listener: CopilotListener)
}

/**
 * The conversation between the player and the copilot. Both operate the same engine: the brain
 * acts only through [CopilotToolbox], and launches only happen when the player accepts a proposal.
 */
class CopilotSession(
    private val toolbox: CopilotToolbox,
    private val brain: CopilotBrain,
    private val scope: CoroutineScope,
    /** Freezes or releases simulation time (see OrbitEngine.copilotHold). */
    private val hold: (Boolean) -> Unit = {},
    /** Whether a proposal is still waiting for the player. */
    private val proposalPending: () -> Boolean = { false },
) {
    private val _state = MutableStateFlow(CopilotState(brainLabel = brain.label))
    val state: StateFlow<CopilotState> = _state.asStateFlow()
    private var nextId = 0L
    private var job: Job? = null

    val tools: List<CopilotTool>
        get() = toolbox.tools

    fun isAvailable(tool: CopilotTool) = toolbox.isAvailable(tool)

    fun ask(text: String) {
        val request = text.trim()
        if (request.isEmpty() || _state.value.busy) return
        append(ChatItem.User(++nextId, request))
        _state.update { it.copy(busy = true) }
        hold(true)
        job =
            scope.launch {
                try {
                    brain.respond(request, toolbox, listener)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    append(ChatItem.Notice(++nextId, "Copilot error: ${e.message ?: e.javaClass.simpleName}"))
                } finally {
                    _state.update { it.copy(busy = false, activeTool = null) }
                    hold(proposalPending())
                }
            }
    }

    fun stop() {
        job?.cancel()
        _state.update { it.copy(busy = false, activeTool = null) }
        hold(proposalPending())
    }

    private fun append(item: ChatItem) {
        _state.update { it.copy(items = (it.items + item).takeLast(MAX_ITEMS)) }
    }

    private val listener =
        object : CopilotListener {
            override fun onToolStart(name: String, args: Map<String, Any?>): Long {
                val id = ++nextId
                val shown = args.entries.joinToString(", ") { (k, v) -> "$k=${if (v is String && v.length > 24) v.take(24) + "…" else v}" }
                append(ChatItem.ToolCall(id, name, shown))
                _state.update { it.copy(activeTool = name) }
                return id
            }

            override fun onToolEnd(handle: Long, result: ToolResult) {
                _state.update { s ->
                    s.copy(
                        activeTool = null,
                        items = s.items.map { if (it is ChatItem.ToolCall && it.id == handle) it.copy(summary = result.summary, isError = result.isError) else it },
                    )
                }
            }

            override fun onText(text: String) {
                if (text.isNotBlank()) append(ChatItem.Agent(++nextId, text.trim()))
            }
        }

    companion object {
        const val MAX_ITEMS = 60

        val SUGGESTIONS =
            listOf(
                "Solve this mission with me",
                "Why did my last throw fail?",
                "Explain the selected orbit",
                "Slow time down so I can watch",
            )
    }
}
