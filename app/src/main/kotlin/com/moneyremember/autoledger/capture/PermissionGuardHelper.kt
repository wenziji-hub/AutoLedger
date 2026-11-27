package com.moneyremember.autoledger.capture

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

data class CaptureHealthStatus(
    val accessibilityEnabled: Boolean,
    val accessibilityLiveConnected: Boolean,
    val accessibilityCanTakeScreenshot: Boolean = true,
    val notificationListenerEnabled: Boolean,
    val notificationLiveConnected: Boolean,
    val overlayPermissionGranted: Boolean,
    val smsPermissionGranted: Boolean,
    val batteryOptimizationIgnored: Boolean,
    val postNotificationGranted: Boolean,
    val oemTip: String
) {
    /** True when system toggle says ON but ROM killed the service binder (zombie state). */
    val isAccessibilityZombie: Boolean
        get() = accessibilityEnabled && !accessibilityLiveConnected

    val needsAccessibilityReenableForScreenshot: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            accessibilityLiveConnected &&
            !accessibilityCanTakeScreenshot

    val isNotificationZombie: Boolean
        get() = notificationListenerEnabled && !notificationLiveConnected

    val coreScorePercent: Int
        get() {
            var score = 0
            if (accessibilityLiveConnected) score += 35 else if (accessibilityEnabled) score += 15
            if (notificationLiveConnected) score += 30 else if (notificationListenerEnabled) score += 15
            if (overlayPermissionGranted) score += 15
            if (batteryOptimizationIgnored) score += 10
            if (smsPermissionGranted) score += 10
            return score
        }

    val isFullProtectionActive: Boolean
        get() = accessibilityLiveConnected && notificationLiveConnected && overlayPermissionGranted
}

object PermissionGuardHelper {

    fun checkHealth(context: Context): CaptureHealthStatus {
        val a11ySetting = isAccessibilitySettingOn(context)
        val a11yLive = AutoLedgerAccessibilityService.isConnected.value
        val a11yScreenshot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            !a11yLive || AutoLedgerAccessibilityService.canTakeScreenshot.value
        } else {
            true
        }
        val notifSetting = isNotificationSettingOn(context)
        val notifLive = PaymentNotificationListenerService.isConnected.value

        return CaptureHealthStatus(
            accessibilityEnabled = a11ySetting || a11yLive,
            accessibilityLiveConnected = a11yLive,
            accessibilityCanTakeScreenshot = a11yScreenshot,
            notificationListenerEnabled = notifSetting || notifLive,
            notificationLiveConnected = notifLive,
            overlayPermissionGranted = Settings.canDrawOverlays(context),
            smsPermissionGranted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECEIVE_SMS
            ) == PackageManager.PERMISSION_GRANTED,
            batteryOptimizationIgnored = isIgnoringBatteryOptimizations(context),
            postNotificationGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
            } else {
                true
            },
            oemTip = detectOemKeepAliveTip()
        )
    }

    private fun isAccessibilitySettingOn(context: Context): Boolean {
        val enabledServices = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val target = "${context.packageName}/${AutoLedgerAccessibilityService::class.java.name}"
        val shortTarget = "${context.packageName}/.capture.AutoLedgerAccessibilityService"
        return enabledServices.contains(target, ignoreCase = true) ||
            enabledServices.contains(shortTarget, ignoreCase = true)
    }

    private fun isNotificationSettingOn(context: Context): Boolean {
        return NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun openAccessibilitySettings(context: Context) {
        context.startActivity(
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    fun openNotificationListenerSettings(context: Context) {
        context.startActivity(
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    fun openOverlaySettings(context: Context) {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    fun requestIgnoreBatteryOptimizations(context: Context) {
        val intent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }.onFailure {
            context.startActivity(
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    /**
     * Deep-links directly to Chinese OEM Auto-Start / Background Management settings,
     * falling back cleanly to the app's System Details page.
     */
    fun openOemAutoStartSettings(context: Context) {
        val candidates = listOf(
            // Xiaomi / Redmi / HyperOS
            ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            // Huawei / Honor
            ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"),
            ComponentName("com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            // OPPO / OnePlus / Realme (ColorOS)
            ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
            ComponentName("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity"),
            ComponentName("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"),
            // vivo / iQOO (OriginOS)
            ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"),
            ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
            // Meizu
            ComponentName("com.meizu.safe", "com.meizu.safe.security.SHOW_APPSEC")
        )

        for (cn in candidates) {
            val intent = Intent().apply {
                component = cn
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY) != null) {
                if (runCatching { context.startActivity(intent) }.isSuccess) return
            }
        }

        // Universal fallback: App Details page (where users set Battery -> Unrestricted & Auto-start)
        val fallback = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(fallback)
    }

    private fun detectOemKeepAliveTip(): String {
        val brand = "${Build.MANUFACTURER} ${Build.BRAND}".lowercase()
        return when {
            brand.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco") ->
                "小米/HyperOS 防清后台必做：1) 开启下方「隐藏最近任务卡片」；2) 点上方「开启自启动」允许自启动；3) 省电策略选「无限制」。"
            brand.contains("huawei") || brand.contains("honor") ->
                "华为/荣耀防清后台必做：1) 开启「隐藏最近任务卡片」；2) 点「开启自启动」→ 关闭自动管理，手动全开「允许自启动、允许关联启动、允许后台活动」。"
            brand.contains("oppo") || brand.contains("oneplus") || brand.contains("realme") ->
                "OPPO/一加/真我防清后台必做：1) 开启「隐藏最近任务卡片」；2) 应用详情 → 耗电管理 → 开启「允许完全后台行为」与「允许自启动」。"
            brand.contains("vivo") || brand.contains("iqoo") ->
                "vivo/iQOO 防清后台必做：1) 开启「隐藏最近任务卡片」；2) 点「开启自启动」允许后台高耗电与自启动。"
            brand.contains("samsung") ->
                "三星防清后台必做：1) 开启「隐藏最近任务卡片」；2) 电池 → 后台使用限制 → 将「自动记账」加入「永不休眠」。"
            else ->
                "防清后台建议：开启「隐藏最近任务卡片」+「自启动」+「忽略电池优化」，一键清理后台时将跳过本应用，无障碍永不掉线。"
        }
    }
}
