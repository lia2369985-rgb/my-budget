package com.monthlytracker.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingExportContent: String? = null
    private var pageReady = false

    private val expenseReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (pageReady) {
                webView.evaluateJavascript("window.syncAutoExpenses && window.syncAutoExpenses()", null)
            }
        }
    }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = filePathCallback
        filePathCallback = null
        if (callback == null) return@registerForActivityResult
        val uris = if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        } else null
        callback.onReceiveValue(uris)
    }

    private val createDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("*/*")
    ) { uri ->
        val content = pendingExportContent
        pendingExportContent = null
        if (uri != null && content != null) {
            try {
                contentResolver.openOutputStream(uri)?.use { it.write(content.toByteArray(Charsets.UTF_8)) }
                Toast.makeText(this, "文件已保存成功", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, "保存失败：${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }

        webView = WebView(this)
        setContentView(webView)

        ViewCompat.setOnApplyWindowInsetsListener(webView) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setSupportZoom(false)
        }

        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                return assetLoader.shouldInterceptRequest(request.url)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                pageReady = true
                webView.evaluateJavascript("window.refreshAutoTrackStatus && window.refreshAutoTrackStatus()", null)
                webView.evaluateJavascript("window.syncAutoExpenses && window.syncAutoExpenses()", null)
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("text/csv", "text/comma-separated-values", "application/json", "text/plain"))
                }
                return try {
                    fileChooserLauncher.launch(intent)
                    true
                } catch (e: Exception) {
                    this@MainActivity.filePathCallback = null
                    false
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript("window.handleAndroidBack ? window.handleAndroidBack() : false") { result ->
                    if (result != "true") {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            }
        })

        ContextCompat.registerReceiver(
            this,
            expenseReceiver,
            IntentFilter(PaymentNotificationService.ACTION_NEW_EXPENSE),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        webView.loadUrl("https://appassets.androidplatform.net/assets/index.html")
    }

    override fun onResume() {
        super.onResume()
        if (pageReady) {
            webView.evaluateJavascript("window.refreshAutoTrackStatus && window.refreshAutoTrackStatus()", null)
            webView.evaluateJavascript("window.syncAutoExpenses && window.syncAutoExpenses()", null)
        }
    }

    override fun onDestroy() {
        try { unregisterReceiver(expenseReceiver) } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun checkNotificationAccess(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: return false
        return enabled.contains(packageName)
    }

    private fun isNewerVersion(latestRaw: String, currentRaw: String): Boolean {
        val latest = latestRaw.trim().removePrefix("v").removePrefix("V").split(".").map { it.toIntOrNull() ?: 0 }
        val current = currentRaw.trim().removePrefix("v").removePrefix("V").split(".").map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(latest.size, current.size)
        for (i in 0 until maxLen) {
            val l = latest.getOrElse(i) { 0 }
            val c = current.getOrElse(i) { 0 }
            if (l > c) return true
            if (l < c) return false
        }
        return false
    }

    private fun launchApkInstaller(apkFile: File) {
        if (!packageManager.canRequestPackageInstalls()) {
            Toast.makeText(this, "请先允许「月度记账本」安装更新包，再返回重试", Toast.LENGTH_LONG).show()
            val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))
            startActivity(intent)
            return
        }
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun saveFile(filename: String, content: String) {
            runOnUiThread {
                pendingExportContent = content
                createDocumentLauncher.launch(filename)
            }
        }

        @JavascriptInterface
        fun showToast(message: String) {
            runOnUiThread { Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show() }
        }

        @JavascriptInterface
        fun setPersona(persona: String) {
            getSharedPreferences(PaymentNotificationService.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putString(PaymentNotificationService.KEY_PERSONA, persona).apply()
        }

        @JavascriptInterface
        fun getAppVersionName(): String = BuildConfig.VERSION_NAME

        @JavascriptInterface
        fun isNotificationListenerEnabled(): Boolean = checkNotificationAccess()

        @JavascriptInterface
        fun openNotificationSettings() {
            runOnUiThread {
                try { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
                catch (_: Exception) { Toast.makeText(this@MainActivity, "请在系统设置中搜索“通知使用权”并开启", Toast.LENGTH_LONG).show() }
            }
        }

        @JavascriptInterface
        fun openBatterySettings() {
            runOnUiThread {
                try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                catch (_: Exception) {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply { data = Uri.parse("package:$packageName") })
                }
            }
        }

        @JavascriptInterface
        fun consumePendingAutoExpenses(): String {
            val prefs = getSharedPreferences(PaymentNotificationService.PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString(PaymentNotificationService.KEY_PENDING_JSON, "[]") ?: "[]"
            if (raw != "[]") prefs.edit().putString(PaymentNotificationService.KEY_PENDING_JSON, "[]").apply()
            return raw
        }

        @JavascriptInterface
        fun checkForUpdate(repo: String, silent: Boolean) {
            Thread {
                val payload = JSONObject().put("silent", silent)
                try {
                    val conn = (URL("https://api.github.com/repos/$repo/releases/latest").openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 10_000
                        readTimeout = 10_000
                        setRequestProperty("Accept", "application/vnd.github+json")
                        setRequestProperty("User-Agent", "MonthlyExpenseTracker-Android")
                    }
                    if (conn.responseCode != 200) {
                        payload.put("error", "暂未找到已发布的 Release 版本（HTTP ${conn.responseCode}）")
                    } else {
                        val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                        val json = JSONObject(body)
                        val tag = json.optString("tag_name", "")
                        val notes = json.optString("body", "")
                        val assets = json.optJSONArray("assets")
                        var apkUrl = ""
                        if (assets != null) {
                            for (i in 0 until assets.length()) {
                                val a = assets.getJSONObject(i)
                                if (a.optString("name", "").endsWith(".apk", ignoreCase = true)) {
                                    apkUrl = a.optString("browser_download_url", "")
                                    break
                                }
                            }
                        }
                        val newer = tag.isNotEmpty() && isNewerVersion(tag, BuildConfig.VERSION_NAME) && apkUrl.isNotEmpty()
                        payload.put("hasUpdate", newer)
                        payload.put("latestVersion", tag)
                        payload.put("releaseNotes", notes)
                        payload.put("downloadUrl", apkUrl)
                    }
                    conn.disconnect()
                } catch (e: Exception) {
                    payload.put("error", "检查更新失败，请检查网络连接")
                }
                val jsArg = JSONObject.quote(payload.toString())
                runOnUiThread {
                    webView.evaluateJavascript("window.onUpdateCheckResult && window.onUpdateCheckResult($jsArg)", null)
                }
            }.start()
        }

        @JavascriptInterface
        fun downloadAndInstallApk(apkUrl: String, versionName: String) {
            Thread {
                try {
                    val updateDir = File(cacheDir, "updates").apply { mkdirs() }
                    val apkFile = File(updateDir, "MonthlyExpenseTracker-$versionName.apk")
                    val conn = (URL(apkUrl).openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = true
                        connectTimeout = 15_000
                        readTimeout = 30_000
                    }
                    val total = conn.contentLengthLong.coerceAtLeast(1L)
                    var downloaded = 0L
                    var lastPct = 0
                    conn.inputStream.use { input ->
                        FileOutputStream(apkFile).use { output ->
                            val buf = ByteArray(16 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                output.write(buf, 0, n)
                                downloaded += n
                                val pct = ((downloaded * 100) / total).toInt().coerceIn(1, 99)
                                if (pct >= lastPct + 5) {
                                    lastPct = pct
                                    runOnUiThread {
                                        webView.evaluateJavascript(
                                            "window.onUpdateDownloadProgress && window.onUpdateDownloadProgress($pct, '正在下载安装包 $pct%')",
                                            null
                                        )
                                    }
                                }
                            }
                        }
                    }
                    conn.disconnect()
                    runOnUiThread {
                        webView.evaluateJavascript(
                            "window.onUpdateDownloadProgress && window.onUpdateDownloadProgress(100, '下载完成，正在调起安装...')",
                            null
                        )
                        launchApkInstaller(apkFile)
                    }
                } catch (e: Exception) {
                    val errMsg = JSONObject.quote("下载更新失败：${e.message ?: "网络异常"}")
                    runOnUiThread {
                        webView.evaluateJavascript("window.onUpdateDownloadProgress && window.onUpdateDownloadProgress(-1, $errMsg)", null)
                    }
                }
            }.start()
        }
    }
}
