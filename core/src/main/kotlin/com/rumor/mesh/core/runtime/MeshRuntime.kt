package com.rumor.mesh.core.runtime

import com.rumor.mesh.core.data.ContactRepository
import com.rumor.mesh.core.data.MessageRepository
import com.rumor.mesh.core.identity.IdentityProvider
import com.rumor.mesh.core.logging.RumorLog
import com.rumor.mesh.core.model.MessageType
import com.rumor.mesh.core.model.UserMode
import com.rumor.mesh.core.protocol.GossipEngine
import com.rumor.mesh.core.protocol.PeerExchangeResult
import com.rumor.mesh.core.routing.BackboneRealizer
import com.rumor.mesh.core.routing.MeshViewTracker
import com.rumor.mesh.core.routing.PersistenceCoordinator
import com.rumor.mesh.core.time.HlcTimestamp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Where the HLC clock state survives process restart. Android backs this with
 * SharedPreferences; the :node host with a file. Restore is a max-merge inside
 * HlcClock — never moves the clock backward — so a lossy store is safe.
 */
interface HlcStore {
    fun load(): HlcTimestamp
    fun save(ts: HlcTimestamp)
}

/**
 * O130(e): coalesce HLC persistence. `HlcClock.onAdvance` fires once per composed
 * AND once per ingested message, so a partition-heal burst would queue hundreds
 * of SharedPreferences/file commits back-to-back. The clock value is monotonic,
 * so only the latest matters — persist at most once per [intervalMs] with a
 * trailing write so the final value always lands. Losing counter increments
 * within one wall-ms on a hard process kill is harmless: restore is a max-merge
 * and equal stamps tiebreak by message id, so causality (the HLC guarantee) is
 * intact; only strict counter monotonicity is weakened, which is display-order.
 * [flushNow] forces a synchronous final write on a clean stop.
 */
class DebouncedHlcStore(
    private val delegate: HlcStore,
    private val scope: CoroutineScope,
    private val intervalMs: Long = 1000L,
) : HlcStore, kotlinx.atomicfu.locks.SynchronizedObject() {
    private var pending: HlcTimestamp? = null
    private var scheduled = false

    override fun load(): HlcTimestamp = delegate.load()

    override fun save(ts: HlcTimestamp) {
        val schedule = kotlinx.atomicfu.locks.synchronized(this) {
            pending = ts
            if (!scheduled && scope.isActive) { scheduled = true; true } else false
        }
        // No timer will fire in a dead scope, and one cancelled before dispatch
        // never ran even a finally, leaving `scheduled` set: write through.
        if (!scope.isActive) { flushNow(); return }
        if (!schedule) return
        scope.launch {
            delay(intervalMs)
            kotlinx.atomicfu.locks.synchronized(this@DebouncedHlcStore) { scheduled = false }
            flushNow()
        }
    }

    /**
     * Persist the latest pending value immediately (clean-shutdown path). The
     * write happens under the lock so the timer and a flush cannot land out of
     * order and leave the older value on disk.
     */
    fun flushNow() = kotlinx.atomicfu.locks.synchronized(this) {
        pending?.let { delegate.save(it) }
        pending = null
    }
}

/**
 * Host-agnostic mesh orchestration (O106): the engine↔transport wiring that
 * used to live inline in the Android `MeshService.startMesh()`. A host —
 * MeshService, the :node desktop `main()`, a future systemd unit — constructs
 * this with its platform edges as lambdas and calls [start]; transports stay
 * host-owned and feed [onExchange].
 *
 * Not wired through DI: like PersistenceCoordinator before it, construction
 * needs the unlocked identity, so hosts build it at mesh-start time.
 */
class MeshRuntime(
    private val gossipEngine: GossipEngine,
    private val identityProvider: IdentityProvider,
    private val contactRepo: ContactRepository,
    private val messageRepo: MessageRepository,
    private val meshView: MeshViewTracker,
    private val transferSender: com.rumor.mesh.core.transfer.TransferSender,
    private val modeProvider: () -> UserMode,
    /** Mode envelope's beacon interval; null falls back to the MOBILE floor. */
    private val beaconIntervalMsProvider: () -> Long? = { null },
    private val hlcStore: HlcStore? = null,
    /** Downstream consumer of verified inbound messages (`:node`: its log). */
    private val incomingSink: suspend (com.rumor.mesh.core.model.RumorMessage) -> Unit = {},
    /**
     * O98 Phase 3b: realize the held backbone as radio state. Android hands
     * this to WifiDirectTransport.applyBackboneRole; a LAN-only host leaves it
     * a no-op (there is no P2P group to realize).
     */
    private val backboneRealizer: (BackboneRealizer.Role) -> Unit = {},
) {
    private val TAG = "MeshRuntime"

    /**
     * O98 Phase 3 coordinator (brain). Built at [start] from the unlocked
     * identity; drives the backbone plan the transport's isPriorityPeer gate
     * consults. Null until the runtime is running.
     */
    @Volatile var coordinator: PersistenceCoordinator? = null
        private set

    /** O130(e): the debounce wrapper, so [stop] can force a final HLC write. */
    @Volatile private var debouncedHlc: DebouncedHlcStore? = null

    /** Parent of every loop [start] launches; non-null while running. */
    private var running: Job? = null
    private val lifecycle = Any()

    /**
     * False iff identity was locked — host should retry after unlock. A second
     * call while running does nothing: every loop and the incoming sink would
     * otherwise run twice. The loops are children of [hostScope] but are owned
     * here, so [stop] ends them even when the host scope lives on (Android's
     * service scope outlives a mesh stop).
     */
    fun start(hostScope: CoroutineScope): Boolean {
        val identity = identityProvider.identity.value ?: return false
        val job = synchronized(lifecycle) {
            if (running?.isActive == true) return true
            SupervisorJob(hostScope.coroutineContext[Job]).also { running = it }
        }
        val scope = CoroutineScope(hostScope.coroutineContext + job)

        // O92: rehydrate the volatile scheduler + dedup filter from the durable
        // store so a restarted host actually offers its buffered messages on the
        // next exchange (otherwise: "0 sent, 0 received" with a full repo).
        scope.launch { gossipEngine.reseedFromStore() }

        // Invariant: a node's own identity is never a contact. An older build
        // could persist one when a self-authored message echoed back through a
        // relay and hit MessageStore.ingest → ensureContact(self) (the receive
        // path now drops self-authored echoes before ingest). Purge any such row
        // on every start so existing installs self-heal and the invariant holds.
        scope.launch { contactRepo.delete(identity.userId) }

        // SELF_PRESENCE is ephemeral (verified, dedup-known, tracker-fed, never
        // archived) as of the echo-loop fix, but builds ≤0.6.1 persisted every
        // received beacon — stores grew 99% beacons, tripping the RBSR gate and
        // re-shipping the same diff forever. Purge the accumulated rows on every
        // start; re-received ids from unflashed peers no longer persist.
        scope.launch { messageRepo.deleteByType(MessageType.SELF_PRESENCE) }

        // O98 Phase 3: the coordinator turns inbound SELF_PRESENCE beacons (fed
        // into meshView by the engine) into a stable backbone plan. Its
        // backbonePeers set gates which links the transport holds persistent.
        val c = PersistenceCoordinator(
            selfId = identity.userId,
            meshView = meshView,
            selfMode = modeProvider,
        )
        coordinator = c

        // ── Wire gossip engine output → host sink ────────────────────────────
        scope.launch {
            gossipEngine.incomingMessages.collect { msg -> incomingSink(msg) }
        }

        // O95: HLC state must survive restart — a behind-clock node would
        // otherwise compose below its own pre-restart stamps. Restore is a
        // max-merge (never moves the clock backward); every advance persists.
        hlcStore?.let { store ->
            // O130(e): debounce persistence so a partition-heal burst doesn't
            // queue hundreds of commits. Held for flushNow() on stop().
            val debounced = DebouncedHlcStore(store, scope)
            debouncedHlc = debounced
            gossipEngine.hlc.restore(debounced.load())
            gossipEngine.hlc.onAdvance = { ts -> debounced.save(ts) }
        }

        // O124: answer a pulse from an unknown-or-stale peer with our own
        // (engine-gated per-peer cooldown; see PresenceReplyGate).
        gossipEngine.presencePulse = { pulseNow() }

        // ── O98: SELF_PRESENCE beacon loop ───────────────────────────────────
        // Advertise our mode + recent-exchange adjacency so every node's view can
        // span us into the backbone. See MOBILE_BEACON_FLOOR_MS for why MOBILE
        // still beacons here despite the null envelope interval.
        scope.launch {
            while (isActive) {
                pulseNow()
                delay(beaconIntervalMsProvider() ?: MOBILE_BEACON_FLOOR_MS)
            }
        }

        // ── O120: state-hygiene loop ─────────────────────────────────────────
        // Breadcrumbs, routes/neighbors, and online-status all accrete without
        // this; their prunes existed for months with zero callers.
        scope.launch {
            while (isActive) {
                delay(PRUNE_INTERVAL_MS)
                gossipEngine.pruneMaintenance()
                // Storage-backed, so it can throw; an escape would end this loop for good.
                try {
                    transferSender.pruneMaintenance()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    RumorLog.w(TAG, "Transfer prune failed: ${e.message}")
                }
            }
        }

        // Presence ages by elapsed time alone: without this a vanished peer
        // stayed ONLINE until some unrelated contact forced a recompute.
        scope.launch {
            while (isActive) {
                delay(PRESENCE_REFRESH_MS)
                gossipEngine.refreshPresence()
            }
        }

        // ── O98: backbone recompute loop ─────────────────────────────────────
        // Fold the assembled view through planner + reconciler on a fixed tick.
        // Logs every change so the coordinator-free convergence is observable
        // during multi-device testing.
        scope.launch {
            while (isActive) {
                delay(BACKBONE_RECOMPUTE_INTERVAL_MS)
                val s = c.recompute()
                if (s.changed || s.backbonePeers.isNotEmpty()) {
                    RumorLog.i(
                        TAG,
                        "O98 backbone: view=${s.viewNodes}n/${s.viewEdges}e planned=${s.plannedLinks} " +
                            "held=${s.heldLinks} peers=${s.backbonePeers.map { it.take(8) }} " +
                            "+${s.added.size}/-${s.removed.size}",
                    )
                }
                // Phase 3b: realize the held backbone as actual radio state.
                // Idempotent while healthy; the transport owns retry/fallback.
                backboneRealizer(c.selfRole())
            }
        }
        return true
    }

    /**
     * Host transports feed every completed exchange here. [feedsCoordinator]
     * is true for radio transports whose links the backbone can realize;
     * false for LAN (O93: planning links for peers already reachable over the
     * LAN would make the transport fight the very AP association the LAN path
     * exists for).
     */
    fun onExchange(result: PeerExchangeResult, feedsCoordinator: Boolean = true) {
        gossipEngine.onExchange(result)
        if (feedsCoordinator) coordinator?.onExchanged(result.peerUserId)
    }

    /**
     * Immediate SELF_PRESENCE (O57/G12 mode-change pulse, O124 search-button
     * announce). Mode defaults to the current provider value; pass explicitly
     * when pulsing a just-changed mode before the provider reflects it.
     */
    fun pulseNow(mode: UserMode = modeProvider()) {
        gossipEngine.composeSelfPresence(mode, coordinator?.beaconNeighbors() ?: emptyList())
    }

    /** Ends every loop [start] launched, detaches the engine hooks and flushes HLC. */
    fun stop() {
        synchronized(lifecycle) { running.also { running = null } }?.cancel()
        gossipEngine.presencePulse = null
        gossipEngine.hlc.onAdvance = null
        coordinator = null
        // O130(e): the cancelled debounce timer will not write; do it here.
        debouncedHlc?.flushNow()
        debouncedHlc = null
    }

    companion object {
        /**
         * O98: how often the coordinator recomputes the backbone from gossiped
         * beacons. Fast enough to react to a peer joining within a couple of
         * gossip rounds; the reconciler's hysteresis absorbs the churn.
         */
        const val BACKBONE_RECOMPUTE_INTERVAL_MS = 12_000L

        /**
         * O98: SELF_PRESENCE floor even in MOBILE. The ModeEnvelope leaves MOBILE
         * at `presenceBeaconIntervalMs = null` ("mode-change pulses only" per
         * O30/O57 to avoid advertising as an anchor), but the backbone planner
         * needs every participating node visible in the view or its edges get
         * dropped — a MOBILE phone that never beacons can't be spanned into the
         * backbone at all. The beacon is a tiny CONTROL message that rides
         * existing gossip rounds (no extra radio wake), so a conservative floor
         * is cheap; it only sets adjacency freshness, well under MeshViewTracker's
         * 6-min stale window.
         */
        const val MOBILE_BEACON_FLOOR_MS = 90_000L

        /**
         * O120: hygiene cadence. The prunes' own retention windows are 24h/7d,
         * so hourly is generous; the calls are cheap fire-and-forget deletes.
         */
        const val PRUNE_INTERVAL_MS = 60 * 60 * 1000L

        /** A quarter of the 60s ONLINE window, so a lost peer flips within ~75s. */
        const val PRESENCE_REFRESH_MS = 15_000L
    }
}
