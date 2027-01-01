package com.orbitarium.engine

import com.orbitarium.data.repository.InMemoryProgressRepository
import com.orbitarium.data.repository.ProgressRepository
import com.orbitarium.domain.copilot.LaunchPlanner
import com.orbitarium.domain.copilot.LaunchSpec
import com.orbitarium.domain.mission.Mission
import com.orbitarium.domain.mission.MissionCatalog
import com.orbitarium.domain.mission.MissionEvaluator
import com.orbitarium.domain.mission.MissionProgress
import com.orbitarium.domain.mission.MissionStatus
import com.orbitarium.domain.model.Body
import com.orbitarium.domain.model.BodyKind
import com.orbitarium.domain.model.SimEvent
import com.orbitarium.domain.model.Vec3
import com.orbitarium.domain.physics.NBodySimulator
import com.orbitarium.domain.physics.OrbitMath
import com.orbitarium.domain.physics.PredictedPath
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The single source of truth for the Orbitarium universe.
 *
 * One engine instance is shared by every container (the tabletop volume, the Mission Control
 * window and the immersive Stage) so they always show the same universe. All methods must be
 * called on the main thread: the ECS update loop and Compose callbacks both run there.
 *
 * Renderers *pull* state every frame ([simulator], [aim], [frameEvents]) instead of being pushed
 * updates, which keeps the per-frame path allocation-light and free of Compose recomposition.
 */
class OrbitEngine(
    private var repository: ProgressRepository = InMemoryProgressRepository(),
    private val random: Random = Random.Default,
) {
    val simulator = NBodySimulator()

    private var evaluator = MissionEvaluator(MissionCatalog.firstOrbit)
    private val playerBodies = LinkedHashSet<Int>()
    private var padBodyId: Int? = null
    private var respawnTimer = -1.0
    private var publishTimer = 0.0
    private var toastCounter = 0L
    private var previewTimer = 0.0
    private var lastProgress = MissionProgress()
    private var proposalCounter = 0
    private var activityCounter = 0L
    private var scheduledLaunch: Pair<Double, Vec3>? = null

    /**
     * Time freezes while the copilot is planning and while its proposal awaits the player, so the
     * universe the plan was computed for is exactly the one it will fly in.
     */
    var copilotHold = false
        private set

    /** Copilot launch proposal awaiting the player's decision (rendered as a dotted ghost path). */
    var proposal: Proposal? = null
        private set

    /** The most recent launch from the pad and, once known, what happened to it. */
    var lastLaunch: LaunchRecord? = null
        private set

    /** Body currently waiting on the launch pad, if any. */
    val padBody: Body?
        get() = padBodyId?.let { simulator.find(it) }

    private val _state = MutableStateFlow(EngineState())
    val state: StateFlow<EngineState> = _state.asStateFlow()

    /** Events produced during the most recent [tick]; renderers consume them for VFX/audio. */
    var frameEvents: List<SimEvent> = emptyList()
        private set

    /** Current slingshot aim, or null when the user is not aiming. */
    var aim: Aim? = null
        private set

    var selectedId: Int? = null
        private set

    val mission: Mission
        get() = evaluator.mission

    private val settings: SimSettings
        get() = _state.value.settings

    fun attachRepository(repo: ProgressRepository) {
        repository = repo
        _state.value = _state.value.copy(bestStars = repo.loadBestStars())
    }

    // ---------------------------------------------------------------------------------------------
    // Frame loop
    // ---------------------------------------------------------------------------------------------

    /** Advances the universe by [realDt] wall-clock seconds. */
    fun tick(realDt: Double) {
        val dt = realDt.coerceIn(0.0, 0.1)
        val simDt = if (settings.paused || copilotHold) 0.0 else dt * BASE_RATE * settings.timeScale
        advanceWithScheduledLaunch(simDt)
        val events = simulator.drainEvents()
        frameEvents = events
        handleEvents(events)

        if (_state.value.progress.status != MissionStatus.BRIEFING) {
            val p = evaluator.update(simulator, simDt, events)
            if (p.status == MissionStatus.COMPLETE && lastProgress.status != MissionStatus.COMPLETE) {
                onMissionComplete(p)
            }
            lastProgress = p
        }

        updateAimPreview(dt)
        tickRespawn(dt)

        publishTimer -= dt
        if (publishTimer <= 0.0 || events.isNotEmpty()) {
            publishTimer = PUBLISH_INTERVAL
            publish()
        }
    }

    /** Advances the simulator, firing an accepted timed plan at exactly its scheduled instant. */
    private fun advanceWithScheduledLaunch(simDt: Double) {
        if (simDt <= 0.0) return
        val (at, v) = scheduledLaunch ?: run {
            simulator.advance(simDt)
            return
        }
        val end = simulator.time + simDt
        if (end + 1e-9 < at) {
            simulator.advance(simDt)
            return
        }
        // Step precisely up to the launch instant, launch, then continue with the rest of the frame.
        while (at - simulator.time > 1e-9) simulator.advance(minOf(at - simulator.time, simDt))
        scheduledLaunch = null
        launchPad(v, Actor.AGENT, "Launch window reached: fired the accepted plan")
        val rest = end - simulator.time
        if (rest > 0.0) simulator.advance(rest)
    }

    private fun handleEvents(events: List<SimEvent>) {
        for (e in events) {
            when (e) {
                is SimEvent.Escaped -> {
                    noteFate(e.bodyId, "drifted out of the system")
                    if (playerBodies.remove(e.bodyId)) {
                        toast("${e.kind.displayName} drifted into deep space. Try a gentler pull.", Toast.Tone.WARNING)
                    }
                    if (selectedId == e.bodyId) selectedId = null
                }
                is SimEvent.Merged -> {
                    noteFate(e.absorbedId, "merged into the ${e.survivorKind.displayName.lowercase()}")
                    playerBodies.remove(e.absorbedId)
                    if (selectedId == e.absorbedId) selectedId = e.survivorId
                    val msg =
                        when (e.survivorKind) {
                            BodyKind.BLACK_HOLE -> "${e.absorbedKind.displayName} crossed the event horizon."
                            BodyKind.STAR -> "${e.absorbedKind.displayName} burned up in the star."
                            else -> "Impact! ${e.absorbedKind.displayName} merged into a ${e.survivorKind.displayName.lowercase()}."
                        }
                    toast(msg, if (e.survivorKind == BodyKind.BLACK_HOLE) Toast.Tone.SUCCESS else Toast.Tone.INFO)
                }
                is SimEvent.BeaconReached -> Unit
                else -> Unit
            }
        }
    }

    private fun noteFate(bodyId: Int, fate: String) {
        val l = lastLaunch ?: return
        if (l.bodyId == bodyId && l.fate == null) {
            lastLaunch = l.copy(fate = fate, fateTime = simulator.time - l.simTime)
        }
    }

    private fun onMissionComplete(p: MissionProgress) {
        repository.saveStars(mission.id, p.stars)
        _state.value = _state.value.copy(bestStars = repository.loadBestStars())
        toast("Mission complete! " + "★".repeat(p.stars) + "☆".repeat(3 - p.stars), Toast.Tone.SUCCESS)
        respawnTimer = -1.0
    }

    private fun tickRespawn(dt: Double) {
        if (respawnTimer < 0.0) return
        respawnTimer -= dt
        if (respawnTimer <= 0.0) {
            respawnTimer = -1.0
            val kind = mission.starterKind ?: return
            if (padBodyId == null && !evaluator.completed) spawn(kind)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Missions
    // ---------------------------------------------------------------------------------------------

    fun loadMission(id: String, actor: Actor = Actor.HUMAN) {
        val m = MissionCatalog.byId(id)
        proposal = null
        scheduledLaunch = null
        lastLaunch = null
        copilotHold = false
        simulator.clear()
        playerBodies.clear()
        padBodyId = null
        aim = null
        selectedId = null
        respawnTimer = -1.0
        m.setup(simulator)
        simulator.drainEvents()
        evaluator = MissionEvaluator(m)
        lastProgress = MissionProgress(status = MissionStatus.BRIEFING)
        m.starterKind?.let { spawn(it, announce = false) }
        log(actor, "Loaded mission ${m.number}: ${m.title}")
        _state.value = _state.value.copy(mission = m, progress = lastProgress, selected = null, aiming = null)
        publish()
    }

    /** Dismisses the briefing card and starts evaluating the objective. */
    fun startMission() {
        if (_state.value.progress.status == MissionStatus.BRIEFING) {
            lastProgress = MissionProgress(status = MissionStatus.ACTIVE, detail = mission.objective.summary)
            _state.value = _state.value.copy(progress = lastProgress)
        }
    }

    fun restartMission() = loadMission(mission.id)

    fun nextMission() {
        val idx = MissionCatalog.all.indexOf(mission)
        loadMission(MissionCatalog.all[(idx + 1) % MissionCatalog.all.size].id)
    }

    // ---------------------------------------------------------------------------------------------
    // Player actions
    // ---------------------------------------------------------------------------------------------

    /**
     * Spawns a body of [kind]. With auto-orbit enabled (sandbox) it appears on a circular orbit;
     * otherwise it waits on the launch pad for the player to slingshot it.
     */
    fun spawn(kind: BodyKind, announce: Boolean = true): Int {
        trimPlayerBodies()
        val body: Body
        if (settings.autoOrbit && mission.isSandbox) {
            val anchor = heaviestBody()
            val r = 0.3 + random.nextDouble() * 0.8
            val a = random.nextDouble() * Math.PI * 2
            val pos = (anchor?.position ?: Vec3.ZERO) + Vec3(cos(a) * r, (random.nextDouble() - 0.5) * 0.06, sin(a) * r)
            val vel = anchor?.let { simulator.circularVelocity(pos, it) } ?: Vec3.ZERO
            body = simulator.addBody(kind, pos, vel)
        } else {
            padBodyId?.let { simulator.remove(it); playerBodies.remove(it) }
            body = simulator.addBody(kind, mission.launchPad, Vec3.ZERO)
            body.held = true
            body.inert = true
            padBodyId = body.id
        }
        playerBodies += body.id
        if (announce) publish()
        return body.id
    }

    private fun trimPlayerBodies() {
        while (playerBodies.size >= MAX_PLAYER_BODIES) {
            val oldest = playerBodies.first()
            playerBodies.remove(oldest)
            if (oldest != padBodyId) simulator.remove(oldest)
        }
    }

    private fun heaviestBody(): Body? = simulator.bodies.filter { !it.massless }.maxByOrNull { it.mass }

    /** Whether the user may grab [bodyId] for a slingshot. */
    fun canGrab(bodyId: Int): Boolean {
        val b = simulator.find(bodyId) ?: return false
        if (b.kind == BodyKind.BEACON) return false
        return bodyId in playerBodies || (mission.isSandbox && !b.fixed)
    }

    fun beginAim(bodyId: Int): Boolean {
        if (!canGrab(bodyId)) return false
        val b = simulator.find(bodyId) ?: return false
        b.held = true
        b.velocity = Vec3.ZERO
        aim = Aim(bodyId, b.position, Vec3.ZERO, Vec3.ZERO, null)
        previewTimer = 0.0
        selectedId = bodyId
        startMission()
        publish()
        return true
    }

    /**
     * Updates the slingshot pull. [handOffset] is the hand displacement since the grab, in
     * simulation units; the body launches in the opposite direction.
     */
    fun updateAim(handOffset: Vec3) {
        val a = aim ?: return
        val b = simulator.find(a.bodyId) ?: run { aim = null; return }
        val pull = NBodySimulator.clampSpeed(handOffset, MAX_PULL)
        val v = NBodySimulator.clampSpeed(-pull * LAUNCH_GAIN, maxLaunchSpeed(b.kind))
        aim = a.copy(pull = pull, velocity = v)
    }

    fun endAim(launch: Boolean = true) {
        val a = aim ?: return
        aim = null
        val b = simulator.find(a.bodyId) ?: return
        if (launch && a.pull.length() > MIN_PULL) {
            if (a.bodyId == padBodyId) {
                proposal?.let { p ->
                    proposal = null
                    log(Actor.HUMAN, "Threw it themselves instead of plan #${p.id}")
                }
                copilotHold = false
                launchPad(a.velocity, Actor.HUMAN, String.format(java.util.Locale.US, "Slingshot %s at speed %.2f", b.kind.displayName, a.velocity.length()))
            } else {
                simulator.launch(a.bodyId, a.velocity)
                evaluator.onLaunch()
                log(Actor.HUMAN, String.format(java.util.Locale.US, "Threw %s at speed %.2f", b.name, a.velocity.length()))
            }
        } else if (a.bodyId != padBodyId) {
            // Released without a meaningful pull: let it continue from rest at its position.
            b.held = false
        }
        publish()
    }

    private fun updateAimPreview(dt: Double) {
        val a = aim ?: return
        previewTimer -= dt
        if (previewTimer > 0.0 || !settings.showPrediction) return
        previewTimer = PREVIEW_INTERVAL
        val path =
            if (a.pull.length() > MIN_PULL) {
                simulator.predictPath(a.origin, a.velocity, ignoreId = a.bodyId)
            } else {
                null
            }
        aim = a.copy(path = path)
    }

    fun select(bodyId: Int?, actor: Actor = Actor.HUMAN) {
        selectedId = if (actor == Actor.AGENT) bodyId else if (selectedId == bodyId) null else bodyId
        selectedId?.let { id -> simulator.find(id)?.let { log(actor, "Focused on ${it.name}") } }
        publish()
    }

    // ---------------------------------------------------------------------------------------------
    // Copilot: proposals the player accepts or rejects, and a shared activity log
    // ---------------------------------------------------------------------------------------------

    /** Releases the pad body with [velocity]. Shared by the player's slingshot and accepted proposals. */
    private fun launchPad(velocity: Vec3, actor: Actor, note: String) {
        val id = padBodyId ?: return
        val b = simulator.find(id) ?: return
        val v = NBodySimulator.clampSpeed(velocity, maxLaunchSpeed(b.kind))
        startMission()
        simulator.launch(id, v)
        evaluator.onLaunch()
        padBodyId = null
        respawnTimer = RESPAWN_DELAY
        lastLaunch = LaunchRecord(id, b.kind, b.position, v, simulator.time, actor, null, 0.0)
        log(actor, note)
        publish()
    }

    /** Shows [spec] as a ghost trajectory and waits for the player. Returns null if nothing is on the pad. */
    fun proposeLaunch(spec: LaunchSpec, rationale: String, verdict: String): Proposal? {
        val pad = padBody ?: return null
        val path = simulator.predictPath(pad.position, spec.velocity, ignoreId = pad.id, steps = 420)
        val p = Proposal(++proposalCounter, pad.id, spec, rationale, verdict, path)
        proposal = p
        log(Actor.AGENT, "Proposed plan #${p.id}: ${spec.describe()}")
        publish()
        return p
    }

    /** The player (or, when explicitly asked, the agent) commits the pending plan. */
    fun setCopilotHold(on: Boolean) {
        if (copilotHold == on) return
        copilotHold = on
        publish()
    }

    fun acceptProposal(actor: Actor = Actor.HUMAN): Boolean {
        val p = proposal ?: return false
        proposal = null
        copilotHold = false
        if (padBodyId != p.padBodyId) {
            log(actor, "Plan #${p.id} expired: the pad body changed")
            publish()
            return false
        }
        if (p.spec.delay > 0.0) {
            val steps = LaunchPlanner.delaySteps(p.spec.delay, simulator.fixedStep)
            scheduledLaunch = simulator.time + steps * simulator.fixedStep to p.spec.velocity
            startMission()
            log(actor, String.format(java.util.Locale.US, "Accepted plan #%d: launching in %.1f s", p.id, p.spec.delay))
            publish()
        } else {
            launchPad(p.spec.velocity, actor, "Accepted plan #${p.id}: launched")
        }
        return true
    }

    fun rejectProposal(actor: Actor = Actor.HUMAN): Boolean {
        val p = proposal ?: return false
        proposal = null
        copilotHold = false
        log(actor, if (actor == Actor.HUMAN) "Rejected plan #${p.id}" else "Withdrew plan #${p.id}")
        publish()
        return true
    }

    /** Records an action in the shared log; every entry says whether the human or the agent did it. */
    fun log(actor: Actor, text: String) {
        val entry = Activity(++activityCounter, actor, text, simulator.time)
        _state.value = _state.value.copy(activity = (_state.value.activity + entry).takeLast(MAX_ACTIVITY))
    }

    fun clearPlayerBodies() {
        playerBodies.toList().forEach { simulator.remove(it) }
        playerBodies.clear()
        padBodyId = null
        mission.starterKind?.let { spawn(it) }
    }

    // ---------------------------------------------------------------------------------------------
    // Settings
    // ---------------------------------------------------------------------------------------------

    fun updateSettings(transform: (SimSettings) -> SimSettings) {
        _state.value = _state.value.copy(settings = transform(settings))
    }

    fun setImmersive(immersive: Boolean) {
        _state.value = _state.value.copy(immersive = immersive)
    }

    fun dismissToast(id: Long) {
        if (_state.value.toast?.id == id) _state.value = _state.value.copy(toast = null)
    }

    private fun toast(message: String, tone: Toast.Tone) {
        _state.value = _state.value.copy(toast = Toast(++toastCounter, message, tone))
    }

    // ---------------------------------------------------------------------------------------------
    // Publishing
    // ---------------------------------------------------------------------------------------------

    private fun publish() {
        val sel = selectedId?.let { simulator.find(it) }
        if (selectedId != null && sel == null) selectedId = null
        val aimInfo =
            aim?.let { a ->
                val b = simulator.find(a.bodyId)
                val bound =
                    b?.let {
                        val parent = simulator.bodies.filter { p -> p.id != it.id && !p.massless }.maxByOrNull { p -> p.mass }
                        parent?.let { p ->
                            OrbitMath.elements(simulator.g * p.mass, a.origin - p.position, a.velocity - p.velocity, p.id).bound
                        }
                    } ?: false
                AimInfo(a.bodyId, a.velocity.length(), a.path?.collides == true, bound)
            }
        _state.value =
            _state.value.copy(
                progress = if (_state.value.progress.status == MissionStatus.BRIEFING) _state.value.progress else lastProgress,
                bodyCount = simulator.bodies.size,
                selected = sel?.let { describe(it) },
                aiming = aimInfo,
                simTime = simulator.time,
                proposal = proposal?.let { ProposalInfo(it.id, it.spec, it.rationale, it.verdict) },
                copilotHold = copilotHold,
                pendingLaunchIn = scheduledLaunch?.let { (at, _) -> (at - simulator.time).coerceAtLeast(0.0) },
            )
    }

    private fun describe(b: Body): SelectedBody {
        val o = if (b.fixed) null else simulator.orbitOf(b)
        val parent = o?.let { simulator.find(it.parentId) }
        return SelectedBody(
            id = b.id,
            name = b.name,
            kind = b.kind,
            mass = b.mass,
            speed = b.velocity.length(),
            distance = o?.distance ?: b.position.length(),
            parentName = parent?.name,
            bound = o?.bound ?: false,
            eccentricity = o?.eccentricity ?: 0.0,
            period = (o?.period ?: Double.POSITIVE_INFINITY) / BASE_RATE,
        )
    }

    data class Proposal(
        val id: Int,
        val padBodyId: Int,
        val spec: LaunchSpec,
        val rationale: String,
        val verdict: String,
        val path: PredictedPath,
    )

    data class LaunchRecord(
        val bodyId: Int,
        val kind: BodyKind,
        val origin: Vec3,
        val velocity: Vec3,
        val simTime: Double,
        val actor: Actor,
        val fate: String?,
        val fateTime: Double,
    )

    /** Slingshot aim. [origin] is where the body is held; [pull] is the hand offset. */
    data class Aim(
        val bodyId: Int,
        val origin: Vec3,
        val pull: Vec3,
        val velocity: Vec3,
        val path: PredictedPath?,
    )

    companion object {
        /** Simulation seconds per real second at time scale 1. */
        const val BASE_RATE = 0.45
        const val LAUNCH_GAIN = 4.2
        const val MAX_PULL = 0.55
        const val MIN_PULL = 0.025
        const val PUBLISH_INTERVAL = 0.1
        const val PREVIEW_INTERVAL = 1.0 / 20.0
        const val RESPAWN_DELAY = 1.2
        const val MAX_PLAYER_BODIES = 8
        const val MAX_ACTIVITY = 40

        fun maxLaunchSpeed(kind: BodyKind): Double = LaunchPlanner.maxSpeed(kind)
    }
}
