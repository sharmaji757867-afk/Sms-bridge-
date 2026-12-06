package com.example.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class SessionKeyStore(context: Context) {
  private val prefs = context.applicationContext.getSharedPreferences(
    PREFS_NAME,
    Context.MODE_PRIVATE,
  )

  fun saveSession(uid: String, session: ChannelSession) {
    val json = JSONObject().apply {
      put("channelId", session.channelId)
      put("username", session.username)
      put("ownerUid", session.ownerUid)
      put("adminUid", session.adminUid ?: "")
      put("salt", session.salt)
      put("aesKey", Base64.encodeToString(session.aesKey.encoded, Base64.NO_WRAP))
    }.toString()

    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.ENCRYPT_MODE, getOrCreateMasterKey())
    val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
    val encrypted = Base64.encodeToString(
      cipher.doFinal(json.toByteArray(StandardCharsets.UTF_8)),
      Base64.NO_WRAP,
    )
    prefs.edit().putString(keyForUser(uid), "$iv:$encrypted").apply()
  }

  fun loadSession(uid: String): ChannelSession? {
    val raw = prefs.getString(keyForUser(uid), null) ?: return null
    return try {
      val parts = raw.split(":", limit = 2)
      if (parts.size != 2) return null
      val iv = Base64.decode(parts[0], Base64.NO_WRAP)
      val cipherBytes = Base64.decode(parts[1], Base64.NO_WRAP)

      val cipher = Cipher.getInstance(TRANSFORMATION)
      cipher.init(Cipher.DECRYPT_MODE, getOrCreateMasterKey(), GCMParameterSpec(128, iv))
      val jsonStr = String(cipher.doFinal(cipherBytes), StandardCharsets.UTF_8)
      val json = JSONObject(jsonStr)

      val aesBytes = Base64.decode(json.getString("aesKey"), Base64.NO_WRAP)
      val adminUid = json.optString("adminUid").takeIf { it.isNotBlank() }
      ChannelSession(
        channelId = json.getString("channelId"),
        username = json.getString("username"),
        ownerUid = json.getString("ownerUid"),
        adminUid = adminUid,
        salt = json.getString("salt"),
        aesKey = SecretKeySpec(aesBytes, "AES"),
      )
    } catch (_: Exception) {
      null
    }
  }

  fun setTransferEnabled(uid: String, enabled: Boolean) {
    prefs.edit().putBoolean(enabledKeyForUser(uid), enabled).apply()
  }

  fun isTransferEnabled(uid: String): Boolean {
    return prefs.getBoolean(enabledKeyForUser(uid), false)
  }

  fun setTransferPaused(uid: String, paused: Boolean) {
    prefs.edit().putBoolean(pausedKeyForUser(uid), paused).apply()
  }

  fun isTransferPaused(uid: String): Boolean {
    return prefs.getBoolean(pausedKeyForUser(uid), false)
  }

  fun setSyncSinceMs(uid: String, timestampMs: Long) {
    prefs.edit().putLong(syncSinceKeyForUser(uid), timestampMs).apply()
  }

  fun getSyncSinceMs(uid: String): Long {
    return prefs.getLong(syncSinceKeyForUser(uid), 0L)
  }

  fun clearSession(uid: String) {
    prefs.edit()
      .remove(keyForUser(uid))
      .remove(enabledKeyForUser(uid))
      .remove(pausedKeyForUser(uid))
      .remove(syncSinceKeyForUser(uid))
      .apply()
  }

  private fun keyForUser(uid: String): String = "session_$uid"

  private fun enabledKeyForUser(uid: String): String = "transfer_enabled_$uid"

  private fun pausedKeyForUser(uid: String): String = "transfer_paused_$uid"

  private fun syncSinceKeyForUser(uid: String): String = "sync_since_ms_$uid"

  private fun getOrCreateMasterKey(): SecretKey {
    val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
    if (existing != null) return existing

    val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
    val spec = KeyGenParameterSpec.Builder(
      KEY_ALIAS,
      KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
    )
      .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
      .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
      .setKeySize(256)
      .build()
    generator.init(spec)
    return generator.generateKey()
  }

  private companion object {
    const val PREFS_NAME = "sms_bridge_session_vault"
    const val ANDROID_KEYSTORE = "AndroidKeyStore"
    const val KEY_ALIAS = "sms_bridge_session_master_key"
    const val TRANSFORMATION = "AES/GCM/NoPadding"
  }
}
