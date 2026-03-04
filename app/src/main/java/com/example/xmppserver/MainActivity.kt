package com.example.xmppserver

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.VpnService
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
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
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

    private lateinit var statusText: TextView
    private lateinit var messagesText: TextView
    private lateinit var targetJidInput: EditText
    private lateinit var bodyInput: EditText
    private lateinit var serverToggleButton: Button
    private lateinit var manageAccountsButton: Button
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
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())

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
                service.messages.collectLatest { messages ->
                    renderMessages(messages)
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
        }
    }

    private fun renderMessages(messages: List<XMPPBrokerService.InterceptedMessage>) {
        if (messages.isEmpty()) {
            messagesText.text = "No intercepted client messages yet."
            return
        }

        val text = buildString {
            for (msg in messages) {
                append('[')
                append(clock.format(Date(msg.timestampMillis)))
                append("] from=")
                append(if (msg.from.isBlank()) "?" else msg.from)
                append(" to=")
                append(if (msg.to.isBlank()) "?" else msg.to)
                append('\n')
                append(msg.body)
                append("\n\n")
            }
        }.trim()

        messagesText.text = text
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

        val interceptedTitle = TextView(this).apply {
            text = "Intercepted messages from client:"
            setPadding(0, 12.dp(), 0, 8.dp())
        }

        messagesText = TextView(this).apply {
            text = "No intercepted client messages yet."
            setPadding(8.dp(), 8.dp(), 8.dp(), 8.dp())
        }

        val messageScroll = ScrollView(this).apply {
            addView(
                messagesText,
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

        root.addView(statusText, fullWidthWrap())
        root.addView(serverToggleButton, fullWidthWrap(topMarginDp = 8))
        root.addView(manageAccountsButton, fullWidthWrap(topMarginDp = 8))
        root.addView(interceptedTitle, fullWidthWrap())
        root.addView(
            messageScroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )
        root.addView(targetJidInput, fullWidthWrap(topMarginDp = 12))
        root.addView(bodyInput, fullWidthWrap(topMarginDp = 8))
        root.addView(sendButton, fullWidthWrap(topMarginDp = 12))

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

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
