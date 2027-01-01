package com.orbitarium.copilot

import java.util.Locale
import kotlinx.coroutines.delay

/**
 * Offline copilot used when no Claude API key is configured (or the headset is offline).
 * It maps a request to a fixed plan of tool calls through the very same [CopilotToolbox] that
 * Claude uses, so the player sees identical tool activity, proposals and log entries.
 */
class OnDeviceBrain(private val pacingMillis: Long = 280) : CopilotBrain {
    override val label = "On-device planner"

    override suspend fun respond(request: String, toolbox: CopilotToolbox, listener: CopilotListener) {
        val q = request.lowercase(Locale.US)
        suspend fun call(name: String, args: Map<String, Any?> = emptyMap()): ToolResult {
            val h = listener.onToolStart(name, args)
            val r = toolbox.call(name, args)
            listener.onToolEnd(h, r)
            if (pacingMillis > 0) delay(pacingMillis)
            return r
        }
        when {
            q.hasAny("why", "fail", "crash", "wrong", "miss", "burn") -> explainLastLaunch(::call, listener)
            q.hasAny("slow", "watch") -> {
                call("set_time_scale", mapOf("scale" to 0.35))
                listener.onText("Time is running at about a third of normal speed. Ask me to speed it up again whenever you like.")
            }
            q.hasAny("speed up", "faster", "normal speed") -> {
                call("set_time_scale", mapOf("scale" to 1.0))
                listener.onText("Back to normal speed.")
            }
            q.hasAny("explain", "selected", "this orbit", "what is") -> explainSelected(::call, listener)
            else -> solve(::call, listener, intro = null)
        }
    }

    private suspend fun solve(call: suspend (String, Map<String, Any?>) -> ToolResult, listener: CopilotListener, intro: String?) {
        val sys = call("describe_system", emptyMap())
        if (sys.data["pad_body"] == null) {
            listener.onText((intro?.let { "$it " } ?: "") + "Nothing is waiting on the launch pad yet. Once a body respawns, ask me again and I'll plan its launch.")
            return
        }
        if (sys.data["pending_proposal"] != null) call("withdraw_proposal", emptyMap())
        val search = call("search_launch_solutions", mapOf("max_results" to 3))
        @Suppress("UNCHECKED_CAST")
        val solutions = search.data["solutions"] as? List<Map<String, Any?>> ?: emptyList()
        @Suppress("UNCHECKED_CAST")
        val rejected = search.data["rejected"] as? Map<String, Int> ?: emptyMap()
        val best = solutions.firstOrNull()
        if (best == null) {
            listener.onText("I simulated ${search.data["simulations"]} launches and none met the objective from here. Try restarting the mission and ask again.")
            return
        }
        val why = rejected.entries.sortedByDescending { it.value }.take(2).joinToString(" and ") { "${it.value} ${it.key}" }
        val rationale =
            String.format(Locale.US, "Fastest of %d working launches: it %s.", solutions.size, best["outcome"])
        val p = call("propose_launch", best.filterKeys { it in LAUNCH_KEYS } + ("rationale" to rationale))
        if (p.isError) {
            listener.onText(p.summary)
            return
        }
        val delayS = (best["delay_s"] as? Number)?.toDouble() ?: 0.0
        val timing = if (delayS > 0) String.format(Locale.US, " I'll hold it %.1f s for the launch window.", delayS) else ""
        listener.onText(
            (intro?.let { "$it " } ?: "") +
                String.format(
                    Locale.US,
                    "I tested %s launches. %s were rejected (%s). Plan #%s: speed %.2f at yaw %.0f°. It %s.%s Pinch Accept to fly it, or Reject.",
                    search.data["simulations"],
                    rejected.values.sum(),
                    why.ifEmpty { "none" },
                    p.data["proposal_id"],
                    (best["speed"] as Number).toDouble(),
                    (best["yaw_deg"] as Number).toDouble(),
                    best["outcome"],
                    timing,
                ),
        )
    }

    private suspend fun explainLastLaunch(call: suspend (String, Map<String, Any?>) -> ToolResult, listener: CopilotListener) {
        val view = call("describe_current_view", emptyMap())
        @Suppress("UNCHECKED_CAST")
        val last = view.data["last_launch"] as? Map<String, Any?>
        if (last == null) {
            listener.onText("You haven't launched anything yet. Pull a body back from the pad, or let me find a launch for you.")
            return
        }
        val speed = (last["speed"] as Number).toDouble()
        val fate = last["fate"] as String
        val diagnosis =
            when {
                fate.contains("star") || fate.contains("merged") ->
                    String.format(Locale.US, "Your throw at speed %.2f didn't carry enough sideways speed, so gravity pulled it inward and it %s.", speed, fate)
                fate.contains("out of the system") ->
                    String.format(Locale.US, "At speed %.2f it was faster than escape speed here, so it %s.", speed, fate)
                else -> String.format(Locale.US, "Your last throw (speed %.2f) is %s.", speed, fate)
            }
        solve(call, listener, intro = "$diagnosis Here's a fix.")
    }

    private suspend fun explainSelected(call: suspend (String, Map<String, Any?>) -> ToolResult, listener: CopilotListener) {
        val view = call("describe_current_view", emptyMap())
        @Suppress("UNCHECKED_CAST")
        val sel = view.data["selected"] as? Map<String, Any?>
        if (sel == null) {
            listener.onText("Tap a planet first, then ask me again and I'll break its orbit down.")
            return
        }
        val r = call("inspect_body", mapOf("body_id" to sel["id"]))
        val e = (r.data["eccentricity"] as? Number)?.toDouble() ?: 0.0
        val shape = when {
            e < 0.05 -> "almost perfectly circular"
            e < 0.3 -> "a gentle ellipse"
            e < 1.0 -> "a stretched ellipse"
            else -> "an open, unbound path"
        }
        listener.onText(
            String.format(
                Locale.US,
                "%s is on %s (e = %.2f) around %s. It swings from %.2f to %.2f units and laps every %.1f s. It moves fastest at the near point, exactly as Kepler's second law says.",
                r.data["name"], shape, e, r.data["parent"],
                (r.data["periapsis"] as? Number)?.toDouble() ?: 0.0,
                (r.data["apoapsis"] as? Number)?.toDouble() ?: 0.0,
                (r.data["period_s"] as? Number)?.toDouble() ?: 0.0,
            ),
        )
    }

    /** Whole-word (or whole-phrase) match, so "mission" does not count as "miss". */
    private fun String.hasAny(vararg words: String) = words.any { Regex("\\b" + Regex.escape(it) + "\\b").containsMatchIn(this) }

    private companion object {
        val LAUNCH_KEYS = setOf("yaw_deg", "pitch_deg", "speed", "delay_s")
    }
}
