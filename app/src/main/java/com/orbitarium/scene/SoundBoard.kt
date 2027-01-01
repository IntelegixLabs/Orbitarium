package com.orbitarium.scene

import android.util.Log
import com.pico.spatial.core.ecs.ChannelAudioComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.LoadType
import com.pico.spatial.core.ecs.ObjectAudioComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.audio.AudioPlayerController
import com.pico.spatial.core.ecs.audio.DistanceAttenuationMode
import com.pico.spatial.core.ecs.resource.AudioResource
import com.pico.spatial.core.math.Vector3
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Procedurally generated sound effects shipped in `assets/audio` (see tools/gen_audio.py). */
enum class Sfx(val file: String, val volume: Float) {
    SPAWN("spawn", 0.55f),
    LAUNCH("launch", 0.8f),
    IMPACT("impact", 1f),
    ABSORB("absorb", 1f),
    ESCAPE("escape", 0.6f),
    SUCCESS("success", 0.9f),
    SELECT("select", 0.4f),
}

/**
 * Spatial audio for the universe.
 *
 * Impacts are played from pooled emitter entities placed at the event position with an
 * [ObjectAudioComponent], so a collision on the far side of the room is heard from there. UI-ish
 * sounds and the ambient "space hum" use non-spatial [ChannelAudioComponent] playback.
 */
class SoundBoard {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val resources = HashMap<Sfx, AudioResource>()
    private var ambientRes: AudioResource? = null
    private val emitters = ArrayList<Entity>()
    private var nextEmitter = 0
    private var ui: Entity? = null
    private var ambientEntity: Entity? = null
    private var ambientController: AudioPlayerController? = null
    private var host: Entity? = null

    /**
     * Loads audio off the main thread (once) and binds emitters under [root]. Calling it again
     * with another root moves the emitters, e.g. from the tabletop volume into the Stage.
     */
    fun attach(root: Entity, playAmbient: Boolean) {
        if (host === root) return
        detach()
        host = root
        scope.launch {
            try {
                if (resources.size < Sfx.entries.size || ambientRes == null) {
                    val loaded =
                        withContext(Dispatchers.IO) {
                            val map = Sfx.entries.associateWith { s ->
                                AudioResource.load(s.file, "asset://audio/${s.file}.wav", LoadType.FROM_ASSETS)
                            }
                            map to AudioResource.load("ambient", "asset://audio/ambient.wav", LoadType.FROM_ASSETS)
                        }
                    resources.putAll(loaded.first)
                    ambientRes = loaded.second
                }
                if (host === root) {
                    buildEmitters(root)
                    if (playAmbient) setAmbient(true)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Audio unavailable: ${t.message}")
            }
        }
    }

    /** Stops playback and removes emitters from the current host (resources stay loaded). */
    fun detach() {
        try {
            ambientController?.stop()
            ambientController?.close()
        } catch (_: Throwable) {}
        ambientController = null
        (emitters + listOfNotNull(ui, ambientEntity)).forEach { e ->
            runCatching {
                if (e.valid) {
                    e.stopAllAudio()
                    e.destroy()
                }
            }
        }
        emitters.clear()
        ui = null
        ambientEntity = null
        host = null
    }

    fun isAttachedTo(root: Entity) = host === root

    private fun buildEmitters(root: Entity) {
        if (emitters.isNotEmpty()) return
        repeat(EMITTERS) { i ->
            val e = Entity()
            e.setName("sfx_emitter_$i")
            e.components.set(
                ObjectAudioComponent(
                    volume = 1f,
                    distanceAttenuationMode = DistanceAttenuationMode.INVERSE_SQUARED,
                    reverbVolume = 0.6f,
                )
            )
            root.addChild(e)
            emitters += e
        }
        ui = Entity().also {
            it.setName("sfx_ui")
            it.components.set(ChannelAudioComponent(0.8f))
            root.addChild(it)
        }
        ambientEntity = Entity().also {
            it.setName("sfx_ambient")
            it.components.set(ChannelAudioComponent(0.35f))
            root.addChild(it)
        }
    }

    /** Plays [sfx] positioned at [position] (root-local meters), or non-spatially when null. */
    fun play(sfx: Sfx, root: Entity, position: Vector3?) {
        // Only the hosting container plays, so the volume and the Stage never double up.
        if (host !== root) return
        val res = resources[sfx] ?: return
        try {
            val target =
                if (position == null || emitters.isEmpty()) {
                    ui ?: return
                } else {
                    val e = emitters[nextEmitter]
                    nextEmitter = (nextEmitter + 1) % emitters.size
                    e.components[TransformComponent::class.java]?.setPosition(position)
                    e
                }
            val c = target.playAudio(res)
            if (c.valid) c.setVolume(sfx.volume)
        } catch (t: Throwable) {
            Log.w(TAG, "play $sfx failed: ${t.message}")
        }
    }

    fun setAmbient(on: Boolean) {
        val e = ambientEntity ?: return
        val res = ambientRes ?: return
        try {
            if (on) {
                val c = ambientController ?: e.prepareAudio(res).also { ambientController = it }
                if (c.valid && !c.isPlaying()) {
                    c.setLoop(true)
                    c.setVolume(0.5f)
                    c.play()
                }
            } else {
                ambientController?.pause()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "ambient failed: ${t.message}")
        }
    }

    fun release() {
        detach()
        resources.values.forEach { runCatching { it.close() } }
        resources.clear()
        ambientRes?.let { runCatching { it.close() } }
        ambientRes = null
    }

    companion object {
        private const val TAG = "SoundBoard"
        private const val EMITTERS = 4
    }
}
