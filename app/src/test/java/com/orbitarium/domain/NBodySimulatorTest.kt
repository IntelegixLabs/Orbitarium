package com.orbitarium.domain

import com.orbitarium.domain.model.BodyKind
import com.orbitarium.domain.model.SimEvent
import com.orbitarium.domain.model.Vec3
import com.orbitarium.domain.physics.NBodySimulator
import com.orbitarium.domain.physics.OrbitMath
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NBodySimulatorTest {

    private fun starSystem(): Pair<NBodySimulator, Int> {
        val sim = NBodySimulator()
        val star = sim.addBody(BodyKind.STAR, Vec3.ZERO, fixed = true)
        return sim to star.id
    }

    @Test
    fun circularOrbitReturnsToStartAfterOnePeriod() {
        val (sim, starId) = starSystem()
        val r = 0.6
        val start = Vec3(r, 0.0, 0.0)
        val planet = sim.addBody(BodyKind.PLANET, start, sim.circularVelocity(start, sim.find(starId)!!))
        val period = 2 * PI * sqrt(r * r * r / (sim.g * BodyKind.STAR.defaultMass))

        var t = 0.0
        while (t < period) {
            sim.advance(0.05)
            t += 0.05
        }
        sim.advance(period - t + 0.05) // land close to exactly one period
        val err = (sim.find(planet.id)!!.position - start).length()
        // Gravitational softening makes the real period slightly longer than Kepler's.
        assertTrue("orbit drifted by $err", err < 0.1)
    }

    @Test
    fun leapfrogConservesEnergyOverManyOrbits() {
        val (sim, starId) = starSystem()
        val pos = Vec3(0.5, 0.0, 0.0)
        // Eccentric orbit: 80% of circular speed.
        sim.addBody(BodyKind.PLANET, pos, sim.circularVelocity(pos, sim.find(starId)!!) * 0.8)
        val e0 = sim.totalEnergy()
        repeat(2000) { sim.advance(0.02) } // ~40 time units ≈ 10 orbits
        val drift = abs((sim.totalEnergy() - e0) / e0)
        assertTrue("relative energy drift $drift", drift < 0.01)
    }

    @Test
    fun mergeConservesMomentumAndEmitsEvent() {
        val sim = NBodySimulator(g = 0.0) // no gravity: pure collision
        val a = sim.addBody(BodyKind.PLANET, Vec3(-0.1, 0.0, 0.0), Vec3(1.0, 0.0, 0.0), mass = 0.003)
        val b = sim.addBody(BodyKind.PLANET, Vec3(0.1, 0.0, 0.0), Vec3(-0.5, 0.0, 0.0), mass = 0.001)
        val p0 = a.velocity * a.mass + b.velocity * b.mass
        sim.drainEvents()
        repeat(40) { sim.advance(0.01) }

        assertEquals(1, sim.bodies.size)
        val survivor = sim.bodies.single()
        assertEquals(a.id, survivor.id) // heavier body survives
        assertEquals(0.004, survivor.mass, 1e-12)
        val p1 = survivor.velocity * survivor.mass
        assertEquals(p0.x, p1.x, 1e-9)
        assertTrue(sim.drainEvents().any { it is SimEvent.Merged && it.absorbedId == b.id })
    }

    @Test
    fun blackHoleAlwaysSurvives() {
        val sim = NBodySimulator(g = 0.0)
        val hole = sim.addBody(BodyKind.BLACK_HOLE, Vec3.ZERO, mass = 0.5)
        sim.addBody(BodyKind.STAR, Vec3(0.12, 0.0, 0.0), Vec3(-1.0, 0.0, 0.0), mass = 1.0)
        repeat(30) { sim.advance(0.01) }
        assertEquals(listOf(hole.id), sim.bodies.map { it.id })
    }

    @Test
    fun planetGrowsIntoGasGiant() {
        val sim = NBodySimulator(g = 0.0)
        val p = sim.addBody(BodyKind.PLANET, Vec3.ZERO, mass = 0.011)
        sim.addBody(BodyKind.PLANET, Vec3(0.05, 0.0, 0.0), mass = 0.004)
        sim.advance(0.01)
        assertEquals(BodyKind.GAS_GIANT, sim.find(p.id)!!.kind)
    }

    @Test
    fun escapeesAreRemoved() {
        val sim = NBodySimulator()
        val probe = sim.addBody(BodyKind.PROBE, Vec3(2.5, 0.0, 0.0), Vec3(2.0, 0.0, 0.0))
        sim.drainEvents()
        repeat(10) { sim.advance(0.05) }
        assertNull(sim.find(probe.id))
        assertTrue(sim.drainEvents().any { it is SimEvent.Escaped && it.bodyId == probe.id })
    }

    @Test
    fun beaconIsReachedNotAbsorbed() {
        val sim = NBodySimulator(g = 0.0)
        val beacon = sim.addBody(BodyKind.BEACON, Vec3(0.3, 0.0, 0.0))
        val probe = sim.addBody(BodyKind.PROBE, Vec3.ZERO, Vec3(1.0, 0.0, 0.0))
        sim.drainEvents()
        repeat(40) { sim.advance(0.01) }
        assertNotNull(sim.find(beacon.id))
        assertNotNull(sim.find(probe.id))
        assertTrue(sim.drainEvents().any { it is SimEvent.BeaconReached && it.bodyId == probe.id })
    }

    @Test
    fun heldBodiesDoNotMove() {
        val (sim, _) = starSystem()
        val p = sim.addBody(BodyKind.PLANET, Vec3(0.0, 0.0, 0.8))
        p.held = true
        repeat(50) { sim.advance(0.02) }
        assertEquals(0.8, sim.find(p.id)!!.position.z, 1e-12)
    }

    @Test
    fun predictionMatchesSimulation() {
        val (sim, _) = starSystem()
        val start = Vec3(0.0, 0.0, 0.8)
        val v = Vec3(1.0, 0.0, 0.0)
        val path = sim.predictPath(start, v, ignoreId = -1, steps = 60, stepTime = 1.0 / 60.0)
        val p = sim.addBody(BodyKind.PROBE, start, v)
        repeat(20) { sim.advance(0.05) } // advance() caps substeps per call
        val err = (sim.find(p.id)!!.position - path.points.last()).length()
        assertTrue("prediction off by $err", err < 0.02)
        assertFalse(path.collides)
    }

    @Test
    fun predictionFlagsCollisionWithStar() {
        val (sim, _) = starSystem()
        val path = sim.predictPath(Vec3(0.0, 0.0, 0.8), Vec3(0.0, 0.0, -0.5), ignoreId = -1)
        assertTrue(path.collides)
    }

    @Test
    fun orbitOfReportsCircularElements() {
        val (sim, starId) = starSystem()
        val pos = Vec3(0.0, 0.0, 0.7)
        val p = sim.addBody(BodyKind.PLANET, pos, sim.circularVelocity(pos, sim.find(starId)!!))
        val el = sim.orbitOf(p)!!
        assertEquals(starId, el.parentId)
        assertTrue(el.bound)
        assertEquals(0.0, el.eccentricity, 0.02)
        assertEquals(OrbitMath.circularSpeed(1.0, 0.7), el.speed, 1e-9)
    }
}
