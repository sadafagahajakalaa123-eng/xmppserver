package com.example.xmppserver.xmpp

/**
 * XMPP broker configuration and stream/feature strings.
 */
object XmppConstants {
    const val AUDIO_NS = "urn:xmpp:audio:1"
    const val AUDIO_ENCRYPTION = "AES-256-GCM"
    const val DISCO_INFO_NS = "http://jabber.org/protocol/disco#info"
    const val DISCO_ITEMS_NS = "http://jabber.org/protocol/disco#items"
    const val FEATURE_NEG_NS = "http://jabber.org/protocol/feature-neg"
    const val X_DATA_NS = "jabber:x:data"
    const val ROSTER_NS = "jabber:iq:roster"
    const val SESSION_NS = "urn:ietf:params:xml:ns:xmpp-session"
    const val PING_NS = "urn:xmpp:ping"
    const val VERSION_NS = "jabber:iq:version"

    // XEP-0096 SI File Transfer
    const val SI_NS = "http://jabber.org/protocol/si"
    const val SI_FILE_PROFILE = "http://jabber.org/protocol/si/profile/file-transfer"

    // XEP-0047 In-Band Bytestreams
    const val IBB_NS = "http://jabber.org/protocol/ibb"
    const val PORT_STARTTLS = 5222
    const val PORT_DIRECT_TLS = 5223

    const val STREAM_FEATURES_STARTTLS =
        "<stream:stream from='localhost' id='tls-offer' version='1.0' xmlns='jabber:client' xmlns:stream='http://etherx.jabber.org/streams'><stream:features><starttls xmlns='urn:ietf:params:xml:ns:xmpp-tls'><required/></starttls></stream:features>"
    const val TLS_PROCEED =
        "<proceed xmlns='urn:ietf:params:xml:ns:xmpp-tls'/>"
    const val STREAM_FEATURES_AUTH =
        "<stream:stream from='localhost' id='some-id' version='1.0' xmlns='jabber:client' xmlns:stream='http://etherx.jabber.org/streams'><stream:features><mechanisms xmlns='urn:ietf:params:xml:ns:xmpp-sasl'><mechanism>PLAIN</mechanism></mechanisms></stream:features>"
    const val AUTH_SUCCESS =
        "<success xmlns='urn:ietf:params:xml:ns:xmpp-sasl'/>"
    const val AUTH_CHALLENGE_EMPTY =
        "<challenge xmlns='urn:ietf:params:xml:ns:xmpp-sasl'/>"
    const val AUTH_FAILURE_NOT_AUTHORIZED =
        "<failure xmlns='urn:ietf:params:xml:ns:xmpp-sasl'><not-authorized/></failure>"
    const val AUTH_FAILURE_MALFORMED =
        "<failure xmlns='urn:ietf:params:xml:ns:xmpp-sasl'><malformed-request/></failure>"
    const val STREAM_FEATURES_BIND =
        "<stream:stream from='localhost' id='new-id' version='1.0' xmlns='jabber:client' xmlns:stream='http://etherx.jabber.org/streams'><stream:features><bind xmlns='urn:ietf:params:xml:ns:xmpp-bind'/></stream:features>"
}
