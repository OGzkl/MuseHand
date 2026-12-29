// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.plan

import gg.ogzkl.musehand.core.command.DirectRoute
import gg.ogzkl.musehand.core.command.SystemPage
import gg.ogzkl.musehand.core.plan.PilotPlan.Direction
import gg.ogzkl.musehand.core.plan.PilotPlan.Step
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull

/**
 * Parses a structured JSON steps plan (`[{"action":"open_page","page":"battery"}, ...]` or `{"steps":[...]}`)
 * into the same constrained [PilotPlan] executed by [PlanExecutor].
 * Enforces strict per-action key allowlists (rejecting typos like `expect_txt`), preserves exact input text
 * whitespace, and runs [PlanValidator.validate] before any step executes.
 */
internal object StructuredPlan {
    private val json = Json { ignoreUnknownKeys = false }
    private val commonGuards = setOf("action", "expect_text", "expect_gone")

    fun looksJson(raw: String): Boolean {
        val c = raw.trimStart().firstOrNull() ?: return false
        return c == '[' || c == '{'
    }

    fun parse(raw: String): PilotPlan {
        val root = try {
            json.parseToJsonElement(raw)
        } catch (_: Exception) {
            throw IllegalArgumentException("invalid json plan")
        }
        val array = when (root) {
            is JsonArray -> root
            is JsonObject -> {
                val unknownRoot = root.keys.firstOrNull { it != "steps" && it != "mode" }
                if (unknownRoot != null) throw IllegalArgumentException("unknown plan key: $unknownRoot")
                root["steps"] as? JsonArray ?: throw IllegalArgumentException("missing steps array")
            }
            else -> throw IllegalArgumentException("expected steps array")
        }
        if (array.isEmpty()) throw IllegalArgumentException("empty plan")
        fun modeOf(raw: JsonElement?): PilotPlan.PlanMode = when {
            raw == null -> PilotPlan.PlanMode.DYNAMIC
            raw is JsonPrimitive && raw.isString -> when (raw.contentOrNull?.trim()?.lowercase()) {
                "dynamic" -> PilotPlan.PlanMode.DYNAMIC
                "static" -> PilotPlan.PlanMode.STATIC
                else -> throw IllegalArgumentException("unknown mode: ${raw.content} (expected \"static\" or \"dynamic\")")
            }
            else -> throw IllegalArgumentException("mode must be a string")
        }
        var mode = modeOf((root as? JsonObject)?.get("mode"))
        // {"mode":"static"} may also lead the bare array as a marker before the steps; it is metadata, not a step.
        val leadsWithMarker = (array.firstOrNull() as? JsonObject)
            ?.takeIf { it.containsKey("mode") && !it.containsKey("action") }
        if (leadsWithMarker != null) {
            require(root is JsonArray) { "mode marker only allowed in bare array" }
            val unknownMarker = leadsWithMarker.keys.firstOrNull { it != "mode" }
            if (unknownMarker != null) throw IllegalArgumentException("step 1: unknown key: $unknownMarker")
            mode = modeOf(leadsWithMarker["mode"])
        }
        val stepEntries = if (leadsWithMarker != null) array.drop(1) else array
        require(stepEntries.size <= PilotPlan.MAX_STEPS) { "too many steps (max ${PilotPlan.MAX_STEPS})" }
        val steps = mutableListOf<Step>()
        stepEntries.forEachIndexed { idx, entry ->
            val original = entry as? JsonObject ?: throw IllegalArgumentException("step ${idx + 1}: must be an object")
            val obj=PlanCompatibility.normalize(original,idx)
            val action = trimmedStr(obj, "action")?.lowercase() ?: throw IllegalArgumentException("step ${idx + 1}: missing action")
            when (action) {
                "home" -> {
                    requireAllowedKeys(obj, commonGuards, idx)
                    steps += Step.Home
                }
                "back" -> {
                    requireAllowedKeys(obj, commonGuards, idx)
                    steps += Step.Back
                }
                "enter" -> {
                    requireAllowedKeys(obj, commonGuards, idx)
                    steps += Step.Enter
                }
                "open" -> {
                    requireAllowedKeys(obj, commonGuards + setOf("app", "name", "labels"), idx)
                    steps += Step.Open(labels(obj, "app", "name", idx))
                }
                "open_page" -> {
                    requireAllowedKeys(obj, commonGuards + "page", idx)
                    val page = SystemPage.parse(trimmedStr(obj, "page"))
                        ?: throw IllegalArgumentException("step ${idx + 1}: unknown page")
                    steps += Step.OpenPage(page)
                }
                "open_uri" -> {
                    requireAllowedKeys(obj, commonGuards + setOf("package", "uri"), idx)
                    val pkg = trimmedStr(obj, "package") ?: throw IllegalArgumentException("step ${idx + 1}: missing package")
                    val uri = trimmedStr(obj, "uri") ?: throw IllegalArgumentException("step ${idx + 1}: missing uri")
                    val route = DirectRoute.find(pkg, uri) ?: throw IllegalArgumentException("step ${idx + 1}: route not allowed")
                    steps += Step.OpenUri(route, uri)
                }
                "tap" -> {
                    requireAllowedKeys(obj, commonGuards + setOf("label", "target", "labels"), idx)
                    steps += Step.Tap(labels(obj, "label", "target", idx))
                }
                "opt_tap" -> {
                    requireAllowedKeys(obj, commonGuards + setOf("label", "target", "labels"), idx)
                    steps += Step.OptTap(labels(obj, "label", "target", idx))
                }
                "see" -> {
                    requireAllowedKeys(obj, setOf("action", "label", "text", "labels"), idx)
                    steps += Step.See(labels(obj, "label", "text", idx))
                }
                "expect_gone" -> {
                    requireAllowedKeys(obj, setOf("action", "label", "text", "labels"), idx)
                    steps += Step.ExpectGone(labels(obj, "label", "text", idx))
                }
                "scroll" -> {
                    requireAllowedKeys(obj, commonGuards + "direction", idx)
                    val dir = when (trimmedStr(obj, "direction")?.lowercase() ?: "down") {
                        "down" -> Direction.DOWN
                        "up" -> Direction.UP
                        else -> throw IllegalArgumentException("step ${idx + 1}: invalid scroll direction")
                    }
                    steps += Step.Scroll(dir)
                }
                "scroll_until" -> {
                    requireAllowedKeys(obj, commonGuards + setOf("label", "target", "labels"), idx)
                    steps += Step.ScrollUntil(labels(obj, "label", "target", idx))
                }
                "wait_until" -> {
                    requireAllowedKeys(obj, commonGuards + setOf("label", "text", "labels"), idx)
                    steps += Step.WaitUntil(labels(obj, "label", "text", idx))
                }
                "wait" -> {
                    requireAllowedKeys(obj, setOf("action", "seconds"), idx)
                    val sec = (obj["seconds"] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull
                        ?: throw IllegalArgumentException("step ${idx + 1}: invalid wait seconds")
                    steps += Step.Wait(sec)
                }
                "type" -> {
                    requireAllowedKeys(obj, commonGuards + "text", idx)
                    val text = exactStr(obj, "text") ?: throw IllegalArgumentException("step ${idx + 1}: missing text")
                    steps += Step.Type(text)
                }
                "fill" -> {
                    requireAllowedKeys(obj, commonGuards + setOf("label", "target", "labels", "text"), idx)
                    val target = labels(obj, "label", "target", idx)
                    val text = exactStr(obj, "text") ?: throw IllegalArgumentException("step ${idx + 1}: missing text")
                    steps += Step.Fill(target, text)
                }
                "ensure" -> {
                    requireAllowedKeys(obj, commonGuards + setOf("label", "control", "goal"), idx)
                    val ctrl = trimmedStr(obj, "label") ?: trimmedStr(obj, "control")
                        ?: throw IllegalArgumentException("step ${idx + 1}: missing control")
                    val goal = trimmedStr(obj, "goal") ?: throw IllegalArgumentException("step ${idx + 1}: missing goal")
                    steps += Step.Ensure(ctrl, goal)
                }
                else -> throw IllegalArgumentException("step ${idx + 1}: unsupported action: $action")
            }
            if ("expect_text" in obj) {
                val guard = trimmedStr(obj, "expect_text") ?: throw IllegalArgumentException("step ${idx + 1}: invalid expect_text")
                steps += Step.See(listOf(guard))
            }
            if ("expect_gone" in obj) {
                val guard = trimmedStr(obj, "expect_gone") ?: throw IllegalArgumentException("step ${idx + 1}: invalid expect_gone")
                steps += Step.ExpectGone(listOf(guard))
            }
        }
        return PilotPlan(steps, mode).also(PlanValidator::validate)
    }

    private fun requireAllowedKeys(obj: JsonObject, allowed: Set<String>, idx: Int) {
        val unknown = obj.keys.firstOrNull { it !in allowed }
        if (unknown != null) throw IllegalArgumentException("step ${idx + 1}: unknown key: $unknown")
    }

    private fun trimmedStr(obj: JsonObject, key: String): String? =
        (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    /** Preserves intentional leading/trailing whitespace in typed user text. */
    private fun exactStr(obj: JsonObject, key: String): String? =
        (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotEmpty() }

    private fun labels(obj: JsonObject, primary: String, alt: String, idx: Int): List<String> {
        val raw = trimmedStr(obj, primary) ?: trimmedStr(obj, alt)
        if (raw != null) return listOf(raw)
        val arr = obj["labels"] as? JsonArray ?: throw IllegalArgumentException("step ${idx + 1}: missing $primary")
        val list = arr.map {
            (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull?.trim()?.takeIf { s -> s.isNotEmpty() }
                ?: throw IllegalArgumentException("step ${idx + 1}: invalid label in labels")
        }
        if (list.isEmpty()) throw IllegalArgumentException("step ${idx + 1}: empty labels")
        return list
    }
}
