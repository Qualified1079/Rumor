package com.rumor.mesh.core.protocol

import java.io.File
import kotlin.test.Test
import kotlin.test.fail

/**
 * Source-level guards for the three architectural rules in CLAUDE.md
 * "Architecture at a glance" that, if quietly deleted, would silently
 * break Rumor's security posture.
 *
 * These tests grep the production source for the specific guard
 * patterns. They are intentionally brittle: a cosmetic refactor of
 * `GossipEngine` that moves the guard somewhere else or rewords it
 * will trip these tests. That's the point — the refactor is exactly
 * when a human should re-verify the invariant holds, then update the
 * pattern here. Linux kernel uses the same idiom (scripts/checkpatch.pl)
 * for memory-safety rules.
 *
 * Each rule has a short docstring explaining WHY it matters and what
 * happens if the guard is gone. If a future maintainer deletes a guard
 * with a "this was redundant" PR, the failure message has to be
 * informative enough to short-circuit the merge.
 */
class SourceInvariantTest {

    private val gossipEngine by lazy {
        File(findRepoRoot(), "core/src/main/kotlin/com/rumor/mesh/core/protocol/GossipEngine.kt")
            .also { check(it.isFile) { "GossipEngine.kt not at expected path: $it" } }
            .readText()
    }

    private val directMessaging by lazy {
        File(findRepoRoot(), "core/src/main/kotlin/com/rumor/mesh/core/protocol/DirectMessaging.kt")
            .also { check(it.isFile) { "DirectMessaging.kt not at expected path: $it" } }
            .readText()
    }

    /**
     * **Architecture invariant 1: every inbound message is Ed25519-verified.**
     *
     * `processIncoming` decides `isNew` only through `messageStore.ingest`, which
     * verifies the signature and `senderId == SHA-256(senderPublicKey)` before
     * recording the id. Bridging once added a second branch that recorded the id
     * without verifying (a sentinel signature, honoured only for local plugins);
     * it was removed with bridging (docs/shelved/bridging). A new branch here is
     * how an unverified message would get stored, relayed and shown.
     */
    @Test
    fun `processIncoming admits messages only through the verifying ingest`() {
        val pattern = Regex("""val isNew = messageStore\.ingest\(clamped,""")
        if (!pattern.containsMatchIn(gossipEngine)) {
            fail(
                """
                |GossipEngine.processIncoming no longer takes `isNew` straight from
                |`messageStore.ingest(clamped, ...)`. Any other admission path must verify
                |the signature first; update this pattern only after confirming it does.
                |""".trimMargin()
            )
        }
    }

    /**
     * **Architecture invariant 3: dedup gates BEFORE relay enqueue.**
     *
     * `if (!isNew) return` must short-circuit `processIncoming` before any
     * relay/enqueue work. Without it, the relay scheduler receives duplicate
     * copies of every already-seen message, which:
     *  - re-floods the mesh on every receive, multiplying bandwidth
     *  - breaks the TTL-extender-attack analysis (attacker can resurrect
     *    long-eviced ids by holding the cache turnover window)
     *  - undoes the gossip-exchange model (peers offer what they have, not
     *    what they've previously received)
     *
     * If this test fails: the relay/enqueue path got reordered. Verify
     * `processIncoming` still gates on `isNew` before any scheduler
     * interaction, then update the pattern.
     */
    @Test
    fun `dedup short-circuits processIncoming before relay`() {
        // The guard line: `if (!isNew) return`.
        val pattern = Regex("""if\s*\(\s*!isNew\s*\)\s*return""")
        val match = pattern.find(gossipEngine)
            ?: fail(
                """
                |Could not find the `if (!isNew) return` short-circuit in
                |GossipEngine.kt. This is the only thing preventing the relay
                |scheduler from receiving every already-seen message id on
                |every receive. Without it, bandwidth use grows with cache
                |turnover and the TTL-extender attack analysis is wrong.
                |""".trimMargin()
            )

        // Verify nothing else has already mutated relay state earlier in
        // processIncoming. The scheduler.enqueue / enqueueRelayed / relay
        // calls must all come AFTER this guard.
        //
        // We look for the position of the guard and any earlier relay call.
        val guardPos = match.range.first
        val processIncomingStart = gossipEngine.indexOf("fun processIncoming")
        check(processIncomingStart in 0 until guardPos) {
            "processIncoming declaration not before the guard — source structure changed."
        }

        val regionBeforeGuard = gossipEngine.substring(processIncomingStart, guardPos)
        val earlyRelay = Regex("""enqueueRelayed|scheduler\.enqueue|relay\s*\(""")
            .find(regionBeforeGuard)
        if (earlyRelay != null) {
            fail(
                """
                |Found a relay-enqueue call BEFORE the `if (!isNew) return` dedup
                |guard in processIncoming. Pattern matched: '${earlyRelay.value}'.
                |
                |The architectural rule is: dedup gates relay. Anything that
                |feeds the scheduler before checking isNew breaks the rule. Move
                |the dedup short-circuit earlier in the function, or refactor
                |the guard.
                |""".trimMargin()
            )
        }
    }

    /**
     * **Architecture invariant 4 (O39): per-message ephemeral key material is
     * actively zeroed after use in `composeDirect`.**
     *
     * Sender-side forward secrecy depends on the ephemeral X25519 private and
     * the derived AES key not surviving past the AEAD call. Kotlin doesn't zero
     * local `ByteArray`s; bytes sit on the heap until GC and remain readable in
     * a process-memory dump until then. The explicit `.fill(0)` makes the FS
     * window a property of the code, not luck. If a refactor removes these calls,
     * a memory snapshot taken seconds after a DM is sent can recover the
     * ephemeral private and re-derive the AEAD key.
     *
     * If this test fails: `composeDirect` lost the `ephemeral.privateKeyBytes
     * .fill(0)` or `sharedKey.fill(0)` line. Verify the zeroing still happens
     * AFTER the AEAD call (zeroing before makes encryption fail with zero key),
     * then update the regex.
     */
    @Test
    fun `composeDirect zeros ephemeral private and shared key after use`() {
        val privFillPattern = Regex("""ephemeral\.privateKeyBytes\.fill\(\s*0\s*\)""")
        val sharedFillPattern = Regex("""sharedKey\.fill\(\s*0\s*\)""")
        if (!privFillPattern.containsMatchIn(directMessaging)) {
            fail(
                """
                |Could not find `ephemeral.privateKeyBytes.fill(0)` in DirectMessaging.kt.
                |Without this, the ephemeral X25519 private key sits on the heap until
                |GC after every DM compose — a process-memory dump in that window
                |recovers it and lets the attacker re-derive every AEAD key for every
                |outbound DM in that batch. O39 audit (now G25) made the zeroing
                |explicit; do not remove it.
                |""".trimMargin()
            )
        }
        if (!sharedFillPattern.containsMatchIn(directMessaging)) {
            fail(
                """
                |Could not find `sharedKey.fill(0)` in DirectMessaging.kt. The derived
                |AEAD key must be zeroed after the AES-GCM call in composeDirect; see
                |O39 (G25). Without it the sender-side FS guarantee leaks until GC.
                |""".trimMargin()
            )
        }
    }

    /**
     * **Architecture invariant 5: O53 sealed-sender tagKey is zeroed after stamping.**
     *
     * `SealedSenderKey.derive` returns a 32-byte per-contact symmetric key derived
     * from the X25519 ECDH of long-term static identities. The same key is reused
     * for every DM to that contact for the process lifetime; leaving it on the
     * heap until GC turns the privacy property into "until the next memory dump."
     * `composeDirect` must call `tagKey.fill(0)` in a `finally` after computing
     * the tag so the key buffer is unrecoverable on the same per-message FS basis
     * as the ephemeral private (invariant 4).
     *
     * If this test fails: a refactor moved the tag stamp out of composeDirect or
     * dropped the finally block. Re-verify the key is zeroed on every code path
     * (including exception during HMAC), then update the pattern.
     */
    @Test
    fun `composeDirect zeros sealed-sender tagKey after use`() {
        val tagKeyFillPattern = Regex("""tagKey\.fill\(\s*0\s*\)""")
        if (!tagKeyFillPattern.containsMatchIn(directMessaging)) {
            fail(
                """
                |Could not find `tagKey.fill(0)` in DirectMessaging.kt. The per-contact
                |sealed-sender tag key (O53) is derived from the X25519 ECDH of two
                |long-term Ed25519 identities and would otherwise outlive every
                |composeDirect call on the heap. The finally block in composeDirect
                |after `SealedSenderKey.derive` MUST zero it before return; without
                |this guard a memory dump recovers the per-contact tag key and the
                |observer can match every future tag for that contact pair.
                |""".trimMargin()
            )
        }
    }

    /**
     * **Architecture invariant 7 (O39): `x25519Agreement` zeros the raw ECDH
     * shared secret before returning the derived key.**
     *
     * The KDF salt (`"RumorDH"`) is constant and public, so a leaked raw ECDH
     * secret re-derives the AES key trivially. Every call site diligently zeros
     * the *derived* key it receives — but that's worthless if the raw secret
     * `shared` survives to GC inside this function. A memory dump taken between
     * the DH and the next GC would recover `shared` and decrypt the message.
     * The `finally { shared.fill(0) }` is what makes the per-message FS real for
     * every consumer (composeDirect, DM decrypt, sealed-sender, room envelopes).
     *
     * If this fails: a refactor dropped the fill. Re-add it in a finally so it
     * runs even if deriveAesKey throws, then update the pattern.
     */
    @Test
    fun `x25519Agreement zeros the raw shared secret`() {
        val cryptoManager = File(findRepoRoot(), "core/src/main/kotlin/com/rumor/mesh/core/crypto/CryptoManager.kt").readText()
        val fn = Regex(
            """fun x25519Agreement\([^)]*\)\s*:\s*ByteArray\s*\{(.*?)\n    \}""",
            RegexOption.DOT_MATCHES_ALL,
        ).find(cryptoManager)?.groupValues?.get(1)
            ?: fail("x25519Agreement not found in CryptoManager.kt — O39 audit target moved")
        if (!fn.contains("shared.fill(0)")) {
            fail(
                """
                |x25519Agreement no longer zeros the raw ECDH secret `shared`. The
                |KDF salt is constant + public, so a leaked `shared` re-derives the
                |AES key — call-site zeroing of the derived key is worthless without
                |this. Restore `finally { shared.fill(0) }` (O39).
                |""".trimMargin()
            )
        }
    }

    /** Walk up from cwd looking for the repo root (settings.gradle.kts marker). */
    private fun findRepoRoot(): File {
        var dir: File? = File(".").canonicalFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return dir
            dir = dir.parentFile
        }
        error("Could not find repo root from ${File(".").canonicalPath}")
    }
}
