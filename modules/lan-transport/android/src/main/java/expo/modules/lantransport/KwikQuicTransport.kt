package expo.modules.lantransport

import android.content.Context
import android.util.Log
import org.json.JSONObject
import tech.kwik.agent15.env.PlatformMapping
import tech.kwik.core.QuicClientConnection
import tech.kwik.core.QuicConnection
import tech.kwik.core.QuicStream
import tech.kwik.core.log.NullLogger
import tech.kwik.core.server.ApplicationProtocolConnection
import tech.kwik.core.server.ApplicationProtocolConnectionFactory
import tech.kwik.core.server.ServerConnectionConfig
import tech.kwik.core.server.ServerConnector
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * agent.27 Phase 2 — working QUIC (RFC 9000) via Kwik (pure Java).
 * Same security contract as MsQuic path: ephemeral cert, fingerprint pin on dial,
 * ALPN [ALPN], long-lived bidirectional app stream, JSON envelopes without Shell
 * (Shell stays on UDP discovery only).
 */
class KwikQuicTransport(
  private val appContext: Context,
  private val fileStore: LanFileStore? = null,
  private val expectedAttestationPackageName: String = QuicAttestationVerifier.EXPECTED_PACKAGE,
  private val onLog: (String) -> Unit,
  private val onEnvelope: (type: String, payload: JSONObject, connectionId: String, remoteHost: String) -> Unit,
  private val onConnectionState: (connectionId: String, host: String, port: Int, state: String, certFp: String?) -> Unit,
) {
  companion object {
    const val ALPN = "llchat-v1"
    private const val TAG = "KwikQuic"
    private val KS_PASS = "llchat-quic".toCharArray()
    private const val KS_ALIAS = "quic"
    private const val MAX_SESSIONS = 32
    private val androidMappingReady = AtomicBoolean(false)

    /** Kwik TLS algorithm names differ on Android (see ptrd/kwik#62). */
    fun ensureAndroidPlatformMapping() {
      if (androidMappingReady.compareAndSet(false, true)) {
        PlatformMapping.usePlatformMapping(PlatformMapping.Platform.Android)
      }
    }
  }

  private val running = AtomicBoolean(false)
  private val material = AtomicReference<QuicCertMaterial.Material?>(null)
  private val localPort = AtomicReference(0)
  private var connector: ServerConnector? = null
  private val io = Executors.newCachedThreadPool()
  private val authDeadlines = Executors.newSingleThreadScheduledExecutor { task ->
    Thread(task, "QuicAttestationDeadline").apply { isDaemon = true }
  }

  private fun <T> authenticate(connection: QuicConnection, block: () -> T): T {
    val deadline = authDeadlines.schedule({ runCatching { connection.close() } }, 12, TimeUnit.SECONDS)
    return try {
      block()
    } catch (e: Exception) {
      runCatching { connection.close() }
      throw e
    } finally {
      deadline.cancel(false)
    }
  }
  private val sessions = ConcurrentHashMap<String, Session>()
  /** host:port → connectionId for reuse */
  private val dialIndex = ConcurrentHashMap<String, String>()
  /** Control stream owner per QUIC connection (for routing extra streams to file handler). */
  private val connToControlId = ConcurrentHashMap<QuicConnection, String>()

  val registry = QuicPeerRegistry()

  data class Session(
    val connectionId: String,
    val host: String,
    val port: Int,
    val certFp: String,
    val quicFinger: String,
    val peerIdentityId: String?,
    val connection: QuicConnection,
    val stream: QuicStream,
    val output: OutputStream,
    val input: InputStream,
    /** Preserve envelope order and isolate a blocked QUIC flow-control write. */
    val sender: java.util.concurrent.ExecutorService = Executors.newSingleThreadExecutor(),
    /** Legacy ticket pull owns this control stream until the receiver closes it. */
    val bulkFileSession: AtomicBoolean = AtomicBoolean(false),
  )

  fun quicFingerForConn(connectionId: String): String? = sessions[connectionId]?.quicFinger

  fun listSessionMetas(): List<QuicPeerRegistry.SessionMeta> =
    sessions.values.map { s ->
      val meta = registry.sessionMeta(s.connectionId)
      QuicPeerRegistry.SessionMeta(
        connectionId = s.connectionId,
        host = s.host,
        quicPort = s.port,
        quicFinger = s.quicFinger,
        peerIdentityId = meta?.peerIdentityId ?: s.peerIdentityId,
        verified = meta?.verified == true,
        peerCertFp = meta?.peerCertFp?.ifBlank { s.certFp }.orEmpty().ifBlank { s.certFp },
        admitted = meta?.admitted == true,
      )
    }

  fun certFingerprint(): String =
    material.get()?.fingerprintSha256Hex
      ?: QuicCertMaterial.current().also { material.set(it) }.fingerprintSha256Hex

  fun localPort(): Int = localPort.get()

  fun isReady(): Boolean = running.get() && localPort.get() > 0

  fun startListen(): Int {
    if (!running.compareAndSet(false, true)) return localPort.get()
    ensureAndroidPlatformMapping()
    val mat = QuicCertMaterial.current()
    material.set(mat)
    // agent.30: attested keys stay in AndroidKeyStore (non-extractable).
    // Software fallback uses PKCS12 as before.
    val ks: KeyStore
    val ksAlias: String
    val ksPass: CharArray?
    if (mat.androidKeyStore) {
      ks = KeyStore.getInstance("AndroidKeyStore")
      ks.load(null)
      ksAlias = QuicCertMaterial.KEYSTORE_ALIAS
      ksPass = CharArray(0)
    } else {
      ks = KeyStore.getInstance("PKCS12")
      ks.load(null, null)
      ks.setKeyEntry(KS_ALIAS, mat.privateKey, KS_PASS, mat.certificateChain)
      ksAlias = KS_ALIAS
      ksPass = KS_PASS
    }

    val config =
      ServerConnectionConfig.builder()
        .maxOpenPeerInitiatedBidirectionalStreams(64)
        .maxOpenPeerInitiatedUnidirectionalStreams(0)
        .maxIdleTimeoutInSeconds(120)
        .retryRequired(false)
        .build()

    val sock = java.net.DatagramSocket(0)
    sock.reuseAddress = true
    LanWifiNetwork.bindLanDatagram(appContext, sock)
    val port = sock.localPort

    val built =
      ServerConnector.builder()
        .withSocket(sock)
        .withKeyStore(ks, ksAlias, ksPass)
        .withConfiguration(config)
        .withLogger(NullLogger())
        .build()

    built.registerApplicationProtocol(
      ALPN,
      object : ApplicationProtocolConnectionFactory {
        override fun maxConcurrentPeerInitiatedBidirectionalStreams(): Int = 64

        override fun maxConcurrentPeerInitiatedUnidirectionalStreams(): Int = 0

        override fun createConnection(
          protocol: String,
          quicConnection: QuicConnection,
        ): ApplicationProtocolConnection {
          val transport = this@KwikQuicTransport
          return object : ApplicationProtocolConnection {
            override fun acceptPeerInitiatedStream(stream: QuicStream) {
              io.execute {
                try {
                  if (transport.connToControlId.containsKey(quicConnection)) {
                    transport.handleInboundFileStream(quicConnection, stream)
                  } else {
                    transport.attachInbound(quicConnection, stream)
                  }
                } catch (e: Exception) {
                  Log.e(TAG, "acceptPeerInitiatedStream failed", e)
                  try {
                    stream.closeInput(0)
                  } catch (_: Exception) {
                  }
                }
              }
            }
          }
        }
      },
    )
    built.start()
    connector = built
    localPort.set(port)
    onLog(
      "Kwik QUIC listen port=$port attested=${mat.attested} aks=${mat.androidKeyStore} fp=${mat.fingerprintSha256Hex.take(16)}…",
    )
    return port
  }

  fun stop() {
    if (!running.getAndSet(false)) return
    for (s in sessions.values.toList()) {
      s.sender.shutdownNow()
      try {
        s.connection.close()
      } catch (_: Exception) {
      }
    }
    sessions.clear()
    dialIndex.clear()
    connToControlId.clear()
    registry.clear()
    try {
      connector?.close()
    } catch (_: Exception) {
    }
    connector = null
    authDeadlines.shutdownNow()
    localPort.set(0)
  }

  fun dial(
    host: String,
    quicPort: Int,
    expectedCertFp: String,
    peerIdentityId: String? = null,
    startReader: Boolean = true,
  ): String {
    if (!isReady()) throw IllegalStateException("QUIC not listening")
    ensureAndroidPlatformMapping()
    val fp = expectedCertFp.lowercase()
    val key = "$host:$quicPort"
    if (startReader) {
      dialIndex[key]?.let { existing ->
        if (sessions.containsKey(existing)) return existing
      }
    }

    val mat =
      material.get()
        ?: throw IllegalStateException("QUIC cert material missing — startListen first")
    val conn =
      QuicClientConnection.newBuilder()
        .uri(URI.create("https://$host:$quicPort"))
        .socketFactory { _ ->
          java.net.DatagramSocket().also { socket ->
            LanWifiNetwork.bindLanDatagram(appContext, socket)
          }
        }
        .applicationProtocol(ALPN)
        .noServerCertificateCheck()
        .clientCertificate(mat.certificate)
        .clientCertificateKey(mat.privateKey)
        .connectTimeout(Duration.ofSeconds(8))
        .maxIdleTimeout(Duration.ofSeconds(120))
        .maxOpenPeerInitiatedBidirectionalStreams(16)
        .maxOpenPeerInitiatedUnidirectionalStreams(0)
        .logger(NullLogger())
        .build()

    conn.connect()
    val chain = conn.getServerCertificateChain()
    val leaf = chain.firstOrNull()
      ?: throw IllegalStateException("QUIC dial: empty server cert chain")
    val actualFp = QuicCertMaterial.fingerprintOf(leaf.encoded)
    if (actualFp != fp) {
      conn.close()
      throw IllegalStateException("QUIC cert fingerprint mismatch (probe=$fp actual=$actualFp)")
    }
    val stream = conn.createStream(true)
    val input = BufferedInputStream(stream.getInputStream())
    val output = BufferedOutputStream(stream.getOutputStream())
    authenticate(conn) {
      PeerAttestationHandshake.dial(input, output, mat, actualFp, expectedAttestationPackageName)
    }
    val quicFinger =
      QuicFinger.computeWithRetry(conn, stream.streamId)
        ?: throw IllegalStateException("QUIC dial: quic_finger unavailable after handshake")
    val connId = UUID.randomUUID().toString()
    val session =
      Session(
        connectionId = connId,
        host = host,
        port = quicPort,
        certFp = actualFp,
        quicFinger = quicFinger,
        peerIdentityId = peerIdentityId,
        connection = conn,
        stream = stream,
        output = output,
        input = input,
      )
    sessions[connId] = session
    connToControlId[conn] = connId
    registry.noteSession(
      connId,
      host,
      quicPort,
      quicFinger,
      peerIdentityId,
      verified = false,
      peerCertFp = actualFp,
    )
    // agent.31 — dialer (client) must accept peer-initiated file streams; otherwise
    // the receiver's pullChatFile createStream is never served when we are the dialer.
    conn.setPeerInitiatedStreamCallback { peerStream ->
      io.execute {
        try {
          handleInboundFileStream(conn, peerStream)
        } catch (e: Exception) {
          Log.e(TAG, "dialer peer stream failed", e)
          try {
            peerStream.closeInput(0)
          } catch (_: Exception) {
          }
        }
      }
    }
    if (!peerIdentityId.isNullOrBlank()) {
      registry.bindIdentity(
        peerIdentityId,
        QuicPeerRegistry.ConnBinding(
          connectionId = connId,
          host = host,
          quicPort = quicPort,
          certFingerprintSha256 = actualFp,
          quicFinger = quicFinger,
          verified = false,
          boundAtMs = System.currentTimeMillis(),
        ),
      )
    }
    if (startReader) {
      dialIndex[key] = connId
      registry.noteEndpoint(host, quicPort, actualFp)
      evictIfNeeded()
      onConnectionState(connId, host, quicPort, "connected", actualFp)
      io.execute { readLoop(session) }
    }
    onLog("QUIC dial ok $host:$quicPort conn=${connId.take(8)} reader=$startReader")
    return connId
  }

  private fun evictIfNeeded() {
    if (sessions.size <= MAX_SESSIONS) return
    val oldest =
      sessions.values.minByOrNull { s ->
        registry.identityForConn(s.connectionId)?.let { id ->
          registry.connForIdentity(id)?.boundAtMs
        } ?: 0L
      } ?: return
    onLog("QUIC LRU close ${oldest.connectionId.take(8)}")
    close(oldest.connectionId)
  }

  private fun attachInbound(quicConnection: QuicConnection, stream: QuicStream) {
    val host =
      try {
        (quicConnection as? tech.kwik.core.server.ServerConnection)
          ?.initialRemoteAddress
          ?.address
          ?.hostAddress
          ?: "unknown"
      } catch (_: Exception) {
        "unknown"
      }
    val port =
      try {
        (quicConnection as? tech.kwik.core.server.ServerConnection)?.initialRemoteAddress?.port ?: 0
      } catch (_: Exception) {
        0
      }
    val input = BufferedInputStream(stream.getInputStream())
    val output = BufferedOutputStream(stream.getOutputStream())
    authenticate(quicConnection) {
      val local = material.get() ?: error("Missing listener key")
      PeerAttestationHandshake.accept(input, output, local, expectedAttestationPackageName)
    }
    val connId = UUID.randomUUID().toString()
    val quicFinger = QuicFinger.computeWithRetry(quicConnection, stream.streamId)
    if (quicFinger == null) {
      onLog("QUIC accept $host:$port — quic_finger unavailable, closing")
      try {
        quicConnection.close()
      } catch (_: Exception) {
      }
      return
    }
    val session =
      Session(
        connectionId = connId,
        host = host,
        port = port,
        certFp = "",
        quicFinger = quicFinger,
        peerIdentityId = null,
        connection = quicConnection,
        stream = stream,
        output = output,
        input = input,
      )
    sessions[connId] = session
    connToControlId[quicConnection] = connId
    registry.noteSession(
      connId,
      host,
      port,
      quicFinger,
      peerIdentityId = null,
      verified = false,
      peerCertFp = "",
    )
    onConnectionState(connId, host, port, "connected", null)
    onLog("QUIC accept $host:$port conn=${connId.take(8)}")
    readLoop(session)
  }

  fun sendJson(connectionId: String, json: JSONObject) {
    val session = sessions[connectionId] ?: throw IllegalStateException("No QUIC session $connectionId")
    if (session.bulkFileSession.get()) {
      throw IOException("Dedicated file session cannot carry control messages")
    }
    // Queue congestion is not a dead QUIC connection. Start the write deadline
    // when this task actually owns the ordered writer, not when it is enqueued.
    val state = AtomicInteger(0) // 0 queued, 1 writing, 2 cancelled before write
    val startedAt = AtomicLong(0)
    val future = session.sender.submit<Unit> {
      startedAt.set(System.nanoTime())
      if (state.compareAndSet(0, 1)) {
        synchronized(session.output) {
          if (session.bulkFileSession.get()) {
            throw IOException("Control stream superseded by dedicated file transfer")
          }
          writeClearFrame(session.output, json)
        }
      }
    }
    try {
      try {
        future.get(3, TimeUnit.SECONDS)
      } catch (e: TimeoutException) {
        if (state.compareAndSet(0, 2)) {
          future.cancel(false)
          onLog("QUIC control queue busy conn=${connectionId.take(8)}; keeping connection")
          throw IOException("QUIC control queue busy — retry", e)
        }
        // Preserve the original 3s bound on an actual blocked write, while
        // excluding time spent behind other envelopes/heartbeats.
        val elapsed = System.nanoTime() - startedAt.get()
        future.get((TimeUnit.SECONDS.toNanos(3) - elapsed).coerceAtLeast(1), TimeUnit.NANOSECONDS)
      }
    } catch (e: TimeoutException) {
      future.cancel(true)
      if (session.bulkFileSession.get()) {
        // The file writer may hold output for seconds under QUIC flow control.
        // A late admit/heartbeat must not tear down that authenticated ticket
        // transfer; the caller can retry control traffic on a normal session.
        throw IOException("Control write superseded by dedicated file transfer", e)
      }
      // A flow-control write with no deadline previously blocked every later
      // P2P/group frame on this connection forever. Evict it so retry redials.
      close(connectionId)
      onLog("QUIC control write blocked conn=${connectionId.take(8)}; connection closed")
      throw IOException("QUIC control stream write timed out", e)
    } catch (e: ExecutionException) {
      val cause = e.cause
      if (cause is Exception) throw cause
      throw IOException("QUIC control stream write failed", cause)
    }
  }

  fun sendJsonToHost(host: String, quicPort: Int, expectedCertFp: String, json: JSONObject): String {
    val connId = dial(host, quicPort, expectedCertFp)
    sendJson(connId, json)
    return connId
  }

  fun close(connectionId: String) {
    val s = sessions.remove(connectionId) ?: return
    s.sender.shutdownNow()
    connToControlId.remove(s.connection)
    dialIndex.entries.removeIf { it.value == connectionId }
    registry.identityForConn(connectionId)?.let { registry.unbindIdentity(it) }
    registry.dropSession(connectionId)
    try {
      s.connection.close()
    } catch (_: Exception) {
    }
    onConnectionState(connectionId, s.host, s.port, "disconnected", s.certFp.ifBlank { null })
  }

  fun closeAll(reason: String = "") {
    val ids = sessions.keys.toList()
    if (ids.isNotEmpty()) {
      onLog("QUIC closeAll n=${ids.size}${if (reason.isNotBlank()) " ($reason)" else ""}")
    }
    for (id in ids) {
      close(id)
    }
  }

  fun closeMatching(peerCertFp: String?, host: String?) {
    val fp = peerCertFp?.trim()?.lowercase().orEmpty()
    val h = host?.trim().orEmpty()
    val targets =
      sessions.values.filter { s ->
        (fp.isNotBlank() && s.certFp.equals(fp, ignoreCase = true)) ||
          (fp.isNotBlank() &&
            registry.sessionMeta(s.connectionId)?.peerCertFp.equals(fp, ignoreCase = true)) ||
          (h.isNotBlank() && s.host == h)
      }
    for (s in targets) {
      close(s.connectionId)
    }
  }

  private fun readLoop(session: Session) {
    try {
      while (running.get()) {
        val frame = readClearFrame(session.input) ?: break
        val type = frame.optString("type")
        val payload = frame.optJSONObject("payload") ?: JSONObject()
        if (type == LanProtocol.TYPE_FILE_REQUEST) {
          // Legacy Files/ticket / migration blob pull on a dedicated short-lived dial.
          // Ticket (or migration capability) is the auth — do not wait for UDP admit.
          // Waiting for admit caused "connection closed" when admit_ok raced file_request.
          val ticket = payload.optString("fileTicket")
          if (ticket.isNotBlank()) {
            val connId = session.connectionId
            session.bulkFileSession.set(true)
            try {
              registry.markAdmitted(connId)
            } catch (_: Exception) {
            }
            io.execute {
              if (!running.get() || sessions[connId] !== session) return@execute
              try {
                serveFileOnSession(session, ticket)
              } catch (e: Exception) {
                Log.w(TAG, "serveFile failed conn=${connId.take(8)}: ${e.message}", e)
              }
              // Do not close here — client reads chunks then closes; early close
              // truncates the stream ("Truncated file stream" on puller).
            }
            continue
          }
          onLog("QUIC file_request without ticket on control stream ignored")
          continue
        }
        onEnvelope(type, payload, session.connectionId, session.host)
      }
    } catch (e: Exception) {
      if (running.get()) {
        Log.w(TAG, "readLoop ended ${session.connectionId.take(8)}: ${e.message}")
      }
    } finally {
      // Control stream ended — tear down session unless connection already replaced.
      if (sessions[session.connectionId] === session) {
        close(session.connectionId)
      }
    }
  }

  private fun handleInboundFileStream(quicConnection: QuicConnection, stream: QuicStream) {
    val store = fileStore
    if (store == null) {
      try {
        stream.closeInput(0)
      } catch (_: Exception) {
      }
      return
    }
    try {
      ChatFileTransfer.serve(
        BufferedInputStream(stream.getInputStream()),
        BufferedOutputStream(stream.getOutputStream()),
        store,
      )
    } catch (e: Exception) {
      if (running.get()) {
        Log.w(TAG, "chat file serve failed: ${e.message}")
      }
    } finally {
      try {
        stream.closeInput(0)
      } catch (_: Exception) {
      }
    }
  }

  /** agent.31 — pull chat attachment on a dedicated stream (does not block control stream). */
  fun pullChatFile(
    connectionId: String,
    fileId: String,
    messageId: String,
    offset: Long,
    destinationPath: String,
    onProgress: (transferred: Long, total: Long) -> Unit,
  ): JSONObject {
    val control = sessions[connectionId] ?: throw IllegalStateException("No QUIC control session $connectionId")
    val fileStream = control.connection.createStream(true)
    try {
      return ChatFileTransfer.pull(
        BufferedInputStream(fileStream.getInputStream()),
        BufferedOutputStream(fileStream.getOutputStream()),
        fileId,
        messageId,
        offset,
        destinationPath,
        onProgress,
      )
    } finally {
      try {
        fileStream.closeInput(0)
      } catch (_: Exception) {
      }
    }
  }

  fun controlConnectionIdForPeer(peerIdentityId: String): String? {
    registry.connForIdentity(peerIdentityId)?.connectionId?.let { id ->
      if (sessions.containsKey(id)) return id
    }
    return sessions.values.firstOrNull { it.peerIdentityId == peerIdentityId }?.connectionId
  }

  private fun serveFileOnSession(session: Session, ticket: String) {
    val store = fileStore
    fun fail(code: String) {
      synchronized(session.output) {
        LanProtocol.writeClearJsonFrame(
          session.output,
          LanProtocol.envelope(
            LanProtocol.TYPE_FILE_META,
            JSONObject().put("ok", false).put("error", code),
          ),
        )
      }
    }
    if (store == null || ticket.isBlank()) {
      fail("ticket_unavailable")
      return
    }
    val announced = store.get(ticket)
    if (announced == null) {
      fail("ticket_unavailable")
      return
    }
    val file = java.io.File(announced.localPath)
    if (!file.exists() || file.length() > LanProtocol.MAX_FILE_BYTES) {
      fail("file_unavailable")
      return
    }
    Log.i(TAG, "serveFile begin conn=${session.connectionId.take(8)} bytes=${file.length()}")
    synchronized(session.output) {
      LanProtocol.writeClearJsonFrame(
        session.output,
        LanProtocol.envelope(
          LanProtocol.TYPE_FILE_META,
          JSONObject()
            .put("ok", true)
            .put("fileId", announced.fileId)
            .put("fileName", announced.fileName)
            .put("fileSize", file.length())
            .put("fileHash", announced.fileHash)
            .put("chunkSize", LanProtocol.FILE_CHUNK_BYTES)
            .put("contentEnc", !announced.contentKeyHex.isNullOrBlank()),
        ),
      )
      val contentKey =
        announced.contentKeyHex
          ?.takeIf { it.isNotBlank() }
          ?.let { FileChunkAead.hexToBytes(it) }
      java.io.BufferedInputStream(java.io.FileInputStream(file)).use { fis ->
        val buffer = ByteArray(LanProtocol.FILE_CHUNK_BYTES)
        while (true) {
          val read = fis.read(buffer)
          if (read <= 0) break
          val plain = if (read == buffer.size) buffer else buffer.copyOf(read)
          val wire = if (contentKey != null) FileChunkAead.seal(contentKey, plain) else plain
          LanProtocol.writeBinaryChunk(session.output, wire)
        }
        LanProtocol.writeBinaryChunk(session.output, ByteArray(0))
        session.output.flush()
        Log.i(TAG, "serveFile complete conn=${session.connectionId.take(8)} bytes=${file.length()}")
      }
    }
  }

  fun pullFile(
    host: String,
    quicPort: Int,
    expectedCertFp: String,
    fileTicket: String,
    destinationPath: String,
    contentKeyHex: String? = null,
    onProgress: (transferred: Long, total: Long) -> Unit,
  ): JSONObject {
    val connId = dial(host, quicPort, expectedCertFp, startReader = false)
    val session = sessions[connId] ?: throw IllegalStateException("missing session after dial")
    try {
      // Send request immediately; drain admit/admit_ok while waiting for file_meta.
      // Requiring admit-first raced with server admit timeout → "connection closed".
      synchronized(session.output) {
        writeClearFrame(
          session.output,
          LanProtocol.envelope(
            LanProtocol.TYPE_FILE_REQUEST,
            JSONObject().put("fileTicket", fileTicket),
          ),
        )
      }
      val metaFrame =
        run {
          var meta: JSONObject? = null
          val deadline = System.currentTimeMillis() + 30_000L
          while (meta == null) {
            if (System.currentTimeMillis() > deadline) {
              throw IllegalStateException("Timed out waiting for file meta")
            }
            val frame = readClearFrame(session.input)
              ?: throw IllegalStateException("connection closed waiting for file meta")
            when (val type = frame.optString("type")) {
              LanProtocol.TYPE_FILE_META -> meta = frame
              LanProtocol.TYPE_ADMIT -> {
                try {
                  synchronized(session.output) {
                    writeClearFrame(
                      session.output,
                      LanProtocol.envelope(LanProtocol.TYPE_ADMIT_OK, JSONObject()),
                    )
                  }
                } catch (e: Exception) {
                  Log.w(TAG, "pullFile admit_ok failed: ${e.message}")
                }
              }
              LanProtocol.TYPE_ADMIT_OK -> {
                // Reciprocal admit_ok — ignore; keep waiting for file_meta.
              }
              else -> {
                Log.w(TAG, "pullFile skip frame type=$type")
              }
            }
          }
          meta!!
        }
      if (metaFrame.optString("type") != LanProtocol.TYPE_FILE_META) {
        throw IllegalStateException("Unexpected response type: ${metaFrame.optString("type")}")
      }
      val meta = metaFrame.optJSONObject("payload") ?: JSONObject()
      if (!meta.optBoolean("ok", false)) {
        throw IllegalStateException(meta.optString("error", "pull_failed"))
      }
      val total = meta.optLong("fileSize", -1L)
      if (total < 0 || total > LanProtocol.MAX_FILE_BYTES) {
        throw IllegalStateException("Invalid file size")
      }
      val contentEnc = meta.optBoolean("contentEnc", false)
      val contentKey =
        when {
          !contentKeyHex.isNullOrBlank() -> FileChunkAead.hexToBytes(contentKeyHex)
          contentEnc -> throw IllegalStateException("content key required for encrypted file")
          else -> null
        }
      val dest = java.io.File(destinationPath)
      dest.parentFile?.mkdirs()
      var transferred = 0L
      java.io.BufferedOutputStream(java.io.FileOutputStream(dest)).use { fos ->
        while (true) {
          val chunk = LanProtocol.readBinaryChunk(session.input)
            ?: throw IllegalStateException("Truncated file stream")
          if (chunk.isEmpty()) break
          val plain = if (contentKey != null) FileChunkAead.open(contentKey, chunk) else chunk
          fos.write(plain)
          transferred += plain.size
          onProgress(transferred, total)
          if (transferred > LanProtocol.MAX_FILE_BYTES) {
            throw IllegalStateException("File exceeds max size")
          }
        }
        fos.flush()
      }
      if (total >= 0 && transferred != total) {
        dest.delete()
        throw IllegalStateException("Size mismatch: got $transferred expected $total")
      }
      return meta
    } catch (e: Exception) {
      Log.w(TAG, "pullFile failed conn=${connId.take(8)}: ${e.message}", e)
      throw e
    } finally {
      close(connId)
    }
  }

  /** Length-prefixed UTF-8 JSON (no LanShell — QUIC TLS provides transport secrecy). */
  private fun writeClearFrame(out: OutputStream, json: JSONObject) {
    val bytes = json.toString().toByteArray(Charsets.UTF_8)
    if (bytes.size > LanProtocol.MAX_FRAME_BYTES) {
      throw IllegalArgumentException("Frame too large: ${bytes.size}")
    }
    val dos = DataOutputStream(out)
    dos.writeInt(bytes.size)
    dos.write(bytes)
    dos.flush()
  }

  private fun readClearFrame(input: InputStream): JSONObject? {
    val dis = DataInputStream(input)
    val length =
      try {
        dis.readInt()
      } catch (_: Exception) {
        return null
      }
    if (length <= 0 || length > LanProtocol.MAX_FRAME_BYTES) {
      throw IOException("Invalid QUIC frame length: $length")
    }
    val bytes = ByteArray(length)
    dis.readFully(bytes)
    return JSONObject(String(bytes, Charsets.UTF_8))
  }
}
