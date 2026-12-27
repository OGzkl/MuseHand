// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.a11y.shizuku

import android.content.Context
import android.graphics.BitmapFactory
import gg.neighbor.musedive.MuseDiveApp
import gg.neighbor.musedive.a11y.AccessibilityPhone
import gg.neighbor.musedive.a11y.DisplayInfo
import gg.neighbor.musedive.a11y.PilotAccessibilityService
import gg.neighbor.musedive.core.command.PhoneActions
import gg.neighbor.musedive.core.command.Readiness
import gg.neighbor.musedive.core.command.ScreenItem
import gg.neighbor.musedive.core.command.ScreenItems
import gg.neighbor.musedive.core.command.ScreenSnapshot
import gg.neighbor.musedive.core.command.Screenshot
import gg.neighbor.musedive.core.command.ShotRequest
import kotlinx.coroutines.Dispatchers
import gg.neighbor.musedive.core.command.TapKind
import gg.neighbor.musedive.museDive
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Optional Tier-2 [PhoneActions] accelerator backed by a resident Shizuku Shell `UiAutomation` UserService.
 * Only activates when the user explicitly enabled Shizuku mode AND the live Shizuku service is running and authorized;
 * every call transparently falls back to [fallback] ([AccessibilityPhone]) on any error or disconnect.
 */
class ShizukuPhone(
    context: Context,
    private val fallback: AccessibilityPhone,
) : PhoneActions by fallback {
    private val appContext = context.applicationContext ?: context
    private val prefs get() = (appContext as MuseDiveApp).prefs
    private val display = DisplayInfo(appContext)

    override val animationsDisabled: Boolean get() = ShizukuBridge.animationsZeroActive

    override fun readiness(): Readiness {
        val base = fallback.readiness()
        return base.copy(shizukuActive = ShizukuBridge.isActive(prefs))
    }

    override suspend fun snapshot(): ScreenSnapshot? {
        // Hybrid routing: in-process accessibility read (~18 ms) is faster than cross-process Shizuku JSON (~80 ms)
        // on normal windows; fall back to Shizuku UiAutomation when accessibility is off, empty, or blind to
        // accessibilityDataSensitive subtrees.
        val local = if (PilotAccessibilityService.current != null) fallback.snapshot() else null
        if (local?.protectedContent == true) return local
        if (local != null && local.items.isNotEmpty() && (!local.visualFallbackSuggested || local.items.size >= 4)) {
            return local
        }
        val remote = ShizukuBridge.service(appContext, prefs) ?: return local
        if(!fallback.diagnostics.usable("tree",android.os.SystemClock.uptimeMillis())) return local
        val shizuku = withContext(Dispatchers.Default) {
            runCatching {
                val px = display.sizePx()
                val density = display.density()
                val raw = remote.dumpTreeJson(px.x, px.y, density) ?: return@runCatching null
                parseSnapshot(raw, px.x / density.toDouble(), px.y / density.toDouble())
            }.getOrNull()
        }
        fallback.diagnostics.outcome("tree",shizuku!=null,android.os.SystemClock.uptimeMillis())
        return when {
            shizuku == null -> local
            local == null -> shizuku
            shizuku.packageName != local.packageName -> fallback.snapshot()
            shizuku.protectedContent || shizuku.items.size > local.items.size -> shizuku
            else -> local
        }
    }

    override suspend fun tap(x: Double, y: Double, kind: TapKind, target: ScreenItem?): String? {
        // Keep semantic node ACTION_CLICK on the in-process accessibility path (<1 ms Binder IPC).
        // Accelerate raw coordinate / visual taps via hot Shizuku UiAutomation input injection when available.
        if (target?.ref != null) return fallback.tap(x, y, kind, target)
        if (target != null) {
            val event = lastEventMs()
            val live = snapshot() ?: return null
            if (live.incomplete || live.protectedContent || live.packageName != target.app ||
                live.items.count { it.copy(ref = null) == target } != 1 || event != lastEventMs() ||
                target.windowId != windowId() || !target.enabled || target.password) return null
        }
        val remote = ShizukuBridge.service(appContext, prefs) ?: return if (target == null) fallback.tap(x, y, kind, null) else null
        val (tx, ty) = jitterInBounds(x, y, target)
        val xPx = display.toPx(tx)
        val yPx = display.toPx(ty)
        val app = appContext.museDive
        val epoch = app.actionGate.generation
        val service = PilotAccessibilityService.current
        val allowed = withContext(Dispatchers.Main.immediate) {
            if (service?.companionFace?.makeRoom(xPx, yPx, xPx, yPx) == false ||
                app.prefs.policy.value.paused || epoch != app.actionGate.generation) {
                false
            } else {
                val second = if (kind is TapKind.Double) HOT_TAP_MS + DOUBLE_GAP_MS else 0L
                val total = (kind as? TapKind.Long)?.ms?.toLong() ?: (second + HOT_TAP_MS)
                service?.cursor?.tap(xPx, yPx, total, second)
                true
            }
        }
        if (!allowed) return null
        val injected = withContext(Dispatchers.Default) {
            service?.expectGesture()
            when (kind) {
                TapKind.Single -> runCatching { remote.injectTap(xPx, yPx, HOT_TAP_MS.toInt()) }.getOrDefault(false)
                TapKind.Double -> runCatching {
                    if (!remote.injectTap(xPx, yPx, HOT_TAP_MS.toInt())) return@runCatching false
                    delay(DOUBLE_GAP_MS)
                    if (app.prefs.policy.value.paused || epoch != app.actionGate.generation) return@runCatching false
                    service?.expectGesture()
                    remote.injectTap(xPx, yPx, HOT_TAP_MS.toInt())
                }.getOrDefault(false)
                is TapKind.Long -> runCatching { remote.injectTap(xPx, yPx, kind.ms) }.getOrDefault(false)
            }
        }
        return if (injected) "gesture" else null
    }

    override suspend fun swipe(fromX: Double, fromY: Double, toX: Double, toY: Double, durationMs: Long, fling: Boolean): Boolean {
        val d=fallback.diagnostics
        val app=appContext.museDive
        val epoch=app.actionGate.generation
        val window=windowId()
        val pkg=activePackage()
        val touch=touchEpoch()
        val orientation=rotation()
        fun valid()=window>=0 && window==windowId() && pkg!=null && pkg==activePackage() &&
            epoch==app.actionGate.generation && touch==touchEpoch() && rotation()==orientation &&
            !app.prefs.policy.value.paused && !app.prefs.policy.value.blocksAny(visiblePackages())
        suspend fun local(reason:String):Boolean {
            d.mark("fallback_reason",reason)
            if (!valid()) { d.mark("stage","context_changed"); return false }
            d.mark("backend_actual","accessibility")
            val ok=fallback.swipe(fromX,fromY,toX,toY,durationMs,fling)
            d.outcome("gesture",ok,android.os.SystemClock.uptimeMillis())
            d.mark("stage",if(ok) "completed" else "rejected_or_cancelled")
            return ok
        }
        val remote=ShizukuBridge.service(appContext,prefs) ?: return local("backend_unavailable")
        d.mark("backend_selected","shizuku")
        if (!d.usable("injection",android.os.SystemClock.uptimeMillis())) return local("cooldown")
        val x=display.toPx(fromX)
        val y=display.toPx(fromY)
        val endX=display.toPx(toX)
        val endY=display.toPx(toY)
        val service=PilotAccessibilityService.current
        val dwell=if (fling) 0L else SWIPE_DWELL_MS
        val started=android.os.SystemClock.uptimeMillis()
        val allowed=withContext(Dispatchers.Main.immediate) {
            service?.companionFace?.makeRoom(x,y,endX,endY)!=false
        }
        d.mark("overlay_clear_ms",android.os.SystemClock.uptimeMillis()-started)
        if (!allowed || !valid()) { d.mark("stage",if (!allowed) "overlay_blocked" else "context_changed"); return false }
        d.mark("backend_actual","shizuku")
        val report=withContext(Dispatchers.Default) {
            service?.expectGesture()
            runCatching { remote.swipeReport(x,y,endX,endY,durationMs.toInt(),dwell.toInt()) }
                .getOrNull() ?: "binder_unknown:0"
        }
        val stage=report.substringBefore(':')
        val moves=report.substringAfter(':').toIntOrNull() ?: 0
        val preflight=stage=="connection_failed" || stage=="permission_disabled"
        d.mark("automation_connected",!preflight && stage!="binder_unknown")
        d.mark("stage",stage)
        d.mark("move_count",moves)
        d.mark("touch_changed",touch!=touchEpoch())
        d.outcome("injection",stage=="success",android.os.SystemClock.uptimeMillis())
        if (preflight) {
            service?.expectedGestureStarts=0
            return local(stage)
        }
        return stage=="success"
    }

    override suspend fun screenshot(request: ShotRequest): Screenshot {
        // Keep local vision/OCR on the native HardwareBuffer path; accelerate pure frame capture via Shell (no 333 ms cap).
        val remote = if (request.vision == null && request.crop == null) ShizukuBridge.service(appContext, prefs) else null
        if (remote == null || !fallback.diagnostics.usable("capture",android.os.SystemClock.uptimeMillis())) return fallback.screenshot(request)
        if (!request.valid()) return Screenshot.Unavailable("screen_changed")
        val service = PilotAccessibilityService.current
        val fast = runCatching {
            val capture: suspend () -> Screenshot? = {
                withContext(Dispatchers.Default) {
                    val result = request.fit(1) { maxSide, quality ->
                        val shortCap = (maxSide.toDouble() * ShotRequest.TARGET_SHORT_SIDE / ShotRequest.CAPTURE_SIDE).toInt().coerceAtLeast(1)
                        val bytes = remote.captureJpeg(maxSide, shortCap, (quality * 100).toInt().coerceIn(1, 100))
                            ?: return@fit Screenshot.Unavailable("shizuku_capture_null")
                        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                        if (opts.outWidth <= 0 || opts.outHeight <= 0) Screenshot.Unavailable("decode_bounds_failed")
                        else Screenshot.Jpeg(bytes, opts.outWidth, opts.outHeight)
                    }
                    result as? Screenshot.Jpeg
                }
            }
            if (service != null) service.edgeLight.withoutGlow { capture() } else capture()
        }.getOrNull()
        fallback.diagnostics.outcome("capture",fast!=null,android.os.SystemClock.uptimeMillis())
        return fast ?: fallback.screenshot(request)
    }

    internal fun parseSnapshot(json: String, widthDp: Double, heightDp: Double): ScreenSnapshot? {
        val obj = JSONObject(json)
        val active = obj.optString("active", "").ifEmpty { null }
        val keyboard = obj.optBoolean("keyboard", false)
        val incomplete = obj.optBoolean("incomplete", false)
        val visualFallback = obj.optBoolean("visualFallback", false)
        val pkgArr = obj.optJSONArray("packages")
        val packages = mutableSetOf<String>()
        if (pkgArr != null) {
            for (i in 0 until pkgArr.length()) {
                val p = pkgArr.optString(i, "")
                if (p.isNotEmpty()) packages += p
            }
        }
        val itemsArr = obj.optJSONArray("items") ?: return null
        val raw = ArrayList<ScreenItem>(itemsArr.length())
        for (i in 0 until itemsArr.length()) {
            val o = itemsArr.optJSONObject(i) ?: continue
            raw.add(
                ScreenItem(
                    text = o.optString("text", ""),
                    left = o.optDouble("l", 0.0),
                    top = o.optDouble("t", 0.0),
                    right = o.optDouble("r", 0.0),
                    bottom = o.optDouble("b", 0.0),
                    editable = o.optBoolean("ed", false),
                    focused = o.optBoolean("fo", false),
                    checked = o.optBoolean("ch", false),
                    selected = o.optBoolean("se", false),
                    hint = o.optBoolean("hi", false),
                    password = o.optBoolean("pw", false),
                    windowId = o.optInt("win", -1).takeIf { it >= 0 },
                    role = o.optString("role", "").ifEmpty { null },
                    enabled = o.optBoolean("en", true),
                    clickable = o.optBoolean("cl", false),
                    scrollable = o.optBoolean("sc", false),
                    description = o.optString("desc", "").ifEmpty { null },
                    placeholder = o.optString("ph", "").ifEmpty { null },
                    row = if (o.has("row")) o.optInt("row") else null,
                    column = if (o.has("col")) o.optInt("col") else null,
                    app = o.optString("app", "").ifEmpty { null },
                    resourceId = o.optString("rid", "").ifEmpty { null },
                    within = o.optString("w", "").ifEmpty { null },
                    listKey = o.optString("lk", "").ifEmpty { null },
                )
            )
        }
        val protected = ScreenItems.protected(raw)
        return ScreenSnapshot(
            width = widthDp,
            height = heightDp,
            items = ScreenItems.arrange(raw, widthDp, heightDp, full = true),
            packageName = active,
            keyboardVisible = keyboard,
            visiblePackages = packages,
            protectedContent = protected,
            incomplete = incomplete,
            visualFallbackSuggested = !protected && visualFallback,
            visualRegion = obj.optString("visualRegion").takeIf { it.isNotBlank() },
        )
    }

    private fun jitterInBounds(x: Double, y: Double, target: ScreenItem?): Pair<Double, Double> {
        if (target == null) return x to y
        val w = target.right - target.left
        val h = target.bottom - target.top
        if (w < 16.0 || h < 16.0) return x to y
        val maxDx = minOf(1.5, w * 0.15)
        val maxDy = minOf(1.5, h * 0.15)
        val seed = android.os.SystemClock.uptimeMillis()
        val ox = (((seed % 7L) - 3L) / 3.0) * maxDx
        val oy = ((((seed / 7L) % 7L) - 3L) / 3.0) * maxDy
        val nx = (x + ox).coerceIn(target.left + 2.0, target.right - 2.0)
        val ny = (y + oy).coerceIn(target.top + 2.0, target.bottom - 2.0)
        return nx to ny
    }

    private companion object {
        const val HOT_TAP_MS = 25L
        const val DOUBLE_GAP_MS = 80L
        const val SWIPE_DWELL_MS = 45L
    }
}
