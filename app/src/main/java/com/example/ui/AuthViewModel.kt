package com.example.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.auth.AuthRepository
import com.example.data.SessionKeyStore
import com.example.data.SmsBridgeRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class AuthUiState(
  val identifier: String = "",
  val password: String = "",
  val isSubmitting: Boolean = false,
  val isAuthSetupInProgress: Boolean = false,
  val errorMessage: String? = null,
)

class AuthViewModel(
  private val authRepository: AuthRepository,
  private val smsBridgeRepository: SmsBridgeRepository,
  private val sessionKeyStore: SessionKeyStore,
) : ViewModel() {

  private val _uiState = MutableStateFlow(AuthUiState())
  val uiState: StateFlow<AuthUiState> = _uiState.asStateFlow()

  fun onIdentifierChanged(value: String) {
    _uiState.update { it.copy(identifier = value, errorMessage = null) }
  }

  fun onPasswordChanged(value: String) {
    _uiState.update { it.copy(password = value, errorMessage = null) }
  }

  fun submitLogin() {
    val state = _uiState.value
    if (state.isSubmitting) return

    _uiState.update {
      it.copy(
        isSubmitting = true,
        isAuthSetupInProgress = true,
        errorMessage = null,
      )
    }
    viewModelScope.launch {
      val loginResult = authRepository.loginWithUsernameOrEmail(state.identifier, state.password)
      loginResult
        .onSuccess { login ->
          val sessionResult = smsBridgeRepository.prepareSenderSession(
            uid = login.uid,
            username = login.username,
            password = state.password,
            adminUid = login.adminUid,
          )
          sessionResult
            .onSuccess { session ->
              sessionKeyStore.saveSession(login.uid, session)
              _uiState.update {
                it.copy(
                  isSubmitting = false,
                  isAuthSetupInProgress = false,
                  password = "",
                  errorMessage = null,
                )
              }
            }
            .onFailure { error ->
              authRepository.signOut()
              _uiState.update {
                it.copy(
                  isSubmitting = false,
                  isAuthSetupInProgress = false,
                  errorMessage = error.localizedMessage ?: "Unable to initialize SMS session.",
                )
              }
            }
        }
        .onFailure { error ->
          _uiState.update {
            it.copy(
              isSubmitting = false,
              isAuthSetupInProgress = false,
              errorMessage = error.localizedMessage ?: "Sign in failed.",
            )
          }
        }
    }
  }

  fun signOut(uid: String) {
    sessionKeyStore.clearSession(uid)
    authRepository.signOut()
    _uiState.update {
      it.copy(
        password = "",
        isSubmitting = false,
        isAuthSetupInProgress = false,
        errorMessage = null,
      )
    }
  }
}
