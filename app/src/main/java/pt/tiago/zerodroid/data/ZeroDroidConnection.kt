package pt.tiago.zerodroid.data

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import pt.tiago.zerodroid.enroll.OidcToken
import pt.tiago.zerodroid.CrashLog
import pt.tiago.zerodroid.Perf
import pt.tiago.zerodroid.enroll.EnrollResponse
import pt.tiago.zerodroid.rpc.ClientCaller
import pt.tiago.zerodroid.rpc.ClientIdentity
import pt.tiago.zerodroid.rpc.ConnState
import pt.tiago.zerodroid.rpc.OkHttpWsTransport
import pt.tiago.zerodroid.rpc.RpcClient
import pt.tiago.zerodroid.rpc.WsHandle
import pt.tiago.zerodroid.rpc.WsListener
import pt.tiago.zerodroid.rpc.WsTransport
import pt.tiago.zerodroid.rpc.request
import pt.tiago.zerodroid.security.KeystoreIdentity
import pt.tiago.zerodroid.security.TlsFactory
import pt.tiago.zerodroid.security.TokenVault
import pt.tiago.zerodroid.security.TuiIdentity
import pt.tiago.zerodroid.security.buildCsrPem
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

/** Where the app is in its life: deciding, needs pairing, or paired with a daemon. */
sealed interface AppPhase {
    data object Loading : AppPhase
    data class Unpaired(val notice: String? = null) : AppPhase
    data class Paired(val profile: DaemonProfile) : AppPhase
}

/**
 * The single connection to the paired daemon, owned by the process (not by a screen).
 * Screens observe [state]; the turn keep-alive service holds it open in the background.
 */
object ZeroDroidConnection {
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val _phase = MutableStateFlow<AppPhase>(AppPhase.Loading)
    val phase: StateFlow<AppPhase> = _phase.asStateFlow()
    private val _state = MutableStateFlow<ConnState>(ConnState.Idle)
    val state: StateFlow<ConnState> = _state.asStateFlow()

    private val _restarting = MutableStateFlow(false)
    /** True while a daemon restart this app asked for (config reload) is under way. */
    val restarting: StateFlow<Boolean> = _restarting.asStateFlow()
    private var restartJob: Job? = null
    private val _client = MutableStateFlow<RpcClient?>(null)
    val client: StateFlow<RpcClient?> = _client.asStateFlow()

    /** Last successful `initialize`, kept for display while reconnecting. */
    @Volatile var lastServerVersion: String? = null
        private set

    val rpc = ClientCaller { _client.value }
    val approvals = ApprovalCenter(rpc)
    /** Answers the daemon's `elicitation/create` requests on whatever client is live. */
    private val elicitationTransport = object : ElicitationTransport {
        override fun respond(id: kotlinx.serialization.json.JsonElement, result: kotlinx.serialization.json.JsonElement): Boolean =
            _client.value?.respond(id, result) == true
        override fun respondError(id: kotlinx.serialization.json.JsonElement, code: Int, message: String): Boolean =
            _client.value?.respondError(id, code, message) == true
    }
    val elicitation = ElicitationCenter(elicitationTransport)
    val chats = ChatSessions(rpc, approvals, scope, elicitation = elicitation)
    val sessions = SessionsRepository(rpc)
    val sopGates = SopGates(rpc)
    val sops = pt.tiago.zerodroid.data.sop.SopRepository(rpc)
    val doctor = pt.tiago.zerodroid.data.doctor.DoctorStore(rpc, scope)
    val crons = pt.tiago.zerodroid.data.cron.CronRepository(rpc, pt.tiago.zerodroid.data.config.ConfigRepository(rpc))
    val skills = pt.tiago.zerodroid.data.skills.SkillsRepository(rpc, pt.tiago.zerodroid.data.config.ConfigRepository(rpc))
    val sopEngine = pt.tiago.zerodroid.data.sop.SopEngineControl(pt.tiago.zerodroid.data.config.ConfigRepository(rpc))
    val models = ModelInfo(rpc, pt.tiago.zerodroid.data.config.ConfigRepository(rpc))
    lateinit var config: pt.tiago.zerodroid.data.config.ConfigEditor
        private set
    lateinit var pins: PinStore
        private set
    lateinit var screen: ScreenPrefs
        private set
    lateinit var codeFolders: CodeFolders
        private set
    /** Canvas frames drawn in this phone's chats, per daemon. */
    lateinit var canvas: pt.tiago.zerodroid.data.canvas.CanvasArchive
        private set

    /** True while a phone-started turn runs, an approval or a question waits: keep the socket up in the background. */
    val holdForeground: StateFlow<Boolean> =
        combine(chats.running, approvals.pendingCount, elicitation.pendingCount) { running, approvals, questions ->
            pt.tiago.zerodroid.service.shouldHoldForeground(running.keys, approvals, questions)
        }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.Eagerly, false)

    private val _signIn = MutableStateFlow<SignInStatus>(SignInStatus.NotOidc)
    /** Where the OIDC access token stands; [SignInStatus.NotOidc] for link-paired daemons. */
    val signIn: StateFlow<SignInStatus> = _signIn.asStateFlow()
    private var expiryJob: Job? = null
    private val gate = SignInGate { System.currentTimeMillis() / 1000 }
    private val reauthLock = Mutex()
    /** Incremented on pairing and unpair so in-flight refreshes cannot restore an obsolete pairing. */
    private val pairingEpoch = AtomicLong(0)
    /** Wall-clock ms when re-initialize or auth/refresh last succeeded; coalesces parallel AUTH_REQUIRED storms. */
    @Volatile private var lastReauthSucceededAtMs = 0L
    /** Set when the daemon reports `auth/refresh` is unsupported or forbidden for this profile. */
    @Volatile private var refreshUnavailable = false
    /** Set when an initial `initialize` was refused so the next reconnect runs pre-init `auth/refresh`. */
    @Volatile private var forcePreInitRefresh = false
    /** The bearer the live client presents; replaced in place when an OIDC sign-in is renewed. */
    @Volatile private var currentToken: String? = null

    private val _renewRequested = MutableStateFlow(false)
    /** The UI should open the OIDC renew sheet (banner, Config → Phone or a notification asked). */
    val renewRequested: StateFlow<Boolean> = _renewRequested.asStateFlow()
    // Unconditional: a cold start from the notification asks before the profile has loaded; PairedShell checks isOidc.
    fun requestRenew() { _renewRequested.value = true }
    fun renewHandled() { _renewRequested.value = false }

    private val _simulateUnreachable = MutableStateFlow(false)
    val simulateUnreachable: StateFlow<Boolean> = _simulateUnreachable.asStateFlow()

    private lateinit var appContext: Context
    private lateinit var store: DaemonProfileStore
    private lateinit var vault: TokenVault
    private val startLock = Mutex()
    private var stateJob: Job? = null
    private var notifyJob: Job? = null
    private var reqJob: Job? = null
    @Volatile private var foreground = false
    private val _foregroundState = MutableStateFlow(false)
    /** [isForeground] as a flow, for watchers that must react when the app leaves the screen. */
    val foregroundState: StateFlow<Boolean> = _foregroundState.asStateFlow()
    /** True while an activity of the app is started (visible). */
    val isForeground: Boolean get() = foreground
    @Volatile private var identity: ClientIdentity? = null
    private var lastLogged: String? = null

    fun init(context: Context) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        store = DaemonProfileStore(appContext)
        vault = TokenVault(appContext)
        config = pt.tiago.zerodroid.data.config.ConfigEditor(
            pt.tiago.zerodroid.data.config.ConfigRepository(rpc), chats, scope,
            pt.tiago.zerodroid.data.config.DataStoreDraftPersistence(appContext),
        )
        chats.imageCache = ImageCache(java.io.File(appContext.filesDir, "images"))
        canvas = pt.tiago.zerodroid.data.canvas.CanvasArchive(java.io.File(appContext.filesDir, "canvas"), scope)
        chats.canvasSink = canvas
        scope.launch {
            phase.collect { p -> if (p is AppPhase.Paired) runCatching { canvas.bind(p.profile.daemonKey()) } }
        }
        pins = PinStore(DataStorePinPersistence(appContext))
        scope.launch { pins.load() }
        screen = ScreenPrefs(appContext)
        scope.launch { screen.load() }
        codeFolders = CodeFolders(DataStoreCodeFolderPersistence(appContext))
        scope.launch { codeFolders.load() }
        scope.launch { loadPhase() }
        scope.launch {
            while (isActive) {
                approvals.expireDue()
                elicitation.expireDue()
                delay(1_000)
            }
        }
    }

    private suspend fun loadPhase() {
        val profile = Perf.span("phase.profileStore") { runCatching { store.active.first() }.getOrNull() }
        if (profile == null) {
            Perf.mark("phase.unpaired")
            _phase.value = AppPhase.Unpaired()
            return
        }
        val usable = Perf.span("phase.keystoreUsable") { runCatching { KeystoreIdentity().isUsableForTls() }.getOrDefault(false) }
        if (!usable || profile.issuedAt > 10_000_000_000L) {
            // Pairings from builds before 0.2.0 used a key the TLS 1.3 handshake cannot sign with.
            forget()
            _phase.value = AppPhase.Unpaired("This phone's pairing came from an older build that could not connect. Pair it again.")
            return
        }
        identity = Perf.span("phase.loadIdentity") { loadIdentity(profile) }
        Perf.mark("phase.paired")
        _phase.value = AppPhase.Paired(profile)
        scheduleExpiry(profile)
        if (foreground) ensureStarted()
    }

    /** This phone's TUI identity on [profile]'s daemon, kept across unpairing and pairing again. */
    private suspend fun loadIdentity(profile: DaemonProfile): ClientIdentity? =
        runCatching { vault.loadIdentity(profile.daemonKey()) }.getOrNull()?.let { ClientIdentity(it.id, it.sig) }

    /**
     * Called by onboarding once enrollment succeeded. Pairing a daemon this phone was paired
     * with before reuses its identity there, so the daemon still lists the sessions it owns.
     */
    suspend fun onPaired(profile: DaemonProfile, token: String) = reauthLock.withLock {
        pairingEpoch.incrementAndGet()
        store.save(profile)
        vault.store(token)
        gate.onRenewed()
        refreshUnavailable = false
        forcePreInitRefresh = false
        lastReauthSucceededAtMs = System.currentTimeMillis()
        identity = loadIdentity(profile)
        approvals.clear()
        elicitation.clear()
        chats.clear()
        _phase.value = AppPhase.Paired(profile)
        scheduleExpiry(profile)
        ensureStarted()
    }

    /**
     * A renewed OIDC sign-in: store the token (and a new certificate if one was issued),
     * then reconnect so `initialize` carries it. [identity] is kept, so session ownership survives.
     */
    suspend fun onReauthenticated(token: OidcToken, newCert: EnrollResponse?, gatewayCertSha256: String?) {
        val epoch = pairingEpoch.get()
        reauthLock.withLock {
            onReauthenticatedLocked(epoch, token, newCert, gatewayCertSha256)
        }
    }

    private suspend fun onReauthenticatedLocked(
        expectedEpoch: Long,
        token: OidcToken,
        newCert: EnrollResponse?,
        gatewayCertSha256: String?,
    ) {
        if (pairingEpoch.get() != expectedEpoch) return
        val current = (_phase.value as? AppPhase.Paired)?.profile ?: return
        val now = System.currentTimeMillis() / 1000
        var updated = current.copy(
            tokenObtainedAt = token.obtainedAt,
            tokenExpiresAt = token.expiresAt,
            gatewayCertSha256 = gatewayCertSha256 ?: current.gatewayCertSha256,
        )
        if (newCert != null) {
            updated = updated.copy(
                certPem = newCert.certPem, caPem = newCert.caChainPem, deviceId = newCert.deviceId,
                issuedAt = now, notAfter = newCert.notAfter,
            )
        }
        // Store the token before the profile metadata so a vault write failure cannot leave
        // updated expiry timestamps paired with an older token on disk.
        vault.store(token.accessToken)
        store.save(updated)
        // A new certificate may come with a new CA chain: keep the identity under the new key.
        identity?.let { id -> if (updated.daemonKey() != current.daemonKey()) runCatching { vault.storeIdentity(updated.daemonKey(), TuiIdentity(id.tuiId, id.tuiSig)) } }
        // Same for the canvases saved from this daemon (queued before the bind the new phase triggers).
        if (updated.daemonKey() != current.daemonKey()) runCatching { canvas.migrate(current.daemonKey(), updated.daemonKey()) }
        gate.onRenewed()
        refreshUnavailable = false
        forcePreInitRefresh = false
        lastReauthSucceededAtMs = System.currentTimeMillis()
        currentToken = token.accessToken
        _phase.value = AppPhase.Paired(updated)
        // A new certificate needs a new TLS handshake; otherwise renew on the open socket, because
        // closing it makes the daemon cancel running turns.
        val revalidated = newCert == null && revalidateInPlace()
        if (!revalidated) reconnectQuietly()
        // Schedule after revalidateInPlace(): when called from expiryJob itself, cancelling the
        // old job earlier would cancel this coroutine before revalidateInPlace() runs.
        scheduleExpiry(updated)
    }

    /** `initialize` again on the live socket with [currentToken]; false when that was not possible. */
    private suspend fun revalidateInPlace(): Boolean {
        val c = _client.value ?: return false
        if (_state.value !is ConnState.Ready) return false
        return runCatching { c.reinitialize() }
            .onFailure { log("conn", "in-place initialize failed: ${it.javaClass.simpleName}: ${it.message}") }
            .isSuccess
    }

    /** Last resort: the daemon keeps the session (same tui_id), so nothing is marked lost here. */
    private fun reconnectQuietly() {
        stopClient(quiet = true)
        ensureStarted()
    }

    /** Spec §5.6: track the token clock; at expiry refresh or close instead of letting it go quiet. */
    private fun scheduleExpiry(profile: DaemonProfile) {
        val previous = expiryJob
        val epoch = pairingEpoch.get()
        expiryJob = scope.launch {
            var liveRetryDelayMs = 15_000L
            while (isActive) {
                val now = System.currentTimeMillis() / 1000
                val status = gate.status(profile)
                _signIn.value = status
                if (status == SignInStatus.Expired) {
                    val refreshed = reauthLock.withLock {
                        if (pairingEpoch.get() != epoch) return@withLock true
                        if (tryRefreshOidcLocked(profile, epoch)) {
                            lastReauthSucceededAtMs = System.currentTimeMillis()
                            true
                        } else {
                            false
                        }
                    }
                    if (refreshed) return@launch
                    if (refreshUnavailable) {
                        expire()
                        return@launch
                    }
                    if (_state.value is ConnState.Ready) {
                        // Refresh failed transiently (e.g. timeout) while the socket stayed Ready:
                        // retry with bounded backoff rather than leaving the connection expired.
                        log("conn", "OIDC auth/refresh failed on live socket; retrying in ${liveRetryDelayMs / 1000}s")
                        delay(liveRetryDelayMs)
                        liveRetryDelayMs = (liveRetryDelayMs * 2).coerceAtMost(60_000L)
                        continue
                    }
                    // Transient disconnect (e.g. Tailscale backoff): keep the client retrying;
                    // RpcClient.onOpen will run pre-init auth/refresh as soon as the socket returns.
                    log("conn", "OIDC auth/refresh deferred until reconnect")
                    return@launch
                }
                val next = nextSignInCheck(profile, now) ?: return@launch
                delay((next - now).coerceAtLeast(1) * 1000)
            }
        }
        previous?.cancel()
    }

    /** An AUTH_REQUIRED from [from]: only the current client of an OIDC profile can expire the sign-in. */
    private suspend fun onRefused(from: RpcClient?, atInitialize: Boolean, failedAtMs: Long) = reauthLock.withLock {
        val epoch = pairingEpoch.get()
        val profile = (_phase.value as? AppPhase.Paired)?.profile ?: return@withLock
        if (from == null || _client.value !== from) return@withLock
        // Parallel RPCs (e.g. Home's 15 s poll) all fail together when revalidation_secs fires;
        // once the first one re-initializes or refreshes, ignore the rest from the same wave.
        if (failedAtMs <= lastReauthSucceededAtMs) return@withLock
        when (gate.onAuthRequired(profile, fromCurrentClient = true, atInitialize = atInitialize)) {
            AuthAction.Ignore -> Unit
            AuthAction.Expire -> {
                if (atInitialize && !refreshUnavailable && !forcePreInitRefresh) {
                    // RpcClient already closed the socket on initial AUTH_REQUIRED; reconnect and
                    // run pre-init auth/refresh on the fresh mTLS socket before initialize.
                    forcePreInitRefresh = true
                    log("conn", "initialize refused; reconnecting for pre-init OIDC auth/refresh")
                    reconnectQuietly()
                } else if (tryRefreshOidcLocked(profile, epoch)) {
                    lastReauthSucceededAtMs = System.currentTimeMillis()
                } else {
                    expire()
                }
            }
            AuthAction.Reinitialize -> {
                log("conn", "daemon asked to revalidate the OIDC sign-in; re-initializing with the same token")
                if (revalidateInPlace()) {
                    lastReauthSucceededAtMs = System.currentTimeMillis()
                } else if (tryRefreshOidcLocked(profile, epoch)) {
                    lastReauthSucceededAtMs = System.currentTimeMillis()
                } else if (gate.canConnect(profile)) {
                    reconnectQuietly()
                } else {
                    expire()
                }
            }
        }
    }

    /**
     * Attempts a silent device-bound `auth/refresh` on the live mTLS socket.
     * Caller must hold [reauthLock]. Returns true when a fresh access token was obtained, stored, and applied.
     */
    private suspend fun tryRefreshOidcLocked(profile: DaemonProfile, expectedEpoch: Long): Boolean {
        if (!profile.isOidc || refreshUnavailable) return false
        val c = _client.value ?: return false
        val provider = profile.authProvider
        val result = runCatching { c.refreshOidc(provider) }.getOrElse { t ->
            if (t is pt.tiago.zerodroid.rpc.RpcException) {
                val code = t.error.code
                if (code == pt.tiago.zerodroid.rpc.RpcCodes.METHOD_NOT_FOUND ||
                    code == pt.tiago.zerodroid.rpc.RpcCodes.FORBIDDEN ||
                    code == pt.tiago.zerodroid.rpc.RpcCodes.AUTH_REQUIRED
                ) {
                    refreshUnavailable = true
                }
            }
            log("conn", "OIDC auth/refresh failed: ${t.javaClass.simpleName}: ${t.message}")
            return false
        }
        val now = System.currentTimeMillis() / 1000
        val token = OidcToken(result.accessToken, now, result.expiresIn?.let { now + it })
        try {
            onReauthenticatedLocked(expectedEpoch, token, newCert = null, gatewayCertSha256 = null)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Exception) {
            log("conn", "OIDC auth/refresh apply failed: ${t.javaClass.simpleName}: ${t.message}")
            return false
        }
        log("conn", "OIDC sign-in refreshed silently via auth/refresh")
        return true
    }

    /** Persists a token obtained by `RpcClient` via pre-`initialize` `auth/refresh` on a fresh socket. */
    private suspend fun applyPreInitRefresh(expectedEpoch: Long, result: pt.tiago.zerodroid.rpc.proto.OidcRefreshResult) = reauthLock.withLock {
        if (pairingEpoch.get() != expectedEpoch) return@withLock
        val current = (_phase.value as? AppPhase.Paired)?.profile ?: return@withLock
        val now = System.currentTimeMillis() / 1000
        val updated = current.copy(
            tokenObtainedAt = now,
            tokenExpiresAt = result.expiresIn?.let { now + it },
        )
        vault.store(result.accessToken)
        store.save(updated)
        gate.onRenewed()
        refreshUnavailable = false
        lastReauthSucceededAtMs = System.currentTimeMillis()
        currentToken = result.accessToken
        _phase.value = AppPhase.Paired(updated)
        _signIn.value = gate.status(updated)
        scheduleExpiry(updated)
        log("conn", "OIDC sign-in refreshed silently before initialize")
    }

    private fun expire() {
        val profile = (_phase.value as? AppPhase.Paired)?.profile ?: return
        if (!profile.isOidc) return
        // The clock would otherwise move the banner back to "expires in N min" while the connection is dead.
        expiryJob?.cancel()
        _signIn.value = SignInStatus.Expired
        stopClient()
        _state.value = ConnState.AuthFailed(EXPIRED_MESSAGE)
        log("conn", "OIDC sign-in expired; waiting for the user to sign in again")
    }

    /**
     * Opens a throwaway connection for [profile] and waits for the first `initialize` outcome.
     * Nothing is stored, including the TUI identity the daemon hands back.
     */
    suspend fun probe(profile: DaemonProfile, token: String, timeoutMs: Long = 20_000): Result<Unit> {
        val c = runCatching { buildClient(profile, token, probe = true) }.getOrElse { return Result.failure(it) }
        return try {
            c.start()
            val outcome = withTimeoutOrNull(timeoutMs) {
                c.state.first { it is ConnState.Ready || it is ConnState.AuthFailed || it is ConnState.Backoff }
            }
            when (outcome) {
                is ConnState.Ready -> Result.success(Unit)
                is ConnState.AuthFailed -> Result.failure(IllegalStateException(outcome.message))
                is ConnState.Backoff -> Result.failure(IOException(outcome.cause))
                else -> Result.failure(IOException("The daemon did not answer in time"))
            }
        } finally {
            c.stop()
        }
    }

    fun onForeground() {
        foreground = true
        _foregroundState.value = true
        ensureStarted()
    }

    fun onBackground() {
        foreground = false
        _foregroundState.value = false
    }

    fun ensureStarted() {
        if (!::appContext.isInitialized) return
        scope.launch {
            startLock.withLock {
                val profile = (_phase.value as? AppPhase.Paired)?.profile ?: return@withLock
                if (_client.value != null) return@withLock
                if (!gate.canConnect(profile) && (!profile.isOidc || refreshUnavailable)) {
                    _signIn.value = SignInStatus.Expired
                    _state.value = ConnState.AuthFailed(EXPIRED_MESSAGE)
                    return@withLock
                }
                val token = Perf.span("conn.vaultLoad") { runCatching { vault.load() }.getOrNull() }
                if (token == null) {
                    log("conn", "no token in the vault; pairing must be redone")
                    forget()
                    _phase.value = AppPhase.Unpaired("The saved pairing is incomplete. Pair this phone again.")
                    return@withLock
                }
                currentToken = token
                val rpcClient = Perf.span("conn.buildClient") { runCatching { buildClient(profile, token) } }.getOrElse {
                    log("conn", "could not build TLS client: ${it.javaClass.simpleName}: ${it.message}")
                    _state.value = ConnState.AuthFailed("This phone's certificate could not be loaded. Unpair and pair again.")
                    return@withLock
                }
                _client.value = rpcClient
                observe(rpcClient, profile)
                Perf.mark("conn.start")
                rpcClient.start()
            }
        }
    }

    private fun buildClient(profile: DaemonProfile, token: String, probe: Boolean = false): RpcClient {
        var self: RpcClient? = null
        val clientEpoch = pairingEpoch.get()
        val km = TlsFactory.clientKeyManager(KeystoreIdentity.ALIAS, profile.certPem)
        val tm = TlsFactory.pinnedTrustManager(profile.caPem)
        val ssl = TlsFactory.tls13Context(km, tm)
        val real = OkHttpWsTransport(ssl, tm) { detail -> log("wss", detail) }
        val transport = object : WsTransport {
            override fun open(url: String, listener: WsListener): WsHandle {
                if (_simulateUnreachable.value) {
                    scope.launch { listener.onFailure(IOException("Daemon unreachable (simulated)")) }
                    return object : WsHandle {
                        override fun send(text: String) = false
                        override fun close(code: Int, reason: String) = Unit
                    }
                }
                return real.open(url, listener)
            }
        }
        return RpcClient(
            transport = transport,
            url = profile.connectUrl(),
            token = { if (probe) token else currentToken ?: token },
            scope = scope,
            identity = { if (probe) null else identity },
            onIdentity = { id ->
                if (!probe && id != identity) {
                    identity = id
                    scope.launch { runCatching { vault.storeIdentity(profile.daemonKey(), TuiIdentity(id.tuiId, id.tuiSig)) } }
                }
            },
            onIdentityRejected = {
                if (!probe) {
                    log("conn", "the daemon refused the stored TUI identity; connecting with a new one")
                    identity = null
                    scope.launch { runCatching { vault.forgetIdentity() } }
                }
            },
            authProvider = { profile.authProvider.takeIf { profile.isOidc } },
            shouldRefreshBeforeInit = {
                if (probe || !profile.isOidc || refreshUnavailable) false
                else if (forcePreInitRefresh) true
                else {
                    val latest = (_phase.value as? AppPhase.Paired)?.profile ?: profile
                    gate.status(latest) == SignInStatus.Expired
                }
            },
            onPreInitRefreshed = { res ->
                if (!probe) applyPreInitRefresh(clientEpoch, res)
            },
            onPreInitRefreshDenied = { err ->
                if (!probe) {
                    refreshUnavailable = true
                    forcePreInitRefresh = false
                    log("conn", "pre-init OIDC auth/refresh refused (${err.code}): ${err.message}")
                }
            },
            onAuthRequired = { _, atInitialize ->
                if (!probe && profile.isOidc) {
                    val failedAtMs = System.currentTimeMillis()
                    scope.launch { onRefused(self, atInitialize, failedAtMs) }
                }
            },
        ).also { self = it }
    }

    private fun observe(c: RpcClient, profile: DaemonProfile) {
        stateJob?.cancel()
        notifyJob?.cancel()
        reqJob?.cancel()
        notifyJob = scope.launch {
            c.notifications.collect { n -> if (n.method == "session/update") chats.dispatch(n.params) }
        }
        // Requests the daemon sends us (elicitation/create from ask_user); answer them or refuse fast.
        reqJob = scope.launch {
            c.inboundRequests.collect { req ->
                if (req.method == "elicitation/create") {
                    elicitation.onRequest(req)?.let { q -> chats.dispatchQuestion(q) }
                } else {
                    c.respondError(req.id, pt.tiago.zerodroid.rpc.RpcCodes.METHOD_NOT_FOUND, "Unsupported request: ${req.method}")
                }
            }
        }
        stateJob = scope.launch {
            var wasReady = false
            c.state.collect { s ->
                _state.value = s
                when (s) {
                    is ConnState.Ready -> {
                        pt.tiago.zerodroid.Perf.mark("conn.ready")
                        lastServerVersion = s.info.serverVersion
                        chats.onReconnected()
                        if (::config.isInitialized) config.refreshOutcomes()
                        wasReady = true
                        forcePreInitRefresh = false
                        maybeRenew(c, profile)
                    }
                    is ConnState.Backoff, is ConnState.AuthFailed -> {
                        if (wasReady) {
                            chats.onConnectionLost()
                            approvals.onConnectionLost()
                            elicitation.onConnectionLost()
                        }
                        wasReady = false
                        val cause = (s as? ConnState.Backoff)?.cause ?: (s as ConnState.AuthFailed).message
                        log("conn", "${s::class.simpleName}: $cause")
                    }
                    else -> Unit
                }
            }
        }
    }

    private suspend fun maybeRenew(c: RpcClient, fallbackProfile: DaemonProfile) {
        val epoch = pairingEpoch.get()
        val current = (_phase.value as? AppPhase.Paired)?.profile ?: fallbackProfile
        val now = System.currentTimeMillis() / 1000
        if (!renewalDue(current.issuedAt, current.notAfter, now)) return
        runCatching {
            val csr = buildCsrPem(KeystoreIdentity().getOrCreate())
            val r = c.request<Map<String, String>, EnrollResponse>("cert/renew", mapOf("csr_pem" to csr))
            reauthLock.withLock {
                if (pairingEpoch.get() != epoch) return@withLock
                val latest = (_phase.value as? AppPhase.Paired)?.profile ?: return@withLock
                val renewed = latest.copy(certPem = r.certPem, issuedAt = now, notAfter = r.notAfter)
                store.save(renewed)
                _phase.value = AppPhase.Paired(renewed)
            }
        }.onFailure { log("renew", "certificate renewal skipped: ${it.message}") }
    }

    private fun stopClient(quiet: Boolean = false) {
        stateJob?.cancel()
        notifyJob?.cancel()
        reqJob?.cancel()
        _client.value?.stop()
        _client.value = null
        if (!quiet && _state.value is ConnState.Ready) {
            chats.onConnectionLost()
            approvals.onConnectionLost()
        }
        _state.value = ConnState.Idle
    }

    /** Call right before asking the daemon to restart: the drop that follows is expected, reconnect fast. */
    fun expectRestart() {
        restartJob?.cancel()
        _restarting.value = true
        restartJob = scope.launch {
            try {
                if (!followRestart(state, ::retryNow)) log("conn", "daemon did not come back within 30 s of a reload")
            } finally {
                _restarting.value = false
            }
        }
    }

    /** The restart request failed: the daemon is not restarting after all. */
    fun cancelRestart() {
        restartJob?.cancel()
        _restarting.value = false
    }

    /** Skip the backoff wait (pull-to-refresh, "Retry now"). */
    fun retryNow() {
        val c = _client.value
        if (c == null) ensureStarted() else c.retryNow()
    }

    // ── Debug diagnostics (Config → Diagnostics) ─────────────────────────
    fun dropConnection() {
        _client.value?.simulateDrop()
    }

    fun setSimulateUnreachable(on: Boolean) {
        _simulateUnreachable.value = on
        if (on) _client.value?.simulateDrop() else retryNow()
    }

    fun unpair() {
        scope.launch {
            val profile = (_phase.value as? AppPhase.Paired)?.profile
            val liveClient = _client.value
            val provider = profile?.authProvider
            if (profile?.isOidc == true && liveClient != null && provider != null) {
                runCatching { liveClient.signOutOidc(provider, timeoutMs = 5_000) }
                    .onFailure { log("conn", "OIDC auth/sign_out skipped: ${it.javaClass.simpleName}: ${it.message}") }
            }
            reauthLock.withLock {
                stopClient()
                forget()
                _phase.value = AppPhase.Unpaired()
            }
        }
    }

    private suspend fun forget() {
        pairingEpoch.incrementAndGet()
        expiryJob?.cancel()
        gate.onRenewed()
        refreshUnavailable = false
        forcePreInitRefresh = false
        lastReauthSucceededAtMs = 0L
        _signIn.value = SignInStatus.NotOidc
        currentToken = null
        runCatching { store.profiles.first().forEach { store.remove(it.id) } }
        runCatching { vault.clear() }
        runCatching { KeystoreIdentity().delete() }
        identity = null
        approvals.clear()
        chats.clear()
        if (::config.isInitialized) config.clear()
    }

    /** Diagnostics for SSH reading; deduplicated so a reconnect loop does not flood the folder. */
    private fun log(tag: String, detail: String) {
        val key = "$tag:${detail.take(160)}"
        if (key == lastLogged) return
        lastLogged = key
        runCatching { CrashLog.record(appContext, tag, detail) }
    }
}
