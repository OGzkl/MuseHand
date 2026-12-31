// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0
package gg.ogzkl.musehand.core.command
import gg.ogzkl.musehand.core.command.ActionResults.Companion.fail
import gg.ogzkl.musehand.core.link.LinkResult
import java.util.Base64
import kotlin.math.roundToInt
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
/** `phone.screen`, `camera.capture` and `device.health`. */
internal class ScreenCommands(
    private val phone: PhoneActions,
    private val results: ActionResults,
    private val owner: () -> OwnerPolicy,
    private val museConnected: () -> Boolean,
    private val frames: VisualFrame,
    private val clock: Clock,
    private val history: DeltaHistory = DeltaHistory(clock),
    private val trace: CommandTrace? = null,
    /** Stores a JPEG in the owner's Muse VM; returns its path there, or null. */
    private val upload: suspend (ByteArray) -> String?,
) {
    internal var retryLabelHash: Int? = null
    internal var retryVision = false
    internal var icons: IconSample? = null
    private val tabBudget = TabOcrBudget()
    suspend fun sample(snap: ScreenSnapshot): IntArray? {
        val state = frames.state(snap) ?: return null
        val v = VisionRequest(false, null, true, false, emptyList(), Point(snap.width, snap.height), "wait", highDetail = true)
        val result = phone.screenshot(ShotRequest(SCREEN_QUALITY, 0, v) { frames.valid(state) })
        if (result !is Screenshot.Local || !frames.valid(state)) return null
        return v.grid?.let { g -> IntArray(g.size) { g[it] and 0xf0f0f0 } }
    }
    suspend fun screen(p: Params): JsonObject {
        val first = results.readable()
        val snap = first ?: run {
            // One bounded, read-only recovery during window replacement. Never replay an input.
            val event = phone.lastEventMs()
            phone.awaitChange(clock, event, 90)
            val policy = owner()
            if (policy.paused || !phone.readiness().accessibility || policy.blocksAny(phone.visiblePackages()))
                return fail(ActionCommands.BLOCKED)
            results.readable() ?: return fail("could not read the screen")
        }
        val initial = frames.state(snap)
        if (initial != null) ResultSignals.read(snap)?.let { phone.diagnostics?.mark("result_signal", it) }
        if (initial == null) history.clear()
        val key = frames.key(initial)
        val detailed = p.flag("detailed") == true
        val dsl = p.string("format") == "dsl"
        if (p.has("format") && !dsl && p.string("format") != "json") return fail("invalid format")
        if (dsl && detailed) return fail("use json for detailed")
        if (!dsl) results.clearDsl()
        val compact = dsl || p.flag("compact") == true
        val layout = p.string("layout")
        if (p.has("layout") && layout !in setOf("cards", "chat")) return fail("invalid layout")
        val payload = linkedMapOf<String, JsonElement>(
            "width" to JsonPrimitive(snap.width.roundToInt()),
            "height" to JsonPrimitive(snap.height.roundToInt()),
            "tree_complete" to JsonPrimitive(!snap.incomplete),
        )
        if (owner().guideOnly) payload["guide_only"] = JsonPrimitive(true)
        if (first == null) payload["recovered"] = JsonPrimitive(true)
        fun attachTree() {
            if ("texts" in payload || "screen_dsl" in payload) return
            val t0 = clock.nowMs()
            if (dsl) {
                results.attachDsl(snap, payload, p)
                phone.diagnostics?.mark("serialize_ms", (clock.nowMs() - t0).coerceAtLeast(0L))
                return
            }
            screenRows(snap,compact,detailed,p.string("prefer"),phone.diagnostics,payload)
            phone.diagnostics?.mark("serialize_ms",clock.nowMs()-t0)
        }
        if (layout != null && initial != null) payload["layout"] = VisualEvidence.layout(snap, layout)
        if (compact) {
            payload["compact"] = JsonPrimitive(true)
            snap.packageName?.let { payload["package"] = JsonPrimitive(it) }
        }
        if (snap.isLoading()) payload["page_state"] = JsonPrimitive("loading")
        if (snap.keyboardVisible) payload["keyboard_visible"] = JsonPrimitive(true)
        if (snap.protectedContent) payload["protected_content"] = JsonPrimitive(true)
        val speed = phone.speed
        frames.observe(snap)?.let { payload["observation_id"] = JsonPrimitive(it) }
        val routed = p.flag("auto_route")==true && initial!=null && layout==null &&
            listOf("include_image","upload","vision","ocr","compare_frame_id","ocr_region").none(p::has)
        val route = if (!routed) null else when {
            snap.items.isEmpty() -> "image"
            snap.visualFallbackSuggested -> "ocr"
            snap.items.any { it.clickable && it.text.isBlank() && it.description.isNullOrBlank() &&
                !it.password && !it.editable } -> "icons"
            else -> "tree"
        }
        if (route!=null) payload["route"]=JsonPrimitive(route)
        phone.diagnostics?.mark("observation_source",route ?: if (dsl) "dsl" else "standard")
        val autoVisual = !routed && initial != null && speed == ActionSpeed.BALANCED && layout == null &&
            !compact && !detailed && listOf("ocr", "vision", "compare_frame_id", "include_image", "upload",
                "since_observation_id", "ocr_region").none(p::has)
        val tabRegion = TabStrip.inspect(snap, phone.diagnostics)
        phone.diagnostics?.mark("raw_nodes",snap.items.size)
        val retryOcr = (retryVision || compact && tabRegion != null) && initial != null && !snap.incomplete && !snap.protectedContent &&
            !snap.keyboardVisible && !snap.isLoading() && !ScreenSafety.risky(snap.items) &&
            snap.items.none { it.password || it.isActiveInput() || it.dialogPart != null || ScreenSafety.yellowAction(it) != null } &&
            !ScreenSafety.privateWindow(snap.visiblePackages,snap.packageName) && layout == null && !routed &&
            listOf("ocr","vision","compare_frame_id","upload","include_image","ocr_region","since_observation_id","auto_route").none(p::has) && (retryVision || tabBudget.allow(key,clock.nowMs()))
        if (retryOcr) phone.diagnostics?.mark(if (tabRegion != null) "tab_ocr" else "retry_ocr",true)
        val autoOcr = retryOcr || route=="ocr" || autoVisual && (snap.visualFallbackSuggested || snap.items.isEmpty())
        val unlabeledIcons = snap.items.filter { it.clickable && it.text.isBlank() &&
            it.description.isNullOrBlank() && !it.password && !it.editable }
        val labeledClickable = snap.items.count { it.clickable && (it.text.isNotBlank() || !it.description.isNullOrBlank()) }
        val sparseForIcons = snap.visualFallbackSuggested ||
            (unlabeledIcons.isNotEmpty() && (labeledClickable <= 2 || (unlabeledIcons.size >= 3 && unlabeledIcons.size > labeledClickable)))
        val autoIcons = route=="icons" || autoVisual && sparseForIcons
        val ocr = p.flag("ocr") == true || autoOcr
        if (p.has("ocr_region") && (!ocr || p.string("ocr_region") == null)) return fail("invalid OCR region")
        val inspect = p.flag("vision") == true || p.has("compare_frame_id") || autoIcons
        val adaptive = layout != null || p.flag("ocr") == true || p.flag("vision") == true || p.has("compare_frame_id") || p.has("since_observation_id") || detailed || compact
        val defaultVm = !routed && (p.flag("upload") ?: (!adaptive && speed == ActionSpeed.STABLE))
        val needsVisual = snap.items.isEmpty() || snap.visualFallbackSuggested
        val defaultInline = if (routed) route=="image" else p.flag("include_image") ?: (!adaptive && (speed == ActionSpeed.STABLE ||
            (speed == ActionSpeed.BALANCED && needsVisual && !defaultVm)))
        if (defaultInline) attachTree()
        val (toVm,inline) = Delivery(defaultVm,defaultInline).select(phone.imageDelivery,
            routed || p.has("include_image") || p.has("upload"),Utf8Length.jsonBytes(JsonObject(payload)))
        phone.diagnostics?.mark("image_route",if (toVm && inline) "both" else if (toVm) "vm" else if (inline) "inline" else "none")
        val highDetailVision = p.has("compare_frame_id") || snap.visualFallbackSuggested || retryOcr
        val vision = if (inspect || ocr) VisionRequest(ocr, if (retryOcr && tabRegion != null) tabRegion else if (autoOcr) snap.visualRegion else p.string("ocr_region"), inspect, inline || toVm,
            snap.items.filter { it.app == snap.packageName && it.windowId == initial?.window && it.enabled &&
                it.clickable && it.text.isBlank() && !it.editable && !it.password }.take(16),
            Point(snap.width, snap.height), key, highDetail = highDetailVision) else null
        if (inline || toVm || vision != null) {
            val budget = if (inline) imageBudget(payload,ocr,inspect,unlabeledIcons.size.coerceAtMost(16)) else Int.MAX_VALUE
            val crop = if (p.flag("auto_roi")==true && vision==null && initial!=null && frames.valid(initial))
                results.regions.update(key,snap,clock.nowMs()) else null
            val markTargets = if ((inline || toVm) && crop == null && !snap.protectedContent && (needsVisual || route == "image" || autoIcons))
                unlabeledIcons.filter { it.app == snap.packageName && it.windowId == initial?.window && it.enabled }.take(16)
            else emptyList()
            when (val shot = shot(snap, SCREEN_QUALITY, budget, payload, vision, crop, markTargets, autoVisual && autoIcons && !ocr)) {
                is Screenshot.Frame -> {
                    if (ocr) {
                        val lines = vision?.lines?.let { vision.scaled(it, shot) }
                        vision?.recordOcr(phone.diagnostics)
                        payload["ocr_reused"] = JsonPrimitive(vision?.reused == true)
                        if (lines != null && ScreenSafety.risky(lines)) {
                            frames.clear()
                            history.clear()
                            throw HumanRequired()
                        }
                        if (retryOcr) phone.diagnostics?.mark("ocr_unique", retryLabelHash != null &&
                            lines?.count { it.text.trim().hashCode() == retryLabelHash } == 1)
                        if (lines == null) payload["ocr_unavailable"] = JsonPrimitive(true)
                        else payload["ocr_pixels"] = ScreenItems.toJson(lines.take(40))
                    }
                    if (!frames.stillValid()) return fail("screen changed during capture")
                    val uploadResult = coroutineScope {
                        val uploadJob = if (toVm && shot is Screenshot.Jpeg) async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                            phone.diagnostics?.mark("upload_bytes",shot.bytes.size)
                            upload(shot.bytes)
                        } else null
                        attachTree()
                        if (vision != null) {
                            val evidence = VisualEvidence.match(snap, vision)
                            if (evidence.isNotEmpty()) payload["visual_evidence"] = evidence
                            payload["vision_ms"] = JsonPrimitive(vision.elapsed)
                            payload["vision_reduced"] = JsonPrimitive(vision.reduced)
                            if (inspect) payload["icon_candidates"] = ScreenItems.toJson(vision.scaled(vision.icons, shot))
                        }
                        if (inline && shot is Screenshot.Jpeg) {
                            payload["format"] = JsonPrimitive("jpeg-base64")
                            payload["data_base64"] = JsonPrimitive(Base64.getEncoder().encodeToString(shot.bytes))
                        }
                        if (markTargets.isNotEmpty() && shot is Screenshot.Jpeg) {
                            payload["visual_marks"] = JsonArray(markTargets.mapIndexed { idx, item ->
                                kotlinx.serialization.json.buildJsonObject {
                                    put("mark", JsonPrimitive(idx + 1))
                                    put("x", JsonPrimitive(item.centerX.roundToInt()))
                                    put("y", JsonPrimitive(item.centerY.roundToInt()))
                                    put("handle", JsonPrimitive(ScreenItems.handle(item)))
                                }
                            })
                        }
                        val wait = clock.nowMs()
                        uploadJob?.await().also { path -> if (uploadJob!=null) {
                            phone.diagnostics?.mark("upload_wait_ms",clock.nowMs()-wait)
                            phone.diagnostics?.mark("upload_ok",path!=null)
                        } }
                    }
                    if (toVm && shot is Screenshot.Jpeg) {
                        if (!frames.stillValid()) {
                            frames.clear()
                            return fail("screen changed during upload")
                        }
                        uploadResult?.let { payload["vm_image_path"] = JsonPrimitive(it) }
                    }
                }
                is Screenshot.Unavailable -> {
                    if (shot.reason == "protected_content") throw HumanRequired()
                    if (shot.reason == "screen_changed") return fail("screen changed during capture")
                    val key = if (shot.reason == "exceeded_256kb_budget") "image_omitted" else "image_unavailable"
                    payload[key] = JsonPrimitive(shot.reason)
                }
            }
        }
        if (initial != null && CommerceEvidence.words(snap.packageName).isNotEmpty()) {
            val state = CommerceEvidence.state(snap,initial.window)
            payload["tree_state"] = JsonPrimitive(state)
            if (state in setOf("empty_tree","sparse_tree"))
                payload["read_advice"] = JsonPrimitive("unconfirmed_do_not_repeat_unchanged_read")
        }
        attachTree()
        frames.attachFocus(snap, payload)
        results.attachToasts(snap, payload)
        if (dsl) results.finishDsl(p, initial, payload)
        else if (initial != null && frames.valid(initial)) history.update(p, key, payload, vision?.grid)
        else history.clear()
        if (route!=null) payload["route_available"]=JsonPrimitive(when (route) {
            "image" -> "data_base64" in payload
            "ocr" -> (payload["ocr_pixels"] as? JsonArray)?.isNotEmpty()==true
            "icons" -> (payload["icon_candidates"] as? JsonArray)?.isNotEmpty()==true
            else -> !snap.incomplete && snap.items.isNotEmpty()
        })
        if (initial!=null && frames.valid(initial)) results.navigation.suggest(p,initial,snap,payload)
        if (initial != null && frames.valid(initial, true) && !p.has("since_observation_id") && "next_resource_id" !in payload)
            results.hints.attach(snap, payload, owner(), phone)
        return LinkResult.ok(JsonObject(payload))
    }
    suspend fun capture(p: Params): JsonObject {
        val quality = p.number("quality")?.takeIf { it.isFinite() }?.coerceIn(0.3, 0.85) ?: SCREEN_QUALITY
        val snap = results.readable() ?: return fail("could not read screen")
        val crop = p.string("region")
        if (p.has("region") && (crop == null || OcrRegion.parse(crop, 10000, 10000) == null))
            return fail("invalid capture region")
        val meta = mutableMapOf<String, JsonElement>()
        return when (val shot = shot(snap, quality, INLINE_JPEG_BUDGET, meta, crop = crop)) {
            is Screenshot.Local -> fail("capture requires an encoded frame")
            is Screenshot.Jpeg -> LinkResult.ok(JsonObject(meta + mapOf(
                "format" to JsonPrimitive("jpeg-base64"),
                "data_base64" to JsonPrimitive(Base64.getEncoder().encodeToString(shot.bytes)),
                "width" to JsonPrimitive(shot.width),
                "height" to JsonPrimitive(shot.height),
            )))
            is Screenshot.Unavailable -> fail("camera.capture unavailable: ${shot.reason}")
        }
    }
    fun health(): JsonObject {
        val r = phone.readiness()
        val size = phone.displaySizeDp()
        val policy = owner()
        val paused = policy.paused
        return LinkResult.ok(JsonObject(mapOf(
            "ready" to JsonPrimitive(r.accessibility && !paused),
            "platform" to JsonPrimitive("android"),
            "guide_only" to JsonPrimitive(policy.guideOnly),
            "sdk_int" to JsonPrimitive(r.sdkInt),
            "accessibility_enabled" to JsonPrimitive(r.accessibility),
            "screen_sharing" to JsonPrimitive(r.accessibility),
            "screenshot_supported" to JsonPrimitive(r.screenshotSupported),
            "ime_access" to JsonPrimitive(r.imeAccess),
            "shizuku_active" to JsonPrimitive(r.shizukuActive),
            "muse_connected" to JsonPrimitive(museConnected()),
            "paused" to JsonPrimitive(paused),
            "screen_width" to JsonPrimitive(size.x.roundToInt()),
            "screen_height" to JsonPrimitive(size.y.roundToInt()),
            "metrics" to JsonObject(buildMap {
                trace?.summary()?.let { m ->
                    put("samples", JsonPrimitive(m.count))
                    put("ok", JsonPrimitive(m.okCount))
                    put("p50_ms", JsonPrimitive(m.p50Ms))
                    put("p95_ms", JsonPrimitive(m.p95Ms))
                    put("read_p50_ms", JsonPrimitive(m.readP50Ms))
                    put("settle_p50_ms", JsonPrimitive(m.settleP50Ms))
                }
                trace?.entries?.value?.let { entries ->
                    for (format in listOf("dsl_delta", "screen_dsl", "text_delta", "texts")) {
                        val group = entries.filter { it.observationFormat == format }
                        put(format + "_count", JsonPrimitive(group.size))
                        put(format + "_bytes", JsonPrimitive(group.sumOf { it.observationBytes }))
                    }
                    val plans = entries.filter { it.command == "phone.run" }
                    put("plan_calls", JsonPrimitive(plans.size))
                    put("plan_verified_count", JsonPrimitive(plans.count { it.ok && it.optimization["plan_verified"] == "true" }))
                    put("plan_steps_attempted", JsonPrimitive(plans.sumOf { it.steps.size }))
                    put("highlights_shown", JsonPrimitive(entries.count { it.command == "phone.highlight" && it.ok }))
                    put("loop_warnings", JsonPrimitive(entries.count { it.loopWarning }))
                    put("verified_goals", JsonPrimitive(entries.count { it.goalVerified }))
                    put("no_effect", JsonPrimitive(entries.count { it.effect == "no_observed_change" }))
                    put("screen_reads", JsonPrimitive(entries.sumOf { it.screenReads }))
                }
                for ((k, v) in phone.eventMetrics()) put("events_$k", JsonPrimitive(v))
            }),
        )))
    }
    private suspend fun shot(snap: ScreenSnapshot, quality: Double, budget: Int,
        meta: MutableMap<String, JsonElement>, vision: VisionRequest? = null, crop: String? = null,
        marks: List<ScreenItem> = emptyList(), implicitIcons: Boolean = false): Screenshot {
        if (snap.protectedContent || snap.items.any { it.password }) return Screenshot.Unavailable("protected_or_changed")
        val initial = frames.state(snap) ?: return Screenshot.Unavailable("protected_or_changed")
        val at = clock.nowMs()
        val request = ShotRequest(quality, budget, vision, crop, marks, if (marks.isNotEmpty()) Point(snap.width, snap.height) else null) { frames.valid(initial) }
        request.watchSurface = snap.dynamicSurface() && (vision == null || vision.encode)
        val previous = icons
        icons = null
        val touch = phone.touchEpoch()
        val cacheable = implicitIcons && vision != null && !vision.encode && crop == null && marks.isEmpty() &&
            IconSample.eligible(snap) && frames.valid(initial, true)
        val hit = if (cacheable) previous?.restore(at, initial, touch, vision) else null
        val shot = hit ?: phone.screenshot(request)
        if (hit != null) phone.diagnostics?.mark("icon_scan_reused", true)
        else if (cacheable && shot is Screenshot.Local && frames.valid(initial, true) &&
            touch == phone.touchEpoch()) icons = IconSample.save(initial, touch, at, shot, vision)
        phone.diagnostics?.mark("jpeg_ms",request.encodeMs)
        phone.diagnostics?.mark("reduced_resolution",request.reduceResolution)
        if (shot is Screenshot.Frame && crop != null && request.cropDp == null)
            return Screenshot.Unavailable("region_not_supported")
        if (!frames.valid(initial)) return Screenshot.Unavailable("screen_changed")
        if (shot is Screenshot.Frame) {
            frames.publish(initial, if (hit != null && previous != null) previous.at else at, shot, meta, request.cropDp,request.surfaceGrid,snap.items)
        }
        return shot
    }
    companion object {
        /** Target long-side cap and 540 px short-side sweet spot (540x1200 on 20:9 displays). */
        const val SCREEN_SIDE = 1200
        const val SCREEN_QUALITY = 0.78
        /** `camera.capture`'s primary long-side cap (paired with [TARGET_SHORT_SIDE]). */
        const val CAPTURE_SIDE = 1200
        const val FALLBACK_SIDE = 960
        const val COMPACT_SIDE = 768
        const val TARGET_SHORT_SIDE = 540
        /**
         * Largest JPEG sent inline: base64 makes it about 253 KB, which leaves room for the JSON around it inside
         * the 256 KiB `link.result` budget (LinkResult.fitted).
         */
        const val INLINE_JPEG_BUDGET = 190_000
    }
}
