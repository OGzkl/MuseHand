package gg.ogzkl.musehand

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A delayed acknowledgement or completion cannot affect a newer turn. */
internal class PendingMuse {
    private var current: Any? = null
    private val visible = MutableStateFlow(false)
    val accepted = visible.asStateFlow()

    @Synchronized fun begin(): Any {
        visible.value = false
        return Any().also { current = it }
    }

    @Synchronized fun accept(token: Any) {
        if (current === token) visible.value = true
    }

    @Synchronized fun finish(token: Any) {
        if (current === token) clear()
    }

    @Synchronized fun clear() {
        current = null
        visible.value = false
    }
}
