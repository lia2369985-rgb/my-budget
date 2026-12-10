package com.monthlytracker.app

import android.annotation.SuppressLint
import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import androidx.core.app.NotificationCompat
import android.content.pm.PackageManager
import android.os.Build
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.graphics.Color
import android.os.Bundle
import android.view.ViewGroup
import android.widget.FrameLayout
import android.provider.Settings
import android.util.Xml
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
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset
import java.time.LocalDate
import java.util.zip.ZipInputStream

class MainActivity : AppCompatActivity() {

    private lateinit var rootLayout: FrameLayout
    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingExportContent: String? = null
    private var pageReady = false
    @Volatile
    private var pendingNativeActionJson: String = ""

    private fun captureLaunchIntent(intent: Intent?) {
        val act = intent?.action ?: return
        when (act) {
            BudgetWidgetProvider.ACTION_OPEN_ADD_MODAL,
            "com.monthlytracker.app.OPEN_ADD_EXPENSE" -> {
                pendingNativeActionJson = JSONObject().put("action", "open_add").put("type", "expense").toString()
            }
            "com.monthlytracker.app.OPEN_ADD_INCOME" -> {
                pendingNativeActionJson = JSONObject().put("action", "open_add").put("type", "income").toString()
            }
            PaymentNotificationService.ACTION_EDIT_AUTO_TX -> {
                val txId = intent.getStringExtra(PaymentNotificationService.EXTRA_EDIT_TX_ID).orEmpty()
                if (txId.isNotEmpty()) {
                    pendingNativeActionJson = JSONObject()
                        .put("action", "edit_tx")
                        .put("txId", txId)
                        .toString()
                }
            }
        }
    }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        KeepAliveService.setEnabled(this, true)
        if (pageReady) {
            webView.evaluateJavascript("window.refreshAutoTrackStatus && window.refreshAutoTrackStatus()", null)
        }
        Toast.makeText(
            this,
            if (granted) "后台保活守护已开启（通知栏静音常驻）" else "保活已开启（建议允许通知以获得最佳保活效果）",
            Toast.LENGTH_SHORT
        ).show()
    }

    private val expenseReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (pageReady) {
                webView.evaluateJavascript("window.syncAutoExpenses && window.syncAutoExpenses()", null)
                webView.evaluateJavascript("window.checkPendingQuickDraft && window.checkPendingQuickDraft()", null)
            webView.evaluateJavascript("window.checkPendingNativeAction && window.checkPendingNativeAction()", null)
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

    private val billPickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        val uri = result.data?.data ?: return@registerForActivityResult
        Thread {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalStateException("无法读取所选文件")
                val isZipXlsx = bytes.size >= 4 &&
                    bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte() &&
                    bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte()

                val csvText = if (isZipXlsx) {
                    parseXlsxToCsv(bytes)
                } else {
                    decodeCsvBytes(bytes)
                }
                val jsArg = JSONObject.quote(csvText)
                runOnUiThread {
                    webView.evaluateJavascript("window.onNativeBillFileLoaded && window.onNativeBillFileLoaded($jsArg)", null)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "读取账单失败：${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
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

        rootLayout = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#F3F2ED"))
        }
        webView = WebView(this)
        rootLayout.addView(
            webView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        setContentView(rootLayout)

        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val bottomPad = maxOf(bars.bottom, ime.bottom)
            view.setPadding(bars.left, bars.top, bars.right, bottomPad)
            WindowInsetsCompat.CONSUMED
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

        if (KeepAliveService.isEnabled(this)) {
            KeepAliveService.setEnabled(this, true)
        }
        captureLaunchIntent(intent)
        webView.loadUrl("https://appassets.androidplatform.net/assets/index.html")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        captureLaunchIntent(intent)
        if (pageReady) {
            webView.evaluateJavascript("window.syncAutoExpenses && window.syncAutoExpenses()", null)
            webView.evaluateJavascript("window.checkPendingQuickDraft && window.checkPendingQuickDraft()", null)
            webView.evaluateJavascript("window.checkPendingNativeAction && window.checkPendingNativeAction()", null)
        }
    }

    override fun onResume() {
        super.onResume()
        if (pageReady) {
            webView.evaluateJavascript("window.refreshAutoTrackStatus && window.refreshAutoTrackStatus()", null)
            webView.evaluateJavascript("window.syncAutoExpenses && window.syncAutoExpenses()", null)
            webView.evaluateJavascript("window.checkPendingQuickDraft && window.checkPendingQuickDraft()", null)
        }
    }

    override fun onDestroy() {
        try { unregisterReceiver(expenseReceiver) } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun decodeCsvBytes(bytes: ByteArray): String {
        val utf8 = String(bytes, Charsets.UTF_8)
        if (!utf8.contains('\uFFFD')) return utf8
        return try {
            String(bytes, Charset.forName("GB18030"))
        } catch (_: Exception) {
            utf8
        }
    }

    private fun colRefToIndex(cellRef: String): Int {
        var idx = 0
        for (ch in cellRef) {
            if (ch in 'A'..'Z') {
                idx = idx * 26 + (ch - 'A' + 1)
            } else if (ch in 'a'..'z') {
                idx = idx * 26 + (ch - 'a' + 1)
            } else {
                break
            }
        }
        return (idx - 1).coerceAtLeast(0)
    }

    private fun parseXlsxToCsv(xlsxBytes: ByteArray): String {
        var sharedStringsBytes: ByteArray? = null
        var sheetBytes: ByteArray? = null

        ZipInputStream(ByteArrayInputStream(xlsxBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val name = entry.name.lowercase()
                if (name == "xl/sharedstrings.xml") {
                    sharedStringsBytes = zis.readBytes()
                } else if (name == "xl/worksheets/sheet1.xml" || (sheetBytes == null && name.startsWith("xl/worksheets/sheet") && name.endsWith(".xml"))) {
                    sheetBytes = zis.readBytes()
                }
                zis.closeEntry()
            }
        }

        val sBytes = sheetBytes ?: throw IllegalStateException("Excel 文件中未找到工作表")

        val sharedStrings = ArrayList<String>()
        sharedStringsBytes?.let { ssBytes ->
            val parser = Xml.newPullParser()
            parser.setInput(ByteArrayInputStream(ssBytes), "UTF-8")
            var inSi = false
            var inT = false
            val sb = StringBuilder()
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        if (parser.name == "si") {
                            inSi = true
                            sb.setLength(0)
                        } else if (inSi && parser.name == "t") {
                            inT = true
                        }
                    }
                    XmlPullParser.TEXT -> {
                        if (inSi && inT) sb.append(parser.text ?: "")
                    }
                    XmlPullParser.END_TAG -> {
                        if (parser.name == "t") {
                            inT = false
                        } else if (parser.name == "si") {
                            sharedStrings.add(sb.toString())
                            inSi = false
                        }
                    }
                }
                event = parser.next()
            }
        }

        val lines = ArrayList<String>()
        val parser = Xml.newPullParser()
        parser.setInput(ByteArrayInputStream(sBytes), "UTF-8")
        var currentRow = HashMap<Int, String>()
        var maxCol = -1
        var currentColIdx = 0
        var cellType = ""
        var inVal = false
        var inInlineT = false
        val valBuf = StringBuilder()

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "row" -> {
                            currentRow = HashMap()
                            maxCol = -1
                            currentColIdx = 0
                        }
                        "c" -> {
                            val ref = parser.getAttributeValue(null, "r")
                            currentColIdx = if (!ref.isNullOrEmpty()) colRefToIndex(ref) else currentColIdx
                            cellType = parser.getAttributeValue(null, "t") ?: ""
                            valBuf.setLength(0)
                        }
                        "v" -> inVal = true
                        "t" -> if (cellType == "inlineStr") inInlineT = true
                    }
                }
                XmlPullParser.TEXT -> {
                    if (inVal || inInlineT) valBuf.append(parser.text ?: "")
                }
                XmlPullParser.END_TAG -> {
                    when (parser.name) {
                        "v" -> inVal = false
                        "t" -> inInlineT = false
                        "c" -> {
                            val raw = valBuf.toString().trim()
                            var value = when (cellType) {
                                "s" -> raw.toIntOrNull()?.let { sharedStrings.getOrNull(it) } ?: raw
                                else -> raw
                            }
                            // Convert Excel serial date in first column if numeric (e.g. 46364.5 -> 2026-12-08)
                            if (currentColIdx == 0 && cellType.isEmpty()) {
                                val num = value.toDoubleOrNull()
                                if (num != null && num > 40000.0 && num < 65000.0) {
                                    value = LocalDate.of(1899, 12, 30).plusDays(num.toLong()).toString()
                                }
                            }
                            currentRow[currentColIdx] = value
                            if (currentColIdx > maxCol) maxCol = currentColIdx
                            currentColIdx++
                        }
                        "row" -> {
                            if (maxCol >= 0) {
                                val cols = (0..maxCol).map { c ->
                                    val cell = (currentRow[c] ?: "").replace("\"", "\"\"")
                                    "\"$cell\""
                                }
                                lines.add(cols.joinToString(","))
                            }
                        }
                    }
                }
            }
            event = parser.next()
        }
        return lines.joinToString("\n")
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
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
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
        fun pickBillFile() {
            runOnUiThread {
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }
                try {
                    billPickerLauncher.launch(intent)
                } catch (_: Exception) {
                    Toast.makeText(this@MainActivity, "无法打开文件选择器", Toast.LENGTH_SHORT).show()
                }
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
        fun syncSmartRules(merchantRulesJson: String, selfAliasesJson: String) {
            getSharedPreferences(PaymentNotificationService.PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(PaymentNotificationService.KEY_MERCHANT_RULES, merchantRulesJson)
                .putString(PaymentNotificationService.KEY_SELF_ALIASES, selfAliasesJson)
                .apply()
        }

        @JavascriptInterface
        fun getAppVersionName(): String = BuildConfig.VERSION_NAME

        @JavascriptInterface
        fun setDarkMode(isDark: Boolean) {
            runOnUiThread {
                val bg = Color.parseColor(if (isDark) "#060913" else "#F3F2ED")
                @Suppress("DEPRECATION")
                window.statusBarColor = bg
                @Suppress("DEPRECATION")
                window.navigationBarColor = bg
                window.decorView.setBackgroundColor(bg)
                rootLayout.setBackgroundColor(bg)
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !isDark
                    isAppearanceLightNavigationBars = !isDark
                }
            }
        }

        @JavascriptInterface
        fun isNotificationListenerEnabled(): Boolean = checkNotificationAccess()

        @JavascriptInterface
        fun isKeepAliveEnabled(): Boolean = KeepAliveService.isEnabled(this@MainActivity)

        @JavascriptInterface
        fun toggleKeepAlive(enable: Boolean) {
            runOnUiThread {
                if (!enable) {
                    KeepAliveService.setEnabled(this@MainActivity, false)
                    webView.evaluateJavascript("window.refreshAutoTrackStatus && window.refreshAutoTrackStatus()", null)
                    Toast.makeText(this@MainActivity, "已关闭后台保活守护", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) {
                    notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    KeepAliveService.setEnabled(this@MainActivity, true)
                    webView.evaluateJavascript("window.refreshAutoTrackStatus && window.refreshAutoTrackStatus()", null)
                    Toast.makeText(this@MainActivity, "后台保活守护已开启（通知栏静音常驻）", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun isAccessibilityServiceEnabled(): Boolean {
            return try {
                val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
                enabled.contains(packageName) && enabled.contains("WeChatAccessibilityService")
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun openNotificationSettings() {
            runOnUiThread {
                try { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
                catch (_: Exception) { Toast.makeText(this@MainActivity, "请在系统设置中搜索“通知使用权”并开启", Toast.LENGTH_LONG).show() }
            }
        }

        @JavascriptInterface
        fun getAccessibilityDebugLogs(): String {
            val prefs = getSharedPreferences(PaymentNotificationService.PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getString(WeChatAccessibilityService.KEY_DEBUG_LOGS, "[]") ?: "[]"
        }

        @JavascriptInterface
        fun openAccessibilitySettings() {
            runOnUiThread {
                try { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                catch (_: Exception) { Toast.makeText(this@MainActivity, "请在系统设置中搜索“无障碍”并开启月度记账本", Toast.LENGTH_LONG).show() }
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
        fun consumePendingQuickDraft(): String {
            val prefs = getSharedPreferences(PaymentNotificationService.PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString(PaymentNotificationService.KEY_QUICK_DRAFT, "") ?: ""
            if (raw.isNotEmpty()) prefs.edit().remove(PaymentNotificationService.KEY_QUICK_DRAFT).apply()
            return raw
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
                } catch (_: Exception) {
                    payload.put("error", "检查更新失败，请检查网络连接")
                }
                val jsArg = JSONObject.quote(payload.toString())
                runOnUiThread {
                    webView.evaluateJavascript("window.onUpdateCheckResult && window.onUpdateCheckResult($jsArg)", null)
                }
            }.start()
        }

        private fun isValidCachedApk(file: File): Boolean {
            if (!file.exists() || file.length() < 500_000L) return false
            return try {
                val head = ByteArray(4)
                file.inputStream().use { it.read(head) } == 4 &&
                    head[0] == 0x50.toByte() && head[1] == 0x4B.toByte() &&
                    head[2] == 0x03.toByte() && head[3] == 0x04.toByte()
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun hasDownloadedApk(versionName: String): Boolean {
            val safeVer = versionName.replace(Regex("[^0-9A-Za-z._-]"), "_")
            val apkFile = File(File(cacheDir, "updates"), "MonthlyExpenseTracker-$safeVer.apk")
            return isValidCachedApk(apkFile)
        }

        @JavascriptInterface
        fun downloadAndInstallApk(apkUrl: String, versionName: String) {
            Thread {
                val safeVer = versionName.replace(Regex("[^0-9A-Za-z._-]"), "_")
                val updateDir = File(cacheDir, "updates").apply { mkdirs() }
                val apkFile = File(updateDir, "MonthlyExpenseTracker-$safeVer.apk")
                val tmpFile = File(updateDir, "MonthlyExpenseTracker-$safeVer.apk.tmp")
                try {
                    if (isValidCachedApk(apkFile)) {
                        runOnUiThread {
                            webView.evaluateJavascript(
                                "window.onUpdateDownloadProgress && window.onUpdateDownloadProgress(100, '安装包已就绪，正在调起安装...')",
                                null
                            )
                            launchApkInstaller(apkFile)
                        }
                        return@Thread
                    }
                    if (tmpFile.exists()) tmpFile.delete()
                    val conn = (URL(apkUrl).openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = true
                        connectTimeout = 15_000
                        readTimeout = 30_000
                    }
                    val total = conn.contentLengthLong.coerceAtLeast(1L)
                    var downloaded = 0L
                    var lastPct = 0
                    conn.inputStream.use { input ->
                        FileOutputStream(tmpFile).use { output ->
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
                    if (!isValidCachedApk(tmpFile)) {
                        tmpFile.delete()
                        throw IllegalStateException("安装包校验失败，请重试")
                    }
                    // Developer-mistake guard: inspect real versionCode inside downloaded APK
                    val archiveInfo = try {
                        packageManager.getPackageArchiveInfo(tmpFile.absolutePath, 0)
                    } catch (_: Throwable) { null }
                    val downloadedCode = if (archiveInfo != null) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) archiveInfo.longVersionCode
                        else @Suppress("DEPRECATION") archiveInfo.versionCode.toLong()
                    } else -1L
                    if (downloadedCode in 1..BuildConfig.VERSION_CODE.toLong()) {
                        tmpFile.delete()
                        runOnUiThread {
                            val msg = JSONObject.quote("云端安装包版本尚未同步（仍为旧包），已自动取消以避免重复更新")
                            webView.evaluateJavascript("window.onUpdateDownloadProgress && window.onUpdateDownloadProgress(-1, $msg)", null)
                        }
                        return@Thread
                    }
                    if (apkFile.exists()) apkFile.delete()
                    tmpFile.renameTo(apkFile)
                    runOnUiThread {
                        webView.evaluateJavascript(
                            "window.onUpdateDownloadProgress && window.onUpdateDownloadProgress(100, '安装包已下载完成')",
                            null
                        )
                        launchApkInstaller(apkFile)
                    }
                } catch (e: Exception) {
                    if (tmpFile.exists()) tmpFile.delete()
                    val errMsg = JSONObject.quote("下载更新失败：${e.message ?: "网络异常"}")
                    runOnUiThread {
                        webView.evaluateJavascript("window.onUpdateDownloadProgress && window.onUpdateDownloadProgress(-1, $errMsg)", null)
                    }
                }
            }.start()
        }


        @JavascriptInterface
        fun saveShadowBackup(stateJson: String) {
            try {
                if (stateJson.length < 30) return
                val obj = JSONObject(stateJson)
                val txs = obj.optJSONArray("transactions")
                // Never overwrite an existing non-empty shadow backup with an empty or demo state
                if (obj.optBoolean("isDemo", false)) return
                if (txs == null || txs.length() == 0) return
                getSharedPreferences("shadow_backup_store", Context.MODE_PRIVATE)
                    .edit()
                    .putString("last_good_state_json", stateJson)
                    .putLong("last_good_saved_at", System.currentTimeMillis())
                    .apply()
            } catch (_: Throwable) {
            }
        }

        @JavascriptInterface
        fun loadShadowBackup(): String {
            return try {
                getSharedPreferences("shadow_backup_store", Context.MODE_PRIVATE)
                    .getString("last_good_state_json", "") ?: ""
            } catch (_: Throwable) {
                ""
            }
        }

        @JavascriptInterface
        fun consumePendingNativeAction(): String {
            val out = pendingNativeActionJson
            pendingNativeActionJson = ""
            return out
        }

        @JavascriptInterface
        fun isWidgetEnabled(): Boolean = BudgetWidgetProvider.isEnabled(this@MainActivity)

        @JavascriptInterface
        fun toggleWidget(enable: Boolean) {
            BudgetWidgetProvider.setEnabled(this@MainActivity, enable)
            runOnUiThread {
                Toast.makeText(
                    this@MainActivity,
                    if (enable) "桌面小组件已开启（可点击下方按钮一键添加到桌面）" else "桌面小组件已关闭",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        @JavascriptInterface
        fun pinWidgetToHome() {
            runOnUiThread {
                BudgetWidgetProvider.setEnabled(this@MainActivity, true)
                val ok = BudgetWidgetProvider.requestPinWidget(this@MainActivity)
                if (!ok) {
                    Toast.makeText(
                        this@MainActivity,
                        "请长按手机桌面空白处 → 原子组件/小组件 → 添加「月度记账本」",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        @JavascriptInterface
        fun syncWidgetSummary(monthLabel: String, spentStr: String, remainStr: String, todayStr: String) {
            BudgetWidgetProvider.saveSummaryAndRefresh(this@MainActivity, monthLabel, spentStr, remainStr, todayStr)
        }

        @JavascriptInterface
        fun isDailyReminderEnabled(): Boolean = DailyReminderReceiver.isEnabled(this@MainActivity)

        @JavascriptInterface
        fun toggleDailyReminder(enable: Boolean) {
            DailyReminderReceiver.setEnabled(this@MainActivity, enable)
            runOnUiThread {
                Toast.makeText(
                    this@MainActivity,
                    if (enable) "已开启每晚 21:30 记账轻提醒" else "已关闭每日记账提醒",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }



        @JavascriptInterface
        fun getExtraPlatformsJson(): String {
            return JSONObject().apply {
                put("meituan", WeChatAccessibilityService.isExtraPlatformEnabled(this@MainActivity, "meituan"))
                put("taobao", WeChatAccessibilityService.isExtraPlatformEnabled(this@MainActivity, "taobao"))
                put("douyin", WeChatAccessibilityService.isExtraPlatformEnabled(this@MainActivity, "douyin"))
            }.toString()
        }

        @JavascriptInterface
        fun toggleExtraPlatform(key: String, enable: Boolean) {
            WeChatAccessibilityService.setExtraPlatformEnabled(this@MainActivity, key, enable)
            val label = when (key) {
                "meituan" -> "美团"
                "taobao" -> "淘宝"
                else -> "抖音"
            }
            runOnUiThread {
                Toast.makeText(
                    this@MainActivity,
                    if (enable) "已开启${label}支付/退款自动识别" else "已关闭${label}识别（零耗电）",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        @JavascriptInterface
        fun isChatBubbleScanEnabled(): Boolean = WeChatAccessibilityService.isChatBubbleScanEnabled(this@MainActivity)

        @JavascriptInterface
        fun toggleChatBubbleScan(enable: Boolean) {
            WeChatAccessibilityService.setChatBubbleScanEnabled(this@MainActivity, enable)
            runOnUiThread {
                Toast.makeText(
                    this@MainActivity,
                    if (enable) "已开启 1 对 1 私聊转账气泡扫描（已屏蔽群聊）" else "已关闭聊天窗口扫描：仅在点进收款/存入零钱/账单页时自动记账",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        @JavascriptInterface
        fun isAutoBookedNotifEnabled(): Boolean = PaymentNotificationService.isAutoBookedNotifEnabled(this@MainActivity)

        @JavascriptInterface
        fun toggleAutoBookedNotif(enable: Boolean) {
            PaymentNotificationService.setAutoBookedNotifEnabled(this@MainActivity, enable)
            runOnUiThread {
                Toast.makeText(
                    this@MainActivity,
                    if (enable) "已开启自动入账 1 秒纠偏轻提示" else "已关闭自动入账轻提示",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        @JavascriptInterface
        fun showBudgetAlert(title: String, body: String) {
            try {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val ch = NotificationChannel(
                        "budget_alert_channel",
                        "月度预算超支预警",
                        NotificationManager.IMPORTANCE_DEFAULT
                    ).apply {
                        description = "本月支出达到预算 80% 或 100% 时发送本地提醒"
                    }
                    nm.createNotificationChannel(ch)
                }
                val notification = NotificationCompat.Builder(this@MainActivity, "budget_alert_channel")
                    .setSmallIcon(R.mipmap.ic_launcher)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                    .build()
                nm.notify(20278, notification)
            } catch (_: Throwable) {
            }
        }

        @JavascriptInterface
        fun shareBackupFile(filename: String, content: String) {
            runOnUiThread {
                try {
                    val safeName = filename.replace(Regex("[^a-zA-Z0-9._\\-\\u4e00-\\u9fa5]"), "_")
                    val dir = File(cacheDir, "exports").apply { mkdirs() }
                    val outFile = File(dir, safeName)
                    outFile.writeText(content, Charsets.UTF_8)
                    val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", outFile)
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "application/json"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_SUBJECT, "月度记账本数据备份")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(shareIntent, "发送备份到微信 / 其他应用"))
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "分享备份失败：${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}
