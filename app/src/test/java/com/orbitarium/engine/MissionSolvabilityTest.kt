package com.orbitarium.engine

import com.orbitarium.domain.mission.Mission
import com.orbitarium.domain.mission.MissionCatalog
import com.orbitarium.domain.mission.MissionStatus
import com.orbitarium.domain.model.Vec3
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * Every campaign mission must be winnable through the real player input path
 * (grab → pull → release), within the launch-speed limits. Searches a grid of single-slingshot
 * solutions (repeated for missions that need several launches) and asserts at least one works.
 */
class MissionSolvabilityTest {

    private data class Shot(val yawDeg: Int, val pitchDeg: Int, val speed: Double)

    private fun tryShot(mission: Mission, shot: Shot): Boolean {
        val engine = OrbitEngine()
        engine.updateSettings { it.copy(timeScale = 4f) }
        engine.loadMission(mission.id)
        engine.startMission()

        val yaw = Math.toRadians(shot.yawDeg.toDouble())
        val pitch = Math.toRadians(shot.pitchDeg.toDouble())
        val dir = Vec3(sin(yaw) * cos(pitch), sin(pitch), -cos(yaw) * cos(pitch))
        val pull = -dir * (shot.speed / OrbitEngine.LAUNCH_GAIN)

        val dt = 0.1
        var t = 0.0
        while (t < 90.0) {
            val padId = engine.simulator.bodies.firstOrNull { it.held }?.id
            if (padId != null && engine.state.value.progress.launches < 6) {
                engine.beginAim(padId)
                engine.updateAim(pull)
                engine.endAim(true)
            }
            engine.tick(dt)
            if (engine.state.value.progress.status == MissionStatus.COMPLETE) return true
            t += dt
        }
        return false
    }

    private fun findSolution(mission: Mission): Shot? {
        val maxSpeed = OrbitEngine.maxLaunchSpeed(mission.starterKind!!)
        val speeds = (1..24).map { maxSpeed * it / 24.0 }
        val pitches = listOf(0, 8, -8, 16, -16, 25)
        for (pitch in pitches) for (yaw in -180 until 180 step 10) for (s in speeds) {
            val shot = Shot(yaw, pitch, s)
            if (tryShot(mission, shot)) return shot
        }
        return null
    }

    private fun assertSolvable(mission: Mission) {
        val shot = findSolution(mission)
        assertNotNull("${mission.title} has no slingshot solution", shot)
        println("${mission.id}: solved with $shot")
    }

    @Test fun firstOrbitIsSolvable() = assertSolvable(MissionCatalog.firstOrbit)

    @Test fun goldilocksIsSolvable() = assertSolvable(MissionCatalog.goldilocks)

    @Test fun moonshotIsSolvable() = assertSolvable(MissionCatalog.moonshot)

    @Test fun slingshotIsSolvable() = assertSolvable(MissionCatalog.slingshot)

    @Test fun binaryIsSolvable() = assertSolvable(MissionCatalog.binary)

    @Test fun eventHorizonIsSolvable() = assertSolvable(MissionCatalog.eventHorizon)
}
