package com.orbitarium.domain

import com.orbitarium.domain.mission.MissionCatalog
import com.orbitarium.domain.mission.MissionEvaluator
import com.orbitarium.domain.mission.MissionStatus
import com.orbitarium.domain.model.BodyKind
import com.orbitarium.domain.model.Vec3
import com.orbitarium.domain.physics.NBodySimulator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MissionEvaluatorTest {

    @Test
    fun starRating() {
        assertEquals(3, MissionEvaluator.starsFor(1))
        assertEquals(2, MissionEvaluator.starsFor(2))
        assertEquals(2, MissionEvaluator.starsFor(3))
        assertEquals(1, MissionEvaluator.starsFor(7))
    }

    @Test
    fun stableOrbitCompletesAfterHold() {
        val m = MissionCatalog.firstOrbit
        val sim = NBodySimulator()
        m.setup(sim)
        val star = sim.bodies.first { it.kind == BodyKind.STAR }
        val pos = Vec3(0.0, 0.0, 0.7)
        sim.addBody(BodyKind.PLANET, pos, sim.circularVelocity(pos, star))
        val ev = MissionEvaluator(m)
        ev.onLaunch()

        var status = MissionStatus.ACTIVE
        var t = 0.0
        while (t < 30.0 && status != MissionStatus.COMPLETE) {
            sim.advance(0.05)
            status = ev.update(sim, 0.05, sim.drainEvents()).status
            t += 0.05
        }
        assertEquals(MissionStatus.COMPLETE, status)
        assertTrue("completed too early at $t", t >= 9.9)
    }

    @Test
    fun crashingIntoTheStarDoesNotComplete() {
        val m = MissionCatalog.firstOrbit
        val sim = NBodySimulator()
        m.setup(sim)
        sim.addBody(BodyKind.PLANET, Vec3(0.0, 0.0, 0.7), Vec3.ZERO) // falls straight in
        val ev = MissionEvaluator(m)
        repeat(400) {
            sim.advance(0.05)
            val p = ev.update(sim, 0.05, sim.drainEvents())
            assertNotEquals(MissionStatus.COMPLETE, p.status)
        }
    }

    @Test
    fun everyMissionSetsUpCleanly() {
        for (m in MissionCatalog.all) {
            val sim = NBodySimulator()
            m.setup(sim)
            assertTrue("${m.id} has no bodies", sim.bodies.isNotEmpty())
            // Mission furniture must survive a few seconds on its own.
            val before = sim.bodies.size
            repeat(100) { sim.advance(0.05) }
            assertEquals("${m.id} lost bodies on its own", before, sim.bodies.size)
        }
    }
}
