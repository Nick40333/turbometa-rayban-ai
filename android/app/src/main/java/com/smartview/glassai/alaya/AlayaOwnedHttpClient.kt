package com.smartview.glassai.alaya

import okhttp3.OkHttpClient

/** Owns the short-lived pairing client used by the connection ViewModel. */
internal class AlayaOwnedHttpClient(
    val client: OkHttpClient = OkHttpClient(),
) {
    fun clear() {
        client.dispatcher.cancelAll()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }
}
