package local.s20.smsdispatch

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource as str
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay

@Composable
internal fun QueueControls(screen: Screen, state: ForwardStatus) {
    val rx = screen.plan.receive
    var open by rememberSaveable(rx.session) { mutableStateOf(false) }
    if (rx.paused) Caption(str(R.string.queue_policy))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton({ open = true }, Modifier.testTag("queue_open")) {
            Text(str(R.string.queue_open, state.queued))
        }
        TextButton({ screen.model.pauseForwarding(!rx.paused) }, Modifier.testTag("queue_pause"),
            enabled = screen.ready) {
            Text(str(if (rx.paused) R.string.queue_resume else R.string.queue_pause))
        }
    }
    if (open) QueueDialog(screen, state) { open = false }
}

@Composable
private fun QueueDialog(screen: Screen, state: ForwardStatus, close: () -> Unit) {
    val rx = screen.plan.receive
    var selected by rememberSaveable { mutableLongStateOf(-1) }
    val item = state.entries.find { it.id == selected }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(rx.session) {
        while (true) {
            now = System.currentTimeMillis()
            screen.model.refreshQueue()
            delay(15_000)
        }
    }
    val limited = state.retryAt > now
    val online = remember(now) { screen.actions.connected() }
    fun label(entry: QueueEntry) = when {
        entry.issue != QueueIssue.READY -> entry.issue.label
        rx.paused -> R.string.rx_held
        limited -> R.string.status_rate_limited
        !online -> R.string.status_no_network
        else -> R.string.rx_ready
    }
    fun sim(entry: QueueEntry) = if (entry.slot >= 0) "SIM ${entry.slot + 1}" else "SIM ?"
    AlertDialog(onDismissRequest = close,
        title = { Text(str(R.string.queue_open, state.queued)) },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 520.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    val target = rx.binding
                    Caption(listOfNotNull(target?.label, target?.privateId).joinToString(" · "))
                    Caption(str(if (state.queued == 0) R.string.queue_empty else R.string.queue_action))
                    if (limited) Caption(str(R.string.queue_retry_at, formatTime(state.retryAt)), error = true)
                }
                items(state.entries, key = { it.id }) { entry ->
                    Surface(onClick = { selected = entry.id }, shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surfaceContainerLow) {
                        Column(Modifier.fillMaxWidth().padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(str(R.string.queue_row, sim(entry), formatTime(entry.created)),
                                style = MaterialTheme.typography.titleSmall)
                            Caption(str(label(entry)), error = entry.issue.manual && entry.issue != QueueIssue.SENDING)
                        }
                    }
                }
            }
        }, dismissButton = {
            if (state.queued > 0 && !rx.paused) TextButton(screen.model::reconnect, enabled = screen.ready && !limited) {
                Text(str(R.string.reconnect))
            }
        }, confirmButton = { TextButton(close) { Text(str(android.R.string.ok)) } })
    if (selected < 0) return
    if (item == null) {
        LaunchedEffect(selected) { selected = -1; screen.model.showError(R.string.queue_done) }
        return
    }
    var discard by rememberSaveable(item.id) { mutableStateOf(false) }
    var retry by rememberSaveable(item.id, item.part) { mutableStateOf(false) }
    val available = screen.ready && item.issue != QueueIssue.SENDING
    val canRetry = available && !limited && !rx.paused
    fun retrySelected() {
        if (!canRetry) return
        screen.model.queueAction(rx.session, item, false)
        selected = -1
    }
    AlertDialog(onDismissRequest = { selected = -1 },
        title = { Text(str(R.string.queue_title) + " · " + sim(item)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Caption(str(R.string.queue_time, formatTime(item.created)))
                Caption(str(R.string.queue_progress, item.part, item.total.takeIf { it > 0 }?.toString() ?: "?",
                    formatTime(item.created + Inbox.RETENTION)))
                Text(str(label(item)), style = MaterialTheme.typography.bodyMedium)
                if (limited) Caption(str(R.string.queue_retry_at, formatTime(state.retryAt)))
                TextButton({ discard = true }, enabled = available) {
                    Text(str(R.string.queue_discard), color = MaterialTheme.colorScheme.error)
                }
            }
        }, confirmButton = {
            Button({
                if (item.issue == QueueIssue.UNKNOWN) retry = true else retrySelected()
            }, enabled = canRetry) { Text(str(R.string.queue_retry)) }
        }, dismissButton = { TextButton({ selected = -1 }) { Text(str(android.R.string.cancel)) } })
    if (discard) Confirm(str(R.string.queue_discard), str(R.string.queue_discard_confirm), { discard = false }) {
        screen.model.queueAction(rx.session, item, true)
        selected = -1
    }
    if (retry && canRetry) Confirm(str(R.string.queue_retry_warning), str(R.string.rx_uncertain),
        { retry = false }, ::retrySelected)
}

@Composable
internal fun StopInbox(screen: Screen, dismiss: () -> Unit) {
    val state by screen.model.forwarding.collectAsStateWithLifecycle()
    AlertDialog(onDismissRequest = dismiss, title = { Text(str(R.string.stop_receive)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Caption(if (state.queued == 0) str(R.string.queue_close_empty) else str(R.string.queue_close, state.queued))
                if (state.queued > 0 && !screen.plan.receive.paused) {
                    FilledTonalButton({ dismiss(); screen.model.pauseForwarding(true) }) {
                        Text(str(R.string.queue_pause))
                    }
                    Caption(str(R.string.queue_policy))
                }
            }
        }, confirmButton = {
            TextButton({ dismiss(); screen.model.stopReceiving() }) {
                Text(str(if (state.queued > 0) R.string.queue_closed else R.string.stop_receive),
                    color = MaterialTheme.colorScheme.error)
            }
        }, dismissButton = { TextButton(dismiss) { Text(str(android.R.string.cancel)) } })
}
