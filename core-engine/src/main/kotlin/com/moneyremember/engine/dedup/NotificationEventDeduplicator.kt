package com.moneyremember.engine.dedup

import com.moneyremember.engine.model.RawNotificationEvent
import kotlin.math.abs

data class MessagingNotificationLine(
    val sender: String,
    val text: String,
    val timestampMillis: Long = 0L
)

data class IncomingNotificationPacket(
    val packageName: String,
    val notificationKey: String,
    val groupKey: String = "",
    val isGroupSummary: Boolean = false,
    val postTimeMillis: Long,
    val whenMillis: Long = 0L,
    val title: String,
    val primaryText: String = "",
    val secondaryText: String = "",
    val subText: String = "",
    val tickerText: String = "",
    val inboxLines: List<String> = emptyList(),
    val messagingLines: List<MessagingNotificationLine> = emptyList(),
    val isEphemeralBanner: Boolean = false,
    val postTimeIsSynthetic: Boolean = false
)

/**
 * Notification-layer anti-replay & group-summary deduplicator.
 *
 * Eliminates OS-level notification amplification BEFORE events ever reach parsers or SQLite:
 * 1. Stale status-bar replay on NotificationListener reconnect (`postTime` > 10 min old).
 * 2. Identical re-posts / icon/badge/Dynamic-Island refreshes of the same `sbn.key`.
 * 3. `MessagingStyle` (`EXTRA_MESSAGES`) & `InboxStyle` (`EXTRA_TEXT_LINES`) history replay —
 *    diffs against previously delivered lines for the same `sbn.key`, filters cold-start backlog
 *    lines after process restarts using per-message timestamps, preserves exact per-message
 *    timestamps, normalizes `[1条]` prefixes, and only resets InboxStyle counts on explicit user
 *    dismissals (never on programmatic `REASON_APP_CANCEL` updates).
 * 4. `FLAG_GROUP_SUMMARY` <-> child notification duplication (including truncated `...` summaries)
 *    AND same-package dual-key push amplification (e.g. MIPush/HMSPush + in-app push).
 * 5. Plain-notification `bigText` / `text` / `tickerText` redundancy stripping and priority ordering
 *    so full `bigText` is always parsed first.
 */
class NotificationEventDeduplicator {

    private data class KeyState(
        val lastFingerprint: String,
        val lastPrimaryText: String,
        val lastWhenMillis: Long,
        val lastPostTimeMillis: Long,
        val updatedAtMillis: Long
    )

    private data class DeliveredLine(
        val packageName: String,
        val notificationKey: String,
        val groupKey: String,
        val isGroupSummary: Boolean,
        val isEphemeralBanner: Boolean,
        val title: String,
        val normalizedText: String,
        val whenMillis: Long,
        val deliveredAtMillis: Long
    )

    private val stateByKey = LinkedHashMap<String, KeyState>()
    private val seenMessagingTokensByKey = LinkedHashMap<String, LinkedHashSet<String>>()
    private val seenInboxCountsByKey = LinkedHashMap<String, Map<String, Int>>()
    private val recentDelivered = ArrayDeque<DeliveredLine>()

    @Synchronized
    fun filterAndExtract(
        packet: IncomingNotificationPacket,
        nowMillis: Long = System.currentTimeMillis()
    ): RawNotificationEvent? {
        pruneExpired(nowMillis)

        // 1. Ignore stale notifications still lingering in the status bar upon service reconnect
        if (packet.postTimeMillis > 0L && (nowMillis - packet.postTimeMillis) > MAX_STALE_POST_AGE_MS) {
            return null
        }

        val effectiveTime = packet.postTimeMillis.takeIf { it > 0L } ?: nowMillis
        val key = packet.notificationKey.ifBlank { "${packet.packageName}|${packet.title}" }
        val cleanTitle = packet.title.trim()
        val cleanPrimary = packet.primaryText.trim()
        val cleanSecondary = packet.secondaryText.trim()
        val cleanTicker = packet.tickerText.trim()
        val cleanInbox = packet.inboxLines.map { it.trim() }.filter { it.isNotEmpty() }
        val cleanMessaging = packet.messagingLines
            .map { MessagingNotificationLine(it.sender.trim(), it.text.trim(), it.timestampMillis) }
            .filter { it.text.isNotEmpty() }

        // When postTime came from Accessibility (no StatusBarNotification.postTime), guard against
        // stale OS-replayed non-bundled Notifications using Notification.when!
        if (packet.postTimeIsSynthetic &&
            cleanMessaging.isEmpty() &&
            cleanInbox.isEmpty() &&
            packet.whenMillis > 0L &&
            (nowMillis - packet.whenMillis) > MAX_STALE_POST_AGE_MS
        ) {
            return null
        }

        val fingerprint = buildFingerprint(cleanTitle, cleanPrimary, cleanSecondary, cleanTicker, cleanInbox, cleanMessaging)
        val prevState = stateByKey[key]

        // 2. Drop exact re-post / badge / icon / Island refresh of the same notification key
        if (prevState != null && prevState.lastFingerprint == fingerprint) {
            val sameWhen = packet.whenMillis > 0L && packet.whenMillis == prevState.lastWhenMillis
            val repostWindowMs = if (packet.isEphemeralBanner) EPHEMERAL_BANNER_DEDUP_WINDOW_MS else SAME_KEY_REPOST_WINDOW_MS
            val withinRepostWindow = abs(effectiveTime - prevState.lastPostTimeMillis) <= repostWindowMs
            if (sameWhen || withinRepostWindow) {
                return null
            }
        }

        // 3. Extract ONLY unseen lines from MessagingStyle / InboxStyle / plain body
        val rawUnseenLines = LinkedHashSet<String>()
        val unseenMsgTimestamps = mutableListOf<Long>()
        val hasStructuredHistory = cleanMessaging.isNotEmpty() || cleanInbox.isNotEmpty()

        if (cleanMessaging.isNotEmpty()) {
            val isColdStartForMessaging = key !in seenMessagingTokensByKey
            val seenSet = seenMessagingTokensByKey.getOrPut(key) { LinkedHashSet() }
            val newestMsgTime = cleanMessaging.maxOfOrNull { it.timestampMillis } ?: 0L
            val countByNoTs = HashMap<String, Int>()
            for (msg in cleanMessaging) {
                val formatted = if (msg.sender.isNotEmpty()) "${msg.sender}: ${msg.text}" else msg.text
                val token = if (msg.timestampMillis > 0L) {
                    "T|${msg.timestampMillis}|${msg.sender}|${msg.text}"
                } else {
                    val base = "${msg.sender}|${msg.text}"
                    val occ = (countByNoTs[base] ?: 0) + 1
                    countByNoTs[base] = occ
                    "C|$base|$occ"
                }
                if (seenSet.add(token)) {
                    // On cold-start (e.g. after process restart or listener rebind), ignore older backlog
                    // messages sitting in EXTRA_MESSAGES alongside a newer triggering message!
                    val isColdStartBacklog = isColdStartForMessaging &&
                        cleanMessaging.size > 1 &&
                        msg.timestampMillis > 0L &&
                        newestMsgTime > 0L &&
                        (newestMsgTime - msg.timestampMillis) > MESSAGING_COLD_START_LAG_MS
                    if (!isColdStartBacklog) {
                        rawUnseenLines.add(formatted)
                        if (msg.timestampMillis > 0L) {
                            unseenMsgTimestamps.add(msg.timestampMillis)
                        }
                    }
                }
            }
            while (seenSet.size > MAX_SEEN_MSG_PER_KEY) {
                val first = seenSet.firstOrNull() ?: break
                seenSet.remove(first)
            }
        }

        if (cleanInbox.isNotEmpty()) {
            val prevCounts = seenInboxCountsByKey[key].orEmpty()
            val curCounts = LinkedHashMap<String, Int>()
            for (line in cleanInbox) {
                val normalizedKey = normalizeInboxLineKey(line)
                curCounts[normalizedKey] = (curCounts[normalizedKey] ?: 0) + 1
            }
            val emittedForKey = HashMap<String, Int>()
            for (line in cleanInbox) {
                val normalizedKey = normalizeInboxLineKey(line)
                val prevCount = prevCounts[normalizedKey] ?: 0
                val curCount = curCounts[normalizedKey] ?: 0
                val alreadyEmitted = emittedForKey[normalizedKey] ?: 0
                if (curCount > prevCount && alreadyEmitted < (curCount - prevCount)) {
                    rawUnseenLines.add(line)
                    emittedForKey[normalizedKey] = alreadyEmitted + 1
                }
            }
            seenInboxCountsByKey[key] = curCounts
        }

        if (!hasStructuredHistory) {
            // Add least-specific text first and FULL primaryText (bigText) LAST so parsers scanning
            // lines newest-first (`splitLines.asReversed()`) ALWAYS extract merchant/cardTail from bigText first!
            if (cleanPrimary.isNotEmpty()) {
                if (cleanSecondary.isNotEmpty() && !isTextCoveredBy(cleanSecondary, cleanPrimary)) {
                    rawUnseenLines.add(cleanSecondary)
                }
                if (cleanTicker.isNotEmpty() &&
                    !isTextCoveredBy(cleanTicker, cleanPrimary) &&
                    (cleanSecondary.isEmpty() || !isTextCoveredBy(cleanTicker, cleanSecondary))
                ) {
                    rawUnseenLines.add(cleanTicker)
                }
                rawUnseenLines.add(cleanPrimary)
            } else {
                if (cleanTicker.isNotEmpty() &&
                    (cleanSecondary.isEmpty() || !isTextCoveredBy(cleanTicker, cleanSecondary))
                ) {
                    rawUnseenLines.add(cleanTicker)
                }
                if (cleanSecondary.isNotEmpty()) {
                    rawUnseenLines.add(cleanSecondary)
                }
            }
        } else if (cleanPrimary.isNotEmpty() &&
            cleanPrimary != prevState?.lastPrimaryText &&
            !isGenericBundleCountText(cleanPrimary) &&
            cleanMessaging.none { it.text == cleanPrimary || "${it.sender}: ${it.text}" == cleanPrimary } &&
            cleanInbox.none { normalizeInboxLineKey(it) == normalizeInboxLineKey(cleanPrimary) }
        ) {
            rawUnseenLines.add(cleanPrimary)
        }

        // Always update key state even if all lines were already seen (so subsequent refreshes stay deduped)
        stateByKey[key] = KeyState(
            lastFingerprint = fingerprint,
            lastPrimaryText = cleanPrimary,
            lastWhenMillis = packet.whenMillis,
            lastPostTimeMillis = effectiveTime,
            updatedAtMillis = nowMillis
        )

        if (rawUnseenLines.isEmpty() && cleanTitle.isEmpty()) {
            return null
        }
        if (hasStructuredHistory && rawUnseenLines.isEmpty()) {
            // Structured notification updated with ZERO new lines -> stale replay!
            return null
        }

        val eventTimestamp = unseenMsgTimestamps.maxOrNull()
            ?.takeIf { abs(nowMillis - it) <= MAX_STALE_POST_AGE_MS }
            ?: effectiveTime

        // 4. Deduplicate FLAG_GROUP_SUMMARY <-> child, same-package dual-key pushes, and OEM banner/announcement bursts
        val survivingLines = rawUnseenLines.filterNot { line ->
            isDuplicateAcrossRecentNotification(
                packageName = packet.packageName,
                notificationKey = key,
                groupKey = packet.groupKey,
                isGroupSummary = packet.isGroupSummary,
                isEphemeralBanner = packet.isEphemeralBanner,
                title = cleanTitle,
                rawLine = line,
                whenMillis = packet.whenMillis,
                effectiveTime = eventTimestamp
            )
        }

        if (survivingLines.isEmpty() && rawUnseenLines.isNotEmpty()) {
            return null
        }

        val linesToRecord = if (survivingLines.isNotEmpty()) survivingLines else listOf(cleanTitle)
        for (line in linesToRecord) {
            val norm = normalizeForSummaryCompare(line)
            if (norm.isNotEmpty()) {
                recentDelivered.addLast(
                    DeliveredLine(
                        packageName = packet.packageName,
                        notificationKey = key,
                        groupKey = packet.groupKey,
                        isGroupSummary = packet.isGroupSummary,
                        isEphemeralBanner = packet.isEphemeralBanner,
                        title = cleanTitle,
                        normalizedText = norm,
                        whenMillis = packet.whenMillis,
                        deliveredAtMillis = eventTimestamp
                    )
                )
            }
        }
        while (recentDelivered.size > MAX_RECENT_DELIVERED) {
            recentDelivered.removeFirst()
        }

        val combinedContent = survivingLines.joinToString("\n")
        if (cleanTitle.isEmpty() && combinedContent.isEmpty()) return null

        return RawNotificationEvent(
            packageName = packet.packageName,
            title = cleanTitle,
            content = combinedContent,
            subText = packet.subText.trim(),
            timestampMillis = eventTimestamp
        )
    }

    /**
     * Only clears InboxStyle occurrence counts & key state when the USER explicitly dismissed or tapped
     * the notification. Programmatic `REASON_APP_CANCEL` updates (where WeChat cancels & immediately
     * re-posts the same bundle with old history + 1 new message) must preserve seen counts!
     */
    @Synchronized
    fun onNotificationRemoved(notificationKey: String?, isUserDismissal: Boolean = true) {
        if (!isUserDismissal) return
        val key = notificationKey?.trim().orEmpty()
        if (key.isEmpty()) return
        seenInboxCountsByKey.remove(key)
        stateByKey.remove(key)
    }

    @Synchronized
    fun reset() {
        stateByKey.clear()
        seenMessagingTokensByKey.clear()
        seenInboxCountsByKey.clear()
        recentDelivered.clear()
    }

    private fun isDuplicateAcrossRecentNotification(
        packageName: String,
        notificationKey: String,
        groupKey: String,
        isGroupSummary: Boolean,
        isEphemeralBanner: Boolean,
        title: String,
        rawLine: String,
        whenMillis: Long,
        effectiveTime: Long
    ): Boolean {
        val norm = normalizeForSummaryCompare(rawLine)
        if (norm.length < 4) return false

        return recentDelivered.any { prev ->
            if (prev.packageName != packageName) return@any false
            val delta = abs(effectiveTime - prev.deliveredAtMillis)

            if (prev.isGroupSummary != isGroupSummary && !prev.isEphemeralBanner && !isEphemeralBanner) {
                // Case A: FLAG_GROUP_SUMMARY <-> child notification mirror in either arrival order
                if (delta > GROUP_SUMMARY_DEDUP_WINDOW_MS) return@any false
                val sameGroupOrWhen = (groupKey.isNotBlank() && prev.groupKey == groupKey) ||
                    (whenMillis > 0L && prev.whenMillis == whenMillis) ||
                    delta <= 3_000L
                if (!sameGroupOrWhen) return@any false
                textsEquivalentOrTruncated(prev.normalizedText, norm, prev.title, title)
            } else if (isEphemeralBanner) {
                // Case C: Incoming OEM heads-up / Toast banner / TYPE_ANNOUNCEMENT burst.
                // Deduplicate against BOTH recent real status-bar notifications AND recent banners/announcements
                // (even on the same synthetic key if an unrelated toast intervened between bursts).
                if (delta > EPHEMERAL_BANNER_DEDUP_WINDOW_MS) return@any false
                textsEquivalentOrTruncated(prev.normalizedText, norm, prev.title, title)
            } else {
                // Incoming is a full StatusBarNotification / real Notification.
                // Never let a lower-fidelity ephemeral Toast/announcement suppress a full Notification!
                if (prev.isEphemeralBanner) return@any false
                // Case B: Same-package duplicate delivery across TWO different notification keys
                // (e.g. MIPush/HMSPush + in-app notification, or heads-up vs shade copy)
                if (prev.notificationKey == notificationKey) return@any false
                val sameWhen = whenMillis > 0L && prev.whenMillis == whenMillis && delta <= SAME_KEY_REPOST_WINDOW_MS
                val rapidCrossKey = delta <= SAME_PKG_DUPLICATE_KEY_WINDOW_MS
                if (!sameWhen && !rapidCrossKey) return@any false
                textsEquivalentOrTruncated(prev.normalizedText, norm, prev.title, title)
            }
        }
    }

    private fun pruneExpired(nowMillis: Long) {
        val stateIter = stateByKey.entries.iterator()
        while (stateIter.hasNext()) {
            val entry = stateIter.next()
            if (nowMillis - entry.value.updatedAtMillis > KEY_STATE_TTL_MS) {
                stateIter.remove()
                seenMessagingTokensByKey.remove(entry.key)
                seenInboxCountsByKey.remove(entry.key)
            }
        }
        while (stateByKey.size > MAX_TRACKED_KEYS) {
            val oldest = stateByKey.keys.firstOrNull() ?: break
            stateByKey.remove(oldest)
            seenMessagingTokensByKey.remove(oldest)
            seenInboxCountsByKey.remove(oldest)
        }
        while (recentDelivered.isNotEmpty() &&
            abs(nowMillis - recentDelivered.first().deliveredAtMillis) > SAME_KEY_REPOST_WINDOW_MS * 2
        ) {
            recentDelivered.removeFirst()
        }
    }

    companion object {
        const val MAX_STALE_POST_AGE_MS = 10 * 60 * 1000L
        const val SAME_KEY_REPOST_WINDOW_MS = 15_000L
        const val GROUP_SUMMARY_DEDUP_WINDOW_MS = 8_000L
        const val SAME_PKG_DUPLICATE_KEY_WINDOW_MS = 4_000L
        const val EPHEMERAL_BANNER_DEDUP_WINDOW_MS = 6_000L
        const val MESSAGING_COLD_START_LAG_MS = 15_000L
        private const val KEY_STATE_TTL_MS = 30 * 60 * 1000L
        private const val MAX_TRACKED_KEYS = 128
        private const val MAX_SEEN_MSG_PER_KEY = 64
        private const val MAX_RECENT_DELIVERED = 128

        private val singleCountPrefixRegex = Regex("""^\[1条]\s*""")
        private val bundleCountPrefixRegex = Regex("""^\[\d+条]\s*""")
        private val genericBundleSummaryRegex = Regex("""^\d+条新消息$""")
        private val whitespaceRegex = Regex("""\s+""")
        private val trailingEllipsisRegex = Regex("""(?:\.\.\.|…)+$""")

        private fun isGenericBundleCountText(text: String): Boolean =
            genericBundleSummaryRegex.matches(text.trim())

        private fun normalizeInboxLineKey(line: String): String =
            line.trim()
                .replace(singleCountPrefixRegex, "")
                .replace(whitespaceRegex, " ")
                .trim()

        private fun normalizeForSummaryCompare(line: String): String =
            line.trim()
                .replace(bundleCountPrefixRegex, "")
                .replace(whitespaceRegex, " ")
                .trim()

        private fun isTextCoveredBy(shorter: String, longer: String): Boolean {
            val s = shorter.trim().replace(trailingEllipsisRegex, "").trim()
            val l = longer.trim()
            if (s.isEmpty()) return true
            if (l.contains(s, ignoreCase = true)) return true
            // Handle "微信支付: <body...>" ticker prefix when longer is "<body>"
            val afterColon = s.substringAfter(":", "").substringAfter("：", "").trim()
            return afterColon.length >= 4 && l.contains(afterColon, ignoreCase = true)
        }

        private val colonSeparatorRegex = Regex("""\s*[:：]\s*""")

        private fun stripSenderPrefix(text: String): String {
            val idx = text.indexOfFirst { it == ':' || it == '：' }
            return if (idx in 1..20) text.substring(idx + 1).trim() else text
        }

        private fun stripKnownTitlePrefix(text: String, knownTitle: String): String {
            val cleanTitle = knownTitle.trim()
            if (cleanTitle.isEmpty() || cleanTitle == "应用内通知" || cleanTitle == "无障碍播报") return text
            if (!text.startsWith(cleanTitle)) return text
            return text.removePrefix(cleanTitle).trimStart(':', '：', ' ', '\t')
        }

        private fun buildComparisonVariants(text: String, titleA: String, titleB: String): Set<String> {
            val base = LinkedHashSet<String>()
            fun addClean(candidate: String) {
                val cleaned = candidate.replace(trailingEllipsisRegex, "").replace(whitespaceRegex, " ").trim()
                if (cleaned.length >= 4) {
                    base.add(cleaned)
                    val colonNorm = cleaned.replace(colonSeparatorRegex, " ").replace(whitespaceRegex, " ").trim()
                    if (colonNorm.length >= 4) base.add(colonNorm)
                }
            }
            addClean(text)
            // Iteratively strip up to 2 nested sender/app/title prefixes (e.g. "微信: 微信支付: 收款0.01元",
            // "支付宝: 支付宝交易提醒 你已成功向星巴克付款36.00元...")
            var frontier = listOf(text)
            repeat(2) {
                val next = mutableListOf<String>()
                for (cur in frontier) {
                    val candidates = listOf(
                        stripSenderPrefix(cur),
                        stripKnownTitlePrefix(cur, titleA),
                        stripKnownTitlePrefix(cur, titleB)
                    )
                    for (cand in candidates) {
                        if (cand != cur && cand.isNotEmpty()) {
                            addClean(cand)
                            next.add(cand)
                        }
                    }
                }
                frontier = next
            }
            return base
        }

        private fun textsEquivalentOrTruncated(
            a: String,
            b: String,
            titleA: String = "",
            titleB: String = ""
        ): Boolean {
            if (a == b) return true
            if (a.length >= 4 && b.contains(a)) return true
            if (b.length >= 4 && a.contains(b)) return true
            val variantsA = buildComparisonVariants(a, titleA, titleB)
            val variantsB = buildComparisonVariants(b, titleA, titleB)
            return variantsA.any { va ->
                variantsB.any { vb ->
                    va == vb ||
                        va.startsWith(vb) ||
                        vb.startsWith(va) ||
                        (vb.length >= 6 && va.contains(vb)) ||
                        (va.length >= 6 && vb.contains(va))
                }
            }
        }

        private fun buildFingerprint(
            title: String,
            primary: String,
            secondary: String,
            ticker: String,
            inbox: List<String>,
            messaging: List<MessagingNotificationLine>
        ): String {
            return buildString {
                append(title).append('|')
                append(primary).append('|')
                append(secondary).append('|')
                if (primary.isEmpty() && secondary.isEmpty()) {
                    append(ticker)
                }
                append('|')
                inbox.forEach { append(it).append('\u001E') }
                append('|')
                messaging.forEach {
                    append(it.sender).append(':').append(it.text).append('@').append(it.timestampMillis).append('\u001E')
                }
            }
        }
    }
}
