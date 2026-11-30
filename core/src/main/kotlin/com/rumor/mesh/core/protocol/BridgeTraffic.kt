package com.rumor.mesh.core.protocol

import com.rumor.mesh.core.crypto.CryptoManager.toBase64
import com.rumor.mesh.core.identity.IdentityProvider
import com.rumor.mesh.core.logging.RumorLog
import com.rumor.mesh.core.model.BridgeVouchedPayload
import com.rumor.mesh.core.model.ContentType
import com.rumor.mesh.core.model.MessagePayload
import com.rumor.mesh.core.model.MessageType
import com.rumor.mesh.core.model.RumorMessage
import com.rumor.mesh.core.model.TrustLevel
import com.rumor.mesh.core.platform.ConcurrentMap
import com.rumor.mesh.core.platform.Uuid
import com.rumor.mesh.core.protocol.GossipEngine.Companion.BRIDGE_UNSIGNED
import com.rumor.mesh.core.protocol.GossipEngine.Companion.DEFAULT_BROADCAST_HOPS
import com.rumor.mesh.core.wire.WireJson
import com.rumor.mesh.plugin.DmEnvelopeRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString

private const val TAG = "GossipEngine"

internal class BridgeTraffic(
    private val identityProvider: IdentityProvider,
    private val dmEnvelopeRegistry: DmEnvelopeRegistry,
    private val clock: com.rumor.mesh.core.Clock,
    private val scope: CoroutineScope,
    private val outbound: OutboundComposer,
    private val ingestFromLocalBridge: suspend (RumorMessage) -> Unit,
) {
    /**
     * TOFU-pinned sender pubkey per bridged-DM senderUserId. First call to
     * [injectBridgedDm] for a given senderUserId records the pubkey; subsequent
     * calls with a different pubkey are dropped as a key-swap attempt by the
     * bridge plugin. See CLAUDE.md A4 — proper handling needs a re-verification
     * UI flow; until then we fail closed.
     */
    private val bridgedSenderPins = ConcurrentMap<String, ByteArray>()

    /**
     * Deliver an encrypted DM received from a bridge's external network to the local
     * recipient's inbox.
     *
     * Security constraints enforced here (O5a):
     * 1. Envelope is looked up by [senderUserId] prefix from the local registry — never
     *    from the wire-asserted [envelopeId]. If the derived id doesn't match [envelopeId],
     *    the message is dropped (downgrade attack prevention).
     * 2. [BRIDGE_UNSIGNED] sentinel + [MessageSource.LOCAL_BRIDGE] → [TrustLevel.BRIDGED].
     *    The BRIDGED trust level prevents re-relay onto the signed Rumor mesh.
     * 3. The ciphertext is stored as-is; the recipient's UI decrypts at read time using
     *    the registered envelope — this node never holds the plaintext.
     */
    fun injectBridgedDm(
        recipientUserId: String,
        senderUserId: String,
        senderPubKey: ByteArray,
        ciphertext: ByteArray,
        envelopeId: String,
        sourcePluginId: String,
    ) {
        // L2: a plugin may not fabricate DMs addressed to anyone but the local user.
        // Without this check a malicious plugin could plant entries in the local inbox
        // attributed to arbitrary third-party recipients ("X sent Y this message").
        val localId = identityProvider.identity.value?.userId
        if (localId == null || recipientUserId != localId) {
            RumorLog.w(TAG, "injectBridgedDm: recipientUserId is not the local user " +
                "(got='$recipientUserId' local='${localId ?: "(locked)"}'); dropping")
            return
        }
        val envelope = dmEnvelopeRegistry.forRecipient(senderUserId)
        if (envelope == null) {
            RumorLog.w(TAG, "injectBridgedDm: no envelope registered for sender prefix of '$senderUserId'; dropping")
            return
        }
        if (envelope.envelopeId != envelopeId) {
            RumorLog.w(TAG, "injectBridgedDm: envelopeId mismatch " +
                "(derived='${envelope.envelopeId}' asserted='$envelopeId'); dropping")
            return
        }
        // H2 (TOFU): pin the senderUserId → senderPubKey mapping on first sight. A
        // bridge plugin substituting a pubkey on subsequent messages from the same
        // remote user would enable a key-swap attack against any envelope whose
        // decrypt() uses senderPubKey as ECDH input.
        val existingPin = bridgedSenderPins.putIfAbsent(senderUserId, senderPubKey)
        if (existingPin != null && !existingPin.contentEquals(senderPubKey)) {
            RumorLog.w(TAG, "injectBridgedDm: senderPubKey TOFU mismatch for '$senderUserId' " +
                "(plugin=$sourcePluginId); dropping — bridged contact needs re-verification")
            return
        }
        val encPayload = "${envelope.envelopeId}:${ciphertext.toBase64()}"
        val msg = RumorMessage(
            id               = Uuid.randomHex32(),
            senderId         = senderUserId,
            senderPublicKey  = senderPubKey.toBase64(),
            sequenceNumber   = clock.now(),
            sentAtMs         = clock.now(),
            type             = MessageType.DIRECT,
            hopsToLive              = 1,  // BRIDGED trust prevents relay; hopsToLive=1 is belt-and-suspenders
            encryptedPayload = encPayload,
            recipientId      = recipientUserId,
            signature        = BRIDGE_UNSIGNED,  // → LOCAL_BRIDGE source → TrustLevel.BRIDGED
        )
        scope.launch {
            RumorLog.d(TAG, "Injecting bridged DM from $sourcePluginId: ${msg.id.take(8)}…")
            ingestFromLocalBridge(msg)
        }
    }

    /**
     * Compose and broadcast a [MessageType.BRIDGE_VOUCHED] envelope (O17).
     * Called by a bridge plugin when it wants to propagate foreign-network
     * content across the Rumor mesh beyond its direct peers. The outer message
     * is signed by the local (bridge) Rumor key in the usual way; the
     * [BridgeVouchedPayload] carries the foreign-network framing.
     *
     * Trust model: the outer Ed25519 signature certifies "this bridge
     * received this content from {originNetwork}." It does NOT vouch for
     * content authenticity — the foreign sender is not a Rumor user. The
     * display layer (O47) MUST render this as "via {bridge} from
     * {originNetwork}:{senderId}" so users don't conflate it with native
     * Rumor authenticity.
     */
    fun composeBridgeVouched(
        originNetwork: String,
        originSenderId: String,
        originContentType: ContentType,
        payload: String,
        originSignatureIfAny: String? = null,
        receivedAtMs: Long = clock.now(),
    ): RumorMessage? {
        val identity = identityProvider.identity.value ?: return null
        val body = BridgeVouchedPayload(
            originNetwork = originNetwork,
            originSenderId = originSenderId,
            originSignatureIfAny = originSignatureIfAny,
            originContentType = originContentType,
            payload = payload,
            receivedAtMs = receivedAtMs,
        )
        val msg = outbound.buildMessage(
            identity = identity,
            type = MessageType.BRIDGE_VOUCHED,
            hopsToLive = DEFAULT_BROADCAST_HOPS,
            payload = MessagePayload(originContentType, WireJson.encodeToString(body)),
        )
        outbound.enqueueImmediate(msg)
        return msg
    }
}
