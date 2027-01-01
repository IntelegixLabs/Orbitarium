package com.orbitarium.engine

import com.orbitarium.domain.copilot.LaunchSpec
import com.orbitarium.domain.mission.Mission
import com.orbitarium.domain.mission.MissionCatalog
import com.orbitarium.domain.mission.MissionProgress
import com.orbitarium.domain.model.BodyKind

/** Read-only engine snapshot shared by every window/stage. Published at most ~10 times per second. */
data class EngineState(
    val mission: Mission = MissionCatalog.firstOrbit,
    val progress: MissionProgress = MissionProgress(),
    val bestStars: Map<String, Int> = emptyMap(),
    val settings: SimSettings = SimSettings(),
    val bodyCount: Int = 0,
    val selected: SelectedBody? = null,
    val aiming: AimInfo? = null,
    val toast: Toast? = null,
    val immersive: Boolean = false,
    val simTime: Double = 0.0,
    val proposal: ProposalInfo? = null,
    /** Time is frozen while the copilot plans or waits for the player's decision. */
    val copilotHold: Boolean = false,
    /** Seconds until an accepted, timed plan fires; null when none is scheduled. */
    val pendingLaunchIn: Double? = null,
    val activity: List<Activity> = emptyList(),
)

/** Who performed an action. The player and the copilot operate the same universe. */
enum class Actor(val label: String) {
    HUMAN("You"),
    AGENT("Copilot"),
}

data class Activity(val id: Long, val actor: Actor, val text: String, val simTime: Double)

data class ProposalInfo(val id: Int, val spec: LaunchSpec, val rationale: String, val verdict: String)

data class SimSettings(
    val paused: Boolean = false,
    /** Multiplier on the base simulation rate. */
    val timeScale: Float = 1f,
    val showTrails: Boolean = true,
    val showPrediction: Boolean = true,
    val autoOrbit: Boolean = false,
    val soundOn: Boolean = true,
)

data class SelectedBody(
    val id: Int,
    val name: String,
    val kind: BodyKind,
    val mass: Double,
    val speed: Double,
    val distance: Double,
    val parentName: String?,
    val bound: Boolean,
    val eccentricity: Double,
    val period: Double,
)

data class AimInfo(val bodyId: Int, val launchSpeed: Double, val willCollide: Boolean, val bound: Boolean)

/** One-shot notification. [id] changes for every new toast so the UI can animate it. */
data class Toast(val id: Long, val message: String, val tone: Tone) {
    enum class Tone {
        INFO,
        SUCCESS,
        WARNING,
    }
}
