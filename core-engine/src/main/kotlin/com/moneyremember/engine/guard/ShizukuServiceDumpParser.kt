package com.moneyremember.engine.guard

/**
 * Pure-Kotlin parser for `dumpsys activity services <packageName>` output.
 *
 * Used by ShizukuGuardUserService to detect whether `PaymentNotificationListenerService`
 * or `AutoLedgerAccessibilityService` is genuinely bound by `system_server` (alive)
 * versus detached/zombie after a Xiaomi HyperOS `SwipeUpClean` / `FORCE STOP`.
 */
object ShizukuServiceDumpParser {

    /**
     * Returns `true` when the service record block matching [serviceSimpleName] shows
     * both an attached `ProcessRecord` and at least one live client binding (`ConnectionRecord`
     * or `hasBound=true` / `bindings=[`).
     *
     * Returns `null` when the dump output looks unreadable/empty due to a transient error
     * so callers avoid unnecessary churn.
     */
    fun isServiceActivelyBound(dumpsysOutput: String, serviceSimpleName: String): Boolean? {
        if (serviceSimpleName.isBlank()) return null
        val trimmed = dumpsysOutput.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.contains("(nothing)")) return false

        val lines = trimmed.lines()
        val blocks = mutableListOf<StringBuilder>()
        var current: StringBuilder? = null
        for (line in lines) {
            if (line.contains("* ServiceRecord{")) {
                current = StringBuilder().appendLine(line)
                blocks.add(current)
            } else if (current != null) {
                current.appendLine(line)
            }
        }
        if (blocks.isEmpty()) {
            // Valid dumpsys output with header ("ACTIVITY MANAGER SERVICES") but zero ServiceRecords
            return if (trimmed.contains("ACTIVITY MANAGER SERVICES") || trimmed.contains("Active services:")) {
                false
            } else {
                null
            }
        }

        val matchingBlock = blocks.firstOrNull { block ->
            val firstLine = block.lineSequence().firstOrNull().orEmpty()
            firstLine.contains(serviceSimpleName)
        } ?: return false

        val text = matchingBlock.toString()
        val hasProcess = text.contains("app=ProcessRecord{")
        val hasLiveBinding = text.contains("ConnectionRecord{") ||
            text.contains("hasBound=true") ||
            text.contains("Client AppBindRecord{")
        return hasProcess && hasLiveBinding
    }
}
