package com.example.xmppserver.xmpp

/**
 * Parsed XMPP stanza types from client stream.
 */
sealed interface ParsedStanza {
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
