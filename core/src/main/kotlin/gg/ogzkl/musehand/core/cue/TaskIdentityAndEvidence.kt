// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.cue

/**
 * Frozen identity for a single dialogue turn within a task (#01).
 * Captured once when a turn starts and passed explicitly to all callbacks so concurrent
 * or late events never read mutable global task/turn pointers.
 */
data class TurnIdentity(
    val pairingScope: String = "",
    val connectionGeneration: Long = 0L,
    val taskId: Long = 0L,
    val turnId: Long = 0L,
    val callbackToken: Long = 0L,
    val continuing: Boolean = false,
    val isolated: Boolean = false,
) {
    val isValid: Boolean get() = taskId > 0L && turnId > 0L && !isolated
}

/** Explicit evidence verification status per modeled goal (#04). */
enum class GoalStatus {
    REQUIRED,
    VERIFIED,
    MISSING,
    CONFLICTED,
    UNKNOWN,
}

/** Typed business facts that separate transport success from goal completion (#04). */
enum class FactRequirement { ALL, ANY }

enum class FactKind {
    INPUT_VERIFIED,
    RESULT_VISIBLE,
    IDENTITY_CONFIRMED,
    PAGE_OPENED,
    PERSISTED,
}

/** Immutable audit fact attached to a modeled goal. Contains no raw user content. */
data class EvidenceFact(
    val goalKey: String,
    val kind: FactKind,
    val atMs: Long,
    val tag: String = "",
)

/** Structured summary suitable for privacy-safe telemetry (#04, #28). */
data class EvidenceSummary(
    val modeledCount: Int,
    val verifiedCount: Int,
    val missing: Set<String>,
    val conflicted: Set<String>,
    val unknown: Set<String>,
    val factCount: Int,
    val complete: Boolean,
)

/**
 * Per-task goal & evidence ledger (#04).
 *
 * Invariants:
 * - Unmodeled goals NEVER return [isComplete] == true via an empty set.
 * - Goals requiring specific [FactKind]s (such as `"note"` requiring [FactKind.PERSISTED])
 *   cannot be promoted to [GoalStatus.VERIFIED] by weaker facts like [FactKind.PAGE_OPENED]
 *   or [FactKind.INPUT_VERIFIED].
 * - A conflicted goal stays [GoalStatus.CONFLICTED] until explicitly reset for a new task.
 */
class GoalEvidenceLedger {
    private val lock = Any()
    private val statuses = LinkedHashMap<String, GoalStatus>()
    private val requiredFacts = LinkedHashMap<String, Set<FactKind>>()
    private val facts = mutableListOf<EvidenceFact>()

    private val requirements = mutableMapOf<String, FactRequirement>()
    private val observed = mutableMapOf<String, MutableSet<FactKind>>()

    fun require(goalKey: String, required: Set<FactKind> = emptySet(), mode: FactRequirement = FactRequirement.ALL) =
        synchronized(lock) {
            requirements[goalKey] = mode
            requiredFacts[goalKey] = requiredFacts[goalKey].orEmpty() + required
            if (statuses[goalKey] == null || statuses[goalKey] == GoalStatus.VERIFIED && !satisfied(goalKey)) {
                statuses[goalKey] = GoalStatus.REQUIRED
            }
        }

    fun forget(goalKey: String) = synchronized(lock) {
        statuses.remove(goalKey)
        requiredFacts.remove(goalKey)
        requirements.remove(goalKey)
        observed.remove(goalKey)
        facts.removeAll { it.goalKey == goalKey }
    }

    private fun satisfied(key: String): Boolean {
        val got = observed[key].orEmpty()
        val needed = requiredFacts[key].orEmpty()
        return got.isNotEmpty() && (needed.isEmpty() || when (requirements[key]) {
            FactRequirement.ANY -> needed.any { it in got }
            else -> got.containsAll(needed)
        })
    }

    /** Unrequested observations never promote a task. A contradiction requires explicit reset. */
    fun recordFact(goalKey: String, kind: FactKind, atMs: Long, tag: String = ""): Boolean = synchronized(lock) {
        val current = statuses[goalKey] ?: return@synchronized false
        if (current == GoalStatus.CONFLICTED) return@synchronized false
        val needed = requiredFacts[goalKey].orEmpty()
        if (needed.isNotEmpty() && kind !in needed) return@synchronized false
        if (observed.getOrPut(goalKey) { mutableSetOf() }.add(kind)) {
            facts += EvidenceFact(goalKey, kind, atMs, tag)
        }
        if (!satisfied(goalKey)) return@synchronized false
        statuses[goalKey] = GoalStatus.VERIFIED
        true
    }

    fun markConflict(goalKey: String, atMs: Long = 0L, tag: String = "") = synchronized(lock) {
        statuses[goalKey] = GoalStatus.CONFLICTED
        if (tag.isNotEmpty()) facts += EvidenceFact(goalKey, FactKind.RESULT_VISIBLE, atMs, "conflict:$tag")
    }

    fun markUnknown(goalKey: String) = synchronized(lock) {
        if (statuses[goalKey] != GoalStatus.CONFLICTED) {
            observed.remove(goalKey)
            statuses[goalKey] = GoalStatus.UNKNOWN
        }
    }

    fun markMissing(goalKey: String) = synchronized(lock) {
        if (statuses[goalKey] != GoalStatus.CONFLICTED) {
            observed.remove(goalKey)
            statuses[goalKey] = GoalStatus.MISSING
        }
    }

    fun statusOf(goalKey: String): GoalStatus? = synchronized(lock) { statuses[goalKey] }

    fun hasModeledGoals(): Boolean = synchronized(lock) { statuses.isNotEmpty() }

    fun missingGoals(): Set<String> = synchronized(lock) {
        statuses.filterValues { it == GoalStatus.REQUIRED || it == GoalStatus.MISSING }.keys.toSet()
    }

    fun conflictedGoals(): Set<String> = synchronized(lock) {
        statuses.filterValues { it == GoalStatus.CONFLICTED }.keys.toSet()
    }

    fun unknownGoals(): Set<String> = synchronized(lock) {
        statuses.filterValues { it == GoalStatus.UNKNOWN }.keys.toSet()
    }

    fun hasConflictedOrUnknown(): Boolean = synchronized(lock) {
        statuses.values.any { it == GoalStatus.CONFLICTED || it == GoalStatus.UNKNOWN }
    }

    /** Only returns true when at least one goal is modeled AND every modeled goal is VERIFIED. */
    fun isComplete(): Boolean = synchronized(lock) {
        statuses.isNotEmpty() && statuses.values.all { it == GoalStatus.VERIFIED }
    }

    fun facts(): List<EvidenceFact> = synchronized(lock) { facts.toList() }

    fun summary(): EvidenceSummary = synchronized(lock) {
        EvidenceSummary(
            modeledCount = statuses.size,
            verifiedCount = statuses.values.count { it == GoalStatus.VERIFIED },
            missing = statuses.filterValues { it == GoalStatus.REQUIRED || it == GoalStatus.MISSING }.keys.toSet(),
            conflicted = statuses.filterValues { it == GoalStatus.CONFLICTED }.keys.toSet(),
            unknown = statuses.filterValues { it == GoalStatus.UNKNOWN }.keys.toSet(),
            factCount = facts.size,
            complete = statuses.isNotEmpty() && statuses.values.all { it == GoalStatus.VERIFIED },
        )
    }

    fun reset() = synchronized(lock) {
        statuses.clear()
        requiredFacts.clear()
        observed.clear()
        requirements.clear()
        facts.clear()
    }
}
