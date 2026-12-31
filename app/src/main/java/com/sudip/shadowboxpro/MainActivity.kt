package com.sudip.shadowboxpro

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.view.KeyEvent
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.content.res.Configuration
import android.view.View
import android.view.WindowManager
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var hubServer: LocalHubServer
    private lateinit var securityHelper: SecurityHelper
    private var filePathCallback: ValueCallback<Array<Uri>>? = null

    private val requestSecurityPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val camOk = grants[Manifest.permission.CAMERA] == true || securityHelper.hasCameraPermission()
        val micOk = grants[Manifest.permission.RECORD_AUDIO] == true || securityHelper.hasAudioPermission()
        webView.post {
            webView.evaluateJavascript("window.onSecurityPermissionsResult && window.onSecurityPermissionsResult($camOk, $micOk);", null)
        }
    }

    private val requestBikeLocationPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val granted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true ||
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
        webView.post {
            webView.evaluateJavascript("window.onBikeLocationPermissionResult && window.onBikeLocationPermissionResult($granted);", null)
        }
    }

    private val pickFileLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = filePathCallback ?: return@registerForActivityResult
        filePathCallback = null
        if (result.resultCode == RESULT_OK && result.data != null) {
            val data = result.data
            val uris = when {
                data?.clipData != null -> {
                    val clip = data.clipData!!
                    Array(clip.itemCount) { i -> clip.getItemAt(i).uri }
                }
                data?.data != null -> arrayOf(data.data!!)
                else -> emptyArray()
            }
            callback.onReceiveValue(if (uris.isNotEmpty()) uris else null)
        } else {
            callback.onReceiveValue(null)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this)
        setContentView(webView)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        securityHelper = SecurityHelper(this)
        hubServer = LocalHubServer(
            context = this,
            port = 8080,
            onStateChanged = { state ->
                val escaped = JSONObject.quote(state.toString())
                webView.post {
                    webView.evaluateJavascript("window.onStationStateUpdate && window.onStationStateUpdate($escaped);", null)
                }
            },
            security = securityHelper,
            onActionEvent = { evt ->
                val escaped = JSONObject.quote(evt.toString())
                webView.post {
                    webView.evaluateJavascript("window.onStationAction && window.onStationAction($escaped);", null)
                }
            }
        )

        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = true
        settings.loadWithOverviewMode = true
        settings.useWideViewPort = true
        settings.builtInZoomControls = false
        settings.displayZoomControls = false
        settings.mediaPlaybackRequiresUserGesture = false
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        settings.setGeolocationEnabled(true)

        webView.webViewClient = WebViewClient()
        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                runOnUiThread {
                    request?.grant(request.resources)
                }
            }

            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback?
            ) {
                callback?.invoke(origin, true, false)
            }
            override fun onShowFileChooser(
                webView: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = callback
                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }
                return try {
                    pickFileLauncher.launch(Intent.createChooser(intent, "Select File for HomeDock Drop"))
                    true
                } catch (e: Exception) {
                    filePathCallback = null
                    Toast.makeText(this@MainActivity, "No file picker found", Toast.LENGTH_SHORT).show()
                    false
                }
            }
        }

        webView.addJavascriptInterface(AndroidBridge(this, webView, hubServer), "AndroidBridge")
        webView.loadUrl("file:///android_asset/index.html")

        var lastBackPressMs = 0L
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript("(window.hdHandleBack ? window.hdHandleBack() : 'exit')") { res ->
                    val cleaned = res?.trim()?.trim('"') ?: "exit"
                    if (cleaned == "consumed") return@evaluateJavascript
                    val now = System.currentTimeMillis()
                    if (now - lastBackPressMs < 2000L) {
                        finish()
                    } else {
                        lastBackPressMs = now
                        webView.evaluateJavascript("window.HomeDockCore && window.HomeDockCore.showToast('Press Back again to exit HomeDock');", null)
                    }
                }
            }
        })
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val isLand = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
        webView.post {
            webView.evaluateJavascript("window.onOrientationChange && window.onOrientationChange($isLand);", null)
        }
    }

    override fun onDestroy() {
        if (::securityHelper.isInitialized) {
            securityHelper.stopSiren()
            securityHelper.stopStream()
        }
        if (::hubServer.isInitialized) hubServer.stop()
        super.onDestroy()
    }

    class AndroidBridge(
        private val activity: AppCompatActivity,
        private val webView: WebView,
        private val hubServer: LocalHubServer
    ) {
        private val repoApi = "https://api.github.com/repos/streetzone/ShadowBoxPro/releases/latest"

        @JavascriptInterface
        fun getAppVersion(): String {
            return try {
                val pInfo = activity.packageManager.getPackageInfo(activity.packageName, 0)
                (pInfo.versionName ?: "3.0.0").removeSuffix("-debug")
            } catch (_: Exception) {
                "3.0.0"
            }
        }

        @JavascriptInterface
        fun hasBikeLocationPermission(): Boolean {
            return activity.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED ||
                activity.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
        }

        @JavascriptInterface
        fun requestBikeLocationPermission() {
            if (hasBikeLocationPermission()) {
                (activity as? MainActivity)?.webView?.post {
                    webView.evaluateJavascript("window.onBikeLocationPermissionResult && window.onBikeLocationPermissionResult(true);", null)
                }
                return
            }
            (activity as? MainActivity)?.requestBikeLocationPermissionsLauncher?.launch(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            )
        }

        @JavascriptInterface
        fun requestSecurityPermissions() {
            val perms = mutableListOf(
                Manifest.permission.CAMERA,
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                perms.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            (activity as? MainActivity)?.requestSecurityPermissionsLauncher?.launch(perms.toTypedArray())
        }

        @JavascriptInterface
        fun sendStationIntercomReply(base64Audio: String, mimeType: String) {
            hubServer.queueStationReply(base64Audio, mimeType)
        }

        @JavascriptInterface
        fun captureSnapshotBase64(lens: String): String {
            return try {
                val sec = (activity as? MainActivity)?.securityHelper ?: return ""
                if (!sec.hasCameraPermission()) return ""
                val (jpeg, motion) = sec.captureSnapshot(lens)
                if (jpeg == null) return ""
                val b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
                JSONObject().put("motion", motion).put("lens", lens).put("jpeg", b64).toString()
            } catch (_: Exception) { "" }
        }

        @JavascriptInterface
        fun stopCameraStream() {
            try { (activity as? MainActivity)?.securityHelper?.stopStream() } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun captureCloudFrameAsync(lens: String) {
            thread(name = "HomeDock-CloudFrame") {
                try {
                    val sec = (activity as? MainActivity)?.securityHelper ?: return@thread
                    if (!sec.hasCameraPermission()) {
                        val errJson = JSONObject().put("error", "Camera permission missing").toString()
                        val esc = JSONObject.quote(errJson)
                        webView.post { webView.evaluateJavascript("window.onCloudFrameReady && window.onCloudFrameReady($esc);", null) }
                        return@thread
                    }
                    val (jpeg, motion) = sec.captureSnapshot(lens)
                    val out = if (jpeg == null) {
                        JSONObject().put("error", sec.lastError.ifBlank { "No frame" }).toString()
                    } else {
                        val b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
                        JSONObject().put("motion", motion).put("lens", lens).put("jpeg", b64).toString()
                    }
                    val esc = JSONObject.quote(out)
                    webView.post { webView.evaluateJavascript("window.onCloudFrameReady && window.onCloudFrameReady($esc);", null) }
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun getCameraError(): String {
            return (activity as? MainActivity)?.securityHelper?.lastError ?: ""
        }

        @JavascriptInterface
        fun setNightVision(on: Boolean): Boolean {
            return (activity as? MainActivity)?.securityHelper?.setNightVision(on) ?: false
        }

        @JavascriptInterface
        fun startNativePtt(): Boolean {
            return (activity as? MainActivity)?.securityHelper?.startPttRecording() ?: false
        }

        @JavascriptInterface
        fun stopNativePttAndGetBase64(): String {
            return (activity as? MainActivity)?.securityHelper?.stopPttRecordingBase64Wav() ?: ""
        }

        @JavascriptInterface
        fun playPttBase64Audio(b64: String, mime: String, boost: Boolean): Boolean {
            return (activity as? MainActivity)?.securityHelper?.playBase64Audio(b64, mime, boost) ?: false
        }

        @JavascriptInterface
        fun setSpeakerVolumeBoost(pct: Int) {
            (activity as? MainActivity)?.securityHelper?.setSpeakerVolumePct(pct)
        }

        @JavascriptInterface
        fun startSiren() {
            (activity as? MainActivity)?.securityHelper?.startSiren()
        }

        @JavascriptInterface
        fun stopSiren() {
            (activity as? MainActivity)?.securityHelper?.stopSiren()
        }

        @JavascriptInterface
        fun getMotionHistoryJson(): String {
            return ((activity as? MainActivity)?.securityHelper?.listMotionHistoryJson()?.toString()) ?: "[]"
        }

        @JavascriptInterface
        fun getMotionSnapshotDataUrl(name: String): String {
            return try {
                val f = (activity as? MainActivity)?.securityHelper?.getMotionSnapshotFile(name) ?: return ""
                val b64 = Base64.encodeToString(f.readBytes(), Base64.NO_WRAP)
                "data:image/jpeg;base64,$b64"
            } catch (_: Exception) { "" }
        }

        @JavascriptInterface
        fun openGoogleMaps(queryOrCoords: String) {
            try {
                val q = Uri.encode(queryOrCoords.ifBlank { "navigation" })
                val uri = Uri.parse("google.navigation:q=$q")
                val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                    setPackage("com.google.android.apps.maps")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                activity.startActivity(intent)
            } catch (_: Exception) {
                try {
                    val q = Uri.encode(queryOrCoords)
                    val webUri = Uri.parse("https://www.google.com/maps/search/?api=1&query=$q")
                    activity.startActivity(Intent(Intent.ACTION_VIEW, webUri).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    })
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun setTorch(on: Boolean): Boolean {
            return (activity as? MainActivity)?.securityHelper?.setTorch(on) ?: false
        }

        @JavascriptInterface
        fun getAudioDataUrl(name: String): String {
            return try {
                val f = hubServer.getAudioFile(name) ?: return ""
                if (f.length() > 12 * 1024 * 1024) return ""
                val lower = f.name.lowercase()
                val mime = when {
                    lower.endsWith(".m4a") -> "audio/mp4"
                    lower.endsWith(".wav") -> "audio/wav"
                    lower.endsWith(".ogg") -> "audio/ogg"
                    else -> "audio/mpeg"
                }
                val b64 = Base64.encodeToString(f.readBytes(), Base64.NO_WRAP)
                "data:$mime;base64,$b64"
            } catch (_: Exception) { "" }
        }

        @JavascriptInterface
        fun deleteAudioTrack(name: String): Boolean {
            return hubServer.deleteAudioFile(name)
        }

        @JavascriptInterface
        fun openExternalUrl(url: String) {
            try {
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                }
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun setScreenOrientation(mode: String) {
            activity.runOnUiThread {
                activity.requestedOrientation = when (mode.lowercase()) {
                    "landscape" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    "portrait" -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                }
            }
        }

        @JavascriptInterface
        fun setImmersiveMode(enabled: Boolean) {
            activity.runOnUiThread {
                val window = activity.window
                WindowCompat.setDecorFitsSystemWindows(window, !enabled)
                val controller = WindowInsetsControllerCompat(window, window.decorView)
                if (enabled) {
                    controller.systemBarsBehavior =
                        WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    controller.hide(WindowInsetsCompat.Type.systemBars())
                    @Suppress("DEPRECATION")
                    window.decorView.systemUiVisibility = (
                        View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            or View.SYSTEM_UI_FLAG_FULLSCREEN
                            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    )
                } else {
                    controller.show(WindowInsetsCompat.Type.systemBars())
                    @Suppress("DEPRECATION")
                    window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
                }
            }
        }

        @JavascriptInterface
        fun getDropFilePreviewDataUrl(name: String): String {
            return try {
                val f = hubServer.getDropFile(name) ?: return ""
                val lower = f.name.lowercase()
                val mime = when {
                    lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
                    lower.endsWith(".png") -> "image/png"
                    lower.endsWith(".webp") -> "image/webp"
                    lower.endsWith(".gif") -> "image/gif"
                    else -> return ""
                }
                if (f.length() > 4 * 1024 * 1024) return ""
                val b64 = Base64.encodeToString(f.readBytes(), Base64.NO_WRAP)
                "data:$mime;base64,$b64"
            } catch (_: Exception) {
                ""
            }
        }

        @JavascriptInterface
        fun setKeepScreenOn(enabled: Boolean) {
            activity.runOnUiThread {
                if (enabled) {
                    activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }

        @JavascriptInterface
        fun startStationServer(): String {
            hubServer.start()
            return getStationInfo()
        }

        @JavascriptInterface
        fun stopStationServer() {
            hubServer.stop()
        }

        @JavascriptInterface
        fun regeneratePin(): String {
            return hubServer.regeneratePin()
        }

        @JavascriptInterface
        fun getStationInfo(): String {
            return JSONObject().apply {
                put("running", hubServer.isRunning())
                put("ip", hubServer.getLocalIpAddress())
                put("tailscaleIp", hubServer.getTailscaleIpAddress())
                put("port", hubServer.getPort())
                put("pin", hubServer.pairingPin)
                put("battery", hubServer.getBatteryInfo())
                put("state", hubServer.getStationState())
                put("files", hubServer.listFilesJson())
                put("audio", hubServer.listAudioJson())
                put("hasCamPerm", (activity as? MainActivity)?.securityHelper?.hasCameraPermission() ?: false)
                put("hasMicPerm", (activity as? MainActivity)?.securityHelper?.hasAudioPermission() ?: false)
                put("hasLocPerm", (activity as? MainActivity)?.securityHelper?.hasLocationPermission() ?: false)
                put("lastCamError", (activity as? MainActivity)?.securityHelper?.lastError ?: "")
            }.toString()
        }

        @JavascriptInterface
        fun updateStationState(jsonStr: String): String {
            return try {
                val cmd = JSONObject(jsonStr)
                hubServer.applyCommand(cmd).toString()
            } catch (_: Exception) {
                hubServer.getStationState().toString()
            }
        }

        @JavascriptInterface
        fun getBatteryJson(): String {
            return hubServer.getBatteryInfo().toString()
        }

        @JavascriptInterface
        fun deleteDropFile(name: String): Boolean {
            return hubServer.deleteDropFile(name)
        }

        @JavascriptInterface
        fun openDropFile(name: String) {
            try {
                val f = hubServer.getDropFile(name) ?: return
                val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", f)
                val mime = activity.contentResolver.getType(uri) ?: "*/*"
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, mime)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                activity.startActivity(Intent.createChooser(intent, "Open $name"))
            } catch (e: Exception) {
                activity.runOnUiThread {
                    Toast.makeText(activity, "Cannot open file: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun shareDropFile(name: String) {
            try {
                val f = hubServer.getDropFile(name) ?: return
                val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", f)
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "*/*"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                activity.startActivity(Intent.createChooser(shareIntent, "Share $name"))
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        fun saveBase64File(filename: String, base64Data: String, mimeType: String): Boolean {
            return try {
                val bytes = Base64.decode(base64Data, Base64.DEFAULT)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, filename)
                        put(MediaStore.Downloads.MIME_TYPE, mimeType)
                        put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/HomeDock")
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val resolver = activity.contentResolver
                    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return false
                    resolver.openOutputStream(uri)?.use { it.write(bytes) }
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                } else {
                    @Suppress("DEPRECATION")
                    val dir = File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                        "HomeDock"
                    )
                    if (!dir.exists()) dir.mkdirs()
                    FileOutputStream(File(dir, filename)).use { it.write(bytes) }
                }
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun checkAppUpdate() {
            thread {
                val current = getAppVersion()
                val res = JSONObject()
                res.put("currentVersion", "v$current")
                try {
                    val conn = (URL(repoApi).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        setRequestProperty("Accept", "application/vnd.github+json")
                        connectTimeout = 9000
                        readTimeout = 9000
                    }
                    val code = conn.responseCode
                    if (code != 200) {
                        res.put("hasUpdate", false)
                        res.put("error", if (code == 404) "No release published yet" else "HTTP $code")
                    } else {
                        val body = conn.inputStream.bufferedReader().readText()
                        val json = JSONObject(body)
                        val tag = json.optString("tag_name", "").trim()
                        val latestClean = tag.removePrefix("v").removePrefix("V")
                        val notes = json.optString("body", "").replace("\r", " ").replace("\n", " ")
                        var apkUrl = ""
                        val assets = json.optJSONArray("assets")
                        if (assets != null) {
                            for (i in 0 until assets.length()) {
                                val a = assets.getJSONObject(i)
                                val name = a.optString("name", "")
                                if (name.endsWith(".apk", ignoreCase = true)) {
                                    apkUrl = a.optString("browser_download_url", "")
                                    break
                                }
                            }
                        }
                        val hasUpdate = isNewerVersion(latestClean, current) && apkUrl.isNotEmpty()
                        res.put("hasUpdate", hasUpdate)
                        res.put("latestVersion", if (tag.isNotEmpty()) tag else "v$latestClean")
                        res.put("apkUrl", apkUrl)
                        res.put("notes", notes)
                    }
                    conn.disconnect()
                } catch (_: Exception) {
                    res.put("hasUpdate", false)
                    res.put("error", "Offline or unreachable")
                }
                val escaped = JSONObject.quote(res.toString())
                webView.post {
                    webView.evaluateJavascript("window.onUpdateCheckResult && window.onUpdateCheckResult($escaped);", null)
                }
            }
        }

        private fun isNewerVersion(latest: String, current: String): Boolean {
            if (latest.isBlank()) return false
            val lParts = latest.split(".").mapNotNull { it.toIntOrNull() }
            val cParts = current.split(".").mapNotNull { it.toIntOrNull() }
            val maxLen = maxOf(lParts.size, cParts.size)
            for (i in 0 until maxLen) {
                val lv = lParts.getOrElse(i) { 0 }
                val cv = cParts.getOrElse(i) { 0 }
                if (lv > cv) return true
                if (lv < cv) return false
            }
            return false
        }

        @JavascriptInterface
        fun downloadAndInstallUpdate(apkUrl: String, versionLabel: String) {
            thread {
                try {
                    postProgress(5, "Starting download...")
                    val conn = (URL(apkUrl).openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = true
                        connectTimeout = 15000
                        readTimeout = 30000
                    }
                    val total = conn.contentLength.coerceAtLeast(1)
                    val dir = File(activity.cacheDir, "updates").apply { mkdirs() }
                    val safeVer = versionLabel.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                    val outFile = File(dir, "HomeDock-$safeVer.apk")

                    conn.inputStream.use { input ->
                        FileOutputStream(outFile).use { output ->
                            val buf = ByteArray(8192)
                            var read: Int
                            var sum = 0L
                            var lastPct = -1
                            while (input.read(buf).also { read = it } != -1) {
                                output.write(buf, 0, read)
                                sum += read
                                val pct = ((sum * 100) / total).toInt().coerceIn(0, 100)
                                if (pct != lastPct && pct % 4 == 0) {
                                    lastPct = pct
                                    postProgress(pct, "Downloading $versionLabel... $pct%")
                                }
                            }
                        }
                    }
                    conn.disconnect()
                    postProgress(100, "Opening Android Installer...")

                    val uri = FileProvider.getUriForFile(
                        activity,
                        "${activity.packageName}.fileprovider",
                        outFile
                    )
                    val installIntent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "application/vnd.android.package-archive")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    webView.post {
                        activity.startActivity(installIntent)
                    }
                } catch (e: Exception) {
                    postProgress(0, "Download failed: ${e.message}")
                }
            }
        }


        @JavascriptInterface
        fun mediaControl(action: String) {
            val am = activity.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            try {
                when (action.lowercase()) {
                    "vol_up" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                    "vol_down" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                    else -> {
                        val code = when (action.lowercase()) {
                            "playpause", "toggle" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
                            "prev", "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                            else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                        }
                        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
                        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
                    }
                }
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun launchAppKind(kind: String) {
            val pm = activity.packageManager
            val candidates = when (kind.lowercase()) {
                "youtube" -> listOf("com.google.android.youtube", "app.revanced.android.youtube")
                "music" -> listOf("com.spotify.music", "com.google.android.apps.youtube.music", "com.android.music", "com.sec.android.app.music")
                "video" -> listOf("org.videolan.vlc", "com.mxtech.videoplayer.ad", "com.google.android.videos", "com.android.gallery3d")
                "maps" -> listOf("com.google.android.apps.maps")
                else -> emptyList()
            }
            for (pkg in candidates) {
                val launch = pm.getLaunchIntentForPackage(pkg)
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    activity.startActivity(launch)
                    return
                }
            }
            val fallbackUrl = when (kind.lowercase()) {
                "youtube" -> "https://m.youtube.com"
                "music" -> "https://music.youtube.com"
                "maps" -> "https://maps.google.com"
                else -> ""
            }
            if (fallbackUrl.isNotEmpty()) {
                activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(fallbackUrl)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            }
        }

        private fun postProgress(pct: Int, msg: String) {
            val qMsg = JSONObject.quote(msg)
            webView.post {
                webView.evaluateJavascript("window.onUpdateProgress && window.onUpdateProgress($pct, $qMsg);", null)
            }
        }
    }
}
