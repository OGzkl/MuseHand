// SPDX-License-Identifier: Apache-2.0
package gg.ogzkl.musehand.core.command

import kotlin.test.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*

class CollectionUniqueTrackCTest {

    private fun cardNodes(
        row: Int,
        y: Double,
        texts: List<String>,
        pkg: String = "com.shop.app",
        win: Int = 1,
        path: String = "root/1",
        resId: String? = null,
    ): List<ScreenItem> = texts.mapIndexed { idx, t ->
        ScreenItem(
            text = t,
            left = 10.0, top = y + idx * 18.0, right = 360.0, bottom = y + idx * 18.0 + 16.0,
            app = pkg, resourceId = resId, windowId = win, row = row, column = 0,
            listKey = path, listColumn = 0, clickable = idx == 0,
        )
    }

    @Test
    fun entityIdentityNormalizesDynamicNoisePreservesYearAndFlagsWeakTitle() {
        // Tier 1: BUSINESS_ID
        val sku1 = CardModel.entityIdentity(listOf("无线耳机", "SKU:AB12345", "¥299"))
        val sku2 = CardModel.entityIdentity(listOf("无线耳机", "SKU:AB12345", "¥259", "500人看过"))
        assertEquals(IdentityStrength.BUSINESS_ID, sku1.strength)
        assertEquals(sku1.key, sku2.key)

        // Tier 2: STRONG_COMPOSITE merges same product with changed price/viewers/countdown.
        val p1 = CardModel.entityIdentity(listOf("无线降噪耳机 Pro", "官方旗舰店", "¥299", "3000人看过", "距结束02:15:30"))
        val p2 = CardModel.entityIdentity(listOf("无线降噪耳机 Pro", "官方旗舰店", "¥279", "3200人看过", "距结束01:10:00"))
        assertEquals(IdentityStrength.STRONG_COMPOSITE, p1.strength)
        assertEquals(p1.key, p2.key)

        // Tier 2: Title(YYYY) preserves year so remakes never merge.
        val dune1984 = CardModel.entityIdentity(listOf("沙丘(1984)", "7.8分"))
        val dune2021 = CardModel.entityIdentity(listOf("沙丘(2021)", "8.3分"))
        assertEquals(IdentityStrength.STRONG_COMPOSITE, dune1984.strength)
        assertEquals(IdentityStrength.STRONG_COMPOSITE, dune2021.strength)
        assertNotEquals(dune1984.key, dune2021.key)

        // Tier 3: Weak short title alone -> WEAK_TITLE so conflicts are flagged as possible_duplicates.
        val weak1 = CardModel.entityIdentity(listOf("连衣裙", "¥99"))
        val weak2 = CardModel.entityIdentity(listOf("连衣裙", "¥159"))
        assertEquals(IdentityStrength.WEAK_TITLE, weak1.strength)
        assertEquals(weak1.key, weak2.key)
    }

    @Test
    fun readerCountsConfirmedUniqueIgnoresPriceChangeDuplicatesAndVerifiesStart() = runTest {
        val clock = FakeClock(1000L)
        val base = FakePhone(clock).apply { pkg = "com.shop.app" }
        val pages = listOf(
            // Page 0 starts at row 0 -> start_verified = true
            cardNodes(0, 100.0, listOf("无线降噪耳机 Pro", "声学旗舰店", "¥299")) +
                cardNodes(1, 260.0, listOf("机械键盘 K8", "外设官方店", "¥499")),
            // Page 1 has same item #0 with updated price (same entity, different item_key!) + new item #2
            cardNodes(0, 100.0, listOf("无线降噪耳机 Pro", "声学旗舰店", "¥279")) +
                cardNodes(2, 260.0, listOf("超轻鼠标 M1", "外设官方店", "¥199")),
        )
        var pageIdx = 0
        val phone = object : PhoneActions by base {
            override suspend fun snapshot(): ScreenSnapshot =
                ScreenSnapshot(400.0, 800.0, pages[pageIdx], "com.shop.app", activeWindow = 1)
            override suspend fun moveList(pkg: String, window: Int, path: String, touch: Long, down: Boolean, amount: Float): Boolean {
                if (pageIdx + 1 >= pages.size) return false
                pageIdx++
                base.lastEvent = clock.now
                return true
            }
        }

        val reader = CollectionReader(phone, clock) { OwnerPolicy() }
        val result = reader.read(Params(buildJsonObject {
            put("package", "com.shop.app")
            put("container", "root/1")
            put("max_items", 3)
            put("max_scrolls", 2)
        }))
        assertEquals(JsonPrimitive(true), result["ok"])
        val payload = result["payload"]!!.jsonObject
        // Raw rows include the re-priced row, but confirmed_unique accurately hits 3 distinct entities!
        assertEquals(JsonPrimitive(3), payload["confirmed_unique"])
        assertEquals(JsonPrimitive(true), payload["start_verified"])
        assertEquals(JsonPrimitive(0), payload["possible_duplicates"])
        assertEquals(JsonPrimitive("item_limit"), payload["stopped_by"])
        // item_key keeps 18-char format compatibility.
        val cards = payload["cards"]!!.jsonArray
        assertTrue(cards.all { it.jsonObject["item_key"]!!.jsonPrimitive.content.matches(Regex("[a-f0-9-]{18}")) })
    }

    @Test
    fun weakTitleConflictFlagsPossibleDuplicatesAndPartialAndChecksLastPageResumeAnchor() = runTest {
        val clock = FakeClock(1000L)
        val base = FakePhone(clock).apply { pkg = "com.shop.app" }
        val pages = listOf(
            // Start at row 5 (not top) -> start_verified = false
            cardNodes(5, 100.0, listOf("连衣裙", "¥99")) +
                cardNodes(6, 260.0, listOf("连衣裙", "¥159")),
            cardNodes(6, 100.0, listOf("连衣裙", "¥159")) +
                cardNodes(7, 260.0, listOf("牛仔裤 M码", "潮流官方店", "¥199")),
        )
        var pageIdx = 0
        val phone = object : PhoneActions by base {
            override suspend fun snapshot(): ScreenSnapshot =
                ScreenSnapshot(400.0, 800.0, pages[pageIdx], "com.shop.app", activeWindow = 1)
            override suspend fun moveList(pkg: String, window: Int, path: String, touch: Long, down: Boolean, amount: Float): Boolean {
                if (pageIdx + 1 >= pages.size) return false
                pageIdx++
                base.lastEvent = clock.now
                return true
            }
        }
        val reader = CollectionReader(phone, clock) { OwnerPolicy() }
        val res = reader.read(Params(buildJsonObject {
            put("package", "com.shop.app")
            put("container", "root/1")
            put("direction", "down")
            put("max_items", 5)
            put("max_scrolls", 1)
        }))
        val payload = res["payload"]!!.jsonObject
        assertEquals(JsonPrimitive(false), payload["start_verified"])
        assertEquals(JsonPrimitive(2), payload["confirmed_unique"])
        assertEquals(JsonPrimitive(1), payload["possible_duplicates"])
        assertEquals(JsonPrimitive(true), payload["partial"])
        assertEquals(JsonPrimitive("available"), payload["resume_anchor_status"])
        val resumeKey = payload["resume_after"]?.jsonPrimitive?.content
        assertNotNull(resumeKey)
        assertTrue(resumeKey.matches(Regex("[a-f0-9-]{18}")))
        // Resuming from the last visible page anchor succeeds cleanly.
        val resumed = reader.read(Params(buildJsonObject {
            put("package", "com.shop.app")
            put("container", "root/1")
            put("direction", "down")
            put("resume_after", resumeKey)
            put("max_items", 5)
            put("max_scrolls", 0)
        }))
        assertEquals(JsonPrimitive(true), resumed["ok"])
        assertEquals(JsonPrimitive(0), resumed["payload"]!!.jsonObject["raw_rows"])
    }

    @Test
    fun mergedClippedCardNeverProducesNegativeGaps() = runTest {
        val clock = FakeClock(1000L)
        val base = FakePhone(clock).apply { pkg = "com.shop.app" }
        val pages = listOf(
            cardNodes(0, 100.0, listOf("超长标题商品A(2024)", "说明文字片段")) +
                cardNodes(1, 260.0, listOf("截断商品B(2024)", "公共详情描述片段")),
            cardNodes(1, 100.0, listOf("公共详情描述片段", "补充规格参数")) +
                cardNodes(2, 260.0, listOf("全新商品C(2024)", "新品旗舰店")),
        )
        var pageIdx = 0
        val phone = object : PhoneActions by base {
            override suspend fun snapshot(): ScreenSnapshot =
                ScreenSnapshot(400.0, 800.0, pages[pageIdx], "com.shop.app", activeWindow = 1)
            override suspend fun moveList(pkg: String, window: Int, path: String, touch: Long, down: Boolean, amount: Float): Boolean {
                if (pageIdx + 1 >= pages.size) return false
                pageIdx++
                base.lastEvent = clock.now
                return true
            }
        }
        val reader = CollectionReader(phone, clock) { OwnerPolicy() }
        val res = reader.read(Params(buildJsonObject {
            put("package", "com.shop.app")
            put("container", "root/1")
            put("max_items", 5)
            put("max_scrolls", 1)
        }))
        val payload = res["payload"]!!.jsonObject
        val gaps = payload["gaps"]!!.jsonPrimitive.int
        assertTrue(gaps >= 0, "gaps must never be negative, got $gaps")
        assertEquals(JsonPrimitive(1), payload["merged"])
    }
}