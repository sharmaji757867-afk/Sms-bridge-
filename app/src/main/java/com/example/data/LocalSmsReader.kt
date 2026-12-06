package com.example.data

import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.util.Log

class LocalSmsReader(private val context: Context) {

  fun readRecentSms(limit: Int = 500): List<LocalSms> {
    val result = mutableListOf<LocalSms>()
    val projection = arrayOf(
      Telephony.Sms._ID,
      Telephony.Sms.ADDRESS,
      Telephony.Sms.BODY,
      Telephony.Sms.DATE,
      Telephony.Sms.TYPE,
    )
    try {
      context.contentResolver.query(
        Telephony.Sms.CONTENT_URI,
        projection,
        null,
        null,
        "${Telephony.Sms.DATE} DESC",
      )?.use { cursor ->
        val idIdx = cursor.getColumnIndex(Telephony.Sms._ID)
        val addrIdx = cursor.getColumnIndex(Telephony.Sms.ADDRESS)
        val bodyIdx = cursor.getColumnIndex(Telephony.Sms.BODY)
        val dateIdx = cursor.getColumnIndex(Telephony.Sms.DATE)
        val typeIdx = cursor.getColumnIndex(Telephony.Sms.TYPE)

        while (cursor.moveToNext() && result.size < limit) {
          val id = if (idIdx >= 0) cursor.getLong(idIdx).toString() else continue
          val address = if (addrIdx >= 0) cursor.getString(addrIdx)?.takeIf { it.isNotBlank() } ?: "Unknown" else "Unknown"
          val body = if (bodyIdx >= 0) cursor.getString(bodyIdx) ?: "" else ""
          if (body.isBlank()) continue
          val date = if (dateIdx >= 0) cursor.getLong(dateIdx).coerceAtLeast(0L) else System.currentTimeMillis()
          val type = if (typeIdx >= 0) cursor.getInt(typeIdx) else Telephony.Sms.MESSAGE_TYPE_INBOX
          val direction =
            if (type == Telephony.Sms.MESSAGE_TYPE_SENT) SmsDirection.SENT else SmsDirection.INBOX
          result.add(
            LocalSms(
              localId = id,
              address = address.take(200),
              body = body.take(4000),
              direction = direction,
              timestampMs = date,
            )
          )
        }
      }
    } catch (e: SecurityException) {
      Log.w(TAG, "READ_SMS permission missing", e)
    } catch (e: Exception) {
      Log.e(TAG, "Failed reading SMS content provider", e)
    }
    return result
  }

  fun parseIncomingSms(intent: Intent): List<LocalSms> {
    val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return emptyList()
    if (messages.isEmpty()) return emptyList()
    val grouped = linkedMapOf<String, Pair<Long, StringBuilder>>()
    for (msg in messages) {
      val addr = msg.displayOriginatingAddress?.takeIf { it.isNotBlank() } ?: "Unknown"
      val ts = msg.timestampMillis.coerceAtLeast(0L)
      val bodyPart = msg.displayMessageBody ?: ""
      val entry = grouped.getOrPut(addr) { ts to StringBuilder() }
      entry.second.append(bodyPart)
    }
    return grouped.entries.mapNotNull { (addr, pair) ->
      val fullBody = pair.second.toString()
      if (fullBody.isBlank()) return@mapNotNull null
      val ts = pair.first
      LocalSms(
        localId = "live_${ts}_${addr.hashCode().toUInt()}",
        address = addr.take(200),
        body = fullBody.take(4000),
        direction = SmsDirection.INBOX,
        timestampMs = ts,
      )
    }
  }

  private companion object {
    const val TAG = "LocalSmsReader"
  }
}
