package com.orbitarium.domain.mission

import com.orbitarium.domain.model.BodyKind
import com.orbitarium.domain.model.Vec3
import kotlin.math.sqrt

/** The built-in campaign. Setups only use public simulator APIs so they are unit testable. */
object MissionCatalog {

    private val star: (com.orbitarium.domain.physics.NBodySimulator) -> Unit = { sim ->
        sim.addBody(BodyKind.STAR, Vec3.ZERO, name = "Sol", fixed = true)
    }

    val firstOrbit =
        Mission(
            id = "first_orbit",
            number = 1,
            title = "First Orbit",
            tagline = "Every journey starts with falling and missing.",
            briefing =
                "An orbit is just falling sideways fast enough to keep missing the star. " +
                    "Grab the blue planet, pull it back and let go. The glowing dotted line " +
                    "shows where it will go.",
            hint = "Pull sideways, not toward the star. When the preview closes into a loop, release.",
            objective =
                Objective.StableOrbit(
                    kind = setOf(BodyKind.PLANET),
                    minPeri = 0.16,
                    maxApo = 1.6,
                    holdSeconds = 10.0,
                    summary = "Keep a planet in a stable orbit for 10 s",
                ),
            palette = listOf(BodyKind.PLANET),
            setup = star,
        )

    val goldilocks =
        Mission(
            id = "goldilocks",
            number = 2,
            title = "Goldilocks",
            tagline = "Not too hot, not too cold.",
            briefing =
                "Life needs liquid water. Put a planet on a near-circular orbit that stays " +
                    "entirely inside the green habitable zone.",
            hint = "A circular orbit needs exactly the right sideways speed. Short pulls go slow.",
            objective =
                Objective.StableOrbit(
                    kind = setOf(BodyKind.PLANET),
                    minPeri = 0.42,
                    maxApo = 0.72,
                    holdSeconds = 12.0,
                    summary = "Orbit fully inside the habitable zone for 12 s",
                ),
            palette = listOf(BodyKind.PLANET),
            zone = Zone(0.42, 0.72, 0x3DDC97, "Habitable zone"),
            // The pad sits inside the zone: from the default pad (r = 0.85) every orbit would cross
            // back out past 0.72, so no single throw could win.
            launchPad = Vec3(0.0, 0.0, 0.57),
            setup = star,
        )

    val moonshot =
        Mission(
            id = "moonshot",
            number = 3,
            title = "Moonshot",
            tagline = "Give the giant a companion.",
            briefing =
                "You're parked beside Jove, a gas giant so massive it rules its own little " +
                    "system. Fling a moon onto a closed orbit around it. Too fast and the distant " +
                    "sun steals it; too slow and it plunges into the clouds.",
            hint = "Pull sideways, not toward Jove. Short, gentle pulls make round orbits.",
            objective =
                Objective.OrbitAround(
                    kind = setOf(BodyKind.MOON, BodyKind.ASTEROID),
                    parentKind = setOf(BodyKind.GAS_GIANT, BodyKind.PLANET),
                    maxApo = 0.8,
                    holdSeconds = 8.0,
                    summary = "Keep a moon orbiting the gas giant for 8 s",
                ),
            palette = listOf(BodyKind.MOON),
            launchPad = Vec3(0.0, 0.0, 0.55),
            setup = { sim ->
                // Jove anchors the system; a dim, distant sun lights the scene and adds a gentle
                // tidal tug that punishes sloppy, wide orbits.
                sim.addBody(BodyKind.GAS_GIANT, Vec3.ZERO, mass = 0.3, name = "Jove", fixed = true)
                sim.addBody(BodyKind.STAR, Vec3(1.15, 0.35, -1.0), mass = 0.2, name = "Sol", fixed = true)
            },
        )

    val slingshot =
        Mission(
            id = "slingshot",
            number = 4,
            title = "Gravity Assist",
            tagline = "Borrow momentum from a giant.",
            briefing =
                "Your probe is too weak to reach the pink beacon on its own. Fly it close " +
                    "behind the gas giant to steal some of its orbital speed.",
            hint = "Aim for the space just behind the giant's direction of travel.",
            objective =
                Objective.ReachBeacon(
                    kind = setOf(BodyKind.PROBE),
                    summary = "Reach the beacon with a probe",
                ),
            palette = listOf(BodyKind.PROBE),
            setup = { sim ->
                val sol = sim.addBody(BodyKind.STAR, Vec3.ZERO, name = "Sol", fixed = true)
                val pos = Vec3(0.0, 0.0, -0.6)
                sim.addBody(
                    BodyKind.GAS_GIANT,
                    pos,
                    sim.circularVelocity(pos, sol),
                    mass = 0.06,
                    name = "Jove",
                )
                sim.addBody(BodyKind.BEACON, Vec3(-1.25, 0.25, -0.9), name = "Beacon")
            },
        )

    val binary =
        Mission(
            id = "binary",
            number = 5,
            title = "Binary Ballet",
            tagline = "Two suns, one sky.",
            briefing =
                "Two stars dance around each other. Find a wide circumbinary orbit that " +
                    "encircles both suns without being flung away.",
            hint = "Stay well outside the pair: about three times their separation.",
            objective =
                Objective.Circumbinary(
                    kind = setOf(BodyKind.PLANET),
                    minRadius = 0.5,
                    maxRadius = 1.5,
                    holdSeconds = 15.0,
                    summary = "Circle both stars for 15 s",
                ),
            palette = listOf(BodyKind.PLANET),
            setup = { sim ->
                val m = 0.5
                val sep = 0.26
                // Equal-mass binary on a circular mutual orbit: v = sqrt(G M_other / (4 r))
                val v = sqrt(sim.g * m / (2.0 * sep))
                sim.addBody(BodyKind.STAR, Vec3(sep / 2, 0.0, 0.0), Vec3(0.0, 0.0, -v), mass = m, name = "Castor")
                sim.addBody(
                    BodyKind.STAR,
                    Vec3(-sep / 2, 0.0, 0.0),
                    Vec3(0.0, 0.0, v),
                    mass = m,
                    name = "Pollux",
                    color = 0xFF7A45,
                )
            },
        )

    val eventHorizon =
        Mission(
            id = "event_horizon",
            number = 6,
            title = "Event Horizon",
            tagline = "Feed the dark.",
            briefing =
                "A black hole sits at the heart of this system. Drop three bodies past its " +
                    "event horizon. Careful: things in orbit like to stay there.",
            hint = "To fall in you have to get rid of sideways speed. Throw against the orbit.",
            objective = Objective.Feed(3, "Feed 3 bodies to the black hole"),
            palette = listOf(BodyKind.ASTEROID, BodyKind.PLANET),
            setup = { sim ->
                val hole = sim.addBody(BodyKind.BLACK_HOLE, Vec3.ZERO, name = "Abyss", fixed = true)
                for (i in 0 until 3) {
                    val a = i * 2.0944
                    val r = 0.45 + i * 0.18
                    val pos = Vec3(kotlin.math.cos(a) * r, 0.0, kotlin.math.sin(a) * r)
                    sim.addBody(BodyKind.ASTEROID, pos, sim.circularVelocity(pos, hole), name = "Rock ${i + 1}")
                }
            },
        )

    val sandbox =
        Mission(
            id = "sandbox",
            number = 7,
            title = "Sandbox",
            tagline = "Your universe, your rules.",
            briefing =
                "Spawn stars, planets, moons, asteroids and black holes. Fling them, merge them, " +
                    "build a stable system or a glorious catastrophe.",
            hint = "Turn on Auto-orbit to spawn bodies already on circular orbits.",
            objective = Objective.FreePlay,
            palette =
                listOf(
                    BodyKind.PLANET,
                    BodyKind.MOON,
                    BodyKind.GAS_GIANT,
                    BodyKind.ASTEROID,
                    BodyKind.STAR,
                    BodyKind.BLACK_HOLE,
                ),
            starterKind = null,
            setup = { sim ->
                val sol = sim.addBody(BodyKind.STAR, Vec3.ZERO, name = "Sol", fixed = true)
                listOf(0.32 to BodyKind.PLANET, 0.55 to BodyKind.PLANET, 0.9 to BodyKind.GAS_GIANT).forEachIndexed { i, (r, k) ->
                    val a = i * 2.3
                    val pos = Vec3(kotlin.math.cos(a) * r, 0.0, kotlin.math.sin(a) * r)
                    sim.addBody(
                        k,
                        pos,
                        sim.circularVelocity(pos, sol),
                        color = if (k == BodyKind.PLANET && i == 0) 0xE0603D else null,
                    )
                }
            },
        )

    val all: List<Mission> = listOf(firstOrbit, goldilocks, moonshot, slingshot, binary, eventHorizon, sandbox)

    fun byId(id: String): Mission = all.firstOrNull { it.id == id } ?: firstOrbit
}
