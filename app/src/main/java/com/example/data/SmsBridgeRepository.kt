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
import javax.crypto.spec.SecretKeySpec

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
      ?: throw IllegalStateException("Please sign in first.")
  }

  suspend fun prepareSenderSession(
    uid: String,
    username: String,
    password: String,
    adminUid: String?,
  ): Result<ChannelSession> {
    val normalized = CryptoHelper.normalizeUsername(username)
    val channelId = CryptoHelper.deriveChannelId(normalized, password)
    val channelPath = "channels/$channelId"
    return try {
      val existingSnap = db.collection("channels").document(channelId).get().await()
      val salt = if (existingSnap.exists()) {
        val existingChannel = existingSnap.toObject(
          TransferChannel::class.java,
          DocumentSnapshot.ServerTimestampBehavior.ESTIMATE,
        ) ?: return Result.failure(IllegalStateException("Unable to load transfer channel."))
        if (existingChannel.ownerUid != uid) {
          return Result.failure(
            IllegalStateException("This channel is already owned by another account.")
          )
        }
        existingChannel.salt
      } else {
        CryptoHelper.generateSaltBase64()
      }

      val aesKey = CryptoHelper.deriveAesKey(password, salt)
      Result.success(
        ChannelSession(
          channelId = channelId,
          username = normalized,
          ownerUid = uid,
          adminUid = adminUid,
          salt = salt,
          aesKey = aesKey,
        )
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      handleFirestoreError(e, OperationType.GET, channelPath)
      Result.failure(e)
    }
  }

  suspend fun startSendingChannel(
    session: ChannelSession,
    localMessages: List<LocalSms>,
  ): Result<TransferChannel?> {
    val channelPath = "channels/${session.channelId}"
    return try {
      val uid = requireUserId()
      check(uid == session.ownerUid) { "Signed-in account does not match session." }

      val channelRef = db.collection("channels").document(session.channelId)
      val existingSnap = channelRef.get().await()
      val baseMembers = listOfNotNull(uid, session.adminUid?.takeIf { it.isNotBlank() }).distinct().take(10)

      val memberUids: List<String> = if (!existingSnap.exists()) {
        val createPayload = mapOf(
          "ownerUid" to uid,
          "username" to session.username,
          "salt" to session.salt,
          "memberUids" to baseMembers,
          "transferActive" to true,
          "messageCount" to 0L,
          "createdAt" to FieldValue.serverTimestamp(),
          "updatedAt" to FieldValue.serverTimestamp(),
        )
        channelRef.set(createPayload).await()
        baseMembers
      } else {
        val existingChannel = existingSnap.toObject(
          TransferChannel::class.java,
          DocumentSnapshot.ServerTimestampBehavior.ESTIMATE,
        ) ?: return Result.failure(IllegalStateException("Unable to load channel."))

        val mergedMembers = (existingChannel.memberUids + baseMembers).distinct().take(10)
        val updatePayload = mutableMapOf<String, Any>(
          "transferActive" to true,
          "updatedAt" to FieldValue.serverTimestamp(),
        )
        if (mergedMembers != existingChannel.memberUids) {
          updatePayload["memberUids"] = mergedMembers
        }
        channelRef.update(updatePayload).await()
        mergedMembers
      }

      if (localMessages.isNotEmpty()) {
        try {
          uploadMessagesInternal(session, memberUids, localMessages)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          Log.w(TAG, "Previous SMS backfill encountered an error; keeping live channel active", e)
        }
      }

      val refreshed = try {
        channelRef.get().await().toObject(
          TransferChannel::class.java,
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
      handleFirestoreError(e, OperationType.WRITE, channelPath)
      Result.failure(e)
    }
  }

  suspend fun syncMessages(
    session: ChannelSession,
    memberUids: List<String>,
    localMessages: List<LocalSms>,
  ): Result<Int> {
    if (localMessages.isEmpty()) return Result.success(0)
    return try {
      val uid = requireUserId()
      check(uid == session.ownerUid) { "Only the sender account can upload SMS." }
      val effectiveMembers = (memberUids + listOfNotNull(uid, session.adminUid)).distinct().take(10)
      val uploaded = uploadMessagesInternal(session, effectiveMembers, localMessages)
      Result.success(uploaded)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      handleFirestoreError(e, OperationType.WRITE, "channels/${session.channelId}/messages")
      Result.failure(e)
    }
  }

  suspend fun syncIncomingFromBackground(
    session: ChannelSession,
    newMessages: List<LocalSms>,
  ): Result<Int> {
    if (newMessages.isEmpty()) return Result.success(0)
    val channelPath = "channels/${session.channelId}"
    return try {
      val uid = requireUserId()
      if (uid != session.ownerUid) {
        return Result.failure(IllegalStateException("Signed-in user does not match session."))
      }
      val channelRef = db.collection("channels").document(session.channelId)
      val snap = channelRef.get().await()
      val baseMembers = listOfNotNull(uid, session.adminUid?.takeIf { it.isNotBlank() }).distinct().take(10)
      val effectiveMembers: List<String> = if (!snap.exists()) {
        channelRef.set(
          mapOf(
            "ownerUid" to uid,
            "username" to session.username,
            "salt" to session.salt,
            "memberUids" to baseMembers,
            "transferActive" to true,
            "messageCount" to 0L,
            "createdAt" to FieldValue.serverTimestamp(),
            "updatedAt" to FieldValue.serverTimestamp(),
          )
        ).await()
        baseMembers
      } else {
        val channel = snap.toObject(
          TransferChannel::class.java,
          DocumentSnapshot.ServerTimestampBehavior.ESTIMATE,
        )
        if (channel != null && !channel.transferActive) {
          return Result.success(0)
        }
        ((channel?.memberUids ?: emptyList()) + baseMembers).distinct().take(10)
      }
      val uploaded = uploadMessagesInternal(session, effectiveMembers, newMessages)
      Result.success(uploaded)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      handleFirestoreError(e, OperationType.WRITE, channelPath)
      Result.failure(e)
    }
  }

  private suspend fun uploadMessagesInternal(
    session: ChannelSession,
    memberUids: List<String>,
    localMessages: List<LocalSms>,
  ): Int {
    val channelRef = db.collection("channels").document(session.channelId)
    val messagesCol = channelRef.collection("messages")
    val existingIds = messagesCol
      .whereArrayContains("memberUids", session.ownerUid)
      .get()
      .await()
      .documents
      .map { it.id }
      .toSet()

    val newMessages = localMessages.filter { msg ->
      val docId = safeMessageDocId(msg.localId)
      docId !in existingIds
    }

    if (newMessages.isEmpty()) return 0

    for (chunk in newMessages.chunked(400)) {
      val batch = db.batch()
      for (msg in chunk) {
        val docId = safeMessageDocId(msg.localId)
        val docRef = messagesCol.document(docId)
        val encAddr = CryptoHelper.encryptText(msg.address.take(200), session.aesKey).take(500)
        val encBody = CryptoHelper.encryptText(msg.body.take(4000), session.aesKey).take(8000)
        val payload = mapOf(
          "channelId" to session.channelId,
          "ownerUid" to session.ownerUid,
          "memberUids" to memberUids,
          "encryptedAddress" to encAddr,
          "encryptedBody" to encBody,
          "direction" to msg.direction.name,
          "smsTimestampMs" to msg.timestampMs,
          "createdAt" to FieldValue.serverTimestamp(),
          "updatedAt" to FieldValue.serverTimestamp(),
        )
        batch.set(docRef, payload)
      }
      batch.commit().await()
    }

    val totalCount = (existingIds.size + newMessages.size).coerceAtMost(5000).toLong()
    channelRef.update(
      mapOf(
        "messageCount" to totalCount,
        "updatedAt" to FieldValue.serverTimestamp(),
      )
    ).await()

    return newMessages.size
  }

  suspend fun propagateMembersToMessages(
    channelId: String,
    ownerUid: String,
    memberUids: List<String>,
  ): Result<Unit> {
    val path = "channels/$channelId/messages"
    return try {
      val uid = requireUserId()
      if (uid != ownerUid) return Result.success(Unit)
      val snapshot = db.collection("channels")
        .document(channelId)
        .collection("messages")
        .whereArrayContains("memberUids", uid)
        .get()
        .await()

      val boundedMembers = memberUids.distinct().take(10)
      val toUpdate = snapshot.documents.filter { doc ->
        val current = (doc.get("memberUids") as? List<*>)?.filterIsInstance<String>() ?: emptyList()
        current != boundedMembers
      }
      for (chunk in toUpdate.chunked(400)) {
        val batch = db.batch()
        for (doc in chunk) {
          batch.update(
            doc.reference,
            mapOf(
              "memberUids" to boundedMembers,
              "updatedAt" to FieldValue.serverTimestamp(),
            ),
          )
        }
        batch.commit().await()
      }
      Result.success(Unit)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      handleFirestoreError(e, OperationType.UPDATE, path)
      Result.failure(e)
    }
  }

  suspend fun stopTransfer(channelId: String): Result<Unit> {
    val path = "channels/$channelId"
    return try {
      requireUserId()
      db.collection("channels").document(channelId).update(
        mapOf(
          "transferActive" to false,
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

  fun observeChannel(channelId: String): Flow<TransferChannel?> = flow {
    val uid = requireUserId()
    val path = "channels/$channelId"
    emitAll(
      db.collection("channels").document(channelId)
        .snapshots()
        .map { snapshot ->
          snapshot.toObject(
            TransferChannel::class.java,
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

  fun observeMessages(
    channelId: String,
    aesKey: SecretKeySpec,
  ): Flow<List<DecryptedSms>> = flow {
    val uid = requireUserId()
    val path = "channels/$channelId/messages"
    emitAll(
      db.collection("channels").document(channelId).collection("messages")
        .whereArrayContains("memberUids", uid)
        .snapshots()
        .map { querySnapshot ->
          querySnapshot
            .toObjects(
              SmsMessageRecord::class.java,
              DocumentSnapshot.ServerTimestampBehavior.ESTIMATE,
            )
            .map { record ->
              DecryptedSms(
                id = record.id,
                address = CryptoHelper.decryptText(record.encryptedAddress, aesKey),
                body = CryptoHelper.decryptText(record.encryptedBody, aesKey),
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

  private fun safeMessageDocId(rawId: String): String {
    val sanitized = rawId.replace(Regex("[^a-zA-Z0-9_\\-]"), "_")
    return ("sms_$sanitized").take(128)
  }

  private companion object {
    const val TAG = "SmsBridgeRepo"
  }
}
