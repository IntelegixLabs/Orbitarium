package com.orbitarium

import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.orbitarium.engine.OrbitTickSystem
import com.orbitarium.platform.Destinations
import com.orbitarium.ui.control.MissionControlScreen
import com.orbitarium.ui.cosmos.CosmosScreen
import com.orbitarium.ui.orrery.OrreryScreen
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.foundation.dsl.DefaultWindowContainer
import com.pico.spatial.ui.foundation.dsl.Form
import com.pico.spatial.ui.foundation.dsl.SpatialAppScope
import com.pico.spatial.ui.foundation.dsl.Stage
import com.pico.spatial.ui.foundation.dsl.WindowContainer
import com.pico.spatial.ui.foundation.dsl.WindowContainerSize
import com.pico.spatial.ui.foundation.dsl.registerSystem
import com.pico.spatial.ui.platform.resize.ContainerResizeType

/**
 * Orbitarium's spatial scene graph:
 * - "Orrery"         volumetric window (launcher, declared in the manifest): the tabletop universe.
 * - "MissionControl" planar window: mission select, simulation settings, immersion controls.
 * - "Cosmos"         Stage (Mixed passthrough or Full): the same universe at room scale.
 *
 * All three surfaces observe one shared [com.orbitarium.engine.OrbitEngine], ticked once per frame
 * by [OrbitTickSystem].
 */
fun mainApp(scope: SpatialAppScope) =
    with(scope) {
        registerSystem<OrbitTickSystem>()

        DefaultWindowContainer { PicoTheme { OrreryScreen() } }

        WindowContainer(
            id = Destinations.MISSION_CONTROL_WINDOW,
            form = Form.Planar,
            defaultSize = WindowContainerSize(1480.dp, 800.dp),
            resizeType = ContainerResizeType.ContentMinSize,
            enableMaterialBackground = true,
        ) {
            PicoTheme { MissionControlScreen(Modifier.windowConstraints(minWidth = 1280.dp, minHeight = 640.dp)) }
        }

        Stage(id = Destinations.COSMOS_STAGE) { PicoTheme { CosmosScreen() } }
    }
