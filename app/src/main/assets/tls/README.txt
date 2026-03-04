Place your TLS server keystore here:

File name:
server_keystore.p12

Expected format:
PKCS12 keystore that contains the server private key + certificate chain.

Expected password:
The password is read from BuildConfig.XMPP_TLS_KEYSTORE_PASSWORD
in app/build.gradle.kts (default: changeit).

Recommended certificate SAN values for local XMPP on device:
DNS:localhost
IP:127.0.0.1

XMPP flow implemented by the broker:
1) Client opens stream on 127.0.0.1:5222
2) Server advertises STARTTLS as required
3) Client sends <starttls/>
4) Server replies <proceed/> and upgrades socket to TLS
5) Client opens a new secure stream, then SASL auth/bind continue
