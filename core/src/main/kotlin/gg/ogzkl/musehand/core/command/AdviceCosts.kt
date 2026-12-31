package gg.ogzkl.musehand.core.command

/** Local estimate only. A matching subsequent command does not establish why Muse selected it. */
internal class AdviceCosts {
    private data class Offer(
        val field: String,
        val token: String,
        val offerId: Long = 0L,
        val delivered: Boolean = true,
        val pending: Boolean = false,
    )
    private data class Sample(val gap: Long, val verify: Long, val failure: Long)

    private val samples = mutableMapOf<Pair<String, String>, ArrayDeque<Sample>>()
    private var prior: Offer? = null
    private var next: Offer? = null
    private var previousEnd = 0L
    private var previousPkg: String? = null

    @Synchronized fun reset() {
        prior = null
        next = null
        previousPkg = null
        samples.clear()
    }

    @Synchronized fun issued(field: String, token: String?, offerId: Long = 0L, pendingDelivery: Boolean = false) {
        next = token?.let { Offer(field, it, offerId, delivered = !pendingDelivery, pending = pendingDelivery) }
    }

    @Synchronized fun confirmOffer(offerId: Long, delivered: Boolean) {
        if (offerId <= 0L) return
        next?.takeIf { it.offerId == offerId }?.let {
            next = if (delivered) it.copy(delivered = true, pending = false) else null
        }
        prior?.takeIf { it.offerId == offerId }?.let {
            prior = if (delivered) it.copy(delivered = true, pending = false) else null
        }
    }

    @Synchronized fun completed(command: String, arrived: Long, end: Long, pkg: String?, d: InputDiagnostics?, ok: Boolean) {
        val o = prior
        val gap = arrived - previousEnd
        val data = d?.snapshot().orEmpty()
        if (o != null && o.delivered && !o.pending && pkg != null && pkg == previousPkg && gap in 0..15000 &&
            command in setOf("phone.run", "phone.read_list", "phone.type")) {
            if (data["plan_param_digest"] == o.token) {
                val verify = data["fill_readback_ms"]?.toLongOrNull() ?: data["result_read_ms"]?.toLongOrNull()
                if (verify != null && verify in 0..(end - arrived)) {
                    val failure = if (ok) 0L else end - arrived - verify
                    val history = samples.getOrPut(pkg to o.field) { ArrayDeque() }
                    if (history.size >= 24) history.removeFirst()
                    history.addLast(Sample(gap, verify, failure))
                    d?.mark("advice_gap_ms", gap)
                    d?.mark("advice_failure_ms", failure)
                    d?.mark("advice_verify_ms", verify)
                    d?.mark("advice_cost_outcome", if (ok) "matched_ok" else "matched_failed")
                }
            } else {
                // Unmatched follow-up is NOT a failure — record separately for clean accounting.
                d?.mark("advice_cost_outcome", "unmatched")
            }
        }
        prior = if (ok) next else null
        next = null
        previousEnd = end
        previousPkg = pkg
    }

    @Synchronized fun estimate(pkg: String?, field: String): Long? {
        val history = samples[(pkg ?: return null) to field] ?: return null
        if (history.size < 5) return null
        return history.map { it.gap - it.verify - it.failure }.sorted()[history.size / 2]
    }
}
