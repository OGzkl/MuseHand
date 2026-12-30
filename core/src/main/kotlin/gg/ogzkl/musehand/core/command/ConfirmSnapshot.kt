// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

import java.security.MessageDigest

/**
 * Captures and re-verifies the volatile business object summary around yellow-tier owner confirmation (#16).
 *
 * Even if the action button itself ("Send", "Pay", "Confirm", "Delete") stays identical, a recipient,
 * amount, quantity or message body may change while the confirmation card is shown. Ordinary clock or
 * countdown ticks are stripped so benign timers do not cause spurious aborts.
 */
internal object ConfirmSnapshot {
    data class BusinessSummary(
        val pkg: String?,
        val windowId: Int,
        val targetText: String,
        val targetResourceId: String?,
        val targetRole: String?,
        val keyFields: List<String>,
        val digest: String,
        val displayPreview: String,
    )

    private val CURRENCY = Regex("""(?:[¥￥$€£]\s*\d[\d,.]*|\d[\d,.]*\s*(?:元|块|円|USD|CNY|RMB|EUR|GBP))""", RegexOption.IGNORE_CASE)
    private val QUANTITY = Regex("""(?:[×xX*]\s*\d+|共\s*\d+\s*[件份个张条笔]|\d+\s*[件份个张条笔])""")
    private val SENSITIVE_FIELD = Regex("""收件人|收货|地址|账户|账号|卡号|转给|发送给|接收|金额|实付|合计|总计|数量|商品|订单|删除|标题|正文|主题|收款|联系人|to:|recipient|amount|total|qty""", RegexOption.IGNORE_CASE)
    // Ordinary clocks / countdowns / elapsed timers that should NOT abort confirmation.
    private val CLOCK_OR_TIMER = Regex("""^\s*(?:\d{1,2}:\d{2}(?::\d{2})?|(?:剩余|倒计时|距结束|还有)\s*[\d天小时分秒:\s]+|\d+\s*[秒sS])\s*$""")
    private val INLINE_COUNTDOWN = Regex("""(?:剩余|倒计时|距结束)\s*\d+[^，,\s]*|\b\d{1,2}:\d{2}:\d{2}\b""")

    fun extract(snap: ScreenSnapshot, target: ScreenItem?, windowId: Int): BusinessSummary {
        val pkg = snap.packageName
        val extracted = LinkedHashSet<String>()
        val targetText = target?.text?.trim().orEmpty()
        for (item in snap.items) {
            if (item.app != null && pkg != null && item.app != pkg) continue
            if (item.windowId != null && windowId >= 0 && item.windowId != windowId) continue
            if (item.password) continue
            val raw = item.text.trim()
            if (raw.isEmpty() || raw == targetText) continue
            if (CLOCK_OR_TIMER.matches(raw)) continue
            val cleaned = INLINE_COUNTDOWN.replace(raw, "").trim().replace(Regex("\\s+"), " ")
            if (cleaned.isEmpty()) continue
            val important = item.editable ||
                CURRENCY.containsMatchIn(cleaned) ||
                QUANTITY.containsMatchIn(cleaned) ||
                SENSITIVE_FIELD.containsMatchIn(cleaned) ||
                (item.dialogPart != null && cleaned.length in 2..120) ||
                (item.centerY in snap.height * 0.12..snap.height * 0.85 && cleaned.length in 2..120 &&
                    (item.resourceId?.let { id ->
                        id.contains("price", true) || id.contains("amount", true) || id.contains("money", true) ||
                            id.contains("count", true) || id.contains("qty", true) || id.contains("recipient", true) ||
                            id.contains("title", true) || id.contains("content", true) || id.contains("input", true) ||
                            id.contains("message", true) || id.contains("address", true)
                    } == true))
            if (important) extracted.add(cleaned.take(120))
            if (extracted.size >= 16) break
        }
        val keyFields = extracted.toList()
        val digestInput = listOf(
            pkg.orEmpty(),
            windowId.toString(),
            targetText,
            target?.resourceId.orEmpty(),
            target?.role.orEmpty(),
            keyFields.joinToString("|"),
        ).joinToString("\u001F")
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(digestInput.toByteArray())
            .joinToString("") { "%02x".format(it) }
            .take(24)
        val preview = keyFields.take(3).joinToString(" · ").take(100)
        return BusinessSummary(
            pkg = pkg,
            windowId = windowId,
            targetText = targetText,
            targetResourceId = target?.resourceId,
            targetRole = target?.role,
            keyFields = keyFields,
            digest = digest,
            displayPreview = preview,
        )
    }

    /**
     * Returns null when the post-confirmation screen reliably matches [before], or a specific mismatch
     * reason string when execution must abort.
     */
    fun verifyUnchanged(before: BusinessSummary, afterSnap: ScreenSnapshot?, afterWindowId: Int): String? {
        if (afterSnap == null || afterSnap.incomplete || afterSnap.protectedContent) return "reverify_unavailable"
        if (afterSnap.packageName != before.pkg) return "package_changed"
        if (before.windowId >= 0 && afterWindowId != before.windowId) return "window_changed"
        if (ScreenSafety.risky(afterSnap.items) || afterSnap.items.any { it.password }) return "risk_appeared"
        val liveTarget = afterSnap.items.firstOrNull { item ->
            item.text.trim() == before.targetText &&
                (before.targetResourceId == null || item.resourceId == before.targetResourceId) &&
                (before.targetRole == null || item.role == before.targetRole) &&
                item.enabled
        } ?: return "target_missing"
        val after = extract(afterSnap, liveTarget, afterWindowId)
        if (before.digest != after.digest) return "business_content_changed"
        return null
    }

    /**
     * Runs owner confirmation with a volatile business summary and re-verifies that the target and
     * business content (amount, quantity, recipient, body) did not change while the card was open.
     * Returns true if confirmed & unchanged, false if declined, null if no guard UI is active,
     * or throws [InputStopped] if context drifted.
     */
    suspend fun confirmAndVerify(
        device: PhoneActions,
        yellow: String,
        snap: ScreenSnapshot,
        target: ScreenItem?,
        isStillValid: () -> Boolean,
    ): Boolean? {
        val beforeWindow = device.windowId()
        val before = extract(snap, target, beforeWindow)
        val approved = device.confirmAction(yellow, snap.packageName, before.displayPreview.ifBlank { null })
        if (approved != true) return approved
        if (!isStillValid() || device.activePackage() != snap.packageName) throw InputStopped()
        val afterSnap = device.snapshot()
        if (afterSnap != null) {
            val mismatch = verifyUnchanged(before, afterSnap, device.windowId())
            if (mismatch != null) {
                device.diagnostics?.mark("confirm_reverify", mismatch)
                throw InputStopped()
            }
            device.diagnostics?.mark("confirm_reverify", "ok")
        }
        return true
    }
}
