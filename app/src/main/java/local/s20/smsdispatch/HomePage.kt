package local.s20.smsdispatch

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource as str
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay

@Composable
internal fun HomePage(screen: Screen) {
    val status by screen.model.status.collectAsStateWithLifecycle()
    val rx by screen.model.forwarding.collectAsStateWithLifecycle()
    HomeContent(screen, status, rx)
}

@Composable
internal fun HomeContent(screen: Screen, status: ListenerStatus, rx: ForwardStatus) {
    val plan = screen.plan
    val device = screen.device
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(status.lastSuccess) {
        while (true) {
            now = System.currentTimeMillis()
            delay(10_000)
        }
    }
    val receiving = plan.receive.enabled
    val sending = plan.mode == ListenMode.SEND
    val listening = plan.mode != ListenMode.PAUSED
    val connected = remember(now) { screen.actions.connected() }
    val interruption = if (sending) pollGapStart(plan.armedAt, status.lastSuccess, now) else null
    val unbound = !plan.hasBinding && !plan.receive.separate
    val issue = when {
        !device.sms && (sending || receiving) -> R.string.no_hardware
        receiving && !device.receive -> R.string.rx_permission
        sending && !device.send -> R.string.status_missing_sms
        sending && !device.canUse(plan.subscriptionId, false) -> R.string.status_invalid_sim
        receiving && !device.canUse(plan.receive.sim, true) -> R.string.status_invalid_sim
        (listening || receiving) && device.restricted -> R.string.restricted
        (listening || receiving) && !connected -> R.string.status_no_network
        interruption != null -> R.string.poll_stale
        receiving && rx.error != null -> rx.error
        listening && !status.running -> status.message.text
        listening && status.stale(now) -> R.string.poll_stale
        listening && status.receiptProblem -> R.string.receipt_pending
        listening && status.message !in listOf(GatewayMessage.ONLINE, GatewayMessage.CONNECTING) -> status.message.text
        !listening -> plan.pauseReason?.text
        else -> null
    }
    val title = when {
        issue != null -> R.string.attention
        plan.mode == ListenMode.CHECK -> R.string.mode_check
        listening && status.message == GatewayMessage.CONNECTING -> R.string.connecting
        listening -> R.string.running
        receiving && plan.receive.paused -> R.string.rx_held
        receiving -> R.string.receive_ready
        unbound -> R.string.welcome
        else -> R.string.standby
    }
    val detail = when {
        issue != null -> str(issue)
        listening -> str(status.message.text)
        receiving && plan.receive.paused -> str(R.string.rx_paused_count, rx.queued)
        receiving -> str(R.string.rx_description)
        unbound -> str(R.string.start_intro)
        else -> str(R.string.choose_channel)
    }
    val last = when {
        listening && status.lastSuccess > 0 -> str(R.string.last_success, formatTime(status.lastSuccess))
        receiving && rx.lastForward > 0 -> str(R.string.last_forward, formatTime(rx.lastForward))
        else -> null
    }
    val power = remember(now) { screen.actions.powerLabel() }
    val info = listOfNotNull(last, if (listening || receiving) str(power) else null).joinToString(" · ")
    StatusBanner(str(title), if (interruption == null) detail else
        str(R.string.monitor_gap, (now - interruption) / 60_000) + "\n" + detail,
        info.ifBlank { null }, issue != null, listening || receiving, status.lastSuccess)
    if (unbound) {
        Panel {
            Tile(Symbols.book, str(R.string.quick_start), str(R.string.start_steps), click = { screen.navigate(Page.HELP) })
            Button({ screen.navigate(Page.SETTINGS) }, Modifier.fillMaxWidth()) { Text(str(R.string.bind_bot)) }
        }
    }

    Panel(str(R.string.channels)) {
        val inText = when {
            !receiving -> str(R.string.in_off)
            !device.receive -> str(R.string.permission_denied)
            plan.receive.paused -> str(R.string.rx_paused_count, rx.queued)
            rx.queued > 0 -> str(R.string.queue_size, rx.queued)
            plan.receive.sim == ANY_SIM -> str(R.string.all_sims)
            else -> device.simLabel(plan.receive.sim)
        }
        ChannelLink(screen, Page.INBOX, receiving, inText)
        if (receiving && plan.receive.sensitive) Caption(str(R.string.sensitive_on))
        HorizontalDivider(Modifier.padding(start = 55.dp))
        val outText = when {
            plan.mode == ListenMode.CHECK -> str(R.string.check_description)
            !sending -> str(R.string.out_off)
            !device.send -> str(R.string.permission_denied)
            else -> device.simLabel(plan.subscriptionId)
        }
        ChannelLink(screen, Page.SEND, listening, outText, plan.mode == ListenMode.CHECK)
    }
    if (!unbound) Panel(str(R.string.binding)) {
        Tile(Symbols.bot, plan.binding?.label ?: str(R.string.bot_unbound),
            plan.binding?.let { str(R.string.bound_owner, it.privateId) } ?: str(R.string.bind_hint),
            click = { screen.navigate(Page.SETTINGS) })
        if (plan.receive.separate) {
            val binding = checkNotNull(plan.receive.binding)
            HorizontalDivider(Modifier.padding(start = 55.dp))
            Tile(Symbols.inbox, binding.label, str(R.string.inbound_owner, binding.privateId),
                click = { screen.navigate(Page.INBOX) })
        }
    }
    if ((receiving || listening) && (device.restricted || !device.notifications || !device.unrestricted)) {
        Panel {
            Tile(Icons.Outlined.Notifications, str(R.string.background),
                str(if (device.restricted) R.string.restricted else R.string.background_tip),
                click = { screen.navigate(Page.SETTINGS) }, warning = device.restricted)
        }
    }
}

@Composable
private fun ChannelLink(screen: Screen, page: Page, enabled: Boolean, detail: String, checking: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Tile(page.icon, str(page.title), detail, accent = page == Page.SEND, click = { screen.navigate(page) }) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            val label = str(if (checking) R.string.testing else if (enabled) R.string.enabled else R.string.disabled)
            AnimatedContent(label, label = "channel status") {
                Text(it, color = if (enabled) colors.primary else colors.onSurfaceVariant,
                    style = MaterialTheme.typography.labelLarge)
            }
            Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(18.dp), tint = colors.outline)
        }
    }
}

@Composable
private fun StatusBanner(title: String, detail: String, last: String?, issue: Boolean, active: Boolean, progress: Long) {
    val tint by animateColorAsState(when {
        issue -> Color(0xFF763D25)
        active -> Color(0xFF075648)
        else -> Color(0xFF334844)
    }, tween(350), label = "connection state")
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = tint, contentColor = Color.White) {
        BoxWithConstraints(Modifier.animateContentSize(tween(220))) {
            val showArt = maxWidth >= 324.dp && LocalDensity.current.fontScale <= 1.18f && !issue
            if (showArt) PlaneArt(Modifier.align(Alignment.CenterEnd).size(width = 108.dp, height = 116.dp), progress)
            Column(Modifier.padding(start = 21.dp, end = if (showArt) 98.dp else 20.dp, top = 21.dp, bottom = 21.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp)) {
                AnimatedContent(title, label = "gateway state") {
                    Text(it, style = MaterialTheme.typography.headlineMedium)
                }
                Text(detail, style = MaterialTheme.typography.bodyMedium, color = Color.White.copy(alpha = .95f))
                if (last != null) AnimatedContent(last, label = "last poll",
                    transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(120)) }) {
                    Row(Modifier.padding(top = 9.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        Box(Modifier.size(7.dp).background(if (issue) Color(0xFFFFCB9D) else Color(0xFF89EDBB), CircleShape))
                        Text(it, style = MaterialTheme.typography.bodySmall, color = Color.White.copy(alpha = .86f))
                    }
                }
            }
        }
    }
}

@Composable
private fun PlaneArt(modifier: Modifier, progress: Long) {
    val flight = remember { Animatable(0f) }
    LaunchedEffect(progress) {
        flight.snapTo(0f)
        flight.animateTo(1f, tween(700, easing = LinearOutSlowInEasing))
    }
    Canvas(modifier) {
        val unit = size.width / 108
        val trail = Path().apply {
            moveTo(1 * unit, 104 * unit)
            cubicTo(40 * unit, 100 * unit, 52 * unit, 67 * unit, 30 * unit, 73 * unit)
            cubicTo(17 * unit, 77 * unit, 27 * unit, 101 * unit, 53 * unit, 65 * unit)
        }
        drawPath(trail, Color(0xFF90D7C4), style = Stroke(1.6f * unit, cap = StrokeCap.Round,
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(4 * unit, 5 * unit), flight.value * -27 * unit)))
        translate((flight.value - 1) * 12 * unit, (1 - flight.value) * 10 * unit) {
            drawPath(Path().apply {
                moveTo(15 * unit, 42 * unit); lineTo(85 * unit, 15 * unit); lineTo(70 * unit, 74 * unit)
                lineTo(44 * unit, 55 * unit); lineTo(72 * unit, 29 * unit); lineTo(36 * unit, 49 * unit); close()
            }, Color(0xFFC5F4E1))
            drawPath(Path().apply {
                moveTo(36 * unit, 49 * unit); lineTo(72 * unit, 29 * unit); lineTo(44 * unit, 55 * unit)
                lineTo(43 * unit, 67 * unit); close()
            }, Color(0xFF68BFA7))
        }
    }
}
