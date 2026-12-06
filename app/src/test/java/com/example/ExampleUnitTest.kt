package com.example

import com.example.data.CryptoHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ExampleUnitTest {
  @Test
  fun channelId_isDeterministicAndCaseInsensitiveForUsername() {
    val idA = CryptoHelper.deriveChannelId("MyPhone1", "pass1234")
    val idB = CryptoHelper.deriveChannelId(" myphone1 ", "pass1234")
    val idC = CryptoHelper.deriveChannelId("myphone1", "different")

    assertEquals(64, idA.length)
    assertEquals(idA, idB)
    assertNotEquals(idA, idC)
  }

  @Test
  fun validateCredentials_checksBounds() {
    assertNull(CryptoHelper.validateCredentials("alice_01", "secret"))
    assertNotEquals(null, CryptoHelper.validateCredentials("ab", "secret"))
    assertNotEquals(null, CryptoHelper.validateCredentials("alice_01", "123"))
  }
}
