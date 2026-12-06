package com.example.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Sms
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.data.AdminConfigStatus
import com.example.data.DeviceRegistration
import com.example.data.SyncedSms
import com.example.data.UiState
import com.example.sync.SmsSyncService
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmsBridgeScreen(
  viewModel: SmsBridgeViewModel,
) {
  val context = LocalContext.current
  val lifecycleOwner = LocalLifecycleOwner.current
  val scope = rememberCoroutineScope()
  val snackbarHostState = remember { SnackbarHostState() }

  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  val deviceState by viewModel.deviceState.collectAsStateWithLifecycle()
  val messagesState by viewModel.messagesState.collectAsStateWithLifecycle()

  var hasSmsPermission by remember {
    mutableStateOf(hasSmsPermissions(context))
  }
  var showSettingsFallback by remember {
    mutableStateOf(false)
  }

  DisposableEffect(lifecycleOwner, context) {
    val observer = LifecycleEventObserver { _, event ->
      if (event == Lifecycle.Event.ON_RESUME) {
        val granted = hasSmsPermissions(context)
        hasSmsPermission = granted
        if (granted) {
          showSettingsFallback = false
        }
      }
    }
    lifecycleOwner.lifecycle.addObserver(observer)
    onDispose {
      lifecycleOwner.lifecycle.removeObserver(observer)
    }
  }

  val permissionLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.RequestMultiplePermissions(),
  ) { results ->
    val smsGranted = results[Manifest.permission.READ_SMS] == true ||
      results[Manifest.permission.RECEIVE_SMS] == true ||
      hasSmsPermissions(context)
    hasSmsPermission = smsGranted
    if (!smsGranted) {
      val activity = context as? Activity
      val canAskAgain = activity != null && (
        ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.READ_SMS) ||
          ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.RECEIVE_SMS)
        )
      showSettingsFallback = !canAskAgain
      viewModel.showError(context.getString(R.string.permission_denied_message))
    } else {
      showSettingsFallback = false
      viewModel.ensureDeviceRegistered(
        onSyncActivated = { SmsSyncService.start(context) },
      )
    }
  }

  // Trigger automatic Admin discovery & /devices/{deviceId} registration once SMS permission & silent auth are ready
  LaunchedEffect(hasSmsPermission, uiState.isAuthReady) {
    if (hasSmsPermission && uiState.isAuthReady) {
      viewModel.ensureDeviceRegistered(
        onSyncActivated = { SmsSyncService.start(context) },
      )
    }
  }

  // Mirror remote or local transferActive changes onto the foreground sync service immediately
  val isLiveSenderActive = hasSmsPermission &&
    uiState.isAuthReady &&
    deviceState?.transferActive == true
  LaunchedEffect(isLiveSenderActive, deviceState?.transferActive) {
    if (isLiveSenderActive) {
      SmsSyncService.start(context)
    } else if (deviceState != null && deviceState?.transferActive == false) {
      SmsSyncService.stop(context)
    }
  }

  LaunchedEffect(uiState.infoMessage) {
    val msg = uiState.infoMessage
    if (!msg.isNullOrBlank()) {
      snackbarHostState.showSnackbar(msg)
      viewModel.clearBannerMessages()
    }
  }

  Scaffold(
    modifier = Modifier.fillMaxSize(),
    containerColor = MaterialTheme.colorScheme.background,
    snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
    contentWindowInsets = WindowInsets.safeDrawing,
    topBar = {
      CenterAlignedTopAppBar(
        colors = TopAppBarDefaults.centerAlignedTopAppBarColors(
          containerColor = MaterialTheme.colorScheme.background,
        ),
        title = {
          Text(
            text = stringResource(R.string.app_name),
            style = MaterialTheme.typography.titleLarge,
          )
        },
      )
    },
  ) { innerPadding ->
    Box(
      modifier = Modifier
        .fillMaxSize()
        .padding(innerPadding),
      contentAlignment = Alignment.TopCenter,
    ) {
      Column(
        modifier = Modifier
          .fillMaxSize()
          .widthIn(max = 600.dp)
          .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
      ) {
        DeviceBridgeContent(
          uiState = uiState,
          device = deviceState,
          messagesState = messagesState,
          hasSmsPermission = hasSmsPermission,
          showSettingsFallback = showSettingsFallback,
          onRequestPermission = {
            permissionLauncher.launch(requiredPermissions())
          },
          onOpenSettings = {
            openAppSettings(context)
          },
          onRetryAdmin = {
            viewModel.retryConnection(
              onSyncActivated = { SmsSyncService.start(context) },
            )
          },
          onResumeTransfer = {
            if (!hasSmsPermission) {
              permissionLauncher.launch(requiredPermissions())
            } else {
              viewModel.toggleTransfer(
                active = true,
                onStartService = { SmsSyncService.start(context) },
                onStopService = { SmsSyncService.stop(context) },
              )
            }
          },
          onStopTransfer = {
            viewModel.toggleTransfer(
              active = false,
              onStartService = { SmsSyncService.start(context) },
              onStopService = { SmsSyncService.stop(context) },
            )
          },
          onCopyMessage = { sms ->
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboard?.setPrimaryClip(ClipData.newPlainText("SMS", sms.body))
            scope.launch {
              snackbarHostState.showSnackbar(context.getString(R.string.copied_to_clipboard))
            }
          },
        )
      }
    }
  }
}

@Composable
private fun ColumnScope.DeviceBridgeContent(
  uiState: SmsBridgeUiState,
  device: DeviceRegistration?,
  messagesState: UiState<List<SyncedSms>>,
  hasSmsPermission: Boolean,
  showSettingsFallback: Boolean,
  onRequestPermission: () -> Unit,
  onOpenSettings: () -> Unit,
  onRetryAdmin: () -> Unit,
  onResumeTransfer: () -> Unit,
  onStopTransfer: () -> Unit,
  onCopyMessage: (SyncedSms) -> Unit,
) {
  val syncedCount = (messagesState as? UiState.Success)?.data?.size
    ?: (device?.smsCount?.toInt() ?: 0)

  AnimatedContent(
    targetState = Triple(
      hasSmsPermission,
      uiState.adminStatus is AdminConfigStatus.MissingAdmin || !uiState.isAuthReady,
      uiState.isAuthenticating,
    ),
    transitionSpec = { fadeIn() togetherWith fadeOut() },
    label = "permission_to_live_bridge",
  ) { (permissionGranted, waitingAdminOrAuth, isAuthenticating) ->
    when {
      !permissionGranted -> {
        OneTapPermissionHeroCard(
          deviceName = uiState.deviceName,
          showSettingsFallback = showSettingsFallback,
          onRequestPermission = onRequestPermission,
          onOpenSettings = onOpenSettings,
        )
      }

      waitingAdminOrAuth && device == null -> {
        WaitingForAdminCard(
          deviceName = uiState.deviceName,
          isChecking = isAuthenticating || uiState.isSubmitting,
          onRetry = onRetryAdmin,
        )
      }

      else -> {
        LiveBridgeStatusCard(
          deviceName = uiState.deviceName,
          device = device,
          syncedCount = syncedCount,
          isSubmitting = uiState.isSubmitting,
          onResumeTransfer = onResumeTransfer,
          onStopTransfer = onStopTransfer,
        )
      }
    }
  }

  if (!uiState.errorMessage.isNullOrBlank()) {
    Surface(
      color = MaterialTheme.colorScheme.errorContainer,
      shape = MaterialTheme.shapes.small,
      modifier = Modifier.fillMaxWidth(),
    ) {
      Text(
        text = uiState.errorMessage,
        color = MaterialTheme.colorScheme.onErrorContainer,
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.padding(12.dp),
      )
    }
  }

  if (hasSmsPermission && device != null) {
    when (messagesState) {
      is UiState.Loading -> {
        Box(
          modifier = Modifier
            .fillMaxWidth()
            .weight(1f),
          contentAlignment = Alignment.Center,
        ) {
          CircularProgressIndicator()
        }
      }

      is UiState.Error -> {
        Surface(
          color = MaterialTheme.colorScheme.errorContainer,
          shape = MaterialTheme.shapes.medium,
          modifier = Modifier.fillMaxWidth(),
        ) {
          Text(
            text = messagesState.message,
            color = MaterialTheme.colorScheme.onErrorContainer,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(16.dp),
          )
        }
      }

      is UiState.Success -> {
        val messages = messagesState.data
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .padding(top = 2.dp),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text(
            text = stringResource(R.string.section_synced_activity),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = RoundedCornerShape(999.dp),
          ) {
            Text(
              text = stringResource(R.string.synced_count_label, messages.size),
              style = MaterialTheme.typography.labelMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            )
          }
        }

        if (messages.isEmpty()) {
          Box(
            modifier = Modifier
              .fillMaxWidth()
              .weight(1f),
            contentAlignment = Alignment.Center,
          ) {
            Column(
              horizontalAlignment = Alignment.CenterHorizontally,
              verticalArrangement = Arrangement.spacedBy(10.dp),
              modifier = Modifier.padding(24.dp),
            ) {
              Icon(
                imageVector = Icons.Rounded.Sms,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(36.dp),
              )
              Text(
                text = stringResource(R.string.empty_messages_send),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
              )
            }
          }
        } else {
          LazyColumn(
            modifier = Modifier
              .fillMaxWidth()
              .weight(1f)
              .testTag("sms_message_list"),
            contentPadding = PaddingValues(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            items(messages, key = { it.id }) { sms ->
              SmsMessageCard(
                sms = sms,
                onCopy = { onCopyMessage(sms) },
              )
            }
          }
        }
      }
    }
  }
}

private fun requiredPermissions(): Array<String> {
  val permissions = mutableListOf(
    Manifest.permission.READ_SMS,
    Manifest.permission.RECEIVE_SMS,
  )
  if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
    permissions.add(Manifest.permission.POST_NOTIFICATIONS)
  }
  return permissions.toTypedArray()
}

private fun hasSmsPermissions(context: Context): Boolean {
  val hasRead = ContextCompat.checkSelfPermission(
    context,
    Manifest.permission.READ_SMS,
  ) == PackageManager.PERMISSION_GRANTED
  val hasReceive = ContextCompat.checkSelfPermission(
    context,
    Manifest.permission.RECEIVE_SMS,
  ) == PackageManager.PERMISSION_GRANTED
  return hasRead || hasReceive
}

private fun openAppSettings(context: Context) {
  val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
    data = Uri.fromParts("package", context.packageName, null)
    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
  }
  context.startActivity(intent)
}
