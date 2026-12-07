package com.example.ui

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.auth.AdminAuthManager
import com.example.auth.DeviceAuthManager
import com.example.data.AdminConfigStatus
import com.example.data.AdminSession
import com.example.data.AppScreenMode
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
import kotlinx.coroutines.flow.combine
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
  val screenMode: AppScreenMode = AppScreenMode.DEVICE_SENDER,
  val isAuthReady: Boolean = false,
  val isAuthenticating: Boolean = true,
  val adminStatus: AdminConfigStatus = AdminConfigStatus.Checking,
  val isSubmitting: Boolean = false,
  val errorMessage: String? = null,
  val infoMessage: String? = null,
  val adminSession: AdminSession? = null,
  val adminAuthSubmitting: Boolean = false,
  val adminErrorMessage: String? = null,
  val selectedAdminDeviceId: String? = null,
  val adminToggleSubmittingDeviceId: String? = null,
)

@OptIn(ExperimentalCoroutinesApi::class)
class SmsBridgeViewModel(
  private val repository: SmsBridgeRepository,
  private val authManager: DeviceAuthManager,
  private val adminAuthManager: AdminAuthManager,
  private val configStore: DeviceConfigStore,
) : ViewModel() {

  private val initialCreds = configStore.getOrCreateCredentials()
  private val initialDeviceName = configStore.getDeviceName()
  private val restoredAdmin = adminAuthManager.restoreAdminSessionIfActive()

  private val _uiState = MutableStateFlow(
    SmsBridgeUiState(
      deviceId = initialCreds.deviceId,
      deviceName = initialDeviceName,
      screenMode = if (restoredAdmin != null) {
        AppScreenMode.ADMIN_DASHBOARD
      } else {
        AppScreenMode.DEVICE_SENDER
      },
      isAuthReady = false,
      isAuthenticating = restoredAdmin == null,
      adminStatus = configStore.getAdminUid()?.let { AdminConfigStatus.Ready(it) }
        ?: AdminConfigStatus.Checking,
      adminSession = restoredAdmin,
    )
  )
  val uiState: StateFlow<SmsBridgeUiState> = _uiState.asStateFlow()

  private val _authReadyFlow = MutableStateFlow(false)
  private val _deviceRegisteredFlow = MutableStateFlow(false)
  private val _screenModeFlow = MutableStateFlow(_uiState.value.screenMode)
  private val _adminSessionFlow = MutableStateFlow(restoredAdmin)
  private val _selectedAdminDeviceIdFlow = MutableStateFlow<String?>(null)

  private var adminPollingJob: Job? = null
  private var registrationJob: Job? = null
  private var registeredForDeviceId: String? = null
  private var lastObservedTransferActive: Boolean? = null

  init {
    if (restoredAdmin != null) {
      viewModelScope.launch {
        val refreshed = adminAuthManager.refreshAdminConfigStatus(restoredAdmin)
        _uiState.update { it.copy(adminSession = refreshed) }
        _adminSessionFlow.value = refreshed
      }
    } else {
      initializeSilentAuth()
    }
  }

  val deviceState: StateFlow<DeviceRegistration?> = combine(
    _authReadyFlow,
    _deviceRegisteredFlow,
    _screenModeFlow,
  ) { authReady, deviceRegistered, mode ->
    authReady && deviceRegistered && mode == AppScreenMode.DEVICE_SENDER
  }
    .flatMapLatest { canObserve ->
      if (!canObserve) {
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

  val messagesState: StateFlow<UiState<List<SyncedSms>>> = combine(
    _authReadyFlow,
    _deviceRegisteredFlow,
    _screenModeFlow,
  ) { authReady, deviceRegistered, mode ->
    authReady && deviceRegistered && mode == AppScreenMode.DEVICE_SENDER
  }
    .flatMapLatest { canObserve ->
      if (!canObserve) {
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

  val adminDevicesState: StateFlow<UiState<List<DeviceRegistration>>> = combine(
    _adminSessionFlow,
    _screenModeFlow,
  ) { session, mode ->
    if (mode == AppScreenMode.ADMIN_DASHBOARD) session else null
  }
    .flatMapLatest { session ->
      if (session == null) {
        flowOf(UiState.Loading)
      } else {
        repository.observeAdminDevices(session.uid)
          .onEach { devices ->
            val currentSelection = _selectedAdminDeviceIdFlow.value
            val validSelection = currentSelection?.takeIf { sel ->
              devices.any { it.deviceId == sel }
            } ?: devices.firstOrNull()?.deviceId
            if (validSelection != currentSelection) {
              _selectedAdminDeviceIdFlow.value = validSelection
              _uiState.update { it.copy(selectedAdminDeviceId = validSelection) }
            }
          }
          .map<List<DeviceRegistration>, UiState<List<DeviceRegistration>>> {
            UiState.Success(it)
          }
          .catch { error ->
            val firestoreError = generateSequence(error) { it.cause }
              .filterIsInstance<FirebaseFirestoreException>()
              .firstOrNull()
            if (firestoreError == null && error is CancellationException) throw error
            val rootError = firestoreError ?: error
            Log.w(TAG, "Error observing admin devices", rootError)
            emit(UiState.Error(rootError.localizedMessage ?: "Failed to load linked devices"))
          }
      }
    }
    .stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
      initialValue = UiState.Loading,
    )

  val adminMessagesState: StateFlow<UiState<List<SyncedSms>>> = combine(
    _adminSessionFlow,
    _selectedAdminDeviceIdFlow,
    _screenModeFlow,
  ) { session, selectedDeviceId, mode ->
    if (mode == AppScreenMode.ADMIN_DASHBOARD && session != null && !selectedDeviceId.isNullOrBlank()) {
      session.uid to selectedDeviceId
    } else {
      null
    }
  }
    .flatMapLatest { pair ->
      if (pair == null) {
        flowOf(UiState.Success(emptyList()))
      } else {
        val (adminUid, deviceId) = pair
        repository.observeDeviceMessagesAsAdmin(deviceId = deviceId, adminUid = adminUid)
          .map<List<SyncedSms>, UiState<List<SyncedSms>>> { UiState.Success(it) }
          .catch { error ->
            val firestoreError = generateSequence(error) { it.cause }
              .filterIsInstance<FirebaseFirestoreException>()
              .firstOrNull()
            if (firestoreError == null && error is CancellationException) throw error
            val rootError = firestoreError ?: error
            Log.w(TAG, "Error observing admin device messages", rootError)
            emit(UiState.Error(rootError.localizedMessage ?: "Failed to load device messages"))
          }
      }
    }
    .stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
      initialValue = UiState.Loading,
    )

  private fun initializeSilentAuth(allowSwitchFromAdmin: Boolean = false) {
    _uiState.update { it.copy(isAuthenticating = true, errorMessage = null) }
    viewModelScope.launch {
      authManager.ensureSignedIn(allowSwitchFromAdmin = allowSwitchFromAdmin)
        .onSuccess { session ->
          val alreadyRegistered = configStore.isDeviceRegistered(session.uid, session.deviceId)
          _deviceRegisteredFlow.value = alreadyRegistered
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

  fun openAdminMode() {
    val activeAdmin = _uiState.value.adminSession
    val target = if (activeAdmin != null) {
      AppScreenMode.ADMIN_DASHBOARD
    } else {
      AppScreenMode.ADMIN_LOGIN
    }
    _screenModeFlow.value = target
    _uiState.update {
      it.copy(
        screenMode = target,
        adminErrorMessage = null,
      )
    }
  }

  fun closeAdminLogin() {
    if (_uiState.value.adminSession != null) return
    _screenModeFlow.value = AppScreenMode.DEVICE_SENDER
    _uiState.update {
      it.copy(
        screenMode = AppScreenMode.DEVICE_SENDER,
        adminErrorMessage = null,
      )
    }
    if (!_uiState.value.isAuthReady && !_uiState.value.isAuthenticating) {
      initializeSilentAuth()
    }
  }

  fun signInAsAdmin(
    identifier: String,
    password: String,
    onStopSyncService: () -> Unit,
  ) {
    if (_uiState.value.adminAuthSubmitting) return
    _uiState.update { it.copy(adminAuthSubmitting = true, adminErrorMessage = null) }
    viewModelScope.launch {
      adminAuthManager.signInAdmin(identifierRaw = identifier, password = password)
        .onSuccess { session ->
          switchToAdminDashboard(session, onStopSyncService)
        }
        .onFailure { error ->
          _uiState.update {
            it.copy(
              adminAuthSubmitting = false,
              adminErrorMessage = error.localizedMessage ?: "Admin sign-in failed.",
            )
          }
        }
    }
  }

  fun createAdminAccount(
    username: String,
    password: String,
    onStopSyncService: () -> Unit,
  ) {
    if (_uiState.value.adminAuthSubmitting) return
    _uiState.update { it.copy(adminAuthSubmitting = true, adminErrorMessage = null) }
    viewModelScope.launch {
      adminAuthManager.createAdminAccount(usernameRaw = username, password = password)
        .onSuccess { session ->
          switchToAdminDashboard(session, onStopSyncService)
        }
        .onFailure { error ->
          _uiState.update {
            it.copy(
              adminAuthSubmitting = false,
              adminErrorMessage = error.localizedMessage ?: "Could not create Admin account.",
            )
          }
        }
    }
  }

  private fun switchToAdminDashboard(
    session: AdminSession,
    onStopSyncService: () -> Unit,
  ) {
    adminPollingJob?.cancel()
    registrationJob?.cancel()
    onStopSyncService()
    _authReadyFlow.value = false
    _deviceRegisteredFlow.value = false
    registeredForDeviceId = null
    _adminSessionFlow.value = session
    _screenModeFlow.value = AppScreenMode.ADMIN_DASHBOARD
    _uiState.update {
      it.copy(
        screenMode = AppScreenMode.ADMIN_DASHBOARD,
        isAuthReady = false,
        isAuthenticating = false,
        adminSession = session,
        adminAuthSubmitting = false,
        adminErrorMessage = null,
        selectedAdminDeviceId = null,
      )
    }
  }

  fun selectAdminDevice(deviceId: String) {
    _selectedAdminDeviceIdFlow.value = deviceId
    _uiState.update { it.copy(selectedAdminDeviceId = deviceId, adminErrorMessage = null) }
  }

  fun toggleRemoteDeviceTransfer(deviceId: String, active: Boolean) {
    if (_uiState.value.adminToggleSubmittingDeviceId != null) return
    _uiState.update {
      it.copy(
        adminToggleSubmittingDeviceId = deviceId,
        adminErrorMessage = null,
      )
    }
    viewModelScope.launch {
      repository.setTransferActive(deviceId = deviceId, active = active)
        .onSuccess {
          _uiState.update {
            it.copy(
              adminToggleSubmittingDeviceId = null,
              infoMessage = if (active) {
                "Device auto-sync resumed remotely."
              } else {
                "Device auto-sync paused remotely."
              },
            )
          }
        }
        .onFailure { error ->
          _uiState.update {
            it.copy(
              adminToggleSubmittingDeviceId = null,
              adminErrorMessage = error.localizedMessage ?: "Unable to update device status.",
            )
          }
        }
    }
  }

  fun signOutAdmin() {
    viewModelScope.launch {
      adminAuthManager.signOutAdmin()
      _adminSessionFlow.value = null
      _selectedAdminDeviceIdFlow.value = null
      _authReadyFlow.value = false
      _deviceRegisteredFlow.value = false
      registeredForDeviceId = null
      _screenModeFlow.value = AppScreenMode.DEVICE_SENDER
      _uiState.update {
        it.copy(
          screenMode = AppScreenMode.DEVICE_SENDER,
          adminSession = null,
          selectedAdminDeviceId = null,
          adminErrorMessage = null,
          isAuthReady = false,
          isAuthenticating = true,
          adminStatus = configStore.getAdminUid()?.let { uid -> AdminConfigStatus.Ready(uid) }
            ?: AdminConfigStatus.Checking,
        )
      }
      initializeSilentAuth(allowSwitchFromAdmin = true)
    }
  }

  fun clearBannerMessages() {
    _uiState.update { it.copy(errorMessage = null, infoMessage = null, adminErrorMessage = null) }
  }

  fun showError(message: String) {
    _uiState.update { it.copy(errorMessage = message) }
  }

  fun ensureDeviceRegistered(onSyncActivated: () -> Unit) {
    val state = _uiState.value
    if (state.screenMode != AppScreenMode.DEVICE_SENDER) return
    if (!state.isAuthReady) return
    if (registrationJob?.isActive == true) return
    if (registeredForDeviceId == state.deviceId && state.adminStatus is AdminConfigStatus.Ready) {
      return
    }
    discoverAdminAndRegister(onSyncActivated = onSyncActivated)
  }

  fun retryConnection(onSyncActivated: () -> Unit) {
    if (_uiState.value.screenMode != AppScreenMode.DEVICE_SENDER) return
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
      configStore = configStore,
    )
      .onSuccess { device ->
        registeredForDeviceId = state.deviceId
        _deviceRegisteredFlow.value = true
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
        if (_uiState.value.screenMode != AppScreenMode.DEVICE_SENDER) continue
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
