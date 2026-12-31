// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.a11y.shizuku

import gg.ogzkl.musehand.a11y.TreeContract
import android.content.Context
import android.graphics.BitmapFactory
import gg.ogzkl.musehand.MuseHandApp
import gg.ogzkl.musehand.a11y.AccessibilityPhone
import gg.ogzkl.musehand.a11y.DisplayInfo
import gg.ogzkl.musehand.a11y.PilotAccessibilityService
import gg.ogzkl.musehand.core.command.PhoneActions
import gg.ogzkl.musehand.core.command.Readiness
import gg.ogzkl.musehand.core.command.ScreenItem
import gg.ogzkl.musehand.core.command.ScreenItems
import gg.ogzkl.musehand.core.command.ScreenSnapshot
import gg.ogzkl.musehand.core.command.Screenshot
import gg.ogzkl.musehand.core.command.ShotRequest
import kotlinx.coroutines.Dispatchers
import gg.ogzkl.musehand.core.command.TapKind
import gg.ogzkl.musehand.museHand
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
    private val prefs get() = (appContext as MuseHandApp).prefs
    private val display = DisplayInfo(appContext)
    @Volatile private var cachedRemote: RemoteSample? = null
    private data class RemoteSample(val event:Long,val at:Long,val snap:ScreenSnapshot,val control:List<Long>)
    private fun controlStamp() = listOf(fallback.inputEpoch(),fallback.touchEpoch(),fallback.rotation().toLong(),fallback.windowId().toLong())

    override val animationsDisabled: Boolean get() = ShizukuBridge.animationsZeroActive

    override fun readiness(): Readiness {
        val base = fallback.readiness()
        return base.copy(shizukuActive = ShizukuBridge.isActive(prefs))
    }

    override suspend fun snapshot(): ScreenSnapshot? {
        // Hybrid routing: in-process accessibility read (~18 ms) is faster than cross-process Shizuku JSON (~80 ms)
        // on normal windows; fall back to Shizuku UiAutomation when accessibility is off, empty, or blind to
        // accessibilityDataSensitive subtrees.
        val localStart = android.os.SystemClock.uptimeMillis()
        val local = if (PilotAccessibilityService.current != null) fallback.snapshot() else null
        fallback.diagnostics.mark("tree_local_ms", (android.os.SystemClock.uptimeMillis() - localStart).coerceAtLeast(0L))
        if (local?.protectedContent == true) return local
        if (local != null && local.items.isNotEmpty() && (!local.visualFallbackSuggested || local.items.size >= 4)) {
            return local
        }
        val nowMs = android.os.SystemClock.uptimeMillis()
        val ev = fallback.lastEventMs()
        val stamp = controlStamp()
        val reused = cachedRemote?.takeIf { (cEv, cAt, cSnap, control) ->
            stamp == control && !fallback.diagnostics.wantsBody() && cSnap.items.isNotEmpty() &&
            cEv == ev && nowMs - cAt in 0L..120L &&
                cSnap.packageName == fallback.activePackage() &&
                (cSnap.activeWindow == null || cSnap.activeWindow == fallback.windowId()) &&
                !cSnap.protectedContent && !cSnap.incomplete
        }?.snap
        if (reused != null) {
            fallback.diagnostics.mark("tree_remote_reused", true)
            return reused
        }
        val remote = ShizukuBridge.service(appContext, prefs) ?: return local
        if(!fallback.diagnostics.usable("tree", nowMs)) return local
        val shizuku = withContext(Dispatchers.Default) {
            runCatching {
                val px = display.sizePx()
                val density = display.density()
                val start=android.os.SystemClock.uptimeMillis()
                val raw = remote.dumpTreeJson(px.x, px.y, density) ?: return@runCatching null
                val received=android.os.SystemClock.uptimeMillis()
                fallback.diagnostics.mark("tree_remote_ms",received-start)
                fallback.diagnostics.mark("tree_json_chars",raw.length)
                parseSnapshot(raw, px.x / density.toDouble(), px.y / density.toDouble()).also {
                    fallback.diagnostics.mark("tree_decode_ms",android.os.SystemClock.uptimeMillis()-received)
                }
            }.getOrNull()
        }
        val doneMs = android.os.SystemClock.uptimeMillis()
        if (shizuku != null && !shizuku.protectedContent && !shizuku.incomplete && ev == fallback.lastEventMs()) {
            if (stamp == controlStamp() && !fallback.diagnostics.wantsBody() && shizuku.items.none { it.text.length > 200 || it.password })
                cachedRemote = RemoteSample(ev, doneMs, shizuku, stamp)
        }
        fallback.diagnostics.outcome("tree", shizuku != null, doneMs)
        return when {
            shizuku == null -> local
            local == null -> shizuku
            shizuku.packageName != local.packageName || shizuku.activeWindow != null && local.activeWindow != null &&
                shizuku.activeWindow != local.activeWindow -> fallback.snapshot()
            shizuku.incomplete && !local.incomplete && !shizuku.protectedContent -> local
            shizuku.protectedContent || shizuku.items.size > local.items.size -> shizuku
            else -> local
        }
    }

    override suspend fun tap(x: Double, y: Double, kind: TapKind, target: ScreenItem?): String? {
        // Keep guarded controls and semantic node ACTION_CLICK on the in-process accessibility path (<1 ms Binder IPC),
        // unless this specific control has repeatedly ignored ACTION_CLICK without effect.
        val preferGesture = target != null && !target.guardedClick &&
            gg.ogzkl.musehand.core.command.ScreenSafety.yellowAction(target) == null &&
            fallback.shouldPreferGesture(target.app ?: activePackage(), target.role, target.resourceId, target.within)
        if (target?.guardedClick == true || (target?.ref != null && !preferGesture)) {
            return fallback.tap(x, y, kind, target)
        }
        // Check Shizuku availability BEFORE Shizuku-specific verification so non-Shizuku users route cleanly to AccessibilityPhone.
        val remote = ShizukuBridge.service(appContext, prefs)
        if (remote == null) {
            return fallback.tap(x, y, kind, target)
        }
        val app = appContext.museHand
        val epoch = fallback.diagnostics.inputGeneration ?: app.actionGate.generation
        val touch = touchEpoch()
        val orientation = rotation()
        val window = windowId()
        val pkg = activePackage()
        val d = fallback.diagnostics
        d.mark("tap_backend", "shizuku")
        d.mark("tap_window", window)
        if (preferGesture) d.mark("tap_learned_gesture", true)
        fun valid() = epoch == app.actionGate.generation && !app.prefs.policy.value.paused &&
            touch == touchEpoch() && orientation == rotation() && window == windowId() && pkg == activePackage()
        if (target != null) {
            val revalStart = android.os.SystemClock.uptimeMillis()
            val liveNode = target.ref as? android.view.accessibility.AccessibilityNodeInfo
            if (liveNode != null) {
                val state = fallback.freshWindowStateForTap()
                if (state == null || !liveNode.refresh()) {
                    d.mark("tap_reason", "node_stale")
                    return null
                }
                fallback.verifyLiveNode(liveNode, target, x, y, state)?.let { reason ->
                    d.mark("tap_reason", reason)
                    return null
                }
            } else {
                d.mark("tap_reason", "snapshot_unavailable")
                val event = lastEventMs()
                val live = snapshot() ?: return null
                d.mark("tap_reason", "invalid_target")
                val targetKey = target.copy(ref = null)
                if (live.items.count { it.copy(ref = null) == targetKey } != 1) {
                    d.mark("tap_reason", "no_unique_match")
                    return null
                }
                if (live.incomplete || live.protectedContent || live.packageName != target.app ||
                    event != lastEventMs() ||
                    target.windowId != windowId() || !target.enabled || target.password) return null
            }
            d.mark("tap_revalidation_ms", (android.os.SystemClock.uptimeMillis() - revalStart).coerceAtLeast(0L))
        }
        val (tx, ty) = jitterInBounds(x, y, target)
        val xPx = display.toPx(tx)
        val yPx = display.toPx(ty)
        val service = PilotAccessibilityService.current
        val hopStart = android.os.SystemClock.uptimeMillis()
        val allowed = withContext(Dispatchers.Main.immediate) {
            d.mark("main_dispatch_wait_ms", (android.os.SystemClock.uptimeMillis() - hopStart).coerceAtLeast(0L))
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
        if (!allowed) { d.mark("tap_reason", "overlay_or_pause"); return null }
        val injected = withContext(Dispatchers.Default) {
            if (!valid()) { d.mark("tap_reason", "context_changed"); return@withContext false }
            d.mark("dispatch_ms", android.os.SystemClock.uptimeMillis())
            service?.expectGesture()
            when (kind) {
                TapKind.Single -> runCatching { remote.injectTap(xPx, yPx, HOT_TAP_MS.toInt()) }.getOrDefault(false)
                TapKind.Double -> runCatching {
                    if (!remote.injectTap(xPx, yPx, HOT_TAP_MS.toInt())) return@runCatching false
                    delay(DOUBLE_GAP_MS)
                    if (!valid()) return@runCatching false
                    d.mark("dispatch_ms", android.os.SystemClock.uptimeMillis())
                    service?.expectGesture()
                    remote.injectTap(xPx, yPx, HOT_TAP_MS.toInt())
                }.getOrDefault(false)
                is TapKind.Long -> runCatching { remote.injectTap(xPx, yPx, kind.ms) }.getOrDefault(false)
            }
        }
        if ("dispatch_ms" in d.snapshot()) {
            d.mark("tap_accepted", injected)
            d.mark("tap_reason", if (injected) "accepted" else "injection_failed")
        }
        return if (injected) "gesture" else null
    }

    override suspend fun swipe(fromX: Double, fromY: Double, toX: Double, toY: Double, durationMs: Long, fling: Boolean): Boolean {
        val d=fallback.diagnostics
        val app=appContext.museHand
        val epoch=fallback.diagnostics.inputGeneration ?: app.actionGate.generation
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
        // Keep local vision/OCR/SoM marks on the native HardwareBuffer path; accelerate pure frame capture via Shell (no 333 ms cap).
        val remote = if (!request.watchSurface && request.vision == null && request.crop == null && request.marks.isEmpty()) ShizukuBridge.service(appContext, prefs) else null
        if (remote == null || !fallback.diagnostics.usable("capture",android.os.SystemClock.uptimeMillis())) return fallback.screenshot(request)
        if (!request.valid()) return Screenshot.Unavailable("screen_changed")
        val service = PilotAccessibilityService.current
        val fast = runCatching {
            val capture: suspend () -> Screenshot? = {
                withContext(Dispatchers.Default) {
                    val eval=(appContext as MuseHandApp).evaluation
                    val gpu=eval.running.value && !eval.automatic.value && eval.capabilityEnabled("gpu_capture")
                    val report=runCatching { remote.measuredCapture(ShotRequest.CAPTURE_SIDE,ShotRequest.TARGET_SHORT_SIDE,
                        (request.quality*100).toInt().coerceIn(1,100),request.budget,request.reduceResolution,gpu) }.getOrNull()
                    val bytes = if(report!=null) {
                        for(k in listOf("capture_us","scale_us","jpeg_us")) fallback.diagnostics.mark(k,report.getLong(k))
                        fallback.diagnostics.mark("scale_backend",report.getString("backend") ?: "failed")
                        report.getByteArray("jpeg") ?: return@withContext null
                    } else remote.captureJpegFitted(
                        ShotRequest.CAPTURE_SIDE,
                        ShotRequest.TARGET_SHORT_SIDE,
                        (request.quality * 100).toInt().coerceIn(1, 100),
                        request.budget,
                        request.reduceResolution,
                    ) ?: return@withContext null
                    if (!request.valid()) return@withContext null
                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                    if (opts.outWidth <= 0 || opts.outHeight <= 0) null
                    else Screenshot.Jpeg(bytes, opts.outWidth, opts.outHeight)
                }
            }
            if (service != null) service.edgeLight.withoutGlow { capture() } else capture()
        }.getOrNull()
        fallback.diagnostics.outcome("capture",fast!=null,android.os.SystemClock.uptimeMillis())
        return fast ?: fallback.screenshot(request)
    }

    internal fun parseSnapshot(json: String, widthDp: Double, heightDp: Double): ScreenSnapshot? {
        val obj = JSONObject(json)
        val active = obj.optString("active", "").takeUnless { obj.isNull("active") || it.isBlank() }
        val current = obj.optInt("activeWindow",-1).takeIf { it>=0 }
        if (obj.has("limit")) fallback.diagnostics.mark("tree_limit",obj.optString("limit"))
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
                    description = if (obj.optInt("tree_format")==2 && o.optBoolean("dt") && !o.optBoolean("pw"))
                        o.optString("text","").take(160) else o.optString("desc", "").ifEmpty { null },
                    placeholder = o.optString("ph", "").ifEmpty { null },
                    row = if (o.has("row")) o.optInt("row") else null,
                    column = if (o.has("col")) o.optInt("col") else null,
                    app = o.optString("app", "").ifEmpty { null },
                    dialogPart = TreeContract.dialog(o.optString("dialog")),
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
            items = ScreenItems.arrange(raw.filterNot { TreeContract.notification(it.app,active,it.windowId,current,it.editable,it.text) }, widthDp, heightDp, full = true, diagnostics = fallback.diagnostics),
            packageName = active,
            activeWindow = current,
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
