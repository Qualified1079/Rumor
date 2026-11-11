package com.rumor.mesh.core.protocol

import com.rumor.mesh.core.identity.IdentityProvider
import com.rumor.mesh.core.model.ChunkRequest
import com.rumor.mesh.core.model.ContentType
import com.rumor.mesh.core.model.MessagePayload
import com.rumor.mesh.core.model.MessageType
import com.rumor.mesh.core.model.RumorMessage
import com.rumor.mesh.core.protocol.GossipEngine.Companion.DEFAULT_DIRECT_HOPS
import com.rumor.mesh.core.wire.WireJson
import kotlinx.serialization.encodeToString

internal class TransferControl(
    private val identityProvider: IdentityProvider,
    private val outbound: OutboundComposer,
) {
    fun composeChunkRequest(
        transferId: String,
        missingIndices: List<Int>,
        originalSenderId: String,
    ): RumorMessage? {
        val identity = identityProvider.identity.value ?: return null
        val body = WireJson.encodeToString(ChunkRequest(transferId, missingIndices))
        val msg = outbound.buildMessage(
            identity = identity,
            type = MessageType.CHUNK_REQUEST,
            hopsToLive = DEFAULT_DIRECT_HOPS,
            payload = MessagePayload(ContentType.CONTROL, body),
            recipientId = originalSenderId,
        )
        outbound.enqueueImmediate(msg)
        return msg
    }

    /**
     * O18: tell the original sender of a chunked transfer to abandon it.
     * The receiver calls this when the user hits Cancel; the sender stops
     * responding to chunk-requests for [transferId] on receipt.
     */
    fun composeTransferCancel(
        transferId: String,
        originalSenderId: String,
    ): RumorMessage? {
        val identity = identityProvider.identity.value ?: return null
        val body = WireJson.encodeToString(
            com.rumor.mesh.core.model.TransferCancel(transferId = transferId)
        )
        val msg = outbound.buildMessage(
            identity = identity,
            type = MessageType.TRANSFER_CANCEL,
            hopsToLive = DEFAULT_DIRECT_HOPS,
            payload = MessagePayload(ContentType.CONTROL, body),
            recipientId = originalSenderId,
        )
        outbound.enqueueImmediate(msg)
        return msg
    }
}
