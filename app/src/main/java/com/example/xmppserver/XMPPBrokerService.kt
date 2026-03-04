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
import android.util.Xml
import androidx.core.app.NotificationCompat
import com.example.xmppserver.audio.AudioMessageEntity
import com.example.xmppserver.audio.AudioMessageModule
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
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedReader
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.StringReader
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

    private sealed interface ParsedStanza {
        data object StreamOpen : ParsedStanza
        data object StreamClose : ParsedStanza
        data object StartTls : ParsedStanza
        data class Auth(val mechanism: String?, val payload: String?) : ParsedStanza
        data class Response(val payload: String?) : ParsedStanza
        data class BindRequest(val id: String?, val resource: String?) : ParsedStanza
        data class Message(val from: String?, val to: String?, val body: String?) : ParsedStanza
        data class AudioListRequest(val id: String?, val conversationId: String?) : ParsedStanza
        data class AudioDecryptRequest(val id: String?, val messageId: String?) : ParsedStanza
        data object Unknown : ParsedStanza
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
        private const val AUDIO_NS = "urn:xmpp:audio:1"
        private const val AUDIO_ENCRYPTION = "AES-256-GCM"
        private const val CHANNEL_ID = "xmpp_broker_channel"
        private const val NOTIFICATION_ID = 1001
        private const val PORT_STARTTLS = 5222
        private const val PORT_DIRECT_TLS = 5223

        private const val TLS_KEYSTORE_ASSET_PATH = "tls/server_keystore.p12"

        private const val STREAM_FEATURES_STARTTLS =
            "<stream:stream from='localhost' id='tls-offer' version='1.0' xmlns='jabber:client' xmlns:stream='http://etherx.jabber.org/streams'><stream:features><starttls xmlns='urn:ietf:params:xml:ns:xmpp-tls'><required/></starttls></stream:features>"
        private const val TLS_PROCEED =
            "<proceed xmlns='urn:ietf:params:xml:ns:xmpp-tls'/>"
        private const val STREAM_FEATURES_AUTH =
            "<stream:stream from='localhost' id='some-id' version='1.0' xmlns='jabber:client' xmlns:stream='http://etherx.jabber.org/streams'><stream:features><mechanisms xmlns='urn:ietf:params:xml:ns:xmpp-sasl'><mechanism>PLAIN</mechanism></mechanisms></stream:features>"
        private const val AUTH_SUCCESS =
            "<success xmlns='urn:ietf:params:xml:ns:xmpp-sasl'/>"
        private const val AUTH_CHALLENGE_EMPTY =
            "<challenge xmlns='urn:ietf:params:xml:ns:xmpp-sasl'/>"
        private const val AUTH_FAILURE_NOT_AUTHORIZED =
            "<failure xmlns='urn:ietf:params:xml:ns:xmpp-sasl'><not-authorized/></failure>"
        private const val AUTH_FAILURE_MALFORMED =
            "<failure xmlns='urn:ietf:params:xml:ns:xmpp-sasl'><malformed-request/></failure>"
        private const val STREAM_FEATURES_BIND =
            "<stream:stream from='localhost' id='new-id' version='1.0' xmlns='jabber:client' xmlns:stream='http://etherx.jabber.org/streams'><stream:features><bind xmlns='urn:ietf:params:xml:ns:xmpp-bind'/></stream:features>"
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
            "<message from='${escapeXmlAttribute(from)}' to='${escapeXmlAttribute(boundJid)}' type='chat'><body>${escapeXmlText(body)}</body></message>"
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
        Log.i(TAG, "Starting local XMPP broker on ports $PORT_STARTTLS/$PORT_DIRECT_TLS")

        val serverTlsContext = try {
            buildTlsContextFromPkcs12Asset()
        } catch (e: Exception) {
            Log.e(TAG, "TLS init failed", e)
            _isServerRunning.value = false
            _status.value = "TLS error: ${e.message ?: "Invalid certificate/keystore"}"
            return
        }

        val startTlsSocket = try {
            createBoundServerSocket(PORT_STARTTLS)
        } catch (e: IOException) {
            Log.e(TAG, "Failed to bind STARTTLS port $PORT_STARTTLS", e)
            _isServerRunning.value = false
            _status.value = "Server error: cannot bind $PORT_STARTTLS"
            return
        }

        val directTlsSocket = try {
            createBoundServerSocket(PORT_DIRECT_TLS)
        } catch (e: IOException) {
            Log.w(TAG, "Direct TLS port $PORT_DIRECT_TLS unavailable: ${e.message}")
            null
        }

        synchronized(socketGuard) {
            tlsContext = serverTlsContext
            serverSocketStartTls = startTlsSocket
            serverSocketDirectTls = directTlsSocket
        }

        _isServerRunning.value = true
        _status.value = if (directTlsSocket != null) {
            "Listening on 5222 (STARTTLS) and 5223 (Direct TLS)"
        } else {
            "Listening on 5222 (STARTTLS)"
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
                        val fragment = extractNextXmlFragment(streamBuffer) ?: break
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
        val stanza = parseStanza(fragment)
        Log.d(TAG, "Incoming stanza in state=$handshakeState -> ${stanzaLabel(stanza)}")

        when (handshakeState) {
            HandshakeState.WAIT_STREAM_INIT -> {
                if (stanza is ParsedStanza.StreamOpen) {
                    if (sendRaw(STREAM_FEATURES_STARTTLS)) {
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
                    if (sendRaw(STREAM_FEATURES_AUTH)) {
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
                        if (!sendRaw(AUTH_FAILURE_NOT_AUTHORIZED)) {
                            return ReaderAction.STOP_SESSION
                        }
                        _status.value = "Auth failed: unsupported mechanism"
                        return ReaderAction.CONTINUE
                    }

                    if (stanza.payload.isNullOrBlank()) {
                        if (!sendRaw(AUTH_CHALLENGE_EMPTY)) {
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
                            if (!sendRaw(AUTH_FAILURE_NOT_AUTHORIZED)) {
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
                    if (sendRaw(STREAM_FEATURES_BIND)) {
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
                        "<iq type='result' id='${escapeXmlAttribute(bindId)}'><bind xmlns='urn:ietf:params:xml:ns:xmpp-bind'><jid>${escapeXmlText(jid)}</jid></bind></iq>"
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
            if (!sendRaw(AUTH_FAILURE_MALFORMED)) {
                return AuthResult.IO_ERROR
            }
            _status.value = "Auth failed: malformed SASL payload"
            return AuthResult.FAILED
        }

        val (username, password) = credentials
        if (!accountStore.verifyCredentials(username, password)) {
            if (!sendRaw(AUTH_FAILURE_NOT_AUTHORIZED)) {
                return AuthResult.IO_ERROR
            }
            _status.value = "Auth failed for ${normalizeAuthUsername(username)}"
            return AuthResult.FAILED
        }

        authenticatedUsername = normalizeAuthUsername(username)
        return if (sendRaw(AUTH_SUCCESS)) {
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
                append(" id='${escapeXmlAttribute(row.id)}'")
                append(" conversationId='${escapeXmlAttribute(row.conversationId)}'")
                append(" sender='${escapeXmlAttribute(row.sender)}'")
                append(" receiver='${escapeXmlAttribute(row.receiver)}'")
                append(" audioPath='${escapeXmlAttribute(row.audioPath)}'")
                append(" audioUri='${escapeXmlAttribute("xmpp-audio://${row.id}")}'")
                append(" durationMs='${row.audioDurationMs}'")
                append(" timestamp='${row.timestamp}'")
                append(" direction='${escapeXmlAttribute(row.direction)}'")
                append(" codec='${escapeXmlAttribute(row.codec)}'")
                append("/>")
            }
        }

        val resultXml =
            "<iq type='result' id='${escapeXmlAttribute(iqId)}'><query xmlns='$AUDIO_NS'>$itemsXml</query></iq>"
        return sendRaw(resultXml)
    }

    private suspend fun handleAudioDecryptRequest(stanza: ParsedStanza.AudioDecryptRequest): Boolean {
        val iqId = stanza.id?.takeIf { it.isNotBlank() } ?: "audio-decrypt-${System.currentTimeMillis()}"
        val messageId = stanza.messageId?.trim().orEmpty()
        if (messageId.isEmpty()) {
            val malformed =
                "<iq type='error' id='${escapeXmlAttribute(iqId)}'><error type='modify'><bad-request xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></iq>"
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
            "<iq type='result' id='${escapeXmlAttribute(iqId)}'><decrypt xmlns='$AUDIO_NS' messageId='${escapeXmlAttribute(messageId)}'><text>${escapeXmlText(payloadText)}</text></decrypt></iq>"
        return sendRaw(resultXml)
    }

    private suspend fun sendAudioMetadataEvent(stored: AudioMessageEntity): Boolean {
        val eventFrom = "audio-module@localhost/Broker"
        val eventTo = synchronized(socketGuard) { boundJid }
        val eventXml =
            "<message from='${escapeXmlAttribute(eventFrom)}' to='${escapeXmlAttribute(eventTo)}' type='headline'><event xmlns='$AUDIO_NS' messageId='${escapeXmlAttribute(stored.id)}' conversationId='${escapeXmlAttribute(stored.conversationId)}' audioPath='${escapeXmlAttribute(stored.audioPath)}' audioUri='${escapeXmlAttribute("xmpp-audio://${stored.id}")}' durationMs='${stored.audioDurationMs}' encryption='${escapeXmlAttribute(AUDIO_ENCRYPTION)}' timestamp='${stored.timestamp}' direction='${escapeXmlAttribute(stored.direction)}' codec='${escapeXmlAttribute(stored.codec)}'/></message>"
        return sendRaw(eventXml)
    }

    private fun parseStanza(fragment: String): ParsedStanza {
        val trimmed = fragment.trim()
        if (trimmed.startsWith("</stream:stream", ignoreCase = true)) {
            return ParsedStanza.StreamClose
        }

        val xml = if (trimmed.startsWith("<stream:stream")) "$trimmed</stream:stream>" else trimmed

        return try {
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            parser.setInput(StringReader(xml))

            var event = parser.eventType
            var rootName: String? = null

            var authMechanism: String? = null
            var authPayload: String? = null
            var responsePayload: String? = null
            var iqType: String? = null
            var iqId: String? = null
            var bindFound = false
            var bindResource: String? = null
            var audioListRequested = false
            var audioConversationId: String? = null
            var audioDecryptMessageId: String? = null
            var msgFrom: String? = null
            var msgTo: String? = null
            var msgBody: String? = null

            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    val tag = parser.name

                    if (rootName == null) {
                        rootName = tag
                        when (tag) {
                            "auth" -> {
                                authMechanism = parser.getAttributeValue(null, "mechanism")
                                authPayload = parser.nextText()
                            }
                            "response" -> {
                                responsePayload = parser.nextText()
                            }
                            "iq" -> {
                                iqType = parser.getAttributeValue(null, "type")
                                iqId = parser.getAttributeValue(null, "id")
                            }

                            "message" -> {
                                msgFrom = parser.getAttributeValue(null, "from")
                                msgTo = parser.getAttributeValue(null, "to")
                            }
                        }
                    } else {
                        if (rootName == "iq" && tag == "bind") {
                            bindFound = true
                        } else if (rootName == "iq" && bindFound && tag == "resource") {
                            bindResource = parser.nextText()
                        } else if (rootName == "iq" && tag == "query" && parser.namespace == AUDIO_NS) {
                            audioListRequested = true
                            audioConversationId = parser.getAttributeValue(null, "conversationId")
                                ?: parser.getAttributeValue(null, "conversation")
                        } else if (rootName == "iq" && tag == "decrypt" && parser.namespace == AUDIO_NS) {
                            audioDecryptMessageId = parser.getAttributeValue(null, "messageId")
                                ?: parser.getAttributeValue(null, "id")
                        } else if (rootName == "message" && tag == "body") {
                            msgBody = parser.nextText()
                        }
                    }
                }
                event = parser.next()
            }

            when (rootName) {
                "stream" -> ParsedStanza.StreamOpen
                "starttls" -> ParsedStanza.StartTls
                "auth" -> ParsedStanza.Auth(authMechanism, authPayload)
                "response" -> ParsedStanza.Response(responsePayload)
                "iq" -> when {
                    iqType == "set" && bindFound -> ParsedStanza.BindRequest(iqId, bindResource)
                    iqType == "get" && !audioDecryptMessageId.isNullOrBlank() ->
                        ParsedStanza.AudioDecryptRequest(iqId, audioDecryptMessageId)

                    iqType == "get" && audioListRequested ->
                        ParsedStanza.AudioListRequest(iqId, audioConversationId)

                    else -> ParsedStanza.Unknown
                }
                "message" -> ParsedStanza.Message(msgFrom, msgTo, msgBody)
                else -> ParsedStanza.Unknown
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not parse fragment", e)
            ParsedStanza.Unknown
        }
    }

    private fun extractNextXmlFragment(buffer: StringBuilder): String? {
        trimLeadingWhitespace(buffer)
        if (buffer.isEmpty()) return null

        if (buffer.startsWithAt(0, "<?")) {
            val end = buffer.indexOf("?>")
            if (end < 0) return null
            buffer.delete(0, end + 2)
            return extractNextXmlFragment(buffer)
        }

        if (buffer.startsWithAt(0, "<!--")) {
            val end = buffer.indexOf("-->")
            if (end < 0) return null
            buffer.delete(0, end + 3)
            return extractNextXmlFragment(buffer)
        }

        if (buffer[0] != '<') {
            val next = buffer.indexOf("<")
            if (next < 0) {
                buffer.setLength(0)
                return null
            }
            buffer.delete(0, next)
            return extractNextXmlFragment(buffer)
        }

        val firstTagEnd = findTagEnd(buffer, 0) ?: return null
        val firstTag = buffer.substring(1, firstTagEnd).trim()
        if (firstTag.isEmpty()) {
            buffer.delete(0, firstTagEnd + 1)
            return null
        }

        val isClosingTag = firstTag.startsWith("/")
        val isSelfClosing = firstTag.endsWith("/")
        val tagName = parseTagName(firstTag.removePrefix("/"))

        if (isClosingTag || isSelfClosing || tagName == "stream:stream") {
            val fragment = buffer.substring(0, firstTagEnd + 1)
            buffer.delete(0, firstTagEnd + 1)
            return fragment
        }

        var depth = 1
        var scanIndex = firstTagEnd + 1

        while (scanIndex < buffer.length) {
            val lt = buffer.indexOf("<", scanIndex)
            if (lt < 0) return null

            if (buffer.startsWithAt(lt, "<!--")) {
                val endComment = buffer.indexOf("-->", lt + 4)
                if (endComment < 0) return null
                scanIndex = endComment + 3
                continue
            }

            if (buffer.startsWithAt(lt, "<![CDATA[")) {
                val endCdata = buffer.indexOf("]]>", lt + 9)
                if (endCdata < 0) return null
                scanIndex = endCdata + 3
                continue
            }

            if (buffer.startsWithAt(lt, "<?")) {
                val endDecl = buffer.indexOf("?>", lt + 2)
                if (endDecl < 0) return null
                scanIndex = endDecl + 2
                continue
            }

            val tagEnd = findTagEnd(buffer, lt) ?: return null
            val content = buffer.substring(lt + 1, tagEnd).trim()

            if (content.startsWith("/")) {
                depth--
            } else if (!content.endsWith("/") && !content.startsWith("!")) {
                depth++
            }

            scanIndex = tagEnd + 1
            if (depth == 0) {
                val fragment = buffer.substring(0, scanIndex)
                buffer.delete(0, scanIndex)
                return fragment
            }
        }

        return null
    }

    private fun findTagEnd(buffer: StringBuilder, start: Int): Int? {
        var i = start + 1
        var quote: Char? = null

        while (i < buffer.length) {
            val c = buffer[i]
            if (quote != null) {
                if (c == quote) quote = null
            } else {
                if (c == '\'' || c == '"') {
                    quote = c
                } else if (c == '>') {
                    return i
                }
            }
            i++
        }
        return null
    }

    private fun parseTagName(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val splitAt = trimmed.indexOfAny(charArrayOf(' ', '\t', '\r', '\n', '/'))
        return if (splitAt == -1) trimmed else trimmed.substring(0, splitAt)
    }

    private fun trimLeadingWhitespace(buffer: StringBuilder) {
        var idx = 0
        while (idx < buffer.length && buffer[idx].isWhitespace()) idx++
        if (idx > 0) buffer.delete(0, idx)
    }

    private fun StringBuilder.startsWithAt(index: Int, prefix: String): Boolean {
        if (index < 0 || index + prefix.length > length) return false
        for (i in prefix.indices) {
            if (this[index + i] != prefix[i]) return false
        }
        return true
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

    private fun escapeXmlText(value: String): String {
        val out = StringBuilder(value.length)
        for (ch in value) {
            when (ch) {
                '&' -> out.append("&amp;")
                '<' -> out.append("&lt;")
                '>' -> out.append("&gt;")
                else -> out.append(ch)
            }
        }
        return out.toString()
    }

    private fun escapeXmlAttribute(value: String): String {
        val out = StringBuilder(value.length)
        for (ch in value) {
            when (ch) {
                '&' -> out.append("&amp;")
                '<' -> out.append("&lt;")
                '>' -> out.append("&gt;")
                '\'' -> out.append("&apos;")
                '"' -> out.append("&quot;")
                else -> out.append(ch)
            }
        }
        return out.toString()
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
