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
import com.example.data.LocalSmsReader
import com.example.data.SessionKeyStore
import com.example.data.SmsBridgeRepository
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class SmsSyncService : Service() {

  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private var contentObserver: ContentObserver? = null
  private var debounceJob: Job? = null

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onCreate() {
    super.onCreate()
    createNotificationChannel()
    startInForeground()
    registerSmsObserver()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val uid = Firebase.auth.currentUser?.uid?.takeIf { it.isNotBlank() }
    val keyStore = SessionKeyStore(applicationContext)
    if (uid == null ||
      !keyStore.isTransferEnabled(uid) ||
      keyStore.isTransferPaused(uid) ||
      keyStore.loadSession(uid) == null
    ) {
      stopSelf()
      return START_NOT_STICKY
    }
    startInForeground()
    return START_STICKY
  }

  override fun onDestroy() {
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

  private fun startInForeground() {
    val uid = Firebase.auth.currentUser?.uid
    val username = uid?.let { SessionKeyStore(applicationContext).loadSession(it)?.username }
    val notification = buildNotification(username)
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

      val uid = Firebase.auth.currentUser?.uid?.takeIf { it.isNotBlank() } ?: return@launch
      val keyStore = SessionKeyStore(applicationContext)
      if (!keyStore.isTransferEnabled(uid) || keyStore.isTransferPaused(uid)) return@launch
      val session = keyStore.loadSession(uid) ?: return@launch

      val syncSinceMs = keyStore.getSyncSinceMs(uid).let { stored ->
        if (stored > 0L) stored else System.currentTimeMillis().also { keyStore.setSyncSinceMs(uid, it) }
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
        SmsBridgeRepository(applicationContext).syncIncomingFromBackground(session, latestNew)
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

  private fun buildNotification(username: String?): Notification {
    val openIntent = Intent(this, MainActivity::class.java).apply {
      flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
    }
    val pendingIntent = PendingIntent.getActivity(
      this,
      0,
      openIntent,
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    val text = if (!username.isNullOrBlank()) {
      getString(R.string.sync_notification_text_user, username)
    } else {
      getString(R.string.sync_notification_text)
    }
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
