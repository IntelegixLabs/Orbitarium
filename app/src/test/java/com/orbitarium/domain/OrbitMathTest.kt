package com.orbitarium.domain

import com.orbitarium.domain.model.Vec3
import com.orbitarium.domain.physics.OrbitMath
import kotlin.math.PI
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbitMathTest {
    private val mu = 1.0

    @Test
    fun circularOrbit() {
        val r = 0.5
        val el = OrbitMath.elements(mu, Vec3(r, 0.0, 0.0), Vec3(0.0, 0.0, OrbitMath.circularSpeed(mu, r)), 0)
        assertTrue(el.bound)
        assertEquals(0.0, el.eccentricity, 1e-9)
        assertEquals(r, el.semiMajorAxis, 1e-9)
        assertEquals(r, el.periapsis, 1e-9)
        assertEquals(r, el.apoapsis, 1e-9)
        assertEquals(2 * PI * sqrt(r * r * r / mu), el.period, 1e-9)
    }

    @Test
    fun ellipseFromApoapsis() {
        // Launched tangentially at r=1 with v<v_circ: r is apoapsis.
        val r = 1.0
        val v = 0.8 * OrbitMath.circularSpeed(mu, r)
        val el = OrbitMath.elements(mu, Vec3(0.0, 0.0, r), Vec3(v, 0.0, 0.0), 0)
        assertTrue(el.bound)
        assertEquals(r, el.apoapsis, 1e-9)
        assertTrue(el.periapsis < r)
        // Vis-viva: v² = μ(2/r − 1/a)
        assertEquals(v * v, mu * (2 / r - 1 / el.semiMajorAxis), 1e-9)
    }

    @Test
    fun escapeSpeedIsUnbound() {
        val r = 0.4
        val v = OrbitMath.escapeSpeed(mu, r) * 1.01
        val el = OrbitMath.elements(mu, Vec3(r, 0.0, 0.0), Vec3(0.0, v, 0.0), 0)
        assertFalse(el.bound)
        assertTrue(el.specificEnergy > 0)
        assertEquals(Double.POSITIVE_INFINITY, el.period, 0.0)
    }

    @Test
    fun vecBasics() {
        val a = Vec3(1.0, 2.0, 3.0)
        val b = Vec3(-2.0, 0.5, 4.0)
        assertEquals(a.x * b.x + a.y * b.y + a.z * b.z, a dot b, 1e-12)
        val c = a cross b
        assertEquals(0.0, c dot a, 1e-12)
        assertEquals(0.0, c dot b, 1e-12)
        assertEquals(1.0, a.normalized().length(), 1e-12)
    }
}
