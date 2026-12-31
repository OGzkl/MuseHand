// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.ui

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import gg.ogzkl.musehand.a11y.PilotAccessibilityService
import gg.ogzkl.musehand.museHand
import gg.ogzkl.musehand.ui.perf.UiPerfMonitor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Setup progress read from the live state each time (as the iPhone's SetupProgress), never from stored flags. */
data class SetupState(
    val agreed: Boolean,
    val accessibility: Boolean,
    val microphone: Boolean,
    val notifications: Boolean,
    val battery: Boolean,
    val paired: Boolean,
) {
    /** Enough for Muse to use the phone; the rest only makes it nicer. */
    val essentials: Boolean get() = agreed && accessibility && paired

    companion object {
        /** Fast in-memory snapshot for initial composition without Binder IPC stalls (P0-10). */
        fun readFast(context: Context): SetupState = SetupState(
            agreed = context.museHand.prefs.agreed.value,
            accessibility = PilotAccessibilityService.current != null,
            microphone = granted(context, Manifest.permission.RECORD_AUDIO),
            notifications = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                granted(context, Manifest.permission.POST_NOTIFICATIONS),
            battery = false,
            paired = context.museHand.pairing.paired.value,
        )

        /** Full live system-service query executed off the UI thread (P0-10). */
        suspend fun readAsync(context: Context): SetupState = withContext(Dispatchers.IO) {
            UiPerfMonitor.trace("Root.setup") { read(context) }
        }

        fun read(context: Context): SetupState {
            val power = context.getSystemService(PowerManager::class.java)
            return SetupState(
                agreed = context.museHand.prefs.agreed.value,
                accessibility = accessibilityOn(context),
                microphone = granted(context, Manifest.permission.RECORD_AUDIO),
                notifications = context.getSystemService(NotificationManager::class.java).areNotificationsEnabled() &&
                    (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                        granted(context, Manifest.permission.POST_NOTIFICATIONS)),
                battery = power.isIgnoringBatteryOptimizations(context.packageName),
                paired = context.museHand.pairing.paired.value,
            )
        }

        fun accessibilityOn(context: Context): Boolean {
            if (PilotAccessibilityService.current != null) return true
            val ours = ComponentName(context, PilotAccessibilityService::class.java)
            return context.getSystemService(AccessibilityManager::class.java)
                .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .any { it.resolveInfo.serviceInfo.let { s -> ComponentName(s.packageName, s.name) } == ours }
        }

        private fun granted(context: Context, permission: String) =
            context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }
}

/** Settings screens the setup opens. */
object SettingsLinks {
    fun accessibility() = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
    fun appInfo(context: Context) = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + context.packageName))
    fun battery() = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
    fun defaultApps() = Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)

    fun open(context: Context, intent: Intent) {
        runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
    }
}
