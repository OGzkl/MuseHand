package gg.ogzkl.musehand.core.command

import kotlinx.serialization.json.*
import gg.ogzkl.musehand.core.link.LinkResult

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
        private val invitations = Regex("""欢迎加入[\p{L}\p{N}· ]{1,24}[0-9]+(?:\.[0-9]+){1,3}版本内测""")
        private val sensitive = Regex("支付|购买|扣费|订阅|授权|权限|隐私|协议|登录|验证码|删除|卸载|付款|permission|privacy|sign in|payment|delete|subscribe", RegexOption.IGNORE_CASE)

        private fun canDefer(s: ScreenSnapshot, item: ScreenItem): Boolean {
            val title = s.evidence(item.app,item.windowId).singleOrNull { it.dialogPart=="android:id/alertTitle" }?.text?.trim()?.lowercase() ?: return false
            if (s.items.any { it.checked || it.editable || it.password || it.role in setOf("CheckBox","Switch") ||
                    sensitive.containsMatchIn(it.text) || sensitive.containsMatchIn(it.description.orEmpty()) }) return false
            val button = item.text.trim().lowercase()
            val later = button in setOf("稍后再说","以后再说","稍后提醒","not now","maybe later","later","後で")
            return when (title) {
                "版本更新","发现新版本","更新提示","update available","アップデートのお知らせ" ->
                    later || button in setOf("暂不更新","稍后更新","取消","cancel","キャンセル")
                "rate this app","给应用评分","评价应用" -> later || button == "暂不评价"
                "内测邀请","版本内测邀请","邀请参加内测","beta invitation" -> later || button in setOf("取消","cancel")
                else -> invitations.matches(title) && button == "取消"
            }
        }

        fun resolve(p:Params, s:ScreenSnapshot, item:ScreenItem?): ControlGoal? {
            if (item==null || !item.enabled || !item.clickable || item.editable || item.password ||
                item.app==null || item.app!=s.packageName || item.text.isBlank() || s.isLoading() ||
                ScreenSafety.risky(s.items) || ScreenSafety.privateWindow(s.visiblePackages,item.app) ||
                s.evidence(item.app,item.windowId).count { it.text==item.text }!=1 || p.has("double") || p.has("long_press_ms")) return null
            if (p.has("desired_checked")) {
                if (p.has("dismiss_popup") || item.role?.substringAfterLast('.')?.lowercase() !in
                    setOf("switch","checkbox","togglebutton")) return null
                return ControlGoal(item,p.flag("desired_checked") ?: return null)
            }
            if (p.flag("dismiss_popup")!=true || item.dialogPart!="android:id/button2" ||
                !canDefer(s, item)) return null
            return ControlGoal(item,null)
        }
    }
}
