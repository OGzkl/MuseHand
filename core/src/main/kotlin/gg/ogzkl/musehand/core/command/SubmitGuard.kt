// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/** Unified submit-prohibition and action-effect classifier shared by key, type, tap and plan paths. */
internal object SubmitGuard {
    private val SEARCH_IME = Regex("""搜索|查找|search|検索|^go$""", RegexOption.IGNORE_CASE)
    private val SEND_IME = Regex("""发送|send|送信|回复|reply|评论|comment""", RegexOption.IGNORE_CASE)
    private val SAVE_IME = Regex("""保存|完成|save|done""", RegexOption.IGNORE_CASE)
    private val NEXT_IME = Regex("""下一步|next|继续""", RegexOption.IGNORE_CASE)
    private val SUBMIT_IME = Regex("""提交|submit|确定|确认|confirm""", RegexOption.IGNORE_CASE)
    private val NEWLINE_IME = Regex("""换行|newline|return""", RegexOption.IGNORE_CASE)

    private val SEARCH_BUTTON = setOf("搜索", "去搜索", "搜一下", "搜一搜", "查找", "search", "検索", "go")
    private val SEND_BUTTON = setOf("发送", "发送消息", "发消息", "回复", "发布", "发表", "发帖", "send", "reply", "publish", "post", "送信")
    private val SAVE_BUTTON = setOf("保存", "完成", "save", "done")
    private val SUBMIT_BUTTON = setOf("提交", "确认提交", "提交搜索", "提交表单", "确定", "确认", "submit", "confirm")
    private val NEXT_BUTTON = setOf("下一步", "next")

    private val SEARCH_FIELD_ID = Regex("""search|query|keyword|find""", RegexOption.IGNORE_CASE)
    private val CHAT_FIELD_ID = Regex("""chat|msg|message|comment|reply|danmaku|send|composer""", RegexOption.IGNORE_CASE)
    private val MULTILINE_NOTE_ID = Regex("""body|content|note|memo|editor|article|desc|paragraph|rich""", RegexOption.IGNORE_CASE)
    private val SEARCH_BTN_ID = Regex("""(?:btn|button|tv|iv|action)_?search|search_?(?:btn|button|submit|go|action|confirm)|do_search""", RegexOption.IGNORE_CASE)
    private val SUBMIT_BTN_ID = Regex("""(?:btn|button|action)_?(?:submit|send|save|confirm)|(?:submit|send|save)_?(?:btn|button)""", RegexOption.IGNORE_CASE)

    val ALL_SUBMIT_EFFECTS: Set<ActionEffect> = setOf(
        ActionEffect.SEARCH, ActionEffect.SEND, ActionEffect.SAVE,
        ActionEffect.NEXT, ActionEffect.SUBMIT, ActionEffect.UNKNOWN,
    )

    private val EXPLICIT_FORBID_PATTERN = Regex(
        """(?:不要|别|不用|无需|暂不|先不|切勿|禁止)(?:提交|搜索提交|直接提交|提交搜索|按回车|回车|点搜索|点击搜索|发送|保存|下单)|填进去就行|不提交搜索|不提交|不按回车|don't submit|do not submit|without submitting|no submit|don't send|do not send|only type|just type""",
        RegexOption.IGNORE_CASE,
    )
    private val ONLY_TYPE_PATTERN = Regex("""(?:只|仅|先)(?:输入|填入|填写)""", RegexOption.IGNORE_CASE)
    private val FOLLOWED_BY_SUBMIT_PATTERN = Regex(
        """(?:然后|再|并|接着|之后)[^\n，。,.]{0,10}(?:提交|搜索|按回车|回车|发送|保存|下单)""",
        RegexOption.IGNORE_CASE,
    )
    private val REVOKE_NO_SUBMIT_PATTERN = Regex(
        """(?:可以|现在|直接|帮我|请)?(?:提交吧|提交一下|提交搜索|确认提交|去搜索|搜索吧|开始搜索|点搜索|点击搜索|按回车|发送吧|可以提交|可以搜了|可以发送)|(?:submit now|go ahead(?: and)? submit|ok,? submit|press enter|click search|search now|send now)""",
        RegexOption.IGNORE_CASE,
    )

    fun isNoSubmit(text: String): Boolean =
        EXPLICIT_FORBID_PATTERN.containsMatchIn(text) ||
            (ONLY_TYPE_PATTERN.containsMatchIn(text) && !FOLLOWED_BY_SUBMIT_PATTERN.containsMatchIn(text))

    fun isRevokeNoSubmit(text: String): Boolean =
        !isNoSubmit(text) && REVOKE_NO_SUBMIT_PATTERN.containsMatchIn(text)

    fun fieldKey(field: TextField?): String? =
        field?.resourceId?.takeIf { it.isNotBlank() }
            ?: field?.ref?.toString()?.takeIf { it.isNotBlank() }
            ?: field?.className?.takeIf { it.isNotBlank() }

    fun classifyEnter(field: TextField?, snap: ScreenSnapshot?, pkg: String?, windowId: Int): ActionEffect {
        val imeLabel = field?.imeActionLabel?.trim().orEmpty()
        if (imeLabel.isNotEmpty()) {
            when {
                SEARCH_IME.containsMatchIn(imeLabel) -> return ActionEffect.SEARCH
                SEND_IME.containsMatchIn(imeLabel) -> return ActionEffect.SEND
                SUBMIT_IME.containsMatchIn(imeLabel) -> return ActionEffect.SUBMIT
                SAVE_IME.containsMatchIn(imeLabel) -> return ActionEffect.SAVE
                NEXT_IME.containsMatchIn(imeLabel) -> return ActionEffect.NEXT
                NEWLINE_IME.containsMatchIn(imeLabel) -> return ActionEffect.NEWLINE
            }
        }
        val fid = field?.resourceId.orEmpty()
        val fhint = field?.hint.orEmpty()
        if (SEARCH_FIELD_ID.containsMatchIn(fid) || SEARCH_IME.containsMatchIn(fhint)) return ActionEffect.SEARCH
        if (snap != null && field != null) {
            val bar = SearchRegion.entry(snap, windowId)
            if (bar != null && bar.editable && (bar.focused || (field.ref != null && bar.ref == field.ref) ||
                    (bar.resourceId != null && bar.resourceId == field.resourceId))) return ActionEffect.SEARCH
        }
        if (field?.multiLine == true) {
            val isChat = CHAT_FIELD_ID.containsMatchIn(fid) ||
                (snap != null && snap.items.any { !it.editable && !it.password && ScreenText.fold(it.text) in SEND_BUTTON })
            val isNote = NotePersistence().isNoteApp(pkg) || MULTILINE_NOTE_ID.containsMatchIn(fid)
            return if (isNote || !isChat) ActionEffect.NEWLINE else ActionEffect.SEND
        }
        return ActionEffect.UNKNOWN
    }

    fun classifyTap(
        target: ScreenItem?, labels: List<String>, snap: ScreenSnapshot?,
        pkg: String?, windowId: Int, hasFilledOrFocusedInput: Boolean,
    ): ActionEffect {
        if (target?.editable == true) return ActionEffect.UNKNOWN
        val texts = buildList {
            target?.text?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            target?.description?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            labels.forEach { l -> l.trim().takeIf { it.isNotEmpty() && !l.startsWith("id:") }?.let(::add) }
        }.map(ScreenText::fold).filter(String::isNotEmpty)
        val resId = target?.resourceId.orEmpty()
        if (texts.any { it in SEND_BUTTON }) return ActionEffect.SEND
        if (texts.any { it in SUBMIT_BUTTON }) return ActionEffect.SUBMIT
        if (texts.any { it in SAVE_BUTTON }) return ActionEffect.SAVE
        if (texts.any { it in NEXT_BUTTON }) return ActionEffect.NEXT
        if (SUBMIT_BTN_ID.containsMatchIn(resId)) {
            return when {
                resId.contains("send", true) -> ActionEffect.SEND
                resId.contains("save", true) -> ActionEffect.SAVE
                else -> ActionEffect.SUBMIT
            }
        }
        val isSearchLabel = texts.any { it in SEARCH_BUTTON } || SEARCH_BTN_ID.containsMatchIn(resId)
        if (isSearchLabel) {
            val isOpeningEntryOnly = !hasFilledOrFocusedInput && snap != null && run {
                val entry = SearchRegion.entry(snap, windowId)
                val anyEditor = snap.items.any {
                    it.editable && (it.app == null || pkg == null || it.app == pkg) &&
                        (windowId < 0 || it.windowId == null || it.windowId == windowId)
                }
                !anyEditor && (entry == target || (target != null && !target.editable && target.centerY < snap.height * 0.18))
            }
            if (!isOpeningEntryOnly) return ActionEffect.SEARCH
        }
        return ActionEffect.UNKNOWN
    }

    fun checkEnter(phone: PhoneActions, field: TextField?, snap: ScreenSnapshot?, query: String? = null, pkg: String? = phone.activePackage()): SubmitVerdict {
        val effect = classifyEnter(field, snap, pkg, phone.windowId())
        val advice = phone.taskAdvice ?: return SubmitVerdict.Allowed(effect)
        val effectiveQuery = query ?: field?.text?.trim()?.takeIf { it.isNotEmpty() }
        return advice.evaluateEnterSubmit(pkg, phone.windowId(), effectiveQuery, field, effect)
    }

    fun checkTap(phone: PhoneActions, snap: ScreenSnapshot?, target: ScreenItem?, labels: List<String> = emptyList(), pkg: String? = snap?.packageName ?: phone.activePackage()): SubmitVerdict {
        val advice = phone.taskAdvice ?: return SubmitVerdict.Allowed(ActionEffect.UNKNOWN)
        val window = phone.windowId()
        val hasInput = advice.hasFilledQueryIn(pkg) || (snap != null && snap.items.any {
            it.editable && (it.focused || (!it.hint && it.text.isNotBlank())) &&
                (it.app == null || pkg == null || it.app == pkg) &&
                (window < 0 || it.windowId == null || it.windowId == window)
        })
        val effect = classifyTap(target, labels, snap, pkg, window, hasInput)
        if (effect == ActionEffect.UNKNOWN) return SubmitVerdict.Allowed(effect)
        return advice.evaluateTapSubmit(pkg, window, effect, snap)
    }

    fun recordBlocked(phone: PhoneActions, verdict: SubmitVerdict.Blocked) {
        phone.diagnostics?.apply {
            mark("local_stage", "submit_blocked")
            mark("local_stop", verdict.reason)
            mark("submit_guard_blocked", true)
            mark("submit_guard_effect", verdict.effect.wire)
            mark("submit_constraint_rev", verdict.revision)
        }
    }

    fun blockedError(verdict: SubmitVerdict.Blocked): String =
        if (verdict.reason == "owner_declined_no_bypass") "submit blocked: owner previously declined this sensitive action"
        else "submit blocked: user requested typing only without submitting"

    fun blockedFields(verdict: SubmitVerdict.Blocked, keyName: String? = null): Map<String, JsonElement> =
        buildMap {
            keyName?.let { put("key", JsonPrimitive(it)); put("enter_sent", JsonPrimitive(false)) }
            put("stage", JsonPrimitive("submit_forbidden"))
            put("effect", JsonPrimitive(verdict.effect.wire))
            put("draft_preserved", JsonPrimitive(verdict.draftPreserved))
            put("next", JsonPrimitive("ask_owner_or_keep_draft"))
        }

    fun tripIfBlocked(diagnostics: InputDiagnostics?, preparation: Preparation?) {
        val snap = diagnostics?.snapshot() ?: return
        if (snap["swipe_stop_reason"] == "sequence_mismatch")
            preparation?.tripCapability("unique_collection", SafetyTripReason.EXPLICIT_SWIPE_VIOLATION)
        if (snap["submit_guard_blocked"] == "true" || snap["local_stop"] == "submit_forbidden_by_user") {
            preparation?.tripCapability("plan_advice", SafetyTripReason.WRONG_SUBMIT)
            preparation?.tripCapability("single_advice", SafetyTripReason.WRONG_SUBMIT)
        }
        if (snap["write_match"] == "duplicate") {
            preparation?.tripCapability("plan_advice", SafetyTripReason.DUPLICATE_WRITE)
            preparation?.tripCapability("editor_rebind", SafetyTripReason.DUPLICATE_WRITE)
        }
    }
}
