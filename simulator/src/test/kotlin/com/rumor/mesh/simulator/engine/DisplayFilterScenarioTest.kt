package com.rumor.mesh.simulator.engine

import com.rumor.mesh.core.model.Contact
import com.rumor.mesh.core.model.MessageType
import com.rumor.mesh.core.model.RumorMessage
import com.rumor.mesh.core.policy.InboxPolicy
import com.rumor.mesh.core.policy.KnownSendersInboxFilter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * O259 — asserts on the flow the screens read, not on `incomingMessages`, which
 * hid blocked senders all along while the feed kept showing them.
 */
class DisplayFilterScenarioTest {

    private fun SimNode.feed(target: Int = 200) = displayFilter.visible(target) { messageStore.observeBroadcasts(it) }

    private fun SimNode.directs() = displayFilter.visible(500) { messageStore.observeAllDirect(userId, it) }

    private fun List<RumorMessage>.senders() = map { it.senderId }.toSet()

    private fun scenario(block: suspend (CoroutineScope) -> Unit) = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try { block(scope) } finally { scope.cancel() }
    }

    private suspend fun post(from: SimNode, to: SimNode) {
        from.gossipEngine.composeBroadcast("from ${from.userId.take(6)}")
        from.flushSchedulerToRepo()
        SimTransport(from, to).exchange(Random(1))
        awaitUntil(timeoutMs = 5_000) { to.knownMessages().any { it.senderId == from.userId } }
    }

    @Test
    fun `blocking hides posts already on screen, unblocking restores them, relay is untouched`() = scenario { scope ->
        val (me, bad, good) = (0..2).map { SimNode(it, scope) }
        post(bad, me)
        post(good, me)
        assertEquals("baseline: both visible", setOf(bad.userId, good.userId), me.feed().first().senders())

        assertTrue(me.blockManager.block(bad.userId))
        assertEquals("only the blocked sender goes", setOf(good.userId), me.feed().first().senders())

        val later = SimNode(3, scope)
        SimTransport(me, later).exchange(Random(2))
        awaitUntil(timeoutMs = 5_000) { later.knownMessages().any { it.senderId == bad.userId } }

        assertTrue(me.blockManager.unblock(bad.userId))
        assertEquals("nothing was deleted", setOf(bad.userId, good.userId), me.feed().first().senders())
    }

    @Test
    fun `an open screen updates when the block set changes`() = scenario { scope ->
        val (me, bad) = (0..1).map { SimNode(it, scope) }
        post(bad, me)
        val seen = java.util.concurrent.CopyOnWriteArrayList<Set<String>>()
        scope.launch { me.feed().collect { seen.add(it.senders()) } }
        awaitUntil(timeoutMs = 5_000) { seen.lastOrNull() == setOf(bad.userId) }
        me.blockManager.block(bad.userId)
        awaitUntil(timeoutMs = 5_000) { seen.last().isEmpty() }
    }

    private fun stored(id: String, sender: String, at: Long, recipient: String? = null) = RumorMessage(
        id = id, senderId = sender, senderPublicKey = "k", sequenceNumber = 1, sentAtMs = at, receivedAtMs = at,
        recipientId = recipient, type = if (recipient == null) MessageType.BROADCAST else MessageType.DIRECT,
        hopsToLive = 3, signature = "sig",
    )

    @Test
    fun `a blocked flood does not push older posts off the screen`() = scenario { scope ->
        val me = SimNode(0, scope)
        val flooder = "f".repeat(64)
        val friend = "a".repeat(64)
        repeat(3) { me.messageRepo.insert(stored("old$it", friend, at = 1L + it)) }
        repeat(100) { me.messageRepo.insert(stored("spam$it", flooder, at = 1_000L + it)) }

        assertEquals("baseline: the flood fills the page", setOf(flooder), me.feed(target = 10).first().senders())
        assertTrue(me.blockManager.block(flooder))
        val page = withTimeout(5_000) { me.feed(target = 10).first() }
        assertEquals(listOf("old2", "old1", "old0"), page.map { it.id })
    }

    @Test
    fun `a blocked person's conversation goes, both sides, and others stay`() = scenario { scope ->
        val me = SimNode(0, scope)
        val bad = "b".repeat(64)
        val good = "c".repeat(64)
        me.messageRepo.insert(stored("in", bad, 1, recipient = me.userId))
        me.messageRepo.insert(stored("out", me.userId, 2, recipient = bad))
        me.messageRepo.insert(stored("keep", me.userId, 3, recipient = good))
        assertEquals(3, me.directs().first().size)
        me.blockManager.block(bad)
        assertEquals(listOf("keep"), me.directs().first().map { it.id })
    }

    @Test
    fun `known-peers-only applies to stored posts and follows a new friend`() = scenario { scope ->
        val contacts = java.util.concurrent.atomic.AtomicReference<SimNode>()
        val me = SimNode(
            0, scope,
            inboxFilterOverride = KnownSendersInboxFilter(
                localUserId = { null },
                isFriended = { contacts.get().contactRepo.isFriended(it) },
                initial = InboxPolicy(friendedSendersOnly = true),
            ),
        )
        contacts.set(me)
        val sender = "d".repeat(64)
        me.contactRepo.upsert(
            Contact(
                userId = sender, publicKey = "k", displayName = null, isVerified = false, autoRelay = false,
                alwaysSave = false, willingToCache = false, firstSeenMs = 0, lastSeenMs = 0,
            )
        )
        me.messageRepo.insert(stored("m", sender, 1))
        assertFalse(sender in me.feed().first().senders())

        me.contactRepo.setFriended(sender, true)
        assertTrue(sender in withTimeout(5_000) { me.feed().first { it.isNotEmpty() } }.senders())
    }
}
