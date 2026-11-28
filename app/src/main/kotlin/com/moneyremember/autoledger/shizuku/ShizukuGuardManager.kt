package com.moneyremember.autoledger.shizuku

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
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
    private const val BIND_TIMEOUT_MS = 12_000L
    private const val IPC_APPLY_TIMEOUT_MS = 18_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val bindMutex = Mutex()
    private val operationMutex = Mutex()
    private val pendingBindLock = Any()

    @Volatile
    private var initialized = false

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var boundService: IShizukuGuardService? = null

    @Volatile
    private var activeConnection: ServiceConnection? = null

    @Volatile
    private var pendingBindDeferred: CompletableDeferred<IShizukuGuardService?>? = null

    private val _state = MutableStateFlow(ShizukuGuardUiState())
    val state: StateFlow<ShizukuGuardUiState> = _state

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        appContext?.let { refreshState(it) }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        boundService = null
        synchronized(pendingBindLock) {
            pendingBindDeferred?.complete(null)
            pendingBindDeferred = null
        }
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
            } else {
                _state.value = _state.value.copy(
                    isBusy = false,
                    statusDetail = "未授予 Shizuku 权限，可重新点击按钮授权"
                )
            }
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

        val currentDaemon = if (availability == ShizukuAvailability.READY) {
            runCatching {
                boundService?.takeIf { it.asBinder().pingBinder() }?.isDaemonWatchdogRunning == true
            }.getOrDefault(_state.value.daemonWatchdogRunning)
        } else {
            false
        }

        _state.value = _state.value.copy(
            availability = availability,
            writeSecureSettingsGranted = writeSecure,
            daemonWatchdogRunning = currentDaemon
        )
    }

    fun requestShizukuPermission(): Boolean {
        return runCatching {
            if (!Shizuku.pingBinder() || Shizuku.isPreV11()) return false
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                appContext?.let { ctx ->
                    scope.launch { applySuperKeepAliveAndStartDaemon(ctx, enableDaemon = true) }
                }
                return true
            }
            Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
            true
        }.getOrDefault(false)
    }

    suspend fun applySuperKeepAliveAndStartDaemon(
        context: Context,
        enableDaemon: Boolean = true
    ): Result<String> {
        val ctx = context.applicationContext
        if (!operationMutex.tryLock()) {
            return Result.failure(IllegalStateException("正在执行 Shizuku 注入，请稍候..."))
        }

        try {
            refreshState(ctx)
            if (_state.value.availability != ShizukuAvailability.READY) {
                val msg = "Shizuku 未运行或尚未授权，请先确认 Shizuku 处于运行中"
                _state.value = _state.value.copy(isBusy = false, statusDetail = msg)
                return Result.failure(IllegalStateException(msg))
            }

            _state.value = _state.value.copy(
                isBusy = true,
                statusDetail = "步骤 1/3：正在连接 Shizuku 守护服务（超时 12 秒）..."
            )

            val svc = ensureUserServiceBound(ctx)
            if (svc == null) {
                val msg = "连接 Shizuku 守护服务超时（12 秒）。请打开 Shizuku 确认服务运行中、重启一次 Shizuku 后重试。"
                _state.value = _state.value.copy(
                    isBusy = false,
                    daemonWatchdogRunning = false,
                    writeSecureSettingsGranted = isWriteSecureSettingsGranted(ctx),
                    statusDetail = msg
                )
                return Result.failure(IllegalStateException(msg))
            }

            _state.value = _state.value.copy(
                isBusy = true,
                statusDetail = "步骤 2/3：正在授予永久无障碍自愈权限与系统白名单..."
            )

            val pkg = ctx.packageName
            val a11yComp = "$pkg/${AutoLedgerAccessibilityService::class.java.name}"
            val notifComp = "$pkg/${PaymentNotificationListenerService::class.java.name}"
            val guardComp = "$pkg/${CaptureGuardService::class.java.name}"

            val (applyResult, daemonOk) = runBlockingWithHardTimeout(IPC_APPLY_TIMEOUT_MS) {
                val applied = svc.applyKeepAliveAndGrantPermissions(pkg, a11yComp, notifComp)
                _state.value = _state.value.copy(
                    isBusy = true,
                    statusDetail = "步骤 3/3：正在启动 15 秒独立看门狗..."
                )
                val daemon = if (enableDaemon) {
                    svc.startDaemonWatchdog(pkg, a11yComp, notifComp, guardComp, 15)
                } else {
                    svc.stopDaemonWatchdog()
                    false
                }
                Pair(applied, daemon)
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
            return Result.success("$summary ($applyResult)")
        } catch (t: Throwable) {
            val isTimeout = t is kotlinx.coroutines.TimeoutCancellationException
            val errMsg = if (isTimeout) {
                "Shizuku 权限注入超时（18 秒），已自动取消。请确认 Shizuku 正在运行后重试。"
            } else {
                "Shizuku 执行失败：${t.message ?: t.javaClass.simpleName}"
            }
            _state.value = _state.value.copy(
                isBusy = false,
                writeSecureSettingsGranted = isWriteSecureSettingsGranted(ctx),
                statusDetail = errMsg
            )
            return Result.failure(t)
        } finally {
            // Hard guarantee: UI spinner can NEVER stay stuck busy on any exit path
            if (_state.value.isBusy) {
                _state.value = _state.value.copy(isBusy = false)
            }
            operationMutex.unlock()
        }
    }

    suspend fun stopDaemonWatchdog(context: Context): Boolean {
        val ctx = context.applicationContext
        return runCatching {
            withTimeoutOrNull(3_000L) {
                boundService?.stopDaemonWatchdog()
            }
            val conn = activeConnection
            activeConnection = null
            boundService = null
            if (conn != null) {
                mainHandler.post {
                    runCatching { Shizuku.unbindUserService(buildUserServiceArgs(ctx), conn, true) }
                }
            }
            _state.value = _state.value.copy(
                isBusy = false,
                daemonWatchdogRunning = false,
                writeSecureSettingsGranted = isWriteSecureSettingsGranted(ctx),
                statusDetail = "已停止 Shizuku 独立看门狗（永久无障碍自愈权限已保留）"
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

    private suspend fun <T> runBlockingWithHardTimeout(timeoutMs: Long, block: () -> T): T {
        val deferred = CompletableDeferred<Result<T>>()
        val worker = Thread {
            try {
                deferred.complete(Result.success(block()))
            } catch (t: Throwable) {
                deferred.complete(Result.failure(t))
            }
        }.apply {
            name = "AutoLedger-Shizuku-IPC"
            isDaemon = true
            start()
        }
        return try {
            withTimeout(timeoutMs) { deferred.await() }.getOrThrow()
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            runCatching { worker.interrupt() }
            throw e
        }
    }

    private fun isShizukuInstalled(context: Context): Boolean {
        return runCatching {
            context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            true
        }.getOrDefault(false)
    }

    private fun buildUserServiceArgs(context: Context): Shizuku.UserServiceArgs {
        return Shizuku.UserServiceArgs(ComponentName(context.packageName, ShizukuGuardUserService::class.java.name))
            .tag("autoledger.guard")
            .daemon(true)
            .processNameSuffix("shizuku_guard")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private suspend fun ensureUserServiceBound(context: Context): IShizukuGuardService? {
        if (!bindMutex.tryLock()) {
            // Another bind is already in flight: await its deferred with bounded timeout
            val existingPending = synchronized(pendingBindLock) { pendingBindDeferred }
            return existingPending?.let { withTimeoutOrNull(BIND_TIMEOUT_MS) { it.await() } }
        }
        try {
            boundService?.let { existing ->
                if (runCatching { existing.asBinder().pingBinder() }.getOrDefault(false)) {
                    return existing
                }
                boundService = null
            }

            val deferred = CompletableDeferred<IShizukuGuardService?>()
            val args = buildUserServiceArgs(context)
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                    val iface = if (service != null && service.pingBinder()) {
                        IShizukuGuardService.Stub.asInterface(service)
                    } else {
                        null
                    }
                    boundService = iface
                    synchronized(pendingBindLock) {
                        if (pendingBindDeferred === deferred) {
                            pendingBindDeferred = null
                        }
                    }
                    deferred.complete(iface)
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    boundService = null
                    synchronized(pendingBindLock) {
                        if (pendingBindDeferred === deferred) {
                            pendingBindDeferred = null
                        }
                    }
                    if (!deferred.isCompleted) {
                        deferred.complete(null)
                    }
                    _state.value = _state.value.copy(daemonWatchdogRunning = false)
                }
            }

            synchronized(pendingBindLock) {
                pendingBindDeferred = deferred
            }
            activeConnection = conn

            // Dispatch Shizuku.bindUserService strictly on the Main Looper (matching dsh-Go ShizukuStarter)
            val posted = mainHandler.post {
                runCatching {
                    Shizuku.bindUserService(args, conn)
                }.onFailure {
                    synchronized(pendingBindLock) {
                        if (pendingBindDeferred === deferred) pendingBindDeferred = null
                    }
                    deferred.complete(null)
                }
            }
            if (!posted) {
                synchronized(pendingBindLock) {
                    if (pendingBindDeferred === deferred) pendingBindDeferred = null
                }
                return null
            }

            val result = withTimeoutOrNull(BIND_TIMEOUT_MS) { deferred.await() }
            if (result == null) {
                synchronized(pendingBindLock) {
                    if (pendingBindDeferred === deferred) pendingBindDeferred = null
                }
                // Clean up timed-out bind listener without killing a daemon if one came up late
                mainHandler.post {
                    runCatching { Shizuku.unbindUserService(args, conn, false) }
                }
            }
            return result
        } finally {
            bindMutex.unlock()
        }
    }
}
