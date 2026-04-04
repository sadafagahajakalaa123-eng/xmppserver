package com.example.xmppserver

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import android.net.Uri
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.example.xmppserver.audio.AudioMessageEntity
import com.example.xmppserver.util.dp
import com.example.xmppserver.util.fullWidthWrapParams
import com.example.xmppserver.util.toast
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private var brokerService: XMPPBrokerService? = null
    private var isBound = false
    private var collectorsJob: Job? = null
    private var mediaPlayer: MediaPlayer? = null
    private var pendingDecodeUri: Uri? = null

    private lateinit var statusText: TextView
    private lateinit var serverToggleButton: Button
    private lateinit var manageAccountsButton: Button
    private lateinit var micToggleButton: Button
    private lateinit var micDebugToggleButton: Button
    private lateinit var micDebugText: TextView
    private lateinit var audioListContainer: LinearLayout
    private lateinit var decryptedText: TextView
    private lateinit var targetJidInput: EditText
    private lateinit var bodyInput: EditText
    private lateinit var sendButton: Button
    private lateinit var sendFileButton: Button
    private lateinit var decodeAudioFileButton: Button

    private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val filePickerLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri ?: return@registerForActivityResult
        val targetJid = targetJidInput.text?.toString()?.trim().orEmpty()
        if (targetJid.isEmpty()) {
            toast("Enter Target JID first")
            return@registerForActivityResult
        }
        val service = brokerService ?: return@registerForActivityResult
        if (!isBound || !service.isServerRunning.value) {
            toast("Server not running")
            return@registerForActivityResult
        }
        lifecycleScope.launch {
            try {
                val path = getPathFromUri(uri) ?: run {
                    toast("Could not access file")
                    return@launch
                }
                val fileName = uri.lastPathSegment?.substringAfterLast('/') ?: "file"
                val mime = contentResolver.getType(uri) ?: "application/octet-stream"
                val ok = withContext(Dispatchers.IO) {
                    service.sendFileToClient(targetJid, path, fileName, mime)
                }
                if (ok) toast("File sent") else toast("File send failed")
            } catch (e: Exception) {
                toast("Error: ${e.message}")
            }
        }
    }
    private val audioDecodePickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            uri ?: return@registerForActivityResult
            val service = brokerService
            if (!isBound || service == null) {
                pendingDecodeUri = uri
                toast("Service connecting, will decode...")
                startAndBindService()
                return@registerForActivityResult
            }
            decodeAudioFromUri(service, uri)
        }
    private val vpnPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                val service = brokerService
                if (!isBound || service == null) {
                    toast("Service not connected yet")
                    return@registerForActivityResult
                }
                startServerAndVpn(service)
            } else {
                toast("VPN permission denied")
            }
        }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? XMPPBrokerService.LocalBinder ?: return
            brokerService = binder.getService()
            isBound = true
            startCollectors(brokerService!!)
            micToggleButton.isEnabled = true
            micDebugToggleButton.isEnabled = true
            decodeAudioFileButton.isEnabled = true
            pendingDecodeUri?.let { uri ->
                pendingDecodeUri = null
                decodeAudioFromUri(brokerService!!, uri)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            isBound = false
            brokerService = null
            collectorsJob?.cancel()
            statusText.text = "Service disconnected"
            serverToggleButton.text = "Start Server"
            sendButton.isEnabled = false
            sendFileButton.isEnabled = false
            decodeAudioFileButton.isEnabled = false
            micToggleButton.isEnabled = false
            micToggleButton.text = "Start Mic Capture"
            micDebugToggleButton.isEnabled = false
            micDebugToggleButton.text = "Mic Debug: Off"
            micDebugText.text = "Mic Debug disabled"
            clearAudioList()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        ensureMediaReadPermission()
        ensureRecordAudioPermission()

        serverToggleButton.setOnClickListener {
            val service = brokerService
            if (!isBound || service == null) {
                toast("Service not connected yet")
                return@setOnClickListener
            }

            if (service.isServerRunning.value || service.isVpnRunning.value) {
                service.stopInternalVpn()
                service.stopBrokerServer()
            } else {
                requestVpnAndStart(service)
            }
        }

        manageAccountsButton.setOnClickListener {
            startActivity(Intent(this, AccountManagerActivity::class.java))
        }

        micToggleButton.setOnClickListener {
            val service = brokerService
            if (!isBound || service == null) {
                toast("Service not connected yet")
                return@setOnClickListener
            }
            if (service.isMicCapturing.value) {
                service.stopMicCapture()
            } else {
                if (!hasRecordAudioPermission()) {
                    ensureRecordAudioPermission()
                    return@setOnClickListener
                }
                startAndBindService(runInForeground = true)
                val ok = service.startMicCapture()
                if (!ok) {
                    toast("Mic capture failed")
                }
            }
        }

        micDebugToggleButton.setOnClickListener {
            val service = brokerService
            if (!isBound || service == null) {
                toast("Service not connected yet")
                return@setOnClickListener
            }
            service.setMicDebugEnabled(!service.isMicDebugEnabled.value)
        }

        sendButton.setOnClickListener {
            val targetJid = targetJidInput.text?.toString()?.trim().orEmpty()
            val body = bodyInput.text?.toString()?.trim().orEmpty()
            val service = brokerService

            if (targetJid.isEmpty() || body.isEmpty()) {
                toast("Enter Target JID and Message Body")
                return@setOnClickListener
            }

            if (!isBound || service == null) {
                toast("Service not connected yet")
                return@setOnClickListener
            }

            lifecycleScope.launch {
                val ok = service.sendMessageToClient(targetJid, body)
                if (ok) {
                    bodyInput.text?.clear()
                } else {
                    toast("No authenticated XMPP client connected")
                }
            }
        }

        sendFileButton.setOnClickListener {
            filePickerLauncher.launch(arrayOf("*/*"))
        }

        decodeAudioFileButton.setOnClickListener {
            audioDecodePickerLauncher.launch(arrayOf("audio/*", "*/*"))
        }
    }

    override fun onStart() {
        super.onStart()
        startAndBindService()
    }

    override fun onStop() {
        super.onStop()
        collectorsJob?.cancel()
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
        }
        brokerService = null
        releaseMediaPlayer()
    }

    private fun startAndBindService(runInForeground: Boolean = false) {
        val intent = Intent(this, XMPPBrokerService::class.java)
        if (runInForeground) {
            ContextCompat.startForegroundService(this, intent)
        }
        if (!isBound) {
            bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        }
    }

    private fun startCollectors(service: XMPPBrokerService) {
        collectorsJob?.cancel()
        collectorsJob = lifecycleScope.launch {
            launch {
                service.status.collectLatest { status ->
                    statusText.text = status
                }
            }
            launch {
                service.isServerRunning.collectLatest {
                    val enabled = service.isServerRunning.value
                    sendButton.isEnabled = enabled
                    sendFileButton.isEnabled = enabled
                    updateCombinedToggleButton(service)
                }
            }
            launch {
                service.isVpnRunning.collectLatest {
                    updateCombinedToggleButton(service)
                }
            }
            launch {
                service.isMicCapturing.collectLatest { capturing ->
                    micToggleButton.text = if (capturing) "Stop Mic Capture" else "Start Mic Capture"
                }
            }
            launch {
                service.isMicDebugEnabled.collectLatest { enabled ->
                    micDebugToggleButton.text = if (enabled) "Mic Debug: On" else "Mic Debug: Off"
                    if (!enabled) {
                        micDebugText.text = "Mic Debug disabled"
                    }
                }
            }
            launch {
                service.micDebugLines.collectLatest { lines ->
                    if (service.isMicDebugEnabled.value) {
                        micDebugText.text = if (lines.isEmpty()) {
                            "Mic Debug waiting..."
                        } else {
                            lines.joinToString("\n")
                        }
                    }
                }
            }
            launch {
                service.audioMessages.collectLatest { audioMessages ->
                    renderAudioList(audioMessages)
                }
            }
        }
    }

    private fun renderAudioList(messages: List<AudioMessageEntity>) {
        audioListContainer.removeAllViews()
        if (messages.isEmpty()) {
            val empty = TextView(this).apply {
                text = "No audio messages yet."
                setPadding(dp(8), dp(8), dp(8), dp(8))
            }
            audioListContainer.addView(empty, fullWidthWrapParams())
            return
        }

        messages.take(100).forEach { item ->
            audioListContainer.addView(buildAudioRow(item), fullWidthWrapParams(8))
        }
    }

    private fun buildAudioRow(item: AudioMessageEntity): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(this@MainActivity.dp(12), this@MainActivity.dp(10), this@MainActivity.dp(12), this@MainActivity.dp(10))
            setBackgroundColor(0x11FFFFFF)
        }

        val info = TextView(this).apply {
            text = buildString {
                append('[')
                append(clock.format(Date(item.timestamp)))
                append("] ")
                append(item.direction)
                append('\n')
                append(item.sender)
                append(" -> ")
                append(item.receiver)
                append('\n')
                append("Duration: ")
                append(item.audioDurationMs)
                append(" ms")
                append('\n')
                append("Codec: ")
                append(item.codec)
            }
        }

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, this@MainActivity.dp(8), 0, 0)
        }

        val playButton = Button(this).apply {
            text = "Play"
            setOnClickListener { playAudio(item.audioPath) }
        }

        val decryptButton = Button(this).apply {
            text = "Decrypt"
            setOnClickListener { decryptAudio(item.id) }
        }

        val resendButton = Button(this).apply {
            text = "Resend"
            setOnClickListener { resendDecryptedAudio(item.id) }
        }

        buttons.addView(
            playButton,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = this@MainActivity.dp(8)
            }
        )
        buttons.addView(
            decryptButton,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )

        card.addView(info, fullWidthWrapParams())
        card.addView(buttons, fullWidthWrapParams())
        card.addView(
            resendButton,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = this@MainActivity.dp(8)
            }
        )
        return card
    }

    private fun playAudio(audioPath: String) {
        try {
            releaseMediaPlayer()
            mediaPlayer = MediaPlayer().apply {
                setDataSource(audioPath)
                setOnCompletionListener { releaseMediaPlayer() }
                prepare()
                start()
            }
        } catch (e: Exception) {
            toast("Play failed: ${e.message ?: "unknown error"}")
            releaseMediaPlayer()
        }
    }

    private fun decryptAudio(messageId: String) {
        val service = brokerService
        if (!isBound || service == null) {
            toast("Service not connected yet")
            return
        }
        lifecycleScope.launch {
            val text = service.decryptAudioMessage(messageId)
            decryptedText.text = if (text.isNullOrEmpty()) {
                "Decrypted Text: not found or failed"
            } else {
                "Decrypted Text: $text"
            }
        }
    }

    private fun resendDecryptedAudio(messageId: String) {
        val service = brokerService
        if (!isBound || service == null) {
            toast("Service not connected yet")
            return
        }
        lifecycleScope.launch {
            val ok = service.resendDecryptedAudioMessage(messageId)
            if (ok) {
                toast("Resent to client")
            } else {
                toast("Resend failed (no matching client or decrypt failed)")
            }
        }
    }

    private fun decodeAudioFromUri(service: XMPPBrokerService, uri: Uri) {
        lifecycleScope.launch {
            try {
                val path = getPathFromUri(uri) ?: run {
                    toast("Could not access file")
                    return@launch
                }
                Log.i("MainActivity", "Decode audio file picked path=$path")
                val ok = withContext(Dispatchers.IO) {
                    service.processEncryptedAudioFile(path)
                }
                if (ok) toast("Audio decoded and sent") else toast("Decode failed or no client connected")
            } catch (e: Exception) {
                toast("Error: ${e.message}")
            }
        }
    }

    private fun releaseMediaPlayer() {
        try {
            mediaPlayer?.stop()
        } catch (_: Exception) {
        }
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
    }

    private fun clearAudioList() {
        audioListContainer.removeAllViews()
        val empty = TextView(this).apply {
            text = "No audio messages yet."
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        audioListContainer.addView(empty, fullWidthWrapParams())
    }

    private fun buildUi(): LinearLayout {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(50), dp(16), dp(16))
        }

        statusText = TextView(this).apply {
            text = "Server stopped"
        }

        serverToggleButton = Button(this).apply {
            text = "Start Server"
        }

        manageAccountsButton = Button(this).apply {
            text = "Manage Accounts"
        }

        micToggleButton = Button(this).apply {
            text = "Start Mic Capture"
            isEnabled = false
        }

        micDebugToggleButton = Button(this).apply {
            text = "Mic Debug: Off"
            isEnabled = false
        }

        micDebugText = TextView(this).apply {
            text = "Mic Debug disabled"
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setBackgroundColor(0x1100FFAA)
        }

        val audioTitle = TextView(this).apply {
            text = "Audio Messages"
            setPadding(0, this@MainActivity.dp(12), 0, this@MainActivity.dp(8))
        }

        audioListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        clearAudioList()

        val audioScroll = ScrollView(this).apply {
            addView(
                audioListContainer,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }

        targetJidInput = EditText(this).apply {
            hint = "Target JID (friend@localhost)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        }

        bodyInput = EditText(this).apply {
            hint = "Message Body"
            minLines = 2
            gravity = Gravity.TOP
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }

        sendButton = Button(this).apply {
            text = "Send"
            isEnabled = false
        }

        sendFileButton = Button(this).apply {
            text = "Send file"
            isEnabled = false
        }

        decodeAudioFileButton = Button(this).apply {
            text = "Decode audio file"
            isEnabled = false
        }

        decryptedText = TextView(this).apply {
            text = "Decrypted Text:"
            setPadding(0, this@MainActivity.dp(10), 0, 0)
        }

        root.addView(statusText, fullWidthWrapParams())
        root.addView(serverToggleButton, fullWidthWrapParams(8))
        root.addView(manageAccountsButton, fullWidthWrapParams(8))
        root.addView(micToggleButton, fullWidthWrapParams(8))
        root.addView(micDebugToggleButton, fullWidthWrapParams(8))
        root.addView(micDebugText, fullWidthWrapParams(8))
        root.addView(audioTitle, fullWidthWrapParams(8))
        root.addView(
            audioScroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )
        root.addView(targetJidInput, fullWidthWrapParams(12))
        root.addView(bodyInput, fullWidthWrapParams(8))
        root.addView(sendButton, fullWidthWrapParams(8))
        root.addView(sendFileButton, fullWidthWrapParams(8))
        root.addView(decodeAudioFileButton, fullWidthWrapParams(8))
        root.addView(decryptedText, fullWidthWrapParams(8))

        return root
    }

    private fun requestVpnAndStart(service: XMPPBrokerService) {
        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) {
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            startServerAndVpn(service)
        }
    }

    private fun startServerAndVpn(service: XMPPBrokerService) {
        startAndBindService(runInForeground = true)
        if (!service.startInternalVpn()) {
            toast("Failed to start VPN")
            return
        }
        service.startBrokerServer()
    }

    private fun updateCombinedToggleButton(service: XMPPBrokerService) {
        val running = service.isServerRunning.value || service.isVpnRunning.value
        serverToggleButton.text = if (running) "Stop Server" else "Start Server"
    }

    private fun getPathFromUri(uri: Uri): String? {
        return try {
            val file = java.io.File(cacheDir, "send_file_${System.currentTimeMillis()}")
            contentResolver.openInputStream(uri)?.use { input ->
                file.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            if (file.exists()) file.absolutePath else null
        } catch (e: Exception) {
            null
        }
    }

    private fun ensureMediaReadPermission() {
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        if (ContextCompat.checkSelfPermission(this, permission) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(permission), 7001)
        }
    }

    private fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun ensureRecordAudioPermission() {
        if (!hasRecordAudioPermission()) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 7002)
        }
    }

}
