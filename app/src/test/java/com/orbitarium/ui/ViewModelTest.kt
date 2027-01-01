package com.orbitarium.ui

import com.orbitarium.data.repository.InMemoryProgressRepository
import com.orbitarium.domain.mission.MissionCatalog
import com.orbitarium.domain.mission.MissionStatus
import com.orbitarium.domain.model.BodyKind
import com.orbitarium.engine.OrbitEngine
import com.orbitarium.ui.control.MissionControlEvent
import com.orbitarium.ui.control.MissionControlViewModel
import com.orbitarium.ui.cosmos.CosmosEvent
import com.orbitarium.ui.cosmos.CosmosViewModel
import com.orbitarium.ui.orrery.OrreryEvent
import com.orbitarium.ui.orrery.OrreryViewModel
import com.orbitarium.ui.orrery.nextTimeScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ViewModelTest {
    private lateinit var engine: OrbitEngine

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        engine = OrbitEngine(InMemoryProgressRepository()).apply { loadMission(MissionCatalog.firstOrbit.id) }
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun orreryStartAndPause() {
        val vm = OrreryViewModel(engine)
        assertEquals(MissionStatus.BRIEFING, vm.uiState.value.status)
        vm.onEvent(OrreryEvent.StartMission)
        assertEquals(MissionStatus.ACTIVE, vm.uiState.value.status)
        vm.onEvent(OrreryEvent.TogglePause)
        assertTrue(vm.uiState.value.paused)
    }

    @Test
    fun warpCyclesThroughSteps() {
        assertEquals(2f, nextTimeScale(1f))
        assertEquals(0.25f, nextTimeScale(4f))
        assertEquals(4f, nextTimeScale(3f)) // slider values between steps go up
        assertEquals(0.25f, nextTimeScale(8f))
    }

    @Test
    fun missionControlSelectsMissionAndSettings() {
        var sound: Boolean? = null
        val vm = MissionControlViewModel(engine) { sound = it }
        vm.onEvent(MissionControlEvent.SelectMission(MissionCatalog.binary.id))
        assertEquals(MissionCatalog.binary.id, engine.mission.id)
        vm.onEvent(MissionControlEvent.SetTimeScale(2f))
        assertEquals(2f, engine.state.value.settings.timeScale)
        vm.onEvent(MissionControlEvent.SetSound(false))
        assertEquals(false, sound)
        assertFalse(engine.state.value.settings.soundOn)
    }

    @Test
    fun missionControlSpawnInSandbox() {
        val vm = MissionControlViewModel(engine) {}
        vm.onEvent(MissionControlEvent.SelectMission(MissionCatalog.sandbox.id))
        vm.onEvent(MissionControlEvent.SetAutoOrbit(true))
        val before = engine.simulator.bodies.size
        vm.onEvent(MissionControlEvent.Spawn(BodyKind.MOON))
        assertEquals(before + 1, engine.simulator.bodies.size)
    }

    @Test
    fun cosmosTracksImmersionAndWelcome() {
        val vm = CosmosViewModel(engine)
        vm.onEnter()
        assertTrue(engine.state.value.immersive)
        assertTrue(vm.uiState.value.showWelcome)
        vm.onEvent(CosmosEvent.DismissWelcome)
        assertFalse(vm.uiState.value.showWelcome)
        vm.onEvent(CosmosEvent.Hud(OrreryEvent.StartMission))
        assertEquals(MissionStatus.ACTIVE, vm.uiState.value.hud.status)
        vm.onExit()
        assertFalse(engine.state.value.immersive)
    }
}
