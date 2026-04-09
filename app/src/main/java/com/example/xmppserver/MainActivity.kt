package com.example.xmppserver

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.cardview.widget.CardView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.example.xmppserver.audio.AudioMessageEntity
import com.example.xmppserver.audio.MicSpectrumFrame
import com.example.xmppserver.util.dp
import com.example.xmppserver.util.toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.*

class MainActivity : AppCompatActivity() {

    private var brokerService: XMPPBrokerService? = null
    private var isBound = false
    private var collectorsJob: Job? = null
    private var mediaPlayer: MediaPlayer? = null

    // UI Components
    private lateinit var statusText: TextView
    private lateinit var serverToggleButton: Button
    private lateinit var micToggleButton: Button
    private lateinit var micDebugToggleButton: Button
    private lateinit var manageAccountButton: Button
    private lateinit var micSpectrumView: SignalSpectrumView
    private lateinit var micSpectrumStatusText: TextView
    private lateinit var micDebugText: TextView
    private lateinit var micDebugScroll: ScrollView
    private lateinit var audioListContainer: LinearLayout
    private lateinit var targetJidInput: EditText
    private lateinit var bodyInput: EditText
    private lateinit var sendButton: Button
    private lateinit var decryptedText: TextView

    private lateinit var controlLayout: LinearLayout
    private lateinit var chatLayout: LinearLayout
    private lateinit var logsLayout: LinearLayout

    private val clock = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    private val vpnPermissionLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) brokerService?.let { startServerAndVpn(it) }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? XMPPBrokerService.LocalBinder ?: return
            brokerService = binder.getService()
            isBound = true
            startCollectors(brokerService!!)
            toggleUiInteractivity(true)
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            isBound = false
            brokerService = null
            toggleUiInteractivity(false)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildModernUi())
        ensurePermissions()
    }

    override fun onStart() {
        super.onStart()
        startAndBindService()
    }

    override fun onStop() {
        super.onStop()
        if (isBound) unbindService(serviceConnection)
        releaseMediaPlayer()
    }

    // --- UI BUILDING (Material & Professional) ---
    private fun buildModernUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#121212"))
        }

        // Header Card
        val header = CardView(this).apply {
            radius = 0f
            cardElevation = dp(8).toFloat()
            setCardBackgroundColor(Color.parseColor("#1F1F1F"))
            setContentPadding(dp(16), dp(40), dp(16), dp(16))
        }
        statusText = TextView(this).apply {
            text = "🔴 SERVER DISCONNECTED"
            setTextColor(Color.parseColor("#FF5252"))
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            letterSpacing = 0.05f
        }
        header.addView(statusText)
        root.addView(header)

        // Navigation Tabs
        val tabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#1F1F1F"))
        }
        tabRow.addView(createTabButton("CONTROL", 0))
        tabRow.addView(createTabButton("CHAT", 1))
        tabRow.addView(createTabButton("LOGS", 2))
        root.addView(tabRow)

        val contentFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        }

        buildControlTab()
        buildChatTab()
        buildLogsTab()

        contentFrame.addView(controlLayout)
        contentFrame.addView(chatLayout)
        contentFrame.addView(logsLayout)
        root.addView(contentFrame)

        showTab(0)
        return root
    }

    private fun buildControlTab() {
        controlLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }

        serverToggleButton = createMaterialButton("START SERVER", "#4CAF50") { toggleServer() }
        manageAccountButton = createMaterialButton("MANAGE ACCOUNTS", "#37474F") {
            try { startActivity(Intent(this, AccountManagerActivity::class.java)) } catch (e: Exception) { toast("Error: Account Manager not found") }
        }
        micToggleButton = createMaterialButton("START MIC", "#FF9800") { toggleMic() }
        micDebugToggleButton = createMaterialButton("DEBUG: OFF", "#263238") {
            val current = brokerService?.isMicDebugEnabled?.value ?: false
            brokerService?.setMicDebugEnabled(!current)
        }

        val spectrumCard = CardView(this).apply {
            radius = dp(12).toFloat()
            cardElevation = dp(3).toFloat()
            setCardBackgroundColor(Color.parseColor("#10181B"))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
        }
        val spectrumContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        spectrumContainer.addView(TextView(this).apply {
            text = "LIVE LEVEL (dB / TIME)"
            setTextColor(Color.parseColor("#B2DFDB"))
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            letterSpacing = 0.04f
        })
        micSpectrumStatusText = TextView(this).apply {
            text = "Mic idle - dB history window ~${String.format(Locale.US, "%.1f", SignalSpectrumView.HISTORY_SECONDS)}s"
            setTextColor(Color.parseColor("#7FA3AD"))
            textSize = 11f
            setPadding(0, dp(3), 0, dp(8))
        }
        spectrumContainer.addView(micSpectrumStatusText)
        micSpectrumView = SignalSpectrumView(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(86))
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        spectrumContainer.addView(micSpectrumView)
        spectrumCard.addView(spectrumContainer)

        // Terminal/Console Card
        val consoleCard = CardView(this).apply {
            radius = dp(12).toFloat()
            setCardBackgroundColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(-1, dp(200)).apply { topMargin = dp(8) }
        }

        micDebugText = TextView(this).apply {
            text = "System: Console Ready. Turn DEBUG ON to see logs.\n(Long press to copy entire log)"
            setTextColor(Color.parseColor("#00E676")) // Matrix Green
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setOnLongClickListener {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("MicDebugLog", text))
                toast("Full Log Copied to Clipboard")
                true
            }
        }

        micDebugScroll = ScrollView(this).apply {
            isFillViewport = true
            addView(micDebugText)
        }
        consoleCard.addView(micDebugScroll)

        controlLayout.addView(serverToggleButton)
        controlLayout.addView(manageAccountButton)
        controlLayout.addView(micToggleButton)
        controlLayout.addView(micDebugToggleButton)
        controlLayout.addView(spectrumCard)
        controlLayout.addView(consoleCard)
    }

    private fun buildChatTab() {
        chatLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            visibility = View.GONE
        }
        targetJidInput = createMaterialEditText("Target User JID")
        bodyInput = createMaterialEditText("Type message...").apply { minLines = 3 }
        sendButton = createMaterialButton("SEND ENCRYPTED", "#2196F3") { sendMessage() }
        decryptedText = TextView(this).apply {
            setTextColor(Color.parseColor("#FFEE58"))
            textSize = 12f
            setPadding(0, dp(12), 0, 0)
        }

        chatLayout.addView(targetJidInput)
        chatLayout.addView(bodyInput)
        chatLayout.addView(sendButton)
        chatLayout.addView(decryptedText)
    }

    private fun buildLogsTab() {
        logsLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            visibility = View.GONE
        }
        val label = TextView(this).apply { text = "AUDIO INTERCEPTIONS"; setTextColor(Color.GRAY); textSize = 12f; setPadding(dp(4),0,0,dp(8)) }
        audioListContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        logsLayout.addView(label)
        logsLayout.addView(ScrollView(this).apply { addView(audioListContainer) })
    }

    private fun startCollectors(service: XMPPBrokerService) {
        collectorsJob?.cancel()
        collectorsJob = lifecycleScope.launch {

            // 1. Server Status & Button Logic
            launch { service.isServerRunning.collectLatest { running ->
                withContext(Dispatchers.Main) {
                    if (running) {
                        statusText.text = "🟢 SERVER ACTIVE"
                        statusText.setTextColor(Color.parseColor("#00E676"))
                        serverToggleButton.text = "STOP SERVER"
                        serverToggleButton.setBackgroundColor(Color.parseColor("#E53935"))
                    } else {
                        statusText.text = "🔴 SERVER DISCONNECTED"
                        statusText.setTextColor(Color.parseColor("#FF5252"))
                        serverToggleButton.text = "START SERVER"
                        serverToggleButton.setBackgroundColor(Color.parseColor("#4CAF50"))
                    }
                }
            } }

            // 2. Full Log Append & Auto-Scroll
            launch { service.micDebugLines.collectLatest { lines ->
                withContext(Dispatchers.Main) {
                    if (lines.isNotEmpty()) {
                        // استخدام joinToString لعرض كافة السطور المحفوظة في القائمة (Append Mode)
                        micDebugText.text = lines.joinToString("\n")
                        // التمرير التلقائي لآخر سطر تمت إضافته
                        micDebugScroll.post { micDebugScroll.fullScroll(View.FOCUS_DOWN) }
                    } else {
                        micDebugText.text = "Console: Idle. Waiting for trigger..."
                    }
                }
            } }

            launch { service.isMicCapturing.collectLatest {
                micToggleButton.text = if (it) "STOP MIC CAPTURE" else "START MIC CAPTURE"
                micToggleButton.setBackgroundColor(if (it) Color.parseColor("#D84315") else Color.parseColor("#FF9800"))
                if (!it) {
                    micSpectrumView.clear()
                    micSpectrumStatusText.text = "Mic idle - dB history window ~${String.format(Locale.US, "%.1f", SignalSpectrumView.HISTORY_SECONDS)}s"
                }
            } }

            launch { service.isMicDebugEnabled.collectLatest { enabled ->
                micDebugToggleButton.text = if (enabled) "DEBUG: ON" else "DEBUG: OFF"
                micDebugToggleButton.alpha = if (enabled) 1.0f else 0.6f
            } }

            launch { service.micSpectrum.collectLatest { frame ->
                withContext(Dispatchers.Main) {
                    micSpectrumView.submitFrame(frame)
                    micSpectrumStatusText.text = formatSpectrumStatus(frame, service.isMicCapturing.value)
                }
            } }

            launch { service.audioMessages.collectLatest { renderAudioList(it) } }
        }
    }

    private fun formatSpectrumStatus(frame: MicSpectrumFrame, micCapturing: Boolean): String {
        if (!micCapturing) return "Mic idle - dB history window ~${String.format(Locale.US, "%.1f", SignalSpectrumView.HISTORY_SECONDS)}s"
        if (!frame.active) return "Listening... level below display threshold"
        val rmsDb = (20.0 * kotlin.math.log10(frame.rms.coerceAtLeast(1e-5f).toDouble())).coerceIn(-72.0, 0.0)
        val peakDb = (20.0 * kotlin.math.log10(frame.peak.coerceAtLeast(1e-5f).toDouble())).coerceIn(-72.0, 0.0)
        return String.format(
            Locale.US,
            "Window %.1fs  RMS %.1f dB  Peak %.1f dB",
            SignalSpectrumView.HISTORY_SECONDS,
            rmsDb,
            peakDb
        )
    }

    private fun renderAudioList(list: List<AudioMessageEntity>) {
        audioListContainer.removeAllViews()
        list.forEach { item ->
            val card = CardView(this).apply {
                radius = dp(12).toFloat()
                cardElevation = dp(2).toFloat()
                setCardBackgroundColor(Color.parseColor("#252525"))
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 0, 0, dp(8)) }
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(dp(12), dp(12), dp(12), dp(12))
                gravity = Gravity.CENTER_VERTICAL
            }
            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            }
            info.addView(TextView(this).apply { text = item.sender; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD; textSize = 15f })
            info.addView(TextView(this).apply {
                text = "${clock.format(Date(item.timestamp))} • Duration: ${item.audioDurationMs}ms"
                setTextColor(Color.parseColor("#90A4AE")); textSize = 11f
            })

            row.addView(info)
            row.addView(Button(this).apply {
                text = "PLAY"
                setTextColor(Color.WHITE)
                textSize = 10f
                setBackgroundColor(Color.parseColor("#455A64"))
                setOnClickListener { playAudio(item.audioPath) }
                layoutParams = LinearLayout.LayoutParams(dp(62), dp(34))
            })
            card.addView(row)
            audioListContainer.addView(card)
        }
    }

    private fun toggleUiInteractivity(enabled: Boolean) {
        serverToggleButton.isEnabled = enabled
        micToggleButton.isEnabled = enabled
        sendButton.isEnabled = enabled
        manageAccountButton.isEnabled = enabled
    }

    // --- UI Helpers ---
    private fun createMaterialButton(txt: String, color: String, clk: () -> Unit) = Button(this).apply {
        text = txt; setTextColor(Color.WHITE)
        textSize = 12f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        val gd = GradientDrawable().apply { setColor(Color.parseColor(color)); setCornerRadius(dp(8).toFloat()) }
        background = gd
        layoutParams = LinearLayout.LayoutParams(-1, dp(44)).apply { setMargins(0, 0, 0, dp(8)) }
        setOnClickListener { clk() }
    }

    private fun createMaterialEditText(h: String) = EditText(this).apply {
        hint = h; setHintTextColor(Color.parseColor("#616161")); setTextColor(Color.WHITE)
        val gd = GradientDrawable().apply { setColor(Color.parseColor("#2A2A2A")); setCornerRadius(dp(8).toFloat()) }
        background = gd; setPadding(dp(16), dp(16), dp(16), dp(16))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 0, 0, dp(12)) }
    }

    private fun createTabButton(t: String, i: Int) = Button(this).apply {
        text = t; layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
        setBackgroundColor(Color.TRANSPARENT); setTextColor(Color.parseColor("#90A4AE"))
        textSize = 11f; typeface = Typeface.DEFAULT_BOLD
        setOnClickListener { showTab(i) }
    }

    private fun showTab(index: Int) {
        controlLayout.visibility = if (index == 0) View.VISIBLE else View.GONE
        chatLayout.visibility = if (index == 1) View.VISIBLE else View.GONE
        logsLayout.visibility = if (index == 2) View.VISIBLE else View.GONE
    }

    private fun toggleServer() {
        val s = brokerService ?: return
        if (s.isServerRunning.value) 
        {
            s.stopBrokerServer() 
            s.stopInternalVpn()
        }
        else {
            val vpn = VpnService.prepare(this)
            if (vpn != null) vpnPermissionLauncher.launch(vpn) else startServerAndVpn(s)
        }
    }

    private fun toggleMic() {
        val s = brokerService ?: return
        if (s.isMicCapturing.value) s.stopMicCapture() else s.startMicCapture()
    }

    private fun sendMessage() {
        val j = targetJidInput.text.toString()
        val m = bodyInput.text.toString()
        if (j.isBlank()) { toast("Target JID required"); return }
        lifecycleScope.launch { if (brokerService?.sendMessageToClient(j, m) == true) bodyInput.text.clear() }
    }

    private fun playAudio(p: String) {
        mediaPlayer?.release()
        mediaPlayer = MediaPlayer().apply { setDataSource(p); prepare(); start() }
    }

    private fun releaseMediaPlayer() { mediaPlayer?.release(); mediaPlayer = null }

    private fun startAndBindService() {
        bindService(Intent(this, XMPPBrokerService::class.java), serviceConnection, BIND_AUTO_CREATE)
    }

    private fun startServerAndVpn(s: XMPPBrokerService) { s.startInternalVpn(); s.startBrokerServer() }

    private fun ensurePermissions() {
        val p = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) p.add(Manifest.permission.READ_MEDIA_AUDIO)
        ActivityCompat.requestPermissions(this, p.toTypedArray(), 1)
    }
}
