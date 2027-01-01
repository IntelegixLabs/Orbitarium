package com.orbitarium.domain.physics

import com.orbitarium.domain.model.Body
import com.orbitarium.domain.model.BodyKind
import com.orbitarium.domain.model.SimEvent
import com.orbitarium.domain.model.Vec3
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Softened N-body gravity simulation using a symplectic kick-drift-kick leapfrog integrator.
 *
 * Units are "simulation units": G = 1, a reference star has mass 1, and the playable system has a
 * radius of roughly 1. The renderer maps one simulation unit to a container-dependent number of
 * meters, so the same simulation drives both the tabletop volume and the room-scale Stage.
 *
 * Leapfrog is time-reversible and conserves energy well over long runs, which keeps orbits stable
 * for hours instead of spiralling in or out like explicit Euler would.
 */
class NBodySimulator(
    val g: Double = 1.0,
    /** Plummer softening length; avoids singular forces during close encounters. */
    val softening: Double = 0.012,
    /** Fixed integration step in simulation seconds. */
    val fixedStep: Double = 1.0 / 240.0,
    /** Bodies further than this from the origin are considered lost to deep space. */
    val boundsRadius: Double = 2.6,
    /** Upper bound on substeps per [advance] call, prevents a spiral of death after a hitch. */
    val maxSubstepsPerAdvance: Int = 96,
) {
    private val _bodies = ArrayList<Body>()
    val bodies: List<Body>
        get() = _bodies

    private val events = ArrayList<SimEvent>()
    private var nextId = 1
    private var accumulator = 0.0

    var time: Double = 0.0
        private set

    // Scratch acceleration buffers, reused every step to avoid per-frame allocation.
    private var ax = DoubleArray(16)
    private var ay = DoubleArray(16)
    private var az = DoubleArray(16)

    fun clear() {
        _bodies.clear()
        events.clear()
        accumulator = 0.0
        time = 0.0
        nextId = 1
    }

    fun addBody(
        kind: BodyKind,
        position: Vec3,
        velocity: Vec3 = Vec3.ZERO,
        mass: Double = kind.defaultMass,
        name: String? = null,
        fixed: Boolean? = null,
        color: Int? = null,
    ): Body {
        val body = Body(nextId++, kind, mass, position, velocity)
        name?.let { body.name = it }
        fixed?.let { body.fixed = it }
        color?.let { body.color = it }
        if (body.fixed) body.velocity = Vec3.ZERO
        body.bornAt = time
        _bodies += body
        events += SimEvent.Spawned(time, body.id, kind)
        return body
    }

    fun find(id: Int): Body? = _bodies.firstOrNull { it.id == id }

    fun remove(id: Int): Boolean = _bodies.removeAll { it.id == id }

    /** Releases a held body with a new velocity (slingshot launch). */
    fun launch(id: Int, velocity: Vec3) {
        val b = find(id) ?: return
        b.held = false
        b.inert = false
        if (!b.fixed) b.velocity = velocity
        events += SimEvent.Launched(time, id, velocity.length())
    }

    /** Returns and clears the events produced since the last call. */
    fun drainEvents(): List<SimEvent> {
        if (events.isEmpty()) return emptyList()
        val out = ArrayList(events)
        events.clear()
        return out
    }

    /**
     * Advances the simulation by [dt] simulation seconds using fixed substeps. Leftover time is
     * accumulated so the result is independent of the render frame rate.
     */
    fun advance(dt: Double) {
        if (dt <= 0.0 || !dt.isFinite()) return
        accumulator += dt
        var steps = 0
        while (accumulator >= fixedStep && steps < maxSubstepsPerAdvance) {
            step(fixedStep)
            accumulator -= fixedStep
            steps++
        }
        if (steps == maxSubstepsPerAdvance) accumulator = 0.0
    }

    /** One leapfrog step of exactly [h] simulation seconds. */
    fun step(h: Double) {
        val n = _bodies.size
        if (n == 0) {
            time += h
            return
        }
        ensureScratch(n)
        computeAccelerations(_bodies, ax, ay, az)
        // Kick (half) + drift
        for (i in 0 until n) {
            val b = _bodies[i]
            if (b.fixed || b.held) continue
            val v = Vec3(b.velocity.x + ax[i] * h * 0.5, b.velocity.y + ay[i] * h * 0.5, b.velocity.z + az[i] * h * 0.5)
            b.velocity = v
            b.position = b.position + v * h
        }
        computeAccelerations(_bodies, ax, ay, az)
        // Kick (half)
        for (i in 0 until n) {
            val b = _bodies[i]
            if (b.fixed || b.held) continue
            b.velocity = Vec3(b.velocity.x + ax[i] * h * 0.5, b.velocity.y + ay[i] * h * 0.5, b.velocity.z + az[i] * h * 0.5)
        }
        time += h
        resolveContacts()
        removeEscapees()
    }

    private fun ensureScratch(n: Int) {
        if (ax.size < n) {
            val cap = max(n, ax.size * 2)
            ax = DoubleArray(cap)
            ay = DoubleArray(cap)
            az = DoubleArray(cap)
        }
    }

    private fun computeAccelerations(list: List<Body>, ax: DoubleArray, ay: DoubleArray, az: DoubleArray) {
        val n = list.size
        val eps2 = softening * softening
        for (i in 0 until n) {
            ax[i] = 0.0
            ay[i] = 0.0
            az[i] = 0.0
        }
        for (j in 0 until n) {
            val src = list[j]
            if (src.massless || src.inert || src.mass <= 0.0) continue
            val gm = g * src.mass
            val sx = src.position.x
            val sy = src.position.y
            val sz = src.position.z
            for (i in 0 until n) {
                if (i == j) continue
                val b = list[i]
                if (b.fixed || b.held) continue
                val dx = sx - b.position.x
                val dy = sy - b.position.y
                val dz = sz - b.position.z
                val r2 = dx * dx + dy * dy + dz * dz + eps2
                val inv = 1.0 / (r2 * sqrt(r2))
                ax[i] += gm * dx * inv
                ay[i] += gm * dy * inv
                az[i] += gm * dz * inv
            }
        }
    }

    private fun resolveContacts() {
        var i = 0
        while (i < _bodies.size) {
            var j = i + 1
            var removedI = false
            while (j < _bodies.size) {
                val a = _bodies[i]
                val b = _bodies[j]
                val d = (a.position - b.position).length()
                if (d < (a.radius + b.radius) * 0.85) {
                    when {
                        a.kind == BodyKind.BEACON || b.kind == BodyKind.BEACON -> {
                            val beacon = if (a.kind == BodyKind.BEACON) a else b
                            val other = if (beacon === a) b else a
                            if (other.kind != BodyKind.BEACON && !other.held) {
                                events += SimEvent.BeaconReached(time, other.id, beacon.id)
                            }
                            j++
                            continue
                        }
                        a.held || b.held -> {
                            j++
                            continue
                        }
                        else -> {
                            val survivor = pickSurvivor(a, b)
                            val absorbed = if (survivor === a) b else a
                            merge(survivor, absorbed)
                            _bodies.remove(absorbed)
                            if (absorbed === a) {
                                removedI = true
                                break
                            }
                            continue
                        }
                    }
                }
                j++
            }
            if (!removedI) i++
        }
    }

    private fun pickSurvivor(a: Body, b: Body): Body =
        when {
            a.kind == BodyKind.BLACK_HOLE && b.kind != BodyKind.BLACK_HOLE -> a
            b.kind == BodyKind.BLACK_HOLE && a.kind != BodyKind.BLACK_HOLE -> b
            a.fixed && !b.fixed -> a
            b.fixed && !a.fixed -> b
            a.mass >= b.mass -> a
            else -> b
        }

    private fun merge(survivor: Body, absorbed: Body) {
        val impact = (survivor.velocity - absorbed.velocity).length()
        val total = survivor.mass + absorbed.mass
        if (!survivor.fixed && total > 0.0) {
            // Perfectly inelastic: conserve linear momentum.
            survivor.velocity = (survivor.velocity * survivor.mass + absorbed.velocity * absorbed.mass) / total
            survivor.position = (survivor.position * survivor.mass + absorbed.position * absorbed.mass) / total
        }
        if (!absorbed.massless) {
            survivor.mass = total
            // Planets that grow enough become gas giants.
            if (survivor.kind == BodyKind.PLANET && survivor.mass >= BodyKind.GAS_GIANT.defaultMass * 0.6) {
                survivor.kind = BodyKind.GAS_GIANT
                survivor.color = BodyKind.GAS_GIANT.color
                survivor.name = "Gas Giant"
            }
            survivor.recomputeRadius()
        }
        events +=
            SimEvent.Merged(
                time,
                survivor.id,
                absorbed.id,
                absorbed.kind,
                survivor.kind,
                survivor.position,
                impact,
            )
    }

    private fun removeEscapees() {
        val r2 = boundsRadius * boundsRadius
        val it = _bodies.iterator()
        while (it.hasNext()) {
            val b = it.next()
            if (b.held) continue
            if (b.position.lengthSquared() > r2 || !b.position.isFinite()) {
                it.remove()
                events += SimEvent.Escaped(time, b.id, b.kind)
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Analysis helpers used by the UI, missions and the aiming preview.
    // ---------------------------------------------------------------------------------------------

    /** The body exerting the strongest pull on [subject] (its "parent" for orbital elements). */
    fun dominantAttractor(subject: Body): Body? {
        var best: Body? = null
        var bestPull = 0.0
        for (b in _bodies) {
            if (b === subject || b.massless || b.mass <= 0.0) continue
            val r2 = (b.position - subject.position).lengthSquared() + softening * softening
            val pull = b.mass / r2
            if (pull > bestPull) {
                bestPull = pull
                best = b
            }
        }
        return best
    }

    /** Keplerian elements of [subject] relative to its dominant attractor. */
    fun orbitOf(subject: Body): OrbitalElements? {
        val parent = dominantAttractor(subject) ?: return null
        return OrbitMath.elements(
            mu = g * (parent.mass + if (subject.massless) 0.0 else subject.mass),
            relPos = subject.position - parent.position,
            relVel = subject.velocity - parent.velocity,
            parentId = parent.id,
        )
    }

    /**
     * Velocity that would put a body at [position] on a circular orbit around [around]
     * (counter-clockwise when viewed from above, in the plane perpendicular to [normal]).
     */
    fun circularVelocity(position: Vec3, around: Body, normal: Vec3 = Vec3.UP): Vec3 {
        val rel = position - around.position
        val r = rel.length()
        if (r < 1e-6) return around.velocity
        val speed = sqrt(g * around.mass / r)
        var tangent = (normal cross rel).normalized()
        if (tangent.lengthSquared() < 1e-9) tangent = Vec3(1.0, 0.0, 0.0)
        return around.velocity + tangent * speed
    }

    /**
     * Predicts the path of a hypothetical body launched from [start] with [velocity], integrating
     * the whole current system forward so moving moons/binaries are accounted for.
     *
     * @param ignoreId body excluded from the prediction (the one being aimed).
     */
    fun predictPath(
        start: Vec3,
        velocity: Vec3,
        ignoreId: Int,
        steps: Int = 240,
        stepTime: Double = 1.0 / 60.0,
        probeRadius: Double = 0.02,
    ): PredictedPath {
        val ghosts =
            _bodies
                .filter { it.id != ignoreId && !it.massless && !it.inert && it.mass > 0.0 }
                .map { GhostBody(it.position, it.velocity, it.mass, it.radius, it.fixed) }
        val points = ArrayList<Vec3>(steps + 1)
        var p = start
        var v = velocity
        points += p
        val eps2 = softening * softening
        val sub = 4
        val h = stepTime / sub
        var hit = false
        loop@ for (s in 0 until steps) {
            repeat(sub) {
                // Massive ghosts move under each other's gravity (simple semi-implicit Euler is
                // enough for a short preview horizon).
                for (gi in ghosts.indices) {
                    val gb = ghosts[gi]
                    if (gb.fixed) continue
                    var acc = Vec3.ZERO
                    for (gj in ghosts.indices) {
                        if (gi == gj) continue
                        acc += accel(ghosts[gj].pos, gb.pos, ghosts[gj].mass, eps2)
                    }
                    gb.vel = gb.vel + acc * h
                }
                for (gb in ghosts) if (!gb.fixed) gb.pos = gb.pos + gb.vel * h
                var acc = Vec3.ZERO
                for (gb in ghosts) acc += accel(gb.pos, p, gb.mass, eps2)
                v = v + acc * h
                p = p + v * h
            }
            points += p
            for (gb in ghosts) {
                if ((gb.pos - p).length() < gb.radius + probeRadius) {
                    hit = true
                    break@loop
                }
            }
            if (p.lengthSquared() > boundsRadius * boundsRadius) break
        }
        return PredictedPath(points, hit)
    }

    private fun accel(src: Vec3, at: Vec3, mass: Double, eps2: Double): Vec3 {
        val d = src - at
        val r2 = d.lengthSquared() + eps2
        return d * (g * mass / (r2 * sqrt(r2)))
    }

    /** Total mechanical energy (kinetic + softened potential); used by tests and debug HUD. */
    fun totalEnergy(): Double {
        var ke = 0.0
        var pe = 0.0
        val eps2 = softening * softening
        for (i in _bodies.indices) {
            val a = _bodies[i]
            if (a.massless) continue
            ke += 0.5 * a.mass * a.velocity.lengthSquared()
            for (j in i + 1 until _bodies.size) {
                val b = _bodies[j]
                if (b.massless) continue
                val r = sqrt((a.position - b.position).lengthSquared() + eps2)
                pe -= g * a.mass * b.mass / r
            }
        }
        return ke + pe
    }

    private class GhostBody(
        var pos: Vec3,
        var vel: Vec3,
        val mass: Double,
        val radius: Double,
        val fixed: Boolean,
    )

    companion object {
        fun clampSpeed(v: Vec3, maxSpeed: Double): Vec3 {
            val l = v.length()
            return if (l <= maxSpeed) v else v * (maxSpeed / l)
        }

        fun lerp(a: Double, b: Double, t: Double) = a + (b - a) * min(1.0, max(0.0, t))
    }
}

data class PredictedPath(val points: List<Vec3>, val collides: Boolean)
