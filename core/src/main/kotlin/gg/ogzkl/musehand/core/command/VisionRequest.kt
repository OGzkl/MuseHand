package gg.ogzkl.musehand.core.command

import kotlinx.serialization.json.*

/** No bitmap crosses the Android/core boundary. All coordinates refer to the published frame. */
class VisionRequest(val ocr: Boolean, val region: String?, val inspect: Boolean, val encode: Boolean,
    val targets: List<ScreenItem>, val viewport: Point, val scope: String, val highDetail: Boolean = false) {
    var width = 0
    var height = 0
    var lines: List<ScreenItem>? = null
    var icons = emptyList<ScreenItem>()
    var grid: IntArray? = null
    var reused = false
    var digestMs = 0L
    var recognizeMs = 0L
    fun recordOcr(d:InputDiagnostics?) {
        d?.mark("ocr_source",ocrSource)
        d?.mark("ocr_digest_ms",digestMs)
        d?.mark("ocr_recognize_ms",recognizeMs)
    }
    var ocrSource = "unknown"
    var reduced = false
    var elapsed = 0L
    fun scaled(items: List<ScreenItem>, frame: Screenshot.Frame): List<ScreenItem> {
        if (width <= 0 || height <= 0) return emptyList()
        val sx = frame.width.toDouble() / width
        val sy = frame.height.toDouble() / height
        return items.map { it.copy(left = it.left * sx, right = it.right * sx, top = it.top * sy, bottom = it.bottom * sy) }
    }
}

/**
 * A delta always needs the exact preceding token; it cannot authorize input.
 * Supports both in-place replacements (`replace`) and shift-resilient block reuse (`copy` + `replace`) so list
 * insertions or small scrolls do not fall back to resending the entire screen.
 */
internal class DeltaHistory(private val clock: Clock) {
    private data class Sample(val id: String, val key: String, val time: Long, val values: IntArray)
    private var pixels: Sample? = null
    private class Tree(val id: String, val key: String, val time: Long, val hashes: LongArray, val raw: List<String>)
    private var tree: Tree? = null

    fun clear() { pixels = null; tree = null }

    /** Seed the delta baseline from an action result that already returned `texts` and `observation_id`. */
    fun record(key: String, id: String, rows: JsonArray) {
        if (key.isEmpty()) return clear()
        val raw = rows.map { it.toString() }
        val hashes = LongArray(raw.size) { fnv1a64(raw[it]) }
        tree = Tree(id, key, clock.nowMs(), hashes, raw)
    }

    fun update(p: Params, key: String, out: MutableMap<String, JsonElement>, grid: IntArray?) {
        val now = clock.nowMs()
        fun valid(s: Sample?, id: String?) = s != null && s.key == key && id == s.id && now - s.time in 0..10000
        val rows = out["texts"] as JsonArray
        val id = (out["observation_id"] as? JsonPrimitive)?.content ?: return clear()
        val raw = rows.map { it.toString() }
        val hashes = LongArray(raw.size) { fnv1a64(raw[it]) }
        val old = tree
        if (old != null && old.key == key && old.id == p.string("since_observation_id") && now - old.time in 0..10000) {
            val inPlaceChanged = rows.indices.filter { i ->
                i >= old.hashes.size || hashes[i] != old.hashes[i] || raw[i] != old.raw[i]
            }
            if (inPlaceChanged.size * 2 <= rows.size) {
                out.remove("texts")
                out["text_delta"] = buildJsonObject {
                    put("base", old.id)
                    put("size", rows.size)
                    put("replace", buildJsonObject { inPlaceChanged.forEach { put(it.toString(), rows[it]) } })
                }
            } else if (rows.size >= 4 && old.raw.size >= 2) {
                buildShiftDelta(old, rows, hashes, raw)?.let { delta ->
                    out.remove("texts")
                    out["text_delta"] = delta
                }
            }
        }
        tree = Tree(id, key, now, hashes, raw)
        val frame = (out["frame_id"] as? JsonPrimitive)?.content ?: return
        if (grid == null || grid.size != 16 * 24) return
        val before = pixels
        if (before != null && valid(before, p.string("compare_frame_id"))) {
            val diff = grid.indices.filter { i ->
                val a = grid[i]
                val b = before.values[i]
                (0..16 step 8).any { kotlin.math.abs(((a shr it) and 255) - ((b shr it) and 255)) >= 12 }
            }
            val ratio = (diff.size * 1000 / grid.size) / 1000.0
            out["changed_tiles"] = JsonArray(diff.map(::JsonPrimitive))
            out["visual_changed"] = JsonPrimitive(diff.isNotEmpty())
            out["changed_tile_ratio"] = JsonPrimitive(ratio)
            out["visual_shift"] = JsonPrimitive(when {
                diff.isEmpty() -> "none"
                diff.size * 4 <= grid.size -> "local"
                else -> "major"
            })
        } else if (p.has("compare_frame_id")) out["comparison_unavailable"] = JsonPrimitive(true)
        pixels = Sample(frame, key, now, grid)
    }

    private fun buildShiftDelta(old: Tree, rows: JsonArray, hashes: LongArray, raw: List<String>): JsonObject? {
        val index = HashMap<Long, MutableList<Int>>(old.hashes.size * 2)
        for (j in old.hashes.indices) {
            index.getOrPut(old.hashes[j]) { mutableListOf() }.add(j)
        }
        val copies = mutableListOf<Triple<Int, Int, Int>>()
        val replaced = mutableListOf<Int>()
        var i = 0
        while (i < rows.size) {
            val candidates = index[hashes[i]]
            var bestOld = -1
            var bestLen = 0
            if (candidates != null) {
                val earlyStopLen = minOf(rows.size - i, EARLY_STOP_MATCH_LEN)
                fun consider(start: Int): Boolean {
                    var len = 0
                    while (i + len < rows.size && start + len < old.raw.size &&
                        hashes[i + len] == old.hashes[start + len] && raw[i + len] == old.raw[start + len]) {
                        len++
                    }
                    if (len > bestLen) {
                        bestLen = len
                        bestOld = start
                    }
                    return bestLen >= earlyStopLen
                }
                if (candidates.size <= MAX_SHIFT_CANDIDATES) {
                    for (start in candidates) if (consider(start)) break
                } else {
                    // Two-pointer outward expansion picks the true nearest candidates by |start - i|.
                    val pos = candidates.binarySearch(i).let { if (it >= 0) it else -it - 1 }
                    var left = pos - 1
                    var right = pos
                    var checked = 0
                    while (checked < MAX_SHIFT_CANDIDATES && (left >= 0 || right < candidates.size)) {
                        val pickRight = left < 0 || (right < candidates.size &&
                            kotlin.math.abs(candidates[right] - i) <= kotlin.math.abs(candidates[left] - i))
                        val start = if (pickRight) candidates[right++] else candidates[left--]
                        checked++
                        if (consider(start)) break
                    }
                }
            }
            if (bestLen >= 2) {
                copies.add(Triple(bestOld, i, bestLen))
                i += bestLen
            } else {
                replaced.add(i)
                i++
            }
        }
        if (copies.isEmpty() || replaced.size * 2 + copies.size > rows.size) return null
        return buildJsonObject {
            put("base", old.id)
            put("size", rows.size)
            put("copy", JsonArray(copies.map { (oldStart, newStart, len) ->
                JsonArray(listOf(JsonPrimitive(oldStart), JsonPrimitive(newStart), JsonPrimitive(len)))
            }))
            put("replace", buildJsonObject { replaced.forEach { put(it.toString(), rows[it]) } })
        }
    }

    private companion object {
        const val MAX_SHIFT_CANDIDATES = 8
        /** Early-exit threshold: once a contiguous copy reaches this length, stop testing further candidates. */
        const val EARLY_STOP_MATCH_LEN = 64
    }

    private fun fnv1a64(s: String): Long {
        var h = -3750763034362895579L // 0xcbf29ce484222325
        for (i in s.indices) {
            h = (h xor s[i].code.toLong()) * 1099511628211L
        }
        return h
    }
}