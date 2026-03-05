package com.example.xmppserver

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import com.example.xmppserver.audio.AudioMessageEntity
import com.example.xmppserver.audio.AudioMessageModule
import com.example.xmppserver.data.AccountStore
import com.example.xmppserver.xmpp.ParsedStanza
import com.example.xmppserver.xmpp.XmppConstants
import com.example.xmppserver.xmpp.XmppStanzaParser
import com.example.xmppserver.xmpp.XmlUtils
import com.example.xmppserver.xmpp.XmppConstants.TLS_PROCEED
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.io.BufferedReader
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.KeyStore
import java.security.SecureRandom
import java.security.Security
import java.util.Locale
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

class XMPPBrokerService : VpnService() {

    data class InterceptedMessage(
        val from: String,
        val to: String,
        val body: String,
        val timestampMillis: Long = System.currentTimeMillis()
    )

    inner class LocalBinder : Binder() {
        fun getService(): XMPPBrokerService = this@XMPPBrokerService
    }

    private enum class HandshakeState {
        WAIT_STREAM_INIT,
        WAIT_STARTTLS,
        WAIT_STREAM_TLS,
        WAIT_AUTH,
        WAIT_AUTH_RESPONSE,
        WAIT_STREAM_POST_AUTH,
        WAIT_BIND,
        ESTABLISHED
    }

    private enum class ReaderAction {
        CONTINUE,
        RESTART_READER,
        STOP_SESSION
    }

    private enum class AuthResult {
        SUCCESS,
        FAILED,
        IO_ERROR
    }

    private enum class ConnectionMode {
        STARTTLS,
        DIRECT_TLS
    }

    companion object {
        private const val TAG = "XMPPBrokerService"
        private const val CHANNEL_ID = "xmpp_broker_channel"
        private const val NOTIFICATION_ID = 1001
        private const val TLS_KEYSTORE_ASSET_PATH = "tls/server_keystore.p12"
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeMutex = Mutex()
    private val socketGuard = Any()
    private val vpnGuard = Any()

    @Volatile
    private var serverSocketStartTls: ServerSocket? = null

    @Volatile
    private var serverSocketDirectTls: ServerSocket? = null

    @Volatile
    private var clientSocket: Socket? = null

    @Volatile
    private var clientInput: InputStream? = null

    @Volatile
    private var clientOutput: OutputStream? = null

    @Volatile
    private var handshakeState = HandshakeState.WAIT_STREAM_INIT

    @Volatile
    private var tlsContext: SSLContext? = null

    @Volatile
    private var acceptJobStartTls: Job? = null

    @Volatile
    private var acceptJobDirectTls: Job? = null

    @Volatile
    private var readerJob: Job? = null
    private lateinit var accountStore: AccountStore
    private lateinit var audioMessageModule: AudioMessageModule
    private val stanzaParser = XmppStanzaParser()

    @Volatile
    private var vpnInterface: ParcelFileDescriptor? = null

    @Volatile
    private var vpnDrainJob: Job? = null

    @Volatile
    private var authenticatedUsername: String? = null

    @Volatile
    private var boundJid: String = "user@localhost/Android"

    private val _messages = MutableStateFlow<List<InterceptedMessage>>(emptyList())
    val messages: StateFlow<List<InterceptedMessage>> = _messages.asStateFlow()
    private val _audioMessages = MutableStateFlow<List<AudioMessageEntity>>(emptyList())
    val audioMessages: StateFlow<List<AudioMessageEntity>> = _audioMessages.asStateFlow()

    private val _status = MutableStateFlow("Server stopped")
    val status: StateFlow<String> = _status.asStateFlow()
    private val _isServerRunning = MutableStateFlow(false)
    val isServerRunning: StateFlow<Boolean> = _isServerRunning.asStateFlow()
    private val _isVpnRunning = MutableStateFlow(false)
    val isVpnRunning: StateFlow<Boolean> = _isVpnRunning.asStateFlow()

    override fun onCreate() {
        super.onCreate()
        accountStore = AccountStore(applicationContext)
        audioMessageModule = AudioMessageModule(applicationContext, BuildConfig.AUDIO_AES_SECRET)
        ensureBootstrapAccount()
        preloadRecentAudioMessages()
        setupSecurityProviders()
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification("Server stopped"))
    }

    private fun ensureBootstrapAccount() {
        if (accountStore.listUsernames().isNotEmpty()) return
        try {
            accountStore.addOrUpdateAccount("user", "123456")
            Log.i(TAG, "Created bootstrap account: user@localhost")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create bootstrap account", e)
        }
    }

    private fun setupSecurityProviders() {
        // Add BouncyCastle as a provider to support modern PKCS12 encryption schemes
        // (like PBKDF2 1.2.840.113549.1.5.12) which might be missing in Android's default BC fork.
        val existing = Security.getProvider(BouncyCastleProvider.PROVIDER_NAME)
        if (existing != null) {
            Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME)
        }
        Security.addProvider(BouncyCastleProvider())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? {
        if (intent?.action == SERVICE_INTERFACE) {
            return super.onBind(intent)
        }
        return binder
    }

    override fun onDestroy() {
        stopInternalVpn()
        stopServer()
        audioMessageModule.shutdownNow()
        serviceScope.cancel()
        super.onDestroy()
    }

    suspend fun sendMessageToClient(targetJid: String, messageBody: String): Boolean {
        val from = targetJid.trim()
        val body = messageBody.trim()
        if (from.isEmpty() || body.isEmpty()) return false
        if (handshakeState != HandshakeState.ESTABLISHED) return false

        val storedAudio = try {
            audioMessageModule.processMessage(
                sender = from,
                receiver = boundJid,
                plainText = body,
                direction = "incoming"
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to process outgoing injected message into audio module", e)
            null
        }

        val xml =
            "<message from='${XmlUtils.escapeAttribute(from)}' to='${XmlUtils.escapeAttribute(boundJid)}' type='chat'><body>${XmlUtils.escapeText(body)}</body></message>"
        val sent = sendRaw(xml)
        if (sent && storedAudio != null) {
            publishAudioMessage(storedAudio)
            sendAudioMetadataEvent(storedAudio)
        }
        return sent
    }

    fun startBrokerServer() {
        serviceScope.launch {
            startServer()
        }
    }

    fun stopBrokerServer() {
        serviceScope.launch {
            stopServer()
        }
    }

    fun observeAudioMessages(conversationId: String): Flow<List<AudioMessageEntity>> {
        return audioMessageModule.observeConversation(conversationId)
    }

    suspend fun listAudioMessages(conversationId: String): List<AudioMessageEntity> {
        val normalized = conversationId.trim()
        return if (normalized.isEmpty()) {
            audioMessageModule.listRecent(200)
        } else {
            audioMessageModule.listConversation(normalized, 200)
        }
    }

    suspend fun decryptAudioMessage(messageId: String): String? {
        return audioMessageModule.decryptText(messageId)
    }

    fun conversationIdFor(senderJid: String, receiverJid: String): String {
        return audioMessageModule.conversationIdFor(senderJid, receiverJid)
    }

    fun startInternalVpn(): Boolean {
        synchronized(vpnGuard) {
            if (vpnInterface != null) return true
        }

        return try {
            val builder = Builder()
                .setSession("XMPP Local VPN")
                .setMtu(1280)
                .addAddress("10.200.0.1", 32)
                // Keep a local virtual network active without hijacking all routes.
                .addRoute("10.200.0.255", 32)

            try {
                builder.addAllowedApplication("im.blabber.messenger")
            } catch (e: Exception) {
                Log.w(TAG, "Blabber package not found for VPN allowlist: ${e.message}")
            }

            try {
                builder.addAllowedApplication(packageName)
            } catch (e: Exception) {
                Log.w(TAG, "Own package not found for VPN allowlist: ${e.message}")
            }

            val iface = builder.establish()
            if (iface == null) {
                _isVpnRunning.value = false
                return false
            }

            synchronized(vpnGuard) {
                vpnInterface = iface
                vpnDrainJob?.cancel()
                vpnDrainJob = serviceScope.launch { drainTunPackets(iface) }
            }
            _isVpnRunning.value = true
            true
        } catch (e: SecurityException) {
            Log.e(TAG, "VPN permission not granted", e)
            _isVpnRunning.value = false
            false
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start internal VPN", e)
            _isVpnRunning.value = false
            false
        }
    }

    fun stopInternalVpn() {
        val activeJob: Job?
        val activeInterface: ParcelFileDescriptor?
        synchronized(vpnGuard) {
            activeJob = vpnDrainJob
            activeInterface = vpnInterface
            vpnDrainJob = null
            vpnInterface = null
        }

        activeJob?.cancel()
        try {
            activeInterface?.close()
        } catch (_: IOException) {
        }
        _isVpnRunning.value = false
    }

    private suspend fun drainTunPackets(interfaceFd: ParcelFileDescriptor) {
        val input = FileInputStream(interfaceFd.fileDescriptor)
        val buffer = ByteArray(2048)
        try {
            while (currentCoroutineContext().isActive) {
                val read = input.read(buffer)
                if (read < 0) break
            }
        } catch (_: IOException) {
        }
    }

    private fun hasActiveAcceptLoop(): Boolean {
        return acceptJobStartTls?.isActive == true || acceptJobDirectTls?.isActive == true
    }

    private fun startServer() {
        if (hasActiveAcceptLoop()) return

        _status.value = "Starting broker..."
        Log.i(TAG, "Starting local XMPP broker on ports ${XmppConstants.PORT_STARTTLS}/${XmppConstants.PORT_DIRECT_TLS}")

        val serverTlsContext = try {
            buildTlsContextFromPkcs12Asset()
        } catch (e: Exception) {
            Log.e(TAG, "TLS init failed", e)
            _isServerRunning.value = false
            _status.value = "TLS error: ${e.message ?: "Invalid certificate/keystore"}"
            return
        }

        val startTlsSocket = try {
            createBoundServerSocket(XmppConstants.PORT_STARTTLS)
        } catch (e: IOException) {
            Log.e(TAG, "Failed to bind STARTTLS port ${XmppConstants.PORT_STARTTLS}", e)
            _isServerRunning.value = false
            _status.value = "Server error: cannot bind ${XmppConstants.PORT_STARTTLS}"
            return
        }

        val directTlsSocket = try {
            createBoundServerSocket(XmppConstants.PORT_DIRECT_TLS)
        } catch (e: IOException) {
            Log.w(TAG, "Direct TLS port ${XmppConstants.PORT_DIRECT_TLS} unavailable: ${e.message}")
            null
        }

        synchronized(socketGuard) {
            tlsContext = serverTlsContext
            serverSocketStartTls = startTlsSocket
            serverSocketDirectTls = directTlsSocket
        }

        _isServerRunning.value = true
        _status.value = if (directTlsSocket != null) {
            "Listening on ${XmppConstants.PORT_STARTTLS} (STARTTLS) and ${XmppConstants.PORT_DIRECT_TLS} (Direct TLS)"
        } else {
            "Listening on ${XmppConstants.PORT_STARTTLS} (STARTTLS)"
        }

        acceptJobStartTls = serviceScope.launch {
            acceptLoop(startTlsSocket, ConnectionMode.STARTTLS)
        }
        if (directTlsSocket != null) {
            acceptJobDirectTls = serviceScope.launch {
                acceptLoop(directTlsSocket, ConnectionMode.DIRECT_TLS)
            }
        }
    }

    private fun createBoundServerSocket(port: Int): ServerSocket {
        return ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(port))
        }
    }

    private suspend fun acceptLoop(serverSocket: ServerSocket, mode: ConnectionMode) {
        val localPort = serverSocket.localPort
        Log.i(TAG, "Accept loop started on $localPort mode=$mode")
        try {
            while (currentCoroutineContext().isActive) {
                val socket = try {
                    serverSocket.accept()
                } catch (e: SocketException) {
                    if (currentCoroutineContext().isActive) {
                        Log.e(TAG, "Accept failed on port $localPort", e)
                    }
                    break
                }
                handleClientConnected(socket, mode, localPort)
            }
        } catch (e: IOException) {
            Log.e(TAG, "Accept loop I/O error on port $localPort", e)
        } finally {
            synchronized(socketGuard) {
                if (mode == ConnectionMode.STARTTLS && serverSocketStartTls === serverSocket) {
                    serverSocketStartTls = null
                    acceptJobStartTls = null
                } else if (mode == ConnectionMode.DIRECT_TLS && serverSocketDirectTls === serverSocket) {
                    serverSocketDirectTls = null
                    acceptJobDirectTls = null
                }
            }

            if (!hasActiveAcceptLoop()) {
                _isServerRunning.value = false
                if (!_status.value.startsWith("Server error") && !_status.value.startsWith("TLS error")) {
                    _status.value = "Server stopped"
                }
            }
        }
    }

    private suspend fun handleClientConnected(
        socket: Socket,
        mode: ConnectionMode,
        localPort: Int
    ) {
        try {
            Log.i(
                TAG,
                "Client accepted on $localPort mode=$mode from ${socket.inetAddress.hostAddress}:${socket.port}"
            )
            socket.keepAlive = true
            socket.tcpNoDelay = true

            readerJob?.cancel()
            closeClientSocket()

            val activeSocket = when (mode) {
                ConnectionMode.STARTTLS -> socket
                ConnectionMode.DIRECT_TLS -> {
                    val secureSocket = upgradeAcceptedSocketToTls(socket)
                    if (secureSocket == null) {
                        _status.value = "Direct TLS handshake failed"
                        return
                    }
                    secureSocket
                }
            }

            synchronized(socketGuard) {
                clientSocket = activeSocket
                clientInput = activeSocket.getInputStream()
                clientOutput = activeSocket.getOutputStream()
                handshakeState = if (mode == ConnectionMode.DIRECT_TLS) {
                    HandshakeState.WAIT_STREAM_TLS
                } else {
                    HandshakeState.WAIT_STREAM_INIT
                }
                authenticatedUsername = null
                boundJid = "user@localhost/Android"
            }

            _status.value = if (mode == ConnectionMode.DIRECT_TLS) {
                "Direct TLS client connected. Waiting for secure <stream:stream>..."
            } else {
                "Client connected. Waiting for initial <stream:stream>..."
            }
            readerJob = serviceScope.launch { readClientLoop() }
        } catch (e: IOException) {
            Log.e(TAG, "Client setup failed", e)
            closeClientSocket()
            _status.value = "Client setup failed"
        }
    }

    private suspend fun readClientLoop() {
        try {
            while (currentCoroutineContext().isActive) {
                val socket = synchronized(socketGuard) { clientSocket } ?: break
                val input = synchronized(socketGuard) { clientInput } ?: break
                val reader = BufferedReader(InputStreamReader(input, Charsets.UTF_8))
                val chunk = CharArray(2048)
                val streamBuffer = StringBuilder()
                var restartReader = false
                var stopSession = false

                while (currentCoroutineContext().isActive && !socket.isClosed) {
                    val readCount = reader.read(chunk)
                    if (readCount == -1) {
                        stopSession = true
                        break
                    }

                    streamBuffer.append(chunk, 0, readCount)

                    while (true) {
                        val fragment = stanzaParser.extractNextXmlFragment(streamBuffer) ?: break
                        when (processIncomingFragment(fragment)) {
                            ReaderAction.CONTINUE -> Unit
                            ReaderAction.RESTART_READER -> {
                                restartReader = true
                                break
                            }

                            ReaderAction.STOP_SESSION -> {
                                stopSession = true
                                break
                            }
                        }
                    }

                    if (restartReader || stopSession) break
                }

                if (restartReader) continue
                if (stopSession) break
            }
        } catch (e: IOException) {
            Log.i(TAG, "Client disconnected: ${e.message}")
        } catch (e: Exception) {
            Log.e(TAG, "Read loop error", e)
        } finally {
            closeClientSocket()
            Log.i(TAG, "Client session ended")
            _status.value = if (_isServerRunning.value) {
                if (acceptJobDirectTls?.isActive == true) {
                    "Client disconnected. Listening on 5222 and 5223"
                } else {
                    "Client disconnected. Listening on 5222"
                }
            } else {
                "Server stopped"
            }
        }
    }

    private suspend fun processIncomingFragment(fragment: String): ReaderAction {
        val stanza = stanzaParser.parseStanza(fragment)
        Log.d(TAG, "Incoming stanza in state=$handshakeState -> ${stanzaLabel(stanza)}")

        when (handshakeState) {
            HandshakeState.WAIT_STREAM_INIT -> {
                if (stanza is ParsedStanza.StreamOpen) {
                    if (sendRaw(XmppConstants.STREAM_FEATURES_STARTTLS)) {
                        handshakeState = HandshakeState.WAIT_STARTTLS
                        _status.value = "STARTTLS required. Waiting for <starttls>..."
                    } else {
                        return ReaderAction.STOP_SESSION
                    }
                }
            }

            HandshakeState.WAIT_STARTTLS -> {
                if (stanza is ParsedStanza.StartTls) {
                    if (!sendRaw(TLS_PROCEED)) {
                        return ReaderAction.STOP_SESSION
                    }

                    if (!upgradeSocketToTls()) {
                        _status.value = "TLS handshake failed"
                        closeClientSocket()
                        return ReaderAction.STOP_SESSION
                    }

                    handshakeState = HandshakeState.WAIT_STREAM_TLS
                    _status.value = "TLS active. Waiting for secure <stream:stream>..."
                    return ReaderAction.RESTART_READER
                }
            }

            HandshakeState.WAIT_STREAM_TLS -> {
                if (stanza is ParsedStanza.StreamOpen) {
                    if (sendRaw(XmppConstants.STREAM_FEATURES_AUTH)) {
                        handshakeState = HandshakeState.WAIT_AUTH
                        _status.value = "Secure SASL features sent. Waiting for <auth>..."
                    } else {
                        return ReaderAction.STOP_SESSION
                    }
                }
            }

            HandshakeState.WAIT_AUTH -> {
                if (stanza is ParsedStanza.Auth) {
                    if (!stanza.mechanism.equals("PLAIN", ignoreCase = true)) {
                        if (!sendRaw(XmppConstants.AUTH_FAILURE_NOT_AUTHORIZED)) {
                            return ReaderAction.STOP_SESSION
                        }
                        _status.value = "Auth failed: unsupported mechanism"
                        return ReaderAction.CONTINUE
                    }

                    if (stanza.payload.isNullOrBlank()) {
                        if (!sendRaw(XmppConstants.AUTH_CHALLENGE_EMPTY)) {
                            return ReaderAction.STOP_SESSION
                        }
                        handshakeState = HandshakeState.WAIT_AUTH_RESPONSE
                        _status.value = "Waiting for SASL response payload..."
                        return ReaderAction.CONTINUE
                    }

                    when (processPlainAuthentication(stanza.payload)) {
                        AuthResult.SUCCESS -> return ReaderAction.CONTINUE
                        AuthResult.FAILED -> return ReaderAction.CONTINUE
                        AuthResult.IO_ERROR -> return ReaderAction.STOP_SESSION
                    }
                }
            }

            HandshakeState.WAIT_AUTH_RESPONSE -> {
                when (stanza) {
                    is ParsedStanza.Response -> {
                        when (processPlainAuthentication(stanza.payload)) {
                            AuthResult.SUCCESS -> return ReaderAction.CONTINUE
                            AuthResult.FAILED -> {
                                handshakeState = HandshakeState.WAIT_AUTH
                                return ReaderAction.CONTINUE
                            }

                            AuthResult.IO_ERROR -> return ReaderAction.STOP_SESSION
                        }
                    }

                    is ParsedStanza.Auth -> {
                        // Some clients retry with <auth> instead of <response>.
                        if (!stanza.mechanism.isNullOrBlank() &&
                            !stanza.mechanism.equals("PLAIN", ignoreCase = true)
                        ) {
                            if (!sendRaw(XmppConstants.AUTH_FAILURE_NOT_AUTHORIZED)) {
                                return ReaderAction.STOP_SESSION
                            }
                            handshakeState = HandshakeState.WAIT_AUTH
                            _status.value = "Auth failed: unsupported mechanism"
                            return ReaderAction.CONTINUE
                        }
                        when (processPlainAuthentication(stanza.payload)) {
                            AuthResult.SUCCESS -> return ReaderAction.CONTINUE
                            AuthResult.FAILED -> {
                                handshakeState = HandshakeState.WAIT_AUTH
                                return ReaderAction.CONTINUE
                            }

                            AuthResult.IO_ERROR -> return ReaderAction.STOP_SESSION
                        }
                    }

                    else -> Unit
                }
            }

            HandshakeState.WAIT_STREAM_POST_AUTH -> {
                if (stanza is ParsedStanza.StreamOpen) {
                    if (sendRaw(XmppConstants.STREAM_FEATURES_BIND)) {
                        handshakeState = HandshakeState.WAIT_BIND
                        _status.value = "Bind feature sent. Waiting for IQ bind..."
                    } else {
                        return ReaderAction.STOP_SESSION
                    }
                }
            }

            HandshakeState.WAIT_BIND -> {
                if (stanza is ParsedStanza.BindRequest) {
                    val bindId = stanza.id?.takeIf { it.isNotBlank() } ?: "bind-1"
                    val username = authenticatedUsername ?: "user"
                    val resource = stanza.resource?.trim().takeUnless { it.isNullOrBlank() } ?: "Android"
                    val safeResource = sanitizeResource(resource)
                    val jid = "$username@localhost/$safeResource"
                    boundJid = jid
                    val bindResult =
                        "<iq type='result' id='${XmlUtils.escapeAttribute(bindId)}'><bind xmlns='urn:ietf:params:xml:ns:xmpp-bind'><jid>${XmlUtils.escapeText(jid)}</jid></bind></iq>"
                    if (sendRaw(bindResult)) {
                        handshakeState = HandshakeState.ESTABLISHED
                        _status.value = "Session established for $jid"
                    } else {
                        return ReaderAction.STOP_SESSION
                    }
                }
            }

            HandshakeState.ESTABLISHED -> {
                when (stanza) {
                    is ParsedStanza.Message -> {
                        publishIncomingMessage(stanza)
                        handleMessageAudioPipeline(stanza)
                    }
                    is ParsedStanza.AudioListRequest -> {
                        if (!handleAudioListRequest(stanza)) {
                            return ReaderAction.STOP_SESSION
                        }
                    }
                    is ParsedStanza.AudioDecryptRequest -> {
                        if (!handleAudioDecryptRequest(stanza)) {
                            return ReaderAction.STOP_SESSION
                        }
                    }
                    is ParsedStanza.StreamClose -> {
                        closeClientSocket()
                        _status.value = "Client closed stream"
                        return ReaderAction.STOP_SESSION
                    }

                    else -> Unit
                }
            }
        }

        return ReaderAction.CONTINUE
    }

    private fun stanzaLabel(stanza: ParsedStanza): String {
        return when (stanza) {
            is ParsedStanza.StreamOpen -> "stream-open"
            is ParsedStanza.StreamClose -> "stream-close"
            is ParsedStanza.StartTls -> "starttls"
            is ParsedStanza.Auth -> "auth"
            is ParsedStanza.Response -> "response"
            is ParsedStanza.BindRequest -> "bind-request"
            is ParsedStanza.Message -> "message"
            is ParsedStanza.AudioListRequest -> "audio-list-request"
            is ParsedStanza.AudioDecryptRequest -> "audio-decrypt-request"
            is ParsedStanza.Unknown -> "unknown"
        }
    }

    private fun buildTlsContextFromPkcs12Asset(): SSLContext {
        val password = BuildConfig.XMPP_TLS_KEYSTORE_PASSWORD.toCharArray()
        // Explicitly request Bouncy Castle to handle PKCS12 with newer encryption
        val keyStore = try {
            KeyStore.getInstance("PKCS12", BouncyCastleProvider.PROVIDER_NAME)
        } catch (e: Exception) {
            Log.w(TAG, "BC provider not found, falling back to default for PKCS12")
            KeyStore.getInstance("PKCS12")
        }

        val keystoreInput = try {
            assets.open(TLS_KEYSTORE_ASSET_PATH)
        } catch (e: IOException) {
            throw IOException("Missing TLS keystore asset: $TLS_KEYSTORE_ASSET_PATH", e)
        }
        keystoreInput.use { input ->
            keyStore.load(input, password)
        }

        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(keyStore, password)

        return SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, null, SecureRandom())
        }
    }

    private fun upgradeSocketToTls(): Boolean {
        val context = synchronized(socketGuard) { tlsContext } ?: return false
        val plainSocket = synchronized(socketGuard) { clientSocket } ?: return false

        return try {
            val sslSocket = context.socketFactory.createSocket(
                plainSocket,
                plainSocket.inetAddress.hostAddress,
                plainSocket.port,
                true
            ) as SSLSocket
            sslSocket.useClientMode = false
            sslSocket.needClientAuth = false
            sslSocket.wantClientAuth = false

            val preferredProtocols = sslSocket.supportedProtocols.filter {
                it == "TLSv1.3" || it == "TLSv1.2"
            }
            if (preferredProtocols.isNotEmpty()) {
                sslSocket.enabledProtocols = preferredProtocols.toTypedArray()
            }

            sslSocket.startHandshake()
            synchronized(socketGuard) {
                clientSocket = sslSocket
                clientInput = sslSocket.inputStream
                clientOutput = sslSocket.outputStream
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "TLS upgrade failed", e)
            false
        }
    }

    private fun upgradeAcceptedSocketToTls(plainSocket: Socket): SSLSocket? {
        val context = synchronized(socketGuard) { tlsContext } ?: return null
        return try {
            val sslSocket = context.socketFactory.createSocket(
                plainSocket,
                plainSocket.inetAddress.hostAddress,
                plainSocket.port,
                true
            ) as SSLSocket
            sslSocket.useClientMode = false
            sslSocket.needClientAuth = false
            sslSocket.wantClientAuth = false

            val preferredProtocols = sslSocket.supportedProtocols.filter {
                it == "TLSv1.3" || it == "TLSv1.2"
            }
            if (preferredProtocols.isNotEmpty()) {
                sslSocket.enabledProtocols = preferredProtocols.toTypedArray()
            }

            sslSocket.startHandshake()
            sslSocket
        } catch (e: Exception) {
            Log.e(TAG, "Direct TLS upgrade failed", e)
            try {
                plainSocket.close()
            } catch (_: IOException) {
            }
            null
        }
    }

    private suspend fun processPlainAuthentication(payload: String?): AuthResult {
        val credentials = decodePlainCredentials(payload)
        if (credentials == null) {
            if (!sendRaw(XmppConstants.AUTH_FAILURE_MALFORMED)) {
                return AuthResult.IO_ERROR
            }
            _status.value = "Auth failed: malformed SASL payload"
            return AuthResult.FAILED
        }

        val (username, password) = credentials
        if (!accountStore.verifyCredentials(username, password)) {
            if (!sendRaw(XmppConstants.AUTH_FAILURE_NOT_AUTHORIZED)) {
                return AuthResult.IO_ERROR
            }
            _status.value = "Auth failed for ${normalizeAuthUsername(username)}"
            return AuthResult.FAILED
        }

        authenticatedUsername = normalizeAuthUsername(username)
        return if (sendRaw(XmppConstants.AUTH_SUCCESS)) {
            handshakeState = HandshakeState.WAIT_STREAM_POST_AUTH
            _status.value = "Auth accepted for ${authenticatedUsername}. Waiting for stream restart..."
            AuthResult.SUCCESS
        } else {
            AuthResult.IO_ERROR
        }
    }

    private fun decodePlainCredentials(payloadBase64: String?): Pair<String, String>? {
        val encoded = payloadBase64?.trim().orEmpty()
        if (encoded.isEmpty()) return null

        val decodedBytes = try {
            android.util.Base64.decode(encoded, android.util.Base64.DEFAULT)
        } catch (_: IllegalArgumentException) {
            return null
        }

        val decoded = decodedBytes.toString(Charsets.UTF_8)
        val parts = decoded.split('\u0000')
        if (parts.size < 3) return null
        val authcid = parts[parts.size - 2].trim()
        val password = parts.last()
        if (authcid.isEmpty() || password.isEmpty()) return null
        return authcid to password
    }

    private fun normalizeAuthUsername(raw: String): String {
        val cleaned = raw.trim().lowercase(Locale.US)
        if (cleaned.isEmpty()) return "user"
        val localPart = cleaned.substringBefore('@')
        val normalized = localPart.filter { it.isLetterOrDigit() || it == '.' || it == '_' || it == '-' }
        return normalized.ifEmpty { "user" }
    }

    private fun sanitizeResource(raw: String): String {
        val filtered = raw.filter { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' }
        return filtered.ifEmpty { "Android" }
    }

    private suspend fun sendRaw(xml: String): Boolean {
        return withContext(Dispatchers.IO) {
            writeMutex.withLock {
                val output = synchronized(socketGuard) { clientOutput } ?: return@withLock false
                try {
                    output.write(xml.toByteArray(Charsets.UTF_8))
                    output.flush()
                    true
                } catch (e: IOException) {
                    Log.e(TAG, "Socket write failed", e)
                    closeClientSocket()
                    false
                }
            }
        }
    }

    private fun publishIncomingMessage(stanza: ParsedStanza.Message) {
        val item = InterceptedMessage(
            from = stanza.from.orEmpty(),
            to = stanza.to.orEmpty(),
            body = stanza.body.orEmpty()
        )
        _messages.update { current ->
            val next = current + item
            if (next.size > 200) next.takeLast(200) else next
        }
    }

    private fun handleMessageAudioPipeline(stanza: ParsedStanza.Message) {
        val body = stanza.body?.trim().orEmpty()
        if (body.isEmpty()) return

        val sender = stanza.from?.trim().takeUnless { it.isNullOrEmpty() } ?: boundJid
        val receiver = stanza.to?.trim().takeUnless { it.isNullOrEmpty() } ?: boundJid
        val direction = if (receiver.equals(boundJid, ignoreCase = true)) {
            "incoming"
        } else {
            "outgoing"
        }

        serviceScope.launch {
            try {
                val stored = audioMessageModule.processMessage(
                    sender = sender,
                    receiver = receiver,
                    plainText = body,
                    direction = direction
                )
                publishAudioMessage(stored)
                sendAudioMetadataEvent(stored)
            } catch (e: Exception) {
                Log.e(TAG, "Audio pipeline failed for message stanza", e)
            }
        }
    }

    private fun preloadRecentAudioMessages() {
        serviceScope.launch {
            try {
                _audioMessages.value = audioMessageModule.listRecent(200)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to preload recent audio messages", e)
            }
        }
    }

    private fun publishAudioMessage(item: AudioMessageEntity) {
        _audioMessages.update { current ->
            val next = listOf(item) + current.filterNot { it.id == item.id }
            if (next.size > 200) next.take(200) else next
        }
    }

    private suspend fun handleAudioListRequest(stanza: ParsedStanza.AudioListRequest): Boolean {
        val iqId = stanza.id?.takeIf { it.isNotBlank() } ?: "audio-list-${System.currentTimeMillis()}"
        val conversationId = stanza.conversationId?.trim().orEmpty()
        val rows = try {
            if (conversationId.isEmpty()) {
                audioMessageModule.listRecent(100)
            } else {
                audioMessageModule.listConversation(conversationId, 100)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to list audio messages", e)
            emptyList()
        }

        val itemsXml = buildString {
            rows.forEach { row ->
                append("<item")
                append(" id='${XmlUtils.escapeAttribute(row.id)}'")
                append(" conversationId='${XmlUtils.escapeAttribute(row.conversationId)}'")
                append(" sender='${XmlUtils.escapeAttribute(row.sender)}'")
                append(" receiver='${XmlUtils.escapeAttribute(row.receiver)}'")
                append(" audioPath='${XmlUtils.escapeAttribute(row.audioPath)}'")
                append(" audioUri='${XmlUtils.escapeAttribute("xmpp-audio://${row.id}")}'")
                append(" durationMs='${row.audioDurationMs}'")
                append(" timestamp='${row.timestamp}'")
                append(" direction='${XmlUtils.escapeAttribute(row.direction)}'")
                append(" codec='${XmlUtils.escapeAttribute(row.codec)}'")
                append("/>")
            }
        }

        val resultXml =
            "<iq type='result' id='${XmlUtils.escapeAttribute(iqId)}'><query xmlns='${XmppConstants.AUDIO_NS}'>$itemsXml</query></iq>"
        return sendRaw(resultXml)
    }

    private suspend fun handleAudioDecryptRequest(stanza: ParsedStanza.AudioDecryptRequest): Boolean {
        val iqId = stanza.id?.takeIf { it.isNotBlank() } ?: "audio-decrypt-${System.currentTimeMillis()}"
        val messageId = stanza.messageId?.trim().orEmpty()
        if (messageId.isEmpty()) {
            val malformed =
                "<iq type='error' id='${XmlUtils.escapeAttribute(iqId)}'><error type='modify'><bad-request xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></iq>"
            return sendRaw(malformed)
        }

        val decrypted = try {
            audioMessageModule.decryptText(messageId)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to decrypt audio message $messageId", e)
            null
        }

        val payloadText = decrypted.orEmpty()
        val resultXml =
            "<iq type='result' id='${XmlUtils.escapeAttribute(iqId)}'><decrypt xmlns='${XmppConstants.AUDIO_NS}' messageId='${XmlUtils.escapeAttribute(messageId)}'><text>${XmlUtils.escapeText(payloadText)}</text></decrypt></iq>"
        return sendRaw(resultXml)
    }

    private suspend fun sendAudioMetadataEvent(stored: AudioMessageEntity): Boolean {
        val eventFrom = "audio-module@localhost/Broker"
        val eventTo = synchronized(socketGuard) { boundJid }
        val eventXml =
            "<message from='${XmlUtils.escapeAttribute(eventFrom)}' to='${XmlUtils.escapeAttribute(eventTo)}' type='headline'><event xmlns='${XmppConstants.AUDIO_NS}' messageId='${XmlUtils.escapeAttribute(stored.id)}' conversationId='${XmlUtils.escapeAttribute(stored.conversationId)}' audioPath='${XmlUtils.escapeAttribute(stored.audioPath)}' audioUri='${XmlUtils.escapeAttribute("xmpp-audio://${stored.id}")}' durationMs='${stored.audioDurationMs}' encryption='${XmlUtils.escapeAttribute(XmppConstants.AUDIO_ENCRYPTION)}' timestamp='${stored.timestamp}' direction='${XmlUtils.escapeAttribute(stored.direction)}' codec='${XmlUtils.escapeAttribute(stored.codec)}'/></message>"
        return sendRaw(eventXml)
    }

    private fun closeClientSocket() {
        var input: InputStream? = null
        var output: OutputStream? = null
        var socket: Socket? = null
        synchronized(socketGuard) {
            input = clientInput
            output = clientOutput
            socket = clientSocket
            clientInput = null
            clientOutput = null
            clientSocket = null
            handshakeState = HandshakeState.WAIT_STREAM_INIT
            authenticatedUsername = null
            boundJid = "user@localhost/Android"
        }
        runSocketCloseOffMain {
            closeClientResources(input, output, socket)
        }
    }

    private fun stopServer() {
        val activeAcceptStartTlsJob = acceptJobStartTls
        val activeAcceptDirectTlsJob = acceptJobDirectTls
        val activeReaderJob = readerJob
        acceptJobStartTls = null
        acceptJobDirectTls = null
        readerJob = null
        activeAcceptStartTlsJob?.cancel()
        activeAcceptDirectTlsJob?.cancel()
        activeReaderJob?.cancel()

        var startTlsSocketToClose: ServerSocket? = null
        var directTlsSocketToClose: ServerSocket? = null
        synchronized(socketGuard) {
            startTlsSocketToClose = serverSocketStartTls
            directTlsSocketToClose = serverSocketDirectTls
            serverSocketStartTls = null
            serverSocketDirectTls = null
            tlsContext = null
        }
        runSocketCloseOffMain {
            closeServerSockets(startTlsSocketToClose, directTlsSocketToClose)
        }

        closeClientSocket()
        _isServerRunning.value = false
        _status.value = "Server stopped"
    }

    private fun runSocketCloseOffMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Thread(block, "xmpp-socket-close").start()
        } else {
            block()
        }
    }

    private fun closeClientResources(input: InputStream?, output: OutputStream?, socket: Socket?) {
        try {
            input?.close()
        } catch (_: IOException) {
        }
        try {
            output?.close()
        } catch (_: IOException) {
        }
        try {
            socket?.close()
        } catch (_: IOException) {
        }
    }

    private fun closeServerSockets(startTlsSocket: ServerSocket?, directTlsSocket: ServerSocket?) {
        try {
            startTlsSocket?.close()
        } catch (_: IOException) {
        }
        try {
            directTlsSocket?.close()
        } catch (_: IOException) {
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "XMPP Broker",
            NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(content: String): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Local XMPP Mini-Server Broker")
            .setContentText(content)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pendingIntent)
            .build()
    }
}
