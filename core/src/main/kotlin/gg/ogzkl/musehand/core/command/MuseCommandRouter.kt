package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.command.ActionResults.Companion.fail
import kotlinx.serialization.json.*

/** Only receives commands after admission and resynchronization. Never owns the device queue. */
internal class MuseCommandRouter(
    private val phone: PhoneActions,
    private val clock: Clock,
    private val owner: () -> OwnerPolicy,
    private val screens: ScreenCommands,
    private val actions: ActionCommands,
    private val typing: TypeCommand,
    private val results: ActionResults,
    private val frames: VisualFrame,
    private val plan: () -> PlanCommand,
    private val active: () -> Operations.Entry?,
) {
    suspend fun perform(command: String, p: Params, arrived: Long): JsonObject = when (command) {
        "phone.screen" -> screens.screen(p)
        "phone.wait" -> PageQueries(phone, clock, owner).waitFor(p, screens::sample)
        "phone.read_list" -> PageQueries(phone, clock, owner).readList(p)
        "camera.capture" -> screens.capture(p)
        "phone.tap" -> actions.tap(p)
        "phone.highlight" -> HighlightCommand(this.phone, results, frames).run(p)
        "phone.type" -> typing.run(p)
        "phone.key" -> actions.key(p)
        "phone.swipe" -> actions.swipe(p)
        "phone.back" -> actions.back(p)
        "phone.home" -> actions.home()
        "phone.open" -> actions.open(p)
        "phone.run" -> plan()
            .run(p, arrived, checkNotNull(active()))
        else -> fail("unknown command: $command")
    }
}
