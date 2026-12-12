package local.s20.smsdispatch

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.DateFormat
import java.util.Date

class MainActivity : ComponentActivity() {
    private val model by lazy { ViewModelProvider(this)[GatewayViewModel::class.java] }
    private var smsGranted by mutableStateOf(false)
    private var notificationsGranted by mutableStateOf(false)
    private val enablePermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refreshPermissions()
        model.enableSending()
    }
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        refreshPermissions()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.decorView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        setContent {
            val dark = isSystemInDarkTheme()
            val colors = if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
            MaterialTheme(colorScheme = colors) {
                val profile by model.profile.collectAsStateWithLifecycle()
                val status by model.status.collectAsStateWithLifecycle()
                val operation by model.operation.collectAsStateWithLifecycle()
                GatewayScreen(profile, status, operation, model, smsGranted, notificationsGranted,
                    requestEnable = ::requestEnable,
                    requestNotification = {
                        if (Build.VERSION.SDK_INT >= 33) {
                            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    },
                    openBatterySettings = { openSettings(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS) },
                    openAppSettings = { openSettings(Settings.ACTION_APPLICATION_DETAILS_SETTINGS) })
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPermissions()
        model.onVisible()
    }

    private fun refreshPermissions() {
        smsGranted = gateway.canSendSms()
        notificationsGranted = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestEnable() {
        val missing = buildList {
            if (!smsGranted) add(Manifest.permission.SEND_SMS)
            if (Build.VERSION.SDK_INT >= 33 && !notificationsGranted) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (missing.isEmpty()) model.enableSending() else enablePermissions.launch(missing.toTypedArray())
    }

    private fun openSettings(action: String) {
        val intent = Intent(action)
        if (action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS) {
            intent.data = android.net.Uri.fromParts("package", packageName, null)
        }
        try {
            startActivity(intent)
        } catch (_: android.content.ActivityNotFoundException) {
            model.showError(R.string.settings_unavailable)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GatewayScreen(
    profile: ProfileState,
    status: ListenerStatus,
    operation: ScreenOperation,
    model: GatewayViewModel,
    smsGranted: Boolean,
    notificationsGranted: Boolean,
    requestEnable: () -> Unit,
    requestNotification: () -> Unit,
    openBatterySettings: () -> Unit,
    openAppSettings: () -> Unit,
) {
    var editing by remember { mutableStateOf(!profile.hasBinding) }
    var confirming by remember { mutableStateOf(false) }
    LaunchedEffect(operation.savedBindings) {
        if (operation.savedBindings > 0) editing = false
    }
    val enabled = !operation.busy

    Scaffold(topBar = {
        TopAppBar(title = {
            Text(stringResource(R.string.app_bar), modifier = Modifier.semantics { heading() })
        })
    }) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).imePadding(), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 600.dp).fillMaxWidth()
                    .verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                ListenerCard(profile, status, smsGranted)
                if (profile.hasBinding) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (profile.mode == ListenMode.SEND) {
                            Button(onClick = model::pause, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.pause))
                            }
                            OutlinedButton(onClick = model::startCheck, enabled = enabled,
                                modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.check_only))
                            }
                            if (!smsGranted) {
                                TextButton(onClick = openAppSettings) { Text(stringResource(R.string.permissions)) }
                            }
                        } else {
                            Button(onClick = { confirming = true }, enabled = enabled && !editing,
                                modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.enable_send))
                            }
                            OutlinedButton(onClick = {
                                if (profile.mode == ListenMode.CHECK) model.pause() else model.startCheck()
                            }, enabled = enabled && !editing, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(if (profile.mode == ListenMode.CHECK)
                                    R.string.stop_check else R.string.check_only))
                            }
                        }
                    }
                }
                Section {
                    SectionTitle(stringResource(if (profile.hasBinding) R.string.bot_bound else R.string.bot_unbound))
                    if (profile.mode == ListenMode.PAUSED && editing) {
                        BindingForm(enabled, model::bind)
                        if (profile.hasBinding) {
                            TextButton(onClick = { editing = false }, enabled = enabled) {
                                Text(stringResource(android.R.string.cancel))
                            }
                        }
                    } else if (profile.mode == ListenMode.PAUSED) {
                        OutlinedButton(onClick = { editing = true }, enabled = enabled) {
                            Text(stringResource(R.string.change_binding))
                        }
                    }
                }
                operation.feedback?.let { feedback ->
                    val message = feedback.count?.let { stringResource(feedback.message, it) }
                        ?: stringResource(feedback.message)
                    Text(message, style = MaterialTheme.typography.bodyMedium,
                        color = if (feedback.error) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
                Section {
                    SectionTitle(stringResource(R.string.support))
                    Text(stringResource(R.string.support_description), style = MaterialTheme.typography.bodyMedium)
                    OutlinedButton(onClick = model::selfCheck, enabled = enabled) {
                        Text(stringResource(R.string.self_check))
                    }
                    if (!notificationsGranted) {
                        TextButton(onClick = requestNotification) { Text(stringResource(R.string.notifications)) }
                    }
                    TextButton(onClick = openBatterySettings) { Text(stringResource(R.string.battery_settings)) }
                }
            }
        }
    }

    if (confirming) {
        AlertDialog(onDismissRequest = { confirming = false },
            title = { Text(stringResource(R.string.enable_send)) },
            text = { Text(stringResource(R.string.enable_explanation)) },
            confirmButton = {
                TextButton(onClick = {
                    confirming = false
                    requestEnable()
                }) { Text(stringResource(R.string.enable_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { confirming = false }) { Text(stringResource(android.R.string.cancel)) }
            })
    }
}

@Composable
private fun ListenerCard(profile: ProfileState, status: ListenerStatus, smsGranted: Boolean) {
    val mode = when (profile.mode) {
        ListenMode.SEND -> R.string.mode_send
        ListenMode.CHECK -> R.string.mode_check
        ListenMode.PAUSED -> R.string.mode_pause
    }
    val message = when {
        profile.mode == ListenMode.PAUSED -> profile.pauseReason
        profile.mode == ListenMode.SEND && !smsGranted -> GatewayMessage.MISSING_PERMISSION
        else -> status.message
    }
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(
        containerColor = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    )) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(mode), style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.semantics { heading() })
            message?.let {
                Text(stringResource(it.text), style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
            if (profile.mode == ListenMode.CHECK) {
                Text(stringResource(R.string.check_description), style = MaterialTheme.typography.bodyMedium)
            }
            if (profile.mode == ListenMode.SEND && status.receiptProblem) {
                Text(stringResource(R.string.receipt_pending), style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
            if (status.lastSuccess > 0 && profile.hasBinding) {
                val locale = LocalConfiguration.current.locales[0]
                val time = remember(status.lastSuccess, locale) {
                    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM, locale)
                        .format(Date(status.lastSuccess))
                }
                Text(stringResource(R.string.last_success, time), style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun BindingForm(enabled: Boolean, bind: (String, String) -> Unit) {
    var token by remember { mutableStateOf("") }
    var owner by remember { mutableStateOf("") }
    Text(stringResource(R.string.binding_description), style = MaterialTheme.typography.bodyMedium)
    OutlinedTextField(value = token, onValueChange = { if (it.length <= 96) token = it },
        modifier = Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.token)) },
        enabled = enabled, singleLine = true, visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
    OutlinedTextField(value = owner, onValueChange = { if (it.length <= 16) owner = it },
        modifier = Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.owner_id)) },
        enabled = enabled, singleLine = true, visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
    Button(onClick = { bind(token, owner) }, enabled = enabled && token.isNotBlank() && owner.isNotBlank(),
        modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.verify_binding))
    }
}

@Composable
private fun Section(content: @Composable ColumnScope.() -> Unit) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
    )) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
}
