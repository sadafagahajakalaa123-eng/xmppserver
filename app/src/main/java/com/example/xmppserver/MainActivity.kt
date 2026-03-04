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
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.example.xmppserver.audio.AudioMessageEntity
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private var brokerService: XMPPBrokerService? = null
    private var isBound = false
    private var collectorsJob: Job? = null
    private var mediaPlayer: MediaPlayer? = null

    private lateinit var statusText: TextView
    private lateinit var serverToggleButton: Button
    private lateinit var manageAccountsButton: Button
    private lateinit var audioListContainer: LinearLayout
    private lateinit var decryptedText: TextView
    private lateinit var targetJidInput: EditText
    private lateinit var bodyInput: EditText
    private lateinit var sendButton: Button

    private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)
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
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            isBound = false
            brokerService = null
            collectorsJob?.cancel()
            statusText.text = "Service disconnected"
            serverToggleButton.text = "Start Server"
            sendButton.isEnabled = false
            clearAudioList()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        ensureMediaReadPermission()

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

    private fun startAndBindService() {
        val intent = Intent(this, XMPPBrokerService::class.java)
        ContextCompat.startForegroundService(this, intent)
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
                    sendButton.isEnabled = service.isServerRunning.value
                    updateCombinedToggleButton(service)
                }
            }
            launch {
                service.isVpnRunning.collectLatest {
                    updateCombinedToggleButton(service)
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
                setPadding(8.dp(), 8.dp(), 8.dp(), 8.dp())
            }
            audioListContainer.addView(empty, fullWidthWrap())
            return
        }

        messages.take(100).forEach { item ->
            audioListContainer.addView(buildAudioRow(item), fullWidthWrap(topMarginDp = 8))
        }
    }

    private fun buildAudioRow(item: AudioMessageEntity): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12.dp(), 10.dp(), 12.dp(), 10.dp())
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
            setPadding(0, 8.dp(), 0, 0)
        }

        val playButton = Button(this).apply {
            text = "Play"
            setOnClickListener { playAudio(item.audioPath) }
        }

        val decryptButton = Button(this).apply {
            text = "Decrypt"
            setOnClickListener { decryptAudio(item.id) }
        }

        buttons.addView(
            playButton,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = 8.dp()
            }
        )
        buttons.addView(
            decryptButton,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )

        card.addView(info, fullWidthWrap())
        card.addView(buttons, fullWidthWrap())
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
            setPadding(8.dp(), 8.dp(), 8.dp(), 8.dp())
        }
        audioListContainer.addView(empty, fullWidthWrap())
    }

    private fun buildUi(): LinearLayout {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16.dp(), 50.dp(), 16.dp(), 16.dp())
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

        val audioTitle = TextView(this).apply {
            text = "Audio Messages"
            setPadding(0, 12.dp(), 0, 8.dp())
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

        decryptedText = TextView(this).apply {
            text = "Decrypted Text:"
            setPadding(0, 10.dp(), 0, 0)
        }

        root.addView(statusText, fullWidthWrap())
        root.addView(serverToggleButton, fullWidthWrap(topMarginDp = 8))
        root.addView(manageAccountsButton, fullWidthWrap(topMarginDp = 8))
        root.addView(audioTitle, fullWidthWrap(topMarginDp = 8))
        root.addView(
            audioScroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )
        root.addView(targetJidInput, fullWidthWrap(topMarginDp = 12))
        root.addView(bodyInput, fullWidthWrap(topMarginDp = 8))
        root.addView(sendButton, fullWidthWrap(topMarginDp = 12))
        root.addView(decryptedText, fullWidthWrap(topMarginDp = 8))

        return root
    }

    private fun fullWidthWrap(topMarginDp: Int = 0): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = topMarginDp.dp()
        }
    }

    private fun Int.dp(): Int = (this * resources.displayMetrics.density).toInt()

    private fun requestVpnAndStart(service: XMPPBrokerService) {
        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) {
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            startServerAndVpn(service)
        }
    }

    private fun startServerAndVpn(service: XMPPBrokerService) {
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

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
