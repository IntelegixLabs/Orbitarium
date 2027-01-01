package com.orbitarium.engine

import com.orbitarium.data.repository.InMemoryProgressRepository
import com.orbitarium.domain.mission.MissionCatalog
import com.orbitarium.domain.mission.MissionStatus
import com.orbitarium.domain.model.BodyKind
import com.orbitarium.domain.model.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbitEngineTest {

    private fun engine(id: String = MissionCatalog.firstOrbit.id) =
        OrbitEngine(InMemoryProgressRepository()).apply { loadMission(id) }

    @Test
    fun loadingAMissionPutsStarterOnPadInBriefing() {
        val e = engine()
        assertEquals(MissionStatus.BRIEFING, e.state.value.progress.status)
        val pad = e.simulator.bodies.single { it.held }
        assertEquals(BodyKind.PLANET, pad.kind)
        assertEquals(e.mission.launchPad, pad.position)
    }

    @Test
    fun briefingFreezesEvaluationButNotPhysics() {
        val e = engine()
        repeat(50) { e.tick(0.1) }
        assertEquals(MissionStatus.BRIEFING, e.state.value.progress.status)
    }

    @Test
    fun slingshotLaunchesOppositeToPull() {
        val e = engine()
        val id = e.simulator.bodies.single { it.held }.id
        assertTrue(e.beginAim(id))
        assertEquals(MissionStatus.ACTIVE, e.state.value.progress.status) // grabbing starts the mission
        e.updateAim(Vec3(0.0, 0.0, 0.2)) // pull toward the user
        val aim = e.aim
        assertNotNull(aim)
        assertTrue(aim!!.velocity.z < 0) // flies away from the user
        e.endAim(true)
        val b = e.simulator.find(id)!!
        assertFalse(b.held)
        e.tick(0.016) // progress is re-evaluated on the next frame
        assertEquals(1, e.state.value.progress.launches)
    }

    @Test
    fun tinyPullDoesNotLaunch() {
        val e = engine()
        val id = e.simulator.bodies.single { it.held }.id
        e.beginAim(id)
        e.updateAim(Vec3(0.0, 0.0, 0.005))
        e.endAim(true)
        assertTrue(e.simulator.find(id)!!.held)
        assertEquals(0, e.state.value.progress.launches)
    }

    @Test
    fun pullIsClampedToMaxLaunchSpeed() {
        val e = engine(MissionCatalog.slingshot.id)
        val id = e.simulator.bodies.single { it.held }.id
        e.beginAim(id)
        e.updateAim(Vec3(0.0, 0.0, 5.0))
        assertEquals(OrbitEngine.maxLaunchSpeed(BodyKind.PROBE), e.aim!!.velocity.length(), 1e-9)
    }

    @Test
    fun aimingProducesPrediction() {
        val e = engine()
        val id = e.simulator.bodies.single { it.held }.id
        e.beginAim(id)
        e.updateAim(Vec3(0.3, 0.0, 0.0))
        e.tick(0.016)
        assertNotNull(e.aim!!.path)
        assertTrue(e.aim!!.path!!.points.size > 10)
    }

    @Test
    fun padRespawnsAfterLaunch() {
        val e = engine()
        val id = e.simulator.bodies.single { it.held }.id
        e.beginAim(id)
        e.updateAim(Vec3(0.3, 0.0, 0.0))
        e.endAim(true)
        repeat((OrbitEngine.RESPAWN_DELAY / 0.1).toInt() + 2) { e.tick(0.1) }
        val newPad = e.simulator.bodies.singleOrNull { it.held }
        assertNotNull(newPad)
        assertTrue(newPad!!.id != id)
    }

    @Test
    fun pausingStopsTime() {
        val e = engine(MissionCatalog.sandbox.id)
        e.updateSettings { it.copy(paused = true) }
        val t0 = e.simulator.time
        repeat(10) { e.tick(0.1) }
        assertEquals(t0, e.simulator.time, 0.0)
    }

    @Test
    fun selectionToggles() {
        val e = engine()
        val star = e.simulator.bodies.first { it.kind == BodyKind.STAR }
        e.select(star.id)
        assertEquals(star.id, e.state.value.selected?.id)
        e.select(star.id)
        assertNull(e.state.value.selected)
    }

    @Test
    fun nextMissionWrapsAround() {
        val e = engine(MissionCatalog.all.last().id)
        e.nextMission()
        assertEquals(MissionCatalog.all.first(), e.mission)
    }

    @Test
    fun completionSavesBestStars() {
        val repo = InMemoryProgressRepository()
        val e = OrbitEngine(repo)
        e.loadMission(MissionCatalog.firstOrbit.id)
        val id = e.simulator.bodies.single { it.held }.id
        e.beginAim(id)
        // Tangential launch from the pad at the circular speed (r = 0.85).
        val v = Math.sqrt(1.0 / 0.85)
        e.updateAim(Vec3(-v / OrbitEngine.LAUNCH_GAIN, 0.0, 0.0))
        e.endAim(true)
        e.updateSettings { it.copy(timeScale = 4f) }
        var t = 0.0
        while (t < 60 && e.state.value.progress.status != MissionStatus.COMPLETE) {
            e.tick(0.1)
            t += 0.1
        }
        assertEquals(MissionStatus.COMPLETE, e.state.value.progress.status)
        assertEquals(3, repo.loadBestStars()[MissionCatalog.firstOrbit.id])
    }
}
