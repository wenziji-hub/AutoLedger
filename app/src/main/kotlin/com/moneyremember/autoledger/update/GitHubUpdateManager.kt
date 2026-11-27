package com.moneyremember.autoledger.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.moneyremember.autoledger.BuildConfig
import com.moneyremember.engine.update.RemoteReleaseInfo
import com.moneyremember.engine.update.UpdateReleaseParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

sealed class UpdateUiState {
    data object Idle : UpdateUiState()
    data object Checking : UpdateUiState()
    data class UpToDate(val currentVersion: String) : UpdateUiState()
    data class UpdateAvailable(val release: RemoteReleaseInfo) : UpdateUiState()
    data class Downloading(
        val release: RemoteReleaseInfo,
        val progressPercent: Int,
        val downloadedBytes: Long,
        val totalBytes: Long
    ) : UpdateUiState()
    data class ReadyToInstall(
        val release: RemoteReleaseInfo,
        val apkFile: File,
        val sha256Verified: Boolean
    ) : UpdateUiState()
    data class Error(val message: String) : UpdateUiState()
}

class GitHubUpdateManager(private val context: Context) {

    private val _state = MutableStateFlow<UpdateUiState>(UpdateUiState.Idle)
    val state: StateFlow<UpdateUiState> = _state

    suspend fun checkForUpdates(
        repoInput: String,
        mirrorPrefix: String,
        silentIfUpToDate: Boolean = false
    ): UpdateUiState = withContext(Dispatchers.IO) {
        val repoSlug = UpdateReleaseParser.normalizeRepoSlug(repoInput)
        if (repoSlug == null) {
            val res = if (silentIfUpToDate) {
                UpdateUiState.Idle
            } else {
                UpdateUiState.Error("请先填写有效的 GitHub 仓库地址，例如：yourname/auto-ledger")
            }
            _state.value = res
            return@withContext res
        }

        if (!silentIfUpToDate) {
            _state.value = UpdateUiState.Checking
        }

        // Strategy 1: Mirrored `version.json` attached to latest release (fast over 4G/5G in China, zero API rate limit)
        var remote: RemoteReleaseInfo? = null
        var lastError: String? = null

        val manifestUrl = UpdateReleaseParser.buildVersionManifestUrl(repoSlug, mirrorPrefix)
        runCatching {
            val text = httpGetText(manifestUrl)
            remote = UpdateReleaseParser.parseVersionManifestJson(text, repoSlug)
        }.onFailure { lastError = it.message }

        // Strategy 2: Direct `version.json` without mirror if mirror failed
        if (remote == null && mirrorPrefix.isNotBlank()) {
            runCatching {
                val directManifest = UpdateReleaseParser.buildVersionManifestUrl(repoSlug, "")
                val text = httpGetText(directManifest)
                remote = UpdateReleaseParser.parseVersionManifestJson(text, repoSlug)
            }.onFailure { lastError = it.message }
        }

        // Strategy 3: GitHub REST API `/releases/latest` (works even when user uploads APK manually without version.json)
        if (remote == null) {
            runCatching {
                val apiUrl = UpdateReleaseParser.buildGitHubLatestApiUrl(repoSlug)
                val text = httpGetText(apiUrl)
                remote = UpdateReleaseParser.parseGitHubReleaseJson(text)
            }.onFailure { lastError = it.message }
        }

        val resolved = remote
        if (resolved == null) {
            val errState = if (silentIfUpToDate) {
                UpdateUiState.Idle
            } else {
                UpdateUiState.Error("未获取到发布版本（请确认仓库为公开且已发布含 APK 的 Release）。${lastError ?: ""}".trim())
            }
            _state.value = errState
            return@withContext errState
        }

        val isNewer = UpdateReleaseParser.isNewerVersion(
            remote = resolved,
            currentVersionCode = BuildConfig.VERSION_CODE,
            currentVersionName = BuildConfig.VERSION_NAME
        )

        val finalState = if (isNewer) {
            UpdateUiState.UpdateAvailable(resolved)
        } else if (silentIfUpToDate) {
            UpdateUiState.Idle
        } else {
            UpdateUiState.UpToDate("v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE})")
        }
        _state.value = finalState
        finalState
    }

    suspend fun downloadUpdate(release: RemoteReleaseInfo, mirrorPrefix: String): UpdateUiState = withContext(Dispatchers.IO) {
        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        // Clean previous cached APKs
        updatesDir.listFiles()?.forEach { runCatching { it.delete() } }

        val targetFile = File(updatesDir, release.apkFileName.replace(Regex("""[^A-Za-z0-9._-]"""), "_"))
        val primaryUrl = UpdateReleaseParser.applyMirrorProxy(release.apkDownloadUrl, mirrorPrefix)
        val fallbackUrl = release.apkDownloadUrl

        val candidateUrls = listOf(primaryUrl, fallbackUrl).distinct()
        var downloadedOk = false
        var lastError = ""

        for (urlStr in candidateUrls) {
            try {
                streamDownload(urlStr, targetFile, release)
                downloadedOk = true
                break
            } catch (e: Exception) {
                lastError = e.message ?: "下载连接中断"
                runCatching { targetFile.delete() }
            }
        }

        if (!downloadedOk || !targetFile.exists() || targetFile.length() < 100_000L) {
            val err = UpdateUiState.Error("安装包下载失败：$lastError，可切换镜像加速源后重试")
            _state.value = err
            return@withContext err
        }

        // Verify SHA-256 checksum when provided by release manifest/notes
        val expectedHash = release.sha256?.lowercase()
        var shaVerified = false
        if (!expectedHash.isNullOrBlank()) {
            val actualHash = computeSha256(targetFile)
            if (actualHash != expectedHash) {
                runCatching { targetFile.delete() }
                val err = UpdateUiState.Error("安装包 SHA-256 校验未通过，为安全起见已取消安装")
                _state.value = err
                return@withContext err
            }
            shaVerified = true
        }

        val ready = UpdateUiState.ReadyToInstall(release, targetFile, shaVerified)
        _state.value = ready
        ready
    }

    fun canInstallPackages(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun openInstallPermissionSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }

    fun launchApkInstaller(apkFile: File): Boolean {
        if (!canInstallPackages()) {
            openInstallPermissionSettings()
            return false
        }
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
        return true
    }

    private fun httpGetText(urlStr: String): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 12_000
            readTimeout = 15_000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/vnd.github+json, application/json")
            setRequestProperty("User-Agent", "AutoLedger-Android/${BuildConfig.VERSION_NAME}")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code")
            }
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun streamDownload(urlStr: String, targetFile: File, release: RemoteReleaseInfo) {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "AutoLedger-Android/${BuildConfig.VERSION_NAME}")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")

            val totalBytes = conn.contentLengthLong.takeIf { it > 0 } ?: release.apkSizeBytes
            var downloaded = 0L
            var lastEmit = 0L

            _state.value = UpdateUiState.Downloading(release, 0, 0L, totalBytes)

            conn.inputStream.use { input ->
                FileOutputStream(targetFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastEmit >= 120L) {
                            lastEmit = now
                            val pct = if (totalBytes > 0) {
                                ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 99)
                            } else {
                                0
                            }
                            _state.value = UpdateUiState.Downloading(release, pct, downloaded, totalBytes)
                        }
                    }
                    output.flush()
                }
            }
            _state.value = UpdateUiState.Downloading(release, 100, downloaded, maxOf(totalBytes, downloaded))
        } finally {
            conn.disconnect()
        }
    }

    private fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val r = input.read(buf)
                if (r <= 0) break
                digest.update(buf, 0, r)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
