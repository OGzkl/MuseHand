package gg.ogzkl.musehand.core.command

/** One short-lived, read-only recovery. Never retain a live node or the original text. */
internal class PendingWrite {
    private data class Evidence(
        val token: String, val pkg: String, val window: Int, val identity: String, val title: Boolean,
        val touch: Long, val input: Long, val rotation: Int, val at: Long, val digest: ByteArray
    )
    private val pending = LinkedHashMap<String, Evidence>(8)
    private fun digest(value: String) = java.security.MessageDigest.getInstance("SHA-256")
        .digest(WriteProof.canonical(value).toByteArray())
    private fun identity(n: ScreenItem) = n.nodeIdentity?.takeIf { it.isNotBlank() }?.let { "node/$it" }
        ?: n.resourceId?.takeIf { it.isNotBlank() && FormFields.identify(n) != null }?.let {
            "resource/$it/${FormFields.identify(n)}/${n.left}/${n.top}/${n.right}/${n.bottom}"
        }
    @Synchronized fun clear() { pending.clear() }
    @Synchronized fun pendingCount(): Int = pending.size
    @Synchronized fun register(field: ScreenItem, expected: String, phone: PhoneActions, now: Long, writeId: String? = null) {
        val identity = identity(field) ?: return
        val pkg = field.app ?: return
        if (field.password || !field.editable || field.windowId != phone.windowId() || expected.isEmpty()) return
        val token = writeId?.takeIf { it.isNotBlank() } ?: java.util.UUID.randomUUID().toString()
        pending.entries.removeIf { it.value.identity == identity }
        while (pending.size >= 4) pending.remove(pending.keys.first())
        pending[token] = Evidence(token, pkg, phone.windowId(), identity, FormFields.identify(field) == "note title",
            phone.touchEpoch(), phone.inputEpoch(), phone.rotation(), now, digest(expected))
        phone.diagnostics?.mark("pending_write_id", token)
    }
    suspend fun verify(s: ScreenSnapshot, phone: PhoneActions, now: Long, advice: TaskAdvice) {
        val snapshot = synchronized(this) { pending.values.toList() }
        if (snapshot.isEmpty()) return
        val current = phone.focusedField()
        for (p in snapshot) {
            fun valid() = phone.windowId() == p.window && phone.activePackage() == p.pkg &&
                p.touch == phone.touchEpoch() && phone.rotation() == p.rotation &&
                phone.inputEpoch() >= p.input
            if (now - p.at !in 0..15000 || s.packageName != p.pkg || !valid() || !FormFields.safe(s)) {
                synchronized(this) { pending.remove(p.token) }
                continue
            }
            val node = FormFields.fields(s, p.window).singleOrNull { identity(it) == p.identity } ?: continue
            val matchedText = when {
                node.focused && current != null && !current.password && phone.matchesFocus(node, current) &&
                    digest(current.text).contentEquals(p.digest) -> current.text
                !node.hint && !node.password && !node.textClipped && digest(node.text).contentEquals(p.digest) -> node.text
                else -> null
            } ?: continue
            if (!valid()) continue
            val removed = synchronized(this) { pending.remove(p.token) != null }
            if (!removed) continue
            phone.diagnostics?.mark("resolved_write_id", p.token)
            if (NotePersistence().isNoteApp(p.pkg)) advice.note(p.pkg, matchedText, phone.diagnostics, now, p.title)
        }
    }
}
