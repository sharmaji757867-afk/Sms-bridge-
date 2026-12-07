package com.example.data

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

@Keep
@IgnoreExtraProperties
data class DeviceRegistration(
  @DocumentId val id: String = "",
  val deviceId: String = "",
  val ownerUid: String = "",
  val adminUid: String = "",
  val deviceName: String = "",
  val transferActive: Boolean = false,
  val smsCount: Long = 0L,
  @ServerTimestamp val lastSmsAt: Timestamp? = null,
  @ServerTimestamp val createdAt: Timestamp? = null,
  @ServerTimestamp val updatedAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class DeviceSmsMessageRecord(
  @DocumentId val id: String = "",
  val deviceId: String = "",
  val ownerUid: String = "",
  val adminUid: String = "",
  val deviceName: String = "",
  val address: String = "",
  val body: String = "",
  val direction: String = SmsDirection.INBOX.name,
  val smsTimestampMs: Long = 0L,
  @ServerTimestamp val createdAt: Timestamp? = null,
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

data class SyncedSms(
  val id: String,
  val address: String,
  val body: String,
  val direction: SmsDirection,
  val timestampMs: Long,
)

data class DeviceCredentials(
  val deviceId: String,
  val email: String,
  val password: String,
  val accountCreated: Boolean,
)

data class DeviceSession(
  val uid: String,
  val deviceId: String,
  val deviceName: String,
)

data class AdminSession(
  val uid: String,
  val username: String,
  val email: String,
  val isPrimaryAdmin: Boolean = true,
  val activeAdminUidInConfig: String? = null,
)

enum class AppScreenMode {
  DEVICE_SENDER,
  ADMIN_LOGIN,
  ADMIN_DASHBOARD,
}

sealed interface AdminConfigStatus {
  data object Checking : AdminConfigStatus
  data object MissingAdmin : AdminConfigStatus
  data class Ready(val adminUid: String) : AdminConfigStatus
}

sealed interface UiState<out T> {
  data object Loading : UiState<Nothing>
  data class Success<T>(val data: T) : UiState<T>
  data class Error(val message: String) : UiState<Nothing>
}
