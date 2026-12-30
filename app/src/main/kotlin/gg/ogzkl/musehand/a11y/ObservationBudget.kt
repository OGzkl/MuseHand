package gg.ogzkl.musehand.a11y

import gg.ogzkl.musehand.core.command.PageDynamics

internal class ObservationBudget {
    private var until = 0L
    private var averageRead = 0L
    private var misses = 0
    @Synchronized fun remaining(now: Long) = (until - now).coerceAtLeast(0L)
    @Synchronized fun allows(now: Long) = now >= until
    @Synchronized fun reset() {
        until = 0
        averageRead = 0
        misses = 0
    }
    @Synchronized fun feedback(now: Long, hit: Boolean) {
        misses = if (hit) 0 else (misses + 1).coerceAtMost(6)
        if (misses >= 3) until = maxOf(until, now + 500L * misses)
    }
    @Synchronized fun cost(now: Long, millis: Long, page: PageDynamics?, blocked: Long = 0, nodes:Int = 0) {
        if (millis > 0) averageRead = if (averageRead == 0L) millis else (averageRead * 3 + millis) / 4
        val cooldown = when {
            blocked >= 80 || millis >= 500 -> 3000L
            averageRead >= 250 && misses > 0 -> (averageRead * 4).coerceAtMost(3000L)
            page == PageDynamics.COUNTDOWN || page == PageDynamics.CAROUSEL -> 1500L
            nodes > 400 && millis >= 100 -> 1200L
            millis >= 300 && page == PageDynamics.LIST -> 800L
            else -> 0L
        }
        until = maxOf(until, now + cooldown)
    }
}
