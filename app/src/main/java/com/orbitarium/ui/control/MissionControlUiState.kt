package com.orbitarium.ui.control

import com.orbitarium.domain.mission.MissionCatalog
import com.orbitarium.domain.mission.MissionStatus
import com.orbitarium.domain.model.BodyKind
import com.orbitarium.engine.EngineState
import com.orbitarium.engine.SelectedBody
import com.orbitarium.engine.SimSettings

data class MissionSummary(
    val id: String,
    val number: Int,
    val title: String,
    val tagline: String,
    val bestStars: Int,
    val isCurrent: Boolean,
    val isSandbox: Boolean,
)

data class MissionControlUiState(
    val missions: List<MissionSummary> = emptyList(),
    val currentTitle: String = "",
    val briefing: String = "",
    val hint: String = "",
    val objective: String = "",
    val status: MissionStatus = MissionStatus.BRIEFING,
    val progress: Float = 0f,
    val detail: String = "",
    val launches: Int = 0,
    val isSandbox: Boolean = false,
    val palette: List<BodyKind> = emptyList(),
    val settings: SimSettings = SimSettings(),
    val selected: SelectedBody? = null,
    val bodyCount: Int = 0,
    val immersive: Boolean = false,
    val totalStars: Int = 0,
) {
    val maxStars: Int
        get() = missions.count { !it.isSandbox } * 3

    companion object {
        fun from(s: EngineState) =
            MissionControlUiState(
                missions =
                    MissionCatalog.all.map { m ->
                        MissionSummary(m.id, m.number, m.title, m.tagline, s.bestStars[m.id] ?: 0, m.id == s.mission.id, m.isSandbox)
                    },
                currentTitle = s.mission.title,
                briefing = s.mission.briefing,
                hint = s.mission.hint,
                objective = s.mission.objective.summary,
                status = s.progress.status,
                progress = s.progress.progress,
                detail = s.progress.detail,
                launches = s.progress.launches,
                isSandbox = s.mission.isSandbox,
                palette = s.mission.palette,
                settings = s.settings,
                selected = s.selected,
                bodyCount = s.bodyCount,
                immersive = s.immersive,
                totalStars = s.bestStars.values.sum(),
            )
    }
}

sealed interface MissionControlEvent {
    data class SelectMission(val id: String) : MissionControlEvent

    data object Start : MissionControlEvent

    data object Restart : MissionControlEvent

    data object Next : MissionControlEvent

    data class SetTimeScale(val value: Float) : MissionControlEvent

    data class SetPaused(val paused: Boolean) : MissionControlEvent

    data class SetTrails(val on: Boolean) : MissionControlEvent

    data class SetPrediction(val on: Boolean) : MissionControlEvent

    data class SetAutoOrbit(val on: Boolean) : MissionControlEvent

    data class SetSound(val on: Boolean) : MissionControlEvent

    data class Spawn(val kind: BodyKind) : MissionControlEvent

    data object ClearBodies : MissionControlEvent
}
