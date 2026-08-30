package com.smartview.glassai.services

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Idempotent owner for every network resource created by one QuickVisionService instance. */
internal class QuickVisionAlayaResources(
    private val closeGateway: suspend () -> Unit,
    private val evictConnections: () -> Unit,
    private val shutdownDispatcher: () -> Unit,
) {
    private val closeMutex = Mutex()
    private var closed = false

    suspend fun close() = closeMutex.withLock {
        if (closed) return@withLock
        runCatching { closeGateway() }
        runCatching { evictConnections() }
        runCatching { shutdownDispatcher() }
        closed = true
    }
}
