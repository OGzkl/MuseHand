package gg.ogzkl.musehand.core.command

import kotlinx.serialization.json.*

internal object PageIntentResolver {
    private val parent=mapOf("护眼模式" to SystemPage.DISPLAY, "屏幕刷新率" to SystemPage.DISPLAY,
        "字体大小" to SystemPage.DISPLAY, "自动旋转" to SystemPage.DISPLAY, "深色模式" to SystemPage.DISPLAY,
        "自动时区" to SystemPage.DATE, "双时钟" to SystemPage.DATE, "闹钟音量" to SystemPage.SOUND)
    private val labels=mapOf(
        "wifi" to "WLAN|Wi-Fi|无线网络|无线局域网",
        "bluetooth" to "蓝牙|Bluetooth",
        "display" to "显示与亮度|显示|Display|屏幕亮度",
        "storage" to "存储空间|存储|Storage|存储空间管理",
        "sound" to "声音与振动|声音和振动|声音|Sound|音量调节",
        "location" to "位置信息|定位服务|位置|Location",
        "date" to "日期和时间|日期与时间|Date & time",
        "apps" to "应用管理|管理应用|Apps",
        "accessibility" to "无障碍|辅助功能|Accessibility",
        "battery" to "省电与电池|省电模式|电池|Battery|Battery Saver",
        "language" to "语言|语言与输入法|Languages",
        "notifications" to "应用通知|通知管理|Notifications|通知与状态栏",
        "sync" to "账号与同步|同步|Accounts|アカウント",
        "about" to "关于手机|关于本机|设备信息|About phone|About device|デバイス情報",
        "security" to "安全|安全设置|Security|セキュリティ",
        "privacy" to "隐私|隐私设置|Privacy|プライバシー",
        "network" to "网络和互联网|网络与互联网|Network & internet|ネットワークとインターネット",
        "input" to "输入法|屏幕键盘|虚拟键盘|On-screen keyboard|Virtual keyboard|画面キーボード",
        "nfc" to "NFC|NFC 设置|NFC設定",
        "cast" to "投屏|无线投屏|Cast|キャスト",
        "captions" to "字幕|字幕偏好设置|Captions|Caption preferences|字幕の設定",
        "print" to "打印|Printing|印刷"
    )
    fun parentOf(name:String?)=parent[name]
    fun homepageRow(name:String?)=name in setOf("我的设备","关于手机","省电与电池","通知与状态栏")
    fun reserved(name:String?)=name?.lowercase() in setOf("wifi","wi-fi","wlan","battery","location","bluetooth","accessibility","storage","notifications")
    fun resolve(name:String?)=SystemPage.fromOpenName(name) ?: parentOf(name) ?:
        if (reserved(name)) SystemPage.parse(name) else null

    fun annotate(phone:PhoneActions,s:ScreenSnapshot?,out:MutableMap<String,JsonElement>,settled:Boolean) {
        if (out["via"]!=JsonPrimitive("system_intent")) return
        val page=SystemPage.parse((out["page"] as? JsonPrimitive)?.content) ?: return
        val window=phone.windowId()
        val items=s?.items.orEmpty().filter { it.app==s?.packageName && it.windowId==window &&
            !it.password && !it.editable }
        val aliases=labels[page.wire].orEmpty().split('|').map(ScreenText::fold)
        val match=s!=null && !s.incomplete && !s.protectedContent && !s.isLoading() && settled &&
            s.packageName==phone.activePackage() && phone.trustedDestination(page,s.packageName) &&
            items.any { !it.text.isBlank() && ScreenText.fold(it.text) in aliases &&
                (it.resourceId?.contains("action_bar_title")==true || (it.listKey==null && it.top<s.height*.25 && !it.clickable)) }
        out["page_verified"]=JsonPrimitive(match)
        if (s?.packageName!=null && phone.trustedDestination(page,s.packageName)) out["package"]=JsonPrimitive(s.packageName)
        val leaf=(out["target_label"] as? JsonPrimitive)?.content
        if (!match || (leaf!=null && items.none { it.text==leaf })) {
            out["outcome"]=JsonPrimitive("foreground_only")
            out["reason"]=JsonPrimitive(if(match) "parent_only" else "page_unconfirmed")
            out["next"]=JsonPrimitive(if(match) "read_list_with_stop_text" else "verify_destination")
        }
    }
}
