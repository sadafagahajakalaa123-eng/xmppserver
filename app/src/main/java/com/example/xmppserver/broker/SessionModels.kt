package com.example.xmppserver

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

data class InterceptedMessage(
    val from: String,
    val to: String,
    val body: String,
    val timestampMillis: Long = System.currentTimeMillis()
)

data class PendingIncomingFileOffer(
    val senderJid: String,
    val iqId: String,
    val siId: String,
    val fileName: String,
    val mimeType: String,
    val fileSize: Long
)

data class ActiveIncomingIbbTransfer(
    val senderJid: String,
    val sid: String,
    val fileName: String,
    val mimeType: String,
    val expectedSize: Long,
    val targetFile: java.io.File,
    val output: OutputStream,
    var receivedBytes: Long = 0
)

class ClientSession(
    val sessionId: String,
    socket: Socket,
    input: InputStream,
    output: OutputStream,
    initialState: HandshakeState
) {
    @Volatile
    var socket: Socket = socket

    @Volatile
    var input: InputStream = input

    @Volatile
    var output: OutputStream = output

    @Volatile
    var handshakeState: HandshakeState = initialState

    @Volatile
    var authenticatedUsername: String? = null

    @Volatile
    var boundJid: String = "user@localhost/Android"

    @Volatile
    var readerJob: Job? = null

    val writeMutex = Mutex()
    val transferGuard = Any()
    val iqResultDeferreds = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    val pendingIncomingFileOffers = ArrayDeque<PendingIncomingFileOffer>()
    val activeIncomingIbbTransfers = ConcurrentHashMap<String, ActiveIncomingIbbTransfer>()
}

enum class HandshakeState {
    WAIT_STREAM_INIT,
    WAIT_STARTTLS,
    WAIT_STREAM_TLS,
    WAIT_AUTH,
    WAIT_AUTH_RESPONSE,
    WAIT_STREAM_POST_AUTH,
    WAIT_BIND,
    ESTABLISHED
}

enum class ReaderAction {
    CONTINUE,
    RESTART_READER,
    STOP_SESSION
}

enum class AuthResult {
    SUCCESS,
    FAILED,
    IO_ERROR
}

enum class ConnectionMode {
    STARTTLS,
    DIRECT_TLS
}
