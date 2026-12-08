package com.monthlytracker.app

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import java.util.Locale

class WeChatAccessibilityService : AccessibilityService() {

    private var lastScanTime = 0L
    private val mainHandler = Handler(Looper.getMainLooper())

    companion object {
        private const val WECHAT_PKG = "com.tencent.mm"
        private const val ALIPAY_PKG = "com.eg.android.AlipayGphone"
        private const val SCAN_DEBOUNCE_MS = 700L

        private val UI_NOISE = setOf(
            "完成", "返回", "关闭", "确定", "知道了", "查看账单", "账单详情", "支付成功", "付款成功",
            "已收钱", "已收款", "已存入零钱", "已存入你的零钱", "已转账", "转账成功", "交易成功",
            "对方已收钱", "对方已收款", "待确认收款", "确认收款", "当前状态", "支付方式", "转账时间",
            "收钱时间", "支付时间", "交易单号", "商户单号", "转账说明", "商品", "收款方备注",
            "常见问题", "对订单有疑惑", "联系客服", "查看零钱", "零钱余额", "零钱通", "账单服务",
            "申请电子凭证", "往来记录", "微信支付", "支付宝", "收款方", "付款方", "红包详情", "已存入零钱，可直接消费"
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
            val texts = ArrayList<String>(64)
            collectVisibleTexts(root, texts, 180)
            if (texts.size < 2) return

            parseScreenTexts(pkg, texts)
        } catch (_: Throwable) {
            // Never allow any OEM UI-tree quirk to crash or disable the AccessibilityService
        }
    }

    override fun onInterrupt() {}

    private fun collectVisibleTexts(node: AccessibilityNodeInfo?, out: MutableList<String>, limit: Int) {
        if (node == null || out.size >= limit) return
        try {
            if (node.isPassword) return
            val t = node.text?.toString()?.trim()
            if (!t.isNullOrEmpty() && t.length <= 80) {
                out.add(t)
            }
            val count = node.childCount
            for (i in 0 until count) {
                if (out.size >= limit) break
                val child = try { node.getChild(i) } catch (_: Throwable) { null }
                if (child != null) {
                    collectVisibleTexts(child, out, limit)
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun parseScreenTexts(pkg: String, texts: List<String>) {
        val joined = texts.joinToString(" ")
        if (Regex("输入支付密码|请输入支付密码|验证指纹|面容支付").containsMatchIn(joined)) return

        val isBillDetail = texts.any { it == "当前状态" || it == "账单详情" || it == "交易单号" }
        val isReceiveScreen = Regex("已收钱|已收款|已存入零钱|已存入你的零钱|已存入余额|收到.*转账|已领取.*红包").containsMatchIn(joined)
        val isPayOrSendScreen = Regex("支付成功|付款成功|已转账|转账成功|对方已收钱|付款给").containsMatchIn(joined)

        if (!isBillDetail && !isReceiveScreen && !isPayOrSendScreen) return

        val sourceLabel = if (pkg == WECHAT_PKG) "微信读屏" else "支付宝读屏"

        var detectedType: String? = null
        var amount: Double? = null

        for (t in texts) {
            val mSigned = Regex("""^([+-])\s*[¥￥]?\s*([0-9,]+\.[0-9]{2})$""").find(t)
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
                val mCurrency = Regex("""^[¥￥]\s*([0-9,]+\.[0-9]{2})$""").find(t)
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

        val finalAmount = amount ?: return
        val txType = detectedType ?: if (isReceiveScreen && !Regex("已支付|付款成功|已转账|对方已收钱").containsMatchIn(joined)) {
            "income"
        } else {
            "expense"
        }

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
            if (texts[i] == "商品" || texts[i] == "转账说明" || texts[i] == "收款方备注") {
                val nextVal = texts[i + 1]
                if (nextVal.isNotBlank() && nextVal !in UI_NOISE) {
                    extraDesc = nextVal
                    break
                }
            }
        }

        val primaryName = candidates.firstOrNull {
            !Regex("已收钱|已存入|支付成功|付款成功|转账成功|当前状态|账单").containsMatchIn(it)
        }.orEmpty()

        val hint = listOf(primaryName, extraDesc)
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(" ")
            .ifBlank { if (txType == "income") "微信收款" else "微信转账/支付" }

        val record = PaymentNotificationService.buildAndEnqueueRecord(
            context = applicationContext,
            sourceLabel = sourceLabel,
            txType = txType,
            amount = finalAmount,
            rawText = "$hint $joined",
            counterpartyHint = hint
        )

        if (record != null) {
            val signStr = if (txType == "income") "+" else "-"
            val msg = "已自动记账：$hint $signStr¥${String.format(Locale.US, "%.2f", finalAmount)}"
            mainHandler.post {
                try {
                    Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
                } catch (_: Throwable) {
                }
            }
        }
    }
}
