package com.example.data

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp
import javax.crypto.spec.SecretKeySpec

@Keep
@IgnoreExtraProperties
data class UserProfile(
  @DocumentId val id: String = "",
  val userId: String = "",
  val username: String = "",
  val email: String = "",
  val adminUid: String? = null,
  @ServerTimestamp val createdAt: Timestamp? = null,
  @ServerTimestamp val updatedAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class UsernameLookup(
  @DocumentId val id: String = "",
  val uid: String = "",
  val username: String = "",
  val email: String = "",
  @ServerTimestamp val createdAt: Timestamp? = null,
  @ServerTimestamp val updatedAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class TransferChannel(
  @DocumentId val id: String = "",
  val ownerUid: String = "",
  val username: String = "",
  val salt: String = "",
  val memberUids: List<String> = emptyList(),
  val transferActive: Boolean = false,
  val messageCount: Long = 0L,
  @ServerTimestamp val createdAt: Timestamp? = null,
  @ServerTimestamp val updatedAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class SmsMessageRecord(
  @DocumentId val id: String = "",
  val channelId: String = "",
  val ownerUid: String = "",
  val memberUids: List<String> = emptyList(),
  val encryptedAddress: String = "",
  val encryptedBody: String = "",
  val direction: String = SmsDirection.INBOX.name,
  val smsTimestampMs: Long = 0L,
  @ServerTimestamp val createdAt: Timestamp? = null,
  @ServerTimestamp val updatedAt: Timestamp? = null,
)

enum class SmsDirection {
  INBOX,
  SENT;

  companion object {
    fun safeFrom(raw: String): SmsDirection =
      entries.firstOrNull { it.name == raw } ?: INBOX
  }
}

data class LocalSms(
  val localId: String,
  val address: String,
  val body: String,
  val direction: SmsDirection,
  val timestampMs: Long,
)

data class DecryptedSms(
  val id: String,
  val address: String,
  val body: String,
  val direction: SmsDirection,
  val timestampMs: Long,
)

data class ChannelSession(
  val channelId: String,
  val username: String,
  val ownerUid: String,
  val adminUid: String?,
  val salt: String,
  val aesKey: SecretKeySpec,
)

sealed interface UiState<out T> {
  data object Loading : UiState<Nothing>
  data class Success<T>(val data: T) : UiState<T>
  data class Error(val message: String) : UiState<Nothing>
}
