package com.orbitarium.scene

import android.util.Log
import com.pico.spatial.core.ecs.BoundingBox
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.resource.MeshIndexSizeType
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.MeshVertexAttribute
import com.pico.spatial.core.ecs.resource.MeshVertexAttributeType
import com.pico.spatial.core.ecs.resource.PrimitiveType
import com.pico.spatial.core.ecs.resource.RawMesh
import com.pico.spatial.core.ecs.resource.RawMeshDescriptorBuilder
import com.pico.spatial.core.ecs.resource.RawMeshStreamAttribute
import com.pico.spatial.core.ecs.resource.RawMeshStreamLayout
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Vector3

/**
 * A dynamic line strip backed by a PICO `RawMesh`, used for orbit trails, the trajectory preview
 * and the slingshot band.
 *
 * The vertex buffer has a fixed [capacity]; unused tail vertices collapse onto the last point so
 * the strip never shows stray segments. Positions are in the parent entity's local meters.
 *
 * If the runtime cannot create raw meshes, the line silently disables itself ([available] = false)
 * instead of crashing the experience.
 */
class PolyLine(
    name: String,
    val capacity: Int,
    material: UnlitMaterial,
    /** Conservative local bounds so the dynamic mesh is never frustum-culled. */
    boundsHalfExtent: Float,
) {
    val entity = Entity()
    private var mesh: MeshResource? = null
    private val scratch = FloatArray(capacity * 3)
    private var count = 0

    val available: Boolean
        get() = mesh != null

    init {
        require(capacity in 2..65535)
        entity.setName(name)
        try {
            val descriptor =
                RawMeshDescriptorBuilder().use { b ->
                    b.streamLayout(RawMeshStreamLayout(bufferSlot = 0, baseOffset = 0, stride = STRIDE))
                        .streamAttribute(
                            RawMeshStreamAttribute(
                                attribute = MeshVertexAttribute.POSITION,
                                valueType = MeshVertexAttributeType.FLOAT3,
                                isNormalized = false,
                                recordByteOffset = 0,
                                streamLayoutIndex = 0,
                            )
                        )
                        .vertexCount(capacity)
                        .indexCount(capacity)
                        .indexType(MeshIndexSizeType.UNSIGNED_SHORT)
                        .isDynamic(true)
                        .boundingBox(BoundingBox(Vector3.ZERO, Vector3(boundsHalfExtent)))
                        .addSubMesh(0, capacity, 0, "line", PrimitiveType.LINE_STRIP)
                        .build()
                }
            val raw = RawMesh.create(descriptor)
            descriptor.close()
            raw.populateVertexBuffer(0) { buf ->
                for (i in 0 until capacity * 3) buf.putFloat(i * 4, 0f)
                true
            }
            raw.populateIndicesBuffer { buf ->
                for (i in 0 until capacity) buf.putShort(i * 2, i.toShort())
                true
            }
            val m = MeshResource.createWithRawMesh(raw, name)
            mesh = m
            entity.components.set(ModelComponent(m, material))
        } catch (t: Throwable) {
            Log.w(TAG, "PolyLine '$name' unavailable: ${t.message}")
            mesh = null
        }
    }

    /** Starts a new point list. Call [add] for each point, then [commit]. */
    fun begin() {
        count = 0
    }

    fun add(x: Float, y: Float, z: Float) {
        if (count >= capacity) return
        val o = count * 3
        scratch[o] = x
        scratch[o + 1] = y
        scratch[o + 2] = z
        count++
    }

    /** Uploads the points to the GPU buffer. Hidden if fewer than two points. */
    fun commit() {
        val m = mesh ?: return
        if (count < 2) {
            entity.enabled = false
            return
        }
        entity.enabled = true
        val lastO = (count - 1) * 3
        m.updateRawMeshVertexBuffer(0) { buf ->
            for (i in 0 until capacity) {
                val src = if (i < count) i * 3 else lastO
                val dst = i * STRIDE
                buf.putFloat(dst, scratch[src])
                buf.putFloat(dst + 4, scratch[src + 1])
                buf.putFloat(dst + 8, scratch[src + 2])
            }
            true
        }
    }

    fun hide() {
        entity.enabled = false
    }

    companion object {
        private const val TAG = "PolyLine"
        private const val STRIDE = 12
    }
}
