package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.link.LinkResult
import gg.ogzkl.musehand.core.plan.PilotPlan
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.json.*

/** Short-lived read-only resume checkpoint for verified search queries. */
data class SearchCheckpoint(val pkg: String, val query: String, val normalized: String = SearchEditGuard.normalizeSpaces(query))

/** Distinguishes caller-provided stable operation IDs from connection-scoped generated IDs (#07). */
enum class IdSource { EXPLICIT, CONNECTION_SCOPED }

/** Metadata-only record (zero raw text/params) for optional short-lived high-risk idempotency persistence (#07). */
data class HighRiskOpRecord(
    val scope: String,
    val id: String,
    val command: String,
    val state: String,
    val createdAtMs: Long,
    val replyLost: Boolean = false,
)

/** Optional bounded short-lived store for high-risk operation state across restarts (default NoOp, zero raw text). */
interface HighRiskOperationStore {
    fun record(record: HighRiskOpRecord) {}
    fun lookup(scope: String, id: String): HighRiskOpRecord? = null

    object NoOp : HighRiskOperationStore
}

/** In-memory operation journal with optional metadata-only high-risk store. No screen, plan, credential or input text is retained. */
internal class Operations(
    private val highRiskStore: HighRiskOperationStore = HighRiskOperationStore.NoOp,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val salt = UUID.randomUUID().toString()
    private val entries = linkedMapOf<Pair<String, String>, Entry>()
    private val valid = Regex("[A-Za-z0-9._:-]{1,96}")

    class Entry(
        val scope: String,
        val id: String,
        val command: String,
        val digest: List<Byte>,
        val idSource: IdSource = IdSource.EXPLICIT,
        val connectionGeneration: Long = 0L,
        val createdAtMs: Long = 0L,
        val highRisk: Boolean = false,
        private val onTerminal: ((Entry) -> Unit)? = null,
    ) {
        var planKey: List<Byte>? = null
        var tailKey: List<Byte>? = null
        var checkpoint: Triple<Long, Long, Long>? = null
        var searchContext: SearchCheckpoint? = null
        var planCheckpoint: gg.ogzkl.musehand.core.plan.PlanCheckpoint? = null
        var pkg: String? = null
        var window = -1
        var baseline: Int? = null
        @Volatile var progress = emptyList<String>()
        @Volatile var attempted = false
        @Volatile var completed = 0
        @Volatile var state = "in_flight"
        @Volatile var successful = false
        @Volatile var replyLost = false

        val isPendingProtection: Boolean
            get() = state == "in_flight" || state == "unknown" || replyLost

        fun summary() = buildJsonObject {
            put("operation_id", id)
            put("command", command)
            put("delivery", state)
            put("completed_steps", completed)
            if (replyLost) put("reply_lost", true)
            if (state == "unknown" || replyLost) put("next", "verify_only_do_not_resubmit")
            if (progress.isNotEmpty()) put("steps", JsonArray(progress.map(::JsonPrimitive)))
        }

        fun finish(result: JsonObject?): JsonObject? {
            val payload = result?.get("payload") as? JsonObject ?: JsonObject(emptyMap())
            successful = result?.get("ok") == JsonPrimitive(true)
            state = when {
                successful && (payload["outcome"] == JsonPrimitive("verified") ||
                    (payload["committed"] == JsonPrimitive(true) && "enter_sent" !in payload)) -> "verified"
                !attempted -> "not_sent"
                successful -> "delivered"
                else -> "unknown"
            }
            onTerminal?.invoke(this)
            return result?.let {
                val error = (it["error"] as? JsonPrimitive)?.content.orEmpty()
                val status = when {
                    error.startsWith("ambiguous") -> "ambiguous"
                    error.startsWith("stale") || error.startsWith("screen changed") -> "stale"
                    error.contains("blocked") || error.contains("stopped by") || error.contains("paused") -> "blocked"
                    else -> state
                }
                JsonObject(it + ("payload" to JsonObject(payload + summary() + ("status" to JsonPrimitive(status)))))
            }
        }
    }

    @Synchronized fun markReplyLost(scope: String, id: String) {
        entries[scope to id]?.let { entry ->
            entry.replyLost = true
            if (entry.state == "in_flight") entry.state = if (entry.attempted) "unknown" else "not_sent"
            persistHighRiskIfNeeded(entry)
        }
    }

    /** True if any recent write operation in [scope] (or any scope if null) has unconfirmed side effects. */
    @Synchronized fun hasUncertainMutations(scope: String? = null): Boolean = entries.values.any { entry ->
        (scope == null || entry.scope == scope) &&
            entry.attempted && (entry.state == "unknown" || entry.replyLost)
    }

    @Synchronized fun begin(
        scope: String,
        command: String,
        params: JsonObject,
        idSource: IdSource = if ("operation_id" in params) IdSource.EXPLICIT else IdSource.CONNECTION_SCOPED,
        connectionGeneration: Long = 0L,
        highRisk: Boolean = false,
        reject: (JsonObject) -> Unit,
    ): Entry? {
        val id = if ("operation_id" in params) Params(params).string("operation_id")
            else if (command != "phone.operation") UUID.randomUUID().toString() else null
        if (id == null || !valid.matches(id)) {
            reject(LinkResult.error("invalid operation_id"))
            return null
        }
        val key = scope to id
        val existing = entries[key]
        val crossConnectionAuto = existing != null &&
            existing.idSource == IdSource.CONNECTION_SCOPED &&
            connectionGeneration != 0L && existing.connectionGeneration != 0L &&
            existing.connectionGeneration != connectionGeneration

        if (command == "phone.operation") {
            val resolved = if (crossConnectionAuto) null else existing
            if (resolved != null) {
                reject(LinkResult.ok(resolved.summary()))
            } else {
                val persisted = highRiskStore.lookup(scope, id)
                if (persisted != null) {
                    reject(LinkResult.ok(buildJsonObject {
                        put("operation_id", persisted.id)
                        put("command", persisted.command)
                        put("delivery", persisted.state)
                        if (persisted.replyLost) put("reply_lost", true)
                        if (persisted.state != "verified") put("next", "verify_only_do_not_resubmit")
                    }))
                } else {
                    reject(LinkResult.error(
                        "unknown operation; inspect before retry",
                        buildJsonObject { put("delivery", "unknown"); put("next", "verify_only_do_not_resubmit") },
                    ))
                }
            }
            return null
        }

        val digest = sha256(salt + command + canonicalJson(params))
        val old = if (crossConnectionAuto) null else existing
        if (old != null) {
            val summary = old.summary()
            val replay = JsonObject(summary + ("replayed" to JsonPrimitive(true)))
            reject(when {
                digest != old.digest -> LinkResult.error("operation_id conflict", buildJsonObject { put("delivery", "conflict") })
                summary["delivery"] == JsonPrimitive("in_flight") -> LinkResult.error("operation in progress", replay)
                old.successful && !old.replyLost -> LinkResult.ok(replay)
                old.attempted || old.state == "unknown" || old.replyLost -> LinkResult.error(
                    "previous attempt outcome unknown; verify screen before retry",
                    JsonObject(replay + ("next" to JsonPrimitive("verify_only_do_not_resubmit"))),
                )
                else -> LinkResult.error("previous attempt failed; inspect before retry", replay)
            })
            return null
        }
        if (idSource == IdSource.EXPLICIT) {
            val persisted = highRiskStore.lookup(scope, id)
            if (persisted != null && persisted.state != "not_sent") {
                reject(LinkResult.error(
                    "previous high-risk attempt recorded; verify screen before retry",
                    buildJsonObject {
                        put("operation_id", persisted.id)
                        put("command", persisted.command)
                        put("delivery", persisted.state)
                        put("replayed", true)
                        put("next", "verify_only_do_not_resubmit")
                    },
                ))
                return null
            }
        }
        if (crossConnectionAuto) entries.remove(key)
        if (entries.size >= MAX_ENTRIES) {
            // Tiered eviction: evict oldest settled non-pending entry; protect in_flight & unknown/replyLost entries.
            val victim = entries.entries.firstOrNull { !it.value.isPendingProtection }
            if (victim == null) {
                reject(LinkResult.error("operation journal busy"))
                return null
            }
            entries.remove(victim.key)
        }
        return Entry(
            scope = scope,
            id = id,
            command = command,
            digest = digest,
            idSource = idSource,
            connectionGeneration = connectionGeneration,
            createdAtMs = nowMs(),
            highRisk = highRisk,
            onTerminal = ::persistHighRiskIfNeeded,
        ).also { entries[key] = it }
    }

    /** Backwards-compatible 4-arg overload for existing callers. */
    @Synchronized fun begin(scope: String, command: String, params: JsonObject, reject: (JsonObject) -> Unit): Entry? =
        begin(scope, command, params, if ("operation_id" in params) IdSource.EXPLICIT else IdSource.CONNECTION_SCOPED, 0L, false, reject)

    /** Read-only resume tail key: strictly requires non-empty Wait/See suffix ending in [PilotPlan.Step.See]. */
    fun tailKey(steps: List<PilotPlan.Step>): List<Byte>? {
        if (steps.isEmpty() || steps.lastOrNull() !is PilotPlan.Step.See) return null
        val encoded = steps.map { step ->
            when (step) {
                is PilotPlan.Step.See -> JsonArray(step.labels.map(::JsonPrimitive))
                is PilotPlan.Step.Wait -> JsonPrimitive(step.seconds)
                else -> return null
            }
        }
        return sha256(salt + JsonArray(encoded))
    }

    @Synchronized fun prepare(entry: Entry, plan: String, from: String?, tail: List<Byte>?): Entry? {
        entry.planKey = sha256(salt + plan)
        if (from == null) return null
        return entries[entry.scope to from]?.takeIf {
            it.state != "in_flight" && !it.successful && it.command == "phone.run" &&
                (it.planKey == entry.planKey || tail != null && tail == it.tailKey) && it.completed > 0
        }
    }

    @Synchronized fun size(): Int = entries.size

    private fun persistHighRiskIfNeeded(entry: Entry) {
        if (!entry.highRisk) return
        if (entry.state in setOf("verified", "delivered", "unknown") || entry.replyLost) {
            highRiskStore.record(
                HighRiskOpRecord(entry.scope, entry.id, entry.command, entry.state, entry.createdAtMs, entry.replyLost)
            )
        }
    }

    private fun sha256(text: String): List<Byte> =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).toList()

    companion object {
        const val MAX_ENTRIES = 256

        /** Recursively canonicalizes nested [JsonObject]s so semantically equal payloads hash identically (#07). */
        fun canonicalJson(element: JsonElement): String = when (element) {
            is JsonObject -> element.entries.sortedBy { it.key }
                .joinToString(",", "{", "}") { (k, v) -> "${JsonPrimitive(k)}:${canonicalJson(v)}" }
            is JsonArray -> element.joinToString(",", "[", "]") { canonicalJson(it) }
            else -> element.toString()
        }
    }
}