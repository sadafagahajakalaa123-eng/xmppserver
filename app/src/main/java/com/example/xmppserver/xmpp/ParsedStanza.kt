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
    data class Presence(
        val from: String?,
        val to: String?,
        val type: String?,
        val show: String?,
        val status: String?,
        val priority: Int?
    ) : ParsedStanza
    data class AudioListRequest(val id: String?, val conversationId: String?) : ParsedStanza
    data class AudioDecryptRequest(val id: String?, val messageId: String?) : ParsedStanza
    data class DiscoInfoRequest(val iqId: String?, val iqFrom: String?, val iqTo: String?, val node: String?) : ParsedStanza
    data class DiscoItemsRequest(val iqId: String?, val iqFrom: String?, val iqTo: String?, val node: String?) : ParsedStanza
    data class PingRequest(val iqId: String?, val iqFrom: String?, val iqTo: String?) : ParsedStanza
    data class RosterRequest(val iqId: String?, val iqFrom: String?, val iqTo: String?) : ParsedStanza
    data class SessionRequest(val iqId: String?, val iqFrom: String?, val iqTo: String?) : ParsedStanza
    data class VersionRequest(val iqId: String?, val iqFrom: String?, val iqTo: String?) : ParsedStanza
    data class IqGeneric(
        val iqId: String?,
        val iqType: String?,
        val iqFrom: String?,
        val iqTo: String?,
        val childName: String?,
        val childNamespace: String?
    ) : ParsedStanza

    /** IQ result: client accepted SI file transfer and chose stream-method */
    data class SiFileTransferResult(val iqId: String?, val streamMethod: String?) : ParsedStanza

    /** IQ set: client offers a file via SI */
    data class SiFileTransferOffer(
        val iqId: String?,
        val iqFrom: String?,
        val iqTo: String?,
        val siId: String?,
        val fileName: String?,
        val mimeType: String?,
        val fileSize: Long?
    ) : ParsedStanza

    /** IQ set: IBB open request */
    data class IbbOpen(val iqId: String?, val iqFrom: String?, val sid: String?, val blockSize: Int) : ParsedStanza

    /** IQ set: IBB data chunk */
    data class IbbData(val iqId: String?, val iqFrom: String?, val sid: String?, val seq: Int, val base64Data: String?) : ParsedStanza

    /** IQ set: IBB close */
    data class IbbClose(val iqId: String?, val iqFrom: String?, val sid: String?) : ParsedStanza

    /** Generic IQ result (for IBB acks) */
    data class IqResult(val iqId: String?) : ParsedStanza

    data object Unknown : ParsedStanza
}
