package com.orbitarium.copilot

import com.orbitarium.domain.copilot.LaunchOutcome
import com.orbitarium.domain.copilot.LaunchPlanner
import com.orbitarium.domain.copilot.LaunchSpec
import com.orbitarium.domain.mission.MissionCatalog
import com.orbitarium.domain.mission.Objective
import com.orbitarium.engine.Actor
import com.orbitarium.engine.OrbitEngine
import java.util.Locale
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** One JSON-schema parameter of a copilot tool. */
data class ToolParam(
    val name: String,
    val type: String,
    val description: String,
    val minimum: Double? = null,
    val maximum: Double? = null,
    val enum: List<String>? = null,
)

/** Tool output: a one-line [summary] for the UI plus the numbers behind it for the model. */
data class ToolResult(val summary: String, val data: Map<String, Any?> = emptyMap(), val isError: Boolean = false) {
    fun toJson(): String = Json.encode(mapOf("summary" to summary) + data)
}

/**
 * A capability the copilot can use on the live universe. [availableWhen] mirrors the engine
 * state: e.g. `withdraw_proposal` only makes sense while a proposal is pending. The full set is
 * always declared to the model (a stable tool list keeps prompt caching effective); calling an
 * unavailable tool returns an error explaining why.
 */
class CopilotTool(
    val name: String,
    val description: String,
    val params: List<ToolParam> = emptyList(),
    val availableWhen: (OrbitEngine) -> Boolean = { true },
    val unavailableReason: String = "",
    val run: suspend (Map<String, Any?>) -> ToolResult,
)

/**
 * The tools the copilot uses to operate Orbitarium. Every mutation goes through [OrbitEngine]
 * with [Actor.AGENT], so the shared activity log shows who did what.
 *
 * Engine access happens on [main]; planner searches run on [compute].
 */
class CopilotToolbox(
    private val engine: OrbitEngine,
    private val planner: LaunchPlanner = LaunchPlanner(),
    private val main: CoroutineDispatcher = Dispatchers.Main,
    private val compute: CoroutineDispatcher = Dispatchers.Default,
) {
    val tools: List<CopilotTool> = buildTools()

    fun find(name: String): CopilotTool? = tools.firstOrNull { it.name == name }

    fun isAvailable(tool: CopilotTool): Boolean = tool.availableWhen(engine)

    suspend fun call(name: String, args: Map<String, Any?>): ToolResult {
        val tool = find(name) ?: return ToolResult("Unknown tool $name", isError = true)
        val ok = withContext(main) { tool.availableWhen(engine) }
        if (!ok) return ToolResult("$name is not available right now: ${tool.unavailableReason}", isError = true)
        return try {
            tool.run(args)
        } catch (e: IllegalArgumentException) {
            ToolResult("Invalid input for $name: ${e.message}", isError = true)
        }
    }

    private fun buildTools() =
        listOf(
            CopilotTool(
                name = "describe_system",
                description =
                    "Read the live universe: current mission and objective, progress, every body with its mass, " +
                        "position and orbit around its dominant attractor, and what is waiting on the launch pad. " +
                        "Call this first.",
            ) { withContext(main) { describeSystem() } },
            CopilotTool(
                name = "describe_current_view",
                description =
                    "See what the player is doing right now: the body they selected, whether they are aiming a " +
                        "slingshot (speed, predicted collision), their most recent launch and its fate, and the last " +
                        "actions in the shared log. Use it to answer questions about 'this' or 'my last throw'.",
            ) { withContext(main) { describeView() } },
            CopilotTool(
                name = "inspect_body",
                description = "Orbital elements of one body: parent, distance, speed, eccentricity, periapsis, apoapsis, period.",
                params = listOf(ToolParam("body_id", "integer", "Body id from describe_system")),
            ) { args -> withContext(main) { inspect(args.int("body_id")) } },
            CopilotTool(
                name = "simulate_launch",
                description =
                    "Test one slingshot launch of the pad body without changing anything: runs the real physics and " +
                        "the mission's own scoring forward on a private copy and reports the outcome. Yaw 0 points " +
                        "away from the player (−z, usually toward the star), +90 points right (+x); pitch is up/down.",
                params = launchParams(),
                availableWhen = { it.padBody != null },
                unavailableReason = "nothing is waiting on the launch pad",
            ) { args ->
                val spec = specFrom(args)
                val snap = withContext(main) { snapshot() } ?: return@CopilotTool noPad()
                val o = withContext(compute) { planner.evaluate(snap, spec) }
                ToolResult("${spec.describe()} → ${o.verdict}", outcomeData(o))
            },
            CopilotTool(
                name = "search_launch_solutions",
                description =
                    "Search hundreds of slingshot launches for the current mission and return the best working ones, " +
                        "ranked by time to success, plus counts of rejected launches by reason. Takes a few seconds.",
                params = listOf(ToolParam("max_results", "integer", "How many distinct solutions to return", 1.0, 5.0)),
                availableWhen = { it.padBody != null },
                unavailableReason = "nothing is waiting on the launch pad",
            ) { args ->
                val snap = withContext(main) { snapshot() } ?: return@CopilotTool noPad()
                val max = (args["max_results"] as? Number)?.toInt()?.coerceIn(1, 5) ?: 3
                val r = withContext(compute) { planner.search(snap, max) }
                val summary =
                    if (r.best.isEmpty()) "No working launch in ${r.tried} simulations"
                    else "${r.best.size} solutions from ${r.tried} simulations; best: ${r.best.first().spec.describe()}"
                ToolResult(
                    summary,
                    mapOf(
                        "solutions" to r.best.map(::outcomeData),
                        "rejected" to r.rejected.entries.associate { it.key.label to it.value },
                        "simulations" to r.tried,
                    ),
                )
            },
            CopilotTool(
                name = "propose_launch",
                description =
                    "Show a launch to the player as a dotted ghost trajectory with your rationale. Nothing launches " +
                        "until the player accepts it with a pinch. This does not block: after proposing, end your turn " +
                        "and tell the player what you proposed and why. Only one proposal can be pending.",
                params = launchParams() + ToolParam("rationale", "string", "One sentence the player will read on the proposal card"),
                availableWhen = { it.padBody != null && it.proposal == null },
                unavailableReason = "either nothing is on the pad or a proposal is already pending (withdraw it first)",
            ) { args ->
                val spec = specFrom(args)
                val rationale = (args["rationale"] as? String)?.take(240) ?: ""
                val snap = withContext(main) { snapshot() } ?: return@CopilotTool noPad()
                val o = withContext(compute) { planner.evaluate(snap, spec) }
                val p = withContext(main) { engine.proposeLaunch(spec, rationale, o.verdict) } ?: return@CopilotTool noPad()
                ToolResult(
                    "Plan #${p.id} shown to the player: ${spec.describe()} (${o.verdict}). Awaiting their decision.",
                    mapOf("proposal_id" to p.id, "status" to "pending_player_decision") + outcomeData(o),
                )
            },
            CopilotTool(
                name = "withdraw_proposal",
                description = "Remove your pending proposal, e.g. to replace it with a better one.",
                availableWhen = { it.proposal != null },
                unavailableReason = "no proposal is pending",
            ) {
                withContext(main) {
                    engine.rejectProposal(Actor.AGENT)
                    ToolResult("Proposal withdrawn")
                }
            },
            CopilotTool(
                name = "focus_body",
                description = "Highlight a body for the player (selection ring + inspector card), like pointing at it.",
                params = listOf(ToolParam("body_id", "integer", "Body id from describe_system")),
            ) { args ->
                withContext(main) {
                    val id = args.int("body_id")
                    val b = engine.simulator.find(id) ?: return@withContext ToolResult("No body $id", isError = true)
                    engine.select(id, Actor.AGENT)
                    ToolResult("Focused on ${b.name}")
                }
            },
            CopilotTool(
                name = "set_time_scale",
                description = "Slow down or speed up the simulation so the player can watch something. 1 is normal speed.",
                params = listOf(ToolParam("scale", "number", "Time multiplier", 0.1, 4.0)),
            ) { args ->
                val scale = (args["scale"] as? Number)?.toFloat()?.coerceIn(0.1f, 4f) ?: 1f
                withContext(main) {
                    engine.updateSettings { it.copy(timeScale = scale, paused = false) }
                    engine.log(Actor.AGENT, String.format(Locale.US, "Set time warp to %.2g×", scale))
                    ToolResult(String.format(Locale.US, "Time warp %.2g×", scale))
                }
            },
            CopilotTool(
                name = "load_mission",
                description = "Switch to another mission. Only do this when the player asks for it.",
                params = listOf(ToolParam("mission_id", "string", "Mission to load", enum = MissionCatalog.all.map { it.id })),
            ) { args ->
                val id = args["mission_id"] as? String ?: throw IllegalArgumentException("mission_id is required")
                require(MissionCatalog.all.any { it.id == id }) { "unknown mission $id" }
                withContext(main) {
                    engine.loadMission(id, Actor.AGENT)
                    ToolResult("Loaded ${engine.mission.title}")
                }
            },
        )

    private fun launchParams() =
        listOf(
            ToolParam("yaw_deg", "number", "Horizontal launch direction in degrees", -180.0, 180.0),
            ToolParam("pitch_deg", "number", "Vertical launch angle in degrees", -45.0, 45.0),
            ToolParam("speed", "number", "Launch speed in simulation units (pad body limit applies)", 0.0, 2.2),
            ToolParam("delay_s", "number", "Seconds of simulation time to wait before launching; 0 launches immediately", 0.0, 20.0),
        )

    private fun specFrom(args: Map<String, Any?>): LaunchSpec {
        fun num(k: String) = (args[k] as? Number)?.toDouble() ?: throw IllegalArgumentException("$k is required")
        return LaunchSpec(
            yawDeg = num("yaw_deg").coerceIn(-180.0, 180.0),
            pitchDeg = num("pitch_deg").coerceIn(-45.0, 45.0),
            speed = num("speed").coerceIn(0.0, 2.2),
            delay = ((args["delay_s"] as? Number)?.toDouble() ?: 0.0).coerceIn(0.0, 20.0),
        )
    }

    private fun Map<String, Any?>.int(k: String): Int = (this[k] as? Number)?.toInt() ?: throw IllegalArgumentException("$k is required")

    private fun snapshot(): LaunchPlanner.Snapshot? {
        val pad = engine.padBody ?: return null
        return planner.snapshot(engine.simulator, pad.id, engine.mission)
    }

    private fun noPad() = ToolResult("Nothing is waiting on the launch pad", isError = true)

    private fun outcomeData(o: LaunchOutcome): Map<String, Any?> =
        mapOf(
            "yaw_deg" to o.spec.yawDeg,
            "pitch_deg" to o.spec.pitchDeg,
            "speed" to round(o.spec.speed),
            "delay_s" to round(o.spec.delay),
            "succeeds" to o.completes,
            "outcome" to o.verdict,
            "seconds" to round(o.time),
            "initial_periapsis" to round(o.periapsis),
            "initial_apoapsis" to round(o.apoapsis),
            "initial_eccentricity" to round(o.eccentricity),
        )

    private fun describeSystem(): ToolResult {
        val m = engine.mission
        val st = engine.state.value
        val bodies =
            engine.simulator.bodies.map { b ->
                val o = if (b.fixed || b.held) null else engine.simulator.orbitOf(b)
                mapOf(
                    "id" to b.id,
                    "name" to b.name,
                    "kind" to b.kind.name.lowercase(),
                    "mass" to b.mass,
                    "position" to listOf(round(b.position.x), round(b.position.y), round(b.position.z)),
                    "fixed" to b.fixed,
                    "on_launch_pad" to (b.id == engine.padBody?.id),
                    "orbit" to o?.let { el ->
                        mapOf(
                            "parent" to engine.simulator.find(el.parentId)?.name,
                            "bound" to el.bound,
                            "eccentricity" to round(el.eccentricity),
                            "periapsis" to round(el.periapsis),
                            "apoapsis" to round(el.apoapsis),
                        )
                    },
                )
            }
        val objective =
            when (val o = m.objective) {
                is Objective.StableOrbit -> mapOf("type" to "stable_orbit", "min_periapsis" to o.minPeri, "max_apoapsis" to o.maxApo, "hold_seconds" to o.holdSeconds)
                is Objective.OrbitAround -> mapOf("type" to "orbit_around", "parent" to o.parentKind.map { it.name.lowercase() }, "max_apoapsis" to o.maxApo, "hold_seconds" to o.holdSeconds)
                is Objective.ReachBeacon -> mapOf("type" to "reach_beacon")
                is Objective.Circumbinary -> mapOf("type" to "circumbinary", "min_radius" to o.minRadius, "max_radius" to o.maxRadius, "hold_seconds" to o.holdSeconds)
                is Objective.Feed -> mapOf("type" to "feed_black_hole", "count" to o.count)
                Objective.FreePlay -> mapOf("type" to "sandbox")
            }
        return ToolResult(
            "Mission ${m.number} ${m.title}: ${m.objective.summary} · ${bodies.size} bodies",
            mapOf(
                "mission" to mapOf("id" to m.id, "title" to m.title, "objective" to m.objective.summary, "hint" to m.hint),
                "objective_rules" to objective,
                "progress" to mapOf("status" to st.progress.status.name.lowercase(), "fraction" to st.progress.progress, "detail" to st.progress.detail, "launches" to st.progress.launches),
                "launch_pad" to listOf(m.launchPad.x, m.launchPad.y, m.launchPad.z),
                "pad_body" to engine.padBody?.let { mapOf("id" to it.id, "kind" to it.kind.name.lowercase(), "max_speed" to LaunchPlanner.maxSpeed(it.kind)) },
                "bodies" to bodies,
                "pending_proposal" to st.proposal?.id,
            ),
        )
    }

    private fun describeView(): ToolResult {
        val st = engine.state.value
        val last = engine.lastLaunch
        val lastData =
            last?.let {
                val v = it.velocity
                mapOf(
                    "by" to it.actor.label,
                    "kind" to it.kind.name.lowercase(),
                    "speed" to round(v.length()),
                    "yaw_deg" to round(Math.toDegrees(kotlin.math.atan2(v.x, -v.z))),
                    "pitch_deg" to round(Math.toDegrees(kotlin.math.asin((v.y / v.length().coerceAtLeast(1e-9)).coerceIn(-1.0, 1.0)))),
                    "fate" to (it.fate ?: "still flying"),
                    "fate_after_s" to round(it.fateTime),
                )
            }
        val summary =
            buildString {
                append(st.selected?.let { "Player is looking at ${it.name}" } ?: "Nothing selected")
                st.aiming?.let { append(String.format(Locale.US, "; aiming at speed %.2f%s", it.launchSpeed, if (it.willCollide) " on a collision course" else "")) }
                last?.let { append("; last launch ${it.fate ?: "still flying"}") }
            }
        return ToolResult(
            summary,
            mapOf(
                "selected" to st.selected?.let { mapOf("id" to it.id, "name" to it.name, "bound" to it.bound, "eccentricity" to round(it.eccentricity), "period_s" to round(it.period)) },
                "aiming" to st.aiming?.let { mapOf("speed" to round(it.launchSpeed), "will_collide" to it.willCollide, "bound" to it.bound) },
                "last_launch" to lastData,
                "immersive" to st.immersive,
                "recent_actions" to st.activity.takeLast(6).map { "${it.actor.label}: ${it.text}" },
            ),
        )
    }

    private fun inspect(id: Int): ToolResult {
        val b = engine.simulator.find(id) ?: return ToolResult("No body $id", isError = true)
        val o = engine.simulator.orbitOf(b) ?: return ToolResult("${b.name} has nothing to orbit", mapOf("id" to id))
        val parent = engine.simulator.find(o.parentId)
        return ToolResult(
            String.format(Locale.US, "%s orbits %s: e=%.2f, peri %.2f, apo %.2f", b.name, parent?.name ?: "?", o.eccentricity, o.periapsis, o.apoapsis),
            mapOf(
                "name" to b.name,
                "parent" to parent?.name,
                "bound" to o.bound,
                "distance" to round(o.distance),
                "speed" to round(o.speed),
                "eccentricity" to round(o.eccentricity),
                "periapsis" to round(o.periapsis),
                "apoapsis" to round(o.apoapsis),
                "period_s" to round(o.period / OrbitEngine.BASE_RATE),
                "specific_energy" to round(o.specificEnergy),
            ),
        )
    }

    private fun round(v: Double): Double = if (v.isFinite()) Math.round(v * 1000.0) / 1000.0 else v
}
