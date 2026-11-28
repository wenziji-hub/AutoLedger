package com.moneyremember.engine

import com.moneyremember.engine.dedup.TransactionDeduplicator
import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.CategoryRule
import com.moneyremember.engine.model.DeduplicationDecision
import com.moneyremember.engine.model.ExistingRecordSnapshot
import com.moneyremember.engine.model.ParsedTransaction
import com.moneyremember.engine.model.RawAccessibilityEvent
import com.moneyremember.engine.model.RawNotificationEvent
import com.moneyremember.engine.model.RawSmsEvent
import com.moneyremember.engine.parser.AccessibilityScreenParser
import com.moneyremember.engine.parser.AlipayNotificationParser
import com.moneyremember.engine.parser.BankSmsParser
import com.moneyremember.engine.parser.GenericPaymentNotificationParser
import com.moneyremember.engine.parser.WeChatNotificationParser
import com.moneyremember.engine.rules.AutoCategorizer

class CaptureEngine {

    fun parseNotification(
        event: RawNotificationEvent,
        customRules: List<CategoryRule> = emptyList()
    ): ParsedTransaction? {
        val parsed = when (event.packageName) {
            WeChatNotificationParser.PACKAGE_WECHAT -> WeChatNotificationParser.parse(event)
            AlipayNotificationParser.PACKAGE_ALIPAY -> AlipayNotificationParser.parse(event)
            else -> GenericPaymentNotificationParser.parse(event)
        } ?: return null

        return parsed.copy(category = AutoCategorizer.categorize(parsed, customRules))
    }

    fun parseAccessibility(
        event: RawAccessibilityEvent,
        customRules: List<CategoryRule> = emptyList(),
        captureSource: CaptureSource = CaptureSource.ACCESSIBILITY,
        allowHistoricalReentry: Boolean = false
    ): ParsedTransaction? {
        val parsed = AccessibilityScreenParser.parse(
            event = event,
            captureSource = captureSource,
            allowHistoricalReentry = allowHistoricalReentry
        ) ?: return null
        return parsed.copy(category = AutoCategorizer.categorize(parsed, customRules))
    }

    fun parseBankSms(
        event: RawSmsEvent,
        customRules: List<CategoryRule> = emptyList()
    ): ParsedTransaction? {
        val parsed = BankSmsParser.parse(event) ?: return null
        return parsed.copy(category = AutoCategorizer.categorize(parsed, customRules))
    }

    fun evaluateDeduplication(
        candidate: ParsedTransaction,
        recentSnapshots: List<ExistingRecordSnapshot>
    ): DeduplicationDecision {
        return TransactionDeduplicator.evaluate(candidate, recentSnapshots)
    }
}
