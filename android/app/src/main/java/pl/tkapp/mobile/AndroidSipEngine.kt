package pl.tkapp.mobile

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.pjsip.pjsua2.Account
import org.pjsip.pjsua2.AccountConfig
import org.pjsip.pjsua2.AudioMedia
import org.pjsip.pjsua2.AuthCredInfo
import org.pjsip.pjsua2.Call
import org.pjsip.pjsua2.CallInfo
import org.pjsip.pjsua2.CallOpParam
import org.pjsip.pjsua2.CodecInfoVector2
import org.pjsip.pjsua2.Endpoint
import org.pjsip.pjsua2.EpConfig
import org.pjsip.pjsua2.OnCallMediaStateParam
import org.pjsip.pjsua2.OnCallStateParam
import org.pjsip.pjsua2.OnIncomingCallParam
import org.pjsip.pjsua2.OnRegStateParam
import org.pjsip.pjsua2.TransportConfig
import org.pjsip.pjsua2.pjmedia_type
import org.pjsip.pjsua2.pjsip_inv_state
import org.pjsip.pjsua2.pjsip_status_code
import org.pjsip.pjsua2.pjsip_transport_type_e
import org.pjsip.pjsua2.pjsua_call_media_status

/**
 * PJSUA2-backed Android SIP lifecycle.
 *
 * This mirrors the desktop profile: UDP transport, Digest authentication,
 * 16 kHz mono audio, 20 ms frames, and the same codec preference order.
 * The endpoint is owned by SipForegroundService, so it remains alive across
 * activity recreation and backgrounding while the service process is running.
 */
data class SipUiState(
    val registered: Boolean = false,
    val registrationText: String = "Rozłączono",
    val registrationCode: Int = 0,
    val callPhase: String = "idle",
    val peer: String = "",
    val incoming: Boolean = false,
    val confirmed: Boolean = false,
    val muted: Boolean = false,
    val speaker: Boolean = false,
    val audioRoute: CallAudioRoute = CallAudioRoute.DEFAULT,
    val availableAudioRoutes: Set<CallAudioRoute> = setOf(CallAudioRoute.DEFAULT, CallAudioRoute.SPEAKER),
    val error: String? = null
)

class AndroidSipEngine(
    private val audioRoutes: AudioRouteController
) {
    private val main = Handler(Looper.getMainLooper())

    private var listener: ((SipUiState) -> Unit)? = null
    private var state = SipUiState()
    private var endpoint: Endpoint? = null
    private var account: TkAccount? = null
    private var activeCall: TkCall? = null
    private var captureMedia: AudioMedia? = null
    private var playbackMedia: AudioMedia? = null
    private var callAudio: AudioMedia? = null
    private var incomingCall = false
    private var confirmed = false
    private var generation = 0
    private var currentServer = TkSipProfile.server
    private var currentPort = TkSipProfile.port
    private var callStartedAtEpochMs = 0L
    private var callConnectedAtElapsedMs = 0L
    private var outgoingTimeout: Runnable? = null
    private var outgoingTimedOut = false
    private var callFinishedListener: ((CallRecord) -> Unit)? = null

    init {
        audioRoutes.setListener { snapshot ->
            val applySnapshot = {
                update {
                    it.copy(
                        audioRoute = snapshot.route,
                        availableAudioRoutes = snapshot.availableRoutes,
                        speaker = snapshot.route == CallAudioRoute.SPEAKER
                    )
                }
            }
            if (onMainThread()) applySnapshot() else main.post { applySnapshot() }
        }
    }

    fun setListener(value: ((SipUiState) -> Unit)?) {
        listener = value
        value?.invoke(state)
    }

    fun currentState(): SipUiState = state

    fun setCallFinishedListener(value: ((CallRecord) -> Unit)?) {
        callFinishedListener = value
    }

    fun connect(config: SipAccount) {
        if (!onMainThread()) {
            main.post { connect(config) }
            return
        }
        if (activeCall != null) {
            update { it.copy(error = "Najpierw zakończ trwające połączenie.") }
            return
        }
        if (endpoint != null) destroyEndpoint()

        val username = config.username.trim()
        val password = config.password
        val identityDomain = config.identityDomain.trim()
        val authUsername = TkSipProfile.authUsername(config)
        if (!SipInputRules.isValidUsername(username)) {
            update { it.copy(error = "Wpisz poprawny login SIP.") }
            return
        }
        if (password.isEmpty()) {
            update { it.copy(error = "Wpisz hasło SIP. Hasło nie jest zapisywane na urządzeniu.") }
            return
        }
        if (identityDomain.isNotEmpty() && !SipInputRules.isValidIdentityDomain(identityDomain)) {
            update { it.copy(error = "Nieprawidłowy serwer lub port SIP.") }
            return
        }

        generation++
        currentServer = TkSipProfile.server
        currentPort = TkSipProfile.port
        update {
            it.copy(
                registered = false,
                registrationText = "Uruchamianie SIP…",
                registrationCode = 0,
                callPhase = "idle",
                peer = "",
                incoming = false,
                confirmed = false,
                muted = false,
                speaker = false,
                error = null
            )
        }

        try {
            val ep = Endpoint()
            endpoint = ep
            ep.libCreate()

            val epConfig = EpConfig()
            epConfig.getUaConfig().setUserAgent("TK App/2.0 (Telekomunikacja Kaliska; UDP)")
            epConfig.getUaConfig().setThreadCnt(2)
            epConfig.getLogConfig().setLevel(2)
            epConfig.getLogConfig().setConsoleLevel(0)

            val media = epConfig.getMedConfig()
            media.setClockRate(16000)
            media.setSndClockRate(16000)
            media.setChannelCount(1)
            media.setAudioFramePtime(20)
            media.setNoVad(true)
            media.setEcTailLen(128)

            ep.libInit(epConfig)

            val transport = TransportConfig()
            transport.setPort(0)
            ep.transportCreate(pjsip_transport_type_e.PJSIP_TRANSPORT_UDP, transport)

            val accountConfig = AccountConfig()
            accountConfig.setIdUri(TkSipProfile.identityUri(config))
            accountConfig.getRegConfig().setRegistrarUri(TkSipProfile.registrarUri())
            accountConfig.getRegConfig().setTimeoutSec(300)
            accountConfig.getRegConfig().setRetryIntervalSec(30)
            accountConfig.getRegConfig().setFirstRetryIntervalSec(5)
            accountConfig.getRegConfig().setRegisterOnAdd(true)
            accountConfig.getSipConfig().getAuthCreds().add(
                AuthCredInfo("Digest", "*", authUsername, 0, password)
            )

            // Match the desktop startup order: start the PJSUA endpoint before
            // adding the account so registration callbacks run on a live stack.
            ep.libStart()
            configureCodecs(ep)

            val sipAccount = TkAccount(this)
            account = sipAccount
            sipAccount.create(accountConfig, true)

            captureMedia = ep.audDevManager().getCaptureDevMedia()
            playbackMedia = ep.audDevManager().getPlaybackDevMedia()
            update { it.copy(registrationText = "Rejestracja…", error = null) }
        } catch (error: Exception) {
            destroyEndpoint()
            update {
                it.copy(
                    registered = false,
                    registrationText = "Błąd SIP",
                    registrationCode = 0,
                    error = error.message ?: "Nie udało się uruchomić PJSIP."
                )
            }
        }
    }

    fun disconnect() {
        if (!onMainThread()) {
            main.post { disconnect() }
            return
        }
        if (activeCall != null) {
            update { it.copy(error = "Najpierw zakończ trwające połączenie.") }
            return
        }
        destroyEndpoint()
        update {
            it.copy(
                registered = false,
                registrationText = "Rozłączono",
                registrationCode = 0,
                callPhase = "idle",
                peer = "",
                incoming = false,
                confirmed = false,
                muted = false,
                speaker = false,
                error = null
            )
        }
    }

    fun dial(rawNumber: String) {
        if (!onMainThread()) {
            main.post { dial(rawNumber) }
            return
        }
        val currentAccount = account
        if (currentAccount == null || !state.registered) {
            update { it.copy(error = "Najpierw połącz konto SIP.") }
            return
        }
        if (activeCall != null) {
            update { it.copy(error = "Trwa już rozmowa.") }
            return
        }
        val number = SipInputRules.normalizeDialNumber(rawNumber)
        if (!SipInputRules.isValidDialNumber(number)) {
            update { it.copy(error = "Nieprawidłowy numer telefonu.") }
            return
        }

        try {
            val call = TkCall(this, currentAccount, -1)
            activeCall = call
            incomingCall = false
            confirmed = false
            callStartedAtEpochMs = System.currentTimeMillis()
            callConnectedAtElapsedMs = 0L
            outgoingTimedOut = false
            val params = CallOpParam(true)
            params.getOpt().setAudioCount(1)
            params.getOpt().setVideoCount(0)
            call.makeCall("sip:$number@$currentServer:$currentPort;transport=udp", params)
            scheduleOutgoingTimeout(call)
            update {
                it.copy(
                    callPhase = "connecting",
                    peer = number,
                    incoming = false,
                    confirmed = false,
                    muted = false,
                    error = null
                )
            }
        } catch (error: Exception) {
            cancelOutgoingTimeout()
            activeCall?.let { safeDelete(it) }
            activeCall = null
            callStartedAtEpochMs = 0L
            callConnectedAtElapsedMs = 0L
            update { it.copy(callPhase = "idle", peer = "", error = error.message ?: "Nie udało się rozpocząć połączenia.") }
        }
    }

    fun answer() {
        val call = activeCall ?: return
        if (!incomingCall || confirmed) return
        try {
            val params = CallOpParam(true)
            params.setStatusCode(pjsip_status_code.PJSIP_SC_OK)
            call.answer(params)
            update { it.copy(error = null) }
        } catch (error: Exception) {
            update { it.copy(error = error.message ?: "Nie udało się odebrać połączenia.") }
        }
    }

    fun hangup() {
        val call = activeCall ?: return
        try {
            val params = CallOpParam(true)
            if (incomingCall && !confirmed) {
                params.setStatusCode(pjsip_status_code.PJSIP_SC_DECLINE)
            }
            call.hangup(params)
        } catch (error: Exception) {
            update { it.copy(error = error.message ?: "Nie udało się zakończyć połączenia.") }
        }
    }

    fun setMuted(muted: Boolean) {
        val audio = callAudio
        val capture = captureMedia
        try {
            if (audio != null && capture != null) {
                if (muted) capture.stopTransmit(audio) else capture.startTransmit(audio)
            }
            update { it.copy(muted = muted, error = null) }
        } catch (error: Exception) {
            update { it.copy(error = error.message ?: "Nie udało się zmienić mikrofonu.") }
        }
    }

    fun setSpeakerEnabled(enabled: Boolean) {
        setAudioRoute(if (enabled) CallAudioRoute.SPEAKER else CallAudioRoute.DEFAULT)
    }

    fun setAudioRoute(route: CallAudioRoute) {
        if (!onMainThread()) {
            main.post { setAudioRoute(route) }
            return
        }
        if (!confirmed) return
        try {
            audioRoutes.selectRoute(route)
            update { it.copy(error = null) }
        } catch (error: Exception) {
            update { it.copy(error = error.message ?: "Nie udało się zmienić trasy audio.") }
        }
    }

    fun release() {
        if (!onMainThread()) {
            main.post { release() }
            return
        }
        destroyEndpoint()
        audioRoutes.close()
        update {
            it.copy(
                registered = false,
                registrationText = "Rozłączono",
                registrationCode = 0,
                callPhase = "idle",
                peer = "",
                incoming = false,
                confirmed = false,
                muted = false,
                speaker = false
            )
        }
    }

    private fun scheduleOutgoingTimeout(call: TkCall) {
        cancelOutgoingTimeout()
        val timeout = Runnable {
            if (activeCall !== call || incomingCall || confirmed) return@Runnable
            outgoingTimedOut = true
            try {
                val params = CallOpParam(true)
                params.setStatusCode(pjsip_status_code.PJSIP_SC_REQUEST_TIMEOUT)
                call.hangup(params)
            } catch (error: Exception) {
                update { it.copy(error = error.message ?: "Upłynął czas oczekiwania na odebranie połączenia.") }
            }
        }
        outgoingTimeout = timeout
        main.postDelayed(timeout, OUTGOING_CALL_TIMEOUT_MS)
    }

    private fun cancelOutgoingTimeout() {
        outgoingTimeout?.let(main::removeCallbacks)
        outgoingTimeout = null
    }

    private fun configureCodecs(ep: Endpoint) {
        val codecs: CodecInfoVector2 = ep.codecEnum2()
        for (index in 0 until codecs.size) {
            val id = codecs.get(index).getCodecId()
            val normalized = id.lowercase()
            val priority = when {
                normalized.startsWith("opus/") -> 255
                normalized.startsWith("pcmu/") -> 240
                normalized.startsWith("pcma/") -> 230
                normalized.startsWith("g722/") -> 220
                else -> 0
            }
            ep.codecSetPriority(id, priority.toShort())
        }
    }

    private fun onRegistration(code: Int, reason: String, expiration: Long, callbackGeneration: Int) {
        main.post {
            if (callbackGeneration != generation) return@post
            val registered = code == 200 && expiration > 0
            update {
                it.copy(
                    registered = registered,
                    registrationText = if (registered) "Połączono" else if (code == 0) "Rejestracja…" else "$code $reason",
                    registrationCode = code,
                    error = if (code >= 400 && code != 401 && code != 407) "Rejestracja SIP: $code $reason" else null
                )
            }
        }
    }

    private fun onIncoming(account: TkAccount, callId: Int, callbackGeneration: Int) {
        val call = TkCall(this, account, callId)
        main.post {
            if (callbackGeneration != generation) {
                safeDelete(call)
                return@post
            }
            if (activeCall != null) {
                try {
                    val busy = CallOpParam(true)
                    busy.setStatusCode(pjsip_status_code.PJSIP_SC_BUSY_HERE)
                    call.hangup(busy)
                } catch (_: Exception) {
                }
                safeDelete(call)
                return@post
            }
            activeCall = call
            incomingCall = true
            confirmed = false
            callStartedAtEpochMs = System.currentTimeMillis()
            callConnectedAtElapsedMs = 0L
            outgoingTimedOut = false
            val peer = try { call.getInfo().getRemoteUri() } catch (_: Exception) { "Nieznany numer" }
            try {
                val ringing = CallOpParam(true)
                ringing.setStatusCode(pjsip_status_code.PJSIP_SC_RINGING)
                call.answer(ringing)
            } catch (error: Exception) {
                update { it.copy(error = error.message ?: "Nie udało się odebrać połączenia przychodzącego.") }
            }
            update {
                it.copy(
                    callPhase = "incoming",
                    peer = peer,
                    incoming = true,
                    confirmed = false,
                    muted = false,
                    error = null
                )
            }
        }
    }

    private fun onCallState(
        call: TkCall,
        callState: Int,
        peer: String,
        callbackGeneration: Int
    ) {
        main.post {
            if (callbackGeneration != generation || activeCall !== call) return@post
            when (callState) {
                pjsip_inv_state.PJSIP_INV_STATE_DISCONNECTED -> {
                    val recordPeer = peer.ifBlank { state.peer }.ifBlank { "Nieznany numer" }
                    val startedAt = callStartedAtEpochMs.takeIf { it > 0L } ?: System.currentTimeMillis()
                    val duration = if (callConnectedAtElapsedMs > 0L) {
                        ((SystemClock.elapsedRealtime() - callConnectedAtElapsedMs) / 1000L).coerceAtLeast(0L)
                    } else 0L
                    val record = CallHistoryRecordFactory.create(
                        peer = recordPeer,
                        incoming = incomingCall,
                        confirmed = confirmed,
                        startedAt = startedAt,
                        durationSeconds = duration
                    )
                    val terminalError = if (outgoingTimedOut) "Połączenie nie zostało odebrane w ciągu 60 sekund." else null
                    cancelOutgoingTimeout()
                    disconnectAudio(call)
                    safeDelete(call)
                    activeCall = null
                    incomingCall = false
                    confirmed = false
                    callStartedAtEpochMs = 0L
                    callConnectedAtElapsedMs = 0L
                    outgoingTimedOut = false
                    update {
                        it.copy(
                            callPhase = "idle",
                            peer = "",
                            incoming = false,
                            confirmed = false,
                            muted = false,
                            speaker = false,
                            error = terminalError
                        )
                    }
                    callFinishedListener?.invoke(record)
                }
                pjsip_inv_state.PJSIP_INV_STATE_CONFIRMED -> {
                    if (!confirmed) callConnectedAtElapsedMs = SystemClock.elapsedRealtime()
                    confirmed = true
                    cancelOutgoingTimeout()
                    audioRoutes.beginCall()
                    update {
                        it.copy(
                            callPhase = "connected",
                            peer = peer,
                            incoming = incomingCall,
                            confirmed = true,
                            error = null
                        )
                    }
                }
                else -> {
                    val phase = if (incomingCall) "incoming" else if (callState == pjsip_inv_state.PJSIP_INV_STATE_EARLY) "ringing" else "connecting"
                    update { it.copy(callPhase = phase, peer = peer, error = null) }
                }
            }
        }
    }

    private fun onCallAudio(call: TkCall, audio: AudioMedia, callbackGeneration: Int) {
        main.post {
            if (callbackGeneration != generation || activeCall !== call) return@post
            try {
                val capture = captureMedia ?: endpoint?.audDevManager()?.getCaptureDevMedia()
                    ?: throw IllegalStateException("Brak urządzenia mikrofonu.")
                val playback = playbackMedia ?: endpoint?.audDevManager()?.getPlaybackDevMedia()
                    ?: throw IllegalStateException("Brak urządzenia głośnika.")
                captureMedia = capture
                playbackMedia = playback
                if (!state.muted) capture.startTransmit(audio)
                audio.startTransmit(playback)
                callAudio = audio
                audioRoutes.beginCall()
                update { it.copy(error = null) }
            } catch (error: Exception) {
                update { it.copy(error = error.message ?: "Nie udało się uruchomić audio rozmowy.") }
            }
        }
    }

    private fun disconnectAudio(call: TkCall) {
        val audio = callAudio
        try {
            if (audio != null) {
                captureMedia?.stopTransmit(audio)
                playbackMedia?.let { audio.stopTransmit(it) }
            }
        } catch (_: Exception) {
        }
        callAudio = null
        audioRoutes.endCall()
    }

    private fun destroyEndpoint() {
        generation++
        cancelOutgoingTimeout()
        val ep = endpoint
        try {
            ep?.libDestroy()
        } catch (_: Exception) {
        }
        activeCall?.let { safeDelete(it) }
        activeCall = null
        account?.let { safeDelete(it) }
        account = null
        endpoint?.let { safeDelete(it) }
        endpoint = null
        captureMedia = null
        playbackMedia = null
        callAudio = null
        incomingCall = false
        confirmed = false
        callStartedAtEpochMs = 0L
        callConnectedAtElapsedMs = 0L
        outgoingTimedOut = false
        audioRoutes.endCall()
    }

    private fun update(transform: (SipUiState) -> SipUiState) {
        state = transform(state)
        listener?.invoke(state)
    }

    private fun onMainThread(): Boolean = Looper.myLooper() == Looper.getMainLooper()

    private fun safeDelete(value: Any) {
        try {
            when (value) {
                is Call -> value.delete()
                is Account -> value.delete()
                is Endpoint -> value.delete()
            }
        } catch (_: Exception) {
        }
    }

    private companion object {
        const val OUTGOING_CALL_TIMEOUT_MS = 60_000L
    }

    private class TkAccount(
        private val engine: AndroidSipEngine
    ) : Account() {
        private val callbackGeneration = engine.generation

        override fun onRegState(prm: OnRegStateParam) {
            engine.onRegistration(
                prm.getCode(),
                prm.getReason(),
                prm.getExpiration(),
                callbackGeneration
            )
        }

        override fun onIncomingCall(prm: OnIncomingCallParam) {
            engine.onIncoming(this, prm.getCallId(), callbackGeneration)
        }
    }

    private class TkCall(
        private val engine: AndroidSipEngine,
        account: Account,
        callId: Int
    ) : Call(account, callId) {
        private val callbackGeneration = engine.generation

        override fun onCallState(prm: OnCallStateParam) {
            try {
                val info: CallInfo = getInfo()
                engine.onCallState(
                    this,
                    info.getState(),
                    info.getRemoteUri(),
                    callbackGeneration
                )
            } catch (error: Exception) {
                engine.main.post {
                    if (callbackGeneration == engine.generation) {
                        engine.update { it.copy(error = error.message ?: "Błąd stanu połączenia SIP.") }
                    }
                }
            }
        }

        override fun onCallMediaState(prm: OnCallMediaStateParam) {
            try {
                val info = getInfo()
                val media = info.getMedia()
                for (index in 0 until media.size) {
                    val item = media.get(index)
                    if (item.getType() == pjmedia_type.PJMEDIA_TYPE_AUDIO &&
                        item.getStatus() == pjsua_call_media_status.PJSUA_CALL_MEDIA_ACTIVE
                    ) {
                        engine.onCallAudio(this, getAudioMedia(index), callbackGeneration)
                    }
                }
            } catch (error: Exception) {
                engine.main.post {
                    if (callbackGeneration == engine.generation) {
                        engine.update { it.copy(error = error.message ?: "Błąd konfiguracji audio SIP.") }
                    }
                }
            }
        }
    }
}
