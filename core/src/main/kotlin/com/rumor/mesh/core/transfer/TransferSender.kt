package com.rumor.mesh.core.transfer

import com.rumor.mesh.core.Clock
import com.rumor.mesh.core.SystemClock
import com.rumor.mesh.core.data.ChunkRecord
import com.rumor.mesh.core.data.ChunkRepository
import com.rumor.mesh.core.data.TransferRecord
import com.rumor.mesh.core.data.TransferRepository
import com.rumor.mesh.core.identity.IdentityProvider
import com.rumor.mesh.core.logging.RumorLog
import com.rumor.mesh.core.model.Chunk
import com.rumor.mesh.core.model.ChunkRequest
import com.rumor.mesh.core.model.ContentType
import com.rumor.mesh.core.model.MessagePayload
import com.rumor.mesh.core.model.MessageType
import com.rumor.mesh.core.model.TransferDirection
import com.rumor.mesh.core.model.TransferStatus
import com.rumor.mesh.core.protocol.GossipEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import com.rumor.mesh.core.platform.Base64Codec
import com.rumor.mesh.core.platform.ConcurrentSet
import com.rumor.mesh.core.wire.WireJson

private const val TAG = "TransferSender"

/**
 * Outbound side of chunked transfers. Chunks data, enqueues metadata + chunks
 * through the gossip engine, and retransmits on CHUNK_REQUEST NACKs.
 *
 * Pairs with [TransferAssembler] on the receive side.
 */
class TransferSender(
    private val gossipEngine: GossipEngine,
    private val identityProvider: IdentityProvider,
    private val transferRepo: TransferRepository,
    private val chunkRepo: ChunkRepository,
    // O159: injected so a test owns the lifetime instead of inheriting a
    // process-lived IO scope. Default keeps every production call site unchanged.
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
    private val clock: Clock = SystemClock,
) {

    /**
     * O18: transferIds the receiver explicitly cancelled. Inbound chunk-
     * requests for these are ignored — sender stops queuing retransmits
     * and marks the transfer ABANDONED on the next chunk-request that
     * would otherwise have fired.
     */
    private val cancelledByReceiver = ConcurrentSet<String>()

    // O232: a broadcast transfer has many receivers, so one receiver's cancel
    // only stops serving that receiver — "$transferId/$userId".
    private val optedOutReceivers = ConcurrentSet<String>()

    init {
        scope.launch {
            gossipEngine.incomingMessages.collect { msg ->
                val localId = identityProvider.identity.value?.userId ?: return@collect
                if (msg.recipientId != localId) return@collect
                when (msg.type) {
                    MessageType.CHUNK_REQUEST -> {
                        val req = runCatching {
                            WireJson.decodeFromString<ChunkRequest>(msg.payload?.content ?: return@collect)
                        }.getOrNull() ?: return@collect
                        handleChunkRequest(req, requesterId = msg.senderId)
                    }
                    MessageType.TRANSFER_CANCEL -> {
                        val cancel = runCatching {
                            WireJson.decodeFromString<com.rumor.mesh.core.model.TransferCancel>(
                                msg.payload?.content ?: return@collect
                            )
                        }.getOrNull() ?: return@collect
                        onTransferCancel(cancel.transferId, cancellerId = msg.senderId)
                    }
                    else -> {}
                }
            }
        }
    }

    /**
     * O18 receiver-initiated cancel. Extracted from the inbound collector so
     * the behaviour is reachable (and testable, O159) without driving a flow.
     */
    internal suspend fun onTransferCancel(transferId: String, cancellerId: String) {
        // O232: the cancel is signed by whoever sent it, so it must come from
        // this transfer's receiver; otherwise any node could stop our resends.
        val transfer = transferRepo.getById(transferId) ?: return
        if (transfer.direction != TransferDirection.SENDING) return
        val recipient = transfer.recipientId
        if (recipient == null) {
            optedOutReceivers.add("$transferId/$cancellerId")
            return
        }
        if (cancellerId != recipient) {
            RumorLog.w(TAG, "Ignoring TRANSFER_CANCEL for ${transferId.take(8)}… from a non-recipient")
            return
        }
        cancelledByReceiver.add(transferId)
        finish(transferId, TransferStatus.ABANDONED)
    }

    /** Ends a send and frees its chunks; only an IN_PROGRESS send can end. */
    private suspend fun finish(transferId: String, status: TransferStatus) {
        val existing = transferRepo.getById(transferId) ?: return
        if (existing.status != TransferStatus.IN_PROGRESS) return
        transferRepo.updateStatus(transferId, status, clock.now())
        chunkRepo.deleteAllForTransfer(transferId)
    }

    /**
     * O232/O249, from the runtime's prune loop. A send nobody confirmed stops
     * being served after [SEND_SERVE_WINDOW_MS]: a broadcast has no receiver set
     * to wait for, so it is COMPLETE; an unconfirmed DM is ABANDONED. Then every
     * finished transfer, sent or received, is deleted [RECORD_RETENTION_MS]
     * after it finished.
     */
    suspend fun pruneMaintenance() {
        val now = clock.now()
        for (t in transferRepo.observeByStatus(TransferStatus.IN_PROGRESS).first()) {
            if (t.direction != TransferDirection.SENDING || now - t.startedAtMs < SEND_SERVE_WINDOW_MS) continue
            finish(t.transferId, if (t.recipientId == null) TransferStatus.COMPLETE else TransferStatus.ABANDONED)
        }
        transferRepo.pruneOlderThan(now - RECORD_RETENTION_MS)
    }

    suspend fun sendFile(
        recipientId: String?,
        contentType: ContentType,
        data: ByteArray,
        mimeType: String? = null,
        title: String? = null,
    ): String? {
        if (data.isEmpty()) return null
        val identity = identityProvider.identity.value ?: return null

        val (metadata, chunks) = Chunker.chunk(data, contentType, mimeType, title, recipientId)

        transferRepo.upsert(
            TransferRecord(
                transferId = metadata.transferId,
                direction = TransferDirection.SENDING,
                contentType = metadata.contentType,
                mimeType = metadata.mimeType,
                title = metadata.title,
                totalBytes = metadata.totalBytes,
                totalChunks = metadata.totalChunks,
                chunkSize = metadata.chunkSize,
                contentHash = metadata.contentHash,
                recipientId = recipientId,
                senderId = identity.userId,
                startedAtMs = clock.now(),
                completedAtMs = null,
                status = TransferStatus.IN_PROGRESS,
            )
        )
        chunkRepo.insertAll(chunks.map { c ->
            ChunkRecord(
                transferId = metadata.transferId,
                chunkIndex = c.chunkIndex,
                data = Base64Codec.decode(c.data),
                receivedAtMs = null,
                ackedAtMs = null,
            )
        })

        gossipEngine.composeOutbound(
            type = MessageType.TRANSFER_METADATA,
            payload = MessagePayload(ContentType.CONTROL, WireJson.encodeToString(metadata)),
            recipientId = recipientId,
        )
        for (chunk in chunks) {
            gossipEngine.composeOutbound(
                type = MessageType.CHUNK,
                payload = MessagePayload(ContentType.CONTROL, WireJson.encodeToString(chunk)),
                recipientId = recipientId,
            )
        }

        RumorLog.i(TAG, "Sending ${metadata.transferId.take(8)}… (${metadata.totalChunks} chunks, ${data.size}B)")
        return metadata.transferId
    }

    internal suspend fun handleChunkRequest(req: ChunkRequest, requesterId: String) {
        // O18: the receiver-cancelled guard lives here rather than at the one
        // call site that used to hold it, so any future path into this handler
        // inherits it instead of relying on each caller to remember. (Keeping a
        // security-relevant check at its call site is how an invariant ends up
        // safe only by accident — see SourceInvariantTest's O5a guards.)
        if (req.transferId in cancelledByReceiver) return
        if ("${req.transferId}/$requesterId" in optedOutReceivers) return
        val transfer = transferRepo.getById(req.transferId) ?: return
        if (transfer.direction != TransferDirection.SENDING) return
        if (transfer.status == TransferStatus.COMPLETE || transfer.status == TransferStatus.ABANDONED) return
        if (req.missingIndices.isEmpty()) {
            // O232: the receipt. Only the DM's own recipient can end the send; a
            // broadcast has many receivers, so one of them having it all ends nothing.
            if (transfer.recipientId != null && requesterId == transfer.recipientId) {
                finish(req.transferId, TransferStatus.COMPLETE)
            }
            return
        }

        val cached = chunkRepo.getByTransfer(req.transferId).associateBy { it.chunkIndex }
        val toResend = req.missingIndices.filter { it in cached }
        RumorLog.i(TAG, "NACK from ${requesterId.take(8)}…: resending ${toResend.size} chunks")

        for (index in toResend) {
            val entity = cached[index] ?: continue
            val chunk = Chunk(
                transferId = req.transferId,
                chunkIndex = index,
                totalChunks = transfer.totalChunks,
                data = Base64Codec.encode(entity.data),
                // O100: retransmits carry the content-group tag too, so a repaired
                // chunk stays interchangeable across seeders (matches Chunker.chunk).
                contentHash = transfer.contentHash,
            )
            gossipEngine.composeOutbound(
                type = MessageType.CHUNK,
                payload = MessagePayload(ContentType.CONTROL, WireJson.encodeToString(chunk)),
                recipientId = transfer.recipientId,
            )
        }
    }

    companion object {
        // O55: receivers can be out of reach for days; a week of serving resends
        // is the window for them to come back before the chunks are dropped.
        const val SEND_SERVE_WINDOW_MS = 7L * 24 * 60 * 60 * 1000
        const val RECORD_RETENTION_MS = 30L * 24 * 60 * 60 * 1000
    }
}
