package com.example.data

import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

object CryptoHelper {
  private const val PBKDF2_ALGO = "PBKDF2WithHmacSHA256"
  private const val PBKDF2_ITERATIONS = 10_000
  private const val KEY_LENGTH_BITS = 256
  private const val GCM_TAG_BITS = 128
  private const val GCM_IV_BYTES = 12
  private val USERNAME_REGEX = Regex("^[a-z0-9_.-]{3,30}$")

  fun normalizeUsername(raw: String): String = raw.trim().lowercase()

  fun validateCredentials(username: String, password: String): String? {
    val normalized = normalizeUsername(username)
    if (!USERNAME_REGEX.matches(normalized)) {
      return "Username must be 3–30 characters (letters, numbers, ., _, -)."
    }
    if (password.length < 4 || password.length > 64) {
      return "Password must be 4–64 characters."
    }
    return null
  }

  fun deriveChannelId(username: String, password: String): String {
    val input = "smsbridge:${normalizeUsername(username)}:$password"
    val digest = MessageDigest.getInstance("SHA-256")
      .digest(input.toByteArray(StandardCharsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
  }

  fun generateSaltBase64(): String {
    val salt = ByteArray(16)
    SecureRandom().nextBytes(salt)
    return Base64.encodeToString(salt, Base64.NO_WRAP)
  }

  fun deriveAesKey(password: String, saltBase64: String): SecretKeySpec {
    val saltBytes = Base64.decode(saltBase64, Base64.NO_WRAP)
    val spec = PBEKeySpec(password.toCharArray(), saltBytes, PBKDF2_ITERATIONS, KEY_LENGTH_BITS)
    val factory = SecretKeyFactory.getInstance(PBKDF2_ALGO)
    val keyBytes = factory.generateSecret(spec).encoded
    spec.clearPassword()
    return SecretKeySpec(keyBytes, "AES")
  }

  fun encryptText(plainText: String, key: SecretKeySpec): String {
    val iv = ByteArray(GCM_IV_BYTES)
    SecureRandom().nextBytes(iv)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
    val encrypted = cipher.doFinal(plainText.toByteArray(StandardCharsets.UTF_8))
    val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
    val dataB64 = Base64.encodeToString(encrypted, Base64.NO_WRAP)
    return "$ivB64:$dataB64"
  }

  fun decryptText(payload: String, key: SecretKeySpec): String {
    return try {
      val parts = payload.split(":", limit = 2)
      if (parts.size != 2) return ""
      val iv = Base64.decode(parts[0], Base64.NO_WRAP)
      val cipherBytes = Base64.decode(parts[1], Base64.NO_WRAP)
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
      String(cipher.doFinal(cipherBytes), StandardCharsets.UTF_8)
    } catch (_: Exception) {
      "[Unable to decrypt]"
    }
  }
}
