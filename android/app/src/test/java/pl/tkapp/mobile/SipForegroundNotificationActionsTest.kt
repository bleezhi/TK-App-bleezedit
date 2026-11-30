package pl.tkapp.mobile

import org.junit.Assert.assertEquals
import org.junit.Test

class SipForegroundNotificationActionsTest {
    @Test
    fun incomingCallOffersAnswerAndDecline() {
        assertEquals(
            listOf(SipNotificationAction.ANSWER, SipNotificationAction.DECLINE),
            SipForegroundNotificationActions.forState(
                SipUiState(callPhase = "incoming", incoming = true)
            )
        )
    }

    @Test
    fun outgoingCallOffersCancelBeforeItConnects() {
        assertEquals(
            listOf(SipNotificationAction.CANCEL),
            SipForegroundNotificationActions.forState(SipUiState(callPhase = "connecting"))
        )
        assertEquals(
            listOf(SipNotificationAction.CANCEL),
            SipForegroundNotificationActions.forState(SipUiState(callPhase = "ringing"))
        )
    }

    @Test
    fun connectedCallOffersHangUp() {
        assertEquals(
            listOf(SipNotificationAction.HANG_UP),
            SipForegroundNotificationActions.forState(
                SipUiState(callPhase = "connected", confirmed = true)
            )
        )
    }

    @Test
    fun idleAndRegistrationStatesHaveNoCallActions() {
        assertEquals(
            emptyList<SipNotificationAction>(),
            SipForegroundNotificationActions.forState(SipUiState())
        )
        assertEquals(
            emptyList<SipNotificationAction>(),
            SipForegroundNotificationActions.forState(SipUiState(registered = true))
        )
    }
}
