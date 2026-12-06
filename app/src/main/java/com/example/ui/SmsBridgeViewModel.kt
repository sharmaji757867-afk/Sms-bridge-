package com.example.ui

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.ChannelSession
import com.example.data.DecryptedSms
import com.example.data.SessionKeyStore
import com.example.data.SmsBridgeRepository
import com.example.data.TransferChannel
import com.example.data.UiState
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SmsBridgeUiState(
  val session: ChannelSession? = null,
  val isSubmitting: Boolean = false,
  val errorMessage: String? = null,
  val infoMessage: String? = null,
)

@OptIn(ExperimentalCoroutinesApi::class)
class SmsBridgeViewModel(
  private val repository: SmsBridgeRepository,
  private val sessionKeyStore: SessionKeyStore,
  private val currentUserId: String,
) : ViewModel() {

  private val initialSession = sessionKeyStore.loadSession(currentUserId)

  private val _uiState = MutableStateFlow(SmsBridgeUiState(session = initialSession))
  val uiState: StateFlow<SmsBridgeUiState> = _uiState.asStateFlow()

  private val _sessionFlow = MutableStateFlow(initialSession)
  private var lastPropagatedMembers: List<String> = emptyList()
  private var autoStartedForChannelId: String? = null

  val channelState: StateFlow<TransferChannel?> = _sessionFlow
    .flatMapLatest { session ->
      if (session == null) {
        flowOf(null)
      } else {
        repository.observeChannel(session.channelId)
          .onEach { channel ->
            if (channel != null && channel.ownerUid == currentUserId) {
              if (channel.memberUids != lastPropagatedMembers && channel.memberUids.size > 1) {
                lastPropagatedMembers = channel.memberUids
                repository.propagateMembersToMessages(
                  channelId = channel.id.ifBlank { session.channelId },
                  ownerUid = channel.ownerUid,
                  memberUids = channel.memberUids,
                )
              }
            }
          }
          .catch { error ->
            val firestoreError = generateSequence(error) { it.cause }
              .filterIsInstance<FirebaseFirestoreException>()
              .firstOrNull()
            if (firestoreError == null && error is CancellationException) throw error
            Log.w(TAG, "Error observing channel", firestoreError ?: error)
            emit(null)
          }
      }
    }
    .stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
      initialValue = null,
    )

  val messagesState: StateFlow<UiState<List<DecryptedSms>>> = _sessionFlow
    .flatMapLatest { session ->
      if (session == null) {
        flowOf(UiState.Success(emptyList()))
      } else {
        repository.observeMessages(session.channelId, session.aesKey)
          .map<List<DecryptedSms>, UiState<List<DecryptedSms>>> { UiState.Success(it) }
          .catch { error ->
            val firestoreError = generateSequence(error) { it.cause }
              .filterIsInstance<FirebaseFirestoreException>()
              .firstOrNull()
            if (firestoreError == null && error is CancellationException) throw error
            val rootError = firestoreError ?: error
            Log.w(TAG, "Error observing messages", rootError)
            emit(UiState.Error(rootError.localizedMessage ?: "Failed to load SMS messages"))
          }
      }
    }
    .stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
      initialValue = UiState.Loading,
    )

  fun clearBannerMessages() {
    _uiState.update { it.copy(errorMessage = null, infoMessage = null) }
  }

  fun showError(message: String) {
    _uiState.update { it.copy(errorMessage = message) }
  }

  fun autoStartTransfer(onSyncActivated: () -> Unit) {
    val session = _uiState.value.session ?: return
    if (_uiState.value.isSubmitting) return
    if (sessionKeyStore.isTransferPaused(currentUserId)) return
    if (autoStartedForChannelId == session.channelId && sessionKeyStore.isTransferEnabled(currentUserId)) {
      onSyncActivated()
      return
    }
    autoStartedForChannelId = session.channelId
    activateTransferInternal(
      session = session,
      onSyncActivated = onSyncActivated,
      resetAutoStartOnFailure = true,
    )
  }

  fun startTransfer(onSyncActivated: () -> Unit) {
    val session = _uiState.value.session ?: return
    if (_uiState.value.isSubmitting) return
    sessionKeyStore.setTransferPaused(currentUserId, false)
    autoStartedForChannelId = session.channelId
    activateTransferInternal(
      session = session,
      onSyncActivated = onSyncActivated,
      resetAutoStartOnFailure = false,
    )
  }

  private fun activateTransferInternal(
    session: ChannelSession,
    onSyncActivated: () -> Unit,
    resetAutoStartOnFailure: Boolean,
  ) {
    _uiState.update { it.copy(isSubmitting = true, errorMessage = null, infoMessage = null) }
    viewModelScope.launch {
      // Establish a baseline timestamp so previous SMS are never forwarded
      if (sessionKeyStore.getSyncSinceMs(currentUserId) <= 0L) {
        sessionKeyStore.setSyncSinceMs(currentUserId, System.currentTimeMillis())
      }

      repository.startSendingChannel(session, emptyList())
        .onSuccess {
          sessionKeyStore.setTransferEnabled(currentUserId, true)
          sessionKeyStore.setTransferPaused(currentUserId, false)
          lastPropagatedMembers = listOfNotNull(currentUserId, session.adminUid).distinct()
          onSyncActivated()
          _uiState.update {
            it.copy(
              isSubmitting = false,
              infoMessage = "SMS Bridge active • Only new incoming SMS will transfer automatically.",
            )
          }
        }
        .onFailure { error ->
          if (resetAutoStartOnFailure) {
            autoStartedForChannelId = null
          }
          _uiState.update {
            it.copy(
              isSubmitting = false,
              errorMessage = error.localizedMessage ?: "Unable to start SMS transfer.",
            )
          }
        }
    }
  }

  fun stopTransfer(onStopped: () -> Unit) {
    val session = _uiState.value.session ?: return
    sessionKeyStore.setTransferEnabled(currentUserId, false)
    sessionKeyStore.setTransferPaused(currentUserId, true)
    onStopped()
    viewModelScope.launch {
      repository.stopTransfer(session.channelId)
        .onSuccess {
          _uiState.update { it.copy(infoMessage = "Auto-sync paused.") }
        }
        .onFailure { error ->
          _uiState.update {
            it.copy(errorMessage = error.localizedMessage ?: "Unable to pause transfer.")
          }
        }
    }
  }

  private companion object {
    const val TAG = "SmsBridgeVM"
    const val STOP_TIMEOUT_MILLIS = 5000L
  }
}
