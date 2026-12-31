// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

/** Semantic effect of an Enter key or button tap evaluated near input dispatch. */
internal enum class ActionEffect(val wire: String) {
    SEARCH("search"),
    SEND("send"),
    SAVE("save"),
    NEXT("next"),
    SUBMIT("submit"),
    NEWLINE("newline"),
    UNKNOWN("unknown"),
}

/** Task- and turn-scoped user submit constraint with explicit revision tracking. */
internal data class SubmitConstraint(
    val forbidden: Boolean = false,
    val taskId: Long = 0L,
    val turnId: Long = 0L,
    val revision: Long = 0L,
    val forbiddenEffects: Set<ActionEffect> = emptySet(),
    val targetQuery: String? = null,
    val boundPackage: String? = null,
    val boundWindow: Int = -1,
    val boundFieldKey: String? = null,
    val allowMultilineNewline: Boolean = true,
) {
    fun blocks(effect: ActionEffect): Boolean {
        if (!forbidden) return false
        if (effect == ActionEffect.NEWLINE && allowMultilineNewline) return false
        return effect in forbiddenEffects || effect == ActionEffect.UNKNOWN
    }
}

internal sealed class SubmitVerdict {
    abstract val effect: ActionEffect

    data class Allowed(override val effect: ActionEffect) : SubmitVerdict()

    data class Blocked(
        val reason: String,
        override val effect: ActionEffect,
        val revision: Long,
        val draftPreserved: Boolean = true,
    ) : SubmitVerdict()
}

/**
 * Tracks sensitive yellow-tier actions explicitly declined by the owner in the current task/goal revision
 * so MuseHand neither re-prompts automatically nor allows shortcut/Enter bypass.
 */
internal class DeclinedActions {
    data class Record(
        val pkg: String?,
        val windowId: Int,
        val label: String,
        val summaryDigest: String?,
        val category: String,
        val revision: Long,
    )

    private val records = mutableListOf<Record>()

    @Synchronized fun record(pkg: String?, windowId: Int, label: String, summaryDigest: String?, revision: Long = 0L) {
        val norm = ScreenText.fold(label)
        val cat = categoryOf(norm)
        records.removeAll { it.pkg == pkg && it.label == norm && it.revision == revision }
        records += Record(pkg, windowId, norm, summaryDigest, cat, revision)
        if (records.size > 32) records.removeAt(0)
    }

    @Synchronized fun isDeclined(pkg: String?, windowId: Int, label: String, summaryDigest: String?, revision: Long = 0L): Boolean {
        val norm = ScreenText.fold(label)
        val cat = categoryOf(norm)
        return records.any { r ->
            r.revision == revision && r.pkg == pkg &&
                (r.label == norm || (cat != "other" && r.category == cat)) &&
                (summaryDigest == null || r.summaryDigest == null || r.summaryDigest == summaryDigest || r.windowId == windowId)
        }
    }

    @Synchronized fun hasDeclinedSubmit(pkg: String?, revision: Long = 0L): Boolean =
        records.any { r ->
            r.revision == revision && (pkg == null || r.pkg == null || r.pkg == pkg) &&
                r.category in setOf("send", "order", "publish")
        }

    @Synchronized fun clear() = records.clear()
    @Synchronized fun clearBeforeRevision(revision: Long) { records.removeAll { it.revision != revision } }

    companion object {
        fun categoryOf(foldedLabel: String): String = when {
            foldedLabel in setOf("发送", "群发", "转发", "送信", "send", "forward") -> "send"
            foldedLabel in setOf("提交订单", "确认下单", "立即购买", "确认购买", "立即下单", "下单", "注文を確定", "place order", "buy now", "confirm order") -> "order"
            foldedLabel in setOf("发表", "发布", "发帖", "投稿", "publish", "post") -> "publish"
            foldedLabel in setOf("确认删除", "永久删除", "彻底删除", "清空", "清空聊天记录", "注销账号", "注销", "解除绑定", "解绑", "完全に削除", "delete permanently", "clear all", "deactivate") -> "delete"
            else -> "other"
        }
    }
}

/** Encapsulates task-bound submit prohibition and owner-declined action state for [TaskAdvice]. */
internal class SubmitConstraintState {
    var constraint = SubmitConstraint()
        private set
    val declined = DeclinedActions()
    private var boundTaskId = 0L
    private var boundTurnId = 0L

    fun bindTask(taskId: Long, turnId: Long = 0L) {
        if (taskId > 0L && boundTaskId > 0L && taskId != boundTaskId) declined.clear()
        if (taskId > 0L) boundTaskId = taskId
        if (turnId > 0L) boundTurnId = turnId
        constraint = constraint.copy(taskId = boundTaskId, turnId = boundTurnId)
    }

    fun reset() {
        constraint = SubmitConstraint()
        declined.clear()
    }

    fun onGoal(text: String, continuing: Boolean, goalRev: Long, currentQuery: String?) {
        declined.clearBeforeRevision(goalRev)
        val prev = constraint
        val forbid = SubmitGuard.isNoSubmit(text)
        val revoke = SubmitGuard.isRevokeNoSubmit(text)
        val isPivot = Regex("改搜|改成|换成|改为|取消|算了|不用了|重新搜|instead|cancel", RegexOption.IGNORE_CASE).containsMatchIn(text)
        constraint = if (!continuing) {
            SubmitConstraint(
                forbidden = forbid,
                taskId = boundTaskId,
                turnId = boundTurnId,
                revision = goalRev,
                forbiddenEffects = if (forbid) SubmitGuard.ALL_SUBMIT_EFFECTS else emptySet(),
                targetQuery = currentQuery,
            )
        } else {
            val newForbidden = when {
                forbid -> true
                revoke -> false
                else -> prev.forbidden
            }
            val newRev = if (newForbidden != prev.forbidden || forbid || revoke) goalRev else prev.revision
            val updatedQuery = when {
                currentQuery != null -> currentQuery
                isPivot -> null
                else -> prev.targetQuery
            }
            prev.copy(
                forbidden = newForbidden,
                taskId = boundTaskId,
                turnId = boundTurnId,
                revision = newRev,
                forbiddenEffects = if (newForbidden) SubmitGuard.ALL_SUBMIT_EFFECTS else emptySet(),
                targetQuery = updatedQuery,
                boundPackage = if (revoke) null else prev.boundPackage,
                boundWindow = if (revoke) -1 else prev.boundWindow,
                boundFieldKey = if (revoke) null else prev.boundFieldKey,
            )
        }
    }

    fun onFilled(pkg: String, text: String, window: Int, fieldKey: String?) {
        if (constraint.forbidden) {
            constraint = constraint.copy(
                boundPackage = pkg,
                boundWindow = window,
                boundFieldKey = fieldKey ?: constraint.boundFieldKey,
                targetQuery = constraint.targetQuery ?: text,
            )
        }
    }

    fun isSubmitForbidden(active: Boolean, filledPkg: String?, fallbackQuery: String?, pkg: String?, query: String?): Boolean {
        if (!active || !constraint.forbidden) return false
        val boundPkg = constraint.boundPackage ?: filledPkg
        if (pkg != null && boundPkg != null && boundPkg != pkg) return false
        val expected = constraint.targetQuery ?: fallbackQuery
        if (query != null && expected != null &&
            !SearchEditGuard.normalizeSpaces(query).equals(SearchEditGuard.normalizeSpaces(expected), true)) return false
        return true
    }

    fun evaluateEnter(
        active: Boolean, goalRev: Long, filledPkg: String?, fallbackQuery: String?,
        pkg: String?, query: String?, effect: ActionEffect,
    ): SubmitVerdict {
        if (active && declined.hasDeclinedSubmit(pkg, goalRev) && effect != ActionEffect.NEWLINE) {
            return SubmitVerdict.Blocked("owner_declined_no_bypass", effect, goalRev)
        }
        if (!active || !constraint.forbidden || !constraint.blocks(effect)) return SubmitVerdict.Allowed(effect)
        val boundPkg = constraint.boundPackage ?: filledPkg
        val expected = constraint.targetQuery ?: fallbackQuery
        val queryMatches = query != null && expected != null &&
            SearchEditGuard.normalizeSpaces(query).equals(SearchEditGuard.normalizeSpaces(expected), true)
        val pkgMatches = pkg == null || boundPkg == null || boundPkg == pkg
        if (!pkgMatches && !queryMatches) return SubmitVerdict.Allowed(effect)
        return SubmitVerdict.Blocked("submit_forbidden_by_user", effect, constraint.revision)
    }

    fun evaluateTap(
        active: Boolean, filledPkg: String?, fallbackQuery: String?,
        pkg: String?, effect: ActionEffect, snap: ScreenSnapshot?,
    ): SubmitVerdict {
        if (!active || !constraint.forbidden || !constraint.blocks(effect)) return SubmitVerdict.Allowed(effect)
        val boundPkg = constraint.boundPackage ?: filledPkg
        if (pkg == null || boundPkg == null || boundPkg == pkg) {
            return SubmitVerdict.Blocked("submit_forbidden_by_user", effect, constraint.revision)
        }
        val expected = constraint.targetQuery ?: fallbackQuery
        if (expected != null && snap != null && snap.items.any { item ->
                item.editable && !item.password &&
                    SearchEditGuard.normalizeSpaces(item.text).equals(SearchEditGuard.normalizeSpaces(expected), true)
            }) {
            return SubmitVerdict.Blocked("submit_forbidden_by_user", effect, constraint.revision)
        }
        return SubmitVerdict.Allowed(effect)
    }
}
