package com.moneyremember.autoledger.capture

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.usage.UsageStatsManager
import android.content.Context
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.moneyremember.autoledger.BuildConfig
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Persistent diagnostic blackbox specifically designed to pinpoint WHY Xiaomi HyperOS / OEM ROMs
 * kill the process or turn off AccessibilityService when swiping Recents or idling in background.
 *
 * 1. Persists every critical lifecycle event synchronously to `filesDir/a11y_blackbox.log` so
 *    even an immediate kernel SIGKILL preserves the exact timeline.
 * 2. Reads Android 11+ `ActivityManager.getHistoricalProcessExitReasons()` — which directly reports
 *    the OS/HyperOS kill reason (`SwipeUpClean`, `AutoPowerKill`, `CRASH`, `ANR`, `USER_REQUESTED`,
 *    `FREEZER`, `importance`, `pss`, and crash trace).
 * 3. Observes `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES` via `ContentObserver` to record the
 *    exact millisecond the system toggles our AccessibilityService OFF.
 *
 * Strictly local — never uploads anything; user explicitly copies the report to share/inspect.
 */
object AccessibilityBlackboxLogger {

    private const val FILE_NAME = "a11y_blackbox.log"
    private const val MAX_LINES = 140
    private val lock = Any()
    private val timeFmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.CHINA)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var initialized = false

    @Volatile
    private var lastObservedA11ySetting: Boolean? = null

    fun init(context: Context) {
        if (initialized) return
        val app = context.applicationContext
        appContext = app
        initialized = true

        installCrashHook(app)
        registerA11ySettingObserver(app)

        val a11yOn = isA11ySettingListed(app)
        val notifOn = runCatching {
            androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(app).contains(app.packageName)
        }.getOrDefault(false)
        val batteryExempt = PermissionGuardHelper.isIgnoringBatteryOptimizations(app)
        log(
            app,
            "APP_CREATE",
            "v=${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE}) pid=${Process.myPid()} " +
                "a11ySetting=$a11yOn notifSetting=$notifOn batteryExempt=$batteryExempt"
        )
    }

    fun log(context: Context? = null, tag: String, detail: String = "") {
        val ctx = context?.applicationContext ?: appContext ?: return
        val ts = synchronized(timeFmt) { timeFmt.format(Date()) }
        val line = buildString {
            append(ts)
            append(" [p=")
            append(Process.myPid())
            append("] ")
            append(tag)
            if (detail.isNotBlank()) {
                append(" | ")
                append(detail.replace('\n', ' ').take(320))
            }
        }
        synchronized(lock) {
            runCatching {
                val file = File(ctx.filesDir, FILE_NAME)
                FileOutputStream(file, true).use { fos ->
                    fos.write((line + "\n").toByteArray(Charsets.UTF_8))
                    fos.flush()
                }
                trimIfNeeded(file)
            }
        }
    }

    fun clear(context: Context) {
        synchronized(lock) {
            runCatching { File(context.applicationContext.filesDir, FILE_NAME).delete() }
        }
    }

    fun buildFullDiagnosticReport(context: Context): String {
        val app = context.applicationContext
        val sb = StringBuilder(4096)
        val nowStr = synchronized(timeFmt) { timeFmt.format(Date()) }

        sb.appendLine("=== 自动记账无障碍掉线黑匣子诊断报告 ===")
        sb.appendLine("生成时间: $nowStr")
        sb.appendLine("App版本: v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE}) | 当前PID: ${Process.myPid()}")
        sb.appendLine("设备系统: ${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) | Display=${Build.DISPLAY}")

        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val pm = app.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val bgRestricted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { am?.isBackgroundRestricted }.getOrNull()?.toString() ?: "unknown"
        } else "n/a"
        val standbyBucket = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching {
                val usm = app.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
                formatStandbyBucket(usm?.appStandbyBucket ?: -1)
            }.getOrDefault("unknown")
        } else "n/a"

        val health = PermissionGuardHelper.checkHealth(app)
        val prot = CaptureGuardService.protectionStatus.value
        val writeSecure = ContextCompat.checkSelfPermission(
            app,
            android.Manifest.permission.WRITE_SECURE_SETTINGS
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED

        sb.appendLine("权限状态: a11ySetting=${isA11ySettingListed(app)} a11yLive=${health.accessibilityLiveConnected} " +
            "notifSetting=${health.notificationListenerEnabled} notifLive=${health.notificationLiveConnected}")
        sb.appendLine("系统限制: batteryExempt=${pm?.isIgnoringBatteryOptimizations(app.packageName)} " +
            "bgRestricted=$bgRestricted standbyBucket=$standbyBucket writeSecure=$writeSecure")
        sb.appendLine("守护状态: fgsRunning=${CaptureGuardService.isRunning} wakeLock=${prot.wakeLockHeld} " +
            "silentAudio=${prot.silentAudioEnabled}/${prot.silentAudioActive} " +
            "locGuard=${prot.locationGuardEnabled}/${prot.locationGuardActive}(bgPerm=${prot.hasBackgroundLocation},sysLoc=${prot.systemLocationEnabled})")

        // Section 1: Android 11+ Kernel Historical Process Exit Reasons (THE smoking gun!)
        sb.appendLine()
        sb.appendLine("--- [1] 系统内核历史进程退出原因 (ActivityManager ExitReasons) ---")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && am != null) {
            val exits = runCatching {
                am.getHistoricalProcessExitReasons(app.packageName, 0, 12)
            }.getOrNull()
            if (exits.isNullOrEmpty()) {
                sb.appendLine("(暂无系统记录的历史进程退出记录)")
            } else {
                exits.forEachIndexed { idx, info ->
                    val ts = synchronized(timeFmt) { timeFmt.format(Date(info.timestamp)) }
                    val reasonName = formatExitReason(info.reason)
                    val importanceName = formatImportance(info.importance)
                    val desc = info.description?.trim().orEmpty().ifBlank { "(无description)" }
                    val pssMb = info.pss / 1024L
                    sb.appendLine(
                        "#${idx + 1} $ts | pid=${info.pid} | reason=$reasonName(${info.reason}) | " +
                            "status=${info.status} | importance=$importanceName(${info.importance}) | " +
                            "pss=${pssMb}MB | desc=$desc"
                    )
                    if (info.reason == ApplicationExitInfo.REASON_CRASH ||
                        info.reason == ApplicationExitInfo.REASON_ANR ||
                        info.reason == ApplicationExitInfo.REASON_CRASH_NATIVE
                    ) {
                        val tracePreview = runCatching {
                            info.traceInputStream?.bufferedReader()?.use { reader ->
                                reader.lineSequence().take(12).joinToString(" / ")
                            }
                        }.getOrNull()
                        if (!tracePreview.isNullOrBlank()) {
                            sb.appendLine("   trace: ${tracePreview.take(400)}")
                        }
                    }
                }
            }
        } else {
            sb.appendLine("(当前系统低于 Android 11，不支持 ExitReasons API)")
        }

        // Section 2: Raw ENABLED_ACCESSIBILITY_SERVICES summary (count + whether ours is listed)
        sb.appendLine()
        sb.appendLine("--- [2] 当前系统无障碍列表核查 ---")
        val enabledRaw = runCatching {
            Settings.Secure.getString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        }.getOrNull()
        val entries = enabledRaw.orEmpty().split(':').filter { it.isNotBlank() }
        val oursListed = isA11ySettingListed(app)
        val accessibilityMaster = runCatching {
            Settings.Secure.getInt(app.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, -1)
        }.getOrDefault(-1)
        sb.appendLine("ACCESSIBILITY_ENABLED=$accessibilityMaster | 总已开启服务数=${entries.size} | 本应用在列表中=$oursListed")
        val nonSelfPkgs = entries.mapNotNull { it.substringBefore('/').takeIf { p -> p.isNotBlank() && p != app.packageName } }.distinct()
        if (nonSelfPkgs.isNotEmpty()) {
            sb.appendLine("其他已开无障碍包名: ${nonSelfPkgs.joinToString(", ")}")
        }

        // Section 3: Persistent Lifecycle Blackbox Timeline
        sb.appendLine()
        sb.appendLine("--- [3] 无障碍与守护服务实时生命周期轨迹 (最近 ${MAX_LINES} 条) ---")
        val lines = readRecentLines(app)
        if (lines.isEmpty()) {
            sb.appendLine("(暂无生命周期轨迹)")
        } else {
            lines.takeLast(50).forEach { sb.appendLine(it) }
        }

        return sb.toString()
    }

    private fun readRecentLines(context: Context): List<String> = synchronized(lock) {
        runCatching {
            val file = File(context.applicationContext.filesDir, FILE_NAME)
            if (!file.exists()) emptyList() else file.readLines(Charsets.UTF_8)
        }.getOrDefault(emptyList())
    }

    private fun trimIfNeeded(file: File) {
        if (!file.exists() || file.length() < 24_000L) return
        val lines = file.readLines(Charsets.UTF_8)
        if (lines.size <= MAX_LINES) return
        val kept = lines.takeLast(MAX_LINES)
        file.writeText(kept.joinToString("\n") + "\n", Charsets.UTF_8)
    }

    private fun installCrashHook(app: Context) {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val topFrame = throwable.stackTrace.firstOrNull()?.toString().orEmpty()
                log(
                    app,
                    "UNCAUGHT_CRASH",
                    "thread=${thread.name} ${throwable.javaClass.simpleName}: ${throwable.message} @ $topFrame"
                )
            }
            prev?.uncaughtException(thread, throwable)
        }
    }

    private fun registerA11ySettingObserver(app: Context) {
        runCatching {
            lastObservedA11ySetting = isA11ySettingListed(app)
            val uri = Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            app.contentResolver.registerContentObserver(
                uri,
                false,
                object : ContentObserver(Handler(Looper.getMainLooper())) {
                    override fun onChange(selfChange: Boolean) {
                        val nowOn = isA11ySettingListed(app)
                        if (nowOn != lastObservedA11ySetting) {
                            lastObservedA11ySetting = nowOn
                            log(
                                app,
                                "A11Y_SETTING_CHANGED",
                                "listed=$nowOn liveConnected=${AutoLedgerAccessibilityService.isConnected.value} fgsRunning=${CaptureGuardService.isRunning}"
                            )
                        }
                    }
                }
            )
        }
    }

    fun isA11ySettingListed(context: Context): Boolean {
        val enabledServices = runCatching {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
        }.getOrNull() ?: return false
        val target = "${context.packageName}/${AutoLedgerAccessibilityService::class.java.name}"
        val shortTarget = "${context.packageName}/.capture.AutoLedgerAccessibilityService"
        return enabledServices.contains(target, ignoreCase = true) ||
            enabledServices.contains(shortTarget, ignoreCase = true)
    }

    private fun formatExitReason(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_UNKNOWN -> "UNKNOWN"
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INIT_FAIL"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERM_CHANGE"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED(划掉/清后台)"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED(强行停止)"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEP_DIED"
        ApplicationExitInfo.REASON_OTHER -> "OTHER(ROM策略清理)"
        14 -> "FREEZER(墓碑冻结杀)"
        15 -> "PACKAGE_STATE_CHANGE"
        16 -> "PACKAGE_UPDATED"
        else -> "CODE_$reason"
    }

    private fun formatImportance(importance: Int): String = when (importance) {
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND -> "FOREGROUND"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE -> "FGS"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_TOP_SLEEPING -> "TOP_SLEEPING"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE -> "VISIBLE"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE -> "PERCEPTIBLE"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_CANT_SAVE_STATE -> "CANT_SAVE"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE -> "SERVICE"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED -> "CACHED"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_GONE -> "GONE"
        else -> "IMP_$importance"
    }

    private fun formatStandbyBucket(bucket: Int): String = when (bucket) {
        5 -> "EXEMPTED"
        10 -> "ACTIVE"
        20 -> "WORKING_SET"
        30 -> "FREQUENT"
        40 -> "RARE"
        45 -> "RESTRICTED"
        else -> "BUCKET_$bucket"
    }
}
