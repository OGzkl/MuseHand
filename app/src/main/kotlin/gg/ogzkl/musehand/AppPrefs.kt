// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand

import gg.ogzkl.musehand.core.command.ActionSpeed
import gg.ogzkl.musehand.core.command.ImageDelivery
import gg.ogzkl.musehand.core.muse.SpeechPause
import gg.ogzkl.musehand.talk.SpeechMode

import android.content.Context
import java.util.UUID
import gg.ogzkl.musehand.core.command.OwnerPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The owner's choices. Nothing secret lives here (pairing tokens are in [gg.ogzkl.musehand.link.PairingStore]). */
class AppPrefs(context: Context) {
    private val application = context.applicationContext
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val speech = MutableStateFlow(SpeechMode.restore(prefs.getString("speech_mode", null)))
    val speechMode = speech.asStateFlow()

    fun setSpeechMode(mode: SpeechMode) {
        speech.value = mode
        prefs.edit().putString("speech_mode", mode.name).apply()
    }

    var setupStep: String?
        get() = prefs.getString("setup_step", null)
        set(value) = prefs.edit().putString("setup_step", value).apply()

    // Persist before sending the first note so a process restart cannot split the conversation.
    @Synchronized
    fun voiceChat(): UUID? {
        val key = "voice_side_chat"
        val saved = prefs.getString(key, null)
        if (saved != null) return runCatching { UUID.fromString(saved) }.getOrNull()
            ?.takeIf { it.version() == 4 && it.variant() == 2 && it.toString() == saved }
        val id = UUID.randomUUID()
        return id.takeIf { prefs.edit().putString(key, id.toString()).commit() }
    }

    private val delivery = MutableStateFlow(ImageDelivery.entries.firstOrNull {
        it.name == prefs.getString("image_delivery",null)
    } ?: ImageDelivery.COMPAT)
    val imageDelivery = delivery.asStateFlow()
    fun setDelivery(mode:ImageDelivery) {
        delivery.value = mode
        prefs.edit().putString("image_delivery",mode.name).apply()
    }

    private val speedChoice = MutableStateFlow(ActionSpeed.entries.firstOrNull {
        it.name == prefs.getString("action_speed", null)
    } ?: ActionSpeed.BALANCED)
    private val pauseChoice = MutableStateFlow(SpeechPause.entries.firstOrNull {
        it.name == prefs.getString(SPEECH_PAUSE, null)
    } ?: SpeechPause.NATURAL)
    val speechPause: StateFlow<SpeechPause> = pauseChoice.asStateFlow()
    fun setSpeechPause(value: SpeechPause) {
        pauseChoice.value = value
        prefs.edit().putString(SPEECH_PAUSE, value.name).apply()
    }
    private val acceleration = MutableStateFlow(gg.ogzkl.musehand.core.command.PrepMode.entries
        .firstOrNull { it.name == prefs.getString("daily_prep", null) } ?: gg.ogzkl.musehand.core.command.PrepMode.AUTO)
    val dailyPrep = acceleration.asStateFlow()
    fun setDailyPrep(mode: gg.ogzkl.musehand.core.command.PrepMode) {
        prefs.edit().putString("daily_prep", mode.name).apply()
        acceleration.value = mode
    }
    private val paths = context.getSharedPreferences("settings_paths",Context.MODE_PRIVATE)
    private val memory = MutableStateFlow(prefs.getBoolean("remember_navigation",false))
    val rememberNavigation = memory.asStateFlow()
    fun setRememberNavigation(on:Boolean) {
        prefs.edit().putBoolean("remember_navigation",on).apply()
        memory.value=on
        if (!on) paths.edit().clear().apply()
    }
    private val defer = MutableStateFlow(prefs.getBoolean("defer_updates", false))
    val deferUpdates = defer.asStateFlow()
    fun setDeferUpdates(on:Boolean) {
        prefs.edit().putBoolean("defer_updates",on).apply()
        defer.value = on
    }
    val actionSpeed = speedChoice.asStateFlow()
    private val animations = MutableStateFlow(prefs.getBoolean("task_no_animation", false))
    private val keyboard = MutableStateFlow(prefs.getBoolean("task_no_keyboard", false))
    val scaleOptions = listOf("0","0.1","0.25","0.5")
    private val scale = MutableStateFlow(prefs.getString("task_scale",null)?.takeIf { it in scaleOptions }
        ?: if (animations.value) "0" else "0.25")
    val taskScale = scale.asStateFlow()
    fun setTaskScale(value: String) {
        require(value in scaleOptions)
        prefs.edit().putString("task_scale",value).apply()
        scale.value = value
    }
    val taskNoAnimation = animations.asStateFlow()
    val taskNoKeyboard = keyboard.asStateFlow()

    fun setTaskNoAnimation(value: Boolean) {
        animations.value = value
        prefs.edit().putBoolean("task_no_animation", value).apply()
    }

    fun setTaskNoKeyboard(value: Boolean) {
        keyboard.value = value
        prefs.edit().putBoolean("task_no_keyboard", value).apply()
    }

    private val shizuku = MutableStateFlow(prefs.getBoolean(SHIZUKU_ENABLED, false))
    private val strict = MutableStateFlow(prefs.getBoolean(STRICT_FRESHNESS, false))
    val strictFreshness: StateFlow<Boolean> = strict.asStateFlow()
    fun setStrictFreshness(value: Boolean) {
        strict.value = value
        prefs.edit().putBoolean(STRICT_FRESHNESS, value).apply()
    }
    val shizukuEnabled: StateFlow<Boolean> = shizuku.asStateFlow()
    fun setShizukuEnabled(value: Boolean) {
        shizuku.value = value
        prefs.edit().putBoolean(SHIZUKU_ENABLED, value).apply()
    }
    fun setSpeed(value: ActionSpeed) {
        speedChoice.value = value
        prefs.edit().putString("action_speed", value.name).apply()
    }
    private val _policy = MutableStateFlow(
        OwnerPolicy(prefs.getBoolean(PAUSED, false), prefs.getStringSet(BLOCKED, emptySet()).orEmpty().toSet(),
            guideOnly = prefs.getBoolean("guide_only", false)),
    )
    val policy: StateFlow<OwnerPolicy> = _policy.asStateFlow()

    private val _agreed = MutableStateFlow(prefs.getBoolean(AGREED, false))
    /** The prominent disclosure was accepted; no accessibility step comes before it. */
    val agreed: StateFlow<Boolean> = _agreed.asStateFlow()

    /** The owner pressed Start and has not quit: the link comes back after a reboot. */
    var shouldRun: Boolean
        get() = prefs.getBoolean(SHOULD_RUN, false)
        set(value) = prefs.edit().putBoolean(SHOULD_RUN, value).apply()

    fun setGuideOnly(enabled: Boolean) {
        if (_policy.value.guideOnly == enabled) return
        _policy.value = _policy.value.copy(guideOnly = enabled)
        (application as? MuseHandApp)?.actionGate?.expireAll()
        prefs.edit().putBoolean("guide_only", enabled).apply()
    }

    fun setPaused(paused: Boolean) {
        prefs.edit().putBoolean(PAUSED, paused).apply()
        _policy.value = _policy.value.copy(paused = paused)
    }

    fun setBlocked(packages: Set<String>) {
        prefs.edit().putStringSet(BLOCKED, packages).apply()
        _policy.value = _policy.value.copy(blockedPackages = packages)
    }

    fun setAgreed(agreed: Boolean) {
        prefs.edit().putBoolean(AGREED, agreed).apply()
        _agreed.value = agreed
        if (!agreed) (application as? MuseHandApp)?.chat?.clear()
    }

    private companion object {
        const val PAUSED = "paused"
        const val BLOCKED = "blocked_packages"
        const val AGREED = "disclosure_agreed"
        const val SHOULD_RUN = "should_run"
        const val SHIZUKU_ENABLED = "shizuku_enabled"
        const val STRICT_FRESHNESS = "strict_freshness"
        const val SPEECH_PAUSE = "speech_pause"
    }
}
