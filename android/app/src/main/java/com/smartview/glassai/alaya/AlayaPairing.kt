package com.smartview.glassai.alaya

import com.smartview.glassai.BuildConfig
import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.google.gson.annotations.SerializedName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import java.io.IOException
import kotlin.coroutines.resume

data class PairingTarget(val gatewayHttpBase: HttpUrl, val code: String)

data class AlayaCredentials(
    val deviceToken: String,
    val instanceId: String,
    val deviceName: String,
    val createdAt: Long,
    val gatewayHttpBase: HttpUrl,
)

enum class PairingFailure { EXPIRED, REJECTED, NETWORK, MALFORMED_RESPONSE, SERVER }

class PairingException(val reason: PairingFailure) : Exception("Alaya pairing failed: $reason")

enum class PairingInputFailure { MALFORMED, TRANSPORT_POLICY }

class PairingInputException(val reason: PairingInputFailure) :
    IllegalArgumentException("Alaya pairing input rejected: $reason")

enum class AlayaTransportPolicy(internal val allowPrivateCleartext: Boolean) {
    RELEASE_SECURE(allowPrivateCleartext = false),
    LOCAL_DEBUG(allowPrivateCleartext = true),
}

object AlayaPairingParser {
    fun parse(
        raw: String,
        transportPolicy: AlayaTransportPolicy = AlayaTransportPolicy.RELEASE_SECURE,
    ): PairingTarget {
        val url = raw.trim().toHttpUrlOrNull()
            ?: throw PairingInputException(PairingInputFailure.MALFORMED)
        if (!(
            url.scheme == "https" ||
                (
                    transportPolicy.allowPrivateCleartext &&
                    url.scheme == "http" &&
                    isPrivateCleartextHost(url.host)
                )
        )) {
            throw PairingInputException(PairingInputFailure.TRANSPORT_POLICY)
        }
        val code = url.queryParameter("code")?.trim().orEmpty()
        if (code.isEmpty()) throw PairingInputException(PairingInputFailure.MALFORMED)
        val base = url.newBuilder().encodedPath("/").query(null).fragment(null).build()
        return PairingTarget(base, code)
    }

    private fun isPrivateCleartextHost(host: String): Boolean {
        if (host.equals("localhost", ignoreCase = true)) return true
        val labels = host.split('.')
        if (labels.size != 4 || labels.any { label -> label.isEmpty() || label.any { it !in '0'..'9' } }) {
            return false
        }
        val octets = labels.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        return octets[0] == 10 ||
            octets[0] == 127 ||
            (octets[0] == 172 && octets[1] in 16..31) ||
            (octets[0] == 192 && octets[1] == 168)
    }
}

class AlayaPairingClient(
    private val httpClient: OkHttpClient,
    private val gson: Gson = Gson(),
) {
    suspend fun bind(target: PairingTarget, deviceName: String): Result<AlayaCredentials> {
        val endpoint = target.gatewayHttpBase.newBuilder().addPathSegments("pair/bind").build()
        val body = gson.toJson(BindRequest(target.code, deviceName))
            .toRequestBody(JSON_MEDIA_TYPE)
        val request = Request.Builder().url(endpoint).post(body).build()
        return suspendCancellableCoroutine { continuation ->
            val call = httpClient.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, error: IOException) {
                    if (continuation.isActive) {
                        continuation.resume(Result.failure(PairingException(PairingFailure.NETWORK)))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        Result.success(response.use { parseCredentials(it, target) })
                    } catch (error: Exception) {
                        Result.failure(error)
                    }
                    if (continuation.isActive) continuation.resume(result)
                }
            })
        }
    }

    private fun parseCredentials(response: Response, target: PairingTarget): AlayaCredentials {
        if (!response.isSuccessful) throw PairingException(response.toPairingFailure())
        val payload = response.body?.string().orEmpty()
        val parsed = try {
            gson.fromJson(payload, BindResponse::class.java)
        } catch (_: JsonParseException) {
            null
        }
        if (parsed == null || parsed.deviceToken.isNullOrBlank() || parsed.instanceId.isNullOrBlank() ||
            parsed.deviceName.isNullOrBlank() || parsed.createdAt == null
        ) {
            throw PairingException(PairingFailure.MALFORMED_RESPONSE)
        }
        return AlayaCredentials(
            deviceToken = parsed.deviceToken,
            instanceId = parsed.instanceId,
            deviceName = parsed.deviceName,
            createdAt = parsed.createdAt,
            gatewayHttpBase = target.gatewayHttpBase,
        )
    }

    private fun okhttp3.Response.toPairingFailure(): PairingFailure = when (code) {
        404, 410 -> PairingFailure.EXPIRED
        401, 403 -> PairingFailure.REJECTED
        else -> PairingFailure.SERVER
    }

    private data class BindRequest(
        @SerializedName("code") val code: String,
        @SerializedName("device_name") val deviceName: String,
    )

    private data class BindResponse(
        @SerializedName("device_token") val deviceToken: String?,
        @SerializedName("instance_id") val instanceId: String?,
        @SerializedName("device_name") val deviceName: String?,
        @SerializedName("created_at") val createdAt: Long?,
    )

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}

fun AlayaPairingClient.asPairingBinder(): AlayaPairingBinder = pairingBinderForPolicy(
    pairingTransportPolicyForBuild(BuildConfig.DEBUG),
)

internal fun pairingTransportPolicyForBuild(isDebugBuild: Boolean): AlayaTransportPolicy = if (isDebugBuild) {
    AlayaTransportPolicy.LOCAL_DEBUG
} else {
    AlayaTransportPolicy.RELEASE_SECURE
}

private fun AlayaPairingClient.pairingBinderForPolicy(
    transportPolicy: AlayaTransportPolicy,
): AlayaPairingBinder = AlayaPairingBinder { rawPayload, deviceName ->
    try {
        val target = AlayaPairingParser.parse(rawPayload, transportPolicy)
        Result.success(bind(target, deviceName).getOrThrow())
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        Result.failure(error)
    }
}
