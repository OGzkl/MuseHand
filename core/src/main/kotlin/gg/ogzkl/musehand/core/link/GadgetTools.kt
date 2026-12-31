// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.link

import gg.ogzkl.musehand.core.command.QueryLimits
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Tools registered with Muse (`commands_v2`). Keeps full runtime compatibility for all legacy iPhone/Android
 * parameters while exposing a focused, lower-token parameter surface so the model picks the right selector faster.
 */
object GadgetTools {
    val mutations = setOf("phone.tap", "phone.type", "phone.key", "phone.swipe", "phone.open",
        "phone.home", "phone.back", "phone.run", "phone.read_list")
    val expectCapable = setOf("phone.tap", "phone.type", "phone.key", "phone.swipe", "phone.open", "phone.back")
    const val SCREEN_UPLOAD_PATH = "gadget-data/android-screen.jpg"

    private const val RESULT =
        " Reuse texts; verify exec_status and expect_*. Replan on loop_warning."

    private val executionBudgets = mutableMapOf<String, Int>()
    val commands: JsonObject = buildJsonObject {
        tool("camera.capture", "Capture a JPEG of the screen (Android 11+) for icons or images.", 30000,
            optional = {
                param("quality", "number", "JPEG quality 0.3-0.85 (default 0.78).")
                param("region", "string", "Normalized crop left,top,right,bottom.")
            })
        tool("phone.run",
            "Multi-step fixed flows or result-verified searches in ONE phone.run (use phone.type instead for single fill/simple submit, phone.read_list for multi-page collection). For fixed, unique targets use {\"mode\":\"static\",\"steps\":[...]} as an encoded string. Verify actual results, not page titles. Use FILL per unique editor (note title, note body; max 2000 each, total 4000). Confirm save separately. Verified search: FILL search box + ENTER + SEE result. End with see. Reobserve unknowns. Preserve all requested swipes in order. Open + known checks: ONE phone.run, one see per label (labels are alternatives). Localized exact text. Answer from verified_checks or independent_checks; unknown means unconfirmed. Never replay completed_steps. Stop before uncertain, sensitive or irreversible actions. [{\"action\":\"open\",\"name\":\"Store\"},{\"action\":\"see\",\"label\":\"Home\"},{\"action\":\"see\",\"label\":\"Categories\"}]. Settings: ${DeviceGuide.example}.$RESULT", 120000,
            required = { param("plan", "string", "ADVPILOT 1 ... END or JSON-encoded array, max 16 including checks. See device.guide for recipes.") })
        tool("phone.screen",
            "For multi-page collection prefer phone.read_list using collection_hint when relevant. For multiple known checks use phone.run with separate see steps. Otherwise read screen dp size and accessibility texts (centre x,y and size w,h). If guide_only, only highlight and wait for the owner. Prefer format=dsl for short refs; request images only when visual layout is needed.", 30000,
            optional = {
                param("layout", "string", "cards for grouped titles/actions or chat for order and alignment (not identity).")
                param("format", "string", "dsl for screen_dsl with @refs, json (default) for texts, detailed or delta.")
                param("compact", "boolean", "Collapse list rows and shorten IDs (recommended for lower tokens).")
                param("detailed", "boolean", "Add roles, list positions and single-use handles.")
                param("since_observation_id", "string", "Previous observation for text_delta or dsl_delta (format=dsl). Full if unavailable.")
                param("prefer", "string", "Prioritize texts containing this keyword on long screens.")
                param("ocr", "boolean", "Run local Chinese OCR on non-sensitive sparse screens (no image transfer).")
                param("auto_route", "boolean", "Allow tree, local icons, OCR or inline image for an empty tree. No VM upload.")
                param("auto_roi", "boolean", "Crop changed tree bounds on consecutive image requests.")
                param("navigation", "boolean", "Return session page key or next verified ID.")
                param("destination", "string", "Target page_key for navigation.")
                param("include_image", "boolean", "Attach inline JPEG (visual tasks only).")
                param("upload", "boolean", "Upload JPEG to $SCREEN_UPLOAD_PATH.")
            })
        tool("phone.tap", "For known safe tap + check use phone.run. Otherwise tap a label, handle, resource_id, dp point or JPEG pixel.$RESULT", 45000,
            optional = {
                param("label", "string", "Exact visible text label.")
                param("handle", "string", "Single-use handle from detailed phone.screen (requires observation_id).")
                param("resource_id", "string", "Unique resource_id in the active app.")
                param("index", "integer", "Zero-based exact match index (requires observation_id).")
                param("x", "number", "Horizontal dp coordinate (requires observation_id).")
                param("y", "number", "Vertical dp coordinate (requires observation_id).")
                param("observation_id", "string", "Latest observation_id (required for handle, dp or index).")
                param("frame_id", "string", "Latest JPEG frame_id for visual taps with image_x/image_y.")
                param("image_x", "number", "Horizontal pixel in the original JPEG.")
                param("image_y", "number", "Vertical pixel in the original JPEG.")
                param("desired_checked", "boolean", "Only toggle a uniquely observed switch if different.")
                param("dismiss_popup", "boolean", "Explicitly defer supported update or rating dialog.")
                param("navigation", "boolean", "Learn verified resource_id transitions with expect_text.")
                param("double", "boolean", "Double-tap (default false).")
                param("long_press_ms", "integer", "Long-press duration in ms (100..2000).")
                param("wait_s", "number", "Fixed delay in seconds (0.1-5); omit to auto-settle.")
            })
        tool("phone.type",
            "Shortest single-step text input: use phone.type(enter=false) for fill-only or phone.type(label='search box',text,enter=true) for simple search submit without multi-step checks. Type UTF-8 into focus or tap label/x,y first. Never resend committed text. Use phone.run FILL → ENTER → SEE only when result verification or multi-step checks are needed.$RESULT", 60000,
            required = { param("text", "string", "Exact UTF-8 text to enter.") },
            optional = {
                param("label", "string", "Tap this label before typing.")
                param("x", "number", "Field x in dp, paired with y.")
                param("y", "number", "Field y in dp, paired with x.")
                param("index", "number", "Zero-based exact label match (requires observation_id).")
                param("observation_id", "string", "Latest observation_id (required for dp or index).")
                param("enter", "boolean", "Press Enter/Return after typing (default false).")
                param("skip_duplicate", "boolean", "Skip identical replace without Enter.")
                param("clear", "boolean", "Replace existing text instead of appending (default false).")
                param("method", "string", "auto (default), set_text, paste or ime (Android 13+).")
            })
        tool("phone.key", "Press a key or shortcut (enter, backspace, back, home, recents, notifications, ctrl+a, ctrl+v).$RESULT", 15000,
            required = { param("key", "string", "Key name or modifier combo.") })
        tool("phone.swipe", "Use phone.swipe for explicitly requested swipes (preserve exact count/order) or pages without a stable list container; never swipe when forbidden. Prefer phone.read_list for multi-page unique collection after filters are verified. Swipe by direction (down/up/left/right) or dp coordinates.$RESULT", 30000,
            optional = {
                param("direction", "string", "List direction: down reveals later rows (finger up), up reveals earlier rows; left or right.")
                param("from_x", "number", "Start x in dp.")
                param("from_y", "number", "Start y in dp.")
                param("to_x", "number", "End x in dp.")
                param("to_y", "number", "End y in dp.")
                param("fling", "boolean", "Keep inertial fling (default false).")
                param("duration_ms", "integer", "Optional 90..1500 ms, overrides speed.")
                param("speed", "integer", "Gesture speed 1..40 (default 12).")
            })
        tool("phone.open", "Single launch. For checks use phone.run with open/open_page then see. For one jump use page first, e.g. page=wifi or page=display. Check returned title before further action. Only use name for installed apps.$RESULT", 45000,
            optional = {
                param("name", "string", "Launcher name or package. Use name, page OR uri+package.")
                param("package", "string", "Exact installed target package for uri.")
                param("uri", "string", "Allowlist: https://www.zhihu.com/hot, https://www.bilibili.com/v/popular/all, https://www.youtube.com/feed/subscriptions, https://play.google.com/store/apps, https://play.google.com/store/games, https://play.google.com/store/books, https://www.youtube.com/feed/explore, geo:lat,lon (Baidu/Google Maps), mailto: (empty Gmail draft). Check via and verify destination.")
                param("page", "string", "Direct Settings sub-page: ${gg.ogzkl.musehand.core.command.SystemPage.entries.joinToString { it.wire }}.")
            })
        tool("phone.home", "Go to the Home screen.$RESULT", 30000)
        tool("phone.back", "Press the system Back button.$RESULT", 20000)
        tool("phone.operation", "Query the outcome of a recent operation_id.", 15000,
            required = { param("operation_id", "string", "Operation ID from a previous call.") })
        tool("phone.wait", "For multiple known labels use phone.run with one see per label. Wait for a package, label, text_gone or visual_stable state without acting.", 30000,
            optional = {
                param("package", "string", "Wait until active package matches.")
                param("label", "string", "Wait until exact label appears.")
                param("text_gone", "string", "Wait until exact label disappears.")
                param("resource_id", "string", "Wait until resource_id appears.")
                param("visual_stable", "boolean", "Wait until screen pixels stabilize.")
                param("timeout_ms", "integer", "Timeout in ms (${QueryLimits.waitMs}).")
            })
        tool("phone.read_list", "Multi-page/Top-N unique collection after filters are verified (never replace explicitly requested phone.swipe or violate no-swipe requests). Start top N at the top; check confirmed_unique, possible_duplicates, start_verified and partial. Use collection_hint.params if relevant: foreground package, max_items, max_scrolls. On partial results resume_after the visible anchor with same package, container and direction. Use visible rating order if unspecified, cite filters. Deduplicate item_key and entity coverage. Use stop_text to find a row.", 30000,
            optional = {
                param("package", "string", "Foreground package for bounded collection. Omit for legacy Settings.")
                param("container", "string", "Exact list path.")
                param("direction", "string", "up, down or auto (reverse once at list boundary when searching).")
                param("item_key", "string", "Locate collected card and reobserve before action.")
                param("resume_after", "string", "Last card key on current page. Repeat package, container and up/down direction. Stop if anchor is missing.")
                param("max_items", "integer", "Card limit 1..160.")
                param("timeout_ms", "integer", "Collection budget ${QueryLimits.listMs} ms.")
                param("max_scrolls", "integer", "Maximum scroll steps 0..3 (0..12 with package).")
                param("stop_text", "string", "Stop early when this text appears.")
            })
        tool("phone.highlight", "Read-only Guide Mode: draw a click-through ring and optional hint on screen so the owner can tap sensitive or protected steps manually.", 15000,
            optional = {
                param("ref", "string", "Single-use @N from screen_dsl (include observation_id).")
                param("observation_id", "string", "Observation ID for ref.")
                param("label", "string", "Exact visible text label to highlight.")
                param("resource_id", "string", "Resource ID to highlight.")
                param("x", "number", "Target dp x coordinate.")
                param("y", "number", "Target dp y coordinate.")
                param("frame_id", "string", "Visual frame ID for image_x/image_y.")
                param("image_x", "number", "Target JPEG pixel x.")
                param("image_y", "number", "Target JPEG pixel y.")
                param("hint", "string", "Short user guidance text (max 48 chars).")
                param("duration_ms", "integer", "Highlight duration in ms (1000..15000, default 5000).")
            })
        tool("device.health", "Check readiness, permissions, screen size and latency metrics.", 15000)
        tool("device.guide", "Read Android recipes for plans, forms, lists, read-only coaching and failure recovery.", 15000)
    }

    val names: Set<String> = commands.keys

    fun timeoutSeconds(command: String): Double? =
        executionBudgets[command]?.let { it / 1000.0 }

    private fun JsonObjectBuilder.tool(
        name: String,
        description: String,
        timeoutMs: Int,
        required: JsonObjectBuilder.() -> Unit = {},
        optional: JsonObjectBuilder.() -> Unit = {},
    ) {
        put(name, buildJsonObject {
            put("description", JsonPrimitive(description))
            put("required", buildJsonObject(required))
            put("optional", buildJsonObject {
                optional()
                if (name == "phone.run") param("resume_from", "string", "Previous operation ID. In the same window within 60s, send the identical plan or its exact remaining WAIT/SEE suffix. Never replay writes.")
                if (name in expectCapable || name in setOf("phone.run", "phone.home"))
                    param("format", "string", "dsl or json (default).")
                if (name == "phone.screen" || name in expectCapable || name in setOf("phone.run", "phone.home")) {
                    param("row_limit", "integer", "DSL priority rows, 1..300. Truncation disables delta.")
                    if (name != "phone.screen") param("since_observation_id", "string", "Prior DSL base (format=dsl).")
                }
                if (name in mutations) param("operation_id", "string", "Unique per write; reuse only on identical retry.")
                if (name in expectCapable) {
                    param("receipt", "string", "auto: short receipt on verified success.")
                    param("expect_text", "string", "Wait for exact label; see expect_matched.")
                    param("expect_gone", "string", "Wait for exact label to vanish; see expect_matched.")
                    param("expect_package", "string", "Wait for package; see expect_matched.")
                    param("expect_timeout_s", "number", "Seconds 0.5..10 (default 3).")
                }
                if (name == "phone.tap" || name == "phone.type")
                    param("ref", "string", "Single-use @N from screen_dsl or focused_ref. Include observation_id, no other selector. Type requires inp.")
                if (name == "phone.tap" || name == "phone.wait") {
                    param("role", "string", "Exact class short name.")
                    param("within", "string", "Nearest ancestor resource ID.")
                    param("row", "integer", "Zero-based collection row.")
                    param("region", "string", "Vertical third: top, middle, bottom.")
                }
            })
            // Keep queue and execution budgets unchanged. Reserve time for the human on the wire.
            executionBudgets[name] = timeoutMs
            val reserve = if (name.startsWith("device.")) 0L else gg.ogzkl.musehand.core.command.OWNER_WAIT_MS
            put("timeout_ms", JsonPrimitive(minOf(120_000L, timeoutMs + reserve)))
        })
    }

    private fun JsonObjectBuilder.param(name: String, type: String, description: String) {
        put(name, buildJsonObject {
            put("type", JsonPrimitive(type))
            put("description", JsonPrimitive(description))
        })
    }
}
