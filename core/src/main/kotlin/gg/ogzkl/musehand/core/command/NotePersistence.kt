// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

/**
 * Separates note/document editing, submission and persistence evidence (#13):
 * - Typing into an editor only produces [Stage.DRAFT_EDITED], never [Stage.PERSISTED].
 * - Supports single-line and short notes as well as multi-line notes.
 * - Requires post-edit persistence proof (exited editor + matching body & title in viewer/list,
 *   or newly added list entry with complete matching body) rather than title-only matching or
 *   editor-field visibility.
 */
internal class NotePersistence {
    enum class Stage(val wire: String) {
        NONE("none"),
        DRAFT_EDITED("draft_edited"),
        SUBMITTED("submitted"),
        PERSISTED("persisted"),
    }

    private var pkg: String? = null
    private var titleFingerprint: String? = null
    private var bodyLines: List<String> = emptyList()
    private var editedAt: Long = 0L
    private var priorScope: Triple<String?,Int?,String?>? = null
    private fun scope(s: ScreenSnapshot) = Triple(s.packageName,s.activeWindow,s.items.mapNotNull { it.listKey }.distinct().singleOrNull())
    private fun editor(n: ScreenItem) = n.editable && (n.focused || !Regex("search|搜索", RegexOption.IGNORE_CASE)
        .containsMatchIn(listOf(n.placeholder,n.resourceId,n.description,n.text.takeIf { n.hint }).joinToString(" ")))
    private var priorListSnapshot: Set<String> = emptySet()
    var stage: Stage = Stage.NONE
        private set

    fun reset() {
        pkg = null
        titleFingerprint = null
        bodyLines = emptyList()
        editedAt = 0L
        priorListSnapshot = emptySet(); priorScope = null
        stage = Stage.NONE
    }

    fun isNoteApp(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        if (packageName in KNOWN_NOTE_PACKAGES) return true
        val lower = packageName.lowercase()
        return lower.contains("note") || lower.contains("memo") || lower.contains("keep") ||
            lower.contains("notion") || lower.contains("flomo") || lower.contains("obsidian") ||
            lower.contains("evernote") || lower.contains("yinxiang") || lower.contains("youdao")
    }

    /** Records an editor readback after typing: only advances to DRAFT_EDITED, never PERSISTED. */
    fun recordDraft(packageName: String?, text: String, nowMs: Long, isTitleField: Boolean = false) {
        if (packageName.isNullOrBlank() || text.isBlank()) return
        if (text.length > 32000) { reset(); return }
        if (pkg != packageName || stage == Stage.PERSISTED) {
            titleFingerprint = null
            bodyLines = emptyList()
        }
        pkg = packageName
        editedAt = nowMs
        if (isTitleField) titleFingerprint = normalize(text)
        else bodyLines = WriteProof.canonical(text).split('\n')
        stage = Stage.DRAFT_EDITED
    }

    /** Records an explicit save/done/confirm button tap on a note screen. */
    fun recordSubmitAction(packageName: String?, label: String?, nowMs: Long) {
        if (packageName == null || packageName != pkg || stage == Stage.NONE) return
        val text = label?.trim().orEmpty()
        if (SAVE_ACTION.containsMatchIn(text)) {
            editedAt = nowMs
            if (stage == Stage.DRAFT_EDITED) stage = Stage.SUBMITTED
        }
    }

    /** Captures pre-edit note list titles so we can distinguish a newly persisted note from an old same-title one. */
    fun observePreEditList(snap: ScreenSnapshot) {
        if (stage != Stage.NONE || !isNoteApp(snap.packageName)) return
        if (snap.keyboardVisible || snap.items.any(::editor) || snap.incomplete || snap.protectedContent ||
            snap.items.any { it.password || it.textClipped } || scope(snap).third == null) return
        priorScope = scope(snap)
        priorListSnapshot = snap.items
            .filter { it.app == snap.packageName && !it.editable && it.text.isNotBlank() }
            .map { normalize(it.text) }
            .filter { it.length >= 2 }
            .distinct()
            .toSet()
    }

    /**
     * Evaluates a post-action snapshot for persistence proof.
     * Rules:
     * - Still inside an editable field or keyboard open -> stays DRAFT_EDITED / SUBMITTED (not persisted).
     * - Title-only match without body evidence when body was written -> NOT persisted!
     * - Non-editable detail view showing BOTH title (if set) AND all body lines (or full single-line body) -> PERSISTED.
     * - Non-editable list view after leaving editor showing a newly appearing entry with complete body -> PERSISTED.
     */
    fun verifyScreen(snap: ScreenSnapshot, nowMs: Long, d: InputDiagnostics?): Stage {
        if (stage == Stage.NONE || pkg == null) return stage
        if (snap.packageName != pkg || nowMs - editedAt !in 0L..90_000L) return stage
        if (snap.incomplete || snap.protectedContent || snap.items.any { it.password }) return stage

        val hasActiveEditor = snap.keyboardVisible || snap.items.any { it.app == pkg && it.editable && it.focused }
        val hasAnyEditor = snap.items.any { it.app == pkg && editor(it) }
        if (hasActiveEditor || hasAnyEditor) {
            d?.mark("note_stage", stage.wire)
            return stage
        }

        val expected = bodyLines.joinToString("\n")
        val expectedDigest = if (expected.isNotEmpty()) WriteProof.digest(expected) else null
        fun matchesBody(item: ScreenItem): Boolean {
            if (expected.isEmpty()) return false
            if (!item.textClipped) return WriteProof.matches(item.text, expected)
            val digest = item.fullTextDigest ?: return false
            val prefix = item.text.removeSuffix("…")
            return digest == expectedDigest && prefix.isNotEmpty() && WriteProof.canonical(expected).startsWith(WriteProof.canonical(prefix))
        }
        val candidates = snap.items.filter { it.app == pkg && !it.editable && !it.password && !it.hint &&
            (!it.textClipped || it.fullTextDigest != null) &&
            (snap.activeWindow == null || it.windowId == snap.activeWindow) }
        val titleOk = titleFingerprint == null || candidates.count { !it.textClipped && normalize(it.text) == titleFingerprint } == 1
        val bodyOk = expected.isNotEmpty() && candidates.any(::matchesBody)
        val rows = candidates.filter { it.row != null && it.listKey != null }.groupBy { Triple(it.windowId, it.listKey, it.row) }
        val matchingRows = rows.values.filter { row ->
            row.any(::matchesBody) &&
                (titleFingerprint == null || row.any { !it.textClipped && normalize(it.text) == titleFingerprint })
        }
        val fresh = priorScope == scope(snap) && priorListSnapshot.isNotEmpty() &&
            normalize(expected) !in priorListSnapshot && titleFingerprint !in priorListSnapshot
        val newRow = matchingRows.size == 1 && fresh && candidates.count(::matchesBody) == 1
        val detail = stage == Stage.SUBMITTED && rows.isEmpty() && candidates.none { it.listKey != null || it.row != null } &&
            candidates.map { it.windowId }.distinct().size == 1 && candidates.count(::matchesBody) == 1
        if (titleOk && bodyOk && (newRow || detail)) {
            if (d?.enabled("note_evidence") == false) { d.mark("note_shadow_match",true); return stage }
            stage = Stage.PERSISTED
            d?.mark("note_stage", stage.wire)
            d?.mark("note_content_reobserved", true)
            return stage
        }
        if (titleFingerprint != null && titleOk && fresh && d?.enabled("note_evidence") != false &&
            rows.values.count { row -> row.any { normalize(it.text) == titleFingerprint } } == 1) d?.mark("note_candidate_visible", true)

        // Check if title matched alone without body: explicitly mark as unverified body!
        if (titleOk && !bodyOk && bodyLines.isNotEmpty()) {
            d?.mark("note_title_only", true)
        }
        d?.mark("note_stage", stage.wire)
        return stage
    }

    private fun normalize(s: String): String = s.trim().replace(Regex("\\s+"), " ")

    companion object {
        private val KNOWN_NOTE_PACKAGES = setOf(
            "com.miui.notes",
            "com.google.android.keep",
            "com.huawei.notepad",
            "com.android.notes",
            "com.samsung.android.app.notes",
            "com.coloros.note",
            "com.vivo.notes",
            "com.oneplus.note",
            "com.meizu.notepaper",
        )
        private val SAVE_ACTION = Regex("""保存|完成|确定|提交|发布|save|done|confirm""", RegexOption.IGNORE_CASE)
    }
}
