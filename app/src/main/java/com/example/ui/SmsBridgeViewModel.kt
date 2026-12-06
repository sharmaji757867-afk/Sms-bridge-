package com.example.ui

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.auth.DeviceAuthManager
import com.example.data.AdminConfigStatus
import com.example.data.DeviceConfigStore
import com.example.data.DeviceRegistration
import com.example.data.SmsBridgeRepository
import com.example.data.SyncedSms
import com.example.data.UiState
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class SmsBridgeUiState(
  val deviceId: String = "",
  val deviceName: String = "",
  val isAuthReady: Boolean = false,
  val isAuthenticating: Boolean = true,
  val adminStatus: AdminConfigStatus = AdminConfigStatus.Checking,
  val isSubmitting: Boolean = false,
  val errorMessage: String? = null,
  val infoMessage: String? = null,
)

@OptIn(ExperimentalCoroutinesApi::class)
class SmsBridgeViewModel(
  private val repository: SmsBridgeRepository,
  private val authManager: DeviceAuthManager,
  private val configStore: DeviceConfigStore,
) : ViewModel() {

  private val initialCreds = configStore.getOrCreateCredentials()
  private val initialDeviceName = configStore.getDeviceName()

  private val _uiState = MutableStateFlow(
    SmsBridgeUiState(
      deviceId = initialCreds.deviceId,
      deviceName = initialDeviceName,
      isAuthReady = false,
      isAuthenticating = true,
      adminStatus = configStore.getAdminUid()?.let { AdminConfigStatus.Ready(it) }
        ?: AdminConfigStatus.Checking,
    )
  )
  val uiState: StateFlow<SmsBridgeUiState> = _uiState.asStateFlow()

  private val _authReadyFlow = MutableStateFlow(false)
  private var adminPollingJob: Job? = null
  private var registrationJob: Job? = null
  private var registeredForDeviceId: String? = null
  private var lastObservedTransferActive: Boolean? = null

  init {
    initializeSilentAuth()
  }

  val deviceState: StateFlow<DeviceRegistration?> = _authReadyFlow
    .flatMapLatest { ready ->
      if (!ready) {
        flowOf(null)
      } else {
        repository.observeDevice(initialCreds.deviceId)
          .onEach { device ->
            if (device != null) {
              configStore.setTransferPaused(!device.transferActive)
              if (lastObservedTransferActive == false && device.transferActive) {
                configStore.setSyncSinceMs(System.currentTimeMillis())
              }
              lastObservedTransferActive = device.transferActive
            }
          }
          .catch { error ->
            val firestoreError = generateSequence(error) { it.cause }
              .filterIsInstance<FirebaseFirestoreException>()
              .firstOrNull()
            if (firestoreError == null && error is CancellationException) throw error
            Log.w(TAG, "Error observing device registration", firestoreError ?: error)
            emit(null)
          }
      }
    }
    .stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
      initialValue = null,
    )

  val messagesState: StateFlow<UiState<List<SyncedSms>>> = _authReadyFlow
    .flatMapLatest { ready ->
      if (!ready) {
        flowOf(UiState.Loading)
      } else {
        repository.observeMessages(initialCreds.deviceId)
          .map<List<SyncedSms>, UiState<List<SyncedSms>>> { UiState.Success(it) }
          .catch { error ->
            val firestoreError = generateSequence(error) { it.cause }
              .filterIsInstance<FirebaseFirestoreException>()
              .firstOrNull()
            if (firestoreError == null && error is CancellationException) throw error
            val rootError = firestoreError ?: error
            Log.w(TAG, "Error observing synced messages", rootError)
            emit(UiState.Error(rootError.localizedMessage ?: "Failed to load synced SMS"))
          }
      }
    }
    .stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
      initialValue = UiState.Loading,
    )

  private fun initializeSilentAuth() {
    _uiState.update { it.copy(isAuthenticating = true, errorMessage = null) }
    viewModelScope.launch {
      authManager.ensureSignedIn()
        .onSuccess { session ->
          _uiState.update {
            it.copy(
              deviceId = session.deviceId,
              deviceName = session.deviceName,
              isAuthReady = true,
              isAuthenticating = false,
              errorMessage = null,
            )
          }
          _authReadyFlow.value = true
        }
        .onFailure { error ->
          _uiState.update {
            it.copy(
              isAuthReady = false,
              isAuthenticating = false,
              errorMessage = error.localizedMessage ?: "Unable to connect device automatically.",
            )
          }
        }
    }
  }

  fun clearBannerMessages() {
    _uiState.update { it.copy(errorMessage = null, infoMessage = null) }
  }

  fun showError(message: String) {
    _uiState.update { it.copy(errorMessage = message) }
  }

  fun ensureDeviceRegistered(onSyncActivated: () -> Unit) {
    val state = _uiState.value
    if (!state.isAuthReady) return
    if (registrationJob?.isActive == true) return
    if (registeredForDeviceId == state.deviceId && state.adminStatus is AdminConfigStatus.Ready) {
      return
    }
    discoverAdminAndRegister(onSyncActivated = onSyncActivated)
  }

  fun retryConnection(onSyncActivated: () -> Unit) {
    if (!_uiState.value.isAuthReady) {
      initializeSilentAuth()
      return
    }
    registeredForDeviceId = null
    discoverAdminAndRegister(onSyncActivated = onSyncActivated)
  }

  private fun discoverAdminAndRegister(onSyncActivated: () -> Unit) {
    registrationJob?.cancel()
    registrationJob = viewModelScope.launch {
      _uiState.update {
        it.copy(
          isSubmitting = true,
          adminStatus = AdminConfigStatus.Checking,
          errorMessage = null,
        )
      }

      val adminResult = repository.fetchAdminUid()
      adminResult
        .onSuccess { adminUid ->
          if (adminUid.isNullOrBlank()) {
            _uiState.update {
              it.copy(
                isSubmitting = false,
                adminStatus = AdminConfigStatus.MissingAdmin,
              )
            }
            startAdminPolling(onSyncActivated)
          } else {
            adminPollingJob?.cancel()
            configStore.saveAdminUid(adminUid)
            _uiState.update { it.copy(adminStatus = AdminConfigStatus.Ready(adminUid)) }
            registerDeviceInternal(adminUid = adminUid, onSyncActivated = onSyncActivated)
          }
        }
        .onFailure { error ->
          _uiState.update {
            it.copy(
              isSubmitting = false,
              adminStatus = AdminConfigStatus.MissingAdmin,
              errorMessage = error.localizedMessage ?: "Unable to check Admin configuration.",
            )
          }
          startAdminPolling(onSyncActivated)
        }
    }
  }

  private suspend fun registerDeviceInternal(
    adminUid: String,
    onSyncActivated: () -> Unit,
  ) {
    if (configStore.getSyncSinceMs() <= 0L) {
      configStore.setSyncSinceMs(System.currentTimeMillis())
    }
    val state = _uiState.value
    repository.registerOrActivateDevice(
      deviceId = state.deviceId,
      adminUid = adminUid,
      deviceName = state.deviceName,
    )
      .onSuccess { device ->
        registeredForDeviceId = state.deviceId
        val active = device?.transferActive ?: true
        lastObservedTransferActive = active
        configStore.setTransferPaused(!active)
        if (active) {
          onSyncActivated()
        }
        _uiState.update {
          it.copy(
            isSubmitting = false,
            errorMessage = null,
            infoMessage = if (active) {
              "SMS Bridge active • Only new incoming SMS will transfer automatically."
            } else {
              null
            },
          )
        }
      }
      .onFailure { error ->
        registeredForDeviceId = null
        _uiState.update {
          it.copy(
            isSubmitting = false,
            errorMessage = error.localizedMessage ?: "Unable to register this device.",
          )
        }
      }
  }

  private fun startAdminPolling(onSyncActivated: () -> Unit) {
    if (adminPollingJob?.isActive == true) return
    adminPollingJob = viewModelScope.launch {
      while (isActive) {
        delay(ADMIN_POLL_INTERVAL_MS)
        if (!_uiState.value.isAuthReady) continue
        val adminUid = repository.fetchAdminUid().getOrNull()
        if (!adminUid.isNullOrBlank()) {
          configStore.saveAdminUid(adminUid)
          _uiState.update {
            it.copy(
              isSubmitting = true,
              adminStatus = AdminConfigStatus.Ready(adminUid),
              errorMessage = null,
            )
          }
          registerDeviceInternal(adminUid = adminUid, onSyncActivated = onSyncActivated)
          break
        }
      }
    }
  }

  fun toggleTransfer(
    active: Boolean,
    onStartService: () -> Unit,
    onStopService: () -> Unit,
  ) {
    val state = _uiState.value
    if (!state.isAuthReady || state.isSubmitting) return

    _uiState.update { it.copy(isSubmitting = true, errorMessage = null) }
    configStore.setTransferPaused(!active)
    if (active) {
      configStore.setSyncSinceMs(System.currentTimeMillis())
      onStartService()
    } else {
      onStopService()
    }

    viewModelScope.launch {
      repository.setTransferActive(deviceId = state.deviceId, active = active)
        .onSuccess {
          lastObservedTransferActive = active
          _uiState.update {
            it.copy(
              isSubmitting = false,
              infoMessage = if (active) {
                "Auto-sync resumed for new incoming SMS."
              } else {
                "Auto-sync paused."
              },
            )
          }
        }
        .onFailure { error ->
          _uiState.update {
            it.copy(
              isSubmitting = false,
              errorMessage = error.localizedMessage ?: "Unable to update transfer status.",
            )
          }
        }
    }
  }

  override fun onCleared() {
    adminPollingJob?.cancel()
    registrationJob?.cancel()
    super.onCleared()
  }

  private companion object {
    const val TAG = "SmsBridgeVM"
    const val STOP_TIMEOUT_MILLIS = 5000L
    const val ADMIN_POLL_INTERVAL_MS = 5000L
  }
}
