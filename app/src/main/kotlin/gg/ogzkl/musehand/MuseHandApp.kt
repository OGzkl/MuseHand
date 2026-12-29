// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import gg.ogzkl.musehand.core.command.CommandTrace
import gg.ogzkl.musehand.core.cue.TalkPhase
import gg.ogzkl.musehand.cue.Notifications
import gg.ogzkl.musehand.link.PairingStore
import kotlinx.coroutines.flow.MutableStateFlow

/** Process-wide state shared by the services and the UI (they run in one process). */
class MuseHandApp : Application() {
    val prefs by lazy { AppPrefs(this) }
    val pairing by lazy { PairingStore(this) }
    internal val journal by lazy { gg.ogzkl.musehand.cue.TaskJournal(this) }
    internal val chat by lazy { RecentChat(this, pairing::chatKey) }
    val status = AppStatus()
    internal fun preparationMode() = if (evaluation.running.value && !evaluation.automatic.value)
        evaluation.mode.value else prefs.dailyPrep.value
    internal val evaluation by lazy { Evaluation(this) }
    internal val motion by lazy { gg.ogzkl.musehand.link.Motion(this) }
    val actionGate = gg.ogzkl.musehand.core.command.CommandGate()

    override fun onCreate() {
        super.onCreate()
        android.util.Log.i("MuseLifecycle","process_start pid=${android.os.Process.myPid()}")
        Notifications.createChannels(this)
        val userManager = getSystemService(android.os.UserManager::class.java)
        if (userManager == null || userManager.isUserUnlocked) {
            evaluation.restoreAutomatic()
            status.trace.observer = evaluation::record
            status.trace.tasks.onFinish = evaluation::summary
            gg.ogzkl.musehand.a11y.shizuku.ShizukuBridge.init(this, prefs)
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW || level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            gg.ogzkl.musehand.a11y.LocalOcr.trimMemory()
            gg.ogzkl.musehand.a11y.NativeVision.trimMemoryAll()
        }
    }
}

val Context.museHand: MuseHandApp get() = applicationContext as MuseHandApp

/** What the screens and notifications show. */
enum class DevicePhase { IDLE, READING, EXECUTING }

class AppStatus {
    sealed class Link {
        data object Off : Link()
        data object NotPaired : Link()
        data object Connecting : Link()
        data object Ready : Link()
        data class Retrying(val reason: String) : Link()
        data object PairAgain : Link()
    }

    val link = MutableStateFlow<Link>(Link.Off)
    val talk = MutableStateFlow(TalkPhase.IDLE)
    val draft = MutableStateFlow("")
    val quietTurn = MutableStateFlow(false)
    val turnComplete = MutableStateFlow(false)
    val textInFlight = MutableStateFlow(false)
    /** Muse is acting on the phone: from its first command of a job until the finished notice. */
    val working = MutableStateFlow(false)
    val devicePhase = MutableStateFlow(DevicePhase.IDLE)
    /** A finished notice shown inside the app while it is in front, instead of a notification. */
    val banner = MutableStateFlow<Finish?>(null)
    val appInFront = MutableStateFlow(false)
    val trace = CommandTrace()
}

/** How Muse's work on the phone ended, as the in-app notice shows it. */
data class Finish(val ok: Boolean, val title: String, val body: String)
