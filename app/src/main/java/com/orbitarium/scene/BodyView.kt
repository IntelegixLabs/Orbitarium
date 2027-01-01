package com.orbitarium.scene

import com.orbitarium.domain.model.Body
import com.orbitarium.domain.model.BodyKind
import com.pico.spatial.core.ecs.CollisionComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.HoverEffectComponent
import com.pico.spatial.core.ecs.InteractableComponent
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.PointLightComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.PhysicsMaterialResource
import com.pico.spatial.core.ecs.resource.ShapeResource
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Vector3
import kotlin.math.sin

/**
 * Entity hierarchy for one simulated body:
 * ```
 * pivot (position)            <- moved every frame
 *  ├─ core (sphere, collider)  <- scaled to the body radius, hit target for tap/drag
 *  ├─ halo (additive sphere)   <- stars, probes, beacons, atmospheres
 *  └─ disk (flattened torus)   <- black-hole accretion disk / gas-giant ring
 * ```
 */
class BodyView(
    val bodyId: Int,
    var kind: BodyKind,
    private val res: SceneResources,
    private val metersPerUnit: Float,
    lightScale: Float,
) {
    val pivot = Entity()
    val core = Entity()
    private var halo: Entity? = null
    private var disk: Entity? = null
    private var appliedRadius = -1f
    private var appliedColor = -1
    private var phase = (bodyId * 1.7f) % 6.28f
    val trail: TrailHistory = TrailHistory(TRAIL_POINTS)

    init {
        pivot.setName("body_$bodyId")
        core.setName("core_$bodyId")
        pivot.addChild(core)
        if (kind == BodyKind.STAR) {
            // Stars light the PBR planets around them.
            pivot.components.set(
                PointLightComponent(
                    color = SceneResources.color(kind.color),
                    intensity = STAR_LUMENS * lightScale,
                    attenuationRadius = 4f * metersPerUnit,
                )
            )
        }
    }

    /** Rebuilds visuals if kind/colour/radius changed (e.g. planet grew into a gas giant). */
    fun applyLook(body: Body) {
        val radiusM = (body.radius * metersPerUnit).toFloat()
        if (body.color != appliedColor || body.kind != kind || appliedColor == -1) {
            kind = body.kind
            appliedColor = body.color
            core.components.set(ModelComponent(res.sphere, coreMaterial(body)))
            rebuildHalo(body)
            rebuildDisk(body)
            appliedRadius = -1f
        }
        if (radiusM != appliedRadius) {
            appliedRadius = radiusM
            core.components[TransformComponent::class.java]?.setScaleVector(Vector3(radiusM))
            // Collider is generous (1.6x) so small bodies are easy to grab with hands or rays.
            val grabRadius = maxOf(radiusM * 1.6f, MIN_GRAB_RADIUS_M)
            core.components.set(
                CollisionComponent(
                    listOf(ShapeResource.createSphere(grabRadius / radiusM)),
                    PhysicsMaterialResource(),
                )
            )
            core.components.set(InteractableComponent())
            core.components.set(HoverEffectComponent())
            halo?.components?.get(TransformComponent::class.java)?.setScaleVector(Vector3(radiusM * haloScale()))
            disk?.components?.get(TransformComponent::class.java)?.setScaleVector(diskScale(radiusM))
        }
    }

    private fun coreMaterial(body: Body) =
        when {
            body.kind.emissive -> res.unlitShared(body.color)
            body.kind == BodyKind.BLACK_HOLE -> res.unlitShared(0x000000)
            body.kind == BodyKind.ASTEROID -> res.pbrShared(body.color, roughness = 0.95f)
            body.kind == BodyKind.MOON -> res.pbrShared(body.color, roughness = 0.85f)
            else -> res.pbrShared(body.color, roughness = 0.5f)
        }

    private fun haloScale() =
        when (kind) {
            BodyKind.STAR -> 1.9f
            BodyKind.BEACON -> 2.2f
            BodyKind.PROBE -> 2.4f
            BodyKind.BLACK_HOLE -> 1.35f
            else -> 1.18f
        }

    private fun rebuildHalo(body: Body) {
        halo?.destroy()
        halo = null
        val (rgb, opacity) =
            when (body.kind) {
                BodyKind.STAR -> body.color to 0.45f
                BodyKind.BEACON -> body.color to 0.4f
                BodyKind.PROBE -> body.color to 0.35f
                BodyKind.BLACK_HOLE -> 0x7A3DFF to 0.22f
                BodyKind.PLANET -> 0x8FD3FF to 0.16f
                BodyKind.GAS_GIANT -> 0xFFD7A8 to 0.12f
                else -> return
            }
        val e = Entity()
        e.setName("halo_$bodyId")
        e.components.set(ModelComponent(res.sphere, res.unlitShared(rgb, BlendingMode.ADD, opacity)))
        pivot.addChild(e)
        halo = e
    }

    private fun rebuildDisk(body: Body) {
        disk?.destroy()
        disk = null
        val (rgb, opacity, tilt) =
            when (body.kind) {
                BodyKind.BLACK_HOLE -> Triple(0xFF8A3D, 0.8f, 12f)
                BodyKind.GAS_GIANT -> Triple(0xE8D2B0, 0.45f, 22f)
                else -> return
            }
        val e = Entity()
        e.setName("disk_$bodyId")
        e.components.set(ModelComponent(res.band, res.unlitShared(rgb, BlendingMode.ADD, opacity)))
        e.components[TransformComponent::class.java]?.setEulerAngles(EulerAngles(tilt, 0f, 8f))
        pivot.addChild(e)
        disk = e
    }

    private fun diskScale(radiusM: Float): Vector3 {
        val s = if (kind == BodyKind.BLACK_HOLE) radiusM * 3.2f else radiusM * 2.3f
        return Vector3(s, s * 0.08f, s)
    }

    /** Per-frame animation: halo pulse and disk spin. */
    fun animate(dt: Float, positionM: Vector3) {
        pivot.components[TransformComponent::class.java]?.setPosition(positionM)
        phase += dt
        halo?.let { h ->
            val base = appliedRadius * haloScale()
            val pulse =
                when (kind) {
                    BodyKind.STAR -> 1f + 0.05f * sin(phase * 2.1f)
                    BodyKind.BEACON -> 1f + 0.18f * sin(phase * 4f)
                    BodyKind.PROBE -> 1f + 0.12f * sin(phase * 6f)
                    else -> 1f
                }
            h.components[TransformComponent::class.java]?.setScaleVector(Vector3(base * pulse))
        }
        disk?.components?.get(TransformComponent::class.java)?.let { t ->
            val spin = if (kind == BodyKind.BLACK_HOLE) 90f else 6f
            t.setEulerAngles(EulerAngles(if (kind == BodyKind.BLACK_HOLE) 12f else 22f, (phase * spin) % 360f, 8f))
        }
    }

    fun destroy() {
        pivot.destroy(true)
    }

    companion object {
        const val TRAIL_POINTS = 110
        const val STAR_LUMENS = 900f
        const val MIN_GRAB_RADIUS_M = 0.03f
    }
}

/** Fixed-size ring buffer of recent positions (simulation units) for a body's trail. */
class TrailHistory(val capacity: Int) {
    private val xs = DoubleArray(capacity)
    private val ys = DoubleArray(capacity)
    private val zs = DoubleArray(capacity)
    @PublishedApi internal var head = 0
    var size = 0
        private set

    fun push(x: Double, y: Double, z: Double) {
        xs[head] = x
        ys[head] = y
        zs[head] = z
        head = (head + 1) % capacity
        if (size < capacity) size++
    }

    fun clear() {
        size = 0
        head = 0
    }

    /** Visits points oldest → newest. */
    inline fun forEach(action: (Double, Double, Double) -> Unit) {
        val start = (head - size + capacity) % capacity
        for (i in 0 until size) {
            val idx = (start + i) % capacity
            action(x(idx), y(idx), z(idx))
        }
    }

    fun x(i: Int) = xs[i]

    fun y(i: Int) = ys[i]

    fun z(i: Int) = zs[i]

    fun lastDistanceSq(x: Double, y: Double, z: Double): Double {
        if (size == 0) return Double.MAX_VALUE
        val i = (head - 1 + capacity) % capacity
        val dx = xs[i] - x
        val dy = ys[i] - y
        val dz = zs[i] - z
        return dx * dx + dy * dy + dz * dz
    }
}
