package com.smartview.glassai.viewmodels

import android.app.Activity
import org.junit.Assert.assertEquals
import org.junit.Test

class WearablesViewModelRegistrationTest {

    @Test
    fun `registration entry points require a foreground Activity`() {
        val activityParameter = arrayOf(Activity::class.java)

        assertEquals(
            Void.TYPE,
            WearablesViewModel::class.java
                .getDeclaredMethod("startDeviceSearch", *activityParameter)
                .returnType
        )
        assertEquals(
            Void.TYPE,
            WearablesViewModel::class.java
                .getDeclaredMethod("startRegistration", *activityParameter)
                .returnType
        )
        assertEquals(
            Void.TYPE,
            WearablesViewModel::class.java
                .getDeclaredMethod("startUnregistration", *activityParameter)
                .returnType
        )
        assertEquals(
            Void.TYPE,
            WearablesViewModel::class.java
                .getDeclaredMethod("disconnect", *activityParameter)
                .returnType
        )
    }
}
