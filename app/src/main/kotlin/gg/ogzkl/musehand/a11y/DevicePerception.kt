package gg.ogzkl.musehand.a11y

import android.content.Context
import gg.ogzkl.musehand.MuseHandApp
import gg.ogzkl.musehand.a11y.shizuku.ShizukuPhone
import gg.ogzkl.musehand.core.command.OwnerPolicy
import gg.ogzkl.musehand.core.command.PrepMode
import gg.ogzkl.musehand.core.command.RolloutStage
import gg.ogzkl.musehand.core.command.Preparation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine

/** Service-scoped observation and preheating share one lazy vision instance and the service's scope. */
internal class DevicePerception(
    context: Context,
    private val app: MuseHandApp,
    scope: CoroutineScope,
    private val ownerPolicy: () -> OwnerPolicy,
) {
    private val prepVision by lazy { NativeVision(context) }
    private val local = AccessibilityPhone(context)
    private val source = ShizukuPhone(context, local)
    val buffered = ObservationBuffer(source, {
        app.status.working.value && app.evaluation.capabilityEnabled("bg_observation") &&
            app.preparationMode() in setOf(PrepMode.AUTO, PrepMode.L2) &&
            !ownerPolicy().paused && !prepVision.constrained() &&
            PilotAccessibilityService.current?.actionGuard?.active != true
    }, { app.actionGate.generation }, { it !in ownerPolicy().blockedPackages }, app.evaluation::page,
        tieredEnabled = { app.evaluation.capabilityEnabled("tiered_preview") && preparation.stageFor("unified_snapshot") == RolloutStage.ENABLED },
        speculative = local::speculative)

    init {
        buffered.watch(scope, combine(app.status.working, app.prefs.policy,
            PilotAccessibilityService.connected) { busy, policy, connected ->
            if (!connected) buffered.onDisconnected()
            busy && !policy.paused && connected
        })
    }

    val preparation = Preparation(
        { app.preparationMode() }, { !ownerPolicy().paused && !prepVision.constrained() },
        { prepVision.prepareOcr() }, app.evaluation::prediction,
        prepareWithReceipt = { callback -> !prepVision.constrained() && LocalOcr.prepare(callback) },
        switches = {
            fun stage(key: String) = if (app.evaluation.capabilityEnabled(key)) RolloutStage.ENABLED else RolloutStage.OFF
            Preparation.Switches(
                ocrWarmup = app.evaluation.capabilityEnabled("ocr_warmup"),
                planLookahead = app.evaluation.capabilityEnabled("plan_lookahead"),
                expectCompile = app.evaluation.capabilityEnabled("expect_compile"),
                textCache = app.evaluation.capabilityEnabled("text_cache"),
                unifiedSnapshot = stage("unified_snapshot"),
                singleAdvice = stage("single_advice"),
                explicitSwipePolicy = stage("explicit_swipe_policy"),
                filterVerify = stage("filter_verify"),
                uniqueCollection = stage("unique_collection"),
                adaptiveWait = app.evaluation.capabilityEnabled("adaptive_wait"),
            )
        })

    init {
        app.journal.stageProvider = preparation::stageFor
        app.journal.shadowDiff = { cap, base, candidate ->
            app.evaluation.prediction("shadow_diff", "$cap/$base/$candidate", 0)
        }
    }

    fun prepareListening(launcherPrewarm: AppLauncher) {
        if (!ownerPolicy().paused && !app.status.working.value) {
            launcherPrewarm.warmApps()
            if (!prepVision.constrained()) {
                if (app.preparationMode() in setOf(PrepMode.L2, PrepMode.AUTO)) preparation.requestWarm()
            }
        }
    }

    suspend fun prepareSending() {
        if (!ownerPolicy().paused && !app.status.working.value && !prepVision.constrained() &&
            !buffered.shouldThrottlePrefetch()) {
            buffered.warmListening()
        }
    }
}