package com.orbitarium.domain.mission

import com.orbitarium.domain.model.Body
import com.orbitarium.domain.model.BodyKind
import com.orbitarium.domain.model.SimEvent
import com.orbitarium.domain.physics.NBodySimulator
import java.util.Locale

/**
 * Tracks progress toward a [Mission]'s objective.
 *
 * Hold-type objectives use a per-body timer that resets whenever the condition breaks, so the
 * player must achieve a genuinely sustained orbit rather than a lucky instant.
 */
class MissionEvaluator(val mission: Mission) {
    private val holdTimers = HashMap<Int, Double>()
    private var fed = 0
    private var reached = false
    var launches = 0
        private set
    var elapsed = 0.0
        private set
    var completed = false
        private set

    fun onLaunch() {
        launches++
    }

    /**
     * Advances evaluation by [dt] simulation seconds, consuming [events] produced in that window.
     */
    fun update(sim: NBodySimulator, dt: Double, events: List<SimEvent>): MissionProgress {
        if (completed) return progress(1f, "Objective complete")
        elapsed += dt
        for (e in events) {
            when (e) {
                is SimEvent.Merged -> {
                    if (e.survivorKind == BodyKind.BLACK_HOLE) fed++
                    holdTimers.remove(e.absorbedId)
                }
                is SimEvent.BeaconReached -> {
                    val obj = mission.objective
                    val body = sim.find(e.bodyId)
                    if (obj is Objective.ReachBeacon && body != null && body.kind in obj.kind) reached = true
                }
                is SimEvent.Escaped -> holdTimers.remove(e.bodyId)
                else -> Unit
            }
        }
        return when (val obj = mission.objective) {
            is Objective.StableOrbit -> evaluateHold(sim, dt, obj.holdSeconds, obj.kind) { b ->
                val o = sim.orbitOf(b) ?: return@evaluateHold false
                val parent = sim.find(o.parentId) ?: return@evaluateHold false
                o.bound && parent.kind != BodyKind.BEACON &&
                    (parent.kind == BodyKind.STAR || parent.kind == BodyKind.BLACK_HOLE) &&
                    o.periapsis >= obj.minPeri && o.apoapsis <= obj.maxApo
            }
            is Objective.OrbitAround -> evaluateHold(sim, dt, obj.holdSeconds, obj.kind) { b ->
                val o = sim.orbitOf(b) ?: return@evaluateHold false
                val parent = sim.find(o.parentId) ?: return@evaluateHold false
                parent.kind in obj.parentKind && o.bound && o.apoapsis <= obj.maxApo &&
                    o.periapsis > parent.radius
            }
            is Objective.Circumbinary -> evaluateHold(sim, dt, obj.holdSeconds, obj.kind) { b ->
                val r = b.position.length()
                r in obj.minRadius..obj.maxRadius
            }
            is Objective.ReachBeacon -> {
                if (reached) complete() else progress(0f, "Beacon not reached yet")
            }
            is Objective.Feed -> {
                if (fed >= obj.count) complete()
                else progress(fed.toFloat() / obj.count, "$fed of ${obj.count} consumed")
            }
            Objective.FreePlay -> progress(0f, "${sim.bodies.size} bodies in play")
        }
    }

    private inline fun evaluateHold(
        sim: NBodySimulator,
        dt: Double,
        hold: Double,
        kinds: Set<BodyKind>,
        condition: (Body) -> Boolean,
    ): MissionProgress {
        var best = 0.0
        val alive = HashSet<Int>()
        for (b in sim.bodies) {
            if (b.kind !in kinds || b.held) continue
            alive += b.id
            val t = if (condition(b)) (holdTimers[b.id] ?: 0.0) + dt else 0.0
            holdTimers[b.id] = t
            if (t > best) best = t
        }
        holdTimers.keys.retainAll(alive)
        if (best >= hold) return complete()
        val remaining = hold - best
        val detail =
            if (best <= 0.0) "Waiting for a qualifying orbit"
            else String.format(Locale.US, "Holding… %.1f s to go", remaining)
        return progress((best / hold).toFloat(), detail)
    }

    private fun complete(): MissionProgress {
        completed = true
        return progress(1f, "Objective complete")
    }

    private fun progress(p: Float, detail: String) =
        MissionProgress(
            status = if (completed) MissionStatus.COMPLETE else MissionStatus.ACTIVE,
            progress = p.coerceIn(0f, 1f),
            detail = detail,
            launches = launches,
            elapsed = elapsed,
            stars = if (completed) starsFor(launches) else 0,
        )

    companion object {
        fun starsFor(launches: Int) =
            when {
                launches <= 1 -> 3
                launches <= 3 -> 2
                else -> 1
            }
    }
}
