package com.moneyremember.autoledger.capture

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.moneyremember.engine.guard.AccessibilityKeeperPlan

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
        openAppDetailsSettings(context)
    }

    /**
     * Opens Xiaomi / HyperOS per-app Battery Saver ("省电策略 -> 无限制") page directly,
     * falling back to the system App Details page on other brands.
     */
    fun openXiaomiBatterySaverSettings(context: Context) {
        val miuiPowerIntent = Intent().apply {
            component = ComponentName(
                "com.miui.powerkeeper",
                "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"
            )
            putExtra("package_name", context.packageName)
            putExtra("package_label", "自动记账")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (runCatching { context.startActivity(miuiPowerIntent) }.isSuccess) return
        openAppDetailsSettings(context)
    }

    fun openAppDetailsSettings(context: Context) {
        val fallback = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(fallback) }
    }

    /**
     * Ported from dsh-Go's VendorSettings (Switch.POPUP):
     * Opens Xiaomi / HyperOS per-app "其他权限" (后台弹出界面 / 锁屏显示 / 悬浮窗) directly.
     */
    fun openXiaomiOtherPermissionsSettings(context: Context) {
        val candidates = listOf(
            ComponentName("com.miui.securitycenter", "com.miui.permcenter.permissions.PermissionsEditorActivity"),
            ComponentName("com.miui.securitycenter", "com.miui.permcenter.permissions.AppPermissionsEditorActivity")
        )
        for (cn in candidates) {
            val intent = Intent().apply {
                component = cn
                putExtra("extra_pkgname", context.packageName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (runCatching { context.startActivity(intent) }.isSuccess) return
        }
        openAppDetailsSettings(context)
    }

    /**
     * Opens Xiaomi / HyperOS SecurityCenter ("手机管家") so the user can configure
     * 「设置 → 加速优化 → 锁定任务」 and 「锁屏后清理内存 → 从不」.
     */
    fun openXiaomiSecurityCenterSettings(context: Context) {
        val candidates = listOf(
            ComponentName("com.miui.securitycenter", "com.miui.optimizecenter.MainActivity"),
            ComponentName("com.miui.securitycenter", "com.miui.securityscan.MainActivity")
        )
        for (cn in candidates) {
            val intent = Intent().apply {
                component = cn
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (runCatching { context.startActivity(intent) }.isSuccess) return
        }
        val launch = context.packageManager.getLaunchIntentForPackage("com.miui.securitycenter")
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (launch != null && runCatching { context.startActivity(launch) }.isSuccess) return
        openAppDetailsSettings(context)
    }

    @Volatile
    private var keeperPlan: AccessibilityKeeperPlan? = null

    @Volatile
    private var lastNotifSecureCycleAtMillis: Long = 0L

    /**
     * When `WRITE_SECURE_SETTINGS` is held (granted once via Shizuku, persists permanently offline)
     * and NotificationListener is enabled in system settings yet detached (zombie after swipe-away),
     * cycles our entry in `enabled_notification_listeners` (350ms gap) so `NotificationManagerService`
     * cleanly re-binds without toggling PackageManager components or disturbing Accessibility.
     */
    @Synchronized
    fun tryAutoRestoreNotificationListenerIfPermitted(context: Context): Boolean {
        val appCtx = context.applicationContext
        if (PaymentNotificationListenerService.isConnected.value) return false
        val granted = ContextCompat.checkSelfPermission(
            appCtx,
            Manifest.permission.WRITE_SECURE_SETTINGS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return false
        val now = SystemClock.elapsedRealtime()
        if (now - lastNotifSecureCycleAtMillis < 30_000L) return false

        val settingKey = "enabled_notification_listeners"
        val current = runCatching {
            Settings.Secure.getString(appCtx.contentResolver, settingKey)
        }.getOrNull().orEmpty()
        val entries = current.split(':').map { it.trim() }.filter { it.isNotEmpty() }
        val fullComp = "${appCtx.packageName}/${PaymentNotificationListenerService::class.java.name}"
        val shortComp = "${appCtx.packageName}/.capture.PaymentNotificationListenerService"
        val isListed = entries.any { it.equals(fullComp, ignoreCase = true) || it.equals(shortComp, ignoreCase = true) }
        if (!isListed) return false

        lastNotifSecureCycleAtMillis = now
        return runCatching {
            val withoutMe = entries.filterNot {
                it.equals(fullComp, ignoreCase = true) || it.equals(shortComp, ignoreCase = true)
            }
            Settings.Secure.putString(appCtx.contentResolver, settingKey, withoutMe.joinToString(":"))
            SystemClock.sleep(350L)
            val latest = Settings.Secure.getString(appCtx.contentResolver, settingKey).orEmpty()
                .split(':').map { it.trim() }.filter { it.isNotEmpty() }
                .filterNot { it.equals(fullComp, ignoreCase = true) || it.equals(shortComp, ignoreCase = true) }
            Settings.Secure.putString(appCtx.contentResolver, settingKey, (latest + fullComp).joinToString(":"))
            PaymentNotificationListenerService.requestRebindSafe(appCtx)
            true
        }.getOrDefault(false)
    }

    /**
     * Ported from dsh-Go's `A11yKeeper`:
     * If `android.permission.WRITE_SECURE_SETTINGS` has been granted (one-time via PC ADB or Shizuku,
     * persists permanently across reboots without Wi-Fi), automatically restores our AccessibilityService
     * with exponential backoff and a 1,000ms remove -> re-add gap when recovering from zombie state
     * so `AccessibilityManagerService` observes both transitions and cleanly rebinds.
     *
     * Must be called from a background IO thread (may sleep 1s during REBIND). Safely no-ops if ungranted.
     */
    @Synchronized
    fun tryAutoRestoreAccessibilityIfPermitted(context: Context): Boolean {
        val appCtx = context.applicationContext
        val granted = ContextCompat.checkSelfPermission(
            appCtx,
            Manifest.permission.WRITE_SECURE_SETTINGS
        ) == PackageManager.PERMISSION_GRANTED
        val plan = keeperPlan ?: AccessibilityKeeperPlan(
            appCtx.packageName,
            AutoLedgerAccessibilityService::class.java.name
        ).also { keeperPlan = it }

        val connected = AutoLedgerAccessibilityService.isConnected.value
        val currentList = if (granted && !connected) {
            runCatching {
                Settings.Secure.getString(
                    appCtx.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )
            }.getOrNull()
        } else {
            null
        }

        val step = plan.next(
            enabled = true,
            granted = granted,
            currentList = currentList,
            connected = connected,
            nowMillis = SystemClock.elapsedRealtime()
        )
        if (step == AccessibilityKeeperPlan.Step.NONE) return false

        return runCatching {
            when (step) {
                AccessibilityKeeperPlan.Step.ADD -> {
                    val latest = Settings.Secure.getString(
                        appCtx.contentResolver,
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                    )
                    Settings.Secure.putString(
                        appCtx.contentResolver,
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                        plan.withMe(latest)
                    )
                    Settings.Secure.putInt(appCtx.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
                }
                AccessibilityKeeperPlan.Step.REBIND -> {
                    val latest = Settings.Secure.getString(
                        appCtx.contentResolver,
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                    )
                    Settings.Secure.putString(
                        appCtx.contentResolver,
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                        plan.withoutMe(latest)
                    )
                    SystemClock.sleep(AccessibilityKeeperPlan.REBIND_GAP_MS)
                    val afterGap = Settings.Secure.getString(
                        appCtx.contentResolver,
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                    )
                    Settings.Secure.putString(
                        appCtx.contentResolver,
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                        plan.withMe(afterGap)
                    )
                    Settings.Secure.putInt(appCtx.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
                }
                AccessibilityKeeperPlan.Step.NONE -> return@runCatching false
            }
            true
        }.getOrDefault(false)
    }

    private fun detectOemKeepAliveTip(): String {
        val brand = "${Build.MANUFACTURER} ${Build.BRAND}".lowercase()
        return when {
            brand.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco") ->
                "小米/澎湃 OS 彻底防掉无障碍：强烈推荐配置下方「Shizuku 永久防掉守护」（配一次永久生效，划后台 15 秒自动拉活）+ 开启「隐藏最近任务卡片」+ 下方「① 自启动」与「② 省电无限制」。"
            brand.contains("huawei") || brand.contains("honor") ->
                "华为/荣耀防清后台建议：推荐配置下方「Shizuku 永久防掉守护」+ 点「开启自启动」手动全开「允许自启动、允许关联启动、允许后台活动」。"
            brand.contains("oppo") || brand.contains("oneplus") || brand.contains("realme") ->
                "OPPO/一加/真我防清后台建议：推荐配置下方「Shizuku 永久防掉守护」+ 应用详情开启「允许完全后台行为」与「允许自启动」。"
            brand.contains("vivo") || brand.contains("iqoo") ->
                "vivo/iQOO 防清后台建议：推荐配置下方「Shizuku 永久防掉守护」+ 点「开启自启动」允许后台高耗电与自启动。"
            brand.contains("samsung") ->
                "三星防清后台建议：推荐配置下方「Shizuku 永久防掉守护」+ 电池「永不休眠」。"
            else ->
                "彻底防掉无障碍建议：配置下方「Shizuku 永久防掉守护」+ 开启「隐藏最近任务卡片」+「自启动」与「忽略电池优化」。"
        }
    }
}
