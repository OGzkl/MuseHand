// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.a11y

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import gg.ogzkl.musehand.core.command.LauncherApp
import gg.ogzkl.musehand.core.command.SystemPage
import gg.ogzkl.musehand.ui.perf.UiPerfMonitor
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Cached launcher app metadata shared across blocked-apps and calibration pages (P0-09). */
data class InstalledApp(val label: String, val packageName: String, val flags: Int)

/** Read-only seam for a future AppSearch provider. Discovery never authorizes execution. */
internal fun interface AppFunctionDiscovery {
    data class Function(val packageName: String, val functionId: String)
    suspend fun discover(app: LauncherApp): List<Function>
}

/** Launcher apps (visible through the manifest's `<queries>`, without QUERY_ALL_PACKAGES) and the Home app. */
class AppLauncher(private val context: Context) {
    fun functionAccess():String = when {
        Build.VERSION.SDK_INT<36 -> "unsupported"
        context.getSystemService("app_function")==null -> "unavailable"
        context.checkSelfPermission("android.permission.EXECUTE_APP_FUNCTIONS")!=PackageManager.PERMISSION_GRANTED -> "no_permission"
        else -> "discovery_only"
    }

    /** Lock-free PM query with short cache-publish lock; safe for legacy sync callers. */
    fun apps(): List<LauncherApp> {
        val now = android.os.SystemClock.uptimeMillis()
        val localeTag = Locale.getDefault().toLanguageTag()
        synchronized(appCacheLock) {
            cachedInventory
                ?.takeIf { cachedLocale == localeTag && now - cachedInventoryAt in 0..APPS_CACHE_TTL_MS }
                ?.let { inv -> return inv.map { LauncherApp(it.label, it.packageName) } }
        }
        val fresh = UiPerfMonitor.trace("Apps.loadSync") { queryInventoryRaw() }
        publishInventory(fresh, localeTag, android.os.SystemClock.uptimeMillis())
        return fresh.map { LauncherApp(it.label, it.packageName) }
    }

    /** Async launcher inventory: PM query on IO, dedup/sort on Default, coalesced across callers (P0-09). */
    suspend fun inventoryAsync(): List<InstalledApp> {
        val now = android.os.SystemClock.uptimeMillis()
        val localeTag = Locale.getDefault().toLanguageTag()
        var owner = false
        val deferred: CompletableDeferred<List<InstalledApp>> = synchronized(appCacheLock) {
            cachedInventory
                ?.takeIf { cachedLocale == localeTag && now - cachedInventoryAt in 0..APPS_CACHE_TTL_MS }
                ?.let { return it }
            inFlightInventory?.let { return@synchronized it }
            owner = true
            CompletableDeferred<List<InstalledApp>>().also { inFlightInventory = it }
        }
        if (!owner) return deferred.await()
        return try {
            val fresh = UiPerfMonitor.traceAsync("Apps.load") {
                val raw = withContext(Dispatchers.IO) { queryInventoryRaw() }
                withContext(Dispatchers.Default) {
                    raw.distinctBy { it.packageName to it.label }
                        .sortedBy { it.label.lowercase() }
                }
            }
            publishInventory(fresh, localeTag, android.os.SystemClock.uptimeMillis())
            deferred.complete(fresh)
            fresh
        } catch (t: Throwable) {
            synchronized(appCacheLock) {
                if (inFlightInventory === deferred) inFlightInventory = null
            }
            deferred.completeExceptionally(t)
            throw t
        }
    }

    suspend fun appsAsync(): List<LauncherApp> =
        inventoryAsync().map { LauncherApp(it.label, it.packageName) }

    private fun queryInventoryRaw(): List<InstalledApp> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(intent, 0)
            .mapNotNull { entry ->
                val info = entry.activityInfo ?: return@mapNotNull null
                InstalledApp(
                    label = entry.loadLabel(pm).toString(),
                    packageName = info.packageName,
                    flags = info.applicationInfo?.flags ?: 0,
                )
            }
            .distinctBy { it.packageName to it.label }
    }

    private fun publishInventory(fresh: List<InstalledApp>, localeTag: String, timestamp: Long) {
        val changed = synchronized(appCacheLock) {
            val prev = cachedInventory
            cachedInventory = fresh
            cachedInventoryAt = timestamp
            cachedLocale = localeTag
            inFlightInventory = null
            prev != null && prev != fresh
        }
        if (changed) invalidateHomeCache()
    }

    fun warmApps() {
        runCatching { apps() }
    }

    /** Started from the accessibility service, which may open activities from the background. */
    fun launch(app: LauncherApp): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(app.packageName) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    /** Tier-0 zero-read direct jump to an allow-listed Settings sub-page. */
    fun openSystemPage(page: SystemPage): Boolean {
        val action = when (page) {
            SystemPage.WIFI -> Settings.ACTION_WIFI_SETTINGS
            SystemPage.BLUETOOTH -> Settings.ACTION_BLUETOOTH_SETTINGS
            SystemPage.NETWORK -> Settings.ACTION_WIRELESS_SETTINGS
            SystemPage.DISPLAY -> Settings.ACTION_DISPLAY_SETTINGS
            SystemPage.STORAGE -> Settings.ACTION_INTERNAL_STORAGE_SETTINGS
            SystemPage.SOUND -> Settings.ACTION_SOUND_SETTINGS
            SystemPage.LOCATION -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            SystemPage.DATE -> Settings.ACTION_DATE_SETTINGS
            SystemPage.APPS -> Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS
            SystemPage.ACCESSIBILITY -> Settings.ACTION_ACCESSIBILITY_SETTINGS
            SystemPage.BATTERY -> Settings.ACTION_BATTERY_SAVER_SETTINGS
            SystemPage.LANGUAGE -> Settings.ACTION_LOCALE_SETTINGS
            SystemPage.SYNC -> Settings.ACTION_SYNC_SETTINGS
            SystemPage.SECURITY -> Settings.ACTION_SECURITY_SETTINGS
            SystemPage.PRIVACY -> Settings.ACTION_PRIVACY_SETTINGS
            SystemPage.INPUT -> Settings.ACTION_INPUT_METHOD_SETTINGS
            SystemPage.NFC -> Settings.ACTION_NFC_SETTINGS
            SystemPage.CAST -> Settings.ACTION_CAST_SETTINGS
            SystemPage.CAPTIONS -> Settings.ACTION_CAPTIONING_SETTINGS
            SystemPage.PRINT -> Settings.ACTION_PRINT_SETTINGS
            SystemPage.ABOUT -> Settings.ACTION_DEVICE_INFO_SETTINGS
            SystemPage.NOTIFICATIONS -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Settings.ACTION_ALL_APPS_NOTIFICATION_SETTINGS
            } else {
                Settings.ACTION_SETTINGS
            }
        }
        val intent = Intent(action)
            .setPackage(page.pkg)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // NEW_TASK alone may bring back the other Settings panel at the top of the task.
        if (page == SystemPage.DISPLAY || page == SystemPage.SOUND)
            intent.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        if (intent.resolveActivity(context.packageManager)?.packageName != page.pkg) return false
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    internal fun resolveRoute(route: gg.ogzkl.musehand.core.command.DirectRoute, uri: String): Intent? {
        if (!route.accepts(uri)) return null
        val view = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(uri))
            .setPackage(route.pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val info = context.packageManager.resolveActivity(view, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo
            ?: return null
        if (info.packageName != route.pkg || !info.exported || !info.enabled || info.permission != null) return null
        return view.setClassName(route.pkg, info.name)
    }

    fun openRoute(route: gg.ogzkl.musehand.core.command.DirectRoute, uri: String): Boolean {
        val view = resolveRoute(route, uri) ?: return false
        return try {
            context.startActivity(view)
            true
        } catch (_: android.content.ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    fun homePackages(): Set<String> = homePackagesDetailed().first

    internal fun homePackagesDetailed(): Pair<Set<String>, Boolean> {
        val now = android.os.SystemClock.uptimeMillis()
        cachedHome?.takeIf { now - cachedHomeAt in 0..HOME_CACHE_TTL_MS }?.let { return it to true }
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val pm = context.packageManager
        val default = pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
        // Skip full launcher enumeration whenever a single default Home package is resolved.
        val resolved = if (default != null && default != "android") {
            setOf(default)
        } else {
            pm.queryIntentActivities(intent, 0).map { it.activityInfo.packageName }.toSet()
        }
        cachedHome = resolved
        cachedHomeAt = now
        return resolved to false
    }

    fun invalidateHomeCache() = Companion.invalidateHomeCache()

    companion object {
        private const val APPS_CACHE_TTL_MS = 30_000L
        private const val HOME_CACHE_TTL_MS = 60_000L
        private val appCacheLock = Any()
        @Volatile private var cachedInventory: List<InstalledApp>? = null
        @Volatile private var cachedInventoryAt: Long = 0L
        @Volatile private var cachedLocale: String = ""
        private var inFlightInventory: CompletableDeferred<List<InstalledApp>>? = null
        @Volatile private var cachedHome: Set<String>? = null
        @Volatile private var cachedHomeAt: Long = 0L

        fun invalidateHomeCache() {
            cachedHome = null
            cachedHomeAt = 0L
        }

        internal fun clearCacheForTest() {
            synchronized(appCacheLock) {
                cachedInventory = null
                cachedInventoryAt = 0L
                cachedLocale = ""
                inFlightInventory = null
            }
            invalidateHomeCache()
        }
    }
}
