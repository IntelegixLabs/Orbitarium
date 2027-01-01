package com.orbitarium.domain.mission

import com.orbitarium.domain.model.BodyKind
import com.orbitarium.domain.model.Vec3
import com.orbitarium.domain.physics.NBodySimulator

/** A playable scenario: an initial system, a launch pad and an objective. */
data class Mission(
    val id: String,
    val number: Int,
    val title: String,
    val tagline: String,
    val briefing: String,
    val hint: String,
    val objective: Objective,
    /** Kinds the player may spawn on the launch pad. */
    val palette: List<BodyKind>,
    /** Where new player bodies appear (simulation units, +Z toward the user). */
    val launchPad: Vec3 = DEFAULT_PAD,
    /** Kind placed on the pad when the mission starts (null = none). */
    val starterKind: BodyKind? = palette.firstOrNull(),
    /** Optional ring visualised in the scene, e.g. the habitable zone. */
    val zone: Zone? = null,
    val setup: (NBodySimulator) -> Unit,
) {
    val isSandbox: Boolean
        get() = objective is Objective.FreePlay

    companion object {
        val DEFAULT_PAD = Vec3(0.0, 0.0, 0.85)
    }
}

/** Torus-shaped region in the orbital plane, centred on the origin. */
data class Zone(val innerRadius: Double, val outerRadius: Double, val color: Int, val label: String)

/** What the player must achieve. Evaluated every frame by [MissionEvaluator]. */
sealed interface Objective {
    val summary: String

    /** Any body of [kind] stays on a bound orbit within [minPeri]..[maxApo] for [holdSeconds]. */
    data class StableOrbit(
        val kind: Set<BodyKind>,
        val minPeri: Double,
        val maxApo: Double,
        val holdSeconds: Double,
        override val summary: String,
    ) : Objective

    /** A body of [kind] orbits a parent of [parentKind] (moon around planet) for [holdSeconds]. */
    data class OrbitAround(
        val kind: Set<BodyKind>,
        val parentKind: Set<BodyKind>,
        val maxApo: Double,
        val holdSeconds: Double,
        override val summary: String,
    ) : Objective

    /** A player-launched body touches a beacon. */
    data class ReachBeacon(val kind: Set<BodyKind>, override val summary: String) : Objective

    /** A body stays between [minRadius] and [maxRadius] of the origin for [holdSeconds]. */
    data class Circumbinary(
        val kind: Set<BodyKind>,
        val minRadius: Double,
        val maxRadius: Double,
        val holdSeconds: Double,
        override val summary: String,
    ) : Objective

    /** [count] bodies must fall into a black hole. */
    data class Feed(val count: Int, override val summary: String) : Objective

    data object FreePlay : Objective {
        override val summary = "No objective. Build any system you like."
    }
}

enum class MissionStatus {
    BRIEFING,
    ACTIVE,
    COMPLETE,
}

/** Live mission progress, published to the UI. */
data class MissionProgress(
    val status: MissionStatus = MissionStatus.BRIEFING,
    /** 0..1 */
    val progress: Float = 0f,
    val detail: String = "",
    val launches: Int = 0,
    val elapsed: Double = 0.0,
    /** Stars earned on completion: 3 for few launches, fewer for many. */
    val stars: Int = 0,
)
