package pl.tkapp.mobile

/** Actions exposed by the persistent notification for the current SIP call phase. */
internal enum class SipNotificationAction {
    ANSWER,
    DECLINE,
    CANCEL,
    HANG_UP
}

internal object SipForegroundNotificationActions {
    fun forState(state: SipUiState): List<SipNotificationAction> = when (state.callPhase) {
        "incoming" -> listOf(SipNotificationAction.ANSWER, SipNotificationAction.DECLINE)
        "connecting", "ringing" -> listOf(SipNotificationAction.CANCEL)
        "connected" -> listOf(SipNotificationAction.HANG_UP)
        else -> emptyList()
    }
}
