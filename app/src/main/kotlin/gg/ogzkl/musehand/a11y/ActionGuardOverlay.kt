// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.a11y

import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams as Params
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import gg.ogzkl.musehand.core.command.OwnerDecision

/**
 * Blocking on-device confirmation card for yellow-tier irreversible actions (sending external messages,
 * publishing, permanent deletion, placing orders). Fail-closed: never auto-approves on timeout or dismissal.
 */
internal class ActionGuardOverlay(private val service: PilotAccessibilityService) {
    private val main = Handler(Looper.getMainLooper())
    private val windows by lazy { service.getSystemService(WindowManager::class.java) }
    private var view: View? = null
    private var pending: CompletableDeferred<Boolean>? = null
    private var waitingForOwner = false
    @Volatile var decision = OwnerDecision.NONE
        private set

    fun permissionClick(event: android.view.accessibility.AccessibilityEvent, pkg: String?) {
        if (!waitingForOwner || !OwnerDecision.permissionController(pkg)) return
        // Only the system button ID, never text entered by the owner.
        val source = runCatching { event.source }.getOrNull() ?: return
        try {
            if (source.packageName?.toString() != pkg || source.windowId != event.windowId) return
            val choice = OwnerDecision.button(source.viewIdResourceName)
            if (decision != OwnerDecision.DENIED) decision = choice
        } finally { source.recycle() }
    }
    @Volatile var active: Boolean = false
        private set

    suspend fun confirm(actionLabel: String, appDisplay: String?, summary: String? = null, manual: Boolean = false): Boolean {
        if (PilotAccessibilityService.current !== service) return false
        val deferred = CompletableDeferred<Boolean>()
        main.post {
            if (!deferred.isActive) return@post
            dismissLocked(false)
            if (PilotAccessibilityService.current !== service) {
                deferred.complete(false)
                return@post
            }
            val card = buildCard(actionLabel, appDisplay, summary, manual,
                onApprove = { if (pending === deferred) finish(true) },
                onCancel = { if (pending === deferred) finish(false) })
            val params = Params(
                Params.MATCH_PARENT,
                Params.WRAP_CONTENT,
                Params.TYPE_ACCESSIBILITY_OVERLAY,
                Params.FLAG_NOT_TOUCH_MODAL or Params.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = (if (manual) Gravity.TOP else Gravity.BOTTOM) or Gravity.CENTER_HORIZONTAL
                if (manual) flags = flags or Params.FLAG_NOT_FOCUSABLE
                y = dp(24)
                title = "MuseHand.ActionGuard"
                if (Build.VERSION.SDK_INT >= 30) {
                    layoutInDisplayCutoutMode = Params.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                }
            }
            val added = runCatching { windows.addView(card, params) }.isSuccess
            if (!added) {
                deferred.complete(false)
                return@post
            }
            view = card
            pending = deferred
            waitingForOwner = manual
            decision = OwnerDecision.NONE
            active = true
        }
        val approved = try {
            withTimeoutOrNull(TIMEOUT_MS) { deferred.await() } ?: false
        } finally {
            deferred.cancel()
            main.post { if (pending === deferred) dismissLocked(false) }
        }
        return approved
    }

    fun dismiss() {
        main.post { dismissLocked(false) }
    }

    private fun finish(approved: Boolean) {
        dismissLocked(approved)
    }

    private fun dismissLocked(result: Boolean) {
        active = false
        waitingForOwner = false
        decision = OwnerDecision.NONE
        view?.let { runCatching { windows.removeViewImmediate(it) } }
        view = null
        val p = pending
        pending = null
        p?.complete(result)
    }

    private fun buildCard(
        actionLabel: String,
        appDisplay: String?,
        summary: String?,
        manual: Boolean,
        onApprove: () -> Unit,
        onCancel: () -> Unit,
    ): View {
        val outer = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), 0)
        }
        val card = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(18))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F51E1B18"))
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), Color.parseColor("#33D9C5A8"))
            }
            elevation = dp(12).toFloat()
        }
        val title = TextView(service).apply {
            text = if (manual) "等待你操作 · 30 秒内有效" else "确认执行敏感操作 · 30 秒内有效"
            setTextColor(Color.parseColor("#DFCBB0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val detail = TextView(service).apply {
            val target = if (appDisplay.isNullOrBlank()) "「$actionLabel」" else "$appDisplay · 「$actionLabel」"
            val extra = summary?.takeIf { it.isNotBlank() }?.let { "\n对象摘要：$it" }.orEmpty()
            text = if (manual) "请在当前应用中操作。安全复核后自动继续，未识别时点「已处理」。超时将暂停。"
                else "即将点击 $target。请确认内容无误后再放行。$extra"
            setTextColor(Color.parseColor("#E8E3DB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(8), 0, dp(16))
        }
        val buttons = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val cancelBtn = Button(service).apply {
            text = "取消"
            isAllCaps = false
            stateListAnimator = null
            setTextColor(Color.parseColor("#E8E3DB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#342F2A"))
                cornerRadius = dp(22).toFloat()
                setStroke(dp(1), Color.parseColor("#1AFFFFFF"))
            }
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setOnClickListener { onCancel() }
        }
        val confirmBtn = Button(service).apply {
            text = if (manual) "已处理" else "确认执行"
            isAllCaps = false
            stateListAnimator = null
            setTextColor(Color.parseColor("#26221E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#DFCBB0"))
                cornerRadius = dp(22).toFloat()
            }
            setPadding(dp(18), dp(8), dp(18), dp(8))
            setOnClickListener { onApprove() }
        }
        buttons.addView(cancelBtn, LinearLayout.LayoutParams(0, dp(44), 1f).apply {
            marginEnd = dp(10)
        })
        buttons.addView(confirmBtn, LinearLayout.LayoutParams(0, dp(44), 1f))
        card.addView(title)
        card.addView(detail)
        card.addView(buttons)
        outer.addView(card)
        return outer
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), service.resources.displayMetrics).toInt()

    private companion object {
        const val TIMEOUT_MS = gg.ogzkl.musehand.core.command.OWNER_WAIT_MS
    }
}
