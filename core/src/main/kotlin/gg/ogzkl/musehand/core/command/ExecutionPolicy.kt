package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.command.ActionResults.Companion.fail
import kotlinx.serialization.json.*

internal class ExecutionPolicy(
    private val phone: PhoneActions,
    private val owner: () -> OwnerPolicy,
    private val requireResync: () -> Unit,
) {
    fun notAllowed(command: String): JsonObject? {
        if (!phone.readiness().accessibility) return fail(PhoneDispatcher.NOT_READY)
        val policy = owner()
        if (policy.paused) { requireResync(); return fail("paused by the owner") }
        if (policy.guideOnly && command !in guideReads)
            return fail("Guide only: use phone.screen then phone.highlight; let the owner act")
        // Leaving a blocked app is allowed; its screen is still never read (ActionResults.readable).
        val leaves = command == "phone.home" || command == "phone.back" || command == "phone.open"
        if (!leaves && policy.blocksAny(phone.visiblePackages())) return fail(ActionCommands.BLOCKED)
        return null
    }

    private companion object {
        val guideReads = setOf("phone.screen", "phone.wait", "phone.highlight", "phone.operation")
    }
}
