package com.orbitarium.domain.copilot

import com.orbitarium.domain.mission.Mission
import com.orbitarium.domain.mission.MissionEvaluator
import com.orbitarium.domain.mission.MissionStatus
import com.orbitarium.domain.mission.Objective
import com.orbitarium.domain.model.BodyKind
import com.orbitarium.domain.model.SimEvent
import com.orbitarium.domain.model.Vec3
import com.orbitarium.domain.physics.NBodySimulator
import com.orbitarium.domain.physics.OrbitMath
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** A slingshot launch the copilot can test, propose, and the player can accept. */
data class LaunchSpec(val yawDeg: Double, val pitchDeg: Double, val speed: Double, val delay: Double = 0.0) {
    /** Unit launch direction. Yaw 0 points away from the player (−z), +90 points right (+x). */
    val direction: Vec3
        get() {
            val yaw = Math.toRadians(yawDeg)
            val pitch = Math.toRadians(pitchDeg)
            return Vec3(sin(yaw) * cos(pitch), sin(pitch), -cos(yaw) * cos(pitch))
        }

    val velocity: Vec3
        get() = direction * speed

    fun describe(): String =
        String.format(Locale.US, "yaw %.0f°, pitch %.0f°, speed %.2f", yawDeg, pitchDeg, speed) +
            if (delay > 0.0) String.format(Locale.US, ", after %.1f s", delay) else ""
}

/** What happens to a launch, found by running the real simulator and mission evaluator forward. */
data class LaunchOutcome(
    val spec: LaunchSpec,
    val completes: Boolean,
    /** Best objective progress reached, 0..1. */
    val progress: Float,
    /** Simulation seconds from release until the objective completed (or the horizon). */
    val time: Double,
    /** Short human-readable fate, e.g. "holds a stable orbit for 10 s" or "burns up in the star at 2.3 s". */
    val verdict: String,
    /** Failure class used to group rejected candidates, or null when it succeeded. */
    val rejection: Rejection?,
    val periapsis: Double,
    val apoapsis: Double,
    val eccentricity: Double,
    /** How close a failed launch came (lower is closer): beacon miss distance, else missing progress. */
    val miss: Double = 0.0,
) {
    enum class Rejection(val label: String) {
        COLLISION("hits a massive body"),
        ESCAPE("escapes the system"),
        ORBIT_OUT_OF_SPEC("orbit misses the target band"),
        TOO_SLOW("does not finish in time"),
    }
}

data class PlanSearch(
    val best: List<LaunchOutcome>,
    val rejected: Map<LaunchOutcome.Rejection, Int>,
    val tried: Int,
)

/**
 * Plans slingshot launches by simulating them on a private copy of the universe and scoring them
 * with the mission's own [MissionEvaluator]. This is the instrument the copilot shares with the
 * player: the same physics, the same objective, no shortcuts.
 *
 * Pure Kotlin and thread-safe (it never touches the live simulator after [snapshot]), so searches
 * can run off the main thread.
 */
class LaunchPlanner(private val step: Double = 1.0 / 30.0) {

    /** Immutable copy of the live universe, taken on the main thread. */
    class Snapshot internal constructor(
        internal val bodies: List<BodyCopy>,
        val padId: Int,
        val padKind: BodyKind,
        val mission: Mission,
    ) {
        val padPosition: Vec3
            get() = bodies.first { it.id == padId }.position
    }

    internal data class BodyCopy(
        val id: Int,
        val kind: BodyKind,
        val mass: Double,
        val position: Vec3,
        val velocity: Vec3,
        val name: String,
        val fixed: Boolean,
        val held: Boolean,
        val inert: Boolean,
    )

    fun snapshot(sim: NBodySimulator, padId: Int, mission: Mission): Snapshot? {
        val pad = sim.find(padId) ?: return null
        val copies = sim.bodies.map { BodyCopy(it.id, it.kind, it.mass, it.position, it.velocity, it.name, it.fixed, it.held, it.inert) }
        return Snapshot(copies, padId, pad.kind, mission)
    }

    /** Runs one launch forward and reports what happens. */
    fun evaluate(snap: Snapshot, spec: LaunchSpec): LaunchOutcome {
        val sim = NBodySimulator()
        var padNewId = -1
        for (c in snap.bodies) {
            val b = sim.addBody(c.kind, c.position, c.velocity, c.mass, c.name, c.fixed)
            b.held = c.held
            b.inert = c.inert
            if (c.id == snap.padId) padNewId = b.id
        }
        sim.drainEvents()
        val mission = snap.mission
        val evaluator = MissionEvaluator(mission)
        // Wait out the launch delay in whole physics steps; the engine fires timed plans after
        // exactly the same number of steps, so chaotic fly-bys replay identically.
        repeat(delaySteps(spec.delay, sim.fixedStep)) {
            sim.step(sim.fixedStep)
            evaluator.update(sim, sim.fixedStep, sim.drainEvents())
        }
        sim.launch(padNewId, NBodySimulator.clampSpeed(spec.velocity, maxSpeed(snap.padKind)))
        evaluator.onLaunch()
        sim.drainEvents()

        val first = sim.find(padNewId)?.let { sim.orbitOf(it) }
        val horizon = horizonFor(mission.objective)
        var best = 0f
        var flight = 0.0
        var fate: String? = null
        var rejection: LaunchOutcome.Rejection? = null
        val beacons = sim.bodies.filter { it.kind == BodyKind.BEACON }
        var minMiss = Double.MAX_VALUE
        while (flight < horizon) {
            sim.advance(step)
            flight += step
            sim.find(padNewId)?.let { b ->
                for (bc in beacons) minMiss = minOf(minMiss, (b.position - bc.position).length() - bc.radius - b.radius)
            }
            val events = sim.drainEvents()
            val p = evaluator.update(sim, step, events)
            if (p.progress > best) best = p.progress
            if (p.status == MissionStatus.COMPLETE) {
                return LaunchOutcome(spec, true, 1f, flight, successVerdict(mission.objective, flight), null,
                    first?.periapsis ?: 0.0, first?.apoapsis ?: 0.0, first?.eccentricity ?: 0.0)
            }
            for (e in events) {
                if (e is SimEvent.Merged && e.absorbedId == padNewId) {
                    if (mission.objective is Objective.Feed && e.survivorKind == BodyKind.BLACK_HOLE) {
                        // One feeding is one step of a multi-launch objective: count it as a success.
                        return LaunchOutcome(spec, true, p.progress, flight,
                            String.format(Locale.US, "crosses the event horizon after %.1f s", flight), null, 0.0, 0.0, 0.0)
                    }
                    val into = e.survivorKind.displayName.lowercase()
                    fate = String.format(Locale.US, "falls into the %s at %.1f s", into, flight)
                    rejection = LaunchOutcome.Rejection.COLLISION
                } else if (e is SimEvent.Escaped && e.bodyId == padNewId) {
                    fate = String.format(Locale.US, "escapes the system at %.1f s", flight)
                    rejection = LaunchOutcome.Rejection.ESCAPE
                }
            }
            if (fate != null && sim.find(padNewId) == null) break
        }
        if (fate == null) {
            fate = if (first != null && first.bound) {
                String.format(Locale.US, "settles into an orbit (peri %.2f, apo %.2f) outside the target band", first.periapsis, first.apoapsis)
            } else {
                "stays in play but never meets the objective"
            }
            rejection = if (best > 0f) LaunchOutcome.Rejection.TOO_SLOW else LaunchOutcome.Rejection.ORBIT_OUT_OF_SPEC
        }
        val miss = if (beacons.isNotEmpty()) minMiss else 1.0 - best
        return LaunchOutcome(spec, false, best, flight, fate, rejection ?: LaunchOutcome.Rejection.TOO_SLOW,
            first?.periapsis ?: 0.0, first?.apoapsis ?: 0.0, first?.eccentricity ?: 0.0, miss)
    }

    /**
     * Searches a grid of launches, cheapest-to-reject first. Analytic two-body elements prune
     * obviously wrong orbits before anything is simulated. Stops after [maxResults] successes.
     */
    fun search(snap: Snapshot, maxResults: Int = 3, onProgress: (Int) -> Unit = {}): PlanSearch {
        val mission = snap.mission
        val vmax = maxSpeed(snap.padKind)
        val beacon = mission.objective is Objective.ReachBeacon
        val pitches = if (beacon) listOf(0.0, 6.0, -6.0, 12.0) else listOf(0.0, 8.0, -8.0)
        val delays = if (beacon) (0..10).map { it * 0.75 } else listOf(0.0)
        val yaws = (0 until 24).map { it * 15.0 - 180.0 }
        val speeds = (1..16).map { vmax * it / 16.0 }

        val attractor = snap.bodies.filter { it.id != snap.padId && it.kind != BodyKind.BEACON && it.mass > 0 }.maxByOrNull {
            it.mass / ((it.position - snap.padPosition).lengthSquared() + 1e-4)
        }
        val mu = (attractor?.mass ?: 1.0)
        val rel = snap.padPosition - (attractor?.position ?: Vec3.ZERO)
        val vc = sqrt(mu / rel.length())

        val candidates = ArrayList<LaunchSpec>()
        for (d in delays) for (p in pitches) for (y in yaws) for (s in speeds) candidates += LaunchSpec(y, p, s, d)
        if (beacon) {
            // Timed fly-bys: sample the whole grid evenly, then refine around the closest misses.
            candidates.shuffle(java.util.Random(7))
        } else {
            // Orbits: launches near circular speed are the likeliest to work, so try them first.
            candidates.sortBy { abs(it.speed - vc) + abs(it.pitchDeg) * 0.01 + it.delay * 0.02 }
        }
        val nearMisses = ArrayList<LaunchOutcome>()

        val rejected = LinkedHashMap<LaunchOutcome.Rejection, Int>()
        val wins = ArrayList<LaunchOutcome>()
        var tried = 0
        val gridBudget = if (beacon) BEACON_SIMULATIONS else MAX_SIMULATIONS

        fun record(o: LaunchOutcome) {
            if (o.completes) {
                // Keep distinct solutions: skip near-duplicates of an existing win.
                val dup = wins.any { abs(it.spec.yawDeg - o.spec.yawDeg) < 10 && abs(it.spec.speed - o.spec.speed) < vmax * 0.1 && abs(it.spec.delay - o.spec.delay) < 0.5 }
                if (!dup) wins += o
            } else {
                rejected.merge(o.rejection ?: LaunchOutcome.Rejection.TOO_SLOW, 1, Int::plus)
                nearMisses += o
                if (nearMisses.size > 64) {
                    nearMisses.sortBy { it.miss }
                    nearMisses.subList(16, nearMisses.size).clear()
                }
            }
        }

        // 1) Coarse pass over the grid, evaluated in parallel batches.
        var i = 0
        while (i < candidates.size && wins.size < maxResults && tried < gridBudget) {
            val batch = ArrayList<LaunchSpec>(BATCH)
            while (i < candidates.size && batch.size < BATCH) {
                val spec = candidates[i++]
                if (spec.delay == 0.0 && prune(mission.objective, mu, rel, spec.velocity - (attractor?.velocity ?: Vec3.ZERO))) {
                    rejected.merge(LaunchOutcome.Rejection.ORBIT_OUT_OF_SPEC, 1, Int::plus)
                } else {
                    batch += spec
                }
            }
            for (o in evaluateAll(snap, batch)) record(o)
            tried += batch.size
            onProgress(tried)
        }

        // 2) Refine: hill-climb from the closest misses, trying all nudges at once, shrinking the step.
        nearMisses.sortBy { it.miss }
        val seeds = nearMisses.take(if (beacon) 10 else 4).toList()
        val refineLimit = tried + if (beacon) BEACON_REFINE else REFINE_SIMULATIONS
        for (seed in seeds) {
            if (wins.size >= maxResults || tried >= refineLimit) break
            var cur = seed
            var scale = 1.0
            while (scale > 0.1 && !cur.completes && tried < refineLimit) {
                val trials = evaluateAll(snap, nudges(cur.spec, scale, vmax, beacon))
                tried += trials.size
                val win = trials.firstOrNull { it.completes }
                val better = trials.filter { !it.completes }.minByOrNull { it.miss }
                when {
                    win != null -> cur = win
                    better != null && better.miss < cur.miss - 1e-4 -> cur = better
                    else -> scale *= 0.5
                }
                trials.filter { !it.completes }.forEach { rejected.merge(it.rejection ?: LaunchOutcome.Rejection.TOO_SLOW, 1, Int::plus) }
            }
            if (cur.completes) record(cur)
        }
        wins.sortBy { it.time }
        return PlanSearch(wins, rejected, tried)
    }

    /** Evaluates launches in parallel; each evaluation owns a private simulator copy. */
    private fun evaluateAll(snap: Snapshot, specs: List<LaunchSpec>): List<LaunchOutcome> =
        specs.parallelStream().map { evaluate(snap, it) }.collect(java.util.stream.Collectors.toList())

    private fun nudges(s: LaunchSpec, k: Double, vmax: Double, timed: Boolean): List<LaunchSpec> {
        val out = ArrayList<LaunchSpec>()
        for (d in listOf(-1.0, 1.0)) {
            out += s.copy(yawDeg = s.yawDeg + d * 6.0 * k)
            out += s.copy(speed = (s.speed + d * 0.05 * vmax * k).coerceIn(0.02, vmax))
            out += s.copy(pitchDeg = (s.pitchDeg + d * 4.0 * k).coerceIn(-45.0, 45.0))
            if (timed) out += s.copy(delay = (s.delay + d * 0.5 * k).coerceAtLeast(0.0))
            // Diagonal moves help in the narrow valleys of fly-by solutions.
            out += s.copy(yawDeg = s.yawDeg + d * 4.0 * k, speed = (s.speed - d * 0.03 * vmax * k).coerceIn(0.02, vmax))
            if (timed) out += s.copy(delay = (s.delay + d * 0.35 * k).coerceAtLeast(0.0), yawDeg = s.yawDeg - d * 3.0 * k)
        }
        return out
    }

    private fun prune(obj: Objective, mu: Double, rel: Vec3, vel: Vec3): Boolean {
        val el = OrbitMath.elements(mu, rel, vel, 0)
        return when (obj) {
            is Objective.StableOrbit -> !el.bound || el.periapsis < obj.minPeri * 0.8 || el.apoapsis > obj.maxApo * 1.25
            is Objective.OrbitAround -> !el.bound || el.apoapsis > obj.maxApo * 1.25
            else -> false
        }
    }

    private fun horizonFor(obj: Objective): Double =
        when (obj) {
            is Objective.StableOrbit -> obj.holdSeconds + 14.0
            is Objective.OrbitAround -> obj.holdSeconds + 14.0
            is Objective.Circumbinary -> obj.holdSeconds + 14.0
            is Objective.ReachBeacon -> 30.0
            is Objective.Feed -> 16.0
            Objective.FreePlay -> 12.0
        }

    private fun successVerdict(obj: Objective, t: Double): String =
        when (obj) {
            is Objective.ReachBeacon -> String.format(Locale.US, "reaches the beacon after %.1f s", t)
            is Objective.Feed -> String.format(Locale.US, "is swallowed by the black hole after %.1f s", t)
            else -> String.format(Locale.US, "completes the objective after %.1f s", t)
        }

    companion object {
        /** Upper bound on full simulations per search, to keep searches to a few seconds on device. */
        const val MAX_SIMULATIONS = 700

        /** Extra simulations for refining near misses. */
        const val REFINE_SIMULATIONS = 400

        /** Timed fly-bys have tiny solution sets, so they get a larger (parallel) budget. */
        const val BEACON_SIMULATIONS = 3000
        const val BEACON_REFINE = 2500
        private const val BATCH = 128

        /** Launch delays are quantised to whole fixed physics steps. */
        fun delaySteps(delay: Double, fixedStep: Double): Int = Math.round(delay / fixedStep).toInt().coerceAtLeast(0)

        fun maxSpeed(kind: BodyKind): Double =
            when (kind) {
                BodyKind.PROBE -> 0.95
                BodyKind.STAR, BodyKind.BLACK_HOLE -> 1.2
                else -> 2.2
            }
    }
}
