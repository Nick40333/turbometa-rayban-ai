package com.smartview.glassai.alaya

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

enum class AlayaConnectionState { DISCONNECTED, CONNECTING, AUTHENTICATING, READY, FAILED }

data class GatewayHello(
    val protocolVersion: Int,
    val serverVersion: String,
    val methods: Set<String>,
    val events: Set<String>,
)

sealed interface AlayaChatEvent {
    val conversationId: String?

    data class TextDelta(override val conversationId: String?, val text: String) : AlayaChatEvent
    data class Done(override val conversationId: String?) : AlayaChatEvent
    data class Error(override val conversationId: String?, val message: String) : AlayaChatEvent
}

class MissingCapability(val capability: String) : Exception("Alaya Gateway is missing capability: $capability")
class GatewayRequestTimeout(val method: String) : Exception("Alaya Gateway request timed out: $method")
class GatewayDisconnected : Exception("Alaya Gateway disconnected")
class GatewayClosed : Exception("Alaya Gateway was explicitly closed")
class GatewayProtocolError(message: String) : Exception(message)
class InvalidAlayaToken : Exception("Alaya device token was rejected")

class AlayaGatewayClient(
    private val httpClient: OkHttpClient,
    private val gson: Gson = Gson(),
) {
    private val ids = AtomicLong(0)
    private val generations = AtomicLong(0)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JsonElement>>()
    private val _state = MutableStateFlow(AlayaConnectionState.DISCONNECTED)
    private val _chatEvents = MutableSharedFlow<AlayaChatEvent>()
    private val connectionMutex = Mutex()
    private val connectionStateLock = Any()
    private val eventScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val state: StateFlow<AlayaConnectionState> = _state.asStateFlow()

    @Volatile private var socket: WebSocket? = null
    @Volatile private var activeGeneration: Long = 0
    @Volatile private var connectAttempt: ConnectAttempt? = null
    @Volatile private var credentials: AlayaCredentials? = null
    @Volatile private var localDeviceId: String? = null
    @Volatile private var eventInbox: Channel<QueuedChatEvent>? = null
    @Volatile private var eventPump: Job? = null
    @Volatile internal var beforeFailureStateCommit: (() -> Unit)? = null

    suspend fun connect(credentials: AlayaCredentials, localDeviceId: String): GatewayHello =
        connectionMutex.withLock { connectLocked(credentials, localDeviceId) }

    suspend fun reconnect(): GatewayHello = connectionMutex.withLock {
        val (savedCredentials, savedDeviceId) = synchronized(connectionStateLock) {
            (credentials ?: throw GatewayClosed()) to (localDeviceId ?: throw GatewayClosed())
        }
        connectLocked(savedCredentials, savedDeviceId)
    }

    private suspend fun connectLocked(
        credentials: AlayaCredentials,
        localDeviceId: String,
    ): GatewayHello {
        retireCurrentConnection(GatewayDisconnected())
        restartEventPump()
        val completion = CompletableDeferred<GatewayHello>()
        val generation = generations.incrementAndGet()
        synchronized(connectionStateLock) {
            this.credentials = credentials
            this.localDeviceId = localDeviceId
            activeGeneration = generation
            connectAttempt = ConnectAttempt(generation, completion)
            socket = null
            _state.value = AlayaConnectionState.CONNECTING
        }

        val socketUrl = credentials.gatewayHttpBase.newBuilder()
            .encodedPath("/remote/ws/v3")
            .query(null)
            .addQueryParameter("device_token", credentials.deviceToken)
            .build()
        val newSocket = httpClient.newWebSocket(
            Request.Builder().url(socketUrl).build(),
            connectionListener(generation),
        )
        val published = synchronized(connectionStateLock) {
            if (activeGeneration == generation && _state.value != AlayaConnectionState.FAILED) {
                socket = newSocket
                true
            } else {
                false
            }
        }
        if (!published) newSocket.cancel()
        return try {
            withTimeout(CONNECT_TIMEOUT_MILLIS) { completion.await() }
        } catch (error: Exception) {
            val failedSocket = synchronized(connectionStateLock) {
                if (activeGeneration == generation) {
                    _state.value = AlayaConnectionState.FAILED
                    val currentSocket = socket
                    socket = null
                    connectAttempt = null
                    currentSocket
                } else {
                    null
                }
            }
            failedSocket?.cancel()
            throw error
        }
    }

    suspend fun request(method: String, params: Any, timeoutMs: Long): JsonElement {
        val id = ids.incrementAndGet()
        val completion = CompletableDeferred<JsonElement>()
        val requestSocket = synchronized(connectionStateLock) {
            check(_state.value == AlayaConnectionState.READY) { "Alaya Gateway is not ready" }
            pending[id] = completion
            socket
        }
        val sent = requestSocket?.send(
            gson.toJson(GatewayRequestFrame(id = id, method = method, params = params)),
        ) == true
        if (!sent) {
            pending.remove(id)
            val explicitlyClosed = synchronized(connectionStateLock) {
                _state.value == AlayaConnectionState.DISCONNECTED && credentials == null
            }
            throw if (explicitlyClosed) GatewayClosed() else GatewayDisconnected()
        }
        return try {
            withTimeout(timeoutMs) { completion.await() }
        } catch (error: kotlinx.coroutines.TimeoutCancellationException) {
            pending.remove(id)
            throw GatewayRequestTimeout(method)
        }
    }

    fun chatEvents(conversationId: String?): Flow<AlayaChatEvent> = _chatEvents.asSharedFlow().filter {
        conversationId == null || it.conversationId == conversationId
    }

    suspend fun close() {
        connectionMutex.withLock {
            synchronized(connectionStateLock) {
                credentials = null
                localDeviceId = null
            }
            retireCurrentConnection(GatewayClosed())
            stopEventPump()
            synchronized(connectionStateLock) {
                _state.value = AlayaConnectionState.DISCONNECTED
            }
        }
    }

    private fun connectionListener(generation: Long) = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            // READY is intentionally not set until challenge authentication and hello-ok complete.
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (!isCurrent(generation, webSocket)) return
            val frame = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return
            when (frame.string("type")) {
                "event" -> handleEvent(generation, webSocket, frame)
                "res" -> handleResponse(generation, webSocket, frame)
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            failConnection(generation, webSocket, GatewayDisconnected())
        }

        override fun onFailure(webSocket: WebSocket, error: Throwable, response: Response?) {
            val failure = if (response?.code == 401 || response?.code == 403) InvalidAlayaToken() else GatewayDisconnected()
            failConnection(generation, webSocket, failure)
        }
    }

    private fun handleEvent(generation: Long, webSocket: WebSocket, frame: JsonObject) {
        if (frame.string("event") == "connect.challenge") {
            val id = ids.incrementAndGet()
            val authAndDevice = synchronized(connectionStateLock) {
                if (!isCurrentLocked(generation, webSocket)) return
                val auth = credentials ?: return
                val deviceId = localDeviceId ?: return
                val attempt = connectAttempt?.takeIf { it.generation == generation } ?: return
                _state.value = AlayaConnectionState.AUTHENTICATING
                attempt.requestId = id
                auth to deviceId
            }
            val (auth, deviceId) = authAndDevice
            val params = mapOf(
                "auth" to mapOf("token" to auth.deviceToken),
                "protocolMin" to 3,
                "protocolMax" to 3,
                "role" to "operator",
                "localDeviceId" to deviceId,
                "clientName" to "TurboMeta Android",
            )
            if (!webSocket.send(gson.toJson(GatewayRequestFrame(id = id, method = "connect", params = params)))) {
                failConnection(generation, webSocket, GatewayDisconnected())
            }
            return
        }
        if (frame.string("event") != "chat") return
        val payload = frame.getAsJsonObject("payload") ?: return
        val conversationId = payload.string("conversationId")
        val event = when (payload.string("type")) {
            "text_delta" -> AlayaChatEvent.TextDelta(conversationId, payload.string("text").orEmpty())
            "done" -> AlayaChatEvent.Done(conversationId)
            "error" -> AlayaChatEvent.Error(conversationId, payload.string("message").orEmpty())
            else -> return
        }
        val queued = eventInbox?.trySend(QueuedChatEvent(generation, event))?.isSuccess == true
        if (!queued) failConnection(generation, webSocket, GatewayDisconnected())
    }

    private fun handleResponse(generation: Long, webSocket: WebSocket, frame: JsonObject) {
        if (!isCurrent(generation, webSocket)) return
        val id = frame.get("id")?.takeIf { it.isJsonPrimitive }?.asLong ?: return
        val ok = frame.get("ok")?.asBoolean ?: (frame.get("error") == null)
        val isConnectResponse = synchronized(connectionStateLock) {
            connectAttempt?.takeIf { it.generation == generation }?.requestId == id
        }
        if (isConnectResponse) {
            if (!ok) {
                failConnection(generation, webSocket, GatewayProtocolError("Alaya connect request was rejected"))
                return
            }
            val payload = frame.getAsJsonObject("payload") ?: frame.getAsJsonObject("result")
            val hello = payload?.toHello() ?: run {
                failConnection(generation, webSocket, GatewayProtocolError("Malformed hello-ok response"))
                return
            }
            REQUIRED_METHODS.firstOrNull { it !in hello.methods }?.let { missing ->
                failConnection(generation, webSocket, MissingCapability(missing))
                return
            }
            synchronized(connectionStateLock) {
                if (!isCurrentLocked(generation, webSocket)) return
                val attempt = connectAttempt?.takeIf {
                    it.generation == generation && it.requestId == id
                } ?: return
                _state.value = AlayaConnectionState.READY
                connectAttempt = null
                attempt.completion.complete(hello)
            }
            return
        }

        val completion = pending.remove(id) ?: return
        if (!ok) {
            completion.completeExceptionally(GatewayProtocolError("Alaya request failed"))
        } else {
            completion.complete(frame.get("payload") ?: frame.get("result") ?: JsonObject())
        }
    }

    private fun JsonObject.toHello(): GatewayHello? {
        if (string("status") != "hello-ok") return null
        val protocolVersion = get("protocolVersion")?.asInt ?: return null
        return GatewayHello(
            protocolVersion = protocolVersion,
            serverVersion = string("serverVersion").orEmpty(),
            methods = getAsJsonArray("methods")?.map { it.asString }?.toSet().orEmpty(),
            events = getAsJsonArray("events")?.map { it.asString }?.toSet().orEmpty(),
        )
    }

    private fun JsonObject.string(name: String): String? = get(name)?.takeUnless { it.isJsonNull }?.asString

    private fun failConnection(generation: Long, webSocket: WebSocket, error: Exception) {
        synchronized(connectionStateLock) {
            if (!isCurrentLocked(generation, webSocket)) return
            beforeFailureStateCommit?.invoke()
            _state.value = AlayaConnectionState.FAILED
            connectAttempt?.takeIf { it.generation == generation }?.completion?.completeExceptionally(error)
            connectAttempt = null
            rejectPending(error)
            socket = null
        }
    }

    private fun isCurrent(generation: Long, webSocket: WebSocket): Boolean =
        synchronized(connectionStateLock) { isCurrentLocked(generation, webSocket) }

    private fun isCurrentLocked(generation: Long, webSocket: WebSocket): Boolean =
        activeGeneration == generation && (
            socket === webSocket ||
                (socket == null && connectAttempt?.generation == generation)
            )

    private fun retireCurrentConnection(error: Exception) {
        val previousSocket = synchronized(connectionStateLock) {
            activeGeneration = generations.incrementAndGet()
            val currentSocket = socket
            socket = null
            connectAttempt?.completion?.completeExceptionally(error)
            connectAttempt = null
            rejectPending(error)
            currentSocket
        }
        previousSocket?.close(1000, "connection replaced")
    }

    private suspend fun restartEventPump() {
        stopEventPump()
        val inbox = Channel<QueuedChatEvent>(Channel.UNLIMITED)
        eventInbox = inbox
        eventPump = eventScope.launch {
            for (queued in inbox) {
                if (queued.generation == activeGeneration) _chatEvents.emit(queued.event)
            }
        }
    }

    private suspend fun stopEventPump() {
        eventInbox?.close()
        eventInbox = null
        eventPump?.cancelAndJoin()
        eventPump = null
    }

    private fun rejectPending(error: Exception) {
        pending.entries.toList().forEach { (id, completion) ->
            if (pending.remove(id, completion)) completion.completeExceptionally(error)
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MILLIS = 10_000L
        val REQUIRED_METHODS = setOf("glasses.vision", "chat.send")
    }

    private class ConnectAttempt(
        val generation: Long,
        val completion: CompletableDeferred<GatewayHello>,
    ) {
        @Volatile var requestId: Long? = null
    }

    private data class QueuedChatEvent(
        val generation: Long,
        val event: AlayaChatEvent,
    )
}
