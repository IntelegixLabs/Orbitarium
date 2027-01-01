package com.orbitarium.copilot

import com.orbitarium.domain.copilot.LaunchPlanner
import com.orbitarium.domain.mission.MissionCatalog
import com.orbitarium.domain.mission.MissionStatus
import com.orbitarium.domain.mission.Objective
import com.orbitarium.engine.Actor
import com.orbitarium.engine.OrbitEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CopilotTest {

    private fun engineFor(missionId: String) = OrbitEngine().apply { loadMission(missionId) }

    private fun toolbox(engine: OrbitEngine) = CopilotToolbox(engine, main = Dispatchers.Unconfined, compute = Dispatchers.Unconfined)

    /** Plays the engine forward (as the headset would) until the mission completes. */
    private fun playUntilComplete(engine: OrbitEngine, seconds: Double): Boolean {
        engine.updateSettings { it.copy(timeScale = 4f) }
        var t = 0.0
        while (t < seconds) {
            engine.tick(0.05)
            if (engine.state.value.progress.status == MissionStatus.COMPLETE) return true
            t += 0.05
        }
        return false
    }

    @Test
    fun plannerSolutionsReallyWinTheMission() {
        for (m in MissionCatalog.all.filter { !it.isSandbox }) {
            val engine = engineFor(m.id)
            val planner = LaunchPlanner()
            val snap = planner.snapshot(engine.simulator, engine.padBody!!.id, m)!!
            val result = planner.search(snap, maxResults = 1)
            val best = result.best.firstOrNull()
            assertNotNull("${m.title}: planner found nothing in ${result.tried} sims", best)
            // Accept the plan through the same path a player uses and check the live game agrees.
            engine.proposeLaunch(best!!.spec, "test", best.verdict)
            assertTrue(engine.acceptProposal(Actor.HUMAN))
            if (m.objective is Objective.Feed) {
                // One plan feeds the hole once; the mission needs several feedings.
                playUntilComplete(engine, 20.0)
                assertTrue("${m.title}: plan did not feed the black hole", engine.state.value.progress.progress > 0f)
            } else {
                assertTrue("${m.title}: accepted plan did not complete the mission", playUntilComplete(engine, 60.0))
            }
            println("${m.id}: ${best.spec.describe()} -> ${best.verdict} (${result.tried} sims)")
        }
    }

    @Test
    fun plannerReportsRejectionsForBadLaunches() {
        val engine = engineFor(MissionCatalog.firstOrbit.id)
        val planner = LaunchPlanner()
        val snap = planner.snapshot(engine.simulator, engine.padBody!!.id, engine.mission)!!
        val intoStar = planner.evaluate(snap, com.orbitarium.domain.copilot.LaunchSpec(0.0, 0.0, 0.6))
        assertFalse(intoStar.completes)
        assertTrue(intoStar.verdict, intoStar.verdict.contains("star"))
        val escape = planner.evaluate(snap, com.orbitarium.domain.copilot.LaunchSpec(90.0, 0.0, 2.2))
        assertFalse(escape.completes)
        assertTrue(escape.verdict, escape.verdict.contains("escapes"))
    }

    @Test
    fun proposalsWaitForThePlayerAndAreLogged() {
        val engine = engineFor(MissionCatalog.firstOrbit.id)
        val tools = toolbox(engine)
        val r = runBlocking {
            tools.call("propose_launch", mapOf("yaw_deg" to 90.0, "pitch_deg" to 0.0, "speed" to 1.0, "delay_s" to 0.0, "rationale" to "test"))
        }
        assertFalse(r.summary, r.isError)
        assertNotNull(engine.proposal)
        assertNotNull("pad body must still be held until the player accepts", engine.padBody)
        // A second proposal is refused while one is pending.
        val again = runBlocking {
            tools.call("propose_launch", mapOf("yaw_deg" to 90.0, "pitch_deg" to 0.0, "speed" to 1.0, "delay_s" to 0.0, "rationale" to "x"))
        }
        assertTrue(again.isError)
        assertTrue(engine.rejectProposal(Actor.HUMAN))
        assertNull(engine.proposal)
        val actors = engine.state.value.activity.map { it.actor }
        assertTrue(Actor.AGENT in actors && Actor.HUMAN in actors)
        assertEquals("Rejected plan #1", engine.state.value.activity.last().text)
    }

    @Test
    fun withdrawIsOnlyAvailableWithAPendingProposal() {
        val engine = engineFor(MissionCatalog.firstOrbit.id)
        val tools = toolbox(engine)
        assertFalse(tools.isAvailable(tools.find("withdraw_proposal")!!))
        val r = runBlocking { tools.call("withdraw_proposal", emptyMap()) }
        assertTrue(r.isError)
    }

    @Test
    fun timedPlansFireAfterTheirDelay() {
        val engine = engineFor(MissionCatalog.firstOrbit.id)
        engine.proposeLaunch(com.orbitarium.domain.copilot.LaunchSpec(90.0, 0.0, 1.0, delay = 1.0), "wait", "ok")
        engine.acceptProposal()
        assertNotNull(engine.padBody)
        repeat(20) { engine.tick(0.1) } // 0.9 sim-seconds at BASE_RATE 0.45
        assertNotNull("must not fire early", engine.padBody)
        repeat(20) { engine.tick(0.1) }
        assertEquals(Actor.AGENT, engine.lastLaunch?.actor)
    }

    @Test
    fun onDeviceBrainProposesAWinningPlan() {
        val engine = engineFor(MissionCatalog.firstOrbit.id)
        val tools = toolbox(engine)
        val texts = ArrayList<String>()
        val calls = ArrayList<String>()
        val listener =
            object : CopilotListener {
                override fun onToolStart(name: String, args: Map<String, Any?>): Long = calls.add(name).let { calls.size.toLong() }

                override fun onToolEnd(handle: Long, result: ToolResult) = Unit

                override fun onText(text: String) {
                    texts += text
                }
            }
        runBlocking { OnDeviceBrain(pacingMillis = 0).respond("Solve this mission with me", tools, listener) }
        assertEquals(listOf("describe_system", "search_launch_solutions", "propose_launch"), calls)
        assertNotNull(engine.proposal)
        assertTrue(texts.single(), texts.single().contains("Pinch Accept"))
        assertTrue(engine.acceptProposal())
        assertTrue(playUntilComplete(engine, 60.0))
    }

    @Test
    fun jsonEncodesToolResults() {
        val json = ToolResult("ok", mapOf("n" to 1, "list" to listOf(1.5, "a\"b"), "inf" to Double.POSITIVE_INFINITY, "none" to null)).toJson()
        assertEquals("""{"summary":"ok","n":1,"list":[1.5,"a\"b"],"inf":"infinity","none":null}""", json)
    }
}
