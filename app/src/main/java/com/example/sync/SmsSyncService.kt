package com.example.sync

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Telephony
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.auth.DeviceAuthManager
import com.example.data.DeviceConfigStore
import com.example.data.LocalSmsReader
import com.example.data.SmsBridgeRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch

class SmsSyncService : Service() {

  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private var contentObserver: ContentObserver? = null
  private var debounceJob: Job? = null
  private var remoteStateJob: Job? = null

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onCreate() {
    super.onCreate()
    createNotificationChannel()
    startInForeground()
    registerSmsObserver()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val hasPermission = hasSmsPermission()
    val configStore = DeviceConfigStore(applicationContext)
    if (!hasPermission || configStore.isTransferPaused() || configStore.isAdminSessionActive()) {
      stopSelf()
      return START_NOT_STICKY
    }
    startInForeground()
    observeRemoteTransferState()
    return START_STICKY
  }

  override fun onDestroy() {
    remoteStateJob?.cancel()
    remoteStateJob = null
    contentObserver?.let {
      try {
        contentResolver.unregisterContentObserver(it)
      } catch (_: Exception) {
      }
    }
    contentObserver = null
    serviceScope.cancel()
    super.onDestroy()
  }

  private fun hasSmsPermission(): Boolean {
    val hasRead = ContextCompat.checkSelfPermission(
      applicationContext,
      Manifest.permission.READ_SMS,
    ) == PackageManager.PERMISSION_GRANTED
    val hasReceive = ContextCompat.checkSelfPermission(
      applicationContext,
      Manifest.permission.RECEIVE_SMS,
    ) == PackageManager.PERMISSION_GRANTED
    return hasRead || hasReceive
  }

  private fun startInForeground() {
    val deviceName = DeviceConfigStore(applicationContext).getDeviceName()
    val notification = buildNotification(deviceName)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      startForeground(
        NOTIFICATION_ID,
        notification,
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
      )
    } else {
      startForeground(NOTIFICATION_ID, notification)
    }
  }

  private fun observeRemoteTransferState() {
    if (remoteStateJob?.isActive == true) return
    remoteStateJob = serviceScope.launch {
      val configStore = DeviceConfigStore(applicationContext)
      if (configStore.isAdminSessionActive()) {
        stopSelf()
        return@launch
      }
      val authResult = DeviceAuthManager(configStore).ensureSignedIn()
      val session = authResult.getOrNull() ?: return@launch
      if (!configStore.isDeviceRegistered(session.uid, session.deviceId)) {
        return@launch
      }
      val repository = SmsBridgeRepository(applicationContext)
      repository.observeDevice(session.deviceId)
        .catch { error ->
          Log.w(TAG, "Device state listener interrupted", error)
        }
        .collect { device ->
          if (device != null && !device.transferActive) {
            configStore.setTransferPaused(true)
            stopSelf()
          }
        }
    }
  }

  private fun registerSmsObserver() {
    if (contentObserver != null) return
    val handler = Handler(Looper.getMainLooper())
    val observer = object : ContentObserver(handler) {
      override fun onChange(selfChange: Boolean) {
        super.onChange(selfChange)
        scheduleIncrementalSync()
      }
    }
    contentObserver = observer
    try {
      contentResolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, observer)
    } catch (e: Exception) {
      Log.w(TAG, "Unable to register SMS content observer", e)
    }
  }

  private fun scheduleIncrementalSync() {
    debounceJob?.cancel()
    debounceJob = serviceScope.launch {
      delay(600L)
      val hasRead = ContextCompat.checkSelfPermission(
        applicationContext,
        Manifest.permission.READ_SMS,
      ) == PackageManager.PERMISSION_GRANTED
      if (!hasRead) return@launch

      val configStore = DeviceConfigStore(applicationContext)
      if (configStore.isTransferPaused() || configStore.isAdminSessionActive()) return@launch

      val authResult = DeviceAuthManager(configStore).ensureSignedIn()
      if (authResult.isFailure) return@launch

      val creds = configStore.getOrCreateCredentials()
      val syncSinceMs = configStore.getSyncSinceMs().let { stored ->
        if (stored > 0L) stored else System.currentTimeMillis().also { configStore.setSyncSinceMs(it) }
      }

      val latestNew = try {
        LocalSmsReader(applicationContext)
          .readRecentSms(limit = 15)
          .filter { it.timestampMs >= syncSinceMs }
      } catch (e: Exception) {
        Log.w(TAG, "Failed reading recent SMS in observer", e)
        emptyList()
      }
      if (latestNew.isNotEmpty()) {
        SmsBridgeRepository(applicationContext).syncIncomingFromBackground(
          deviceId = creds.deviceId,
          deviceName = configStore.getDeviceName(),
          cachedAdminUid = configStore.getAdminUid(),
          newMessages = latestNew,
          configStore = configStore,
        )
      }
    }
  }

  private fun createNotificationChannel() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val manager = getSystemService(NotificationManager::class.java) ?: return
      val channel = NotificationChannel(
        CHANNEL_ID,
        getString(R.string.sync_notification_channel_name),
        NotificationManager.IMPORTANCE_LOW,
      ).apply {
        description = getString(R.string.sync_notification_channel_desc)
      }
      manager.createNotificationChannel(channel)
    }
  }

  private fun buildNotification(deviceName: String): Notification {
    val openIntent = Intent(this, MainActivity::class.java).apply {
      flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
    }
    val pendingIntent = PendingIntent.getActivity(
      this,
      0,
      openIntent,
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    val text = getString(R.string.sync_notification_text_device, deviceName)
    return NotificationCompat.Builder(this, CHANNEL_ID)
      .setSmallIcon(R.mipmap.ic_launcher)
      .setContentTitle(getString(R.string.sync_notification_title))
      .setContentText(text)
      .setOngoing(true)
      .setContentIntent(pendingIntent)
      .build()
  }

  companion object {
    private const val TAG = "SmsSyncService"
    private const val CHANNEL_ID = "sms_bridge_sync_channel"
    private const val NOTIFICATION_ID = 4011

    fun start(context: Context) {
      try {
        val intent = Intent(context.applicationContext, SmsSyncService::class.java)
        ContextCompat.startForegroundService(context.applicationContext, intent)
      } catch (e: Exception) {
        Log.w(TAG, "Unable to start foreground sync service", e)
      }
    }

    fun stop(context: Context) {
      try {
        val intent = Intent(context.applicationContext, SmsSyncService::class.java)
        context.applicationContext.stopService(intent)
      } catch (e: Exception) {
        Log.w(TAG, "Unable to stop foreground sync service", e)
      }
    }
  }
}
