package com.rumor.mesh.core.protocol

import com.rumor.mesh.core.crypto.CryptoManager
import com.rumor.mesh.core.identity.IdentityProvider
import com.rumor.mesh.core.logging.RumorLog
import com.rumor.mesh.core.model.ContentType
import com.rumor.mesh.core.model.MessagePayload
import com.rumor.mesh.core.model.MessageType
import com.rumor.mesh.core.model.RumorMessage
import com.rumor.mesh.core.platform.Base64Codec
import com.rumor.mesh.core.protocol.GossipEngine.Companion.DEFAULT_BROADCAST_HOPS
import com.rumor.mesh.core.wire.WireJson
import kotlinx.serialization.encodeToString

internal class MessageDeletion(
    private val identityProvider: IdentityProvider,
    private val messageStore: MessageStore,
    private val outbound: OutboundComposer,
) {
    /**
     * Compose a signed delete-on-ACK request for a DIRECT message you
     * either authored or were the recipient of (O40).
     *
     * Returns null if (a) identity is locked, (b) the target message
     * isn't in the local store, or (c) the local userId doesn't match
     * either the target's senderId or recipientId. Anything else is
     * the caller broadcasting a delete they aren't authorized to issue
     * — relays would reject it anyway, so we don't compose.
     */
    suspend fun composeMessageDelete(messageId: String): RumorMessage? {
        val identity = identityProvider.identity.value ?: return null
        val target = messageStore.getById(messageId) ?: return null
        if (identity.userId != target.senderId && identity.userId != target.recipientId) return null

        val issuerPubKeyB64 = com.rumor.mesh.core.platform.Base64Codec.encode(identity.publicKeyBytes)
        val signed = com.rumor.mesh.core.model.messageDeleteSignableBytes(messageId, issuerPubKeyB64)
        val sigBytes = com.rumor.mesh.core.crypto.CryptoManager.sign(signed, identity.privateKeyBytes)
        val payload = com.rumor.mesh.core.model.MessageDeletePayload(
            messageId = messageId,
            issuerPublicKey = issuerPubKeyB64,
            signature = com.rumor.mesh.core.platform.Base64Codec.encode(sigBytes),
        )
        val msg = outbound.buildMessage(
            identity = identity,
            type = MessageType.MESSAGE_DELETE,
            hopsToLive = DEFAULT_BROADCAST_HOPS,
            payload = MessagePayload(ContentType.CONTROL, WireJson.encodeToString(payload)),
        )
        // Purge locally first — the relayed broadcast will purge it
        // everywhere else as it propagates.
        messageStore.deleteById(messageId)
        outbound.enqueueImmediate(msg)
        return msg
    }

    suspend fun handleMessageDelete(msg: RumorMessage) {
        val json = msg.payload?.content ?: return
        val payload = runCatching {
            WireJson.decodeFromString<com.rumor.mesh.core.model.MessageDeletePayload>(json)
        }.getOrNull() ?: return
        val result = MessageDeleteVerifier.verify(payload) { id -> messageStore.getById(id) }
        when (result) {
            is MessageDeleteVerifier.Result.Authorized -> {
                if (result.target != null) {
                    messageStore.deleteById(payload.messageId)
                    RumorLog.i("GossipEngine", "O40 delete applied for ${payload.messageId}")
                }
            }
            is MessageDeleteVerifier.Result.Rejected -> {
                RumorLog.w("GossipEngine", "O40 delete rejected: ${result.reason}")
            }
        }
    }
}
