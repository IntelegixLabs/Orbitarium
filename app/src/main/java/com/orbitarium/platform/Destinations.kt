package com.orbitarium.platform

/** Container identifiers shared by the manifest, the DSL registration and navigation calls. */
object Destinations {
    /** The launcher volume (declared in AndroidManifest.xml as the default WindowContainer). */
    const val ORRERY_WINDOW = "Orrery"

    /** Secondary planar window with the full mission/simulation controls. */
    const val MISSION_CONTROL_WINDOW = "MissionControl"

    /** Immersive room-scale universe. */
    const val COSMOS_STAGE = "Cosmos"
}
