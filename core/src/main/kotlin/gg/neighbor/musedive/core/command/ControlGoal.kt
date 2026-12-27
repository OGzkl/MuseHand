package gg.neighbor.musedive.core.command

import kotlinx.serialization.json.*
import gg.neighbor.musedive.core.link.LinkResult

internal data class ControlGoal(val item: ScreenItem, val desired: Boolean?) {
    fun matches(s: ScreenSnapshot): Boolean {
        if (s.incomplete || s.protectedContent || s.isLoading() || s.packageName!=item.app) return false
        val found=s.items.filter { it.app==item.app && it.text==item.text && it.role==item.role &&
            it.resourceId==item.resourceId }
        return if (desired==null) found.isEmpty() else found.singleOrNull()?.let {
            it.windowId==item.windowId && it.checked==desired
        } == true
    }

    companion object {
        fun resolve(p:Params, s:ScreenSnapshot, item:ScreenItem?): ControlGoal? {
            if (item==null || !item.enabled || !item.clickable || item.editable || item.password ||
                item.app==null || item.app!=s.packageName || item.text.isBlank() || s.isLoading() ||
                ScreenSafety.risky(s.items) || ScreenSafety.privateWindow(s.visiblePackages,item.app) ||
                s.items.count { it.text==item.text }!=1 || p.has("double") || p.has("long_press_ms")) return null
            if (p.has("desired_checked")) {
                if (p.has("dismiss_popup") || item.role?.substringAfterLast('.')?.lowercase() !in
                    setOf("switch","checkbox","togglebutton")) return null
                return ControlGoal(item,p.flag("desired_checked") ?: return null)
            }
            if (p.flag("dismiss_popup")!=true || item.dialogPart!="android:id/button2" ||
                item.text.lowercase() !in setOf("稍后再说","以后再说","not now","maybe later") ||
                s.items.none { it.dialogPart=="android:id/alertTitle" &&
                    it.text.lowercase() in setOf("版本更新","发现新版本","update available","rate this app","给应用评分") }) return null
            return ControlGoal(item,null)
        }
    }
}
