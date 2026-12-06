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
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.Sms
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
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
import com.example.data.ChannelSession
import com.example.data.DecryptedSms
import com.example.data.TransferChannel
import com.example.data.UiState
import com.example.sync.SmsSyncService
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmsBridgeScreen(
  viewModel: SmsBridgeViewModel,
  onSignOut: () -> Unit,
) {
  val context = LocalContext.current
  val lifecycleOwner = LocalLifecycleOwner.current
  val scope = rememberCoroutineScope()
  val snackbarHostState = remember { SnackbarHostState() }

  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  val channelState by viewModel.channelState.collectAsStateWithLifecycle()
  val messagesState by viewModel.messagesState.collectAsStateWithLifecycle()

  var hasSmsPermission by remember {
    mutableStateOf(hasSmsPermissions(context))
  }
  var showSettingsFallback by remember {
    mutableStateOf(false)
  }

  // Automatically re-detect SMS permission when returning from system Settings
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
      viewModel.autoStartTransfer(
        onSyncActivated = { SmsSyncService.start(context) },
      )
    }
  }

  val session = uiState.session
  val isLiveSenderActive = session != null &&
    channelState?.transferActive == true &&
    hasSmsPermission

  // Auto-start SMS transfer and background sync as soon as SMS permission is granted
  LaunchedEffect(hasSmsPermission, session?.channelId) {
    if (hasSmsPermission && session != null) {
      viewModel.autoStartTransfer(
        onSyncActivated = { SmsSyncService.start(context) },
      )
    }
  }

  // Keep foreground service running whenever transfer is active
  LaunchedEffect(isLiveSenderActive) {
    if (isLiveSenderActive) {
      SmsSyncService.start(context)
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
        actions = {
          IconButton(
            onClick = onSignOut,
            modifier = Modifier
              .minimumInteractiveComponentSize()
              .testTag("sign_out_button"),
          ) {
            Icon(
              imageVector = Icons.AutoMirrored.Rounded.Logout,
              contentDescription = stringResource(R.string.action_sign_out),
            )
          }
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
        if (session == null) {
          MissingSessionCard(onSignOut = onSignOut)
        } else {
          SenderBridgeContent(
            session = session,
            channel = channelState,
            messagesState = messagesState,
            hasSmsPermission = hasSmsPermission,
            showSettingsFallback = showSettingsFallback,
            isSubmitting = uiState.isSubmitting,
            errorMessage = uiState.errorMessage,
            onRequestPermission = {
              permissionLauncher.launch(requiredPermissions())
            },
            onOpenSettings = {
              openAppSettings(context)
            },
            onResumeTransfer = {
              if (!hasSmsPermission) {
                permissionLauncher.launch(requiredPermissions())
              } else {
                viewModel.startTransfer(
                  onSyncActivated = { SmsSyncService.start(context) },
                )
              }
            },
            onStopTransfer = {
              viewModel.stopTransfer { SmsSyncService.stop(context) }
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
}

@Composable
private fun ColumnScope.SenderBridgeContent(
  session: ChannelSession,
  channel: TransferChannel?,
  messagesState: UiState<List<DecryptedSms>>,
  hasSmsPermission: Boolean,
  showSettingsFallback: Boolean,
  isSubmitting: Boolean,
  errorMessage: String?,
  onRequestPermission: () -> Unit,
  onOpenSettings: () -> Unit,
  onResumeTransfer: () -> Unit,
  onStopTransfer: () -> Unit,
  onCopyMessage: (DecryptedSms) -> Unit,
) {
  val syncedCount = (messagesState as? UiState.Success)?.data?.size ?: (channel?.messageCount?.toInt() ?: 0)

  AnimatedContent(
    targetState = hasSmsPermission,
    transitionSpec = { fadeIn() togetherWith fadeOut() },
    label = "permission_to_live_bridge",
  ) { permissionGranted ->
    if (!permissionGranted) {
      OneTapPermissionHeroCard(
        username = session.username,
        showSettingsFallback = showSettingsFallback,
        onRequestPermission = onRequestPermission,
        onOpenSettings = onOpenSettings,
      )
    } else {
      LiveBridgeStatusCard(
        session = session,
        channel = channel,
        syncedCount = syncedCount,
        isSubmitting = isSubmitting,
        onResumeTransfer = onResumeTransfer,
        onStopTransfer = onStopTransfer,
      )
    }
  }

  if (!errorMessage.isNullOrBlank()) {
    Surface(
      color = MaterialTheme.colorScheme.errorContainer,
      shape = MaterialTheme.shapes.small,
      modifier = Modifier.fillMaxWidth(),
    ) {
      Text(
        text = errorMessage,
        color = MaterialTheme.colorScheme.onErrorContainer,
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.padding(12.dp),
      )
    }
  }

  if (hasSmsPermission && channel != null) {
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
