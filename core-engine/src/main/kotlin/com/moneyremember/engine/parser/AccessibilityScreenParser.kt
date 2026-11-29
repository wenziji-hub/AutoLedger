package com.moneyremember.engine.parser

import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.OriginChannels
import com.moneyremember.engine.model.ParsedTransaction
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.RawAccessibilityEvent
import com.moneyremember.engine.model.TransactionType
import java.time.LocalDateTime
import java.time.ZoneId

object AccessibilityScreenParser {

    const val PACKAGE_WECHAT = "com.tencent.mm"
    const val PACKAGE_ALIPAY = "com.eg.android.AlipayGphone"
    const val PACKAGE_UNIONPAY = "com.unionpay"
    const val PACKAGE_MEITUAN = "com.sankuai.meituan"
    const val PACKAGE_JD = "com.jingdong.app.mall"
    const val PACKAGE_PDD = "com.xunmeng.pinduoduo"

    val SUPPORTED_PACKAGES = setOf(
        PACKAGE_WECHAT,
        PACKAGE_ALIPAY,
        PACKAGE_UNIONPAY,
        PACKAGE_MEITUAN,
        PACKAGE_JD,
        PACKAGE_PDD
    )

    private val prePaymentOrOverviewBlockers = listOf(
        "请输入支付密码", "验证指纹", "使用指纹支付", "面容支付", "确认支付", "确认付款",
        "立即支付", "立即付款", "去付款", "选择付款方式", "总资产",
        "余额宝总金额", "账单列表", "月账单", "收支分析", "预算设置", "忘记密码",
        "待你确认收款", "待你收款", "1天内未确认，将退还给对方", "1天内未确认", "立即退还",
        "添加转账说明", "塞钱进红包", "转账金额",
        "已自动入账", "撤销误记", "防漏守护", "未加锁", "已加锁"
    )

    private val exactPrePaymentBlockers = setOf(
        "待确认收款", "确认收款", "收款"
    )

    private val uiNoiseTokens = setOf(
        "完成", "返回", "关闭", "支付成功", "付款成功", "交易成功", "转账成功",
        "收款成功", "已收款", "你已收款", "已支付", "已存入零钱", "查看账单", "查看详情",
        "账单详情", "微信支付", "支付宝", "支付方式", "付款方式", "当前状态",
        "收款方", "商户全称", "商户名称", "商品说明", "商品", "交易单号", "订单号", "商户单号",
        "支付时间", "创建时间", "转账时间", "收款时间", "收钱时间", "退还时间", "退款时间",
        "实付", "实付金额", "付款金额", "收款金额", "退款金额", "退还金额",
        "金额", "优惠", "立减", "摇一摇", "金币", "支付有礼", "推荐", "去看看", "联系商户",
        "对订单有疑惑", "开发票", "再来一单", "继续付款", "查看零钱", "立即查看", "查看余额",
        "￥", "¥", "元", "收起", "展开", "更多", "分享", "全部", "已存入零钱，可直接消费",
        "你已收款，资金已存入零钱", "资金已存入零钱", "收款到账通知", "收款到账", "微信收款助手",
        "二维码收款", "个人收钱", "保存收款码", "设置金额", "收款记录", "记账本",
        "扫一扫向我付钱", "无需加好友，扫二维码向我付钱", "微信收款", "收款小账本",
        "已送达", "淘", "账单详情青", "转账", "微信转账", "已退还", "已被退还", "已退回零钱",
        "转账说明", "退还说明", "退还原因", "退款说明", "退款原因", "退回方式", "收款方式",
        "常见问题", "联系客服", "查看转账记录", "零钱明细", "重发转账消息",
        "待对方确认收款", "待朋友确认收款", "待对方收款", "已退回原支付方式",
        "资金已退回零钱", "资金已退回原支付方式", "已退回你的零钱", "转入零钱通",
        "转入零钱通，享收益", "收款方备注", "付款方备注", "申请退还", "联系对方", "投诉",
        "由对方发起", "账单明细", "收支明细",
        // App-home chrome (pull-to-refresh header, search bar, tiles): never a merchant name
        "松开刷新", "下拉刷新", "释放刷新", "正在刷新", "搜索", "搜索框", "更多操作", "扫一扫", "收付款",
        "出行", "卡包", "最近消息", "为你推荐"
    )

    /** Alipay home / message feed: tiles, search bar and pull-to-refresh header, plus past-payment previews. */
    private val alipayHomeChromeTokens = setOf(
        "扫一扫", "收付款", "出行", "卡包", "搜索框", "最近消息", "为你推荐", "松开刷新", "下拉刷新",
        "释放刷新", "正在刷新", "更多操作", "首页", "视频", "我的"
    )
    private val relativeTimeTokenRegex = Regex("""^\d{1,3}\s*(?:秒|分钟|小时|天|周)前$""")
    private val unreadCountTokenRegex = Regex("""^\d+\s*条新消息$""")

    private val namedRecipientAcceptedRegex = Regex("""^([^:：,，|\n]{1,28}?)\s*(?:已收钱|已收款)$""")
    private val namedRecipientRefundedRegex = Regex("""^([^:：,，|\n]{1,28}?)\s*(?:已退还|已被退还)$""")
    private val pendingRecipientRegex = Regex("""^待([^:：,，|\n]{1,28}?)(?:确认)?(?:收款|收钱)$""")
    private val ocrPaySuccessRegex = Regex("""^[\p{P}\p{S}A-Za-z0-9\s]{0,4}(?:支付成功|付款成功|已完成支付)$""")
    private val maskedRealNameSuffixRegex = Regex("""\s*[（(]\*+[^)）]{1,4}[)）]$""")
    private val cnDateTimeRegex = Regex("""(\d{4})年(\d{1,2})月(\d{1,2})日\s*(\d{1,2}):(\d{2})(?::(\d{2}))?""")
    private val isoDateTimeRegex = Regex("""(\d{4})[-/](\d{1,2})[-/](\d{1,2})\s*(\d{1,2}):(\d{2})(?::(\d{2}))?""")
    private val monthDayDateRegex = Regex("""(\d{1,2})月(\d{1,2})日\s*(\d{1,2}):(\d{2})""")
    private val ocrDecimalWithORegex = Regex("""^([+-]?[¥￥*＊×XxVvYy〒羊半平§£€千于干手丰夫天开并十±·${'$'}]?\s*)([\d,Oo]+\.[\dOo]{1,2})(\s*元?)$""")
    private val ocrCommaDecimalRegex = Regex("""^([+-]?[¥￥*＊×XxVvYy〒羊半平§£€千于干手丰夫天开并十±·${'$'}]?\s*)(\d{1,5}),(\d{2})(\s*元?)$""")
    private val ocrSpacedDecimalRegex = Regex("""^([+-]?[¥￥*＊×XxVvYy〒羊半平§£€千于干手丰夫天开并十±·${'$'}]?\s*)(\d{1,5})\s*\.\s*(\d{1,2})(\s*元?)$""")
    private val ocrCurrencyPrefixCharRegex = Regex("""^([+-]?)[*＊×XxVvYy〒羊半平§£€千于干手丰夫天开并十±·${'$'}]\s*(\d[\d,]*\.\d{1,2})(\s*元?)$""")
    private val groupRedPacketTotalRegex = Regex("""共\s*[¥￥]?\d""")

    fun isPrePaymentBlockerScreen(screenTexts: List<String>): Boolean {
        val tokens = screenTexts
            .flatMap { it.replace('\u00A0', ' ').split('\n') }
            .map { normalizeOcrTextNoise(it) }
            .filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return false
        if (prePaymentOrOverviewBlockers.any { blocker -> tokens.any { it.contains(blocker) } }) {
            return true
        }
        val hasPaySuccess = tokens.any { ocrPaySuccessRegex.matches(it) || it.startsWith("已支付") }
        if (!hasPaySuccess && exactPrePaymentBlockers.any { blocker -> tokens.any { it == blocker } }) {
            return true
        }
        return false
    }

    fun isTransferAcceptPendingScreen(screenTexts: List<String>): Boolean {
        val tokens = screenTexts
            .flatMap { it.replace('\u00A0', ' ').split('\n') }
            .map { normalizeOcrTextNoise(it) }
            .filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return false
        val hasPaySuccess = tokens.any { ocrPaySuccessRegex.matches(it) || it.startsWith("已支付") }
        if (hasPaySuccess) return false
        return tokens.any {
            it == "确认收款" ||
                it == "待确认收款" ||
                it.contains("待你确认收款") ||
                it.contains("待你收款") ||
                it.contains("1天内未确认，将退还给对方")
        }
    }

    fun isPotentiallyPayScreen(event: RawAccessibilityEvent): Boolean {
        val cls = event.className.lowercase()
        if (cls.contains("chatting") || cls.contains("launcherui") || cls.endsWith(".remittanceui")) {
            return false
        }
        if (cls.contains("remittancedetail") || cls.contains("uipagefragment") ||
            cls.contains("luckymoney") || cls.contains("walletorder") || cls.contains("collectmain")
        ) {
            return true
        }
        // Home pages and feeds quote past payments ("付款成功 ¥5.00 · 13小时前"); don't spam PARSE_SKIPPED for them
        if (event.packageName == PACKAGE_ALIPAY && isAlipayHomeOrFeedScreen(event.screenTexts.map { it.trim() })) {
            return false
        }
        val joined = event.screenTexts.joinToString(" ")
        return joined.contains("支付成功") ||
            joined.contains("付款成功") ||
            joined.contains("转账成功") ||
            joined.contains("已收款") ||
            joined.contains("己收款") ||
            joined.contains("已收钱") ||
            joined.contains("己收钱") ||
            joined.contains("收款到账") ||
            joined.contains("收款成功") ||
            joined.contains("存入零钱") ||
            joined.contains("收款金额") ||
            joined.contains("微信支付收款") ||
            joined.contains("支付宝到账") ||
            joined.contains("已转入余额") ||
            joined.contains("退款成功") ||
            joined.contains("已退还") ||
            joined.contains("己退还") ||
            joined.contains("已退回零钱") ||
            joined.contains("账单详情")
    }

    fun parse(
        event: RawAccessibilityEvent,
        captureSource: CaptureSource = CaptureSource.ACCESSIBILITY,
        allowHistoricalReentry: Boolean = false
    ): ParsedTransaction? {
        if (event.packageName !in SUPPORTED_PACKAGES) return null

        // Never parse chat room screens or transfer/red-packet prepare screens directly
        val clsSimple = event.className.substringAfterLast('.').lowercase()
        if (clsSimple == "chattingmainui" || clsSimple == "chattingui" ||
            clsSimple == "launcherui" || clsSimple == "remittanceui" ||
            clsSimple == "remittanceadapterui" || clsSimple == "remittancebaseui" ||
            clsSimple == "remittanceosui" || clsSimple == "remittancebusiui" ||
            clsSimple == "remittancef2fdynamiccodeui" ||
            (clsSimple.contains("luckymoney") && clsSimple.contains("prepare"))
        ) {
            return null
        }

        val rawTokens = event.screenTexts
            .flatMap { it.replace('\u00A0', ' ').split('\n') }
            .map { normalizeOcrTextNoise(it) }
            .filter { it.isNotEmpty() }

        if (rawTokens.size < 2) return null

        // Safety net: reject chat-room dumps containing avatar descriptions (e.g. "孙奇远头像", "蚊头像"),
        // EXCEPT on explicit non-chat payment / red-packet detail screens (e.g. LuckyMoneyDetailUI ALWAYS
        // displays claimant avatars like "蚊头像"/"孙奇远头像" alongside "已存入零钱"!).
        val isNonChatDetailOrResultScreen = clsSimple.contains("luckymoney") ||
            clsSimple.contains("remittancedetail") ||
            clsSimple.contains("collectmain") ||
            clsSimple == "uipagefragmentactivity" ||
            clsSimple.contains("walletorderinfo") ||
            rawTokens.any {
                it.endsWith("的红包") ||
                    it.contains("已存入零钱") ||
                    it.contains("资金已存入零钱") ||
                    it.contains("可直接消费") ||
                    it.contains("可用于发红包") ||
                    ocrPaySuccessRegex.matches(it)
            }
        if (!isNonChatDetailOrResultScreen && rawTokens.any { it.endsWith("头像") }) return null

        val cleanedRawTokens = rawTokens.filterNot { it.endsWith("头像") }
        if (cleanedRawTokens.size < 2) return null

        val tokens = mergeSplitCurrencyTokens(cleanedRawTokens)
        val joined = tokens.joinToString("\n")

        // Block WeChat Wallet balance overview page ONLY when it has both "我的零钱" and wallet action buttons ("充值"/"提现")
        val isWalletBalanceOverview = tokens.any { it == "我的零钱" } &&
            tokens.any { it == "充值" || it == "提现" }
        if (isWalletBalanceOverview) return null

        // Never capture pre-payment confirmation sheets, unaccepted transfer dialogs, or our own overlay
        if (prePaymentOrOverviewBlockers.any { blocker -> tokens.any { it.contains(blocker) } }) {
            return null
        }
        val hasExplicitPaySuccess = tokens.any { ocrPaySuccessRegex.matches(it) || it.startsWith("已支付") }
        if (!hasExplicitPaySuccess && exactPrePaymentBlockers.any { blocker -> tokens.any { it == blocker } }) {
            return null
        }

        val parsed = when (event.packageName) {
            PACKAGE_WECHAT -> parseWeChatScreen(tokens, joined, event.timestampMillis, clsSimple, captureSource, allowHistoricalReentry)
            PACKAGE_ALIPAY -> parseAlipayScreen(tokens, joined, event.timestampMillis, allowHistoricalReentry)
            PACKAGE_UNIONPAY -> parseGenericPayScreen(tokens, joined, PaymentPlatform.UNIONPAY, "云闪付", event.timestampMillis)
            PACKAGE_MEITUAN -> parseGenericPayScreen(tokens, joined, PaymentPlatform.MEITUAN, "美团支付", event.timestampMillis)
            PACKAGE_JD -> parseGenericPayScreen(tokens, joined, PaymentPlatform.JD_PAY, "京东支付", event.timestampMillis)
            PACKAGE_PDD -> parseGenericPayScreen(tokens, joined, PaymentPlatform.OTHER, "拼多多", event.timestampMillis)
            else -> null
        }
        val originChannel = when (event.packageName) {
            PACKAGE_WECHAT -> if (captureSource == CaptureSource.OCR) {
                OriginChannels.walletOcr(PACKAGE_WECHAT)
            } else {
                OriginChannels.walletScreen(PACKAGE_WECHAT)
            }
            PACKAGE_ALIPAY -> OriginChannels.walletScreen(PACKAGE_ALIPAY)
            PACKAGE_UNIONPAY -> OriginChannels.cardRailScreen(PACKAGE_UNIONPAY)
            else -> OriginChannels.merchantScreen(event.packageName)
        }
        return parsed?.copy(captureSource = captureSource, originChannel = originChannel)
    }

    /**
     * Fixes real-world Chinese OCR confusions observed on WeChat 8.0.x:
     * - "己" misread for "已" ("孙奇远己收款" -> "孙奇远已收款", "己存入零钱" -> "已存入零钱")
     * - Leading/trailing stray vertical pipes "|转账时间" -> "转账时间"
     * - Letter "O" misread for digit "0" in currency ("YO.01" -> "¥0.01", "O.01" -> "0.01", "1O.5O" -> "10.50")
     */
    fun normalizeOcrTextNoise(raw: String): String {
        var s = raw.replace('\u00A0', ' ').trim()
        s = s.trimStart('|', '｜').trimEnd('|', '｜').trim()
        // Fix Chinese OCR 己/已, 軟/软->款, and 问->间 confusions in payment keywords
        s = s.replace("己收款", "已收款")
            .replace("己收钱", "已收钱")
            .replace("己存入", "已存入")
            .replace("己支付", "已支付")
            .replace("己被接收", "已被接收")
            .replace("己被领取", "已被领取")
            .replace("己到账", "已到账")
            .replace("己退款", "已退款")
            .replace("己退还", "已退还")
            .replace("己退回", "已退回")
            .replace("己过期", "已过期")
            .replace("退軟", "退款")
            .replace("退软", "退款")
            .replace("退还时问", "退还时间")
            .replace("退款时问", "退款时间")
            .replace("转账时问", "转账时间")
            .replace("收款时问", "收款时间")
            .replace("收钱时问", "收钱时间")
        // Fix OCR O/0 confusion in decimal money tokens like "YO.01", "O.01", "￥1O.00", "12.5O"
        ocrDecimalWithORegex.matchEntire(s)?.let { m ->
            val num = m.groupValues[2]
            if (num.any { it.isDigit() } && (num.contains('O') || num.contains('o'))) {
                s = "${m.groupValues[1]}${num.replace('O', '0').replace('o', '0')}${m.groupValues[3]}"
            }
        }
        // Fix OCR comma-for-decimal ("¥12,50" -> "¥12.50") and spaced decimal ("¥12 .50" -> "¥12.50")
        ocrCommaDecimalRegex.matchEntire(s)?.let { m ->
            s = "${m.groupValues[1]}${m.groupValues[2]}.${m.groupValues[3]}${m.groupValues[4]}"
        }
        ocrSpacedDecimalRegex.matchEntire(s)?.let { m ->
            s = "${m.groupValues[1]}${m.groupValues[2]}.${m.groupValues[3]}${m.groupValues[4]}"
        }
        return s.trim()
    }

    internal fun mergeSplitCurrencyTokens(tokens: List<String>): List<String> {
        val result = mutableListOf<String>()
        var i = 0
        while (i < tokens.size) {
            val current = normalizeOcrCurrencyToken(tokens[i])
            val next = tokens.getOrNull(i + 1)?.trim()
            if ((current == "￥" || current == "¥" || current == "Y" || current == "y" ||
                    current == "*" || current == "＊" || current == "×" || current == "羊" ||
                    current == "〒" || current == "§" || current == "£" || current == "$" ||
                    current == "-￥" || current == "+￥" || current == "-¥" || current == "+¥") &&
                next != null && next.matches(Regex("""^\d[\d,]*(?:\.\d{1,2})?$"""))
            ) {
                val prefix = if (current in setOf("Y", "y", "*", "＊", "×", "羊", "〒", "§", "£", "$")) "¥" else current
                result.add("$prefix$next")
                i += 2
            } else if (current.matches(Regex("""^[+-]?\d[\d,]*(?:\.\d{1,2})?$""")) && next == "元") {
                result.add("${current}元")
                i += 2
            } else {
                result.add(current)
                i += 1
            }
        }
        return result
    }

    private fun normalizeOcrCurrencyToken(raw: String): String {
        val cleaned = raw.trim()
        // ML Kit Chinese OCR frequently misreads WeChat's custom bold "￥" glyph as "*", "＊", "×", "Y", "V", "X", "羊", "〒", "半", "平", etc.
        val ocrPrefixMatch = ocrCurrencyPrefixCharRegex.matchEntire(cleaned)
        if (ocrPrefixMatch != null) {
            return "${ocrPrefixMatch.groupValues[1]}¥${ocrPrefixMatch.groupValues[2]}${ocrPrefixMatch.groupValues[3]}"
        }
        return cleaned
    }

    /** Returns true when normalized OCR lines contain a clean explicit currency-prefixed decimal amount (e.g. "¥18.50" or "18.50元"). */
    fun hasExplicitCurrencyAmountToken(screenTexts: List<String>): Boolean {
        val normalized = mergeSplitCurrencyTokens(
            screenTexts
                .flatMap { it.replace('\u00A0', ' ').split('\n') }
                .map { normalizeOcrTextNoise(it) }
                .filter { it.isNotEmpty() }
        )
        return normalized.any { token ->
            if (isNonPaymentAmountContext(token)) return@any false
            val hasMarker = token.startsWith("¥") || token.startsWith("￥") ||
                token.startsWith("-¥") || token.startsWith("+¥") ||
                token.startsWith("-￥") || token.startsWith("+￥") ||
                token.endsWith("元")
            hasMarker && AmountExtractor.extractStandaloneAmountCents(token) != null
        }
    }

    private fun isNamedOtherAccepted(token: String): Boolean {
        val m = namedRecipientAcceptedRegex.matchEntire(token.trim()) ?: return false
        val subject = m.groupValues[1].trim()
        return subject.isNotEmpty() &&
            subject !in setOf("你", "我", "微信支付", "微信", "二维码", "收款码", "确认", "待确认", "待你", "待你确认", "请", "未", "已") &&
            !subject.startsWith("你") &&
            !subject.startsWith("待")
    }

    private fun isNamedOtherRefunded(token: String): Boolean {
        val m = namedRecipientRefundedRegex.matchEntire(token.trim()) ?: return false
        val subject = m.groupValues[1].trim()
        return subject.isNotEmpty() &&
            subject !in setOf("你", "我", "微信支付", "微信", "过期", "已过期", "未收款") &&
            !subject.startsWith("你") &&
            !subject.contains("未收款")
    }

    private fun extractNamedRecipient(tokens: List<String>): String? {
        for (t in tokens) {
            namedRecipientAcceptedRegex.matchEntire(t.trim())?.let { m ->
                val subject = m.groupValues[1].trim().replace(maskedRealNameSuffixRegex, "").trim()
                if (subject.isNotEmpty() &&
                    subject !in setOf("你", "我", "对方", "朋友", "微信支付", "微信", "二维码", "收款码")
                ) {
                    return subject
                }
            }
            namedRecipientRefundedRegex.matchEntire(t.trim())?.let { m ->
                val subject = m.groupValues[1].trim().replace(maskedRealNameSuffixRegex, "").trim()
                if (subject.isNotEmpty() &&
                    subject !in setOf("你", "我", "对方", "朋友", "微信支付", "微信")
                ) {
                    return subject
                }
            }
            pendingRecipientRegex.matchEntire(t.trim())?.let { m ->
                val subject = m.groupValues[1].trim().replace(maskedRealNameSuffixRegex, "").trim()
                if (subject.isNotEmpty() && subject !in setOf("你", "对方", "朋友")) {
                    return subject
                }
            }
        }
        return null
    }

    private fun parseWeChatScreen(
        tokens: List<String>,
        joined: String,
        timestampMillis: Long,
        clsSimple: String = "",
        captureSource: CaptureSource = CaptureSource.ACCESSIBILITY,
        allowHistoricalReentry: Boolean = false
    ): ParsedTransaction? {
        // Guard against mid-swipe-back animation composite OCR frames on ANY WeChat Kinda/Remittance Activity
        // (including UIPageFragmentActivity, RemittanceDetailUI, WalletOrderInfoNewUI, etc.):
        // During gesture back-swipe, WeChat briefly composites left-half underlying chat room (chat time
        // dividers like "下午2:29", call duration bubbles like "通话时长" / "长00:24", or chat input controls)
        // alongside right-half sliding-out payment/transfer details!
        if (captureSource == CaptureSource.OCR) {
            val hasChatRoomTimeDivider = tokens.any { WeChatChatTransferTracker.isWeChatTimeDivider(it) }
            val hasChatRoomCallOrInputLeak = tokens.any {
                it.contains("通话时长") ||
                    it == "通话时" ||
                    it.contains("语音通话") ||
                    it.contains("视频通话") ||
                    it.contains("按住说话") ||
                    it.contains("发消息") ||
                    Regex("""^长\d{2}:\d{2}$""").matches(it)
            }
            if (hasChatRoomTimeDivider || hasChatRoomCallOrInputLeak) {
                return null
            }
        }

        // Never record when YOU returned someone else's incoming transfer (money never entered your wallet!)
        // IMPORTANT: "已退还给你" means PEER returned YOUR transfer -> MUST NOT be blocked!
        if (tokens.any {
                it.contains("你已退还") ||
                    it.contains("已退还给对方") ||
                    it.contains("已退还给朋友") ||
                    it.contains("退还给对方")
            }
        ) {
            return null
        }

        val hasStoredToWallet = tokens.any {
            it.contains("已存入零钱") ||
                it.contains("资金已存入零钱") ||
                it.contains("存入零钱") ||
                it.contains("可直接消费") ||
                it.contains("可用于发红包") ||
                it.contains("可直接使用") ||
                it.contains("已转入零钱")
        }

        // Red packet detail screens (`LuckyMoneyDetailUI` / `XXX的红包` / `发出的红包` / `N个红包共...`):
        // ONLY valid for INCOME when `已存入零钱` / `可直接消费` is present!
        // Viewing someone else's finished/empty red packet (`已领完` without `已存入零钱`) or re-viewing your own
        // sent red packet (`发出的红包` / `已被领取`) MUST ALWAYS return null (never emit a fake EXPENSE!).
        val isRedPacketDetailScreen = clsSimple.contains("luckymoney") ||
            tokens.any {
                it.endsWith("的红包") ||
                    it.contains("发出的红包") ||
                    it.contains("个红包共") ||
                    it.contains("手气最佳") ||
                    (it.contains("微信红包") && (hasStoredToWallet || it.contains("已领完") || tokens.any { t -> t.contains("已领完") || t.contains("被抢光") }))
            }
        if (isRedPacketDetailScreen) {
            if (!hasStoredToWallet) {
                return null
            }
            // Reject viewing historical red packet details (check newest claim timestamp, including same-day HH:mm!)
            if (hasHistoricalRedPacketTimestamp(tokens, timestampMillis)) {
                return null
            }
            val rpAmount = extractRedPacketIncomeAmount(tokens) ?: extractScreenAmount(tokens) ?: return null
            val merchant = tokens.firstOrNull { it.endsWith("的红包") }?.take(32)
                ?: extractMerchantFromTokens(tokens, listOf("来自", "付款方"), "微信红包")
            return ParsedTransaction(
                amountCents = rpAmount,
                type = TransactionType.INCOME,
                platform = PaymentPlatform.WECHAT,
                captureSource = CaptureSource.ACCESSIBILITY,
                merchant = merchant,
                accountHint = "微信零钱",
                note = "微信抢红包收入",
                occurredAtMillis = timestampMillis,
                confidence = 0.96f,
                rawSummary = tokens.take(10).joinToString(" | ").take(160)
            )
        }

        // Distinguish "对方已收款 / 孙奇远已收款 / 已被接收" (YOU sent money => EXPENSE)
        // from "你已收款 / 已存入零钱 / 收款到账" (YOU received money => INCOME)
        val recipientAcceptedYourTransfer = tokens.any {
            it.contains("对方已收款") ||
                it.contains("对方已收钱") ||
                it.contains("朋友已收款") ||
                it.contains("朋友已收钱") ||
                it.contains("已被接收") ||
                it.contains("已被领取") ||
                it.contains("已领取你的") ||
                isNamedOtherAccepted(it)
        }

        val hasPaySuccess = tokens.any {
            ocrPaySuccessRegex.matches(it) || it.startsWith("已支付")
        }
        val isPendingRemittanceDetailRevisit = !allowHistoricalReentry &&
            clsSimple.contains("remittance") &&
            clsSimple.contains("detail") &&
            !recipientAcceptedYourTransfer &&
            !hasPaySuccess &&
            tokens.any {
                it.contains("待对方收款") ||
                    it.contains("待朋友确认收款") ||
                    it.contains("重发转账消息") ||
                    it.contains("1天内对方未收款") ||
                    it.contains("24小时内对方未收款") ||
                    pendingRecipientRegex.matches(it)
            }
        val hasTransferSent = !isPendingRemittanceDetailRevisit && (recipientAcceptedYourTransfer || tokens.any {
            it == "转账成功" ||
                it == "待对方收款" ||
                it.contains("已发起转账") ||
                it.contains("待朋友确认收款") ||
                pendingRecipientRegex.matches(it)
        })
        val hasRefundMarker = tokens.any {
            it.contains("已全额退款") ||
                it.contains("已退款") ||
                it == "退款成功" ||
                it.contains("已退回零钱") ||
                it.contains("退回零钱") ||
                it.contains("已退回支付账户") ||
                it.contains("已退回原支付方式") ||
                it.contains("已退回你的零钱") ||
                it.contains("资金已退回") ||
                it.contains("原路退回") ||
                it.contains("原路退还") ||
                it.contains("已退还至") ||
                it.contains("已退还到") ||
                it.contains("退还至零钱") ||
                it.contains("退还到零钱") ||
                it.contains("退还至原支付") ||
                it.contains("退还到原支付") ||
                it.contains("已退还给你") ||
                it.contains("资金已退还") ||
                it.contains("退还了你的") ||
                it.contains("对方已退还") ||
                it.contains("朋友已退还") ||
                it.contains("已被退还") ||
                it.contains("过期退还") ||
                it.contains("过期已退还") ||
                it.contains("24小时未收款，已退还") ||
                isNamedOtherRefunded(it) ||
                ((it == "已退还" || it.startsWith("已退还")) && (
                    clsSimple.contains("remittance") ||
                        tokens.any { t ->
                            t.contains("退还时间") || t.contains("退回") || t.contains("零钱") ||
                                t.contains("查看详情") || t.contains("账单详情") || t.contains("转账时间")
                        }
                    ))
        }
        // A single WeChat OCR screen can NEVER legitimately contain both "你已收款/资金已存入零钱" (INCOME)
        // and a refund marker like "已退还" (REFUND) — that only occurs when a chat room bubble bleeds into
        // a sliding-out transfer detail frame!
        if (captureSource == CaptureSource.OCR && hasRefundMarker &&
            tokens.any { it.contains("你已收款") || it.contains("你已收钱") || it.contains("资金已存入零钱") }
        ) {
            return null
        }

        val isQrCollectScreen = clsSimple == "collectmainui" ||
            tokens.any { t -> t.contains("二维码收款") || t.contains("收款助手") || t.contains("个人收钱") || t.contains("扫一扫向我付钱") }
        val hasIncomingWalletAction = tokens.any { t ->
            t.contains("查看零钱") || t.contains("查看我的零钱") || t.contains("转入零钱通") || t.contains("零钱明细")
        }
        val hasIncomeMarker = !recipientAcceptedYourTransfer && !hasTransferSent && !hasRefundMarker && tokens.any {
            it.contains("你已收款") ||
                it.contains("你已收钱") ||
                it.contains("已存入零钱") ||
                it.contains("资金已存入零钱") ||
                it.contains("存入零钱") ||
                it.contains("收款到账") ||
                it.contains("收款金额") ||
                it.contains("微信支付收款") ||
                it.contains("二维码收款到账") ||
                it.contains("收到转账") ||
                it.contains("向你付款") ||
                it == "收款成功" ||
                ((it == "已收款" || it == "已收钱") && (hasStoredToWallet || hasIncomingWalletAction || isQrCollectScreen)) ||
                (isQrCollectScreen && it.contains("已付款")) ||
                (it == "收款时间" && (hasStoredToWallet || hasIncomingWalletAction))
        }
        val isBillDetail = tokens.any { it == "微信支付凭证" || it == "账单详情" || it == "当前状态" }

        if (!hasPaySuccess && !hasTransferSent && !hasIncomeMarker && !hasRefundMarker && !isBillDetail) {
            return null
        }

        if (isBillDetail && !hasPaySuccess && !hasTransferSent && !hasIncomeMarker && !hasRefundMarker) {
            val statusVal = findValueAfterKeys(tokens, listOf("当前状态", "交易状态"), skipUiNoise = false) ?: return null
            if (!statusVal.contains("成功") && !statusVal.contains("已存入") && !statusVal.contains("已收钱") &&
                !statusVal.contains("已收款") && !statusVal.contains("已退款") && !statusVal.contains("已退还")
            ) {
                return null
            }
        }

        val amountCents = extractScreenAmount(tokens) ?: return null
        val isInternalTransfer = tokens.any {
            it.contains("零钱提现") || it.contains("零钱充值") || it.contains("零钱通转入") ||
                it.contains("零钱通转出") || it.contains("信用卡还款")
        }

        val type = when {
            isInternalTransfer -> TransactionType.TRANSFER
            hasRefundMarker -> TransactionType.REFUND
            hasIncomeMarker && !hasPaySuccess && !hasTransferSent -> TransactionType.INCOME
            hasTransferSent -> TransactionType.EXPENSE
            hasPaySuccess -> TransactionType.EXPENSE
            else -> {
                val signedToken = tokens.firstOrNull { it.startsWith("+") && AmountExtractor.extractStandaloneAmountCents(it) != null }
                if (signedToken != null) TransactionType.INCOME else TransactionType.EXPENSE
            }
        }

        val isRemittanceDetail = clsSimple.contains("remittance") && clsSimple.contains("detail")
        val hasTransferDetailTimeLabel = tokens.any {
            it.startsWith("转账时间") || it.startsWith("收款时间") || it.startsWith("收钱时间") ||
                it.startsWith("退还时间") || it.startsWith("退款时间")
        }
        val isTransferDetailLayout = isRemittanceDetail || hasTransferDetailTimeLabel

        // Extract embedded transaction timestamp:
        // - For REFUND/INCOME on transfer detail layouts (RemittanceDetailUI or UIPageFragmentActivity),
        //   prefer explicit refund/receipt label OR the bottom-most/latest full timestamp (so even if OCR
        //   garbles "退还时间", we still pick the actual refund time rather than the earlier "转账时间" above it!).
        val embeddedTimeStr = when (type) {
            TransactionType.INCOME -> findValueAfterKeys(tokens, listOf("收款时间", "收钱时间"))
            TransactionType.REFUND -> findValueAfterKeys(tokens, listOf("退还时间", "退款时间"))
            else -> findValueAfterKeys(tokens, listOf("支付时间", "转账时间", "收款时间", "收钱时间", "创建时间"))
        }
        val embeddedMillis = embeddedTimeStr?.let { parseEmbeddedDateTimeMillis(it) }
            ?: if (isTransferDetailLayout && (type == TransactionType.REFUND || type == TransactionType.INCOME)) {
                tokens.asReversed().firstNotNullOfOrNull { parseEmbeddedDateTimeMillis(it) }
            } else {
                null
            }
            ?: findValueAfterKeys(tokens, listOf("转账时间", "支付时间", "创建时间"))?.let { parseEmbeddedDateTimeMillis(it) }
            ?: if (isTransferDetailLayout) {
                tokens.asReversed().firstNotNullOfOrNull { parseEmbeddedDateTimeMillis(it) }
            } else {
                null
            }

        // Every settled WeChat transfer detail screen displays a full YYYY年MM月DD日 timestamp; an OCR frame
        // of a transfer detail layout with ZERO parseable full timestamps is a clipped/mid-transition frame!
        if (isTransferDetailLayout && captureSource == CaptureSource.OCR && embeddedMillis == null) {
            return null
        }

        // On RemittanceDetailUI / Bill Detail screens, keep the stateless default cutoff at 30 min so
        // viewing old details never creates duplicates unless CaptureCoordinator explicitly enables
        // `allowHistoricalReentry` (e.g. user deleted a bill or opened a same-day transfer missing from DB).
        if (embeddedMillis != null && !allowHistoricalReentry) {
            val pastAgeMs = timestampMillis - embeddedMillis
            if (pastAgeMs > 30 * 60 * 1000L) {
                return null
            }
        }

        val tradeNo = findValueAfterKeys(tokens, listOf("交易单号", "商户单号"))
            ?: AmountExtractor.extractTradeNo(joined)

        val accountHint = findValueAfterKeys(tokens, listOf("支付方式", "付款方式", "收款方式", "退回方式"))
            ?: inferWeChatAccount(tokens, type)

        val cardTail = AmountExtractor.extractCardTail(accountHint) ?: AmountExtractor.extractCardTail(joined)

        val merchant = extractNamedRecipient(tokens)?.takeIf { type == TransactionType.EXPENSE || type == TransactionType.REFUND }
            ?: extractMerchantFromTokens(
                tokens = tokens,
                preferredKeys = if (type == TransactionType.INCOME) {
                    listOf("付款方", "付款人", "来自", "收款方备注", "对方", "备注")
                } else {
                    listOf("收款方", "商户全称", "商户名称", "退款商家", "商品", "对方")
                },
                fallback = when (type) {
                    TransactionType.INCOME -> when {
                        joined.contains("红包") -> "微信红包"
                        joined.contains("二维码收款") || joined.contains("收款到账") -> "微信二维码收款"
                        joined.contains("转账") -> "微信转账收款"
                        else -> "微信收款"
                    }
                    TransactionType.REFUND -> if (joined.contains("转账") || joined.contains("退还")) "微信转账退还" else "微信退款"
                    TransactionType.TRANSFER -> "微信零钱划转"
                    TransactionType.EXPENSE -> if (hasTransferSent) "微信转账" else "微信支付"
                }
            )

        return ParsedTransaction(
            amountCents = amountCents,
            type = type,
            platform = PaymentPlatform.WECHAT,
            captureSource = CaptureSource.ACCESSIBILITY,
            merchant = merchant,
            accountHint = accountHint,
            tradeNo = tradeNo,
            cardTail = cardTail,
            occurredAtMillis = embeddedMillis ?: timestampMillis,
            confidence = if (tradeNo != null) 0.98f else 0.95f,
            rawSummary = tokens.take(10).joinToString(" | ").take(160)
        )
    }

    private fun extractRedPacketIncomeAmount(tokens: List<String>): Long? {
        val storedIdx = tokens.indexOfFirst {
            it.contains("已存入零钱") ||
                it.contains("资金已存入零钱") ||
                it.contains("存入零钱") ||
                it.contains("可直接消费") ||
                it.contains("可用于发红包") ||
                it.contains("可直接使用") ||
                it.contains("已转入零钱")
        }
        if (storedIdx > 0) {
            for (i in (storedIdx - 1) downTo maxOf(0, storedIdx - 5)) {
                val t = tokens[i]
                if (t.contains("共") || t.contains("优惠") || t.contains("个红包")) continue
                AmountExtractor.extractStandaloneAmountCents(t)?.let { return it }
                // WeChat LuckyMoneyDetailUI often renders big gold amount "0.01" as a bare decimal above "已存入零钱"
                if (t.matches(Regex("""^\d{1,5}\.\d{1,2}$"""))) {
                    com.moneyremember.engine.model.MoneyFormat.parseYuanToCents(t)?.let { return it }
                }
            }
        }
        return null
    }

    private fun hasHistoricalRedPacketTimestamp(tokens: List<String>, nowMillis: Long): Boolean {
        val zone = ZoneId.systemDefault()
        val nowDate = java.time.Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        val foundTimestamps = mutableListOf<Long>()

        for (t in tokens) {
            if (t.contains("昨天") || t.contains("前天")) {
                val daysAgo = if (t.contains("前天")) 2L else 1L
                foundTimestamps.add(nowMillis - daysAgo * 24 * 60 * 60 * 1000L)
                continue
            }
            parseEmbeddedDateTimeMillis(t)?.let { ts ->
                foundTimestamps.add(ts)
                continue
            }
            monthDayDateRegex.find(t)?.let { m ->
                val month = m.groupValues[1].toIntOrNull() ?: return@let
                val day = m.groupValues[2].toIntOrNull() ?: return@let
                val hour = m.groupValues[3].toIntOrNull() ?: return@let
                val minute = m.groupValues[4].toIntOrNull() ?: return@let
                val year = if (month > nowDate.monthValue + 1) nowDate.year - 1 else nowDate.year
                runCatching {
                    LocalDateTime.of(year, month, day, hour, minute).atZone(zone).toInstant().toEpochMilli()
                }.getOrNull()?.let { foundTimestamps.add(it) }
                continue
            }
            // Also check same-day HH:mm claim timestamps on LuckyMoneyDetailUI!
            WeChatPayServiceCardTracker.parseTodayDividerMillis(t, nowMillis, zone)?.let { todayTs ->
                // If an HH:mm claim time appears >10 min in the future, it belongs to yesterday (re-viewing old packet)
                val adjusted = if (todayTs > nowMillis + 10 * 60 * 1000L) {
                    todayTs - 24 * 60 * 60 * 1000L
                } else {
                    todayTs
                }
                foundTimestamps.add(adjusted)
            }
        }

        if (foundTimestamps.isEmpty()) return false
        // In a group red packet sent yesterday where YOU just claimed the last piece now,
        // earlier rows show "昨天" while YOUR row shows a fresh time -> check the NEWEST timestamp!
        val newestMillis = foundTimestamps.maxOrNull() ?: return false
        return (nowMillis - newestMillis) > 30 * 60 * 1000L
    }

    private fun parseEmbeddedDateTimeMillis(raw: String): Long? {
        cnDateTimeRegex.find(raw)?.let { m ->
            return runCatching {
                LocalDateTime.of(
                    m.groupValues[1].toInt(),
                    m.groupValues[2].toInt(),
                    m.groupValues[3].toInt(),
                    m.groupValues[4].toInt(),
                    m.groupValues[5].toInt(),
                    m.groupValues[6].toIntOrNull() ?: 0
                ).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            }.getOrNull()
        }
        isoDateTimeRegex.find(raw)?.let { m ->
            return runCatching {
                LocalDateTime.of(
                    m.groupValues[1].toInt(),
                    m.groupValues[2].toInt(),
                    m.groupValues[3].toInt(),
                    m.groupValues[4].toInt(),
                    m.groupValues[5].toInt(),
                    m.groupValues[6].toIntOrNull() ?: 0
                ).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            }.getOrNull()
        }
        return null
    }

    private fun parseAlipayScreen(
        tokens: List<String>,
        joined: String,
        timestampMillis: Long,
        allowHistoricalReentry: Boolean = false
    ): ParsedTransaction? {
        // The Alipay home page shows old "付款成功 ¥5.00 · 13小时前" previews in 最近消息; that is history, not a payment
        if (isAlipayHomeOrFeedScreen(tokens)) return null
        val recipientAcceptedYourTransfer = tokens.any {
            it.contains("对方已收款") || it.contains("对方已收钱") || it.contains("已被领取") || it.contains("已被接收")
        }
        val hasPaySuccess = tokens.any {
            ocrPaySuccessRegex.matches(it) || it == "交易成功" ||
                // "付款成功，请…" header text is fine, but "付款成功 ¥5.00" is a preview line carrying its own amount
                (it.startsWith("付款成功") && AmountExtractor.extractPrimaryAmountCents(it) == null)
        }
        val hasTransferSent = recipientAcceptedYourTransfer || tokens.any { it == "转账成功" || it.startsWith("已向") }
        val hasIncomeMarker = !recipientAcceptedYourTransfer && tokens.any {
            it == "收款成功" ||
                it.contains("你已收款") ||
                it.contains("已转入余额") ||
                it.contains("已存入余额") ||
                it.contains("收款到账") ||
                it.contains("支付宝到账") ||
                it == "对方已付款"
        }
        val hasRefundMarker = tokens.any { it == "退款成功" || it.contains("已全额退款") }
        val isBillDetail = tokens.any { it == "账单详情" || it == "订单号" }

        if (!hasPaySuccess && !hasTransferSent && !hasIncomeMarker && !hasRefundMarker) {
            return null
        }

        val amountCents = extractScreenAmount(tokens) ?: return null

        val isInternalTransfer = tokens.any {
            it.contains("花呗还款") || it.contains("信用卡还款") || it.contains("提现到银行卡") ||
                it.contains("转入余额宝") || it.contains("余额宝转出") || it.contains("余额充值")
        }

        val signedIncome = tokens.any { it.startsWith("+") && AmountExtractor.extractStandaloneAmountCents(it) != null }
        val signedExpense = tokens.any { it.startsWith("-") && AmountExtractor.extractStandaloneAmountCents(it) != null }

        val type = when {
            isInternalTransfer -> TransactionType.TRANSFER
            hasRefundMarker -> TransactionType.REFUND
            hasIncomeMarker || (isBillDetail && signedIncome && !signedExpense) -> TransactionType.INCOME
            else -> TransactionType.EXPENSE
        }

        // Extract embedded timestamp on Alipay 账单详情 so viewing old bills (>30 min) never duplicates,
        // and viewing a recent bill stamps its exact transaction timestamp for clean dedup against notifications!
        val embeddedTimeStr = when (type) {
            TransactionType.REFUND -> findValueAfterKeys(tokens, listOf("退款时间", "支付时间", "付款时间", "创建时间", "交易时间"))
            TransactionType.INCOME -> findValueAfterKeys(tokens, listOf("收款时间", "到账时间", "创建时间", "交易时间"))
            else -> findValueAfterKeys(tokens, listOf("支付时间", "付款时间", "创建时间", "交易时间"))
        }
        val embeddedMillis = embeddedTimeStr?.let { parseEmbeddedDateTimeMillis(it) }
            ?: if (isBillDetail) tokens.asReversed().firstNotNullOfOrNull { parseEmbeddedDateTimeMillis(it) } else null
        if (embeddedMillis != null && !allowHistoricalReentry && (timestampMillis - embeddedMillis) > 30 * 60 * 1000L) {
            return null
        }

        val tradeNo = findValueAfterKeys(tokens, listOf("订单号", "交易订单号", "商户订单号"))
            ?: AmountExtractor.extractTradeNo(joined)

        val accountHint = findValueAfterKeys(tokens, listOf("付款方式", "支付方式", "收款方式"))
            ?: inferAlipayAccount(tokens)

        val cardTail = AmountExtractor.extractCardTail(accountHint) ?: AmountExtractor.extractCardTail(joined)

        val merchant = extractMerchantFromTokens(
            tokens = tokens,
            preferredKeys = listOf("付款方", "收款方", "商户全称", "对方账户", "商品说明", "商家"),
            fallback = when (type) {
                TransactionType.INCOME -> "支付宝收款"
                TransactionType.REFUND -> "支付宝退款"
                TransactionType.TRANSFER -> "支付宝内部转账"
                TransactionType.EXPENSE -> if (hasTransferSent) "支付宝转账" else "支付宝支付"
            }
        )

        return ParsedTransaction(
            amountCents = amountCents,
            type = type,
            platform = PaymentPlatform.ALIPAY,
            captureSource = CaptureSource.ACCESSIBILITY,
            merchant = merchant,
            accountHint = accountHint,
            tradeNo = tradeNo,
            cardTail = cardTail,
            occurredAtMillis = embeddedMillis ?: timestampMillis,
            confidence = if (tradeNo != null) 0.98f else 0.95f,
            rawSummary = tokens.take(10).joinToString(" | ").take(160)
        )
    }

    private fun parseGenericPayScreen(
        tokens: List<String>,
        joined: String,
        platform: PaymentPlatform,
        defaultName: String,
        timestampMillis: Long
    ): ParsedTransaction? {
        val hasSuccess = tokens.any { ocrPaySuccessRegex.matches(it) || it == "下单并支付成功" }
        if (!hasSuccess) return null

        val amountCents = extractScreenAmount(tokens) ?: return null
        val accountHint = findValueAfterKeys(tokens, listOf("支付方式", "付款方式")) ?: defaultName
        val cardTail = AmountExtractor.extractCardTail(accountHint) ?: AmountExtractor.extractCardTail(joined)
        val merchant = extractMerchantFromTokens(
            tokens = tokens,
            preferredKeys = listOf("收款方", "商户", "商家", "店铺", "商品"),
            fallback = defaultName
        )

        return ParsedTransaction(
            amountCents = amountCents,
            type = TransactionType.EXPENSE,
            platform = platform,
            captureSource = CaptureSource.ACCESSIBILITY,
            merchant = merchant,
            accountHint = accountHint,
            cardTail = cardTail,
            occurredAtMillis = timestampMillis,
            confidence = 0.90f,
            rawSummary = tokens.take(10).joinToString(" | ").take(160)
        )
    }

    private fun extractScreenAmount(tokens: List<String>): Long? {
        val labeled = findValueAfterKeys(tokens, listOf("实付金额", "实付", "付款金额", "支付金额", "收款金额", "退款金额", "退还金额"))
        if (labeled != null) {
            AmountExtractor.extractStandaloneAmountCents(labeled)?.let { return it }
            AmountExtractor.extractPrimaryAmountCents(labeled)?.let { return it }
        }

        for (i in tokens.indices) {
            val token = tokens[i]
            val prev = tokens.getOrNull(i - 1) ?: ""
            if (isNonPaymentAmountContext(token) || isNonPaymentAmountContext(prev)) {
                continue
            }
            AmountExtractor.extractStandaloneAmountCents(token)?.let { return it }
        }

        for (token in tokens) {
            if (isNonPaymentAmountContext(token)) continue
            AmountExtractor.extractPrimaryAmountCents(token)?.let { return it }
        }
        return null
    }

    private fun isNonPaymentAmountContext(token: String): Boolean {
        return token.contains("优惠") ||
            token.contains("立减") ||
            token.contains("原价") ||
            token.contains("共计") ||
            token.contains("汇总") ||
            token.contains("余额") ||
            token.contains("剩余") ||
            token.contains("免单") ||
            token.contains("立减金") ||
            token.contains("优惠券") ||
            token.contains("最高") ||
            token.contains("抽奖") ||
            token.contains("金币") ||
            token.contains("红包雨") ||
            token.contains("个红包") ||
            groupRedPacketTotalRegex.containsMatchIn(token)
    }

    private fun findValueAfterKeys(
        tokens: List<String>,
        keys: List<String>,
        skipUiNoise: Boolean = true
    ): String? {
        for (key in keys) {
            for (i in tokens.indices) {
                val token = tokens[i].trim()
                if (token == key || token == "$key:" || token == "$key：") {
                    val next = tokens.getOrNull(i + 1)?.trim()
                    if (!next.isNullOrBlank() && (!skipUiNoise || next !in uiNoiseTokens)) {
                        return next
                    }
                } else if (token.startsWith("$key:") || token.startsWith("$key：")) {
                    val inlineVal = token.substringAfter(":").substringAfter("：").trim()
                    if (inlineVal.isNotBlank() && (!skipUiNoise || inlineVal !in uiNoiseTokens)) {
                        return inlineVal
                    }
                } else if (token.startsWith("$key ")) {
                    val inlineVal = token.removePrefix(key).trim()
                    if (inlineVal.isNotBlank() && (!skipUiNoise || inlineVal !in uiNoiseTokens)) {
                        return inlineVal
                    }
                } else if (token.startsWith(key) && token.length > key.length && token[key.length].isDigit()) {
                    // Handles OCR merged tokens like "退还时间2026年11月28日12:15:40"
                    val inlineVal = token.removePrefix(key).trim()
                    if (inlineVal.isNotBlank() && (!skipUiNoise || inlineVal !in uiNoiseTokens)) {
                        return inlineVal
                    }
                }
            }
        }
        return null
    }

    private fun extractMerchantFromTokens(
        tokens: List<String>,
        preferredKeys: List<String>,
        fallback: String
    ): String {
        findValueAfterKeys(tokens, preferredKeys)?.let { candidate ->
            val cleaned = cleanMerchantName(candidate)
            if (cleaned.isNotBlank()) return cleaned
        }

        for (token in tokens) {
            if (token in uiNoiseTokens || token.contains("向我")) continue
            Regex("""(?:向|付款给|转账给)([^\s,，。]{1,24}?)(?:付款|支付|转账)""").find(token)?.let { m ->
                val c = cleanMerchantName(m.groupValues[1])
                if (c.isNotBlank() && c !in uiNoiseTokens) return c
            }
            Regex("""^([^\s:：,，]{1,20}?)\s*已付款(?:\s|[¥￥\d]|$)""").find(token)?.let { m ->
                val c = cleanMerchantName(m.groupValues[1])
                if (c.isNotBlank() && c !in uiNoiseTokens && c !in setOf("对方", "顾客", "你", "我")) return c
            }
        }

        val remarkValueLabels = setOf(
            "转账说明", "转账说明:", "转账说明：",
            "退还说明", "退还说明:", "退还说明：",
            "退还原因", "退还原因:", "退还原因：",
            "退款说明", "退款说明:", "退款说明：",
            "退款原因", "退款原因:", "退款原因："
        )
        val candidate = tokens.indices.firstOrNull { idx ->
            val prev = tokens.getOrNull(idx - 1)?.trim().orEmpty()
            if (prev in remarkValueLabels) return@firstOrNull false
            val token = tokens[idx]
            token.length in 2..28 &&
                token !in uiNoiseTokens &&
                AmountExtractor.extractStandaloneAmountCents(token) == null &&
                !token.matches(Regex("""^\d{4}[-/年]\d{1,2}.*""")) &&
                !token.matches(Regex("""^\d{1,2}:\d{2}(?:\s+.*)?$""")) &&
                !token.matches(Regex("""^(?:5G|4G|3G|WiFi|WLAN|HD|VoLTE|VPN|NFC|中国移动|中国联通|中国电信|中国广电).*$""", RegexOption.IGNORE_CASE)) &&
                !token.matches(Regex("""^[\p{P}\p{S}\d\s]+$""")) &&
                !token.matches(Regex("""^[0-9A-Za-z_-]{16,}$""")) &&
                !token.contains("储蓄卡") &&
                !token.contains("信用卡") &&
                !token.contains("借记卡") &&
                !token.contains("优惠") &&
                !token.contains("立减") &&
                !token.contains("零钱") &&
                !token.contains("花呗") &&
                !token.contains("余额宝") &&
                !token.contains("银行(") &&
                !token.contains("银行（") &&
                !token.contains("成功") &&
                !token.contains("已收") &&
                !token.contains("共计") &&
                !token.contains("汇总") &&
                !token.contains("收款到账") &&
                !token.contains("确认收款") &&
                !token.contains("账单详情") &&
                !token.contains("已送达") &&
                !token.contains("正在配送") &&
                !token.contains("未收款") &&
                !token.contains("未确认") &&
                !token.contains("已退回") &&
                !token.contains("已退还") &&
                !token.contains("重发转账") &&
                !token.contains("查看转账") &&
                !token.contains("常见问题") &&
                !token.contains("联系客服") &&
                !token.startsWith("转账时间") &&
                !token.startsWith("收钱时间") &&
                !token.startsWith("收款时间") &&
                !token.startsWith("退还时间") &&
                !token.startsWith("退款时间") &&
                !token.startsWith("支付时间") &&
                !token.startsWith("支付方式") &&
                !token.startsWith("付款方式") &&
                !token.startsWith("交易单号") &&
                !token.startsWith("商户单号") &&
                !token.startsWith("转账说明") &&
                !token.endsWith("头像")
        }?.let { tokens[it] }
        return candidate?.let { cleanMerchantName(it) }?.takeIf { it.isNotBlank() } ?: fallback
    }

    private fun cleanMerchantName(raw: String): String {
        return raw
            .removePrefix("付款给")
            .removePrefix("收款方：")
            .removePrefix("收款方:")
            .removePrefix("收款方 ")
            .removePrefix("付款方：")
            .removePrefix("付款方:")
            .removePrefix("付款方 ")
            .removePrefix("商户全称：")
            .removePrefix("商户全称:")
            .removePrefix("商户全称 ")
            .removePrefix("商户名称：")
            .removePrefix("商户名称:")
            .removePrefix("商户名称 ")
            .trim()
            .take(32)
    }

    private fun inferWeChatAccount(tokens: List<String>, type: TransactionType): String {
        tokens.firstOrNull { it.contains("银行") && (it.contains("卡") || it.contains("(") || it.contains("（")) }
            ?.let { return it }
        return when {
            tokens.any { it.contains("零钱通") } -> "微信零钱通"
            tokens.any { it.contains("分付") } -> "微信分付"
            tokens.any { it.contains("亲属卡") } -> "微信亲属卡"
            tokens.any { it.contains("零钱") } || type == TransactionType.INCOME || type == TransactionType.REFUND -> "微信零钱"
            else -> "微信支付"
        }
    }

    private fun inferAlipayAccount(tokens: List<String>): String {
        tokens.firstOrNull { it.contains("银行") && (it.contains("卡") || it.contains("(") || it.contains("（")) }
            ?.let { return it }
        return when {
            tokens.any { it.contains("花呗") } -> "支付宝花呗"
            tokens.any { it.contains("余额宝") } -> "余额宝"
            tokens.any { it.contains("亲情卡") } -> "支付宝亲情卡"
            tokens.any { it.contains("账户余额") || it == "余额" } -> "支付宝余额"
            else -> "支付宝"
        }
    }

    /**
     * Alipay home / message feed rather than a payment result: at least two home tiles or chrome labels
     * (扫一扫, 收付款, 卡包, 搜索框, 最近消息, 松开刷新…), an unread counter ("293条新消息"), or a relative time
     * ("13小时前") that only feeds and lists show. Result and bill-detail pages show none of these.
     */
    internal fun isAlipayHomeOrFeedScreen(tokens: List<String>): Boolean {
        if (tokens.count { it in alipayHomeChromeTokens } >= 2) return true
        if (tokens.any { unreadCountTokenRegex.matches(it) }) return true
        return tokens.any { relativeTimeTokenRegex.matches(it) }
    }
}
