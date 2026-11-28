package com.moneyremember.autoledger

import android.Manifest
import android.app.ActivityManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ReceiptLong
import androidx.compose.material.icons.automirrored.rounded.ReceiptLong
import androidx.compose.material.icons.outlined.AccountBalanceWallet
import androidx.compose.material.icons.outlined.PieChart
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.rounded.AccountBalanceWallet
import androidx.compose.material.icons.rounded.PieChart
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.moneyremember.autoledger.capture.AccessibilityBlackboxLogger
import com.moneyremember.autoledger.capture.ApproximateBackgroundLocation
import com.moneyremember.autoledger.capture.CaptureGuardService
import com.moneyremember.autoledger.capture.PaymentNotificationListenerService
import com.moneyremember.autoledger.capture.PermissionGuardHelper
import com.moneyremember.autoledger.shizuku.ShizukuGuardManager
import com.moneyremember.autoledger.ui.components.DockDestination
import com.moneyremember.autoledger.ui.components.FloatingPillDock
import com.moneyremember.autoledger.ui.components.TransactionEditorSheet
import com.moneyremember.autoledger.ui.screens.AccountsScreen
import com.moneyremember.autoledger.ui.screens.GuardCenterScreen
import com.moneyremember.autoledger.ui.screens.LedgerScreen
import com.moneyremember.autoledger.ui.screens.StatsScreen
import com.moneyremember.autoledger.ui.theme.AutoLedgerTheme
import com.moneyremember.autoledger.ui.viewmodel.LedgerViewModel
import com.moneyremember.autoledger.update.UpdateUiState

class MainActivity : ComponentActivity() {

    private val viewModel: LedgerViewModel by viewModels()

    @Volatile
    private var cachedExcludeFromRecents: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // Match dsh-Go MainActivity.popSystemNavigator(): pressing Back moves the task to background
        // instead of finishing the root Activity.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                moveTaskToBack(true)
            }
        })

        lifecycleScope.launch {
            (application as AutoLedgerApp).settingsStore.settingsFlow.collect { s ->
                if (cachedExcludeFromRecents != s.excludeFromRecents || s.excludeFromRecents) {
                    cachedExcludeFromRecents = s.excludeFromRecents
                    applyExcludeFromRecents(s.excludeFromRecents)
                }
            }
        }

        setContent {
            AutoLedgerTheme {
                AutoLedgerMainShell(viewModel = viewModel)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        ShizukuGuardManager.refreshState(this)
        viewModel.refreshHealthStatus()
        PaymentNotificationListenerService.ensureBoundOrRevive(this, forceToggle = false)
        lifecycleScope.launch {
            val s = (application as AutoLedgerApp).settingsStore.current()
            if (cachedExcludeFromRecents != s.excludeFromRecents || s.excludeFromRecents) {
                cachedExcludeFromRecents = s.excludeFromRecents
                applyExcludeFromRecents(s.excludeFromRecents)
            }
            if (s.autoCaptureEnabled && s.foregroundGuardEnabled) {
                CaptureGuardService.start(this@MainActivity)
            }
            CaptureGuardService.refreshProtection(
                this@MainActivity,
                silentAudioEnabled = s.silentAudioGuardEnabled,
                locationGuardEnabled = s.locationGuardEnabled
            )
        }
    }

    override fun onPause() {
        if (cachedExcludeFromRecents) {
            applyExcludeFromRecents(true)
        }
        super.onPause()
    }

    override fun onStop() {
        if (cachedExcludeFromRecents) {
            applyExcludeFromRecents(true)
        }
        super.onStop()
    }

    override fun onDestroy() {
        AccessibilityBlackboxLogger.log(
            this,
            "MAIN_ACTIVITY_DESTROY",
            "isFinishing=$isFinishing changingConfig=$isChangingConfigurations"
        )
        super.onDestroy()
    }

    private fun applyExcludeFromRecents(exclude: Boolean) {
        runCatching {
            val am = getSystemService(ACTIVITY_SERVICE) as? ActivityManager ?: return
            am.appTasks?.forEach { task ->
                task.setExcludeFromRecents(exclude)
            }
        }
    }
}

@Composable
private fun AutoLedgerMainShell(viewModel: LedgerViewModel) {
    val destinations = remember {
        listOf(
            DockDestination(
                label = "明细",
                selectedIcon = Icons.AutoMirrored.Rounded.ReceiptLong,
                unselectedIcon = Icons.AutoMirrored.Outlined.ReceiptLong
            ),
            DockDestination(
                label = "统计",
                selectedIcon = Icons.Rounded.PieChart,
                unselectedIcon = Icons.Outlined.PieChart
            ),
            DockDestination(
                label = "资产",
                selectedIcon = Icons.Rounded.AccountBalanceWallet,
                unselectedIcon = Icons.Outlined.AccountBalanceWallet
            ),
            DockDestination(
                label = "防漏",
                selectedIcon = Icons.Rounded.Shield,
                unselectedIcon = Icons.Outlined.Shield
            )
        )
    }

    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var showQuickAddSheet by remember { mutableStateOf(false) }

    val snackbarHostState = remember { SnackbarHostState() }
    val statusBanner by viewModel.statusBanner.collectAsState()
    val accounts by viewModel.accounts.collectAsState()
    val updateState by viewModel.updateState.collectAsState()

    val hasUpdateDot = updateState is UpdateUiState.UpdateAvailable || updateState is UpdateUiState.ReadyToInstall

    val smsPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { viewModel.refreshHealthStatus() }

    val notifPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { viewModel.refreshHealthStatus() }

    val context = androidx.compose.ui.platform.LocalContext.current

    val backgroundLocationPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        viewModel.refreshBackgroundProtection()
    }

    val coarseLocationPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        viewModel.refreshBackgroundProtection()
        if (granted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            !ApproximateBackgroundLocation.hasBackgroundLocation(context)
        ) {
            runCatching {
                backgroundLocationPermLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            }.onFailure {
                PermissionGuardHelper.openAppDetailsSettings(context)
            }
        }
    }

    val csvPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.importBillFileFromUri(uri)
        }
    }

    LaunchedEffect(Unit) {
        viewModel.autoCheckUpdateOnLaunchIfDue()
    }

    LaunchedEffect(statusBanner) {
        val msg = statusBanner
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            viewModel.clearBanner()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
    ) {
        when (selectedTab) {
            0 -> LedgerScreen(
                viewModel = viewModel,
                onOpenGuardCenter = { selectedTab = 3 }
            )
            1 -> StatsScreen(viewModel = viewModel)
            2 -> AccountsScreen(viewModel = viewModel)
            3 -> GuardCenterScreen(
                viewModel = viewModel,
                onRequestSmsPermission = { smsPermLauncher.launch(Manifest.permission.RECEIVE_SMS) },
                onRequestNotificationPermission = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                },
                onRequestLocationGuardPermission = {
                    when {
                        !ApproximateBackgroundLocation.hasCoarseLocation(context) -> {
                            coarseLocationPermLauncher.launch(Manifest.permission.ACCESS_COARSE_LOCATION)
                        }
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                            !ApproximateBackgroundLocation.hasBackgroundLocation(context) -> {
                            runCatching {
                                backgroundLocationPermLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                            }.onFailure {
                                PermissionGuardHelper.openAppDetailsSettings(context)
                            }
                        }
                        !ApproximateBackgroundLocation.isSystemLocationEnabled(context) -> {
                            PermissionGuardHelper.openLocationSourceSettings(context)
                        }
                        else -> {
                            viewModel.refreshBackgroundProtection()
                        }
                    }
                },
                onPickOfficialBillCsv = {
                    csvPickerLauncher.launch(
                        arrayOf(
                            "application/zip",
                            "application/x-zip-compressed",
                            "text/*",
                            "text/csv",
                            "application/csv",
                            "*/*"
                        )
                    )
                }
            )
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 86.dp, start = 16.dp, end = 16.dp)
        )

        FloatingPillDock(
            destinations = destinations,
            selectedIndex = selectedTab,
            onSelect = { selectedTab = it },
            onQuickAdd = { showQuickAddSheet = true },
            hasUpdateDot = hasUpdateDot,
            modifier = Modifier.align(Alignment.BottomCenter)
        )
    }

    if (showQuickAddSheet) {
        TransactionEditorSheet(
            initialEntity = null,
            accounts = accounts,
            onDismiss = { showQuickAddSheet = false },
            onSave = { cents, type, merchant, category, accountName, note ->
                viewModel.addManualTransaction(cents, type, merchant, category, accountName, note)
            }
        )
    }
}
