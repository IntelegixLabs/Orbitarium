package com.orbitarium.ui.universe

import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import com.orbitarium.domain.model.Vec3
import com.orbitarium.engine.OrbitRuntime
import com.orbitarium.scene.OrbitSceneRenderer
import com.orbitarium.scene.Starfield
import com.pico.spatial.core.container.SpatialViewContent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.ViewCoordinateSpace
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.foundation.gesture.TargetEntity
import com.pico.spatial.ui.foundation.gesture.detectSpatialDragGesture
import com.pico.spatial.ui.foundation.gesture.detectSpatialTapGesture
import kotlin.math.abs
import kotlin.math.min

/** How the universe is framed inside its container. */
sealed interface UniverseLayout {
    /** Fit the system into the bounded SpatialView of a volumetric window. */
    data object Tabletop : UniverseLayout

    /** Room-scale presentation inside a Stage (origin at the user's feet, +Z toward the user). */
    data class Room(val center: Vector3, val metersPerUnit: Float, val starfield: Boolean) : UniverseLayout
}

/** A 2D panel pinned into the 3D scene. [place] returns its root-local position each frame. */
class UniverseAttachment(
    val id: String,
    val place: (UniverseFrame) -> Vector3?,
    val content: @Composable () -> Unit,
)

/** Geometry of the fitted universe, handed to attachment placement callbacks. */
data class UniverseFrame(
    val metersPerUnit: Float,
    /** Half extents of the usable region in root-local meters. */
    val halfExtent: Vector3,
    val selectedBodyMeters: Vector3?,
    val selectedRadiusMeters: Float,
)

/**
 * The interactive 3D universe. Used by both the tabletop volume and the immersive Stage.
 *
 * - Tap a body to select/inspect it.
 * - Grab a body (pinch or controller trigger) and pull: release to slingshot it. While aiming, the
 *   engine streams a predicted trajectory that the renderer draws as a glowing line.
 */
@Composable
fun UniverseView(
    layout: UniverseLayout,
    modifier: Modifier = Modifier,
    attachments: List<UniverseAttachment> = emptyList(),
) {
    val context = LocalContext.current
    val holder = remember { UniverseHolder(layout) }
    DisposableEffect(holder) { onDispose { holder.dispose() } }

    SpatialView(
        modifier =
            modifier
                .pointerInput(context, holder) {
                    detectSpatialTapGesture(context, targetedToEntity = TargetEntity.any { holder.isBody(it) }) { v ->
                        holder.bodyIdFor(v.targetEntity)?.let { OrbitRuntime.engine.select(it) }
                    }
                }
                .pointerInput(context, holder) {
                    detectSpatialDragGesture(
                        context,
                        targetedToEntity = TargetEntity.any { holder.isBody(it) },
                        onDragStart = { _, v -> holder.beginDrag(v.targetEntity) },
                        onDragEnd = { holder.endDrag(launch = true) },
                        onDragCancel = { holder.endDrag(launch = false) },
                    ) { v ->
                        holder.drag(v.dragAmount.x, v.dragAmount.y, v.dragAmount.z)
                    }
                },
        attachments = {
            for (a in attachments) AttachmentPanel(id = a.id) { a.content() }
        },
        initial = { content, spatialAttachments ->
            holder.build(content)
            for (a in attachments) {
                spatialAttachments.entity(a.id)?.let { holder.pin(it, a.place) }
            }
        },
    )
}

/** Owns the entity tree, renderer and gesture state for one [UniverseView]. Main thread only. */
internal class UniverseHolder(private val layout: UniverseLayout) {
    private val root = Entity().apply { setName("universe_root") }
    private var renderer: OrbitSceneRenderer? = null
    private var starfield: Starfield? = null
    private var content: SpatialViewContent? = null
    private var halfExtent = Vector3(0.35f, 0.25f, 0.35f)
    private var mpu = DEFAULT_MPU
    private var dragging = false
    private var accX = 0f
    private var accY = 0f
    private var accZ = 0f
    private val pins = ArrayList<Pair<Entity, (UniverseFrame) -> Vector3?>>()

    fun build(content: SpatialViewContent) {
        this.content = content
        when (layout) {
            UniverseLayout.Tabletop -> fitTabletop(content)
            is UniverseLayout.Room -> {
                mpu = layout.metersPerUnit
                halfExtent = Vector3(1.6f * mpu, 0.8f * mpu, 1.6f * mpu)
                root.components[TransformComponent::class.java]?.setPosition(layout.center)
                if (layout.starfield) starfield = Starfield(root, layout.center)
            }
        }
        content.addEntity(root)
        val r = OrbitSceneRenderer(root, mpu, lightScale = (mpu / DEFAULT_MPU).coerceIn(1f, 30f), sound = OrbitRuntime.sound)
        r.afterSync = { syncPins() }
        renderer = r
        OrbitRuntime.ensureStarted()
        OrbitRuntime.register(r)
    }

    /**
     * Measures the SpatialView in meters (its local spatial origin is its centre) and chooses a
     * scale so the playable system (radius ≈ [SYSTEM_RADIUS] units) fits with a margin.
     */
    private fun fitTabletop(content: SpatialViewContent) {
        try {
            val corner = content.convertPosition(Vector3.ZERO, ViewCoordinateSpace.Local, content.localSpatialCoordinateSpace)
            val hx = abs(corner.x)
            val hy = abs(corner.y)
            val hz = abs(corner.z)
            if (hx > 0.05f) {
                val horizontal = if (hz > 0.05f) min(hx, hz) else hx
                mpu = (horizontal * 0.92f / SYSTEM_RADIUS).coerceIn(0.08f, 2f)
                halfExtent = Vector3(hx, hy.coerceAtLeast(0.1f), if (hz > 0.05f) hz else hx)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "SpatialView measurement failed, using defaults: ${t.message}")
        }
        // Lower the orbital plane slightly so HUD panels have room above it.
        root.components[TransformComponent::class.java]?.setPosition(Vector3(0f, -halfExtent.y * 0.18f, 0f))
    }

    fun pin(entity: Entity, place: (UniverseFrame) -> Vector3?) {
        root.addChild(entity)
        pins += entity to place
        syncPins()
    }

    private fun syncPins() {
        if (pins.isEmpty()) return
        val engine = OrbitRuntime.engine
        val sel = engine.selectedId?.let { engine.simulator.find(it) }
        val frame =
            UniverseFrame(
                metersPerUnit = mpu,
                halfExtent = halfExtent,
                selectedBodyMeters = sel?.let { renderer?.toMeters(it.position) },
                selectedRadiusMeters = ((sel?.radius ?: 0.0) * mpu).toFloat(),
            )
        for ((e, place) in pins) {
            val p = place(frame)
            if (p == null) {
                if (e.selfEnabled) e.enabled = false
            } else {
                if (!e.selfEnabled) e.enabled = true
                e.components[TransformComponent::class.java]?.setPosition(p)
            }
        }
    }

    fun isBody(entity: Entity): Boolean = renderer?.isBodyEntity(entity) == true

    fun bodyIdFor(entity: Entity?): Int? = renderer?.bodyIdFor(entity)

    fun beginDrag(target: Entity?) {
        val id = bodyIdFor(target) ?: return
        accX = 0f
        accY = 0f
        accZ = 0f
        dragging = OrbitRuntime.engine.beginAim(id)
    }

    /** Accumulates incremental drag deltas (view pixels) and streams the pull to the engine. */
    fun drag(dx: Float, dy: Float, dz: Float) {
        if (!dragging) return
        accX += dx
        accY += dy
        accZ += dz
        OrbitRuntime.engine.updateAim(pixelsToSim(accX, accY, accZ))
    }

    fun endDrag(launch: Boolean) {
        if (!dragging) return
        dragging = false
        OrbitRuntime.engine.endAim(launch)
    }

    /**
     * Converts a view-space pixel offset into simulation units. The SDK conversion handles the
     * pixel→meter scale and the left-handed (+Y down) → right-handed (+Y up) flip; subtracting the
     * converted origin turns the point conversion into a vector conversion.
     */
    private fun pixelsToSim(px: Float, py: Float, pz: Float): Vec3 {
        val c = content
        val meters =
            try {
                if (c == null) null
                else {
                    val o = c.convertPosition(Vector3.ZERO, ViewCoordinateSpace.Local, c.localSpatialCoordinateSpace)
                    val p = c.convertPosition(Vector3(px, py, pz), ViewCoordinateSpace.Local, c.localSpatialCoordinateSpace)
                    Vector3(p.x - o.x, p.y - o.y, p.z - o.z)
                }
            } catch (t: Throwable) {
                null
            } ?: Vector3(px * FALLBACK_M_PER_PX, -py * FALLBACK_M_PER_PX, pz * FALLBACK_M_PER_PX)
        // Pull distances feel the same at any scale: normalise by a reference of 0.3 m per unit.
        val unitsPerMeter = 1f / (if (layout is UniverseLayout.Room) REFERENCE_PULL_MPU else mpu)
        return Vec3(meters.x * unitsPerMeter.toDouble(), meters.y * unitsPerMeter.toDouble(), meters.z * unitsPerMeter.toDouble())
    }

    fun dispose() {
        if (dragging) OrbitRuntime.engine.endAim(false)
        dragging = false
        renderer?.let {
            OrbitRuntime.unregister(it)
            it.destroy()
        }
        renderer = null
        starfield?.destroy()
        starfield = null
        pins.clear()
        root.destroy(true)
        content = null
    }

    companion object {
        private const val TAG = "UniverseView"
        const val SYSTEM_RADIUS = 1.35f
        const val DEFAULT_MPU = 0.25f
        const val REFERENCE_PULL_MPU = 0.45f
        const val FALLBACK_M_PER_PX = 0.0008f
    }
}
