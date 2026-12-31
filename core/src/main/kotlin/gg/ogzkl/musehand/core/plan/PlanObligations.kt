// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.plan

import gg.ogzkl.musehand.core.command.*
import java.security.MessageDigest

internal fun planDigest(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray()).take(6).joinToString("") { "%02x".format(it) }

internal data class PlanCheckpoint(
    val pending: List<StepObligation>,
    val segment: Int,
    val transition: TransitionOrigin?,
    val query: QueryContext?,
    val openingDigest: String?,
    val rotation: Int,
    val inputEpoch: Long,
)

internal enum class ObligationKind { ACTION_EFFECT, FORM_SAVED, SEARCH_RESULT }

/** Retain only comparison keys for the action's original scope, never an accessibility node. */
internal data class StepObligation(
    val stepIndex: Int,
    val kind: ObligationKind,
    val segmentId: Int,
    val pkg: String?,
    val window: Int,
    val beforeSignature: Int?,
    val present: Set<String>,
    val written: Set<String>,
    val source: RegionTargetKey? = null,
    var satisfied: Boolean = false,
    val writtenDigests: Set<String> = emptySet(),
    val writtenRaw: List<String> = emptyList(),
)

internal class PlanObligations {
    private val items = mutableListOf<StepObligation>()
    var currentSegment: Int = 0
        private set

    fun reset(checkpoint: PlanCheckpoint? = null) {
        items.clear()
        checkpoint?.pending?.mapTo(items) { it.copy() }
        currentSegment = checkpoint?.segment ?: 0
    }

    fun nextSegment() { currentSegment++ }

    fun record(
        index: Int, kind: ObligationKind, before: ScreenSnapshot?, window: Int,
        written: List<String> = emptyList(), source: ScreenItem? = null,
    ) {
        val keys = mutableSetOf<String>()
        before?.items?.forEach { item ->
            if (!item.password && !item.hint && (item.app == null || item.app == before.packageName)) {
                if (item.text.isNotBlank()) keys += ScreenText.fold(item.text)
                item.resourceId?.let {
                    keys += "id:" + it
                    keys += "id:" + it.substringAfterLast('/')
                    keys += "id:id/" + it.substringAfterLast('/')
                }
            }
        }
        val cleanWritten = written.filter { it.isNotBlank() }
        items += StepObligation(
            index, kind, currentSegment, before?.packageName, window,
            before?.let(TreeSignature::of), keys, cleanWritten.map(ScreenText::fold).toSet(),
            source?.let { RegionTargetKey.of(it, before?.packageName, window) },
            writtenDigests = cleanWritten.map(WriteProof::digest).toSet(),
            writtenRaw = cleanWritten,
        )
    }

    // A second unique control can witness an intermediate navigation only when
    // the prior control actually disappeared and the structure changed.
    fun verifyIntermediateTarget(snap: ScreenSnapshot, target: ScreenItem, window: Int) {
        val ob = latest() ?: return
        val origin = ob.source ?: return
        if (ob.kind != ObligationKind.ACTION_EFFECT || ob.pkg == null || ob.pkg != snap.packageName ||
            snap.isLoading() || snap.protectedContent || snap.incomplete || target.editable || target.hint ||
            target.text.isBlank() || ob.beforeSignature == TreeSignature.of(snap)) return
        if (snap.items.any { origin.sameCandidate(RegionTargetKey.of(it, ob.pkg, window)) }) return
        ob.satisfied = snap.items.count { it.text == target.text && it.enabled && !it.hint } == 1
    }

    fun hasUnsatisfied(): Boolean = items.any { !it.satisfied }
    private fun latest() = items.lastOrNull()?.takeIf { !it.satisfied && it.segmentId == currentSegment }
    fun hasUnsatisfiedInCurrentSegment() = items.any { !it.satisfied && it.segmentId == currentSegment }
    fun hasPendingFormSave() = items.any { !it.satisfied && it.kind == ObligationKind.FORM_SAVED }
    fun pending() = items.filter { !it.satisfied }.map { it.copy() }

    fun satisfyBySee(snap: ScreenSnapshot, window: Int, labels: List<String>, searchMatched: Boolean,
                     transitioned: Boolean = false, d: InputDiagnostics? = null): Boolean {
        val ob = latest() ?: return false
        if (ob.pkg == null || snap.packageName != ob.pkg || ob.beforeSignature == TreeSignature.of(snap)) return false
        ob.satisfied = when (ob.kind) {
            ObligationKind.SEARCH_RESULT -> searchMatched
            ObligationKind.FORM_SAVED -> provesFormPersisted(snap, window, ob, d)
            ObligationKind.ACTION_EFFECT -> transitioned || labels.any { label ->
                val key = if (label.startsWith("id:")) label else ScreenText.fold(label)
                key !in ob.present && TargetResolver.matchSelectors(snap, listOf(label)).any {
                    !it.hint && !it.password && (it.windowId == null || it.windowId == window)
                }
            }
        }
        return ob.satisfied
    }

    fun satisfyByGone(snap: ScreenSnapshot, window: Int, labels: List<String>): Boolean {
        val ob = latest() ?: return false
        if (ob.kind != ObligationKind.ACTION_EFFECT || ob.pkg == null || ob.pkg != snap.packageName ||
            ob.window != window || ob.beforeSignature == TreeSignature.of(snap)) return false
        ob.satisfied = labels.any { (if (it.startsWith("id:")) it else ScreenText.fold(it)) in ob.present }
        return ob.satisfied
    }

    companion object {
        private val saveLabels = setOf(
            "保存", "完成", "提交", "发布", "确定", "确认", "保存笔记", "存储",
            "save", "done", "submit", "publish", "confirm", "finish",
        )
        private val persistedSignals = setOf(
            "已保存", "保存成功", "发布成功", "提交成功", "创建成功", "已提交", "已发布",
            "saved", "note saved", "submitted", "published",
        )

        fun isSaveAction(labels: List<String>): Boolean =
            labels.any { ScreenText.fold(it) in saveLabels }

        private fun itemMatchesExpected(item: ScreenItem, expected: String): Boolean {
            if (!item.textClipped && WriteProof.matches(item.text, expected)) return true
            if (item.textClipped && item.fullTextDigest != null) {
                val prefix = item.text.removeSuffix("…")
                return item.fullTextDigest == WriteProof.digest(expected) &&
                    prefix.isNotEmpty() && WriteProof.canonical(expected).startsWith(WriteProof.canonical(prefix))
            }
            return false
        }

        private fun provesFormPersisted(snap: ScreenSnapshot, window: Int, ob: StepObligation, d: InputDiagnostics? = null): Boolean {
            if (snap.incomplete || snap.protectedContent || snap.items.any { it.password || it.dialogPart != null } || snap.isLoading()) return false
            val visible = snap.items.filter {
                !it.editable && !it.hint && !it.password && it.app == ob.pkg &&
                    (it.windowId == null || it.windowId == window)
            }
            if (visible.any { ScreenText.fold(it.text).let { k -> k in persistedSignals && k !in ob.present } }) return true
            val exited = snap.items.none { it.editable }
            if (!exited || ob.writtenRaw.isEmpty()) return false
            val rows = visible.filter { it.row != null && it.listKey != null }.groupBy { Triple(it.windowId, it.listKey, it.row) }
            val rowFullMatch = rows.values.any { row ->
                ob.writtenRaw.all { expected -> row.any { itemMatchesExpected(it, expected) } }
            }
            val detailFullMatch = rows.isEmpty() && ob.writtenRaw.all { expected -> visible.any { itemMatchesExpected(it, expected) } }
            if (rowFullMatch || detailFullMatch) return true
            if (visible.any { item -> ob.writtenRaw.any { itemMatchesExpected(item, it) } }) {
                d?.mark("form_save_candidate", true)
            }
            return false
        }
    }
}
