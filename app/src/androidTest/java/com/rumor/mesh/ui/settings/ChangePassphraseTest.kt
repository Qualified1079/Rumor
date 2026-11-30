package com.rumor.mesh.ui.settings

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.rumor.mesh.core.identity.IdentityManager
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * O243: changing the passphrase must not touch the live identity. It used to
 * "verify" the current passphrase with unlock(), which builds a new identity
 * and zeroes the old private-key array in place: a sign or decrypt holding that
 * array read zeros, and every identity collector saw a fresh unlock.
 *
 * Runs against its own prefs file, never the app's real identity.
 */
@RunWith(AndroidJUnit4::class)
class ChangePassphraseTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val prefsName = "rumor_identity_test_o243"
    private val oldPass = "old-passphrase-1"
    private val newPass = "new-passphrase-2"

    @Before fun clean() { context.deleteSharedPreferences(prefsName) }
    @After fun cleanup() { context.deleteSharedPreferences(prefsName) }

    private fun awaitSettled(vm: ChangePassphraseViewModel): ChangePassphraseState {
        val deadline = System.currentTimeMillis() + 120_000
        while (System.currentTimeMillis() < deadline) {
            val s = vm.state.value
            if (s != ChangePassphraseState.Busy && s != ChangePassphraseState.Idle) return s
            Thread.sleep(100)
        }
        error("passphrase change did not finish: ${vm.state.value}")
    }

    @Test
    fun changingThePassphraseLeavesTheLiveKeyAlone() {
        val im = IdentityManager(context, prefsName)
        assertTrue(im.createIdentity(oldPass))
        val live = im.identity.value!!
        val keyCopy = live.privateKeyBytes.copyOf()

        val vm = ChangePassphraseViewModel(im)
        InstrumentationRegistry.getInstrumentation().runOnMainSync { vm.changePassphrase(oldPass, newPass, newPass) }
        assertEquals(ChangePassphraseState.Done, awaitSettled(vm))

        assertSame("the change replaced the live identity", live, im.identity.value)
        assertArrayEquals("the change zeroed the live private key in place", keyCopy, live.privateKeyBytes)

        // The rotation itself happened: a fresh manager on the same file unlocks
        // with the new passphrase, to the same key, and not with the old one.
        val reopened = IdentityManager(context, prefsName)
        assertFalse("control: the old passphrase still unlocks", reopened.unlock(oldPass))
        assertTrue("control: the new passphrase does not unlock", reopened.unlock(newPass))
        assertArrayEquals(keyCopy, reopened.identity.value!!.privateKeyBytes)
    }

    @Test
    fun aWrongCurrentPassphraseIsRefusedAndChangesNothing() {
        val im = IdentityManager(context, prefsName)
        assertTrue(im.createIdentity(oldPass))
        val live = im.identity.value!!

        val vm = ChangePassphraseViewModel(im)
        InstrumentationRegistry.getInstrumentation().runOnMainSync { vm.changePassphrase("not-the-passphrase", newPass, newPass) }
        val settled = awaitSettled(vm)
        assertTrue("a wrong current passphrase was accepted: $settled", settled is ChangePassphraseState.Failed)
        assertSame(live, im.identity.value)

        assertTrue("control: the old passphrase must still unlock", IdentityManager(context, prefsName).unlock(oldPass))
    }
}
