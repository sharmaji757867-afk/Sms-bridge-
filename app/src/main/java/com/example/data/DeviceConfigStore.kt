package com.example.data

import android.content.Context
import android.os.Build
import java.security.SecureRandom
import java.util.UUID

class DeviceConfigStore(context: Context) {
  private val prefs = context.applicationContext.getSharedPreferences(
    PREFS_NAME,
    Context.MODE_PRIVATE,
  )

  fun getOrCreateCredentials(): DeviceCredentials {
    synchronized(LOCK) {
      val existingId = prefs.getString(KEY_DEVICE_ID, null)?.takeIf { it.isNotBlank() }
      val existingEmail = prefs.getString(KEY_DEVICE_EMAIL, null)?.takeIf { it.isNotBlank() }
      val existingPassword = prefs.getString(KEY_DEVICE_PASSWORD, null)?.takeIf { it.isNotBlank() }
      val accountCreated = prefs.getBoolean(KEY_ACCOUNT_CREATED, false)

      if (existingId != null && existingEmail != null && existingPassword != null) {
        return DeviceCredentials(
          deviceId = existingId,
          email = existingEmail,
          password = existingPassword,
          accountCreated = accountCreated,
        )
      }

      val newDeviceId = UUID.randomUUID().toString().replace("-", "")
      val shortId = newDeviceId.take(12)
      val newEmail = "dev_${shortId}@smsbridge.app"
      val newPassword = generatePassword(PASSWORD_LENGTH)

      prefs.edit()
        .putString(KEY_DEVICE_ID, newDeviceId)
        .putString(KEY_DEVICE_EMAIL, newEmail)
        .putString(KEY_DEVICE_PASSWORD, newPassword)
        .putBoolean(KEY_ACCOUNT_CREATED, false)
        .commit()

      return DeviceCredentials(
        deviceId = newDeviceId,
        email = newEmail,
        password = newPassword,
        accountCreated = false,
      )
    }
  }

  fun markAccountCreated(created: Boolean) {
    prefs.edit().putBoolean(KEY_ACCOUNT_CREATED, created).apply()
  }

  fun markDeviceRegistered(uid: String, deviceId: String) {
    prefs.edit()
      .putString(KEY_REGISTERED_UID, uid)
      .putString(KEY_REGISTERED_DEVICE_ID, deviceId)
      .apply()
  }

  fun isDeviceRegistered(uid: String, deviceId: String): Boolean {
    return prefs.getString(KEY_REGISTERED_UID, null) == uid &&
      prefs.getString(KEY_REGISTERED_DEVICE_ID, null) == deviceId
  }

  fun saveAdminUid(adminUid: String) {
    prefs.edit().putString(KEY_ADMIN_UID, adminUid).apply()
  }

  fun getAdminUid(): String? {
    return prefs.getString(KEY_ADMIN_UID, null)?.trim()?.takeIf { it.isNotBlank() }
  }

  fun setAdminSessionActive(active: Boolean, username: String? = null) {
    val editor = prefs.edit().putBoolean(KEY_ADMIN_SESSION_ACTIVE, active)
    if (active && !username.isNullOrBlank()) {
      editor.putString(KEY_ADMIN_USERNAME, username.trim())
    } else if (!active) {
      editor.remove(KEY_ADMIN_USERNAME)
    }
    editor.apply()
  }

  fun isAdminSessionActive(): Boolean {
    return prefs.getBoolean(KEY_ADMIN_SESSION_ACTIVE, false)
  }

  fun getAdminUsername(): String? {
    return prefs.getString(KEY_ADMIN_USERNAME, null)?.trim()?.takeIf { it.isNotBlank() }
  }

  fun setTransferPaused(paused: Boolean) {
    prefs.edit().putBoolean(KEY_TRANSFER_PAUSED, paused).apply()
  }

  fun isTransferPaused(): Boolean {
    return prefs.getBoolean(KEY_TRANSFER_PAUSED, false)
  }

  fun setSyncSinceMs(timestampMs: Long) {
    prefs.edit().putLong(KEY_SYNC_SINCE_MS, timestampMs).apply()
  }

  fun getSyncSinceMs(): Long {
    return prefs.getLong(KEY_SYNC_SINCE_MS, 0L)
  }

  fun getDeviceName(): String {
    return "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "Android Device" }
  }

  private fun generatePassword(length: Int): String {
    val random = SecureRandom()
    return buildString(length) {
      repeat(length) {
        append(PASSWORD_ALPHABET[random.nextInt(PASSWORD_ALPHABET.length)])
      }
    }
  }

  private companion object {
    val LOCK = Any()
    const val PREFS_NAME = "sms_bridge_device_prefs"
    const val KEY_DEVICE_ID = "device_id"
    const val KEY_DEVICE_EMAIL = "device_email"
    const val KEY_DEVICE_PASSWORD = "device_password"
    const val KEY_ACCOUNT_CREATED = "device_account_created"
    const val KEY_REGISTERED_UID = "registered_device_uid"
    const val KEY_REGISTERED_DEVICE_ID = "registered_device_id"
    const val KEY_ADMIN_UID = "discovered_admin_uid"
    const val KEY_ADMIN_SESSION_ACTIVE = "admin_session_active"
    const val KEY_ADMIN_USERNAME = "admin_session_username"
    const val KEY_TRANSFER_PAUSED = "transfer_paused"
    const val KEY_SYNC_SINCE_MS = "sync_since_ms"
    const val PASSWORD_LENGTH = 24
    const val PASSWORD_ALPHABET =
      "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789!@#%^&*_-"
  }
}
