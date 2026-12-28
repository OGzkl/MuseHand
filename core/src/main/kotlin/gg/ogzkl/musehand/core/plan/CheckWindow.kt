package gg.ogzkl.musehand.core.plan

import gg.ogzkl.musehand.core.command.*
import kotlinx.serialization.json.*

/** Local observations only. A missing accessible label is never proof of absence. */
internal class CheckWindow {
    private var prior: ObservedSnapshot? = null
    private var since = 0L
    private var count = 0
    var state = "unavailable"
        private set

    fun sample(o: ObservedSnapshot, now: Long): Boolean {
        val s = o.snap
        val next = CommerceEvidence.state(s,o.windowAfter)
        val last = prior
        if (last == null || last.windowAfter != o.windowAfter || last.pkg != o.pkg ||
            last.rotationAfter != o.rotationAfter || last.visible != o.visible ||
            last.touchAfter != o.touchAfter || last.eventAfter != o.eventAfter ||
            last.structural != o.structural || next != state || TreeSignature.of(last.snap) != TreeSignature.of(s)) {
            count = 0
            since = now
        }
        prior = o
        state = next
        count++
        return next != "loading" && next != "unavailable" && count >= 4 &&
            now - since >= if (next == "readable") 1600L else 2400L
    }

    fun evidence(plan: PilotPlan, phone: PhoneActions, now: Long): JsonArray? {
        val o = prior ?: return null
        if (plan.steps.firstOrNull() !is PilotPlan.Step.Open || plan.steps.size < 3 ||
            !o.isReusable(phone,now) || !CommerceEvidence.readable(o.snap,o.windowAfter)) return null
        val allowed = CommerceEvidence.words(o.pkg)
        val labels = plan.steps.drop(1).map {
            val label = (it as? PilotPlan.Step.See)?.labels?.singleOrNull() ?: return null
            if (label !in allowed) return null
            label
        }
        return buildJsonArray {
            labels.forEachIndexed { index,label ->
                val hit = o.snap.items.singleOrNull { it.text == label && it.windowId == o.windowAfter &&
                    it.app == o.pkg && it.enabled && !it.editable && !it.hint && it.right>it.left && it.bottom>it.top }
                add(buildJsonObject {
                    put("step",index+1)
                    put("label",label)
                    put("status",if (hit != null) "visible" else "unknown")
                })
            }
        }
    }
}
