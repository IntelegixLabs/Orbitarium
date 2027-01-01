package com.orbitarium.domain.model

/** Discrete things that happen inside the simulation; consumed by audio, VFX and missions. */
sealed interface SimEvent {
    val time: Double

    data class Spawned(override val time: Double, val bodyId: Int, val kind: BodyKind) : SimEvent

    data class Launched(override val time: Double, val bodyId: Int, val speed: Double) : SimEvent

    /** [survivorId] absorbed [absorbedId]. */
    data class Merged(
        override val time: Double,
        val survivorId: Int,
        val absorbedId: Int,
        val absorbedKind: BodyKind,
        val survivorKind: BodyKind,
        val position: Vec3,
        val impactSpeed: Double,
    ) : SimEvent

    data class Escaped(override val time: Double, val bodyId: Int, val kind: BodyKind) : SimEvent

    data class BeaconReached(override val time: Double, val bodyId: Int, val beaconId: Int) :
        SimEvent
}
