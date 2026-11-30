package com.rumor.mesh.core.identity

import com.rumor.mesh.core.crypto.CryptoManager
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A data class prints its arrays in toString, so a log line, crash report or
 * assertion message that formats one of these printed the private key
 * (seen 2026-11-30: an instrumented-test failure message carried a full key).
 */
class SecretToStringTest {

    private fun leaks(text: String, secret: ByteArray): Boolean =
        secret.contentToString() in text || secret.joinToString(",") in text

    @Test
    fun `no key-holding type prints its private key`() {
        val ed = CryptoManager.generateEd25519KeyPair()
        val x = CryptoManager.generateX25519KeyPair()
        val id = LocalIdentity(CryptoManager.publicKeyToUserId(ed.publicKeyBytes), "dev", ed.publicKeyBytes, ed.privateKeyBytes)

        assertFalse(leaks(ed.toString(), ed.privateKeyBytes), "Ed25519KeyPair: $ed")
        assertFalse(leaks(x.toString(), x.privateKeyBytes), "X25519KeyPair: $x")
        assertFalse(leaks(id.toString(), id.privateKeyBytes), "LocalIdentity printed its private key")
        // Still useful for debugging: the public half and the userId are shown.
        assertTrue(id.userId in id.toString())
    }

    @Test
    fun `the leak check itself sees a printed array`() {
        val secret = byteArrayOf(-53, 91, 9, 16)
        assertTrue(leaks("Holder(k=${secret.contentToString()})", secret))
    }
}
