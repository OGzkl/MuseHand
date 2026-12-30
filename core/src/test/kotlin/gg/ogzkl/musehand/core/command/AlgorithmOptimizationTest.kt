// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.muse.MuseControlDecoder
import gg.ogzkl.musehand.core.muse.MuseControlFraming
import gg.ogzkl.musehand.core.muse.MuseNoiseException
import gg.ogzkl.musehand.core.muse.VoiceEndDetector
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AlgorithmOptimizationTest {
    @Test
    fun utf8LengthMatchesExactCompactJsonEncoding() {
        val controls = (0..0x1F).joinToString("") { it.toChar().toString() }
        val payload = buildJsonObject {
            put("ascii", "hello \"world\" \\ path\n\r\t\b\u000c\u007f")
            put("controls", controls)
            put("cjk", "加入购物车 · 确认订单 ¥199.50")
            put("emoji", "🚀🎵👨‍👩‍👧‍👦")
            put("num", 123456)
            put("bool", true)
            put("nil", JsonNull)
            put("arr", JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive(2), JsonPrimitive("中文"))))
            put("nested", buildJsonObject { put("k\"1", "v\\2\u0001") })
        }
        assertEquals(payload.toString().encodeToByteArray().size, Utf8Length.jsonBytes(payload))
        assertEquals(
            JsonPrimitive("line \"with\" 中🚀\n\u0000").toString().encodeToByteArray().size,
            Utf8Length.quotedJsonStringBytes("line \"with\" 中🚀\n\u0000"),
        )
    }

    @Test
    fun treeSignatureAndHandleMatchReferenceListHashBitForBit() {
        val items = listOf(
            ScreenItem("12:34", 10.2, 20.7, 90.4, 50.6, checked = true, focused = true, app = "com.demo", role = "TextView", row = 1),
            ScreenItem("提交订单", 12.0, 120.0, 300.0, 180.0, clickable = true, selected = true, resourceId = "com.demo:id/submit", listKey = "root/0", column = 2),
        )
        val snap = ScreenSnapshot(360.0, 800.0, items, packageName = "com.demo")

        val expectedOf = items.map {
            listOf(it.text, it.left.roundToInt(), it.top.roundToInt(), it.right.roundToInt(), it.bottom.roundToInt(),
                it.checked, it.selected, it.focused)
        }.hashCode() * 31 + snap.packageName.hashCode()
        assertEquals(expectedOf, TreeSignature.content(snap))

        val expectedStructural = items.map {
            listOf(TreeSignature.foldDynamic(it.text), it.left.roundToInt(), it.top.roundToInt(), it.right.roundToInt(), it.bottom.roundToInt(),
                it.checked, it.selected, it.focused, it.editable, it.clickable, it.role, it.row, it.column)
        }.hashCode() * 31 + snap.packageName.hashCode()
        assertEquals(expectedStructural, TreeSignature.layout(snap))

        for (item in items) {
            val refStruct = listOf(item.role, item.app, item.windowId, item.within, item.listKey,
                item.row, item.column, item.resourceId, item.editable, item.clickable, item.description,
                item.left.roundToInt(), item.top.roundToInt(), item.right.roundToInt(), item.bottom.roundToInt())
            val expectedHandle = "v1.${item.text.hashCode().toUInt().toString(36)}.${refStruct.hashCode().toUInt().toString(36)}"
            assertEquals(expectedHandle, ScreenItems.handle(item))
        }
    }

    @Test
    fun collapseRowsSweepLinePreservesNestedTieBreakAndLargeCardAnchor() {
        val backdrop = ScreenItem("", 0.0, 0.0, 360.0, 800.0, clickable = true, app = "com.shop", windowId = 1)
        val cardA = ScreenItem("", 10.0, 100.0, 350.0, 260.0, clickable = true, app = "com.shop", windowId = 1)
        val cardB = ScreenItem("", 10.0, 100.0, 350.0, 260.0, clickable = true, app = "com.shop", windowId = 1) // equal area tie -> cardA wins
        val title = ScreenItem("无线耳机", 24.0, 120.0, 200.0, 150.0, app = "com.shop", windowId = 1)
        val price = ScreenItem("¥299", 24.0, 160.0, 120.0, 185.0, app = "com.shop", windowId = 1)
        val otherWin = ScreenItem("弹窗提示", 24.0, 120.0, 200.0, 150.0, app = "com.shop", windowId = 2)
        val result = ScreenItems.collapseRows(listOf(backdrop, cardA, cardB, title, price, otherWin))

        val mergedA = result.first { it.text == "无线耳机 · ¥299" }
        // Large empty card anchors onto first absorbed child ("无线耳机") bounds.
        assertEquals(24.0, mergedA.left)
        assertEquals(120.0, mergedA.top)
        assertEquals(200.0, mergedA.right)
        assertEquals(150.0, mergedA.bottom)
        assertTrue(result.any { it.text == "弹窗提示" && it.windowId == 2 })
    }

    @Test
    fun withoutRepeatsHandlesManyDuplicateButtonsAndNestedContainers() {
        val raw = mutableListOf<ScreenItem>()
        // 30 distinct rows with identical text "加入购物车" (row == null exercises Y-sorted lower-bound scan)
        for (i in 0 until 30) {
            val y = i * 40.0
            raw += ScreenItem("加入购物车", 200.0, y, 340.0, y + 32.0, windowId = 1)
            // Outer wrapper repeating the same text on row 5 should be dropped in favor of inner box
            if (i == 5) {
                raw += ScreenItem("加入购物车", 190.0, y - 2.0, 350.0, y + 34.0, windowId = 1)
            }
        }
        val arranged = ScreenItems.arrange(raw, 360.0, 2000.0, full = true)
        assertEquals(30, arranged.size)
        assertEquals(200.0, arranged[5].left)
    }

    @Test
    fun overlapAndVisuallyQuietHandleStickyHeadersAndAnimations() {
        assertEquals(2, PageQueries.overlap(listOf("a", "b", "c", "d"), listOf("c", "d", "e", "f")))
        // One sticky header before two-row overlap
        assertEquals(3, PageQueries.overlap(listOf("hdr", "a", "b", "c"), listOf("hdr", "b", "c", "d")))
        // Ambiguous overlap returns null
        assertNull(PageQueries.overlap(listOf("x", "x", "x"), listOf("x", "x", "y")))

        val base = IntArray(100) { 10 }
        val blink = base.copyOf().apply { this[0] = 99; this[1] = 99; this[2] = 99 } // 3% changed, oscillating
        assertFalse(PageQueries.visuallyQuiet(null, base, blink))
        assertTrue(PageQueries.visuallyQuiet(base, blink, base))
        val smallChange = base.copyOf().apply { this[0] = 99 } // 1% < 2%
        assertTrue(PageQueries.visuallyQuiet(null, base, smallChange))
    }

    @Test
    fun controlDecoderHandlesFragmentedAndMultipleFrames() {
        val decoder = MuseControlDecoder()
        val f1 = MuseControlFraming.encode(buildJsonObject { put("id", 1); put("msg", "hello") })
        val f2 = MuseControlFraming.encode(buildJsonObject { put("id", 2); put("msg", "world") })
        val empty = byteArrayOf(0, 0, 0, 0)
        val stream = f1 + empty + f2
        val parsed = mutableListOf<String>()
        for (b in stream) {
            for (obj in decoder.feed(byteArrayOf(b))) {
                parsed += obj["msg"]!!.toString()
            }
        }
        assertEquals(listOf("\"hello\"", "\"world\""), parsed)

        val oversized = byteArrayOf(0x01, 0x00, 0x40, 0x00) // > 4 MiB
        assertFailsWith<MuseNoiseException.PayloadTooLarge> {
            MuseControlDecoder().feed(oversized)
        }
    }

    @Test
    fun shiftDeltaStaysBoundedOnRepeatedRows() {
        var now = 1000L
        val history = DeltaHistory(object : Clock {
            override fun nowMs() = now
            override suspend fun sleep(ms: Long) { now += ms }
        })
        val oldRows = JsonArray(List(40) { i ->
            buildJsonObject { put("text", if (i < 20) "重复项" else "商品-$i") }
        })
        val newRows = JsonArray(List(40) { i ->
            buildJsonObject { put("text", if (i < 2) "新头部-$i" else if (i < 22) "重复项" else "商品-${i - 2}") }
        })
        history.record("pkg", "obs-1", oldRows)
        val out = mutableMapOf<String, kotlinx.serialization.json.JsonElement>(
            "texts" to newRows,
            "observation_id" to JsonPrimitive("obs-2"),
        )
        history.update(Params(buildJsonObject { put("since_observation_id", "obs-1") }), "pkg", out, null)
        val delta = out["text_delta"]?.jsonObject
        assertNotNull(delta)
        assertTrue(delta["copy"]!!.jsonArray.isNotEmpty())
    }

    @Test
    fun voiceEndDetectorIgnoresConstantDcBias() {
        val vad = VoiceEndDetector(16_000, VoiceEndDetector.FAST_QUIET_SECONDS, VoiceEndDetector.FAST_RESUMED_SECONDS)
        val biasedSilence = ShortArray(1600) { 650 }
        repeat(15) { assertFalse(vad.feed(biasedSilence)) }
        assertFalse(vad.heardSpeech, "constant hardware DC bias should not trigger speech")

        val biasedSpeech = ShortArray(1600) { (650 + 2500 * sin(it * 0.08)).toInt().toShort() }
        repeat(3) { assertFalse(vad.feed(biasedSpeech)) }
        assertTrue(vad.heardSpeech)

        var ended = false
        repeat(15) { if (!ended) ended = vad.feed(biasedSilence) }
        assertTrue(ended, "should end cleanly on biased silence after speech")
    }
}
