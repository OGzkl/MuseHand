package gg.ogzkl.musehand.core.command

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class InputStopped : Exception()

/** One guard for the dispatcher, keyboard fallback methods, list reads and plan steps. */
internal open class CheckedInputs(private val delegate: PhoneActions, private val before: suspend () -> Unit) : PhoneActions by delegate {
    private suspend fun check() {
        currentCoroutineContext().ensureActive()
        before()
    }
    override suspend fun tap(x: Double, y: Double, kind: TapKind, target: ScreenItem?): String? {
        check()
        return delegate.tap(x, y, kind, target)
    }
    private suspend fun gesture(direction: String, action: suspend () -> Boolean): Boolean {
        val advice = taskAdvice
        val policy = advice?.swipePolicy()
        val stop = when {
            policy?.intent == SwipeIntent.FORBIDDEN -> "swipe_forbidden"
            policy?.pendingPage == true -> "page_progress_unverified"
            policy?.remainingCount == 0 -> "requested_count_reached"
            policy?.requestedCount != null && policy.nextDirection()?.let { it != direction } == true -> "sequence_mismatch"
            else -> null
        }
        if (stop != null) {
            advice?.recordSwipeStop(stop, diagnostics)
            return false
        }
        check()
        diagnostics?.mark("swipe_attempted", true)
        diagnostics?.gesture(direction, null)
        val ok = action()
        diagnostics?.gesture(direction, ok)
        if (advice === taskAdvice) advice?.recordGesture(direction, ok, diagnostics)
        return ok
    }
    override suspend fun swipe(fromX: Double, fromY: Double, toX: Double, toY: Double, durationMs: Long, fling: Boolean): Boolean {
        val dx = toX - fromX
        val dy = toY - fromY
        val direction = if (kotlin.math.abs(dy) > kotlin.math.abs(dx)) {
            if (dy < 0) "down" else "up"
        } else if (dx < 0) "left" else "right"
        return gesture(direction) { delegate.swipe(fromX, fromY, toX, toY, durationMs, fling) }
    }
    override suspend fun global(action: GlobalAction): Boolean {
        check()
        return delegate.global(action)
    }
    override suspend fun moveList(pkg: String, window: Int, path: String, touch: Long, down: Boolean, amount: Float): Boolean {
        return gesture(if (down) "down" else "up") { delegate.moveList(pkg,window,path,touch,down,amount) }
    }
    override suspend fun scrollList(window: Int, path: String, touch: Long): Boolean {
        return gesture("down") { delegate.scrollList(window, path, touch) }
    }
    override suspend fun scroll(forward: Boolean): Boolean {
        return gesture(if (forward) "down" else "up") { delegate.scroll(forward) }
    }
    override suspend fun openRoute(route: DirectRoute, uri: String): Boolean {
        check()
        return delegate.openRoute(route, uri)
    }
    override suspend fun openPage(page: SystemPage): Boolean {
        check()
        return delegate.openPage(page)
    }
    override suspend fun launch(app: LauncherApp): Boolean {
        check()
        return delegate.launch(app)
    }
    override suspend fun requestFocus(item: ScreenItem): Boolean {
        check()
        return delegate.requestFocus(item)
    }
    override suspend fun setText(field: TextField, value: String, caret: Int): Boolean {
        check()
        return delegate.setText(field, value, caret)
    }
    override suspend fun paste(field: TextField, text: String, replaceAll: Boolean): Boolean {
        check()
        return delegate.paste(field, text, replaceAll)
    }
    override suspend fun imeCommit(field: TextField, text: String, replaceAll: Boolean): Boolean {
        check()
        return delegate.imeCommit(field, text, replaceAll)
    }
    override suspend fun enter(field: TextField): String? {
        check()
        return delegate.enter(field)
    }
    override suspend fun key(action: KeyAction, field: TextField?): String? {
        check()
        return delegate.key(action, field)
    }
}
