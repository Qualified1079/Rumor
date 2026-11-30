package com.rumor.mesh.core.transport.lan

import com.rumor.mesh.core.logging.RumorLog
import com.rumor.mesh.core.model.RumorMessage
import com.rumor.mesh.core.protocol.ExchangeSource
import com.rumor.mesh.core.protocol.PeerExchangeResult
import com.rumor.mesh.core.sync.RbsrItem
import com.rumor.mesh.core.transport.wifidirect.GossipSession
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * O93 — same-LAN transport. When two Rumor nodes are already on the same
 * Wi-Fi network, Wi-Fi Direct is the wrong tool twice over: P2P discovery
 * silently fails while STA-associated, and forming a P2P group disrupts the
 * very AP both nodes are using. This transport sidesteps both: mDNS service
 * discovery over the shared LAN + plain TCP + the exact same [GossipSession]
 * wire state machine the Wi-Fi Direct path runs.
 *
 * Pure JVM (the :node desktop target reuses it as-is, O104/O106); the Android
 * host supplies the Wi-Fi interface address and holds a MulticastLock while
 * this runs. Lifecycle: [start] when a usable LAN appears, [stop] when it
 * drops — both idempotent.
 *
 * Identity: the advertised service name is a 16-hex userId prefix used only
 * for self-filtering and connection targeting — never as identity (the
 * MAC-is-never-identity rule applies to mDNS names verbatim). Identity is
 * established exclusively by the HELLO Ed25519 challenge inside the session.
 * Advertising presence on the LAN is the same local-observer leak class as
 * BLE/Wi-Fi adjacency — documented, accepted (O51).
 *
 * Cross-transport overlap: while STA-associated the P2P path is dead (the
 * reason this transport exists), so simultaneous LAN+P2P sessions with the
 * same peer are rare; when they do race, message-level dedup makes the second
 * exchange a no-op (overlap=1.0), same as any duplicate session.
 */
class LanTransport(
    private val config: Config,
) {
    data class Config(
        val localUserId: String,
        val localPublicKey: String,
        val signer: (ByteArray) -> ByteArray?,
        val messageProvider: suspend (peerUserId: String) -> List<RumorMessage>,
        val messagesByIds: (suspend (List<String>) -> List<RumorMessage>)? = null,
        val knownIdsProvider: () -> Set<String>,
        val onlineUsersProvider: () -> Map<String, Long>,
        val onExchangeFailed: (peerUserId: String) -> Unit = {},
        val rbsrItemsProvider: (suspend () -> List<RbsrItem>)? = null,
        // Off disables mDNS advertise/discovery (TCP server still runs); peers
        // must be wired via onPeerLocated. Lets multi-node loopback tests build
        // a deterministic topology instead of auto-full-meshing.
        val enableMdns: Boolean = true,
        // Gap between outbound rounds to one peer. Tests shorten it so back-off
        // behaviour is reachable in seconds rather than minutes.
        val roundIntervalMs: Long = 10_000L,
    )

    private val TAG = "LanTransport"
    private val SERVICE_TYPE = "_rumor-gossip._tcp.local."

    /**
     * O230: everything one [start] owns. A session or loop captures its
     * generation and only ever touches that generation's sockets, claims and
     * O166 counters, so a session still blocked in socket IO after [stop] can
     * no longer release a slot (or a peer claim) that a later start handed out.
     */
    private inner class Generation {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        @Volatile var stopped = false
        @Volatile var failed = false
        @Volatile var serverSocket: ServerSocket? = null
        @Volatile var jmdns: JmDNS? = null

        /** Per-peer round loops keyed by mDNS service name (userId prefix). */
        val peerLoops = ConcurrentHashMap<String, Job>()

        /** Last resolved endpoint per peer name — so a re-resolve to a NEW port re-targets. */
        val peerTarget = ConcurrentHashMap<String, String>()

        /** First-come-wins per verified peer userId — same rule as G22's claimSession. */
        val activePeerSessions = ConcurrentHashMap<String, Boolean>()

        /**
         * O166 — pre-HELLO admission caps. `activePeerSessions` only gates AFTER a
         * peer proves its userId, so it doesn't bound the Ed25519-verification cost
         * an unauthenticated flooder can force. On O104's "the laptop IS the AP"
         * node, any associated device can reach this port for free. Cap total
         * concurrent inbound sessions and per-source-IP concurrency so a single
         * source can't monopolise the accept loop; the 5s HELLO soTimeout recycles
         * silent slots. Excess connections are closed immediately and retry next
         * round — graceful degradation, not loss.
         */
        val inboundInflight = AtomicInteger(0)
        val inboundPerSource = ConcurrentHashMap<String, Int>()

        /** Sockets of running sessions, closed on [shutdown] so none outlives it in blocking IO. */
        val sessionSockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()

        fun publishPeerCount() {
            if (current === this) _peerCount.value = peerLoops.size
        }

        val listener = object : ServiceListener {
            override fun serviceAdded(event: ServiceEvent) {
                // Resolution is async; serviceResolved carries the address/port.
                jmdns?.requestServiceInfo(event.type, event.name)
            }

            override fun serviceRemoved(event: ServiceEvent) {
                peerLoops.remove(event.name)?.cancel()
                peerTarget.remove(event.name)
                publishPeerCount()
            }

            override fun serviceResolved(event: ServiceEvent) {
                if (event.name == serviceName) return
                val info = event.info ?: return
                val address = info.inet4Addresses.firstOrNull() ?: return
                locate(this@Generation, event.name, address, info.port)
            }
        }

        fun launch(bindAddress: InetAddress, port: Int) = scope.launch {
            try {
                // port 0 = ephemeral (default). A fixed port lets multi-node
                // deployments/tests wire deterministic topologies via onPeerLocated.
                val ss = ServerSocket(port, 8, bindAddress)
                serverSocket = ss
                // A stop() that ran while the bind was in flight saw no socket to close.
                if (stopped) { runCatching { ss.close() }; return@launch }
                // mDNS is best-effort: multicast can be filtered (test
                // containers, exotic APs). The TCP server must survive that —
                // peers located by other means (tests, a future beacon-derived
                // address hint) can still dial in.
                if (config.enableMdns) runCatching {
                    val dns = JmDNS.create(bindAddress, serviceName)
                    jmdns = dns
                    if (stopped) { closeDns(dns); return@launch }
                    dns.registerService(
                        ServiceInfo.create(SERVICE_TYPE, serviceName, ss.localPort, ""),
                    )
                    dns.addServiceListener(SERVICE_TYPE, listener)
                }.onFailure { RumorLog.w(TAG, "mDNS unavailable (${it.message}) — TCP server only") }
                RumorLog.i(TAG, "LAN transport up on ${bindAddress.hostAddress}:${ss.localPort}")
                while (isActive) {
                    val client = ss.accept()
                    client.tcpNoDelay = true
                    val src = client.inetAddress?.hostAddress ?: "?"
                    if (!admitInbound(this@Generation, client, src)) continue
                    launch {
                        try { runSession(this@Generation, client, isInbound = true) }
                        finally { releaseInbound(this@Generation, src) }
                    }
                }
            } catch (e: Exception) {
                if (!stopped) {
                    // Not a stop: the bind (or the accept loop) died. Marked so the
                    // next start() replaces this generation instead of returning early.
                    failed = true
                    RumorLog.w(TAG, "LAN transport failed (${e.message})")
                }
            }
        }

        fun shutdown() {
            stopped = true
            jmdns?.let { closeDns(it) }
            jmdns = null
            runCatching { serverSocket?.close() }
            serverSocket = null
            sessionSockets.forEach { runCatching { it.close() } }
            scope.cancel()
        }
    }

    // JmDNS.close() sends goodbye packets and can block — do it off-caller.
    private fun closeDns(dns: JmDNS) {
        Thread { runCatching { dns.close() } }.start()
    }

    private val lifecycle = Any()
    @Volatile private var current: Generation? = null

    private val _exchangeResults = MutableSharedFlow<PeerExchangeResult>(extraBufferCapacity = 64)
    val exchangeResults: SharedFlow<PeerExchangeResult> = _exchangeResults

    private val _peerCount = MutableStateFlow(0)
    val peerCount: StateFlow<Int> = _peerCount

    private val serviceName get() = config.localUserId.take(16)

    /** No-op while running; replaces a generation whose bind failed. */
    fun start(bindAddress: InetAddress, port: Int = 0) {
        synchronized(lifecycle) {
            val running = current
            if (running != null && !running.failed) return
            running?.shutdown()
            current = Generation().also { it.launch(bindAddress, port) }
        }
    }

    /** Bound TCP port once the server is up; null before that. Tests + diagnostics. */
    fun boundPort(): Int? = current?.serverSocket?.takeIf { !it.isClosed }?.localPort

    fun stop() {
        synchronized(lifecycle) { current.also { current = null } }?.shutdown()
        _peerCount.value = 0
    }

    /**
     * Starts (or keeps) the round loop for a located peer. Exposed so tests
     * can drive the session path over loopback without multicast.
     *
     * A re-resolve carrying a *different* endpoint (address:port) cancels the
     * stale loop and starts a fresh one: a peer that restarts gets a new
     * ephemeral port every time (field-observed on app reflash 2026-07-22), and
     * the old loop would otherwise keep dialing a dead port until its failure
     * budget expired — minutes of blindness to a peer that's actually back.
     */
    fun onPeerLocated(name: String, address: InetAddress, port: Int) {
        locate(current ?: return, name, address, port)
    }

    private fun locate(g: Generation, name: String, address: InetAddress, port: Int) {
        if (g.stopped) return
        val endpoint = "${address.hostAddress}:$port"
        g.peerLoops.compute(name) { _, existing ->
            if (existing?.isActive == true && g.peerTarget[name] == endpoint) return@compute existing
            existing?.cancel()
            g.peerTarget[name] = endpoint
            g.scope.launch {
                RumorLog.i(TAG, "LAN peer $name at $endpoint")
                // O230(d): a peer that stops answering is backed off, never dropped.
                // JmDNS does not re-resolve a service that is still advertised, so
                // a loop that ended here left the peer unreachable until restart;
                // a peer that really left is removed by serviceRemoved instead.
                var failures = 0
                while (isActive) {
                    when (runRound(g, address, port)) {
                        Outcome.EXCHANGED -> failures = 0
                        Outcome.YIELDED -> {}
                        Outcome.FAILED -> failures++
                    }
                    delay(roundDelayMs(failures))
                }
            }
        }
        g.publishPeerCount()
    }

    private fun roundDelayMs(failures: Int): Long {
        if (failures < MAX_ROUND_FAILURES) return config.roundIntervalMs
        val doublings = (failures - MAX_ROUND_FAILURES + 1).coerceAtMost(MAX_BACKOFF_DOUBLINGS)
        return config.roundIntervalMs shl doublings
    }

    private enum class Outcome { EXCHANGED, YIELDED, FAILED }

    private suspend fun runRound(g: Generation, address: InetAddress, port: Int): Outcome = try {
        val socket = Socket(address, port)
        socket.tcpNoDelay = true
        runSession(g, socket, isInbound = false)
    } catch (e: Exception) {
        RumorLog.d(TAG, "LAN round failed (${e.message})")
        Outcome.FAILED
    }

    /**
     * O166 pre-HELLO admission. Reserves a total + per-source slot atomically;
     * on rejection the socket is closed immediately (the flooder pays a TCP
     * handshake, we pay nothing). Rolls back cleanly if either cap is hit.
     */
    private fun admitInbound(g: Generation, socket: Socket, src: String): Boolean {
        val perSource = g.inboundPerSource.merge(src, 1, Integer::sum)!!
        if (perSource > MAX_INBOUND_PER_SOURCE) {
            releaseSource(g, src)
            RumorLog.w(TAG, "inbound per-source cap ($MAX_INBOUND_PER_SOURCE) for $src — dropping")
            runCatching { socket.close() }
            return false
        }
        if (g.inboundInflight.incrementAndGet() > MAX_INBOUND_INFLIGHT) {
            g.inboundInflight.decrementAndGet()
            releaseSource(g, src)
            RumorLog.w(TAG, "inbound total cap ($MAX_INBOUND_INFLIGHT) reached — dropping $src")
            runCatching { socket.close() }
            return false
        }
        return true
    }

    private fun releaseInbound(g: Generation, src: String) {
        g.inboundInflight.decrementAndGet()
        releaseSource(g, src)
    }

    /** Decrement a source's concurrent count, removing the entry at zero (no map growth). */
    private fun releaseSource(g: Generation, src: String) {
        g.inboundPerSource.computeIfPresent(src) { _, v -> (v - 1).takeIf { it > 0 } }
    }

    private suspend fun runSession(g: Generation, socket: Socket, isInbound: Boolean): Outcome {
        val cfg = config
        var claimedPeer: String? = null
        var yielded = false
        val session = GossipSession(
            socket = socket,
            localUserId = cfg.localUserId,
            localPublicKey = cfg.localPublicKey,
            signer = cfg.signer,
            knownMessageIds = cfg.knownIdsProvider(),
            messagesProvider = cfg.messageProvider,
            messagesByIds = cfg.messagesByIds,
            recentOnlineUsers = cfg.onlineUsersProvider(),
            isInbound = isInbound,
            sessionGate = { peerUserId, _ ->
                val winner = g.activePeerSessions.putIfAbsent(peerUserId, true) == null
                if (winner) claimedPeer = peerUserId else yielded = true
                winner
            },
            rbsrItemsProvider = cfg.rbsrItemsProvider,
            supportedFeatures = if (cfg.rbsrItemsProvider != null)
                listOf(GossipSession.RBSR_FEATURE) else GossipSession.LOCAL_SUPPORTED_FEATURES,
        )
        g.sessionSockets += socket
        // A stop() that ran before the add above did not see this socket.
        if (g.stopped) runCatching { socket.close() }
        val result = try { session.run() }
        finally {
            g.sessionSockets -= socket
            claimedPeer?.let { g.activePeerSessions.remove(it) }
        }
        if (result == null) {
            // Losing the duplicate-session race to the same peer is not a failure.
            if (yielded) return Outcome.YIELDED
            claimedPeer?.let { cfg.onExchangeFailed(it) }
            return Outcome.FAILED
        }
        _exchangeResults.emit(
            PeerExchangeResult(
                peerUserId = result.peerUserId,
                peerPublicKey = result.peerPublicKey,
                messagesReceived = result.messagesReceived,
                messagesSent = result.messagesSent,
                peerOnlineUsers = result.peerOnlineUsers,
                ackedByPeer = result.ackedByPeer,
                durationMs = result.durationMs,
                source = ExchangeSource.LAN,
                bytesTransferred = result.bytesTransferred,
                peerOverlapFraction = result.peerOverlapFraction,
                peerSupportedFeatures = result.peerSupportedFeatures,
            )
        )
        return Outcome.EXCHANGED
    }

    companion object {
        private const val MAX_ROUND_FAILURES = 3

        /** Back-off tops out at the round interval × 32 (about 5 min at the default 10 s). */
        private const val MAX_BACKOFF_DOUBLINGS = 5

        /**
         * O166 admission caps. Total bounds concurrent Ed25519-verification cost;
         * per-source stops one IP from monopolising the accept loop. Generous for
         * a LAN (a peer opens one session at a time via the round loop), tight
         * enough that an unauthenticated flooder can't force unbounded crypto.
         * Excess connections retry next round. `internal` so tests assert
         * against the real numbers.
         */
        internal const val MAX_INBOUND_INFLIGHT = 32
        internal const val MAX_INBOUND_PER_SOURCE = 4
    }
}
