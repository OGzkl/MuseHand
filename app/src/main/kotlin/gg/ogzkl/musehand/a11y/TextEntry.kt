// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.a11y

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.text.InputType
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import gg.ogzkl.musehand.core.command.TextField
import gg.ogzkl.musehand.museHand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Text entry into the focused field: set_text, paste and the accessibility input method (DESIGN.md 6.3). */
class TextEntry(private val service: AccessibilityService,
    private val diagnostics: gg.ogzkl.musehand.core.command.InputDiagnostics? = null) {
    private fun sending(method: String): Boolean {
        val d = diagnostics ?: return true
        val app = service.museHand
        if (app.prefs.policy.value.paused || d.inputGeneration?.let { it != app.actionGate.generation } == true)
            return false
        d.mark("text_backend", method)
        d.mark("dispatch_ms", android.os.SystemClock.uptimeMillis())
        return true
    }
    private data class Session(val node: AccessibilityNodeInfo, val service: AccessibilityService, val epoch: Long,
        val touch: Long, val area: android.graphics.Rect, val id: String?, val pkg: String?,
        val generation: Long, val rotation: Int, val window: Int)
    private val touch get() = (service as? PilotAccessibilityService)?.touchEpoch ?: -1L
    private fun bounds(n: AccessibilityNodeInfo) = android.graphics.Rect().also(n::getBoundsInScreen)
    private val epoch get() = (service as? PilotAccessibilityService)?.inputEpoch ?: 0L

    internal fun current(field: TextField): AccessibilityNodeInfo? {
        if (field.readOnlyRebound) return null
        val session = field.ref as? Session ?: return null
        val node = session.node
        if (session.service !== service || session.epoch != epoch || !node.refresh() ||
            !node.isEditable || !node.isEnabled || !node.isFocused || node.privateData != field.password ||
            node.windowId != service.rootInActiveWindow?.windowId ||
            node != service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) || session.epoch != epoch) return null
        return node
    }
    private fun enrichRichField(node: AccessibilityNodeInfo, raw: TextField, keepRef: Any?): TextField {
        if (raw.password || raw.text.isNotEmpty() || node.childCount == 0) return raw.copy(ref = keepRef)
        val enabled = diagnostics?.enabled("editor_rebind") != false
        val shadow = diagnostics?.shadow("editor_rebind") == true
        if (!enabled && !shadow) return raw.copy(ref = keepRef)
        val body = paragraphs(node)
        diagnostics?.mark("rich_read", if (body == null) "incomplete" else "ordered")
        if (body == null) return raw.copy(ref = keepRef, incomplete = enabled)
        return raw.copy(ref = keepRef, text = if (enabled) body else "", incomplete = false)
    }

    fun focused(): TextField? {
        val node = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return null
        if (!node.isEditable || !node.isEnabled || node.windowId != service.rootInActiveWindow?.windowId) return null
        val raw = field(node)
        return enrichRichField(node, raw, raw.ref)
    }

    fun reread(field: TextField): TextField? {
        val original = field.ref as? Session ?: return null
        val live = current(field)
        val node = live ?: rebind(original, field) ?: return null
        val raw = field(node).copy(readOnlyRebound = live == null)
        return enrichRichField(node, raw, field.ref)
    }

    // Never grant the replacement a write handle. The original Session remains invalid for current().
    private fun rebind(old: Session, field: TextField): AccessibilityNodeInfo? {
        val d = diagnostics ?: return null
        if (field.password || old.service !== service || old.id.isNullOrBlank() || old.pkg.isNullOrBlank() ||
            old.area.isEmpty || old.touch != touch || epoch != old.epoch || old.generation != service.museHand.actionGate.generation ||
            old.rotation != service.resources.configuration.orientation || !d.enabled("editor_rebind") && !d.shadow("editor_rebind")) return null
        val root = service.rootInActiveWindow ?: return null
        if (root.windowId != old.window || root.packageName?.toString() != old.pkg) return null
        val node = root.findAccessibilityNodeInfosByViewId(old.id).singleOrNull() ?: return null
        if (!node.isEditable || !node.isEnabled || !node.isVisibleToUser || !node.isFocused || node.privateData ||
            node.windowId != old.window || node.packageName?.toString() != old.pkg || bounds(node) != old.area ||
            node.className?.toString() != field.className || node != service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ||
            old.touch != touch || old.epoch != epoch || old.generation != service.museHand.actionGate.generation) return null
        d.mark("editor_rebind_candidate",true)
        return node.takeIf { d.enabled("editor_rebind") }
    }

    private fun paragraphs(node: AccessibilityNodeInfo): String? {
        val info = node.collectionInfo ?: return null
        if (node.isScrollable || info.columnCount != 1 || info.rowCount !in 1..128 || info.rowCount != node.childCount) return null
        val rows = sortedMapOf<Int,String>()
        val region = bounds(node)
        for (i in 0 until info.rowCount) {
            val n = node.getChild(i) ?: return null
            val item = n.collectionItemInfo ?: return null
            if (n.parent != node || n.windowId != node.windowId || n.packageName != node.packageName ||
                !n.isVisibleToUser || !region.contains(bounds(n)) || n.privateData || n.isEditable || n.isClickable ||
                n.isShowingHintText || n.childCount != 0 || item.rowSpan != 1 || item.columnIndex != 0 ||
                item.rowIndex !in 0 until info.rowCount || item.rowIndex in rows) return null
            rows[item.rowIndex] = n.text?.toString()?.takeIf { it.length <= 32000 && !it.endsWith("…") } ?: return null
        }
        return rows.values.joinToString("\n").takeIf { it.length <= 32000 }
    }

    fun setText(field: TextField, value: String, caret: Int): Boolean {
        val node = current(field) ?: return false
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }
        if (!sending("set_text") || !node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return false
        if (current(field) != null) select(node, caret, caret)
        return true
    }

    /**
     * The clip is marked sensitive (Android 13+) so the system does not preview it. A password is taken off the
     * clipboard as soon as it is pasted: the paste reads the clip while the action runs, and below Android 13 the
     * keyboard's clipboard history would otherwise keep it in plain text.
     */
    suspend fun paste(field: TextField, text: String, replaceAll: Boolean): Boolean {
        val node = current(field) ?: return false
        val clip = ClipData.newPlainText("MuseHand", text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        }
        val clipboard = service.getSystemService(ClipboardManager::class.java)
        val set = withContext(Dispatchers.Main) { runCatching { clipboard.setPrimaryClip(clip) }.isSuccess }
        if (!set) return false
        val pasted = current(field) != null && (!replaceAll || select(node, 0, field.text.length)) &&
            current(field) != null && sending("paste") && node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        if (field.password || node.privateData) withContext(Dispatchers.Main) { runCatching { clear(clipboard) } }
        return pasted
    }

    private fun clear(clipboard: ClipboardManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) clipboard.clearPrimaryClip() else clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
    }

    fun imeCommit(field: TextField, text: String, replaceAll: Boolean): Boolean {
        if (current(field) == null) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        val connection = service.inputMethod?.currentInputConnection ?: return false
        if (replaceAll && !sending("selection")) return false
        if (replaceAll) connection.setSelection(0, field.text.length)
        if (current(field) == null) return false
        if (!sending("ime")) return false
        connection.commitText(text, 1, null)
        return true
    }

    /** The field's own Enter action (Send, Search, Next…), else an Enter key from the input method. */
    fun enter(field: TextField): String? {
        val node = current(field) ?: return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val imeEnter = AccessibilityAction.ACTION_IME_ENTER
            if (node.actionList.any { it.id == imeEnter.id }) {
                if (!sending("enter")) return null
                return if (node.performAction(imeEnter.id)) "ime_enter_action" else null
            }
        }
        return if (current(field) != null && sendKey(KeyEvent.KEYCODE_ENTER)) "ime_key" else null
    }

    fun sendKey(keyCode: Int): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        val connection = service.inputMethod?.currentInputConnection ?: return false
        if (!sending("key")) return false
        connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        return true
    }

    fun select(node: AccessibilityNodeInfo, start: Int, end: Int): Boolean {
        val args = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end)
        }
        return sending("selection") && node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args)
    }

    private fun field(node: AccessibilityNodeInfo): TextField {
        val text = if (node.privateData || node.isShowingHintText) "" else node.text?.toString().orEmpty()
        val multiLine = node.isMultiLine || (node.inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0
        val imeActionLabel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            node.actionList.firstOrNull { it.id == AccessibilityAction.ACTION_IME_ENTER.id }
                ?.label?.toString()?.trim()?.ifEmpty { null }
        } else null
        val hint = if (node.privateData) null else node.hintText?.toString()?.trim()?.ifEmpty { null }
        return TextField(
            text = text,
            selectionStart = node.textSelectionStart,
            selectionEnd = node.textSelectionEnd,
            password = node.privateData,
            ref = Session(node, service, epoch, touch, bounds(node), node.viewIdResourceName, node.packageName?.toString(), service.museHand.actionGate.generation, service.resources.configuration.orientation, node.windowId),
            className = node.className?.toString(),
            multiLine = multiLine,
            resourceId = node.viewIdResourceName,
            imeActionLabel = imeActionLabel,
            hint = hint,
        )
    }
}
