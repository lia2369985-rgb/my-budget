package com.monthlytracker.app

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class WeChatAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val parseExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    @Volatile
    private var isScreenOn: Boolean = true

    @Volatile
    private var currentPkg: String = ""

    @Volatile
    private var currentClassName: String = ""

    private var screenReceiverRegistered: Boolean = false

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    isScreenOn = false
                    mainHandler.removeCallbacks(debouncedScanRunnable)
                }
                Intent.ACTION_SCREEN_ON -> {
                    isScreenOn = true
                }
            }
        }
    }

    private val debouncedScanRunnable = Runnable {
        performDebouncedScan()
    }

    private data class ScreenNode(
        val text: String,
        val rect: Rect,
        val isEditable: Boolean
    )

    companion object {
        private const val WECHAT_PKG = "com.tencent.mm"
        private const val ALIPAY_PKG = "com.eg.android.AlipayGphone"
        private const val PDD_PKG = "com.xunmeng.pinduoduo"
        private const val MEITUAN_PKG = "com.sankuai.meituan"
        private const val TAOBAO_PKG = "com.taobao.taobao"
        private const val DOUYIN_PKG = "com.ss.android.ugc.aweme"

        fun isExtraPlatformEnabled(context: Context, key: String): Boolean {
            return context.getSharedPreferences(PaymentNotificationService.PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean("extra_plat_$key", false)
        }

        fun setExtraPlatformEnabled(context: Context, key: String, enabled: Boolean) {
            context.getSharedPreferences(PaymentNotificationService.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean("extra_plat_$key", enabled).apply()
        }
        private const val DEBOUNCE_DELAY_MS = 380L
        const val KEY_DEBUG_LOGS = "acc_debug_logs"

        // High-frequency non-payment UI classes where we can skip immediately with 0 Binder calls
        private val IGNORED_CLASS_KEYWORDS = listOf(
            "SnsTimeLine",     // 微信朋友圈
            "SnsUpload",       // 发朋友圈
            "SnsBrowse",       // 朋友圈看图
            "SnsComment",      // 朋友圈评论
            "Finder",          // 微信视频号
            "AppBrand",        // 微信小程序
            "ImageGallery",    // 微信看图/视频
            "VideoActivity",   // 语音/视频通话
            "Voip",            // 语音/视频通话
            "WebViewUI",       // 公众号文章/普通网页
            "FTSMainUI",       // 微信搜索
            "ShortVideo",      // 短视频
            "LivePlayer"       // 直播
        )

        // Lightweight native text anchors checked before full tree traversal
        const val KEY_CHAT_BUBBLE_SCAN = "chat_bubble_scan_enabled"

        fun isChatBubbleScanEnabled(context: Context): Boolean {
            return context.getSharedPreferences(PaymentNotificationService.PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_CHAT_BUBBLE_SCAN, false)
        }

        fun setChatBubbleScanEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PaymentNotificationService.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_CHAT_BUBBLE_SCAN, enabled).apply()
        }

        private val FAST_ANCHORS = arrayOf(
            "¥", "￥",
            "已收款", "已收钱", "已存入零钱", "你已收款", "已被接收", "已退还",
            "支付成功", "付款成功", "账单详情", "交易单号", "退款", "已转账", "红包详情"
        )

        // Strict payment-result / refund anchors for Pinduoduo (never trigger on product browsing pages!)
        private val PDD_FAST_ANCHORS = arrayOf(
            "订单编号", "拼团中", "拼单成功", "待发货", "支付成功", "付款成功", "实付：",
            "退款成功", "退款详情", "已原路退回", "退款已到账", "返现已到账"
        )

        // Strict paid / refund anchors for optional Meituan / Taobao / Douyin (0 triggers on video feeds or browsing)
        private val EXTRA_FAST_ANCHORS = arrayOf(
            "支付成功", "付款成功", "下单成功", "实付款", "实付", "退款成功", "退款详情", "已退款"
        )

        private val UI_NOISE = setOf(
            "完成", "返回", "关闭", "确定", "知道了", "查看账单", "账单详情", "支付成功", "付款成功",
            "已收钱", "已收款", "已存入零钱", "已存入你的零钱", "已转账", "转账成功", "交易成功",
            "对方已收钱", "对方已收款", "待确认收款", "确认收款", "当前状态", "支付方式", "转账时间",
            "收钱时间", "支付时间", "交易单号", "商户单号", "转账说明", "商品", "收款方备注",
            "退款详情", "退款成功", "已全额退款", "已部分退款", "退款金额", "退回方式", "退款时间",
            "已退回零钱", "已原路退回", "对方已退还", "已退还", "已被退还", "已被接收", "到账时间", "退款进度",
            "常见问题", "对订单有疑惑", "联系客服", "查看零钱", "零钱余额", "零钱通", "账单服务",
            "申请电子凭证", "往来记录", "微信支付", "支付宝", "收款方", "付款方", "红包详情", "已存入零钱，可直接消费",
            "转账", "微信转账", "按住说话", "发送", "切换到按住说话", "更多功能按钮"
        )
    }

    override fun onServiceConnected() {
        try {
            super.onServiceConnected()
            registerScreenReceiver()
        } catch (_: Throwable) {
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        cleanupRuntime()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        cleanupRuntime()
        try {
            parseExecutor.shutdownNow()
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    private fun registerScreenReceiver() {
        if (screenReceiverRegistered) return
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            registerReceiver(screenStateReceiver, filter)
            screenReceiverRegistered = true
        } catch (_: Throwable) {
        }
    }

    private fun cleanupRuntime() {
        mainHandler.removeCallbacks(debouncedScanRunnable)
        if (screenReceiverRegistered) {
            try {
                unregisterReceiver(screenStateReceiver)
            } catch (_: Throwable) {
            }
            screenReceiverRegistered = false
        }
    }

    private fun isPackageAllowed(pkg: String): Boolean {
        return when (pkg) {
            WECHAT_PKG, ALIPAY_PKG, PDD_PKG -> true
            MEITUAN_PKG -> isExtraPlatformEnabled(applicationContext, "meituan")
            TAOBAO_PKG -> isExtraPlatformEnabled(applicationContext, "taobao")
            DOUYIN_PKG -> isExtraPlatformEnabled(applicationContext, "douyin")
            else -> false
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        try {
            if (!isScreenOn || event == null) return
            val pkg = event.packageName?.toString() ?: return
            if (!isPackageAllowed(pkg)) return
            currentPkg = pkg
            if (pkg == PDD_PKG) {
                getSharedPreferences(PaymentNotificationService.PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(PaymentNotificationService.KEY_LAST_SOURCE_APP, PDD_PKG)
                    .putLong(PaymentNotificationService.KEY_LAST_SOURCE_TIME, System.currentTimeMillis())
                    .apply()
            }

            // Track Activity/Dialog className on window state changes
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                val cls = event.className?.toString().orEmpty()
                if (cls.isNotEmpty() &&
                    !cls.startsWith("android.widget.") &&
                    !cls.startsWith("android.view.")
                ) {
                    currentClassName = cls
                }
            }

            // Fast-skip known non-payment high-frequency screens (0 Binder calls)
            val clsNow = currentClassName
            if (clsNow.isNotEmpty() && isIgnoredClass(clsNow)) {
                mainHandler.removeCallbacks(debouncedScanRunnable)
                return
            }

            // True trailing debounce: cancel rapid scrolling/typing bursts and scan once UI settles
            mainHandler.removeCallbacks(debouncedScanRunnable)
            mainHandler.postDelayed(debouncedScanRunnable, DEBOUNCE_DELAY_MS)
        } catch (_: Throwable) {
        }
    }

    override fun onInterrupt() {
        mainHandler.removeCallbacks(debouncedScanRunnable)
    }

    private fun isIgnoredClass(cls: String): Boolean {
        for (kw in IGNORED_CLASS_KEYWORDS) {
            if (cls.contains(kw, ignoreCase = true)) return true
        }
        return false
    }

    private fun hasPaymentAnchor(root: AccessibilityNodeInfo, pkg: String): Boolean {
        val anchors = when (pkg) {
            PDD_PKG -> PDD_FAST_ANCHORS
            MEITUAN_PKG, TAOBAO_PKG, DOUYIN_PKG -> EXTRA_FAST_ANCHORS
            else -> FAST_ANCHORS
        }
        for (anchor in anchors) {
            val found = try {
                root.findAccessibilityNodeInfosByText(anchor)
            } catch (_: Throwable) {
                null
            }
            if (!found.isNullOrEmpty()) return true
        }
        return false
    }

    private fun performDebouncedScan() {
        try {
            if (!isScreenOn) return
            val pkg = currentPkg
            if (!isPackageAllowed(pkg)) return
            if (currentClassName.isNotEmpty() && isIgnoredClass(currentClassName)) return

            val root = try { rootInActiveWindow } catch (_: Throwable) { null } ?: return
            val rootPkg = root.packageName?.toString() ?: pkg
            if (!isPackageAllowed(rootPkg)) return

            // Fast native anchor check: exit immediately on plain chat / browsing pages without tree recursion
            if (!hasPaymentAnchor(root, rootPkg)) return

            val nodes = ArrayList<ScreenNode>(80)
            collectNodes(root, nodes, 220)
            if (nodes.size < 2) return

            val dm = resources.displayMetrics
            val screenW = dm.widthPixels.coerceAtLeast(720)
            val screenH = dm.heightPixels.coerceAtLeast(1280)

            // Snapshot is pure data; offload regex parsing & storage writes to background single thread
            parseExecutor.execute {
                try {
                    if (rootPkg == PDD_PKG) {
                        parsePinduoduoOrderScreen(nodes, screenH)
                    } else if (rootPkg == MEITUAN_PKG || rootPkg == TAOBAO_PKG || rootPkg == DOUYIN_PKG) {
                        parseExtraPlatformOrderScreen(rootPkg, nodes, screenH)
                    } else {
                        val isChatWindow = isWeChatChatScreen(rootPkg, nodes, screenH)
                        if (isChatWindow) {
                            parsePrivateChatTransfer(nodes, screenW, screenH)
                        } else {
                            parseDetailScreen(rootPkg, nodes.map { it.text })
                        }
                    }
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun collectNodes(node: AccessibilityNodeInfo?, out: MutableList<ScreenNode>, limit: Int) {
        if (node == null || out.size >= limit) return
        try {
            if (node.isPassword) return
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val editable = node.isEditable || (node.className?.toString()?.contains("EditText") == true)
            val t = node.text?.toString()?.trim()
            if (!t.isNullOrEmpty() && t.length <= 100) {
                out.add(ScreenNode(t, rect, editable))
            } else if (editable) {
                out.add(ScreenNode("__EDIT__", rect, true))
            }
            val desc = node.contentDescription?.toString()?.trim()
            if (!desc.isNullOrEmpty() && desc != t && desc.length <= 100 &&
                Regex("""[¥￥0-9]|退款|收款|转账|支付|语音|表情|更多功能""").containsMatchIn(desc)
            ) {
                out.add(ScreenNode(desc, rect, editable))
            }
            val count = node.childCount
            for (i in 0 until count) {
                if (out.size >= limit) break
                val child = try { node.getChild(i) } catch (_: Throwable) { null }
                if (child != null) collectNodes(child, out, limit)
            }
        } catch (_: Throwable) {
        }
    }

    private fun isWeChatChatScreen(pkg: String, nodes: List<ScreenNode>, screenH: Int): Boolean {
        if (pkg != WECHAT_PKG) return false
        val hasBottomEdit = nodes.any { it.isEditable && it.rect.top > (screenH * 0.65f) }
        val hasVoiceOrPlus = nodes.any {
            it.rect.top > (screenH * 0.75f) &&
                Regex("按住说话|语音|表情|更多功能").containsMatchIn(it.text)
        }
        return hasBottomEdit || hasVoiceOrPlus
    }

    private fun parsePrivateChatTransfer(nodes: List<ScreenNode>, screenW: Int, screenH: Int) {
        // If user disabled chat-window scanning (default off for zero group-chat false positives), only record on detail/wallet-receipt screens
        if (!isChatBubbleScanEnabled(applicationContext)) return

        // 1. Inspect ENTIRE top bar for ANY group chat indicator: "(16)", "（16）", "群聊", "群"
        val topBarAll = nodes.filter { it.rect.top in 1..(screenH * 0.16f).toInt() && it.text != "__EDIT__" }
        if (topBarAll.any { Regex("""[（(]\d+[）)]|群聊|讨论组""").containsMatchIn(it.text) }) return

        val topCandidates = topBarAll.filter {
            it.text.length in 1..28 &&
                !Regex("""^\d+$""").matches(it.text) &&
                !Regex("返回|更多|聊天信息|微信").matches(it.text)
        }.sortedBy { it.rect.left }

        val chatTitle = topCandidates.firstOrNull()?.text ?: return
        if (Regex("""[（(]\d+[）)]|群$""").containsMatchIn(chatTitle)) return

        // 2. Find visible transfer bubbles inside message area (15%..84% screen height)
        val msgNodes = nodes.filter {
            it.rect.top > (screenH * 0.14f) && it.rect.bottom < (screenH * 0.86f) && it.text != "__EDIT__"
        }

        // Locate amount nodes like ¥2.00 paired with nearby status nodes (已收款 / 已被接收 / 已退还 / 已被退还)
        data class BubbleMatch(val amount: Double, val status: String, val centerX: Int, val centerY: Int)
        val matches = ArrayList<BubbleMatch>()

        for (amtNode in msgNodes) {
            val mAmt = Regex("""^[¥￥]\s*([0-9,]+(?:\.[0-9]{1,2})?)$""").find(amtNode.text) ?: continue
            val amount = mAmt.groupValues[1].replace(",", "").toDoubleOrNull() ?: continue
            if (amount <= 0.0 || amount > 1_000_000.0) continue

            val statusNode = msgNodes.firstOrNull { st ->
                st !== amtNode &&
                    kotlin.math.abs(st.rect.centerY() - amtNode.rect.centerY()) < 160 &&
                    kotlin.math.abs(st.rect.centerX() - amtNode.rect.centerX()) < (screenW * 0.45f) &&
                    Regex("^(已收款|已收钱|已被接收|已退还|已被退还)$").matches(st.text)
            } ?: continue

            matches.add(BubbleMatch(amount, statusNode.text, amtNode.rect.centerX(), amtNode.rect.centerY()))
        }

        if (matches.isEmpty()) return

        // Only inspect the bottom-most (latest) transfer bubble on screen
        val latest = matches.maxByOrNull { it.centerY } ?: return
        val isRightSide = latest.centerX > (screenW * 0.48f)

        val txType: String
        val statusLabel: String
        when {
            // Right bubble (you sent it)
            isRightSide && (latest.status == "已被接收" || latest.status == "已收款" || latest.status == "已收钱") -> {
                txType = "expense"
                statusLabel = "转账给$chatTitle"
            }
            isRightSide && (latest.status == "已被退还" || latest.status == "已退还") -> {
                txType = "income"
                statusLabel = "${chatTitle}转账退还"
            }
            // Left bubble (friend sent it to you)
            !isRightSide && (latest.status == "已收款" || latest.status == "已收钱") -> {
                txType = "income"
                statusLabel = "收到${chatTitle}转账"
            }
            // Left bubble returned by you -> net 0, ignore
            else -> return
        }

        val inferredDate = inferChatBubbleDate(msgNodes, latest.centerY)
        val dateToUse = inferredDate ?: SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val pKey = "chat|$chatTitle|$txType|${String.format(Locale.US, "%.2f", latest.amount)}|${latest.status}|$dateToUse"

        val record = PaymentNotificationService.buildAndEnqueueRecord(
            context = applicationContext,
            sourceLabel = "微信私聊",
            txType = txType,
            amount = latest.amount,
            rawText = "$statusLabel ${latest.status} 微信转账 $chatTitle",
            counterpartyHint = statusLabel,
            customDateStr = dateToUse,
            persistentKey = pKey,
            hasExactDate = inferredDate != null,
            bypassShortDedup = false
        )

        if (record != null) {
            val signStr = if (txType == "income") "+" else "-"
            val msg = "已自动记账：$statusLabel $signStr¥${String.format(Locale.US, "%.2f", latest.amount)}"
            appendDebugLog("私聊入账: $statusLabel $signStr${latest.amount}")
            mainHandler.post {
                try { Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show() } catch (_: Throwable) {}
            }
        }
    }

    private fun inferChatBubbleDate(msgNodes: List<ScreenNode>, bubbleY: Int): String? {
        val above = msgNodes.filter { it.rect.centerY() < bubbleY }.sortedByDescending { it.rect.centerY() }
        val cal = Calendar.getInstance()
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        for (n in above) {
            val t = n.text
            val mFull = Regex("""(\d{4})年(\d{1,2})月(\d{1,2})日""").find(t)
            if (mFull != null) {
                return "${mFull.groupValues[1]}-${mFull.groupValues[2].padStart(2, '0')}-${mFull.groupValues[3].padStart(2, '0')}"
            }
            val mMd = Regex("""(\d{1,2})月(\d{1,2})日""").find(t)
            if (mMd != null) {
                val y = cal.get(Calendar.YEAR)
                return "$y-${mMd.groupValues[1].padStart(2, '0')}-${mMd.groupValues[2].padStart(2, '0')}"
            }
            if (t.startsWith("昨天")) {
                cal.add(Calendar.DAY_OF_YEAR, -1)
                return sdf.format(cal.time)
            }
            if (t.startsWith("前天")) {
                cal.add(Calendar.DAY_OF_YEAR, -2)
                return sdf.format(cal.time)
            }
        }
        return null
    }

    private fun appendDebugLog(line: String) {
        try {
            val prefs = getSharedPreferences(PaymentNotificationService.PREFS_NAME, Context.MODE_PRIVATE)
            val arr = try { JSONArray(prefs.getString(KEY_DEBUG_LOGS, "[]") ?: "[]") } catch (_: Exception) { JSONArray() }
            val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            arr.put("[$ts] $line")
            val trimmed = JSONArray()
            val start = (arr.length() - 6).coerceAtLeast(0)
            for (i in start until arr.length()) trimmed.put(arr.getString(i))
            prefs.edit().putString(KEY_DEBUG_LOGS, trimmed.toString()).apply()
        } catch (_: Throwable) {
        }
    }


    private fun parseExtraPlatformOrderScreen(pkg: String, nodes: List<ScreenNode>, screenH: Int) {
        val texts = nodes.map { it.text }
        val joined = texts.joinToString(" ")
        if (Regex("输入支付密码|验证指纹|面容支付|立即支付|确认支付|去支付|提交订单|确认付款|待付款|开通免密").containsMatchIn(joined)) return

        val isRefund = Regex("退款成功|退款详情|已全额退款|已退款|已原路退回|退款已到账").containsMatchIn(joined)
        val isPaid = Regex("支付成功|付款成功|下单成功|商家已接单|等待商家接单|买家已付款").containsMatchIn(joined)
        if (!isRefund && !isPaid) return

        val mAmt = Regex("""(?:实付款|实际支付|实付|支付金额|退款金额|已退回)[^0-9¥￥]{0,8}[¥￥]?\s*([0-9,]+(?:\.[0-9]{1,2})?)""").find(joined)
            ?: Regex("""[¥￥]\s*([0-9,]+(?:\.[0-9]{1,2})?)""").find(joined)
        val amount = mAmt?.groupValues?.get(1)?.replace(",", "")?.toDoubleOrNull() ?: return
        if (amount <= 0.0 || amount > 1_000_000.0) return

        val platName = when (pkg) {
            MEITUAN_PKG -> "美团"
            TAOBAO_PKG -> "淘宝"
            else -> "抖音"
        }
        val txType = if (isRefund) "income" else "expense"
        val hint = if (isRefund) "${platName}退款" else if (pkg == MEITUAN_PKG) "美团外卖/消费" else "${platName}购物"

        val record = PaymentNotificationService.buildAndEnqueueRecord(
            context = applicationContext,
            sourceLabel = "${platName}读屏",
            txType = txType,
            amount = amount,
            rawText = "$hint $joined".take(120),
            counterpartyHint = hint,
            hasExactDate = false,
            bypassShortDedup = true,
            isEnrichment = true
        )
        if (record != null) {
            val signStr = if (txType == "income") "+" else "-"
            val msg = "已自动记账：$hint $signStr¥${String.format(Locale.US, "%.2f", amount)}"
            appendDebugLog("${platName}入账: $hint $signStr$amount")
            mainHandler.post {
                try { Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show() } catch (_: Throwable) {}
            }
        }
    }

    private fun parsePinduoduoOrderScreen(nodes: List<ScreenNode>, screenH: Int) {
        val texts = nodes.map { it.text }
        val joined = texts.joinToString(" ")
        if (Regex("输入支付密码|请输入支付密码|验证指纹|面容支付|立即支付|确认支付|去支付|待付款|免密支付开通").containsMatchIn(joined)) return

        // STRICTLY block PDD Order List / Search pages (which stack multiple old orders and have no 订单编号!)
        if (Regex("搜索更多|去搜索|全部订单|购后小助手|追加评价").containsMatchIn(joined)) return
        val paidCount = Regex("实付[：:]").findAll(joined).count()
        if (paidCount > 1) return

        // MUST be a single Order Detail or Refund Detail page containing an explicit 订单编号 (e.g. 261212-076839677513293)
        val mOrd = Regex("""(\d{6})-(\d{12,20})""").find(joined) ?: return
        if (!joined.contains("订单编号") && !joined.contains("退款详情")) return

        val orderToken = mOrd.value
        val ymd = mOrd.groupValues[1]
        val yy = ymd.substring(0, 2).toIntOrNull()
        val mm = ymd.substring(2, 4).toIntOrNull()
        val dd = ymd.substring(4, 6).toIntOrNull()
        val orderDate = if (yy != null && mm != null && dd != null && mm in 1..12 && dd in 1..31) {
            "20${ymd.substring(0, 2)}-${ymd.substring(2, 4)}-${ymd.substring(4, 6)}"
        } else null

        // Never auto-record old historical orders (> 7 days old) when user is just viewing past records!
        if (orderDate != null) {
            try {
                val parsed = SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(orderDate)
                if (parsed != null) {
                    val ageDays = (System.currentTimeMillis() - parsed.time) / (24L * 3600L * 1000L)
                    if (ageDays > 7L || ageDays < -1L) return
                }
            } catch (_: Throwable) {
            }
        }

        // Ignore "申请退款" button text; only treat as refund on true refund-completed detail pages
        val cleanForRefund = joined.replace("申请退款", "").replace("退货包运费", "").replace("7天无理由退货", "")
        val isRefund = Regex("退款成功|退款详情|已全额退款|已原路退回|退款已到账|退回多多钱包|返现已到账").containsMatchIn(cleanForRefund)
        val isPaidOrder = Regex("拼团中|拼单成功|待发货|已发货|待收货|支付成功|付款成功|交易成功|仅用\\d+小时发货|商家已发货").containsMatchIn(joined)
        if (!isRefund && !isPaidOrder) return

        // Extract actual paid / refund amount (strictly anchored so bottom recommended items never match)
        val mAmt = Regex("""(?:实付|实际支付|支付金额|多多支付|退款金额|已退回|返现已到账)[^0-9¥￥]{0,8}[¥￥]?\s*([0-9,]+(?:\.[0-9]{1,2})?)""").find(joined)
        val amount = mAmt?.groupValues?.get(1)?.replace(",", "")?.toDoubleOrNull() ?: return
        if (amount <= 0.0 || amount > 1_000_000.0) return

        // Only inspect nodes ABOVE "实付" / "订单编号" so bottom recommended products ("百事可乐" etc.) are excluded!
        val cutoffY = nodes.firstOrNull {
            it.text.contains("实付") || it.text.contains("订单编号")
        }?.rect?.top ?: (screenH * 0.58f).toInt()

        val upperTexts = nodes.filter { n ->
            n.rect.top > (screenH * 0.14f) &&
                n.rect.bottom <= (cutoffY + 30) &&
                n.text.length in 2..48 &&
                !Regex("""^[¥￥+-]?[0-9,]+(?:\.[0-9]{1,2})?$|^[×xX]\d+$""").matches(n.text) &&
                !Regex("""\d{3}\*{3,4}\d{4}""").containsMatchIn(n.text) &&
                !Regex("""^(拼团中|拼单成功|待发货|已发货|待收货|修改|展开|复制|联系商家|秒杀|百亿补贴|12\.12|7天价保|退货包运费|免运费|还差\d+人|预计支付|查看更多|商品快照|订单编号|实付)""").containsMatchIn(n.text) &&
                !Regex("""省|市|区|县|路\d+号|街道|宿舍|学院|大学""").containsMatchIn(n.text)
        }.map { it.text }.distinct()

        val titleHint = upperTexts.take(2).joinToString(" ").take(28)
        val txType = if (isRefund) "income" else "expense"
        val hint = if (titleHint.isNotBlank()) {
            if (isRefund) "拼多多退款 $titleHint" else "拼多多 $titleHint"
        } else {
            if (isRefund) "拼多多退款" else "拼多多购物"
        }

        val pKey = if (orderToken.isNotEmpty()) {
            "pdd_ord|$txType|$orderToken"
        } else null

        val record = PaymentNotificationService.buildAndEnqueueRecord(
            context = applicationContext,
            sourceLabel = "拼多多读屏",
            txType = txType,
            amount = amount,
            rawText = "$hint $titleHint",
            counterpartyHint = hint,
            customDateStr = orderDate,
            persistentKey = pKey,
            hasExactDate = orderDate != null,
            bypassShortDedup = true,
            isEnrichment = true
        )

        if (record != null) {
            val signStr = if (txType == "income") "+" else "-"
            val msg = "已自动记账/补全：$hint $signStr¥${String.format(Locale.US, "%.2f", amount)}"
            appendDebugLog("拼多多订单: $hint $signStr$amount")
            mainHandler.post {
                try { Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show() } catch (_: Throwable) {}
            }
        }
    }

    private fun parseDetailScreen(pkg: String, texts: List<String>) {
        val joined = texts.joinToString(" ")
        if (Regex("输入支付密码|请输入支付密码|验证指纹|面容支付|非本人转账").containsMatchIn(joined)) return
        if (pkg == PDD_PKG && Regex("立即支付|确认支付|去支付|待付款|免密支付开通").containsMatchIn(joined)) return

        val isBillDetail = texts.any { it == "当前状态" || it == "账单详情" || it == "交易单号" || it == "退款详情" }
        val isRefundScreen = Regex("退款成功|已全额退款|已部分退款|已退回|已退还|对方已退还|已被退还|已原路退回|退款到账|退回零钱|退款入账|退款金额").containsMatchIn(joined)
        val isOtherReceived = Regex("对方已收钱|对方已收款|待对方收款|待确认收款|手慢了|已领完").containsMatchIn(joined) &&
            !Regex("已存入零钱|已存入你的零钱|你已收款|已存入余额").containsMatchIn(joined)
        val isReceiveScreen = isRefundScreen || (!isOtherReceived && Regex("已存入零钱|已存入你的零钱|已存入余额|你已收款|已收钱|已收款|收到.*转账|已领取.*红包|转账已收款").containsMatchIn(joined))
        val isPayOrSendScreen = Regex("支付成功|付款成功|拼单成功|已转账|转账成功|对方已收钱|付款给").containsMatchIn(joined)

        if (!isBillDetail && !isReceiveScreen && !isPayOrSendScreen) return

        val sourceLabel = when (pkg) {
            WECHAT_PKG -> "微信读屏"
            PDD_PKG -> "拼多多读屏"
            else -> "支付宝读屏"
        }

        var detectedType: String? = null
        var amount: Double? = null

        if (pkg == PDD_PKG) {
            val mPdd = Regex("""(?:实付|实际支付|支付金额|多多支付|退款金额|已退回|返现已到账)[^0-9¥￥]{0,6}[¥￥]?\s*([0-9,]+(?:\.[0-9]{1,2})?)""").find(joined)
            if (mPdd != null) {
                val v = mPdd.groupValues[1].replace(",", "").toDoubleOrNull()
                if (v != null && v > 0.0) amount = v
            }
        }

        if (amount == null) {
            for (t in texts) {
                val mSigned = Regex("""^([+-])\s*[¥￥]?\s*([0-9,]+(?:\.[0-9]{1,2})?)$""").find(t)
                if (mSigned != null) {
                    val sign = mSigned.groupValues[1]
                    val v = mSigned.groupValues[2].replace(",", "").toDoubleOrNull()
                    if (v != null && v > 0.0) {
                        amount = v
                        detectedType = if (sign == "+") "income" else "expense"
                        break
                    }
                }
            }
        }

        if (amount == null) {
            for (t in texts) {
                val mCurrency = Regex("""^[¥￥]\s*([0-9,]+(?:\.[0-9]{1,2})?)$""").find(t)
                    ?: Regex("""^([0-9,]+\.[0-9]{2})\s*元?$""").find(t)
                if (mCurrency != null) {
                    val v = mCurrency.groupValues[1].replace(",", "").toDoubleOrNull()
                    if (v != null && v > 0.0) {
                        amount = v
                        break
                    }
                }
            }
        }

        if (amount == null) {
            val cleaned = joined.replace(Regex("""(?:可用)?余额[：:为人民币¥￥\s]*[0-9,]+(?:\.[0-9]{1,2})?元?"""), " ")
            val mInline = Regex("""(?:退款金额|已退回|已退还|退款|收款|实付|支付|转账|金额)[^0-9¥￥]{0,6}[¥￥]?\s*([0-9,]+(?:\.[0-9]{1,2})?)""").find(cleaned)
                ?: Regex("""[¥￥]\s*([0-9,]+(?:\.[0-9]{1,2})?)""").find(cleaned)
                ?: Regex("""([0-9,]+\.[0-9]{2})\s*元""").find(cleaned)
            if (mInline != null) {
                val v = mInline.groupValues[1].replace(",", "").toDoubleOrNull()
                if (v != null && v > 0.0) amount = v
            }
        }

        val finalAmount = amount ?: return

        val txType = when {
            isRefundScreen -> "income"
            detectedType != null -> detectedType
            isReceiveScreen && !Regex("已支付|付款成功|已转账|对方已收钱").containsMatchIn(joined) -> "income"
            else -> "expense"
        }

        // Extract real date & timestamp / order ID for permanent dedup
        val mFullTime = Regex("""(\d{4})[-/年](\d{1,2})[-/月](\d{1,2})日?\s+(\d{1,2}:\d{2}(?::\d{2})?)""").find(joined)
        val realDateStr = if (mFullTime != null) {
            val y = mFullTime.groupValues[1]
            val m = mFullTime.groupValues[2].padStart(2, '0')
            val d = mFullTime.groupValues[3].padStart(2, '0')
            "$y-$m-$d"
        } else null
        val timeStampToken = mFullTime?.value ?: ""
        val orderToken = texts.firstOrNull { Regex("""^\d{16,36}$""").matches(it) } ?: ""

        val candidates = texts.filter { t ->
            t.length in 2..36 &&
                t !in UI_NOISE &&
                !Regex("""^[+-]?[¥￥]?[0-9,]+(?:\.[0-9]{1,2})?元?$""").matches(t) &&
                !Regex("""^\d{4}[-/年]\d{1,2}[-/月]\d{1,2}""").containsMatchIn(t) &&
                !Regex("""^\d{10,}$""").matches(t) &&
                !Regex("""^(零钱|银行卡|储蓄卡|信用卡|花呗|余额宝|亲属卡)""").containsMatchIn(t)
        }

        var extraDesc = ""
        for (i in 0 until texts.size - 1) {
            if (texts[i] == "商品" || texts[i] == "转账说明" || texts[i] == "收款方备注" || texts[i] == "商户全称") {
                val nextVal = texts[i + 1]
                if (nextVal.isNotBlank() && nextVal !in UI_NOISE) {
                    extraDesc = nextVal
                    break
                }
            }
        }

        val primaryName = candidates.firstOrNull {
            !Regex("已收钱|已存入|支付成功|付款成功|转账成功|当前状态|账单|退款成功|已退回|已退还|已全额退款").containsMatchIn(it)
        }.orEmpty()

        val hint = listOf(primaryName, extraDesc)
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(" ")
            .ifBlank { if (pkg == PDD_PKG) (if (isRefundScreen) "拼多多退款" else "拼多多购物") else if (isRefundScreen) "微信退款" else if (txType == "income") "微信收款" else "微信转账/支付" }

        val pKey = if (orderToken.isNotEmpty()) {
            "ord|$orderToken"
        } else if (timeStampToken.isNotEmpty()) {
            "ts|$txType|${String.format(Locale.US, "%.2f", finalAmount)}|$timeStampToken"
        } else null

        val record = PaymentNotificationService.buildAndEnqueueRecord(
            context = applicationContext,
            sourceLabel = sourceLabel,
            txType = txType,
            amount = finalAmount,
            rawText = "$hint $joined",
            counterpartyHint = hint,
            customDateStr = realDateStr,
            persistentKey = pKey,
            hasExactDate = realDateStr != null,
            bypassShortDedup = realDateStr != null,
            isEnrichment = hint.isNotBlank() && !Regex("^(微信转账/支付|微信收款|微信退款)$").matches(hint)
        )

        if (record != null) {
            if (txType == "income") {
                // Wallet receipt captured automatically -> clear any pending manual quick-entry draft!
                PaymentNotificationService.clearPendingQuickDraft(applicationContext)
            }
            val signStr = if (txType == "income") "+" else "-"
            val msg = "已自动记账：$hint $signStr¥${String.format(Locale.US, "%.2f", finalAmount)}"
            appendDebugLog("详情入账: $hint $signStr$finalAmount")
            mainHandler.post {
                try { Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show() } catch (_: Throwable) {}
            }
        }
    }
}
