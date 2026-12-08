package com.monthlytracker.app

import android.accessibilityservice.AccessibilityService
import android.content.Context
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

class WeChatAccessibilityService : AccessibilityService() {

    private var lastScanTime = 0L
    private val mainHandler = Handler(Looper.getMainLooper())

    private data class ScreenNode(
        val text: String,
        val rect: Rect,
        val isEditable: Boolean
    )

    companion object {
        private const val WECHAT_PKG = "com.tencent.mm"
        private const val ALIPAY_PKG = "com.eg.android.AlipayGphone"
        private const val SCAN_DEBOUNCE_MS = 700L
        const val KEY_DEBUG_LOGS = "acc_debug_logs"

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
        } catch (_: Throwable) {
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        try {
            if (event == null) return
            val pkg = event.packageName?.toString() ?: return
            if (pkg != WECHAT_PKG && pkg != ALIPAY_PKG) return

            val now = System.currentTimeMillis()
            if (now - lastScanTime < SCAN_DEBOUNCE_MS) return
            lastScanTime = now

            val root = try { rootInActiveWindow } catch (_: Throwable) { null } ?: return
            val nodes = ArrayList<ScreenNode>(80)
            collectNodes(root, nodes, 220)
            if (nodes.size < 2) return

            val dm = resources.displayMetrics
            val screenW = dm.widthPixels.coerceAtLeast(720)
            val screenH = dm.heightPixels.coerceAtLeast(1280)

            val isChatWindow = isWeChatChatScreen(pkg, nodes, screenH)
            if (isChatWindow) {
                parsePrivateChatTransfer(nodes, screenW, screenH)
            } else {
                parseDetailScreen(pkg, nodes.map { it.text })
            }
        } catch (_: Throwable) {
        }
    }

    override fun onInterrupt() {}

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
        // 1. Identify top bar title; skip group chats ending with (N)
        val topCandidates = nodes.filter {
            it.rect.top in 1..(screenH * 0.16f).toInt() &&
                it.text != "__EDIT__" &&
                it.text.length in 1..28 &&
                !Regex("""^\d+$""").matches(it.text) &&
                !Regex("返回|更多|聊天信息|微信").matches(it.text)
        }.sortedBy { it.rect.left }

        val chatTitle = topCandidates.firstOrNull()?.text ?: return
        // Group chat usually has "(16)" or "（16）" -> skip chat-window auto-capture to avoid false positives
        if (Regex("""[（(]\d+[）)]$""").containsMatchIn(chatTitle)) return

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

    private fun parseDetailScreen(pkg: String, texts: List<String>) {
        val joined = texts.joinToString(" ")
        if (Regex("输入支付密码|请输入支付密码|验证指纹|面容支付|非本人转账").containsMatchIn(joined)) return

        val isBillDetail = texts.any { it == "当前状态" || it == "账单详情" || it == "交易单号" || it == "退款详情" }
        val isRefundScreen = Regex("退款成功|已全额退款|已部分退款|已退回|已退还|对方已退还|已被退还|已原路退回|退款到账|退回零钱|退款入账|退款金额").containsMatchIn(joined)
        val isReceiveScreen = isRefundScreen || Regex("已收钱|已收款|已存入零钱|已存入你的零钱|已存入余额|收到.*转账|已领取.*红包|转账已收款").containsMatchIn(joined)
        val isPayOrSendScreen = Regex("支付成功|付款成功|已转账|转账成功|对方已收钱|付款给").containsMatchIn(joined)

        if (!isBillDetail && !isReceiveScreen && !isPayOrSendScreen) return

        val sourceLabel = if (pkg == WECHAT_PKG) "微信读屏" else "支付宝读屏"

        var detectedType: String? = null
        var amount: Double? = null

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
            .ifBlank { if (isRefundScreen) "微信退款" else if (txType == "income") "微信收款" else "微信转账/支付" }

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
            bypassShortDedup = realDateStr != null
        )

        if (record != null) {
            val signStr = if (txType == "income") "+" else "-"
            val msg = "已自动记账：$hint $signStr¥${String.format(Locale.US, "%.2f", finalAmount)}"
            appendDebugLog("详情入账: $hint $signStr$finalAmount")
            mainHandler.post {
                try { Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show() } catch (_: Throwable) {}
            }
        }
    }
}
