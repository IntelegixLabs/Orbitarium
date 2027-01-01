package com.orbitarium.scene

import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.PhysicallyBasedMaterial
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color4

/**
 * Scene-lifetime registry of shared GPU resources.
 *
 * Following PICO's guidance for code-owned scenes, every distinct mesh/material definition is
 * created exactly once and reused by all entities, so spawning a body never triggers new mesh
 * generation or shader work.
 *
 * Materials that are animated per entity (opacity fades, colour changes) are created through the
 * `unique*` factories and owned by that entity's view instead.
 */
class SceneResources {
    /** Unit sphere (radius 1 m); entities scale it to their radius. */
    val sphere: MeshResource by lazy { MeshResource.createSphere(1f) }

    /** Thin ring of radius 1 m; flattened on Y and scaled per use. */
    val ring: MeshResource by lazy { MeshResource.createTorus(1f, 0.94f) }

    /** Wider band used for accretion disks and planetary rings. */
    val band: MeshResource by lazy { MeshResource.createTorus(1f, 0.62f) }

    private val unlit = HashMap<Long, UnlitMaterial>()
    private val pbr = HashMap<Long, PhysicallyBasedMaterial>()

    fun unlitShared(rgb: Int, blending: BlendingMode = BlendingMode.OPAQUE, opacity: Float = 1f): UnlitMaterial {
        val key = (rgb.toLong() shl 16) or (blending.value.toLong() shl 8) or (opacity * 255).toLong()
        return unlit.getOrPut(key) { uniqueUnlit(rgb, blending, opacity) }
    }

    fun pbrShared(rgb: Int, roughness: Float = 0.55f, metallic: Float = 0f): PhysicallyBasedMaterial {
        val key = (rgb.toLong() shl 16) or ((roughness * 100).toLong() shl 8) or (metallic * 100).toLong()
        return pbr.getOrPut(key) {
            PhysicallyBasedMaterial.create().apply {
                setBaseColor(color(rgb))
                setRoughness(roughness)
                setMetallic(metallic)
            }
        }
    }

    fun uniqueUnlit(rgb: Int, blending: BlendingMode, opacity: Float = 1f): UnlitMaterial =
        UnlitMaterial.create(blending).apply {
            setBaseColor(color(rgb))
            if (blending != BlendingMode.OPAQUE) setOpacity(opacity)
        }

    fun close() {
        unlit.clear()
        pbr.clear()
    }

    companion object {
        /** sRGB 0xRRGGBB to an SDK colour. */
        fun color(rgb: Int, alpha: Float = 1f) =
            Color4(
                ((rgb shr 16) and 0xFF) / 255f,
                ((rgb shr 8) and 0xFF) / 255f,
                (rgb and 0xFF) / 255f,
                alpha,
            )
    }
}
