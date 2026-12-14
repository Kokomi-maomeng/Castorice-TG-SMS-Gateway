package local.s20.smsdispatch

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.window.layout.FoldingFeature
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class GatewayUiTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test
    fun phoneDrawerAndAllPages() {
        layout(384, 1f, bound = true)
        rule.onNodeWithTag("page_HOME").assertIsDisplayed()
        rule.onAllNodesWithContentDescription(rule.activity.getString(R.string.help)).assertCountEquals(0)
        rule.onNodeWithTag("nav_HISTORY").assertIsNotDisplayed()
        snapshot("home")
        for (page in listOf(Page.INBOX, Page.SEND, Page.SETTINGS, Page.HELP, Page.HISTORY, Page.HOME)) {
            rule.onNodeWithTag("open_drawer").performClick()
            rule.onNodeWithTag("nav_${page.name}").assertIsDisplayed()
            if (page == Page.INBOX) snapshot("menu")
            rule.onNodeWithTag("nav_${page.name}").performClick()
            rule.onNodeWithTag("page_${page.name}").assertIsDisplayed()
            if (page != Page.HOME) snapshot(page.name)
            if (page == Page.HISTORY) {
                rule.onNodeWithTag("filter_ALERTS").performClick()
                rule.onNodeWithText(rule.activity.getString(R.string.long_gap)).assertIsDisplayed()
                rule.onNodeWithText(rule.activity.getString(R.string.rx_sent)).assertDoesNotExist()
                rule.onNodeWithTag("filter_RECEIVE").performClick()
                rule.onNodeWithText(rule.activity.getString(R.string.rx_sent)).assertIsDisplayed()
            }
        }
    }

    @Test
    fun renewCodeAndSwitchBindingMethodWithoutCredentials() {
        layout(320, 1.45f)
        fun text(id: Int) = rule.onNodeWithText(rule.activity.getString(id))
        rule.onNodeWithTag("open_drawer").performClick()
        rule.onNodeWithTag("nav_SETTINGS").performClick()
        text(R.string.bind_bot).performScrollTo().performClick()
        rule.onNodeWithText("/bind ", substring = true).performScrollTo().assertIsDisplayed()
        text(R.string.refresh_code).performScrollTo().performClick()
        text(R.string.enter_id).performScrollTo().performClick()
        rule.onNodeWithText("/bind ", substring = true).assertDoesNotExist()
        text(R.string.use_code).performScrollTo().performClick()
        text(R.string.refresh_code).performScrollTo().assertIsDisplayed()
        text(R.string.verify_binding).assertIsNotEnabled()
        text(android.R.string.cancel).performClick()
        rule.onNodeWithTag("page_SETTINGS").assertIsDisplayed()
    }

    @Test
    fun backClosesOnlyTopLayerAndEditorCanBeCancelled() {
        layout(384, 1f)
        rule.onNodeWithTag("open_drawer").performClick()
        rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.onNodeWithTag("page_HOME").assertIsDisplayed()
        rule.onNodeWithTag("nav_SEND").assertIsNotDisplayed()
        rule.onNodeWithTag("open_drawer").performClick()
        rule.onNodeWithTag("nav_HELP").performClick()
        rule.onNodeWithText(rule.activity.getString(R.string.to_inbox)).performScrollTo().performClick()
        rule.onNodeWithTag("page_INBOX").assertIsDisplayed()
        rule.onNodeWithTag("edit_INCOMING").performScrollTo().performClick()
        rule.onNodeWithTag("detail_preset").performScrollTo().performClick()
        rule.onNodeWithTag("pattern_input").assertTextContains(DETAILED_SMS)
        rule.onNodeWithTag("pattern_input").performTextInput("Device ")
        rule.onNodeWithTag("pattern_input").assertTextContains("Device " + DETAILED_SMS)
        snapshot("template")
        rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.onNodeWithText(rule.activity.getString(R.string.discard)).assertIsDisplayed()
        rule.onNodeWithText(rule.activity.getString(R.string.confirm)).performClick()
        rule.onNodeWithTag("pattern_input").assertDoesNotExist()
        rule.onNodeWithTag("page_INBOX").assertIsDisplayed()
        rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.onNodeWithTag("page_HELP").assertIsDisplayed()
        rule.onNodeWithTag("open_drawer").assertIsDisplayed()
    }

    @Test
    fun narrowLargeTextAndWideHinge() {
        layout(320, 1.45f)
        rule.onNodeWithTag("open_drawer").performClick()
        rule.onNodeWithTag("nav_SETTINGS").performClick()
        rule.onNodeWithText(rule.activity.getString(R.string.github)).performScrollTo().assertIsDisplayed()
        snapshot("narrow")
        layout(960, 1f, hinge = true)
        rule.onNodeWithTag("open_drawer").assertDoesNotExist()
        rule.onNodeWithTag("nav_HELP").performClick()
        rule.onNodeWithTag("page_HELP").assertIsDisplayed()
        snapshot("hinge")
        rule.onNodeWithText(rule.activity.getString(R.string.rx_limits)).performScrollTo().assertIsDisplayed()
    }

    private fun layout(width: Int, scale: Float, hinge: Boolean = false, bound: Boolean = false) {
        val activity = rule.activity
        rule.runOnIdle {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            val model = ViewModelProvider(activity)[GatewayViewModel::class.java]
            val initial = model.profile.value
            check(BuildConfig.DEBUG && !initial.hasBinding && !initial.receive.enabled)
            val binding = Binding(7800001, 5000000001, "preview_bot")
            val plan = if (bound) initial.copy(binding = binding, hasBinding = true, armedAt = 1, subscriptionId = 4,
                receive = initial.receive.copy(binding = binding, session = "illustration", template = DETAILED_SMS))
                else initial
            if (bound) with(activity.gateway) {
                history.clear()
                history.add(R.string.log_start, false)
                history.add(R.string.long_gap)
                history.add(R.string.log_recovery, false)
                updateStatus(GatewayMessage.ONLINE, running = true, success = true)
                history.add(R.string.rx_sent, false)
            }
            val device = DeviceState(true, true, bound, true, true, true, 4,
                listOf(Sim(4, 0, "Mobile"), Sim(5, 1, "Carrier")))
            val density = activity.resources.displayMetrics.widthPixels.toFloat() / width
            val fold = if (hinge) object : FoldingFeature {
                override val isSeparating = true
                override val orientation = FoldingFeature.Orientation.VERTICAL
                override val occlusionType = FoldingFeature.OcclusionType.FULL
                override val state = FoldingFeature.State.HALF_OPENED
                override val bounds = Rect((450 * density).toInt(), 0, (470 * density).toInt(), (780 * density).toInt())
            } else null
            activity.setContent {
                CompositionLocalProvider(LocalDensity provides Density(density, scale)) {
                    Box(Modifier.fillMaxWidth().heightIn(max = if (hinge) 780.dp else 1200.dp)) {
                        GatewayTheme(if (hinge) ThemeChoice.DARK else ThemeChoice.LIGHT) {
                            GatewayScreen(model, plan, device, ScreenOperation(), activity, fold)
                        }
                    }
                }
            }
        }
        rule.waitForIdle()
    }

    private fun snapshot(name: String) {
        if (InstrumentationRegistry.getArguments().getString("gallery") != "true") return
        // Wait for the drawer ripple and scroll effects to settle in documentation screenshots.
        android.os.SystemClock.sleep(450) // Platform ripples use real time, outside the Compose test clock.
        rule.waitForIdle()
        rule.runOnIdle {
            val root = rule.activity.window.decorView
            val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
            root.draw(Canvas(bitmap))
            File(rule.activity.filesDir, "sample-$name.png").outputStream().use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            bitmap.recycle()
        }
    }
}
