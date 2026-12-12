package local.s20.smsdispatch

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

internal class BotApi(private val token: String, private val http: OkHttpClient = client) {
    suspend fun verifyBinding(owner: Long): Long {
        val bot = call("getMe").getJSONObject("result")
        val botId = bot.integer("id")
        if (!bot.optBoolean("is_bot") || botId != ProfileStore.botIdFromToken(token)) {
            throw BotError(401)
        }
        val webhook = call("getWebhookInfo").getJSONObject("result")
        if (webhook.getString("url").isNotEmpty()) throw BotError(409)
        val chat = try {
            call("getChat", JSONObject().put("chat_id", owner)).getJSONObject("result")
        } catch (error: BotError) {
            if (error.status == 400 || error.status == 403) throw BotError(400, invalidChat = true)
            throw error
        }
        if (chat.optString("type") != "private" || chat.integer("id") != owner) {
            throw BotError(400, invalidChat = true)
        }
        return botId
    }

    suspend fun updates(offset: Long): JSONArray = call("getUpdates", JSONObject()
        .put("offset", offset).put("limit", 10).put("timeout", POLL_SECONDS)
        .put("allowed_updates", JSONArray().put("message"))).getJSONArray("result")

    suspend fun checkPoll(): Boolean {
        // Omitting offset leaves any queued updates pending. Polling does not change the update filter.
        val result = call("getUpdates", JSONObject()
            .put("limit", 1).put("timeout", POLL_SECONDS)).getJSONArray("result")
        return result.length() > 0
    }

    suspend fun receipt(owner: Long, message: Long, text: String) {
        val reply = JSONObject().put("message_id", message).put("allow_sending_without_reply", true)
        call("sendMessage", JSONObject().put("chat_id", owner).put("text", text)
            .put("reply_parameters", reply))
    }

    private suspend fun call(method: String, args: JSONObject = JSONObject()): JSONObject =
        withTimeoutOrNull(42_000) { exchange(method, args) }
            ?: throw SocketTimeoutException("Bot API request deadline exceeded")

    private suspend fun exchange(method: String, args: JSONObject): JSONObject =
        suspendCancellableCoroutine { continuation ->
            val request = Request.Builder()
                .url("https://api.telegram.org/bot$token/$method")
                .post(args.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val call = http.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    continuation.resumeWith(runCatching {
                        response.use {
                            val source = it.body?.source() ?: throw IOException("Missing Bot API response body")
                            if (source.request(1_048_577)) throw IOException("Bot API response too large")
                            val json = if (it.isSuccessful || it.code == 429) JSONObject(source.readUtf8()) else null
                            if (!it.isSuccessful || json?.optBoolean("ok") != true) {
                                val retry = json?.optJSONObject("parameters")?.integer("retry_after") ?: 0
                                val code = if (it.isSuccessful) json?.optInt("error_code") ?: 0 else it.code
                                throw BotError(code, retry)
                            }
                            json
                        }
                    })
                }
            })
        }

    private companion object {
        const val POLL_SECONDS = 20
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        val client = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(40, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }
}

internal class BotError(
    val status: Int,
    val retryAfterSeconds: Long = 0,
    val invalidChat: Boolean = false,
) : IOException("Bot API error")
