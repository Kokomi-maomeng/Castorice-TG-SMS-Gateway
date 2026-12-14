package local.s20.smsdispatch

import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource as str
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset

@Composable
internal fun SettingsPage(screen: Screen) {
    val (model, plan, device) = screen
    BindingPanel(screen, incoming = false)
    Panel(str(R.string.appearance)) { ThemeSelector(screen) }
    MonitoringPanel(screen)
    Panel(str(R.string.background)) {
        SwitchLine(str(R.string.recovery), plan.recovery, screen.ready, model::recovery)
        SwitchLine(str(R.string.powered_poll), plan.poweredPolling, screen.ready, model::poweredPolling)
        HorizontalDivider()
        Tile(Icons.Outlined.Notifications, str(R.string.notifications),
            str(if (device.notifications) R.string.allowed else R.string.disabled),
            click = { if (device.notifications) screen.actions.openSettings() else screen.actions.notifyPermission() })
        Tile(Symbols.pulse, str(R.string.battery_settings),
            str(when {
                device.restricted -> R.string.restricted
                device.unrestricted -> R.string.unrestricted
                else -> R.string.optimized
            }), warning = device.restricted,
            click = { if (device.restricted) screen.actions.openSettings() else screen.actions.battery() })
        if (device.restricted || !device.unrestricted) Caption(str(R.string.vendor_tip, Build.MANUFACTURER))
    }
    Panel(str(R.string.access)) {
        val permissions = listOf(R.string.inbox to device.receive, R.string.send to device.send,
            R.string.sim_selection to device.phone)
        permissions.forEachIndexed { index, (label, allowed) ->
            if (index > 0) HorizontalDivider()
            Row(Modifier.fillMaxWidth().heightIn(min = 38.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(str(label), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                Text(str(if (allowed) R.string.allowed else R.string.not_allowed),
                    color = if (allowed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelLarge)
            }
        }
        if (!device.phone) Caption(str(R.string.permission_reason))
        TextButton(screen.actions::openSettings) { Text(str(R.string.permissions)) }
    }
    Panel(str(R.string.support)) {
        Tile(Icons.Outlined.Build, str(R.string.self_check), str(R.string.support_description),
            click = model::selfCheck.takeIf { screen.ready })
        HorizontalDivider(Modifier.padding(start = 55.dp))
        Tile(Icons.Outlined.Refresh, str(R.string.reconnect), click = model::reconnect)
    }
    Panel(str(R.string.about)) {
        Text("Castorice TG SMS Gateway", style = MaterialTheme.typography.titleMedium)
        Caption("v${BuildConfig.VERSION_NAME}   ·   Android ${Build.VERSION.RELEASE}   ·   Apache 2.0")
        Caption("Kokomi-maomeng")
        TextButton(screen.actions::project) { Text(str(R.string.github)) }
    }
}

@Composable
private fun ThemeSelector(screen: Screen) {
    val choices = ThemeChoice.entries
    BoxWithConstraints(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium)
        .background(MaterialTheme.colorScheme.surfaceContainerLow).padding(4.dp)) {
        val cell = maxWidth / choices.size
        val offset by animateDpAsState(cell * screen.plan.theme.ordinal, tween(220), label = "theme indicator")
        Box(Modifier.matchParentSize().offset { IntOffset(offset.roundToPx(), 0) }.wrapContentWidth(Alignment.Start)
            .width(cell).fillMaxHeight().background(MaterialTheme.colorScheme.surfaceContainerLowest,
                MaterialTheme.shapes.small))
        Row(Modifier.fillMaxWidth().selectableGroup(), verticalAlignment = Alignment.CenterVertically) {
            choices.forEach { choice ->
                val active = choice == screen.plan.theme
                val name = when (choice) {
                    ThemeChoice.SYSTEM -> R.string.system
                    ThemeChoice.LIGHT -> R.string.light
                    ThemeChoice.DARK -> R.string.dark
                }
                Box(Modifier.weight(1f).heightIn(min = 48.dp).clip(MaterialTheme.shapes.small)
                    .selectable(active, enabled = screen.ready, role = Role.RadioButton) { screen.model.theme(choice) },
                    contentAlignment = Alignment.Center) {
                    Text(str(name), style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center,
                        color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
internal fun HelpPage(screen: Screen) {
    var expanded by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    Panel {
        Tile(Symbols.book, str(R.string.guide_start), str(R.string.guide_intro))
    }
    Panel(str(R.string.guide_prepare)) {
        Tile(Symbols.bot, str(R.string.guide_bot), str(R.string.guide_bot_text))
        HorizontalDivider()
        Tile(Icons.Outlined.Lock, str(R.string.guide_bind), str(R.string.guide_bind_text))
        FilledTonalButton({ screen.navigate(Page.SETTINGS) }) { Text(str(R.string.to_settings)) }
    }
    Panel(str(R.string.guide_channel)) {
        Tile(Symbols.inbox, str(R.string.guide_receive), str(R.string.guide_receive_text))
        FilledTonalButton({ screen.navigate(Page.INBOX) }) { Text(str(R.string.to_inbox)) }
        HorizontalDivider()
        Tile(Symbols.send, str(R.string.guide_send), str(R.string.guide_send_text), accent = true)
        CommandSample(false)
        Caption(str(R.string.reply_help))
        FilledTonalButton({ screen.navigate(Page.SEND) }) { Text(str(R.string.to_send)) }
        TextButton({ expanded = !expanded }, Modifier.fillMaxWidth()) {
            Text(str(if (expanded) R.string.less_help else R.string.more_help))
        }
        AnimatedVisibility(expanded) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Tile(Icons.Outlined.Lock, str(R.string.privacy), str(R.string.privacy_explanation))
                Caption(str(R.string.sensitive_tip))
                Caption(str(R.string.privacy_guide))
                Tile(Symbols.sim, str(R.string.sim_selection), str(R.string.phone_reason))
                Caption(str(R.string.channel_locked))
                Tile(Icons.Outlined.Phone, str(R.string.phone_confirm), str(R.string.result_help))
            }
        }
    }
    Panel(str(R.string.guide_keep)) {
        Tile(Symbols.pulse, str(R.string.monitor), str(R.string.monitor_help))
        Tile(Icons.Outlined.Notifications, str(R.string.background), str(R.string.guide_keep_text))
        HorizontalDivider()
        Tile(Icons.Outlined.Build, str(R.string.guide_problem), str(R.string.guide_problem_text))
        Caption(str(R.string.rx_limits))
        TextButton({ screen.navigate(Page.HISTORY) }) { Text(str(R.string.view_log)) }
    }
}
