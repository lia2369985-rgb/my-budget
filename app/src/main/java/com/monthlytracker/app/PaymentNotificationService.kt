package com.monthlytracker.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.os.Build
import androidx.core.app.NotificationCompat
import android.content.Context
import android.content.Intent
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class PaymentNotificationService : NotificationListenerService() {

    companion object {
        const val PREFS_NAME = "auto_expense_store"
        const val KEY_PENDING_JSON = "pending_expenses"
        const val KEY_PERSONA = "active_persona"
        const val KEY_MERCHANT_RULES = "merchant_rules_json"
        const val KEY_SELF_ALIASES = "self_aliases_json"
        const val KEY_LAST_DEDUP = "last_dedup_key"
        const val KEY_LAST_DEDUP_TIME = "last_dedup_time"
        const val KEY_LAST_SOURCE_APP = "last_source_app"
        const val KEY_LAST_SOURCE_TIME = "last_source_time"
        const val ACTION_NEW_EXPENSE = "com.monthlytracker.app.NEW_EXPENSE"

        private const val WECHAT_PKG = "com.tencent.mm"
        private const val ALIPAY_PKG = "com.eg.android.AlipayGphone"
        private const val PDD_PKG = "com.xunmeng.pinduoduo"
        private val SMS_PKG_HINTS = listOf("mms", "messaging", "sms", "telephony", "contacts")

        private val IGNORE_KEYWORDS = listOf(
            "验证码", "动态码", "校验码", "还款提醒", "账单已出", "转账过期未收",
            // Anti-ad & marketing promo blacklist
            "领至高", "最高领", "至高", "先到先得", "立即领取", "点击领取", "即将到期", "点击查看",
            "看车", "购车权益", "打车券", "优惠券", "代金券", "满减券", "立减金", "红包雨",
            "额度实时更新", "花呗额度", "借呗额度", "可借额度", "额度详情", "瓜分", "抽奖",
            "免费领", "限时特惠", "直播间", "抢购", "有哪些", "支付宝卡包", "卡包", "购车",
            "专属权益", "会员权益", "邀请好友", "助力", "砍一刀", "特价", "秒杀", "大促", "推荐",
            // PDD promo & price-drop blacklist
            "商品降价", "降价提醒", "消费金", "申请消费金", "下单直接抵扣", "直接抵扣", "膨胀金",
            "补贴金", "无门槛", "省钱月卡", "待使用", "快去使用", "即将失效", "会员领取提醒"
        )
        private val INCOME_KEYWORDS = listOf(
            "收款成功", "已收款", "已收钱", "向你付款", "收到转账", "到账", "转入", "入账",
            "代发工资", "发薪", "奖学金", "助学金", "退税", "报销", "返现", "收益",
            "向你转账", "提现成功", "红包已存入", "已存入零钱", "被试费", "退款成功",
            "已退款", "退款到账", "退回至您", "运费险", "公积金提取", "理赔", "分成", "对方已退还"
        )
        private val EXPENSE_KEYWORDS = listOf(
            "已支付", "支付成功", "付款成功", "向.*付款", "支出", "消费", "扣款", "转出",
            "刷卡", "花呗扣款", "花呗支付", "快捷支付", "网上支付", "零钱转账", "微信转账",
            "转账给", "发出红包", "亲属卡扣款", "成功支付", "成功付款"
        )
        private val BANK_KEYWORDS = listOf(
            "银行", "信用卡", "借记卡", "储蓄卡", "尾号", "银联", "云闪付", "工行", "建行",
            "农行", "中行", "招行", "交行", "邮储", "平安", "浦发", "中信", "民生", "广发", "兴业", "光大"
        )

        fun parseNotification(context: Context, pkg: String, title: String, content: String): JSONObject? {
            val fullText = "$title $content".replace(Regex("""\s+"""), " ").trim()
            if (fullText.isEmpty() || IGNORE_KEYWORDS.any { fullText.contains(it) }) return null
            // Reject marketing sentences mentioning 万元 / 权益 / 券 without an explicit completed transaction verb
            if (Regex("万元|权益|优惠|折扣|领券|打车券|红包待领").containsMatchIn(fullText) &&
                !Regex("已支付|支付成功|付款成功|扣款|退款成功|到账|已收款").containsMatchIn(fullText)
            ) return null

            // Strip app brand names BEFORE checking transaction verbs so "上支付宝看车" never matches "支付"!
            val verbText = fullText
                .replace("支付宝", "")
                .replace("微信支付", "")
                .replace("多多支付", "")
                .replace("云闪付", "")
                .trim()

            val isExplicitExpense = Regex("已支付|支付成功|付款成功|向.*付款|向.*转账|转账给|快捷支付支出|消费人民币|扣款|发出红包").containsMatchIn(verbText)
            val isIncome = INCOME_KEYWORDS.any { verbText.contains(it) } && !isExplicitExpense
            val isExpense = EXPENSE_KEYWORDS.any { kw ->
                if (kw.contains(".*")) Regex(kw).containsMatchIn(verbText) else verbText.contains(kw)
            }
            if (!isIncome && !isExpense) return null

            val sourceLabel = when {
                pkg == WECHAT_PKG -> "微信"
                pkg == ALIPAY_PKG -> "支付宝"
                pkg == PDD_PKG -> {
                    val isRealPddTx = Regex("退款成功|已退款|退款到账|退回至您|返现已到账|多多钱包扣款|多多支付扣款").containsMatchIn(fullText)
                    if (!isRealPddTx) return null
                    "拼多多"
                }
                SMS_PKG_HINTS.any { pkg.lowercase(Locale.ROOT).contains(it) } ||
                    BANK_KEYWORDS.any { fullText.contains(it) } -> {
                    if (BANK_KEYWORDS.none { fullText.contains(it) }) return null
                    "银行短信"
                }
                else -> return null
            }

            val amount = extractAmount(fullText) ?: return null
            if (amount <= 0.0 || amount > 10_000_000.0) return null

            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val persona = prefs.getString(KEY_PERSONA, "student") ?: "student"
            val rulesJson = prefs.getString(KEY_MERCHANT_RULES, "{}") ?: "{}"
            val aliasesJson = prefs.getString(KEY_SELF_ALIASES, "[]") ?: "[]"

            val isTransferText = Regex("转账|红包|转入|转出").containsMatchIn(fullText)
            val isSelfTransfer = isTransferText && matchesSelfAlias(fullText, aliasesJson)

            val txType = if (isIncome) "income" else "expense"
            val category = if (isIncome) {
                if (isHolidayGiftIncome(fullText, amount) && persona == "student") "elder_gift"
                else matchLearnedMerchant(fullText, txType, rulesJson) ?: guessIncomeCategory(fullText, persona, amount)
            } else {
                matchLearnedMerchant(fullText, txType, rulesJson) ?: guessExpenseCategory(fullText, persona, amount)
            }

            val cleanBody = fullText.replace("微信支付", "").replace("支付宝", "").trim().take(30)
            val isGenericPayOnly = Regex("""^(?:已)?(?:支付|付款|消费|支出|扣款)[¥￥人民币RMB\s0-9.,元]*$""").matches(cleanBody)

            // If generic WeChat/Alipay pay arrives within 35s of leaving Pinduoduo, inherit PDD shopping context
            val lastSrc = prefs.getString(KEY_LAST_SOURCE_APP, "") ?: ""
            val lastSrcAge = System.currentTimeMillis() - prefs.getLong(KEY_LAST_SOURCE_TIME, 0L)
            val recentPdd = !isIncome && isGenericPayOnly && lastSrc == PDD_PKG && lastSrcAge in 0..35_000L

            val finalCategory = if (recentPdd) "shopping" else category
            val mealLbl = if (!isIncome && !recentPdd && finalCategory == "food" && isGenericPayOnly) getMealPeriodLabel(amount) else null
            val isPddRefund = pkg == PDD_PKG && isIncome && fullText.contains("退款")
            val note = when {
                isSelfTransfer -> "[内部互转] $cleanBody"
                isPddRefund -> "[拼多多] 退款到账"
                recentPdd -> "[拼多多·微信支付] 购物消费"
                mealLbl != null -> "[$sourceLabel] $mealLbl"
                else -> "[$sourceLabel] $cleanBody"
            }
            val dateStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

            return JSONObject().apply {
                put("id", "auto_${System.currentTimeMillis()}_${(100..999).random()}")
                put("type", txType)
                put("date", dateStr)
                put("amount", String.format(Locale.US, "%.2f", amount).toDouble())
                put("category", finalCategory)
                put("note", note)
                put("isInternalTransfer", isSelfTransfer)
                put("isGenericNote", isGenericPayOnly)
                put("payMethodHint", extractPayMethodHint(fullText))
                put("createdAt", System.currentTimeMillis())
                put("source", sourceLabel)
            }
        }

        private fun extractPayMethodHint(text: String): String {
            if (text.isBlank()) return ""
            val parts = mutableListOf<String>()
            val bankNames = listOf(
                "工商银行", "工行", "农业银行", "农行", "建设银行", "建行", "中国银行", "中行",
                "交通银行", "交行", "邮政储蓄银行", "邮储银行", "邮储", "邮政银行",
                "招商银行", "招行", "平安银行", "浦发银行", "浦东发展银行", "中信银行",
                "民生银行", "广发银行", "兴业银行", "光大银行", "华夏银行", "浙商银行",
                "渤海银行", "恒丰银行", "北京银行", "上海银行", "宁波银行", "南京银行",
                "江苏银行", "杭州银行", "广州银行", "广州农商", "广东农信", "农村信用社",
                "深圳农商", "东莞银行", "成都银行", "重庆银行", "徽商银行", "天津银行",
                "长沙银行", "北京农商", "上海农商", "花呗", "余额宝", "零钱通", "零钱"
            )
            for (b in bankNames) {
                if (text.contains(b)) {
                    parts.add(b)
                    break
                }
            }
            val tailPatterns = listOf(
                Regex("""尾号\s*[（(]?\s*(\d{4})\s*[)）]?"""),
                Regex("""[（(]\s*(\d{4})\s*[)）]"""),
                Regex("""\*+(\d{4})""")
            )
            for (pat in tailPatterns) {
                val m = pat.find(text)
                if (m != null) {
                    parts.add("尾号${m.groupValues[1]}")
                    break
                }
            }
            return parts.joinToString(" ").trim()
        }

        private fun matchesSelfAlias(fullText: String, aliasesJson: String): Boolean {
            return try {
                val arr = JSONArray(aliasesJson)
                val lower = fullText.lowercase(Locale.ROOT)
                for (i in 0 until arr.length()) {
                    val alias = arr.optString(i, "").trim().lowercase(Locale.ROOT)
                    if (alias.isNotEmpty() && lower.contains(alias)) return true
                }
                false
            } catch (_: Exception) {
                false
            }
        }

        private fun matchLearnedMerchant(fullText: String, txType: String, rulesJson: String): String? {
            return try {
                val obj = JSONObject(rulesJson)
                val lower = fullText.lowercase(Locale.ROOT)
                var bestKey = ""
                var bestCat: String? = null
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val rule = obj.optJSONObject(k) ?: continue
                    val ruleType = rule.optString("type", "expense")
                    if (ruleType != txType) continue
                    val lk = k.trim().lowercase(Locale.ROOT)
                    if (lk.length >= 2 && lower.contains(lk) && lk.length > bestKey.length) {
                        bestKey = lk
                        bestCat = rule.optString("category", "")
                    }
                }
                if (bestCat.isNullOrBlank()) null else bestCat
            } catch (_: Exception) {
                null
            }
        }

        private fun extractAmount(text: String): Double? {
            val cleaned = text.replace(Regex("""(?:可用)?余额[：:为人民币¥￥\s]*[0-9,]+(?:\.[0-9]{1,2})?元?"""), " ")
            val patterns = listOf(
                Regex("""(?:收款|收到|到账|入账|转入|收入|发薪|工资|退款|理赔|提取|支付|付款|支出|消费|扣款|转出|刷卡|实付|金额|转账)[^0-9¥￥]{0,8}[¥￥]?(?:人民币|RMB)?\s*([0-9,]+(?:\.[0-9]{1,2})?)"""),
                Regex("""[¥￥]\s*([0-9,]+(?:\.[0-9]{1,2})?)"""),
                Regex("""(?:人民币|RMB)\s*([0-9,]+(?:\.[0-9]{1,2})?)"""),
                Regex("""([0-9,]+\.[0-9]{1,2})\s*元"""),
                Regex("""([0-9,]+)\s*元""")
            )
            for (p in patterns) {
                val m = p.find(cleaned)
                if (m != null) {
                    val value = m.groupValues[1].replace(",", "").toDoubleOrNull()
                    if (value != null && value > 0.0) return value
                }
            }
            return null
        }

        private fun guessExpenseCategory(text: String, persona: String, amount: Double): String {
            val s = text.lowercase(Locale.ROOT)
            val matched = when {
                Regex("openai|chatgpt|gpt|claude|anthropic|gemini|cursor|midjourney|deepseek|kimi|豆包|通义|perplexity|copilot|gpu|算力|api|ai会员|ai订阅").containsMatchIn(s) -> "ai"
                Regex("咖啡|奶茶|星巴克|瑞幸|luckin|库迪|霸王茶姬|喜茶|奈雪|蜜雪|古茗|茶百道|沪上阿姨|益禾堂|书亦|零食|甜品").containsMatchIn(s) -> "drink"
                persona == "student" && Regex("教材|书|打印|考证|四六级|考研|网课|论文|资料|文具").containsMatchIn(s) -> "study"
                persona == "student" && Regex("约会|情侣|花束|纪念日").containsMatchIn(s) -> "love"
                persona == "freelance" && Regex("云服务|阿里云|腾讯云|vercel|域名|服务器|notion|figma").containsMatchIn(s) -> "cloud"
                persona == "freelance" && Regex("社保|医保|个税|税费").containsMatchIn(s) -> "tax_ins"
                Regex("盒马|山姆|超市|生鲜|水果|便利店|洗衣液|抽纸|日用").containsMatchIn(s) -> "grocery"
                Regex("食堂|食|餐|饭|面|厨|味|斋|轩|阁|馆|楼|坊|堂|粥|粉|米线|螺蛳粉|饺|馄饨|抄手|煲|烤|炸鸡|汉堡|披萨|沙县|麻辣|冒菜|干锅|盖浇|拌饭|外卖|美团|饿了么|肯德基|麦当劳|塔斯汀|华莱士|袁记|杨国福|张亮|火锅|汤包|煎饼").containsMatchIn(s) -> "food"
                Regex("地铁|公交|打车|滴滴|高德|高铁|火车|12306|机票|单车|出行").containsMatchIn(s) -> "transport"
                Regex("中国联通|联通|联合网络通信|联通在线|沃支付|沃钱包|联通智网|10010|unicom|中国移动|移动|中移|和包|10086|cmcc|动感地带|全球通|神州行|中国电信|电信|天翼|翼支付|甜橙|10000|189|chinatelecom|中国广电|广电|中广电|10099|话费|手机充值|充话费|流量包|通信|通讯|宽带|校园网|套餐费|月租|咪咕").containsMatchIn(s) -> if (persona == "student") "telecom" else "housing"
                Regex("房租|房贷|水费|电费|燃气|物业").containsMatchIn(s) -> if (persona == "student") "grocery" else "housing"
                Regex("淘宝|京东|拼多多|上海寻梦|寻梦信息|多多支付|天猫|抖音|得物|唯品会|衣服|外套|卫衣|鞋|护肤|化妆|购物").containsMatchIn(s) -> "shopping"
                Regex("电影|游戏|steam|旅游|酒店|门票|ktv|健身").containsMatchIn(s) -> "fun"
                Regex("医院|药店|诊所|体检|牙科").containsMatchIn(s) -> if (persona == "worker") "health" else "other"
                Regex("红包|转账|礼物|聚餐|室友|请客|生日").containsMatchIn(s) -> "social"
                else -> ""
            }
            if (matched.isNotEmpty()) return matched

            // Full 4-meal campus dining time fallback (when WeChat notification only says "支付10元" with no merchant name)
            if (getMealPeriodLabel(amount) != null) return "food"
            return "other"
        }

        private fun getMealPeriodLabel(amount: Double): String? {
            val cal = Calendar.getInstance()
            val mins = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
            return when {
                mins in (6 * 60 + 30)..(9 * 60 + 45) && amount in 1.0..28.0 -> "早餐消费"
                mins in (10 * 60 + 45)..(14 * 60 + 0) && amount in 2.0..55.0 -> "午餐消费"
                mins in (16 * 60 + 45)..(20 * 60 + 30) && amount in 2.0..55.0 -> "晚餐消费"
                mins in (21 * 60 + 0)..(23 * 60 + 59) && amount in 2.0..45.0 -> "夜宵消费"
                else -> null
            }
        }

        private fun isHolidayGiftIncome(text: String, amount: Double): Boolean {
            val s = text.lowercase(Locale.ROOT)
            if (Regex("压岁钱|过年|春节|新年|元旦|中秋|端午|国庆|生日|节日|祝福|大吉大利|恭喜发财").containsMatchIn(s)) return true
            val isLuckyAmount = amount in setOf(66.66, 88.88, 168.0, 188.0, 200.0, 520.0, 666.0, 888.0, 1314.0)
            if (Regex("微信红包|红包").containsMatchIn(s) && (isLuckyAmount || Regex("爸|妈|父母|家长|家人|老爸|老妈|爷爷|奶奶|外公|外婆|姑|姨|叔|舅").containsMatchIn(s))) return true
            return false
        }

        private fun guessIncomeCategory(text: String, persona: String, amount: Double = 0.0): String {
            val s = text.lowercase(Locale.ROOT)
            val isPdd = Regex("拼多多|上海寻梦|寻梦信息|多多支付|多多买菜").containsMatchIn(s)
            if (isPdd && !Regex("退货|退款|撤销交易").containsMatchIn(s)) {
                return if (persona == "freelance") "tax_back" else "cashback"
            }
            if (Regex("退款|退货|退回|运费险|撤销交易|退还").containsMatchIn(s)) return "refund_back"
            if (Regex("助学贷|借款|借钱|贷款|花呗借呗|周转").containsMatchIn(s)) return "loan_in"
            return when (persona) {
                "student" -> when {
                    Regex("生活费|伙食费|爸|妈|父母|家长|家人|老爸|老妈|爹|娘|母上|父上|亲情卡").containsMatchIn(s) -> "allowance"
                    Regex("奖学金|助学金|困难补助|励志|学校财务|资助").containsMatchIn(s) -> "scholarship"
                    Regex("小红书|b站|抖音|公众号|流量主|商单|接广|创作激励|卖笔记|自媒体").containsMatchIn(s) -> "creator"
                    Regex("陪玩|代练|代打|皮肤|游戏号|虚拟").containsMatchIn(s) -> "game_gig"
                    Regex("竞赛|比赛|获奖|被试|问卷|调研|实验费|社团补贴").containsMatchIn(s) -> "contest"
                    Regex("家教|兼职|实习|勤工助学|助教|助管|劳务|日结|时薪|发薪").containsMatchIn(s) -> "parttime"
                    Regex("剪辑|剪视频|ppt|设计|修图|写代码|代做|跑腿|翻译|接单|稿费").containsMatchIn(s) -> "skill_gig"
                    Regex("闲鱼|转转|二手|旧书|出物|回血").containsMatchIn(s) -> "resale"
                    Regex("压岁钱|过年|春节|新年|中秋|端午|国庆|生日|节日|长辈|爷爷|奶奶|外公|外婆").containsMatchIn(s) || isHolidayGiftIncome(s, amount) -> "elder_gift"
                    Regex("aa|聚餐|拼单|还钱|垫付|分摊|室友|同学|朋友|饭钱|奶茶钱|车费").containsMatchIn(s) -> "aa_back"
                    Regex("余额宝|零钱通|利息|理财|基金|收益|分红").containsMatchIn(s) -> "invest"
                    Regex("返现|免单|全额返|好评返|提现|立减金|优惠券|抽奖|中奖").containsMatchIn(s) -> "cashback"
                    Regex("转账|微信红包|向你转账|收到转账|好友|红包").containsMatchIn(s) -> "wechat_friend"
                    else -> "other_inc"
                }
                "worker" -> when {
                    Regex("公积金|医保报销|理赔|保险赔付").containsMatchIn(s) -> "provident"
                    Regex("加班费|股权|期权|rsu|股票行权|离职补偿").containsMatchIn(s) -> "equity_ot"
                    Regex("代发工资|工资|薪资|发薪|月薪|底薪").containsMatchIn(s) -> "salary"
                    Regex("年终奖|奖金|绩效|提成|全勤奖|项目奖|十三薪").containsMatchIn(s) -> "bonus"
                    Regex("餐补|交通补|房补|话费补|高温补|出差补|津贴|补贴").containsMatchIn(s) -> "subsidy"
                    Regex("报销|差旅|垫付").containsMatchIn(s) -> "refund"
                    Regex("退税|个税|税务|汇算清缴|国库退付").containsMatchIn(s) -> "tax_back"
                    Regex("副业|兼职|接单|咨询|稿费|自媒体|外包|分成").containsMatchIn(s) -> "side"
                    Regex("余额宝|零钱通|理财|基金|股票|国债|利息|股息|分红|收益").containsMatchIn(s) -> "invest"
                    Regex("闲鱼|转转|二手|房租|租金|车位|回血").containsMatchIn(s) -> "resale"
                    Regex("返现|免单|礼金|份子钱|抽奖|中奖").containsMatchIn(s) -> "cashback"
                    Regex("转账|微信红包|向你转账|收到转账|好友|红包").containsMatchIn(s) -> "wechat_friend"
                    else -> "other_inc"
                }
                else -> when {
                    Regex("项目|尾款|定金|外包|合同款|结算|公对私").containsMatchIn(s) -> "project"
                    Regex("订阅|会员费|stripe|爱发电|小报童|知识星球|saas").containsMatchIn(s) -> "saas_inc"
                    Regex("流量主|广告分成|商单|激励计划|b站|抖音|小红书|公众号|自媒体").containsMatchIn(s) -> "creator"
                    Regex("咨询|顾问|课程|一对一|讲课|培训").containsMatchIn(s) -> "consult"
                    Regex("版权|授权|分销|返佣|联盟|cps").containsMatchIn(s) -> "royalty"
                    Regex("理财|利息|基金|股票|余额宝|零钱通|收益").containsMatchIn(s) -> "invest"
                    Regex("退税|补贴|返现|免单").containsMatchIn(s) -> "tax_back"
                    Regex("转账|微信红包|向你转账|收到转账|好友|红包").containsMatchIn(s) -> "wechat_friend"
                    else -> "other_inc"
                }
            }
        }

        const val KEY_SEEN_KEYS = "seen_record_keys"

        fun hasSeenPersistentKey(context: Context, key: String): Boolean {
            if (key.isBlank()) return false
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val arr = try { JSONArray(prefs.getString(KEY_SEEN_KEYS, "[]") ?: "[]") } catch (_: Exception) { JSONArray() }
            for (i in 0 until arr.length()) {
                if (arr.optString(i) == key) return true
            }
            return false
        }

        fun markSeenPersistentKey(context: Context, key: String) {
            if (key.isBlank()) return
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val arr = try { JSONArray(prefs.getString(KEY_SEEN_KEYS, "[]") ?: "[]") } catch (_: Exception) { JSONArray() }
            arr.put(key)
            val trimmed = JSONArray()
            val start = (arr.length() - 120).coerceAtLeast(0)
            for (i in start until arr.length()) trimmed.put(arr.getString(i))
            prefs.edit().putString(KEY_SEEN_KEYS, trimmed.toString()).apply()
        }

        fun buildAndEnqueueRecord(
            context: Context,
            sourceLabel: String,
            txType: String,
            amount: Double,
            rawText: String,
            counterpartyHint: String,
            customDateStr: String? = null,
            persistentKey: String? = null,
            hasExactDate: Boolean = false,
            bypassShortDedup: Boolean = false,
            isEnrichment: Boolean = false
        ): JSONObject? {
            if (!persistentKey.isNullOrBlank() && hasSeenPersistentKey(context, persistentKey)) return null
            if (amount <= 0.0 || amount > 10_000_000.0) return null
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val persona = prefs.getString(KEY_PERSONA, "student") ?: "student"
            val rulesJson = prefs.getString(KEY_MERCHANT_RULES, "{}") ?: "{}"
            val aliasesJson = prefs.getString(KEY_SELF_ALIASES, "[]") ?: "[]"

            val combined = "$counterpartyHint $rawText".trim()
            val isTransferText = Regex("转账|红包|转入|转出|收钱").containsMatchIn(combined)
            val isSelfTransfer = isTransferText && matchesSelfAlias(combined, aliasesJson)

            val category = if (txType == "income") {
                if (isHolidayGiftIncome(combined, amount) && persona == "student") "elder_gift"
                else matchLearnedMerchant(combined, txType, rulesJson) ?: guessIncomeCategory(combined, persona, amount)
            } else {
                matchLearnedMerchant(combined, txType, rulesJson) ?: guessExpenseCategory(combined, persona, amount)
            }

            val cleanHint = counterpartyHint.trim().ifEmpty { rawText.replace("微信支付", "").replace("支付宝", "").trim() }.take(28)
            val note = if (isSelfTransfer) "[内部互转] $cleanHint" else "[$sourceLabel] $cleanHint"
            val dateStr = if (!customDateStr.isNullOrBlank()) customDateStr else SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

            val obj = JSONObject().apply {
                put("id", "auto_${System.currentTimeMillis()}_${(100..999).random()}")
                put("type", txType)
                put("date", dateStr)
                put("amount", String.format(Locale.US, "%.2f", amount).toDouble())
                put("category", category)
                put("note", note)
                put("isInternalTransfer", isSelfTransfer)
                put("hasExactDate", hasExactDate)
                put("isEnrichment", isEnrichment)
                put("payMethodHint", extractPayMethodHint(combined))
                put("createdAt", System.currentTimeMillis())
                put("source", sourceLabel)
            }
            val ok = enqueueExpense(context, obj, bypassShortDedup || isEnrichment)
            if (ok && !persistentKey.isNullOrBlank()) {
                markSeenPersistentKey(context, persistentKey)
            }
            return if (ok) obj else null
        }

        const val QUICK_ENTRY_CHANNEL = "quick_entry_channel"
        const val KEY_QUICK_DRAFT = "pending_quick_draft"
        const val ACTION_QUICK_ENTRY = "com.monthlytracker.app.QUICK_ENTRY"
        const val KEY_LAST_PROMPT = "last_prompt_key"
        const val KEY_LAST_PROMPT_TIME = "last_prompt_time"

        fun clearPendingQuickDraft(context: Context) {
            try {
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().remove(KEY_QUICK_DRAFT).apply()
            } catch (_: Throwable) {
            }
        }
        const val AUTO_BOOKED_CHANNEL = "auto_booked_channel"
        const val KEY_AUTO_BOOKED_NOTIF = "auto_booked_notif_enabled"
        const val ACTION_EDIT_AUTO_TX = "com.monthlytracker.app.EDIT_AUTO_TX"
        const val EXTRA_EDIT_TX_ID = "edit_tx_id"

        fun isAutoBookedNotifEnabled(context: Context): Boolean {
            return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_AUTO_BOOKED_NOTIF, true)
        }

        fun setAutoBookedNotifEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_AUTO_BOOKED_NOTIF, enabled).apply()
        }

        fun showAutoBookedCorrectionNotif(context: Context, expense: JSONObject) {
            if (!isAutoBookedNotifEnabled(context)) return
            try {
                val txId = expense.optString("id", "")
                if (txId.isEmpty()) return
                val amount = expense.optDouble("amount", 0.0)
                if (amount <= 0.0) return
                val txType = expense.optString("type", "expense")
                val sign = if (txType == "income") "+" else "-"
                val note = expense.optString("note", "自动记账").take(22)

                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val ch = NotificationChannel(
                        AUTO_BOOKED_CHANNEL,
                        "自动入账 1 秒纠偏提示",
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        description = "自动记账成功后发一条静音轻提示，点一下即可修改分类或备注"
                        setSound(null, null)
                        enableVibration(false)
                    }
                    nm.createNotificationChannel(ch)
                }
                val openIntent = Intent(context, MainActivity::class.java).apply {
                    action = ACTION_EDIT_AUTO_TX
                    putExtra(EXTRA_EDIT_TX_ID, txId)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                val pi = PendingIntent.getActivity(
                    context,
                    (System.currentTimeMillis() % 10000).toInt() + 10000,
                    openIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val notification = NotificationCompat.Builder(context, AUTO_BOOKED_CHANNEL)
                    .setSmallIcon(R.mipmap.ic_launcher)
                    .setContentTitle("已自动记账：$note $sign¥${String.format(Locale.US, "%.2f", amount)}")
                    .setContentText("点此 1 秒修改分类或备注")
                    .setSilent(true)
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_LOW)
                    .setContentIntent(pi)
                    .build()
                nm.notify(20275, notification)
            } catch (_: Throwable) {
            }
        }

        fun maybePromptQuickEntry(context: Context, pkg: String, title: String, content: String) {
            val fullText = "$title $content".replace(Regex("""\s+"""), " ").trim()
            if (fullText.isEmpty() || IGNORE_KEYWORDS.any { fullText.contains(it) }) return

            val isTransferPrompt = Regex("""\[转账\]|请收款|向你转账|微信转账|待确认收款""").containsMatchIn(fullText)
            val isRedPacketPrompt = Regex("""\[微信红包\]|发来一个红包|领取红包""").containsMatchIn(fullText)
            val isRefundPrompt = Regex("""退款通知|退款到账|已退回|已退还|退款成功""").containsMatchIn(fullText)
            if (!isTransferPrompt && !isRedPacketPrompt && !isRefundPrompt) return

            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            val pKey = "$title|${content.take(12)}"
            if (pKey == prefs.getString(KEY_LAST_PROMPT, null) && (now - prefs.getLong(KEY_LAST_PROMPT_TIME, 0L)) < 60_000L) {
                return
            }
            prefs.edit().putString(KEY_LAST_PROMPT, pKey).putLong(KEY_LAST_PROMPT_TIME, now).apply()

            val persona = prefs.getString(KEY_PERSONA, "student") ?: "student"
            val rulesJson = prefs.getString(KEY_MERCHANT_RULES, "{}") ?: "{}"
            val peer = title.trim().ifEmpty { if (pkg == WECHAT_PKG) "微信好友" else "支付宝" }
            val kindLabel = when {
                isRefundPrompt -> "退款"
                isRedPacketPrompt -> "红包"
                else -> "转账"
            }

            val txType = "income"
            val category = when {
                isRefundPrompt -> "refund_back"
                isRedPacketPrompt && persona == "student" && isHolidayGiftIncome("$peer $fullText", 0.0) -> "elder_gift"
                else -> matchLearnedMerchant("$peer $fullText", txType, rulesJson) ?: guessIncomeCategory("$peer $kindLabel $fullText", persona, 0.0)
            }

            val note = if (isRefundPrompt) "[微信] 退款到账" else "[微信] ${peer} ${kindLabel}"
            val draft = JSONObject().apply {
                put("type", txType)
                put("category", category)
                put("note", note)
                put("date", SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()))
            }
            prefs.edit().putString(KEY_QUICK_DRAFT, draft.toString()).apply()

            try {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val ch = NotificationChannel(
                        QUICK_ENTRY_CHANNEL,
                        "微信转账/退款 1 秒快捷补录",
                        NotificationManager.IMPORTANCE_HIGH
                    ).apply {
                        description = "检测到微信“请收款/红包/退款”通知时，点击直接打开已填好人名和分类的记账键盘"
                    }
                    nm.createNotificationChannel(ch)
                }
                val openIntent = Intent(context, MainActivity::class.java).apply {
                    action = ACTION_QUICK_ENTRY
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                val pi = PendingIntent.getActivity(
                    context,
                    (System.currentTimeMillis() % 10000).toInt(),
                    openIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val notifTitle = if (isRefundPrompt) "检测到微信退款通知" else "收到「$peer」的微信$kindLabel"
                val notifBody = "已预填对方与分类，点此只输金额 1 秒入账"
                val notification = NotificationCompat.Builder(context, QUICK_ENTRY_CHANNEL)
                    .setSmallIcon(R.mipmap.ic_launcher)
                    .setContentTitle(notifTitle)
                    .setContentText(notifBody)
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setContentIntent(pi)
                    .build()
                nm.notify((System.currentTimeMillis() % 50000).toInt() + 30000, notification)
            } catch (_: Throwable) {
            }
        }

        fun enqueueExpense(context: Context, expense: JSONObject, bypassShortDedup: Boolean = false): Boolean {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            val dedupKey = "${expense.optString("type")}|${String.format(Locale.US, "%.2f", expense.optDouble("amount"))}"
            if (!bypassShortDedup && dedupKey == prefs.getString(KEY_LAST_DEDUP, null) && (now - prefs.getLong(KEY_LAST_DEDUP_TIME, 0L)) < 180_000L) {
                return false
            }
            val arr = try { JSONArray(prefs.getString(KEY_PENDING_JSON, "[]") ?: "[]") } catch (_: Exception) { JSONArray() }
            arr.put(expense)
            prefs.edit()
                .putString(KEY_PENDING_JSON, arr.toString())
                .putString(KEY_LAST_DEDUP, dedupKey)
                .putLong(KEY_LAST_DEDUP_TIME, now)
                .apply()
            context.sendBroadcast(Intent(ACTION_NEW_EXPENSE).setPackage(context.packageName))
            showAutoBookedCorrectionNotif(context, expense)
            return true
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName ?: return
        if (pkg == packageName) return
        val extras = sbn.notification?.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty()
        val ticker = sbn.notification?.tickerText?.toString().orEmpty()
        val body = listOf(bigText, text, subText, ticker)
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(" ")
        val parsed = parseNotification(applicationContext, pkg, title, body)
        if (parsed != null) {
            enqueueExpense(applicationContext, parsed)
            return
        }
        // Fallback: WeChat transfer / red-packet / refund notification without amount -> 1-tap quick-entry reminder!
        if (pkg == WECHAT_PKG || pkg == ALIPAY_PKG) {
            maybePromptQuickEntry(applicationContext, pkg, title, body)
        }
    }
}
