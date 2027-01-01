# Orbitarium

**A gravity sandbox you can hold in your hands.** Orbitarium puts a living solar system on your
table. Grab a planet, pull it back like a slingshot, and let go. Newtonian gravity takes over from
there. Get the throw right and the planet settles into orbit; get it wrong and it falls into the
star or flies off into deep space. When the table feels too small, open the Cosmos and the same
universe expands to fill your room.

Built for **Build with AI: PICO Space Program** (Native Spatial SDK track) with the PICO Spatial
SDK 6.3.4, Kotlin and Jetpack Compose. All content is procedural: no 3D model files, no textures,
and audio synthesised by a script.

---

## What makes it spatial

| Surface | Container | What it does |
|---|---|---|
| **Orrery** | Volumetric window (launcher) | The tabletop universe. Bodies are real 3D entities with PBR materials, glowing stars that light their planets, orbit trails, and a live trajectory preview while you aim. HUD, briefing and inspector panels float *inside* the volume as spatial attachments. |
| **Mission Control** | Planar window | Mission select with star ratings, objective details, simulation controls (time warp, trails, prediction, auto-orbit, sound), immersion controls, and the **Mission Copilot** panel. It sits beside the orrery and drives it live. |
| **Cosmos** | Stage, *Mixed* or *Full* | The same simulation at room scale (about 0.9 m per unit). Planets drift past at arm's length and can be grabbed directly. In Mixed mode the solar system floats in your real room through passthrough; in Full mode a procedural starfield and galactic band surround you. |

All three surfaces show **one shared simulation**. A planet you launch on the table is still
orbiting when you step into the Cosmos, and a toggle in Mission Control changes both views.

### Interaction
- **Pinch / trigger-grab a body and pull** to aim. A glowing line predicts the full N-body
  trajectory: cyan if it's safe, red if it's going to hit something. The HUD shows launch speed and
  whether the orbit will be bound.
- **Release** to launch. Speed and direction are the reverse of your pull.
- **Tap** any body to inspect its live orbital elements: speed, distance, eccentricity, period, and
  what it's orbiting.
- **Spatial audio:** launches, impacts and absorptions play from the position where they happen,
  over a looping ambient drone.

### Mission Copilot: one instrument, two operators
A human and an AI agent fly the same orrery. The Copilot panel in Mission Control is a chat with an
agent that **acts only through tools the app registers**: `describe_system`, `describe_current_view`,
`inspect_body`, `simulate_launch`, `search_launch_solutions`, `propose_launch`, `withdraw_proposal`,
`focus_body`, `set_time_scale` and `load_mission`.
- **The tool rail is live app state.** A tool lights up only while it is usable. For example,
  `propose_launch` needs a body on the pad, and `withdraw_proposal` needs a pending plan. The tool
  being called glows gold.
- **The agent proposes; you decide.** A plan appears as a **dotted gold ghost path** in the
  orrery, with an Accept/Reject card floating beside it and in Mission Control. The agent can't
  launch anything itself. Its turn ends once it proposes, so it never waits on you. Throwing the
  planet yourself replaces the plan.
- **Plans are verified, not guessed.** `search_launch_solutions` runs thousands of full N-body
  rollouts of the current system in parallel, prunes candidates analytically and hill-climbs from
  the closest misses. It returns the winners with their numbers (periapsis, apoapsis,
  eccentricity, time to win) and counts why the others were rejected: collision, escape, wrong
  band or too slow. Timed plans (for example "launch in 2.3 s" to catch a moving giant) fire on
  the exact physics step.
- **Time holds while the Copilot thinks.** The simulation pauses while it plans and while a plan
  is waiting, so the plan is still valid when you accept it.
- **Shared activity log.** Every change is tagged **You** or **Copilot**: missions loaded, bodies
  focused, plans proposed, accepted or rejected, throws and their fates. Ask "why did my last
  throw fail?" and the agent reads that history.

**Brains.** The default build is offline: an on-device planner drives the same tools with the
same rules. If a developer key is provided at build time (see *Build from source*), the Copilot
runs **Claude Opus 5.5** through the Anthropic Java SDK. It uses a manual tool loop with strict
tool schemas and server-side refusal fallbacks enabled.

### Missions
1. **First Orbit**: keep a planet in a stable orbit for 10 s.
2. **Goldilocks**: orbit entirely inside the habitable zone, shown as a green ring.
3. **Moonshot**: put a moon in orbit around a gas giant without the sun stealing it.
4. **Gravity Assist**: the probe is too weak to reach the beacon directly, so slingshot it around a
   giant.
5. **Binary Ballet**: find a stable circumbinary orbit around two dancing stars.
6. **Event Horizon**: feed a black hole three times.
7. **Sandbox**: spawn anything (stars, giants, black holes) and watch what happens.

Each mission gives up to 3 stars based on how few launches you needed. Best scores are saved.

---

## Install and test

**Requirements:** a PICO headset with spatial OS support, or the PICO emulator, plus `adb`.

```bash
adb install -r Orbitarium.apk     # or: pico-cli app install Orbitarium.apk
```

Launch **Orbitarium** from the app library.

### Testing walkthrough (about 3 minutes)
1. The **Orrery** volume opens with mission 1. Read the briefing and press **Begin mission**, or just grab
   the blue planet sitting on the launch pad ring in front of the star.
2. **Pinch the planet and pull it sideways** (left or right, not toward the star). Watch the cyan
   prediction line wrap around the star, then release. Hold the orbit for 10 s to win.
3. Press **Next mission**, or open **Mission Control** from the toolbar under the volume and pick
   any mission. Mission Control's toggles affect the orrery live.
4. In the toolbar, press **Immersive** (or in Mission Control press **In my room** or
   **Deep space**). The universe now fills the room. Grab planets directly, then press **Exit** on
   the floating HUD.
5. **Copilot:** load *Gravity Assist* in Mission Control and tap **Solve this mission with me** in
   the Copilot panel. Watch the tool rail light up as it calls tools. A dotted gold path appears
   in the orrery; pinch **Accept** and the probe flies it. Then throw something badly and ask
   **Why did my last throw fail?**
6. Try **Sandbox**: spawn a black hole next to the star. 🙂

Toolbar buttons: Pause/Play · Warp (0.25× to 4×) · Spawn palette · Reset · Mission Control ·
Immersive.

---

## Build from source

Requirements: JDK 17+ and Android SDK 35. The PICO maven repository is already configured in
`settings.gradle.kts`.

```bash
./gradlew :app:assembleRelease      # → app/build/outputs/apk/release/app-release.apk
./gradlew :app:testDebugUnitTest    # 48 JVM tests
python3 tools/gen_audio.py          # regenerate the synthesised sound effects (stdlib only)
```

The release build is signed with the local debug key so it can be sideloaded.

**Optional: Claude-powered Copilot.** Add `anthropic.apiKey=sk-ant-…` to `local.properties`
(git-ignored) and rebuild. Without a key, the app uses the offline planner. **Never distribute an
APK built with a key**, because anyone can extract it. For a public build, put a small server in
front of the API.

## Architecture

```
app/src/main/java/com/orbitarium/
├── Main.kt                      # Spatial scene graph: Orrery volume, Mission Control window, Cosmos stage
├── platform/                    # Application, launch activity, container ids
├── domain/                      # Pure Kotlin, no Android dependencies, fully unit-tested
│   ├── model/                   # Vec3, Body, BodyKind, SimEvent
│   ├── physics/                 # NBodySimulator (leapfrog KDK, softening, merges, prediction), OrbitMath
│   ├── mission/                 # Mission catalog, objectives, evaluator, star rating
│   └── copilot/                 # LaunchPlanner: parallel N-body rollout search + near-miss refinement
├── data/repository/             # Progress persistence (SharedPreferences / in-memory)
├── engine/                      # OrbitEngine (game rules, slingshot, proposals, activity log), OrbitRuntime + ECS tick system
├── copilot/                     # Tool registry, CopilotSession, OnDeviceBrain, ClaudeBrain (Anthropic SDK)
├── scene/                       # ECS rendering: bodies, trails (dynamic RawMesh line strips), VFX, starfield, spatial audio
└── ui/
    ├── universe/                # UniverseView: SpatialView + gestures + pinned attachments (shared by volume and stage)
    ├── orrery/  control/  cosmos/   # Screen / ViewModel / UiState+Event per feature
    └── theme/
```

- **One simulation, many views.** `OrbitEngine` runs on the main thread, ticked exactly once per
  frame by a registered ECS `System`. Each container's `OrbitSceneRenderer` pulls engine state and
  updates its own entity tree. The engine never touches the scene.
- **Physics:** a fixed-step (1/240 s) kick-drift-kick leapfrog integrator with Plummer softening.
  It conserves energy to within 1% over 10 orbits (tested). Collisions merge bodies and conserve
  momentum, and planets that grow heavy enough become gas giants. The aim preview integrates the
  *whole* system forward, so moving moons and binary stars are accounted for.
- **Unidirectional UI:** each screen has a `UiState` data class plus a sealed `Event` interface and
  a ViewModel, following PICO's recommended structure.
- **Solvability is tested.** `MissionSolvabilityTest` searches the real grab → pull → release input
  path for a launch that wins every campaign mission within the launch-speed limits. This caught an
  unwinnable mission during development (see `docs/AI_WORKFLOW.md`).
- **Copilot plans are tested in the live engine.** `CopilotTest` asks the planner to solve every
  mission. It then proposes and accepts the plan and plays the real engine forward to confirm that
  the mission completes.

## License
MIT. See [LICENSE](LICENSE).
