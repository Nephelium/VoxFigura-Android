package com.voxfigura.android

import android.app.Application
import android.util.Log
import com.voxfigura.android.core.assets.PackManager
import com.voxfigura.android.core.engine.AudioTrack24kPlayer
import com.voxfigura.android.core.engine.CanonicalM33PoseBank
import com.voxfigura.android.core.engine.CoreSynthesisPipeline
import com.voxfigura.android.core.engine.DpdfNetDenoiser
import com.voxfigura.android.core.engine.EngineSessionManager
import com.voxfigura.android.core.engine.IpaReferenceService
import com.voxfigura.android.core.engine.MicAudioRecorder
import com.voxfigura.android.core.engine.MirrorInversionPipeline
import com.voxfigura.android.core.engine.SwiftF0Tracker
import com.voxfigura.android.core.engine.VoiceMorphService
import com.voxfigura.android.core.engine.Vox2SpkEncoder
import com.voxfigura.android.core.engine.VtlGeometryEngine
import com.voxfigura.android.core.g2p.QuickJsG2pEngine
import com.voxfigura.android.core.server.AndroidAssetSource
import com.voxfigura.android.core.server.AndroidMcpContentOpener
import com.voxfigura.android.core.server.AndroidMcpSqliteDbFactory
import com.voxfigura.android.core.server.AndroidMediaAudioDecoder
import com.voxfigura.android.core.server.AndroidMediaCodecEncoderBackend
import com.voxfigura.android.core.server.LocalEngineServer
import com.voxfigura.android.core.server.LocalEngineServices
import com.voxfigura.android.core.server.McpDictBridge
import com.voxfigura.android.core.server.McpDictFilePicker
import com.voxfigura.android.core.server.McpPickResult
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class VoxFiguraApplication : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val packManager: PackManager by lazy {
        PackManager(this).apply {
            onAssetsChanged = { ids -> sessionManager.evictByAssetIds(ids) }
        }
    }
    val appUpdateManager: AppUpdateManager by lazy { AppUpdateManager(this) }
    val sessionManager: EngineSessionManager by lazy { EngineSessionManager(packManager) }
    val poseBank: CanonicalM33PoseBank by lazy { CanonicalM33PoseBank(packManager) }
    val vtlGeometryEngine: VtlGeometryEngine by lazy { VtlGeometryEngine(packManager, poseBank) }
    val synthesisPipeline: CoreSynthesisPipeline by lazy {
        CoreSynthesisPipeline(
            sessionManager = sessionManager,
            poseBank = poseBank,
            vtlEngine = vtlGeometryEngine,
        )
    }
    val audioPlayer: AudioTrack24kPlayer by lazy { AudioTrack24kPlayer() }
    val swiftF0Tracker: SwiftF0Tracker by lazy { SwiftF0Tracker(sessionManager) }
    val dpdfNetDenoiser: DpdfNetDenoiser by lazy { DpdfNetDenoiser(sessionManager) }
    val vox2SpkEncoder: Vox2SpkEncoder by lazy { Vox2SpkEncoder(this, sessionManager) }
    val mirrorPipeline: MirrorInversionPipeline by lazy {
        MirrorInversionPipeline(
            packManager = packManager,
            sessionManager = sessionManager,
            swiftF0Tracker = swiftF0Tracker,
            dpdfNetDenoiser = dpdfNetDenoiser,
            vtlEngine = vtlGeometryEngine,
        )
    }
    val micRecorder: MicAudioRecorder by lazy { MicAudioRecorder(this) }
    val g2pEngine: QuickJsG2pEngine by lazy { QuickJsG2pEngine(this) }
    val ipaReferenceService: IpaReferenceService by lazy {
        IpaReferenceService(
            packManager = packManager,
            poseBank = poseBank,
            vtlEngine = vtlGeometryEngine,
            synthesisPipeline = synthesisPipeline,
            swiftF0Tracker = swiftF0Tracker,
            vox2SpkEncoder = vox2SpkEncoder,
        )
    }
    val voiceMorphService: VoiceMorphService by lazy {
        VoiceMorphService(
            context = this,
            poseBank = poseBank,
            mirrorPipeline = mirrorPipeline,
            synthesisPipeline = synthesisPipeline,
            vox2SpkEncoder = vox2SpkEncoder,
        )
    }
    private val persistentDataRoot: java.io.File by lazy {
        (noBackupFilesDir ?: filesDir).apply { mkdirs() }
    }

    private fun migrateLegacyMcpDictStorage(targetRoot: java.io.File) {
        val oldDir = java.io.File(cacheDir, "external-lexicons/mcpdict")
        val newDir = java.io.File(targetRoot, "external-lexicons/mcpdict")
        if (!oldDir.isDirectory || newDir.exists()) return
        runCatching {
            newDir.parentFile?.mkdirs()
            if (!oldDir.renameTo(newDir)) {
                oldDir.copyRecursively(newDir, overwrite = false)
                oldDir.deleteRecursively()
            }
            Log.i("VoxFigura", "Migrated MCPDict state from cacheDir to persistent noBackupFilesDir")
        }.onFailure { err ->
            Log.w("VoxFigura", "Legacy MCPDict migration skipped: ${err.message}")
        }
    }

    val mcpDictPickerDelegate = AtomicReference<McpDictFilePicker?>(null)
    val mcpDictBridge: McpDictBridge by lazy {
        migrateLegacyMcpDictStorage(persistentDataRoot)
        McpDictBridge(
            cacheRootDir = persistentDataRoot,
            assetSource = AndroidAssetSource(this),
            dbFactory = AndroidMcpSqliteDbFactory(),
            contentOpener = AndroidMcpContentOpener(this),
        )
    }
    private val forwardingMcpDictPicker = object : McpDictFilePicker {
        override suspend fun pickFile(): McpPickResult {
            val active = mcpDictPickerDelegate.get()
                ?: return McpPickResult.Unsupported("当前界面尚未就绪，请返回应用后再选择文件")
            return active.pickFile()
        }
    }
    val localEngineServer: LocalEngineServer by lazy {
        // Distinct stable preferred loopback ports per flavor so offlineFull and lite can coexist
        // while keeping WebView localStorage/IndexedDB origin constant across cold restarts.
        val preferredPorts = if (BuildConfig.BUNDLED_OFFLINE_MODELS) {
            listOf(47391, 47393, 47395)
        } else {
            listOf(47392, 47394, 47396)
        }
        LocalEngineServer(
            LocalEngineServices(
                assetSource = AndroidAssetSource(this),
                cacheDir = cacheDir,
                appVersionName = BuildConfig.VERSION_NAME,
                userDataDir = java.io.File(persistentDataRoot, "user-data"),
                preferredPorts = preferredPorts,
                sessionManager = sessionManager,
                vtlEngine = vtlGeometryEngine,
                poseBank = poseBank,
                synthesisPipeline = synthesisPipeline,
                ipaReferenceService = ipaReferenceService,
                voiceMorphService = voiceMorphService,
                mirrorPipeline = mirrorPipeline,
                swiftF0Tracker = swiftF0Tracker,
                dpdfNetDenoiser = dpdfNetDenoiser,
                vox2SpkEncoder = vox2SpkEncoder,
                g2pEngine = g2pEngine,
                mcpDictBridge = mcpDictBridge,
                mcpDictFilePicker = forwardingMcpDictPicker,
                compressedAudioDecoder = AndroidMediaAudioDecoder(cacheDir),
                mediaEncoderBackend = AndroidMediaCodecEncoderBackend(cacheDir),
            ),
        )
    }

    override fun onCreate() {
        super.onCreate()
        appScope.launch(Dispatchers.IO) {
            packManager.refreshAllStates()
            mcpDictBridge.ensureRestored()
            val diag = sessionManager.diagnosticInfo()
            Log.i(
                "VoxFigura",
                "AsyncInit flavorOffline=${BuildConfig.BUNDLED_OFFLINE_MODELS} abi=${diag.primaryAbi} ort=${diag.ortVersion} xnnpack=${diag.xnnpackSupported} nativeDsp=${diag.nativeDspAvailable} (${diag.nativeDspAbi})",
            )
            sessionManager.prepareAndWarmBundledModels(BuildConfig.BUNDLED_OFFLINE_MODELS)
            val after = sessionManager.listModelSlotStatuses()
            val warmCount = after.count { it.inMemory }
            Log.i(
                "VoxFigura",
                "StartupWarmup complete: inMemory=$warmCount/${after.size} estRamMb=${"%.1f".format(sessionManager.diagnosticInfo().estimatedLoadedRamMb)}",
            )
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        appScope.launch {
            sessionManager.onTrimMemory(level)
            localEngineServer.onTrimMemory(level)
            g2pEngine.trimMemory()
        }
    }
}
