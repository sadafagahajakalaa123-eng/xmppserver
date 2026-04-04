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
            toggleUiInteractivity(true) // تم التأكد من تعريفها بالأسفل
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

    // --- UI BUILDING (Material Style) ---
    private fun buildModernUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#121212"))
        }

        val header = CardView(this).apply {
            radius = 0f
            cardElevation = dp(8).toFloat()
            setCardBackgroundColor(Color.parseColor("#1F1F1F"))
            setContentPadding(dp(16), dp(40), dp(16), dp(16))
        }
        statusText = TextView(this).apply {
            text = "🔴 SERVER DISCONNECTED"
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        header.addView(statusText)
        root.addView(header)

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
            setPadding(dp(20), dp(20), dp(20), dp(20))
        }

        serverToggleButton = createMaterialButton("START SERVER", "#4CAF50") { toggleServer() }
        manageAccountButton = createMaterialButton("MANAGE ACCOUNTS", "#37474F") {
            try { startActivity(Intent(this, AccountManagerActivity::class.java)) } catch (e: Exception) { toast("Activity Not Found") }
        }
        micToggleButton = createMaterialButton("START MIC", "#FF9800") { toggleMic() }
        micDebugToggleButton = createMaterialButton("DEBUG: OFF", "#263238") {
            val current = brokerService?.isMicDebugEnabled?.value ?: false
            brokerService?.setMicDebugEnabled(!current)
        }

        val consoleCard = CardView(this).apply {
            radius = dp(8).toFloat()
            setCardBackgroundColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(-1, dp(220)).apply { topMargin = dp(16) }
        }

        micDebugText = TextView(this).apply {
            text = "Console ready...\nLong press to copy logs."
            setTextColor(Color.parseColor("#00E676"))
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setOnLongClickListener {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Log", text))
                toast("Copied")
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
        controlLayout.addView(consoleCard)
    }

    private fun buildChatTab() {
        chatLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(20))
            visibility = View.GONE
        }
        targetJidInput = createMaterialEditText("Target JID")
        bodyInput = createMaterialEditText("Message content...").apply { minLines = 3 }
        sendButton = createMaterialButton("SEND MESSAGE", "#2196F3") { sendMessage() }
        decryptedText = TextView(this).apply {
            setTextColor(Color.YELLOW)
            textSize = 12f
            setPadding(0, dp(10), 0, 0)
        }

        chatLayout.addView(targetJidInput)
        chatLayout.addView(bodyInput)
        chatLayout.addView(sendButton)
        chatLayout.addView(decryptedText)
    }

    private fun buildLogsTab() {
        logsLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            visibility = View.GONE
        }
        audioListContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        logsLayout.addView(ScrollView(this).apply { addView(audioListContainer) })
    }

    private fun startCollectors(service: XMPPBrokerService) {
        collectorsJob?.cancel()
        collectorsJob = lifecycleScope.launch {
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

            launch { service.isMicCapturing.collectLatest {
                micToggleButton.text = if (it) "STOP MIC CAPTURE" else "START MIC CAPTURE"
                micToggleButton.setBackgroundColor(if (it) Color.parseColor("#D84315") else Color.parseColor("#FF9800"))
            } }

            launch { service.isMicDebugEnabled.collectLatest { enabled ->
                micDebugToggleButton.text = if (enabled) "DEBUG: ON" else "DEBUG: OFF"
                micDebugToggleButton.alpha = if (enabled) 1.0f else 0.6f
            } }

            launch { service.micDebugLines.collectLatest { lines ->
                withContext(Dispatchers.Main) {
                    micDebugText.text = if (lines.isEmpty()) "Waiting for activity..." else lines.joinToString("\n")
                    micDebugScroll.post { micDebugScroll.fullScroll(View.FOCUS_DOWN) }
                }
            } }

            launch { service.audioMessages.collectLatest { renderAudioList(it) } }
        }
    }

    private fun renderAudioList(list: List<AudioMessageEntity>) {
        audioListContainer.removeAllViews()
        list.forEach { item ->
            val card = CardView(this).apply {
                radius = dp(12).toFloat()
                setCardBackgroundColor(Color.parseColor("#252525"))
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 0, 0, dp(12)) }
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(dp(16), dp(16), dp(16), dp(16))
                gravity = Gravity.CENTER_VERTICAL
            }
            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            }
            info.addView(TextView(this).apply { text = item.sender; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD })
            info.addView(TextView(this).apply { text = "${clock.format(Date(item.timestamp))} • ${item.audioDurationMs}ms"; setTextColor(Color.GRAY); textSize = 11f })

            row.addView(info)
            row.addView(Button(this).apply {
                text = "▶"
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener { playAudio(item.audioPath) }
            })
            card.addView(row)
            audioListContainer.addView(card)
        }
    }

    // --- الدالة التي كانت تسبب الخطأ ---
    private fun toggleUiInteractivity(enabled: Boolean) {
        serverToggleButton.isEnabled = enabled
        micToggleButton.isEnabled = enabled
        sendButton.isEnabled = enabled
        manageAccountButton.isEnabled = enabled
    }

    // --- UI Helpers ---
    private fun createMaterialButton(txt: String, color: String, clk: () -> Unit) = Button(this).apply {
        text = txt; setTextColor(Color.WHITE)
        setBackgroundColor(Color.parseColor(color))
        layoutParams = LinearLayout.LayoutParams(-1, dp(52)).apply { setMargins(0, 0, 0, dp(12)) }
        setOnClickListener { clk() }
    }

    private fun createMaterialEditText(h: String) = EditText(this).apply {
        hint = h; setHintTextColor(Color.GRAY); setTextColor(Color.WHITE)
        val gd = GradientDrawable().apply { setColor(Color.parseColor("#2A2A2A")); setCornerRadius(dp(8).toFloat()) }
        background = gd; setPadding(dp(16), dp(16), dp(16), dp(16))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 0, 0, dp(16)) }
    }

    private fun createTabButton(t: String, i: Int) = Button(this).apply {
        text = t; layoutParams = LinearLayout.LayoutParams(0, dp(55), 1f)
        setBackgroundColor(Color.TRANSPARENT); setTextColor(Color.parseColor("#90A4AE"))
        setOnClickListener { showTab(i) }
    }

    private fun showTab(index: Int) {
        controlLayout.visibility = if (index == 0) View.VISIBLE else View.GONE
        chatLayout.visibility = if (index == 1) View.VISIBLE else View.GONE
        logsLayout.visibility = if (index == 2) View.VISIBLE else View.GONE
    }

    private fun toggleServer() {
        val s = brokerService ?: return
        if (s.isServerRunning.value) s.stopBrokerServer() else {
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