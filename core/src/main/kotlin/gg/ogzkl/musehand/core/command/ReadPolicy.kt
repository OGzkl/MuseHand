// SPDX-License-Identifier: Apache-2.0
package gg.ogzkl.musehand.core.command

import kotlinx.serialization.json.*

internal class ReadPolicy(private val device: PhoneActions, private val clock: Clock,
    private val preparation: Preparation?) {
    private var failureWindow: Pair<String?, Int>? = null
    private var sparse: Triple<Pair<String?,Int>,Long,Long>? = null
    private var misses = 0
    private var failedAt = 0L
    private var labelHash: Int? = null
    private var failureTarget: String? = null
    private var lastFailure: String? = null
    private var awaitingAction = false
    fun reset() { sparse = null; misses = 0; labelHash = null; failureTarget = null; lastFailure = null; awaitingAction = false }

    /** Stable per-target key for failure attribution; returns null when no reliable target identity exists. */
    private fun targetKey(command: String, params: JsonObject): String? {
        fun str(k: String) = (params[k] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
        str("ref")?.let { return "$command:ref:$it" }
        str("handle")?.let { return "$command:handle:$it" }
        str("resource_id")?.let { return "$command:id:$it" }
        str("label")?.let { return "$command:label:${ScreenText.fold(it)}" }
        val x = (params["x"] as? JsonPrimitive)?.doubleOrNull ?: (params["image_x"] as? JsonPrimitive)?.doubleOrNull
        val y = (params["y"] as? JsonPrimitive)?.doubleOrNull ?: (params["image_y"] as? JsonPrimitive)?.doubleOrNull
        if (x != null && y != null && x.isFinite() && y.isFinite()) {
            return "$command:xy:${(x / 16.0).toInt()},${(y / 16.0).toInt()}"
        }
        return null
    }

    fun prepare(command: String, params: JsonObject, resync: Boolean, screens: ScreenCommands): Boolean {
        screens.retryVision = false
        if (command == "phone.screen") {
            val sameWindow = failureWindow == (device.activePackage() to device.windowId())
            if (!sameWindow || resync) reset()
            val previous = sparse
            val retrySparse = previous != null && previous.first == (device.activePackage() to device.windowId()) &&
                device.touchEpoch() == previous.second && clock.nowMs()-previous.third in 0..15000 &&
                device.readiness().screenshotSupported
            val assist = listOf("ocr","vision","compare_frame_id","upload","include_image","ocr_region","since_observation_id","auto_route")
                .none(params::containsKey) && (retrySparse || misses >= 2 && sameWindow && clock.nowMs() - failedAt in 0..15000) &&
                preparation?.smartVision() == true && device.speed == ActionSpeed.FAST
            screens.retryVision = assist
            screens.retryLabelHash = if (assist) labelHash else null
            if (assist) { misses = 0; sparse = null }
            val treeOnly = params["include_image"] == JsonPrimitive(false) && params["upload"] == JsonPrimitive(false)
            val skip = when {
                resync -> "resync"
                assist || (!treeOnly && device.speed == ActionSpeed.STABLE) -> "visual_policy"
                params.any { (key, value) -> when (key) {
                    "upload","include_image","ocr","vision","auto_route","auto_roi" -> value != JsonPrimitive(false)
                    "format","compact","detailed","prefer","row_limit","layout" -> false
                    "since_observation_id" -> value !is JsonPrimitive || !value.isString || value.content.isBlank()
                    else -> true
                } } -> "parameters"
                else -> null
            }
            if (skip != null) {
                device.diagnostics?.mark("preview_skipped", skip)
                device.diagnostics?.mark("preview_reject_reason", skip)
            }
            return skip == null
        }
        return false
    }

    fun finished(command: String, result: JsonObject, current: Boolean, params: JsonObject): JsonObject {
        val body = result["payload"] as? JsonObject ?: JsonObject(emptyMap())
        if (!current) { reset(); return result }
        val labelStr = (params["label"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
        val hash = labelStr?.hashCode()
        val key = targetKey(command, params)
        val window = device.activePackage() to device.windowId()
        if (command == "phone.screen") {
            sparse = if (window.second >= 0 && result["ok"] == JsonPrimitive(true) &&
                (body["tree_state"] as? JsonPrimitive)?.content in setOf("empty_tree","sparse_tree") &&
                "ocr_pixels" !in body && "ocr_unavailable" !in body && "image_unavailable" !in body) {
                failureWindow = window
                Triple(window,device.touchEpoch(),clock.nowMs())
            } else null
        }
        if (command == "phone.screen" && device.diagnostics?.snapshot()?.get("retry_ocr") == "true")
            awaitingAction = device.diagnostics?.snapshot()?.get("ocr_unique") == "true" && result["ok"] == JsonPrimitive(true)
        if (command in setOf("phone.tap", "phone.type")) {
            if (awaitingAction && failureWindow == window && key != null && key == failureTarget &&
                clock.nowMs() - failedAt in 0..15000)
                device.diagnostics?.mark("ocr_next_ok", result["ok"] == JsonPrimitive(true) &&
                    body["effect"] != JsonPrimitive("no_observed_change") && body["expect_matched"] != JsonPrimitive(false))
            awaitingAction = false
            val regionStable = device.diagnostics?.snapshot()?.get("region_stable") == "true"
            val rawFailure = if ((result["payload"] as? JsonObject)?.get("effect") == JsonPrimitive("no_observed_change")) "no_effect"
                else failureCategory((result["error"] as? JsonPrimitive)?.content)
            val failure = if (rawFailure == "stale" && regionStable) null else rawFailure
            if (current && window.first != null && window.second >= 0 && key != null &&
                failure in setOf("target_missing", "tap_not_delivered", "focus_lost", "no_effect", "stale", "target_ambiguous")) {
                misses = if (key == failureTarget && failure == lastFailure && failureWindow == window &&
                    clock.nowMs() - failedAt in 0..15000) misses + 1 else 1
                labelHash = hash
                failureTarget = key
                lastFailure = failure
                failureWindow = window
                failedAt = clock.nowMs()
                if (failure == "target_missing" && "observation_id" in body && "texts" in body &&
                    body["next"] == JsonPrimitive("replan_from_returned_screen")) return result
                val hint = labelStr?.let(NavigationRegion::hint)
                val guidance = buildJsonObject {
                    put("command", "phone.screen")
                    put("read_only", true)
                    put("repeat_input", false)
                    put("reason", failure)
                    if (failure=="stale") device.diagnostics?.snapshot()?.get("stale_reason")?.let { put("stale_reason",it) }
                    if (hint != null) put("prefer", hint)
                    if (failure == "target_ambiguous") put("require_unique_ref", true)
                }
                if (misses == 2 && preparation?.smartVision() == true && device.speed == ActionSpeed.FAST) {
                    device.diagnostics?.mark("ocr_suggested", true)
                    return JsonObject(result + ("payload" to JsonObject(body + ("reobserve" to guidance))))
                }
                if ("next_read" !in body) return JsonObject(result + ("payload" to JsonObject(body + ("next_read" to guidance))))
            } else {
                misses = 0
                failureTarget = null
                lastFailure = null
            }
        } else if (command != "phone.screen") reset()
        return result
    }
}

internal fun ScreenSnapshot.checkSafety() {
    if (ScreenSafety.privateWindow(visiblePackages, packageName)) throw HumanRequired("private_window")
    if (items.any { it.password }) throw HumanRequired("password_field", OwnerRecovery.authChallenge(this))
    if (protectedContent) throw HumanRequired("protected_content")
    if (ScreenSafety.risky(items)) throw HumanRequired("risk_prompt", OwnerRecovery.authChallenge(this))
}
