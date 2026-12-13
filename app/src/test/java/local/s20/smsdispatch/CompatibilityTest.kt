package local.s20.smsdispatch

import android.content.Context
import android.os.BatteryManager
import android.os.PowerManager
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23, 28, 36])
class CompatibilityTest {
    @Test
    fun deadlineNeedsExternalPowerAndRespectsPause() {
        val app = RuntimeEnvironment.getApplication().gateway
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        try {
            val manager = WorkManager.getInstance(app)
            fun active() = manager.getWorkInfosForUniqueWork(GatewayApp.DEADLINE).get().count { !it.state.isFinished }
            val battery = shadowOf(checkNotNull(app.getSystemService(BatteryManager::class.java)))
            shadowOf(checkNotNull(app.getSystemService(PowerManager::class.java))).turnScreenOn(false)
            app.getSharedPreferences("sender_profile", Context.MODE_PRIVATE).edit()
                .putString("sealed_token", "test-only").putLong("armed_at", 1).putInt("sim", 7).commit()
            battery.setIsCharging(false)
            app.watchScreenOff()
            assertEquals(0, active())
            battery.setIsCharging(true)
            app.watchScreenOff()
            app.watchScreenOff()
            assertEquals(1, active())
            assertTrue(app.profiles.pause())
            app.scheduleRecovery()
            assertEquals(0, active())
        } finally {
            WorkManagerTestInitHelper.closeWorkDatabase()
        }
    }

    @Test
    fun launchWithNoBindingAndSelectAnExplicitSim() {
        WorkManagerTestInitHelper.initializeTestWorkManager(RuntimeEnvironment.getApplication())
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            val app = activity.gateway
            DeviceState.read(app)
            assertTrue(activity.window.decorView.isShown)
            assertFalse(app.profiles.current.hasBinding)
            assertFalse(app.profiles.current.receive.enabled)
            assertFalse(app.status.value.running)
            assertEquals(7, app.smsFor(7).subscriptionId)
        } finally {
            controller.pause().stop().destroy()
            WorkManagerTestInitHelper.closeWorkDatabase()
        }
    }
}
