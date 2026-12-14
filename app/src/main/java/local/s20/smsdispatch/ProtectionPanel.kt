package local.s20.smsdispatch

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource as str
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

@Composable
internal fun ProtectionPanel(screen: Screen, incoming: Boolean, sim: Int) {
    val plan = screen.plan
    val rx = plan.receive
    val rules = if (incoming) rx.rules else plan.sendRules
    var edit by rememberSaveable { mutableStateOf(false) }
    var confirm by rememberSaveable(plan.generation) { mutableStateOf(false) }
    val usage by produceState<Usage?>(null, incoming, sim, rules) {
        while (true) {
            value = screen.model.usage(incoming, sim)
            delay(10_000)
        }
    }
    val unlimited = str(R.string.limit_unset)
    fun limit(n: Int) = if (n == 0) unlimited else n.toString()
    Panel {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(str(R.string.protection), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            TextButton({
                screen.model.dismissFeedback()
                edit = true
            }, Modifier.testTag("limits_$incoming"), enabled = screen.ready) { Text(str(R.string.edit)) }
        }
        if (incoming) {
            SwitchLine(str(R.string.sensitive_switch), rx.sensitive, screen.ready && rx.binding != null) {
                if (it) confirm = true else screen.model.sensitive(false)
            }
        }
        HorizontalDivider()
        val today = usage
        if (today == null) {
            Caption(str(R.string.usage_unknown))
        } else {
            val count = when {
                rules.priceFen > 0 -> str(R.string.usage, today.count, limit(rules.daily),
                    today.count.toLong() * rules.priceFen, limit(rules.budgetFen))
                rules.daily > 0 -> str(R.string.usage_no_price, today.count, limit(rules.daily))
                else -> str(R.string.usage_plain, today.count)
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(count, Modifier.padding(end = 8.dp), style = MaterialTheme.typography.bodyMedium)
                Caption(if (rules.listedOnly) str(R.string.list_count, rules.numbers.size) else str(R.string.list_off),
                    error = rules.listedOnly && rules.numbers.isEmpty())
            }
            if (rules.daily > 0) LinearProgressIndicator(
                progress = { (today.count.toFloat() / rules.daily).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth())
            if (rules.perSim > 0) Caption(if (usableSim(sim)) str(R.string.usage_sim, today.simCount, limit(rules.perSim))
                else str(R.string.sim_limit) + " · " + rules.perSim)
            val warning = when (rules.block(today)) {
                Limit.DAILY -> R.string.usage_reached
                Limit.SIM -> R.string.usage_sim_reached.takeIf { usableSim(sim) }
                Limit.COST -> R.string.usage_budget_reached
                null -> null
            }
            warning?.let { Caption(str(it), error = true) }
        }
    }
    if (confirm && rx.binding != null) Confirm(str(R.string.sensitive_switch),
        str(R.string.sensitive_warning, rx.binding.label, rx.binding.privateId), { confirm = false }) {
        screen.model.sensitive(true)
    }
    if (edit) RulesDialog(screen, incoming, rules) {
        screen.model.clearNumberDraft(incoming)
        edit = false
    }
}

@Composable
private fun RulesDialog(screen: Screen, incoming: Boolean, rules: TrafficRules, close: () -> Unit) {
    fun display(value: Int) = if (value > 0) value.toString() else ""
    var listed by rememberSaveable { mutableStateOf(rules.listedOnly) }
    // Keep editable telephone numbers out of the saved instance state.
    var numbers by remember { mutableStateOf(screen.model.numberDraft(incoming, rules)) }
    var daily by rememberSaveable { mutableStateOf(display(rules.daily)) }
    var perSim by rememberSaveable { mutableStateOf(display(rules.perSim)) }
    var price by rememberSaveable { mutableStateOf(display(rules.priceFen)) }
    var budget by rememberSaveable { mutableStateOf(display(rules.budgetFen)) }
    val entries = remember(numbers) { parseAllowlist(numbers) }
    val candidate = TrafficRules(listed, entries, daily.toIntOrNull() ?: 0, perSim.toIntOrNull() ?: 0,
        price.toIntOrNull() ?: 0, budget.toIntOrNull() ?: 0)
    val valid = candidate.valid(incoming)
    val feedback = screen.operation.feedback
    LaunchedEffect(feedback) {
        if (feedback?.message == R.string.rules_saved) close()
    }
    AlertDialog(onDismissRequest = { if (screen.ready) close() }, title = { Text(str(R.string.protection)) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SwitchLine(str(if (incoming) R.string.rx_list else R.string.tx_list), listed, screen.ready) { listed = it }
            if (listed || numbers.isNotEmpty()) {
                OutlinedTextField(numbers, {
                    if (it.length <= 6400) {
                        numbers = it
                        screen.model.setNumberDraft(incoming, it)
                    }
                }, Modifier.fillMaxWidth().testTag("numbers"), enabled = screen.ready,
                    isError = listed && entries.isEmpty(),
                    minLines = 2, maxLines = 5, label = { Text(str(R.string.numbers)) },
                    keyboardOptions = KeyboardOptions(keyboardType = if (incoming) KeyboardType.Text else KeyboardType.Phone))
                Caption(str(if (incoming) R.string.numbers_rx else R.string.numbers_tx))
                if (listed && entries.isEmpty()) Caption(str(R.string.list_required), error = true)
            }
            HorizontalDivider()
            Caption(str(if (incoming) R.string.rx_count_help else R.string.tx_count_help))
            NumberField(R.string.daily_limit, daily) { daily = it }
            NumberField(R.string.sim_limit, perSim) { perSim = it }
            Caption(str(R.string.cost_help))
            NumberField(R.string.price_fen, price) { price = it }
            NumberField(R.string.budget_fen, budget, 8) { budget = it }
            if (candidate.budgetFen > 0 && candidate.priceFen == 0) Caption(str(R.string.price_required), error = true)
            else if (!valid && entries.isNotEmpty()) Caption(str(R.string.limits_invalid), error = true)
            if (feedback?.error == true) Caption(str(feedback.message), error = true)
        }
    }, confirmButton = {
        Button({ screen.model.rules(incoming, candidate) },
            enabled = screen.ready && valid && candidate != rules) { Text(str(R.string.save)) }
    }, dismissButton = { TextButton(close, enabled = screen.ready) { Text(str(android.R.string.cancel)) } })
}

@Composable
private fun NumberField(label: Int, value: String, length: Int = 6, change: (String) -> Unit) {
    OutlinedTextField(value, { input -> if (input.length <= length && input.all { it in '0'..'9' }) change(input) },
        Modifier.fillMaxWidth(), label = { Text(str(label)) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
}
