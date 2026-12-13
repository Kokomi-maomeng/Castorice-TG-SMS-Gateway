package local.s20.smsdispatch

import androidx.compose.animation.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource as str
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal enum class HistoryFilter(val label: Int) {
    ALL(R.string.filter_all), ALERTS(R.string.filter_alerts), RECEIVE(R.string.inbox),
    SEND(R.string.send), SERVICE(R.string.service);

    fun accepts(event: GatewayEvent) = when (this) {
        ALL -> true
        ALERTS -> event.issue
        RECEIVE -> event.kind == EventKind.RECEIVE
        SEND -> event.kind == EventKind.SEND
        SERVICE -> event.kind == EventKind.SERVICE
    }
}

@Composable
internal fun HistoryPage(screen: Screen, modifier: Modifier) {
    val events by screen.model.history.collectAsStateWithLifecycle()
    var filter by rememberSaveable { mutableStateOf(HistoryFilter.ALL) }
    var clearing by remember { mutableStateOf(false) }
    Column(modifier.fillMaxHeight().padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Caption(str(R.string.private_history), modifier = Modifier.weight(1f))
            IconButton({ clearing = true }, enabled = events.isNotEmpty()) {
                Icon(Icons.Outlined.Delete, str(R.string.clear))
            }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HistoryFilter.entries.forEach { item ->
                val active = filter == item
                val count = events.count { item.accepts(it) }
                FilterChip(active, { filter = item }, label = {
                    Text(str(item.label) + if (item == HistoryFilter.ALERTS && count > 0) "  $count" else "")
                }, shape = CircleShape, modifier = Modifier.testTag("filter_${item.name}"))
            }
        }
        AnimatedContent(filter, label = "activity filter", transitionSpec = {
            (fadeIn() + slideInVertically { 18 }) togetherWith fadeOut()
        }) { current ->
            val filtered = remember(events, current) { events.filter(current::accepts) }
            if (filtered.isEmpty()) {
                Column(Modifier.fillMaxWidth().padding(vertical = 64.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Symbol(Symbols.pulse)
                    Caption(str(if (current == HistoryFilter.ALERTS) R.string.no_alerts else R.string.no_activity))
                }
            } else {
                val dateFormat = remember { SimpleDateFormat("MM/dd", Locale.getDefault()) }
                val timeFormat = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
                val groups = remember(filtered) { filtered.groupBy { dateFormat.format(Date(it.at)) } }
                LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(bottom = 32.dp)) {
                    groups.forEach { (date, entries) ->
                        item(key = date) {
                            Text(date, Modifier.padding(start = 10.dp, top = 10.dp, bottom = 8.dp),
                                style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        itemsIndexed(entries, key = { _, item -> "${item.at}-${item.kind}-${item.message}" }) { index, item ->
                            val first = index == 0
                            val last = index == entries.lastIndex
                            val top = if (first) 20.dp else 5.dp
                            val bottom = if (last) 20.dp else 5.dp
                            Surface(Modifier.fillMaxWidth().animateItem().padding(vertical = 1.dp),
                                shape = androidx.compose.foundation.shape.RoundedCornerShape(top, top, bottom, bottom),
                                color = MaterialTheme.colorScheme.surfaceContainerLowest) {
                                Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    val color = if (item.issue) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                                    Icon(if (item.issue) Icons.Outlined.Warning else Icons.Outlined.CheckCircle,
                                        if (item.issue) str(R.string.filter_alerts) else null, Modifier.size(20.dp), tint = color)
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                            Text(str(item.kind.label), style = MaterialTheme.typography.labelLarge, color = color)
                                            Text(timeFormat.format(Date(item.at)), style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                        Text(item.message.trimStart('✅', '❌', '⚠', '️', '⏳', ' '),
                                            style = MaterialTheme.typography.bodyMedium)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (clearing) Confirm(str(R.string.clear), str(R.string.clear_history_prompt),
        { clearing = false }, screen.model::clearHistory)
}
