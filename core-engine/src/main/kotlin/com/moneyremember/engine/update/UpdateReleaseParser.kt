package com.moneyremember.engine.update

data class RemoteReleaseInfo(
    val versionCode: Int?,
    val versionName: String,
    val tagName: String,
    val apkDownloadUrl: String,
    val apkFileName: String,
    val apkSizeBytes: Long = 0L,
    val sha256: String? = null,
    val changelog: String = "",
    val publishedAt: String = ""
)

data class MirrorPreset(
    val label: String,
    val prefix: String,
    val description: String
)

object UpdateReleaseParser {

    val DEFAULT_MIRROR_PRESETS = listOf(
        MirrorPreset("ghfast 加速", "https://ghfast.top/", "国内 4G/5G 推荐，稳定加速 GitHub 文件下载"),
        MirrorPreset("gh-proxy 加速", "https://gh-proxy.com/", "备用国内 GitHub 镜像代理"),
        MirrorPreset("直连 GitHub", "", "不使用代理，适合海外或已开代理网络")
    )

    private val sha256Regex = Regex("""(?i)(?:sha256|sha-256)\s*[:=]\s*([0-9a-f]{64})""")
    private val versionCodeHintRegex = Regex("""(?i)versionCode\s*[:=]\s*(\d+)""")

    /**
     * Normalizes user input such as "https://github.com/user/repo" or "user/repo" into "user/repo".
     */
    fun normalizeRepoSlug(raw: String): String? {
        val trimmed = raw.trim()
            .removePrefix("https://github.com/")
            .removePrefix("http://github.com/")
            .removePrefix("github.com/")
            .removeSuffix(".git")
            .trim('/')
        val parts = trimmed.split("/").filter { it.isNotBlank() }
        if (parts.size < 2) return null
        val owner = parts[0]
        val repo = parts[1]
        if (!owner.matches(Regex("""^[A-Za-z0-9_.-]+$""")) || !repo.matches(Regex("""^[A-Za-z0-9_.-]+$"""))) {
            return null
        }
        return "$owner/$repo"
    }

    /**
     * Wraps a GitHub file URL (github.com / objects.githubusercontent.com) with the configured mirror prefix.
     */
    fun applyMirrorProxy(url: String, mirrorPrefix: String): String {
        val cleanUrl = url.trim()
        val prefix = mirrorPrefix.trim()
        if (prefix.isEmpty()) return cleanUrl
        if (cleanUrl.startsWith(prefix)) return cleanUrl
        val normalizedPrefix = if (prefix.endsWith("/")) prefix else "$prefix/"
        return "$normalizedPrefix$cleanUrl"
    }

    fun buildVersionManifestUrl(repoSlug: String, mirrorPrefix: String): String {
        val raw = "https://github.com/$repoSlug/releases/latest/download/version.json"
        return applyMirrorProxy(raw, mirrorPrefix)
    }

    fun buildGitHubLatestApiUrl(repoSlug: String): String {
        return "https://api.github.com/repos/$repoSlug/releases/latest"
    }

    /**
     * Parses our lightweight `version.json` manifest attached to a GitHub Release.
     */
    fun parseVersionManifestJson(json: String, repoSlug: String? = null): RemoteReleaseInfo? {
        val obj = MiniJson.parseObject(json) ?: return null
        val versionName = obj.str("versionName")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val versionCode = obj.int("versionCode")
        val tagName = obj.str("tagName")?.trim()?.takeIf { it.isNotEmpty() } ?: "v${versionName.removePrefix("v")}"
        val apkFileName = obj.str("apkFileName")?.trim()?.takeIf { it.isNotEmpty() }
            ?: "AutoLedger-$tagName-release.apk"
        val apkUrl = obj.str("apkUrl")?.trim()?.takeIf { it.isNotEmpty() }
            ?: repoSlug?.let { "https://github.com/$it/releases/download/$tagName/$apkFileName" }
            ?: return null

        return RemoteReleaseInfo(
            versionCode = versionCode,
            versionName = versionName.removePrefix("v").removePrefix("V"),
            tagName = tagName,
            apkDownloadUrl = apkUrl,
            apkFileName = apkFileName,
            apkSizeBytes = obj.long("apkSizeBytes") ?: 0L,
            sha256 = obj.str("sha256")?.trim()?.lowercase()?.takeIf { it.length == 64 },
            changelog = obj.str("changelog")?.trim().orEmpty(),
            publishedAt = obj.str("publishedAt")?.trim().orEmpty()
        )
    }

    /**
     * Parses standard GitHub REST API `/repos/{owner}/{repo}/releases/latest` JSON.
     */
    fun parseGitHubReleaseJson(json: String): RemoteReleaseInfo? {
        val obj = MiniJson.parseObject(json) ?: return null
        val tagName = obj.str("tag_name")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val body = obj.str("body").orEmpty()
        val publishedAt = obj.str("published_at").orEmpty()
        val assets = obj.array("assets").orEmpty().mapNotNull { it as? Map<*, *> }

        val apkAssets = assets.filter { asset ->
            val name = asset["name"] as? String ?: return@filter false
            name.endsWith(".apk", ignoreCase = true)
        }
        if (apkAssets.isEmpty()) return null

        // Prefer release-signed APK over debug APK if multiple assets exist
        val chosenAsset = apkAssets.firstOrNull { (it["name"] as? String)?.contains("release", ignoreCase = true) == true }
            ?: apkAssets.first()

        val apkName = chosenAsset["name"] as? String ?: return null
        val downloadUrl = chosenAsset["browser_download_url"] as? String ?: return null
        val sizeBytes = (chosenAsset["size"] as? Number)?.toLong() ?: 0L

        val versionCode = versionCodeHintRegex.find(body)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val sha256 = sha256Regex.find(body)?.groupValues?.getOrNull(1)?.lowercase()
        val cleanVersion = tagName.removePrefix("v").removePrefix("V")

        return RemoteReleaseInfo(
            versionCode = versionCode,
            versionName = cleanVersion,
            tagName = tagName,
            apkDownloadUrl = downloadUrl,
            apkFileName = apkName,
            apkSizeBytes = sizeBytes,
            sha256 = sha256,
            changelog = body.trim(),
            publishedAt = publishedAt
        )
    }

    fun isNewerVersion(
        remote: RemoteReleaseInfo,
        currentVersionCode: Int,
        currentVersionName: String
    ): Boolean {
        if (remote.versionCode != null) {
            return remote.versionCode > currentVersionCode
        }
        return compareSemVer(remote.versionName, currentVersionName) > 0
    }

    fun compareSemVer(v1: String, v2: String): Int {
        val p1 = v1.removePrefix("v").removePrefix("V").substringBefore("-").split(".").map { it.toIntOrNull() ?: 0 }
        val p2 = v2.removePrefix("v").removePrefix("V").substringBefore("-").split(".").map { it.toIntOrNull() ?: 0 }
        val len = maxOf(p1.size, p2.size)
        for (i in 0 until len) {
            val a = p1.getOrElse(i) { 0 }
            val b = p2.getOrElse(i) { 0 }
            if (a != b) return a.compareTo(b)
        }
        return 0
    }
}

/**
 * Dependency-free recursive-descent JSON reader for pure Kotlin JVM/Android parsing.
 */
internal object MiniJson {

    @Suppress("UNCHECKED_CAST")
    fun parseObject(input: String): Map<String, Any?>? {
        return try {
            val parser = Parser(input)
            val result = parser.parseValue()
            result as? Map<String, Any?>
        } catch (_: Exception) {
            null
        }
    }

    private class Parser(private val s: String) {
        private var pos = 0

        fun parseValue(): Any? {
            skipWs()
            if (pos >= s.length) return null
            return when (s[pos]) {
                '{' -> parseObj()
                '[' -> parseArr()
                '"' -> parseStr()
                't', 'f' -> parseBool()
                'n' -> parseNull()
                else -> parseNumber()
            }
        }

        private fun parseObj(): Map<String, Any?> {
            pos++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (pos < s.length && s[pos] == '}') {
                pos++
                return map
            }
            while (pos < s.length) {
                skipWs()
                val key = parseStr()
                skipWs()
                if (pos >= s.length || s[pos] != ':') throw IllegalArgumentException("Expected :")
                pos++
                map[key] = parseValue()
                skipWs()
                if (pos < s.length && s[pos] == ',') {
                    pos++
                } else if (pos < s.length && s[pos] == '}') {
                    pos++
                    break
                } else {
                    throw IllegalArgumentException("Malformed JSON object")
                }
            }
            return map
        }

        private fun parseArr(): List<Any?> {
            pos++ // '['
            val list = ArrayList<Any?>()
            skipWs()
            if (pos < s.length && s[pos] == ']') {
                pos++
                return list
            }
            while (pos < s.length) {
                list.add(parseValue())
                skipWs()
                if (pos < s.length && s[pos] == ',') {
                    pos++
                } else if (pos < s.length && s[pos] == ']') {
                    pos++
                    break
                } else {
                    throw IllegalArgumentException("Malformed JSON array")
                }
            }
            return list
        }

        private fun parseStr(): String {
            if (s[pos] != '"') throw IllegalArgumentException("Expected quote")
            pos++
            val sb = StringBuilder()
            while (pos < s.length) {
                val c = s[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= s.length) break
                        when (val esc = s[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                val hex = s.substring(pos, (pos + 4).coerceAtMost(s.length))
                                sb.append(hex.toInt(16).toChar())
                                pos += 4
                            }
                            else -> sb.append(esc)
                        }
                    }
                    else -> sb.append(c)
                }
            }
            return sb.toString()
        }

        private fun parseBool(): Boolean {
            return if (s.startsWith("true", pos)) {
                pos += 4
                true
            } else if (s.startsWith("false", pos)) {
                pos += 5
                false
            } else {
                throw IllegalArgumentException("Invalid boolean")
            }
        }

        private fun parseNull(): Any? {
            if (s.startsWith("null", pos)) {
                pos += 4
                return null
            }
            throw IllegalArgumentException("Invalid null")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (s[pos] == '-') pos++
            while (pos < s.length && s[pos] in "0123456789.eE+-") pos++
            val token = s.substring(start, pos)
            return if (token.contains('.') || token.contains('e', true)) {
                token.toDouble()
            } else {
                token.toLong()
            }
        }

        private fun skipWs() {
            while (pos < s.length && s[pos].isWhitespace()) pos++
        }
    }
}

private fun Map<String, Any?>.str(key: String): String? = this[key] as? String
private fun Map<String, Any?>.int(key: String): Int? = (this[key] as? Number)?.toInt()
private fun Map<String, Any?>.long(key: String): Long? = (this[key] as? Number)?.toLong()
private fun Map<String, Any?>.array(key: String): List<*>? = this[key] as? List<*>
