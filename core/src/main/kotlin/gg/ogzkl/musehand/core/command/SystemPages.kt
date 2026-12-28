// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

/**
 * Safe read-only Android Settings sub-pages reachable directly via system Intent (Tier 0 zero-read bypass).
 * No arbitrary URIs or user-supplied Intents are allowed.
 */
enum class SystemPage(val wire: String, val pkg: String, val aliases: Set<String>) {
    WIFI("wifi", "com.android.settings", setOf("wifi", "wi-fi", "wlan", "wifi设置", "wi-fi设置", "wlan设置", "无线网络","无线网络设置", "无线局域网设置")),
    BLUETOOTH("bluetooth", "com.android.settings", setOf("bluetooth", "bt", "蓝牙","蓝牙设置", "蓝牙页面")),
    NETWORK("network", "com.android.settings", setOf("network", "mobile_network", "cellular", "移动网络", "网络和互联网", "网络设置", "蜂窝网络")),
    DISPLAY("display", "com.android.settings", setOf("display", "brightness", "显示设置", "显示与亮度", "亮度设置")),
    STORAGE("storage", "com.android.settings", setOf("storage", "存储空间", "存储设置")),
    SOUND("sound", "com.android.settings", setOf("sound", "volume", "声音设置", "声音与振动", "音量设置")),
    LOCATION("location", "com.android.settings", setOf("location", "gps", "定位设置", "位置信息","定位服务","位置信息设置", "位置设置")),
    DATE("date", "com.android.settings", setOf("date", "time", "date_time", "日期和时间", "日期时间设置","日期和时间设置", "时间设置")),
    APPS("apps", "com.android.settings", setOf("apps", "applications", "应用管理", "应用列表")),
    ACCESSIBILITY("accessibility", "com.android.settings", setOf("accessibility", "a11y", "无障碍","无障碍设置", "辅助功能设置")),
    BATTERY("battery", "com.android.settings", setOf("battery", "power", "电池","电池设置", "省电设置", "电量和性能")),
    LANGUAGE("language", "com.android.settings", setOf("language", "语言设置")),
    SYNC("sync", "com.android.settings", setOf("sync", "同步设置")),
    SECURITY("security", "com.android.settings", setOf("security", "安全设置", "安全与隐私")),
    PRIVACY("privacy", "com.android.settings", setOf("privacy", "隐私设置")),
    ABOUT("about", "com.android.settings", setOf("about", "device_info", "关于手机", "关于本机", "设备信息")),
    NOTIFICATIONS("notifications", "com.android.settings", setOf("notifications", "notification", "通知设置", "通知管理")),
    INPUT("input", "com.android.settings", setOf("keyboard", "输入法设置", "キーボード設定")),
    NFC("nfc", "com.android.settings", setOf("nfc设置", "nfc設定")),
    CAST("cast", "com.android.settings", setOf("投屏设置", "キャスト設定")),
    CAPTIONS("captions", "com.android.settings", setOf("字幕设置", "字幕設定")),
    PRINT("print", "com.android.settings", setOf("打印设置", "印刷設定"));

    companion object {
        /** Parse explicit `page` parameter (accepts canonical names and aliases). */
        fun parse(raw: String?): SystemPage? {
            if (raw.isNullOrBlank()) return null
            val key = ScreenText.fold(raw).replace(" ", "")
            val stripped = key.removePrefix("settings:").removePrefix("com.android.settings/")
            return entries.firstOrNull { it.wire == stripped || stripped in it.aliases }
        }

        /** Parse from `phone.open`'s `name` only when explicitly prefixed (`settings:<page>`) or unambiguous CJK settings phrase. */
        fun fromOpenName(raw: String?): SystemPage? {
            if (raw.isNullOrBlank()) return null
            val key = ScreenText.fold(raw).replace(" ", "")
            if (key.startsWith("settings:") || key.startsWith("com.android.settings/")) return parse(key)
            // Only match multi-char unambiguous CJK sub-page names so generic English app names are never hijacked.
            if (key.any { it.code > 0x7F }) return entries.firstOrNull { key in it.aliases }
            return null
        }
    }
}
