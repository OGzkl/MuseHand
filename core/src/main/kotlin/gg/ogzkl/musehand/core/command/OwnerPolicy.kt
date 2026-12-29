// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

/** What the owner allows right now. */
data class OwnerPolicy(val paused: Boolean = false, val blockedPackages: Set<String> = emptySet(), val deferUpdates:Boolean = false, val guideOnly: Boolean = false) {
    fun blocksAny(packages: Collection<String?>): Boolean = packages.any { it != null && it in blockedPackages }

    /** [snap] without anything of a blocked app: nothing at all when the active window is one. */
    fun readable(snap: ScreenSnapshot): ScreenSnapshot = when {
        snap.packageName in blockedPackages -> snap.copy(items = emptyList())
        snap.items.any { it.app in blockedPackages } -> snap.copy(items = snap.items.filter { it.app !in blockedPackages })
        else -> snap
    }
}
/** Muse tends to ask for system apps by their English name, which a Japanese phone does not show. */
internal fun openFailure(name: String, closest: List<String>): String {
    val base = "could not open $name: appNotFound"
    val similar = if (closest.isEmpty()) "" else ". Similar app names on this phone: ${closest.joinToString(", ")}"
    val hint = if (name.all { it.code < 0x80 }) {
        ". Use the name shown under the app's icon on this phone, or its package name; system apps may carry a " +
            "translated name (設定 for Settings)."
    } else {
        ""
    }
    return base + similar + hint
}
