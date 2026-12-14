package local.s20.smsdispatch

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

internal interface SmsTransport {
    fun unavailable(): AttemptState? = null
    fun isSinglePart(body: String): Boolean
    fun submit(command: SmsCommand.Send, attemptId: Long)
}

internal class SimTransport(
    private val context: Context,
    private val subscriptionId: Int,
    private val scope: Long,
) : SmsTransport {
    private val sms by lazy { context.smsFor(subscriptionId) }

    override fun unavailable(): AttemptState? = when {
        !context.gateway.canSendSms() -> AttemptState.PERMISSION
        !context.smsCapable() || !usableSim(subscriptionId) -> AttemptState.SIM_ERROR
        !(context.activeSims()?.any { it.id == subscriptionId }
            ?: (defaultSmsSim() == subscriptionId)) -> AttemptState.SIM_ERROR
        else -> null
    }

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

internal fun dispatch(journal: Journal, transport: SmsTransport, owner: Long, command: SmsCommand, now: Long,
                      template: String = Template.OUTGOING.initial, rules: TrafficRules = TrafficRules(),
                      sim: Int = ANY_SIM): AttemptState? {
    val outgoing = (command as? SmsCommand.Send)?.let {
        SmsCommand.Send(it.messageId, it.recipient, Template.OUTGOING.render(template, it.body))
    }
    val initial = when (command) {
        is SmsCommand.Status -> AttemptState.STATUS
        is SmsCommand.InvalidFormat -> AttemptState.FORMAT_ERROR
        is SmsCommand.Expired -> AttemptState.EXPIRED
        is SmsCommand.Send -> if (!rules.allows(command.recipient)) AttemptState.NOT_LISTED else try {
            transport.unavailable() ?: if (transport.isSinglePart(checkNotNull(outgoing).body)) {
                AttemptState.PENDING
            } else AttemptState.TOO_LONG
        } catch (_: SecurityException) {
            AttemptState.PERMISSION
        } catch (_: RuntimeException) {
            AttemptState.SIM_ERROR
        }
    }
    // The unique insert finishes before entering telephony. Every outcome consumes this message ID.
    val (id, state) = journal.reserve(owner, command.messageId, now, initial, rules, sim)
    if (id < 0) return null
    if (state != AttemptState.PENDING || outgoing == null) return state
    val failure = try {
        transport.submit(outgoing, id)
        return AttemptState.PENDING
    } catch (_: SecurityException) {
        AttemptState.PERMISSION
    } catch (_: UnsupportedOperationException) {
        AttemptState.SIM_ERROR
    } catch (_: RuntimeException) {
        AttemptState.UNKNOWN
    }
    journal.result(id, failure)
    return failure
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
        val state = AttemptState.fromAndroid(code)
        val pending = goAsync()
        context.gateway.scope.launch(Dispatchers.IO) {
            try {
                val stored = Journal(context.applicationContext, Journal.database(scope)).use { it.result(id, state) }
                if (stored) context.gateway.smsChanged(state)
                Log.i("CastoriceGateway", "sms_result=" + state.name + " code=" + code + " stored=" + stored)
            } catch (_: RuntimeException) {
                context.gateway.history.add(R.string.status_local_error)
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
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            return PendingIntent.getBroadcast(context, 0, result,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
        }
    }
}
