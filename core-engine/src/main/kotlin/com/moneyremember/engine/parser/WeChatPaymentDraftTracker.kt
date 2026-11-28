package com.moneyremember.engine.parser

import com.moneyremember.engine.model.MoneyFormat
import kotlin.math.abs

enum class WeChatDraftKind {
    RED_PACKET,
    TRANSFER,
    MERCHANT_PAY
}

data class WeChatPaymentDraft(
    val kind: WeChatDraftKind,
    val amountCents: Long,
    val peerOrMerchant: String,
    val accountHint: String?,
    val armedAtMillis: Long,
    val passwordSheetSeen: Boolean = false,
    val chatRoomPeer: String = "",
    val submitClicked: Boolean = false
)

data class CachedPaymentMethod(
    val accountHint: String,
    val cardTail: String?,
    val amountCents: Long?,
    val updatedAtMillis: Long,
    val fromPayCode: Boolean = false
)

/**
 * Pure-engine pre-payment draft & payment-method observer for WeChat 8.0.x.
 *
 * IMPORTANT: This class NEVER emits a transaction on its own!
 * It only caches pre-payment context (amount from LuckyMoneyPrepareUI / RemittanceUI,
 * and active payment method from WalletOfflineCoinPurseUI / password confirmation sheet)
 * so that once payment ACTUALLY completes (new RIGHT red-packet bubble in chat,
 * new RIGHT transfer bubble in chat, or UIPageFragmentActivity "支付成功"),
 * we have 100% accurate amount, peer, and payment account (e.g. 微信零钱 vs 银行卡).
 */
class WeChatPaymentDraftTracker {

    private var activeRedPacketDraft: WeChatPaymentDraft? = null
    private var activeTransferDraft: WeChatPaymentDraft? = null
    private var activeMerchantQrDraft: WeChatPaymentDraft? = null
    private var latestPaymentMethod: CachedPaymentMethod? = null

    @Synchronized
    fun observeScreen(
        activityClass: String,
        rawTexts: List<String>,
        activeChatPeer: String,
        timestampMillis: Long
    ): WeChatDraftKind? {
        pruneExpired(timestampMillis)
        val tokens = normalizeAndSplitTokens(rawTexts)
        if (tokens.isEmpty()) return null

        val clsSimple = activityClass.substringAfterLast('.').lowercase()
        val joined = tokens.joinToString("\n")

        // 1. Payment Password / Fingerprint / Confirm Sheet (captures exact 零钱 vs 银行卡!)
        val isPasswordOrConfirmSheet = tokens.any { t ->
            t.contains("请输入支付密码") ||
                t.contains("支付密码") ||
                t.contains("使用密码") ||
                t.contains("验证指纹") ||
                t.contains("指纹验证") ||
                t.contains("使用指纹") ||
                t.contains("按压指纹") ||
                t.contains("面容支付") ||
                t == "确认支付" ||
                t == "确认付款" ||
                t == "立即支付" ||
                t == "指纹支付"
        } || (
            (joined.contains("微信红包") || joined.contains("发红包")) &&
                (joined.contains("付款方式") || joined.contains("支付方式") || joined.contains("零钱"))
            )
        if (isPasswordOrConfirmSheet) {
            val method = extractPaymentMethod(tokens, joined)
            val sheetAmount = extractNonBalanceAmount(tokens)
            val cardTail = method?.let { AmountExtractor.extractCardTail(it) }
            if (method != null) {
                latestPaymentMethod = CachedPaymentMethod(
                    accountHint = method,
                    cardTail = cardTail,
                    amountCents = sheetAmount,
                    updatedAtMillis = timestampMillis
                )
            }

            // Enrich any active draft whose screen just opened this confirmation sheet
            activeRedPacketDraft?.let { draft ->
                if (timestampMillis - draft.armedAtMillis <= DRAFT_TTL_MS) {
                    val updatedAmount = if (joined.contains("红包") && sheetAmount != null) sheetAmount else draft.amountCents
                    val safeMethod = method?.takeUnless { isCreditCardOrPayLater(it) }
                    activeRedPacketDraft = draft.copy(
                        amountCents = updatedAmount,
                        accountHint = safeMethod ?: draft.accountHint,
                        armedAtMillis = timestampMillis,
                        passwordSheetSeen = true,
                        submitClicked = true
                    )
                }
            }
            activeTransferDraft?.let { draft ->
                if (timestampMillis - draft.armedAtMillis <= DRAFT_TTL_MS) {
                    val updatedAmount = if (joined.contains("转账") && sheetAmount != null) sheetAmount else draft.amountCents
                    val safeMethod = method?.takeUnless { isCreditCardOrPayLater(it) }
                    activeTransferDraft = draft.copy(
                        amountCents = updatedAmount,
                        accountHint = safeMethod ?: draft.accountHint,
                        armedAtMillis = timestampMillis,
                        passwordSheetSeen = true
                    )
                }
            }

            // Fallback: if password/fingerprint sheet explicitly says 红包 and we missed LuckyMoneyPrepareUI
            if (activeRedPacketDraft == null && joined.contains("红包") && sheetAmount != null) {
                activeRedPacketDraft = WeChatPaymentDraft(
                    kind = WeChatDraftKind.RED_PACKET,
                    amountCents = sheetAmount,
                    peerOrMerchant = activeChatPeer.trim(),
                    accountHint = method?.takeUnless { isCreditCardOrPayLater(it) },
                    armedAtMillis = timestampMillis,
                    passwordSheetSeen = true,
                    chatRoomPeer = activeChatPeer.trim(),
                    submitClicked = true
                )
            }
            return WeChatDraftKind.MERCHANT_PAY
        }

        // 2. Red Packet Prepare Page (`LuckyMoneyPrepareUI` / `LuckyMoneyNewPrepareUI` / `LuckyMoneyExclusivePrepareUI` / `LuckyMoneyNewSendUI`)
        val isRedPacketPrepare = (clsSimple.contains("luckymoney") && (clsSimple.contains("prepare") || clsSimple.contains("send"))) ||
            tokens.any { it == "塞钱进红包" || it.contains("塞钱进红包") }
        if (isRedPacketPrepare) {
            val totalCents = extractRedPacketTotalCents(tokens)
            if (totalCents != null && totalCents > 0L) {
                val exclusivePeer = extractFieldValue(tokens, listOf("发给谁", "领取人"))
                val peer = exclusivePeer?.takeIf { it.isNotBlank() } ?: activeChatPeer.trim()
                val safeRecentMethod = resolveRecentPeerPaymentAccountHint(totalCents, timestampMillis)
                activeRedPacketDraft = WeChatPaymentDraft(
                    kind = WeChatDraftKind.RED_PACKET,
                    amountCents = totalCents,
                    peerOrMerchant = peer,
                    accountHint = safeRecentMethod,
                    armedAtMillis = timestampMillis,
                    passwordSheetSeen = activeRedPacketDraft?.passwordSheetSeen == true &&
                        activeRedPacketDraft?.amountCents == totalCents,
                    chatRoomPeer = activeChatPeer.trim(),
                    submitClicked = activeRedPacketDraft?.submitClicked == true &&
                        activeRedPacketDraft?.amountCents == totalCents
                )
                return WeChatDraftKind.RED_PACKET
            }
            return null
        }

        // 3. Outgoing Friend Transfer Input Page (`RemittanceUI` / `RemittanceAdapterUI` / `RemittanceOSUI`)
        //    and Merchant QR Code Scan Input Page (`RemittanceBusiUI` / `RemittanceF2fDynamicCodeUI`)
        val isMerchantQrScanPrepare = clsSimple == "remittancebusiui" || clsSimple == "remittancef2fdynamiccodeui"
        if (isMerchantQrScanPrepare) {
            val amountCents = extractTransferPrepareAmount(tokens)
            val method = extractPaymentMethod(tokens, joined)
            val merchant = extractTransferPreparePeer(tokens)
            if (amountCents != null && amountCents > 0L) {
                activeMerchantQrDraft = WeChatPaymentDraft(
                    kind = WeChatDraftKind.MERCHANT_PAY,
                    amountCents = amountCents,
                    peerOrMerchant = merchant,
                    accountHint = method ?: resolveRecentAccountHint(amountCents, timestampMillis),
                    armedAtMillis = timestampMillis,
                    passwordSheetSeen = false
                )
            }
            if (method != null) {
                latestPaymentMethod = CachedPaymentMethod(
                    accountHint = method,
                    cardTail = AmountExtractor.extractCardTail(method),
                    amountCents = amountCents,
                    updatedAtMillis = timestampMillis,
                    fromPayCode = false
                )
            }
            return if (amountCents != null || method != null) WeChatDraftKind.MERCHANT_PAY else null
        }

        val isTransferPrepare = (clsSimple.startsWith("remittance") && !clsSimple.contains("detail") && !clsSimple.contains("result")) ||
            (tokens.any { it == "转账金额" } && tokens.any { it == "转账" || it == "确认转账" })
        if (isTransferPrepare) {
            val amountCents = extractTransferPrepareAmount(tokens)
            val peer = extractTransferPreparePeer(tokens).ifBlank { activeChatPeer.trim() }
            if (amountCents != null && amountCents > 0L) {
                activeTransferDraft = WeChatPaymentDraft(
                    kind = WeChatDraftKind.TRANSFER,
                    amountCents = amountCents,
                    peerOrMerchant = peer,
                    accountHint = resolveRecentPeerPaymentAccountHint(amountCents, timestampMillis),
                    armedAtMillis = timestampMillis,
                    passwordSheetSeen = false
                )
                return WeChatDraftKind.TRANSFER
            }
            return null
        }

        // 4. Barcode Pay Code Page (`WalletOfflineCoinPurseUI` -> caches active payment method: 零钱 vs 银行卡!)
        val isPayCodeScreen = clsSimple.contains("offlinecoinpurse") ||
            tokens.any { it.contains("向商家付款") || it.contains("优先使用此支付方式") }
        if (isPayCodeScreen) {
            val method = extractPaymentMethod(tokens, joined)
            if (method != null) {
                latestPaymentMethod = CachedPaymentMethod(
                    accountHint = method,
                    cardTail = AmountExtractor.extractCardTail(method),
                    amountCents = null,
                    updatedAtMillis = timestampMillis,
                    fromPayCode = true
                )
                return WeChatDraftKind.MERCHANT_PAY
            }
        }

        return null
    }

    @Synchronized
    fun markRedPacketSubmitClicked(timestampMillis: Long) {
        pruneExpired(timestampMillis)
        activeRedPacketDraft = activeRedPacketDraft?.copy(
            submitClicked = true,
            armedAtMillis = timestampMillis
        )
    }

    @Synchronized
    fun hasFreshRedPacketDraft(timestampMillis: Long): Boolean {
        pruneExpired(timestampMillis)
        return activeRedPacketDraft != null
    }

    @Synchronized
    fun peekActiveRedPacketDraft(timestampMillis: Long): WeChatPaymentDraft? {
        pruneExpired(timestampMillis)
        return activeRedPacketDraft
    }

    @Synchronized
    fun consumeRedPacketDraft(peerName: String, timestampMillis: Long): WeChatPaymentDraft? {
        pruneExpired(timestampMillis)
        val draft = activeRedPacketDraft ?: return null
        if (peerName.isNotBlank()) {
            val matchesRecipient = draft.peerOrMerchant.isBlank() || peersCompatible(draft.peerOrMerchant, peerName)
            val matchesRoom = draft.chatRoomPeer.isNotBlank() && peersCompatible(draft.chatRoomPeer, peerName)
            if (!matchesRecipient && !matchesRoom) {
                // Allow exclusive red packets inside group chats (group titles end with "(5)" / "（5）" or contain "群")
                if (!isLikelyGroupTitle(draft.peerOrMerchant) && !isLikelyGroupTitle(peerName)) {
                    return null
                }
            }
        }
        activeRedPacketDraft = null
        val enrichedAccount = draft.accountHint
            ?: resolveRecentPeerPaymentAccountHint(draft.amountCents, timestampMillis)
            ?: "微信零钱"
        return draft.copy(accountHint = enrichedAccount)
    }

    @Synchronized
    fun peekActiveTransferDraft(timestampMillis: Long): WeChatPaymentDraft? {
        pruneExpired(timestampMillis)
        return activeTransferDraft
    }

    @Synchronized
    fun peekActiveMerchantQrDraft(timestampMillis: Long): WeChatPaymentDraft? {
        pruneExpired(timestampMillis)
        return activeMerchantQrDraft
    }

    @Synchronized
    fun consumeMerchantQrDraft(timestampMillis: Long): WeChatPaymentDraft? {
        pruneExpired(timestampMillis)
        val draft = activeMerchantQrDraft ?: return null
        activeMerchantQrDraft = null
        return draft
    }

    @Synchronized
    fun consumeTransferDraft(peerName: String, amountCents: Long, timestampMillis: Long): WeChatPaymentDraft? {
        pruneExpired(timestampMillis)
        val draft = activeTransferDraft ?: return null
        if (draft.amountCents != amountCents) return null
        if (draft.peerOrMerchant.isNotBlank() && peerName.isNotBlank() && !peersCompatible(draft.peerOrMerchant, peerName)) {
            return null
        }
        activeTransferDraft = null
        val enrichedAccount = draft.accountHint
            ?: resolveRecentPeerPaymentAccountHint(amountCents, timestampMillis)
            ?: "微信零钱"
        return draft.copy(accountHint = enrichedAccount)
    }

    @Synchronized
    fun resolveRecentAccountHint(amountCents: Long?, timestampMillis: Long): String? {
        pruneExpired(timestampMillis)
        val cached = latestPaymentMethod ?: return null
        if (amountCents != null && cached.amountCents != null && cached.amountCents != amountCents) {
            return null
        }
        return cached.accountHint
    }

    @Synchronized
    fun resolveRecentPeerPaymentAccountHint(amountCents: Long, timestampMillis: Long): String? {
        pruneExpired(timestampMillis)
        val cached = latestPaymentMethod ?: return null
        // WeChat red packets & friend transfers NEVER inherit barcode pay-code methods or credit cards!
        if (cached.fromPayCode) return null
        if (isCreditCardOrPayLater(cached.accountHint)) return null
        if (cached.amountCents != null && cached.amountCents != amountCents) return null
        return cached.accountHint
    }

    @Synchronized
    fun resolveRecentCardTail(amountCents: Long?, timestampMillis: Long): String? {
        pruneExpired(timestampMillis)
        val cached = latestPaymentMethod ?: return null
        if (amountCents != null && cached.amountCents != null && cached.amountCents != amountCents) {
            return null
        }
        return cached.cardTail
    }

    @Synchronized
    fun resolveRecentPeerPaymentCardTail(amountCents: Long, timestampMillis: Long): String? {
        pruneExpired(timestampMillis)
        val cached = latestPaymentMethod ?: return null
        if (cached.fromPayCode || isCreditCardOrPayLater(cached.accountHint)) return null
        if (cached.amountCents != null && cached.amountCents != amountCents) return null
        return cached.cardTail
    }

    @Synchronized
    fun reset() {
        activeRedPacketDraft = null
        activeTransferDraft = null
        activeMerchantQrDraft = null
        latestPaymentMethod = null
    }

    private fun pruneExpired(now: Long) {
        activeRedPacketDraft?.let {
            if (now - it.armedAtMillis > DRAFT_TTL_MS) activeRedPacketDraft = null
        }
        activeTransferDraft?.let {
            if (now - it.armedAtMillis > DRAFT_TTL_MS) activeTransferDraft = null
        }
        activeMerchantQrDraft?.let {
            if (now - it.armedAtMillis > DRAFT_TTL_MS) activeMerchantQrDraft = null
        }
        latestPaymentMethod?.let {
            if (now - it.updatedAtMillis > METHOD_TTL_MS) latestPaymentMethod = null
        }
    }

    companion object {
        private const val DRAFT_TTL_MS = 75_000L
        private const val METHOD_TTL_MS = 90_000L

        internal fun normalizeAndSplitTokens(rawTexts: List<String>): List<String> {
            val split = rawTexts
                .flatMap { it.replace('\u00A0', ' ').split('\n') }
                .map { AccessibilityScreenParser.normalizeOcrTextNoise(it) }
                .filter { it.isNotEmpty() }
            return AccessibilityScreenParser.mergeSplitCurrencyTokens(split)
        }

        internal fun extractRedPacketTotalCents(tokens: List<String>): Long? {
            // 1. Highest priority: big total preview "￥XX.XX" immediately above "塞钱进红包"
            //    This is ALWAYS the true total even for group 普通红包 (单个金额 × 个数)!
            val submitIdx = tokens.indexOfLast { it == "塞钱进红包" || it.contains("塞钱进红包") }
            val searchLimit = if (submitIdx > 0) submitIdx else tokens.size
            for (i in (searchLimit - 1) downTo 0) {
                val t = tokens[i]
                if (t.contains("剩余") || t.contains("余额")) continue
                if (t.startsWith("¥") || t.startsWith("￥")) {
                    AmountExtractor.extractStandaloneAmountCents(t)?.let { if (it > 0L) return it }
                }
            }
            // Also scan after "塞钱进红包" in case layout traversal visits the button before the total preview!
            if (submitIdx in 0 until tokens.lastIndex) {
                for (i in (submitIdx + 1)..tokens.lastIndex) {
                    val t = tokens[i]
                    if (t.contains("剩余") || t.contains("余额")) continue
                    if (t.startsWith("¥") || t.startsWith("￥")) {
                        AmountExtractor.extractStandaloneAmountCents(t)?.let { if (it > 0L) return it }
                    }
                }
            }

            // 2. Explicit "总金额" label (拼手气红包) — tolerates placeholders ("填写金额") & plain integer inputs ("10")
            extractLabeledMoneyCents(tokens, listOf("总金额"))?.let { return it }

            // 3. Group 普通红包 fallback: "单个金额" × "红包个数"
            val singleVal = extractLabeledMoneyCents(tokens, listOf("单个金额"))
            if (singleVal != null && singleVal > 0L) {
                val countVal = extractFieldValue(tokens, listOf("红包个数"))
                    ?.removeSuffix("个")
                    ?.trim()
                    ?.toLongOrNull()
                if (countVal != null && countVal in 1L..200L) {
                    return singleVal * countVal
                }
                return singleVal
            }

            // 4. 1-on-1 red packet "金额" label (handles ["金额", "0.01", "元"], ["金额", "元", "10"], ["金额", "填写金额", "5"])
            extractLabeledMoneyCents(tokens, listOf("金额"))?.let { return it }

            // 5. Fallback: any standalone currency amount (excluding balance hints)
            return extractNonBalanceAmount(tokens.take(searchLimit).asReversed())
                ?: extractNonBalanceAmount(tokens.asReversed())
        }

        private fun extractLabeledMoneyCents(tokens: List<String>, labels: List<String>): Long? {
            val numericRegex = Regex("""^[¥￥]?\s*(\d{1,5}(?:\.\d{1,2})?)\s*元?$""")
            for (label in labels) {
                for (i in tokens.indices) {
                    val t = tokens[i].trim()
                    if (t.startsWith("$label:") || t.startsWith("$label：") || t.startsWith("$label ")) {
                        val inline = t.removePrefix(label).trimStart(':', '：', ' ').trim()
                        numericRegex.matchEntire(inline)?.let { m ->
                            MoneyFormat.parseYuanToCents(m.groupValues[1])?.let { if (it > 0L) return it }
                        }
                    } else if (t == label || t == "$label:" || t == "$label：") {
                        val end = minOf(tokens.size, i + 5)
                        for (j in (i + 1) until end) {
                            val cand = tokens[j].trim()
                            if (cand.contains("剩余") || cand.contains("余额") || cand == "元" ||
                                cand.contains("填写") || cand.contains("请输入")
                            ) {
                                continue
                            }
                            if (cand.contains("塞钱进红包") || cand.contains("恭喜发财") || cand == "红包个数") break
                            numericRegex.matchEntire(cand)?.let { m ->
                                MoneyFormat.parseYuanToCents(m.groupValues[1])?.let { if (it > 0L) return it }
                            }
                        }
                    }
                }
            }
            return null
        }

        internal fun extractTransferPrepareAmount(tokens: List<String>): Long? {
            val labelIdx = tokens.indexOfFirst { it == "转账金额" || it == "付款金额" }
            if (labelIdx >= 0) {
                val end = minOf(tokens.size, labelIdx + 5)
                for (i in (labelIdx + 1) until end) {
                    val t = tokens[i]
                    if (t.contains("剩余") || t.contains("余额")) continue
                    AmountExtractor.extractStandaloneAmountCents(t)?.let { if (it > 0L) return it }
                    // User might have typed an integer like "50" inside EditText right after "￥" or "转账金额"
                    if (t.matches(Regex("""^\d{1,6}(?:\.\d{1,2})?$"""))) {
                        MoneyFormat.parseYuanToCents(t)?.let { if (it > 0L) return it }
                    }
                }
            }
            return extractNonBalanceAmount(tokens)
        }

        internal fun extractTransferPreparePeer(tokens: List<String>): String {
            val maskedSuffix = Regex("""\s*[（(]\*+[^)）]{1,4}[)）]$""")
            for (t in tokens) {
                Regex("""^(?:向|给|转账给)\s*([^\s:：]{1,28}?)\s*(?:转账|付款)?$""").matchEntire(t)?.let { m ->
                    val name = m.groupValues[1].replace(maskedSuffix, "").trim()
                    if (name.isNotBlank() && name !in setOf("好友", "对方", "商户", "商家")) return name
                }
                Regex("""^转账给\s*([^\s:：]{1,28})$""").matchEntire(t)?.let { m ->
                    val name = m.groupValues[1].replace(maskedSuffix, "").trim()
                    if (name.isNotBlank()) return name
                }
            }
            return ""
        }

        internal fun extractPaymentMethod(tokens: List<String>, joined: String): String? {
            // Check labeled "付款方式" / "支付方式" first
            val labeled = extractFieldValue(tokens, listOf("付款方式", "支付方式", "扣款方式"))
            if (labeled != null) {
                normalizeMethodToken(labeled)?.let { return it }
            }

            // Look for explicit bank card with 4-digit tail anywhere on confirmation sheet
            Regex("""([^\s:：,，(（]{2,10}银行(?:储蓄卡|信用卡|借记卡)?\s*[（(]?\d{4}[)）]?)""").find(joined)?.let { m ->
                return m.groupValues[1].trim()
            }

            // Look for WeChat internal funding sources
            for (t in tokens) {
                normalizeMethodToken(t)?.let { return it }
            }
            return null
        }

        private fun normalizeMethodToken(token: String): String? {
            val t = token.trim()
                .removePrefix("使用")
                .removePrefix("优先使用")
                .trim()
            if (t.isEmpty()) return null
            Regex("""([^\s:：,，(（]{2,10}银行(?:储蓄卡|信用卡|借记卡)?\s*[（(]?\d{4}[)）]?)""").find(t)?.let {
                return it.groupValues[1].trim()
            }
            val compact = t.replace(" ", "")
            return when {
                compact == "零钱通" || compact == "微信零钱通" ||
                    compact.startsWith("零钱通(") || compact.startsWith("零钱通（") ||
                    compact.startsWith("微信零钱通(") || compact.startsWith("微信零钱通（") -> "微信零钱通"
                compact == "分付" || compact == "微信分付" ||
                    compact.startsWith("分付(") || compact.startsWith("分付（") -> "微信分付"
                compact == "亲属卡" || compact == "微信亲属卡" ||
                    compact.startsWith("亲属卡(") || compact.startsWith("亲属卡（") -> "微信亲属卡"
                compact == "零钱" || compact == "微信零钱" ||
                    compact.startsWith("零钱(") || compact.startsWith("零钱（") ||
                    compact.startsWith("微信零钱(") || compact.startsWith("微信零钱（") ||
                    compact.startsWith("零钱剩余") || compact.startsWith("零钱支付") -> "微信零钱"
                else -> null
            }
        }

        private fun extractNonBalanceAmount(tokens: List<String>): Long? {
            for (i in tokens.indices) {
                val t = tokens[i]
                val prev = tokens.getOrNull(i - 1).orEmpty()
                if (t.contains("剩余") || t.contains("余额") || t.contains("优惠") || t.contains("立减") ||
                    prev.contains("剩余") || prev.contains("余额") || prev.contains("优惠")
                ) {
                    continue
                }
                AmountExtractor.extractStandaloneAmountCents(t)?.let { if (it > 0L) return it }
            }
            return null
        }

        private fun extractFieldValue(tokens: List<String>, keys: List<String>): String? {
            for (key in keys) {
                for (i in tokens.indices) {
                    val t = tokens[i].trim()
                    if (t == key || t == "$key:" || t == "$key：") {
                        val next = tokens.getOrNull(i + 1)?.trim()
                        if (!next.isNullOrBlank()) return next
                    } else if (t.startsWith("$key:") || t.startsWith("$key：")) {
                        val inline = t.substringAfter(":").substringAfter("：").trim()
                        if (inline.isNotBlank()) return inline
                    } else if (t.startsWith("$key ")) {
                        val inline = t.removePrefix(key).trim()
                        if (inline.isNotBlank()) return inline
                    }
                }
            }
            return null
        }

        private fun peersCompatible(a: String, b: String): Boolean {
            val ca = a.trim()
            val cb = b.trim()
            return ca.equals(cb, ignoreCase = true) ||
                ca.contains(cb, ignoreCase = true) ||
                cb.contains(ca, ignoreCase = true)
        }

        private fun isCreditCardOrPayLater(accountHint: String): Boolean {
            return accountHint.contains("信用卡") || accountHint.contains("分付") || accountHint.contains("花呗")
        }

        private fun isLikelyGroupTitle(name: String): Boolean {
            return name.contains("群") || Regex("""[（(]\d+[)）]$""").containsMatchIn(name.trim())
        }
    }
}
