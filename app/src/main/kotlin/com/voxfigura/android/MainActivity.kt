package com.voxfigura.android

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.voxfigura.android.core.design.VoxFiguraTheme
import com.voxfigura.android.core.design.VoxThemePreset
import com.voxfigura.android.core.server.McpDictFilePicker
import com.voxfigura.android.core.server.McpPickResult
import com.voxfigura.android.core.server.ServerSecurityGuard
import com.voxfigura.android.core.server.StartedServerInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.io.File
import java.io.FileInputStream
import kotlin.math.max
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    private lateinit var app: VoxFiguraApplication
    private lateinit var serverInfo: StartedServerInfo
    private lateinit var orientationPrefs: OrientationPrefsStore
    private lateinit var webView: WebView

    private var showPackManagerState by mutableStateOf(false)
    private var showAppUpdaterState by mutableStateOf(false)
    private var appLocaleState by mutableStateOf(AndroidUiLocale.fromSystemDefault())
    private var defaultOrientation: OrientationMode = OrientationMode.AUTO
    private var tempOrientation: String? = null
    private var lastInsets: WindowInsetsCompat? = null
    private var lastPushedProfileJson: String = ""
    @Volatile
    private var cachedProfileJson: String = ""
    private var pageLoaded = false

    private var activityResumed = false
    private var pendingAudioPermissionRequest: PermissionRequest? = null
    private var pendingGrantedAudioRequest: PermissionRequest? = null
    private var pendingFilePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingExportFile: File? = null
    private var pendingInstallApk: File? = null
    private var pendingMcpPickDeferred: CompletableDeferred<McpPickResult>? = null

    private val mcpDictFileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        val deferred = pendingMcpPickDeferred
        pendingMcpPickDeferred = null
        if (deferred == null) return@registerForActivityResult
        if (uri == null) {
            deferred.complete(McpPickResult.Cancelled)
        } else {
            runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            deferred.complete(McpPickResult.Picked(uri.toString()))
        }
    }

    private val activityMcpPicker = object : McpDictFilePicker {
        override suspend fun pickFile(): McpPickResult {
            val deferred = CompletableDeferred<McpPickResult>()
            val immediateFailure: McpPickResult? = withContext(Dispatchers.Main.immediate) {
                when {
                    pendingMcpPickDeferred != null -> McpPickResult.Conflict("文件选择器已打开，请先完成或取消当前选择")
                    isFinishing || isDestroyed -> McpPickResult.Unsupported("当前窗口已关闭，无法打开文件选择器")
                    else -> {
                        pendingMcpPickDeferred = deferred
                        val launched = runCatching { mcpDictFileLauncher.launch(arrayOf("*/*")) }
                        if (launched.isFailure) {
                            pendingMcpPickDeferred = null
                            McpPickResult.Unsupported(launched.exceptionOrNull()?.message ?: "无法打开系统文件选择器")
                        } else {
                            null
                        }
                    }
                }
            }
            if (immediateFailure != null) return immediateFailure
            return deferred.await()
        }
    }

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val req = pendingAudioPermissionRequest
        pendingAudioPermissionRequest = null
        if (req != null) {
            if (granted) {
                if (activityResumed && ::webView.isInitialized) {
                    webView.post {
                        runCatching { req.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) }
                    }
                } else {
                    pendingGrantedAudioRequest?.deny()
                    pendingGrantedAudioRequest = req
                }
            } else {
                req.deny()
            }
        }
    }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val cb = pendingFilePathCallback
        pendingFilePathCallback = null
        if (cb == null) return@registerForActivityResult
        if (result.resultCode != RESULT_OK || result.data == null) {
            cb.onReceiveValue(null)
            return@registerForActivityResult
        }
        val data = result.data!!
        val uris = ArrayList<Uri>()
        val clip = data.clipData
        if (clip != null && clip.itemCount > 0) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { uris.add(it) }
            }
        } else {
            data.data?.let { uris.add(it) }
        }
        cb.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
    }

    private val safExportLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val srcFile = pendingExportFile
        pendingExportFile = null
        if (result.resultCode != RESULT_OK || result.data?.data == null || srcFile == null || !srcFile.isFile) {
            srcFile?.delete()
            notifyJsExportResult(ok = false, message = appLocaleState.pick("已取消导出", "Export cancelled", "書き出しをキャンセルしました"))
            return@registerForActivityResult
        }
        val targetUri = result.data!!.data!!
        lifecycleScope.launch(Dispatchers.IO) {
            val copyResult = runCatching {
                contentResolver.openOutputStream(targetUri)?.use { out ->
                    FileInputStream(srcFile).use { input ->
                        input.copyTo(out, bufferSize = 65536)
                    }
                } ?: error(appLocaleState.pick("无法打开系统保存流", "Unable to open system output stream", "システムの保存ストリームを開けませんでした"))
            }
            srcFile.delete()
            withContext(Dispatchers.Main) {
                if (copyResult.isSuccess) {
                    notifyJsExportResult(ok = true, message = appLocaleState.pick("已保存导出文件", "Export saved", "ファイルを保存しました"))
                } else {
                    notifyJsExportResult(
                        ok = false,
                        message = copyResult.exceptionOrNull()?.message ?: appLocaleState.pick("保存失败", "Save failed", "保存に失敗しました"),
                    )
                }
            }
        }
    }

    private val unknownSourcesLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        val apk = pendingInstallApk
        pendingInstallApk = null
        if (apk != null && apk.isFile && packageManager.canRequestPackageInstalls()) {
            installDownloadedApk(apk)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        volumeControlStream = AudioManager.STREAM_MUSIC
        enableEdgeToEdge()

        app = application as VoxFiguraApplication
        app.mcpDictPickerDelegate.set(activityMcpPicker)
        orientationPrefs = OrientationPrefsStore(this)
        defaultOrientation = orientationPrefs.load()
        applyRequestedOrientation()

        serverInfo = app.localEngineServer.ensureStarted()

        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
        webView = createConfiguredWebView()
        syncSessionCookie()

        ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { _, insets ->
            lastInsets = insets
            pushDeviceProfileToJs(force = false)
            insets
        }

        webView.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if ((right - left) != (oldRight - oldLeft) || (bottom - top) != (oldBottom - oldTop)) {
                pushDeviceProfileToJs(force = false)
            }
        }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (showPackManagerState) {
                        showPackManagerState = false
                        return
                    }
                    if (showAppUpdaterState) {
                        showAppUpdaterState = false
                        return
                    }
                    if (!::webView.isInitialized) {
                        finish()
                        return
                    }
                    webView.evaluateJavascript(
                        "(function(){return window.__VF_HANDLE_BACK__?window.__VF_HANDLE_BACK__():'exit';})()",
                    ) { result ->
                        val cleaned = result?.trim()?.trim('"')
                        if (cleaned != "handled") {
                            isEnabled = false
                            onBackPressedDispatcher.onBackPressed()
                            isEnabled = true
                        }
                    }
                }
            },
        )

        if (!pageLoaded) {
            pageLoaded = true
            cachedProfileJson = computeCurrentProfile().toJson()
            webView.loadUrl("${serverInfo.baseUrl}/?boot=${serverInfo.bootNonce}")
        }

        setContent {
            VoxFiguraTheme(preset = VoxThemePreset.LIGHT) {
                Box(modifier = Modifier.fillMaxSize()) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { webView },
                    )
                    if (showPackManagerState) {
                        PackManagerSheet(
                            packManager = app.packManager,
                            locale = appLocaleState,
                            onDismiss = { showPackManagerState = false },
                        )
                    }
                    if (showAppUpdaterState) {
                        AppUpdateSheet(
                            updateManager = app.appUpdateManager,
                            locale = appLocaleState,
                            onInstallApk = { apk -> installDownloadedApk(apk) },
                            onOpenUrl = { url ->
                                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                            },
                            onDismiss = { showAppUpdaterState = false },
                        )
                    }
                }
            }
        }

        lifecycleScope.launch {
            val res = app.appUpdateManager.checkForUpdates(manual = false)
            if (app.appUpdateManager.shouldAutoPrompt(res)) {
                showAppUpdaterState = true
            }
        }
    }

    private fun installDownloadedApk(apkFile: File) {
        if (!apkFile.isFile) return
        if (!packageManager.canRequestPackageInstalls()) {
            pendingInstallApk = apkFile
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:$packageName"),
            )
            runCatching { unknownSourcesLauncher.launch(intent) }
            return
        }
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apkFile)
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(installIntent) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createConfiguredWebView(): WebView {
        return WebView(this).apply {
            runCatching {
                val pkg = WebView.getCurrentWebViewPackage()
                Log.i(
                    "VoxFigura",
                    "WebView runtime=${pkg?.packageName ?: "unknown"}/${pkg?.versionName ?: "unknown"} port=${serverInfo.port}",
                )
            }
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            setBackgroundColor(Color.TRANSPARENT)
            overScrollMode = WebView.OVER_SCROLL_NEVER

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                mediaPlaybackRequiresUserGesture = false
                allowFileAccess = false
                allowContentAccess = true
                builtInZoomControls = false
                displayZoomControls = false
                useWideViewPort = true
                loadWithOverviewMode = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            }

            addJavascriptInterface(VoxFiguraAndroidBridge(), "VoxFiguraAndroid")

            setDownloadListener { url, _, contentDisposition, mimeType, _ ->
                if (url.isNullOrBlank()) return@setDownloadListener
                if (url.startsWith("http://127.0.0.1:${serverInfo.port}/")) {
                    val guessed = URLUtil.guessFileName(url, contentDisposition, mimeType)
                    val urlLit = JsonPrimitive(url).toString()
                    val nameLit = JsonPrimitive(guessed).toString()
                    val mimeLit = JsonPrimitive(mimeType ?: "application/octet-stream").toString()
                    post {
                        evaluateJavascript(
                            "if(window.__VF_SAVE_URL_EXPORT__){window.__VF_SAVE_URL_EXPORT__($urlLit,$nameLit,$mimeLit);}",
                            null,
                        )
                    }
                } else if (url.startsWith("http://") || url.startsWith("https://")) {
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                }
            }

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val uri = request?.url ?: return false
                    if (uri.scheme == "http" && uri.host == "127.0.0.1" && uri.port == serverInfo.port) {
                        return false
                    }
                    if (uri.scheme == "http" || uri.scheme == "https" || uri.scheme == "mailto") {
                        runCatching {
                            startActivity(Intent(Intent.ACTION_VIEW, uri))
                        }
                        return true
                    }
                    return true
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    pushDeviceProfileToJs(force = true)
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest?) {
                    val req = request ?: return
                    val originStr = req.origin?.toString()?.trimEnd('/')
                    if (originStr != serverInfo.baseUrl) {
                        req.deny()
                        return
                    }
                    val resources = req.resources ?: emptyArray()
                    if (PermissionRequest.RESOURCE_AUDIO_CAPTURE !in resources) {
                        req.deny()
                        return
                    }
                    val granted = ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        Manifest.permission.RECORD_AUDIO,
                    ) == PackageManager.PERMISSION_GRANTED
                    if (granted) {
                        req.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                    } else {
                        pendingGrantedAudioRequest?.deny()
                        pendingGrantedAudioRequest = null
                        pendingAudioPermissionRequest?.deny()
                        pendingAudioPermissionRequest = req
                        audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                }

                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?,
                ): Boolean {
                    if (filePathCallback == null) return false
                    pendingFilePathCallback?.onReceiveValue(null)
                    pendingFilePathCallback = filePathCallback

                    val allowMulti = fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE
                    val rawAccepts = fileChooserParams?.acceptTypes
                        ?.flatMap { it.split(',') }
                        ?.map { it.trim() }
                        ?.filter { it.isNotEmpty() }
                        .orEmpty()
                    val mimeMap = MimeTypeMap.getSingleton()
                    var hasUnmappedExt = false
                    val resolvedMimes = buildList {
                        for (tok in rawAccepts) {
                            if (tok.contains('/')) {
                                add(tok)
                            } else if (tok.startsWith('.')) {
                                val ext = tok.removePrefix(".").lowercase()
                                val m = mimeMap.getMimeTypeFromExtension(ext)
                                if (m != null) add(m) else hasUnmappedExt = true
                            }
                        }
                    }.distinct()
                    val effectiveMimes = if (hasUnmappedExt) emptyList() else resolvedMimes

                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = if (effectiveMimes.size == 1) effectiveMimes.first() else "*/*"
                        if (effectiveMimes.size > 1) {
                            putExtra(Intent.EXTRA_MIME_TYPES, effectiveMimes.toTypedArray())
                        }
                        if (allowMulti) {
                            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        }
                    }
                    return runCatching {
                        fileChooserLauncher.launch(intent)
                        true
                    }.getOrElse {
                        pendingFilePathCallback?.onReceiveValue(null)
                        pendingFilePathCallback = null
                        false
                    }
                }

                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                    if (consoleMessage != null) {
                        Log.d(
                            "VoxFiguraWeb",
                            "[${consoleMessage.messageLevel()}] ${consoleMessage.sourceId()}:${consoleMessage.lineNumber()} ${consoleMessage.message()}",
                        )
                    }
                    return super.onConsoleMessage(consoleMessage)
                }
            }
        }
    }

    private fun syncSessionCookie() {
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(webView, false)
        cm.setCookie(
            serverInfo.baseUrl,
            "${ServerSecurityGuard.SESSION_COOKIE_NAME}=${serverInfo.sessionToken}; Path=/; HttpOnly; SameSite=Strict",
        )
        cm.flush()
    }

    private fun applyRequestedOrientation() {
        val target = DeviceProfileCalculator.resolveRequestedOrientation(defaultOrientation, tempOrientation)
        if (requestedOrientation != target) {
            requestedOrientation = target
        }
    }

    private fun computeCurrentProfile(): DeviceProfile {
        val density = resources.displayMetrics.density.coerceAtLeast(0.5f)
        val wPx = if (::webView.isInitialized && webView.width > 0) webView.width else resources.displayMetrics.widthPixels
        val hPx = if (::webView.isInitialized && webView.height > 0) webView.height else resources.displayMetrics.heightPixels
        val decorH = window.decorView.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val webBottomGapPx = if (::webView.isInitialized && webView.height > 0 && decorH > 0) {
            (decorH - webView.height).coerceAtLeast(0)
        } else {
            0
        }
        val wDp = (wPx / density).roundToInt().coerceAtLeast(1)
        val hDp = (hPx / density).roundToInt().coerceAtLeast(1)
        val swDp = resources.configuration.smallestScreenWidthDp

        val insets = lastInsets ?: ViewCompat.getRootWindowInsets(window.decorView)
        val sys = insets?.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        val ime = insets?.getInsets(WindowInsetsCompat.Type.ime())
        val safeTop = (sys?.top ?: 0) / density
        val safeBottom = (sys?.bottom ?: 0) / density
        val safeLeft = (sys?.left ?: 0) / density
        val safeRight = (sys?.right ?: 0) / density
        val rawImePx = ime?.bottom ?: 0
        val imeVisible = insets?.isVisible(WindowInsetsCompat.Type.ime()) == true ||
            rawImePx > (sys?.bottom ?: 0) + (24f * density).roundToInt()
        val imeOverlapPx = if (imeVisible) (rawImePx - webBottomGapPx).coerceAtLeast(0) else 0
        val imeBottom = imeOverlapPx / density
        var unshrunkHeightDp = (max(hPx, hPx + webBottomGapPx) / density).roundToInt().coerceAtLeast(hDp)
        if (imeVisible && resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT) {
            unshrunkHeightDp = max(unshrunkHeightDp, wDp + 1)
        }

        val profile = DeviceProfileCalculator.compute(
            smallestWidthDp = swDp,
            windowWidthDp = wDp,
            windowHeightDp = hDp,
            defaultOrientation = defaultOrientation,
            tempOrientation = tempOrientation,
            safeTopDp = safeTop,
            safeBottomDp = safeBottom,
            safeLeftDp = safeLeft,
            safeRightDp = safeRight,
            imeBottomDp = imeBottom,
            imeOpen = imeVisible,
            unshrunkHeightDp = unshrunkHeightDp,
        )
        cachedProfileJson = profile.toJson()
        return profile
    }

    private fun pushDeviceProfileToJs(force: Boolean) {
        if (!::webView.isInitialized) return
        val profile = computeCurrentProfile()
        val jsonStr = profile.toJson()
        if (!force && jsonStr == lastPushedProfileJson) return
        lastPushedProfileJson = jsonStr
        Log.i("VoxFigura", "DeviceProfile -> ${profile.formFactor.wire} ${profile.orientation} ${profile.windowWidthDp}x${profile.windowHeightDp} (${profile.sizeTier.wire})")
        webView.post {
            webView.evaluateJavascript(
                "if(window.__VF_APPLY_DEVICE_PROFILE__){window.__VF_APPLY_DEVICE_PROFILE__($jsonStr);}",
                null,
            )
        }
    }

    private fun notifyJsExportResult(ok: Boolean, message: String) {
        if (!::webView.isInitialized) return
        val msgLit = JsonPrimitive(message).toString()
        webView.post {
            webView.evaluateJavascript(
                "if(window.__VF_EXPORT_RESULT__){window.__VF_EXPORT_RESULT__($ok,$msgLit);}",
                null,
            )
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        pushDeviceProfileToJs(force = false)
        if (::webView.isInitialized) {
            webView.postDelayed({ pushDeviceProfileToJs(force = true) }, 120L)
        }
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        if (::webView.isInitialized) {
            webView.onResume()
            pushDeviceProfileToJs(force = false)
            webView.post {
                webView.evaluateJavascript(
                    "if(window.__VF_ON_ANDROID_RESUME__){window.__VF_ON_ANDROID_RESUME__();}",
                    null,
                )
            }
            pendingGrantedAudioRequest?.let { req ->
                pendingGrantedAudioRequest = null
                webView.post {
                    runCatching { req.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) }
                }
            }
        }
    }

    override fun onPause() {
        activityResumed = false
        if (::webView.isInitialized) {
            webView.onPause()
        }
        super.onPause()
    }

    override fun onDestroy() {
        if (::app.isInitialized) {
            app.mcpDictPickerDelegate.compareAndSet(activityMcpPicker, null)
        }
        pendingMcpPickDeferred?.complete(McpPickResult.Cancelled)
        pendingMcpPickDeferred = null
        pendingAudioPermissionRequest?.deny()
        pendingAudioPermissionRequest = null
        pendingGrantedAudioRequest?.deny()
        pendingGrantedAudioRequest = null
        pendingFilePathCallback?.onReceiveValue(null)
        pendingFilePathCallback = null
        pendingExportFile?.delete()
        pendingExportFile = null
        runCatching { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        if (::webView.isInitialized) {
            webView.removeJavascriptInterface("VoxFiguraAndroid")
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        }
        super.onDestroy()
    }

    private inner class VoxFiguraAndroidBridge {
        @JavascriptInterface
        fun getDeviceProfile(): String = cachedProfileJson.ifEmpty {
            DeviceProfileCalculator.compute(
                smallestWidthDp = resources.configuration.smallestScreenWidthDp,
                windowWidthDp = (resources.displayMetrics.widthPixels / resources.displayMetrics.density.coerceAtLeast(0.5f)).roundToInt(),
                windowHeightDp = (resources.displayMetrics.heightPixels / resources.displayMetrics.density.coerceAtLeast(0.5f)).roundToInt(),
                defaultOrientation = defaultOrientation,
                tempOrientation = tempOrientation,
            ).toJson()
        }

        @JavascriptInterface
        fun setDefaultOrientation(mode: String) {
            val next = OrientationMode.fromWire(mode)
            defaultOrientation = next
            orientationPrefs.save(next)
            runOnUiThread {
                applyRequestedOrientation()
                pushDeviceProfileToJs(force = true)
            }
        }

        @JavascriptInterface
        fun setTempOrientation(mode: String?) {
            val clean = mode?.trim()?.lowercase()?.takeIf { it == "landscape" || it == "portrait" }
            if (clean == tempOrientation) return
            tempOrientation = clean
            runOnUiThread {
                applyRequestedOrientation()
                pushDeviceProfileToJs(force = true)
            }
        }

        @JavascriptInterface
        fun setAppLocale(localeTag: String?) {
            val next = AndroidUiLocale.fromTag(localeTag)
            runOnUiThread {
                appLocaleState = next
            }
        }

        @JavascriptInterface
        fun openPackManager() {
            runOnUiThread {
                showPackManagerState = true
            }
        }

        @JavascriptInterface
        fun openAppUpdater() {
            runOnUiThread {
                showAppUpdaterState = true
            }
        }

        @JavascriptInterface
        fun saveExport(tempToken: String, filename: String, mimeType: String) {
            val cleanToken = tempToken.trim().replace(Regex("[^A-Za-z0-9_-]"), "")
            val exportDir = File(cacheDir, "exports")
            val match = exportDir.listFiles()?.firstOrNull {
                it.isFile && it.name.startsWith("${cleanToken}_")
            }
            if (match == null) {
                notifyJsExportResult(
                    ok = false,
                    message = appLocaleState.pick(
                        zh = "未找到临时导出文件",
                        en = "Temporary export file not found",
                        ja = "一時書き出しファイルが見つかりません",
                    ),
                )
                return
            }
            val safeName = filename.trim().ifEmpty { "voxfigura-export.bin" }
            val safeMime = mimeType.trim().ifEmpty { "*/*" }
            runOnUiThread {
                pendingExportFile?.delete()
                pendingExportFile = match
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = safeMime
                    putExtra(Intent.EXTRA_TITLE, safeName)
                }
                runCatching {
                    safExportLauncher.launch(intent)
                }.onFailure { err ->
                    pendingExportFile?.delete()
                    pendingExportFile = null
                    notifyJsExportResult(
                        ok = false,
                        message = err.message ?: appLocaleState.pick(
                            zh = "无法打开系统文件选择器",
                            en = "Unable to open the system file picker",
                            ja = "システムのファイル選択画面を開けませんでした",
                        ),
                    )
                }
            }
        }

        @JavascriptInterface
        fun setStatusBarStyle(isDark: Boolean) {
            runOnUiThread {
                val ctrl = WindowCompat.getInsetsController(window, window.decorView)
                ctrl.isAppearanceLightStatusBars = !isDark
                ctrl.isAppearanceLightNavigationBars = !isDark
            }
        }

        @JavascriptInterface
        fun setKeepScreenOn(keepOn: Boolean) {
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (keepOn) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }

        @JavascriptInterface
        fun getEngineInfo(): String = buildJsonObject {
            put("flavorOffline", JsonPrimitive(BuildConfig.BUNDLED_OFFLINE_MODELS))
            put("versionName", JsonPrimitive(BuildConfig.VERSION_NAME))
            put("port", JsonPrimitive(serverInfo.port))
        }.toString()
    }
}
