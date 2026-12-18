package com.voxfigura.android.core.server

import com.voxfigura.android.core.engine.CanonicalM33PoseBank
import com.voxfigura.android.core.engine.CoreSynthesisPipeline
import com.voxfigura.android.core.engine.DpdfNetDenoiser
import com.voxfigura.android.core.engine.EngineSessionManager
import com.voxfigura.android.core.engine.IpaReferenceService
import com.voxfigura.android.core.engine.MirrorInversionPipeline
import com.voxfigura.android.core.engine.SwiftF0Tracker
import com.voxfigura.android.core.engine.VoiceMorphService
import com.voxfigura.android.core.engine.Vox2SpkEncoder
import com.voxfigura.android.core.engine.VtlGeometryEngine
import com.voxfigura.android.core.g2p.QuickJsG2pEngine
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.path
import io.ktor.server.routing.routing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.BindException
import java.security.SecureRandom

data class LocalEngineServices(
    val assetSource: AssetSource,
    val cacheDir: File,
    val appVersionName: String,
    val userDataDir: File? = null,
    val preferredPorts: List<Int> = listOf(0),
    val sessionManager: EngineSessionManager? = null,
    val vtlEngine: VtlGeometryEngine? = null,
    val poseBank: CanonicalM33PoseBank? = null,
    val synthesisPipeline: CoreSynthesisPipeline? = null,
    val ipaReferenceService: IpaReferenceService? = null,
    val voiceMorphService: VoiceMorphService? = null,
    val mirrorPipeline: MirrorInversionPipeline? = null,
    val swiftF0Tracker: SwiftF0Tracker? = null,
    val dpdfNetDenoiser: DpdfNetDenoiser? = null,
    val vox2SpkEncoder: Vox2SpkEncoder? = null,
    val g2pEngine: QuickJsG2pEngine? = null,
    val mcpDictBridge: McpDictBridge? = null,
    val mcpDictFilePicker: McpDictFilePicker? = null,
    val compressedAudioDecoder: CompressedAudioDecoder? = null,
    val mediaEncoderBackend: StudioMediaEncoderBackend? = null,
)

data class StartedServerInfo(
    val port: Int,
    val sessionToken: String,
    val bootNonce: String,
) {
    val baseUrl: String get() = "http://127.0.0.1:$port"
}

/**
 * Process-scoped Ktor CIO loopback HTTP server (`127.0.0.1:0`) exposing VoxFigura's
 * curated static web UI and native/ONNX/QuickJS `/api/...` endpoints with defense-in-depth guards.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LocalEngineServer(
    private val services: LocalEngineServices,
) {
    private val interactiveDispatcher = Dispatchers.Default.limitedParallelism(2)
    private val heavyDispatcher = Dispatchers.Default.limitedParallelism(2)
    private val studioMediaJobManager = StudioMediaJobManager(
        cacheDir = services.cacheDir,
        backend = services.mediaEncoderBackend,
    )
    private val userLexiconBackupStore = UserLexiconBackupStore(
        lexiconDir = File(services.userDataDir ?: File(services.cacheDir, "user-data"), "lexicon"),
    )
    private val lock = Any()

    @Volatile
    private var engine: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null

    @Volatile
    private var startedInfo: StartedServerInfo? = null

    @Volatile
    private var boundPort: Int = 0

    fun ensureStarted(): StartedServerInfo {
        startedInfo?.let { return it }
        synchronized(lock) {
            startedInfo?.let { return it }
            val sessionToken = randomHex(32)
            val bootNonce = randomHex(16)
            boundPort = 0

            val candidatePorts = buildList {
                for (p in services.preferredPorts) {
                    if (p in 1..65535 && p !in this) add(p)
                }
                add(0)
            }

            var startedServer: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
            var actualPort = 0
            var lastBindError: Throwable? = null

            for (candidatePort in candidatePorts) {
                val server = embeddedServer(
                    factory = CIO,
                    configure = {
                        connector {
                            host = "127.0.0.1"
                            port = candidatePort
                        }
                        reuseAddress = true
                        connectionIdleTimeoutSeconds = 600
                    },
                ) {
                    intercept(ApplicationCallPipeline.Plugins) {
                        val allowed = ServerSecurityGuard.enforceRequestGuard(
                            call = call,
                            port = boundPort,
                            expectedToken = sessionToken,
                            expectedBootNonce = bootNonce,
                        )
                        if (!allowed) {
                            finish()
                        }
                    }
                    intercept(ApplicationCallPipeline.Call) {
                        try {
                            proceed()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (err: Exception) {
                            runCatching {
                                android.util.Log.e(
                                    "VoxFigura",
                                    "Unhandled /api error on ${call.request.path()}: ${err.message}",
                                    err,
                                )
                            }
                            if (!call.response.isCommitted && call.request.path().startsWith("/api/")) {
                                ServerSecurityGuard.respondError(
                                    call = call,
                                    status = HttpStatusCode.InternalServerError,
                                    code = "internal_error",
                                    hint = err.message ?: err.javaClass.simpleName,
                                )
                                finish()
                            } else {
                                throw err
                            }
                        }
                    }

                    routing {
                        registerAuxiliaryAndBridgeRoutes(
                            sessionManager = services.sessionManager,
                            cacheDir = services.cacheDir,
                            appVersionName = services.appVersionName,
                            portProvider = { boundPort },
                        )
                        registerUserDataRoutes(
                            store = userLexiconBackupStore,
                        )
                        registerStudioMediaRoutes(
                            cacheDir = services.cacheDir,
                            jobManager = studioMediaJobManager,
                            compressedAudioDecoder = services.compressedAudioDecoder,
                        )
                        registerVtlApiRoutes(
                            services = services,
                            interactiveDispatcher = interactiveDispatcher,
                            heavyDispatcher = heavyDispatcher,
                        )
                        registerModelApiRoutes(
                            services = services,
                            interactiveDispatcher = interactiveDispatcher,
                            heavyDispatcher = heavyDispatcher,
                        )
                        registerM27ApiRoutes(
                            services = services,
                            interactiveDispatcher = interactiveDispatcher,
                            heavyDispatcher = heavyDispatcher,
                        )
                        registerMcpDictApiRoutes(
                            services = services,
                            heavyDispatcher = heavyDispatcher,
                        )
                        // Static catch-all MUST be registered last so /api/* always matches first
                        registerStaticAssetRoutes(
                            assetSource = services.assetSource,
                            sessionToken = sessionToken,
                            bootNonce = bootNonce,
                        )
                    }
                }

                try {
                    server.start(wait = false)
                    actualPort = runBlocking {
                        server.engine.resolvedConnectors().first().port
                    }
                    startedServer = server
                    break
                } catch (err: Exception) {
                    runCatching { server.stop(100L, 300L) }
                    val isBindConflict = generateSequence<Throwable>(err) { it.cause }
                        .any { it is BindException }
                    if (isBindConflict && candidatePort != 0) {
                        lastBindError = err
                        runCatching {
                            android.util.Log.w(
                                "VoxFigura",
                                "Preferred loopback port $candidatePort unavailable, trying next candidate",
                            )
                        }
                        continue
                    }
                    throw err
                }
            }

            val server = startedServer
                ?: throw IllegalStateException("Unable to bind LocalEngineServer loopback port", lastBindError)
            boundPort = actualPort
            engine = server
            return StartedServerInfo(
                port = actualPort,
                sessionToken = sessionToken,
                bootNonce = bootNonce,
            ).also { startedInfo = it }
        }
    }

    suspend fun onTrimMemory(level: Int) {
        services.sessionManager?.onTrimMemory(level)
    }

    fun stop(gracePeriodMillis: Long = 1500L, timeoutMillis: Long = 3000L) {
        synchronized(lock) {
            val current = engine ?: return
            runCatching { studioMediaJobManager.closeAll() }
            runCatching { current.stop(gracePeriodMillis, timeoutMillis) }
            runCatching { services.mcpDictBridge?.close() }
            engine = null
            startedInfo = null
            boundPort = 0
        }
    }

    private companion object {
        fun randomHex(numBytes: Int): String {
            val bytes = ByteArray(numBytes)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}
