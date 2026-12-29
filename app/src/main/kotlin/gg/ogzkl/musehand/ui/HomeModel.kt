package gg.ogzkl.musehand.ui.home

import gg.ogzkl.musehand.AppStatus.Link
import gg.ogzkl.musehand.R
import gg.ogzkl.musehand.DevicePhase
import gg.ogzkl.musehand.avatar.MuseLook
import gg.ogzkl.musehand.avatar.MuseMode
import gg.ogzkl.musehand.core.cue.TalkPhase
import gg.ogzkl.musehand.cue.Notifications

data class HomeInputs(
    val essentials: Boolean, val stepsLeft: Int, val link: Link, val talk: TalkPhase,
    val paused: Boolean, val running: Boolean, val working: Boolean, val microphone: Boolean = true,
)

/** Only report states visible to the client. No inference about server processing. */
internal fun HomeInputs.displayPhase(default: Int, device: DevicePhase, finishing: Boolean): Int = when {
    paused || !running -> default
    link != Link.Ready && (working || talk != TalkPhase.IDLE || link == Link.Connecting || link is Link.Retrying) ->
        Notifications.linkText(link)
    talk == TalkPhase.LISTENING || talk == TalkPhase.PREPARING -> default
    device == DevicePhase.READING -> R.string.home_reading_screen
    device == DevicePhase.EXECUTING -> R.string.home_device_command
    talk == TalkPhase.ANSWERING || talk == TalkPhase.SENDING -> default
    finishing && (working || talk == TalkPhase.THINKING) -> R.string.home_finishing
    working -> R.string.home_wait_next
    else -> default
}

enum class Primary(val label: Int) {
    TALK(R.string.home_talk), SEND(R.string.home_send), START(R.string.home_start),
    STOP(R.string.action_stop), RESUME(R.string.action_resume), SETUP(R.string.home_setup), PAIR(R.string.pair_title),
}

data class HomeModel(
    val look: MuseLook, val phase: Int, val primary: Primary, val stepsLeft: Int? = null,
    val raw: String? = null, val talking: Boolean = false, val problem: Boolean = false,
) {
    companion object {
        fun of(input: HomeInputs): HomeModel = with(input) {
            val off = MuseLook(MuseMode.OFF)
            if (paused && essentials) return HomeModel(off, R.string.home_phase_paused, Primary.RESUME)
            if (running && working && talk == TalkPhase.IDLE) {
                return HomeModel(MuseLook(MuseMode.THINKING, working = true), R.string.home_phase_working, Primary.STOP)
            }
            if (running && talk != TalkPhase.IDLE) {
                val mode = when (talk) {
                    TalkPhase.PREPARING -> MuseMode.BOOT
                    TalkPhase.LISTENING -> MuseMode.LISTENING
                    TalkPhase.ANSWERING -> MuseMode.SPEAKING
                    else -> MuseMode.THINKING
                }
                val key = when {
                    working -> Primary.STOP
                    talk == TalkPhase.LISTENING || talk == TalkPhase.PREPARING -> Primary.SEND
                    else -> Primary.TALK
                }
                return HomeModel(MuseLook(mode, working && mode == MuseMode.THINKING),
                    Notifications.talkText(talk), key, talking = true)
            }
            if (!essentials) return HomeModel(off, R.string.home_phase_setup, Primary.SETUP)
            if (link == Link.PairAgain || link == Link.NotPaired) {
                return HomeModel(MuseLook(MuseMode.ERROR), R.string.link_pair_again, Primary.PAIR, problem = true)
            }
            if (!running) return HomeModel(off, R.string.home_phase_off, Primary.START)
            if (!microphone) return HomeModel(off, R.string.talk_no_mic, Primary.SETUP)
            val ready = link == Link.Ready
            HomeModel(
                MuseLook(if (ready) MuseMode.IDLE else MuseMode.BOOT),
                if (ready) R.string.home_phase_ready else Notifications.linkText(link),
                Primary.TALK, stepsLeft.takeIf { it > 0 }, (link as? Link.Retrying)?.reason,
            )
        }
    }
}
