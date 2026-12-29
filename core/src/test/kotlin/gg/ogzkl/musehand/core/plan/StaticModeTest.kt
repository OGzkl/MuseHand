// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.plan

import gg.ogzkl.musehand.core.command.SystemPage
import gg.ogzkl.musehand.core.plan.PilotPlan.PlanMode.DYNAMIC
import gg.ogzkl.musehand.core.plan.PilotPlan.PlanMode.STATIC
import gg.ogzkl.musehand.core.plan.PilotPlan.Step
import gg.ogzkl.musehand.core.plan.PlanText.ParseError
import gg.ogzkl.musehand.core.plan.PlanText.Reason
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Static fast path is opt-in: known, fixed operations relax waiting, never the safety gates. */
class StaticModeTest {
    // --- ADVPILOT text header ---

    @Test fun textHeaderDefaultsToDynamic() {
        assertEquals(DYNAMIC, PlanText.parse("ADVPILOT 1\nSEE Battery\nEND").mode)
    }

    @Test fun textHeaderStaticTokenOptsIn() {
        assertEquals(STATIC, PlanText.parse("ADVPILOT 1 STATIC\nSEE Battery\nEND").mode)
        assertEquals(STATIC, PlanText.parse("ADVPILOT 1 static\nSEE Battery\nEND").mode)
        assertEquals(STATIC, PlanText.parse("1 ADVPILOT 1 STATIC\nSEE Battery\nEND").mode)
    }

    @Test fun textHeaderRejectsUnknownTokens() {
        assertEquals(ParseError(1, Reason.UNSUPPORTED_VERSION), assertFailsWith<ParseError> { PlanText.parse("ADVPILOT 1 DYNAMIC\nSEE Battery\nEND") })
        assertEquals(ParseError(1, Reason.UNSUPPORTED_VERSION), assertFailsWith<ParseError> { PlanText.parse("ADVPILOT 1 FAST\nSEE Battery\nEND") })
        assertEquals(ParseError(1, Reason.UNSUPPORTED_VERSION), assertFailsWith<ParseError> { PlanText.parse("ADVPILOT 1 STATIC 2\nSEE Battery\nEND") })
    }

    @Test fun renderRoundTripsStaticHeader() {
        val plan = PilotPlan(listOf(Step.Tap(listOf("Sleep"))), STATIC)
        assertEquals(plan, PlanText.parse(PlanText.render(plan)))
        assertEquals("ADVPILOT 1 STATIC\nTAP Sleep\nEND", PlanText.render(plan))
    }

    // --- JSON mode key and leading marker ---

    @Test fun jsonRootModeKeyOptsIn() {
        val parsed = StructuredPlan.parse("""{"mode":"static","steps":[{"action":"open_page","page":"display"},{"action":"see","label":"Display"}]}""")
        assertEquals(STATIC, parsed.mode)
        assertEquals(2, parsed.steps.size)
    }

    @Test fun jsonDefaultsToDynamic() {
        assertEquals(DYNAMIC, StructuredPlan.parse("""{"steps":[{"action":"see","label":"Display"}]}""").mode)
        assertEquals(DYNAMIC, StructuredPlan.parse("""[{"action":"see","label":"Display"}]""").mode)
        assertEquals(DYNAMIC, StructuredPlan.parse("""{"mode":"dynamic","steps":[{"action":"see","label":"Display"}]}""").mode)
    }

    @Test fun jsonModeTrimsAndFoldsCase() {
        assertEquals(STATIC, StructuredPlan.parse("""{"mode":" STATIC ","steps":[{"action":"see","label":"Display"}]}""").mode)
    }

    @Test fun jsonLeadingMarkerOptsInWithoutSpendingAStep() {
        val parsed = StructuredPlan.parse("""[{"mode":"static"},{"action":"open_page","page":"display"},{"action":"see","label":"Display"}]""")
        assertEquals(STATIC, parsed.mode)
        assertEquals(2, parsed.steps.size)
        assertEquals(Step.OpenPage(SystemPage.DISPLAY), parsed.steps[0])
    }

    @Test fun jsonLeadingMarkerDynamic() {
        assertEquals(DYNAMIC, StructuredPlan.parse("""[{"mode":"dynamic"},{"action":"see","label":"Display"}]""").mode)
    }

    @Test fun jsonUnknownModeIsRejectedNotSilentlySlow() {
        assertFailsWith<IllegalArgumentException> { StructuredPlan.parse("""{"mode":"fast","steps":[{"action":"see","label":"Display"}]}""") }
        assertFailsWith<IllegalArgumentException> { StructuredPlan.parse("""[{"mode":"fast"},{"action":"see","label":"Display"}]""") }
        assertFailsWith<IllegalArgumentException> { StructuredPlan.parse("""{"mode":1,"steps":[{"action":"see","label":"Display"}]}""") }
    }

    @Test fun jsonMarkerRejectsUnknownKeysAndStepKeys() {
        assertFailsWith<IllegalArgumentException> { StructuredPlan.parse("""[{"mode":"static","fast":true},{"action":"see","label":"Display"}]""") }
        // A step carrying "mode" is not a marker and fails the step allowlist.
        assertFailsWith<IllegalArgumentException> { StructuredPlan.parse("""[{"action":"see","mode":"static","label":"Display"}]""") }
    }

    @Test fun jsonStepNumberingCountsExecutedStepsOnly() {
        // The marker is metadata, so validation and failed_step numbering match the executed steps.
        val error = assertFailsWith<IllegalArgumentException> {
            StructuredPlan.parse("""[{"mode":"static"},{"action":"open_page","page":"display"},{"action":"see","label":"${"字".repeat(41)}"}]""")
        }
        assertEquals("step 2: invalid selector length or characters", error.message)
    }
}
