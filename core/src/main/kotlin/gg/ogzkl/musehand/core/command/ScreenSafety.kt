// SPDX-License-Identifier: Apache-2.0
package gg.ogzkl.musehand.core.command

/**
 * Page-level safety gate for remote Muse sessions.
 * Password managers, 2FA authenticators, system permission dialogs and PayPay always require human takeover;
 * WeChat, Alipay and banking apps are protected at the page level (payment/transfer/password/biometric cues)
 * and may additionally be blocked whole-app by the owner via [OwnerPolicy.blockedPackages].
 * Local matching only — never put matched strings or account details into diagnostics.
 */
object ScreenSafety {
    private val privateApps = setOf(
        "jp.ne.paypay.android.app",
        "com.azure.authenticator", "com.google.android.apps.authenticator2",
        "com.x8bit.bitwarden", "com.onepassword.android", "com.agilebits.onepassword",
        "com.lastpass.lpandroid", "com.kunzisoft.keepass.free",
        "com.android.permissioncontroller", "com.google.android.permissioncontroller",
    )
    private val highRisk = Regex(
        """确认支付|立即支付|立即付款|付款码|收银台|确认转账|转账金额|转账给|向商家付款|免密支付|支付密码|输入支付密码|输入密码|指纹验证|指纹支付|人脸验证|刷脸支付|身份验证|允许此应用|認証コード|支払いを確定|パスワードを入力|\b(otp|pay now|confirm payment|confirm transfer|enter (your )?(password|pin)|verify your identity|use fingerprint)\b""",
        RegexOption.IGNORE_CASE,
    )

    fun privateWindow(packages: Collection<String>, active: String?) =
        active in privateApps || packages.any { it in privateApps }

    /**
     * Yellow-tier irreversible external communication, publishing, permanent deletion or order submission actions.
     * Require explicit owner confirmation on-device without auto-approve countdowns.
     */
    private val yellowRisk = Regex(
        """^(发送|群发|发表|发布|发帖|转发|提交订单|确认下单|立即购买|确认购买|立即下单|下单|确认删除|永久删除|彻底删除|清空|清空聊天记录|注销账号|注销|解除绑定|解绑|送信|投稿|注文を確定|完全に削除|send|publish|post|forward|place order|buy now|confirm order|delete permanently|clear all|deactivate)$""",
        RegexOption.IGNORE_CASE,
    )

    fun yellowAction(item: ScreenItem?): String? {
        if (item == null || item.editable || item.password) return null
        val label = item.text.ifBlank { item.description.orEmpty() }.trim()
        if (label.isEmpty() || label.length > 32) return null
        return label.takeIf { yellowRisk.matches(it) }
    }

    fun risky(items: List<ScreenItem>) = ScreenItems.protected(items) || items.any {
        highRisk.containsMatchIn(it.text) || highRisk.containsMatchIn(it.description.orEmpty()) ||
            highRisk.containsMatchIn(it.placeholder.orEmpty())
    }
}

internal class HumanRequired(val source: String = "visual_risk", val auth: Boolean = false) : Exception()
internal class OwnerDeclined(val label: String, val alreadyDeclined: Boolean = false) : Exception()
