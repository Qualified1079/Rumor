package com.rumor.mesh.core.crypto

import com.rumor.mesh.core.platform.Base64Codec
import com.rumor.mesh.core.platform.PlatformCrypto
import com.rumor.mesh.core.platform.PlatformRandom
import com.rumor.mesh.core.platform.Sha256

/**
 * All cryptographic primitives used by Rumor.
 *
 * Ed25519 — message signing and verification.
 * X25519  — Diffie-Hellman key agreement for DM session keys.
 * AES-256-GCM — symmetric encryption for DMs and private key storage.
 * PBKDF2-SHA256 — passphrase → key derivation for private key wrapping.
 *
 * Platform-specific primitives delegate to [PlatformCrypto]. Cross-platform
 * composition (KDF wrapping, base64/hex encoding, IV generation) lives here
 * in commonMain so the wire-format-critical layering is identical across
 * targets.
 */
object CryptoManager {

    // ── Ed25519 ──────────────────────────────────────────────────────────────

    data class Ed25519KeyPair(
        val privateKeyBytes: ByteArray,  // 32 bytes
        val publicKeyBytes: ByteArray,   // 32 bytes
    ) {
        // The generated toString printed the private key into any log or message.
        override fun toString() = "Ed25519KeyPair(public=${publicKeyBytes.toBase64()}, private=<redacted>)"
    }

    fun generateEd25519KeyPair(): Ed25519KeyPair {
        val (priv, pub) = PlatformCrypto.ed25519GenerateKeyPair()
        return Ed25519KeyPair(priv, pub)
    }

    fun sign(message: ByteArray, privateKeyBytes: ByteArray): ByteArray =
        PlatformCrypto.ed25519Sign(message, privateKeyBytes)

    fun verify(message: ByteArray, signature: ByteArray, publicKeyBytes: ByteArray): Boolean =
        PlatformCrypto.ed25519Verify(message, signature, publicKeyBytes)

    /** SHA-256 fingerprint of a public key, hex-encoded — used as User ID. */
    fun publicKeyToUserId(publicKeyBytes: ByteArray): String =
        Sha256.digest(publicKeyBytes).toHex()

    /**
     * O112: a userId is by construction `SHA-256(publicKey).toHex()` — exactly
     * 64 lowercase hex chars. On the wire this is enforced structurally (a
     * signed message's senderId must hash from its pubkey), but a *locally
     * typed* userId (block-by-id field, filter allowlists, room invites) has no
     * such gate, so callers accepting one from a UI/text boundary must shape-
     * validate here. Rejects null-likes, SQL/format-string/unicode-abuse, and
     * oversize input at the boundary before it reaches storage or matching.
     */
    fun isValidUserId(candidate: String): Boolean =
        candidate.length == 64 && candidate.all { it in '0'..'9' || it in 'a'..'f' }

    // ── X25519 ───────────────────────────────────────────────────────────────

    data class X25519KeyPair(
        val privateKeyBytes: ByteArray,  // 32 bytes
        val publicKeyBytes: ByteArray,   // 32 bytes
    ) {
        // The generated toString printed the private key into any log or message.
        override fun toString() = "X25519KeyPair(public=${publicKeyBytes.toBase64()}, private=<redacted>)"
    }

    fun generateX25519KeyPair(): X25519KeyPair {
        val (priv, pub) = PlatformCrypto.x25519GenerateKeyPair()
        return X25519KeyPair(priv, pub)
    }

    /**
     * Returns a 32-byte session key. Both sides must derive the same one.
     * Wire-format-critical: the KDF here (HKDF-extract = HMAC-SHA256 keyed on the
     * constant "RumorDH" salt) must produce identical bytes on every platform.
     */
    fun x25519Agreement(ourPrivateKeyBytes: ByteArray, theirPublicKeyBytes: ByteArray): ByteArray {
        val shared = PlatformCrypto.x25519Agreement(ourPrivateKeyBytes, theirPublicKeyBytes)
        // HKDF-extract (HMAC-SHA256 keyed on the salt) over the already-uniform
        // DH output — one keyed hash to domain-separate, no extra dependency.
        // The salt is a domain tag, NOT the source of per-message key variation
        // (that comes from the fresh ephemeral key → unique `shared`); a constant
        // salt in HKDF-extract is exactly per RFC 5869. (O39; PBKDF2 form retired G20)
        try {
            return deriveAesKey(shared, byteArrayOf(0x52, 0x75, 0x6d, 0x6f, 0x72, 0x44, 0x48))
        } finally {
            // O39: zero the raw ECDH secret. The salt is public and constant, so
            // a leaked `shared` re-derives the AES key — zeroing only the derived
            // key at the call site is worthless while this survives to GC.
            shared.fill(0)
        }
    }

    // ── Ed25519 → X25519 derivation (O91) ───────────────────────────────────

    /**
     * Convert a 32-byte Ed25519 private seed to a 32-byte X25519 private key
     * (SHA-512(seed)[0:32] with RFC 7748 §5 clamping). Required at every DM
     * decrypt site so the local identity's Ed25519 seed can drive an X25519
     * agreement against the sender's ephemeral pubkey.
     */
    fun ed25519ToX25519PrivateSeed(ed25519Seed: ByteArray): ByteArray =
        PlatformCrypto.ed25519ToX25519PrivateSeed(ed25519Seed)

    /**
     * Convert a 32-byte Ed25519 public key to a 32-byte X25519 public key
     * (Edwards-to-Montgomery birational map). Required at every DM compose
     * site so a recipient's Ed25519 identity public can drive an X25519
     * agreement against the sender's ephemeral private.
     */
    fun ed25519ToX25519Public(ed25519Pub: ByteArray): ByteArray =
        PlatformCrypto.ed25519ToX25519Public(ed25519Pub)

    // ── AES-256-GCM ──────────────────────────────────────────────────────────

    data class AesGcmCiphertext(
        val iv: ByteArray,        // 12 bytes
        val ciphertext: ByteArray,
    ) {
        fun toBase64(): String {
            val combined = ByteArray(iv.size + ciphertext.size)
            iv.copyInto(combined)
            ciphertext.copyInto(combined, iv.size)
            return Base64Codec.encode(combined)
        }

        companion object {
            fun fromBase64(b64: String): AesGcmCiphertext {
                val combined = Base64Codec.decode(b64)
                val iv = combined.copyOfRange(0, 12)
                val ct = combined.copyOfRange(12, combined.size)
                return AesGcmCiphertext(iv, ct)
            }
        }
    }

    /**
     * AES-256-GCM encrypt with optional associated data ([aad]).
     *
     * Empty [aad] (the default, and the legacy behavior) produces output
     * identical to a pre-AAD call — AES-GCM with empty AAD is defined
     * equivalent to AES-GCM without AAD. Non-empty AAD binds the bytes
     * to the authentication tag; the same [aad] must be supplied at
     * decrypt time or the tag check fails.
     *
     * Used by O76 to bind `originalLength` (the pre-pad post-compress
     * byte count) so a relay can't tamper with it without breaking
     * the message.
     */
    fun aesGcmEncrypt(plaintext: ByteArray, keyBytes: ByteArray, aad: ByteArray = ByteArray(0)): AesGcmCiphertext {
        val iv = PlatformRandom.nextBytes(12)
        return AesGcmCiphertext(iv, PlatformCrypto.aesGcmEncrypt(plaintext, keyBytes, iv, aad))
    }

    fun aesGcmDecrypt(ct: AesGcmCiphertext, keyBytes: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray =
        PlatformCrypto.aesGcmDecrypt(ct.ciphertext, keyBytes, ct.iv, aad)

    // ── PBKDF2 passphrase → key ──────────────────────────────────────────────

    fun generateSalt(bytes: Int = 32): ByteArray = PlatformRandom.nextBytes(bytes)

    /**
     * O115: OWASP-recommended PBKDF2-HMAC-SHA256 work factor (~600k as of the
     * 2023+ cheat sheet). Data wrapped at the legacy count keeps decrypting via
     * an explicit iterations argument; writers re-wrap at this count.
     */
    const val PBKDF2_ITERATIONS = 600_000

    /** Pre-O115 work factor. Only for reading data wrapped before the bump. */
    const val PBKDF2_ITERATIONS_LEGACY = 100_000

    /**
     * Derives a 256-bit AES key from a passphrase. Iterations are explicit at
     * every call site because the count is part of the stored-data format —
     * callers version it alongside their ciphertext (see IdentityManager
     * `kdf_iterations`, BlockManager export blob version prefix).
     */
    fun deriveKeyFromPassphrase(passphrase: String, salt: ByteArray, iterations: Int): ByteArray =
        PlatformCrypto.pbkdf2HmacSha256(passphrase, salt, iterations = iterations, outputBits = 256)

    /**
     * HKDF-extract (RFC 5869): `HMAC-SHA256(salt, secret)` → a 256-bit AES key.
     * The X25519 output is already high-entropy, so this is a single keyed hash
     * for domain separation, not brute-force protection. **Wire-format-critical**
     * — every platform's `platformDeriveAesKey` actual must produce identical
     * bytes. (The earlier single-iteration-PBKDF2 / `PBEKeySpec(null, …)` form
     * was retired in G20 — it crashed on-device and never encrypted a real DM.)
     */
    private fun deriveAesKey(secret: ByteArray, salt: ByteArray): ByteArray =
        platformDeriveAesKey(secret, salt)

    // ── Helpers ──────────────────────────────────────────────────────────────

    fun ByteArray.toHex(): String =
        joinToString("") { ((it.toInt() and 0xFF) + 0x100).toString(16).substring(1) }
    fun ByteArray.toBase64(): String = Base64Codec.encode(this)
    fun String.fromBase64(): ByteArray = Base64Codec.decode(this)

    fun randomBytes(n: Int): ByteArray = PlatformRandom.nextBytes(n)
}

/**
 * `deriveAesKey`'s platform actual: HKDF-extract (RFC 5869) =
 * `HMAC-SHA256(salt, secret)` → 32 bytes = AES-256 key. The X25519 output is
 * already uniform; one keyed hash domain-separates it. Non-JVM actuals must
 * match this byte-for-byte.
 *
 * The previous PBKDF2 shape (`PBEKeySpec(null, …)`) crashed on-device — Android's
 * BouncyCastle rejects an empty password, and raw DH bytes don't survive the
 * char[] conversion PBKDF2 wants — so it never encrypted a real DM and this
 * byte-level change broke no deployed traffic (G20).
 */
internal fun platformDeriveAesKey(secret: ByteArray, salt: ByteArray): ByteArray {
    val mac = javax.crypto.Mac.getInstance("HmacSHA256")
    mac.init(javax.crypto.spec.SecretKeySpec(salt, "HmacSHA256"))
    return mac.doFinal(secret)
}
