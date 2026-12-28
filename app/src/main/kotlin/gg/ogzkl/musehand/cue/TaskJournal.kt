package gg.ogzkl.musehand.cue

import android.content.Context
import gg.ogzkl.musehand.R
import kotlinx.coroutines.flow.MutableStateFlow

/** Only a lifecycle marker and a reason code survive process death. Never persist the conversation. */
internal class TaskJournal(private val context: Context) {
    private val app = context.applicationContext as? gg.ogzkl.musehand.MuseHandApp
    private val prefs = context.getSharedPreferences("task_outcome", Context.MODE_PRIVATE)
    private val saved = prefs.getString("state", null)
    private var active = false
    val end = MutableStateFlow(if (saved == "active") TaskEnd.INTERRUPTED
        else TaskEnd.values().firstOrNull { it.name == saved })
    val dock = MutableStateFlow(false)

    @Synchronized fun begin() {
        app?.evaluation?.begin()
        active = true
        prefs.edit().putString("state", "active").apply()
        end.value = null
        dock.value = false
    }

    @Synchronized fun finish(reason: TaskEnd) {
        if (!active) return
        app?.evaluation?.finish(reason.name)
        active = false
        prefs.edit().putString("state", reason.name).apply()
        end.value = reason
        if (app != null && app.prefs.agreed.value && app.pairing.paired.value)
            app.chat.add(message(reason), notice = true)
        dock.value = true
    }

    fun message(reason: TaskEnd): String {
        val extra = if (reason == TaskEnd.PARTIAL || reason == TaskEnd.UNVERIFIED) missing() else emptySet()
        return (listOf(context.getString(reason.message)) + extra.map {
            context.getString(when (it) {
                "quote" -> R.string.no_quote
                "route" -> R.string.no_route
                else -> R.string.no_note
            })
        }).joinToString(" ")
    }

    private val requested = mutableSetOf<String>()
    private val seen = mutableSetOf<String>()
    @Synchronized fun goals(text: String) {
        if (Regex("路线|导航|怎么走|公交换乘").containsMatchIn(text)) requested.add("route")
        if (Regex("价格|报价|比价|多少钱|最低价").containsMatchIn(text)) requested.add("quote")
        if (Regex("笔记|便签|备忘录").containsMatchIn(text)) requested.add("note")
    }

    @Synchronized fun observe(signal: String?) {
        if (active && signal != null) seen.add(signal)
    }

    @Synchronized fun missing() = requested - seen

    @Synchronized fun newTurn() {
        requested.clear()
        seen.clear()
        if (!active) {
            end.value = null
            prefs.edit().remove("state").apply()
        }
    }

    @Synchronized fun clear() {
        active = false
        dock.value = false
        newTurn()
    }
}
