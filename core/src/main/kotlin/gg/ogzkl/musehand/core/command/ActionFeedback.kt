package gg.ogzkl.musehand.core.command

import kotlinx.serialization.json.*

/** Serial dispatcher only. Keep short-lived fingerprints, never labels or typed values. */
internal class ActionFeedback {
    private data class Step(val command: String, val target: Int, val before: Int, val after: Int, val idle: Boolean)
    private val recent = ArrayDeque<Step>()
    private var command = ""
    private var target = 0
    private var lastAt = Long.MIN_VALUE
    private var submit = false
    private var guarded: Pair<Int, Int>? = null
    private val submits = Regex("(?i)^(发送|提交|确认提交|发布|下单|确认下单|购买|立即购买|send|submit|place order|buy now|publish)$")

    fun reset() {
        recent.clear()
        guarded = null
    }
    fun retrying() = recent.lastOrNull()?.idle == true
    fun wasSubmit() = submit

    fun begin(name: String, params: JsonObject, now: Long) {
        if (now - lastAt !in 0..15000L) reset()
        lastAt = now
        command = name
        submit = false
        target = params.filterKeys { it !in setOf("operation_id", "observation_id", "wait_s", "format",
            "since_observation_id", "row_limit") && !it.startsWith("expect_") }.hashCode()
    }

    fun allowTap(snap: ScreenSnapshot, item: ScreenItem?, x: Double, y: Double): Boolean {
        if (command != "phone.tap" && command != "phone.run") return true
        val node = item ?: snap.items.singleOrNull { it.clickable && x in it.left..it.right && y in it.top..it.bottom }
        target = node?.copy(ref = null)?.hashCode() ?: (x.toInt() * 31 + y.toInt())
        submit = node != null && !node.editable && !node.password &&
            submits.matches(node.text.ifBlank { node.description.orEmpty() }.trim())
        val key = TreeSignature.of(snap) to target
        if (submit && guarded == key) return false
        if (submit) guarded = key
        return true
    }

    fun record(before: VisualFrame.State?, after: VisualFrame.State?, out: MutableMap<String, JsonElement>,
               failed: Boolean, loading: Boolean, boundary: Boolean,
               homePackages: Set<String> = emptySet(), expectPackage: String? = null) =
        record(before, after, out, failed, loading, boundary, { homePackages }, expectPackage)

    fun record(before: VisualFrame.State?, after: VisualFrame.State?, out: MutableMap<String, JsonElement>,
               failed: Boolean, loading: Boolean, boundary: Boolean,
               homePackages: () -> Set<String>, expectPackage: String? = null) {
        val changed = before != null && after != null && !before.sameStructure(after)
        val committed = out["committed"] == JsonPrimitive(true)
        val status = when {
            failed -> "error"
            before == null || after == null -> "unknown"
            committed || changed -> "ok"
            command == "phone.swipe" -> "scroll_boundary"
            else -> "no_op"
        }
        out["exec_status"] = JsonPrimitive(status)
        val verified = !failed && (out["expect_matched"] == JsonPrimitive(true) ||
            ("expect_matched" !in out && out["outcome"] == JsonPrimitive("verified")))
        val effect = when {
            failed -> "error"
            verified -> "expect_matched"
            loading -> "pending"
            out["expect_matched"] == JsonPrimitive(false) -> "expect_unmet"
            committed -> "input_committed"
            boundary -> "boundary_confirmed"
            changed -> "page_changed"
            after == null || before == null || out["settled"] != JsonPrimitive(true) -> "uncertain"
            else -> "no_observed_change"
        }
        out["goal_verified"] = JsonPrimitive(verified)
        out["effect"] = JsonPrimitive(effect)
        if (command == "phone.swipe") out["boundary_confirmed"] = JsonPrimitive(boundary)
        // Evaluate homePackages() lazily only when an unexpected cross-app transition actually occurred.
        val unexpectedSwitch = !failed && expectPackage == null &&
            command in setOf("phone.tap", "phone.swipe", "phone.type") &&
            before != null && after != null && before.pkg != after.pkg &&
            isUnexpectedAppSwitch(before.pkg, after.pkg, homePackages())
        if (unexpectedSwitch) {
            out["unexpected_app_switch"] = JsonPrimitive(true)
            out["from_package"] = JsonPrimitive(before.pkg)
            out["to_package"] = JsonPrimitive(after.pkg)
        }
        if (submit || committed) out["next"] = JsonPrimitive("verify_only_do_not_resubmit")
        else if (unexpectedSwitch) out["next"] = JsonPrimitive("verify_unexpected_app_switch")
        else if (loading) out["next"] = JsonPrimitive("wait_for_content")
        if (before == null || after == null || verified || failed || loading || committed) {
            recent.clear()
            return
        }
        fun key(s: VisualFrame.State) = s.copy(tree = 0, event = 0).hashCode()
        val step = Step(command, target, key(before), key(after), effect == "no_observed_change" || boundary)
        if (recent.lastOrNull()?.after != step.before) recent.clear()
        if (recent.size == 8) recent.removeFirst()
        recent.addLast(step)
        if (step.idle && recent.dropLast(1).lastOrNull() == step)
            out["loop_warning"] = JsonPrimitive("repeated_no_op_switch_strategy")
        else if ((2..4).any { n ->
            recent.size >= n * 2 && recent.takeLast(n) == recent.dropLast(n).takeLast(n) &&
                recent[recent.size - n].before == step.after && recent.takeLast(n).any { it.command in
                    setOf("phone.tap", "phone.back", "phone.open", "phone.swipe") }
        }) out["loop_warning"] = JsonPrimitive("repeated_cycle_replan")
    }

    companion object {
        private val benignSystemTargets = setOf(
            "com.android.settings",
            "com.android.systemui",
            "com.google.android.packageinstaller",
            "com.android.packageinstaller",
            "com.miui.securitycenter",
        )

        /**
         * Flags an unrequested jump from a regular foreground app into a different unrelated third-party app
         * (e.g. accidental ad/external-link hijack). Ignores launches from Home, Settings, or same-vendor package families.
         */
        fun isUnexpectedAppSwitch(beforePkg: String, afterPkg: String, homePackages: Set<String>): Boolean {
            if (beforePkg == afterPkg || beforePkg.isBlank() || afterPkg.isBlank()) return false
            if (beforePkg in homePackages || afterPkg in homePackages) return false
            if (beforePkg in benignSystemTargets || afterPkg in benignSystemTargets) return false
            val bParts = beforePkg.split('.')
            val aParts = afterPkg.split('.')
            if (bParts.size >= 2 && aParts.size >= 2 && bParts[0] == aParts[0] && bParts[1] == aParts[1]) return false
            return true
        }
    }
}
