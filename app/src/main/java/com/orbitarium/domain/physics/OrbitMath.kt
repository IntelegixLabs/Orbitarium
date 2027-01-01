package com.orbitarium.domain.physics

import com.orbitarium.domain.model.Vec3
import kotlin.math.PI
import kotlin.math.sqrt

/** Two-body (Keplerian) orbital elements of a body relative to a parent. */
data class OrbitalElements(
    val parentId: Int,
    /** Distance to the parent. */
    val distance: Double,
    val speed: Double,
    /** Specific orbital energy; negative means gravitationally bound. */
    val specificEnergy: Double,
    val eccentricity: Double,
    /** Semi-major axis (negative/infinite for unbound trajectories). */
    val semiMajorAxis: Double,
    val periapsis: Double,
    val apoapsis: Double,
    /** Orbital period, or [Double.POSITIVE_INFINITY] if unbound. */
    val period: Double,
) {
    val bound: Boolean
        get() = specificEnergy < 0.0 && eccentricity < 1.0
}

object OrbitMath {
    fun elements(mu: Double, relPos: Vec3, relVel: Vec3, parentId: Int): OrbitalElements {
        val r = relPos.length()
        val v2 = relVel.lengthSquared()
        val energy = v2 / 2.0 - mu / r
        // Eccentricity vector: ((v² − μ/r)·r − (r·v)·v) / μ
        val eVec = (relPos * (v2 - mu / r) - relVel * (relPos dot relVel)) / mu
        val e = eVec.length()
        val bound = energy < 0.0 && e < 1.0
        val a = if (energy != 0.0) -mu / (2.0 * energy) else Double.POSITIVE_INFINITY
        val peri = if (bound) a * (1.0 - e) else run {
            // Periapsis for hyperbolic/parabolic: h² / (μ (1 + e))
            val h = (relPos cross relVel).length()
            h * h / (mu * (1.0 + e))
        }
        val apo = if (bound) a * (1.0 + e) else Double.POSITIVE_INFINITY
        val period = if (bound) 2.0 * PI * sqrt(a * a * a / mu) else Double.POSITIVE_INFINITY
        return OrbitalElements(parentId, r, sqrt(v2), energy, e, a, peri, apo, period)
    }

    /** Escape velocity at distance [r] from a body with gravitational parameter [mu]. */
    fun escapeSpeed(mu: Double, r: Double) = sqrt(2.0 * mu / r)

    /** Circular orbit speed at distance [r]. */
    fun circularSpeed(mu: Double, r: Double) = sqrt(mu / r)
}
