// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

import java.security.MessageDigest
import kotlin.math.abs

/**
 * Captures and re-verifies the volatile business object summary around yellow-tier owner confirmation (#16).
 *
 * Even if the action button itself ("Send", "Pay", "Confirm", "Delete") stays identical, a recipient,
 * amount, quantity or message body may change while the confirmation card is shown. Ordinary clock or
 * countdown ticks are stripped so benign timers do not cause spurious aborts.
 *
 * Privacy: changed field categories (e.g. "amount", "recipient", "body") may be reported in diagnostics,
 * never the raw amounts, recipients, or message contents.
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
        val targetCenterX: Double = Double.NaN,
        val targetCenterY: Double = Double.NaN,
        val targetNodeIdentity: String? = null,
        val focusedKey: String? = null,
        val categoryDigests: Map<String, String> = emptyMap(),
    )

    data class VerificationResult(
        val reason: String?,
        val changedCategories: List<String> = emptyList(),
    ) {
        val ok: Boolean get() = reason == null
    }

    private const val MAX_TARGET_SHIFT_DP = 24.0
    private val CURRENCY = Regex("""(?:[¥￥$€£]\s*\d[\d,.]*|\d[\d,.]*\s*(?:元|块|円|USD|CNY|RMB|EUR|GBP))""", RegexOption.IGNORE_CASE)
    private val AMOUNT_CUE = Regex("""金额|实付|合计|总计|单价|总价|付款|转账|amount|total|price|money""", RegexOption.IGNORE_CASE)
    private val QUANTITY = Regex("""(?:[×xX*]\s*\d+|共\s*\d+\s*[件份个张条笔]|\d+\s*[件份个张条笔])""")
    private val QUANTITY_CUE = Regex("""数量|qty|count""", RegexOption.IGNORE_CASE)
    private val RECIPIENT_CUE = Regex("""收件人|收货|地址|账户|账号|卡号|转给|发送给|接收|收款|联系人|to:|recipient|address""", RegexOption.IGNORE_CASE)
    private val BODY_CUE = Regex("""标题|正文|主题|内容|消息|备注|title|content|body|message|input""", RegexOption.IGNORE_CASE)
    private val SENSITIVE_FIELD = Regex("""收件人|收货|地址|账户|账号|卡号|转给|发送给|接收|金额|实付|合计|总计|数量|商品|订单|删除|标题|正文|主题|收款|联系人|to:|recipient|amount|total|qty""", RegexOption.IGNORE_CASE)
    // Ordinary clocks / countdowns / elapsed timers that should NOT abort confirmation.
    private val CLOCK_OR_TIMER = Regex("""^\s*(?:\d{1,2}:\d{2}(?::\d{2})?|(?:剩余|倒计时|距结束|还有)\s*[\d天小时分秒:\s]+|\d+\s*[秒sS])\s*$""")
    private val INLINE_COUNTDOWN = Regex("""(?:剩余|倒计时|距结束)\s*\d+[^，,\s]*|\b\d{1,2}:\d{2}:\d{2}\b""")

    private fun sha24(input: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray())
            .joinToString("") { "%02x".format(it) }
            .take(24)

    private fun itemLabel(item: ScreenItem?): String =
        item?.text?.ifBlank { item.description.orEmpty() }?.trim().orEmpty()

    private fun focusedKeyOf(snap: ScreenSnapshot, pkg: String?, windowId: Int): String? {
        val focused = snap.items.singleOrNull { item ->
            item.focused &&
                (item.app == null || pkg == null || item.app == pkg) &&
                (windowId < 0 || item.windowId == null || item.windowId == windowId)
        } ?: return null
        return listOf(
            focused.resourceId.orEmpty(),
            focused.role.orEmpty(),
            focused.editable.toString(),
            focused.nodeIdentity.orEmpty(),
            "${focused.left.toInt()},${focused.top.toInt()},${focused.right.toInt()},${focused.bottom.toInt()}",
        ).joinToString("|")
    }

    private fun classifyFieldCategory(item: ScreenItem, cleaned: String): String {
        val id = item.resourceId.orEmpty()
        return when {
            CURRENCY.containsMatchIn(cleaned) || AMOUNT_CUE.containsMatchIn(cleaned) ||
                id.contains("price", true) || id.contains("amount", true) || id.contains("money", true) -> "amount"
            RECIPIENT_CUE.containsMatchIn(cleaned) ||
                id.contains("recipient", true) || id.contains("address", true) -> "recipient"
            QUANTITY.containsMatchIn(cleaned) || QUANTITY_CUE.containsMatchIn(cleaned) ||
                id.contains("count", true) || id.contains("qty", true) -> "quantity"
            item.editable || BODY_CUE.containsMatchIn(cleaned) ||
                id.contains("title", true) || id.contains("content", true) ||
                id.contains("message", true) || id.contains("input", true) -> "body"
            item.dialogPart != null -> "dialog"
            else -> "other"
        }
    }

    fun extract(snap: ScreenSnapshot, target: ScreenItem?, windowId: Int): BusinessSummary {
        val pkg = snap.packageName
        val extracted = LinkedHashSet<String>()
        val byCategory = linkedMapOf<String, LinkedHashSet<String>>()
        val targetText = itemLabel(target)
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
            if (important) {
                val clipped = cleaned.take(120)
                if (extracted.add(clipped)) {
                    val cat = classifyFieldCategory(item, clipped)
                    byCategory.getOrPut(cat) { LinkedHashSet() }.add(clipped)
                }
            }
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
        val digest = sha24(digestInput)
        val categoryDigests = byCategory.mapValues { (cat, vals) ->
            sha24(cat + "\u001F" + vals.joinToString("|"))
        }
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
            targetCenterX = target?.centerX ?: Double.NaN,
            targetCenterY = target?.centerY ?: Double.NaN,
            targetNodeIdentity = target?.nodeIdentity,
            focusedKey = focusedKeyOf(snap, pkg, windowId),
            categoryDigests = categoryDigests,
        )
    }

    /**
     * Detailed post-confirmation re-verification returning both mismatch reason and privacy-safe changed
     * field categories (never raw values).
     */
    fun verifyDetailed(before: BusinessSummary, afterSnap: ScreenSnapshot?, afterWindowId: Int): VerificationResult {
        if (afterSnap == null || afterSnap.incomplete || afterSnap.protectedContent) {
            return VerificationResult("reverify_unavailable")
        }
        if (afterSnap.packageName != before.pkg) {
            return VerificationResult("package_changed")
        }
        if (before.windowId >= 0 && (afterWindowId != before.windowId ||
                (afterSnap.activeWindow != null && afterSnap.activeWindow != before.windowId))) {
            return VerificationResult("window_changed")
        }
        if (ScreenSafety.risky(afterSnap.items) || afterSnap.items.any { it.password }) {
            return VerificationResult("risk_appeared")
        }
        val afterFocused = focusedKeyOf(afterSnap, before.pkg, afterWindowId)
        if (before.focusedKey != null && afterFocused != null && before.focusedKey != afterFocused) {
            return VerificationResult("focus_changed")
        }
        if (before.focusedKey == null && afterFocused != null && afterSnap.items.any { item ->
                item.focused && item.editable &&
                    (item.app == null || before.pkg == null || item.app == before.pkg) &&
                    (afterWindowId < 0 || item.windowId == null || item.windowId == afterWindowId)
            }) {
            return VerificationResult("focus_changed")
        }

        var liveTarget: ScreenItem? = null
        if (before.targetText.isNotEmpty() || before.targetResourceId != null) {
            val matches = afterSnap.items.filter { item ->
                (item.app == null || before.pkg == null || item.app == before.pkg) &&
                    (afterWindowId < 0 || item.windowId == null || item.windowId == afterWindowId) &&
                    itemLabel(item) == before.targetText &&
                    (before.targetResourceId == null || item.resourceId == before.targetResourceId) &&
                    (before.targetRole == null || item.role == before.targetRole) &&
                    item.enabled
            }
            if (matches.isEmpty()) return VerificationResult("target_missing")
            liveTarget = if (matches.size == 1) {
                matches.single()
            } else {
                before.targetNodeIdentity?.let { id -> matches.singleOrNull { it.nodeIdentity == id } }
                    ?: return VerificationResult("target_ambiguous")
            }
            if (!before.targetCenterX.isNaN() && !before.targetCenterY.isNaN()) {
                val containsOldCenter = before.targetCenterX in liveTarget.left..liveTarget.right &&
                    before.targetCenterY in liveTarget.top..liveTarget.bottom
                val dx = abs(liveTarget.centerX - before.targetCenterX)
                val dy = abs(liveTarget.centerY - before.targetCenterY)
                if (!containsOldCenter && (dx > MAX_TARGET_SHIFT_DP || dy > MAX_TARGET_SHIFT_DP)) {
                    return VerificationResult("target_moved")
                }
            }
        }

        val after = extract(afterSnap, liveTarget, afterWindowId)
        if (before.digest != after.digest) {
            val allCats = (before.categoryDigests.keys + after.categoryDigests.keys).sorted()
            val changed = allCats.filter { before.categoryDigests[it] != after.categoryDigests[it] }
            return VerificationResult("business_content_changed", changed.ifEmpty { listOf("content") })
        }
        return VerificationResult(null)
    }

    /**
     * Returns null when the post-confirmation screen reliably matches [before], or a specific mismatch
     * reason string when execution must abort.
     */
    fun verifyUnchanged(before: BusinessSummary, afterSnap: ScreenSnapshot?, afterWindowId: Int): String? =
        verifyDetailed(before, afterSnap, afterWindowId).reason

    /**
     * Runs owner confirmation with a volatile business summary and unconditionally re-verifies that the
     * fresh screen is readable and that app, window, focus, target identity/position and business content
     * (amount, quantity, recipient, body) did not change while the card was open.
     *
     * Returns true if confirmed & verified unchanged, false if declined, null if no guard UI is active,
     * or throws [InputStopped] if context drifted or the post-confirmation screen cannot be read.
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
        if (!isStillValid()) {
            device.diagnostics?.mark("confirm_reverify", "session_invalid")
            throw InputStopped()
        }
        if (device.activePackage() != snap.packageName) {
            device.diagnostics?.mark("confirm_reverify", "package_changed")
            throw InputStopped()
        }
        val afterWindow = device.windowId()
        if (beforeWindow >= 0 && afterWindow != beforeWindow) {
            device.diagnostics?.mark("confirm_reverify", "window_changed")
            throw InputStopped()
        }
        val afterSnap = device.snapshot()
        val verdict = verifyDetailed(before, afterSnap, afterWindow)
        if (!verdict.ok) {
            device.diagnostics?.mark("confirm_reverify", verdict.reason!!)
            if (verdict.changedCategories.isNotEmpty()) {
                device.diagnostics?.mark("confirm_changed_categories", verdict.changedCategories.joinToString("-"))
            }
            throw InputStopped()
        }
        device.diagnostics?.mark("confirm_reverify", "ok")
        return true
    }

    suspend fun guardYellowTap(
        device: PhoneActions,
        snap: ScreenSnapshot,
        target: ScreenItem?,
        isStillValid: () -> Boolean,
    ): Boolean {
        val yellow = ScreenSafety.yellowAction(target) ?: return false
        val pre = extract(snap, target, device.windowId())
        if (device.taskAdvice?.isActionDeclined(snap.packageName, pre.windowId, yellow, pre.digest) == true) {
            device.diagnostics?.mark("confirm_reprompt_blocked", true)
            throw OwnerDeclined(yellow, alreadyDeclined = true)
        }
        return when (confirmAndVerify(device, yellow, snap, target, isStillValid)) {
            false -> { device.taskAdvice?.recordDeclinedAction(snap.packageName, pre.windowId, yellow, pre.digest); throw OwnerDeclined(yellow) }
            true -> true
            null -> false
        }
    }

    fun reverifyFailure(diagnostics: InputDiagnostics?): kotlinx.serialization.json.JsonObject? {
        val snap = diagnostics?.snapshot().orEmpty()
        val reverify = snap["confirm_reverify"]?.takeIf { it.isNotEmpty() && it != "ok" } ?: return null
        val extra = linkedMapOf<String, kotlinx.serialization.json.JsonElement>(
            "confirm_reverify" to kotlinx.serialization.json.JsonPrimitive(reverify),
            "next" to kotlinx.serialization.json.JsonPrimitive("observe_and_reconfirm"),
        )
        snap["confirm_changed_categories"]?.takeIf { it.isNotEmpty() }?.let {
            extra["changed_categories"] = kotlinx.serialization.json.JsonPrimitive(it)
        }
        return ActionResults.fail("confirmation invalidated ($reverify); observe screen and reconfirm", extra)
    }
}
