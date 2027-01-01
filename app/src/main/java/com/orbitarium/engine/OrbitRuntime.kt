package com.orbitarium.engine

import android.os.SystemClock
import com.orbitarium.BuildConfig
import com.orbitarium.copilot.ClaudeBrain
import com.orbitarium.copilot.CopilotSession
import com.orbitarium.copilot.CopilotToolbox
import com.orbitarium.copilot.OnDeviceBrain
import com.orbitarium.domain.mission.MissionStatus
import com.orbitarium.scene.OrbitSceneRenderer
import com.orbitarium.scene.Sfx
import com.orbitarium.scene.SoundBoard
import com.pico.spatial.core.ecs.SceneUpdateContext
import com.pico.spatial.core.ecs.System
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Process-wide owner of the shared [OrbitEngine] and the renderers currently showing it.
 *
 * The Spatial SDK drives every registered [System] once per scene per frame. Because the volume
 * and the Stage may both be open, [onFrame] de-duplicates by wall-clock time so the universe is
 * advanced exactly once per frame no matter how many containers render it.
 */
object OrbitRuntime {
    val engine = OrbitEngine()
    val sound = SoundBoard()

    /**
     * Mission Copilot shared by every window. Uses Claude when a key was configured at build time,
     * otherwise the offline on-device planner (same tools, same proposals).
     */
    val copilot: CopilotSession by lazy {
        val key = BuildConfig.ANTHROPIC_API_KEY
        val brain = if (key.isNotBlank()) ClaudeBrain(key) else OnDeviceBrain()
        CopilotSession(
            toolbox = CopilotToolbox(engine),
            brain = brain,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
            hold = engine::setCopilotHold,
            proposalPending = { engine.proposal != null },
        )
    }

    private val renderers = LinkedHashSet<OrbitSceneRenderer>()
    private var lastTickNanos = 0L
    private var lastStatus: MissionStatus? = null
    private var initialized = false

    /** Loads the first mission once per process. */
    fun ensureStarted() {
        if (initialized) return
        initialized = true
        engine.loadMission(engine.mission.id)
    }

    /** Registers a renderer; the newest one (e.g. the Stage) hosts spatial audio. */
    fun register(renderer: OrbitSceneRenderer) {
        renderers += renderer
        sound.attach(renderer.root, playAmbient = engine.state.value.settings.soundOn)
    }

    fun unregister(renderer: OrbitSceneRenderer) {
        renderers -= renderer
        if (sound.isAttachedTo(renderer.root)) {
            sound.detach()
            renderers.lastOrNull()?.let { sound.attach(it.root, engine.state.value.settings.soundOn) }
        }
    }

    fun setSound(on: Boolean) {
        engine.updateSettings { it.copy(soundOn = on) }
        sound.setAmbient(on)
    }

    /** Renderer used for primary (sound-owning) presentation: the Stage when immersive. */
    val activeRenderers: Collection<OrbitSceneRenderer>
        get() = renderers

    fun onFrame() {
        if (renderers.isEmpty()) {
            lastTickNanos = 0L
            return
        }
        val now = SystemClock.elapsedRealtimeNanos()
        if (lastTickNanos != 0L && now - lastTickNanos < MIN_FRAME_NANOS) return
        val dt = if (lastTickNanos == 0L) 0.0 else (now - lastTickNanos) / 1e9
        lastTickNanos = now

        engine.tick(dt)
        val status = engine.state.value.progress.status
        if (status == MissionStatus.COMPLETE && lastStatus != MissionStatus.COMPLETE && engine.state.value.settings.soundOn) {
            renderers.forEach { sound.play(Sfx.SUCCESS, it.root, null) }
        }
        lastStatus = status
        for (r in renderers) r.sync(engine, dt.toFloat())
    }

    private const val MIN_FRAME_NANOS = 3_000_000L
}

/** ECS system that drives [OrbitRuntime] from the Spatial SDK frame loop. */
class OrbitTickSystem : System() {
    override fun update(context: SceneUpdateContext) {
        OrbitRuntime.onFrame()
    }
}
