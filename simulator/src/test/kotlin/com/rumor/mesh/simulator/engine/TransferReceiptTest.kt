package com.rumor.mesh.simulator.engine

import com.rumor.mesh.core.model.ContentType
import com.rumor.mesh.core.model.TransferStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * O232: a sent transfer used to stay IN_PROGRESS forever, holding every chunk.
 * A DM transfer's receiver now answers a finished assembly with a receipt (an
 * empty CHUNK_REQUEST); only that receiver's receipt ends the send.
 */
class TransferReceiptTest {

    private val payload = ByteArray(200_000) { it.toByte() } // 4 chunks

    private suspend fun shuttle(a: SimNode, b: SimNode, seed: Int, until: suspend () -> Boolean) {
        repeat(40) { i ->
            if (until()) return
            a.flushSchedulerToRepo(); b.flushSchedulerToRepo()
            SimTransport(a, b).exchange(kotlin.random.Random(seed + i))
            delay(50)
        }
    }

    @Test
    fun `a delivered DM transfer completes on the sender and frees its chunks`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val sender = SimNode(0, scope)
            val receiver = SimNode(1, scope)
            val id = sender.transferSender.sendFile(receiver.userId, ContentType.FILE, payload) ?: error("sendFile null")
            awaitUntil(what = "the sender to cache the chunks") { sender.chunkRepo.getByTransfer(id).size == 4 }

            shuttle(sender, receiver, 10) { receiver.transferRepo.getById(id)?.status == TransferStatus.COMPLETE }
            awaitUntil(what = "the receiver to assemble the file") {
                receiver.transferRepo.getById(id)?.status == TransferStatus.COMPLETE
            }
            // Before the receipt travels back, the send is still open: the receipt,
            // not the delivery, is what the sender acts on.
            assertEquals(TransferStatus.IN_PROGRESS, sender.transferRepo.getById(id)?.status)

            shuttle(receiver, sender, 100) { sender.transferRepo.getById(id)?.status == TransferStatus.COMPLETE }
            awaitUntil(what = "the receipt to complete the send") {
                sender.transferRepo.getById(id)?.status == TransferStatus.COMPLETE
            }
            awaitUntil(what = "the sender to free its chunks") { sender.chunkRepo.getByTransfer(id).isEmpty() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `a receipt from anyone but the DM recipient ends nothing`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val sender = SimNode(0, scope)
            val receiver = SimNode(1, scope)
            val forger = SimNode(2, scope)
            val id = sender.transferSender.sendFile(receiver.userId, ContentType.FILE, payload) ?: error("sendFile null")
            awaitUntil(what = "the sender to cache the chunks") { sender.chunkRepo.getByTransfer(id).size == 4 }

            // Genuinely signed by the forger's own engine; only the recipient binding can refuse it.
            val forged = forger.gossipEngine.composeTransferReceipt(id, sender.userId) ?: error("receipt null")
            forger.flushSchedulerToRepo()
            SimTransport(forger, sender).exchange(kotlin.random.Random(7))
            awaitUntil(what = "the forged receipt to reach the sender") { sender.knownMessages().any { it.id == forged.id } }
            delay(300) // settle: absence assertion

            assertEquals(TransferStatus.IN_PROGRESS, sender.transferRepo.getById(id)?.status)
            assertEquals("a forged receipt freed the chunks", 4, sender.chunkRepo.getByTransfer(id).size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `one receiver of a broadcast transfer cannot end it for everyone`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val sender = SimNode(0, scope)
            val receiver = SimNode(1, scope)
            val id = sender.transferSender.sendFile(null, ContentType.FILE, payload) ?: error("sendFile null")
            awaitUntil(what = "the sender to cache the chunks") { sender.chunkRepo.getByTransfer(id).size == 4 }

            val receipt = receiver.gossipEngine.composeTransferReceipt(id, sender.userId) ?: error("receipt null")
            receiver.flushSchedulerToRepo()
            SimTransport(receiver, sender).exchange(kotlin.random.Random(9))
            awaitUntil(what = "the receipt to reach the sender") { sender.knownMessages().any { it.id == receipt.id } }
            delay(300) // settle: absence assertion

            assertEquals(TransferStatus.IN_PROGRESS, sender.transferRepo.getById(id)?.status)
            assertTrue("a broadcast's chunks were freed by one receiver", sender.chunkRepo.getByTransfer(id).size == 4)
        } finally {
            scope.cancel()
        }
    }
}
