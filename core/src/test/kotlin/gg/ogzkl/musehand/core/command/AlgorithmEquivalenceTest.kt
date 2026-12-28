// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.link.NdjsonBuffer
import gg.ogzkl.musehand.core.muse.MuseControlDecoder
import gg.ogzkl.musehand.core.muse.MuseControlFraming
import gg.ogzkl.musehand.core.muse.MuseNoiseException
import gg.ogzkl.musehand.core.muse.SpeechPause
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AlgorithmEquivalenceTest {
    private fun naiveCollapseContainers(items: List<ScreenItem>): List<ScreenItem> {
        val absorbed = hashSetOf<Int>()
        val extraLabels = hashMapOf<Int, MutableList<String>>()
        val absorbedChildren = hashMapOf<Int, MutableList<ScreenItem>>()
        for (i in items.indices) {
            val child = items[i]
            if (child.password || child.editable || child.focused || child.clickable || child.scrollable || child.text.isBlank()) continue
            var containerIdx = -1
            var containerArea = Double.MAX_VALUE
            for (j in items.indices) {
                if (j == i) continue
                val parent = items[j]
                if (!parent.clickable || parent.password || parent.editable || parent.windowId != child.windowId || parent.app != child.app) continue
                if (parent.left <= child.left && parent.top <= child.top && parent.right >= child.right && parent.bottom >= child.bottom) {
                    val area = parent.width * parent.height
                    if (area < containerArea) {
                        containerArea = area
                        containerIdx = j
                    }
                }
            }
            if (containerIdx >= 0) {
                absorbed.add(i)
                extraLabels.getOrPut(containerIdx) { mutableListOf() }.add(child.text)
                absorbedChildren.getOrPut(containerIdx) { mutableListOf() }.add(child)
            }
        }
        if (absorbed.isEmpty()) return items
        return items.indices.mapNotNull { i ->
            if (i in absorbed) return@mapNotNull null
            val item = items[i]
            val extras = extraLabels[i] ?: return@mapNotNull item
            val combined = (listOfNotNull(item.text.takeIf(String::isNotBlank)) + extras).distinct()
            val mergedText = ScreenItems.shortened(combined.joinToString(" · "))
            val children = absorbedChildren[i].orEmpty()
            val largeEmpty = item.text.isBlank() && children.isNotEmpty() &&
                (item.height > 110.0 || item.width * item.height > 28_000.0)
            if (largeEmpty) {
                val anchor = children.first()
                item.copy(text = mergedText, left = anchor.left, top = anchor.top, right = anchor.right, bottom = anchor.bottom)
            } else item.copy(text = mergedText)
        }
    }

    private fun naiveWithoutRepeats(items: List<ScreenItem>): List<ScreenItem> {
        val groups = items.indices.groupBy { items[it].text }
        return items.filterIndexed { i, outer ->
            outer.text.isBlank() || groups.getValue(outer.text).none { j ->
                val inner = items[j]
                j != i && inner.windowId == outer.windowId && inner.resourceId == outer.resourceId &&
                    inner.row == outer.row && inner.editable == outer.editable &&
                    outer.left <= inner.left && outer.top <= inner.top && outer.right >= inner.right && outer.bottom >= inner.bottom &&
                    (inner.width < outer.width || inner.height < outer.height || j < i)
            }
        }
    }

    @Test
    fun collapseRowsMatchesNaiveAcrossSmallMediumAndDenseRandomLayouts() {
        val rng = Random(20261227)
        val sizes = listOf(6, 12, 35, 80, 140)
        for (size in sizes) {
            repeat(6) {
                val items = mutableListOf<ScreenItem>()
                // Add full-screen & overlapping column containers to stress horizontal strips + sweep-line.
                val parentCount = size / 2
                for (p in 0 until parentCount) {
                    val col = rng.nextInt(3)
                    val l = if (p == 0) 0.0 else col * 115.0 + rng.nextInt(0, 15)
                    val w = if (p == 0) 360.0 else rng.nextInt(90, 140).toDouble()
                    val t = if (p == 0) 0.0 else rng.nextInt(0, 1200).toDouble()
                    val h = if (p == 0) 1400.0 else rng.nextInt(60, 260).toDouble()
                    val win = if (rng.nextInt(10) == 0) 2 else 1
                    val app = if (rng.nextInt(12) == 0) "com.other" else "com.shop"
                    val label = if (rng.nextBoolean()) "" else "Card$p"
                    items += ScreenItem(label, l, t, l + w, t + h, clickable = true, windowId = win, app = app)
                }
                for (c in 0 until (size - parentCount)) {
                    val l = rng.nextInt(5, 310).toDouble()
                    val t = rng.nextInt(5, 1300).toDouble()
                    val w = rng.nextInt(20, 70).toDouble()
                    val h = rng.nextInt(15, 40).toDouble()
                    val win = if (rng.nextInt(10) == 0) 2 else 1
                    val app = if (rng.nextInt(12) == 0) "com.other" else "com.shop"
                    items += ScreenItem("T$c", l, t, l + w, t + h, clickable = false, windowId = win, app = app)
                }
                items.shuffle(rng)
                assertEquals(naiveCollapseContainers(items), ScreenLayout.collapseRows(items))
            }
        }
    }

    @Test
    fun withoutRepeatsMatchesNaiveAcrossRandomDuplicateLayouts() {
        val rng = Random(424242)
        val labels = listOf("加入购物车", "点赞", "收藏", "去结算", "查看详情")
        repeat(25) {
            val n = rng.nextInt(4, 90)
            val items = List(n) { idx ->
                val text = labels[rng.nextInt(labels.size)]
                val l = rng.nextInt(0, 200).toDouble()
                val t = rng.nextInt(0, 900).toDouble()
                val w = rng.nextInt(20, 160).toDouble()
                val h = rng.nextInt(16, 120).toDouble()
                val row = if (rng.nextBoolean()) null else rng.nextInt(0, 4)
                val res = if (rng.nextBoolean()) "id/btn" else null
                ScreenItem(text, l, t, l + w, t + h, windowId = rng.nextInt(1, 3), resourceId = res, row = row, editable = idx % 17 == 0)
            }
            assertEquals(naiveWithoutRepeats(items), ScreenLayout.withoutRepeats(items))
        }
    }

    @Test
    fun shiftDeltaReconstructsTargetRowsExactly() {
        fun reconstruct(oldRows: JsonArray, delta: JsonObject): List<JsonElement> {
            val size = delta["size"]!!.jsonPrimitive.int
            val rebuilt = arrayOfNulls<JsonElement>(size)
            delta["copy"]?.jsonArray?.forEach { entry ->
                val arr = entry.jsonArray
                val oldStart = arr[0].jsonPrimitive.int
                val newStart = arr[1].jsonPrimitive.int
                val len = arr[2].jsonPrimitive.int
                for (k in 0 until len) rebuilt[newStart + k] = oldRows[oldStart + k]
            }
            delta["replace"]?.jsonObject?.forEach { (idx, value) ->
                rebuilt[idx.toInt()] = value
            }
            return rebuilt.map { checkNotNull(it) }
        }

        var now = 1000L
        val clock = object : Clock {
            override fun nowMs() = now
            override suspend fun sleep(ms: Long) { now += ms }
        }
        val history = DeltaHistory(clock)
        // Unevenly distributed duplicate rows + shifted unique blocks + deletions.
        val oldRows = JsonArray(buildList {
            repeat(18) { add(buildJsonObject { put("text", "热销标签") }) }
            for (i in 0 until 25) add(buildJsonObject { put("text", "商品-$i"); put("y", i * 40) })
            repeat(6) { add(buildJsonObject { put("text", "热销标签") }) }
        })
        val newRows = JsonArray(buildList {
            add(buildJsonObject { put("text", "置顶通知") })
            repeat(18) { add(buildJsonObject { put("text", "热销标签") }) }
            for (i in 3 until 25) add(buildJsonObject { put("text", "商品-$i"); put("y", i * 40) })
            add(buildJsonObject { put("text", "底部加载") })
        })
        history.record("com.shop", "obs-1", oldRows)
        val out = mutableMapOf<String, JsonElement>(
            "texts" to newRows,
            "observation_id" to JsonPrimitive("obs-2"),
        )
        history.update(Params(buildJsonObject { put("since_observation_id", "obs-1") }), "com.shop", out, null)
        val delta = out["text_delta"]?.jsonObject
        assertNotNull(delta)
        assertEquals(newRows.toList(), reconstruct(oldRows, delta))
    }

    @Test
    fun unicodeSafeTruncationNeverLeavesUnpairedSurrogates() {
        val emoji = "🚀" // 2 UTF-16 code units
        val at200 = "a".repeat(198) + emoji + "tail" // high surrogate sits at index 198 (199th char == MAX_CHARS - 1)
        val short200 = ScreenItems.shortened(at200)
        assertTrue(short200.endsWith("…"))
        assertFalse(short200[short200.length - 2].isHighSurrogate())

        val at160 = "中".repeat(159) + emoji + "end"
        val cut160 = Utf8Length.safeTake(at160, 160)
        assertEquals(159, cut160.length)
        assertFalse(cut160.last().isHighSurrogate())

        // Lone surrogates are conservatively bounded (>= JVM UTF-8 '?' 1-byte and matching strict U+FFFD 3-byte).
        val loneHigh = "\uD83D"
        val loneLow = "\uDE80"
        assertTrue(Utf8Length.quotedJsonStringBytes(loneHigh) >= JsonPrimitive(loneHigh).toString().encodeToByteArray().size)
        assertTrue(Utf8Length.quotedJsonStringBytes(loneLow) >= JsonPrimitive(loneLow).toString().encodeToByteArray().size)
    }

    @Test
    fun ndjsonBufferHandlesMultiByteSplitsAndRejectsOverflow() {
        val buf = NdjsonBuffer(maxLineBytes = 128)
        val line1 = """{"msg":"你好🚀世界"}"""
        val line2 = """{"msg":"第二行"}"""
        val payload = "$line1\n\n$line2\n".encodeToByteArray()
        val got = mutableListOf<String>()
        for (b in payload) {
            assertTrue(buf.feed(byteArrayOf(b)) { got += it })
        }
        assertEquals(listOf(line1, "", line2), got)
        assertEquals(0, buf.bufferedBytes)

        // Unterminated stream exceeding maxLineBytes must abort cleanly and free memory.
        val overflow = ByteArray(200) { 'x'.code.toByte() }
        assertFalse(buf.feed(overflow) {})
        assertEquals(0, buf.bufferedBytes)

        // MuseControlDecoder rejects an oversized frame header before allocating payload storage.
        val decoder = MuseControlDecoder()
        val header = MuseControlFraming.encodeRaw(ByteArray(0))
        assertEquals(emptyList(), decoder.feed(header))
        val hugeChunk = ByteArray(MuseControlFraming.MAX_INBOUND_MESSAGE_BYTES + 16).apply {
            this[0] = 0x01; this[1] = 0x00; this[2] = 0x40; this[3] = 0x00 // 4 MiB + 1
        }
        assertFailsWith<MuseNoiseException.PayloadTooLarge> { decoder.feed(hugeChunk) }
    }

    @Test
    fun collectionReaderReverseAndSemanticNavigationAndSpeechPause() = runTest {
        val clock = FakeClock()
        val phone = FakePhone(clock)
        phone.pkg = "com.shop"
        fun row(text: String, r: Int) = ScreenItem(text, 10.0, r * 50.0, 300.0, r * 50.0 + 40.0,
            app = "com.shop", windowId = 1, listKey = "root/0", row = r, column = 0)
        phone.items = mutableListOf(row("第2页-A", 2), row("第2页-B", 3), row("跨页商品完整标题", 4))
        var step = 0
        val adapter = object : PhoneActions by phone {
            override suspend fun moveList(pkg: String, window: Int, path: String, touch: Long, down: Boolean, amount: Float): Boolean {
                step++
                phone.items = when (step) {
                    1 -> mutableListOf(row("跨页商品完整标题", 4), row("¥99", 4), row("第3页-C", 5))
                    else -> mutableListOf(row("第1页-目标", 1), row("第2页-A", 2), row("第2页-B", 3))
                }
                return step <= 2
            }
        }
        val res = PhoneDispatcher(adapter, clock).handle("phone.read_list", buildJsonObject {
            put("package", "com.shop")
            put("direction", "auto")
            put("stop_text", "第1页-目标")
            put("max_scrolls", 4)
        })["payload"]!!.jsonObject
        assertEquals(JsonPrimitive(1), res["merged"])
        assertTrue(res["cards"]!!.jsonArray.size >= 4)

        // Semantic destination lookup resolves without raw integer page_key.
        val navPhone = object : PhoneActions by phone {
            override fun packageVersion(pkg: String) = 10L
        }
        val nav = LocalNavigation(navPhone)
        val btnId = "com.shop:id/battery"
        val homeSnap = ScreenSnapshot(400.0, 800.0, listOf(
            ScreenItem("设置", 20.0, 20.0, 120.0, 60.0, app = "com.shop", windowId = 1),
            ScreenItem("电池", 20.0, 120.0, 200.0, 160.0, app = "com.shop", windowId = 1, resourceId = btnId, clickable = true),
        ), "com.shop")
        val batterySnap = ScreenSnapshot(400.0, 800.0, listOf(
            ScreenItem("电池", 20.0, 20.0, 120.0, 60.0, app = "com.shop", windowId = 1),
            ScreenItem("省电模式", 20.0, 120.0, 200.0, 160.0, app = "com.shop", windowId = 1),
        ), "com.shop")
        val sHome = VisualFrame.State("com.shop", 1, 0, 400.0, 800.0, 10, 10, false, setOf("com.shop"), 1L, 0L)
        val sBat = sHome.copy(structural = 20)
        val learnParams = Params(buildJsonObject { put("navigation", true); put("resource_id", btnId) })
        nav.learn(learnParams, sHome, sBat, batterySnap, true, mutableMapOf())
        val suggestion = mutableMapOf<String, JsonElement>()
        nav.suggest(Params(buildJsonObject { put("navigation", true); put("destination", "电池") }), sHome, homeSnap, suggestion)
        assertEquals(JsonPrimitive(btnId), suggestion["next_resource_id"])
        assertEquals(JsonPrimitive(1), suggestion["remaining_steps"])

        // Decoupled SpeechPause retains generous natural pause independent of ActionSpeed.
        assertTrue(SpeechPause.NATURAL.quietSeconds > SpeechPause.BRIEF.quietSeconds)
        assertTrue(SpeechPause.PATIENT.quietSeconds > SpeechPause.NATURAL.quietSeconds)
    }
}
