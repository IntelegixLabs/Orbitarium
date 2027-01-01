# Devpost submission kit

The deadline is **Feb 1, 2027, 12:00 PM PST**. Track: **Native Spatial SDK**.

## Checklist
- [ ] Test on a PICO headset or the PICO emulator. See "Calibration points" below.
- [ ] Build `./gradlew :app:assembleRelease`, then rename the APK to `Orbitarium.apk` and upload it.
- [ ] Record a demo video **under 3 minutes**, following the script below.
- [ ] Paste the testing instructions (README, "Testing walkthrough").
- [ ] Fill in the AI tools form (`docs/AI_WORKFLOW.md`).
- [ ] *Only if competing for Headset Project Prizes:* create a public GitHub repo.

## Calibration points to check on a device
These could not be verified without hardware. Each one is a single constant.

| What to check | Where to tune |
|---|---|
| Stage universe sits at a comfortable height and distance | `STAGE_CENTER` and `STAGE_MPU` in `ui/cosmos/CosmosScreen.kt` |
| Slingshot pull feels right (not too twitchy or sluggish) | `LAUNCH_GAIN` and `MAX_PULL` in `engine/OrbitEngine.kt`; `REFERENCE_PULL_MPU` in `ui/universe/UniverseView.kt` |
| Planets are lit well by their star | `lightScale` in `UniverseHolder.build`; 900 lm base in `scene/BodyView.kt` |
| Orbit trails and prediction lines render | `scene/PolyLine.kt` (RawMesh `LINE_STRIP`). If lines don't render, the game still works without them. |
| Panel sizes inside the volume | `Modifier.width(...)` values in `ui/orrery/components/*` |
| Simulation speed | `BASE_RATE` in `engine/OrbitEngine.kt` |

## Short description (≤ 200 chars)
> A tabletop solar system you can grab: slingshot planets into orbit with your hands, then expand
> the universe to fill your room.

## Project story

### Inspiration
Orbital mechanics is famously unintuitive: to catch up with something in orbit, you slow down.
Most people never get to *feel* it. Mixed reality lets you hold a solar system in your hands, so we
made gravity something you play with instead of read about.

### What it does
Orbitarium is an N-body gravity sandbox for PICO. A volumetric "orrery" sits on your table. Grab a
planet, pull it back like a slingshot, and release. A live prediction line shows the full
trajectory before you let go. Six missions teach real orbital mechanics: stable orbits, the
habitable zone, capturing moons, gravity assists, circumbinary orbits, and feeding a black hole.
A **Mission Copilot** flies alongside you: one instrument, two operators. It sees and changes the
simulation only through tools the app registers. It searches thousands of real N-body rollouts
for a winning throw, then draws the plan as a dotted gold ghost path. You pinch Accept or Reject;
it never launches on its own. Every action is tagged You or Copilot in a shared log.
A floating Mission Control window manages missions and simulation settings. With one tap, the same
universe expands into an immersive Stage: in Mixed mode the stars float in your real room, and in
Full mode you stand in deep space.

### How we built it
The app is written natively in Kotlin with the PICO Spatial SDK 6.3.4:
- Three spatial containers (a volume, a window and a Stage) share one simulation.
- A custom ECS `System` ticks the engine once per frame.
- Each container renders it through its own entity tree: PBR planets, emissive stars with point
  lights, additive glow halos, and accretion disks.
- Orbit trails and trajectory predictions use dynamic RawMesh line strips.
- Spatial drag gestures are converted from view pixels to metres for a physical slingshot.
- Compose attachments pin HUD panels inside the 3D scene.
- Object-based spatial audio plays at each impact.
- The Copilot is a tool registry over the live engine. Tool availability is derived from state,
  and each tool returns a summary plus the numbers behind it. Brains are swappable: an offline
  planner by default, or Claude Opus 5.5 via the Anthropic Java SDK with strict tools and
  human-in-the-loop proposals.

The physics engine is a fixed-step leapfrog integrator with softening, collisions and merging. It
is pure Kotlin and covered by 48 unit tests. Everything is procedural: there are no model files,
and the sounds come from a Python synthesis script.

The project was built with an AI coding agent grounded in PICO's agent skills, samples and SDK
sources (see "AI workflow").

### Challenges
- Making the slingshot feel physical at both table scale and room scale. Pull distance is
  normalised so the same gesture gives the same launch speed in either container.
- Keeping one simulation consistent across several containers while sound and rendering each
  belong to a specific container.
- Making agent plans *exact*. A gravity-assist plan only works if the launch happens on the
  exact physics step. Launch delays are quantised to whole 1/240 s steps in both planner and
  engine, and time holds while a plan waits for the player.
- Game design that respects physics. Our automated solvability test proved one mission was
  impossible: you can't capture a moon without dissipation. We redesigned it.

### What we learned
Spatial UI works best when panels live *inside* the scene, beside the thing they describe. Hard
physics also makes a great teacher when the feedback, the prediction line, is instant.

### What's next
- Hand-tracked "throw" velocity.
- Scene understanding so planets can orbit around real objects on your desk.
- Multiplayer orbital duels.
- A level editor.

## Demo video script (target 2:30)
| Time | Shot | Voice-over / caption |
|---|---|---|
| 0:00–0:10 | Orrery glowing on a real table (passthrough) | "This is Orbitarium: a solar system you can hold." |
| 0:10–0:35 | Grab the planet, pull back, prediction line curves; release; it orbits | "Grab a planet, pull it back, and gravity does the rest. The line shows exactly where it'll go." |
| 0:35–0:50 | A bad throw turns red, crashes into the star, flash and sound | "Get it wrong and the star wins." |
| 0:50–1:10 | Mission complete, stars awarded, Next mission; Goldilocks zone ring | "Six missions teach real orbital mechanics…" |
| 1:10–1:30 | Gravity Assist: probe swings around the giant and hits the beacon | "…like stealing a giant planet's momentum." |
| 1:30–1:45 | Mission Control window beside the volume; toggle time warp and trails live | "Mission Control lives in its own window and drives the simulation live." |
| 1:45–2:15 | Press Immersive, universe expands into the room; walk around the star and grab a planet at arm's length; switch to Deep space | "Then step inside. The same universe, now room-sized." |
| 2:15–2:30 | Sandbox: drop a black hole into the system, chaos | "Or just make chaos. Built natively with the PICO Spatial SDK and AI." |

If you have time, add a Copilot beat (about 20 s, after Gravity Assist): tap "Solve this mission
with me". Tools light up in the rail, a dotted gold path appears, you pinch Accept, and the probe
flies it. The log shows "Copilot: Proposed plan #1" and "You: Accepted plan #1".

## 3D explainer video
`dist/Orbitarium_Explainer.mp4` (2:35, 1280×720) is rendered by `tools/video/explainer.py`. It is
3D driven by a port of the app's physics engine. The table, planets and rings are **path-traced**
with [Mitsuba 3](https://www.mitsuba-renderer.org/) (`tools/video/pathtrace.py`, CPU only), lit by
the room photo, the Milky Way and the star itself. That gives real soft shadows, the Sun's glossy
light pool on the lacquered wood, and Saturn's shadow across its rings. On top of that:
- Real planet maps wrap the spheres: Earth with drifting clouds and night-side city lights,
  Mars, Saturn with its real ring texture, Uranus, Neptune, the Moon and the Sun.
- Space is a real 8K Milky Way panorama.
- The mixed-reality shots use a photographed living room, projected onto a floor and walls so it
  shifts correctly as the camera moves.
- A Doppler-beamed black hole, HDR bloom, filmic highlight roll-off, vignette, grain and subtle
  head-mounted camera sway complete the look. It has spoken narration, captions, the app's own sound effects, and a generated score.

The **Mission Copilot** scene shows the full human-in-the-loop flow. The tool rail lights up as
tools are called and greys them out as app state changes. Rejected candidate launches fan out in
red and grey, a counter tracks the search, and the dotted gold ghost plan is a dry run of the
exact launch. The human pinches Accept and the probe flies that same path to the beacon, while
the activity log tags each step You or Copilot.

- **Regenerate:** `python3 tools/video/fetch_assets.py` (once), `pip install mitsuba numpy pillow`
  (once), then `python3 tools/video/explainer.py [--voice am_michael] [--no-voice] [--spp 32]`.
  A full path-traced render takes about 2 to 3 hours on a laptop CPU; traced frames are cached by
  content hash in `$TMPDIR/orbitarium_pt`. `--no-pathtrace` falls back to the fast numpy renderer.
- **Credits (video only; the app itself stays fully procedural):** planet and Milky Way maps from
  [Solar System Scope](https://www.solarsystemscope.com/textures/), CC BY 4.0, based on NASA
  imagery. Room panorama "Lebombo" and table texture "Wood Table 001" from [Poly Haven](https://polyhaven.com), CC0. The
  assets are downloaded into `~/.cache/orbitarium-assets` and are not committed.
- **Narration:** Kokoro-82M, an offline neural TTS run by `tools/video/tts_kokoro.py`. No text
  leaves the machine. One-time setup:
  ```
  python3 -m venv ~/.cache/tts-venv
  ~/.cache/tts-venv/bin/pip install kokoro-onnx soundfile
  mkdir -p ~/.cache/kokoro && cd ~/.cache/kokoro
  curl -LO https://github.com/thewh1teagle/kokoro-onnx/releases/download/model-files-v1.0/kokoro-v1.0.onnx
  curl -LO https://github.com/thewh1teagle/kokoro-onnx/releases/download/model-files-v1.0/voices-v1.0.bin
  ```
  Without it, the script renders captions and music only. `tools/video/add_voiceover.py` is an
  alternative that uses macOS `say`.
- **Captions:** `dist/Orbitarium_Explainer.srt`.
- This video explains the project. The hackathon also asks for a demo *running on PICO or the
  emulator*, so use this as an intro or B-roll alongside real headset footage.
