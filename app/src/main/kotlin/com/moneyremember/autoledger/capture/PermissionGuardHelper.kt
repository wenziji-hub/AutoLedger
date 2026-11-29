package com.moneyremember.autoledger.capture

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.moneyremember.engine.guard.AccessibilityKeeperPlan
import com.moneyremember.engine.guard.GuardLinkState
import com.moneyremember.engine.guard.GuardStatusDebouncer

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
    val oemTip: String,
    /** Debounced display state (see [GuardStatusDebouncer]); raw booleans above flap during rebinds and cold starts. */
    val accessibilityState: GuardLinkState = if (accessibilityLiveConnected) GuardLinkState.RUNNING else GuardLinkState.RECOVERING,
    val notificationState: GuardLinkState = if (notificationLiveConnected) GuardLinkState.RUNNING else GuardLinkState.RECOVERING
) {
    /** System toggle says ON but the ROM killed the service binder for a while (confirmed zombie, not a blip). */
    val isAccessibilityZombie: Boolean
        get() = accessibilityState == GuardLinkState.DISCONNECTED

    val needsAccessibilityReenableForScreenshot: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            accessibilityLiveConnected &&
            !accessibilityCanTakeScreenshot

    val isNotificationZombie: Boolean
        get() = notificationState == GuardLinkState.DISCONNECTED

    val coreScorePercent: Int
        get() {
            var score = 0
            score += when (accessibilityState) {
                GuardLinkState.RUNNING, GuardLinkState.RECOVERING -> 35
                GuardLinkState.DISCONNECTED -> 15
                GuardLinkState.OFF -> 0
            }
            score += when (notificationState) {
                GuardLinkState.RUNNING, GuardLinkState.RECOVERING -> 30
                GuardLinkState.DISCONNECTED -> 15
                GuardLinkState.OFF -> 0
            }
            if (overlayPermissionGranted) score += 15
            if (batteryOptimizationIgnored) score += 10
            if (smsPermissionGranted) score += 10
            return score
        }

    val isFullProtectionActive: Boolean
        get() = accessibilityState.isHealthy && notificationState.isHealthy && overlayPermissionGranted
}

object PermissionGuardHelper {

    // Process-wide so the debounce windows survive ViewModel / screen recreation
    private val accessibilityDebouncer = GuardStatusDebouncer()
    private val notificationDebouncer = GuardStatusDebouncer()

    /** elapsedRealtime until which an in-app self-heal write is considered in flight (shown as 恢复中, not 未开启). */
    @Volatile
    private var accessibilitySelfHealUntil: Long = 0L

    fun processAgeMillis(): Long =
        (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()).coerceAtLeast(0L)

    fun checkHealth(context: Context): CaptureHealthStatus {
        val now = SystemClock.elapsedRealtime()
        val processAge = processAgeMillis()
        val a11yGranted = isAccessibilitySettingOn(context)
        val a11yFlag = AutoLedgerAccessibilityService.isConnected.value
        val a11yLive = a11yFlag || isAccessibilityBoundBySystem(context)
        val a11yScreenshot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            !a11yFlag || AutoLedgerAccessibilityService.canTakeScreenshot.value
        } else {
            true
        }
        val notifGranted = isNotificationSettingOn(context)
        val notifLive = PaymentNotificationListenerService.isConnected.value

        // After a HyperOS force-stop the keeper re-adds our accessibility entry within seconds when it may write
        // secure settings, so a young process with that grant is "healing", not "off".
        val canSelfHeal = hasWriteSecureSettings(context)
        val a11yHealing = now < accessibilitySelfHealUntil ||
            (canSelfHeal && processAge < GuardStatusDebouncer.COLD_START_GRACE_MILLIS)

        val a11yState = accessibilityDebouncer.update(
            granted = a11yGranted,
            alive = a11yLive,
            nowMillis = now,
            processAgeMillis = processAge,
            healing = a11yHealing
        )
        val notifState = notificationDebouncer.update(
            granted = notifGranted,
            alive = notifLive,
            nowMillis = now,
            processAgeMillis = processAge,
            healing = false
        )

        return CaptureHealthStatus(
            accessibilityEnabled = a11yGranted || a11yLive,
            accessibilityLiveConnected = a11yLive,
            accessibilityCanTakeScreenshot = a11yScreenshot,
            notificationListenerEnabled = notifGranted || notifLive,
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
            oemTip = detectOemKeepAliveTip(),
            accessibilityState = a11yState,
            notificationState = notifState
        )
    }

    private fun accessibilityComponent(context: Context): ComponentName =
        ComponentName(context.packageName, AutoLedgerAccessibilityService::class.java.name)

    private fun notificationComponent(context: Context): ComponentName =
        ComponentName(context.packageName, PaymentNotificationListenerService::class.java.name)

    /** Exact component match (handles both "pkg/.capture.X" and "pkg/pkg.capture.X"), no substring guessing. */
    private fun isAccessibilitySettingOn(context: Context): Boolean {
        val enabledServices = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        }.getOrNull() ?: return false
        val me = accessibilityComponent(context)
        return enabledServices.split(':').any { entry ->
            ComponentName.unflattenFromString(entry.trim()) == me
        }
    }

    /** AccessibilityManager reports the services the system has actually bound; our own flag can lag behind it. */
    private fun isAccessibilityBoundBySystem(context: Context): Boolean {
        val am = context.getSystemService(AccessibilityManager::class.java) ?: return false
        val me = accessibilityComponent(context)
        return runCatching {
            am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).any { info ->
                val si = info.resolveInfo?.serviceInfo ?: return@any false
                ComponentName(si.packageName, si.name) == me
            }
        }.getOrDefault(false)
    }

    /**
     * NotificationManagerService's own in-memory approval (API 27+). The `enabled_notification_listeners` secure
     * setting is only a mirror on modern Android and can be momentarily blank, which used to read as 未开启.
     */
    private fun isNotificationSettingOn(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm != null) {
                runCatching { return nm.isNotificationListenerAccessGranted(notificationComponent(context)) }
            }
        }
        return NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
    }

    private fun hasWriteSecureSettings(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED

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

    // NOTE: the old notification-listener "self-heal" (remove our entry from `enabled_notification_listeners`,
    // sleep 350 ms, re-add) was removed. Since Android 8 NotificationManagerService only mirrors approvals into that
    // setting and never reads it back, so the cycle could not rebind anything; it only blanked the value and made
    // the 防漏 page flip to 未开启 and back. Reconnection now relies on requestRebind in onListenerDisconnected and on
    // the user's explicit 一键重连.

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
        val granted = hasWriteSecureSettings(appCtx)
        val plan = keeperPlan ?: AccessibilityKeeperPlan(
            appCtx.packageName,
            AutoLedgerAccessibilityService::class.java.name
        ).also { keeperPlan = it }

        val connected = AutoLedgerAccessibilityService.isConnected.value
        val boundBySystem = !connected && isAccessibilityBoundBySystem(appCtx)
        val currentList = if (granted && !connected && !boundBySystem) {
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
            nowMillis = SystemClock.elapsedRealtime(),
            boundBySystem = boundBySystem,
            processAgeMillis = processAgeMillis()
        )
        if (step == AccessibilityKeeperPlan.Step.NONE) return false
        // The UI shows 恢复中 (not 未开启) while our own write is in flight and the system rebinds
        accessibilitySelfHealUntil = SystemClock.elapsedRealtime() + AccessibilityKeeperPlan.REBIND_GAP_MS + 5_000L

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
