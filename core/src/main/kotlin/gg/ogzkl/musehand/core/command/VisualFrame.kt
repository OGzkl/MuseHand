package gg.ogzkl.musehand.core.command

import java.util.UUID
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/** All encoding passes must use the same captured bitmap. */
class ShotRequest(val quality: Double, val budget: Int, val vision: VisionRequest? = null,
    val crop: String? = null, val marks: List<ScreenItem> = emptyList(), val viewportDp: Point? = null,
    val valid: () -> Boolean) {
    var watchSurface = false
    var surfaceGrid: IntArray? = null
    var encodeMs = 0L
    var cropDp: ScreenItem? = null
    var reduceResolution = false
    fun fit(captures: Int = 1, encode: (Int, Double) -> Screenshot): Screenshot {
        val midQuality = minOf(quality, .50)
        val lowQuality = minOf(quality, .35)
        val passes = buildList {
            val initialSide = if (reduceResolution) ScreenCommands.FALLBACK_SIDE else ScreenCommands.CAPTURE_SIDE
            add(initialSide to quality)
            if (midQuality != quality) add(initialSide to midQuality)
            add(ScreenCommands.FALLBACK_SIDE to lowQuality)
            add(ScreenCommands.COMPACT_SIDE to lowQuality)
        }.distinct()
        for ((index, pass) in passes.withIndex()) {
            if (!valid()) return Screenshot.Unavailable("screen_changed")
            val image = encode(pass.first, pass.second)
            if (image !is Screenshot.Jpeg) return image
            if (image.bytes.size <= budget)
                return Screenshot.Jpeg(image.bytes, image.width, image.height, index + 1, captures)
        }
        return Screenshot.Unavailable("exceeded_256kb_budget")
    }

    companion object {
        const val CAPTURE_SIDE = ScreenCommands.CAPTURE_SIDE
        const val TARGET_SHORT_SIDE = ScreenCommands.TARGET_SHORT_SIDE
        const val SCREEN_QUALITY = ScreenCommands.SCREEN_QUALITY
    }
}

/** Published JPEG coordinates refer to the full upright display as observed at capture time. */
internal class VisualFrame(private val phone: PhoneActions, private val clock: Clock,
    private val gate: CommandGate, private val owner: () -> OwnerPolicy) {
    data class State(val pkg: String, val window: Int, val rotation: Int, val width: Double, val height: Double,
        val tree: Int, val structural: Int, val keyboard: Boolean, val visible: Set<String>, val generation: Long, val event: Long) {
        fun sameStructure(other: State?): Boolean = other != null &&
            pkg == other.pkg && window == other.window && rotation == other.rotation &&
            width == other.width && height == other.height && structural == other.structural &&
            keyboard == other.keyboard && visible == other.visible && generation == other.generation
    }
    private data class Frame(val id: String, val state: State, val at: Long, val width: Int, val height: Int, val crop: ScreenItem?,
        val grid:IntArray?, val touch:Long, val items:List<ScreenItem>)
    private var current: Frame? = null

    private data class Observation(
        val id: String,
        val state: State,
        val at: Long,
        val items: List<ScreenItem>,
        val anchors: List<Movement.Anchor>,
        val touch: Long,
        val fallback: Boolean,
        val editorIndex:Int,
        var refs: Map<String, Int> = emptyMap(),
    )
    private var observation: Observation? = null
    private var lastSignature: Pair<State, List<Movement.Anchor>>? = null

    fun key(s: State?): String =
        s?.let { "${it.pkg}/${it.window}/${it.rotation}/${it.width}/${it.height}/${it.generation}/${it.visible.sorted()}" }.orEmpty()

    fun observe(snap: ScreenSnapshot): String? {
        val state = state(snap) ?: return null
        val id = UUID.randomUUID().toString()
        val anchors = Movement.anchors(snap)
        observation = Observation(id, state, clock.nowMs(), snap.items.map { it.copy(ref = null) }, anchors, phone.touchEpoch(), snap.visualFallbackSuggested,
            snap.items.indexOfFirst { it.editable && it.focused && it.ref!=null })
        lastSignature = state to anchors
        return id
    }
    fun attachFocus(snap: ScreenSnapshot, out: MutableMap<String, JsonElement>) {
        val index = snap.items.indexOfFirst { it.editable && it.focused && !it.password }
        if (index < 0 || snap.protectedContent) return
        val item = snap.items[index]
        out["is_hint_only"] = JsonPrimitive(item.hint)
        out["focused"] = JsonPrimitive(true)
        val obs = observation ?: return
        if (out["observation_id"] != JsonPrimitive(obs.id) || !item.enabled || item.scrollable ||
            item.app != null && item.app != snap.packageName) return
        val ref = if ("screen_dsl" in out) obs.refs.entries.firstOrNull { it.value == index }?.key ?: return
            else "@${index + 1}".also { obs.refs = mapOf(it to index) }
        out["focused_ref"] = JsonPrimitive(ref)
    }

    fun hasFreshImage(): Boolean = current?.let { clock.nowMs() - it.at in 0L..10000L && valid(it.state) } == true

    fun bind(refs: Map<String, Int>) { observation?.refs = refs }

    fun resolve(ref: String?, snap: ScreenSnapshot, allowTab: Boolean = false, search:Boolean=false, typing:TextField?=null): ScreenItem? {
        fun reject(reason:String):ScreenItem? { phone.diagnostics?.mark("stale_reason",reason); return null }
        val old = observation ?: return reject("ref_consumed")
        val i = old.refs[ref] ?: return reject("unknown_ref")
        if (allowTab && !phone.strictFreshness && !old.fallback && old.touch == phone.touchEpoch()) {
            val target = old.items.getOrNull(i)
            val previous = snap.copy(items = old.items)
            val label = target?.let { TabStrip.label(previous, it) }
            if (target != null && label != null) {
                val band = NavigationRegion.region(snap, old.state.window, label)
                if (band != null && band == NavigationRegion.region(previous, old.state.window, label))
                    snap.items.singleOrNull { it.copy(ref = null) == target }?.let { return it }
            }
        }
        if(search && !phone.strictFreshness && !old.fallback && old.touch==phone.touchEpoch()) {
            if(typing!=null && i==old.editorIndex && clock.nowMs()-old.at in 0..5000L && phone.taskAdvice?.canPrepareSearch()==true) {
                rebound(old,snap,typing)?.let { return it }
            }
            val entry=SearchRegion.entry(snap,old.state.window)
            if(entry!=null && old.items.getOrNull(i)!=null && old.items[i]==SearchRegion.entry(snap.copy(items=old.items),old.state.window) &&
                SearchRegion.rematch(snap.copy(items=old.items),snap,old.state.window,entry)) return entry
        }
        if (i !in snap.items.indices || i !in old.items.indices) return reject("ref_index")
        if (phone.strictFreshness) {
            if (old.items != snap.items.map { it.copy(ref = null) }) return reject("ref_strict")
        } else {
            // Tolerate unrelated ticking clocks/counters via structural folding while requiring exact target identity.
            if (!sameStructuralItems(old.items, snap.items)) return reject("ref_structure")
            if (old.items[i] != snap.items[i].copy(ref = null)) return reject("ref_target")
        }
        return snap.items[i]
    }

    private fun rebound(old:Observation,s:ScreenSnapshot,typing:TextField):ScreenItem? {
        val reason=SearchRecovery.check(old.items,old.editorIndex,s,old.state.window,phone,typing)
        phone.diagnostics?.mark("editor_check",reason)
        return if(reason=="matched") SearchRegion.entry(s,old.state.window) else null
    }

    fun claim(id: String?, snap: ScreenSnapshot, navigation: String? = null, search:ScreenItem?=null,typing:TextField?=null): Boolean {
        fun reject(reason:String):Boolean { phone.diagnostics?.mark("stale_reason",reason); return false }
        val old = observation ?: return reject("missing_or_consumed")
        clear()
        val age=clock.nowMs()-old.at
        phone.diagnostics?.mark("observation_age_ms",age)
        if (id!=old.id) return reject("id")
        if (age !in 0L..10_000L) return reject("expired")
        val nowState = state(snap) ?: return reject("unavailable")
        val exact = if (phone.strictFreshness) nowState == old.state && snap.items.map { it.copy(ref = null) } == old.items
            else old.state.sameStructure(nowState) && sameStructuralItems(old.items, snap.items)
        if (old.touch!=phone.touchEpoch()) return reject("touch")
        if (exact) return true
        if(typing!=null && search?.editable==true && !phone.strictFreshness && !old.fallback && age<=5000L &&
            phone.taskAdvice?.canPrepareSearch()==true && old.state.copy(tree=nowState.tree,structural=nowState.structural,
                event=nowState.event,keyboard=nowState.keyboard)==nowState && rebound(old,snap,typing)==search && valid(nowState,true)) {
            phone.diagnostics?.mark("editor_rebound",true)
            phone.diagnostics?.mark("keyboard_changed",old.state.keyboard!=nowState.keyboard)
            return true
        }
        if (old.state.copy(tree = nowState.tree, structural = nowState.structural, event = nowState.event) != nowState)
            return reject("window_or_context")
        if (search!=null && !phone.strictFreshness && !old.fallback && age<=5000L &&
            SearchRegion.rematch(snap.copy(items=old.items),snap,nowState.window,search) && valid(nowState,true)) {
            phone.diagnostics?.mark("search_rematch",true)
            return true
        }
        if (navigation == null || old.fallback) return reject("structure_or_content")
        val prior = snap.copy(items = old.items)
        val region = NavigationRegion.region(prior, nowState.window, navigation) ?: return reject("region_ineligible")
        if (region != NavigationRegion.region(snap, nowState.window, navigation) || !valid(nowState, true)) return reject("region_changed")
        phone.diagnostics?.mark("region_revalidated", true)
        return true
    }
    fun clear(keepSignature: Boolean = false) {
        current = null
        observation = null
        if (!keepSignature) lastSignature = null
    }
    fun stillCurrent(snap: ScreenSnapshot?): Boolean {
        val cur = current ?: return false
        val nowState = snap?.let(::state) ?: return false
        return if (phone.strictFreshness) cur.state == nowState else cur.state.sameStructure(nowState)
    }
    fun stillValid(): Boolean = current?.state?.let(::valid) == true
    /** Cached pre-action signature requires zero intervening events so `screen_changed` stays exact. */
    fun cachedSignature(): State? =
        observation?.state?.takeIf { valid(it, strict = true) }
            ?: current?.state?.takeIf { valid(it, strict = true) }
            ?: lastSignature?.first?.takeIf { valid(it, strict = true) }

    fun cachedSignatureWithAnchors(): Pair<State, List<Movement.Anchor>>? =
        observation?.takeIf { valid(it.state, strict = true) }?.let { it.state to it.anchors }
            ?: lastSignature?.takeIf { valid(it.first, strict = true) }

    fun state(s: ScreenSnapshot): State? {
        val pkg = s.packageName ?: return null
        if (s.activeWindow != null && s.activeWindow != phone.windowId()) return null
        if (s.incomplete || s.protectedContent || ScreenItems.protected(s.items) || s.width <= 0 || s.height <= 0) return null
        val state = State(pkg, phone.windowId(), phone.rotation(), s.width, s.height, TreeSignature.of(s),
            TreeSignature.structural(s), s.keyboardVisible, s.visiblePackages.toSet(), gate.generation, phone.lastEventMs())
        return state.takeIf { valid(it) }
    }

    fun valid(s: State, strict: Boolean = phone.strictFreshness): Boolean {
        val policy = owner()
        return !policy.paused && phone.readiness().accessibility && s.generation == gate.generation &&
            s.pkg !in policy.blockedPackages && s.pkg == phone.activePackage() &&
            s.window >= 0 && s.window == phone.windowId() && s.rotation in 0..3 && s.rotation == phone.rotation() &&
            (!strict || s.event == phone.lastEventMs()) && !policy.blocksAny(s.visible) && phone.visiblePackages() == s.visible
    }

    fun publish(s: State, at: Long, shot: Screenshot.Frame, out: MutableMap<String, JsonElement>, crop: ScreenItem? = null,
                grid:IntArray? = null, items:List<ScreenItem> = emptyList()) {
        val frame = Frame(UUID.randomUUID().toString(), s, at, shot.width, shot.height, crop, grid, phone.touchEpoch(), items.map { it.copy(ref=null) })
        if (crop != null) out["crop_dp"] = ScreenItems.entry(crop)
        current = frame
        out["frame_id"] = JsonPrimitive(frame.id)
        out["image_width"] = JsonPrimitive(frame.width)
        out["image_height"] = JsonPrimitive(frame.height)
        out["rotation_quarters"] = JsonPrimitive(s.rotation)
    }

    suspend fun verifiedPoint(p: Params, snap: ScreenSnapshot): Point? {
        val frame = current ?: return null
        val point = consume(p,snap) ?: return null
        val grid = frame.grid ?: return point
        if (grid.size != 384) return null
        val v = VisionRequest(false,null,true,false,emptyList(),Point(snap.width,snap.height),"local_check",true)
        val event = phone.lastEventMs()
        fun fresh() = valid(frame.state) && event == phone.lastEventMs() && frame.touch == phone.touchEpoch()
        val shot = phone.screenshot(ShotRequest(.75,0,v) { fresh() })
        val currentGrid = v.grid
        if (shot !is Screenshot.Frame || !fresh() || currentGrid?.size != 384) return null
        val col = (point.x * 16 / snap.width).toInt()
        val row = (point.y * 24 / snap.height).toInt()
        for (y in maxOf(0,row-1)..minOf(23,row+1)) for (x in maxOf(0,col-1)..minOf(15,col+1)) {
            val i=y*16+x
            if (grid[i]!=currentGrid[i]) {
                phone.diagnostics?.mark("visual_guard","changed")
                return null
            }
        }
        phone.diagnostics?.mark("visual_guard","matched")
        return point
    }

    fun consume(p: Params, snap: ScreenSnapshot): Point? {
        val f = current ?: return null
        if (f.touch != phone.touchEpoch() || f.id != p.string("frame_id")) return null
        clear()
        val nowState = state(snap) ?: return null
        if (f.items.isNotEmpty() && !sameStructuralItems(f.items,snap.items)) return null
        val stateOk = if (phone.strictFreshness || f.crop!=null) nowState == f.state else f.state.sameStructure(nowState)
        if (clock.nowMs() - f.at !in 0L..10_000L || !stateOk) return null
        val x = p.number("image_x") ?: return null
        val y = p.number("image_y") ?: return null
        if (!x.isFinite() || !y.isFinite() || x < 0 || y < 0 || x >= f.width || y >= f.height) return null
        f.crop?.let {
            if (it.left<0 || it.top<0 || it.width<=0 || it.height<=0 || it.right>snap.width ||
                it.bottom>snap.height || !it.width.isFinite() || !it.height.isFinite()) return null
            return Point(it.left + x * it.width / f.width, it.top + y * it.height / f.height)
        }
        return Point(x * snap.width / f.width, y * snap.height / f.height)
    }

    private fun sameStructuralItems(old: List<ScreenItem>, current: List<ScreenItem>): Boolean {
        if (old.size != current.size) return false
        for (i in old.indices) {
            val a = old[i]
            val b = current[i]
            if (a.left != b.left || a.top != b.top || a.right != b.right || a.bottom != b.bottom ||
                a.row != b.row || a.column != b.column || a.windowId != b.windowId || a.app != b.app ||
                a.role != b.role || a.resourceId != b.resourceId || a.within != b.within || a.listKey != b.listKey ||
                a.clickable != b.clickable || a.editable != b.editable || a.enabled != b.enabled ||
                a.guardedClick != b.guardedClick || a.dialogPart != b.dialogPart || a.scrollable != b.scrollable ||
                a.password != b.password || TreeSignature.foldDynamic(a.text) != TreeSignature.foldDynamic(b.text)) {
                return false
            }
        }
        return true
    }
}
