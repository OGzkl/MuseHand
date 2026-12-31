// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.command.ActionResults.Companion.fail
import gg.ogzkl.musehand.core.plan.PlanChars
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** `phone.type` (DESIGN.md 6.3): optional tap on the field, insert, read back, optional Enter. */
internal class TypeCommand(
    private val phone: PhoneActions,
    private val clock: Clock,
    private val results: ActionResults,
    private val actions: ActionCommands,
) {
    private val typer = TextTyper(phone, clock)

    suspend fun run(p: Params): JsonObject {
        val text = p.string("text")?.takeIf { it.isNotEmpty() } ?: return fail("phone.type requires non-empty text")
        val requested = p.string("method")?.trim()?.ifEmpty { null } ?: "auto"
        val methods = TypeMethod.chain(requested, phone.readiness().imeAccess)
            ?: return fail("unknown method: $requested (use auto, set_text, paste or ime)")
        val fields = linkedMapOf<String, JsonElement>("requested_method" to JsonPrimitive(requested))
        val before = results.signature()
        val start = clock.nowMs()
        val localFlow = LocalSearch(phone, clock)

        val label = p.label()
        val enterRequested = p.flag("enter") == true
        phone.diagnostics?.mark("plan_param_digest", AdviceSignature.typed(text, label, enterRequested))
        phone.diagnostics?.mark("type_enter", enterRequested)
        val x = p.number("x")
        val y = p.number("y")
        val initialPackage = phone.activePackage()
        var initialWindow = phone.windowId()
        var local: LocalSearch.Editor? = null
        var requestedField: ScreenItem? = null
        if (!p.has("ref") && label == null && x == null && y == null && (p.has("index") || p.has("observation_id")))
            return fail("missing focus target")
        val searchLabel = label != null && SearchRegion.entryLabel(listOf(label)) &&
            !TargetFilter.used(p) && listOf("x", "y", "ref", "observation_id", "index", "resource_id", "handle", "frame_id", "image_x", "image_y").none(p::has)
        val key = phone.taskAdvice?.takeEditor()
        val prepared = key?.takeIf { label == null && x == null && y == null &&
            !p.has("ref") && it.valid(phone, clock.nowMs()) }
        val shown = if (prepared != null || (searchLabel && phone.taskAdvice?.feature("local_search") != false)) results.readable() else null
        if (prepared != null) {
            val bar = shown?.let { SearchRegion.entry(it, initialWindow) }
            if (bar == null || !bar.editable || !prepared.matches(bar) || !prepared.valid(phone, clock.nowMs()))
                return fail("prepared editor changed; observe again")
            phone.diagnostics?.mark("local_flow", "prepared")
            local = localFlow.acquire(shown, 650) ?: return fail("no verified search editor")
            requestedField = local.item
        }
        if (searchLabel && shown != null && SearchRegion.entry(shown, initialWindow) != null && shown.packageName == initialPackage &&
            shown.items.none { it.text == label && it != SearchRegion.entry(shown, initialWindow) && (it.editable || it.clickable) }
        ) {
            phone.diagnostics?.mark("local_flow", "type")
            local = localFlow.acquire(shown)
                ?: return fail("search editor unavailable; read screen before retry", fields + ("stage" to JsonPrimitive("focus")))
            initialWindow = local.window
            requestedField = local.item
        } else if (p.has("ref") || label != null || x != null || y != null) {
            if (!p.has("ref") && label == null && (x == null || y == null)) return fail("phone.type needs both x and y, or a label, to tap first")
            val tapped = actions.tap(p, focus = true, search = search@{ snap, ref ->
                if (phone.taskAdvice?.canPrepareSearch() != true || phone.activePackage() != initialPackage ||
                    phone.windowId() != initialWindow || SearchRegion.entry(snap, initialWindow) != ref
                ) return@search fail("ref is not editable")
                phone.diagnostics?.mark("local_flow", "reference")
                val editor = localFlow.acquire(snap) ?: return@search fail("no verified search editor")
                initialWindow = editor.window
                requestedField = editor.item
                local = editor
                gg.ogzkl.musehand.core.link.LinkResult.ok(JsonObject(emptyMap()))
            }) { requestedField = it }
            if (!ActionCommands.isOk(tapped)) return withStage(tapped, "focus")
            tapped["payload"]?.jsonObject?.let { payload ->
                payload["tapped_x"]?.let { fields["tapped_x"] = it }
                payload["tapped_y"]?.let { fields["tapped_y"] = it }
            }
        }

        // Unified LocalSearch write + same-field readback path (#11): skips redundant awaitReferencedField.
        val localEditor = local
        if (localEditor != null) {
            if (phone.activePackage() != initialPackage || phone.windowId() != initialWindow) return fail("input window changed")
            phone.diagnostics?.mark("field_focus", "matched")
            val replacePolicy = if (p.flag("clear") == true) LocalSearch.ReplacePolicy.CLEAR_AND_REPLACE
                else LocalSearch.ReplacePolicy.FORBID_NON_EMPTY
            val writeOut = localFlow.writeAndConfirm(
                e = localEditor, text = text, typer = typer, methods = methods,
                replacePolicy = replacePolicy, exactWhole = true, allowSpaceNormalization = true,
            )
            when (writeOut.reason) {
                "non_empty" -> return fail("search editor already contains text; verify before replacing")
                "context_changed" -> return fail("search editor changed")
                "focus_changed" -> return fail("ref focus changed")
            }
            phone.diagnostics?.mark("field_committed", writeOut.verified)
            fields["method"] = JsonPrimitive(writeOut.method?.wire ?: methods.first().wire)
            fields["length"] = JsonPrimitive(PlanChars.length(text))
            fields["committed"] = JsonPrimitive(writeOut.verified)
            if (writeOut.skippedWrite) fields["already_satisfied"] = JsonPrimitive(true)
            if (!writeOut.verified) {
                fields["stage"] = JsonPrimitive(writeOut.reason ?: "verify")
                return results.finish(start, before, fields, error = "type failed (${writeOut.reason ?: "verify"}). Check the field before retrying.")
            }
            phone.taskAdvice?.filledQuery(localEditor.pkg, text, localEditor.window, clock.nowMs(), localEditor.item.resourceId)
            if (p.flag("enter") == true) {
                val enterVerdict = SubmitGuard.checkEnter(phone, phone.focusedField(), shown, text, initialPackage)
                if (enterVerdict is SubmitVerdict.Blocked) {
                    SubmitGuard.recordBlocked(phone, enterVerdict)
                    fields["enter_sent"] = JsonPrimitive(false)
                    fields["stage"] = JsonPrimitive("submit_forbidden")
                    fields["effect"] = JsonPrimitive(enterVerdict.effect.wire)
                    fields["draft_preserved"] = JsonPrimitive(enterVerdict.draftPreserved)
                    return results.finish(start, before, fields,
                        error = "submit blocked: user requested typing only without submitting")
                }
                val current = localFlow.confirmed(localEditor, text, allowSpaceNormalization = true, requireSafeSnapshot = true)
                phone.diagnostics?.mark("query_readback", current != null)
                if (current == null) {
                    phone.diagnostics?.mark("local_stage", "submit_blocked")
                    fields["enter_sent"] = JsonPrimitive(false)
                    fields["stage"] = JsonPrimitive("verify_before_enter")
                    return results.finish(start, before, fields,
                        error = "text readback did not match expected value; enter skipped, verify field before submitting")
                }
                val via = phone.enter(current)
                if (via != null) phone.taskAdvice?.committedQuery(initialPackage, text, clock.nowMs())
                phone.diagnostics?.mark("local_stage", if (via != null) "submitted" else "submit_blocked")
                fields["enter_sent"] = JsonPrimitive(via != null)
                if (via == null) {
                    fields["stage"] = JsonPrimitive("enter")
                    return results.finish(start, before, fields,
                        error = "enter failed after the text was committed: do not type the text again; tap the send button instead")
                }
            }
            return results.finish(start, before, fields, verified = p.flag("enter") != true, expect = Expectation.from(p))
        }

        val implicit = requestedField == null && !p.has("ref") && label == null && x == null && y == null
        val existing = if (requestedField == null) typer.focused() else null
        if (implicit && existing == null && initialPackage != null && initialWindow >= 0) {
            val snap = results.readable()
            val candidate = snap?.takeIf { !it.incomplete && !it.protectedContent && it.packageName == initialPackage &&
                !ScreenSafety.risky(it.items) && it.items.none { n -> n.password } && !ScreenSafety.privateWindow(it.visiblePackages, initialPackage) }
                ?.items?.singleOrNull { it.editable }
            if (candidate != null && candidate.safeFocus(initialPackage, initialWindow) &&
                phone.focusedField() == null && phone.activePackage() == initialPackage &&
                phone.windowId() == initialWindow && phone.requestFocus(candidate)
            ) {
                requestedField = candidate
                phone.diagnostics?.mark("focus_requested", true)
            }
        }
        val preparedRefHit = p.has("ref") && key != null && requestedField != null && key.valid(phone, clock.nowMs()) &&
            key.matches(requireNotNull(requestedField))
        if (preparedRefHit) phone.diagnostics?.mark("prepared_ref", true)
        val directSearchBox = preparedRefHit ||
            (requestedField != null && SearchEditGuard.isUniqueSearchBox(shown ?: results.readable(), requestedField, initialWindow))
        val field = (requestedField?.let { awaitReferencedField(it, initialPackage, initialWindow, methods, p.flag("clear") == true) }
            ?: existing)
            ?: return fail("no text field has focus: tap the field first (give x,y or label)", fields + ("stage" to JsonPrimitive("focus")))

        if (phone.activePackage() != initialPackage || phone.windowId() != initialWindow)
            return fail("input window changed")
        requestedField?.let {
            if (field.password || !phone.matchesFocus(it, field)) return fail("ref focus changed")
        }
        if (p.flag("skip_duplicate") == true && p.flag("clear") == true && p.flag("enter") != true &&
            !field.password && field.text == text && phone.reread(field)?.let { !it.password && it.ref == field.ref && it.text == text } == true &&
            phone.activePackage() == initialPackage && phone.windowId() == initialWindow
        ) {
            phone.diagnostics?.mark("fill_verified", true)
            phone.diagnostics?.mark("fill_readback_ms", 0L)
            fields["already_satisfied"] = JsonPrimitive(true)
            fields["committed"] = JsonPrimitive(true)
            fields["length"] = JsonPrimitive(PlanChars.length(text))
            return results.finish(start, before, fields, expect = Expectation.from(p))
        }
        phone.diagnostics?.mark("field_focus", if (requestedField != null) "matched" else "current")
        if (directSearchBox && field.text.isNotEmpty() && field.text != text && p.flag("clear") != true)
            return fail("search editor already contains text; verify before replacing")
        val reuse = directSearchBox && !field.password && field.text == text &&
            phone.reread(field)?.let { !it.password && it.ref == field.ref && it.text == text } == true
        if (reuse) fields["already_satisfied"] = JsonPrimitive(true)
        if (reuse) phone.diagnostics?.mark("local_skip_write", true)
        val writeStart = clock.nowMs()
        val outcome = if (reuse) TextTyper.Outcome(null, true)
            else typer.type(field, text, methods, p.flag("clear") == true, exactWhole = directSearchBox, deadline = phone.diagnostics?.responseDeadline ?: Long.MAX_VALUE)
        phone.diagnostics?.mark("field_committed", outcome.committed)
        fields["method"] = JsonPrimitive(outcome.method?.wire ?: methods.first().wire)
        fields["length"] = JsonPrimitive(PlanChars.length(text))
        fields["committed"] = JsonPrimitive(outcome.committed)
        if (!outcome.committed) {
            phone.diagnostics?.mark("fill_verified", false)
            phone.diagnostics?.mark("fill_readback_ms", (clock.nowMs() - writeStart).coerceAtLeast(0L))
            if (outcome.stage == "verify" && !field.password && p.flag("enter") != true) requestedField?.let {
                phone.taskAdvice?.pendingWrite?.register(it, TextInsert.apply(field, text, p.flag("clear") == true).value, phone, clock.nowMs())
            }
            fields["stage"] = JsonPrimitive(outcome.stage ?: "insert")
            val error = if (outcome.maskedPassword) {
                "type failed (insert): this password field already has text that cannot be read; retype the whole password with clear=true"
            } else {
                "type failed (${outcome.stage}). Check the field before retrying."
            }
            return results.finish(start, before, fields, error = error)
        }
        val reread = if (p.flag("enter") == true) phone.reread(field) else (outcome.field ?: phone.reread(field))
        val expectedAfter = if (directSearchBox || p.flag("clear") == true) text else TextInsert.apply(field, text, false).value
        val (matchedReadback, normalizedReadback) = if (reread != null && !field.password && !reread.password)
            if (directSearchBox) SearchEditGuard.matchesExpected(reread.text, expectedAfter, allowSpaceNormalization = true)
            else WriteProof.matches(reread.text, expectedAfter) to false
            else (field.password to false)
        val sameTarget = reread != null && phone.activePackage() == initialPackage && phone.windowId() == initialWindow &&
            (field.ref == null || reread.ref == field.ref) &&
            (requestedField == null || field.password || phone.matchesFocus(requestedField, reread) ||
                reread.readOnlyRebound && p.flag("enter") != true && field.ref != null)
        val verifiedReadback = sameTarget && (matchedReadback || field.password)
        phone.diagnostics?.mark("fill_verified", verifiedReadback)
        phone.diagnostics?.mark("fill_readback_ms", if (reuse) 0L else (clock.nowMs() - writeStart).coerceAtLeast(0L))
        if (normalizedReadback) phone.diagnostics?.mark("query_readback_normalized", true)
        if (directSearchBox && verifiedReadback) {
            phone.taskAdvice?.filledQuery(initialPackage, text, initialWindow, clock.nowMs(), requestedField?.resourceId ?: field.resourceId)
        }
        if (!field.password && NotePersistence().isNoteApp(initialPackage) &&
            sameTarget && WriteProof.matches(reread.text, expectedAfter)
        ) {
            phone.diagnostics?.mark("note_readback", true)
            val isTitle = requestedField?.let { r ->
                r.text.contains("标题", true) || r.placeholder?.contains("标题", true) == true ||
                    r.resourceId?.contains("title", true) == true
            } == true
            phone.taskAdvice?.note(initialPackage, expectedAfter, phone.diagnostics, clock.nowMs(), isTitle)
        }
        if (p.flag("enter") == true) {
            val enterVerdict = SubmitGuard.checkEnter(phone, reread ?: field, shown, text, initialPackage)
            if (enterVerdict is SubmitVerdict.Blocked) {
                SubmitGuard.recordBlocked(phone, enterVerdict)
                fields["enter_sent"] = JsonPrimitive(false)
                fields["stage"] = JsonPrimitive("submit_forbidden")
                fields["effect"] = JsonPrimitive(enterVerdict.effect.wire)
                fields["draft_preserved"] = JsonPrimitive(enterVerdict.draftPreserved)
                return results.finish(start, before, fields, error = SubmitGuard.blockedError(enterVerdict))
            }
            phone.diagnostics?.mark("query_readback", verifiedReadback)
            if (!verifiedReadback || reread?.readOnlyRebound == true) {
                fields["enter_sent"] = JsonPrimitive(false)
                fields["stage"] = JsonPrimitive("verify_before_enter")
                return results.finish(start, before, fields,
                    error = "text readback did not match expected value; enter skipped, verify field before submitting")
            }
            val via = reread?.takeIf { sameTarget && !it.readOnlyRebound }?.let { phone.enter(it) }
            if (via != null && matchedReadback) phone.taskAdvice?.committedQuery(initialPackage, text, clock.nowMs())
            fields["enter_sent"] = JsonPrimitive(via != null)
            if (via == null) {
                fields["stage"] = JsonPrimitive("enter")
                return results.finish(start, before, fields,
                    error = "enter failed after the text was committed: do not type the text again; tap the send button instead")
            }
        }
        if (!verifiedReadback && p.flag("enter") != true) {
            fields["committed"] = JsonPrimitive(false)
            fields["stage"] = JsonPrimitive("verify")
            phone.diagnostics?.mark("field_committed",false)
            return results.finish(start,before,fields,error="Write accepted but unverified. Inspect the field; do not repeat.")
        }
        return results.finish(start, before, fields, verified = p.flag("enter") != true, expect = Expectation.from(p))
    }

    // Some IMEs briefly replace the input connection after focus. Never retry a write.
    private suspend fun awaitReferencedField(
        target: ScreenItem,
        pkg: String?,
        window: Int,
        methods: List<TypeMethod>,
        clear: Boolean,
    ): TextField? {
        val until = clock.nowMs() + 650
        val needsImeSettle = methods.firstOrNull() == TypeMethod.IME || (!clear && TypeMethod.IME in methods)
        while (phone.activePackage() == pkg && phone.windowId() == window) {
            val epoch = phone.inputEpoch()
            val field = phone.focusedField()
            if (field != null && !field.password && phone.matchesFocus(target, field)) {
                if (target.focused || phone.keyboardSuppressed) return field
                val settleMs = if (needsImeSettle) 120L else 40L
                val seen = phone.lastEventMs()
                phone.awaitChange(clock, seen, settleMs)
                if (epoch == phone.inputEpoch() && phone.matchesFocus(target, field))
                    phone.reread(field)?.let { return it }
            }
            if (clock.nowMs() >= until) break
            val seen = phone.lastEventMs()
            phone.awaitChange(clock, seen, 40)
        }
        return null
    }

    private fun withStage(result: JsonObject, stage: String): JsonObject {
        val payload = (result["payload"] as? JsonObject).orEmpty() + ("stage" to JsonPrimitive(stage))
        return JsonObject(result + ("payload" to JsonObject(payload)))
    }
}

internal fun ScreenItem.safeFocus(pkg: String, window: Int) =
    editable && enabled && !focused && !password && !guardedClick && ref != null &&
        app == pkg && windowId == window && (hint || text.isEmpty())