package dev.pockethost.core.telegram

import dev.pockethost.core.reliability.FailureCategory
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * A failed Bot API call, already categorised for the retry engine. [message] never contains the
 * bot token: every message passes through [redact] before it is constructed.
 */
class TelegramException(
    val category: FailureCategory,
    val httpStatus: Int?,
    override val message: String,
    val retryAfterSeconds: Int? = null,
    /** True when the request may have reached Telegram (so a non-idempotent call might have run). */
    val mayHaveReachedServer: Boolean = true,
) : Exception(message)

/**
 * Minimal Telegram Bot API client: just what long polling, webhook setup, and replies need.
 *
 * The token lives only in this object and in request URLs. It is never logged: OkHttp has no
 * logging interceptor here, and every error message is scrubbed with [redact].
 */
class TelegramApi(
    private val token: String,
    private val baseUrl: String = "https://api.telegram.org",
    client: OkHttpClient = DEFAULT_CLIENT,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val client = client

    fun redact(text: String): String = if (token.isEmpty()) text else text.replace(token, "‹token›")

    /** Long-polls for updates. Returns the raw update objects in update_id order. */
    suspend fun getUpdates(offset: Long, timeoutSeconds: Int, allowedUpdates: List<String>? = null): List<JsonObject> {
        val body = buildString {
            append("{\"offset\":").append(offset)
            append(",\"timeout\":").append(timeoutSeconds)
            if (allowedUpdates != null) append(",\"allowed_updates\":").append(allowedUpdates.joinToString(",", "[", "]") { "\"$it\"" })
            append('}')
        }
        // The read timeout must exceed the long-poll window or every idle poll would look like a failure.
        val pollClient = client.newBuilder().readTimeout((timeoutSeconds + 15).toLong(), TimeUnit.SECONDS).build()
        val result = call("getUpdates", body, pollClient)
        val arr = result as? JsonArray ?: return emptyList()
        return arr.map { it.jsonObject }.sortedBy { it["update_id"]?.jsonPrimitive?.longOrNull ?: 0 }
    }

    /** Calls any Bot API method with a JSON object body and returns its `result`. */
    suspend fun callMethod(method: String, params: JsonObject): JsonElement {
        require(METHOD.matches(method)) { "invalid Bot API method name" }
        return call(method, params.toString(), client)
    }

    suspend fun getMe(): JsonObject = call("getMe", "{}", client).jsonObject

    suspend fun setWebhook(url: String, secretToken: String): Boolean {
        require(url.startsWith("https://")) { "Telegram webhooks require an HTTPS URL" }
        val body = "{\"url\":${Json.encodeToString(kotlinx.serialization.json.JsonPrimitive(url))},\"secret_token\":\"$secretToken\",\"drop_pending_updates\":false}"
        return call("setWebhook", body, client).jsonPrimitive.booleanOrNull == true
    }

    suspend fun deleteWebhook(): Boolean =
        call("deleteWebhook", "{\"drop_pending_updates\":false}", client).jsonPrimitive.booleanOrNull == true

    private suspend fun call(method: String, jsonBody: String, http: OkHttpClient): JsonElement {
        val request = Request.Builder()
            .url("$baseUrl/bot$token/$method")
            .post(jsonBody.toRequestBody(JSON))
            .build()
        val response = try {
            http.newCall(request).await()
        } catch (e: IOException) {
            // DNS failure, refused connection, TLS error, reset or timeout. Whether the request
            // reached Telegram is unknown for timeouts/resets, known-not for DNS/connect failures.
            val preSend = e is java.net.UnknownHostException || e is java.net.ConnectException ||
                e is java.net.NoRouteToHostException || e is javax.net.ssl.SSLHandshakeException
            throw TelegramException(
                category = FailureCategory.TRANSIENT,
                httpStatus = null,
                message = redact("${e::class.simpleName}: ${e.message ?: "network error"}"),
                mayHaveReachedServer = !preSend,
            )
        }
        response.use { r ->
            val text = r.body.string()
            val obj = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
            val ok = obj?.get("ok")?.jsonPrimitive?.booleanOrNull == true
            if (r.isSuccessful && ok) return obj!!["result"] ?: JsonObject(emptyMap())

            val description = obj?.get("description")?.jsonPrimitive?.content ?: "HTTP ${r.code}"
            val retryAfter = (obj?.get("parameters") as? JsonObject)?.get("retry_after")?.jsonPrimitive?.intOrNull
            val category = when {
                r.code == 409 -> FailureCategory.PERMANENT // another poller or a webhook is active
                retryAfter != null -> FailureCategory.RATE_LIMITED
                r.code in 200..399 -> FailureCategory.PERMANENT // ok=false with a 2xx: logical failure
                else -> FailureCategory.fromHttpStatus(r.code)
            }
            throw TelegramException(category, r.code, redact("Telegram $method failed: $description"), retryAfter, mayHaveReachedServer = true)
        }
    }

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val METHOD = Regex("^[A-Za-z]{2,64}$")
        val DEFAULT_CLIENT: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false) // retries are the job engine's decision, not OkHttp's
            .build()
    }
}

/** Bridges OkHttp's callback API to coroutines, cancelling the HTTP call if the coroutine is cancelled. */
suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (cont.isActive) cont.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            if (cont.isActive) cont.resume(response) else response.close()
        }
    })
}
