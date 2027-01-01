package com.orbitarium.copilot

import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.errors.AnthropicIoException
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.errors.RateLimitException
import com.anthropic.errors.UnauthorizedException
import com.anthropic.models.beta.AnthropicBeta
import com.anthropic.models.beta.messages.BetaContentBlockParam
import com.anthropic.models.beta.messages.BetaMessage
import com.anthropic.models.beta.messages.BetaOutputConfig
import com.anthropic.models.beta.messages.BetaStopReason
import com.anthropic.models.beta.messages.BetaTool
import com.anthropic.models.beta.messages.BetaToolResultBlockParam
import com.anthropic.models.beta.messages.BetaToolUseBlock
import com.anthropic.models.beta.messages.MessageCreateParams
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Mission Copilot backed by Claude via the Messages API.
 *
 * A manual tool loop runs here, in the app, because every tool acts on live headset state and the
 * one consequential action (launching) is gated on the player: `propose_launch` only shows a ghost
 * trajectory, and the player's pinch commits it. The conversation is kept append-only across
 * requests (full assistant messages, thinking blocks included), as preserved thinking requires.
 */
class ClaudeBrain(apiKey: String, private val model: String = MODEL) : CopilotBrain {
    override val label = "Claude Opus 5.5"

    private val client: AnthropicClient = AnthropicOkHttpClient.builder().apiKey(apiKey).build()
    private var conversation: MessageCreateParams.Builder? = null

    override suspend fun respond(request: String, toolbox: CopilotToolbox, listener: CopilotListener) {
        val params = conversation ?: newConversation(toolbox).also { conversation = it }
        params.addUserMessage(request)
        repeat(MAX_TURNS) {
            val response: BetaMessage =
                try {
                    withContext(Dispatchers.IO) { client.beta().messages().create(params.build()) }
                } catch (e: UnauthorizedException) {
                    listener.onText("The Claude API key was rejected. Check anthropic.apiKey in local.properties.")
                    return
                } catch (e: RateLimitException) {
                    listener.onText("Claude is rate-limited right now. Try again in a moment.")
                    return
                } catch (e: AnthropicServiceException) {
                    listener.onText("Claude returned an error (${e.statusCode()}). Try again.")
                    return
                } catch (e: AnthropicIoException) {
                    listener.onText("I can't reach Claude from here. Check the headset's network.")
                    return
                }
            // Append the whole assistant message unchanged (thinking + text + tool_use blocks).
            params.addMessage(response)

            val calls = ArrayList<BetaToolUseBlock>()
            for (block in response.content()) {
                block.text().ifPresent { listener.onText(it.text()) }
                block.toolUse().ifPresent { calls += it }
            }
            val stop = response.stopReason().orElse(null)
            if (stop == BetaStopReason.REFUSAL) {
                listener.onText("I can't help with that one, but I'm happy to help with the mission.")
                return
            }
            if (stop != BetaStopReason.TOOL_USE || calls.isEmpty()) return

            // Run every requested tool, then return all results in one user message.
            val results =
                calls.map { use ->
                    @Suppress("UNCHECKED_CAST")
                    val args = (use._input().convert(Map::class.java) as? Map<String, Any?>) ?: emptyMap()
                    val handle = listener.onToolStart(use.name(), args)
                    val result = toolbox.call(use.name(), args)
                    listener.onToolEnd(handle, result)
                    BetaContentBlockParam.ofToolResult(
                        BetaToolResultBlockParam.builder()
                            .toolUseId(use.id())
                            .content(result.toJson())
                            .isError(result.isError)
                            .build(),
                    )
                }
            params.addUserMessageOfContentBlockParams(results)
        }
        listener.onText("I've reached my step limit for this request. Ask me to continue if you need more.")
    }

    private fun newConversation(toolbox: CopilotToolbox): MessageCreateParams.Builder {
        val b =
            MessageCreateParams.builder()
                .model(model)
                .maxTokens(16000L)
                .system(SYSTEM_PROMPT)
                .outputConfig(BetaOutputConfig.builder().effort(BetaOutputConfig.Effort.MEDIUM).build())
                // Server-side fallback if a request is declined by a safety classifier.
                .addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01)
                .fallbacksDefault()
        for (t in toolbox.tools) b.addTool(toBetaTool(t))
        return b
    }

    private fun toBetaTool(t: CopilotTool): BetaTool {
        val props = LinkedHashMap<String, Any>()
        for (p in t.params) {
            val schema = LinkedHashMap<String, Any>()
            schema["type"] = p.type
            schema["description"] = p.description
            p.minimum?.let { schema["minimum"] = it }
            p.maximum?.let { schema["maximum"] = it }
            p.enum?.let { schema["enum"] = it }
            props[p.name] = schema
        }
        return BetaTool.builder()
            .name(t.name)
            .description(t.description)
            .inputSchema(
                BetaTool.InputSchema.builder()
                    .properties(JsonValue.from(props))
                    .required(t.params.map { it.name })
                    .putAdditionalProperty("additionalProperties", JsonValue.from(false))
                    .build(),
            )
            .strict(true)
            .build()
    }

    companion object {
        const val MODEL = "claude-opus-5-5"
        private const val MAX_TURNS = 10

        val SYSTEM_PROMPT =
            """
            You are Mission Copilot inside Orbitarium, a mixed-reality gravity sandbox on a PICO headset.
            You and the player operate the same live N-body simulation. You act only through your tools;
            the player acts with their hands. Every action is logged with who did it.

            How to help:
            - Ground every answer in tool results: read the system before planning, and test launches with
              simulate_launch or search_launch_solutions instead of guessing.
            - You cannot launch anything yourself. To suggest a launch, call propose_launch: it draws a dotted
              ghost trajectory and the player pinches Accept or Reject. After proposing, end your turn; do not
              wait for or assume their decision.
            - When the player asks about "this", "that orbit" or "my last throw", call describe_current_view first.
            - Teach the physics behind your choice in plain words (speed versus escape speed, periapsis,
              apoapsis, gravity assists), using the numbers the tools returned.

            Replies appear on a small floating panel: at most three short sentences, no markdown, no lists.
            Launch geometry: yaw 0° points away from the player (−z), +90° to their right (+x); pitch is up.
            Speeds are simulation units; each pad body has a maximum launch speed.
            """.trimIndent()
    }
}
