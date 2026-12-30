package gg.ogzkl.musehand.a11y

import android.graphics.Rect
import android.view.accessibility.AccessibilityWindowInfo

internal object TreeContract {
    fun required(w: AccessibilityWindowInfo) = w.isActive || w.isFocused ||
        w.type == AccessibilityWindowInfo.TYPE_APPLICATION

    fun edgeBar(w: AccessibilityWindowInfo, app:String?, active:String?, bounds:Rect, height:Int) =
        w.type == AccessibilityWindowInfo.TYPE_SYSTEM && !w.isActive && !w.isFocused &&
            app == "com.android.systemui" && active != app &&
            (bounds.top == 0 && bounds.bottom <= (height * .08).toInt() ||
                bounds.bottom >= height - 4 && bounds.height() <= (height * .09).toInt())

    fun dialog(id:String?) = id?.takeIf { it == "android:id/alertTitle" || it == "android:id/button2" }

    fun notification(app:String?, active:String?, window:Int?, current:Int?, editable:Boolean, text:String) =
        app=="com.android.systemui" && active!=app && window!=current && !editable &&
            (text.contains("通知：") || text.contains(" notification: ",ignoreCase=true))
}
