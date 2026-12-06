package com.example.auth

import android.content.Context
import com.example.R
import com.example.data.CryptoHelper
import com.example.data.OperationType
import com.example.data.UserProfile
import com.example.data.UsernameLookup
import com.example.data.handleFirestoreError
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.tasks.await

internal fun FirebaseAuth.authStateFlow(): Flow<FirebaseUser?> = callbackFlow {
  val listener = FirebaseAuth.AuthStateListener { auth ->
    trySend(auth.currentUser)
  }
  addAuthStateListener(listener)
  awaitClose { removeAuthStateListener(listener) }
}

data class LoginSuccess(
  val uid: String,
  val username: String,
  val email: String,
  val adminUid: String?,
)

class AuthRepository(
  private val db: FirebaseFirestore,
  private val auth: FirebaseAuth = Firebase.auth,
) {
  constructor(context: Context) : this(
    FirebaseFirestore.getInstance(
      context.applicationContext.getString(R.string.firestore_database_id)
    )
  )

  suspend fun loginWithUsernameOrEmail(
    identifierRaw: String,
    password: String,
  ): Result<LoginSuccess> {
    val identifier = identifierRaw.trim()
    if (identifier.isBlank()) {
      return Result.failure(IllegalArgumentException("Enter the username provided by Admin."))
    }
    if (password.isEmpty()) {
      return Result.failure(IllegalArgumentException("Enter the password provided by Admin."))
    }

    return try {
      var resolvedUsername: String? = null
      val loginEmail = if (identifier.contains("@")) {
        identifier.lowercase()
      } else {
        val normalizedUsername = CryptoHelper.normalizeUsername(identifier)
        if (!USERNAME_REGEX.matches(normalizedUsername)) {
          return Result.failure(IllegalArgumentException("Invalid username format."))
        }
        resolvedUsername = normalizedUsername
        val path = "usernames/$normalizedUsername"
        val lookupSnap = try {
          db.collection("usernames").document(normalizedUsername).get().await()
        } catch (e: Exception) {
          handleFirestoreError(e, OperationType.GET, path)
          return Result.failure(
            IllegalStateException(e.localizedMessage ?: "Unable to verify username.")
          )
        }
        if (!lookupSnap.exists()) {
          return Result.failure(
            IllegalStateException("No account found for username \"$normalizedUsername\".")
          )
        }
        val lookup = lookupSnap.toObject(
          UsernameLookup::class.java,
          DocumentSnapshot.ServerTimestampBehavior.ESTIMATE,
        )
        val email = lookup?.email?.trim()?.lowercase()
        if (email.isNullOrBlank()) {
          return Result.failure(IllegalStateException("Account credentials could not be resolved."))
        }
        email
      }

      val result = auth.signInWithEmailAndPassword(loginEmail, password).await()
      val user = result.user
        ?: return Result.failure(IllegalStateException("Sign in failed."))
      val uid = user.uid

      val profile = try {
        db.collection("users").document(uid).get().await().toObject(
          UserProfile::class.java,
          DocumentSnapshot.ServerTimestampBehavior.ESTIMATE,
        )
      } catch (e: Exception) {
        handleFirestoreError(e, OperationType.GET, "users/$uid")
        null
      }

      val finalUsername = profile?.username?.takeIf { it.isNotBlank() }
        ?: resolvedUsername
        ?: CryptoHelper.normalizeUsername(loginEmail.substringBefore("@"))
          .replace(Regex("[^a-z0-9_.-]"), "_")
          .take(30)
          .padEnd(3, '_')

      Result.success(
        LoginSuccess(
          uid = uid,
          username = finalUsername,
          email = loginEmail,
          adminUid = profile?.adminUid?.takeIf { it.isNotBlank() },
        )
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: FirebaseAuthException) {
      Result.failure(IllegalStateException(mapFirebaseAuthError(e)))
    } catch (e: Exception) {
      Result.failure(IllegalStateException(e.localizedMessage ?: "Sign in failed."))
    }
  }

  fun signOut() {
    auth.signOut()
  }

  private fun mapFirebaseAuthError(e: FirebaseAuthException): String {
    return when (e.errorCode) {
      "ERROR_OPERATION_NOT_ALLOWED" ->
        "Email/Password authentication is not enabled in Firebase Console."
      "ERROR_INVALID_EMAIL" ->
        "Please enter a valid username or email."
      "ERROR_WRONG_PASSWORD", "ERROR_INVALID_CREDENTIAL" ->
        "Incorrect username or password."
      "ERROR_USER_NOT_FOUND" ->
        "No account found with those credentials."
      "ERROR_USER_DISABLED" ->
        "This account has been disabled by Admin."
      "ERROR_TOO_MANY_REQUESTS" ->
        "Too many failed attempts. Please try again later."
      else -> e.localizedMessage ?: "Authentication failed (${e.errorCode})."
    }
  }

  private companion object {
    val USERNAME_REGEX = Regex("^[a-z0-9_.-]{3,30}$")
  }
}
