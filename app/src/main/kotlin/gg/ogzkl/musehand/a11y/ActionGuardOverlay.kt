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

/**
 * Blocking on-device confirmation card for yellow-tier irreversible actions (sending external messages,
 * publishing, permanent deletion, placing orders). Fail-closed: never auto-approves on timeout or dismissal.
 */
internal class ActionGuardOverlay(private val service: PilotAccessibilityService) {
    private val main = Handler(Looper.getMainLooper())
    private val windows by lazy { service.getSystemService(WindowManager::class.java) }
    private var view: View? = null
    private var pending: CompletableDeferred<Boolean>? = null
    @Volatile var active: Boolean = false
        private set

    suspend fun confirm(actionLabel: String, appDisplay: String?, summary: String? = null): Boolean {
        if (PilotAccessibilityService.current !== service) return false
        val deferred = CompletableDeferred<Boolean>()
        main.post {
            dismissLocked(false)
            if (PilotAccessibilityService.current !== service) {
                deferred.complete(false)
                return@post
            }
            val card = buildCard(actionLabel, appDisplay, summary, onApprove = { finish(true) }, onCancel = { finish(false) })
            val params = Params(
                Params.MATCH_PARENT,
                Params.WRAP_CONTENT,
                Params.TYPE_ACCESSIBILITY_OVERLAY,
                Params.FLAG_NOT_TOUCH_MODAL or Params.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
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
            active = true
        }
        val approved = try {
            withTimeoutOrNull(TIMEOUT_MS) { deferred.await() } ?: false
        } finally {
            dismiss()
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
        onApprove: () -> Unit,
        onCancel: () -> Unit,
    ): View {
        val outer = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), 0)
        }
        val card = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F21C1F26"))
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), Color.parseColor("#66F59E0B"))
            }
            elevation = dp(10).toFloat()
        }
        val title = TextView(service).apply {
            text = "确认执行敏感操作"
            setTextColor(Color.parseColor("#FBBF24"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val detail = TextView(service).apply {
            val target = if (appDisplay.isNullOrBlank()) "「$actionLabel」" else "$appDisplay · 「$actionLabel」"
            val extra = summary?.takeIf { it.isNotBlank() }?.let { "\n对象摘要：$it" }.orEmpty()
            text = "即将点击 $target。请确认内容无误后再放行。$extra"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setPadding(0, dp(6), 0, dp(14))
        }
        val buttons = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val cancelBtn = Button(service).apply {
            text = "取消"
            isAllCaps = false
            setTextColor(Color.parseColor("#E5E7EB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#374151"))
                cornerRadius = dp(12).toFloat()
            }
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setOnClickListener { onCancel() }
        }
        val confirmBtn = Button(service).apply {
            text = "确认执行"
            isAllCaps = false
            setTextColor(Color.parseColor("#111827"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F59E0B"))
                cornerRadius = dp(12).toFloat()
            }
            setPadding(dp(18), dp(8), dp(18), dp(8))
            setOnClickListener { onApprove() }
        }
        buttons.addView(cancelBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)).apply {
            marginEnd = dp(10)
        })
        buttons.addView(confirmBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)))
        card.addView(title)
        card.addView(detail)
        card.addView(buttons)
        outer.addView(card)
        return outer
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), service.resources.displayMetrics).toInt()

    private companion object {
        const val TIMEOUT_MS = 25_000L
    }
}