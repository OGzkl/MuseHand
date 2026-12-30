package gg.ogzkl.musehand.a11y

import android.content.Context
import gg.ogzkl.musehand.MuseHandApp
import gg.ogzkl.musehand.a11y.shizuku.ShizukuPhone
import gg.ogzkl.musehand.core.command.OwnerPolicy
import gg.ogzkl.musehand.core.command.PrepMode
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
        tieredEnabled = { app.evaluation.capabilityEnabled("tiered_preview") },
        speculative = local::speculative)

    init {
        buffered.watch(scope, combine(app.status.working, app.prefs.policy,
            PilotAccessibilityService.connected) { busy, policy, connected ->
            busy && !policy.paused && connected
        })
    }

    val preparation = Preparation(
        { app.preparationMode() }, { !ownerPolicy().paused && !prepVision.constrained() },
        { prepVision.prepareOcr() }, app.evaluation::prediction,
        switches = {
            Preparation.Switches(
                ocrWarmup = app.evaluation.capabilityEnabled("ocr_warmup"),
                planLookahead = app.evaluation.capabilityEnabled("plan_lookahead"),
                expectCompile = app.evaluation.capabilityEnabled("expect_compile"),
                textCache = app.evaluation.capabilityEnabled("text_cache"),
                adaptiveWait = app.evaluation.capabilityEnabled("adaptive_wait"),
            )
        })

    fun prepareListening(launcherPrewarm: AppLauncher) {
        if (!ownerPolicy().paused && !app.status.working.value) {
            launcherPrewarm.warmApps()
            if (!prepVision.constrained()) {
                if (app.preparationMode() in setOf(PrepMode.L2, PrepMode.AUTO)) preparation.requestWarm()
            }
        }
    }

    suspend fun prepareSending() {
        if (!ownerPolicy().paused && !app.status.working.value && !prepVision.constrained()) {
            buffered.warmListening()
        }
    }
}
