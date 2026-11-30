package com.rumor.mesh.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.rumor.mesh.core.identity.IdentityManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface ChangePassphraseState {
    data object Idle : ChangePassphraseState
    data object Busy : ChangePassphraseState
    data class Failed(val message: String) : ChangePassphraseState
    data object Done : ChangePassphraseState
}

class ChangePassphraseViewModel(
    private val identityManager: IdentityManager,
) : ViewModel() {

    private val _state = MutableStateFlow<ChangePassphraseState>(ChangePassphraseState.Idle)
    val state: StateFlow<ChangePassphraseState> = _state.asStateFlow()

    /** Re-verifies [current] against the stored key before rotating to [new]. */
    fun changePassphrase(current: String, new: String, confirm: String) {
        if (_state.value == ChangePassphraseState.Busy) return
        if (new.length < 8) {
            _state.value = ChangePassphraseState.Failed("New passphrase must be at least 8 characters")
            return
        }
        if (new != confirm) {
            _state.value = ChangePassphraseState.Failed("New passphrases don't match")
            return
        }
        _state.value = ChangePassphraseState.Busy
        // Two 600k-iteration PBKDF2 runs (verify + rewrap): ~8s on an S10e, an ANR on the main thread.
        viewModelScope.launch {
            _state.value = try {
                withContext(Dispatchers.Default) {
                    // O243: verify without unlocking; unlock would swap and zero the live key.
                    if (!identityManager.verifyPassphrase(current)) {
                        ChangePassphraseState.Failed("Current passphrase is incorrect")
                    } else if (identityManager.changePassphrase(new)) {
                        ChangePassphraseState.Done
                    } else {
                        ChangePassphraseState.Failed("Failed to change passphrase")
                    }
                }
            } catch (e: Exception) {
                // Without this a throw left the screen busy for good.
                ChangePassphraseState.Failed("Failed to change passphrase")
            }
        }
    }

    fun clearError() {
        if (_state.value is ChangePassphraseState.Failed) _state.value = ChangePassphraseState.Idle
    }
}
