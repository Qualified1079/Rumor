package com.rumor.mesh.node

import com.rumor.mesh.core.crypto.CryptoManager
import com.rumor.mesh.core.data.memory.InMemoryBlockEntryRepository
import com.rumor.mesh.core.data.memory.InMemoryBlocklistEntryRepository
import com.rumor.mesh.core.data.memory.InMemoryBreadcrumbRepository
import com.rumor.mesh.core.data.memory.InMemoryChunkRepository
import com.rumor.mesh.core.data.memory.InMemoryContactRepository
import com.rumor.mesh.core.data.memory.InMemoryMessageRepository
import com.rumor.mesh.core.data.memory.InMemoryRoomRepository
import com.rumor.mesh.core.data.memory.InMemoryRoomSubscriptionRepository
import com.rumor.mesh.core.data.memory.InMemoryRouteRepository
import com.rumor.mesh.core.data.memory.InMemorySubscribedBlocklistRepository
import com.rumor.mesh.core.data.memory.InMemoryTransferRepository
import com.rumor.mesh.core.logging.RumorLog
import com.rumor.mesh.core.mode.FixedModeState
import com.rumor.mesh.core.model.UserMode
import com.rumor.mesh.core.policy.PermissiveInboxFilter
import com.rumor.mesh.core.runtime.MeshGraph
import com.rumor.mesh.core.runtime.MeshRepositories
import com.rumor.mesh.core.runtime.MeshRuntime
import com.rumor.mesh.core.transport.lan.LanTransport
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * O106 headless test node: the real protocol stack (`:core` engine +
 * MeshRuntime + O93/G40 LAN transport) hosted in a plain JVM `main()` with
 * in-memory repos. A directly-runnable, fully-inspectable second peer for
 * protocol debugging — joinable by any phone on the same Wi-Fi.
 *
 * Not the product node (O106 d/e): no persistence beyond identity+HLC, no
 * GUI beyond the localhost status page, no packaging.
 *
 * Usage: node [--bind <ip>] [--http <port>] [--data <dir>] [--quiet]
 */
fun main(args: Array<String>) {
    val opts = parseArgs(args)
    RumorLog.debugMode = !opts.quiet

    // O127 test harness — mint N sybil identities against a target phone, then exit.
    if (opts.sybilTarget != null) {
        val (ip, port) = opts.sybilTarget.split(":").let { it[0] to it[1].toInt() }
        SybilDriver(ip, port, opts.sybilCount, opts.sybilDelayMs).run()
        return
    }

    val dataDir = File(opts.dataDir)
    val identityProvider = NodeIdentityProvider(dataDir)
    val identity = identityProvider.identity.value ?: error("identity init failed")
    println("rumor:node — userId ${identity.userId}")

    // ── Engine graph — O252: built by :core's MeshGraph, same as the phone ────
    val contactRepo = InMemoryContactRepository()
    val messageRepo = InMemoryMessageRepository()
    val roomSubscriptionRepo = InMemoryRoomSubscriptionRepository()
    val roomRepo = InMemoryRoomRepository()
    val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    // A wall-powered laptop is a static anchor.
    val modeState = FixedModeState(UserMode.STATIC)
    val graph = MeshGraph(
        repos = MeshRepositories(
            messages = messageRepo,
            contacts = contactRepo,
            routes = InMemoryRouteRepository(),
            breadcrumbs = InMemoryBreadcrumbRepository(),
            transfers = InMemoryTransferRepository(),
            chunks = InMemoryChunkRepository(),
            blockEntries = InMemoryBlockEntryRepository(),
            subscribedBlocklists = InMemorySubscribedBlocklistRepository(),
            blocklistEntries = InMemoryBlocklistEntryRepository(),
            roomSubscriptions = roomSubscriptionRepo,
            rooms = roomRepo,
        ),
        identityProvider = identityProvider,
        modeState = modeState,
        inboxFilter = PermissiveInboxFilter(),
        scope = scope,
    )
    val gossipEngine = graph.gossipEngine
    val onlineTracker = graph.onlineStatusTracker
    val meshView = graph.meshView

    // ── LAN transport (the node's only transport) ────────────────────────────
    val bindAddress = opts.bind?.let { InetAddress.getByName(it) } ?: pickLanAddress()
        ?: error("no usable IPv4 LAN address found — pass --bind <ip>")
    val lan = LanTransport(
        LanTransport.Config(
            localUserId = identity.userId,
            localPublicKey = Base64.getEncoder().encodeToString(identity.publicKeyBytes),
            signer = { bytes ->
                identityProvider.identity.value?.let { CryptoManager.sign(bytes, it.privateKeyBytes) }
            },
            messageProvider = gossipEngine::messagesForExchange,
            messagesByIds = gossipEngine::messagesByIds,
            knownIdsProvider = gossipEngine::knownMessageIds,
            onlineUsersProvider = onlineTracker::currentSnapshot,
            onExchangeFailed = gossipEngine::onExchangeFailed,
            rbsrItemsProvider = gossipEngine::rbsrSnapshot,
            enableMdns = !opts.noMdns,
        )
    )

    val nodeRooms = NodeRooms(gossipEngine, roomRepo, roomSubscriptionRepo, identity.userId)

    // ── Status page (localhost) ──────────────────────────────────────────────
    val status = StatusServer(
        port = opts.httpPort,
        userId = identity.userId,
        lanInfo = { "lan ${bindAddress.hostAddress}:${lan.boundPort() ?: "?"}" },
        peerCount = { lan.peerCount.value },
        storedMessages = { messageRepo.snapshot() },
        sendBroadcast = { text -> gossipEngine.composeBroadcast(text) != null },
        rooms = nodeRooms,
    )

    // ── Host-agnostic runtime (the same one MeshService hosts) ───────────────
    val runtime = MeshRuntime(
        gossipEngine = gossipEngine,
        identityProvider = identityProvider,
        contactRepo = contactRepo,
        messageRepo = messageRepo,
        meshView = meshView,
        transferSender = graph.transferSender,
        modeProvider = { modeState.mode.value },
        beaconIntervalMsProvider = { modeState.envelope.presenceBeaconIntervalMs },
        hlcStore = FileHlcStore(dataDir),
        incomingSink = { msg ->
            status.record("RECV ${msg.type} from ${msg.senderId.take(12)}…")
            status.tally(msg.id, msg.type.name, msg.senderId.take(8))
            nodeRooms.onInbound(msg)
        },
        // LAN-only host: no P2P group to realize.
        backboneRealizer = {},
    )
    // Teardown runs once, from whichever comes first: "quit", a failed start, or
    // the JVM shutdown hook. Detached (systemd, `&`) the main thread is parked on
    // stdin EOF, so SIGTERM reaches only the hook; without it the debounced HLC
    // value and the LAN goodbye were lost.
    val stopped = AtomicBoolean(false)
    fun shutdown() {
        if (!stopped.compareAndSet(false, true)) return
        println("shutting down…")
        // Each step alone: a throwing one must not skip the HLC flush.
        runCatching { status.stop() }
        runCatching { lan.stop() }
        runCatching { runtime.stop() }
        scope.cancel()
    }
    Runtime.getRuntime().addShutdownHook(Thread({ shutdown() }, "rumor-node-shutdown"))

    try {
        check(runtime.start(scope)) { "runtime refused to start (identity locked?)" }

        scope.launch {
            lan.exchangeResults.collect { r ->
                // feedsCoordinator=false — same O93 rule as the Android host.
                runtime.onExchange(r, feedsCoordinator = false)
                status.record(
                    "EXCHANGE peer=${r.peerUserId.take(12)}… sent=${r.messagesSent} " +
                        "recv=${r.messagesReceived.size} bytes=${r.bytesTransferred} ${r.durationMs}ms",
                )
            }
        }

        lan.start(bindAddress, opts.lanPort)
        // Directly dial any --peer endpoints (deterministic topology; no mDNS needed).
        for (p in opts.peers) {
            val (h, port) = p.split(":").let { it[0] to it[1].toInt() }
            lan.onPeerLocated("peer-$p", InetAddress.getByName(h), port)
        }
        status.start()
    } catch (t: Throwable) {
        shutdown()
        throw t
    }
    println("LAN transport on ${bindAddress.hostAddress} — status page http://127.0.0.1:${opts.httpPort}/")
    println("Type to broadcast, 'quit' to stop. (EOF = headless: keeps running until killed.)")

    // Console loop: any line broadcasts, "quit" exits. stdin EOF means we're
    // running detached (systemd, `&`, redirected) — park forever; a signal ends
    // the process through the shutdown hook.
    while (true) {
        val line = readLine() ?: run { Thread.currentThread().join(); null } ?: break
        val text = line.trim()
        if (text == "quit") break
        if (text.isNotEmpty()) {
            val ok = gossipEngine.composeBroadcast(text) != null
            println(if (ok) "sent: $text" else "send failed (identity locked?)")
        }
    }

    shutdown()
}

private data class Opts(
    val bind: String? = null,
    val httpPort: Int = 8180,
    val dataDir: String = System.getProperty("user.home") + "/.rumor-node",
    val quiet: Boolean = false,
    val sybilTarget: String? = null,
    val sybilCount: Int = 20,
    val sybilDelayMs: Long = 200,
    val noMdns: Boolean = false,
    val lanPort: Int = 0,
    val peers: List<String> = emptyList(),   // host:port endpoints to dial directly
)

private fun parseArgs(args: Array<String>): Opts {
    var opts = Opts()
    var i = 0
    while (i < args.size) {
        when (args[i]) {
            "--bind" -> { opts = opts.copy(bind = args[++i]) }
            "--http" -> { opts = opts.copy(httpPort = args[++i].toInt()) }
            "--data" -> { opts = opts.copy(dataDir = args[++i]) }
            "--quiet" -> { opts = opts.copy(quiet = true) }
            "--sybil" -> { opts = opts.copy(sybilTarget = args[++i]) }
            "--sybil-count" -> { opts = opts.copy(sybilCount = args[++i].toInt()) }
            "--sybil-delay" -> { opts = opts.copy(sybilDelayMs = args[++i].toLong()) }
            "--no-mdns" -> { opts = opts.copy(noMdns = true) }
            "--lan-port" -> { opts = opts.copy(lanPort = args[++i].toInt()) }
            "--peer" -> { opts = opts.copy(peers = opts.peers + args[++i]) }
            else -> error("unknown arg ${args[i]} — usage: node [--bind <ip>] [--http <port>] [--data <dir>] [--quiet] [--no-mdns] [--lan-port <port>] [--peer <host:port>]... | --sybil <ip:port> [--sybil-count N] [--sybil-delay ms]")
        }
        i++
    }
    return opts
}

/**
 * First site-local IPv4 on an up, physical LAN interface. Skips virtual
 * bridges (libvirt virbr, docker, veth, vbox) — those are site-local too but
 * unreachable by a phone on the real Wi-Fi, and interface enumeration order
 * isn't stable, so a naive firstOrNull picked virbr0 nondeterministically
 * (field-hit 2026-07-22). `--bind` overrides this entirely.
 */
private fun pickLanAddress(): InetAddress? =
    NetworkInterface.getNetworkInterfaces().asSequence()
        .filter { runCatching { it.isUp && !it.isLoopback && !it.isVirtual && !it.isPointToPoint }.getOrDefault(false) }
        .filterNot { nif -> VIRTUAL_IFACE_PREFIXES.any { nif.name.startsWith(it) } }
        .flatMap { it.inetAddresses.asSequence() }
        .filterIsInstance<Inet4Address>()
        .firstOrNull { it.isSiteLocalAddress }

private val VIRTUAL_IFACE_PREFIXES = listOf("virbr", "docker", "veth", "vboxnet", "br-", "vmnet")
