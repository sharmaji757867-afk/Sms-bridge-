package com.example.sync

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Telephony
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.auth.DeviceAuthManager
import com.example.data.DeviceConfigStore
import com.example.data.LocalSmsReader
import com.example.data.SmsBridgeRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

class SmsIncomingReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent?) {
    if (intent?.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
    val appContext = context.applicationContext

    val hasReceive = ContextCompat.checkSelfPermission(
      appContext,
      Manifest.permission.RECEIVE_SMS,
    ) == PackageManager.PERMISSION_GRANTED
    val hasRead = ContextCompat.checkSelfPermission(
      appContext,
      Manifest.permission.READ_SMS,
    ) == PackageManager.PERMISSION_GRANTED
    if (!hasReceive && !hasRead) return

    val configStore = DeviceConfigStore(appContext)
    if (configStore.isAdminSessionActive() || configStore.isTransferPaused()) return

    val creds = configStore.getOrCreateCredentials()
    val deviceName = configStore.getDeviceName()

    val syncSinceMs = configStore.getSyncSinceMs().let { stored ->
      if (stored > 0L) stored else System.currentTimeMillis().also { configStore.setSyncSinceMs(it) }
    }

    val smsReader = LocalSmsReader(appContext)
    val parsedIncoming = smsReader.parseIncomingSms(intent)

    val pendingResult = goAsync()
    CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
      try {
        val authResult = DeviceAuthManager(configStore).ensureSignedIn()
        if (authResult.isFailure) return@launch

        // Allow Telephony provider a brief moment to insert the new SMS so we can use its canonical _ID
        delay(450L)
        val recent = if (hasRead) {
          smsReader.readRecentSms(limit = 10)
            .filter { it.timestampMs >= (syncSinceMs - 60_000L) }
        } else {
          emptyList()
        }
        val messagesToSync = if (parsedIncoming.isEmpty()) {
          recent.filter { it.timestampMs >= syncSinceMs }.take(3)
        } else {
          parsedIncoming.map { incoming ->
            recent.firstOrNull { candidate ->
              candidate.body.trim() == incoming.body.trim() &&
                abs(candidate.timestampMs - incoming.timestampMs) <= 120_000L
            } ?: incoming
          }
        }
        if (messagesToSync.isNotEmpty()) {
          val repository = SmsBridgeRepository(appContext)
          repository.syncIncomingFromBackground(
            deviceId = creds.deviceId,
            deviceName = deviceName,
            cachedAdminUid = configStore.getAdminUid(),
            newMessages = messagesToSync,
            configStore = configStore,
          )
        }
      } catch (e: Exception) {
        Log.e(TAG, "Failed to sync incoming SMS from receiver", e)
      } finally {
        pendingResult.finish()
      }
    }
  }

  private companion object {
    const val TAG = "SmsIncomingReceiver"
  }
}
