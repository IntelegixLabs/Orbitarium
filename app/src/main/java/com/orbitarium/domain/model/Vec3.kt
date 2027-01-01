package com.orbitarium.domain.model

import kotlin.math.sqrt

/**
 * Small immutable double-precision vector used by the simulation domain.
 *
 * The domain layer deliberately does not depend on the PICO math types so it can be unit tested on
 * the JVM and kept numerically stable (doubles) while the renderer converts to float `Vector3`.
 *
 * Simulation space is right-handed with +Y up, the same as Spatial SDK entity space.
 */
data class Vec3(val x: Double = 0.0, val y: Double = 0.0, val z: Double = 0.0) {
    operator fun plus(o: Vec3) = Vec3(x + o.x, y + o.y, z + o.z)

    operator fun minus(o: Vec3) = Vec3(x - o.x, y - o.y, z - o.z)

    operator fun times(s: Double) = Vec3(x * s, y * s, z * s)

    operator fun div(s: Double) = Vec3(x / s, y / s, z / s)

    operator fun unaryMinus() = Vec3(-x, -y, -z)

    infix fun dot(o: Vec3) = x * o.x + y * o.y + z * o.z

    infix fun cross(o: Vec3) = Vec3(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x)

    fun lengthSquared() = x * x + y * y + z * z

    fun length() = sqrt(lengthSquared())

    fun normalized(): Vec3 {
        val l = length()
        return if (l < 1e-12) ZERO else this / l
    }

    fun isFinite() = x.isFinite() && y.isFinite() && z.isFinite()

    companion object {
        val ZERO = Vec3()
        val UP = Vec3(0.0, 1.0, 0.0)
    }
}
