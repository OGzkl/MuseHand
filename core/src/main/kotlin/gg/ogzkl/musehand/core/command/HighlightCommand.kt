// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.command.ActionResults.Companion.fail
import gg.ogzkl.musehand.core.link.LinkResult
import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Read-only Guide / Show Mode: highlights a target with a click-through ring and optional hint without injecting input. */
internal class HighlightCommand(
    private val phone: PhoneActions,
    private val results: ActionResults,
    private val frames: VisualFrame,
) {
    suspend fun run(p: Params): JsonObject {
        val snap = results.readable() ?: return fail("could not read screen for highlight")
        val hint = p.string("hint")?.trim()?.take(48)?.ifEmpty { null }
        val durationMs = (p.int("duration_ms")?.toLong() ?: 5000L).coerceIn(1000L, 15_000L)
        val bound = p.has("observation_id")
        val target = if (bound && p.has("ref")) frames.resolve(p.string("ref"), snap) else null
        if (bound && !frames.claim(p.string("observation_id"), snap)) return fail("stale observation")
        val point: Point = when {
            p.has("ref") -> {
                if (!bound) return fail("ref requires observation_id")
                val hit = target ?: return fail("stale or invalid ref")
                if (hit.password || (hit.app != null && hit.app != snap.packageName)) return fail("unsafe target")
                Point(hit.centerX, hit.centerY)
            }
            p.has("frame_id") || p.has("image_x") || p.has("image_y") -> {
                frames.consume(p, snap) ?: return fail("stale or invalid frame; observe again")
            }
            p.has("resource_id") -> {
                val rawId = p.string("resource_id") ?: return fail("invalid resource")
                val id = if (rawId.startsWith("id/") && snap.packageName != null) "${snap.packageName}:$rawId" else rawId
                val hit = snap.evidence(phone.activePackage(),phone.windowId()).singleOrNull { !it.password && it.app == snap.packageName && it.resourceId == id }
                    ?: return fail("target not found or ambiguous")
                Point(hit.centerX, hit.centerY)
            }
            p.has("label") -> {
                val label = p.label() ?: return fail("invalid label")
                val matches = ScreenText.exactMatches(snap.evidence(phone.activePackage(),phone.windowId()), listOf(label))
                if (matches.isEmpty()) return fail("label not found")
                if (matches.size > 1) return fail("ambiguous label")
                val hit = matches.single()
                if (hit.password || (hit.app != null && hit.app != snap.packageName)) return fail("unsafe target")
                Point(hit.centerX, hit.centerY)
            }
            p.has("x") && p.has("y") -> {
                val x = p.number("x") ?: return fail("invalid coordinates")
                val y = p.number("y") ?: return fail("invalid coordinates")
                Point(x, y)
            }
            else -> return fail("phone.highlight requires ref, label, resource_id, frame_id+image_x/y, or x/y")
        }
        val goal = Point(point.x.coerceIn(0.0, snap.width), point.y.coerceIn(0.0, snap.height))
        if (!phone.guide(goal.x, goal.y, hint, durationMs)) return fail("guide overlay unavailable")
        val out = linkedMapOf<String, JsonElement>(
            "highlighted_x" to JsonPrimitive(goal.x.roundToInt()),
            "highlighted_y" to JsonPrimitive(goal.y.roundToInt()),
            "duration_ms" to JsonPrimitive(durationMs),
            "read_only" to JsonPrimitive(true),
            "next" to JsonPrimitive("wait_for_owner_then_observe"),
        )
        if (hint != null) out["hint"] = JsonPrimitive(hint)
        return LinkResult.ok(JsonObject(out))
    }
}
