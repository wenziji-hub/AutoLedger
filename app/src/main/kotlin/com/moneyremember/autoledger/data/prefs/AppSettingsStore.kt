package com.moneyremember.autoledger.data.prefs

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore by preferencesDataStore(name = "auto_ledger_settings")

data class AppSettings(
    val autoCaptureEnabled: Boolean = true,
    val overlayConfirmEnabled: Boolean = true,
    val overlayTimeoutSeconds: Int = 5,
    val smsCaptureEnabled: Boolean = true,
    val kindaFallbackOcrEnabled: Boolean = true,
    val walletDetailSyncEnabled: Boolean = false,
    val foregroundGuardEnabled: Boolean = true,
    val silentAudioGuardEnabled: Boolean = false,
    val locationGuardEnabled: Boolean = false,
    val excludeFromRecents: Boolean = false,
    val debugVerboseCaptureLog: Boolean = false,
    val monthlyBudgetCents: Long = 300_000L,
    val githubRepo: String = DEFAULT_GITHUB_REPO,
    val mirrorProxyPrefix: String = "https://ghfast.top/",
    val autoCheckUpdateEnabled: Boolean = true,
    val lastUpdateCheckMillis: Long = 0L,
    val emailAddress: String = "",
    val emailAuthCode: String = "",
    val emailImapHost: String = "imap.qq.com",
    val emailImapPort: Int = 993,
    val lastBillZipPassword: String = ""
) {
    companion object {
        const val DEFAULT_GITHUB_REPO = "wenziji-hub/AutoLedger"
    }
}

class AppSettingsStore(private val context: Context) {

    private object Keys {
        val AUTO_CAPTURE = booleanPreferencesKey("auto_capture_enabled")
        val OVERLAY_CONFIRM = booleanPreferencesKey("overlay_confirm_enabled")
        val OVERLAY_TIMEOUT_SEC = intPreferencesKey("overlay_timeout_seconds")
        val SMS_CAPTURE = booleanPreferencesKey("sms_capture_enabled")
        val KINDA_FALLBACK_OCR = booleanPreferencesKey("kinda_fallback_ocr_enabled")
        val WALLET_DETAIL_SYNC = booleanPreferencesKey("wallet_detail_sync_enabled")
        val FOREGROUND_GUARD = booleanPreferencesKey("foreground_guard_enabled")
        val SILENT_AUDIO_GUARD = booleanPreferencesKey("silent_audio_guard_enabled")
        val LOCATION_GUARD = booleanPreferencesKey("location_guard_enabled")
        val EXCLUDE_FROM_RECENTS = booleanPreferencesKey("exclude_from_recents")
        val DEBUG_VERBOSE_LOG = booleanPreferencesKey("debug_verbose_capture_log")
        val MONTHLY_BUDGET_CENTS = longPreferencesKey("monthly_budget_cents")
        val GITHUB_REPO = stringPreferencesKey("github_update_repo")
        val MIRROR_PROXY = stringPreferencesKey("github_mirror_proxy")
        val AUTO_CHECK_UPDATE = booleanPreferencesKey("auto_check_update_enabled")
        val LAST_UPDATE_CHECK = longPreferencesKey("last_update_check_millis")
        val EMAIL_ADDRESS = stringPreferencesKey("bill_email_address")
        val EMAIL_AUTH_CODE = stringPreferencesKey("bill_email_auth_code")
        val EMAIL_IMAP_HOST = stringPreferencesKey("bill_email_imap_host")
        val EMAIL_IMAP_PORT = intPreferencesKey("bill_email_imap_port")
        val LAST_BILL_ZIP_PASSWORD = stringPreferencesKey("bill_zip_last_password")
    }

    val settingsFlow: Flow<AppSettings> = context.settingsDataStore.data.map { prefs ->
        val savedRepo = prefs[Keys.GITHUB_REPO]?.trim().orEmpty()
        val resolvedRepo = if (savedRepo.isEmpty() || savedRepo.equals("wenziji/AutoLedger", ignoreCase = true)) {
            AppSettings.DEFAULT_GITHUB_REPO
        } else {
            savedRepo
        }
        AppSettings(
            autoCaptureEnabled = prefs[Keys.AUTO_CAPTURE] ?: true,
            overlayConfirmEnabled = prefs[Keys.OVERLAY_CONFIRM] ?: true,
            overlayTimeoutSeconds = (prefs[Keys.OVERLAY_TIMEOUT_SEC] ?: 5).coerceIn(3, 15),
            smsCaptureEnabled = prefs[Keys.SMS_CAPTURE] ?: true,
            kindaFallbackOcrEnabled = prefs[Keys.KINDA_FALLBACK_OCR] ?: true,
            walletDetailSyncEnabled = prefs[Keys.WALLET_DETAIL_SYNC] ?: false,
            foregroundGuardEnabled = prefs[Keys.FOREGROUND_GUARD] ?: true,
            silentAudioGuardEnabled = prefs[Keys.SILENT_AUDIO_GUARD] ?: false,
            locationGuardEnabled = prefs[Keys.LOCATION_GUARD] ?: false,
            excludeFromRecents = prefs[Keys.EXCLUDE_FROM_RECENTS] ?: false,
            debugVerboseCaptureLog = prefs[Keys.DEBUG_VERBOSE_LOG] ?: false,
            monthlyBudgetCents = prefs[Keys.MONTHLY_BUDGET_CENTS] ?: 300_000L,
            githubRepo = resolvedRepo,
            mirrorProxyPrefix = prefs[Keys.MIRROR_PROXY] ?: "https://ghfast.top/",
            autoCheckUpdateEnabled = prefs[Keys.AUTO_CHECK_UPDATE] ?: true,
            lastUpdateCheckMillis = prefs[Keys.LAST_UPDATE_CHECK] ?: 0L,
            emailAddress = prefs[Keys.EMAIL_ADDRESS].orEmpty(),
            emailAuthCode = prefs[Keys.EMAIL_AUTH_CODE].orEmpty(),
            emailImapHost = prefs[Keys.EMAIL_IMAP_HOST]?.takeIf { it.isNotBlank() } ?: "imap.qq.com",
            emailImapPort = prefs[Keys.EMAIL_IMAP_PORT] ?: 993,
            lastBillZipPassword = prefs[Keys.LAST_BILL_ZIP_PASSWORD].orEmpty()
        )
    }

    suspend fun current(): AppSettings = settingsFlow.first()

    suspend fun setAutoCaptureEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.AUTO_CAPTURE] = enabled }
    }

    suspend fun setOverlayConfirmEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.OVERLAY_CONFIRM] = enabled }
    }

    suspend fun setOverlayTimeoutSeconds(seconds: Int) {
        context.settingsDataStore.edit { it[Keys.OVERLAY_TIMEOUT_SEC] = seconds.coerceIn(3, 15) }
    }

    suspend fun setSmsCaptureEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.SMS_CAPTURE] = enabled }
    }

    suspend fun setKindaFallbackOcrEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.KINDA_FALLBACK_OCR] = enabled }
    }

    suspend fun setWalletDetailSyncEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.WALLET_DETAIL_SYNC] = enabled }
    }

    suspend fun setForegroundGuardEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.FOREGROUND_GUARD] = enabled }
    }

    suspend fun setSilentAudioGuardEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.SILENT_AUDIO_GUARD] = enabled }
    }

    suspend fun setLocationGuardEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.LOCATION_GUARD] = enabled }
    }

    suspend fun setExcludeFromRecents(excluded: Boolean) {
        context.settingsDataStore.edit { it[Keys.EXCLUDE_FROM_RECENTS] = excluded }
    }

    suspend fun setDebugVerboseCaptureLog(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.DEBUG_VERBOSE_LOG] = enabled }
    }

    suspend fun setMonthlyBudgetCents(cents: Long) {
        context.settingsDataStore.edit { it[Keys.MONTHLY_BUDGET_CENTS] = cents.coerceAtLeast(0L) }
    }

    suspend fun setGitHubRepo(repo: String) {
        context.settingsDataStore.edit { it[Keys.GITHUB_REPO] = repo.trim() }
    }

    suspend fun setMirrorProxyPrefix(prefix: String) {
        context.settingsDataStore.edit { it[Keys.MIRROR_PROXY] = prefix.trim() }
    }

    suspend fun setAutoCheckUpdateEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.AUTO_CHECK_UPDATE] = enabled }
    }

    suspend fun setLastUpdateCheckMillis(millis: Long) {
        context.settingsDataStore.edit { it[Keys.LAST_UPDATE_CHECK] = millis }
    }

    suspend fun saveEmailBillConfig(email: String, authCode: String, imapHost: String, imapPort: Int) {
        context.settingsDataStore.edit {
            it[Keys.EMAIL_ADDRESS] = email.trim()
            it[Keys.EMAIL_AUTH_CODE] = authCode.trim()
            it[Keys.EMAIL_IMAP_HOST] = imapHost.trim().ifBlank { "imap.qq.com" }
            it[Keys.EMAIL_IMAP_PORT] = imapPort.coerceIn(1, 65535)
        }
    }

    suspend fun setLastBillZipPassword(password: String) {
        context.settingsDataStore.edit { it[Keys.LAST_BILL_ZIP_PASSWORD] = password.trim() }
    }
}
