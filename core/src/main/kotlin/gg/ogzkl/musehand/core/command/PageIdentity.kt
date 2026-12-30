package gg.ogzkl.musehand.core.command

/** Snapshot-local. Mix actual character sequences rather than 32-bit string hashes. */
internal class PageIdentity(s: ScreenSnapshot) {
    val interaction: Long
    val safety: Long
    init {
        val controls = Accumulator()
        val guard = Accumulator()
        guard.add(s.packageName)
        guard.add(s.activeWindow ?: -1)
        guard.add(s.incomplete)
        guard.add(s.protectedContent)
        for (n in s.items) {
            controls.add(n.resourceId)
            controls.add(n.within)
            controls.add(n.role)
            controls.add(n.listKey)
            controls.add(n.enabled)
            controls.add(n.editable)
            controls.add(n.clickable)
            controls.add(n.scrollable)
            controls.add(n.hint)
            controls.add(n.listColumn ?: -1)
            if (n.clickable || n.editable) {
                controls.add(n.description)
                controls.add(n.placeholder)
            }
            guard.add(n.app)
            guard.add(n.windowId ?: -1)
            guard.add(n.password)
            guard.add(n.guardedClick)
            guard.add(n.dialogPart)
        }
        interaction = controls.value
        safety = guard.value
    }

    private class Accumulator {
        var value = 1125899906842597L
        fun add(x: Int) { value = (value xor x.toLong()) * 1099511628211L }
        fun add(x: Boolean) = add(if (x) 1 else 0)
        fun add(x: String?) {
            add(x?.length ?: -1)
            if (x != null) for (ch in x) add(ch.code)
        }
    }
}

internal fun ScreenSnapshot.dynamicSurface() = visualFallbackSuggested ||
    items.any { it.role in setOf("SurfaceView","TextureView","VideoView","Canvas") }
