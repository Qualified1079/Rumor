package com.rumor.mesh.core.protocol

import com.rumor.mesh.core.crypto.CryptoManager
import com.rumor.mesh.core.crypto.CryptoManager.fromBase64
import com.rumor.mesh.core.data.ContactRepository
import com.rumor.mesh.core.data.MessageRepository
import com.rumor.mesh.core.logging.RumorLog
import com.rumor.mesh.core.model.Contact
import com.rumor.mesh.core.model.MessageType
import com.rumor.mesh.core.model.RumorMessage
import com.rumor.mesh.core.mode.ModeState
import com.rumor.mesh.core.wire.roomPostingCertJson
import com.rumor.mesh.core.wire.roomRoutingTag
import kotlinx.coroutines.flow.Flow
import com.rumor.mesh.core.platform.AtomicCounter

private const val TAG = "MessageStore"
private const val DEFAULT_BROADCAST_HOPS = 7
private const val MANUAL_RELAY_BOOST = 2
private const val MAX_MESSAGES = 50_000
private const val EVICT_BATCH = 500
// Upper bound on distinct per-sender rate buckets held at once (§2 memory-DoS fix).
private const val MAX_RATE_BUCKETS = 10_000
// The cache-depth multiplier now lives per-mode in ModeEnvelope
// (storageCacheBoost: MOBILE=1, STATIC=4 [= the old STATIC_CACHE_BOOST], FREE=8).

/**
 * Persistence + ingest gateway between the wire and the application
 * layer. Three jobs:
 *
 *  1. **Dedup-gated ingest.** Inbound messages pass through
 *     [DuplicateFilter] before signature verification or persistence
 *     happens — saves the most expensive work on already-seen ids.
 *  2. **Signature verification.** Every non-bridge message gets its
 *     Ed25519 signature verified against the embedded
 *     `senderPublicKey` before storage. Failures bump
 *     [sigFailureCount] and the message is dropped — never persisted.
 *  3. **Size-capped persistence + eviction.** Holds up to
 *     [MAX_MESSAGES] (boosted by [STATIC_CACHE_BOOST] for static
 *     nodes that serve longer-offline peers); on overflow,
 *     [evictOldest] drops [EVICT_BATCH] of the oldest non-always-save
 *     records.
 *
 * Also exposes a per-sender [INGEST_BUDGET_PER_SEC] token bucket (O16)
 * so a single sender can't burn unbounded CPU + storage at this node.
 * The relay path NEVER goes through this rate gate — only ingest.
 *
 * Relay path uses [decrementHops] which is rate-unconstrained: relays
 * are shared infrastructure; we propagate everything, just trim the
 * TTL by one.
 */
class MessageStore(
    private val messageRepo: MessageRepository,
    private val contactRepo: ContactRepository,
    private val duplicateFilter: DuplicateFilter,
    private val modeState: ModeState? = null,
    private val clock: com.rumor.mesh.core.Clock = com.rumor.mesh.core.SystemClock,
) {
    /**
     * O40 — purge a specific id from the local store. The id stays in
     * the dedup set so the same ciphertext can't be re-ingested via
     * gossip exchange. No-op if the id isn't present.
     */
    suspend fun deleteById(id: String) {
        messageRepo.deleteById(id)
        // Dedup set already records the id (it was previously ingested).
    }

    /** Read access for callers that compose by id (O40 delete-on-ACK authorization check). */
    suspend fun getById(id: String): RumorMessage? = messageRepo.getById(id)
    private val _sigFailures = AtomicCounter()
    private val _rateLimited = AtomicCounter()
    /** Count of messages dropped due to invalid Ed25519 signatures. */
    val sigFailureCount: Long get() = _sigFailures.get()
    /** Count of messages dropped at ingest because the sender exceeded the per-sender token bucket (O16). */
    val rateLimitedCount: Long get() = _rateLimited.get()

    /**
     * O16 per-sender token bucket. Caps the rate at which any single sender
     * can consume our ingest CPU + storage. Generous threshold ([INGEST_BUDGET_PER_SEC])
     * so high-traffic legitimate nodes aren't false-positived; tight enough that
     * a spammer or compromised plugin can't monopolise either resource.
     *
     * Relay path is NOT gated by this — only `MessageStore.ingest`. A sender
     * we rate-limit at ingest still has their messages relayed by others; this
     * only stops them consuming OUR local resources.
     */
    // SynchronizedObject so each Bucket can act as its own atomicfu monitor on
    // every platform. Mutations of windowStartMs / count are under that monitor;
    // happens-before via synchronized makes @Volatile redundant.
    private class Bucket(var windowStartMs: Long, var count: Int) : kotlinx.atomicfu.locks.SynchronizedObject()
    // BoundedFifoMap, not an unbounded ConcurrentMap: a Sybil attacker minting a
    // fresh senderId per message would otherwise grow this without limit (one
    // Bucket per distinct sender string = a memory-growth DoS). FIFO eviction
    // caps it; an evicted sender just gets a fresh rate window, which is harmless.
    private val buckets = com.rumor.mesh.core.platform.BoundedFifoMap<String, Bucket>(MAX_RATE_BUCKETS)
    private val INGEST_BUDGET_PER_SEC = 100
    private val INGEST_WINDOW_MS = 1_000L

    private fun acceptForRate(senderId: String, nowMs: Long): Boolean {
        val b = buckets.get(senderId) ?: Bucket(nowMs, 0).also { buckets.put(senderId, it) }
        return kotlinx.atomicfu.locks.synchronized(b) {
            if (nowMs - b.windowStartMs >= INGEST_WINDOW_MS) {
                b.windowStartMs = nowMs
                b.count = 0
            }
            if (b.count >= INGEST_BUDGET_PER_SEC) {
                false
            } else {
                b.count++
                true
            }
        }
    }

    /**
     * Ingest a message from a gossip exchange.
     * Returns true if the message was new and should be forwarded/flooded.
     */
    /**
     * [persist] = false runs the full verify pipeline and records the id as
     * seen but skips the durable store — for ephemeral control traffic
     * (SELF_PRESENCE) and verified self-echoes, where "known" matters for
     * summaries/want-sets but archiving is pure bloat (field-found 2026-07-18:
     * stores were 99% beacons, and unrecorded echoes re-shipped ~400KB/round
     * forever via the RBSR diff).
     */
    suspend fun ingest(msg: RumorMessage, persist: Boolean = true): Boolean {
        // §2 ORDERING IS SECURITY-CRITICAL. Nothing keyed on unverified wire data
        // may commit persistent state before the Ed25519 check. In particular the
        // dedup filter is only *checked* (not recorded) here — recording an id
        // before verification let a forged, bad-signature message carrying a
        // target's real id permanently mark that id "seen", so the genuine signed
        // message later dropped as a duplicate. A pure targeted-censorship
        // primitive. Order must stay: check-only dedup → verify sig → verify
        // identity → rate-limit → COMMIT (record dedup + persist).

        // 1. Check-only dedup. Commits no "seen" state — a later forgery can't be
        //    what burned the id.
        if (duplicateFilter.mightBeSeen(msg.id)) return false

        // 2. Signature verification. A forgery must never reach the record step.
        val pubKeyBytes = msg.senderPublicKey.fromBase64()
        val payload = signableBytes(msg)
        val sigBytes = msg.signature.fromBase64()
        if (!CryptoManager.verify(payload, sigBytes, pubKeyBytes)) {
            RumorLog.w(TAG, "Dropping message ${msg.id.take(8)}: invalid signature")
            _sigFailures.incrementAndGet()
            // Deliberately do NOT record the id — leave it available for the
            // genuine message that may still arrive via an honest path.
            return false
        }

        // 3. Identity binding. The signature proves the holder of senderPublicKey
        //    signed this, but not that senderId belongs to that key. Enforce the
        //    identity model (userId = SHA-256(pubkey)) so senderId is authenticated
        //    — otherwise the per-sender rate bucket below keys on a field the
        //    attacker can rotate freely with a single keypair.
        if (msg.senderId != CryptoManager.publicKeyToUserId(pubKeyBytes)) {
            RumorLog.w(TAG, "Dropping message ${msg.id.take(8)}: senderId does not match senderPublicKey")
            _sigFailures.incrementAndGet()
            return false
        }

        // 3b. O144 canonicalization defense (partial, non-wire). signableBytes
        //    concatenates the trailing free-string fields (content /
        //    encryptedPayload / recipientId) with NO delimiters, so a relay can
        //    re-partition them while keeping a valid signature — e.g. truncate a
        //    signed broadcast by pushing its suffix into encryptedPayload, or
        //    shift bytes across the encryptedPayload↔recipientId boundary on a
        //    DM. The full fix is a length-prefixed v2 transcript (wire-affecting,
        //    tracked as O144); these per-type shape checks close the practical
        //    splices now without a wire bump. Every legit composeX path already
        //    satisfies them (verified: buildMessage defaults + composeBroadcast /
        //    composeDirect / composeRoomMessage), so a message that fails one is
        //    anomalous — an honest sender never produces it.
        //
        //    recipientId, when present, is always a Rumor userId (64-hex) — so a
        //    spliced value pushed into it can't survive this shape check.
        if (msg.recipientId != null && !CryptoManager.isValidUserId(msg.recipientId)) {
            RumorLog.w(TAG, "Dropping message ${msg.id.take(8)}: malformed recipientId (splice?)")
            _sigFailures.incrementAndGet()
            return false
        }
        //    A broadcast is plaintext with no recipient; any encryptedPayload or
        //    recipientId is the truncation-splice shape.
        if (msg.type == com.rumor.mesh.core.model.MessageType.BROADCAST &&
            (msg.encryptedPayload != null || msg.recipientId != null)
        ) {
            RumorLog.w(TAG, "Dropping broadcast ${msg.id.take(8)}: carries encryptedPayload/recipientId (splice?)")
            _sigFailures.incrementAndGet()
            return false
        }

        // 4. O16 per-sender token bucket, now on an AUTHENTICATED senderId: minting
        //    a fresh budget requires a fresh keypair (the Sybil floor per O27/O60),
        //    not merely a different string. Relay path is unaffected — this only
        //    caps what a sender consumes of OUR local ingest resources.
        if (!acceptForRate(msg.senderId, clock.now())) {
            _rateLimited.incrementAndGet()
            RumorLog.d(TAG, "Rate-limit drop from ${msg.senderId.take(8)}… (>$INGEST_BUDGET_PER_SEC/s)")
            return false
        }

        // O186/O36: the ungoverned global feed is text-only, enforced as a drop
        // before enqueue. A ROOM_MESSAGE carrying a plaintext `payload` is
        // feed-class by construction — every *governed* room is ENCRYPTED (O155),
        // so it arrives as `encryptedPayload` and is untouched here; its media
        // policy is its creator's to set (`RoomCreate.allowMedia`).
        //
        // Deliberately placed BEFORE the record-as-seen commit, unlike O132's
        // size drop, and the difference is load-bearing: `contentType` is NOT in
        // the signed transcript (signableBytes covers payload.content but not
        // contentType / filename / mimeType / sizeBytes — see O212). So a relay
        // can flip a legitimate TEXT post to IMAGE without breaking its
        // signature. If this drop burned the id, that flip would blackhole the
        // genuine post for every downstream node — the §2 censorship primitive,
        // rebuilt. Leaving the id unrecorded costs a re-offer (self-limiting,
        // per the O92/O108 re-request philosophy) and costs nothing else.
        // Once O212 signs contentType this can move below the commit.
        if (msg.type == com.rumor.mesh.core.model.MessageType.ROOM_MESSAGE &&
            msg.encryptedPayload == null &&
            msg.payload != null &&
            msg.payload.contentType != com.rumor.mesh.core.model.ContentType.TEXT
        ) {
            RumorLog.w(TAG, "Dropping non-text feed ROOM_MESSAGE ${msg.id.take(8)}… " +
                "(contentType=${msg.payload.contentType})")
            return false
        }

        // 5. Commit: only now is it safe to mark the id permanently seen and store.
        duplicateFilter.recordAndCheck(msg.id)

        // O132: drop oversized gossip-tier content (BROADCAST / ROOM_MESSAGE are
        // never chunked). Recorded as seen above so a peer's re-offer fast-drops,
        // but never stored or relayed — returning false makes the caller treat it
        // as not-new (no relay, no inbox). Stops an oversized message from ever
        // sitting in the store to poison offer batches.
        if ((msg.type == com.rumor.mesh.core.model.MessageType.BROADCAST ||
                msg.type == com.rumor.mesh.core.model.MessageType.ROOM_MESSAGE) &&
            (msg.payload?.content?.length ?: 0) > com.rumor.mesh.core.model.MAX_BROADCAST_CONTENT_BYTES
        ) {
            RumorLog.w(TAG, "Dropping oversized ${msg.type} ${msg.id.take(8)}… " +
                "(${msg.payload?.content?.length}B > ${com.rumor.mesh.core.model.MAX_BROADCAST_CONTENT_BYTES}B)")
            return false
        }

        if (!persist) return true
        ensureContact(msg.senderId, msg.senderPublicKey)
        messageRepo.insert(msg)
        evictIfOverCap()

        return true
    }

    /**
     * Store a message we just composed locally so it shows up in our own feed/thread.
     * Unlike [ingest], skips signature re-verification (we just signed it ourselves)
     * and skips [ensureContact] (the sender is our own identity, not a peer contact).
     */
    suspend fun ingestOwn(msg: RumorMessage) {
        if (!duplicateFilter.recordAndCheck(msg.id)) return
        messageRepo.insert(msg)
        evictIfOverCap()
    }

    private suspend fun evictIfOverCap() {
        val boost = modeState?.envelope?.storageCacheBoost ?: 1
        val maxMessages = MAX_MESSAGES * boost
        val evictBatch = EVICT_BATCH * boost
        val count = messageRepo.count()
        if (count > maxMessages) {
            messageRepo.evictOldest(evictBatch)
        }
    }

    fun decrementHops(msg: RumorMessage): RumorMessage? {
        if (msg.hopsToLive <= 0) return null
        return msg.copy(hopsToLive = msg.hopsToLive - 1)
    }

    fun boostHopsForManualRelay(msg: RumorMessage): RumorMessage =
        msg.copy(
            hopsToLive = minOf(DEFAULT_BROADCAST_HOPS, msg.hopsToLive + MANUAL_RELAY_BOOST),
            wasRelayed = true,
        )

    fun observeBroadcasts(limit: Int): Flow<List<RumorMessage>> = messageRepo.observeBroadcasts(limit)
    fun observeThread(localUserId: String, peerId: String, limit: Int): Flow<List<RumorMessage>> =
        messageRepo.observeThread(localUserId, peerId, limit)
    fun observeUnread(localUserId: String): Flow<List<RumorMessage>> =
        messageRepo.observeUnread(localUserId)
    fun observeAllDirect(localUserId: String, limit: Int): Flow<List<RumorMessage>> =
        messageRepo.observeAllDirect(localUserId, limit)

    suspend fun markRead(id: String) = messageRepo.markRead(id)
    suspend fun markRelayed(id: String) = messageRepo.markRelayed(id)

    /** O92 reseed sources: offer-eligible content, and recent ids for dedup. */
    suspend fun offerable(
        limit: Int,
        types: Set<com.rumor.mesh.core.model.MessageType> = com.rumor.mesh.core.data.OFFERABLE_TYPES,
    ): List<RumorMessage> = messageRepo.offerable(limit, types)
    suspend fun knownIds(limit: Int): List<String> = messageRepo.knownIds(limit)
    /** O42 RBSR snapshot — whole-store (sentAtMs, id), mirrors dedup-summary semantics. */
    suspend fun rbsrItems(limit: Int): List<com.rumor.mesh.core.sync.RbsrItem> =
        messageRepo.rbsrItems(limit)

    /**
     * Public because the engine also creates contacts from completed gossip
     * exchanges — a HELLO challenge-response is stronger identity provenance
     * than a relayed message signature, and a zero-message exchange (two fresh
     * installs meeting) must still produce a contact.
     */
    suspend fun ensureContact(userId: String, publicKeyB64: String) {
        val existing = contactRepo.getById(userId)
        if (existing == null) {
            contactRepo.upsert(
                Contact(
                    userId = userId,
                    publicKey = publicKeyB64,
                    displayName = null,
                    isVerified = false,
                    autoRelay = false,
                    alwaysSave = false,
                    willingToCache = false,
                    firstSeenMs = clock.now(),
                    lastSeenMs = clock.now(),
                )
            )
        } else {
            contactRepo.updateLastSeen(userId, clock.now())
        }
    }

    /**
     * Canonical bytes the signature covers. Excludes hopsToLive (mutated on
     * every relay via decrementHops — if it were in the signed set, the
     * signature would become invalid after one hop and the message would
     * be dropped at every downstream node). Also excludes the signature
     * field itself and the forward-compat `_ext` map (see [RumorMessage.ext]).
     *
     * **O144 — v2 length-prefixed framing.** v1 concatenated the fields with NO
     * separators, so the trailing free strings (content / encryptedPayload /
     * recipientId) were re-partitionable: a relay could move a signed
     * broadcast's content suffix into encryptedPayload — byte-identical
     * transcript, same valid signature, but the displayed content (which reads
     * only `payload.content`) came out truncated. Each field is now written as
     * `<charLen>:<value>`, a self-delimiting / prefix-free encoding: the length
     * prefix fixes every boundary, so no two distinct field-sequences can
     * produce the same transcript and the splice is structurally impossible.
     *
     * Prefixed with the `rumor-msg-v3:` domain tag so a sig produced here can
     * never be replayed as a sig in another protocol context, and so an older
     * sig can never be accepted as a v3 sig (each bump is a hard cutover —
     * see `docs/RENAMED_FIELDS_NEVER_REUSE.md`; v1 is retired, no shipped users).
     * v3 (O212 + O89) added the remaining `MessagePayload` metadata
     * (contentType / filename / mimeType / sizeBytes) and, for room messages,
     * the posting certificate — v2 signed only `payload.content`, so a relay
     * could retype a message or strip a cert without breaking the signature.
     * Bump the tag only when the canonical-byte layout itself changes, never for
     * additive fields. The `'|'`-delimited newer helpers (roomPostingCert,
     * multiRecipientEnvelope, prekeyPublish, …) were assessed splice-safe — every
     * field they cover is hex / base64 / decimal / enum, none of which can
     * contain `'|'` — so they are deliberately NOT re-framed (no wire break for
     * zero security gain).
     */
    fun signableBytes(msg: RumorMessage): ByteArray = buildString {
        append("rumor-msg-v3:")
        framed(msg.id)
        framed(msg.senderId)
        framed(msg.senderPublicKey)
        framed(msg.sequenceNumber)
        framed(msg.sentAtMs)
        framed(msg.type.name)
        framed(msg.payload?.content ?: "")
        framed(msg.encryptedPayload ?: "")
        framed(msg.recipientId ?: "")
        // O157: bind the room routing tag into the SIGNED transcript for room
        // messages. The tag otherwise rides unsigned in _ext.rt, so a relay
        // could take any validly-signed OPEN room message and overwrite the tag
        // with openRoomTag(otherRoom) — re-homing the sender's content into a
        // room they never posted to, no key required. Gated on type so
        // broadcast and DM transcripts stay byte-identical (no wire regression);
        // type.name is itself framed above, so a non-room message can't be
        // reinterpreted as a room message to skip this field.
        if (msg.type == MessageType.ROOM_MESSAGE) framed(msg.roomRoutingTag ?: "")
        // O212 (v3): the rest of MessagePayload. v2 framed only `content`, so a
        // relay could retype a signed message (TEXT->IMAGE) or change the
        // filename/mimeType a receiver is told it is about to open, without
        // breaking the signature. The sender authenticated the bytes but not
        // what they claimed to be. Framed unconditionally — every message type
        // has a payload shape worth binding.
        framed(msg.payload?.contentType?.name ?: "")
        framed(msg.payload?.filename ?: "")
        framed(msg.payload?.mimeType ?: "")
        framed(msg.payload?.sizeBytes ?: 0L)
        // O89 (v3): bind the room posting certificate. The cert is already
        // moderator-signed, so its contents cannot be altered — but `_ext` is
        // otherwise unsigned, so a relay could STRIP it and every honest
        // downstream node would reject a legitimate post for want of a cert.
        // That turns one malicious relay into amplified censorship. Bound here,
        // a stripped cert breaks the signature and is dropped as forged.
        if (msg.type == MessageType.ROOM_MESSAGE) framed(msg.roomPostingCertJson ?: "")
    }.toByteArray(Charsets.UTF_8)
}
