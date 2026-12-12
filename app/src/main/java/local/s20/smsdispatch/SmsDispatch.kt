package local.s20.smsdispatch

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.telephony.SmsManager
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

internal interface SmsTransport {
    fun isSinglePart(body: String): Boolean
    fun submit(command: SmsCommand.Send, attemptId: Long)
}

internal class SimTransport(
    private val context: Context,
    subscriptionId: Int,
    private val scope: Long,
) : SmsTransport {
    private val sms = context.getSystemService(SmsManager::class.java)
        .createForSubscriptionId(subscriptionId)

    override fun isSinglePart(body: String): Boolean = sms.divideMessage(body).size == 1

    override fun submit(command: SmsCommand.Send, attemptId: Long) {
        val callback = SmsResultReceiver.callback(context, scope, attemptId)
        try {
            sms.sendTextMessage(command.recipient, null, command.body, callback, null)
            Log.i("CastoriceGateway", "sms_requested_from_android")
        } catch (failure: RuntimeException) {
            callback.cancel()
            throw failure
        }
    }
}

internal fun dispatch(journal: Journal, transport: SmsTransport, owner: Long, command: SmsCommand, now: Long) {
    val state = when (command) {
        is SmsCommand.InvalidFormat -> AttemptState.FORMAT_ERROR
        is SmsCommand.Send -> if (transport.isSinglePart(command.body)) AttemptState.PENDING else AttemptState.TOO_LONG
    }
    // The unique insert finishes before entering telephony. Every outcome consumes this message ID.
    val id = journal.record(owner, command.messageId, now, state)
    if (id < 0 || state != AttemptState.PENDING || command !is SmsCommand.Send) return
    try {
        transport.submit(command, id)
    } catch (_: RuntimeException) {
        journal.result(id, AttemptState.UNKNOWN)
    }
}

class SmsResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val uri = intent.data ?: return
        if (intent.action != ACTION || uri.scheme != "s20sms" || uri.authority != "result") return
        val id = uri.lastPathSegment?.toLongOrNull()?.takeIf { it > 0 } ?: return
        val scope = uri.getQueryParameter("bot")?.let {
            it.toLongOrNull()?.takeIf(ProfileStore::validUserId) ?: return
        } ?: 0L
        val code = resultCode
        val state = if (code == Activity.RESULT_OK) AttemptState.SUBMITTED else AttemptState.FAILED
        val pending = goAsync()
        context.gateway.scope.launch(Dispatchers.IO) {
            try {
                val stored = Journal(context.applicationContext, Journal.database(scope)).use { it.result(id, state) }
                Log.i("CastoriceGateway", "sms_result=" + state.name + " code=" + code + " stored=" + stored)
            } catch (_: RuntimeException) {
                Log.w("CastoriceGateway", "sms_result_write_failed")
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val ACTION = "local.s20.smsdispatch.SMS_RESULT"

        internal fun callback(context: Context, scope: Long, attemptId: Long): PendingIntent {
            val uri = Uri.Builder().scheme("s20sms").authority("result").appendPath(attemptId.toString())
            if (scope != 0L) uri.appendQueryParameter("bot", scope.toString())
            val result = Intent(context, SmsResultReceiver::class.java).setAction(ACTION).setData(uri.build())
            return PendingIntent.getBroadcast(context, 0, result,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
        }
    }
}
