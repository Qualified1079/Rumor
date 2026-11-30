package com.rumor.mesh.core.routing

import com.rumor.mesh.core.Clock
import com.rumor.mesh.core.SystemClock
import com.rumor.mesh.core.model.UserMode

/**
 * O98 Phase 3 (coordinator) — the pure decision layer that turns gossiped
 * [MeshViewTracker] state into a stable set of backbone peers this node should
 * hold persistent links to. Radio-free and coroutine-free on purpose: the host
 * ([com.rumor.mesh.core.protocol.GossipEngine] beacons + MeshService timing on
 * Android, or a scenario driver in the simulator) owns *when* [beaconNeighbors],
 * [recompute], and [onExchanged] fire; this class owns *what* the answers are.
 *
 * The pipeline is [MeshViewTracker.assembleView] → [PersistencePlanner.plan] →
 * [PersistenceReconciler] (hysteresis) → [backbonePeers]. The reconciler is what
 * keeps a one-scan BLE blip or a late-arriving beacon from thrashing the radio.
 *
 * The load-bearing property is unchanged from [PersistencePlanner]: because the
 * plan is a pure function of the shared view, every node that has heard the same
 * beacons computes the identical link set, so both endpoints of a backbone edge
 * independently decide to hold it — no coordinator, no election.
 *
 * O171: on Android [onExchanged] (exchange callback), [beaconNeighbors] (beacon
 * loop) and [recompute] (recompute loop) fire from independent coroutines on
 * `Dispatchers.Default`, so the [recent] MRU set is guarded by [recentLock] —
 * an unsynchronized `LinkedHashSet` there risked a `ConcurrentModificationException`
 * that would silently kill whichever loop was iterating. Everything else is
 * either `@Volatile` or written only from [recompute].
 */
class PersistenceCoordinator(
    private val selfId: String,
    private val meshView: MeshViewTracker,
    private val selfMode: () -> UserMode,
    private val redundancy: Int = 1,
    private val recentPeerLimit: Int = DEFAULT_RECENT_PEER_LIMIT,
    private val clock: Clock = SystemClock,
) {
    private val reconciler = PersistenceReconciler()

    /**
     * Peers this node has actually exchanged with recently, MRU-ordered and
     * bounded. This is what we advertise as our own `recentlyExchangedWith`
     * (the candidate edges we could realize) and what we inject as our own
     * adjacency when assembling the view — the planner has to budget our degree
     * and see our edges, and we never beacon about ourselves.
     */
    private val recent = LinkedHashSet<String>()

    /** Guards [recent] — see O171 note in the class KDoc. */
    private val recentLock = Any()

    @Volatile
    private var _backbonePeers: Set<String> = emptySet()

    /** Backbone neighbours the transport should hold persistent links to. */
    val backbonePeers: Set<String> get() = _backbonePeers

    /**
     * O238: last mode heard for every node in the view or on a held link. A held
     * link outlives its endpoint's beacon (reconciler hold); ranking that endpoint
     * as MOBILE then, while the endpoint itself still knows it is FREE, made both
     * ends Host and neither join. Written only from [recompute].
     */
    private val knownModes = HashMap<String, UserMode>()

    @Volatile
    private var role: BackboneRealizer.Role = BackboneRealizer.Role.None
    private var pendingRole: BackboneRealizer.Role? = null
    private var pendingRounds = 0

    /** Record a completed exchange so the peer counts as a realizable edge. */
    fun onExchanged(peerUserId: String) {
        if (peerUserId == selfId) return
        synchronized(recentLock) {
            recent.remove(peerUserId)          // re-insert at MRU end
            recent.add(peerUserId)
            while (recent.size > recentPeerLimit) {
                recent.remove(recent.iterator().next())
            }
        }
    }

    /** The adjacency to advertise in this node's SELF_PRESENCE beacon. */
    fun beaconNeighbors(): List<String> = synchronized(recentLock) { recent.toList() }

    /**
     * Recompute the backbone from the current view and fold it through the
     * reconciler. Returns a summary for logging/diagnostics. Idempotent apart
     * from hysteresis aging: calling it on an unchanged view eventually settles
     * to empty deltas.
     */
    fun recompute(): Summary {
        val view = meshView.assembleView(
            selfId = selfId,
            selfMode = selfMode(),
            selfNeighbors = synchronized(recentLock) { recent.toList() },
        )
        val plan = PersistencePlanner.plan(view, redundancy)
        val delta = reconciler.reconcile(plan)
        val held = BackbonePlan(reconciler.activeLinks())
        _backbonePeers = held.persistentPeersOf(selfId)
        val endpoints = held.links.flatMapTo(HashSet()) { listOf(it.a, it.b) }
        knownModes.keys.retainAll(endpoints + view.modes.keys)
        knownModes.putAll(view.modes)
        settleRole(BackboneRealizer.realize(held.links, knownModes).roleOf(selfId))
        return Summary(
            viewNodes = view.modes.size,
            viewEdges = view.edges.size,
            plannedLinks = plan.links.size,
            heldLinks = reconciler.activeLinks().size,
            backbonePeers = _backbonePeers,
            added = delta.toAdd,
            removed = delta.toRemove,
        )
    }

    /**
     * O98 Phase 3b: this node's radio role under the current held backbone, as of
     * the last [recompute]. Deterministic over (held links, known modes), so both
     * endpoints of a realized edge agree on who hosts without any election traffic.
     */
    fun selfRole(): BackboneRealizer.Role = role

    /**
     * O238: the radio tears a group down on every role change (~60 s to rebuild),
     * so a different role must be computed [ROLE_HOLD_ROUNDS] rounds running
     * before it is taken. A first role is taken at once (gaining a link is cheap),
     * and a host whose client set changed is still a host: no teardown, no hold.
     */
    private fun settleRole(computed: BackboneRealizer.Role) {
        val current = role
        val sameKind = computed == current ||
            (computed is BackboneRealizer.Role.Host && current is BackboneRealizer.Role.Host)
        if (sameKind || current == BackboneRealizer.Role.None) {
            role = computed
            pendingRole = null
            pendingRounds = 0
            return
        }
        pendingRounds = if (computed == pendingRole) pendingRounds + 1 else 1
        pendingRole = computed
        if (pendingRounds >= ROLE_HOLD_ROUNDS) {
            role = computed
            pendingRole = null
            pendingRounds = 0
        }
    }

    /** One-line-loggable snapshot of a [recompute]. */
    data class Summary(
        val viewNodes: Int,
        val viewEdges: Int,
        val plannedLinks: Int,
        val heldLinks: Int,
        val backbonePeers: Set<String>,
        val added: Set<Link>,
        val removed: Set<Link>,
    ) {
        val changed: Boolean get() = added.isNotEmpty() || removed.isNotEmpty()
    }

    companion object {
        const val DEFAULT_RECENT_PEER_LIMIT = 16
        /** Recompute rounds (12 s each) a new role must hold before the radio sees it. */
        const val ROLE_HOLD_ROUNDS = 2
    }
}
