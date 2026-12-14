package local.s20.smsdispatch

import android.content.Context
import androidx.annotation.StringRes
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray

internal enum class EventKind(val label: Int) {
    RECEIVE(R.string.inbox), SEND(R.string.send), SERVICE(R.string.service)
}

internal data class GatewayEvent(val at: Long, val message: String, val issue: Boolean, val kind: EventKind)

internal class GatewayHistory(private val context: Context) {
    private val prefs = context.getSharedPreferences("events", Context.MODE_PRIVATE)
    private val items = MutableStateFlow(runCatching {
        val array = JSONArray(prefs.getString("entries", "[]"))
        List(array.length()) { i ->
            val row = array.getJSONArray(i)
            val message = row.getString(1)
            val kind = EventKind.entries.find { it.name == row.optString(3) }
                ?: if (AttemptState.entries.any { context.getString(it.label) == message }) EventKind.SEND else EventKind.SERVICE
            GatewayEvent(row.getLong(0), message, row.getBoolean(2), kind)
        }
    }.getOrDefault(emptyList()))
    val events = items.asStateFlow()

    // Accept only built-in labels and fixed result messages, never network or SMS data.
    fun add(@StringRes id: Int, issue: Boolean = true) {
        val kind = if (context.resources.getResourceEntryName(id).startsWith("rx_")) EventKind.RECEIVE else EventKind.SERVICE
        record(context.getString(id), issue, kind)
    }
    fun sms(state: AttemptState) {
        if (state == AttemptState.STATUS || state == AttemptState.RECOVERED) return
        record(context.getString(state.label), state != AttemptState.SUBMITTED && state != AttemptState.PENDING,
            EventKind.SEND)
    }

    @Synchronized
    private fun record(message: String, issue: Boolean, kind: EventKind) {
        val event = GatewayEvent(System.currentTimeMillis(), message, issue, kind)
        val last = items.value.firstOrNull()
        if (last != null && last.message == message && event.at - last.at in 0..30_000) return
        items.value = listOf(event) + items.value.take(59)
        val array = JSONArray()
        items.value.forEach { array.put(JSONArray().put(it.at).put(it.message).put(it.issue).put(it.kind.name)) }
        prefs.edit { putString("entries", array.toString()) }
    }

    @Synchronized
    fun clear() {
        items.value = emptyList()
        prefs.edit { clear() }
    }
}
