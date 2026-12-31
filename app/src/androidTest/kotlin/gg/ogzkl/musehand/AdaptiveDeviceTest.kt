package gg.ogzkl.musehand

import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.*
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import gg.ogzkl.musehand.a11y.*
import gg.ogzkl.musehand.core.command.*
import gg.ogzkl.musehand.debug.TestTargetActivity
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Test

/**
 * Splits functional/safety verification from fair end-to-end performance comparison (14.3):
 * 1. [boundedDeviceLoop] verifies stable cache publication, stale tap rejection, refresh, and list scrolling.
 * 2. [fairPerformanceComparison] uses identical timing boundaries and identical command steps across BASELINE and AUTO.
 */
class AdaptiveDeviceTest {
    @Test fun delayedEditorReadback() = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ui = inst.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val ctx = inst.targetContext
        ActivityScenario.launch(TestTargetActivity::class.java).use { scenario ->
            lateinit var editor: EditText
            scenario.onActivity { editor = EditText(it); it.setContentView(editor) }
            var writes = 0
            val phone = object : PhoneActions by fixturePhone(ctx,ui,ctx.packageName) {
                override suspend fun imeCommit(field: TextField, text: String, replaceAll: Boolean): Boolean {
                    writes++
                    scenario.onActivity { editor.postDelayed({ editor.setText(text) }, 200) }
                    return true
                }
                override suspend fun reread(field: TextField): TextField {
                    var value = ""
                    scenario.onActivity { value = editor.text.toString() }
                    return field.copy(text = value)
                }
            }
            val text = "甲".repeat(423) + "\n乙"
            check(TextTyper(phone, AndroidClock).type(TextField("",0,0),text,listOf(TypeMethod.IME),false).committed)
            check(writes == 1)
        }
    }

    @Test fun requestedSwipesAndPlan() = runBlocking {
        val inst=InstrumentationRegistry.getInstrumentation()
        val ui=inst.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val ctx=inst.targetContext
        ActivityScenario.launch(TestTargetActivity::class.java).use { scenario ->
            setupList(scenario,java.util.concurrent.atomic.AtomicInteger())
            val base=fixturePhone(ctx,ui,ctx.packageName)
            var calls=0
            val phone=object:PhoneActions by base {
                override suspend fun swipe(fromX:Double,fromY:Double,toX:Double,toY:Double,durationMs:Long,fling:Boolean):Boolean {
                    check(base.activePackage()==ctx.packageName)
                    val t=SystemClock.uptimeMillis()
                    for(i in 0..10) {
                        if(i>0) kotlinx.coroutines.delay(durationMs/10)
                        scenario.onActivity { activity ->
                            val view=activity.findViewById<FrameLayout>(android.R.id.content).getChildAt(0) as ScrollView
                            val action=when(i) {0->0;10->1;else->2}
                            val scale=activity.resources.displayMetrics.density
                            val event=android.view.MotionEvent.obtain(t,SystemClock.uptimeMillis(),action,
                                ((fromX+(toX-fromX)*i/10)*scale).toFloat(),((fromY+(toY-fromY)*i/10)*scale).toFloat(),0)
                            try { view.dispatchTouchEvent(event) } finally { event.recycle() }
                        }
                    }
                    calls++
                    return true
                }
            }
            val dispatcher=PhoneDispatcher(phone,AndroidClock)
            val result=dispatcher.handle("phone.run",buildJsonObject {
                put("plan","ADVPILOT 1; SEE Entry 2; SEE Entry 3; END")
            })
            check(result["payload"]?.jsonObject?.get("plan_verified")==JsonPrimitive(true)) { "plan check failed: ${result["error"]}" }
            repeat(4) {
                val r=dispatcher.handle("phone.swipe",buildJsonObject {
                    put("direction","down"); put("operation_id","manual-$it")
                })
                check(r["ok"]==JsonPrimitive(true)) { "swipe $it failed: ${r["error"]}" }
            }
            check(calls==4)
            scenario.onActivity { a -> check((a.findViewById<FrameLayout>(android.R.id.content).getChildAt(0) as ScrollView).scrollY>0) }
            inst.sendStatus(2,android.os.Bundle().apply { putString("audit","verified phone.run, 4/4 swipes delivered") })
        }
        Unit
    }

    private fun fixturePhone(
        ctx: android.content.Context,
        ui: android.app.UiAutomation,
        pkg: String,
    ): PhoneActions {
        val base = AccessibilityPhone(ctx)
        val display = DisplayInfo(ctx)
        fun root() = checkNotNull(ui.rootInActiveWindow).also { check(it.packageName?.toString() == pkg) }
        fun walk(n: AccessibilityNodeInfo): List<AccessibilityNodeInfo> =
            listOf(n) + (0 until n.childCount).mapNotNull { n.getChild(it) }.flatMap { walk(it) }
        return object : PhoneActions by base {
            override val speed = ActionSpeed.BALANCED
            override fun readiness() = base.readiness().copy(accessibility = true)
            override fun activePackage() = root().packageName.toString()
            override fun visiblePackages() = setOf(activePackage())
            override fun windowId() = root().windowId
            override fun touchEpoch() = 0L
            override suspend fun snapshot(): ScreenSnapshot {
                val r = root()
                val d = display.density().toDouble()
                val size = display.sizeDp()
                val items = walk(r).mapNotNull { n ->
                    val text = n.text?.toString() ?: return@mapNotNull null
                    if (!text.startsWith("Entry ") || !n.isVisibleToUser) return@mapNotNull null
                    val b = android.graphics.Rect().also(n::getBoundsInScreen)
                    ScreenItem(
                        text, b.left / d, b.top / d, b.right / d, b.bottom / d, app = pkg,
                        ref = n, clickable = n.isClickable, windowId = r.windowId,
                        row = text.substringAfter(" ").toInt(), listKey = "root/0",
                    )
                }
                return ScreenSnapshot(size.x, size.y, items, pkg)
            }
            override suspend fun tap(x: Double, y: Double, kind: TapKind, target: ScreenItem?): String? {
                val node = target?.ref as? AccessibilityNodeInfo ?: return null
                check(node.packageName?.toString() == pkg && node.text.toString() == "Entry 2" && root().windowId == node.windowId)
                return if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) "node" else null
            }
            override suspend fun moveList(pkg: String, window: Int, path: String, touch: Long, down: Boolean, amount: Float): Boolean {
                val r = root()
                check(window == r.windowId && down && path == "root/0")
                return walk(r).single { it.isScrollable }.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            }
        }
    }

    private fun setupList(scenario: ActivityScenario<TestTargetActivity>, clicks: java.util.concurrent.atomic.AtomicInteger) {
        scenario.onActivity { a ->
            a.setContentView(ScrollView(a).apply {
                addView(LinearLayout(a).apply {
                    orientation = LinearLayout.VERTICAL
                    repeat(60) { n ->
                        addView(TextView(a).apply {
                            text = "Entry $n"
                            minHeight = resources.displayMetrics.heightPixels / 24
                            if (n == 2) setOnClickListener { clicks.incrementAndGet() }
                        })
                    }
                })
            })
        }
        SystemClock.sleep(900)
    }

    /** Functional contract test: proves stable publication, stale-observation rejection, and list lookup. */
    @Test fun boundedDeviceLoop() = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val ui = inst.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        ActivityScenario.launch(TestTargetActivity::class.java).use { scenario ->
            val clicks = java.util.concurrent.atomic.AtomicInteger()
            setupList(scenario, clicks)
            val pkg = ctx.packageName
            val phone = fixturePhone(ctx, ui, pkg)
            val repeats = InstrumentationRegistry.getArguments().getString("rounds")?.toIntOrNull()?.coerceIn(1, 30) ?: 1
            val modes = listOf(PrepMode.BASELINE, PrepMode.AUTO)
            val minutes = InstrumentationRegistry.getArguments().getString("soakMinutes")?.toIntOrNull()?.coerceIn(0, 60) ?: 0
            val until = SystemClock.elapsedRealtime() + minutes * 60000L
            val order = sequence {
                var cycle = 0
                do {
                    yieldAll(if (cycle % 2 == 0) modes else modes.reversed())
                    cycle++
                } while (cycle < repeats || SystemClock.elapsedRealtime() < until)
            }
            for ((trial, mode) in order.withIndex()) {
                scenario.onActivity { a -> (a.findViewById<FrameLayout>(android.R.id.content).getChildAt(0) as ScrollView).scrollTo(0, 0) }
                SystemClock.sleep(450)
                val prep = Preparation({ mode }, { true }, {}, { _, _, _ -> })
                val events = MutableStateFlow(0L)
                val hits = java.util.concurrent.atomic.AtomicInteger()
                val stable = kotlinx.coroutines.CompletableDeferred<Unit>()
                val model = ObservationBuffer(phone, { true }, { events.value }, { it == pkg }, { event, state, _ ->
                    if (event == "sample" && state?.stable == true) stable.complete(Unit)
                    if (event == "hit") hits.incrementAndGet()
                }, { events }, {}, { false })
                val watcher = if (mode == PrepMode.AUTO) model.watch(this, MutableStateFlow(true)) else null
                try {
                    if (watcher != null) kotlinx.coroutines.withTimeout(5000) { stable.await() }
                    val dispatcher = PhoneDispatcher(if (watcher == null) phone else model, AndroidClock, preparation = prep)
                    val start = SystemClock.uptimeMillis()
                    val first = dispatcher.handle("phone.screen", buildJsonObject { put("include_image", false); put("upload", false) })
                    check(first["ok"] == JsonPrimitive(true))
                    if (watcher != null) {
                        check(hits.get() == 1) { "hits=" + hits.get() + " reason=" + phone.diagnostics?.snapshot()?.get("preview_skipped") }
                        events.value++
                        val blocked = dispatcher.handle("phone.tap", buildJsonObject { put("label", "Entry 2") })
                        check(blocked["ok"] == JsonPrimitive(false) && clicks.get() == trial && blocked.toString().contains("stale observation"))
                        check(dispatcher.handle("phone.screen", buildJsonObject { put("include_image", false); put("upload", false) })["ok"] == JsonPrimitive(true))
                        inst.sendStatus(2, android.os.Bundle().apply { putString("continuous", "stable cache hit, stale tap blocked, screen refreshed") })
                    }
                    kotlinx.coroutines.delay(150)
                    val tap = dispatcher.handle("phone.tap", buildJsonObject { put("label", "Entry 2") })
                    check(tap["ok"] == JsonPrimitive(true) && clicks.get() == trial + 1) { "fixture tap failed" }
                    val result = dispatcher.handle("phone.read_list", buildJsonObject {
                        put("package", pkg); put("stop_text", "Entry 42"); put("max_scrolls", 8)
                    })
                    val body = result["payload"]?.jsonObject
                    val report = "round=${trial / 2 + 1} mode=$mode stop=${body?.get("stopped_by")} scrolls=${body?.get("scrolls")} ms=${SystemClock.uptimeMillis() - start}"
                    inst.sendStatus(2, android.os.Bundle().apply { putString("fixture", report) })
                    check(body?.get("stopped_by") == JsonPrimitive("target_found")) { report }
                    check(checkNotNull(body).getValue("scrolls").jsonPrimitive.int > 0)
                } finally { watcher?.cancelAndJoin(); prep.cancel() }
            }
        }
        Unit
    }

    /** Fair performance benchmark: identical start boundary (no pre-wait for cache) and identical step sequence. */
    @Test fun fairPerformanceComparison() = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val ui = inst.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        ActivityScenario.launch(TestTargetActivity::class.java).use { scenario ->
            val clicks = java.util.concurrent.atomic.AtomicInteger()
            setupList(scenario, clicks)
            val pkg = ctx.packageName
            val phone = fixturePhone(ctx, ui, pkg)
            val rounds = InstrumentationRegistry.getArguments().getString("rounds")?.toIntOrNull()?.coerceIn(1, 10) ?: 3
            val order = (0 until rounds).flatMap { c -> if (c % 2 == 0) listOf(PrepMode.BASELINE, PrepMode.AUTO) else listOf(PrepMode.AUTO, PrepMode.BASELINE) }
            for ((trial, mode) in order.withIndex()) {
                scenario.onActivity { a -> (a.findViewById<FrameLayout>(android.R.id.content).getChildAt(0) as ScrollView).scrollTo(0, 0) }
                SystemClock.sleep(450)
                val bgSamples = java.util.concurrent.atomic.AtomicInteger()
                val hits = java.util.concurrent.atomic.AtomicInteger()
                val maxLockWait = java.util.concurrent.atomic.AtomicLong()
                val prep = Preparation({ mode }, { true }, {}, { _, _, _ -> })
                val events = MutableStateFlow(0L)
                val model = ObservationBuffer(phone, { true }, { events.value }, { it == pkg }, { event, _, v ->
                    when (event) {
                        "sample" -> bgSamples.incrementAndGet()
                        "hit" -> hits.incrementAndGet()
                        "fg_lock_wait" -> maxLockWait.accumulateAndGet(v, ::maxOf)
                    }
                }, { events }, {}, { false })
                val start = SystemClock.uptimeMillis()
                val watcher = if (mode == PrepMode.AUTO) model.watch(this, MutableStateFlow(true)) else null
                try {
                    val dispatcher = PhoneDispatcher(if (watcher == null) phone else model, AndroidClock, preparation = prep)
                    check(dispatcher.handle("phone.screen", buildJsonObject { put("include_image", false); put("upload", false) })["ok"] == JsonPrimitive(true))
                    check(dispatcher.handle("phone.tap", buildJsonObject { put("label", "Entry 2") })["ok"] == JsonPrimitive(true))
                    val result = dispatcher.handle("phone.read_list", buildJsonObject {
                        put("package", pkg); put("stop_text", "Entry 42"); put("max_scrolls", 8)
                    })
                    val elapsed = SystemClock.uptimeMillis() - start
                    val body = result["payload"]?.jsonObject
                    check(body?.get("stopped_by") == JsonPrimitive("target_found"))
                    val report = "fair round=${trial / 2 + 1} mode=$mode ms=$elapsed bg_samples=${bgSamples.get()} hits=${hits.get()} max_lock_wait_ms=${maxLockWait.get()}"
                    inst.sendStatus(2, android.os.Bundle().apply { putString("fair_bench", report) })
                } finally { watcher?.cancelAndJoin(); prep.cancel() }
            }
        }
        Unit
    }
}
