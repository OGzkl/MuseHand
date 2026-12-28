// SPDX-License-Identifier: Apache-2.0
package gg.ogzkl.musehand.core.command

/** Coarse local page evidence, never a claim that the requested destination or product matches. */
internal object ResultSignals {
    private val price = Regex("""(?:[¥￥]\s*\d|\d+(?:\.\d+)?\s*元)""")
    private val time = Regex("""\d+\s*(?:分钟|小时)""")
    private val distance = Regex("""\d+\s*(?:公里|千米|米)""")
    fun read(s: ScreenSnapshot): String? {
        if (s.incomplete || s.protectedContent || s.items.any { it.password } ||
            ScreenSafety.privateWindow(s.visiblePackages, s.packageName) || ScreenSafety.risky(s.items)) return null
        val texts = s.items.asSequence().filter { it.app == s.packageName && !it.hint && !it.editable }
            .take(400).map { it.text.take(128) }.toList()
        return when (s.packageName) {
            "com.autonavi.minimap", "com.baidu.BaiduMap", "com.tencent.map" ->
                if (texts.any(time::containsMatchIn) && texts.any(distance::containsMatchIn)) "route" else null
            "com.jingdong.app.mall", "com.taobao.taobao", "com.xunmeng.pinduoduo" ->
                if (texts.any(price::containsMatchIn)) "quote" else null
            else -> null
        }
    }
}
