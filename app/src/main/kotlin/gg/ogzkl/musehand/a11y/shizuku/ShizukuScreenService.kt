// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.a11y.shizuku

import gg.ogzkl.musehand.a11y.privateData
import gg.ogzkl.musehand.a11y.TreeContract
import android.annotation.SuppressLint
import android.app.UiAutomation
import android.graphics.Bitmap
import android.graphics.Rect
import gg.ogzkl.musehand.a11y.VisibleArea
import android.graphics.Region
import android.os.Build
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.Keep
import java.io.ByteArrayOutputStream
import kotlin.system.exitProcess
import org.json.JSONArray
import org.json.JSONObject

/**
 * Resident Shizuku UserService running in a Shell (uid=2000) `app_process`.
 * Holds a warm `UiAutomation` connection with `FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES` so it coexists
 * safely with `PilotAccessibilityService`, bypasses `waitForIdle`, reads `accessibilityDataSensitive` views,
 * and captures screenshots without the 333 ms `AccessibilityService.takeScreenshot()` rate limit.
 */
@Keep
class ShizukuScreenService : IShizukuScreenService.Stub() {
    private val lock = Any()
    private val boostLock = Any()
    private var thread: HandlerThread? = null
    private var automation: UiAutomation? = null
    @Volatile private var retryInjectionAfter=0L
    private var injectSupported:Boolean
        get()=SystemClock.uptimeMillis()>=retryInjectionAfter
        set(value) { retryInjectionAfter=if(value) 0L else SystemClock.uptimeMillis()+30000 }
    private var savedAnimScales: Triple<String, String, String>? = null
    private var savedWmScales: FloatArray? = null
    private var wmService: Any? = null

    override fun ping(): Boolean = true

    private val scaler=gg.ogzkl.musehand.a11y.FrameScaler()
    @Volatile private var gpuFailed=false

    override fun destroy() {
        scaler.release()
        runCatching { setTaskBoost(false, null) }
        synchronized(lock) {
            runCatching { disconnectLocked() }
            thread?.quitSafely()
            thread = null
        }
        exitProcess(0)
    }

    override fun injectTap(xPx: Float, yPx: Float, durationMs: Int): Boolean {
        if (!injectSupported) return false
        val ui = ensureConnected() ?: return false
        val hold = durationMs.coerceIn(15, 3_000).toLong()
        return runCatching {
            val downTime = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, xPx, yPx, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            val downOk = try { ui.injectInputEvent(down, true) } finally { down.recycle() }
            if (!downOk) return@runCatching false
            SystemClock.sleep(hold)
            val upTime = SystemClock.uptimeMillis()
            val up = MotionEvent.obtain(downTime, upTime, MotionEvent.ACTION_UP, xPx, yPx, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            try { ui.injectInputEvent(up, true) } finally { up.recycle() }
        }.onFailure { err ->
            if (err is SecurityException) injectSupported = false
        }.getOrDefault(false)
    }

    override fun injectSwipe(fromXPx:Float, fromYPx:Float, toXPx:Float, toYPx:Float, durationMs:Int, dwellMs:Int) =
        swipeReport(fromXPx,fromYPx,toXPx,toYPx,durationMs,dwellMs).startsWith("success:")

    @Synchronized
    override fun swipeReport(x:Float,y:Float,endX:Float,endY:Float,durationMs:Int,dwellMs:Int):String {
        if (!injectSupported) return "permission_disabled:0"
        val ui=ensureConnected() ?: return "connection_failed:0"
        val duration=durationMs.coerceIn(16,3000).toLong()
        val steps=(duration/8).toInt().coerceIn(2,120)
        val start=SystemClock.uptimeMillis()
        var held=false
        var count=0
        var cx=x
        var cy=y
        var stage="down"
        fun send(action:Int):Boolean {
            val event=MotionEvent.obtain(start,SystemClock.uptimeMillis(),action,cx,cy,0)
            event.source=InputDevice.SOURCE_TOUCHSCREEN
            return try { ui.injectInputEvent(event,true) } finally { event.recycle() }
        }
        try {
            if (!send(MotionEvent.ACTION_DOWN)) return "down_rejected:0"
            held=true
            stage="move"
            val dx = endX - x
            val dy = endY - y
            val dist = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
            val arcSign = if ((start and 1L) == 0L) 1f else -1f
            val arcAmp = (dist * 0.006f).coerceIn(0f, 3.0f) * arcSign
            val nx = if (dist > 1f) -dy / dist else 0f
            val ny = if (dist > 1f) dx / dist else 0f
            for (i in 1..steps) {
                val wait=start+duration*i/steps-SystemClock.uptimeMillis()
                if (wait>0) SystemClock.sleep(wait)
                val t = i.toFloat() / steps.toFloat()
                // Smoothstep ease-in-out + subtle quadratic arc; endpoints stay exact and dwell zeroes velocity.
                val u = t * t * (3f - 2f * t)
                val bow = 4f * t * (1f - t) * arcAmp
                cx = x + dx * u + nx * bow
                cy = y + dy * u + ny * bow
                if (!send(MotionEvent.ACTION_MOVE)) return "move_failed:$count"
                count++
            }
            if (dwellMs>0) {
                stage="hold"
                SystemClock.sleep(dwellMs.coerceAtMost(200).toLong())
                if (!send(MotionEvent.ACTION_MOVE)) return "hold_failed:$count"
            }
            stage="up"
            if (!send(MotionEvent.ACTION_UP)) return "up_failed:$count"
            held=false
            return "success:$count"
        } catch (_:SecurityException) {
            injectSupported=false
            return "permission_${stage}:$count"
        } catch (_:Exception) {
            return "unknown_${stage}:$count"
        } finally {
            if (held) runCatching { send(MotionEvent.ACTION_CANCEL) }
        }
    }

    private var ownerToken: android.os.IBinder? = null
    private val ownerDeath = android.os.IBinder.DeathRecipient {
        synchronized(boostLock) {
            if (ownerToken?.isBinderAlive == false) setTaskBoost(false, null)
        }
    }

    private var applied = "0"
    override fun setTaskBoost(enabled: Boolean, owner: android.os.IBinder?) = setScaledBoost(enabled,owner,"0")

    @SuppressLint("PrivateApi")
    private fun windowManager(): Any? = wmService ?: runCatching {
        val sm = Class.forName("android.os.ServiceManager")
        val binder = sm.getMethod("getService", String::class.java).invoke(null, "window") as? android.os.IBinder ?: return@runCatching null
        val stub = Class.forName("android.view.IWindowManager\$Stub")
        stub.getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)
    }.getOrNull()?.also { wmService = it }

    private fun readWmScales(): FloatArray? = runCatching {
        val wm = windowManager() ?: return@runCatching null
        wm.javaClass.getMethod("getAnimationScales").invoke(wm) as? FloatArray
    }.getOrNull()?.takeIf { it.size >= 3 }

    private fun writeWmScales(scales: FloatArray): Boolean = runCatching {
        val wm = windowManager() ?: return@runCatching false
        wm.javaClass.getMethod("setAnimationScales", FloatArray::class.java).invoke(wm, scales)
        true
    }.getOrDefault(false)

    private fun readGlobalTriple(): Triple<String, String, String>? = runCatching {
        val proc = Runtime.getRuntime().exec(arrayOf("sh", "-c",
            "settings get global window_animation_scale; settings get global transition_animation_scale; settings get global animator_duration_scale"))
        val lines = proc.inputStream.bufferedReader().readLines().map { it.trim() }
        if (proc.waitFor() != 0 || lines.size < 3) return@runCatching null
        Triple(lines[0], lines[1], lines[2])
    }.getOrNull()

    private fun writeGlobalBatch(entries: List<Pair<String, String>>): Boolean {
        if (entries.isEmpty()) return true
        val cmd = entries.joinToString("; ") { (k, v) ->
            if (v == "null" || v.isEmpty()) "settings delete global $k" else "settings put global $k $v"
        }
        return runCatching {
            val proc = Runtime.getRuntime().exec(arrayOf("sh", "-c", cmd))
            proc.waitFor() == 0
        }.getOrDefault(false)
    }

    override fun setScaledBoost(enabled: Boolean, owner: android.os.IBinder?, scale: String?): Boolean = synchronized(boostLock) {
        if (scale==null || scale !in setOf("0","0.1","0.25","0.5")) return@synchronized false
        val target = scale.toFloat()
        if (enabled) {
            if (owner == null) return@synchronized false
            if ((savedWmScales != null || savedAnimScales != null) && !setTaskBoost(false, null)) return@synchronized false
            // Fast path: direct IWindowManager Binder RPC (<2 ms, zero subprocess forks).
            val wmBefore = readWmScales()
            if (wmBefore != null) {
                val updated = wmBefore.copyOf()
                updated[0] = target; updated[1] = target; updated[2] = target
                if (writeWmScales(updated)) {
                    owner.linkToDeath(ownerDeath, 0)
                    ownerToken = owner
                    applied = scale
                    savedWmScales = wmBefore.copyOf()
                    return@synchronized true
                }
            }
            // Fallback: single-shell batch settings update (1 fork instead of 6).
            val prior = readGlobalTriple() ?: return@synchronized false
            if (listOf(prior.first, prior.second, prior.third).any { it != "null" && it.toFloatOrNull()?.isFinite() != true }) return@synchronized false
            owner.linkToDeath(ownerDeath, 0)
            ownerToken = owner
            applied = scale
            savedAnimScales = prior
            val ok = writeGlobalBatch(listOf(
                "window_animation_scale" to scale,
                "transition_animation_scale" to scale,
                "animator_duration_scale" to scale,
            ))
            if (!ok) setTaskBoost(false, null)
            ok
        } else {
            val wmSaved = savedWmScales
            if (wmSaved != null) {
                val current = readWmScales()
                val ok = if (current != null && current.size >= 3) {
                    val merged = current.copyOf()
                    val appliedF = applied.toFloat()
                    for (i in 0..2) {
                        if (kotlin.math.abs(current[i] - appliedF) < 0.001f) merged[i] = wmSaved[i]
                    }
                    writeWmScales(merged)
                } else writeWmScales(wmSaved)
                if (ok) {
                    savedWmScales = null
                    runCatching { ownerToken?.unlinkToDeath(ownerDeath, 0) }
                    ownerToken = null
                }
                return@synchronized ok
            }
            val saved = savedAnimScales ?: return@synchronized true
            val current = readGlobalTriple() ?: return@synchronized false
            val appliedF = applied.toFloat()
            val writes = buildList {
                if (current.first.toFloatOrNull() == appliedF) add("window_animation_scale" to saved.first)
                if (current.second.toFloatOrNull() == appliedF) add("transition_animation_scale" to saved.second)
                if (current.third.toFloatOrNull() == appliedF) add("animator_duration_scale" to saved.third)
            }
            val ok = writeGlobalBatch(writes)
            if (ok) {
                savedAnimScales = null
                runCatching { ownerToken?.unlinkToDeath(ownerDeath, 0) }
                ownerToken = null
            }
            ok
        }
    }

    override fun recoverAccessibility(componentName: String): Boolean {
        if (componentName.isBlank()) return false
        return runCatching {
            val current = readSecureSetting("enabled_accessibility_services")
            val entries = current.split(':').map { it.trim() }.filter { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }.toMutableList()
            if (componentName !in entries) entries += componentName
            val ok1 = writeSecureSetting("enabled_accessibility_services", entries.joinToString(":"))
            val ok2 = writeSecureSetting("accessibility_enabled", "1")
            ok1 && ok2
        }.getOrDefault(false)
    }

    private fun readSecureSetting(key: String): String = runCatching {
        val proc = Runtime.getRuntime().exec(arrayOf("settings", "get", "secure", key))
        val out = proc.inputStream.bufferedReader().readText().trim()
        proc.waitFor()
        if (out.isEmpty() || out.equals("null", ignoreCase = true)) "" else out
    }.getOrDefault("")

    private fun writeSecureSetting(key: String, value: String): Boolean = runCatching {
        val proc = Runtime.getRuntime().exec(arrayOf("settings", "put", "secure", key, value))
        proc.waitFor() == 0
    }.getOrDefault(false)

    private fun readGlobalSetting(key: String): String = runCatching {
        val proc = Runtime.getRuntime().exec(arrayOf("settings", "get", "global", key))
        val out = proc.inputStream.bufferedReader().readText().trim()
        if (proc.waitFor() == 0) out else ""
    }.getOrDefault("")

    private fun writeGlobalSetting(key: String, value: String): Boolean = runCatching {
        val proc = Runtime.getRuntime().exec(if (value == "null") arrayOf("settings", "delete", "global", key)
            else arrayOf("settings", "put", "global", key, value))
        proc.waitFor() == 0
    }.getOrDefault(false)

    override fun dumpTreeJson(widthPx: Int, heightPx: Int, density: Float): String? {
        val ui = ensureConnected() ?: return null
        return runCatching {
            val d = density.toDouble().coerceAtLeast(1.0)
            val screenArea = widthPx.toLong() * heightPx.toLong()
            val contentTop = (heightPx * 0.12).toInt()
            val contentBottom = (heightPx * 0.88).toInt()
            val coveredRegion = Region()
            val packages = LinkedHashSet<String>()
            val items = JSONArray()
            val limit = TreeLimit()
            var activeWindow = -1
            var keyboard = false
            var incomplete = false
            var activePkg: String? = null
            var largeVisualSurface = false
            var surfaceBounds: Rect? = null
            var contentTexts = 0

            val windows = (if (Build.VERSION.SDK_INT >= 30) ui.windowsOnAllDisplays[android.view.Display.DEFAULT_DISPLAY].orEmpty()
                else ui.windows.orEmpty()).sortedByDescending { it.layer }
            for (window in windows) {
                when (window.type) {
                    AccessibilityWindowInfo.TYPE_INPUT_METHOD -> {
                        keyboard = true
                        coveredRegion.op(VisibleArea.window(window), Region.Op.UNION)
                        continue
                    }
                    AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> continue
                }
                val region = VisibleArea.window(window)
                val visibleArea = Region(region)
                visibleArea.op(Rect(0, 0, widthPx, heightPx), Region.Op.INTERSECT)
                if (!visibleArea.op(coveredRegion, Region.Op.DIFFERENCE)) continue
                coveredRegion.op(region, Region.Op.UNION)
                val bounds = visibleArea.bounds
                val root = window.root
                if (root == null) { if (TreeContract.required(window)) incomplete = true
                    continue
                }
                val app = root.packageName?.toString()?.also(packages::add)
                if (window.isActive) { activePkg = app; activeWindow = window.id }
                if (TreeContract.edgeBar(window,app,activePkg,bounds,heightPx)) continue
                val budget = intArrayOf(MAX_NODES)
                val ctx = WalkCtx(bounds, visibleArea, app, d, screenArea, contentTop, contentBottom, limit)
                collect(root, ctx, items, budget)
                if (budget[0] < 0) incomplete = true
                if (ctx.largeVisualSurface && !largeVisualSurface) {
                    largeVisualSurface = true
                    surfaceBounds = ctx.surfaceBounds
                }
                contentTexts += ctx.contentTextCount
            }
            if (windows.isEmpty()) {
                val activeRoot = ui.rootInActiveWindow
                if (activeRoot != null) {
                    activeWindow = activeRoot.windowId
                    val app = activeRoot.packageName?.toString()?.also(packages::add)
                    if (activePkg == null) activePkg = app
                    val fullBounds = Rect(0, 0, widthPx, heightPx)
                    val budget = intArrayOf(MAX_NODES)
                    val ctx = WalkCtx(fullBounds, Region(fullBounds), app, d, screenArea, contentTop, contentBottom, limit)
                    collect(activeRoot, ctx, items, budget)
                    if (budget[0] < 0) incomplete = true
                    if (ctx.largeVisualSurface && !largeVisualSurface) {
                        largeVisualSurface = true
                        surfaceBounds = ctx.surfaceBounds
                    }
                    contentTexts += ctx.contentTextCount
                }
            }
            if (activePkg == null) {
                val fallbackRoot = ui.rootInActiveWindow
                activePkg = fallbackRoot?.packageName?.toString()
                activeWindow = fallbackRoot?.windowId ?: -1
            }
            if (activePkg != null) packages += activePkg
            JSONObject().apply {
                put("active", activePkg ?: JSONObject.NULL)
                put("keyboard", keyboard)
                put("activeWindow", activeWindow)
                put("incomplete", incomplete || limit.reason != null || activePkg == null || activeWindow < 0)
                put("limit",limit.reason)
                put("visualFallback", largeVisualSurface && contentTexts <= 2)
                surfaceBounds?.let { put("visualRegion", VisibleArea.normalized(it, widthPx, heightPx)) }
                put("packages", JSONArray(packages.toList()))
                put("tree_format", 2)
                put("items", items)
            }.toString()
        }.getOrNull()
    }

    override fun captureJpeg(maxSide: Int, targetShortSide: Int, quality: Int): ByteArray? =
        captureJpegFitted(maxSide, targetShortSide, quality, Int.MAX_VALUE, false)

    override fun measuredCapture(maxSide:Int,targetShortSide:Int,quality:Int,budgetBytes:Int,reduceResolution:Boolean,gpu:Boolean) =
        android.os.Bundle().apply {
            val jpeg=encodeFrame(maxSide,targetShortSide,quality,budgetBytes,reduceResolution,gpu,this)
            putByteArray("jpeg",jpeg)
        }

    override fun captureJpegFitted(maxSide:Int,targetShortSide:Int,quality:Int,budgetBytes:Int,reduceResolution:Boolean) =
        encodeFrame(maxSide,targetShortSide,quality,budgetBytes,reduceResolution,false,android.os.Bundle())

    private fun encodeFrame(
        maxSide: Int,
        targetShortSide: Int,
        quality: Int,
        budgetBytes: Int,
        reduceResolution: Boolean,
        gpu:Boolean, metrics:android.os.Bundle
    ): ByteArray? {
        val ui = ensureConnected() ?: return null
        return runCatching {
            val start=System.nanoTime()
            val raw = ui.takeScreenshot() ?: return@runCatching null
            metrics.putLong("capture_us",(System.nanoTime()-start)/1000)
            var scaleNs=0L
            var jpegNs=0L
            var scaled = raw
            var currentSide = 0
            try {
                val baseQ = quality.coerceIn(1, 100)
                val midQ = minOf(baseQ, 50)
                val lowQ = minOf(baseQ, 35)
                val initSide = if (reduceResolution) minOf(maxSide, 960) else maxSide
                val passes = buildList {
                    add(initSide to baseQ)
                    if (midQ != baseQ) add(initSide to midQ)
                    add(minOf(maxSide, 960) to lowQ)
                    add(minOf(maxSide, 768) to lowQ)
                }.distinct()
                val out = ByteArrayOutputStream(budgetBytes.coerceIn(8192,131072))
                for ((side, q) in passes) {
                    if (currentSide != side) {
                        if (scaled !== raw && !scaled.isRecycled) scaled.recycle()
                        val shortCap = side.toDouble() * targetShortSide / maxSide.coerceAtLeast(1)
                        val ratio = minOf(
                            1.0,
                            side.toDouble() / maxOf(raw.width, raw.height),
                            shortCap / minOf(raw.width, raw.height),
                        )
                        val begin=System.nanoTime()
                        val w=(raw.width*ratio).toInt().coerceAtLeast(1)
                        val h=(raw.height*ratio).toInt().coerceAtLeast(1)
                        val attempt=gpu && !gpuFailed && ratio<0.75 && raw.width.toLong()*raw.height>=1800000 &&
                            android.os.Build.VERSION.SDK_INT>=29 && raw.config==Bitmap.Config.HARDWARE
                        val fast=if(attempt) scaler.scale(raw,w,h) else null
                        if(attempt && fast==null) gpuFailed=true
                        metrics.putString("backend",when {
                            ratio>=1.0 -> "native"
                            fast!=null -> "gpu"
                            attempt -> "gpu_fallback"
                            else -> "cpu"
                        })
                        scaled=fast ?: if(ratio>=1.0) raw else Bitmap.createScaledBitmap(raw,w,h,true)
                        scaleNs+=System.nanoTime()-begin
                        currentSide = side
                    }
                    out.reset()
                    val encoding=System.nanoTime()
                    if (!scaled.compress(Bitmap.CompressFormat.JPEG, q, out)) return@runCatching null
                    jpegNs+=System.nanoTime()-encoding
                    metrics.putLong("scale_us",scaleNs/1000)
                    metrics.putLong("jpeg_us",jpegNs/1000)
                    if (out.size() <= budgetBytes) return@runCatching out.toByteArray()
                }
                null
            } finally {
                if (scaled !== raw && !scaled.isRecycled) scaled.recycle()
                if (!raw.isRecycled) raw.recycle()
            }
        }.getOrNull()
    }

    @SuppressLint("PrivateApi")
    private fun ensureConnected(): UiAutomation? = synchronized(lock) {
        automation?.let { return it }
        runCatching {
            val ht = thread ?: HandlerThread("MuseHand-ShizukuUiAuto").also { it.start(); thread = it }
            val looper = ht.looper
            val connClass = Class.forName("android.app.UiAutomationConnection")
            val iConnClass = Class.forName("android.app.IUiAutomationConnection")
            val connection = connClass.getDeclaredConstructor().newInstance()
            val ctor = UiAutomation::class.java.getDeclaredConstructor(Looper::class.java, iConnClass)
            ctor.isAccessible = true
            val instance = ctor.newInstance(looper, connection)
            val connectWithFlags = runCatching {
                UiAutomation::class.java.getDeclaredMethod("connect", Int::class.javaPrimitiveType).apply { isAccessible = true }
            }.getOrNull()
            if (connectWithFlags != null) {
                connectWithFlags.invoke(instance, FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            } else {
                UiAutomation::class.java.getDeclaredMethod("connect").apply { isAccessible = true }.invoke(instance)
            }
            runCatching {
                val info = instance.serviceInfo
                if (info != null) {
                    info.flags = info.flags or
                        AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                        AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                    instance.serviceInfo = info
                }
            }
            automation = instance
            instance
        }.getOrNull()
    }

    private fun disconnectLocked() {
        val ui = automation ?: return
        automation = null
        runCatching {
            UiAutomation::class.java.getDeclaredMethod("disconnect").apply { isAccessible = true }.invoke(ui)
        }
    }

    private class TreeLimit {
        var remaining = 360 * 1024
        var reason: String? = null
    }

    private class WalkCtx(
        val window: Rect,
        var area: Region,
        val app: String?,
        val density: Double,
        val screenAreaPx: Long,
        val contentTopPx: Int,
        val contentBottomPx: Int,
        val limit: TreeLimit,
    ) {
        val idPrefix: String? = app?.let { "$it:id/" }
        var largeVisualSurface = false
        var surfaceBounds: Rect? = null
        var contentTextCount = 0
    }

    private fun collect(
        node: AccessibilityNodeInfo,
        ctx: WalkCtx,
        out: JSONArray,
        budget: IntArray,
        parentId: String? = null,
        row: Int? = null,
        list: String? = null,
        path: String = "root",
        depth: Int = 0,
    ) {
        if (depth > 80) { budget[0] = -1; return }
        if (budget[0]-- <= 0) return
        if (VisibleArea.offscreen(node)) return
        val visible = node.isVisibleToUser
        val scrollable = node.isScrollable
        if (!visible && depth > 1 && !scrollable) return
        val box = Rect().also(node::getBoundsInScreen)
        if (!box.isEmpty && !Rect.intersects(box, ctx.window)) return
        val ci = node.collectionItemInfo
        val rowIndex = ci?.rowIndex?.takeIf { it >= 0 } ?: row
        val colIndex = ci?.columnIndex?.takeIf { it >= 0 }
        val resId = node.viewIdResourceName?.takeIf { ctx.idPrefix != null && it.startsWith(ctx.idPrefix) && it.length <= 120 }
        val container = if (scrollable) path else list
        if (visible) {
            val role = node.className?.toString()?.substringAfterLast('.')?.take(64)
            if (!ctx.largeVisualSurface && (role in VISUAL_SURFACE_ROLES ||
                    (node.childCount == 0 && !node.privateData && node.text.isNullOrBlank() &&
                        node.contentDescription.isNullOrBlank())) && ctx.screenAreaPx > 0) {
                val clipped = Rect(box)
                if (VisibleArea.clip(clipped, ctx.area)) {
                    val area = clipped.width().toLong() * clipped.height().toLong()
                    if (area * 100 >= ctx.screenAreaPx * 25) {
                        ctx.largeVisualSurface = true
                        ctx.surfaceBounds = clipped
                    }
                }
            }
            emitNode(node, ctx, box, role, resId, parentId, rowIndex, colIndex, list, scrollable, out)
        }
        if (visible && node.privateData) return
        val parentArea = ctx.area
        val viewport = if (scrollable && !box.isEmpty) Region(parentArea).apply {
            op(box, Region.Op.INTERSECT)
        } else parentArea
        VisibleArea.children(node, viewport, budget) { i, child, area ->
            ctx.area = area
            collect(child, ctx, out, budget, resId ?: parentId, rowIndex, container, "$path/$i", depth + 1)
        }
        ctx.area = parentArea
    }

    private fun emitNode(
        node: AccessibilityNodeInfo,
        ctx: WalkCtx,
        bounds: Rect,
        role: String?,
        resourceId: String?,
        parentId: String?,
        row: Int?,
        column: Int?,
        listKey: String?,
        scrollable: Boolean,
        out: JSONArray,
    ) {
        if (ctx.limit.reason != null || bounds.isEmpty || ctx.area.quickReject(bounds)) return
        val password = node.privateData
        val showingHint = node.isShowingHintText
        val rawText = if (password) "" else node.text?.toString().orEmpty()
        val own = if (showingHint) "" else rawText
        val hintText = if (password) "" else node.hintText?.toString().orEmpty()
        val descText = if (password) "" else node.contentDescription?.toString().orEmpty()
        val editable = node.isEditable
        val clickable = node.isClickable
        val text: String
        val hint: Boolean
        when {
            password -> { text = "[password field]"; hint = false }
            own.isNotBlank() -> { text = own; hint = false }
            editable && (showingHint || hintText.isNotBlank()) -> { text = hintText.ifBlank { rawText }; hint = true }
            else -> { text = descText; hint = false }
        }
        if (text.isBlank() && !editable && !clickable) return
        val box = Rect(bounds)
        if (!box.intersect(ctx.window)) return
        if (!VisibleArea.clip(box, ctx.area)) return
        if (out.length() >= MAX_EMITTED) { ctx.limit.reason = "nodes"; return }
        if (text.length > 32768) { ctx.limit.reason = "text"; return }
        if (text.isNotBlank() && box.centerY() in ctx.contentTopPx..ctx.contentBottomPx) ctx.contentTextCount++
        val d = ctx.density
        val checked = if (Build.VERSION.SDK_INT >= 36) node.checked == AccessibilityNodeInfo.CHECKED_STATE_TRUE
        else @Suppress("DEPRECATION") node.isChecked
        val entry = JSONObject().apply {
            TreeContract.dialog(node.viewIdResourceName)?.let { put("dialog", it) }
            put("text", text)
            put("l", box.left / d)
            put("t", box.top / d)
            put("r", box.right / d)
            put("b", box.bottom / d)
            if (editable) put("ed", true)
            if (node.isFocused) put("fo", true)
            if (checked) put("ch", true)
            if (node.isSelected) put("se", true)
            if (hint) put("hi", true)
            if (password) put("pw", true)
            put("win", node.windowId)
            if (role != null) put("role", role)
            if (!node.isEnabled) put("en", false)
            if (clickable) put("cl", true)
            if (scrollable) put("sc", true)
            if (!password && descText.isNotEmpty()) {
                if (descText==text && text.length>8) put("dt",true)
                else put("desc",descText.take(160))
            }
            if (!password && hintText.isNotBlank()) put("ph", hintText.take(160))
            if (row != null) put("row", row)
            if (column != null) put("col", column)
            if (ctx.app != null) put("app", ctx.app)
            if (!password && resourceId != null) put("rid", resourceId)
            if (parentId != null) put("w", parentId)
            if (listKey != null) put("lk", listKey)
        }
        val encoded = entry.toString()
        ctx.limit.remaining -= maxOf(encoded.length * 2,encoded.toByteArray().size) + 2
        if (ctx.limit.remaining < 0) ctx.limit.reason = "bytes" else out.put(entry)
    }

    private companion object {
        const val FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES = 1
        const val MAX_NODES = 4_000
        const val MAX_EMITTED = 800
        val VISUAL_SURFACE_ROLES = setOf("SurfaceView", "TextureView", "GLSurfaceView", "FlutterView", "WebView", "UnityPlayer")
    }
}