package local.s20.smsdispatch

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource as str
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun MonitoringPanel(screen: Screen) {
    val (model, plan) = screen
    val enabled = screen.ready && plan.hasBinding
    var editing by remember { mutableStateOf(false) }
    Panel(str(R.string.monitor)) {
        SwitchLine(str(R.string.monitor_status), plan.remoteStatus, enabled) {
            model.monitoring(it, plan.recoveryNotice)
        }
        SwitchLine(str(R.string.monitor_notice), plan.recoveryNotice, enabled) {
            model.monitoring(plan.remoteStatus, it)
        }
        if (!plan.hasBinding) Caption(str(R.string.bind_hint))
        else if (plan.recoveryNotice || (plan.remoteStatus && plan.mode != ListenMode.SEND)) {
            Caption(str(R.string.monitor_help))
        }
        if (plan.hasBinding) HorizontalDivider()
        if (plan.heartbeat) {
            Text(str(R.string.heartbeat_title), style = MaterialTheme.typography.titleMedium)
            val state by model.pulse.collectAsStateWithLifecycle()
            Caption(if (state.last > 0) str(R.string.heartbeat_latest, formatTime(state.last))
                else str(R.string.heartbeat_wait))
            if (state.failed) Caption(str(R.string.heartbeat_failed), error = true)
            TextButton({ model.heartbeat(null) }, enabled = screen.ready) { Text(str(R.string.heartbeat_remove)) }
        } else if (plan.hasBinding) {
            TextButton({ editing = true }, enabled = enabled) { Text(str(R.string.heartbeat_add)) }
        }
    }
    if (editing) {
        var url by remember { mutableStateOf("") }
        val valid = Heartbeat.valid(url)
        AlertDialog(onDismissRequest = { editing = false }, title = { Text(str(R.string.heartbeat_add)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Caption(str(R.string.heartbeat_details))
                    Caption(str(R.string.heartbeat_warn))
                    OutlinedTextField(url, { url = it.trim() }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text(str(R.string.heartbeat_url)) },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                    if (url.isNotBlank() && !valid) Caption(str(R.string.heartbeat_invalid), error = true)
                }
            }, confirmButton = {
                Button({ model.heartbeat(url); editing = false }, enabled = enabled && valid) {
                    Text(str(R.string.save))
                }
            }, dismissButton = {
                TextButton({ editing = false }) { Text(str(android.R.string.cancel)) }
            })
    }
}
