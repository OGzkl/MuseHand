package gg.ogzkl.musehand.core.command

import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select

enum class OwnerDecision {
    NONE, ALLOWED, DENIED;

    companion object {
        fun permissionController(pkg: String?) =
            pkg == "com.android.permissioncontroller" || pkg == "com.google.android.permissioncontroller"

        fun button(id: String?) = when (id?.substringAfterLast('/')) {
            "permission_allow_button", "permission_allow_foreground_only_button",
            "permission_allow_always_button", "permission_allow_one_time_button" -> ALLOWED
            "permission_deny_button", "permission_deny_and_dont_ask_again_button" -> DENIED
            else -> NONE
        }
    }
}

internal enum class Recovery { MANUAL, AUTO, DENIED, STOP }

/** Only monitor local evidence. No gestures, screenshots, credential logging or cloud calls. */
internal class OwnerRecovery(
    private val phone: PhoneActions, private val owner: () -> OwnerPolicy,
    private val clock: Clock, private val valid: () -> Boolean,
) {
    private val origin = phone.activePackage()
    private val initial = phone.visiblePackages()
    private val controller = initial.any(OwnerDecision::permissionController)

    private data class Page(val pkg: String, val window: Int, val rotation: Int, val signature: Int)

    private suspend fun sample(auto: Boolean): Page? {
        val pkg = phone.activePackage() ?: return null
        val visible = phone.visiblePackages()
        val window = phone.windowId()
        val rotation = phone.rotation()
        val event = phone.lastEventMs()
        if (!valid() || window < 0 || pkg !in visible || owner().blocksAny(visible) ||
            ScreenSafety.privateWindow(visible,pkg)) return null
        if (auto && (pkg !in initial || (!controller && origin != pkg) ||
            pkg in phone.homePackages() || pkg == "com.android.systemui")) return null
        val snap = phone.ownerSnapshot() ?: return null
        if (!valid() || snap.incomplete || snap.packageName != pkg || snap.visiblePackages != visible ||
            snap.activeWindow?.let { it != window } == true || snap.isLoading() || snap.keyboardVisible ||
            snap.items.none { it.text.isNotBlank() && (it.app == null || it.app == pkg) } ||
            snap.items.any { it.isActiveInput() || retry.containsMatchIn(it.text) } ||
            phone.activePackage() != pkg || phone.visiblePackages() != visible || owner().blocksAny(visible) ||
            window != phone.windowId() || rotation != phone.rotation() || event != phone.lastEventMs()) return null
        try { snap.checkSafety() } catch (_: HumanRequired) { return null }
        if (auto && (snap.visualFallbackSuggested || snap.items.any {
                it.dialogPart != null || it.editable || ScreenSafety.yellowAction(it) != null ||
                    ambiguous.containsMatchIn(it.text) || ambiguous.containsMatchIn(it.description.orEmpty())
            })) return null
        return Page(pkg,window,rotation,TreeSignature.structural(snap))
    }

    private suspend fun observe(): Recovery {
        while (valid()) {
            val event = phone.lastEventMs()
            if (phone.ownerDecision() == OwnerDecision.DENIED) return Recovery.DENIED
            if (!controller || phone.ownerDecision() == OwnerDecision.ALLOWED) {
                val page = sample(true)
                if (page != null) {
                    delay(250)
                    if (valid() && event == phone.lastEventMs() && page == sample(true) && event == phone.lastEventMs() &&
                        (!controller || phone.ownerDecision() == OwnerDecision.ALLOWED)) return Recovery.AUTO
                    continue
                }
            }
            phone.awaitChange(clock,event,450)
            // Bound repeated reads even on a noisy page or a synchronous event source.
            delay(50)
        }
        return Recovery.STOP
    }

    suspend fun waitFor(risk: HumanRequired, prompt: suspend () -> Boolean): Recovery = coroutineScope {
        val card = async(start = CoroutineStart.UNDISPATCHED) { prompt() }
        val monitor = async {
            if (risk.auth || controller && risk.source == "private_window") observe() else awaitCancellation()
        }
        try {
            select {
                card.onAwait { accepted ->
                    monitor.cancelAndJoin()
                    if (accepted && sample(false) != null) Recovery.MANUAL else Recovery.STOP
                }
                monitor.onAwait { it }
            }
        } finally {
            card.cancel()
            monitor.cancel()
        }
    }

    companion object {
        private val auth = Regex("输入密码|验证码|指纹验证|人脸验证|身份验证|認証コード|パスワード|verification code|enter password|\\botp\\b", RegexOption.IGNORE_CASE)
        private val payment = Regex("支付|付款|转账|收银|交易|payment|transfer|pay now", RegexOption.IGNORE_CASE)
        private val ambiguous = Regex("请登录|重新登录|立即登录|登录失败|未登录|取消登录|授权失败|未授权|拒绝授权|验证取消|验证未通过|密码有误|登录已取消|sign in|log in|unauthorized|access denied|authentication failed", RegexOption.IGNORE_CASE)
        private val retry = Regex("验证失败|密码错误|密码不正确|重新输入|重试|登录失败|验证码|已拒绝|取消验证|未通过|try again|incorrect|denied|failed|cancelled", RegexOption.IGNORE_CASE)

        fun authChallenge(s: ScreenSnapshot) = !s.protectedContent &&
            s.items.none { payment.containsMatchIn(it.text) || payment.containsMatchIn(it.description.orEmpty()) } &&
            s.items.any { it.password || auth.containsMatchIn(it.text) || auth.containsMatchIn(it.description.orEmpty()) }
    }
}
