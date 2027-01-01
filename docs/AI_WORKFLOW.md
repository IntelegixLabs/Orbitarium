# AI workflow

Orbitarium was built with an AI coding agent (Claude, running in a Claude Code–based CLI) working
from the PICO developer resources. This document describes the workflow for the hackathon's
"AI tools used" form and the technical-implementation judging criterion.

## Tools
| Tool | Used for |
|---|---|
| Claude (coding agent in the terminal) | Design, all Kotlin code, tests, build fixes, docs, explainer video |
| Claude Opus 5.5 via Anthropic Java SDK (optional, in-app) | Mission Copilot brain when a developer key is configured; offline planner otherwise |
| PICO Intelligent Plugins (`pico-spatial-agentic-tools` skills: `spatial-sdk-guideline`, app reference) | Ground truth for SDK patterns and PICO's recommended app architecture |
| PICO Spatial SDK `-sources.jar` files | API verification: the agent read the real signatures instead of guessing |
| `@picoxr/pico-cli` | Device/emulator install and run workflow |
| PICO official samples (Physics, SpatialAudio, SpatialUI) | Manifest metadata, Gradle setup, container and gesture patterns |

## Process
1. **Research.** The agent read the hackathon rules and judging criteria, then studied the PICO
   agent skills, the official samples, and the SDK source jars. Examples: the RawMesh dynamic-buffer
   API for trails, `convertPosition` for pixel-to-metre conversion in gestures, and Stage and
   navigator semantics.
2. **Design for the judging criteria.** It chose a concept that uses every spatial surface: a
   volumetric window, a planar window, a Mixed/Full Stage, hand/controller grab gestures, and
   spatial audio. It also chose procedural content, so the project builds without the Spatial
   Editor GUI.
3. **Pure domain first.** Physics, orbital mechanics and mission logic are plain Kotlin with no
   Android dependencies. That lets the agent verify behaviour with fast JVM tests before any
   headset is involved.
4. **Verify with tests, not vibes.** 48 unit tests cover energy conservation, momentum-conserving
   merges, prediction accuracy, orbital elements, mission evaluation, engine input handling and
   ViewModels. They include a **brute-force solvability search** that plays every mission through
   the real slingshot input path.
5. **Fix what the tests reveal.** The solvability search showed that the original *Moonshot*
   mission was **physically impossible**: the moon started about 1 unit from the giant but had to
   reach an apoapsis of 0.3 or less. Without dissipation that capture can't happen, and the
   giant's Hill sphere was only about 0.13. The agent redesigned the mission: Jove anchors the
   system and a dim, distant sun adds a tidal challenge. A solution is now verified by the test.
6. **Build in a constrained environment.** The agent set up the Android SDK and Gradle behind an
   authenticated corporate proxy and caught deprecated APIs. It also replaced an arm64-only ABI
   filter after confirming that the SDK ships no native code, which makes the APK install on
   x86_64 emulator images too.

7. **Add a human-in-the-loop agent, then prove its plans.** Inspired by the "one instrument, two
   operators" idea, the agent added a Mission Copilot whose only powers are app-registered tools.
   A test plays every planner solution through the live engine. That exposed three real bugs,
   each fixed and covered by tests:
   - A body waiting on the pad still pulled on its neighbours, so pad bodies are now inert until
     launch.
   - Goldilocks couldn't be won in one throw from its pad, so the pad was moved inside the zone.
   - Gravity-assist timing drifted by part of a step, so launches are now quantised to exact
     physics steps.

## Human role
The human owner set the goal, reviewed the concept, tested on the headset or emulator, recorded
the demo, and submitted.
