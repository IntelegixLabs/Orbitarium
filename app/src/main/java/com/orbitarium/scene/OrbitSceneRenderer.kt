package com.orbitarium.scene

import com.orbitarium.domain.mission.Mission
import com.orbitarium.domain.model.BodyKind
import com.orbitarium.domain.model.SimEvent
import com.orbitarium.domain.model.Vec3
import com.orbitarium.engine.OrbitEngine
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Vector3
import kotlin.math.sin

/**
 * Mirrors the [OrbitEngine] universe into a Spatial SDK entity tree.
 *
 * One renderer exists per container that shows the universe (tabletop volume, immersive Stage).
 * Each renderer has its own [metersPerUnit], so the very same simulation appears as a 70 cm
 * orrery on the table or as a room-sized solar system around the user.
 *
 * All methods run on the main thread, driven by [OrbitTickSystem].
 */
class OrbitSceneRenderer(
    val root: Entity,
    val metersPerUnit: Float,
    /** Scales star light output for the container size. */
    private val lightScale: Float = 1f,
    /** Receives positional events (merge flashes, launches) for spatial audio. */
    private val sound: SoundBoard? = null,
) {
    private val res = SceneResources()
    private val views = HashMap<Int, BodyView>()
    private val trails = HashMap<Int, PolyLine>()
    private val entityToBody = HashMap<Long, Int>()
    private val flashes = ArrayList<Flash>()
    private var time = 0f

    private val previewMaterial: UnlitMaterial = res.uniqueUnlit(0x7CF5FF, BlendingMode.ADD, 0.9f)
    private val preview = PolyLine("preview", PREVIEW_POINTS, previewMaterial, 3f * metersPerUnit)
    private val band = PolyLine("band", 2, res.uniqueUnlit(0xFFFFFF, BlendingMode.ADD, 0.7f), 3f * metersPerUnit)
    private val ghost = Entity()
    private val padMarker = Entity()
    private val selectionRing = Entity()
    private var zoneEntity: Entity? = null
    private var zoneMissionId: String? = null
    private var lastPreviewTint = -1

    /** Copilot proposal: a dotted ghost trajectory of beads marching toward the future. */
    private val proposalBeads = ArrayList<Entity>()
    private val proposalMaterial = res.uniqueUnlit(PROPOSAL_COLOR, BlendingMode.ADD, 0.9f)

    var showTrails = true

    /** Invoked at the end of every [sync], e.g. to move pinned UI attachments. */
    var afterSync: (() -> Unit)? = null

    init {
        root.addChild(preview.entity)
        root.addChild(band.entity)
        preview.hide()
        band.hide()

        ghost.setName("aim_ghost")
        ghost.components.set(ModelComponent(res.sphere, res.unlitShared(0xFFFFFF, BlendingMode.ADD, 0.35f)))
        ghost.enabled = false
        root.addChild(ghost)

        padMarker.setName("launch_pad")
        padMarker.components.set(ModelComponent(res.ring, res.unlitShared(0x5CE1FF, BlendingMode.ADD, 0.55f)))
        root.addChild(padMarker)

        selectionRing.setName("selection_ring")
        selectionRing.components.set(ModelComponent(res.ring, res.unlitShared(0xFFFFFF, BlendingMode.ADD, 0.8f)))
        selectionRing.enabled = false
        root.addChild(selectionRing)

        repeat(MAX_FLASHES) { flashes += Flash(res, root) }

        repeat(PROPOSAL_BEADS) { i ->
            proposalBeads +=
                Entity().also { e ->
                    e.setName("proposal_bead_$i")
                    e.components.set(ModelComponent(res.sphere, proposalMaterial))
                    e.enabled = false
                    root.addChild(e)
                }
        }
    }

    /** Maps a hit entity (or any of its ancestors) back to a simulated body id. */
    fun bodyIdFor(entity: Entity?): Int? {
        var e = entity
        while (e != null) {
            entityToBody[e.id]?.let { return it }
            e = e.getParent()
        }
        return null
    }

    fun isBodyEntity(entity: Entity): Boolean = bodyIdFor(entity) != null

    /** Converts simulation units to this container's local meters (relative to [root]). */
    fun toMeters(v: Vec3) =
        Vector3((v.x * metersPerUnit).toFloat(), (v.y * metersPerUnit).toFloat(), (v.z * metersPerUnit).toFloat())

    fun sync(engine: OrbitEngine, dt: Float) {
        time += dt
        val sim = engine.simulator
        val settings = engine.state.value.settings
        showTrails = settings.showTrails

        // 1) Create views for new bodies, remove views for vanished ones.
        val alive = HashSet<Int>(sim.bodies.size * 2)
        for (b in sim.bodies) {
            alive += b.id
            val view =
                views.getOrPut(b.id) {
                    BodyView(b.id, b.kind, res, metersPerUnit, lightScale).also { v ->
                        root.addChild(v.pivot)
                        entityToBody[v.core.id] = b.id
                        entityToBody[v.pivot.id] = b.id
                    }
                }
            view.applyLook(b)
            val pos = toMeters(b.position)
            view.animate(dt, pos)

            // Trails: sample when the body moved far enough, render oldest → newest + live head.
            if (showTrails && b.kind != BodyKind.BEACON && !b.fixed) {
                val tr = view.trail
                if (tr.lastDistanceSq(b.position.x, b.position.y, b.position.z) > TRAIL_SPACING_SQ && !b.held) {
                    tr.push(b.position.x, b.position.y, b.position.z)
                }
                val line =
                    trails.getOrPut(b.id) {
                        PolyLine(
                            "trail_${b.id}",
                            BodyView.TRAIL_POINTS + 1,
                            res.unlitShared(b.color, BlendingMode.ADD, 0.55f),
                            3f * metersPerUnit,
                        ).also { root.addChild(it.entity) }
                    }
                line.begin()
                tr.forEach { x, y, z -> line.add((x * metersPerUnit).toFloat(), (y * metersPerUnit).toFloat(), (z * metersPerUnit).toFloat()) }
                line.add(pos.x, pos.y, pos.z)
                line.commit()
            } else {
                trails[b.id]?.hide()
            }
        }
        val gone = views.keys.filter { it !in alive }
        for (id in gone) {
            views.remove(id)?.let { v ->
                entityToBody.remove(v.core.id)
                entityToBody.remove(v.pivot.id)
                v.destroy()
            }
            trails.remove(id)?.entity?.destroy()
        }

        // 2) Events → flashes and spatial audio.
        for (e in engine.frameEvents) handleEvent(e, settings.soundOn)
        for (f in flashes) f.update(dt)

        // 3) Mission furniture: launch pad, zone ring, selection ring.
        updateMissionFurniture(engine.mission)
        updateSelection(engine)

        // 4) Slingshot aim visuals and the copilot's proposed trajectory.
        updateAim(engine, settings.showPrediction)
        updateProposal(engine)

        afterSync?.invoke()
    }

    private fun handleEvent(e: SimEvent, soundOn: Boolean) {
        when (e) {
            is SimEvent.Merged -> {
                val rgb =
                    when (e.survivorKind) {
                        BodyKind.BLACK_HOLE -> 0xB57BFF
                        BodyKind.STAR -> 0xFFD27A
                        else -> 0xFFB36B
                    }
                val p = toMeters(e.position)
                flashes.maxByOrNull { it.age }?.fire(p, 0.05f * metersPerUnit, 0.32f * metersPerUnit, rgb)
                if (soundOn) sound?.play(if (e.survivorKind == BodyKind.BLACK_HOLE) Sfx.ABSORB else Sfx.IMPACT, root, p)
                views[e.survivorId]?.trail?.clear()
            }
            is SimEvent.Launched -> if (soundOn) sound?.play(Sfx.LAUNCH, root, null)
            is SimEvent.Spawned -> if (soundOn && e.kind != BodyKind.BEACON) sound?.play(Sfx.SPAWN, root, null)
            is SimEvent.Escaped -> if (soundOn) sound?.play(Sfx.ESCAPE, root, null)
            is SimEvent.BeaconReached -> Unit
        }
    }

    private fun updateMissionFurniture(mission: Mission) {
        val pad = toMeters(mission.launchPad)
        val padR = 0.07f * metersPerUnit * (1f + 0.06f * sin(time * 3f))
        padMarker.components[TransformComponent::class.java]?.apply {
            setPosition(Vector3(pad.x, pad.y - 0.035f * metersPerUnit, pad.z))
            setScaleVector(Vector3(padR, padR * 0.3f, padR))
        }
        padMarker.enabled = !mission.isSandbox

        if (zoneMissionId != mission.id) {
            zoneMissionId = mission.id
            zoneEntity?.destroy()
            zoneEntity = null
            mission.zone?.let { z ->
                // A dedicated torus whose tube spans the zone, flattened into a translucent band.
                val outer = (z.outerRadius * metersPerUnit).toFloat()
                val inner = (z.innerRadius * metersPerUnit).toFloat()
                val mesh = com.pico.spatial.core.ecs.resource.MeshResource.createTorus(outer, inner)
                val e = Entity()
                e.setName("zone")
                e.components.set(ModelComponent(mesh, res.unlitShared(z.color, BlendingMode.ADD, 0.22f)))
                val flat = 0.04f * metersPerUnit / ((outer - inner) / 2f).coerceAtLeast(1e-4f)
                e.components[TransformComponent::class.java]?.setScaleVector(Vector3(1f, flat.coerceAtMost(1f), 1f))
                root.addChild(e)
                zoneEntity = e
            }
        }
    }

    private fun updateSelection(engine: OrbitEngine) {
        val id = engine.selectedId
        val b = id?.let { engine.simulator.find(it) }
        if (b == null) {
            selectionRing.enabled = false
            return
        }
        selectionRing.enabled = true
        val p = toMeters(b.position)
        val r = (b.radius * metersPerUnit).toFloat() * 2.1f * (1f + 0.05f * sin(time * 5f))
        selectionRing.components[TransformComponent::class.java]?.apply {
            setPosition(p)
            setScaleVector(Vector3(r, r * 0.4f, r))
        }
    }

    private fun updateAim(engine: OrbitEngine, showPrediction: Boolean) {
        val aim = engine.aim
        if (aim == null) {
            preview.hide()
            band.hide()
            ghost.enabled = false
            return
        }
        val origin = toMeters(aim.origin)
        val hand = toMeters(aim.origin + aim.pull)
        band.begin()
        band.add(origin.x, origin.y, origin.z)
        band.add(hand.x, hand.y, hand.z)
        band.commit()
        ghost.enabled = true
        val gr = 0.018f * metersPerUnit
        ghost.components[TransformComponent::class.java]?.apply {
            setPosition(hand)
            setScaleVector(Vector3(gr))
        }

        val path = aim.path
        if (!showPrediction || path == null) {
            preview.hide()
            return
        }
        val tint = if (path.collides) 0xFF5A5A else 0x7CF5FF
        if (tint != lastPreviewTint) {
            lastPreviewTint = tint
            previewMaterial.setBaseColor(SceneResources.color(tint))
        }
        preview.begin()
        for (p in path.points) {
            preview.add((p.x * metersPerUnit).toFloat(), (p.y * metersPerUnit).toFloat(), (p.z * metersPerUnit).toFloat())
        }
        preview.commit()
    }

    private fun updateProposal(engine: OrbitEngine) {
        val pts = engine.proposal?.path?.points
        if (pts == null || pts.size < 2) {
            for (b in proposalBeads) b.enabled = false
            return
        }
        // Evenly spaced beads by arc length, drifting forward so the plan reads as motion.
        val cum = DoubleArray(pts.size)
        for (i in 1 until pts.size) cum[i] = cum[i - 1] + (pts[i] - pts[i - 1]).length()
        val total = cum.last().coerceAtLeast(1e-6)
        val spacing = total / PROPOSAL_BEADS
        val phase = (time * 0.12 % spacing)
        var seg = 1
        val r = 0.006f * metersPerUnit
        for ((k, bead) in proposalBeads.withIndex()) {
            val d = k * spacing + phase
            while (seg < pts.size - 1 && cum[seg] < d) seg++
            val a = pts[seg - 1]
            val b = pts[seg]
            val t = ((d - cum[seg - 1]) / (cum[seg] - cum[seg - 1]).coerceAtLeast(1e-9)).coerceIn(0.0, 1.0)
            val p = a + (b - a) * t
            bead.enabled = true
            // Beads shrink toward the end of the prediction, which is less certain.
            val s = r * (1.2f - 0.6f * (k.toFloat() / PROPOSAL_BEADS))
            bead.components[TransformComponent::class.java]?.apply {
                setPosition(toMeters(p))
                setScaleVector(Vector3(s))
            }
        }
        val pulse = 0.65f + 0.35f * kotlin.math.sin(time * 3f)
        proposalMaterial.setBaseColor(SceneResources.color(PROPOSAL_COLOR, pulse))
    }

    fun destroy() {
        views.values.forEach { it.destroy() }
        views.clear()
        trails.values.forEach { it.entity.destroy() }
        trails.clear()
        entityToBody.clear()
        flashes.forEach { it.destroy() }
        flashes.clear()
        preview.entity.destroy()
        band.entity.destroy()
        ghost.destroy()
        padMarker.destroy()
        selectionRing.destroy()
        proposalBeads.forEach { it.destroy() }
        proposalBeads.clear()
        zoneEntity?.destroy()
        res.close()
        afterSync = null
    }

    /** Expanding, fading additive sphere used for impacts. Each flash owns its material. */
    private class Flash(res: SceneResources, parent: Entity) {
        private val material = res.uniqueUnlit(0xFFFFFF, BlendingMode.ADD, 0f)
        private val entity = Entity()
        var age = Float.MAX_VALUE
            private set
        private var from = 0f
        private var to = 0f

        init {
            entity.setName("flash")
            entity.components.set(ModelComponent(res.sphere, material))
            entity.enabled = false
            parent.addChild(entity)
        }

        fun fire(at: Vector3, startRadius: Float, endRadius: Float, rgb: Int) {
            age = 0f
            from = startRadius
            to = endRadius
            material.setBaseColor(SceneResources.color(rgb))
            entity.components[TransformComponent::class.java]?.setPosition(at)
            entity.enabled = true
        }

        fun update(dt: Float) {
            if (age >= LIFETIME) {
                if (entity.selfEnabled) entity.enabled = false
                return
            }
            age += dt
            val t = (age / LIFETIME).coerceIn(0f, 1f)
            val ease = 1f - (1f - t) * (1f - t)
            val r = from + (to - from) * ease
            entity.components[TransformComponent::class.java]?.setScaleVector(Vector3(r))
            material.setOpacity((1f - t) * 0.9f)
        }

        fun destroy() = entity.destroy()

        companion object {
            const val LIFETIME = 0.8f
        }
    }

    companion object {
        const val PREVIEW_POINTS = 241
        const val MAX_FLASHES = 6
        const val PROPOSAL_BEADS = 48
        const val PROPOSAL_COLOR = 0xFFD45A
        private const val TRAIL_SPACING_SQ = 0.012 * 0.012
    }
}
