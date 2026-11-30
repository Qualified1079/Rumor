package com.rumor.mesh.core.transport.lan

import com.rumor.mesh.core.crypto.CryptoManager
import com.rumor.mesh.core.crypto.CryptoManager.toBase64
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * O230: start/stop of the LAN transport. Each start owns its sockets, loops and
 * O166 counters; nothing from a stopped run may reach the next one.
 */
class LanTransportLifecycleTest {

    private val loop: InetAddress = InetAddress.getByName("127.0.0.1")

    private fun transport(roundIntervalMs: Long = 10_000L): LanTransport {
        val keys = CryptoManager.generateEd25519KeyPair()
        return LanTransport(
            LanTransport.Config(
                localUserId = CryptoManager.publicKeyToUserId(keys.publicKeyBytes),
                localPublicKey = keys.publicKeyBytes.toBase64(),
                signer = { bytes -> CryptoManager.sign(bytes, keys.privateKeyBytes) },
                messageProvider = { emptyList() },
                knownIdsProvider = { emptySet() },
                onlineUsersProvider = { emptyMap() },
                enableMdns = false,
                roundIntervalMs = roundIntervalMs,
            ),
        )
    }

    private fun freePort(): Int = ServerSocket(0, 8, loop).use { it.localPort }

    private suspend fun awaitBound(t: LanTransport, port: Int) {
        val ok = withTimeoutOrNull(3_000) { while (t.boundPort() != port) delay(20); true }
        assertNotNull("transport never bound $port", ok)
    }

    /** Opens [n] raw connections that never send HELLO; returns them with how many the server admitted. */
    private suspend fun openSilent(port: Int, n: Int): Pair<List<Socket>, Int> = withContext(Dispatchers.IO) {
        val sockets = (0 until n).map { Socket().apply { connect(InetSocketAddress(loop, port), 1000) } }
        delay(300)
        // Admitted: GossipSession sends its HELLO at once (a readable byte).
        // Rejected: closed before any HELLO (EOF).
        val admitted = sockets.count { s ->
            s.soTimeout = 800
            val b = try { s.getInputStream().read() } catch (e: SocketTimeoutException) { -2 } catch (e: Exception) { -1 }
            b >= 0
        }
        sockets to admitted
    }

    @Test
    fun `a start whose bind failed does not block the next start`() = runBlocking {
        val port = freePort()
        val t = transport()
        val blocker = ServerSocket(port, 8, loop)
        try {
            t.start(loop, port)
            delay(300)
            assertEquals("control: the port was taken, so the first start cannot bind", null, t.boundPort())
            blocker.close()
            t.start(loop, port)
            awaitBound(t, port)
        } finally {
            runCatching { blocker.close() }
            t.stop()
        }
    }

    @Test
    fun `stop racing start leaves no socket bound`() = runBlocking {
        val port = freePort()
        val t = transport()
        repeat(300) {
            t.start(loop, port)
            if (it % 3 == 0) Thread.sleep(0, 200_000)
            t.stop()
        }
        delay(300)
        // A leaked server socket from any of those runs still holds the port.
        ServerSocket(port, 8, loop).close()
    }

    @Test
    fun `sessions of a stopped run do not free admission slots of the next run`() = runBlocking {
        val port = freePort()
        val t = transport()
        try {
            t.start(loop, port)
            awaitBound(t, port)
            val (old, oldAdmitted) = openSilent(port, LanTransport.MAX_INBOUND_PER_SOURCE)
            assertEquals("control: the first run admits a full per-source quota", LanTransport.MAX_INBOUND_PER_SOURCE, oldAdmitted)

            t.stop()
            t.start(loop, port)
            awaitBound(t, port)
            // Opened late enough that these outlive the old sessions' 5 s HELLO timeout below.
            delay(2_500)
            val (fresh, freshAdmitted) = openSilent(port, LanTransport.MAX_INBOUND_PER_SOURCE)
            assertEquals("control: the new run admits its own full quota", LanTransport.MAX_INBOUND_PER_SOURCE, freshAdmitted)

            // Past the old sessions' HELLO timeout: any release they still do lands now.
            delay(3_500)
            val (extra, extraAdmitted) = openSilent(port, LanTransport.MAX_INBOUND_PER_SOURCE)
            assertEquals(
                "stale sessions released slots of the new run: one source got ${LanTransport.MAX_INBOUND_PER_SOURCE + extraAdmitted} concurrent sessions",
                0, extraAdmitted,
            )
            (old + fresh + extra).forEach { runCatching { it.close() } }
        } finally {
            t.stop()
        }
    }

    @Test
    fun `a peer that was down for several rounds is reached once it comes up`() = runBlocking {
        val port = freePort()
        val a = transport(roundIntervalMs = 100)
        val b = transport()
        try {
            a.start(loop)
            awaitBound(a, a.boundPort() ?: run { delay(300); a.boundPort()!! })
            a.onPeerLocated("b", loop, port)
            // Well past MAX_ROUND_FAILURES (3) failed rounds at 100 ms.
            delay(1_200)
            assertEquals("the peer loop gave up on a peer that is only down", 1, a.peerCount.value)
            b.start(loop, port)
            awaitBound(b, port)
            val exchanged = withTimeoutOrNull(15_000) { a.exchangeResults.first() }
            assertNotNull("no exchange with the peer after it came up", exchanged)
            assertTrue(exchanged!!.peerUserId.isNotEmpty())
        } finally {
            a.stop(); b.stop()
        }
    }
}
