# Kwik's optional hostname verifier has a JNDI-based CN fallback. Android does
# not ship JNDI; this app disables Kwik hostname verification and performs its
# own certificate fingerprint and peer-identity checks after connecting.
-dontwarn javax.naming.InvalidNameException
-dontwarn javax.naming.ldap.LdapName
-dontwarn javax.naming.ldap.Rdn

# LanShell computes a session-bound QUIC fingerprint by reflecting into Kwik's
# TLS implementation (getTlsEngine, clientHello, transcriptHash.msgData, and
# ClientHello.getClientRandom). Keep only the reflected members stable across
# R8 release builds; losing these names lets the handshake succeed but prevents
# the authenticated identity heartbeat from being bound to the QUIC session.
-keepclassmembers class tech.kwik.core.impl.QuicClientConnectionImpl {
  *** getTlsEngine(...);
}
-keepclassmembers class tech.kwik.agent15.engine.impl.TlsClientEngineImpl {
  *** clientHello;
  *** transcriptHash;
}
-keepclassmembers class tech.kwik.agent15.engine.impl.TlsServerEngineImpl {
  *** transcriptHash;
}
-keepclassmembers class tech.kwik.agent15.engine.impl.TranscriptHash {
  *** msgData;
}
-keepclassmembers class tech.kwik.agent15.engine.impl.TranscriptHash$ExtendedHandshakeType {
  *;
}
-keepclassmembers class tech.kwik.agent15.handshake.ClientHello {
  *** getClientRandom(...);
}
