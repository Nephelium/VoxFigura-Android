package com.voxfigura.android

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

enum class UpdateSourceMode(val wire: String, val label: String) {
    AUTO("auto", "自动双源"),
    SERVER("server", "官方服务器（国内推荐）"),
    GITHUB("github", "GitHub（海外 / 代理）"),
    ;

    companion object {
        fun fromWire(raw: String?): UpdateSourceMode = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "server" -> SERVER
            "github" -> GITHUB
            else -> AUTO
        }
    }
}

data class AndroidReleaseInfo(
    val version: String,
    val versionCode: Int? = null,
    val releasedAt: String = "",
    val title: String = "",
    val notesMarkdown: String = "",
    val downloadUrl: String,
    val pageUrl: String,
    val sha256: String? = null,
    val sizeBytes: Long? = null,
    val sourceLabel: String = "",
    val flavorMatched: Boolean = true,
)

data class UpdateCheckResult(
    val hasUpdate: Boolean,
    val release: AndroidReleaseInfo? = null,
    val sourceLabel: String = "",
    val noAndroidAsset: Boolean = false,
    val errorMessage: String? = null,
)

data class AppUpdateUiState(
    val sourceMode: UpdateSourceMode = UpdateSourceMode.AUTO,
    val checking: Boolean = false,
    val downloading: Boolean = false,
    val downloadProgress: Float = 0f,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val lastCheck: UpdateCheckResult? = null,
    val downloadedApkFile: File? = null,
    val downloadedVersion: String? = null,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val dismissedVersion: String = "",
)

/**
 * Pure JVM contract for dual-source Android update manifest parsing, semver comparison,
 * flavor-specific `.apk` matching, and URL allowlisting.
 */
object AppUpdateContract {
    const val SERVER_ANDROID_MANIFEST_URL = "https://www.phonetictoolbox.com/voxfigura/updates/android-latest.json"
    const val SERVER_FALLBACK_MANIFEST_URL = "https://www.phonetictoolbox.com/voxfigura/updates/latest.json"
    const val GITHUB_RELEASES_API_URL = "https://api.github.com/repos/Nephelium/VoxFigura-Android/releases/latest"
    const val GITHUB_RELEASES_PAGE_URL = "https://github.com/Nephelium/VoxFigura-Android/releases"
    const val MAX_APK_BYTES: Long = 600L * 1024L * 1024L
    const val AUTO_CHECK_INTERVAL_MS: Long = 12L * 60L * 60L * 1000L

    private val ALLOWED_DOWNLOAD_HOSTS: Set<String> = setOf(
        "www.phonetictoolbox.com",
        "phonetictoolbox.com",
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "github-releases.githubusercontent.com",
    )

    private val ALLOWED_MANIFEST_HOSTS: Set<String> = ALLOWED_DOWNLOAD_HOSTS + setOf(
        "api.github.com",
    )

    private val FLAVOR_SUFFIX_RE = Regex("(?i)-(?:lite|offline[-_]?full)$")
    private val SEMVER_RE = Regex("^v?(\\d+)\\.(\\d+)\\.(\\d+)(?:-([0-9A-Za-z.-]+))?")
    private val SHA256_HEX_RE = Regex("^[0-9a-f]{64}$")
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private fun sanitizeHttpsUrlWithHosts(raw: String?, allowedHosts: Set<String>): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        val uri = runCatching { URI(text) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "https" || host !in allowedHosts) return null
        return uri.toASCIIString()
    }

    fun sanitizeHttpsUrl(raw: String?): String? = sanitizeHttpsUrlWithHosts(raw, ALLOWED_DOWNLOAD_HOSTS)

    fun sanitizeManifestHttpsUrl(raw: String?): String? = sanitizeHttpsUrlWithHosts(raw, ALLOWED_MANIFEST_HOSTS)

    fun pickAutoResult(sRes: UpdateCheckResult?, gRes: UpdateCheckResult?): UpdateCheckResult {
        return when {
            sRes != null && sRes.hasUpdate && gRes != null && gRes.hasUpdate -> {
                val sRel = sRes.release!!
                val gRel = gRes.release!!
                if (compareSemver(gRel.version, sRel.version) > 0) gRes else sRes
            }
            sRes?.hasUpdate == true -> sRes
            gRes?.hasUpdate == true -> gRes
            sRes?.release != null -> sRes
            gRes?.release != null -> gRes
            sRes != null && sRes.errorMessage == null -> sRes
            gRes != null && gRes.errorMessage == null -> gRes
            sRes != null -> sRes
            gRes != null -> gRes
            else -> UpdateCheckResult(hasUpdate = false, errorMessage = "官方服务器与 GitHub 均暂不可达")
        }
    }

    fun stripFlavorSuffix(versionName: String): String {
        val clean = versionName.trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore('+')
        return FLAVOR_SUFFIX_RE.replace(clean, "")
    }

    fun compareSemver(a: String, b: String): Int {
        val ma = SEMVER_RE.find(stripFlavorSuffix(a)) ?: return 0
        val mb = SEMVER_RE.find(stripFlavorSuffix(b)) ?: return 0
        for (idx in 1..3) {
            val va = ma.groupValues[idx].toIntOrNull() ?: 0
            val vb = mb.groupValues[idx].toIntOrNull() ?: 0
            if (va != vb) return va.compareTo(vb)
        }
        val pa = ma.groupValues[4]
        val pb = mb.groupValues[4]
        if (pa.isEmpty() && pb.isEmpty()) return 0
        if (pa.isEmpty()) return 1
        if (pb.isEmpty()) return -1
        val partsA = pa.split('.')
        val partsB = pb.split('.')
        val maxLen = maxOf(partsA.size, partsB.size)
        for (i in 0 until maxLen) {
            val sa = partsA.getOrNull(i) ?: return -1
            val sb = partsB.getOrNull(i) ?: return 1
            val na = sa.toIntOrNull()
            val nb = sb.toIntOrNull()
            val cmp = when {
                na != null && nb != null -> na.compareTo(nb)
                na != null -> -1
                nb != null -> 1
                else -> sa.compareTo(sb)
            }
            if (cmp != 0) return cmp
        }
        return 0
    }

    fun isNewerRelease(
        remoteVersion: String,
        remoteVersionCode: Int?,
        currentVersionName: String,
        currentVersionCode: Int,
    ): Boolean {
        if (remoteVersionCode != null && remoteVersionCode > 0) {
            return remoteVersionCode > currentVersionCode
        }
        return compareSemver(remoteVersion, stripFlavorSuffix(currentVersionName)) > 0
    }

    fun extractSha256(raw: String?): String? {
        val cleaned = raw?.trim()?.lowercase(Locale.ROOT)?.removePrefix("sha256:")?.trim().orEmpty()
        return if (SHA256_HEX_RE.matches(cleaned)) cleaned else null
    }

    fun parseServerManifest(
        rawJson: String,
        isOfflineFull: Boolean,
        currentVersionName: String,
        currentVersionCode: Int,
    ): UpdateCheckResult? {
        val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return null
        val schema = root["schema"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (schema != "voxfigura/android-update-manifest" && schema != "voxfigura/update-manifest") {
            return null
        }
        val channels = root["channels"] as? JsonObject ?: return null
        val isDedicatedAndroidSchema = schema == "voxfigura/android-update-manifest"

        val flavorKeys = if (isOfflineFull) {
            listOf("offlineFull", "offline_full", "offline-full", "android_full", "full", "android")
        } else {
            listOf("lite", "android_lite", "android-lite", "android")
        }
        var selectedObj: JsonObject? = null
        var matchedFlavor = true
        for (key in flavorKeys) {
            val candidate = channels[key] as? JsonObject
            if (candidate != null) {
                selectedObj = candidate
                matchedFlavor = key != "android"
                break
            }
        }
        if (selectedObj == null && isDedicatedAndroidSchema) {
            val pub = channels["public"] as? JsonObject
            if (pub != null) {
                selectedObj = pub
                matchedFlavor = false
            }
        }
        if (selectedObj == null) {
            val pub = channels["public"] as? JsonObject
            val pubUrl = sanitizeHttpsUrl(
                pub?.get("apk_url")?.jsonPrimitive?.contentOrNull
                    ?: pub?.get("download_url")?.jsonPrimitive?.contentOrNull,
            )
            if (pub != null && pubUrl != null && looksLikeApkUrl(pubUrl)) {
                selectedObj = pub
                matchedFlavor = false
            } else {
                return UpdateCheckResult(
                    hasUpdate = false,
                    release = null,
                    sourceLabel = "官方服务器",
                    noAndroidAsset = true,
                )
            }
        }

        val ver = selectedObj["version"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (ver.isEmpty()) return null
        val vCode = selectedObj["version_code"]?.jsonPrimitive?.intOrNull
            ?: selectedObj["versionCode"]?.jsonPrimitive?.intOrNull
        val rawDl = selectedObj["apk_url"]?.jsonPrimitive?.contentOrNull
            ?: selectedObj["download_url"]?.jsonPrimitive?.contentOrNull
            ?: selectedObj["github_download_url"]?.jsonPrimitive?.contentOrNull
        val dlUrl = sanitizeHttpsUrl(rawDl)?.takeIf { isDedicatedAndroidSchema || looksLikeApkUrl(it) }
        if (dlUrl == null) {
            return UpdateCheckResult(
                hasUpdate = false,
                release = null,
                sourceLabel = "官方服务器",
                noAndroidAsset = true,
            )
        }
        val pageUrl = sanitizeHttpsUrl(selectedObj["page_url"]?.jsonPrimitive?.contentOrNull)
            ?: sanitizeHttpsUrl(selectedObj["github_page_url"]?.jsonPrimitive?.contentOrNull)
            ?: GITHUB_RELEASES_PAGE_URL
        val notesMd = extractNotesMarkdown(selectedObj)
        val release = AndroidReleaseInfo(
            version = stripFlavorSuffix(ver),
            versionCode = vCode,
            releasedAt = selectedObj["released_at"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            title = selectedObj["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifEmpty { "VoxFigura v${stripFlavorSuffix(ver)}" },
            notesMarkdown = notesMd,
            downloadUrl = dlUrl,
            pageUrl = pageUrl,
            sha256 = extractSha256(selectedObj["sha256"]?.jsonPrimitive?.contentOrNull),
            sizeBytes = selectedObj["size_bytes"]?.jsonPrimitive?.longOrNull
                ?: selectedObj["bytes"]?.jsonPrimitive?.longOrNull,
            sourceLabel = "官方服务器",
            flavorMatched = matchedFlavor,
        )
        val newer = isNewerRelease(release.version, release.versionCode, currentVersionName, currentVersionCode)
        return UpdateCheckResult(
            hasUpdate = newer,
            release = release,
            sourceLabel = "官方服务器",
            noAndroidAsset = false,
        )
    }

    fun parseGithubRelease(
        rawJson: String,
        isOfflineFull: Boolean,
        currentVersionName: String,
        currentVersionCode: Int,
    ): UpdateCheckResult? {
        val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return null
        val tagName = root["tag_name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val match = SEMVER_RE.find(tagName) ?: return null
        val cleanVer = buildString {
            append(match.groupValues[1]).append('.').append(match.groupValues[2]).append('.').append(match.groupValues[3])
            if (match.groupValues[4].isNotEmpty()) append('-').append(match.groupValues[4])
        }
        val assets = root["assets"] as? JsonArray ?: JsonArray(emptyList())
        data class ApkCandidate(val name: String, val url: String, val size: Long?, val sha256: String?)

        val apkAssets = assets.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val url = sanitizeHttpsUrl(obj["browser_download_url"]?.jsonPrimitive?.contentOrNull)
            if (!name.lowercase(Locale.ROOT).endsWith(".apk") || url == null) return@mapNotNull null
            ApkCandidate(
                name = name,
                url = url,
                size = obj["size"]?.jsonPrimitive?.longOrNull,
                sha256 = extractSha256(obj["digest"]?.jsonPrimitive?.contentOrNull),
            )
        }
        if (apkAssets.isEmpty()) {
            return UpdateCheckResult(
                hasUpdate = false,
                release = null,
                sourceLabel = "GitHub Releases",
                noAndroidAsset = true,
            )
        }

        val chosen = if (isOfflineFull) {
            apkAssets.firstOrNull {
                val low = it.name.lowercase(Locale.ROOT)
                "offlinefull" in low || "offline-full" in low || "offline_full" in low
            } ?: apkAssets.firstOrNull {
                val low = it.name.lowercase(Locale.ROOT)
                "full" in low && "lite" !in low
            }
        } else {
            apkAssets.firstOrNull {
                val low = it.name.lowercase(Locale.ROOT)
                "lite" in low && "offlinefull" !in low && "offline-full" !in low && "offline_full" !in low
            }
        }
        if (chosen == null) {
            return UpdateCheckResult(
                hasUpdate = false,
                release = null,
                sourceLabel = "GitHub Releases",
                noAndroidAsset = true,
            )
        }

        val pageUrl = sanitizeHttpsUrl(root["html_url"]?.jsonPrimitive?.contentOrNull)
            ?: "$GITHUB_RELEASES_PAGE_URL/tag/v$cleanVer"
        val notesMd = root["body"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().take(16_384)
        val release = AndroidReleaseInfo(
            version = cleanVer,
            versionCode = null,
            releasedAt = root["published_at"]?.jsonPrimitive?.contentOrNull?.take(10).orEmpty(),
            title = root["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifEmpty { "VoxFigura v$cleanVer" },
            notesMarkdown = notesMd,
            downloadUrl = chosen.url,
            pageUrl = pageUrl,
            sha256 = chosen.sha256,
            sizeBytes = chosen.size,
            sourceLabel = "GitHub Releases",
            flavorMatched = true,
        )
        val newer = isNewerRelease(release.version, null, currentVersionName, currentVersionCode)
        return UpdateCheckResult(
            hasUpdate = newer,
            release = release,
            sourceLabel = "GitHub Releases",
            noAndroidAsset = false,
        )
    }

    private fun looksLikeApkUrl(url: String): Boolean {
        val pathOnly = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        return pathOnly.endsWith(".apk")
    }

    private fun extractNotesMarkdown(obj: JsonObject): String {
        val md = obj["notes_markdown"]?.jsonPrimitive?.contentOrNull?.trim()
        if (!md.isNullOrEmpty()) return md.take(16_384)
        val arr = obj["notes"] as? JsonArray ?: return ""
        return arr.mapNotNull { it.jsonPrimitive.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
            .joinToString("\n") { "- $it" }
    }
}

/**
 * Manages background and user-triggered APK update checks, streaming APK downloads
 * with redirect-allowlist and SHA-256 verification, and package-identity safety checks.
 */
class AppUpdateManager(private val context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val updateDir = File(context.cacheDir, "apk-updates")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _uiState = MutableStateFlow(
        AppUpdateUiState(
            sourceMode = UpdateSourceMode.fromWire(prefs.getString(KEY_SOURCE_MODE, "auto")),
            dismissedVersion = prefs.getString(KEY_DISMISSED_VERSION, "") ?: "",
        ),
    )
    val uiState: StateFlow<AppUpdateUiState> = _uiState.asStateFlow()

    @Volatile
    private var downloadJob: Job? = null

    init {
        cleanupStalePartFiles()
    }

    fun setSourceMode(mode: UpdateSourceMode) {
        prefs.edit().putString(KEY_SOURCE_MODE, mode.wire).apply()
        _uiState.value = _uiState.value.copy(sourceMode = mode)
    }

    fun dismissVersion(version: String) {
        val clean = version.trim()
        if (clean.isEmpty()) return
        prefs.edit().putString(KEY_DISMISSED_VERSION, clean).apply()
        _uiState.value = _uiState.value.copy(dismissedVersion = clean)
    }

    fun shouldAutoPrompt(result: UpdateCheckResult): Boolean {
        if (!result.hasUpdate) return false
        val rel = result.release ?: return false
        val dismissed = _uiState.value.dismissedVersion
        return dismissed.isEmpty() || AppUpdateContract.compareSemver(rel.version, dismissed) > 0
    }

    suspend fun checkForUpdates(manual: Boolean): UpdateCheckResult {
        if (!manual) {
            val now = System.currentTimeMillis()
            val lastAt = prefs.getLong(KEY_LAST_AUTO_CHECK_AT, 0L)
            if (now - lastAt < AppUpdateContract.AUTO_CHECK_INTERVAL_MS) {
                return _uiState.value.lastCheck ?: UpdateCheckResult(hasUpdate = false, sourceLabel = "缓存周期内")
            }
        }

        _uiState.value = _uiState.value.copy(checking = true, errorMessage = null, statusMessage = "正在检查新版本…")
        return try {
            val mode = _uiState.value.sourceMode
            val res = withContext(Dispatchers.IO) { fetchBestUpdateResult(mode) }
            if (!manual && res.errorMessage == null) {
                prefs.edit().putLong(KEY_LAST_AUTO_CHECK_AT, System.currentTimeMillis()).apply()
            }
            val msg = when {
                res.errorMessage != null -> res.errorMessage
                res.hasUpdate && res.release != null -> "发现新版本 v${res.release.version}（${res.release.sourceLabel}）"
                res.noAndroidAsset -> "当前已发布条目暂未附带对应风味的 Android 安装包"
                else -> "当前已为最新版本 v${AppUpdateContract.stripFlavorSuffix(BuildConfig.VERSION_NAME)}"
            }
            val currentState = _uiState.value
            val keepDownloaded = currentState.downloadedApkFile != null &&
                res.release != null &&
                currentState.downloadedVersion?.equals(res.release.version, ignoreCase = true) == true
            _uiState.value = currentState.copy(
                checking = false,
                lastCheck = res,
                downloadedApkFile = if (keepDownloaded) currentState.downloadedApkFile else null,
                downloadedVersion = if (keepDownloaded) currentState.downloadedVersion else null,
                statusMessage = msg,
                errorMessage = res.errorMessage,
            )
            res
        } catch (e: CancellationException) {
            throw e
        } catch (err: Exception) {
            val errRes = UpdateCheckResult(hasUpdate = false, errorMessage = err.message ?: "检查更新失败")
            _uiState.value = _uiState.value.copy(
                checking = false,
                lastCheck = errRes,
                errorMessage = errRes.errorMessage,
                statusMessage = null,
            )
            errRes
        }
    }

    fun startDownload(release: AndroidReleaseInfo) {
        val current = _uiState.value
        if (current.downloading) return
        downloadJob?.cancel()
        downloadJob = scope.launch {
            _uiState.value = _uiState.value.copy(
                downloading = true,
                downloadProgress = 0f,
                downloadedBytes = 0L,
                totalBytes = release.sizeBytes ?: 0L,
                downloadedApkFile = null,
                downloadedVersion = null,
                errorMessage = null,
                statusMessage = "正在从 ${release.sourceLabel} 下载 v${release.version}…",
            )
            try {
                val apkFile = downloadAndVerifyApk(release)
                _uiState.value = _uiState.value.copy(
                    downloading = false,
                    downloadProgress = 1f,
                    downloadedApkFile = apkFile,
                    downloadedVersion = release.version,
                    errorMessage = null,
                    statusMessage = "安装包已就绪并校验通过，请确认安装",
                )
            } catch (e: CancellationException) {
                _uiState.value = _uiState.value.copy(
                    downloading = false,
                    downloadProgress = 0f,
                    statusMessage = "已取消更新下载",
                )
                throw e
            } catch (err: Exception) {
                _uiState.value = _uiState.value.copy(
                    downloading = false,
                    downloadProgress = 0f,
                    downloadedApkFile = null,
                    downloadedVersion = null,
                    errorMessage = err.message ?: "安装包下载失败",
                    statusMessage = null,
                )
            }
        }
    }

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        cleanupStalePartFiles()
        _uiState.value = _uiState.value.copy(
            downloading = false,
            downloadProgress = 0f,
            statusMessage = "已取消下载",
        )
    }

    private suspend fun fetchBestUpdateResult(mode: UpdateSourceMode): UpdateCheckResult = coroutineScope {
        val isFull = BuildConfig.BUNDLED_OFFLINE_MODELS
        val verName = BuildConfig.VERSION_NAME
        val verCode = BuildConfig.VERSION_CODE
        when (mode) {
            UpdateSourceMode.SERVER -> fetchServerResult(isFull, verName, verCode)
                ?: UpdateCheckResult(hasUpdate = false, errorMessage = "无法连接官方更新服务器")
            UpdateSourceMode.GITHUB -> fetchGithubResult(isFull, verName, verCode)
                ?: UpdateCheckResult(hasUpdate = false, errorMessage = "无法连接 GitHub Releases")
            UpdateSourceMode.AUTO -> {
                val serverDef = async { runCatching { fetchServerResult(isFull, verName, verCode) }.getOrNull() }
                val githubDef = async { runCatching { fetchGithubResult(isFull, verName, verCode) }.getOrNull() }
                AppUpdateContract.pickAutoResult(serverDef.await(), githubDef.await())
            }
        }
    }

    private fun fetchServerResult(isFull: Boolean, verName: String, verCode: Int): UpdateCheckResult? {
        for (url in listOf(AppUpdateContract.SERVER_ANDROID_MANIFEST_URL, AppUpdateContract.SERVER_FALLBACK_MANIFEST_URL)) {
            val raw = runCatching { httpGetText(url, timeoutMs = 7000) }.getOrNull() ?: continue
            val parsed = AppUpdateContract.parseServerManifest(raw, isFull, verName, verCode)
            if (parsed != null && (parsed.release != null || parsed.noAndroidAsset || url == AppUpdateContract.SERVER_ANDROID_MANIFEST_URL)) {
                return parsed
            }
        }
        return null
    }

    private fun fetchGithubResult(isFull: Boolean, verName: String, verCode: Int): UpdateCheckResult? {
        val raw = runCatching {
            httpGetText(AppUpdateContract.GITHUB_RELEASES_API_URL, timeoutMs = 8000, accept = "application/vnd.github+json")
        }.getOrNull() ?: return null
        return AppUpdateContract.parseGithubRelease(raw, isFull, verName, verCode)
    }

    private fun httpGetText(urlStr: String, timeoutMs: Int, accept: String = "application/json"): String? {
        val conn = openSafeConnection(urlStr, timeoutMs, accept, allowManifestHosts = true) ?: return null
        return try {
            val code = conn.responseCode
            if (code !in 200..299) return null
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val text = reader.readText()
                if (text.length > 512_000) null else text
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun openSafeConnection(
        initialUrl: String,
        timeoutMs: Int,
        accept: String? = null,
        allowManifestHosts: Boolean = false,
    ): HttpURLConnection? {
        val validateUrl: (String?) -> String? = if (allowManifestHosts) {
            AppUpdateContract::sanitizeManifestHttpsUrl
        } else {
            AppUpdateContract::sanitizeHttpsUrl
        }
        var currentUrl = validateUrl(initialUrl) ?: return null
        for (hop in 0 until 5) {
            val conn = (URL(currentUrl).openConnection() as? HttpURLConnection) ?: return null
            conn.instanceFollowRedirects = false
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.setRequestProperty("User-Agent", "VoxFigura-Android/${BuildConfig.VERSION_NAME}")
            if (accept != null) conn.setRequestProperty("Accept", accept)
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                val nextAbs = runCatching { URI(currentUrl).resolve(loc ?: "").toASCIIString() }.getOrNull()
                currentUrl = validateUrl(nextAbs) ?: return null
                continue
            }
            return conn
        }
        return null
    }

    private fun downloadAndVerifyApk(release: AndroidReleaseInfo): File {
        updateDir.mkdirs()
        val safeVer = release.version.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val finalFile = File(updateDir, "VoxFigura-$safeVer.apk")
        val partFile = File(updateDir, "VoxFigura-$safeVer.apk.part")
        partFile.delete()

        val conn = openSafeConnection(release.downloadUrl, timeoutMs = 20_000)
            ?: error("无法连接到受信任的 HTTPS 安装包地址")
        try {
            val code = conn.responseCode
            require(code in 200..299) { "下载服务器返回 HTTP $code" }
            val headerLen = conn.contentLengthLong.takeIf { it > 0L }
            val expectedLen = headerLen ?: release.sizeBytes ?: 0L
            if (expectedLen > AppUpdateContract.MAX_APK_BYTES) {
                error("安装包体积超出安全上限")
            }

            val digest = MessageDigest.getInstance("SHA-256")
            var totalRead = 0L
            val magic = ByteArray(4)
            var magicRead = 0

            conn.inputStream.use { input ->
                FileOutputStream(partFile).use { output ->
                    val buf = ByteArray(65_536)
                    var lastEmit = 0L
                    while (true) {
                        if (Thread.currentThread().isInterrupted || downloadJob?.isActive != true) {
                            throw CancellationException("已取消更新下载")
                        }
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        if (magicRead < 4) {
                            val take = minOf(4 - magicRead, n)
                            System.arraycopy(buf, 0, magic, magicRead, take)
                            magicRead += take
                        }
                        totalRead += n
                        if (totalRead > AppUpdateContract.MAX_APK_BYTES) {
                            error("安装包体积超出 600 MiB 上限")
                        }
                        digest.update(buf, 0, n)
                        output.write(buf, 0, n)

                        val now = System.currentTimeMillis()
                        if (now - lastEmit >= 120L) {
                            lastEmit = now
                            val frac = if (expectedLen > 0L) (totalRead.toFloat() / expectedLen.toFloat()).coerceIn(0f, 1f) else 0f
                            _uiState.value = _uiState.value.copy(
                                downloadProgress = frac,
                                downloadedBytes = totalRead,
                                totalBytes = expectedLen,
                            )
                        }
                    }
                }
            }

            require(
                magicRead >= 4 &&
                    magic[0] == 'P'.code.toByte() &&
                    magic[1] == 'K'.code.toByte() &&
                    magic[2] == 0x03.toByte() &&
                    magic[3] == 0x04.toByte(),
            ) { "下载文件不是有效的 APK 安装包格式" }

            val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
            val expectedSha = release.sha256
            if (!expectedSha.isNullOrBlank()) {
                require(actualSha.equals(expectedSha, ignoreCase = true)) {
                    "安装包 SHA-256 校验未通过"
                }
            }

            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageArchiveInfo(
                    partFile.absolutePath,
                    PackageManager.PackageInfoFlags.of(0L),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageArchiveInfo(partFile.absolutePath, 0)
            }
            require(pkgInfo != null && pkgInfo.packageName == context.packageName) {
                "安装包签名包名 (${pkgInfo?.packageName ?: "unknown"}) 与当前版本 (${context.packageName}) 不一致"
            }

            finalFile.delete()
            check(partFile.renameTo(finalFile)) { "写入本地更新缓存失败" }
            return finalFile
        } catch (t: Throwable) {
            partFile.delete()
            throw t
        } finally {
            conn.disconnect()
        }
    }

    private fun cleanupStalePartFiles() {
        runCatching {
            if (!updateDir.isDirectory) return
            updateDir.listFiles()?.forEach { f ->
                if (f.name.endsWith(".part") || (System.currentTimeMillis() - f.lastModified() > 3L * 24L * 3600L * 1000L)) {
                    f.delete()
                }
            }
        }
    }

    private companion object {
        const val PREFS_NAME = "voxfigura_app_updater"
        const val KEY_SOURCE_MODE = "source_mode"
        const val KEY_DISMISSED_VERSION = "dismissed_version"
        const val KEY_LAST_AUTO_CHECK_AT = "last_auto_check_at"
    }
}
