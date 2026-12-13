package local.s20.smsdispatch

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.core.net.toUri
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import kotlinx.coroutines.flow.map

internal const val PROJECT_URL = "https://github.com/Kokomi-maomeng/Castorice-TG-SMS-Gateway"

class MainActivity : ComponentActivity() {
    private val model by lazy { ViewModelProvider(this)[GatewayViewModel::class.java] }
    private var requestedSim: Int? = null
    private val sendPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        requestedSim?.let(model::enableSending)
        requestedSim = null
        model.refreshDevice()
    }
    private val receivePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        requestedSim?.let(model::enableReceiving)
        requestedSim = null
        model.refreshDevice()
    }
    private val optionalPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        model.refreshDevice()
        if (!granted) model.showError(R.string.permission_denied)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= 26) {
            window.decorView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }
        setContent {
            val layout = remember {
                WindowInfoTracker.getOrCreate(this).windowLayoutInfo(this@MainActivity).map { info ->
                    info.displayFeatures.filterIsInstance<FoldingFeature>()
                        .firstOrNull { it.isSeparating || it.occlusionType == FoldingFeature.OcclusionType.FULL }
                }
            }
            val hinge by layout.collectAsStateWithLifecycle(initialValue = null)
            val profile by model.profile.collectAsStateWithLifecycle()
            val operation by model.operation.collectAsStateWithLifecycle()
            val device by model.device.collectAsStateWithLifecycle()
            GatewayTheme(profile.theme) {
                GatewayScreen(model, profile, device, operation, this, hinge)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        model.onVisible()
    }

    internal fun enable(incoming: Boolean, sim: Int) {
        val permission = if (incoming) Manifest.permission.RECEIVE_SMS else Manifest.permission.SEND_SMS
        if (granted(permission)) {
            if (incoming) model.enableReceiving(sim) else model.enableSending(sim)
        } else {
            requestedSim = sim
            (if (incoming) receivePermission else sendPermission).launch(permission)
        }
    }

    internal fun readCards() = optionalPermission.launch(Manifest.permission.READ_PHONE_STATE)

    internal fun notifyPermission() {
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
            optionalPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else openSettings()
    }

    internal fun openSettings() = open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", packageName, null)))
    internal fun battery() = open(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    internal fun project() = open(Intent(Intent.ACTION_VIEW, PROJECT_URL.toUri()))

    private fun open(intent: Intent) {
        runCatching { startActivity(intent) }.onFailure { model.showError(R.string.settings_unavailable) }
    }
}
