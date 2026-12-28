package gg.ogzkl.musehand.talk

enum class SpeechMode {
    ALL, RESULT, SILENT;

    companion object {
        fun restore(raw: String?) = entries.firstOrNull { it.name == raw } ?: RESULT
    }
}

/** One buffer per text or voice turn. */
internal class TurnSpeech {
    private var pending: String? = null

    @Synchronized fun reply(mode: SpeechMode, text: String): String? {
        if (text.isBlank()) return null
        pending = text.takeIf { mode == SpeechMode.RESULT }
        return text.takeIf { mode == SpeechMode.ALL }
    }

    @Synchronized fun finish(mode: SpeechMode): String? {
        val result = pending
        pending = null
        return result.takeIf { mode == SpeechMode.RESULT }
    }
}
