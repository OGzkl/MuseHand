package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.command.ActionResults.Companion.fail
import gg.ogzkl.musehand.core.link.GadgetTools
import gg.ogzkl.musehand.core.plan.PilotPlan
import gg.ogzkl.musehand.core.plan.PilotPlan.Step
import gg.ogzkl.musehand.core.plan.PlanExecutor
import gg.ogzkl.musehand.core.plan.PlanText
import gg.ogzkl.musehand.core.plan.PlanValidator
import gg.ogzkl.musehand.core.plan.StructuredPlan
import java.security.MessageDigest
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.serialization.json.*

internal class PlanCommand(
    private val phone: PhoneActions,
    private val clock: Clock,
    private val owner: () -> OwnerPolicy,
    private val operations: Operations,
    private val results: ActionResults,
    private val listener: CommandListener,
    private val checkTouch: () -> Unit,
    private val preparation: Preparation? = null,
    private val memory: VerificationMemory,
    private val generation: Long,
    private val onTimes: (List<Long>) -> Unit,
) {
    suspend fun run(p: Params, arrived: Long, op: Operations.Entry): JsonObject {
        val text = p.planText() ?: run {
            phone.diagnostics?.mark("plan_parse_error", "missing")
            return fail("phone.run requires plan")
        }
        val structured = StructuredPlan.looksJson(text)
        phone.diagnostics?.mark("plan_encoding", if (structured) "json" else "text")
        val plan = try {
            parseDevicePlan(text)
        } catch (e: PlanText.ParseError) {
            phone.diagnostics?.mark("plan_parse_error", "syntax")
            phone.taskAdvice?.retrySearch()
            PlanAudit.record(text, phone.diagnostics, e.message)
            return fail("invalid plan: ${e.message}; no steps executed; fix the invalid step before retrying. Use action, label for tap/see, label+text for fill, text for type.")
        } catch (e: IllegalArgumentException) {
            phone.diagnostics?.mark("plan_parse_error", "validation")
            phone.taskAdvice?.retrySearch()
            PlanAudit.record(text, phone.diagnostics, e.message)
            return fail("invalid plan: ${e.message}; no steps executed; fix the invalid step before retrying. Use action, label for tap/see, label+text for fill, text for type.")
        }
        if (structured) PlanAudit.record(text, phone.diagnostics)
        val constraints = PlanValidator.annotate(plan)
        phone.diagnostics?.mark("plan_mode", plan.mode.name)
        val limit = CommandLimits.planLimitMs(GadgetTools.timeoutSeconds("phone.run") ?: 120.0, clock.nowMs() - arrived)
        val start = clock.nowMs()
        val previous = operations.prepare(op, text, p.string("resume_from"),
            if (p.has("resume_from")) operations.tailKey(plan.steps) else null)
        phone.diagnostics?.apply {
            mark("plan_steps", plan.steps.size)
            mark("plan_fill_count", plan.steps.count { it is Step.Fill })
            mark("plan_scroll_count", plan.steps.count { it is Step.Scroll })
            plan.steps.forEachIndexed { index, step ->
                mark("step_${index + 1}_kind", step.javaClass.simpleName)
            }
            mark("plan_checks", plan.steps.count { it is Step.See || it is Step.ExpectGone || it is Step.WaitUntil })
            mark("plan_has_input", plan.steps.any { it is Step.Type || it is Step.Fill })
            mark("plan_terminal_check", plan.steps.lastOrNull() is Step.See || plan.steps.lastOrNull() is Step.ExpectGone || plan.steps.lastOrNull() is Step.WaitUntil)
            plan.steps.take(16).forEachIndexed { index, step ->
                mark("plan_action_$index", step.javaClass.simpleName)
            }
            AdviceSignature.arguments(plan)?.let { mark("plan_param_digest", it) }
            phone.activePackage()?.let { mark("pkg_digest", sha256Hex12(it)) }
        }
        phone.diagnostics?.mark("plan_format", if (structured) "json" else "text")
        val suffix = previous != null && previous.planKey != op.planKey
        val offset = if (suffix) 0 else previous?.completed ?: 0
        if (p.has("resume_from")) {
            val verdict = PlanVerification.verifyResume(phone, previous, plan, offset, generation, clock.nowMs())
            if (!verdict.allowed) {
                phone.diagnostics?.mark("resume_reject_reason", verdict.reason)
                return fail("resume requires matching plan, same window and read-only checks")
            }
            checkNotNull(previous)
            val evidence = previous.planCheckpoint
            if (evidence == null || evidence.rotation != phone.rotation() || evidence.inputEpoch != phone.inputEpoch()) {
                phone.diagnostics?.mark("resume_reject_reason", "action_context_changed")
                return fail("resume requires unchanged action context")
            }
            op.planCheckpoint = evidence
            op.checkpoint = previous.checkpoint
            op.searchContext = previous.searchContext
            op.completed = offset
            op.progress = previous.progress.take(offset)
        }
        phone.diagnostics?.mark("plan_start_index", offset)
        val executor = PlanExecutor(phone, clock, owner, preparation = preparation, onStep = { index, step ->
            checkTouch()
            phone.diagnostics?.mark("plan_step", index)
            val name = when (step) {
                is Step.Tap, is Step.OptTap, is Step.Ensure -> "phone.tap"
                is Step.Fill, is Step.Type -> "phone.type"
                Step.Enter -> "phone.key"
                is Step.Scroll, is Step.ScrollUntil -> "phone.swipe"
                is Step.Open, is Step.OpenPage, is Step.OpenUri -> "phone.open"
                Step.Home -> "phone.home"
                Step.Back -> "phone.back"
                else -> "phone.wait"
            }
            listener.progress(name, index, plan.steps.size)
        }, onCompleted = { index, baseline ->
            op.pkg = phone.activePackage()
            op.window = phone.windowId()
            op.baseline = baseline
            op.progress = op.progress + "ok"
            op.completed = index
            op.checkpoint = Triple(generation, phone.touchEpoch(), clock.nowMs())
        }, onSearchContext = { ctx ->
            op.searchContext = ctx
        })
        executor.memory = memory
        val report = try {
            executor.run(plan, start + limit, offset, previous?.baseline, previous?.searchContext, constraints, previous?.planCheckpoint)
        } catch (e: CancellationException) {
            executor.cancel()
            throw e
        }
        if (report.reason == gg.ogzkl.musehand.core.plan.RunReport.Reason.NOT_SEEN &&
            operations.tailKey(plan.steps.drop(op.completed)) != null
        ) op.planCheckpoint = executor.checkpoint
        else {
            op.planCheckpoint = null
            op.searchContext = null
        }
        preparation?.planEvent(if (report.failedStep == null) "completed" else "replan")
        report.steps.forEachIndexed { i, r -> phone.diagnostics?.mark("step_${offset + i + 1}_result", r.reason.wire) }
        onTimes(report.steps.map { it.ms })
        if (report.failedStep != null) op.progress = op.progress + report.reason.wire
        if (previous != null && (phone.activePackage() != previous.pkg || phone.windowId() != previous.window))
            return fail("page changed during recovery")
        if (report.failedStep != null && report.reason == gg.ogzkl.musehand.core.plan.RunReport.Reason.NOT_SEEN &&
            op.completed > 0 && op.pkg == phone.activePackage() && op.window == phone.windowId()
        ) op.tailKey = operations.tailKey(plan.steps.drop(op.completed))
        return PlanVerification.finish(results, start, plan, report, executor.checks)
    }

    private fun sha256Hex12(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
            .joinToString("") { "%02x".format(it) }.take(12)
}