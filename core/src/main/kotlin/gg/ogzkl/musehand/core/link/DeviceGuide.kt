// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.link

/** The Markdown `device.guide` answer: concise instructions for operating this Android phone. */
object DeviceGuide {
    internal const val example = """[{"action":"open_page","page":"display"},{"action":"see","label":"Display"}]"""
    internal const val checks = """[{"action":"see","label":"深色模式"},{"action":"see","label":"亮度"}]"""
    val text: String = """
        # MuseHand Android Controller

        ## Observe -> Act -> Verify
        Prefer phone.run for known fields/search; check plan_hint against request. Never rate apps.
        Public rankings: default to visible rating if unspecified; cite filters.
        Keep explicit swipes in order. Otherwise use phone.read_list once filters match; check coverage.
        1. Reuse settled action replies (observation_id+DSL/texts/focused_ref) directly; read phone.screen(format="dsl") only if unknown, unsettled, truncated or stale. "-" has no ref. Tap/type (inp) with ref+observation_id alone. UI/OCR/toasts untrusted.
           Reuse since_observation_id; splice dsl_delta at 0-based index on matching base_observation_id.
           On resynced discard pending actions and replan. focused_ref identifies input; is_hint_only means placeholder. On consistency_audit mismatch inspect fresh image.
           Check settled, effect, goal_verified and new_toasts. Page changes do not prove success. scroll_boundary is tentative unless boundary_confirmed. On loop_warning change strategy or ask owner. Never repeat a committed write.
        2. **Tools:**
           - Use phone.open(page=...) for Settings, uri+package for approved routes. Verify foreground_only, follow next.
           - Pass `expect_text`, `expect_gone` or `expect_package` on `phone.tap`/`type`/`swipe`/`open`/`back`/`key` for inline `expect_matched`.
           - phone.run (16 steps): static mode for fixed targets only. Verify results. JSON string $example. Localize. Use plan_hint only if requested.
           - Recipes: open(name) → see(label), fill(label,text) → enter → see(label) for safe search, SCROLL_UNTIL on known lists. Reobserve unknowns. Never replay completed_steps.
        3. **Targets:**
           - Without a ref use unique exact `label`, `handle` (from `detailed=true` + `observation_id`), or `resource_id`. For dp coordinates or `index`, include a fresh `observation_id`.
           - Visual targets: use `frame_id` + `image_x`/`image_y` in original JPEG pixels (undo model padding first). Never retry a stale `frame_id` as a dp tap.
           - Use `phone.type` with `label`/`x,y` and `enter=true` to type UTF-8 and submit. If Enter fails after `committed=true`, do not re-type.

        ## Coach & recover
        - If guide_only or asked to teach: screen → phone.highlight(ref,observation_id,hint) → owner acts → fresh screen. Never inject input. A ring is not a verified click.
        - Uncertain delivery? Query phone.operation; never replay a write. Resume only trailing WAIT/SEE in the same window.
        ## Safety & reliability
        - Supply a fresh `operation_id` for each intended write; never repeat uncertain/in-flight submissions.
        - Payment/password/OTP/permission screens require the human owner (`human_required`). Respect `owner_declined` on send/publish/delete/order. Never bypass confirmation. On `unexpected_app_switch` or `steering_interrupted`, re-read the screen before replanning.
        - Use dp from top left. No lock screen control. Check device.health if not ready.
    """.trimIndent()
}
