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

        val label = p.label()
        val x = p.number("x")
        val y = p.number("y")
        val initialPackage = phone.activePackage()
        var initialWindow = phone.windowId()
        var local:LocalSearch.Editor?=null
        var requestedField: ScreenItem? = null
        if (!p.has("ref") && label == null && x == null && y == null && (p.has("index") || p.has("observation_id")))
            return fail("missing focus target")
        val searchLabel=label!=null && SearchRegion.entryLabel(listOf(label)) &&
            !TargetFilter.used(p) && listOf("x","y","ref","observation_id","index","resource_id","handle","frame_id","image_x","image_y").none(p::has)
        val key=phone.taskAdvice?.takeEditor()
        val prepared=key?.takeIf { label==null && x==null && y==null &&
            !p.has("ref") && it.valid(phone,clock.nowMs()) }
        val shown=if(prepared!=null || (searchLabel && phone.taskAdvice?.feature("local_search")!=false)) results.readable() else null
        if(prepared!=null) {
            val bar=shown?.let { SearchRegion.entry(it,initialWindow) }
            if(bar==null || !bar.editable || !prepared.matches(bar) || !prepared.valid(phone,clock.nowMs()))
                return fail("prepared editor changed; observe again")
            phone.diagnostics?.mark("local_flow","prepared")
            local=LocalSearch(phone,clock).acquire(shown,650)
                ?: return fail("no verified search editor")
            requestedField=requireNotNull(local).item
        }
        if(searchLabel && shown!=null && SearchRegion.entry(shown,initialWindow)!=null && shown.packageName==initialPackage &&
            shown.items.none { it.text==label && it!=SearchRegion.entry(shown,initialWindow) && (it.editable || it.clickable) }) {
            phone.diagnostics?.mark("local_flow","type")
            local=LocalSearch(phone,clock).acquire(shown)
                ?: return fail("search editor unavailable; read screen before retry",fields+("stage" to JsonPrimitive("focus")))
            initialWindow=requireNotNull(local).window
            requestedField=requireNotNull(local).item
        } else if (p.has("ref") || label != null || x != null || y != null) {
            if (!p.has("ref") && label == null && (x == null || y == null)) return fail("phone.type needs both x and y, or a label, to tap first")
            val tapped = actions.tap(p, focus = true, search = search@{ snap,ref ->
                if(phone.taskAdvice?.canPrepareSearch()!=true || phone.activePackage()!=initialPackage ||
                    phone.windowId()!=initialWindow || SearchRegion.entry(snap,initialWindow)!=ref)
                    return@search fail("ref is not editable")
                phone.diagnostics?.mark("local_flow","reference")
                val editor=LocalSearch(phone,clock).acquire(snap) ?: return@search fail("no verified search editor")
                initialWindow=editor.window
                requestedField=editor.item
                local=editor
                gg.ogzkl.musehand.core.link.LinkResult.ok(JsonObject(emptyMap()))
            }) { requestedField = it }
            if (!ActionCommands.isOk(tapped)) return withStage(tapped, "focus")
            tapped["payload"]?.jsonObject?.let { payload ->
                payload["tapped_x"]?.let { fields["tapped_x"] = it }
                payload["tapped_y"]?.let { fields["tapped_y"] = it }
            }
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
                phone.windowId() == initialWindow && phone.requestFocus(candidate)) {
                requestedField = candidate
                phone.diagnostics?.mark("focus_requested", true)
            }
        }
        val preparedRefHit = p.has("ref") && key!=null && requestedField!=null && key.valid(phone,clock.nowMs()) &&
            key.matches(requireNotNull(requestedField))
        if(preparedRefHit) phone.diagnostics?.mark("prepared_ref",true)
        val directSearchBox = local != null || preparedRefHit ||
            (requestedField != null && SearchEditGuard.isUniqueSearchBox(shown ?: results.readable(), requestedField, initialWindow))
        val field = (requestedField?.let { awaitReferencedField(it, initialPackage, initialWindow, methods, p.flag("clear") == true) }
            ?: existing)
            ?: return fail("no text field has focus: tap the field first (give x,y or label)", fields + ("stage" to JsonPrimitive("focus")))

        if (phone.activePackage() != initialPackage || phone.windowId() != initialWindow)
            return fail("input window changed")
        requestedField?.let {
            if (field.password || !phone.matchesFocus(it, field)) return fail("ref focus changed")
        }
        if (p.flag("skip_duplicate")==true && p.flag("clear")==true && p.flag("enter")!=true &&
            !field.password && field.text==text && phone.reread(field)?.let { !it.password && it.ref==field.ref && it.text==text }==true &&
            phone.activePackage()==initialPackage && phone.windowId()==initialWindow) {
            fields["already_satisfied"]=JsonPrimitive(true)
            fields["committed"]=JsonPrimitive(true)
            fields["length"]=JsonPrimitive(PlanChars.length(text))
            return results.finish(start,before,fields,expect=Expectation.from(p))
        }
        phone.diagnostics?.mark("field_focus",if(requestedField!=null) "matched" else "current")
        if(directSearchBox && field.text.isNotEmpty() && field.text!=text && p.flag("clear")!=true)
            return fail("search editor already contains text; verify before replacing")
        val reuse = directSearchBox && !field.password && field.text==text &&
            phone.reread(field)?.let { !it.password && it.ref==field.ref && it.text==text } == true
        if(local!=null && (phone.touchEpoch()!=local?.touch || phone.windowId()!=initialWindow))
            return fail("search editor changed")
        if(reuse) fields["already_satisfied"]=JsonPrimitive(true)
        if(reuse) phone.diagnostics?.mark("local_skip_write",true)
        val outcome = if(reuse) TextTyper.Outcome(null,true)
            else typer.type(field, text, methods, p.flag("clear") == true, exactWhole = directSearchBox)
        phone.diagnostics?.mark("field_committed",outcome.committed)
        if(local!=null && outcome.committed) phone.diagnostics?.mark("local_stage","filled")
        fields["method"] = JsonPrimitive(outcome.method?.wire ?: methods.first().wire)
        fields["length"] = JsonPrimitive(PlanChars.length(text))
        fields["committed"] = JsonPrimitive(outcome.committed)
        if (!outcome.committed) {
            fields["stage"] = JsonPrimitive(outcome.stage ?: "insert")
            val error = if (outcome.maskedPassword) {
                "type failed (insert): this password field already has text that cannot be read; retype the whole password with clear=true"
            } else {
                "type failed (${outcome.stage}). Check the field before retrying."
            }
            return results.finish(start, before, fields, error = error)
        }
        if (!field.password && NotePersistence().isNoteApp(initialPackage) &&
            phone.activePackage() == initialPackage && phone.windowId() == initialWindow &&
            phone.reread(field)?.let { !it.password && it.ref == field.ref && it.text.contains(text) } == true) {
            phone.diagnostics?.mark("note_readback", true)
            val isTitle = requestedField?.let { r ->
                r.text.contains("标题", true) || r.placeholder?.contains("标题", true) == true ||
                    r.resourceId?.contains("title", true) == true
            } == true
            phone.taskAdvice?.note(initialPackage, text, phone.diagnostics, clock.nowMs(), isTitle)
        }
        if (p.flag("enter") == true) {
            val current = if(local!=null) LocalSearch(phone,clock).confirmed(requireNotNull(local),text) else phone.reread(field)
            val expectedAfter = if (directSearchBox || p.flag("clear") == true) text else TextInsert.apply(field, text, false).value
            val (matched, normalized) = if (current != null && !field.password && !current.password)
                SearchEditGuard.matchesExpected(current.text, expectedAfter, allowSpaceNormalization = true)
                else (false to false)
            val sameTarget = current != null && phone.activePackage()==initialPackage && phone.windowId()==initialWindow &&
                (field.ref==null || current.ref==field.ref)
            val queryMatches = sameTarget && (matched || field.password)
            phone.diagnostics?.mark("query_readback",queryMatches)
            if (normalized) phone.diagnostics?.mark("query_readback_normalized", true)
            if (!queryMatches) {
                if(local!=null) phone.diagnostics?.mark("local_stage","submit_blocked")
                fields["enter_sent"] = JsonPrimitive(false)
                fields["stage"] = JsonPrimitive("verify_before_enter")
                return results.finish(start, before, fields,
                    error = "text readback did not match expected value; enter skipped, verify field before submitting")
            }
            val via = current?.takeIf { sameTarget }?.let { phone.enter(it) }
            if(via!=null && matched) phone.taskAdvice?.committedQuery(initialPackage,text,clock.nowMs())
            if(local!=null) phone.diagnostics?.mark("local_stage",if(via!=null) "submitted" else "submit_blocked")
            fields["enter_sent"] = JsonPrimitive(via != null)
            if (via == null) {
                fields["stage"] = JsonPrimitive("enter")
                return results.finish(start, before, fields,
                    error = "enter failed after the text was committed: do not type the text again; tap the send button instead")
            }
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
                // Keyboard windows can replace the connection without changing the focused node.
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
