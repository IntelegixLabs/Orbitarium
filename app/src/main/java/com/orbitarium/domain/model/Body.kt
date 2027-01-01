package com.orbitarium.domain.model

import kotlin.math.cbrt

/** Kinds of celestial bodies. Each kind has a default mass, visual radius and palette. */
enum class BodyKind(
    val displayName: String,
    val defaultMass: Double,
    /** Visual/collision radius in simulation units at [defaultMass]. */
    val baseRadius: Double,
    /** sRGB colour as 0xRRGGBB. */
    val color: Int,
    /** Whether the body emits light (rendered unlit + glow). */
    val emissive: Boolean,
) {
    STAR("Star", 1.0, 0.085, 0xFFC94D, true),
    PLANET("Planet", 0.003, 0.034, 0x4D9BFF, false),
    GAS_GIANT("Gas Giant", 0.02, 0.055, 0xE0A46B, false),
    MOON("Moon", 0.0004, 0.017, 0xC9CED6, false),
    ASTEROID("Asteroid", 0.00005, 0.011, 0x9C8A78, false),
    PROBE("Probe", 0.000001, 0.012, 0x5CFFB0, true),
    BLACK_HOLE("Black Hole", 2.0, 0.05, 0x0B0B12, false),
    BEACON("Beacon", 0.0, 0.03, 0xFF4DD2, true);

    /** Radius scales with the cube root of mass, like a body of constant density. */
    fun radiusFor(mass: Double): Double =
        if (defaultMass <= 0.0 || mass <= 0.0) baseRadius
        else baseRadius * cbrt(mass / defaultMass).coerceIn(0.5, 3.0)
}

/**
 * Mutable simulation state of one body. Owned and mutated only by [NBodySimulator] on the main
 * (render) thread.
 */
class Body(
    val id: Int,
    var kind: BodyKind,
    var mass: Double,
    var position: Vec3,
    var velocity: Vec3,
    var name: String = kind.displayName,
    var color: Int = kind.color,
    /** Fixed bodies (beacons, pinned stars) are not moved by gravity. */
    var fixed: Boolean = kind == BodyKind.BEACON,
    /** Massless bodies are moved by gravity but do not attract others. */
    var massless: Boolean = kind == BodyKind.PROBE || kind == BodyKind.BEACON,
) {
    var radius: Double = kind.radiusFor(mass)
        private set

    /** True while the user is holding/aiming this body: excluded from integration. */
    var held: Boolean = false

    /** Waiting on the launch pad (in the player's hand): exerts no gravity until launched. */
    var inert: Boolean = false

    /** Simulation time at which the body was created. */
    var bornAt: Double = 0.0

    fun recomputeRadius() {
        radius = kind.radiusFor(mass)
    }

    fun snapshot() =
        BodySnapshot(id, kind, name, mass, radius, position, velocity, color, fixed, held)
}

/** Immutable copy of a body for UI consumption. */
data class BodySnapshot(
    val id: Int,
    val kind: BodyKind,
    val name: String,
    val mass: Double,
    val radius: Double,
    val position: Vec3,
    val velocity: Vec3,
    val color: Int,
    val fixed: Boolean,
    val held: Boolean,
)
