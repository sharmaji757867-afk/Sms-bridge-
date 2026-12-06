package com.example

import com.example.data.SmsDirection
import org.junit.Assert.assertEquals
import org.junit.Test

class ExampleUnitTest {
  @Test
  fun smsDirection_safeFromFallsBackToInbox() {
    assertEquals(SmsDirection.INBOX, SmsDirection.safeFrom("INBOX"))
    assertEquals(SmsDirection.SENT, SmsDirection.safeFrom("SENT"))
    assertEquals(SmsDirection.INBOX, SmsDirection.safeFrom("UNKNOWN"))
  }
}
