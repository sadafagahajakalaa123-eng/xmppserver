package com.example.xmppserver.xmpp

import android.util.Log
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader

/**
 * Parses XMPP stream fragments and extracts XML stanzas.
 */
class XmppStanzaParser {

    /**
     * Extracts the next complete XML fragment from the buffer. Modifies the buffer in place.
     * @return The next fragment string, or null if no complete fragment is available.
     */
    fun extractNextXmlFragment(buffer: StringBuilder): String? {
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

    /**
     * Parses a single XML fragment into a [ParsedStanza].
     */
    fun parseStanza(fragment: String): ParsedStanza {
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
                        } else if (rootName == "iq" && tag == "query" && parser.namespace == XmppConstants.AUDIO_NS) {
                            audioListRequested = true
                            audioConversationId = parser.getAttributeValue(null, "conversationId")
                                ?: parser.getAttributeValue(null, "conversation")
                        } else if (rootName == "iq" && tag == "decrypt" && parser.namespace == XmppConstants.AUDIO_NS) {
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

    private fun findTagEnd(buffer: StringBuilder, start: Int): Int? {
        var i = start + 1
        var quote: Char? = null
        while (i < buffer.length) {
            val c = buffer[i]
            if (quote != null) {
                if (c == quote) quote = null
            } else {
                if (c == '\'' || c == '"') quote = c
                else if (c == '>') return i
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

    companion object {
        private const val TAG = "XmppStanzaParser"
    }
}
