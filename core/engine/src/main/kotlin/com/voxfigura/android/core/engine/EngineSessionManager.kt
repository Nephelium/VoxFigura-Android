package com.voxfigura.android.core.engine

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.ComponentCallbacks2
import android.os.Build
import android.util.Log
import com.voxfigura.android.core.assets.PackManager
import com.voxfigura.android.core.nativedsp.NativeDspBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class ModelSlotSpec(
    val name: String,
    val slug: String,
    val assetId: String,
    val relPath: String,
    val fallbackParams: Long,
    val role: String,
    val contractSummary: String,
    val isBundledAsset: Boolean = false,
    val defaultIntraOpThreads: Int = 2,
)

data class ModelSlotRuntimeStatus(
    val name: String,
    val slug: String,
    val assetId: String,
    val relPath: String,
    val available: Boolean,
    val enabled: Boolean,
    val loaded: Boolean,
    val inMemory: Boolean,
    val source: String,
    val externalPath: String?,
    val externalLabel: String?,
    val fileBytes: Long,
    val params: Long,
    val role: String,
    val contractSummary: String,
    val loadMs: Double?,
)

data class RuntimeDiagnosticInfo(
    val primaryAbi: String,
    val ortVersion: String,
    val xnnpackSupported: Boolean,
    val nativeDspAvailable: Boolean,
    val nativeDspAbi: String,
    val nativeDspTag: String,
    val estimatedLoadedRamMb: Double,
)

/**
 * Owns all `OrtEnvironment` & `OrtSession` lifecycles across the app.
 * Uses file-path mmap (zero ByteArray copy), XNNPACK EP when supported,
 * disables memory pattern arena growth for variable-length phoneme/frame tensors,
 * ref-counts in-flight inference calls to prevent concurrent eviction crashes,
 * and maintains an LRU budget <= 220 MB RAM.
 */
class EngineSessionManager(
    private val packManager: PackManager,
    private val maxEstimatedRamBytes: Long = 220L * 1024L * 1024L,
) {
    private val env: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }
    private val mutex = Mutex()
    private val warmupMutex = Mutex()
    private val startupWarmupCompleted = AtomicBoolean(false)

    private data class CachedSession(
        val key: String,
        val session: OrtSession,
        val estimatedRamBytes: Long,
        var activeRefs: Int = 0,
        var pendingClose: Boolean = false,
    )

    private val lru = LinkedHashMap<String, CachedSession>(8, 0.75f, true)
    private val currentRamBytes = AtomicLong(0L)
    private val slotEnabled = ConcurrentHashMap<String, Boolean>()
    private val externalFiles = ConcurrentHashMap<String, Pair<File, String?>>()
    private val lastLoadMs = ConcurrentHashMap<String, Double>()

    private val xnnpackAvailable: Boolean by lazy { probeXnnpack() }

    @Volatile
    private var xnnpackDisableRuntimeFallback: Boolean = false

    private fun probeXnnpack(): Boolean {
        return runCatching {
            OrtSession.SessionOptions().use { opts ->
                opts.addXnnpack(mapOf("intra_op_num_threads" to "2"))
            }
            true
        }.getOrDefault(false)
    }

    private val keyCreationLocks = ConcurrentHashMap<String, Mutex>()
    private val keyLocksGuard = Any()

    private fun mutexForKey(key: String): Mutex =
        keyCreationLocks.computeIfAbsent(key) { Mutex() }

    internal suspend fun <T> withSession(
        assetFile: File,
        intraOpThreads: Int = 2,
        estimatedRamMultiplier: Double = DEFAULT_MMAP_RAM_MULTIPLIER,
        block: suspend (OrtEnvironment, OrtSession) -> T,
    ): T {
        val key = "${assetFile.absolutePath}:$intraOpThreads"
        val existingEntry = mutex.withLock {
            val existing = lru[key]
            if (existing != null) {
                existing.activeRefs++
            }
            existing
        }
        val entry = existingEntry ?: mutexForKey(key).withLock {
            val doubleChecked = mutex.withLock {
                val existing = lru[key]
                if (existing != null) {
                    existing.activeRefs++
                }
                existing
            }
            if (doubleChecked != null) {
                doubleChecked
            } else {
                val estRam = (assetFile.length().toDouble() * estimatedRamMultiplier)
                    .toLong()
                    .coerceAtLeast(1_048_576L)
                mutex.withLock { evictToFitLocked(estRam) }
                val session = withContext(Dispatchers.IO) {
                    val opts = buildSessionOptions(intraOpThreads)
                    opts.use { env.createSession(assetFile.absolutePath, it) }
                }
                mutex.withLock {
                    val raced = lru[key]
                    if (raced != null) {
                        runCatching { session.close() }
                        raced.activeRefs++
                        raced
                    } else {
                        CachedSession(key, session, estRam, activeRefs = 1).also {
                            lru[key] = it
                            currentRamBytes.addAndGet(estRam)
                        }
                    }
                }
            }
        }
        return try {
            block(env, entry.session)
        } finally {
            mutex.withLock {
                entry.activeRefs = (entry.activeRefs - 1).coerceAtLeast(0)
                if (entry.pendingClose && entry.activeRefs == 0) {
                    runCatching { entry.session.close() }
                    currentRamBytes.updateAndGet { cur -> (cur - entry.estimatedRamBytes).coerceAtLeast(0L) }
                }
            }
        }
    }

    internal suspend fun swiftF0ModelFile(): File = swiftF0ModelFilePublic()

    internal suspend fun resolvePackModelFile(assetId: String): File? = resolveModelFilePublic(assetId)

    suspend fun swiftF0ModelFilePublic(): File {
        if (slotEnabled["swift-f0.onnx"] == false) {
            error("SwiftF0 模型已被卸载或禁用")
        }
        val ext = externalFiles["swift-f0.onnx"]?.first ?: externalFiles["SwiftF0.onnx"]?.first
        if (ext != null && ext.isFile && ext.length() > 0L) return ext
        return packManager.bundledAssetFile("models/swift-f0.onnx", "swift-f0.onnx")
    }

    suspend fun resolveModelFilePublic(assetId: String): File? {
        if (slotEnabled[assetId] == false) return null
        val ext = externalFiles[assetId]?.first
        if (ext != null && ext.isFile && ext.length() > 0L) return ext
        return if (assetId == "swift-f0.onnx" || assetId == "SwiftF0.onnx") {
            packManager.bundledAssetFile("models/swift-f0.onnx", "swift-f0.onnx")
        } else {
            packManager.resolveModelFile(assetId)
        }
    }

    fun defaultThreadsFor(assetId: String): Int =
        CANONICAL_SLOTS.firstOrNull { it.assetId.equals(assetId, ignoreCase = true) }?.defaultIntraOpThreads ?: 2

    fun isSlotAvailableFast(assetId: String): Boolean {
        if (slotEnabled[assetId] == false) return false
        val ext = externalFiles[assetId]?.first
        if (ext != null && ext.isFile && ext.length() > 0L) return true
        return packManager.peekModelAvailability(assetId).first
    }

    private fun isKeyMatchingSlotLocked(assetId: String, externalPath: String?, lruKey: String): Boolean {
        val pathPart = lruKey.substringBeforeLast(':')
        val fileName = File(pathPart).name
        return fileName.equals(assetId, ignoreCase = true) ||
            (externalPath != null && pathPart == externalPath)
    }

    suspend fun isModelLoadedInMemory(assetId: String): Boolean {
        val needle = externalFiles[assetId]?.first?.absolutePath
        return mutex.withLock {
            lru.values.any { entry ->
                !entry.pendingClose && isKeyMatchingSlotLocked(assetId, needle, entry.key)
            }
        }
    }

    suspend fun warmLoadModel(assetId: String, intraOpThreads: Int = defaultThreadsFor(assetId)): Long {
        slotEnabled[assetId] = true
        val modelFile = resolveModelFilePublic(assetId)
            ?: error("模型文件未就绪或已被禁用: $assetId")
        check(slotEnabled[assetId] != false) { "模型已被并发卸载: $assetId" }
        val t0 = System.nanoTime()
        withSession(modelFile, intraOpThreads = intraOpThreads) { _, _ -> }
        if (slotEnabled[assetId] == false) {
            unloadModel(assetId)
            error("模型已被并发卸载: $assetId")
        }
        val ms = (System.nanoTime() - t0) / 1_000_000.0
        lastLoadMs[assetId] = ms
        return ms.toLong()
    }

    /**
     * Background startup staging + ORT warm-loading so bundled models (`swift-f0.onnx` in all flavors,
     * plus all 8 core ONNX slots in `offlineFull` or already-downloaded `lite` packs) become ready automatically.
     */
    suspend fun prepareAndWarmBundledModels(bundledOfflineModels: Boolean) = withContext(Dispatchers.IO) {
        if (startupWarmupCompleted.get()) return@withContext
        warmupMutex.withLock {
            if (startupWarmupCompleted.get()) return@withContext
            val priorityOrder = listOf(
                "swift-f0.onnx",
                "Text2Prosody-Lite.onnx",
                "IPA2Tract-Lite.onnx",
                "Tract2Area-Proxy.onnx",
                "Tract2Vox-Lite.onnx",
                "Vox2Spk-Lite.onnx",
                "Vox2Tract-Lite.onnx",
                "Vox2Align-Lite.onnx",
                "DPDFNet.onnx",
            )
            for (assetId in priorityOrder) {
                if (slotEnabled[assetId] == false) continue
                val shouldWarm = assetId == "swift-f0.onnx" ||
                    bundledOfflineModels ||
                    packManager.peekModelAvailability(assetId).first
                if (!shouldWarm) continue
                try {
                    warmLoadModel(assetId, defaultThreadsFor(assetId))
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.w("VoxFigura", "Startup warmup skipped $assetId: ${t.message}")
                }
            }
            startupWarmupCompleted.set(true)
        }
    }

    suspend fun unloadModel(assetId: String) {
        slotEnabled[assetId] = false
        val extPath = externalFiles[assetId]?.first?.absolutePath
        mutex.withLock {
            val it = lru.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next().value
                if (isKeyMatchingSlotLocked(assetId, extPath, entry.key)) {
                    if (entry.activeRefs == 0) {
                        runCatching { entry.session.close() }
                        currentRamBytes.updateAndGet { cur -> (cur - entry.estimatedRamBytes).coerceAtLeast(0L) }
                    } else {
                        entry.pendingClose = true
                    }
                    it.remove()
                }
            }
        }
    }

    suspend fun evictByAssetIds(assetIds: Set<String>) {
        if (assetIds.isEmpty()) return
        for (assetId in assetIds) {
            unloadModel(assetId)
        }
    }

    suspend fun resetModel(assetId: String) {
        unloadModel(assetId)
        externalFiles.remove(assetId)
        slotEnabled[assetId] = true
    }

    suspend fun mountExternalModel(assetId: String, file: File, label: String? = null) {
        require(file.isFile && file.length() > 0L) { "无效外部模型文件: ${file.absolutePath}" }
        unloadModel(assetId)
        externalFiles[assetId] = file to (label ?: file.name)
        slotEnabled[assetId] = true
    }

    fun findSlotSpec(nameOrSlugOrAsset: String): ModelSlotSpec? {
        val q = nameOrSlugOrAsset.trim()
        return CANONICAL_SLOTS.firstOrNull { spec ->
            spec.name.equals(q, ignoreCase = true) ||
                spec.slug.equals(q, ignoreCase = true) ||
                spec.assetId.equals(q, ignoreCase = true)
        }
    }

    suspend fun listModelSlotStatuses(): List<ModelSlotRuntimeStatus> = withContext(Dispatchers.IO) {
        val activeKeys = mutex.withLock {
            lru.values.filter { !it.pendingClose }.map { it.key }
        }
        CANONICAL_SLOTS.map { spec ->
            val extPair = externalFiles[spec.assetId]
            val available: Boolean
            val fileBytes: Long
            if (extPair != null && extPair.first.isFile && extPair.first.length() > 0L) {
                available = true
                fileBytes = extPair.first.length()
            } else {
                val (avail, bytes) = packManager.peekModelAvailability(spec.assetId)
                available = avail
                fileBytes = bytes
            }
            val enabled = slotEnabled[spec.assetId] != false
            val loaded = available && enabled
            val needle = extPair?.first?.absolutePath
            val inMemory = activeKeys.any { key -> isKeyMatchingSlotLocked(spec.assetId, needle, key) }
            ModelSlotRuntimeStatus(
                name = spec.name,
                slug = spec.slug,
                assetId = spec.assetId,
                relPath = spec.relPath,
                available = available,
                enabled = enabled,
                loaded = loaded,
                inMemory = inMemory,
                source = if (extPair != null) "external" else "builtin",
                externalPath = extPair?.first?.absolutePath,
                externalLabel = extPair?.second,
                fileBytes = fileBytes,
                params = spec.fallbackParams,
                role = spec.role,
                contractSummary = spec.contractSummary,
                loadMs = lastLoadMs[spec.assetId],
            )
        }
    }

    companion object {
        // ORT mmap with enableMemoryPattern = false keeps model weights in kernel page cache;
        // 1.25x accounts for graph + minimal ephemeral arena while keeping all 9 slots (~200 MiB) <= 220 MiB budget.
        internal const val DEFAULT_MMAP_RAM_MULTIPLIER = 1.25
        val CANONICAL_SLOTS: List<ModelSlotSpec> = listOf(
            ModelSlotSpec(
                name = "Vox2Tract-Lite",
                slug = "vox2tract_lite",
                assetId = "Vox2Tract-Lite.onnx",
                relPath = "models/Vox2Tract-Lite/vox2tract_lite.onnx",
                fallbackParams = 11_850_000L,
                role = "从 50 Hz 声学帧与宽域 F0 反演 M33 连续构音声门轨迹",
                contractSummary = "M33-Inv: 165-mel + 4-pitch -> M33 norm",
            ),
            ModelSlotSpec(
                name = "Vox2Align-Lite v2",
                slug = "vox2align_lite_v2",
                assetId = "Vox2Align-Lite.onnx",
                relPath = "models/Vox2Align-Lite/vox2align_lite_v2.onnx",
                fallbackParams = 19_300_000L,
                role = "端侧多语种音素 CTC 与语音端点强制对齐模型",
                contractSummary = "CTC-Align: 帧级音素后验与语音门控",
            ),
            ModelSlotSpec(
                name = "IPA2Tract-Lite",
                slug = "ipa2tract_lite",
                assetId = "IPA2Tract-Lite.onnx",
                relPath = "models/IPA2Tract-Lite/ipa2tract_lite.onnx",
                fallbackParams = 11_110_000L,
                role = "由音素音韵特征与锚点求解 50 Hz 协同构音与声门轨迹",
                contractSummary = "M33-Artic: cond_108 -> m33_norm",
            ),
            ModelSlotSpec(
                name = "Tract2Vox-Lite",
                slug = "tract2vox_lite",
                assetId = "Tract2Vox-Lite.onnx",
                relPath = "models/Tract2Vox-Lite/tract2vox_lite.onnx",
                fallbackParams = 22_370_000L,
                role = "33 维声道声门轨迹与 512 维声纹联合驱动的 24 kHz 宽带神经声码器",
                contractSummary = "M33-24k: 24 kHz 混合时域 FIR 声码器",
            ),
            ModelSlotSpec(
                name = "Vox2Spk-Lite",
                slug = "vox2spk_lite",
                assetId = "Vox2Spk-Lite.onnx",
                relPath = "models/Vox2Spk-Lite/vox2spk_lite.onnx",
                fallbackParams = 4_600_000L,
                role = "512 维说话人声纹音色特征编码器",
                contractSummary = "SpkEmb: 80-mel -> L2-norm 512-dim",
            ),
            ModelSlotSpec(
                name = "DPDFNet",
                slug = "dpdfnet",
                assetId = "DPDFNet.onnx",
                relPath = "ptb/resources/neural/dpdfnet2_48khz_hr.onnx",
                fallbackParams = 2_582_352L,
                role = "48 kHz 高解析擦音保护语音增强降噪模型",
                contractSummary = "48k-Enh: 960-DFT 实时擦音保护降噪",
            ),
            ModelSlotSpec(
                name = "Text2Prosody-Lite",
                slug = "text2prosody_lite",
                assetId = "Text2Prosody-Lite.onnx",
                relPath = "models/Text2Prosody-Lite/text2prosody_lite.onnx",
                fallbackParams = 6_370_000L,
                role = "多语种文本音素序列时长、停顿与基频轮廓韵律预测模型",
                contractSummary = "Prosody: dur + 3pt F0 + pause",
            ),
            ModelSlotSpec(
                name = "Tract2Area-Proxy",
                slug = "tract2area_proxy",
                assetId = "Tract2Area-Proxy.onnx",
                relPath = "models/IPA2Tract-Lite/tract2area_proxy.onnx",
                fallbackParams = 1_512_632L,
                role = "20 维声道几何参数至喉口各区截面最小面积代理模型",
                contractSummary = "AreaProxy: tract20_norm -> area_cm2[4]",
                defaultIntraOpThreads = 1,
            ),
            ModelSlotSpec(
                name = "SwiftF0",
                slug = "swiftf0",
                assetId = "swift-f0.onnx",
                relPath = "ptb/resources/neural/swift-f0-0.3.0.onnx",
                fallbackParams = 29_861L,
                role = "135 KB 内置高精轻量化基频与清浊检测前端",
                contractSummary = "F0-Front: 16k -> wide F0",
                isBundledAsset = true,
                defaultIntraOpThreads = 1,
            ),
        )
    }

    /**
     * Safe `:core:engine` facade for native C++17 qTA3 evaluation so UI modules never touch JNI directly.
     */
    suspend fun runQtaProbe(
        targets: DoubleArray,
        dtSec: Double = 0.005,
        tauSec: Double = 0.022,
    ): DoubleArray = withContext(Dispatchers.Default) {
        NativeDspBridge.qta3rdOrder1D(targets, dtSec, tauSec)
    }

    suspend fun releaseIdle(keepKeys: Set<String> = emptySet()) = mutex.withLock {
        val it = lru.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next().value
            if (entry.key !in keepKeys && entry.activeRefs == 0) {
                runCatching { entry.session.close() }
                currentRamBytes.updateAndGet { cur -> (cur - entry.estimatedRamBytes).coerceAtLeast(0L) }
                it.remove()
            }
        }
    }

    suspend fun onTrimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            releaseIdle()
        }
    }

    fun diagnosticInfo(): RuntimeDiagnosticInfo {
        val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"
        return RuntimeDiagnosticInfo(
            primaryAbi = abi,
            ortVersion = env.version ?: "unknown",
            xnnpackSupported = xnnpackAvailable && !xnnpackDisableRuntimeFallback,
            nativeDspAvailable = NativeDspBridge.isAvailable,
            nativeDspAbi = NativeDspBridge.abi(),
            nativeDspTag = NativeDspBridge.engineTag(),
            estimatedLoadedRamMb = currentRamBytes.get() / (1024.0 * 1024.0),
        )
    }

    private fun buildSessionOptions(intraOpThreads: Int): OrtSession.SessionOptions {
        val threads = intraOpThreads.coerceIn(1, 4)
        val opts = OrtSession.SessionOptions()
        opts.setMemoryPatternOptimization(false)
        opts.setInterOpNumThreads(1)
        opts.setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
        val useXnnpack = xnnpackAvailable && !xnnpackDisableRuntimeFallback
        if (useXnnpack) {
            opts.setIntraOpNumThreads(1)
            runCatching {
                opts.addConfigEntry("session.intra_op.allow_spinning", "0")
                opts.addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
            }.onFailure {
                xnnpackDisableRuntimeFallback = true
                opts.setIntraOpNumThreads(threads)
            }
        } else {
            opts.setIntraOpNumThreads(threads)
        }
        return opts
    }

    private fun evictToFitLocked(neededBytes: Long) {
        // Pass 1: evict only idle LRU sessions first
        val idleIt = lru.entries.iterator()
        while (idleIt.hasNext() && currentRamBytes.get() + neededBytes > maxEstimatedRamBytes) {
            val victim = idleIt.next().value
            if (victim.activeRefs == 0) {
                runCatching { victim.session.close() }
                currentRamBytes.updateAndGet { cur -> (cur - victim.estimatedRamBytes).coerceAtLeast(0L) }
                idleIt.remove()
            }
        }
        // Pass 2: if still above budget, retire remaining oldest entries once their active call returns
        // Note: RAM is reclaimed when activeRefs drops to 0 and entry.session.close() executes.
        val activeIt = lru.entries.iterator()
        while (activeIt.hasNext() && currentRamBytes.get() + neededBytes > maxEstimatedRamBytes) {
            val victim = activeIt.next().value
            victim.pendingClose = true
            activeIt.remove()
        }
    }
}
