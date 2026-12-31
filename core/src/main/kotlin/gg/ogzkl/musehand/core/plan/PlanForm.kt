package gg.ogzkl.musehand.core.plan

import gg.ogzkl.musehand.core.command.*

internal class PlanForm(private val phone: PhoneActions, private val clock: Clock, private val typer: TextTyper) {
    internal data class WrittenField(
        val ref: Any?,
        val resourceId: String?,
        val role: String?,
        val bounds: List<Int>,
        val text: String,
        val mirroredInTree: Boolean,
        val nodeIdentity: String? = null,
        val field: TextField? = null,
        val fullDigest: String = WriteProof.digest(text),
        val writeId: String = java.util.UUID.randomUUID().toString(),
    )

    private var committed = 0
    private var context: Pair<String?, Int>? = null
    private val written = mutableListOf<WrittenField>()

    fun reset() {
        committed = 0
        context = null
        written.clear()
    }

    fun hasWrittenFields(): Boolean = written.isNotEmpty()
    val activePkg: String? get() = context?.first
    val activeWindow: Int get() = context?.second ?: -1
    fun writtenFields(): List<WrittenField> = written.toList()

    fun candidates(s: ScreenSnapshot, labels: List<String>, exact: List<ScreenItem>): List<ScreenItem> {
        if (exact.isNotEmpty() || phone.taskAdvice?.feature("stage_batch") == false) return exact
        return listOfNotNull(FormFields.resolve(s, phone.windowId(), labels))
    }

    suspend fun write(s: ScreenSnapshot, found: List<ScreenItem>, text: String, limit: Long, check: () -> Unit): Boolean {
        val long = PlanChars.length(text) > PlanValidator.MAX_TYPED_LENGTH || '\n' in text
        val target = found.singleOrNull()
        if (target == null || !target.editable || target.ref == null ||
            !long && (FormFields.identify(target) == null || phone.taskAdvice?.feature("stage_batch") == false)
        ) {
            if (long || context != null && found.size != 1) throw PlanExecutor.Stop(RunReport.Reason.POLICY)
            return false
        }
        val window = phone.windowId()
        val key = s.packageName to window
        val touch = phone.touchEpoch()
        val rotation = phone.rotation()
        val started = clock.nowMs()
        fun stop(): Nothing = throw PlanExecutor.Stop(RunReport.Reason.INPUT_FAILED)
        fun guard() {
            check()
            if (phone.activePackage() != s.packageName || phone.windowId() != window ||
                phone.touchEpoch() != touch || phone.rotation() != rotation ||
                context?.let { it != key } == true
            ) throw PlanExecutor.Stop(RunReport.Reason.POLICY)
        }
        guard()
        if (!FormFields.safe(s) || target !in FormFields.fields(s, window) || window < 0 ||
            !TargetResolver.isTargetValid(target, s, phone.activePackage(), window)
        ) throw PlanExecutor.Stop(RunReport.Reason.POLICY)
        val d = phone.diagnostics
        val role = FormFields.identify(target)
        d?.mark("batch_role", role?.replace(' ', '_') ?: "long_field")
        val focused = phone.focusedField()
        if (focused == null || !phone.matchesFocus(target, focused)) {
            if (!phone.requestFocus(target)) {
                guard()
                phone.tap(target.centerX, target.centerY, TapKind.Single, target) ?: stop()
            }
        } else d?.mark("batch_focus_reused", true)
        val until = started + minOf(limit, 900L)
        var field = phone.focusedField()
        while (field == null || !phone.matchesFocus(target, field)) {
            guard()
            val left = until - clock.nowMs()
            if (left <= 0) stop()
            phone.awaitChange(clock, phone.lastEventMs(), minOf(60L, left))
            field = phone.focusedField()
        }
        guard()
        if (field.password || !phone.matchesFocus(target, field)) stop()
        // A focus change can insert a modal or replace the editor before writing.
        val fresh = phone.snapshot() ?: stop()
        guard()
        if (!FormFields.safe(fresh) || fresh.packageName != s.packageName ||
            FormFields.fields(fresh, window).count { phone.matchesFocus(it, field) } != 1
        ) stop()
        val writeStart = clock.nowMs()
        var skippedWrite = false
        var verifiedField: TextField? = null
        val writeId = java.util.UUID.randomUUID().toString()
        if (field.incomplete) {
            d?.mark("batch_stop", "incomplete_before")
            stop()
        }
        if (WriteProof.matches(field.text, text)) {
            skippedWrite = true
            d?.mark("batch_skip_write", true)
        } else {
            if (field.text.isNotEmpty()) {
                d?.mark("batch_stop", "nonempty")
                stop()
            }
            val receipt = typer.type(field, text, TypeMethod.chain(null, phone.readiness().imeAccess)!!, true, exactWhole = true, deadline = started + limit)
            d?.mark("field_committed", receipt.committed)
            if (!receipt.committed) {
                if (receipt.stage == "verify") phone.taskAdvice?.pendingWrite?.register(target, text, phone, clock.nowMs(), writeId)
                d?.mark("fill_verified", false)
                stop()
            }
            verifiedField = receipt.field
        }
        guard()
        val current = verifiedField ?: phone.reread(field) ?: stop()
        val readbackMs = if (skippedWrite) 0L else (clock.nowMs() - writeStart).coerceAtLeast(0L)
        val focusOk = verifiedField != null || phone.matchesFocus(target, current) ||
            (current.readOnlyRebound && field.ref != null && current.ref == field.ref)
        if (current.password || !focusOk || !WriteProof.matches(current.text, text)) {
            d?.mark("fill_verified", false)
            d?.mark("fill_readback_ms", readbackMs)
            d?.mark("batch_stop", "readback")
            stop()
        }
        d?.mark("fill_verified", true)
        d?.mark("fill_readback_ms", readbackMs)
        d?.mark("fill_${committed + 1}_write_id", writeId)

        // Capture post-write snapshot to verify previous fields weren't cleared/tampered (#16, P0-1, P0-2).
        val afterSnap = phone.snapshot() ?: stop()
        guard()
        if (!FormFields.safe(afterSnap) || afterSnap.packageName != s.packageName) stop()
        val fieldsAfter = FormFields.fields(afterSnap, window)
        val targetBounds = boundsOf(target)
        for (prev in written) {
            if (matchesWritten(target, prev)) continue
            val matchedPrev = fieldsAfter.filter { matchesWritten(it, prev) }
            if (matchedPrev.size != 1) {
                d?.mark("batch_stop", if (matchedPrev.isEmpty()) "prior_field_lost" else "prior_field_ambiguous")
                stop()
            }
            val live = matchedPrev.single()
            if (!priorFieldIntact(live, prev)) {
                d?.mark("batch_stop", "prior_field_changed")
                stop()
            }
        }
        val selfAfter = fieldsAfter.firstOrNull { phone.matchesFocus(it, current) || boundsOf(it) == targetBounds }
        val fullDigest = WriteProof.digest(text)
        val mirrored = selfAfter != null && !selfAfter.hint &&
            (WriteProof.matches(selfAfter.text, text) ||
                (selfAfter.textClipped && selfAfter.fullTextDigest == fullDigest) ||
                (selfAfter.textClipped && WriteProof.canonical(text).startsWith(WriteProof.canonical(selfAfter.text.removeSuffix("…")))))
        written.removeAll { matchesWritten(target, it) }
        written += WrittenField(target.ref, target.resourceId, role, targetBounds, text, mirrored, target.nodeIdentity, current, fullDigest, writeId)
        context = key
        d?.mark("batch_verified_fields", ++committed)
        val isTitle = role == "note title" ||
            target.resourceId?.contains("title", ignoreCase = true) == true ||
            target.placeholder?.contains("标题", ignoreCase = true) == true
        phone.taskAdvice?.note(s.packageName, text, d, clock.nowMs(), isTitle)
        return true
    }

    private fun boundsOf(item: ScreenItem): List<Int> =
        listOf(item.left.toInt(), item.top.toInt(), item.right.toInt(), item.bottom.toInt())

    private suspend fun priorFieldIntact(live: ScreenItem, prev: WrittenField): Boolean {
        if (live.hint) return !prev.mirroredInTree && prev.text.isEmpty()
        if (live.text.isEmpty()) return !prev.mirroredInTree
        if (!live.textClipped && WriteProof.matches(live.text, prev.text)) return true
        if (live.textClipped && live.fullTextDigest != null) return live.fullTextDigest == prev.fullDigest
        val prevField = prev.field
        if (live.textClipped || prev.text.length > ScreenItems.MAX_CHARS) {
            val fresh = prevField?.let { phone.reread(it) }
            if (fresh != null && !fresh.password && (prevField.ref == null || fresh.ref == prevField.ref)) {
                return WriteProof.matches(fresh.text, prev.text)
            }
            if (live.textClipped) {
                val prefix = live.text.removeSuffix("…")
                return prefix.length >= ScreenItems.MAX_CHARS - 2 &&
                    WriteProof.canonical(prev.text).startsWith(WriteProof.canonical(prefix))
            }
        }
        return if (prev.mirroredInTree) false else WriteProof.matches(live.text, prev.text)
    }

    private fun matchesWritten(item: ScreenItem, prev: WrittenField): Boolean {
        if (prev.ref != null && item.ref != null) return item.ref == prev.ref
        if (prev.nodeIdentity != null && item.nodeIdentity != null) return item.nodeIdentity == prev.nodeIdentity
        val itemRole = FormFields.identify(item)
        if (prev.role != null && itemRole != null && itemRole != prev.role) return false
        if (prev.resourceId != null && item.resourceId != null && item.resourceId != prev.resourceId) return false
        return boundsOf(item) == prev.bounds
    }
}