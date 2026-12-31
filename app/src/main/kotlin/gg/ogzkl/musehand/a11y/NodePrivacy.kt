package gg.ogzkl.musehand.a11y

import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo

internal val AccessibilityNodeInfo.privateData: Boolean
    get() = isPassword || (Build.VERSION.SDK_INT >= 34 && isAccessibilityDataSensitive)
