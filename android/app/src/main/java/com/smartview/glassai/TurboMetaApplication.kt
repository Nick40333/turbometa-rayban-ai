package com.smartview.glassai

import android.app.Application
import com.smartview.glassai.services.wakeword.migrateLegacyWakeWordPreferences
import com.smartview.glassai.services.wakeword.reconcileWakeWordStatusForProcessStart

class TurboMetaApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        instance = this
        migrateLegacyWakeWordPreferences(this)
        reconcileWakeWordStatusForProcessStart(this)
    }

    companion object {
        lateinit var instance: TurboMetaApplication
            private set
    }
}
