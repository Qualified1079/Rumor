package com.rumor.mesh.core.runtime

import com.rumor.mesh.core.block.BlockManager
import com.rumor.mesh.core.crypto.CryptoManager
import com.rumor.mesh.core.data.memory.InMemoryBlockEntryRepository
import com.rumor.mesh.core.data.memory.InMemoryBlocklistEntryRepository
import com.rumor.mesh.core.data.memory.InMemoryContactRepository
import com.rumor.mesh.core.data.memory.InMemoryMessageRepository
import com.rumor.mesh.core.data.memory.InMemoryRouteRepository
import com.rumor.mesh.core.data.memory.InMemorySubscribedBlocklistRepository
import com.rumor.mesh.core.identity.IdentityProvider
import com.rumor.mesh.core.identity.LocalIdentity
import com.rumor.mesh.core.model.UserMode
import com.rumor.mesh.core.policy.PermissiveInboxFilter
import com.rumor.mesh.core.protocol.DuplicateFilter
import com.rumor.mesh.core.protocol.GossipEngine
import com.rumor.mesh.core.protocol.MessageStore
import com.rumor.mesh.core.routing.MeshViewTracker
import com.rumor.mesh.core.routing.OnlineStatusTracker
import com.rumor.mesh.core.routing.TopologyTracker
import com.rumor.mesh.core.scheduler.Scheduler
import com.rumor.mesh.core.time.HlcTimestamp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * O229: the runtime owns its loops. On Android the host scope is the service's
 * and outlives a mesh stop, so "loops die with the host scope" meant they never
 * died: beacons kept firing after stop, and a second start doubled every loop.
 */
class MeshRuntimeLifecycleTest {

    private class FakeIdentity(id: LocalIdentity) : IdentityProvider {
        private val flow = MutableStateFlow<LocalIdentity?>(id)
        override val identity: StateFlow<LocalIdentity?> = flow
        override val isUnlocked: Boolean get() = true
    }

    private val beat = 40L

    private class Rig(val runtime: MeshRuntime, val engine: GossipEngine, val beats: AtomicInteger, val host: CoroutineScope)

    private fun rig(): Rig {
        val host = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val (priv, pub) = CryptoManager.generateEd25519KeyPair()
        val identity = FakeIdentity(LocalIdentity(CryptoManager.publicKeyToUserId(pub), "dev", pub, priv))
        val contacts = InMemoryContactRepository()
        val messages = InMemoryMessageRepository()
        val dedup = DuplicateFilter()
        val engine = GossipEngine(
            messageStore = MessageStore(messages, contacts, dedup),
            duplicateFilter = dedup,
            identityProvider = identity,
            onlineStatusTracker = OnlineStatusTracker(),
            topologyTracker = TopologyTracker(InMemoryRouteRepository()),
            contactRepo = contacts,
            blockManager = BlockManager(
                InMemoryBlockEntryRepository(), InMemorySubscribedBlocklistRepository(), InMemoryBlocklistEntryRepository(),
            ),
            scheduler = Scheduler(),
            inboxFilter = PermissiveInboxFilter(),
            breadcrumbs = null,
            scope = host,
        )
        val beats = AtomicInteger(0)
        val runtime = MeshRuntime(
            gossipEngine = engine,
            identityProvider = identity,
            contactRepo = contacts,
            messageRepo = messages,
            meshView = MeshViewTracker(),
            transferSender = com.rumor.mesh.core.transfer.TransferSender(
                engine, identity,
                com.rumor.mesh.core.data.memory.InMemoryTransferRepository(),
                com.rumor.mesh.core.data.memory.InMemoryChunkRepository(), host,
            ),
            modeProvider = { UserMode.STATIC },
            // Read once per beacon-loop turn, so it counts turns of that loop.
            beaconIntervalMsProvider = { beats.incrementAndGet(); beat },
        )
        return Rig(runtime, engine, beats, host)
    }

    @Test
    fun `stop ends the loops although the host scope is still alive`() = runBlocking {
        val r = rig()
        try {
            assertTrue(r.runtime.start(r.host))
            delay(beat * 5)
            assertTrue(r.beats.get() >= 3, "control: the beacon loop runs while started (${r.beats.get()} turns)")

            r.runtime.stop()
            delay(beat * 2)
            val afterStop = r.beats.get()
            delay(beat * 6)
            assertEquals(afterStop, r.beats.get(), "the beacon loop kept running after stop()")
            assertNull(r.engine.presencePulse, "stop must detach the presence hook")
            assertNull(r.engine.hlc.onAdvance, "stop must detach the HLC hook")
        } finally {
            r.host.cancel()
        }
    }

    @Test
    fun `a second start while running does not add a second set of loops`() = runBlocking {
        val single = rig()
        val double = rig()
        try {
            single.runtime.start(single.host)
            double.runtime.start(double.host)
            double.runtime.start(double.host)
            delay(beat * 12)
            val one = single.beats.get()
            val two = double.beats.get()
            // A doubled loop turns twice as often; allow generous scheduling noise.
            assertTrue(two < one * 3 / 2 + 2, "double start doubled the beacon loop: $two turns against $one")
        } finally {
            single.host.cancel(); double.host.cancel()
        }
    }

    @Test
    fun `the runtime can be started again after a stop`() = runBlocking {
        val r = rig()
        try {
            r.runtime.start(r.host)
            delay(beat * 2)
            r.runtime.stop()
            delay(beat * 2)
            val stopped = r.beats.get()
            assertTrue(r.runtime.start(r.host))
            delay(beat * 5)
            assertTrue(r.beats.get() >= stopped + 3, "no loop ran after restart")
        } finally {
            r.host.cancel()
        }
    }

    @Test
    fun `a save after the debounce scope died still reaches the store`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        var last = HlcTimestamp(0, 0)
        val delegate = object : HlcStore {
            override fun load() = last
            override fun save(ts: HlcTimestamp) { last = ts }
        }
        val store = DebouncedHlcStore(delegate, scope, intervalMs = 10_000)
        store.save(HlcTimestamp(1, 1))          // arms a timer that will be cancelled
        scope.cancel()
        delay(50)
        store.save(HlcTimestamp(2, 2))
        delay(50)
        assertEquals(HlcTimestamp(2, 2), last, "a save after the scope died was kept in memory only")
    }
}
