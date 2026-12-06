package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.DeviceConfigStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

  @Test
  fun `read string from context`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val appName = context.getString(R.string.app_name)
    assertEquals("SMS Bridge", appName)
  }

  @Test
  fun `device config store generates stable per-install credentials`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val store = DeviceConfigStore(context)
    val first = store.getOrCreateCredentials()
    val second = store.getOrCreateCredentials()

    assertEquals(first.deviceId, second.deviceId)
    assertEquals(first.email, second.email)
    assertEquals(first.password, second.password)
    assertTrue(first.deviceId.matches(Regex("^[a-zA-Z0-9]+$")))
    assertTrue(first.email.startsWith("dev_"))
    assertTrue(first.email.endsWith("@smsbridge.app"))
    assertEquals(24, first.password.length)
  }
}
