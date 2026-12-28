// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.link

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableSharedFlow

/**
 * Tracks tool invocation lifecycle inside a [GadgetSession] so [VoiceTurn] reliably attributes even
 * sub-millisecond tool calls that start and finish between two poll intervals.
 */
internal class InvocationTracker {
    val active = AtomicInteger(0)
    val started = AtomicLong(0L)
    val completed = AtomicLong(0L)
    val idle = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    fun begin() {
        started.incrementAndGet()
        active.incrementAndGet()
    }

    fun end() {
        completed.incrementAndGet()
        if (active.decrementAndGet() == 0) idle.tryEmit(Unit)
    }
}
