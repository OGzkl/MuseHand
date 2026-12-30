// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

/**
 * Separates note/document editing, submission and persistence evidence (#13):
 * - Typing into an editor only produces [Stage.DRAFT_EDITED], never [Stage.PERSISTED].
 * - Supports single-line and short notes as well as multi-line notes.
 * - Requires post-edit persistence proof (exited editor + matching body & title in viewer/list,
 *   or newly added list entry with matching snippet/count) rather than title-only matching or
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
    private var rawCompact: String = ""
    private var editedAt: Long = 0L
    private var priorListSnapshot: Set<String> = emptySet()
    var stage: Stage = Stage.NONE
        private set

    fun reset() {
        pkg = null
        titleFingerprint = null
        bodyLines = emptyList()
        rawCompact = ""
        editedAt = 0L
        priorListSnapshot = emptySet()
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
        val normalizedLines = text.take(32_000).lineSequence()
            .map { normalize(it) }
            .filter { it.isNotEmpty() }
            .take(500)
            .toList()
        if (normalizedLines.isEmpty()) return
        if (pkg != packageName) {
            titleFingerprint = null
            bodyLines = emptyList()
            rawCompact = ""
        }
        pkg = packageName
        editedAt = nowMs
        if (isTitleField || (normalizedLines.size == 1 && titleFingerprint == null && bodyLines.isEmpty())) {
            if (isTitleField) {
                titleFingerprint = normalizedLines.first()
            } else {
                // Single-line short note: treat as full body content (never ignored by >=2 lines rule).
                bodyLines = normalizedLines
                rawCompact = normalizedLines.first()
            }
        } else {
            if (titleFingerprint == null && normalizedLines.size >= 2) {
                titleFingerprint = normalizedLines.first()
                bodyLines = normalizedLines.drop(1)
            } else {
                bodyLines = (bodyLines + normalizedLines).distinct().take(500)
            }
            rawCompact = normalizedLines.joinToString(" ").take(240)
        }
        if (stage == Stage.NONE) stage = Stage.DRAFT_EDITED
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
        if (snap.items.any { it.editable }) return
        priorListSnapshot = snap.items
            .filter { it.app == snap.packageName && it.text.isNotBlank() }
            .map { normalize(it.text) }
            .filter { it.length >= 2 }
            .take(120)
            .toSet()
    }

    /**
     * Evaluates a post-action snapshot for persistence proof.
     * Rules:
     * - Still inside an editable field or keyboard open -> stays DRAFT_EDITED / SUBMITTED (not persisted).
     * - Title-only match without body evidence when body was written -> NOT persisted!
     * - Non-editable detail view showing BOTH title (if set) AND all body lines (or full single-line body) -> PERSISTED.
     * - Non-editable list view after leaving editor showing a newly appearing entry with body snippet -> PERSISTED.
     */
    fun verifyScreen(snap: ScreenSnapshot, nowMs: Long, d: InputDiagnostics?): Stage {
        if (stage == Stage.NONE || pkg == null) return stage
        if (snap.packageName != pkg || nowMs - editedAt !in 0L..90_000L) return stage
        if (snap.incomplete || snap.protectedContent || snap.items.any { it.password }) return stage

        val hasActiveEditor = snap.keyboardVisible || snap.items.any { it.app == pkg && it.editable && it.focused }
        val hasAnyEditor = snap.items.any { it.app == pkg && it.editable }
        if (hasActiveEditor || hasAnyEditor) {
            d?.mark("note_stage", stage.wire)
            return stage
        }

        val visibleTexts = snap.items
            .filter { it.app == pkg && it.text.isNotBlank() }
            .flatMap { it.text.take(32_000).lines() }
            .map { normalize(it) }
            .filter { it.isNotEmpty() }
            .toList()
        val joinedVisible = visibleTexts.joinToString("\n")
        val titleOk = titleFingerprint == null || visibleTexts.any { it.contains(titleFingerprint!!) }
        val bodyOk = when {
            bodyLines.isEmpty() -> false
            bodyLines.size == 1 -> visibleTexts.any { it.contains(bodyLines.first()) }
            else -> bodyLines.all { line ->
                visibleTexts.any { v -> v == line || v.contains(line) }
            }
        }

        // Reject title-only match when body was written.
        if (titleOk && bodyOk) {
            val looksNewOrReopened = stage == Stage.SUBMITTED ||
                visibleTexts.any { it !in priorListSnapshot && bodyLines.any { b -> it.contains(b.take(24)) } } ||
                (bodyLines.size >= 1 && joinedVisible.length >= rawCompact.length)
            if (looksNewOrReopened) {
                stage = Stage.PERSISTED
                d?.mark("note_stage", stage.wire)
                d?.mark("note_content_reobserved", true)
                return stage
            }
        }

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
