// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.command.ActionResults.Companion.fail
import gg.ogzkl.musehand.core.link.LinkResult
import gg.ogzkl.musehand.core.plan.RunReport
import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive

/** `phone.tap`, `phone.key`, `phone.swipe`, `phone.back`, `phone.home` and `phone.open` (DESIGN.md 6.2). */
internal class ActionCommands(
    private val phone: PhoneActions,
    private val clock: Clock,
    private val results: ActionResults,
    private val owner: () -> OwnerPolicy,
    private val frames: VisualFrame,
    private val prepared: ((ScreenSnapshot, List<ScreenItem>, String) -> List<ScreenItem>?)? = null,
) {
    /** With [focus], only taps and waits for quiet: `phone.type` reads the field next. */
    private val tabHistory = TabHistory()

    suspend fun tap(p: Params, focus: Boolean = false, search: (suspend (ScreenSnapshot,ScreenItem)->JsonObject)?=null, onTarget: (ScreenItem) -> Unit = {}): JsonObject {
        val preT0 = clock.nowMs()
        val original = if (!focus && p.has("label")) ReadStamp.of(phone) else null
        val snap = results.readable() ?: return fail("could not read screen for label")
        phone.diagnostics?.mark("pre_action_read_ms", (clock.nowMs()-preT0).coerceAtLeast(0L))
        if (snap.incomplete || snap.protectedContent) return fail("incomplete or protected screen")
        val filtered = TargetFilter.used(p)
        if (!TargetFilter.valid(p) || (filtered && listOf("x", "y", "frame_id", "image_x", "image_y").any(p::has)))
            return fail("invalid target filter")
        if (p.has("label") && p.label() == null) return fail("invalid label")
        val window = phone.windowId()
        val event = phone.lastEventMs()
        val rotation = phone.rotation()
        val simpleRef = !focus && listOf("double", "long_press_ms", "desired_checked", "dismiss_popup").none(p::has)
        val beforeFocus = if (focus) phone.focusedField() else null
        val referenced = if (p.has("ref")) {
            if (!p.has("observation_id") || filtered || listOf("x", "y", "label", "resource_id", "index",
                    "frame_id", "image_x", "image_y", "handle").any(p::has)) return fail("ref requires only observation_id")
            frames.resolve(p.string("ref"), snap, simpleRef, simpleRef || focus,beforeFocus) ?: run { if(focus) phone.taskAdvice?.retrySearch(); return fail("stale or invalid ref") }
        } else null
        val bound = p.has("observation_id")
        val center=if(bound && simpleRef) SearchRegion.coordinates(p,snap,window) else null
        if (bound && !frames.claim(p.string("observation_id"), snap, NavigationRegion.selector(p, focus, filtered)
                ?: referenced?.takeIf { simpleRef && !phone.strictFreshness }?.let { TabStrip.label(snap, it) }, center ?: referenced?.takeIf { simpleRef || focus },beforeFocus)) { if(focus) phone.taskAdvice?.retrySearch(); return fail("stale observation") }
        if (p.has("index") && (!bound || (!filtered && p.label() == null) || p.has("resource_id")))
            return fail("index requires a selector and observation_id")
        if ((p.has("x") || p.has("y")) && p.has("label") && !p.has("resource_id"))
            return fail("ambiguous tap")
        var target: ScreenItem? = null
        val id = p.string("resource_id")?.let {
            if (it.startsWith("id/") && snap.packageName != null) "${snap.packageName}:$it" else it
        }
        if (p.has("resource_id") && id.isNullOrBlank()) return fail("invalid resource")
        val visual = p.has("frame_id") || p.has("image_x") || p.has("image_y")
        val raw: Point = if (referenced != null) {
            if (focus && !referenced.editable) return search?.invoke(snap,referenced) ?: fail("ref is not editable")
            target = referenced
            Point(referenced.centerX, referenced.centerY)
        } else if (p.has("handle")) {
            if (!bound || focus || filtered || visual || id != null || listOf("x", "y", "label", "index").any(p::has))
                return fail("handle requires observation_id and no other selector")
            val hit = snap.evidence(phone.activePackage(),window).singleOrNull {
                !it.password && it.enabled && !it.scrollable && ScreenItems.handle(it) == p.string("handle")
            } ?: return fail("stale or ambiguous handle")
            target = hit
            Point(hit.centerX, hit.centerY)
        } else if (visual) {
            if (focus || listOf("x", "y", "label", "resource_id").any(p::has)) return fail("ambiguous visual tap")
            frames.verifiedPoint(p, snap) ?: return fail("stale or invalid frame; observe again")
        } else if (id != null) {
            val matches = snap.evidence(phone.activePackage(),window).filter {
                !it.password && it.app != null && it.app == snap.packageName && it.resourceId == id &&
                    TargetFilter.matches(it, p, snap.height) &&
                    (p.label() == null || it.text == p.label())
            }
            if (matches.size > 1) return TargetFilter.ambiguous(matches, snap, frames)
            val hit = matches.singleOrNull() ?: return fail("missing or ambiguous resource")
            if (phone.activePackage() != hit.app || owner().paused || owner().blocksAny(phone.visiblePackages()))
                return fail(BLOCKED)
            target = hit
            Point(hit.centerX, hit.centerY)
        } else if (filtered || p.label() != null) {
            val candidates = (if (p.has("index")) snap.items else snap.evidence(phone.activePackage(),window)).filter { !it.password && TargetFilter.matches(it, p, snap.height) }
            val exact = p.label()?.let { prepared?.invoke(snap,candidates,it) ?: ScreenText.exactMatches(candidates, listOf(it)) } ?: candidates
            val found = if (exact.isEmpty() && simpleRef && !filtered && !phone.strictFreshness) SearchRegion.fallback(p,snap,window) else exact
            if (found.isEmpty()) return results.missingLabel(snap, original, preT0, p.label(), candidates, !filtered && simpleRef)
            if (found.size > 1 && !p.has("index")) return TargetFilter.ambiguous(found, snap, frames)
            val index = if (p.has("index")) p.int("index")?.takeIf { it.toDouble() == p.number("index") }
                ?: return fail("invalid index") else 0
            val hit = found.getOrNull(index) ?: return fail("invalid index")
            target = hit
            Point(hit.centerX, hit.centerY)
        } else {
            val x = p.number("x")
            val y = p.number("y")
            if (x == null || y == null) return fail("phone.tap requires x and y, or label")
            if (!bound) return fail("dp coordinates require observation_id")
            if (center!=null && phone.diagnostics?.snapshot()?.get("search_rematch")=="true") target=center
            Point(x, y)
        }
        if (!raw.x.isFinite() || !raw.y.isFinite()) return fail("invalid coordinates")
        if (raw.x < 0 || raw.y < 0 || raw.x >= snap.width || raw.y >= snap.height) return fail("outside display")
        val goal = raw
        if (target != null && !TargetResolver.isTargetValid(target, snap, phone.activePackage(), window, allowPassword = true))
            return fail("inactive target")
        val control = if (p.has("desired_checked") || p.has("dismiss_popup")) {
            if (!bound || focus || target?.windowId != window || event != phone.lastEventMs())
                return fail("fresh control observation required")
            ControlGoal.resolve(p,snap,target) ?: return fail("unsupported or ambiguous control")
        } else null
        val assertion = if (control == null) Expectation.from(p)
            else (Expectation.from(p) ?: Expectation()).copy(control=control)
        if (control?.desired != null && control.matches(snap))
            return results.finish(clock.nowMs(),results.signatureOf(snap),
                mapOf("already_satisfied" to JsonPrimitive(true)),expect=assertion)
        val longMs = p.int("long_press_ms")
        val kind = when {
            longMs != null && longMs >= 100 -> TapKind.Long(longMs.coerceAtMost(2000))
            p.flag("double") == true -> TapKind.Double
            else -> TapKind.Single
        }
        val fixedMs = p.number("wait_s")?.coerceIn(0.1, 5.0)?.let { (it * 1000).toLong() }
        val before = results.signatureOf(snap)
        val start = clock.nowMs()
        if (window < 0 || window != phone.windowId() || (phone.strictFreshness && event != phone.lastEventMs()) ||
            rotation != phone.rotation() || snap.packageName != phone.activePackage() ||
            owner().paused || owner().blocksAny(phone.visiblePackages())) return fail("screen changed before tap")
        val beforeInputEpoch = if (focus) phone.inputEpoch() else 0L
        if (focus && referenced != null) { onTarget(referenced); if (SearchRegion.focused(referenced,snap,phone,beforeFocus)) return LinkResult.ok(JsonObject(emptyMap())) }
        if (!focus) (SubmitGuard.checkTap(phone, snap, target, listOfNotNull(p.label()), snap.packageName) as? SubmitVerdict.Blocked)?.let {
            SubmitGuard.recordBlocked(phone, it)
            return results.finish(start, before, SubmitGuard.blockedFields(it), error = SubmitGuard.blockedError(it))
        }
        val via = phone.tap(goal.x, goal.y, kind, if (control==null) target else control.item.copy(guardedClick=true)) ?: return fail("tap failed: the touch could not be delivered")
        val fields = mapOf(
            "tapped_x" to JsonPrimitive(goal.x.roundToInt()),
            "tapped_y" to JsonPrimitive(goal.y.roundToInt()),
            "confirmed_pointer" to JsonPrimitive(true),
            "width" to JsonPrimitive(snap.width.roundToInt()),
            "height" to JsonPrimitive(snap.height.roundToInt()),
            "via" to JsonPrimitive(via))
        if (focus) {
            val limit = if (beforeFocus == null) FOCUS_TAP_WAIT_MS else minOf(phone.speed.quietMs, FOCUS_SWITCH_WAIT_MS)
            TargetResolver.awaitFocusArrival(phone, clock, beforeFocus, beforeInputEpoch, limit)
            if (referenced != null && !referenced.focused && !phone.keyboardSuppressed &&
                phone.focusedField()?.let { !it.password && phone.matchesFocus(referenced, it) } != true)
                Settle.waitForQuiet(phone, clock, start)
            return LinkResult.ok(JsonObject(fields))
        }
        val callback = if (kind == TapKind.Single && control == null)
            tabHistory.track(snap, goal, window, start, phone) else null
        return results.finish(start, before, fields, fixedMs, expect = assertion, target = target, onNavigation = callback)
    }
    suspend fun key(p: Params): JsonObject {
        val name = p.string("key")?.trim()?.ifEmpty { null }
            ?: return fail("phone.key requires a valid key name (e.g. enter, backspace, back, ctrl+v)")
        val action = KeyMap.resolve(name) ?: return fail(KeyMap.unsupportedMessage(name))
        val before = results.signature()
        val start = clock.nowMs()
        val via = when (action) {
            is KeyAction.Global -> if (phone.global(action.action)) "global_action" else null
            KeyAction.Enter -> phone.focusedField()?.let { field ->
                (SubmitGuard.checkEnter(phone, field, null) as? SubmitVerdict.Blocked)?.let {
                    SubmitGuard.recordBlocked(phone, it); return results.finish(start, before, SubmitGuard.blockedFields(it, name), error = SubmitGuard.blockedError(it))
                }
                phone.enter(field)
            }
            else -> phone.key(action, phone.focusedField())
        } ?: return fail("key failed: $name is not available on this screen (is a text field focused?)")
        return results.finish(start, before, mapOf("key" to JsonPrimitive(name), "via" to JsonPrimitive(via)), expect = Expectation.from(p))
    }

    suspend fun swipe(p: Params): JsonObject {
        val size = phone.displaySizeDp()
        val stroke = p.string("direction")?.let { dir ->
            SwipeGeometry.direction(dir, size.x, size.y) ?: return fail("unknown direction: $dir (use down, up, left, right)")
        } ?: run {
            val fx = p.number("from_x"); val fy = p.number("from_y"); val tx = p.number("to_x"); val ty = p.number("to_y")
            if (fx == null || fy == null || tx == null || ty == null) return fail("phone.swipe requires direction or from_x/from_y/to_x/to_y")
            SwipeGeometry.clamp(Point(fx, fy), size.x, size.y) to SwipeGeometry.clamp(Point(tx, ty), size.x, size.y)
        }
        val before = results.signatureWithAnchors()
        val start = clock.nowMs()
        val (from, to) = stroke
        val duration=if (!p.has("duration_ms")) SwipeGeometry.durationMs(p.int("speed"), phone.speed) else
            p.int("duration_ms")?.takeIf { it in 90..1500 && it.toDouble()==p.number("duration_ms") }?.toLong()
                ?: return fail("invalid duration_ms")
        phone.diagnostics?.mark("gesture_ms",duration)
        if (!phone.swipe(from.x, from.y, to.x, to.y, duration, p.flag("fling") == true)) return fail("swipe failed: the gesture could not be delivered")
        return results.finish(start, before, expect = Expectation.from(p), scrollDirection = p.string("direction") ?: if (kotlin.math.abs(from.y-to.y)>kotlin.math.abs(from.x-to.x)) { if (from.y>to.y) "down" else "up" } else "horizontal")
    }

    suspend fun back(p: Params = Params(JsonObject(emptyMap()))): JsonObject {
        val before = results.signature(); val start = clock.nowMs()
        if (!phone.global(GlobalAction.BACK)) return fail("back failed: Android refused the Back action")
        return results.finish(start, before, expect = Expectation.from(p))
    }

    suspend fun home(): JsonObject {
        val before = results.signature()
        val start = clock.nowMs()
        val pressed = phone.global(GlobalAction.HOME)
        val reached = pressed && (waitUntil(HOME_WAIT_MS) { phone.activePackage() in phone.homePackages() } ||
            (phone.activePackage()?.let { it != before?.state?.pkg } == true && run { phone.invalidateHomeCache(); phone.activePackage() in phone.homePackages() }))
        val report = if (reached) {
            RunReport(RunReport.Outcome.VERIFIED, RunReport.Reason.OK)
        } else {
            RunReport(RunReport.Outcome.NOT_VERIFIED, if (pressed) RunReport.Reason.HOME_NOT_REACHED else RunReport.Reason.INPUT_FAILED, 0)
        }
        val fields = mapOf("outcome" to JsonPrimitive(report.outcome.wire), "reason" to JsonPrimitive(report.reason.wire))
        return results.finish(start, before, fields, verified = reached, error = report.failureText(1))
    }

    private val routes = RouteMemory()

    private suspend fun direct(p: Params): JsonObject {
        val uri = p.string("uri") ?: return fail("invalid uri")
        val route = DirectRoute.find(p.string("package"), uri) ?: return fail("route not allowed")
        if (p.has("page") || p.has("name") && p.string("name") != route.pkg)
            return fail("conflicting route selectors")
        if (route.pkg in owner().blockedPackages) return fail(BLOCKED)
        val remembered = routes.recent(route, clock.nowMs())
        suspend fun installed() = phone.launcherApps().firstOrNull { it.packageName == route.pkg }
        // A remembered direct path skips launcher enumeration, never Android's package/export check.
        val app = if (remembered == true) null else installed() ?: return fail("target app not installed")
        val before = results.signature()
        val start = clock.nowMs()
        if (route.pkg in owner().blockedPackages) return fail(BLOCKED)
        val direct = remembered != false && phone.openRoute(route, uri)
        if (!direct) {
            val fallback = app ?: installed() ?: return fail("target app not installed")
            if (route.pkg in owner().blockedPackages || !phone.launch(fallback))
                return fail("route unavailable and launcher failed")
        }
        if (!waitUntil(OPEN_WAIT_MS) { phone.activePackage() == route.pkg })
            return fail("target app not in foreground; observe before retrying")
        if (remembered != false) routes.remember(route, direct, clock.nowMs())
        val fields = mapOf(
            "package" to JsonPrimitive(route.pkg),
            "via" to JsonPrimitive(if (direct) "deep_link" else "launcher_fallback"),
            "route_reused" to JsonPrimitive(remembered != null),
            "outcome" to JsonPrimitive("foreground_only"),
            "next" to JsonPrimitive(if (direct) "verify_destination" else "navigate_from_current_screen"),
        )
        return results.finish(start, before, fields, expect = Expectation.from(p))
    }

    suspend fun open(p: Params): JsonObject {
        if (p.has("uri") || p.has("package")) return direct(p)
        val rawPage = p.string("page")?.trim()?.ifEmpty { null }
        if (p.has("page") && rawPage == null) return fail("invalid system page")
        val explicitPage = if (rawPage != null) SystemPage.parse(rawPage) ?: return fail("unknown system page: $rawPage") else null
        val name = p.string("name")?.trim()?.ifEmpty { null }
        val systemPage = explicitPage ?: PageIntentResolver.resolve(name)
        val leaf=if (explicitPage==null && PageIntentResolver.parentOf(name)!=null) name else null
        val d=phone.diagnostics
        d?.mark("open_route",when { explicitPage!=null -> "page"; leaf!=null -> "parent"; systemPage!=null -> "alias"; else -> "launcher" })
        if (systemPage != null) {
            if (systemPage.pkg in owner().blockedPackages) return fail(BLOCKED)
            val before = results.signature()
            val start = clock.nowMs()
            if (phone.openPage(systemPage) && waitUntil(OPEN_WAIT_MS) {
                    val active=phone.activePackage()
                    active !in owner().blockedPackages && !owner().blocksAny(phone.visiblePackages()) &&
                        phone.trustedDestination(systemPage,active)
                }) {
                d?.mark("foreground_ms",clock.nowMs()-start)
                val fields = mapOf<String, JsonElement>(
                    "opened" to JsonPrimitive(systemPage.wire),
                    "package" to JsonPrimitive(systemPage.pkg),
                    "page" to JsonPrimitive(systemPage.wire),
                    "via" to JsonPrimitive("system_intent"),
                    "outcome" to JsonPrimitive("verified"),
                    "reason" to JsonPrimitive("ok"),
                )
                return results.finish(start, before, if (leaf==null) fields else fields + ("target_label" to JsonPrimitive(leaf)), verified = true, expect = Expectation.from(p))
            }
            d?.mark("open_stage","unresolved_or_timeout")
            return fail("could not open ${systemPage.wire}: appNotOpened")
        }
        if (name == null) return fail("phone.open requires app name")
        val homeRow=PageIntentResolver.homepageRow(name)
        val lookup=clock.nowMs()
        val apps=phone.launcherApps()
        d?.mark("launcher_lookup_ms",clock.nowMs()-lookup)
        val direct = AppMatcher.match(apps, if(homeRow) "com.android.settings" else name)
        val alias = if (direct is AppMatcher.Result.NotFound && name == "红果漫剧") apps.singleOrNull { it.label == "红果免费漫剧" } else null
        if (alias != null) d?.mark("open_alias", true)
        val app = alias ?: when (val match = direct) {
            is AppMatcher.Result.Found -> match.app
            is AppMatcher.Result.NotFound -> return fail(notFound(name, match.closest))
        }
        if (app.packageName in owner().blockedPackages) return fail(BLOCKED)
        val before = results.signature()
        val start = clock.nowMs()
        val launch = verifyLaunch(phone, clock, results, owner, app, name, start) { waitUntil(OPEN_WAIT_MS) { phone.activePackage() == app.packageName } }
        launch.error?.let { return it }
        val fields = mapOf<String, JsonElement>("opened" to JsonPrimitive(app.label), "package" to JsonPrimitive(app.packageName),
            "outcome" to JsonPrimitive("verified"), "reason" to JsonPrimitive("ok"))
        if (phone.activePackage() != app.packageName) return fail("foreground changed after launch")
        val output = if (!homeRow) fields else fields + mapOf("outcome" to JsonPrimitive("foreground_only"),
            "target_label" to JsonPrimitive(name), "next" to JsonPrimitive("find_settings_row"))
        return results.finish(start, before, output, verified = true, expect = Expectation.from(p),
            deferPackage = app.packageName.takeUnless { homeRow }, initialSnap = launch.usableSnap, initialEventAt = launch.eventAt)
    }

    private suspend fun waitUntil(ms: Long, test: suspend () -> Boolean): Boolean {
        val until = clock.nowMs() + ms
        while (true) {
            val seen = phone.lastEventMs()
            if (test()) return true
            val left = until - clock.nowMs()
            if (left <= 0) return false
            phone.awaitChange(clock, seen, minOf(POLL_MS, left))
        }
    }

    companion object {
        const val BLOCKED = "blocked by the owner's settings"
        const val HOME_WAIT_MS = 3_000L
        const val FOCUS_TAP_WAIT_MS = 500L
        const val FOCUS_SWITCH_WAIT_MS = 250L
        /** An app's first window can take several seconds on a cold start of a slow phone. */
        const val OPEN_WAIT_MS = 8_000L
        const val POLL_MS = 100L

        fun notFound(name: String, closest: List<String>) = openFailure(name, closest)

        fun isOk(result: JsonObject) = result["ok"]?.jsonPrimitive?.boolean == true
    }
}
