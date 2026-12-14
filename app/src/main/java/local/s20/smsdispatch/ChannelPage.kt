package local.s20.smsdispatch

import androidx.compose.animation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource as str
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay

@Composable
internal fun ChannelPage(screen: Screen, incoming: Boolean) {
    val (model, plan, device) = screen
    val rx = plan.receive
    val enabled = if (incoming) rx.enabled else plan.mode == ListenMode.SEND
    val bound = if (incoming) rx.binding != null else plan.hasBinding
    val checking = !incoming && plan.mode == ListenMode.CHECK
    val storedId = if (incoming) rx.sim else plan.subscriptionId
    var selected by rememberSaveable(storedId, incoming) {
        mutableIntStateOf(if (incoming || usableSim(storedId)) storedId else device.defaultId)
    }
    val selection = if (enabled) storedId else selected
    val validSim = device.canUse(selection, incoming)
    var confirm by rememberSaveable(plan.generation, selection) { mutableStateOf(false) }
    val granted = if (incoming) device.receive else device.send
    val label = if (selection == ANY_SIM && incoming) str(R.string.all_sims)
        else if (usableSim(selection)) device.simLabel(selection) else str(R.string.select_card)
    val editable = screen.ready && !enabled && !checking
    val canToggle = screen.ready && (enabled || (device.sms && bound && validSim && !checking))
    val title = str(if (incoming) R.string.receive_forward else R.string.remote_sms)

    Panel {
        val toggle: () -> Unit = { if (enabled && !incoming) model.pause() else confirm = true }
        val detail = when {
            !device.sms -> str(R.string.no_hardware)
            !bound -> str(if (incoming) R.string.bind_first else R.string.send_bind_first)
            enabled && !granted -> str(if (incoming) R.string.rx_permission else R.string.status_missing_sms)
            checking -> str(R.string.check_description)
            !validSim -> str(R.string.status_invalid_sim)
            enabled -> str(R.string.active_card, label)
            else -> str(if (incoming) R.string.rx_description else R.string.tx_description)
        }
        Row(Modifier.fillMaxWidth().animateContentSize().clip(MaterialTheme.shapes.small)
            .toggleable(enabled, enabled = canToggle, role = Role.Switch) { toggle() }
            .padding(vertical = 6.dp).testTag("channel_switch"),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Caption(detail, error = !device.sms || (enabled && !granted) || (!checking && bound && !validSim))
            }
            Switch(enabled, null, enabled = canToggle)
        }
        if (!bound) {
            FilledTonalButton({ screen.navigate(Page.SETTINGS) }) { Text(str(R.string.bind_bot)) }
        }
        if (enabled && !granted) TextButton(screen.actions::openSettings) { Text(str(R.string.permissions)) }
        if (incoming) AnimatedVisibility(enabled) {
            val state by model.forwarding.collectAsStateWithLifecycle()
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                HorizontalDivider()
                if (state.lastForward > 0) Caption(str(R.string.last_forward, formatTime(state.lastForward)))
                else if (state.queued == 0 && !rx.paused) Caption(str(R.string.waiting_sms))
                state.error?.let { Caption(str(it), error = true) }
                QueueControls(screen, state)
            }
        }
        if (!incoming && !enabled && bound) {
            FilledTonalButton({ if (checking) model.pause() else model.startCheck() }, enabled = screen.ready) {
                Text(str(if (checking) R.string.stop_check else R.string.check_only))
            }
        }
    }
    if (!enabled && !checking) {
        if (incoming) BindingPanel(screen, incoming = true)
        Panel(str(R.string.sim_selection)) {
            if (incoming) Choice(str(R.string.all_sims), selection == ANY_SIM, editable) { selected = ANY_SIM }
            val cards = device.sims
            if (!cards.isNullOrEmpty()) {
                cards.forEach { sim ->
                    val name = if (sim.id == device.defaultId) str(R.string.default_card, sim.label) else sim.label
                    Choice(name, selection == sim.id, editable) { selected = sim.id }
                }
            } else if (!incoming && usableSim(device.defaultId)) {
                Choice(str(R.string.default_card, device.simLabel(device.defaultId)), selection == device.defaultId,
                    editable) { selected = device.defaultId }
            }
            if (incoming && selection != ANY_SIM) Caption(str(R.string.rx_sim_hint))
            if (!incoming && (cards?.size ?: 0) > 1) Caption(str(R.string.tx_sim_hint))
            if (!device.phone) {
                TextButton({ screen.actions.readCards() }) { Text(str(R.string.show_cards)) }
            } else TextButton(model::refreshDevice) { Text(str(R.string.refresh_cards)) }
        }
    }
    ProtectionPanel(screen, incoming, selection)
    if (incoming) {
        if (enabled) BindingPanel(screen, incoming = true)
        TemplatePanel(screen, Template.INCOMING, rx.template, screen.ready)
    } else {
        Panel(str(R.string.command)) {
            Caption(str(R.string.command_note))
            CommandSample(false)
            SwitchLine(str(R.string.quick_command), plan.quickCommand, editable, model::quick)
            if (enabled || checking) {
                Caption(str(if (checking) R.string.stop_check_before_edit else R.string.pause_before_edit))
            }
            AnimatedVisibility(plan.quickCommand) { CommandSample(true) }
        }
        TemplatePanel(screen, Template.OUTGOING, plan.outgoing, editable)
        Panel(str(R.string.reply_language)) {
            ReplyLanguage.entries.forEach { language ->
                Choice(str(language.label), plan.replyLanguage == language, screen.ready) { model.language(language) }
            }
        }
        TemplatePanel(screen, Template.RECEIPT, plan.receipt, screen.ready)
    }
    if (confirm && incoming && enabled) {
        StopInbox(screen) { confirm = false }
    } else if (confirm) {
        val target = if (incoming) rx.binding else plan.binding
        val summary = str(R.string.confirm_target, target?.label.orEmpty(), target?.privateId.orEmpty(), label)
        val action = if (incoming) R.string.enable_receive else R.string.enable_send
        val note = if (incoming) str(if (rx.sensitive) R.string.sensitive_on else R.string.sensitive_off) +
            "\n\n" + str(R.string.rx_consent) else str(R.string.enable_explanation)
        Confirm(str(action), summary + "\n\n" + note, { confirm = false }) {
            screen.actions.enable(incoming, selection)
        }
    }
}

@Composable
internal fun Choice(title: String, chosen: Boolean, enabled: Boolean, select: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(MaterialTheme.shapes.small)
        .selectable(chosen, enabled, Role.RadioButton, onClick = select),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        RadioButton(chosen, onClick = null, enabled = enabled)
        Text(title, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
internal fun SwitchLine(title: String, checked: Boolean, enabled: Boolean = true, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(MaterialTheme.shapes.small)
        .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        Switch(checked, onCheckedChange = null, enabled = enabled)
    }
}

@Suppress("DEPRECATION")
@Composable
internal fun CommandSample(quick: Boolean) {
    val clipboard = LocalClipboardManager.current
    val sample = str(if (quick) R.string.quick_sample else R.string.command_sample)
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(2000); copied = false } }
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 14.dp)) {
            SelectionContainer { Text(sample, style = MaterialTheme.typography.bodyMedium) }
            TextButton({ clipboard.setText(AnnotatedString(sample)); copied = true }, Modifier.align(Alignment.End)) {
                AnimatedContent(copied, label = "clipboard") {
                    Text(str(if (it) R.string.copied else R.string.copy_command))
                }
            }
        }
    }
}

@Composable
internal fun BindingPanel(screen: Screen, incoming: Boolean) {
    val (model, plan) = screen
    val binding = if (incoming) plan.receive.binding else plan.binding
    val custom = incoming && plan.receive.separate
    val editable = plan.canEditBinding(incoming)
    var editing by remember { mutableStateOf(false) }
    var forget by remember { mutableStateOf(false) }
    val removeLabel = str(if (custom) R.string.use_shared else R.string.unbind)
    Panel(str(if (incoming) R.string.receive_bot else R.string.main_bot)) {
        Tile(Symbols.bot, binding?.label ?: str(R.string.unbound),
            binding?.let { str(R.string.bound_owner, it.privateId) } ?: str(R.string.binding_description))
        if (incoming && binding != null) Caption(str(if (custom) R.string.in_custom else R.string.in_shared))
        if (editable) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val label = str(when {
                    incoming && !custom -> R.string.separate_bot
                    binding == null -> R.string.bind_bot
                    else -> R.string.change_binding
                })
                FilledTonalButton({ model.dismissFeedback(); editing = true }, enabled = screen.ready) { Text(label) }
                if (custom || (!incoming && binding != null)) {
                    TextButton({ forget = true }, enabled = screen.ready) { Text(removeLabel) }
                }
            }
        } else if (!incoming) Caption(str(R.string.binding_locked))
    }
    if (editing) BindingDialog(screen, incoming) { editing = false }
    if (forget) Confirm(removeLabel, str(R.string.remove_warning), { forget = false }) { model.forget(incoming) }
}

@Composable
private fun BindingDialog(screen: Screen, incoming: Boolean, dismiss: () -> Unit) {
    var token by remember { mutableStateOf("") }
    var owner by remember { mutableStateOf("") }
    var auto by remember { mutableStateOf(true) }
    var code by remember { mutableStateOf(BindingCode()) }
    var expired by remember(code) { mutableStateOf(false) }
    LaunchedEffect(code) {
        delay(code.remainingMillis())
        expired = true
    }
    val feedback = screen.operation.feedback
    LaunchedEffect(feedback) { if (feedback?.message == R.string.binding_saved) dismiss() }
    AlertDialog(onDismissRequest = { if (screen.ready) dismiss() },
        title = { Text(str(if (incoming) R.string.separate_bot else R.string.bind_bot)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()).animateContentSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Caption(str(R.string.binding_description))
                OutlinedTextField(token, { if (it.length <= 96) token = it.trim() }, Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium, label = { Text(str(R.string.token)) }, enabled = screen.ready, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                if (auto) {
                    if (expired) Caption(str(R.string.code_expired), error = true)
                    else {
                        Caption(str(R.string.code_step))
                        SelectionContainer { Text("/bind ${code.value}", style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.primary) }
                    }
                    TextButton({
                        screen.model.dismissFeedback()
                        code = BindingCode()
                    }, enabled = screen.ready) { Text(str(R.string.refresh_code)) }
                } else {
                    OutlinedTextField(owner, { if (it.length <= 16) owner = it.trim() }, Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.medium, label = { Text(str(R.string.owner_id)) }, enabled = screen.ready, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                }
                TextButton({ screen.model.dismissFeedback(); auto = !auto }, enabled = screen.ready) {
                    Text(str(if (auto) R.string.enter_id else R.string.use_code))
                }
                feedback?.takeUnless { auto && expired }?.let { Caption(str(it.message), error = it.error) }
            }
        },
        confirmButton = {
            TextButton({ screen.model.bind(token, owner, incoming, code.takeIf { auto }) },
                enabled = screen.ready && token.isNotBlank() && (if (auto) !expired else owner.isNotBlank())) {
                Text(str(R.string.verify_binding))
            }
        },
        dismissButton = { TextButton(dismiss, enabled = screen.ready) { Text(str(android.R.string.cancel)) } })
}
