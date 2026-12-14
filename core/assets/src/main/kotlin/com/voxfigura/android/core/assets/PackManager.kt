package com.voxfigura.android.core.assets

import android.content.Context
import android.net.Uri
import com.voxfigura.android.core.domain.ModelPackId
import com.voxfigura.android.core.domain.PackInstallState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

object Sha256Verifier {
    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun verify(file: File, expectedSha256: String, expectedBytes: Long? = null): Boolean {
        if (!file.isFile) return false
        if (expectedBytes != null && file.length() != expectedBytes) return false
        return sha256(file).equals(expectedSha256, ignoreCase = true)
    }
}

/**
 * Manages APK-bundled (`offlineFull`) and on-demand (`lite` / local SAF override) model packs,
 * using `noBackupFilesDir` to avoid Android Auto Backup bloat and supporting multi-mirror Range resume.
 */
class PackManager(private val context: Context) {

    private val prefs by lazy {
        context.getSharedPreferences("voxfigura_prefs", Context.MODE_PRIVATE)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeDownloadJobs = ConcurrentHashMap<ModelPackId, Job>()
    private val stagingMutex = Mutex()
    private val refreshMutex = Mutex()

    @Volatile
    var onAssetsChanged: (suspend (Set<String>) -> Unit)? = null

    private data class VerifiedStamp(val length: Long, val lastModified: Long)
    private val verifiedCache = ConcurrentHashMap<String, VerifiedStamp>()

    private val packsRoot: File by lazy {
        File(context.noBackupFilesDir, "voxfigura_packs").apply { mkdirs() }
    }

    private val assetReader = BundledAssetReader(context)

    val manifest: UpstreamLockManifest by lazy {
        val raw = context.assets.open("voxfigura/upstream-lock.json").bufferedReader(Charsets.UTF_8).use {
            it.readText()
        }
        UpstreamLockParser.parse(raw)
    }

    private val bundledModelIds: Set<String> by lazy {
        context.assets.list("voxfigura/models")?.toSet().orEmpty()
    }

    private val _states = MutableStateFlow<Map<ModelPackId, PackInstallState>>(emptyMap())
    val states: StateFlow<Map<ModelPackId, PackInstallState>> = _states.asStateFlow()

    private val _voiceCloneConsentAccepted = MutableStateFlow(
        prefs.getBoolean(KEY_VOICE_CLONE_CONSENT, false),
    )
    val voiceCloneConsentAccepted: StateFlow<Boolean> = _voiceCloneConsentAccepted.asStateFlow()

    fun setVoiceCloneConsentAccepted(accepted: Boolean) {
        prefs.edit().putBoolean(KEY_VOICE_CLONE_CONSENT, accepted).apply()
        _voiceCloneConsentAccepted.value = accepted
    }

    fun isBundledAssetPresent(assetId: String): Boolean = assetId in bundledModelIds

    fun expectedBytesFor(assetId: String): Long {
        manifest.ondemand.firstOrNull { it.id.equals(assetId, ignoreCase = true) }?.let { return it.bytes }
        manifest.bundled.firstOrNull {
            it.targetRel.equals("models/$assetId", ignoreCase = true) ||
                it.id.equals(assetId, ignoreCase = true)
        }?.let { return it.targetBytes }
        return 0L
    }

    /**
     * Fast non-blocking availability probe for UI/status endpoints: checks already-extracted verified files
     * or APK-bundled asset presence without stalling the request thread to decompress 160 MiB of ONNX files.
     */
    fun peekModelAvailability(assetId: String): Pair<Boolean, Long> {
        if (assetId.equals("swift-f0.onnx", ignoreCase = true) || assetId.equals("SwiftF0.onnx", ignoreCase = true)) {
            val bundledFile = File(packsRoot, "bundled/swift-f0.onnx")
            val expected = expectedBytesFor("swift-f0.onnx")
            if (bundledFile.isFile && bundledFile.length() > 0L) {
                return true to bundledFile.length()
            }
            val present = isBundledAssetPresent("swift-f0.onnx")
            return present to (if (present) expected else 0L)
        }
        val spec = manifest.ondemand.firstOrNull { it.id.equals(assetId, ignoreCase = true) }
            ?: return false to 0L
        val target = safePackTarget(spec.id)
        if (target.isFile && target.length() == spec.bytes) {
            return true to target.length()
        }
        if (isBundledAssetPresent(spec.id)) {
            return true to spec.bytes
        }
        return false to 0L
    }

    fun assetsFor(packId: ModelPackId): List<OndemandAssetSpec> =
        manifest.ondemand.filter { it.packId == packId.id }

    fun totalBytesFor(packId: ModelPackId): Long =
        assetsFor(packId).sumOf { it.bytes }

    /**
     * Non-blocking async initialization suitable for cold start (avoids SHA-256 I/O on Main Thread).
     */
    fun refreshAllStatesAsync() {
        scope.launch { refreshAllStates() }
    }

    suspend fun refreshAllStates() = withContext(Dispatchers.IO) {
        refreshMutex.withLock {
            if (activeDownloadJobs.isEmpty()) {
                runCatching {
                    packsRoot.listFiles()?.forEach { f ->
                        if (f.isFile && (f.name.endsWith(".part") || f.name.endsWith(".tmp"))) {
                            f.delete()
                        }
                    }
                }
            }
            val current = _states.value
            val next = ModelPackId.entries.associateWith { packId ->
                val prev = current[packId]
                if (prev is PackInstallState.Downloading || prev is PackInstallState.Verifying) {
                    return@associateWith prev
                }
                computePackState(packId)
            }
            _states.value = next
        }
    }

    private fun computePackState(packId: ModelPackId): PackInstallState {
        val specs = assetsFor(packId)
        if (specs.isEmpty()) return PackInstallState.NotInstalled
        val total = specs.sumOf { it.bytes }
        val allInFilesDir = specs.all { spec -> isVerifiedInPacksDir(spec) }
        if (allInFilesDir) {
            return PackInstallState.Installed(totalBytes = total, isBundled = false)
        }
        val allBundled = specs.all { spec -> isBundledAssetPresent(spec.id) }
        if (allBundled) {
            return PackInstallState.Installed(totalBytes = total, isBundled = true)
        }
        return PackInstallState.NotInstalled
    }

    private fun safePackTarget(fileName: String): File {
        val rootCanonical = packsRoot.canonicalFile
        val candidate = File(rootCanonical, fileName).canonicalFile
        require(candidate.path.startsWith(rootCanonical.path + File.separator)) {
            "Unsafe pack path: $fileName"
        }
        return candidate
    }

    private fun isVerifiedInPacksDir(spec: OndemandAssetSpec): Boolean {
        val target = safePackTarget(spec.id)
        if (!target.isFile || target.length() != spec.bytes) {
            verifiedCache.remove(spec.id)
            return false
        }
        val cached = verifiedCache[spec.id]
        if (cached != null && cached.length == target.length() && cached.lastModified == target.lastModified()) {
            return true
        }
        val ok = Sha256Verifier.verify(target, spec.sha256, spec.bytes)
        if (ok) {
            verifiedCache[spec.id] = VerifiedStamp(target.length(), target.lastModified())
        } else {
            verifiedCache.remove(spec.id)
        }
        return ok
    }

    /**
     * Returns an mmap-ready local File for `assetId`: prefers verified local override / extracted cache,
     * falling back to extracting once from `assets/voxfigura/models/$assetId` if bundled (`offlineFull`).
     */
    suspend fun resolveModelFile(assetId: String): File? = withContext(Dispatchers.IO) {
        val spec = manifest.ondemand.firstOrNull { it.id == assetId } ?: return@withContext null
        if (isVerifiedInPacksDir(spec)) {
            return@withContext safePackTarget(spec.id)
        }
        if (!isBundledAssetPresent(spec.id)) {
            return@withContext null
        }
        stagingMutex.withLock {
            if (isVerifiedInPacksDir(spec)) {
                return@withLock safePackTarget(spec.id)
            }
            val out = safePackTarget(spec.id)
            out.parentFile?.mkdirs()
            val tmp = File.createTempFile("${spec.id}.", ".stage", packsRoot)
            try {
                context.assets.open("voxfigura/models/${spec.id}").use { input ->
                    FileOutputStream(tmp).use { output -> input.copyTo(output, 64 * 1024) }
                }
                check(Sha256Verifier.verify(tmp, spec.sha256, spec.bytes)) {
                    "内置模型校验失败: ${spec.id}"
                }
                check(tmp.renameTo(out)) { "无法解压内置模型 ${spec.id}" }
                verifiedCache[spec.id] = VerifiedStamp(out.length(), out.lastModified())
                out
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }
    }

    suspend fun bundledAssetFile(assetRelativePath: String, targetName: String): File = withContext(Dispatchers.IO) {
        val lockedSpec = manifest.bundled.firstOrNull { it.targetRel == assetRelativePath }
        val cleanName = targetName.replace('/', '_').replace("..", "_")
        val out = File(packsRoot, "bundled/$cleanName")
        stagingMutex.withLock {
            val cached = verifiedCache["bundled:$cleanName"]
            if (out.isFile && out.length() > 0L) {
                val expectedSha = lockedSpec?.targetSha256.orEmpty()
                val expectedBytes = lockedSpec?.targetBytes ?: 0L
                val sizeOk = expectedBytes <= 0L || out.length() == expectedBytes
                if (sizeOk && cached != null && cached.length == out.length() && cached.lastModified == out.lastModified()) {
                    return@withLock out
                }
                if (sizeOk && (expectedSha.isEmpty() || Sha256Verifier.verify(out, expectedSha, expectedBytes))) {
                    verifiedCache["bundled:$cleanName"] = VerifiedStamp(out.length(), out.lastModified())
                    return@withLock out
                }
            }
            out.parentFile?.mkdirs()
            val tmp = File.createTempFile("$cleanName.", ".stage", out.parentFile)
            try {
                context.assets.open("voxfigura/$assetRelativePath").use { input ->
                    FileOutputStream(tmp).use { output -> input.copyTo(output) }
                }
                if (lockedSpec != null && lockedSpec.targetSha256.isNotEmpty()) {
                    check(Sha256Verifier.verify(tmp, lockedSpec.targetSha256, lockedSpec.targetBytes)) {
                        "Bundled asset SHA-256 mismatch: $assetRelativePath"
                    }
                }
                check(tmp.renameTo(out)) { "Failed to stage bundled asset $assetRelativePath" }
                verifiedCache["bundled:$cleanName"] = VerifiedStamp(out.length(), out.lastModified())
                out
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }
    }

    fun startDownload(packId: ModelPackId) {
        if (activeDownloadJobs[packId]?.isActive == true) return
        val job = scope.launch {
            try {
                downloadPack(packId)
            } finally {
                activeDownloadJobs.remove(packId)
            }
        }
        activeDownloadJobs[packId] = job
    }

    fun cancelDownload(packId: ModelPackId) {
        activeDownloadJobs.remove(packId)?.cancel()
        refreshAllStatesAsync()
    }

    suspend fun downloadPack(packId: ModelPackId): Result<Unit> = withContext(Dispatchers.IO) {
        val specs = assetsFor(packId)
        if (specs.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("Unknown pack: ${packId.id}"))
        }
        val totalBytes = specs.sumOf { it.bytes }
        var completedBytes = 0L

        try {
            for (spec in specs) {
                ensureActive()
                val dst = safePackTarget(spec.id)
                if (isVerifiedInPacksDir(spec)) {
                    completedBytes += spec.bytes
                    continue
                }
                val part = safePackTarget("${spec.id}.part")
                downloadVerifiedWithMirrors(spec, part) { currentFileBytes, mirrorLabel ->
                    updateState(
                        packId,
                        PackInstallState.Downloading(
                            bytesDownloaded = completedBytes + currentFileBytes,
                            totalBytes = totalBytes,
                            currentFile = spec.id,
                            mirrorLabel = mirrorLabel,
                        ),
                    )
                }
                updateState(packId, PackInstallState.Verifying)
                check(part.renameTo(dst)) { "无法落盘 ${spec.id}" }
                verifiedCache[spec.id] = VerifiedStamp(dst.length(), dst.lastModified())
                completedBytes += spec.bytes
            }
            updateState(packId, computePackState(packId))
            onAssetsChanged?.invoke(specs.map { it.id }.toSet())
            Result.success(Unit)
        } catch (ce: CancellationException) {
            updateState(packId, computePackState(packId))
            throw ce
        } catch (t: Throwable) {
            updateState(packId, PackInstallState.Failed(t.message ?: "下载失败"))
            Result.failure(t)
        }
    }

    suspend fun importLocalFile(uri: Uri): Result<OndemandAssetSpec> = withContext(Dispatchers.IO) {
        val maxAllowedBytes = (manifest.ondemand.maxOfOrNull { it.bytes } ?: 100_000_000L) + 1024L
        var tmp: File? = null
        try {
            tmp = File.createTempFile("import_", ".part", packsRoot)
            val digest = MessageDigest.getInstance("SHA-256")
            var totalRead = 0L
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tmp).use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        ensureActive()
                        val read = input.read(buf)
                        if (read <= 0) break
                        totalRead += read
                        if (totalRead > maxAllowedBytes) {
                            error("所选文件体积超过最大模型包限制")
                        }
                        digest.update(buf, 0, read)
                        output.write(buf, 0, read)
                    }
                }
            } ?: error("无法读取所选文件")

            val sha = digest.digest().joinToString("") { "%02x".format(it) }
            val matched = manifest.ondemand.firstOrNull {
                it.sha256.equals(sha, ignoreCase = true) && it.bytes == totalRead
            } ?: error("本地文件 SHA-256 与任何锁定资源不匹配 ($sha)")

            val dst = safePackTarget(matched.id)
            check(tmp.renameTo(dst)) { "无法保存导入文件 ${matched.id}" }
            verifiedCache[matched.id] = VerifiedStamp(dst.length(), dst.lastModified())
            refreshAllStates()
            onAssetsChanged?.invoke(setOf(matched.id))
            Result.success(matched)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            if (tmp != null && tmp.exists()) tmp.delete()
        }
    }

    suspend fun removePack(packId: ModelPackId) = withContext(Dispatchers.IO) {
        activeDownloadJobs.remove(packId)?.cancel()
        assetsFor(packId).forEach { spec ->
            safePackTarget(spec.id).delete()
            safePackTarget("${spec.id}.part").delete()
            verifiedCache.remove(spec.id)
        }
        refreshAllStates()
        onAssetsChanged?.invoke(assetsFor(packId).map { it.id }.toSet())
    }

    fun listLicenseAssets(): List<String> =
        manifest.bundled
            .filter { it.category == "license" }
            .map { it.targetRel }
            .sorted()

    suspend fun readLicenseTextAsync(targetRel: String): String = withContext(Dispatchers.IO) {
        context.assets.open("voxfigura/$targetRel").bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    suspend fun readIpaCatalogJson(): String = withContext(Dispatchers.IO) {
        assetReader.readText("catalog/ipa-plus-catalog.json.vfgz")
    }

    suspend fun readBundledAssetText(relUnderVoxfigura: String): String = withContext(Dispatchers.IO) {
        assetReader.readText(relUnderVoxfigura)
    }

    suspend fun readBundledAssetBytes(relUnderVoxfigura: String): ByteArray = withContext(Dispatchers.IO) {
        assetReader.openBytes(relUnderVoxfigura)
    }

    private fun updateState(packId: ModelPackId, state: PackInstallState) {
        _states.update { it + (packId to state) }
    }

    private suspend fun downloadVerifiedWithMirrors(
        spec: OndemandAssetSpec,
        partFile: File,
        onProgress: (Long, String) -> Unit,
    ) {
        var lastError: Throwable? = null
        for (base in manifest.mirrors) {
            currentCoroutineContext().ensureActive()
            val normalizedBase = if (base.endsWith("/")) base else "$base/"
            val fullUrl = normalizedBase + spec.mirrorRel
            val mirrorLabel = if (base.contains("github.io")) "GitHub CDN" else "国内镜像站"
            try {
                downloadResumable(fullUrl, partFile, spec.bytes) { downloaded ->
                    onProgress(downloaded, mirrorLabel)
                }
                if (!Sha256Verifier.verify(partFile, spec.sha256, spec.bytes)) {
                    partFile.delete()
                    error("SHA-256 校验失败 (${spec.id} @ $mirrorLabel)")
                }
                return
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                partFile.delete()
                lastError = t
            }
        }
        throw lastError ?: IllegalStateException("所有镜像源均下载失败: ${spec.id}")
    }

    private suspend fun downloadResumable(
        urlStr: String,
        partFile: File,
        expectedBytes: Long,
        onProgress: (Long) -> Unit,
    ) {
        var existing = if (partFile.exists()) partFile.length() else 0L
        if (existing > expectedBytes) {
            partFile.delete()
            existing = 0L
        }
        if (existing == expectedBytes && expectedBytes > 0L) {
            onProgress(existing)
            return
        }

        val conn = openFollowingRedirects(urlStr, existing)
        try {
            val code = conn.responseCode
            if (code == 416) {
                partFile.delete()
                error("HTTP 416 Range Not Satisfiable")
            }
            if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                error("HTTP $code ($urlStr)")
            }
            val contentRange = conn.getHeaderField("Content-Range")
            val validPartial = code == HttpURLConnection.HTTP_PARTIAL && existing > 0L &&
                (contentRange == null || contentRange.startsWith("bytes $existing-"))
            if (!validPartial && existing > 0L) {
                partFile.delete()
                existing = 0L
            }

            val ctx = currentCoroutineContext()
            conn.inputStream.use { input: InputStream ->
                FileOutputStream(partFile, validPartial).use { output ->
                    val buf = ByteArray(64 * 1024)
                    var total = existing
                    var lastReport = 0L
                    while (true) {
                        ctx.ensureActive()
                        val read = input.read(buf)
                        if (read <= 0) break
                        if (total + read > expectedBytes) {
                            error("响应体超出预期字节数 ($expectedBytes)")
                        }
                        output.write(buf, 0, read)
                        total += read
                        val now = System.currentTimeMillis()
                        if (now - lastReport >= 120L) {
                            lastReport = now
                            onProgress(total)
                        }
                    }
                    if (total != expectedBytes) {
                        error("下载未完成 ($total / $expectedBytes bytes)")
                    }
                    onProgress(total)
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun openFollowingRedirects(startUrl: String, rangeOffset: Long): HttpURLConnection {
        var currentUrl = startUrl
        repeat(6) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 12_000
                readTimeout = 20_000
                instanceFollowRedirects = false
                if (rangeOffset > 0L) {
                    setRequestProperty("Range", "bytes=$rangeOffset-")
                }
            }
            conn.connect()
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                require(!loc.isNullOrBlank()) { "Redirect $code missing Location header" }
                currentUrl = URL(URL(currentUrl), loc).toString()
            } else {
                return conn
            }
        }
        error("Too many redirects for $startUrl")
    }

    private companion object {
        const val KEY_VOICE_CLONE_CONSENT = "voice_clone_consent_accepted"
    }
}
