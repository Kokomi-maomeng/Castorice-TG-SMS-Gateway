package local.s20.smsdispatch

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.lifecycle.ViewModelProvider
import androidx.work.testing.WorkManagerTestInitHelper
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 36], qualifiers = "zh-rCN-w320dp-h640dp")
class GatewayPanelTest {
    private val ui = createAndroidComposeRule<MainActivity>()
    @get:Rule val chain: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() = WorkManagerTestInitHelper.initializeTestWorkManager(RuntimeEnvironment.getApplication())
        override fun after() = WorkManagerTestInitHelper.closeWorkDatabase()
    }).around(ui)

    private fun show(page: Page) {
        val activity = ui.activity
        ui.runOnIdle {
            val model = ViewModelProvider(activity)[GatewayViewModel::class.java]
            val base = model.profile.value
            val binding = Binding(1000001, 2000001, "example")
            val plan = base.copy(binding = binding, hasBinding = true,
                receive = base.receive.copy(binding = binding, session = "fixture"))
            val screen = Screen(model, plan, DeviceState(true, true, true, true, true, true, 42,
                listOf(Sim(42, 0, "Example"))), ScreenOperation(), activity, {}, {})
            activity.setContent {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.45f)) {
                    GatewayTheme(ThemeChoice.DARK) {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            if (page == Page.SETTINGS) SettingsPage(screen) else ChannelPage(screen, page == Page.INBOX)
                        }
                    }
                }
            }
        }
    }

    private fun text(id: Int) = ui.onNodeWithText(ui.activity.getString(id))

    @Test
    fun narrowInboxShowsQueueAndPrivacyControls() {
        show(Page.INBOX)
        ui.onNodeWithTag("queue_open").performScrollTo().performClick()
        text(R.string.queue_empty).assertExists()
        text(R.string.reconnect).assertDoesNotExist()
        text(android.R.string.ok).performClick()
        ui.onNodeWithTag("queue_pause").performScrollTo().assertIsDisplayed()
        text(R.string.sensitive_switch).performScrollTo().performClick()
        text(R.string.confirm).assertIsDisplayed()
        text(android.R.string.cancel).performClick()
        ui.onNodeWithTag("limits_true").performScrollTo().performClick()
        text(R.string.rx_list).performScrollTo().performClick()
        text(R.string.save).assertIsNotEnabled()
        ui.onNodeWithTag("numbers").performTextInput("Sender，Example")
        text(R.string.save).assertIsEnabled()
        text(R.string.budget_fen).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun sendLimitEditorAndReceiptLanguagesAreReachable() {
        show(Page.SEND)
        ui.onNodeWithTag("limits_false").performScrollTo().performClick()
        text(R.string.tx_list).assertExists()
        text(R.string.price_fen).performScrollTo().assertIsDisplayed()
        text(android.R.string.cancel).performClick()
        text(R.string.reply_en).performScrollTo().assertIsDisplayed()
        text(R.string.reply_zh).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun offlineMonitorNeedsAnExplicitHttpsEndpoint() {
        show(Page.SETTINGS)
        text(R.string.monitor_status).performScrollTo().assertIsDisplayed()
        text(R.string.heartbeat_details).assertDoesNotExist()
        text(R.string.heartbeat_add).performScrollTo().performClick()
        text(R.string.heartbeat_details).assertExists()
        text(R.string.save).assertIsNotEnabled()
        ui.onNode(hasSetTextAction()).performTextInput("https://example.invalid/test")
        text(R.string.save).assertIsEnabled()
        text(android.R.string.cancel).performClick()
    }
}
