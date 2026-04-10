package com.example.xmppserver

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaRecorder
import android.net.VpnService
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.annotation.RequiresPermission
import androidx.core.app.NotificationCompat
import com.example.xmppserver.audio.AudioMessageEntity
import com.example.xmppserver.audio.AudioMessageModule
import com.example.xmppserver.audio.AudioTrackPcmPlayer
import com.example.xmppserver.audio.AudioSignalDecoder
import com.example.xmppserver.audio.EncryptedToneAudioSynthesizer
import com.example.xmppserver.audio.MicSignalAnalyzer
import com.example.xmppserver.audio.MicSpectrumFrame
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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.BufferedReader
import java.io.BufferedOutputStream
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
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

class XMPPBrokerService : VpnService() {

    inner class LocalBinder : Binder() {
        fun getService(): XMPPBrokerService = this@XMPPBrokerService
    }

    companion object {
        private const val TAG = "XMPPBrokerService"
        private const val CHANNEL_ID = "xmpp_broker_channel"
        private const val NOTIFICATION_ID = 1001
        private const val TLS_KEYSTORE_ASSET_PATH = "tls/server_keystore.p12"
        private const val MIC_SAMPLE_RATE = AudioSignalDecoder.DEFAULT_SAMPLE_RATE
        private const val ACTION_STOP_BROKER = "com.example.xmppserver.action.STOP_BROKER"
        private const val ENCRYPTED_PLAYBACK_GAP_MS = 60L

    }

    private data class BrokerNotificationState(
        val status: String,
        val isServerRunning: Boolean,
        val connectedClients: Int,
        val isMicCapturing: Boolean,
        val isVpnRunning: Boolean
    )

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val socketGuard = Any()
    private val sessionGuard = Any()
    private val vpnGuard = Any()
    private val playbackGuard = Any()
    private val playbackQueue = ArrayDeque<String>()
    private val encryptedTonePlayer = AudioTrackPcmPlayer()
    private val encryptedToneSynthesizer = EncryptedToneAudioSynthesizer()

    @Volatile
    private var serverSocketStartTls: ServerSocket? = null

    @Volatile
    private var serverSocketDirectTls: ServerSocket? = null

    @Volatile
    private var tlsContext: SSLContext? = null

    @Volatile
    private var acceptJobStartTls: Job? = null

    @Volatile
    private var acceptJobDirectTls: Job? = null

    private lateinit var accountStore: AccountStore
    private lateinit var audioMessageModule: AudioMessageModule
    private val stanzaParser = XmppStanzaParser()
    private val sessions = LinkedHashMap<String, ClientSession>()

    @Volatile
    private var vpnInterface: ParcelFileDescriptor? = null

    @Volatile
    private var vpnDrainJob: Job? = null

    @Volatile
    private var isPlayingEncryptedAudio = false

    @Volatile
    private var playbackJob: Job? = null

    private val micGuard = Any()

    @Volatile
    private var micJob: Job? = null

    @Volatile
    private var micRecorder: AudioRecord? = null

    @Volatile
    private var micStopRequested = false

    private val notificationManager by lazy(LazyThreadSafetyMode.NONE) {
        getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    }

    @Volatile
    private var notificationJob: Job? = null

    @Volatile
    private var isForegroundActive = false

    private val _messages = MutableStateFlow<List<InterceptedMessage>>(emptyList())
    val messages: StateFlow<List<InterceptedMessage>> = _messages.asStateFlow()
    private val _audioMessages = MutableStateFlow<List<AudioMessageEntity>>(emptyList())
    val audioMessages: StateFlow<List<AudioMessageEntity>> = _audioMessages.asStateFlow()
    private val _connectedClients = MutableStateFlow(0)
    val connectedClients: StateFlow<Int> = _connectedClients.asStateFlow()

    private val _status = MutableStateFlow("Server stopped")
    val status: StateFlow<String> = _status.asStateFlow()
    private val _isServerRunning = MutableStateFlow(false)
    val isServerRunning: StateFlow<Boolean> = _isServerRunning.asStateFlow()
    private val _isVpnRunning = MutableStateFlow(false)
    val isVpnRunning: StateFlow<Boolean> = _isVpnRunning.asStateFlow()
    private val _isMicCapturing = MutableStateFlow(false)
    val isMicCapturing: StateFlow<Boolean> = _isMicCapturing.asStateFlow()
    private val _isMicDebugEnabled = MutableStateFlow(false)
    val isMicDebugEnabled: StateFlow<Boolean> = _isMicDebugEnabled.asStateFlow()
    private val _micDebugLines = MutableStateFlow<List<String>>(emptyList())
    val micDebugLines: StateFlow<List<String>> = _micDebugLines.asStateFlow()
    private val _micSpectrum = MutableStateFlow(MicSpectrumFrame.EMPTY)
    val micSpectrum: StateFlow<MicSpectrumFrame> = _micSpectrum.asStateFlow()

    override fun onCreate() {
        super.onCreate()
        accountStore = AccountStore(applicationContext)
        audioMessageModule = AudioMessageModule(applicationContext, BuildConfig.AUDIO_AES_SECRET)
        ensureBootstrapAccount()
        preloadRecentAudioMessages()
        setupSecurityProviders()
        createNotificationChannel()
        startNotificationUpdates()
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

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_BROKER -> {
                stopMicCapture()
                stopInternalVpn()
                stopBrokerServer()
            }
            else -> promoteToForeground(currentNotificationState())
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? {
        if (intent?.action == SERVICE_INTERFACE) {
            return super.onBind(intent)
        }
        return binder
    }

    override fun onDestroy() {
        notificationJob?.cancel()
        demoteFromForeground()
        stopInternalVpn()
        stopServer()
        audioMessageModule.shutdownNow()
        encryptedToneSynthesizer.shutdownNow()
        stopEncryptedAudioPlayback()
        stopMicCapture()
        micJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    suspend fun sendMessageToClient(targetJid: String, messageBody: String): Boolean {
        val from = targetJid.trim()
        val body = messageBody.trim()
        if (from.isEmpty() || body.isEmpty()) return false
        val sessionsSnapshot = getEstablishedSessionsSnapshot()
        if (sessionsSnapshot.isEmpty()) return false

        var sentAny = false
        for (session in sessionsSnapshot) {
            val storedAudio = try {
                audioMessageModule.processMessage(
                    sender = from,
                    receiver = session.boundJid,
                    plainText = body,
                    direction = "incoming"
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed to process outgoing injected message into audio module", e)
                null
            }

            val xml =
                "<message from='${XmlUtils.escapeAttribute(from)}' to='${XmlUtils.escapeAttribute(session.boundJid)}' type='chat'><body>${XmlUtils.escapeText(body)}</body></message>"
            val sent = sendRaw(session, xml)
            if (sent) {
                sentAny = true
                if (storedAudio != null) {
                    publishAudioMessage(storedAudio)
                    sendAudioMetadataEvent(session, storedAudio)
                    enqueueEncryptedAudio(storedAudio.audioPath)
                }
            }
        }
        return sentAny
    }

    fun startBrokerServer() {
        maximizeMediaVolume()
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

    suspend fun resendDecryptedAudioMessage(messageId: String): Boolean {
        val entity = audioMessageModule.getMessageById(messageId) ?: return false
        val text = audioMessageModule.decryptText(messageId)?.trim().orEmpty()
        if (text.isEmpty()) return false

        val sessionsSnapshot = getEstablishedSessionsSnapshot()
        if (sessionsSnapshot.isEmpty()) return false

        val receiverBare = bareJid(entity.receiver)
        val targetSessions = sessionsSnapshot.filter {
            it.boundJid.equals(entity.receiver, ignoreCase = true) ||
                bareJid(it.boundJid) == receiverBare
        }
        if (targetSessions.isEmpty()) return false

        var sentAny = false
        for (session in targetSessions) {
            val xml =
                "<message from='${XmlUtils.escapeAttribute(entity.sender)}' to='${XmlUtils.escapeAttribute(session.boundJid)}' type='chat'><body>${XmlUtils.escapeText(text)}</body></message>"
            if (sendRaw(session, xml)) {
                sentAny = true
            }
        }
        if (sentAny) {
            _status.value = "Resent decrypted message to ${entity.receiver}"
        }
        return sentAny
    }

    suspend fun processEncryptedAudioFile(filePath: String): Boolean {
        val file = File(filePath)
        if (!file.exists() || !file.isFile) {
            Log.w(TAG, "Audio file decode failed: missing file $filePath")
            return false
        }

        val decoded = audioMessageModule.decodeMessageFromWav(file)
            ?: decodeFromAnyAudioFile(file)
        if (decoded == null) {
            Log.w(TAG, "Audio file decode failed: invalid payload")
            return false
        }
        val sender = decoded.sender.trim()
        val receiver = decoded.receiver.trim()
        val body = decoded.body.trim()
        Log.i(TAG, "File decode result sender=$sender receiver=$receiver body=$body")
        if (sender.isEmpty() || receiver.isEmpty() || body.isEmpty()) {
            Log.w(TAG, "Audio file decode failed: empty fields")
            return false
        }

        val sent = sendMessageToJid(sender, receiver, body)
        _status.value = if (sent) {
            "Audio file message sent to $receiver"
        } else {
            "No connected client for $receiver"
        }
        return sent
    }

    private suspend fun decodeFromAnyAudioFile(file: File): AudioMessageModule.DecodedAudioMessage? {
        val samples = decodeAudioFileToPcm16Mono(file) ?: return null
        return audioMessageModule.decodeMessageFromPcm16Mono(samples, MIC_SAMPLE_RATE)
    }

    private fun bareJid(value: String): String {
        return value.substringBefore('/').trim().lowercase(Locale.US)
    }

    fun conversationIdFor(senderJid: String, receiverJid: String): String {
        return audioMessageModule.conversationIdFor(senderJid, receiverJid)
    }

    /**
     * Sends a file to all authenticated connected clients using XEP-0096 (SI File Transfer) and XEP-0047 (IBB).
     */
    suspend fun sendFileToClient(senderJid: String, filePath: String, fileName: String, mimeType: String): Boolean {
        val from = senderJid.trim()
        if (from.isEmpty() || filePath.isBlank()) return false

        val file = File(filePath)
        if (!file.exists() || !file.isFile) return false

        val sessionsSnapshot = getEstablishedSessionsSnapshot()
        if (sessionsSnapshot.isEmpty()) return false

        var sentAny = false
        for (session in sessionsSnapshot) {
            if (sendFileToSession(session, from, file, fileName, mimeType)) {
                sentAny = true
            }
        }
        return sentAny
    }

    private suspend fun sendFileToSession(
        session: ClientSession,
        senderJid: String,
        file: File,
        fileName: String,
        mimeType: String
    ): Boolean {
        val from = senderJid
        val fileSize = file.length()
        val name = fileName.ifEmpty { file.name }
        val mime = mimeType.ifEmpty { "application/octet-stream" }
        val siId = "si-${UUID.randomUUID().toString().take(8)}"
        val ibbSid = "ibb-${UUID.randomUUID().toString().replace("-", "").take(16)}"
        val blockSize = 4096

        val toJid = session.boundJid

        val siOffer = "<iq type='set' id='$siId' from='${XmlUtils.escapeAttribute(from)}' to='${XmlUtils.escapeAttribute(toJid)}'>" +
            "<si xmlns='${XmppConstants.SI_NS}' id='$siId' mime-type='${XmlUtils.escapeAttribute(mime)}' profile='${XmppConstants.SI_FILE_PROFILE}'>" +
            "<file xmlns='${XmppConstants.SI_FILE_PROFILE}' name='${XmlUtils.escapeAttribute(name)}' size='$fileSize'/>" +
            "<feature xmlns='http://jabber.org/protocol/feature-neg'>" +
            "<x xmlns='jabber:x:data' type='form'>" +
            "<field var='stream-method' type='list-single'>" +
            "<option><value>${XmppConstants.IBB_NS}</value></option>" +
            "</field></x></feature></si></iq>"

        val deferred = CompletableDeferred<Unit>()
        session.iqResultDeferreds[siId] = deferred
        if (!sendRaw(session, siOffer)) {
            session.iqResultDeferreds.remove(siId)
            return false
        }

        return try {
            withContext(Dispatchers.IO) {
                withTimeoutOrNull(30_000L) { deferred.await() }
            } ?: run {
                Log.w(TAG, "SI result timeout")
                return false
            }

            val ibbOpenId = "ibb-open-$ibbSid"
            val ibbOpenXml = "<iq type='set' id='$ibbOpenId' from='${XmlUtils.escapeAttribute(from)}' to='${XmlUtils.escapeAttribute(toJid)}'>" +
                "<open xmlns='${XmppConstants.IBB_NS}' sid='$ibbSid' block-size='$blockSize' stanza='iq'/></iq>"

            val openDeferred = CompletableDeferred<Unit>()
            session.iqResultDeferreds[ibbOpenId] = openDeferred
            if (!sendRaw(session, ibbOpenXml)) {
                session.iqResultDeferreds.remove(ibbOpenId)
                return false
            }
            withContext(Dispatchers.IO) {
                withTimeoutOrNull(30_000L) { openDeferred.await() }
            } ?: run {
                Log.w(TAG, "IBB open result timeout")
                return false
            }

            FileInputStream(file).use { input ->
                val buffer = ByteArray(blockSize)
                var seq = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    val b64 = android.util.Base64.encodeToString(
                        buffer,
                        0,
                        read,
                        android.util.Base64.NO_WRAP
                    )
                    val dataId = "ibb-data-$ibbSid-$seq"
                    val dataXml = "<iq type='set' id='$dataId' from='${XmlUtils.escapeAttribute(from)}' to='${XmlUtils.escapeAttribute(toJid)}'>" +
                        "<data xmlns='${XmppConstants.IBB_NS}' sid='$ibbSid' seq='$seq'>$b64</data></iq>"

                    val dataDeferred = CompletableDeferred<Unit>()
                    session.iqResultDeferreds[dataId] = dataDeferred
                    if (!sendRaw(session, dataXml)) break
                    withContext(Dispatchers.IO) {
                        withTimeoutOrNull(10_000L) { dataDeferred.await() }
                    } ?: run {
                        Log.w(TAG, "IBB data ack timeout seq=$seq sid=$ibbSid")
                        return false
                    }
                    seq = (seq + 1) and 0xFFFF
                }
            }

            val closeId = "ibb-close-$ibbSid"
            val closeXml = "<iq type='set' id='$closeId' from='${XmlUtils.escapeAttribute(from)}' to='${XmlUtils.escapeAttribute(toJid)}'>" +
                "<close xmlns='${XmppConstants.IBB_NS}' sid='$ibbSid'/></iq>"

            val closeDeferred = CompletableDeferred<Unit>()
            session.iqResultDeferreds[closeId] = closeDeferred
            sendRaw(session, closeXml)
            withContext(Dispatchers.IO) {
                withTimeoutOrNull(5_000L) { closeDeferred.await() }
            }
            true
        } finally {
            session.iqResultDeferreds.remove(siId)
            for (key in session.iqResultDeferreds.keys) {
                if (key.contains(ibbSid)) {
                    session.iqResultDeferreds.remove(key)
                }
            }
        }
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

            val iface = builder.establish()
            if (iface == null) {
                _isVpnRunning.value = false
                stopSelfIfIdle()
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
            stopSelfIfIdle()
            false
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start internal VPN", e)
            _isVpnRunning.value = false
            stopSelfIfIdle()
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
        stopSelfIfIdle()
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    fun startMicCapture(): Boolean {
        synchronized(micGuard) {
            if (micJob?.isActive == true) return true
            micStopRequested = false
        }

        val signalDecoder = AudioSignalDecoder { event -> appendMicDebug(event) }
        val micAnalyzer = MicSignalAnalyzer(MIC_SAMPLE_RATE)
        val captureHandle = signalDecoder.createAudioRecord()
        val recorder = captureHandle.record
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            appendMicDebug("Mic init failed")
            _status.value = "Mic init failed"
            _micSpectrum.value = MicSpectrumFrame.EMPTY
            stopSelfIfIdle()
            return false
        }

        synchronized(micGuard) {
            micRecorder = recorder
        }
        _isMicCapturing.value = true
        _status.value = "Mic capture started (${MIC_SAMPLE_RATE} Hz, ${captureHandle.sourceLabel})"
        appendMicDebug("Listening (${captureHandle.sourceLabel}, ${MIC_SAMPLE_RATE} Hz)")

        val decodeQueue = Channel<String>(Channel.UNLIMITED)
        val decodeJob = serviceScope.launch(Dispatchers.IO) {
            for (cipherText in decodeQueue) {
                try {
                    handleDecodedMicCipherText(cipherText)
                } catch (e: Exception) {
                    Log.e(TAG, "Mic decoded message handling failed", e)
                }
            }
        }

        micJob = serviceScope.launch(Dispatchers.IO) {
            try {
                signalDecoder.listen(
                    record = recorder,
                    shouldContinue = { !micStopRequested },
                    onPcmChunk = { samples, count ->
                        micAnalyzer.offer(samples, count)?.let { frame ->
                            _micSpectrum.value = frame
                        }
                    },
                    onDecoded = { cipherText ->
                        val normalized = cipherText.trim()
                        if (normalized.isNotEmpty()) {
                            decodeQueue.trySend(normalized)
                        }
                    }
                )
                if (!micStopRequested) {
                    appendMicDebug("Capture loop ended without stop request")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Mic capture failed", e)
                appendMicDebug("Capture failed: ${e.javaClass.simpleName}")
            } finally {
                decodeQueue.close()
                withTimeoutOrNull(2_000L) {
                    decodeJob.join()
                } ?: decodeJob.cancel()
                runCatching { recorder.release() }
                synchronized(micGuard) {
                    micRecorder = null
                }
                _micSpectrum.value = micAnalyzer.reset()
                _isMicCapturing.value = false
                micStopRequested = false
                appendMicDebug("Capture stopped")
                stopSelfIfIdle()
            }
        }
        return true
    }

    fun stopMicCapture() {
        val recorder = synchronized(micGuard) {
            micStopRequested = true
            micRecorder
        }
        appendMicDebug("Capture stopping")
        runCatching { recorder?.stop() }
        _micSpectrum.value = MicSpectrumFrame.EMPTY
        _status.value = "Mic capture stopping..."
    }

    fun setMicDebugEnabled(enabled: Boolean) {
        _isMicDebugEnabled.value = enabled
        _micDebugLines.value = if (enabled) {
            listOf(formatMicDebugLine("Debug mode enabled"))
        } else {
            emptyList()
        }
    }

    fun appendMicDebug(message: String) {
        if (!_isMicDebugEnabled.value) return
        val line = formatMicDebugLine(message)
        _micDebugLines.update { current ->
            val next = current + line
            if (next.size > 500) next.takeLast(500) else next
        }
    }

    private fun formatMicDebugLine(message: String): String {
        val now = Date()
        return String.format(
            Locale.US,
            "%1\$tH:%1\$tM:%1\$tS.%1\$tL  %2\$s",
            now,
            message
        )
    }

    private suspend fun handleDecodedMicCipherText(cipherText: String) {
        val decoded = audioMessageModule.decodeCipherText(cipherText)
        if (decoded == null) {
            appendMicDebug("Payload decode failed: ${audioMessageModule.diagnoseCipherText(cipherText)}")
            appendMicDebug(
                "Cipher text stats len=${cipherText.length} preview=${previewMicDebugText(cipherText)}"
            )
            _status.value = "Mic decode failed"
            Log.w(TAG, "Mic decode failed: CRC/cipher validation failed")
            return
        }
        appendMicDebug(
            "Payload decrypted s=${decoded.sender.length} r=${decoded.receiver.length} b=${decoded.body.length}"
        )
        handleDecodedMicMessage(decoded)
    }

    private suspend fun handleDecodedMicMessage(decoded: AudioMessageModule.DecodedAudioMessage) {
        val sender = decoded.sender.trim()
        val receiver = decoded.receiver.trim()
        val body = decoded.body.trim()
        Log.i(TAG, "Mic decode result sender=$sender receiver=$receiver body=$body")
        if (sender.isEmpty() || receiver.isEmpty() || body.isEmpty()) {
            appendMicDebug("Message incomplete s=${sender.length} r=${receiver.length} b=${body.length}")
            _status.value = "Mic decode incomplete"
            return
        }
        val sent = sendMessageToJid(sender, receiver, body)
        appendMicDebug(if (sent) "Message routed to $receiver" else "No connected client for $receiver")
        _status.value = if (sent) {
            "Mic message sent to $receiver"
        } else {
            "No connected client for $receiver"
        }
    }

    private fun previewMicDebugText(value: String, limit: Int = 56): String {
        val sanitized = value.replace('\n', ' ').replace('\r', ' ').trim()
        if (sanitized.length <= limit) return sanitized
        return sanitized.take(limit) + "..."
    }

    private fun decodeAudioFileToPcm16Mono(file: File): ShortArray? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var selectedTrack = -1
        var sampleRate = MIC_SAMPLE_RATE
        var channelCount = 1
        var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
        try {
            extractor.setDataSource(file.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    selectedTrack = i
                    extractor.selectTrack(i)
                    channelCount = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    codec = MediaCodec.createDecoderByType(mime)
                    codec.configure(format, null, null, 0)
                    codec.start()
                    break
                }
            }
            if (selectedTrack == -1 || codec == null) return null

            val pcmOut = ByteArrayOutputStream()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val buffer = codec.getInputBuffer(inIndex) ?: continue
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(
                                inIndex,
                                0,
                                0,
                                0L,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputDone = true
                        } else {
                            val timeUs = extractor.sampleTime
                            codec.queueInputBuffer(inIndex, 0, size, timeUs, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIndex = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIndex >= 0 -> {
                        val outBuffer = codec.getOutputBuffer(outIndex) ?: continue
                        val chunk = ByteArray(info.size)
                        outBuffer.get(chunk)
                        outBuffer.clear()
                        if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                            val floats = FloatArray(chunk.size / 4)
                            java.nio.ByteBuffer.wrap(chunk)
                                .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                                .asFloatBuffer()
                                .get(floats)
                            val shorts = ShortArray(floats.size) { i ->
                                (floats[i].coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort()
                            }
                            pcmOut.write(shortsToBytesLE(shorts))
                        } else {
                            pcmOut.write(chunk)
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = codec.outputFormat
                        if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channelCount = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                        if (fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            pcmEncoding = fmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                    }
                }
            }

            val pcmBytes = pcmOut.toByteArray()
            if (pcmBytes.isEmpty()) return null

            var samples = bytesToShortsLE(pcmBytes)
            if (channelCount > 1) {
                samples = downmixToMono(samples, channelCount)
            }
            if (sampleRate != MIC_SAMPLE_RATE) {
                samples = resampleLinear(samples, sampleRate, MIC_SAMPLE_RATE)
            }
            return samples
        } catch (e: Exception) {
            Log.w(TAG, "Audio decode failed for ${file.name}", e)
            return null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun bytesToShortsLE(bytes: ByteArray): ShortArray {
        val count = bytes.size / 2
        val out = ShortArray(count)
        var i = 0
        var j = 0
        while (i + 1 < bytes.size) {
            val value = (bytes[i].toInt() and 0xFF) or (bytes[i + 1].toInt() shl 8)
            out[j] = value.toShort()
            i += 2
            j++
        }
        return out
    }

    private fun shortsToBytesLE(samples: ShortArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        var i = 0
        for (s in samples) {
            out[i] = (s.toInt() and 0xFF).toByte()
            out[i + 1] = ((s.toInt() ushr 8) and 0xFF).toByte()
            i += 2
        }
        return out
    }

    private fun downmixToMono(samples: ShortArray, channels: Int): ShortArray {
        if (channels <= 1) return samples
        val frames = samples.size / channels
        val mono = ShortArray(frames)
        var idx = 0
        for (i in 0 until frames) {
            var sum = 0
            for (c in 0 until channels) {
                sum += samples[idx++].toInt()
            }
            mono[i] = (sum / channels).toShort()
        }
        return mono
    }

    private fun resampleLinear(samples: ShortArray, srcRate: Int, dstRate: Int): ShortArray {
        if (srcRate == dstRate) return samples
        val outCount = ((samples.size.toLong() * dstRate) / srcRate).toInt().coerceAtLeast(1)
        val out = ShortArray(outCount)
        val scale = srcRate.toDouble() / dstRate.toDouble()
        for (i in 0 until outCount) {
            val srcPos = i * scale
            val idx = srcPos.toInt()
            val frac = srcPos - idx
            val s0 = samples[idx]
            val s1 = samples.getOrElse(idx + 1) { s0 }
            val value = (s0 * (1.0 - frac) + s1 * frac).toInt()
            out[i] = value.toShort()
        }
        return out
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

    private fun buildSessionId(): String {
        return "c-${UUID.randomUUID().toString().replace("-", "").take(8)}"
    }

    private fun getEstablishedSessionsSnapshot(): List<ClientSession> {
        return synchronized(sessionGuard) {
            sessions.values.filter { it.handshakeState == HandshakeState.ESTABLISHED }.toList()
        }
    }

    private fun getAllSessionsSnapshot(): List<ClientSession> {
        return synchronized(sessionGuard) {
            sessions.values.toList()
        }
    }

    private fun updateConnectedClientsState() {
        _connectedClients.value = getEstablishedSessionsSnapshot().size
    }

    private fun buildListeningStatus(): String {
        return if (acceptJobDirectTls?.isActive == true) {
            "Listening on 5222 and 5223"
        } else {
            "Listening on 5222"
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

            val initialState = if (mode == ConnectionMode.DIRECT_TLS) {
                HandshakeState.WAIT_STREAM_TLS
            } else {
                HandshakeState.WAIT_STREAM_INIT
            }
            val session = ClientSession(
                sessionId = buildSessionId(),
                socket = activeSocket,
                input = activeSocket.getInputStream(),
                output = activeSocket.getOutputStream(),
                initialState = initialState
            )
            synchronized(sessionGuard) {
                sessions[session.sessionId] = session
            }
            updateConnectedClientsState()
            _status.value = if (mode == ConnectionMode.DIRECT_TLS) {
                "Client ${session.sessionId} connected via Direct TLS. Active clients: ${_connectedClients.value}"
            } else {
                "Client ${session.sessionId} connected. Active clients: ${_connectedClients.value}"
            }
            session.readerJob = serviceScope.launch { readClientLoop(session) }
        } catch (e: IOException) {
            Log.e(TAG, "Client setup failed", e)
            _status.value = "Client setup failed"
        }
    }

    private suspend fun readClientLoop(session: ClientSession) {
        try {
            while (currentCoroutineContext().isActive) {
                val socket = session.socket
                val input = session.input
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
                        when (processIncomingFragment(session, fragment)) {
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
            Log.i(TAG, "Client ${session.sessionId} disconnected: ${e.message}")
        } catch (e: Exception) {
            Log.e(TAG, "Read loop error for session ${session.sessionId}", e)
        } finally {
            closeClientSession(session.sessionId)
            Log.i(TAG, "Client session ${session.sessionId} ended")
            _status.value = if (_isServerRunning.value) {
                "Active clients: ${_connectedClients.value}. ${buildListeningStatus()}"
            } else {
                "Server stopped"
            }
        }
    }

    private suspend fun processIncomingFragment(session: ClientSession, fragment: String): ReaderAction {
        val stanza = stanzaParser.parseStanza(fragment)
        Log.d(TAG, "Incoming stanza in session=${session.sessionId} state=${session.handshakeState} -> ${stanzaLabel(stanza)}")

        when (session.handshakeState) {
            HandshakeState.WAIT_STREAM_INIT -> {
                if (stanza is ParsedStanza.StreamOpen) {
                    if (sendRaw(session, XmppConstants.STREAM_FEATURES_STARTTLS)) {
                        session.handshakeState = HandshakeState.WAIT_STARTTLS
                        _status.value = "STARTTLS required. Waiting for <starttls>..."
                    } else {
                        return ReaderAction.STOP_SESSION
                    }
                }
            }

            HandshakeState.WAIT_STARTTLS -> {
                if (stanza is ParsedStanza.StartTls) {
                    if (!sendRaw(session, TLS_PROCEED)) {
                        return ReaderAction.STOP_SESSION
                    }

                    if (!upgradeSocketToTls(session)) {
                        _status.value = "TLS handshake failed"
                        closeClientSession(session.sessionId)
                        return ReaderAction.STOP_SESSION
                    }

                    session.handshakeState = HandshakeState.WAIT_STREAM_TLS
                    _status.value = "TLS active. Waiting for secure <stream:stream>..."
                    return ReaderAction.RESTART_READER
                }
            }

            HandshakeState.WAIT_STREAM_TLS -> {
                if (stanza is ParsedStanza.StreamOpen) {
                    if (sendRaw(session, XmppConstants.STREAM_FEATURES_AUTH)) {
                        session.handshakeState = HandshakeState.WAIT_AUTH
                        _status.value = "Secure SASL features sent. Waiting for <auth>..."
                    } else {
                        return ReaderAction.STOP_SESSION
                    }
                }
            }

            HandshakeState.WAIT_AUTH -> {
                if (stanza is ParsedStanza.Auth) {
                    if (!stanza.mechanism.equals("PLAIN", ignoreCase = true)) {
                        if (!sendRaw(session, XmppConstants.AUTH_FAILURE_NOT_AUTHORIZED)) {
                            return ReaderAction.STOP_SESSION
                        }
                        _status.value = "Auth failed: unsupported mechanism"
                        return ReaderAction.CONTINUE
                    }

                    if (stanza.payload.isNullOrBlank()) {
                        if (!sendRaw(session, XmppConstants.AUTH_CHALLENGE_EMPTY)) {
                            return ReaderAction.STOP_SESSION
                        }
                        session.handshakeState = HandshakeState.WAIT_AUTH_RESPONSE
                        _status.value = "Waiting for SASL response payload..."
                        return ReaderAction.CONTINUE
                    }

                    when (processPlainAuthentication(session, stanza.payload)) {
                        AuthResult.SUCCESS -> return ReaderAction.CONTINUE
                        AuthResult.FAILED -> return ReaderAction.CONTINUE
                        AuthResult.IO_ERROR -> return ReaderAction.STOP_SESSION
                    }
                }
            }

            HandshakeState.WAIT_AUTH_RESPONSE -> {
                when (stanza) {
                    is ParsedStanza.Response -> {
                        when (processPlainAuthentication(session, stanza.payload)) {
                            AuthResult.SUCCESS -> return ReaderAction.CONTINUE
                            AuthResult.FAILED -> {
                                session.handshakeState = HandshakeState.WAIT_AUTH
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
                            if (!sendRaw(session, XmppConstants.AUTH_FAILURE_NOT_AUTHORIZED)) {
                                return ReaderAction.STOP_SESSION
                            }
                            session.handshakeState = HandshakeState.WAIT_AUTH
                            _status.value = "Auth failed: unsupported mechanism"
                            return ReaderAction.CONTINUE
                        }
                        when (processPlainAuthentication(session, stanza.payload)) {
                            AuthResult.SUCCESS -> return ReaderAction.CONTINUE
                            AuthResult.FAILED -> {
                                session.handshakeState = HandshakeState.WAIT_AUTH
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
                    if (sendRaw(session, XmppConstants.STREAM_FEATURES_BIND)) {
                        session.handshakeState = HandshakeState.WAIT_BIND
                        _status.value = "Bind feature sent. Waiting for IQ bind..."
                    } else {
                        return ReaderAction.STOP_SESSION
                    }
                }
            }

            HandshakeState.WAIT_BIND -> {
                if (stanza is ParsedStanza.BindRequest) {
                    val bindId = stanza.id?.takeIf { it.isNotBlank() } ?: "bind-1"
                    val username = session.authenticatedUsername ?: "user"
                    val resource = stanza.resource?.trim().takeUnless { it.isNullOrBlank() } ?: "Android"
                    val safeResource = sanitizeResource(resource)
                    val jid = "$username@localhost/$safeResource"
                    session.boundJid = jid
                    val bindResult =
                        "<iq type='result' id='${XmlUtils.escapeAttribute(bindId)}'><bind xmlns='urn:ietf:params:xml:ns:xmpp-bind'><jid>${XmlUtils.escapeText(jid)}</jid></bind></iq>"
                    if (sendRaw(session, bindResult)) {
                        session.handshakeState = HandshakeState.ESTABLISHED
                        updateConnectedClientsState()
                        _status.value = "Session established for $jid. Active clients: ${_connectedClients.value}"
                    } else {
                        return ReaderAction.STOP_SESSION
                    }
                }
            }

                HandshakeState.ESTABLISHED -> {
                    when (stanza) {
                        is ParsedStanza.Message -> {
                            handleIncomingMessage(session, stanza)
                        }
                    is ParsedStanza.Presence -> {
                        handlePresence(session, stanza)
                    }
                    is ParsedStanza.PingRequest -> {
                        if (!handlePingRequest(session, stanza)) {
                            return ReaderAction.STOP_SESSION
                        }
                    }
                    is ParsedStanza.RosterRequest -> {
                        if (!handleRosterRequest(session, stanza)) {
                            return ReaderAction.STOP_SESSION
                        }
                    }
                    is ParsedStanza.SessionRequest -> {
                        if (!handleSessionRequest(session, stanza)) {
                            return ReaderAction.STOP_SESSION
                        }
                    }
                    is ParsedStanza.VersionRequest -> {
                        if (!handleVersionRequest(session, stanza)) {
                            return ReaderAction.STOP_SESSION
                        }
                    }
                    is ParsedStanza.DiscoInfoRequest -> {
                        if (!handleDiscoInfoRequest(session, stanza)) {
                            return ReaderAction.STOP_SESSION
                        }
                    }
                    is ParsedStanza.DiscoItemsRequest -> {
                        if (!handleDiscoItemsRequest(session, stanza)) {
                            return ReaderAction.STOP_SESSION
                        }
                    }
                    is ParsedStanza.AudioListRequest -> {
                        if (!handleAudioListRequest(session, stanza)) {
                            return ReaderAction.STOP_SESSION
                        }
                    }
                    is ParsedStanza.AudioDecryptRequest -> {
                        if (!handleAudioDecryptRequest(session, stanza)) {
                            return ReaderAction.STOP_SESSION
                        }
                    }
                    is ParsedStanza.SiFileTransferOffer -> {
                        if (!handleIncomingSiFileOffer(session, stanza)) {
                            return ReaderAction.STOP_SESSION
                        }
                    }
                    is ParsedStanza.SiFileTransferResult -> {
                        stanza.iqId?.let { id -> session.iqResultDeferreds.remove(id)?.complete(Unit) }
                    }
                    is ParsedStanza.IqResult -> {
                        stanza.iqId?.let { id -> session.iqResultDeferreds.remove(id)?.complete(Unit) }
                    }
                    is ParsedStanza.IqGeneric -> {
                        if (!handleGenericIq(session, stanza)) {
                            return ReaderAction.STOP_SESSION
                        }
                    }
                    is ParsedStanza.IbbOpen -> {
                        handleIbbOpen(session, stanza)
                    }
                    is ParsedStanza.IbbData -> {
                        handleIbbData(session, stanza)
                    }
                    is ParsedStanza.IbbClose -> {
                        handleIbbClose(session, stanza)
                    }
                    is ParsedStanza.StreamClose -> {
                        closeClientSession(session.sessionId)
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
            is ParsedStanza.Presence -> "presence"
            is ParsedStanza.PingRequest -> "ping-request"
            is ParsedStanza.RosterRequest -> "roster-request"
            is ParsedStanza.SessionRequest -> "session-request"
            is ParsedStanza.VersionRequest -> "version-request"
            is ParsedStanza.DiscoInfoRequest -> "disco-info-request"
            is ParsedStanza.DiscoItemsRequest -> "disco-items-request"
            is ParsedStanza.AudioListRequest -> "audio-list-request"
            is ParsedStanza.AudioDecryptRequest -> "audio-decrypt-request"
            is ParsedStanza.SiFileTransferOffer -> "si-file-offer"
            is ParsedStanza.SiFileTransferResult -> "si-file-result"
            is ParsedStanza.IqResult -> "iq-result"
            is ParsedStanza.IqGeneric -> "iq-generic"
            is ParsedStanza.IbbOpen -> "ibb-open"
            is ParsedStanza.IbbData -> "ibb-data"
            is ParsedStanza.IbbClose -> "ibb-close"
            is ParsedStanza.Unknown -> "unknown"
        }
    }

    private fun handlePresence(session: ClientSession, stanza: ParsedStanza.Presence) {
        val type = stanza.type?.ifBlank { "available" } ?: "available"
        val from = stanza.from?.ifBlank { session.boundJid } ?: session.boundJid
        _status.value = "Presence $type from $from"
    }

    private suspend fun handlePingRequest(session: ClientSession, stanza: ParsedStanza.PingRequest): Boolean {
        val iqId = stanza.iqId ?: "ping-${System.currentTimeMillis()}"
        val requester = stanza.iqFrom ?: session.boundJid
        val responder = stanza.iqTo?.takeIf { it.isNotBlank() } ?: session.boundJid
        val resultXml =
            "<iq type='result' id='${XmlUtils.escapeAttribute(iqId)}' from='${XmlUtils.escapeAttribute(responder)}' to='${XmlUtils.escapeAttribute(requester)}'/>"
        return sendRaw(session, resultXml)
    }

    private suspend fun handleRosterRequest(session: ClientSession, stanza: ParsedStanza.RosterRequest): Boolean {
        val iqId = stanza.iqId ?: "roster-${System.currentTimeMillis()}"
        val requester = stanza.iqFrom ?: session.boundJid
        val responder = stanza.iqTo?.takeIf { it.isNotBlank() } ?: session.boundJid
        val resultXml =
            "<iq type='result' id='${XmlUtils.escapeAttribute(iqId)}' from='${XmlUtils.escapeAttribute(responder)}' to='${XmlUtils.escapeAttribute(requester)}'><query xmlns='${XmppConstants.ROSTER_NS}' ver='1'/></iq>"
        return sendRaw(session, resultXml)
    }

    private suspend fun handleSessionRequest(session: ClientSession, stanza: ParsedStanza.SessionRequest): Boolean {
        val iqId = stanza.iqId ?: "session-${System.currentTimeMillis()}"
        val requester = stanza.iqFrom ?: session.boundJid
        val responder = stanza.iqTo?.takeIf { it.isNotBlank() } ?: session.boundJid
        val resultXml =
            "<iq type='result' id='${XmlUtils.escapeAttribute(iqId)}' from='${XmlUtils.escapeAttribute(responder)}' to='${XmlUtils.escapeAttribute(requester)}'/>"
        return sendRaw(session, resultXml)
    }

    private suspend fun handleVersionRequest(session: ClientSession, stanza: ParsedStanza.VersionRequest): Boolean {
        val iqId = stanza.iqId ?: "version-${System.currentTimeMillis()}"
        val requester = stanza.iqFrom ?: session.boundJid
        val responder = stanza.iqTo?.takeIf { it.isNotBlank() } ?: session.boundJid
        val resultXml =
            "<iq type='result' id='${XmlUtils.escapeAttribute(iqId)}' from='${XmlUtils.escapeAttribute(responder)}' to='${XmlUtils.escapeAttribute(requester)}'><query xmlns='${XmppConstants.VERSION_NS}'><name>Local XMPP Mini-Server Broker</name><version>1.0</version><os>Android</os></query></iq>"
        return sendRaw(session, resultXml)
    }

    private suspend fun handleGenericIq(session: ClientSession, stanza: ParsedStanza.IqGeneric): Boolean {
        val iqId = stanza.iqId ?: "iq-${System.currentTimeMillis()}"
        val requester = stanza.iqFrom ?: session.boundJid
        val responder = stanza.iqTo?.takeIf { it.isNotBlank() } ?: session.boundJid
        val errorXml =
            "<iq type='error' id='${XmlUtils.escapeAttribute(iqId)}' from='${XmlUtils.escapeAttribute(responder)}' to='${XmlUtils.escapeAttribute(requester)}'><error type='cancel'><feature-not-implemented xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></iq>"
        return sendRaw(session, errorXml)
    }

    private suspend fun handleDiscoInfoRequest(session: ClientSession, stanza: ParsedStanza.DiscoInfoRequest): Boolean {
        val iqId = stanza.iqId ?: "disco-info-${System.currentTimeMillis()}"
        val requester = stanza.iqFrom ?: session.boundJid
        val addressedTo = stanza.iqTo.orEmpty()
        val responder = stanza.iqTo?.takeIf { it.isNotBlank() } ?: "localhost"
        val isContactEntity = addressedTo.contains("@")
        val identity = if (isContactEntity) {
            "<identity category='client' type='phone' name='Broker Contact'/>"
        } else {
            "<identity category='server' type='im' name='Local XMPP Broker'/>"
        }
        val nodeAttr = stanza.node?.takeIf { it.isNotBlank() }?.let {
            " node='${XmlUtils.escapeAttribute(it)}'"
        }.orEmpty()
        val features = listOf(
            XmppConstants.DISCO_INFO_NS,
            XmppConstants.DISCO_ITEMS_NS,
            XmppConstants.SI_NS,
            XmppConstants.SI_FILE_PROFILE,
            XmppConstants.IBB_NS
        ).joinToString(separator = "") { feature ->
            "<feature var='${XmlUtils.escapeAttribute(feature)}'/>"
        }
        val resultXml =
            "<iq type='result' id='${XmlUtils.escapeAttribute(iqId)}' from='${XmlUtils.escapeAttribute(responder)}' to='${XmlUtils.escapeAttribute(requester)}'><query xmlns='${XmppConstants.DISCO_INFO_NS}'$nodeAttr>$identity$features</query></iq>"
        return sendRaw(session, resultXml)
    }

    private suspend fun handleDiscoItemsRequest(session: ClientSession, stanza: ParsedStanza.DiscoItemsRequest): Boolean {
        val iqId = stanza.iqId ?: "disco-items-${System.currentTimeMillis()}"
        val requester = stanza.iqFrom ?: session.boundJid
        val responder = stanza.iqTo?.takeIf { it.isNotBlank() } ?: "localhost"
        val nodeAttr = stanza.node?.takeIf { it.isNotBlank() }?.let {
            " node='${XmlUtils.escapeAttribute(it)}'"
        }.orEmpty()
        val resultXml =
            "<iq type='result' id='${XmlUtils.escapeAttribute(iqId)}' from='${XmlUtils.escapeAttribute(responder)}' to='${XmlUtils.escapeAttribute(requester)}'><query xmlns='${XmppConstants.DISCO_ITEMS_NS}'$nodeAttr/></iq>"
        return sendRaw(session, resultXml)
    }

    private suspend fun handleIncomingSiFileOffer(session: ClientSession, stanza: ParsedStanza.SiFileTransferOffer): Boolean {
        val iqId = stanza.iqId ?: return false
        val sender = stanza.iqFrom ?: return false
        val responder = stanza.iqTo?.takeIf { it.isNotBlank() } ?: "localhost"
        val siId = stanza.siId?.takeIf { it.isNotBlank() } ?: iqId
        val fileName = sanitizeFileName(stanza.fileName ?: "incoming-${System.currentTimeMillis()}.bin")
        val mimeType = stanza.mimeType?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
        val fileSize = stanza.fileSize ?: 0L

        synchronized(session.transferGuard) {
            session.pendingIncomingFileOffers.addLast(
                PendingIncomingFileOffer(
                    senderJid = sender,
                    iqId = iqId,
                    siId = siId,
                    fileName = fileName,
                    mimeType = mimeType,
                    fileSize = fileSize
                )
            )
        }

        _status.value = "Incoming file offer from $sender: $fileName"

        val resultXml =
            "<iq type='result' id='${XmlUtils.escapeAttribute(iqId)}' from='${XmlUtils.escapeAttribute(responder)}' to='${XmlUtils.escapeAttribute(sender)}'>" +
                "<si xmlns='${XmppConstants.SI_NS}'>" +
                "<feature xmlns='${XmppConstants.FEATURE_NEG_NS}'>" +
                "<x xmlns='${XmppConstants.X_DATA_NS}' type='submit'>" +
                "<field var='stream-method'><value>${XmppConstants.IBB_NS}</value></field>" +
                "</x></feature></si></iq>"
        return sendRaw(session, resultXml)
    }

    private suspend fun handleIbbOpen(session: ClientSession, stanza: ParsedStanza.IbbOpen): Boolean {
        val iqId = stanza.iqId ?: return false
        val sender = stanza.iqFrom ?: return false
        val sid = stanza.sid ?: return false

        val pendingOffer = synchronized(session.transferGuard) {
            session.pendingIncomingFileOffers.firstOrNull { it.senderJid == sender }?.also {
                session.pendingIncomingFileOffers.remove(it)
            }
        }

        val fileName = pendingOffer?.fileName ?: "incoming-$sid.bin"
        val mimeType = pendingOffer?.mimeType ?: "application/octet-stream"
        val fileSize = pendingOffer?.fileSize ?: 0L
        val file = prepareIncomingTransferFile(fileName)
        val output = try {
            BufferedOutputStream(FileOutputStream(file))
        } catch (e: IOException) {
            Log.e(TAG, "Failed to open incoming transfer file", e)
            return sendIqError(session, iqId, sender)
        }

        session.activeIncomingIbbTransfers[sid] = ActiveIncomingIbbTransfer(
            senderJid = sender,
            sid = sid,
            fileName = fileName,
            mimeType = mimeType,
            expectedSize = fileSize,
            targetFile = file,
            output = output
        )

        _status.value = "Receiving file from $sender: $fileName"
        val resultXml = "<iq type='result' id='${XmlUtils.escapeAttribute(iqId)}' to='${XmlUtils.escapeAttribute(sender)}'/>"
        return sendRaw(session, resultXml)
    }

    private suspend fun handleIbbData(session: ClientSession, stanza: ParsedStanza.IbbData): Boolean {
        val iqId = stanza.iqId ?: return false
        val sender = stanza.iqFrom ?: return false
        val sid = stanza.sid ?: return false
        val transfer = session.activeIncomingIbbTransfers[sid] ?: return sendIqError(session, iqId, sender)

        val decoded = try {
            android.util.Base64.decode(stanza.base64Data ?: "", android.util.Base64.DEFAULT)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Invalid IBB payload for sid=$sid", e)
            return sendIqError(session, iqId, sender)
        }

        return try {
            transfer.output.write(decoded)
            transfer.receivedBytes += decoded.size.toLong()
            val resultXml = "<iq type='result' id='${XmlUtils.escapeAttribute(iqId)}' to='${XmlUtils.escapeAttribute(sender)}'/>"
            sendRaw(session, resultXml)
        } catch (e: IOException) {
            Log.e(TAG, "Failed to write IBB chunk sid=$sid", e)
            closeIncomingTransfer(session, sid, deleteFile = true)
            sendIqError(session, iqId, sender)
        }
    }

    private suspend fun handleIbbClose(session: ClientSession, stanza: ParsedStanza.IbbClose): Boolean {
        val iqId = stanza.iqId ?: return false
        val sender = stanza.iqFrom ?: return false
        val sid = stanza.sid ?: return false
        val transfer = session.activeIncomingIbbTransfers.remove(sid)
        if (transfer != null) {
            try {
                transfer.output.flush()
            } catch (_: IOException) {
            }
            try {
                transfer.output.close()
            } catch (_: IOException) {
            }
            publishIncomingFileTransfer(session, transfer)
        }
        val resultXml = "<iq type='result' id='${XmlUtils.escapeAttribute(iqId)}' to='${XmlUtils.escapeAttribute(sender)}'/>"
        return sendRaw(session, resultXml)
    }

    private fun prepareIncomingTransferFile(fileName: String): File {
        val dir = File(filesDir, "incoming_files")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return File(dir, "${System.currentTimeMillis()}-${sanitizeFileName(fileName)}")
    }

    private suspend fun sendIqError(session: ClientSession, iqId: String, toJid: String): Boolean {
        val xml =
            "<iq type='error' id='${XmlUtils.escapeAttribute(iqId)}' to='${XmlUtils.escapeAttribute(toJid)}'><error type='cancel'><internal-server-error xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></iq>"
        return sendRaw(session, xml)
    }

    private fun closeIncomingTransfer(session: ClientSession, sid: String, deleteFile: Boolean) {
        val transfer = session.activeIncomingIbbTransfers.remove(sid) ?: return
        try {
            transfer.output.close()
        } catch (_: IOException) {
        }
        if (deleteFile) {
            runCatching { transfer.targetFile.delete() }
        }
    }

    private fun publishIncomingFileTransfer(session: ClientSession, transfer: ActiveIncomingIbbTransfer) {
        val sizeLabel = if (transfer.expectedSize > 0L) {
            "${transfer.receivedBytes}/${transfer.expectedSize} bytes"
        } else {
            "${transfer.receivedBytes} bytes"
        }
        val item = InterceptedMessage(
            from = transfer.senderJid,
            to = session.boundJid,
            body = "[file] ${transfer.fileName} ($sizeLabel)"
        )
        _messages.update { current ->
            val next = current + item
            if (next.size > 200) next.takeLast(200) else next
        }
        _status.value = "Received file ${transfer.fileName} from ${transfer.senderJid}"
        Log.i(
            TAG,
            "Stored incoming file ${transfer.fileName} at ${transfer.targetFile.absolutePath} (${transfer.receivedBytes} bytes)"
        )
    }

    private fun sanitizeFileName(value: String): String {
        val cleaned = value.trim().replace(Regex("[^A-Za-z0-9._-]"), "_")
        return cleaned.ifEmpty { "file.bin" }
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

    private fun upgradeSocketToTls(session: ClientSession): Boolean {
        val context = synchronized(socketGuard) { tlsContext } ?: return false
        val plainSocket = session.socket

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
            session.socket = sslSocket
            session.input = sslSocket.inputStream
            session.output = sslSocket.outputStream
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

    private suspend fun processPlainAuthentication(session: ClientSession, payload: String?): AuthResult {
        val credentials = decodePlainCredentials(payload)
        if (credentials == null) {
            if (!sendRaw(session, XmppConstants.AUTH_FAILURE_MALFORMED)) {
                return AuthResult.IO_ERROR
            }
            _status.value = "Auth failed: malformed SASL payload"
            return AuthResult.FAILED
        }

        val (username, password) = credentials
        if (!accountStore.verifyCredentials(username, password)) {
            if (!sendRaw(session, XmppConstants.AUTH_FAILURE_NOT_AUTHORIZED)) {
                return AuthResult.IO_ERROR
            }
            _status.value = "Auth failed for ${normalizeAuthUsername(username)}"
            return AuthResult.FAILED
        }

        session.authenticatedUsername = normalizeAuthUsername(username)
        return if (sendRaw(session, XmppConstants.AUTH_SUCCESS)) {
            session.handshakeState = HandshakeState.WAIT_STREAM_POST_AUTH
            _status.value = "Auth accepted for ${session.authenticatedUsername}. Waiting for stream restart..."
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

    private suspend fun sendRaw(session: ClientSession, xml: String): Boolean {
        return withContext(Dispatchers.IO) {
            session.writeMutex.withLock {
                val output = session.output
                try {
                    output.write(xml.toByteArray(Charsets.UTF_8))
                    output.flush()
                    true
                } catch (e: IOException) {
                    Log.e(TAG, "Socket write failed", e)
                    closeClientSession(session.sessionId)
                    false
                }
            }
        }
    }

    private suspend fun handleIncomingMessage(session: ClientSession, stanza: ParsedStanza.Message) {
        publishIncomingMessage(stanza)
        handleMessageAudioPipeline(session, stanza)
        routeMessageToRecipients(session, stanza)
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

    private suspend fun routeMessageToRecipients(session: ClientSession, stanza: ParsedStanza.Message) {
        val toJid = stanza.to?.trim().orEmpty()
        val body = stanza.body?.trim().orEmpty()
        if (toJid.isEmpty() || body.isEmpty()) return

        val fromJid = stanza.from?.trim().takeUnless { it.isNullOrEmpty() } ?: session.boundJid
        sendMessageToJid(fromJid, toJid, body, excludeSessionId = session.sessionId)
    }

    private suspend fun sendMessageToJid(
        fromJid: String,
        toJid: String,
        body: String,
        excludeSessionId: String? = null
    ): Boolean {
        val targetBare = bareJid(toJid)
        val targets = getEstablishedSessionsSnapshot().filter {
            (excludeSessionId == null || it.sessionId != excludeSessionId) &&
                (it.boundJid.equals(toJid, ignoreCase = true) || bareJid(it.boundJid) == targetBare)
        }
        if (targets.isEmpty()) return false

        val xml =
            "<message from='${XmlUtils.escapeAttribute(fromJid)}' to='${XmlUtils.escapeAttribute(toJid)}' type='chat'><body>${XmlUtils.escapeText(body)}</body></message>"
        var sentAny = false
        targets.forEach { target ->
            if (sendRaw(target, xml)) sentAny = true
        }
        return sentAny
    }

    private fun handleMessageAudioPipeline(session: ClientSession, stanza: ParsedStanza.Message) {
        val body = stanza.body?.trim().orEmpty()
        if (body.isEmpty()) return

        val sender = stanza.from?.trim()?.substringBefore('@').takeUnless { it.isNullOrEmpty() } ?: session.boundJid
        val receiver = stanza.to?.trim()?.substringBefore('@').takeUnless { it.isNullOrEmpty() } ?: session.boundJid
        val direction = if (receiver.equals(session.boundJid, ignoreCase = true)) {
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
                sendAudioMetadataEvent(session, stored)
                enqueueEncryptedAudio(stored.audioPath)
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

    private fun enqueueEncryptedAudio(path: String) {
        synchronized(playbackGuard) {
            playbackQueue.addLast(path)
            if (playbackJob?.isActive == true) {
                return
            }
            playbackJob = serviceScope.launch(Dispatchers.IO) { drainEncryptedAudioQueue() }
        }
    }

    private suspend fun drainEncryptedAudioQueue() {
        try {
            while (currentCoroutineContext().isActive) {
                val next = synchronized(playbackGuard) {
                    val queued = playbackQueue.poll()
                    if (queued == null) {
                        isPlayingEncryptedAudio = false
                        null
                    } else {
                        isPlayingEncryptedAudio = true
                        queued
                    }
                } ?: return

                maximizeMediaVolume()
                val played = runCatching { playEncryptedAudioFile(next) }
                    .onFailure { Log.w(TAG, "Failed to play encrypted audio $next", it) }
                    .getOrDefault(false)
                if (!played) {
                    Log.w(TAG, "Encrypted audio playback ended early for $next")
                }

                if (currentCoroutineContext().isActive) {
                    delay(ENCRYPTED_PLAYBACK_GAP_MS)
                }
            }
        } finally {
            encryptedTonePlayer.stop()
            synchronized(playbackGuard) {
                isPlayingEncryptedAudio = false
                if (playbackQueue.isEmpty()) {
                    playbackJob = null
                }
            }
        }
    }

    private suspend fun playEncryptedAudioFile(path: String): Boolean {
        val pcm = encryptedToneSynthesizer.readPcm16Mono(File(path)) ?: return false
        return encryptedTonePlayer.playBlocking(pcm.samples, pcm.sampleRate)
    }

    private fun stopEncryptedAudioPlayback() {
        val activeJob = synchronized(playbackGuard) {
            playbackQueue.clear()
            isPlayingEncryptedAudio = false
            val job = playbackJob
            playbackJob = null
            job
        }
        activeJob?.cancel()
        encryptedTonePlayer.stop()
    }

    private suspend fun handleAudioListRequest(session: ClientSession, stanza: ParsedStanza.AudioListRequest): Boolean {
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
        return sendRaw(session, resultXml)
    }

    private suspend fun handleAudioDecryptRequest(session: ClientSession, stanza: ParsedStanza.AudioDecryptRequest): Boolean {
        val iqId = stanza.id?.takeIf { it.isNotBlank() } ?: "audio-decrypt-${System.currentTimeMillis()}"
        val messageId = stanza.messageId?.trim().orEmpty()
        if (messageId.isEmpty()) {
            val malformed =
                "<iq type='error' id='${XmlUtils.escapeAttribute(iqId)}'><error type='modify'><bad-request xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></iq>"
            return sendRaw(session, malformed)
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
        return sendRaw(session, resultXml)
    }

    private suspend fun sendAudioMetadataEvent(session: ClientSession, stored: AudioMessageEntity): Boolean {
        val eventFrom = "audio-module@localhost/Broker"
        val eventTo = session.boundJid
        val eventXml =
            "<message from='${XmlUtils.escapeAttribute(eventFrom)}' to='${XmlUtils.escapeAttribute(eventTo)}' type='headline'><event xmlns='${XmppConstants.AUDIO_NS}' messageId='${XmlUtils.escapeAttribute(stored.id)}' conversationId='${XmlUtils.escapeAttribute(stored.conversationId)}' audioPath='${XmlUtils.escapeAttribute(stored.audioPath)}' audioUri='${XmlUtils.escapeAttribute("xmpp-audio://${stored.id}")}' durationMs='${stored.audioDurationMs}' encryption='${XmlUtils.escapeAttribute(XmppConstants.AUDIO_ENCRYPTION)}' timestamp='${stored.timestamp}' direction='${XmlUtils.escapeAttribute(stored.direction)}' codec='${XmlUtils.escapeAttribute(stored.codec)}'/></message>"
        return sendRaw(session, eventXml)
    }

    private fun closeClientSession(sessionId: String) {
        val session = synchronized(sessionGuard) {
            sessions.remove(sessionId)
        } ?: return
        session.readerJob?.cancel()
        session.iqResultDeferreds.clear()
        synchronized(session.transferGuard) {
            session.pendingIncomingFileOffers.clear()
        }
        session.activeIncomingIbbTransfers.values.forEach { transfer ->
            try {
                transfer.output.close()
            } catch (_: IOException) {
            }
        }
        session.activeIncomingIbbTransfers.clear()
        updateConnectedClientsState()
        runSocketCloseOffMain {
            closeClientResources(session.input, session.output, session.socket)
        }
    }

    private fun stopServer() {
        val activeAcceptStartTlsJob = acceptJobStartTls
        val activeAcceptDirectTlsJob = acceptJobDirectTls
        acceptJobStartTls = null
        acceptJobDirectTls = null
        activeAcceptStartTlsJob?.cancel()
        activeAcceptDirectTlsJob?.cancel()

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

        getAllSessionsSnapshot().forEach { session ->
            closeClientSession(session.sessionId)
        }
        _isServerRunning.value = false
        _connectedClients.value = 0
        _status.value = "Server stopped"
        stopSelfIfIdle()
    }

    private fun runSocketCloseOffMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            serviceScope.launch(Dispatchers.IO) { block() }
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
        val channel = NotificationChannel(
            CHANNEL_ID,
            "XMPP Broker",
            NotificationManager.IMPORTANCE_LOW
        )
        channel.description = "Shows broker state and quick controls"
        channel.setShowBadge(false)
        notificationManager.createNotificationChannel(channel)
    }

    private fun buildNotification(state: BrokerNotificationState): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, XMPPBrokerService::class.java).apply {
                action = ACTION_STOP_BROKER
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (state.isServerRunning) {
            "XMPP Broker running"
        } else {
            "XMPP Broker stopped"
        }
        val summary = buildString {
            append("Clients: ")
            append(state.connectedClients)
            append(" | VPN: ")
            append(if (state.isVpnRunning) "On" else "Off")
            append(" | Mic: ")
            append(if (state.isMicCapturing) "On" else "Off")
        }
        val details = buildString {
            append(state.status)
            append('\n')
            append(summary)
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(
                if (state.isServerRunning) {
                    R.drawable.ic_stat_server_running
                } else {
                    R.drawable.ic_stat_server_stopped
                }
            )
            .setContentTitle(title)
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(details))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(openPendingIntent)

        if (state.isServerRunning || state.isVpnRunning || state.isMicCapturing) {
            builder.addAction(
                R.drawable.ic_action_stop_server,
                "Stop",
                stopPendingIntent
            )
        }

        return builder.build()
    }

    private fun startNotificationUpdates() {
        notificationJob?.cancel()
        notificationJob = serviceScope.launch {
            combine(
                _status,
                _isServerRunning,
                _connectedClients,
                _isMicCapturing,
                _isVpnRunning
            ) { status, running, clients, mic, vpn ->
                BrokerNotificationState(
                    status = status,
                    isServerRunning = running,
                    connectedClients = clients,
                    isMicCapturing = mic,
                    isVpnRunning = vpn
                )
            }
                .distinctUntilChanged()
                .collect { state ->
                    syncForegroundState(state)
                }
        }
    }

    private fun syncForegroundState(state: BrokerNotificationState) {
        if (shouldRunInForeground(state)) {
            promoteToForeground(state)
            return
        }
        demoteFromForeground()
    }

    private fun shouldRunInForeground(state: BrokerNotificationState): Boolean {
        return state.isServerRunning || state.isVpnRunning || state.isMicCapturing
    }

    private fun promoteToForeground(state: BrokerNotificationState) {
        val notification = buildNotification(state)
        if (!isForegroundActive) {
            startForeground(NOTIFICATION_ID, notification)
            isForegroundActive = true
        } else {
            notificationManager.notify(NOTIFICATION_ID, notification)
        }
    }

    private fun demoteFromForeground() {
        if (!isForegroundActive) {
            notificationManager.cancel(NOTIFICATION_ID)
            return
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        notificationManager.cancel(NOTIFICATION_ID)
        isForegroundActive = false
    }

    private fun stopSelfIfIdle() {
        if (_isServerRunning.value || _isVpnRunning.value || _isMicCapturing.value) return
        demoteFromForeground()
        stopSelf()
    }

    private fun currentNotificationState(): BrokerNotificationState {
        return BrokerNotificationState(
            status = _status.value,
            isServerRunning = _isServerRunning.value,
            connectedClients = _connectedClients.value,
            isMicCapturing = _isMicCapturing.value,
            isVpnRunning = _isVpnRunning.value
        )
    }

    private fun maximizeMediaVolume() {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            audioManager.mode = AudioManager.MODE_NORMAL
            val maxMusicVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (maxMusicVolume > 0) {
                audioManager.setStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    maxMusicVolume,
                    AudioManager.FLAG_REMOVE_SOUND_AND_VIBRATE
                )
            }
        }.onFailure { error ->
            Log.w(TAG, "Failed to maximize media volume", error)
        }
    }
}
