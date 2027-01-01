package com.orbitarium.ui.orrery

import com.orbitarium.domain.mission.MissionStatus
import com.orbitarium.domain.model.BodyKind
import com.orbitarium.engine.AimInfo
import com.orbitarium.engine.EngineState
import com.orbitarium.engine.SelectedBody
import com.orbitarium.engine.Toast

/** Everything the in-scene HUD (volume and Stage) needs to draw. */
data class OrreryUiState(
    val missionNumber: Int = 1,
    val missionTitle: String = "",
    val tagline: String = "",
    val briefing: String = "",
    val hint: String = "",
    val objective: String = "",
    val isSandbox: Boolean = false,
    val status: MissionStatus = MissionStatus.BRIEFING,
    val progress: Float = 0f,
    val detail: String = "",
    val launches: Int = 0,
    val stars: Int = 0,
    val paused: Boolean = false,
    val timeScale: Float = 1f,
    val palette: List<BodyKind> = emptyList(),
    val selected: SelectedBody? = null,
    val aiming: AimInfo? = null,
    val toast: Toast? = null,
    val immersive: Boolean = false,
    val bodyCount: Int = 0,
) {
    companion object {
        fun from(s: EngineState) =
            OrreryUiState(
                missionNumber = s.mission.number,
                missionTitle = s.mission.title,
                tagline = s.mission.tagline,
                briefing = s.mission.briefing,
                hint = s.mission.hint,
                objective = s.mission.objective.summary,
                isSandbox = s.mission.isSandbox,
                status = s.progress.status,
                progress = s.progress.progress,
                detail = s.progress.detail,
                launches = s.progress.launches,
                stars = s.progress.stars,
                paused = s.settings.paused,
                timeScale = s.settings.timeScale,
                palette = s.mission.palette,
                selected = s.selected,
                aiming = s.aiming,
                toast = s.toast,
                immersive = s.immersive,
                bodyCount = s.bodyCount,
            )
    }
}

/** User intents raised by the in-scene HUD and the volume toolbar. */
sealed interface OrreryEvent {
    data object StartMission : OrreryEvent

    data object TogglePause : OrreryEvent

    data object CycleTimeScale : OrreryEvent

    data class Spawn(val kind: BodyKind) : OrreryEvent

    data object Restart : OrreryEvent

    data object NextMission : OrreryEvent

    data object ClearSelection : OrreryEvent

    data class DismissToast(val id: Long) : OrreryEvent
}
