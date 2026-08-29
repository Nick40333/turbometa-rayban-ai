package com.smartview.glassai.alaya

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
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
class GatewayProtocolError(message: String) : Exception(message)
class InvalidAlayaToken : Exception("Alaya device token was rejected")

class AlayaGatewayClient(
    private val httpClient: OkHttpClient,
    private val gson: Gson = Gson(),
) {
    private val ids = AtomicLong(0)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JsonElement>>()
    private val _state = MutableStateFlow(AlayaConnectionState.DISCONNECTED)
    private val _chatEvents = MutableSharedFlow<AlayaChatEvent>(extraBufferCapacity = 64)

    val state: StateFlow<AlayaConnectionState> = _state.asStateFlow()

    @Volatile private var socket: WebSocket? = null
    @Volatile private var connectRequestId: Long? = null
    @Volatile private var connectDeferred: CompletableDeferred<GatewayHello>? = null
    @Volatile private var credentials: AlayaCredentials? = null
    @Volatile private var localDeviceId: String? = null
    @Volatile private var explicitlyClosing = false

    suspend fun connect(credentials: AlayaCredentials, localDeviceId: String): GatewayHello {
        close()
        explicitlyClosing = false
        this.credentials = credentials
        this.localDeviceId = localDeviceId
        val completion = CompletableDeferred<GatewayHello>()
        connectDeferred = completion
        _state.value = AlayaConnectionState.CONNECTING

        val socketUrl = credentials.gatewayHttpBase.newBuilder()
            .encodedPath("/remote/ws/v3")
            .query(null)
            .addQueryParameter("device_token", credentials.deviceToken)
            .build()
        socket = httpClient.newWebSocket(Request.Builder().url(socketUrl).build(), listener)
        return try {
            withTimeout(CONNECT_TIMEOUT_MILLIS) { completion.await() }
        } catch (error: Exception) {
            _state.value = AlayaConnectionState.FAILED
            socket?.cancel()
            socket = null
            throw error
        }
    }

    suspend fun reconnect(): GatewayHello {
        val savedCredentials = credentials ?: throw GatewayDisconnected()
        val savedDeviceId = localDeviceId ?: throw GatewayDisconnected()
        return connect(savedCredentials, savedDeviceId)
    }

    suspend fun request(method: String, params: Any, timeoutMs: Long): JsonElement {
        check(_state.value == AlayaConnectionState.READY) { "Alaya Gateway is not ready" }
        val id = ids.incrementAndGet()
        val completion = CompletableDeferred<JsonElement>()
        pending[id] = completion
        val sent = socket?.send(gson.toJson(GatewayRequestFrame(id = id, method = method, params = params))) == true
        if (!sent) {
            pending.remove(id)
            throw GatewayDisconnected()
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
        explicitlyClosing = true
        socket?.close(1000, "client closing")
        socket = null
        connectDeferred?.cancel()
        connectDeferred = null
        rejectPending(GatewayDisconnected())
        _state.value = AlayaConnectionState.DISCONNECTED
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            // READY is intentionally not set until challenge authentication and hello-ok complete.
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val frame = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return
            when (frame.string("type")) {
                "event" -> handleEvent(webSocket, frame)
                "res" -> handleResponse(frame)
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (!explicitlyClosing) failConnection(GatewayDisconnected())
        }

        override fun onFailure(webSocket: WebSocket, error: Throwable, response: Response?) {
            val failure = if (response?.code == 401 || response?.code == 403) InvalidAlayaToken() else GatewayDisconnected()
            failConnection(failure)
        }
    }

    private fun handleEvent(webSocket: WebSocket, frame: JsonObject) {
        if (frame.string("event") == "connect.challenge") {
            val auth = credentials ?: return
            val deviceId = localDeviceId ?: return
            _state.value = AlayaConnectionState.AUTHENTICATING
            val id = ids.incrementAndGet()
            connectRequestId = id
            val params = mapOf(
                "auth" to mapOf("token" to auth.deviceToken),
                "protocolMin" to 3,
                "protocolMax" to 3,
                "role" to "operator",
                "localDeviceId" to deviceId,
                "clientName" to "TurboMeta Android",
            )
            if (!webSocket.send(gson.toJson(GatewayRequestFrame(id = id, method = "connect", params = params)))) {
                failConnection(GatewayDisconnected())
            }
            return
        }
        if (frame.string("event") != "chat") return
        val payload = frame.getAsJsonObject("payload") ?: return
        val conversationId = payload.string("conversationId")
        when (payload.string("type")) {
            "text_delta" -> _chatEvents.tryEmit(AlayaChatEvent.TextDelta(conversationId, payload.string("text").orEmpty()))
            "done" -> _chatEvents.tryEmit(AlayaChatEvent.Done(conversationId))
            "error" -> _chatEvents.tryEmit(AlayaChatEvent.Error(conversationId, payload.string("message").orEmpty()))
        }
    }

    private fun handleResponse(frame: JsonObject) {
        val id = frame.get("id")?.takeIf { it.isJsonPrimitive }?.asLong ?: return
        val ok = frame.get("ok")?.asBoolean ?: (frame.get("error") == null)
        if (id == connectRequestId) {
            if (!ok) {
                failConnection(GatewayProtocolError("Alaya connect request was rejected"))
                return
            }
            val payload = frame.getAsJsonObject("payload") ?: frame.getAsJsonObject("result")
            val hello = payload?.toHello() ?: run {
                failConnection(GatewayProtocolError("Malformed hello-ok response"))
                return
            }
            REQUIRED_METHODS.firstOrNull { it !in hello.methods }?.let { missing ->
                failConnection(MissingCapability(missing))
                return
            }
            _state.value = AlayaConnectionState.READY
            connectDeferred?.complete(hello)
            connectDeferred = null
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

    private fun failConnection(error: Exception) {
        _state.value = AlayaConnectionState.FAILED
        connectDeferred?.completeExceptionally(error)
        connectDeferred = null
        rejectPending(error)
        socket = null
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
}
