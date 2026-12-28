package gg.ogzkl.musehand.core.command

/** A single implicit icon scan, never a JPEG, OCR result, input handle or stability probe. */
internal class IconSample private constructor(
    private val state: VisualFrame.State,
    private val touch: Long,
    val at: Long,
    private val width: Int,
    private val height: Int,
    private val sourceWidth: Int,
    private val sourceHeight: Int,
    private val icons: List<ScreenItem>,
    private val grid: IntArray?,
    private val reduced: Boolean,
) {
    fun restore(now: Long, current: VisualFrame.State, epoch: Long, request: VisionRequest): Screenshot.Local? {
        if (now - at !in 0..250 || current != state || epoch != touch) return null
        request.width = sourceWidth
        request.height = sourceHeight
        request.icons = icons
        request.grid = grid?.copyOf()
        request.reused = true
        request.reduced = reduced
        return Screenshot.Local(width, height, 0)
    }

    companion object {
        fun eligible(s: ScreenSnapshot) = !s.keyboardVisible && !s.incomplete && !s.protectedContent &&
            !s.visualFallbackSuggested && !s.isLoading() && !ScreenSafety.privateWindow(s.visiblePackages, s.packageName) &&
            !ScreenSafety.risky(s.items) && s.items.none { it.editable || it.dialogPart != null || it.app != s.packageName } &&
            PageDynamics.classify(s) in setOf(PageDynamics.SETTINGS, PageDynamics.OTHER)

        fun save(state: VisualFrame.State, epoch: Long, at: Long, shot: Screenshot.Local, v: VisionRequest) =
            IconSample(state, epoch, at, shot.width, shot.height, v.width, v.height,
                v.icons.map { it.copy(ref = null) }, v.grid?.copyOf(), v.reduced)
    }
}
