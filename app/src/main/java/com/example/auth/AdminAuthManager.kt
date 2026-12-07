package com.example.auth

import com.example.data.AdminSession
import com.example.data.DeviceConfigStore
import com.example.data.OperationType
import com.example.data.handleFirestoreError
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.FirebaseAuthUserCollisionException
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

class AdminAuthManager(
  private val db: FirebaseFirestore,
  private val configStore: DeviceConfigStore,
  private val auth: FirebaseAuth = Firebase.auth,
) {
  fun normalizeUsername(raw: String): String =
    raw.trim().removePrefix("@").lowercase()

  fun isValidUsername(normalized: String): Boolean =
    normalized.length in 3..30 && normalized.matches(USERNAME_REGEX)

  fun restoreAdminSessionIfActive(): AdminSession? {
    if (!configStore.isAdminSessionActive()) return null
    val current = auth.currentUser ?: run {
      configStore.setAdminSessionActive(false, null)
      return null
    }
    val email = current.email.orEmpty()
    if (email.startsWith("dev_") && email.endsWith("@smsbridge.app")) {
      configStore.setAdminSessionActive(false, null)
      return null
    }
    val username = configStore.getAdminUsername()
      ?: email.substringBefore("@").ifBlank { "Admin" }
    return AdminSession(
      uid = current.uid,
      username = username,
      email = email,
    )
  }

  suspend fun signInAdmin(
    identifierRaw: String,
    password: String,
  ): Result<AdminSession> {
    val trimmedIdentifier = identifierRaw.trim()
    if (trimmedIdentifier.isBlank()) {
      return Result.failure(IllegalArgumentException("Enter your Admin username or email."))
    }
    if (password.length < 6) {
      return Result.failure(IllegalArgumentException("Password must be at least 6 characters."))
    }

    return try {
      val isDirectEmail = trimmedIdentifier.contains("@") && !trimmedIdentifier.startsWith("@")
      val normalizedUsername = if (isDirectEmail) {
        trimmedIdentifier.substringBefore("@").lowercase().take(30).ifBlank { "admin" }
      } else {
        normalizeUsername(trimmedIdentifier)
      }

      if (!isDirectEmail && !isValidUsername(normalizedUsername)) {
        return Result.failure(
          IllegalArgumentException(
            "Username must be 3–30 characters (letters, numbers, _, ., -)."
          )
        )
      }

      val resolvedEmail = if (isDirectEmail) {
        trimmedIdentifier
      } else {
        val lookupPath = "usernames/$normalizedUsername"
        val lookupSnap = try {
          db.collection("usernames").document(normalizedUsername).get().await()
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          handleFirestoreError(e, OperationType.GET, lookupPath)
          null
        }
        lookupSnap?.getString("email")?.trim()?.takeIf { it.isNotBlank() }
          ?: "${normalizedUsername}@smsbridge.app"
      }

      val authResult = auth.signInWithEmailAndPassword(resolvedEmail, password).await()
      val user = authResult.user ?: return Result.failure(
        IllegalStateException("Unable to sign in as Admin.")
      )

      val (isPrimary, activeAdminUidInConfig) = claimOrVerifyAdminConfig(
        uid = user.uid,
        adminUsername = normalizedUsername,
      )

      configStore.setAdminSessionActive(true, normalizedUsername)
      Result.success(
        AdminSession(
          uid = user.uid,
          username = normalizedUsername,
          email = resolvedEmail,
          isPrimaryAdmin = isPrimary,
          activeAdminUidInConfig = activeAdminUidInConfig,
        )
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: FirebaseAuthException) {
      Result.failure(IllegalStateException(mapAdminAuthError(e, isSignUp = false)))
    } catch (e: Exception) {
      Result.failure(IllegalStateException(e.localizedMessage ?: "Admin sign-in failed."))
    }
  }

  suspend fun createAdminAccount(
    usernameRaw: String,
    password: String,
  ): Result<AdminSession> {
    val username = normalizeUsername(usernameRaw)
    if (!isValidUsername(username)) {
      return Result.failure(
        IllegalArgumentException(
          "Username must be 3–30 characters (letters, numbers, _, ., -)."
        )
      )
    }
    if (password.length < 6) {
      return Result.failure(IllegalArgumentException("Password must be at least 6 characters."))
    }

    return try {
      val existingLookup = db.collection("usernames").document(username).get().await()
      if (existingLookup.exists()) {
        return Result.failure(
          IllegalStateException("Username @$username already exists. Please use Sign In.")
        )
      }

      val email = "${username}@smsbridge.app"
      val authResult = auth.createUserWithEmailAndPassword(email, password).await()
      val user = authResult.user ?: return Result.failure(
        IllegalStateException("Failed to create Admin account.")
      )

      val uid = user.uid
      runCatching {
        db.collection("users").document(uid).set(
          mapOf(
            "userId" to uid,
            "username" to username,
            "email" to email,
            "adminUid" to uid,
            "createdAt" to FieldValue.serverTimestamp(),
            "updatedAt" to FieldValue.serverTimestamp(),
          )
        ).await()
      }
      runCatching {
        db.collection("usernames").document(username).set(
          mapOf(
            "uid" to uid,
            "username" to username,
            "email" to email,
            "createdAt" to FieldValue.serverTimestamp(),
            "updatedAt" to FieldValue.serverTimestamp(),
          )
        ).await()
      }

      val (isPrimary, activeAdminUidInConfig) = claimOrVerifyAdminConfig(
        uid = uid,
        adminUsername = username,
      )
      configStore.setAdminSessionActive(true, username)

      Result.success(
        AdminSession(
          uid = uid,
          username = username,
          email = email,
          isPrimaryAdmin = isPrimary,
          activeAdminUidInConfig = activeAdminUidInConfig,
        )
      )
    } catch (e: CancellationException) {
      throw e
    } catch (_: FirebaseAuthUserCollisionException) {
      Result.failure(
        IllegalStateException("Username @$username is already registered. Please use Sign In.")
      )
    } catch (e: FirebaseAuthException) {
      Result.failure(IllegalStateException(mapAdminAuthError(e, isSignUp = true)))
    } catch (e: Exception) {
      Result.failure(IllegalStateException(e.localizedMessage ?: "Admin account creation failed."))
    }
  }

  suspend fun refreshAdminConfigStatus(session: AdminSession): AdminSession {
    return try {
      val (isPrimary, activeUid) = claimOrVerifyAdminConfig(
        uid = session.uid,
        adminUsername = session.username,
      )
      session.copy(
        isPrimaryAdmin = isPrimary,
        activeAdminUidInConfig = activeUid,
      )
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      session
    }
  }

  private suspend fun claimOrVerifyAdminConfig(
    uid: String,
    adminUsername: String,
  ): Pair<Boolean, String?> {
    val configPath = "app_config/admin"
    val ref = db.collection("app_config").document("admin")
    val safeName = adminUsername.trim().ifBlank { "admin" }.take(64)
    return try {
      val snap = ref.get().await()
      if (!snap.exists()) {
        ref.set(
          mapOf(
            "adminUid" to uid,
            "adminUsername" to safeName,
            "createdAt" to FieldValue.serverTimestamp(),
            "updatedAt" to FieldValue.serverTimestamp(),
          )
        ).await()
        configStore.saveAdminUid(uid)
        true to uid
      } else {
        val currentAdminUid = snap.getString("adminUid")?.trim()?.takeIf { it.isNotBlank() }
        if (currentAdminUid == uid) {
          ref.update(
            mapOf(
              "adminUsername" to safeName,
              "updatedAt" to FieldValue.serverTimestamp(),
            )
          ).await()
          configStore.saveAdminUid(uid)
          true to uid
        } else {
          false to currentAdminUid
        }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      handleFirestoreError(e, OperationType.WRITE, configPath)
      false to null
    }
  }

  suspend fun signOutAdmin() {
    withContext(NonCancellable) {
      configStore.setAdminSessionActive(false, null)
      auth.signOut()
    }
  }

  private fun mapAdminAuthError(
    e: FirebaseAuthException,
    isSignUp: Boolean,
  ): String {
    return when (e.errorCode) {
      "ERROR_INVALID_CREDENTIAL",
      "ERROR_WRONG_PASSWORD",
      "ERROR_USER_NOT_FOUND",
      -> if (isSignUp) {
        "Unable to create Admin account with these credentials."
      } else {
        "Incorrect username/password, or account not created yet. Try 'Create Admin' if this is your first time."
      }
      "ERROR_EMAIL_ALREADY_IN_USE" ->
        "This username is already registered. Please switch to Sign In."
      "ERROR_WEAK_PASSWORD" ->
        "Password is too weak. Please use at least 6 characters."
      "ERROR_NETWORK_REQUEST_FAILED" ->
        "Network error. Check internet connection and try again."
      else -> e.localizedMessage ?: "Admin authentication error (${e.errorCode})."
    }
  }

  private companion object {
    val USERNAME_REGEX = Regex("^[a-z0-9_\\.\\-]+$")
  }
}
