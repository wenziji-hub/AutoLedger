package com.moneyremember.engine.dedup

import com.moneyremember.engine.ledger.TransferLegs
import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.DeduplicationDecision
import com.moneyremember.engine.model.ExistingRecordSnapshot
import com.moneyremember.engine.model.OriginChannels
import com.moneyremember.engine.model.ParsedTransaction
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.TransactionType
import com.moneyremember.engine.parser.WeChatPaymentEnricher
import kotlin.math.abs

object TransactionDeduplicator {

    const val SAME_CHANNEL_RESEND_WINDOW_MILLIS = 6_000L
    const val SAME_CHANNEL_BANK_ENRICH_WINDOW_MILLIS = 15_000L
    const val WALLET_REFUND_NOTIF_SCREEN_WINDOW_MILLIS = 15_000L
    const val CROSS_SUBCHANNEL_SCREEN_WINDOW_MILLIS = 30_000L
    const val SAME_PLATFORM_CROSS_CHANNEL_ALIAS_WINDOW_MILLIS = 45_000L
    const val SCREEN_VS_NOTIF_BRAND_ALIAS_WINDOW_MILLIS = 45_000L
    const val WALLET_NOTIF_SCREEN_WINDOW_MILLIS = 90_000L
    const val CROSS_PLATFORM_MERCHANT_WINDOW_MILLIS = 90_000L
    const val CROSS_PLATFORM_BANK_WINDOW_MILLIS = 180_000L
    const val LIVE_WINDOW_MILLIS = 180_000L
    const val BILL_RECONCILE_WINDOW_MILLIS = 300_000L
    const val SERVICE_CARD_RECONCILE_WINDOW_MILLIS = 360_000L
    const val SERVICE_CARD_EXACT_RECONCILE_WINDOW_MILLIS = 20 * 60 * 1000L
    const val EXACT_BANK_PROOF_WINDOW_MILLIS = 10 * 60 * 1000L
    const val QUERY_WINDOW_MILLIS = 10 * 60 * 1000L

    fun queryWindowFor(candidate: ParsedTransaction): Long =
        if (candidate.originChannel.trim() == OriginChannels.WECHAT_SERVICE_CARD) {
            SERVICE_CARD_EXACT_RECONCILE_WINDOW_MILLIS
        } else {
            QUERY_WINDOW_MILLIS
        }

    private enum class ChannelKind {
        BANK_CHANNEL,
        CARD_RAIL,
        MERCHANT_APP,
        WALLET,
        BILL_IMPORT
    }

    private val genericMerchants = setOf(
        "微信支付", "微信收款", "微信支付(财付通)", "微信支付退款", "微信转账", "微信转账收款", "微信转账退还",
        "微信二维码收款", "微信收款码收款", "微信红包", "微信红包退款", "微信退款",
        "微信零钱收款", "微信零钱支出", "微信零钱变动", "微信好友转账",
        "微信提现/入账", "微信零钱提现", "微信内部转账", "微信零钱划转",
        "支付宝", "支付宝付款", "支付宝支付", "支付宝收款", "支付宝快捷支付", "支付宝退款",
        "支付宝入账", "支付宝转账", "支付宝内部转账", "花呗消费",
        "银联/云闪付", "云闪付", "云闪付消费", "云闪付入账", "云闪付退款",
        "美团支付", "美团", "美团消费", "美团外卖消费", "京东支付", "京东", "京东消费", "京东金融", "京东金融消费",
        "拼多多", "拼多多支付", "拼多多消费",
        "支付成功", "付款成功", "交易成功", "退款成功", "收款成功",
        "小米钱包", "小米Pay", "Mi Pay", "华为钱包", "华为Pay", "Huawei Pay", "欢太钱包", "OPPO Pay", "vivo钱包", "vivo Pay",
        "财付通", "财付通支付科技有限公司", "网联", "网联清算", "网银在线", "快捷支付", "网上支付",
        "动账提醒", "交易提醒", "消费提醒", "动账通知", "账户变动提醒",
        "储蓄卡动账提醒", "信用卡动账提醒", "账户动账提醒", "资金变动提醒", "银行动账提醒",
        "银行消费", "银行入账", "应用内通知", "无障碍播报", "对方", "朋友"
    )

    private val genericAccounts = setOf(
        "微信支付", "支付宝", "其他", "银行卡", "默认账户",
        "美团", "美团外卖", "美团支付", "京东", "京东支付", "京东金融", "拼多多", "云闪付", "银联/云闪付",
        "小米钱包", "华为钱包", "欢太钱包", "vivo钱包"
    )

    private val defaultWalletAccounts = setOf(
        "微信零钱", "微信支付", "支付宝", "支付宝余额",
        "美团", "美团外卖", "美团支付", "京东", "京东支付", "京东金融", "拼多多", "云闪付",
        "小米钱包", "华为钱包", "欢太钱包", "vivo钱包"
    )

    private val branchSuffixRegex = Regex("""[（(][^）)]{1,18}[）)]$""")
    private val corpSuffixRegex = Regex("""(?:有限责任公司|股份有限公司|科技有限公司|信息技术有限公司|网络科技有限公司|有限公司|旗舰店|专卖店|官方店|自营店)$""")
    private val cardTail4Regex = Regex("""\d{4}""")

    fun evaluate(
        candidate: ParsedTransaction,
        existingRecords: List<ExistingRecordSnapshot>,
        windowMillis: Long = LIVE_WINDOW_MILLIS,
        isReconciliation: Boolean = false
    ): DeduplicationDecision {
        // 1. Exact tradeNo match takes absolute priority
        val candidateTradeNo = candidate.tradeNo?.trim()?.takeIf { it.isNotBlank() }
        if (candidateTradeNo != null) {
            val exactTradeMatch = existingRecords.firstOrNull {
                !it.tradeNo.isNullOrBlank() && it.tradeNo.trim() == candidateTradeNo
            }
            if (exactTradeMatch != null) {
                return buildMergeOrIgnore(exactTradeMatch, candidate, "交易单号完全一致($candidateTradeNo)")
            }
        }

        // 2. Multi-layer cross-platform + cross-channel matching with smart candidate ranking
        val candidateChannel = candidate.originChannel.trim()
        val bestMatch = existingRecords
            .filter { existing -> isDuplicateCandidate(existing, candidate, windowMillis, isReconciliation) }
            .minWithOrNull(
                compareBy<ExistingRecordSnapshot>(
                    { existing ->
                        val exactBalAndCard = existing.balanceAfterCents != null &&
                            candidate.balanceAfterCents != null &&
                            existing.balanceAfterCents == candidate.balanceAfterCents &&
                            !existing.cardTail.isNullOrBlank() &&
                            existing.cardTail == candidate.cardTail
                        if (exactBalAndCard) 0 else 1
                    },
                    { existing ->
                        val unseenChannel = candidateChannel.isNotEmpty() && candidateChannel !in existing.originChannels
                        if (unseenChannel) 0 else 1
                    },
                    { existing -> abs(existing.occurredAtMillis - candidate.occurredAtMillis) }
                )
            )

        if (bestMatch != null) {
            val deltaSec = abs(bestMatch.occurredAtMillis - candidate.occurredAtMillis) / 1000
            return buildMergeOrIgnore(
                bestMatch,
                candidate,
                "同金额同方向跨平台/跨源命中(时间差${deltaSec}s)"
            )
        }

        return DeduplicationDecision.InsertNew(candidate)
    }

    private fun isDuplicateCandidate(
        existing: ExistingRecordSnapshot,
        candidate: ParsedTransaction,
        windowMillis: Long,
        isReconciliation: Boolean = false
    ): Boolean {
        // ========== STEP A: ABSOLUTE VETOES (Provably distinct transactions) ==========

        // A1. Exact integer cent equality
        if (existing.amountCents != candidate.amountCents) return false

        // A2. Distinct explicit trade numbers => definitely two separate orders
        if (!existing.tradeNo.isNullOrBlank() &&
            !candidate.tradeNo.isNullOrBlank() &&
            existing.tradeNo.trim() != candidate.tradeNo.trim()
        ) {
            return false
        }

        // A3. Distinct explicit 4-digit card tails => definitely two separate bank cards
        if (!existing.cardTail.isNullOrBlank() &&
            !candidate.cardTail.isNullOrBlank() &&
            existing.cardTail.trim() != candidate.cardTail.trim()
        ) {
            return false
        }

        // A4. Distinct explicit post-transaction balances on the same card/account =>
        // definitely two separate transactions (e.g. two ¥10 rows in 零钱明细 or two swipes on card 3086)
        if (existing.balanceAfterCents != null &&
            candidate.balanceAfterCents != null &&
            existing.balanceAfterCents != candidate.balanceAfterCents
        ) {
            val sameCard = !existing.cardTail.isNullOrBlank() &&
                !candidate.cardTail.isNullOrBlank() &&
                existing.cardTail.trim() == candidate.cardTail.trim()
            val samePlatformAccount = existing.platform == candidate.platform &&
                (existing.cardTail.isNullOrBlank() || candidate.cardTail.isNullOrBlank() || existing.cardTail == candidate.cardTail)
            if (sameCard || samePlatformAccount) {
                return false
            }
        }

        val candidateChannel = candidate.originChannel.trim()
        val candidateKind = classifyCandidateKind(candidate)
        val existingKinds = classifyExistingKinds(existing)

        // A5. Compatible transaction direction (includes REFUND <-> INCOME and bank-mirror TRANSFER <-> INCOME/EXPENSE)
        if (!areTypesCompatible(existing, candidate, existingKinds, candidateKind)) return false

        val exactCardAndBalanceMatch = existing.balanceAfterCents != null &&
            candidate.balanceAfterCents != null &&
            existing.balanceAfterCents == candidate.balanceAfterCents &&
            !existing.cardTail.isNullOrBlank() &&
            existing.cardTail.trim() == candidate.cardTail?.trim()

        // A6. Explicit cross-wallet conflict veto: WeChat vs Alipay are distinct wallets UNLESS one side
        // is a WeChat 「服务通知」 bank-card alert (reporting a bank card used inside Alipay) or exact card+balance proof matches!
        if (!exactCardAndBalanceMatch &&
            setOf(existing.platform, candidate.platform) == setOf(PaymentPlatform.WECHAT, PaymentPlatform.ALIPAY) &&
            !isWeChatServiceBankAlert(existing) &&
            !isWeChatServiceBankAlert(candidate)
        ) {
            return false
        }

        val timeDelta = abs(existing.occurredAtMillis - candidate.occurredAtMillis)
        val involvesBillImport = CaptureSource.BILL_IMPORT in existing.sources ||
            candidate.captureSource == CaptureSource.BILL_IMPORT
        val existingHasServiceCard = OriginChannels.WECHAT_SERVICE_CARD in existing.originChannels
        val candidateIsServiceCard = candidateChannel == OriginChannels.WECHAT_SERVICE_CARD
        val isOneSidedServiceCard = candidateIsServiceCard xor existingHasServiceCard

        val effectiveMaxWindow = when {
            exactCardAndBalanceMatch -> maxOf(windowMillis, EXACT_BANK_PROOF_WINDOW_MILLIS)
            isReconciliation || involvesBillImport -> maxOf(windowMillis, BILL_RECONCILE_WINDOW_MILLIS)
            isOneSidedServiceCard -> maxOf(windowMillis, SERVICE_CARD_EXACT_RECONCILE_WINDOW_MILLIS)
            else -> windowMillis
        }
        if (timeDelta > effectiveMaxWindow) return false

        val involvesOcr = candidate.captureSource == CaptureSource.OCR || CaptureSource.OCR in existing.sources
        val involvesBankOrCardRail = candidateKind == ChannelKind.BANK_CHANNEL ||
            candidateKind == ChannelKind.CARD_RAIL ||
            ChannelKind.BANK_CHANNEL in existingKinds ||
            ChannelKind.CARD_RAIL in existingKinds

        // ========== STEP B: RECONCILIATION / BILL IMPORT ==========

        if (isReconciliation) {
            return arePlatformsCompatibleForReconciliation(existing, candidate, existingKinds, candidateKind) &&
                isSameOrGenericMerchant(existing.merchant, candidate.merchant, allowOcrFuzzy = involvesOcr)
        }

        if (involvesBillImport) {
            return arePlatformsCompatibleForReconciliation(existing, candidate, existingKinds, candidateKind) &&
                (isSameOrGenericMerchant(existing.merchant, candidate.merchant, allowOcrFuzzy = involvesOcr) || involvesBankOrCardRail)
        }

        // ========== STEP C: MATHEMATICAL PROOF — EXACT SAME CARD + POST-TX BALANCE ==========
        // Two non-zero transactions of the same direction on the same card CANNOT yield the exact same remaining balance.
        if (exactCardAndBalanceMatch && timeDelta <= maxOf(windowMillis, EXACT_BANK_PROOF_WINDOW_MILLIS)) {
            return true
        }

        // ========== STEP D: EXPLICIT SAME-ORIGIN-CHANNEL REPEAT GUARD ==========
        // MUST run BEFORE service-card and cross-layer rules: once a record has ALREADY observed this exact
        // app/channel (e.g. wallet_ocr:com.tencent.mm or bank_notif:cmb.pb), a second event from that SAME
        // channel > 6s later is a genuinely new transaction (except bank dual-push enrichment or bill-detail tradeNo enrich)!
        val hasExplicitOrigin = candidateChannel.isNotEmpty() && existing.originChannels.isNotEmpty()
        if (hasExplicitOrigin && candidateChannel in existing.originChannels) {
            val isBankPushEnrichment = (candidateKind == ChannelKind.BANK_CHANNEL || candidateKind == ChannelKind.CARD_RAIL) &&
                existing.balanceAfterCents == null &&
                candidate.balanceAfterCents != null &&
                !existing.cardTail.isNullOrBlank() &&
                existing.cardTail.trim() == candidate.cardTail?.trim() &&
                timeDelta <= minOf(windowMillis, SAME_CHANNEL_BANK_ENRICH_WINDOW_MILLIS)
            if (isBankPushEnrichment) return true

            val isSameTimestampTradeNoEnrich = existing.tradeNo.isNullOrBlank() &&
                !candidate.tradeNo.isNullOrBlank() &&
                timeDelta <= SAME_CHANNEL_RESEND_WINDOW_MILLIS
            if (isSameTimestampTradeNoEnrich) return true

            return timeDelta <= SAME_CHANNEL_RESEND_WINDOW_MILLIS &&
                (isSameOrGenericMerchant(existing.merchant, candidate.merchant, allowOcrFuzzy = involvesOcr) ||
                    candidateKind == ChannelKind.BANK_CHANNEL ||
                    candidateKind == ChannelKind.CARD_RAIL)
        }

        // ========== STEP D2: WECHAT SERVICE CARD RECONCILIATION ==========
        // WeChat 「微信支付 / 微信收款助手」 service chat cards use 5-minute chat time dividers (up to 20 min fresh).
        // Only reconcile when the incoming candidate IS a service card and existing hasn't seen one yet,
        // OR when existing came SOLELY from a service card and a live capture arrives shortly after!
        val canReconcileServiceCard = (candidateIsServiceCard && !existingHasServiceCard) ||
            (existingHasServiceCard && existing.originChannels == setOf(OriginChannels.WECHAT_SERVICE_CARD))
        if (canReconcileServiceCard) {
            val compatibleWithWeChat = existing.platform == PaymentPlatform.WECHAT ||
                candidate.platform == PaymentPlatform.WECHAT ||
                involvesBankOrCardRail ||
                ChannelKind.MERCHANT_APP in existingKinds
            if (compatibleWithWeChat) {
                val sameOrGenericMerchant = isSameOrGenericMerchant(existing.merchant, candidate.merchant, allowOcrFuzzy = involvesOcr)
                if (sameOrGenericMerchant || involvesBankOrCardRail) {
                    return timeDelta <= maxOf(windowMillis, SERVICE_CARD_EXACT_RECONCILE_WINDOW_MILLIS)
                }
                // Brand name ("肯德基") vs corporate legal name ("百胜餐饮(广东)有限公司") or MerchantApp within 6 minutes
                val corporateOrMerchantAlias = ChannelKind.MERCHANT_APP in existingKinds ||
                    hasCorporateEntityMarker(existing.merchant) ||
                    hasCorporateEntityMarker(candidate.merchant) ||
                    timeDelta <= CROSS_PLATFORM_MERCHANT_WINDOW_MILLIS
                if (corporateOrMerchantAlias &&
                    candidate.type != TransactionType.REFUND &&
                    existing.type != TransactionType.REFUND &&
                    timeDelta <= maxOf(windowMillis, SERVICE_CARD_RECONCILE_WINDOW_MILLIS)
                ) {
                    return true
                }
            }
        }

        // ========== STEP E: SAME-PLATFORM SCREEN-TO-SCREEN (Accessibility <-> OCR <-> Chat) ==========
        // Keep strict 6s window for WeChat REFUNDs (preserving rapid-fire distinct refunds 8-30s apart)
        // and same/legacy screen channels, while allowing distinct non-refund screen sub-channels
        // (e.g. wallet_ocr <-> wallet_screen bill detail, or wallet_ocr <-> wallet_chat after lingering 8s).
        val isScreenSource = candidate.captureSource == CaptureSource.ACCESSIBILITY ||
            candidate.captureSource == CaptureSource.OCR
        val existingHasScreenSource = CaptureSource.ACCESSIBILITY in existing.sources ||
            CaptureSource.OCR in existing.sources
        if (isScreenSource &&
            existingHasScreenSource &&
            existing.platform == candidate.platform &&
            candidateKind != ChannelKind.BANK_CHANNEL &&
            candidateKind != ChannelKind.CARD_RAIL
        ) {
            val isWeChatRefund = candidate.platform == PaymentPlatform.WECHAT &&
                (candidate.type == TransactionType.REFUND || existing.type == TransactionType.REFUND)
            val isDistinctScreenSubChannel = hasExplicitOrigin && candidateChannel !in existing.originChannels

            if (isWeChatRefund || !isDistinctScreenSubChannel) {
                return timeDelta <= SAME_CHANNEL_RESEND_WINDOW_MILLIS &&
                    isSameOrGenericMerchant(existing.merchant, candidate.merchant, allowOcrFuzzy = involvesOcr)
            }

            if (timeDelta <= minOf(windowMillis, CROSS_SUBCHANNEL_SCREEN_WINDOW_MILLIS)) {
                if (isSameOrGenericMerchant(existing.merchant, candidate.merchant, allowOcrFuzzy = involvesOcr)) {
                    return true
                }
                val isOcrVsDetailScreen = (candidateChannel.startsWith(OriginChannels.PREFIX_WALLET_OCR) &&
                    existing.originChannels.any { it.startsWith(OriginChannels.PREFIX_WALLET_SCREEN) }) ||
                    (candidateChannel.startsWith(OriginChannels.PREFIX_WALLET_SCREEN) &&
                        existing.originChannels.any { it.startsWith(OriginChannels.PREFIX_WALLET_OCR) })
                if (isOcrVsDetailScreen) {
                    return true
                }
            }
            return false
        }

        // ========== STEP F: CROSS-LAYER / MULTI-PLATFORM PAYMENT CHAIN CORRELATION ==========
        // Single payment flows across: MerchantApp (Meituan/JD/PDD) -> Wallet (WeChat/Alipay) -> CardRail (UnionPay) -> Bank (BankApp/SMS)

        // F1. Incoming Bank App Push / Bank SMS / SMS App Notification / WeChat 服务通知 bank alert / UnionPay Push:
        // Matches any compatible Wallet, MerchantApp, CardRail, or OTHER Bank channel for the same payment!
        if (candidateKind == ChannelKind.BANK_CHANNEL || candidateKind == ChannelKind.CARD_RAIL) {
            return timeDelta <= minOf(windowMillis, CROSS_PLATFORM_BANK_WINDOW_MILLIS)
        }

        // F2. Existing record observed Bank / CardRail so far, and now the Wallet or MerchantApp arrives:
        if (ChannelKind.BANK_CHANNEL in existingKinds || ChannelKind.CARD_RAIL in existingKinds) {
            val missingCandidateLayer = when (candidateKind) {
                ChannelKind.WALLET -> ChannelKind.WALLET !in existingKinds
                ChannelKind.MERCHANT_APP -> ChannelKind.MERCHANT_APP !in existingKinds
                else -> false
            }
            if (missingCandidateLayer) {
                return timeDelta <= minOf(windowMillis, CROSS_PLATFORM_BANK_WINDOW_MILLIS)
            }
        }

        // F3. Wallet (WeChat / Alipay) <-> Merchant / Commerce App (Meituan / JD / PDD):
        // Note: Merchant names frequently differ across apps ("肯德基" vs "美团点评" vs "上海寻梦信息技术有限公司"),
        // so do NOT require merchant substring overlap across Wallet <-> MerchantApp!
        if (candidateKind == ChannelKind.WALLET &&
            ChannelKind.MERCHANT_APP in existingKinds &&
            ChannelKind.WALLET !in existingKinds
        ) {
            return timeDelta <= minOf(windowMillis, CROSS_PLATFORM_MERCHANT_WINDOW_MILLIS)
        }
        if (candidateKind == ChannelKind.MERCHANT_APP &&
            ChannelKind.WALLET in existingKinds &&
            ChannelKind.MERCHANT_APP !in existingKinds
        ) {
            return timeDelta <= minOf(windowMillis, CROSS_PLATFORM_MERCHANT_WINDOW_MILLIS)
        }

        // ========== STEP G: SAME-PLATFORM CROSS-CHANNEL (Screen <-> Push, 微信支付 <-> 服务通知 <-> 微信收款助手, Toast <-> Notif) ==========
        val isCrossSourceOrSubChannel = candidate.captureSource !in existing.sources ||
            (hasExplicitOrigin && candidateChannel !in existing.originChannels)
        if (existing.platform == candidate.platform && isCrossSourceOrSubChannel) {
            val samePlatformWindow = if (candidate.platform == PaymentPlatform.WECHAT &&
                candidate.type == TransactionType.REFUND &&
                !hasBankAccountInfo(existing, candidate)
            ) {
                WALLET_REFUND_NOTIF_SCREEN_WINDOW_MILLIS
            } else {
                WALLET_NOTIF_SCREEN_WINDOW_MILLIS
            }
            if (timeDelta <= minOf(windowMillis, samePlatformWindow)) {
                if (isSameOrGenericMerchant(existing.merchant, candidate.merchant, allowOcrFuzzy = involvesOcr)) {
                    return true
                }
                // Distinct sub-channel or source on the same app (e.g. OCR "肯德基" <-> 微信支付 "百胜餐饮(广东)有限公司"
                // <-> 小程序服务通知 "肯德基") for the exact same amount and non-refund direction within 45s!
                if (candidate.type != TransactionType.REFUND &&
                    existing.type != TransactionType.REFUND &&
                    timeDelta <= minOf(windowMillis, SAME_PLATFORM_CROSS_CHANNEL_ALIAS_WINDOW_MILLIS)
                ) {
                    return true
                }
            }
            return false
        }

        // ========== STEP H: LEGACY SAME-SOURCE TIGHT RESEND FALLBACK ==========
        if (timeDelta <= SAME_CHANNEL_RESEND_WINDOW_MILLIS &&
            existing.platform == candidate.platform &&
            isSameOrGenericMerchant(existing.merchant, candidate.merchant, allowOcrFuzzy = involvesOcr)
        ) {
            return true
        }

        return false
    }

    private fun classifyCandidateKind(candidate: ParsedTransaction): ChannelKind {
        if (candidate.captureSource == CaptureSource.BILL_IMPORT) return ChannelKind.BILL_IMPORT
        val ch = candidate.originChannel.trim()
        if (OriginChannels.isBankChannel(ch)) return ChannelKind.BANK_CHANNEL
        if (isWeChatServiceBankAlert(candidate)) return ChannelKind.BANK_CHANNEL
        if (OriginChannels.isCardRailChannel(ch)) return ChannelKind.CARD_RAIL
        if (OriginChannels.isMerchantAppChannel(ch)) return ChannelKind.MERCHANT_APP
        if (candidate.captureSource == CaptureSource.BANK_SMS || candidate.platform == PaymentPlatform.BANK_CARD) {
            return ChannelKind.BANK_CHANNEL
        }
        if (candidate.platform == PaymentPlatform.UNIONPAY) return ChannelKind.CARD_RAIL
        if (candidate.platform == PaymentPlatform.MEITUAN ||
            candidate.platform == PaymentPlatform.JD_PAY ||
            candidate.platform == PaymentPlatform.OTHER
        ) {
            return ChannelKind.MERCHANT_APP
        }
        if (OriginChannels.isWalletChannel(ch)) return ChannelKind.WALLET
        // Fallback for callers/tests without explicit originChannel: detect Bank SMS/Push notifications
        // whose platform was set to WECHAT/ALIPAY by BankSmsParser ("财付通" / "支付宝")
        if (candidate.captureSource == CaptureSource.NOTIFICATION &&
            isInferredBankPayload(candidate.merchant, candidate.accountHint, candidate.cardTail, candidate.balanceAfterCents)
        ) {
            return ChannelKind.BANK_CHANNEL
        }
        return ChannelKind.WALLET
    }

    private fun classifyExistingKinds(existing: ExistingRecordSnapshot): Set<ChannelKind> {
        val kinds = HashSet<ChannelKind>()
        if (CaptureSource.BILL_IMPORT in existing.sources) kinds.add(ChannelKind.BILL_IMPORT)
        if (CaptureSource.BANK_SMS in existing.sources) kinds.add(ChannelKind.BANK_CHANNEL)

        if (existing.originChannels.isNotEmpty()) {
            val hasBankInfo = isBankAccountName(existing.accountHint) || !existing.cardTail.isNullOrBlank()
            for (ch in existing.originChannels) {
                when {
                    OriginChannels.isBankChannel(ch) -> kinds.add(ChannelKind.BANK_CHANNEL)
                    ch.endsWith(":service_notice") && hasBankInfo -> kinds.add(ChannelKind.BANK_CHANNEL)
                    OriginChannels.isCardRailChannel(ch) -> kinds.add(ChannelKind.CARD_RAIL)
                    OriginChannels.isMerchantAppChannel(ch) -> kinds.add(ChannelKind.MERCHANT_APP)
                    OriginChannels.isWalletChannel(ch) -> kinds.add(ChannelKind.WALLET)
                    OriginChannels.isToastOrAnnounceChannel(ch) -> kinds.add(kindFromPlatform(existing.platform))
                }
            }
            if (kinds.isNotEmpty()) return kinds
        }

        // Legacy / test snapshot without explicit originChannels
        when (existing.platform) {
            PaymentPlatform.BANK_CARD -> kinds.add(ChannelKind.BANK_CHANNEL)
            PaymentPlatform.UNIONPAY -> kinds.add(ChannelKind.CARD_RAIL)
            PaymentPlatform.MEITUAN, PaymentPlatform.JD_PAY, PaymentPlatform.OTHER -> kinds.add(ChannelKind.MERCHANT_APP)
            PaymentPlatform.WECHAT, PaymentPlatform.ALIPAY -> {
                if (CaptureSource.ACCESSIBILITY in existing.sources || CaptureSource.OCR in existing.sources) {
                    kinds.add(ChannelKind.WALLET)
                }
                if (CaptureSource.NOTIFICATION in existing.sources) {
                    if (isInferredBankPayload(existing.merchant, existing.accountHint, existing.cardTail, existing.balanceAfterCents)) {
                        kinds.add(ChannelKind.BANK_CHANNEL)
                    } else {
                        kinds.add(ChannelKind.WALLET)
                    }
                }
                if (kinds.isEmpty()) kinds.add(ChannelKind.WALLET)
            }
        }
        return kinds
    }

    private fun kindFromPlatform(platform: PaymentPlatform): ChannelKind = when (platform) {
        PaymentPlatform.BANK_CARD -> ChannelKind.BANK_CHANNEL
        PaymentPlatform.UNIONPAY -> ChannelKind.CARD_RAIL
        PaymentPlatform.MEITUAN, PaymentPlatform.JD_PAY, PaymentPlatform.OTHER -> ChannelKind.MERCHANT_APP
        PaymentPlatform.WECHAT, PaymentPlatform.ALIPAY -> ChannelKind.WALLET
    }

    private fun isInferredBankPayload(
        merchant: String,
        accountHint: String,
        cardTail: String?,
        balanceAfterCents: Long?
    ): Boolean {
        val isBankAccount = isBankAccountName(accountHint) || !cardTail.isNullOrBlank()
        if (!isBankAccount) return false
        return balanceAfterCents != null || isGenericMerchantName(merchant)
    }

    private fun isBankAccountName(accountHint: String): Boolean {
        return accountHint.contains("银行") ||
            accountHint.contains("储蓄卡") ||
            accountHint.contains("信用卡") ||
            accountHint.contains("借记卡")
    }

    private fun hasCorporateEntityMarker(merchant: String): Boolean {
        val m = merchant.trim()
        return m.contains("有限公司") ||
            m.contains("公司") ||
            m.contains("集团") ||
            m.contains("科技") ||
            m.contains("商贸") ||
            m.contains("实业") ||
            m.contains("餐饮") ||
            m.contains("信息技术") ||
            m.contains("经营部") ||
            m.contains("中心") ||
            m.contains("点评") ||
            m.contains("三快") ||
            m.contains("拉扎斯") ||
            m.contains("寻梦") ||
            m.contains("网银在线")
    }

    private fun isWeChatServiceBankAlert(existing: ExistingRecordSnapshot): Boolean {
        if (existing.platform != PaymentPlatform.WECHAT) return false
        val hasServiceNotice = existing.originChannels.any { it.endsWith(":service_notice") }
        val hasDirectWallet = existing.originChannels.any {
            OriginChannels.isWalletChannel(it) && !it.endsWith(":service_notice")
        }
        if (hasDirectWallet) return false
        if (hasServiceNotice && (isBankAccountName(existing.accountHint) || !existing.cardTail.isNullOrBlank())) {
            return true
        }
        return existing.originChannels.isEmpty() &&
            CaptureSource.NOTIFICATION in existing.sources &&
            CaptureSource.ACCESSIBILITY !in existing.sources &&
            CaptureSource.OCR !in existing.sources &&
            isBankAccountName(existing.accountHint) &&
            isGenericMerchantName(existing.merchant) &&
            !existing.merchant.contains("财付通")
    }

    private fun isWeChatServiceBankAlert(candidate: ParsedTransaction): Boolean {
        val isServiceNotice = candidate.originChannel.endsWith(":service_notice")
        if (isServiceNotice && (isBankAccountName(candidate.accountHint) || !candidate.cardTail.isNullOrBlank())) {
            return true
        }
        return candidate.originChannel.isBlank() &&
            candidate.platform == PaymentPlatform.WECHAT &&
            candidate.captureSource == CaptureSource.NOTIFICATION &&
            isBankAccountName(candidate.accountHint) &&
            isGenericMerchantName(candidate.merchant) &&
            !candidate.merchant.contains("财付通")
    }

    private fun hasBankAccountInfo(existing: ExistingRecordSnapshot, candidate: ParsedTransaction): Boolean {
        return !existing.cardTail.isNullOrBlank() ||
            !candidate.cardTail.isNullOrBlank() ||
            isBankAccountName(existing.accountHint) ||
            isBankAccountName(candidate.accountHint)
    }

    private fun areTypesCompatible(
        existing: ExistingRecordSnapshot,
        candidate: ParsedTransaction,
        existingKinds: Set<ChannelKind>,
        candidateKind: ChannelKind
    ): Boolean {
        if (existing.type == candidate.type) return true
        val pair = setOf(existing.type, candidate.type)
        // Bank SMS / Bank Push frequently reports a WeChat/Alipay refund as INCOME
        if (pair == setOf(TransactionType.REFUND, TransactionType.INCOME)) return true

        // Wallet internal TRANSFER (零钱提现 / 零钱充值 / 信用卡还款) vs Bank SMS/Push reporting INCOME or EXPENSE
        if (TransactionType.TRANSFER in pair &&
            (TransactionType.INCOME in pair || TransactionType.EXPENSE in pair)
        ) {
            val oneIsBankOrRail = candidateKind == ChannelKind.BANK_CHANNEL ||
                candidateKind == ChannelKind.CARD_RAIL ||
                ChannelKind.BANK_CHANNEL in existingKinds ||
                ChannelKind.CARD_RAIL in existingKinds
            val oneIsWalletOrInternalTransfer = existing.platform in setOf(PaymentPlatform.WECHAT, PaymentPlatform.ALIPAY) ||
                candidate.platform in setOf(PaymentPlatform.WECHAT, PaymentPlatform.ALIPAY) ||
                isTransferRelatedMerchant(existing.merchant) ||
                isTransferRelatedMerchant(candidate.merchant)
            val isDifferentChannel = existing.platform != candidate.platform ||
                candidate.captureSource !in existing.sources ||
                (candidate.originChannel.isNotBlank() && candidate.originChannel !in existing.originChannels)
            return oneIsBankOrRail && oneIsWalletOrInternalTransfer && isDifferentChannel
        }
        return false
    }

    private fun isTransferRelatedMerchant(merchant: String): Boolean {
        return merchant.contains("提现") ||
            merchant.contains("充值") ||
            merchant.contains("还款") ||
            merchant.contains("划转") ||
            merchant.contains("零钱通") ||
            merchant.contains("余额宝")
    }

    private fun arePlatformsCompatibleForReconciliation(
        existing: ExistingRecordSnapshot,
        candidate: ParsedTransaction,
        existingKinds: Set<ChannelKind>,
        candidateKind: ChannelKind
    ): Boolean {
        if (existing.platform == candidate.platform) return true
        val involvesBankOrRail = candidateKind == ChannelKind.BANK_CHANNEL ||
            candidateKind == ChannelKind.CARD_RAIL ||
            ChannelKind.BANK_CHANNEL in existingKinds ||
            ChannelKind.CARD_RAIL in existingKinds
        if (involvesBankOrRail) return true
        val oneWalletOneMerchant = (candidateKind == ChannelKind.WALLET && ChannelKind.MERCHANT_APP in existingKinds) ||
            (candidateKind == ChannelKind.MERCHANT_APP && ChannelKind.WALLET in existingKinds) ||
            (candidateKind == ChannelKind.BILL_IMPORT && (ChannelKind.MERCHANT_APP in existingKinds || ChannelKind.BANK_CHANNEL in existingKinds || ChannelKind.CARD_RAIL in existingKinds))
        return oneWalletOneMerchant
    }

    fun isSameOrGenericMerchant(m1: String, m2: String, allowOcrFuzzy: Boolean = false): Boolean {
        val a = m1.trim()
        val b = m2.trim()
        if (a.isEmpty() || b.isEmpty()) return true
        if (a.equals(b, ignoreCase = true)) return true
        if (isGenericMerchantName(a) || isGenericMerchantName(b)) return true
        if (a.contains(b, ignoreCase = true) || b.contains(a, ignoreCase = true)) return true

        val coreA = normalizeMerchantCore(a)
        val coreB = normalizeMerchantCore(b)
        if (coreA.length >= 2 && coreB.length >= 2) {
            if (coreA.equals(coreB, ignoreCase = true) ||
                coreA.contains(coreB, ignoreCase = true) ||
                coreB.contains(coreA, ignoreCase = true)
            ) {
                return true
            }
        }

        if (allowOcrFuzzy && WeChatPaymentEnricher.isLikelyOcrNameTypo(a, b)) {
            return true
        }
        return false
    }

    fun isGenericMerchantName(name: String): Boolean {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return true
        return trimmed in genericMerchants ||
            trimmed.endsWith("消费") ||
            trimmed.endsWith("入账") ||
            trimmed.endsWith("退款") ||
            trimmed.endsWith("提醒") ||
            trimmed.endsWith("通知") ||
            trimmed.endsWith("银行") ||
            trimmed.endsWith("储蓄卡") ||
            trimmed.endsWith("信用卡") ||
            trimmed.endsWith("借记卡") ||
            trimmed.endsWith("银行卡") ||
            trimmed.endsWith("快捷支付") ||
            trimmed.endsWith("支付凭证") ||
            trimmed.endsWith("转账/还款") ||
            ((trimmed.contains("银行") || trimmed.contains("储蓄卡") || trimmed.contains("信用卡") || trimmed.contains("借记卡")) &&
                (trimmed.contains("尾号") || cardTail4Regex.containsMatchIn(trimmed)))
    }

    private fun normalizeMerchantCore(name: String): String {
        return name.trim()
            .replace(branchSuffixRegex, "")
            .replace(corpSuffixRegex, "")
            .trim()
    }

    private fun buildMergeOrIgnore(
        existing: ExistingRecordSnapshot,
        candidate: ParsedTransaction,
        reason: String
    ): DeduplicationDecision {
        val mergedMerchant = chooseBetterMerchant(existing, candidate)
        val mergedAccount = chooseBetterAccount(existing.accountHint, candidate.accountHint)
        val mergedTradeNo = existing.tradeNo?.takeIf { it.isNotBlank() } ?: candidate.tradeNo?.takeIf { it.isNotBlank() }
        val mergedCardTail = existing.cardTail?.takeIf { it.isNotBlank() } ?: candidate.cardTail?.takeIf { it.isNotBlank() }
        val mergedBalance = existing.balanceAfterCents ?: candidate.balanceAfterCents
        val mergedPlatform = chooseBetterPlatform(existing, candidate)
        val mergedType = chooseBetterType(existing.type, candidate.type)
        val mergedLegs = if (mergedType == TransactionType.TRANSFER) {
            val existingLegs = TransferLegs.of(
                type = existing.type,
                accountName = existing.accountHint,
                transferFrom = existing.transferFromAccount,
                transferTo = existing.transferToAccount
            )
            val incomingLegs = TransferLegs.of(candidate)
            TransferLegs.merge(existingLegs, incomingLegs)
        } else {
            TransferLegs()
        }
        val addsNewSource = candidate.captureSource !in existing.sources
        val cleanChannel = candidate.originChannel.trim()
        val addsNewChannel = cleanChannel.isNotEmpty() && cleanChannel !in existing.originChannels

        val hasEnrichment = mergedMerchant != existing.merchant ||
            mergedAccount != existing.accountHint ||
            mergedTradeNo != existing.tradeNo ||
            mergedCardTail != existing.cardTail ||
            mergedBalance != existing.balanceAfterCents ||
            mergedPlatform != existing.platform ||
            mergedType != existing.type ||
            mergedLegs.from != existing.transferFromAccount ||
            mergedLegs.to != existing.transferToAccount ||
            addsNewSource ||
            addsNewChannel

        return if (hasEnrichment) {
            DeduplicationDecision.MergeWithExisting(
                existingId = existing.id,
                mergedMerchant = mergedMerchant,
                mergedAccountHint = mergedAccount,
                mergedTradeNo = mergedTradeNo,
                mergedCardTail = mergedCardTail,
                mergedBalanceAfterCents = mergedBalance,
                addedSource = candidate.captureSource,
                reason = reason,
                mergedPlatform = mergedPlatform.takeIf { it != existing.platform },
                mergedType = mergedType.takeIf { it != existing.type },
                addedOriginChannel = cleanChannel,
                mergedTransferFromAccount = mergedLegs.from,
                mergedTransferToAccount = mergedLegs.to
            )
        } else {
            DeduplicationDecision.IgnoreDuplicate(existingId = existing.id, reason = reason)
        }
    }

    private fun chooseBetterMerchant(existing: ExistingRecordSnapshot, candidate: ParsedTransaction): String {
        val existingName = existing.merchant
        val incomingName = candidate.merchant
        val existingGeneric = isGenericMerchantName(existingName)
        val incomingGeneric = isGenericMerchantName(incomingName)
        if (existingGeneric && !incomingGeneric) return incomingName
        if (!existingGeneric && incomingGeneric) return existingName
        // Prefer exact non-OCR text when existing came solely from OCR and incoming matches as a 1-2 char typo fix
        if (existing.sources == setOf(CaptureSource.OCR) &&
            candidate.captureSource != CaptureSource.OCR &&
            WeChatPaymentEnricher.isLikelyOcrNameTypo(existingName, incomingName)
        ) {
            return incomingName
        }
        return when {
            incomingName.length > existingName.length && existingGeneric -> incomingName
            else -> existingName
        }
    }

    private fun chooseBetterPlatform(existing: ExistingRecordSnapshot, candidate: ParsedTransaction): PaymentPlatform {
        if (existing.platform == candidate.platform) return existing.platform
        val existingScore = if (isWeChatServiceBankAlert(existing)) {
            platformPriority(PaymentPlatform.BANK_CARD)
        } else {
            platformPriority(existing.platform)
        }
        val incomingScore = if (isWeChatServiceBankAlert(candidate)) {
            platformPriority(PaymentPlatform.BANK_CARD)
        } else {
            platformPriority(candidate.platform)
        }
        return if (incomingScore > existingScore) candidate.platform else existing.platform
    }

    private fun platformPriority(platform: PaymentPlatform): Int = when (platform) {
        PaymentPlatform.WECHAT, PaymentPlatform.ALIPAY -> 5
        PaymentPlatform.MEITUAN, PaymentPlatform.JD_PAY -> 4
        PaymentPlatform.UNIONPAY -> 3
        PaymentPlatform.BANK_CARD -> 2
        PaymentPlatform.OTHER -> 1
    }

    private fun chooseBetterType(existing: TransactionType, incoming: TransactionType): TransactionType {
        if (existing == incoming) return existing
        if (existing == TransactionType.INCOME && incoming == TransactionType.REFUND) return TransactionType.REFUND
        if (incoming == TransactionType.TRANSFER &&
            (existing == TransactionType.INCOME || existing == TransactionType.EXPENSE)
        ) {
            return TransactionType.TRANSFER
        }
        return existing
    }

    private fun chooseBetterAccount(existing: String, incoming: String): String {
        val existingHasCardTail = cardTail4Regex.containsMatchIn(existing)
        val incomingHasCardTail = cardTail4Regex.containsMatchIn(incoming)
        if (!existingHasCardTail && incomingHasCardTail) return incoming
        if (existingHasCardTail && !incomingHasCardTail) return existing
        if (existingHasCardTail && incomingHasCardTail) {
            val existingHasCardType = existing.contains("储蓄卡") || existing.contains("信用卡") || existing.contains("借记卡")
            val incomingHasCardType = incoming.contains("储蓄卡") || incoming.contains("信用卡") || incoming.contains("借记卡")
            if (!existingHasCardType && incomingHasCardType) return incoming
            return existing
        }

        val existingIsBank = isBankAccountName(existing)
        val incomingIsBank = isBankAccountName(incoming)
        if (!existingIsBank && incomingIsBank && existing in defaultWalletAccounts) return incoming
        if (existingIsBank && !incomingIsBank && incoming in defaultWalletAccounts) return existing

        val existingGeneric = existing in genericAccounts
        val incomingGeneric = incoming in genericAccounts
        return when {
            existingGeneric && !incomingGeneric -> incoming
            else -> existing
        }
    }
}
