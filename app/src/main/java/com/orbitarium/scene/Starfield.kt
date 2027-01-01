package com.orbitarium.scene

import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.math.Vector3
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * A distant star shell for the immersive Stage: a few hundred tiny additive points distributed
 * uniformly on a sphere around the user, plus a denser galactic band for depth.
 *
 * All stars share one mesh and a handful of materials, so the whole field costs only a few
 * material/mesh resources regardless of the star count.
 */
class Starfield(parent: Entity, userCenter: Vector3, count: Int = 420, radius: Float = 18f, seed: Int = 7) {
    private val group = Entity()
    private val mesh = MeshResource.createSphere(1f)
    private val res = SceneResources()

    init {
        group.setName("starfield")
        parent.addChild(group)
        // The parent (universe root) sits in front of the user; offset the shell back onto the user.
        group.components[TransformComponent::class.java]?.setPosition(
            Vector3(-userCenter.x, -userCenter.y + 1.5f, -userCenter.z)
        )
        val rnd = Random(seed)
        val palette = intArrayOf(0xFFFFFF, 0xCFE3FF, 0xFFF1C9, 0xFFD2B0, 0xB9C8FF)
        val materials = palette.map { res.unlitShared(it, BlendingMode.ADD, 0.95f) }
        repeat(count) { i ->
            // Uniform direction on the sphere; every 3rd star is pulled toward a tilted galactic band.
            var theta = rnd.nextDouble() * Math.PI * 2
            var phi = acos(2 * rnd.nextDouble() - 1)
            if (i % 3 == 0) phi = Math.PI / 2 + (rnd.nextDouble() - 0.5) * 0.35
            if (i % 3 == 0) theta += 0.0
            val dir = Vector3((sin(phi) * cos(theta)).toFloat(), (cos(phi) * 0.9 + sin(theta) * 0.3 * (if (i % 3 == 0) 1 else 0)).toFloat(), (sin(phi) * sin(theta)).toFloat()).normalize()
            val size = (0.012f + rnd.nextFloat() * rnd.nextFloat() * 0.06f) * (radius / 18f)
            val e = Entity()
            e.components.set(ModelComponent(mesh, materials[rnd.nextInt(materials.size)]))
            e.components[TransformComponent::class.java]?.apply {
                setPosition(dir * radius)
                setScaleVector(Vector3(size))
            }
            group.addChild(e)
        }
    }

    fun destroy() {
        group.destroy(true)
        res.close()
    }
}
