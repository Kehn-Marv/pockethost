package dev.pockethost.core.telegram

import dev.pockethost.core.reliability.FailureCategory
import dev.pockethost.core.reliability.JobProcessorLogic
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Delivers stored Telegram updates to the project's local HTTP handler, webhook-style.
 *
 * The handler may reply with a Bot API method as JSON (`{"method":"sendMessage",...}`), exactly as
 * Telegram allows in webhook responses. PocketHost then performs that call with the bot token, so
 * the token never has to be given to the workload.
 */
class TelegramDelivery(
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build(),
) {
    private val json = Json { ignoreUnknownKeys = true }

    /** What the workload asked PocketHost to do after handling an update. */
    data class Result(val outcome: JobProcessorLogic.Outcome, val replyMethod: String? = null, val replyParams: JsonObject? = null)

    fun deliver(port: Int, path: String, botId: String, updateId: Long, updateJson: String): Result {
        val request = Request.Builder()
            .url("http://127.0.0.1:$port${if (path.startsWith("/")) path else "/$path"}")
            .header("X-PocketHost-Delivery-Id", updateId.toString())
            // Identifies which bot the update is for, so a workload can serve several bots on one
            // path. The bot's path and username are also published in $POCKETHOST_TELEGRAM_BOTS.
            .header("X-PocketHost-Bot", botId)
            .post(updateJson.toRequestBody("application/json".toMediaType()))
            .build()
        val response = try {
            http.newCall(request).execute()
        } catch (e: java.net.ConnectException) {
            // Workload not listening: it never saw the update, so retrying is always safe.
            return Result(JobProcessorLogic.Outcome.Failure(FailureCategory.TRANSIENT, "bot handler is not reachable on port $port"))
        } catch (e: IOException) {
            // Delivered but no complete answer. Handlers are told deliveries are at-least-once.
            return Result(JobProcessorLogic.Outcome.Failure(FailureCategory.TRANSIENT, "bot handler did not answer: ${e.message}"))
        }
        response.use { r ->
            val body = r.body.string()
            if (r.code in 500..599 || r.code == 429) {
                return Result(JobProcessorLogic.Outcome.Failure(FailureCategory.TRANSIENT, "bot handler returned HTTP ${r.code}"))
            }
            if (!r.isSuccessful) {
                return Result(JobProcessorLogic.Outcome.Failure(FailureCategory.PERMANENT, "bot handler rejected the update with HTTP ${r.code}"))
            }
            if (body.isBlank()) return Result(JobProcessorLogic.Outcome.Success)
            val obj = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
                ?: return Result(JobProcessorLogic.Outcome.Success) // non-JSON reply: nothing to do
            val method = obj["method"]?.jsonPrimitive?.content ?: return Result(JobProcessorLogic.Outcome.Success)
            val params = JsonObject(obj.filterKeys { it != "method" })
            return Result(JobProcessorLogic.Outcome.Success, method, params)
        }
    }

    /**
     * Performs a reply call. Replies are not idempotent (a repeated sendMessage sends twice), so they
     * are retried only when the request provably never reached Telegram.
     */
    suspend fun reply(api: TelegramApi, method: String, params: JsonObject): JobProcessorLogic.Outcome = try {
        api.callMethod(method, params)
        JobProcessorLogic.Outcome.Success
    } catch (e: TelegramException) {
        val category = when {
            e.category == FailureCategory.RATE_LIMITED -> FailureCategory.RATE_LIMITED // not processed by Telegram
            e.category == FailureCategory.TRANSIENT && !e.mayHaveReachedServer -> FailureCategory.TRANSIENT
            e.category == FailureCategory.TRANSIENT -> FailureCategory.INDETERMINATE
            else -> e.category
        }
        JobProcessorLogic.Outcome.Failure(category, e.message, e.retryAfterSeconds?.let { it * 1000L })
    }
}
