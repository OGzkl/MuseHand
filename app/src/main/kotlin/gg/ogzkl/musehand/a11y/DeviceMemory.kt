package gg.ogzkl.musehand.a11y

import android.content.Context
import android.os.SystemClock

/** One click history per device adapter. Only opted-in navigation paths survive recreation. */
internal class DeviceMemory(
    private val app: Context,
    private val packageVersion: (String) -> Long?,
) {
    private data class ClickStrike(val count: Int, val atMs: Long, val version: Long?)
    private val clickStrikes = object : LinkedHashMap<String, ClickStrike>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ClickStrike>?): Boolean = size > 64
    }

    // Unidentified siblings must not inherit a role-wide preference for ten minutes.
    private fun strikeLifetime(id:String?,parent:String?) = when {
        !id.isNullOrBlank() -> STRIKE_TTL_MS
        !parent.isNullOrBlank() -> 30_000L
        else -> 3_000L
    }

    private fun strikeKey(pkg: String, role: String, resourceId: String?, within: String?): String =
        "$pkg/$role/${resourceId.orEmpty()}/${within.orEmpty()}"

    internal fun shouldPreferGesture(pkg: String?, role: String?, resourceId: String? = null, within: String? = null): Boolean {
        if (pkg.isNullOrBlank() || role.isNullOrBlank()) return false
        val now = SystemClock.uptimeMillis()
        val version = packageVersion(pkg)
        val key = strikeKey(pkg, role, resourceId, within)
        return synchronized(clickStrikes) {
            val entry = clickStrikes[key] ?: return@synchronized false
            if (now - entry.atMs !in 0L..strikeLifetime(resourceId,within) || entry.version != version) {
                clickStrikes.remove(key)
                false
            } else {
                entry.count >= 2
            }
        }
    }

    fun recordTapOutcome(pkg: String?, role: String?, via: String, effective: Boolean, resourceId: String?, within: String?) {
        if (pkg.isNullOrBlank() || role.isNullOrBlank()) return
        val now = SystemClock.uptimeMillis()
        val version = packageVersion(pkg)
        val key = strikeKey(pkg, role, resourceId, within)
        synchronized(clickStrikes) {
            if (effective) clickStrikes.remove(key)
            else if (via == "click_action") {
                val prev = clickStrikes[key]?.takeIf { now - it.atMs in 0L..strikeLifetime(resourceId,within) && it.version == version }?.count ?: 0
                clickStrikes[key] = ClickStrike((prev + 1).coerceAtMost(4), now, version)
            }
        }
    }

    fun navigationMemory(version: Long, save: String?): String? {
        val prefs = (app as gg.ogzkl.musehand.MuseHandApp).prefs
        if (!prefs.rememberNavigation.value) return null
        val data = app.getSharedPreferences("settings_paths", Context.MODE_PRIVATE)
        if (save != null) data.edit().putLong("version", version).putLong("at", System.currentTimeMillis())
            .putString("edges", save).apply()
        if (data.getLong("version", -1) != version || System.currentTimeMillis() - data.getLong("at", 0) !in 0..604800000L)
            return null
        return data.getString("edges", null)
    }

    private companion object {
        const val STRIKE_TTL_MS = 600_000L
    }
}
