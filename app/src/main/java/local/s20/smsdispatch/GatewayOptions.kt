package local.s20.smsdispatch

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.app.NotificationManagerCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal const val ANY_SIM = -1
internal fun usableSim(id: Int) = id in 0 until Int.MAX_VALUE

internal fun slotFor(id: Int): Int = if (Build.VERSION.SDK_INT >= 29 && usableSim(id)) {
    runCatching { SubscriptionManager.getSlotIndex(id) }.getOrDefault(ANY_SIM).takeIf(::usableSim) ?: ANY_SIM
} else ANY_SIM

internal data class Sim(val id: Int, val slot: Int, val carrier: String) {
    val label: String get() = listOf("SIM ${slot + 1}", carrier).filter { it.isNotBlank() }.joinToString(" · ")
}

@Suppress("DEPRECATION")
internal fun Context.granted(permission: String): Boolean {
    if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) return false
    if (permission != Manifest.permission.SEND_SMS && permission != Manifest.permission.RECEIVE_SMS) return true
    // A vendor may deny the operation independently of the Android permission group.
    val op = AppOpsManager.permissionToOp(permission) ?: return true
    val manager = getSystemService(AppOpsManager::class.java) ?: return true
    val mode = runCatching {
        if (Build.VERSION.SDK_INT >= 29) manager.unsafeCheckOpNoThrow(op, applicationInfo.uid, packageName)
        else manager.checkOpNoThrow(op, applicationInfo.uid, packageName)
    }.getOrNull()
    return mode != AppOpsManager.MODE_IGNORED && mode != AppOpsManager.MODE_ERRORED
}

@SuppressLint("MissingPermission")
internal fun Context.activeSims(): List<Sim>? {
    if (!granted(Manifest.permission.READ_PHONE_STATE)) return null
    return runCatching {
        getSystemService(SubscriptionManager::class.java)?.activeSubscriptionInfoList
            ?.filter { usableSim(it.subscriptionId) && it.simSlotIndex >= 0 }
            ?.map { Sim(it.subscriptionId, it.simSlotIndex, it.carrierName?.toString().orEmpty()) }
            ?.sortedBy { it.slot }
    }.getOrNull()
}

@Suppress("DEPRECATION")
internal fun defaultSmsSim(): Int = runCatching {
    if (Build.VERSION.SDK_INT >= 24) SubscriptionManager.getDefaultSmsSubscriptionId()
    else SmsManager.getDefault().subscriptionId
}.getOrDefault(ANY_SIM).takeIf(::usableSim) ?: ANY_SIM

@Suppress("DEPRECATION")
internal fun Context.smsFor(id: Int): SmsManager {
    require(usableSim(id))
    return if (Build.VERSION.SDK_INT >= 31) {
        checkNotNull(getSystemService(SmsManager::class.java)).createForSubscriptionId(id)
    } else SmsManager.getSmsManagerForSubscriptionId(id)
}

@Suppress("DEPRECATION")
internal fun Context.smsCapable(): Boolean = runCatching {
    getSystemService(TelephonyManager::class.java)?.isSmsCapable == true
}.getOrDefault(false)

internal data class DeviceState(
    val sms: Boolean, val send: Boolean, val receive: Boolean, val phone: Boolean,
    val notifications: Boolean, val unrestricted: Boolean, val defaultId: Int, val sims: List<Sim>?,
    val restricted: Boolean = false,
) {
    fun simLabel(id: Int) = sims?.find { it.id == id }?.label
        ?: slotFor(id).takeIf(::usableSim)?.let { "SIM ${it + 1}" } ?: "SIM · #$id"

    fun canUse(id: Int, incoming: Boolean) = when {
        incoming && id == ANY_SIM -> true
        !usableSim(id) -> false
        sims != null -> sims.any { it.id == id }
        else -> !incoming && id == defaultId
    }

    companion object {
        fun read(context: Context) = with(context) {
            DeviceState(smsCapable(), granted(Manifest.permission.SEND_SMS),
                granted(Manifest.permission.RECEIVE_SMS), granted(Manifest.permission.READ_PHONE_STATE),
                NotificationManagerCompat.from(this).areNotificationsEnabled(),
                getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName) == true,
                defaultSmsSim(), activeSims(), Build.VERSION.SDK_INT >= 28 &&
                    getSystemService(ActivityManager::class.java)?.isBackgroundRestricted == true)
        }
    }
}

internal enum class ThemeChoice { SYSTEM, LIGHT, DARK }

internal const val DETAILED_SMS = "SMS Inbox\nFrom: {发件人}\nSent: {完整时间}\nSIM: {订阅ID}\nPart: {分段}\n\n{正文}"

internal enum class Template(val initial: String, private val required: String, vararg val fields: String) {
    INCOMING("{SIM} · {发件人}\n{时间}\n\n{正文}", "{正文}",
        "{发件人}", "{SIM}", "{时间}", "{正文}", "{订阅ID}", "{完整时间}", "{分段}"),
    OUTGOING("{正文}", "{正文}", "{正文}"),
    RECEIPT("{结果}\n{时间}", "{结果}", "{结果}", "{时间}");

    fun valid(pattern: String) = pattern.length <= 500 && '\u0000' !in pattern &&
        pattern.indexOf(required) >= 0 && pattern.indexOf(required) == pattern.lastIndexOf(required) &&
        placeholder.replace(pattern) { if (it.value in fields) "" else it.value }.none { it == '{' || it == '}' }

    // Never interpret placeholders in an SMS or sender name as a second template.
    fun render(pattern: String, body: String, sender: String = "", sim: String = "",
               at: Long = System.currentTimeMillis(), subscription: Int = ANY_SIM, part: Int = 1): String =
        placeholder.replace(pattern) {
            when (it.value) {
                "{正文}", "{结果}" -> body
                "{发件人}" -> sender
                "{SIM}" -> sim
                "{时间}" -> formatTime(at)
                "{完整时间}" -> SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date(at))
                "{订阅ID}" -> subscription.takeIf(::usableSim)?.toString() ?: "—"
                "{分段}" -> part.toString()
                else -> it.value
            }
        }

    private companion object {
        val placeholder = Regex("""\{[^{}]+\}""")
    }
}

internal fun formatTime(at: Long): String =
    SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date(at))
