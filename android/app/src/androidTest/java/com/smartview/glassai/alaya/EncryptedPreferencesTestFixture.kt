package com.smartview.glassai.alaya

import android.content.Context

object EncryptedPreferencesTestFixture {
    fun clear(context: Context, preferenceName: String) {
        require(preferenceName.startsWith("alaya_credentials_test"))
        context.deleteSharedPreferences(preferenceName)
    }
}
