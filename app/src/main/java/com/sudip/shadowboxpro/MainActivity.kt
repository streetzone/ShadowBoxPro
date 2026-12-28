package com.sudip.shadowboxpro

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.print.PrintAttributes
import android.print.PrintManager
import android.provider.MediaStore
import android.util.Base64
import android.webkit.JavascriptInterface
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
    private var filePathCallback: ValueCallback<Array<Uri>>? = null

    private val pickImageLauncher = registerForActivityResult(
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

        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = true
        settings.loadWithOverviewMode = true
        settings.useWideViewPort = true
        settings.builtInZoomControls = false
        settings.displayZoomControls = false
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW

        webView.webViewClient = WebViewClient()
        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = callback
                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "image/*"
                }
                return try {
                    pickImageLauncher.launch(Intent.createChooser(intent, "Select Photo for Shadow Box"))
                    true
                } catch (e: Exception) {
                    filePathCallback = null
                    Toast.makeText(this@MainActivity, "No image picker found", Toast.LENGTH_SHORT).show()
                    false
                }
            }
        }

        webView.addJavascriptInterface(AndroidBridge(this, webView), "AndroidBridge")
        webView.loadUrl("file:///android_asset/index.html")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack() else finish()
            }
        })
    }

    class AndroidBridge(
        private val context: Context,
        private val webView: WebView
    ) {
        private val repoApi = "https://api.github.com/repos/streetzone/ShadowBoxPro/releases/latest"

        @JavascriptInterface
        fun getAppVersion(): String {
            return try {
                val pInfo = context.packageManager.getPackageInfo(context.packageName, 0)
                (pInfo.versionName ?: "1.1.0").removeSuffix("-debug")
            } catch (e: Exception) {
                "1.1.0"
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
                } catch (e: Exception) {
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
                    val dir = File(context.cacheDir, "updates").apply { mkdirs() }
                    val safeVer = versionLabel.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                    val outFile = File(dir, "ShadowBoxPro-$safeVer.apk")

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
                        context,
                        "${context.packageName}.fileprovider",
                        outFile
                    )
                    val installIntent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "application/vnd.android.package-archive")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    webView.post {
                        context.startActivity(installIntent)
                    }
                } catch (e: Exception) {
                    postProgress(0, "Download failed: ${e.message}")
                }
            }
        }

        private fun postProgress(pct: Int, msg: String) {
            val qMsg = JSONObject.quote(msg)
            webView.post {
                webView.evaluateJavascript("window.onUpdateProgress && window.onUpdateProgress($pct, $qMsg);", null)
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
                        put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/ShadowBoxPro")
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val resolver = context.contentResolver
                    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: return false
                    resolver.openOutputStream(uri)?.use { it.write(bytes) }
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                } else {
                    @Suppress("DEPRECATION")
                    val dir = File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                        "ShadowBoxPro"
                    )
                    if (!dir.exists()) dir.mkdirs()
                    FileOutputStream(File(dir, filename)).use { it.write(bytes) }
                }
                true
            } catch (e: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun shareBase64File(filename: String, base64Data: String, mimeType: String) {
            try {
                val bytes = Base64.decode(base64Data, Base64.DEFAULT)
                val cacheDir = File(context.cacheDir, "shared_sheets").apply { mkdirs() }
                val outFile = File(cacheDir, filename)
                FileOutputStream(outFile).use { it.write(bytes) }
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = mimeType
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, "ShadowBox Pro Template")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(shareIntent, "Share Shadow Box Sheet"))
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        @JavascriptInterface
        fun printPage(jobName: String) {
            webView.post {
                val printManager = context.getSystemService(Context.PRINT_SERVICE) as? PrintManager
                    ?: return@post
                val adapter = webView.createPrintDocumentAdapter(jobName.ifBlank { "ShadowBoxPro_Sheets" })
                val attrs = PrintAttributes.Builder()
                    .setMediaSize(PrintAttributes.MediaSize.ISO_A4)
                    .build()
                printManager.print(jobName, adapter, attrs)
            }
        }
    }
}
