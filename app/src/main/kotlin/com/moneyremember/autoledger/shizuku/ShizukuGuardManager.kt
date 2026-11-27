package com.moneyremember.autoledger.shizuku

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.moneyremember.autoledger.BuildConfig
import com.moneyremember.autoledger.capture.AutoLedgerAccessibilityService
import com.moneyremember.autoledger.capture.CaptureGuardService
import com.moneyremember.autoledger.capture.PaymentNotificationListenerService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku

enum class ShizukuAvailability {
    NOT_INSTALLED,
    NOT_RUNNING,
    PERMISSION_REQUIRED,
    READY
}

data class ShizukuGuardUiState(
    val availability: ShizukuAvailability = ShizukuAvailability.NOT_INSTALLED,
    val writeSecureSettingsGranted: Boolean = false,
    val daemonWatchdogRunning: Boolean = false,
    val isBusy: Boolean = false,
    val statusDetail: String = ""
)

object ShizukuGuardManager {

    private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    private const val SHIZUKU_PERMISSION_REQUEST_CODE = 7408
    private const val SHIZUKU_DOWNLOAD_URL = "https://github.com/RikkaApps/Shizuku/releases/latest"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var initialized = false

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var boundService: IShizukuGuardService? = null

    @Volatile
    private var pendingBindDeferred: CompletableDeferred<IShizukuGuardService?>? = null

    private val _state = MutableStateFlow(ShizukuGuardUiState())
    val state: StateFlow<ShizukuGuardUiState> = _state

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        appContext?.let { refreshState(it) }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        boundService = null
        appContext?.let { refreshState(it) }
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == SHIZUKU_PERMISSION_REQUEST_CODE) {
            val ctx = appContext ?: return@OnRequestPermissionResultListener
            refreshState(ctx)
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                scope.launch {
                    applySuperKeepAliveAndStartDaemon(ctx, enableDaemon = true)
                }
            }
        }
    }

    private val userServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val iface = if (service != null && service.pingBinder()) {
                IShizukuGuardService.Stub.asInterface(service)
            } else {
                null
            }
            boundService = iface
            pendingBindDeferred?.complete(iface)
            pendingBindDeferred = null
            appContext?.let { ctx ->
                scope.launch {
                    val running = runCatching { iface?.isDaemonWatchdogRunning == true }.getOrDefault(false)
                    _state.value = _state.value.copy(
                        daemonWatchdogRunning = running,
                        writeSecureSettingsGranted = isWriteSecureSettingsGranted(ctx)
                    )
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            boundService = null
            pendingBindDeferred?.complete(null)
            pendingBindDeferred = null
            _state.value = _state.value.copy(daemonWatchdogRunning = false)
        }
    }

    fun init(context: Context) {
        appContext = context.applicationContext
        if (!initialized) {
            initialized = true
            runCatching {
                Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
                Shizuku.addBinderDeadListener(binderDeadListener)
                Shizuku.addRequestPermissionResultListener(permissionResultListener)
            }
        }
        refreshState(context.applicationContext)
    }

    fun isWriteSecureSettingsGranted(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context.applicationContext,
            Manifest.permission.WRITE_SECURE_SETTINGS
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun refreshState(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        val writeSecure = isWriteSecureSettingsGranted(ctx)
        val installed = isShizukuInstalled(ctx)
        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

        val availability = when {
            !installed && !binderAlive -> ShizukuAvailability.NOT_INSTALLED
            !binderAlive -> ShizukuAvailability.NOT_RUNNING
            runCatching { Shizuku.isPreV11() }.getOrDefault(true) -> ShizukuAvailability.NOT_RUNNING
            runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false) ->
                ShizukuAvailability.READY
            else -> ShizukuAvailability.PERMISSION_REQUIRED
        }

        val currentDaemon = runCatching { boundService?.isDaemonWatchdogRunning == true }.getOrDefault(_state.value.daemonWatchdogRunning)
        _state.value = _state.value.copy(
            availability = availability,
            writeSecureSettingsGranted = writeSecure,
            daemonWatchdogRunning = if (availability == ShizukuAvailability.READY) currentDaemon else false
        )

        // Probe existing daemon state if Shizuku is already READY
        if (availability == ShizukuAvailability.READY && boundService == null) {
            scope.launch {
                val svc = ensureUserServiceBound(ctx)
                if (svc != null) {
                    val running = runCatching { svc.isDaemonWatchdogRunning }.getOrDefault(false)
                    _state.value = _state.value.copy(daemonWatchdogRunning = running)
                }
            }
        }
    }

    fun requestShizukuPermission(): Boolean {
        return runCatching {
            if (!Shizuku.pingBinder() || Shizuku.isPreV11()) return false
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) return true
            Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
            true
        }.getOrDefault(false)
    }

    suspend fun applySuperKeepAliveAndStartDaemon(
        context: Context,
        enableDaemon: Boolean = true
    ): Result<String> {
        val ctx = context.applicationContext
        refreshState(ctx)
        if (_state.value.availability != ShizukuAvailability.READY) {
            return Result.failure(IllegalStateException("Shizuku 未运行或尚未授权"))
        }

        _state.value = _state.value.copy(isBusy = true, statusDetail = "正在通过 Shizuku 注入系统级保活白名单...")
        return try {
            val svc = ensureUserServiceBound(ctx)
                ?: return Result.failure(IllegalStateException("无法连接 Shizuku 守护服务，请确认 Shizuku 正在运行"))

            val pkg = ctx.packageName
            val a11yComp = "$pkg/${AutoLedgerAccessibilityService::class.java.name}"
            val notifComp = "$pkg/${PaymentNotificationListenerService::class.java.name}"
            val guardComp = "$pkg/${CaptureGuardService::class.java.name}"

            val applyResult = svc.applyKeepAliveAndGrantPermissions(pkg, a11yComp, notifComp)
            val daemonOk = if (enableDaemon) {
                svc.startDaemonWatchdog(pkg, a11yComp, notifComp, guardComp, 15)
            } else {
                svc.stopDaemonWatchdog()
                false
            }

            // Immediately rebind NotificationListener in-process as well
            PaymentNotificationListenerService.ensureBoundOrRevive(ctx, forceToggle = false)
            CaptureGuardService.start(ctx)

            val writeSecureNow = isWriteSecureSettingsGranted(ctx)
            val summary = buildString {
                append("Shizuku 强力保活已生效")
                if (writeSecureNow) append(" · 已永久获得无障碍自愈权限")
                if (daemonOk) append(" · 15秒独立看门狗守护中")
            }
            _state.value = _state.value.copy(
                isBusy = false,
                writeSecureSettingsGranted = writeSecureNow,
                daemonWatchdogRunning = daemonOk,
                statusDetail = summary
            )
            Result.success("$summary ($applyResult)")
        } catch (t: Throwable) {
            val errMsg = "Shizuku 执行失败：${t.message ?: t.javaClass.simpleName}"
            _state.value = _state.value.copy(isBusy = false, statusDetail = errMsg)
            Result.failure(t)
        }
    }

    suspend fun stopDaemonWatchdog(context: Context): Boolean {
        val ctx = context.applicationContext
        return runCatching {
            boundService?.stopDaemonWatchdog()
            runCatching { Shizuku.unbindUserService(buildUserServiceArgs(ctx), userServiceConnection, true) }
            boundService = null
            _state.value = _state.value.copy(
                daemonWatchdogRunning = false,
                statusDetail = "已停止 Shizuku 独立看门狗守护"
            )
            true
        }.getOrDefault(false)
    }

    fun openShizukuApp(context: Context): Boolean {
        val launchIntent = context.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (launchIntent != null) {
            return runCatching {
                context.startActivity(launchIntent)
                true
            }.getOrDefault(false)
        }
        return false
    }

    fun openShizukuDownloadPage(context: Context) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(SHIZUKU_DOWNLOAD_URL))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    private fun isShizukuInstalled(context: Context): Boolean {
        return runCatching {
            context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            true
        }.getOrDefault(false)
    }

    private fun buildUserServiceArgs(context: Context): Shizuku.UserServiceArgs {
        return Shizuku.UserServiceArgs(ComponentName(context.packageName, ShizukuGuardUserService::class.java.name))
            .daemon(true)
            .processNameSuffix("shizuku_guard")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private suspend fun ensureUserServiceBound(context: Context): IShizukuGuardService? {
        boundService?.let { existing ->
            if (runCatching { existing.asBinder().pingBinder() }.getOrDefault(false)) {
                return existing
            }
            boundService = null
        }

        val deferred = CompletableDeferred<IShizukuGuardService?>()
        pendingBindDeferred = deferred
        val bindStarted = runCatching {
            Shizuku.bindUserService(buildUserServiceArgs(context), userServiceConnection)
            true
        }.getOrDefault(false)
        if (!bindStarted) {
            pendingBindDeferred = null
            return null
        }
        return withTimeoutOrNull(4_000L) { deferred.await() }
    }
}
