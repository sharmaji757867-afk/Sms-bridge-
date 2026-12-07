package com.example.data

import android.content.Context
import android.util.Log
import com.example.R
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await

class SmsBridgeRepository(
  private val db: FirebaseFirestore,
  private val auth: FirebaseAuth = Firebase.auth,
) {
  constructor(context: Context) : this(
    FirebaseFirestore.getInstance(
      context.applicationContext.getString(R.string.firestore_database_id)
    )
  )

  private fun requireUserId(): String {
    return auth.currentUser?.uid?.takeIf { it.isNotBlank() }
      ?: throw IllegalStateException("Authentication session is not ready yet.")
  }

  suspend fun fetchAdminUid(): Result<String?> {
    val path = "app_config/admin"
    return try {
      requireUserId()
      val snap = db.collection("app_config").document("admin").get().await()
      if (!snap.exists()) {
        return Result.success(null)
      }
      val adminUid = snap.getString("adminUid")?.trim()?.takeIf { it.isNotBlank() }
      Result.success(adminUid)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      handleFirestoreError(e, OperationType.GET, path)
      Result.failure(e)
    }
  }

  suspend fun registerOrActivateDevice(
    deviceId: String,
    adminUid: String,
    deviceName: String,
    configStore: DeviceConfigStore? = null,
  ): Result<DeviceRegistration?> {
    val safeDeviceId = safeDocId(deviceId)
    val devicePath = "devices/$safeDeviceId"
    return try {
      val uid = requireUserId()
      val safeDeviceName = deviceName.trim().ifBlank { "Android Device" }.take(120)
      val deviceRef = db.collection("devices").document(safeDeviceId)
      val existingSnap = deviceRef.get().await()

      if (!existingSnap.exists()) {
        val createPayload = mapOf(
          "deviceId" to safeDeviceId,
          "ownerUid" to uid,
          "adminUid" to adminUid,
          "deviceName" to safeDeviceName,
          "transferActive" to true,
          "smsCount" to 0L,
          "createdAt" to FieldValue.serverTimestamp(),
          "updatedAt" to FieldValue.serverTimestamp(),
        )
        deviceRef.set(createPayload).await()
      } else {
        deviceRef.update(
          mapOf(
            "adminUid" to adminUid,
            "deviceName" to safeDeviceName,
            "updatedAt" to FieldValue.serverTimestamp(),
          )
        ).await()
      }

      configStore?.markDeviceRegistered(uid, safeDeviceId)

      val refreshed = try {
        deviceRef.get().await().toObject(
          DeviceRegistration::class.java,
          DocumentSnapshot.ServerTimestampBehavior.ESTIMATE,
        )
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        null
      }
      Result.success(refreshed)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      handleFirestoreError(e, OperationType.WRITE, devicePath)
      Result.failure(e)
    }
  }

  suspend fun setTransferActive(
    deviceId: String,
    active: Boolean,
  ): Result<Unit> {
    val safeDeviceId = safeDocId(deviceId)
    val path = "devices/$safeDeviceId"
    return try {
      requireUserId()
      db.collection("devices").document(safeDeviceId).update(
        mapOf(
          "transferActive" to active,
          "updatedAt" to FieldValue.serverTimestamp(),
        )
      ).await()
      Result.success(Unit)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      handleFirestoreError(e, OperationType.UPDATE, path)
      Result.failure(e)
    }
  }

  suspend fun syncIncomingFromBackground(
    deviceId: String,
    deviceName: String,
    cachedAdminUid: String?,
    newMessages: List<LocalSms>,
    configStore: DeviceConfigStore? = null,
  ): Result<Int> {
    if (newMessages.isEmpty()) return Result.success(0)
    val safeDeviceId = safeDocId(deviceId)
    val devicePath = "devices/$safeDeviceId"
    return try {
      val uid = requireUserId()
      val safeDeviceName = deviceName.trim().ifBlank { "Android Device" }.take(120)

      val resolvedAdminUid = cachedAdminUid?.takeIf { it.isNotBlank() }
        ?: fetchAdminUid().getOrNull()?.also { discovered ->
          configStore?.saveAdminUid(discovered)
        }
        ?: return Result.success(0)

      val deviceRef = db.collection("devices").document(safeDeviceId)
      val snap = deviceRef.get().await()

      val effectiveAdminUid: String
      if (!snap.exists()) {
        if (configStore?.isTransferPaused() == true) {
          return Result.success(0)
        }
        deviceRef.set(
          mapOf(
            "deviceId" to safeDeviceId,
            "ownerUid" to uid,
            "adminUid" to resolvedAdminUid,
            "deviceName" to safeDeviceName,
            "transferActive" to true,
            "smsCount" to 0L,
            "createdAt" to FieldValue.serverTimestamp(),
            "updatedAt" to FieldValue.serverTimestamp(),
          )
        ).await()
        configStore?.markDeviceRegistered(uid, safeDeviceId)
        effectiveAdminUid = resolvedAdminUid
      } else {
        configStore?.markDeviceRegistered(uid, safeDeviceId)
        val device = snap.toObject(
          DeviceRegistration::class.java,
          DocumentSnapshot.ServerTimestampBehavior.ESTIMATE,
        )
        val active = device?.transferActive ?: false
        configStore?.setTransferPaused(!active)
        if (!active) {
          return Result.success(0)
        }
        effectiveAdminUid = device?.adminUid?.takeIf { it.isNotBlank() } ?: resolvedAdminUid
      }

      val messagesCol = deviceRef.collection("messages")
      val existingIds = messagesCol
        .whereEqualTo("ownerUid", uid)
        .get()
        .await()
        .documents
        .map { it.id }
        .toSet()

      val toUpload = newMessages.filter { msg ->
        safeMessageDocId(msg.localId) !in existingIds
      }
      if (toUpload.isEmpty()) return Result.success(0)

      for (chunk in toUpload.chunked(400)) {
        val batch = db.batch()
        for (msg in chunk) {
          val docId = safeMessageDocId(msg.localId)
          val docRef = messagesCol.document(docId)
          val safeAddress = msg.address.trim().ifBlank { "Unknown" }.take(200)
          val safeBody = msg.body.trim().ifBlank { "(empty)" }.take(4000)
          val payload = mapOf(
            "deviceId" to safeDeviceId,
            "ownerUid" to uid,
            "adminUid" to effectiveAdminUid,
            "deviceName" to safeDeviceName,
            "address" to safeAddress,
            "body" to safeBody,
            "direction" to msg.direction.name,
            "smsTimestampMs" to msg.timestampMs.coerceAtLeast(0L),
            "createdAt" to FieldValue.serverTimestamp(),
          )
          batch.set(docRef, payload)
        }
        batch.commit().await()
      }

      val totalCount = (existingIds.size + toUpload.size).coerceAtMost(5000).toLong()
      deviceRef.update(
        mapOf(
          "smsCount" to totalCount,
          "lastSmsAt" to FieldValue.serverTimestamp(),
          "updatedAt" to FieldValue.serverTimestamp(),
        )
      ).await()

      Result.success(toUpload.size)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      handleFirestoreError(e, OperationType.WRITE, devicePath)
      Result.failure(e)
    }
  }

  fun observeDevice(deviceId: String): Flow<DeviceRegistration?> = flow {
    val uid = requireUserId()
    val safeDeviceId = safeDocId(deviceId)
    val path = "devices/$safeDeviceId"
    emitAll(
      db.collection("devices").document(safeDeviceId)
        .snapshots()
        .map { snapshot ->
          snapshot.toObject(
            DeviceRegistration::class.java,
            DocumentSnapshot.ServerTimestampBehavior.ESTIMATE,
          )
        }
        .catch { error ->
          val firestoreError = generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .firstOrNull()
          if (firestoreError == null && error is CancellationException) throw error
          val exceptionToLog = firestoreError ?: (error as? Exception)
          if (exceptionToLog != null && auth.currentUser?.uid == uid) {
            handleFirestoreError(exceptionToLog, OperationType.GET, path)
          }
          throw error
        }
    )
  }

  fun observeMessages(deviceId: String): Flow<List<SyncedSms>> = flow {
    val uid = requireUserId()
    val safeDeviceId = safeDocId(deviceId)
    val path = "devices/$safeDeviceId/messages"
    emitAll(
      db.collection("devices").document(safeDeviceId).collection("messages")
        .whereEqualTo("ownerUid", uid)
        .snapshots()
        .map { querySnapshot ->
          querySnapshot
            .toObjects(
              DeviceSmsMessageRecord::class.java,
              DocumentSnapshot.ServerTimestampBehavior.ESTIMATE,
            )
            .map { record ->
              SyncedSms(
                id = record.id,
                address = record.address,
                body = record.body,
                direction = SmsDirection.safeFrom(record.direction),
                timestampMs = record.smsTimestampMs,
              )
            }
            .sortedByDescending { it.timestampMs }
        }
        .catch { error ->
          val firestoreError = generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .firstOrNull()
          if (firestoreError == null && error is CancellationException) throw error
          val exceptionToLog = firestoreError ?: (error as? Exception)
          if (exceptionToLog != null && auth.currentUser?.uid == uid) {
            handleFirestoreError(exceptionToLog, OperationType.LIST, path)
          } else {
            Log.w(TAG, "Stream closed during auth change", error)
          }
          throw error
        }
    )
  }

  fun observeAdminDevices(adminUid: String): Flow<List<DeviceRegistration>> = flow {
    val uid = requireUserId()
    if (uid != adminUid) {
      throw IllegalStateException("Admin session mismatch.")
    }
    val path = "devices"
    emitAll(
      db.collection("devices")
        .whereEqualTo("adminUid", adminUid)
        .snapshots()
        .map { querySnapshot ->
          querySnapshot
            .toObjects(
              DeviceRegistration::class.java,
              DocumentSnapshot.ServerTimestampBehavior.ESTIMATE,
            )
            .sortedByDescending {
              (it.lastSmsAt ?: it.updatedAt ?: it.createdAt)?.toDate()?.time ?: 0L
            }
        }
        .catch { error ->
          val firestoreError = generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .firstOrNull()
          if (firestoreError == null && error is CancellationException) throw error
          val exceptionToLog = firestoreError ?: (error as? Exception)
          if (exceptionToLog != null && auth.currentUser?.uid == uid) {
            handleFirestoreError(exceptionToLog, OperationType.LIST, path)
          }
          throw error
        }
    )
  }

  fun observeDeviceMessagesAsAdmin(
    deviceId: String,
    adminUid: String,
  ): Flow<List<SyncedSms>> = flow {
    val uid = requireUserId()
    if (uid != adminUid) {
      throw IllegalStateException("Admin session mismatch.")
    }
    val safeDeviceId = safeDocId(deviceId)
    val path = "devices/$safeDeviceId/messages"
    emitAll(
      db.collection("devices").document(safeDeviceId).collection("messages")
        .whereEqualTo("adminUid", adminUid)
        .snapshots()
        .map { querySnapshot ->
          querySnapshot
            .toObjects(
              DeviceSmsMessageRecord::class.java,
              DocumentSnapshot.ServerTimestampBehavior.ESTIMATE,
            )
            .map { record ->
              SyncedSms(
                id = record.id,
                address = record.address,
                body = record.body,
                direction = SmsDirection.safeFrom(record.direction),
                timestampMs = record.smsTimestampMs,
              )
            }
            .sortedByDescending { it.timestampMs }
        }
        .catch { error ->
          val firestoreError = generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .firstOrNull()
          if (firestoreError == null && error is CancellationException) throw error
          val exceptionToLog = firestoreError ?: (error as? Exception)
          if (exceptionToLog != null && auth.currentUser?.uid == uid) {
            handleFirestoreError(exceptionToLog, OperationType.LIST, path)
          } else {
            Log.w(TAG, "Admin messages stream closed during auth change", error)
          }
          throw error
        }
    )
  }

  private fun safeDocId(rawId: String): String {
    return rawId.replace(Regex("[^a-zA-Z0-9_\\-]"), "_").take(128)
  }

  private fun safeMessageDocId(rawId: String): String {
    val sanitized = rawId.replace(Regex("[^a-zA-Z0-9_\\-]"), "_")
    return ("sms_$sanitized").take(128)
  }

  private companion object {
    const val TAG = "SmsBridgeRepo"
  }
}
