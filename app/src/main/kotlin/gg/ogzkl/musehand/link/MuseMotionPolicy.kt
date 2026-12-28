package gg.ogzkl.musehand.link

import gg.ogzkl.musehand.AppStatus
import java.io.File

/** Clip selection only. Flow collection, timing and playback remain in Motion. */
internal object MuseMotionPolicy {
    fun available(link: AppStatus.Link, paused: Boolean) = link == AppStatus.Link.Ready && !paused

    fun overlay(files: Map<String, File>, ready: Boolean, working: Boolean) =
        if (ready && working) files["working"] else null

    fun wake(files: Map<String, File>, name: String?) =
        if (name != null) files["waking"] else null

    fun idle(files: Map<String, File>) = files["idle"]
}

internal class WakeSchedule {
    var played: File? = null
    var timedOut = false

    fun reset() {
        played = null
        timedOut = false
    }

    fun needsWake(file: File): Boolean {
        // A late first download must not replace an already visible ready prompt.
        if (timedOut) {
            timedOut = false
            played = file
            return false
        }
        return played != file
    }
}
