package gg.ogzkl.musehand.core.command

/** Per dispatcher, transient. No node handles, OCR text, labels or package names retained. */
internal class VerificationMemory {
    private data class Key(val kind: SemanticPage.Kind, val structure: Int, val locale: String, val rotation: Int)
    private data class Sample(var latency: Long, var verifiedRule: String? = null)
    private val recent = linkedMapOf<Key, Sample>()
    private fun key(page: SemanticPage, p: ObservedSnapshot) =
        Key(page.kind, p.structural, java.util.Locale.getDefault().toLanguageTag(), p.rotationAfter)
    fun limit(page: SemanticPage, p: ObservedSnapshot): Long =
        (650L + 2 * (recent[key(page,p)]?.latency ?: 175L)).coerceIn(750,1500)
    fun known(page: SemanticPage, p: ObservedSnapshot, rule: String) =
        recent[key(page,p)]?.verifiedRule == rule
    fun record(page: SemanticPage, p: ObservedSnapshot, elapsed: Long, rule: String?) {
        if (!page.staticPanel) return
        val key = key(page,p)
        if (recent.size >= 32 && key !in recent) recent.remove(recent.keys.first())
        val sample = recent.getOrPut(key) { Sample(elapsed) }
        sample.latency = (sample.latency * 3 + elapsed) / 4
        if (rule != null) sample.verifiedRule = rule
    }
    fun clear() = recent.clear()
}
