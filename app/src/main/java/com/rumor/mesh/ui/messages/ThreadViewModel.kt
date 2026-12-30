package com.rumor.mesh.ui.messages

import com.rumor.mesh.ui.capForDisplay

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.rumor.mesh.core.block.BlockManager
import com.rumor.mesh.core.crypto.CryptoManager
import com.rumor.mesh.core.crypto.CryptoManager.fromBase64
import com.rumor.mesh.core.identity.IdentityManager
import com.rumor.mesh.core.logging.RumorLog
import com.rumor.mesh.core.identity.LocalIdentity
import com.rumor.mesh.core.model.MessageType
import com.rumor.mesh.core.model.PeerPresence
import com.rumor.mesh.core.model.RumorMessage
import com.rumor.mesh.core.policy.DisplayFilter
import com.rumor.mesh.core.protocol.MessageStore
import com.rumor.mesh.core.routing.OnlineStatusTracker
import com.rumor.mesh.core.model.displayTimeMs
import com.rumor.mesh.core.wire.CompressedPaddedCodec
import com.rumor.mesh.core.wire.hlcTimestamp
import com.rumor.mesh.core.wire.PaddingBuckets
import com.rumor.mesh.core.wire.compressionAad
import com.rumor.mesh.core.wire.compressionOriginalLength
import com.rumor.mesh.core.wire.isCompressed
import com.rumor.mesh.data.ContactDao
import com.rumor.mesh.data.ContactEntity
import com.rumor.mesh.service.MeshControllerHolder
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ThreadHeader(
    val peerId: String,
    val contact: ContactEntity?,
    val presence: PeerPresence?,
    val isBlocked: Boolean,
)

/** A message ready for display — body text already decrypted (if possible). */
data class DisplayMessage(
    val raw: RumorMessage,
    /** Displayable body: decrypted plaintext, "[sent]", "[decryption failed]", or control label. */
    val body: String,
    val isFromMe: Boolean,
)

/**
 * Per-peer DM view. The peer ID is set once via [bind] from the screen.
 *
 * Compose passes the peer ID through navigation arguments; the ViewModel
 * holds it in a StateFlow so the read streams reactively switch when the
 * user opens a different thread.
 *
 * DM decryption happens here. For messages addressed to the local user,
 * the X25519 shared secret is derived from the local private key and the
 * per-message ephemeral public key embedded in [RumorMessage.encryptedPayload].
 * Messages composed locally (senderId == local userId) cannot be decrypted
 * because the ephemeral private key is discarded after sending.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ThreadViewModel(
    private val messageStore: MessageStore,
    private val contactDao: ContactDao,
    private val onlineStatusTracker: OnlineStatusTracker,
    private val identityManager: IdentityManager,
    private val controllerHolder: MeshControllerHolder,
    private val displayFilter: DisplayFilter,
    private val blockManager: BlockManager,
) : ViewModel() {

    private val _peerId = MutableStateFlow<String?>(null)

    val messages: StateFlow<List<DisplayMessage>> =
        combine(_peerId, identityManager.identity) { p, i -> p to i }
            .flatMapLatest { (peerId, identity) ->
                if (peerId == null || identity == null) {
                    flowOf(emptyList())
                } else {
                    displayFilter.visible(target = 500) {
                        messageStore.observeThread(identity.userId, peerId, it)
                    }.map { msgs ->
                        // O95: display order is (hlc, id) — causal, survives broken
                        // wall clocks. Pre-HLC messages fall back to displayTimeMs
                        // (≈ HLC wall for accurate clocks, so mixing is coherent).
                        // The hlc wall is clamped against receivedAtMs (local ground
                        // truth) so a forged far-future stamp can't pin a message to
                        // the bottom of the thread — preserves the G32 property the
                        // raw stamp would lose. 48h slack covers legit sender skew.
                        msgs.sortedWith(
                            compareBy(
                                {
                                    val h = it.hlcTimestamp?.wallMs ?: return@compareBy it.displayTimeMs
                                    minOf(h, it.receivedAtMs + HLC_DISPLAY_SLACK_MS)
                                },
                                { it.hlcTimestamp?.counter ?: 0 },
                                { it.id },
                            )
                        ).map { msg -> msg.toDisplay(identity) }
                    }
                }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val header: StateFlow<ThreadHeader?> =
        _peerId.flatMapLatest { peerId ->
            if (peerId == null) flowOf(null)
            else combine(
                contactDao.observeAll().map { all -> all.firstOrNull { it.userId == peerId } },
                onlineStatusTracker.statuses,
                blockManager.blocked,
            ) { contact, statuses, blocked ->
                ThreadHeader(peerId, contact, statuses[peerId], peerId in blocked)
            }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun bind(peerId: String) {
        _peerId.update { peerId }
    }

    /** O164: false when the service isn't bound — caller keeps the user's text. */
    fun send(text: String): Boolean {
        val peer = _peerId.value ?: return false
        if (text.isBlank()) return false
        if (!controllerHolder.isBound()) return false
        controllerHolder.controller().sendDirect(peer, text.trim())
        return true
    }

    fun block(userId: String, durationMin: Long?, reason: String?) {
        viewModelScope.launch { blockManager.block(userId, durationMin?.times(60_000), reason) }
    }

    /** [onStillBlocked] runs when a subscribed blocklist keeps them blocked. */
    fun unblock(userId: String, onStillBlocked: () -> Unit) {
        viewModelScope.launch { if (!blockManager.unblock(userId)) onStillBlocked() }
    }

    fun markAllRead() {
        viewModelScope.launch {
            messages.value
                .filter { !it.raw.isRead }
                .forEach { messageStore.markRead(it.raw.id) }
        }
    }

    // ── Decryption ────────────────────────────────────────────────────────────

    private fun RumorMessage.toDisplay(identity: LocalIdentity): DisplayMessage {
        val isFromMe = senderId == identity.userId
        val ct = encryptedPayload
        val body = when {
            type == MessageType.TRANSFER_METADATA -> "[transfer]"
            ct == null -> payload?.content ?: ""
            isFromMe -> controllerHolder.controller().sentPlaintextFor(id) ?: "[sent]"
            else -> decryptPayload(this, ct, identity.privateKeyBytes)
        }
        // O112: cap what the composer ever hands to Compose Text — a huge
        // unbroken payload (plaintext broadcast or decrypted DM) otherwise
        // wedges the native line-breaker on the main thread (ANR).
        return DisplayMessage(raw = this, body = body.capForDisplay(), isFromMe = isFromMe)
    }

    /**
     * Wire format: "{ephemeralPubKeyBase64}.{ivAndCiphertextBase64}"
     * Shared secret = X25519(localPrivKey, ephemeralPub).
     *
     * O76 path: when `_ext.c = true`, the plaintext bytes coming out of
     * AES-GCM are a padded deflate stream — unpad with originalLength
     * (recovered from `_ext.cl`, integrity-bound via AAD) then inflate.
     * The AAD must be `compressionAad(originalLength)` or the GCM tag
     * check fails.
     */
    private fun decryptPayload(msg: RumorMessage, encryptedPayload: String, localPrivKey: ByteArray): String =
        runCatching {
            val dotIdx = encryptedPayload.indexOf('.')
            require(dotIdx > 0) { "malformed payload" }
            val ephemeralPub = encryptedPayload.substring(0, dotIdx).fromBase64()
            // O91: localPrivKey is the Ed25519 identity seed; derive the X25519
            // private (SHA-512(seed)[0:32], RFC 7748 clamped) before DH. Mirrors
            // the conversion in GossipEngine.composeDirect on the sender's
            // recipientPublicKey — both sides MUST apply the matching map or
            // the agreement secrets disagree (per Ed25519AsX25519RoundtripTest).
            val localX25519Priv = CryptoManager.ed25519ToX25519PrivateSeed(localPrivKey)
            val sharedKey = try {
                CryptoManager.x25519Agreement(localX25519Priv, ephemeralPub)
            } finally {
                // The derived X25519 private is as sensitive as the seed it came from;
                // zero it as soon as the agreement is done with it.
                localX25519Priv.fill(0)
            }
            try {
                val ct = CryptoManager.AesGcmCiphertext.fromBase64(encryptedPayload.substring(dotIdx + 1))
                val aad = if (msg.isCompressed) compressionAad(msg.compressionOriginalLength) else ByteArray(0)
                val decrypted = CryptoManager.aesGcmDecrypt(ct, sharedKey, aad)
                if (msg.isCompressed) {
                    val inflated = CompressedPaddedCodec.decodeFromWire(
                        bytes = decrypted,
                        originalLength = msg.compressionOriginalLength,
                        maxOutputBytes = PaddingBuckets.MAX_SINGLE_MESSAGE,
                    ) ?: run {
                        RumorLog.w("ThreadViewModel", "DM decompress failed for msg ${msg.id}")
                        return "[decompression failed]"
                    }
                    inflated.decodeToString()
                } else {
                    decrypted.toString(Charsets.UTF_8)
                }
            } finally {
                // O39: zero the derived AES key on the way out. localPrivKey is the
                // long-term static — caller owns its lifecycle; we don't touch it.
                sharedKey.fill(0)
            }
        }.getOrElse {
            RumorLog.w("ThreadViewModel", "DM decrypt failed for msg ${msg.id}", it)
            "[decryption failed]"
        }

    companion object {
        const val HLC_DISPLAY_SLACK_MS = 48 * 3600_000L
    }
}
