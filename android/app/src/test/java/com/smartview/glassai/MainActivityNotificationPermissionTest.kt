package com.smartview.glassai

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MainActivityNotificationPermissionTest {

    @Test
    fun `api 33 requests optional notification permission when not granted`() {
        assertTrue(shouldRequestPostNotificationsPermission(apiLevel = 33, isGranted = false))
    }

    @Test
    fun `notification permission is not requested before api 33 or when already granted`() {
        assertFalse(shouldRequestPostNotificationsPermission(apiLevel = 32, isGranted = false))
        assertFalse(shouldRequestPostNotificationsPermission(apiLevel = 35, isGranted = true))
    }
}
