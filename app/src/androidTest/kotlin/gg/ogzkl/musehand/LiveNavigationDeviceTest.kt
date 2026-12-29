package gg.ogzkl.musehand

import android.app.KeyguardManager
import android.content.Intent
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import gg.ogzkl.musehand.a11y.AccessibilityPhone
import gg.ogzkl.musehand.link.MuseLinkService
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Explicit opt-in only. Uses the normal composer and creates a real note. */
class LiveNavigationDeviceTest {
    @Test fun rankingToNote() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveRankingNote") == "yes")
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext.applicationContext as MuseHandApp
        val lock = app.getSystemService(KeyguardManager::class.java)
        check(!lock.isKeyguardLocked)
        app.startActivity(app.packageManager.getLaunchIntentForPackage(app.packageName)!!
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        fun awaitState(seconds: Int, ready: () -> Boolean) {
            val start = SystemClock.elapsedRealtime()
            while (!ready()) {
                check(SystemClock.elapsedRealtime()-start < seconds*1000L) { "Timed out, link=" + app.status.link.value.javaClass.simpleName }
                SystemClock.sleep(250)
            }
        }
        awaitState(10) { app.status.appInFront.value }
        if (MuseLinkService.instance == null) inst.runOnMainSync { MuseLinkService.start(app,false) }
        val phone=AccessibilityPhone(app)
        awaitState(45) { app.status.link.value == AppStatus.Link.Ready && phone.readiness().accessibility &&
            app.evaluation.running.value }
        val previous=app.evaluation.completed.value
        inst.runOnMainSync {
            check(!lock.isKeyguardLocked && !app.status.working.value && !app.status.textInFlight.value)
            check(app.status.draft.compareAndSet("", "帮我把今天知乎热榜前十记录到笔记里"))
            check(MuseLinkService.instance!!.talk.sendText())
        }
        var idleSince=0L
        awaitState(240) {
            if (app.status.working.value || app.status.textInFlight.value || app.evaluation.completed.value==previous)
                idleSince=0L
            else if (idleSince==0L) idleSince=SystemClock.elapsedRealtime()
            idleSince>0 && SystemClock.elapsedRealtime()-idleSince>15000
        }
    }
}
