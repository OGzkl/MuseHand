package gg.ogzkl.musehand.core.command

import kotlinx.serialization.json.JsonPrimitive

/** Never use OCR output as a target. Only a clear contradiction can veto the original tap. */
internal class AuditBlocked(val tree: String, val pixels: String) : Exception() {
    fun result() = ActionResults.fail("visual conflict; observe a fresh frame before replanning", mapOf(
        "consistency_audit" to JsonPrimitive("ocr_tree_mismatch"),
        "tree_text" to JsonPrimitive(tree.take(80)), "ocr_text" to JsonPrimitive(pixels.take(80))))
}

internal object ConsistencyAudit {
    private val price = Regex("""[¥￥$€£]|\d[元块円]|\d+\.\d{2}\b""")
    private val state = Regex("""(?i)^(已)?(开|关|开启|关闭|启用|停用|禁用|on|off|enabled|disabled)$""")
    private val spaces = Regex("""\s+""")
    private val amount = Regex("""(?:[¥￥$€£])?(\d+(?:\.\d+)?)(?:元|块|円)?""")
    private fun clean(s: String) = s.lowercase().replace(spaces, "").replace('￥', '¥')

    private val opposite = listOf("允许" to "拒绝", "同意" to "不同意", "启用" to "禁用",
        "允许" to "不允许", "allow" to "deny", "accept" to "decline")
    private val labeledPrice = Regex("""[¥￥$€£]\s*\d+(?:\.\d+)?|\d+(?:\.\d+)?[元円块]""")

    internal fun evidence(label: String, lines: List<String>): String? {
        if (lines.size <= 1) return lines.singleOrNull()
        val value = clean(label)
        if (price.containsMatchIn(value)) {
            val prices = lines.flatMap { line -> labeledPrice.findAll(line).map { it.value }.toList() }
            if (prices.size == 1 && amount.matches(value)) return prices.single()
        }
        if (state.matches(value)) return lines.singleOrNull { state.matches(clean(it)) }
        if (lines.any { clean(it) == value }) return label
        return lines.joinToString(" ").takeIf { it.length <= 160 }
    }

    fun contradicts(a: String, b: String): Boolean {
        val x = clean(a)
        val y = clean(b)
        if (x.isBlank() || y.isBlank() || x == y) return false
        if (opposite.any { (a, b) -> x == a && y == b || x == b && y == a }) return true
        val ax = amount.matchEntire(x)?.groupValues?.get(1)?.toBigDecimalOrNull()
        val ay = amount.matchEntire(y)?.groupValues?.get(1)?.toBigDecimalOrNull()
        if (ax != null && ay != null) return ax.compareTo(ay) != 0
        if (state.matches(x) && state.matches(y)) {
            fun enabled(s: String) = s.removePrefix("已") in setOf("开", "开启", "启用", "on", "enabled")
            return enabled(x) != enabled(y)
        }
        if (x.contains(y) || y.contains(x)) return false
        val letters = x.filter(Char::isLetterOrDigit).toSet()
        val other = y.filter(Char::isLetterOrDigit).toSet()
        val shortest = minOf(letters.size, other.size)
        return shortest >= 2 && letters.intersect(other).size * 4 <= shortest
    }

    suspend fun check(phone: PhoneActions, frames: VisualFrame, snap: ScreenSnapshot, target: ScreenItem,
                      retry: Boolean, image: Boolean) {
        if (target.editable || target.password || target.text.isBlank() || snap.protectedContent ||
            snap.incomplete || ScreenSafety.risky(snap.items) || ScreenSafety.privateWindow(snap.visiblePackages, snap.packageName)) return
        val ambiguous=snap.items.any { it!==target && it.text==target.text && it.windowId==target.windowId &&
            (it.centerX!=target.centerX || it.centerY!=target.centerY) }
        val shizukuCustomView = phone.readiness().shizukuActive && target.clickable &&
            target.resourceId == null && target.text.length <= 24 &&
            target.role !in setOf(null, "TextView", "Button")
        val isolated = target.within.isNullOrBlank() && (!target.enabled || target.text.trim().length<2 ||
            target.width<=0 || target.height<=0 || !target.text.any { it.isLetter() } || target.text.any { it.isDigit() })
        val reason = when {
            ambiguous -> "ambiguous"
            retry -> "retry"
            image -> "image"
            price.containsMatchIn(target.text) -> "price"
            state.matches(target.text) || target.role in setOf("Switch","ToggleButton","CheckBox") -> "state"
            shizukuCustomView && (phone.taskAdvice?.feature("graded_audit")==false || isolated || target.guardedClick ||
                target.dialogPart!=null || snap.visualFallbackSuggested || ScreenSafety.yellowAction(target)!=null) -> "custom"
            else -> {
                phone.diagnostics?.mark("audit_level",if (shizukuCustomView) "target" else "direct")
                return
            }
        }
        val started=System.nanoTime()
        val structural=phone.lastStructuralMs()
        val touch=phone.touchEpoch()
        val strict=reason!="custom" || target.guardedClick || target.dialogPart!=null ||
            snap.visualFallbackSuggested || ScreenSafety.yellowAction(target)!=null || phone.taskAdvice?.feature("graded_audit")==false
        phone.diagnostics?.mark("audit_level",if(strict) "strict" else "region")
        try {
        phone.diagnostics?.mark("audit_trigger",reason)
        phone.diagnostics?.mark("visual_audit","insufficient")
        val before = frames.state(snap) ?: throw InputStopped()
        val w = snap.width
        val h = snap.height
        val region = listOf((target.left - 5) / w, (target.top - 6) / h,
            (target.right + 5) / w, (target.bottom + 6) / h).joinToString(",") { it.coerceIn(0.0, 1.0).toString() }
        val v = VisionRequest(true, region, false, false, emptyList(), Point(w, h), "audit/" + frames.key(before))
        fun valid() = frames.valid(before, strict = strict) && phone.lastStructuralMs()==structural && phone.touchEpoch()==touch
        val shot = phone.screenshot(ShotRequest(0.75, 0, v) { valid() })
        if (shot is Screenshot.Unavailable && shot.reason == "protected_content") throw HumanRequired()
        if (!valid() || shot is Screenshot.Unavailable && shot.reason == "screen_changed")
            throw InputStopped()
        if (shot !is Screenshot.Local || v.width <= 0 || v.height <= 0) return
        val lines = v.lines ?: return
        if (ScreenSafety.risky(lines)) throw HumanRequired()
        val candidates = lines.filter {
            !it.password && !it.editable &&
            it.text.isNotBlank() && it.centerX * w / v.width in target.left..target.right &&
                it.centerY * h / v.height in target.top..target.bottom
        }.sortedWith(compareBy<ScreenItem> { it.top }.thenBy { it.left }).map { it.text }
        val evidence = evidence(target.text, candidates) ?: return
        if (contradicts(target.text, evidence)) {
            phone.diagnostics?.mark("visual_audit","conflict")
            throw AuditBlocked(target.text, evidence)
        }
        phone.diagnostics?.mark("visual_audit",if (clean(target.text)==clean(evidence)) "exact" else "inconclusive")
        } finally {
            phone.diagnostics?.mark("audit_ms",(System.nanoTime()-started)/1000000L)
        }
    }
}
