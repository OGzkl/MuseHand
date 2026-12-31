// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.cue

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import gg.ogzkl.musehand.AppStatus
import gg.ogzkl.musehand.R
import gg.ogzkl.musehand.core.cue.TalkPhase
import gg.ogzkl.musehand.link.MuseLinkService
import gg.ogzkl.musehand.talk.TalkActivity
import gg.ogzkl.musehand.ui.MainActivity

/** Channels and the notifications MuseHand posts (DESIGN.md 9). */
object Notifications {
    const val CHANNEL_LINK = "link"
    const val CHANNEL_TALK = "talk"
    const val CHANNEL_RESULT = "result"
    private const val CHANNEL_QUIET_RESULT = "quiet_result"
    const val ID_LINK = 1
    const val ID_WORK = 2
    const val ID_RESULT = 3

    fun createChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannels(listOf(
            NotificationChannel(CHANNEL_LINK, context.getString(R.string.channel_link), NotificationManager.IMPORTANCE_MIN),
            NotificationChannel(CHANNEL_TALK, context.getString(R.string.channel_talk), NotificationManager.IMPORTANCE_LOW)
                .apply { setSound(null, null) },
            NotificationChannel(CHANNEL_RESULT, context.getString(R.string.channel_result), NotificationManager.IMPORTANCE_DEFAULT),
            NotificationChannel(CHANNEL_QUIET_RESULT, context.getString(R.string.quiet_result), NotificationManager.IMPORTANCE_LOW)
                .apply { setSound(null, null); enableVibration(false) },
        ))
    }

    /** The foreground-service notification: link state, with Talk, Pause/Resume and Quit. */
    fun link(context: Context, link: AppStatus.Link, paused: Boolean, phase: TalkPhase): Notification {
        val title = when {
            paused -> context.getString(R.string.link_paused)
            link != AppStatus.Link.Ready -> context.getString(linkText(link))
            phase != TalkPhase.IDLE -> context.getString(talkText(phase))
            else -> context.getString(linkText(link))
        }
        val reason = (link as? AppStatus.Link.Retrying)?.reason
        return Notification.Builder(context, CHANNEL_LINK)
            .setSmallIcon(R.drawable.ic_notification_musehand)
            .setContentTitle(title)
            .apply { if (reason != null) setContentText(context.getString(R.string.link_retrying_reason, reason)) }
            .setContentIntent(openApp(context))
            .setOngoing(true)
            .setShowWhen(false)
            .addAction(action(context, R.string.action_talk, talkIntent(context)))
            .addAction(action(context, if (paused) R.string.action_resume else R.string.action_pause,
                MuseLinkService.pendingAction(context, if (paused) MuseLinkService.ACTION_RESUME else MuseLinkService.ACTION_PAUSE)))
            .addAction(action(context, R.string.action_quit, MuseLinkService.pendingAction(context, MuseLinkService.ACTION_QUIT)))
            .build()
    }

    fun actionLabel(context: Context, command: String) = context.getString(when (command) {
            "phone.tap" -> R.string.live_tap
            "phone.type" -> R.string.live_type
            "phone.key" -> R.string.speech_key
            "phone.swipe" -> R.string.live_swipe
            "phone.read_list" -> R.string.speech_list
            "phone.open" -> R.string.live_open
            "phone.home" -> R.string.speech_home
            "phone.back" -> R.string.speech_back
            "phone.screen" -> R.string.speech_screen
            "phone.wait" -> R.string.live_check
            "phone.highlight" -> R.string.speech_mark
            "phone.operation" -> R.string.speech_status
            else -> R.string.live_busy
        })
    fun working(context: Context, command: String = "", index: Int = 0, total: Int = 0): Notification {
        val label = actionLabel(context, command)
        val planned = index in 1..total
        val text = if (planned) context.getString(R.string.live_step, index, total, label)
            else if (command.isBlank()) context.getString(R.string.work_working_body) else label
        val builder = Notification.Builder(context, CHANNEL_TALK)
            .setSmallIcon(R.drawable.ic_notification_musehand)
            .setContentTitle(context.getString(R.string.work_working))
            .setContentText(text)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(openApp(context))
            .addAction(action(context, R.string.action_stop, MuseLinkService.pendingAction(context, MuseLinkService.ACTION_STOP_WORK)))
        if (android.os.Build.VERSION.SDK_INT >= 36) {
            // API 36.0 lacks the newer builder setter. Use the AndroidX promotion request key.
            builder.addExtras(android.os.Bundle().apply { putBoolean("android.requestPromotedOngoing", true) })
            builder.setShortCriticalText(if (planned) "$index/$total" else label.take(7).trimEnd { it.isHighSurrogate() })
            val style = Notification.ProgressStyle()
            if (planned) style.setProgress((index - 1) * 100 / total) else style.setProgressIndeterminate(true)
            builder.setStyle(style)
            val standard = builder.build()
            if (standard.hasPromotableCharacteristics()) return standard
            // Early API 36 frameworks require colorization, newer ones reject it.
            val legacy = Notification.Builder.recoverBuilder(context, standard.clone()).setColorized(true).build()
            return if (legacy.hasPromotableCharacteristics()) legacy else standard
        } else builder.setProgress(total, if (planned) index - 1 else 0, !planned)
        return builder.build()
    }

    fun result(context: Context, title: String, body: String, silent: Boolean = false): Notification =
        Notification.Builder(context, if (silent) CHANNEL_QUIET_RESULT else CHANNEL_RESULT)
        .setSmallIcon(R.drawable.ic_notification_musehand)
        .setContentTitle(title)
        .setContentText(body)
        .setStyle(Notification.BigTextStyle().bigText(body))
        .setAutoCancel(true)
        .setTimeoutAfter(RESULT_TIMEOUT_MS)
        .setContentIntent(openApp(context))
        .build()

    fun linkText(link: AppStatus.Link) = when (link) {
        AppStatus.Link.Off -> R.string.link_off
        AppStatus.Link.NotPaired -> R.string.link_not_paired
        AppStatus.Link.Connecting -> R.string.link_connecting
        AppStatus.Link.Ready -> R.string.link_ready
        is AppStatus.Link.Retrying -> R.string.link_retrying
        AppStatus.Link.PairAgain -> R.string.link_pair_again
    }

    fun talkText(phase: TalkPhase) = when (phase) {
        TalkPhase.IDLE -> R.string.talk_idle
        TalkPhase.PREPARING -> R.string.talk_preparing
        TalkPhase.LISTENING -> R.string.talk_listening
        TalkPhase.SENDING -> R.string.talk_sending
        TalkPhase.THINKING -> R.string.talk_thinking
        TalkPhase.ANSWERING -> R.string.talk_answering
    }

    /** Through the invisible TalkActivity, which can also take the microphone after a reboot. */
    fun talkIntent(context: Context): PendingIntent = PendingIntent.getActivity(
        context, 10, Intent(context, TalkActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
        context, 11, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun action(context: Context, label: Int, intent: PendingIntent) =
        Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ic_talk), context.getString(label), intent).build()

    /** A result notice clears itself; the next job's notice replaces it anyway. */
    private const val RESULT_TIMEOUT_MS = 60_000L
}
