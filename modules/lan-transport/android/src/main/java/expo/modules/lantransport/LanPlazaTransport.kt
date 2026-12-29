package expo.modules.lantransport

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.net.wifi.WifiManager
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.BitSet
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport

/** Public anonymous UDP channel. No QUIC, ACK, retransmission or history protocol.
 * Only LanShell provides the same outer Room/cohort boundary as endpoint probes.
 * A local send success does NOT imply any receiver obtained the datagrams.
 */
internal class LanPlazaTransport(
  private val context: Context,
  private val onPacket: (String, String?) -> Unit,
  private val onFailure: (String) -> Unit,
) {
  companion object {
    private val ADDRESS = InetAddress.getByName("239.255.77.89")
    private const val PORT = 47889
    private const val CHUNK = 600
    private const val MAX_FILE = 16 * 1024 * 1024
    private const val MAX_BUNDLE = MAX_FILE + 40 * 1024
    private const val TTL = 180_000L
    private val ID = Regex("[a-f0-9]{32}")
  }
  private data class Assembly(
    val file: File, val total: Int, val count: Int, val plaza: String,
    val advert: Boolean, val created: Long = System.currentTimeMillis(),
    val bits: BitSet = BitSet(),
  )
  @Volatile private var socket: MulticastSocket? = null
  @Volatile private var boundNetworkHandle: Long? = null
  @Volatile private var subscriptions: Set<String> = emptySet()
  private val sending = AtomicBoolean(false)
  @Volatile private var cohortRevision = 0L
  @Volatile private var advertMetadata: List<Pair<String, Pair<String, String>>> = emptyList()
  private val advertExecutor = Executors.newSingleThreadScheduledExecutor { Thread(it, "plaza-adverts").apply { isDaemon = true } }
  private val advertRandom = SecureRandom()
  @Volatile private var advertTask: ScheduledFuture<*>? = null
  private var lock: WifiManager.MulticastLock? = null
  private val partial = linkedMapOf<String, Assembly>()
  private val completed = linkedMapOf<String, Long>()
  private val directory get() = File(context.filesDir, "plaza-media").apply { mkdirs() }
  private val staging get() = File(context.cacheDir, "plaza-udp").apply { mkdirs() }
  private val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.0.0"

  @Synchronized fun configure(ids: List<String>): Boolean {
    require(ids.size <= 64 && ids.all { ID.matches(it) }) { "Invalid plaza subscriptions" }
    val network = if (LanWifiNetwork.isLanWifiAvailable(context)) LanWifiNetwork.wifiNetwork(context) else null
    if (!PlazaSocketPolicy.canReuse(socket != null && socket?.isClosed == false, boundNetworkHandle, network?.networkHandle)) {
      if (socket != null) stop()
    }
    subscriptions = ids.toSet()
    if (socket != null) return true
    // Plaza packets use Wi-Fi multicast only. Cellular/no Wi-Fi is a normal
    // offline state, not a malformed configuration or a user-facing error.
    if (network == null) return false
    val nif = LanWifiNetwork.wifiInterface(context) ?: return false
    val opened = try {
      MulticastSocket(null)
    } catch (e: java.io.IOException) {
      Log.w("LLCHAT_DIAG", "[plaza] multicast socket unavailable; will retry", e)
      return false
    }
    try {
      opened.reuseAddress = true
      opened.bind(InetSocketAddress(PORT))
      // Multicast membership and outgoing traffic are both explicitly scoped
      // to the selected Wi-Fi interface below. Network.bindSocket can be
      // rejected with EPERM even for the current Wi-Fi network on Pixel.
      // This socket only sends to ADDRESS and never uses cellular unicast.
      opened.networkInterface = nif
      opened.timeToLive = 1
      opened.soTimeout = 1000
      opened.joinGroup(InetSocketAddress(ADDRESS, PORT), nif)
      val wifi = context.getSystemService(Context.WIFI_SERVICE) as WifiManager
      lock = wifi.createMulticastLock("qutiscytale-plaza").apply {
        setReferenceCounted(false)
        acquire()
      }
      socket = opened
      boundNetworkHandle = network.networkHandle
      staging.listFiles()?.filter { it.name.endsWith(".part") && System.currentTimeMillis() - it.lastModified() > TTL }?.forEach { it.delete() }
      Log.i("LLCHAT_DIAG", "[plaza] online subscriptions=${subscriptions.size}")
      Thread({ receive(opened) }, "plaza-udp-rx").apply { isDaemon = true; start() }
      return true
    } catch (e: Exception) {
      opened.close()
      socket = null
      lock?.let { if (it.isHeld) it.release() }
      lock = null
      // Cellular transitions can race the initial Wi‑Fi lookup above. Losing
      // Wi‑Fi is an expected offline state for multicast plazas, not a config
      // exception to surface in the Discovery UI.
      if (LanWifiNetwork.wifiNetwork(context) == null) {
        Log.i("LLCHAT_DIAG", "[plaza] configure deferred: Wi-Fi is unavailable")
        return false
      }
      // Multicast can be refused by a device or a changing network even when
      // Wi-Fi is present. Keep the preference enabled and let reconciliation
      // retry the socket rather than failing the switch operation.
      if (e is java.io.IOException || e is SecurityException) {
        Log.w("LLCHAT_DIAG", "[plaza] multicast unavailable; will retry", e)
        return false
      }
      throw e
    }
  }

  @Synchronized fun stop() {
    advertTask?.cancel(false)
    advertTask = null
    advertMetadata = emptyList()
    socket?.close()
    socket = null
    boundNetworkHandle = null
    subscriptions = emptySet()
    lock?.let { if (it.isHeld) it.release() }
    lock = null
    synchronized(partial) {
      partial.values.forEach { it.file.delete() }
      partial.clear()
      completed.clear()
    }
  }

  /** Keep public, anonymous Plaza advertisements on the native LAN schedule. */
  @Synchronized fun setAdvertMetadata(raw: String) {
    val rows = org.json.JSONArray(raw)
    require(rows.length() <= 64) { "Too many Plaza advertisements" }
    val parsed = (0 until rows.length()).map { index ->
      val value = rows.getJSONObject(index)
      val id = value.getString("plazaId").trim()
      val name = value.getString("name").trim()
      val nickname = value.getString("nickname").trim()
      require(ID.matches(id) && name.isNotBlank() && name.length <= 80 && nickname.isNotBlank() && nickname.length <= 40)
      id to (name to nickname)
    }.distinctBy { it.first }
    advertMetadata = parsed
    if (advertTask == null && parsed.isNotEmpty()) {
      advertTask = advertExecutor.scheduleAtFixedRate({ sendAdverts() }, 0, 3, TimeUnit.SECONDS)
    } else if (parsed.isEmpty()) {
      advertTask?.cancel(false)
      advertTask = null
    }
  }

  private fun sendAdverts() {
    val snapshot = advertMetadata
    for ((id, metadata) in snapshot) {
      if (sending.get()) return
      val (name, nickname) = metadata
      val bytes = ByteArray(16).also(advertRandom::nextBytes)
      val packet = JSONObject().put("v", 1).put("type", "advert").put("plazaId", id).put("name", name)
        .put("messageId", bytes.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }).put("nickname", nickname)
        .put("timestamp", System.currentTimeMillis()).put("text", "").toString()
      runCatching { send(packet, null) }
    }
  }

  /** Copy a provider URI before hashing: providers can expose stale size metadata. */
  fun prepareFile(uri: String): Map<String, Any> {
    require(directory.usableSpace > MAX_FILE + 32L * 1024 * 1024) { "Not enough storage for a plaza attachment" }
    require((directory.listFiles()?.sumOf { it.length() } ?: 0L) < 256L * 1024 * 1024) { "Plaza media storage is full. Clear local plaza history first." }
    val target = File(directory, UUID.randomUUID().toString() + ".bin")
    try {
      val source = context.contentResolver.openInputStream(Uri.parse(uri)) ?: error("File unavailable")
      val digest = MessageDigest.getInstance("SHA-256")
      var size = 0L
      source.use { input -> target.outputStream().use { output ->
        val buf = ByteArray(32 * 1024)
        while (true) {
          val n = input.read(buf)
          if (n < 0) break
          size += n
          require(size <= MAX_FILE) { "Plaza attachments are limited to 16 MB (UDP, no retries)" }
          output.write(buf, 0, n)
          digest.update(buf, 0, n)
        }
      } }
      val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
      BitmapFactory.decodeFile(target.absolutePath, bounds)
      return mapOf("uri" to Uri.fromFile(target).toString(), "size" to size, "hash" to hex(digest.digest()),
        "width" to maxOf(0, bounds.outWidth), "height" to maxOf(0, bounds.outHeight))
    } catch (e: Exception) { target.delete(); throw e }
  }

  /** Invoked on a worker queue; concurrent sends are rejected rather than queued/replayed. */
  fun send(json: String, fileUri: String?) {
    val advert = runCatching { JSONObject(json).optString("type") == "advert" }.getOrDefault(false)
    if (advert) {
      check(sending.compareAndSet(false, true)) { "Another plaza send is in progress" }
    } else {
      // Public user packets wait briefly behind a tiny advert rather than losing the tap
      // to a race at the native send gate. A prior user file send remains single-flight.
      val deadline = System.currentTimeMillis() + 5_000L
      while (!sending.compareAndSet(false, true)) {
        check(System.currentTimeMillis() < deadline) { "Another plaza send is in progress" }
        Thread.sleep(4)
      }
    }
    try {
    val sock = socket ?: error("Plaza is offline")
    val network = if (LanWifiNetwork.isLanWifiAvailable(context)) LanWifiNetwork.wifiNetwork(context) else null
    check(PlazaSocketPolicy.canReuse(!sock.isClosed, boundNetworkHandle, network?.networkHandle)) { "Plaza is offline" }
    val revision = cohortRevision
    val root = JSONObject(json)
    val plaza = root.getString("plazaId")
    require(ID.matches(plaza))
    val advert = root.optString("type") == "advert"
    require(advert || subscriptions.contains(plaza)) { "Join the plaza first" }
    val header = json.toByteArray(Charsets.UTF_8)
    require(header.size <= if (advert) 2048 else 32 * 1024)
    val file = fileUri?.let {
      val f = File(Uri.parse(it).path ?: error("Invalid file"))
      require(f.canonicalFile.parentFile == directory.canonicalFile) { "File must be prepared first" }
      require(f.length() <= MAX_FILE && f.length() == root.getJSONObject("file").getLong("size"))
      require(hash(f) == root.getJSONObject("file").getString("hash")) { "File changed before send" }
      f
    }
    val total = 4 + header.size + (file?.length()?.toInt() ?: 0)
    val prefix = ByteBuffer.allocate(4 + header.size).putInt(header.size).put(header).array()
    val transfer = UUID.randomUUID().toString().replace("-", "")
    synchronized(partial) { completed[transfer] = System.currentTimeMillis() }
    val count = (total + CHUNK - 1) / CHUNK
    if (!advert) Log.i("LLCHAT_DIAG", "[plaza] send bytes=$total fragments=$count file=${file != null}")
    var nextSendNanos = System.nanoTime()
    file?.inputStream().use { input ->
      var offset = 0
      for (index in 0 until count) {
        check(socket === sock && cohortRevision == revision && (advert || subscriptions.contains(plaza))) { "Plaza connection changed" }
        val data = ByteArray(minOf(CHUNK, total - offset))
        val fromPrefix = minOf(data.size, maxOf(0, prefix.size - offset))
        if (fromPrefix > 0) System.arraycopy(prefix, offset, data, 0, fromPrefix)
        var filled = fromPrefix
        while (filled < data.size) {
          val n = input?.read(data, filled, data.size - filled) ?: -1
          check(n > 0) { "File ended early" }
          filled += n
        }
        val frame = JSONObject().put("v", 1).put("t", "plaza").put("p", plaza)
          .put("k", transfer).put("a", advert).put("i", index).put("n", count).put("z", total)
          .put("d", Base64.encodeToString(data, Base64.NO_WRAP))
        // Direct shell call is intentional: unlike LanWireMagic it has no plaintext fallback.
        val wire = LanShell.sealBytes(context, version, frame.toString())
        check(wire.size <= 1200) { "Plaza datagram exceeded MTU budget" }
        sock.send(DatagramPacket(wire, wire.size, ADDRESS, PORT))
        offset += data.size
        if (!advert && count > 4 && index + 1 < count) {
          // Keep below the receiver's 800-packet/s budget. Use a monotonic
          // deadline so encryption and socket time count towards the interval.
          nextSendNanos = PlazaSendPacing.nextDeadline(nextSendNanos, System.nanoTime())
          while (true) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("Plaza send interrupted")
            val remaining = nextSendNanos - System.nanoTime()
            if (remaining <= 0) break
            LockSupport.parkNanos(remaining)
          }
        }
      }
    }
    if (!advert) Log.i("LLCHAT_DIAG", "[plaza] sent-once bytes=$total (no receipt)")
    } finally { sending.set(false) }
  }

  private fun receive(sock: MulticastSocket) {
    val buffer = ByteArray(1201)
    var budget = 1600.0
    var refreshedAt = System.nanoTime()
    while (socket === sock && !sock.isClosed) {
      try {
        val packet = DatagramPacket(buffer, buffer.size)
        sock.receive(packet)
        if (packet.length > 1200) continue
        val now = System.nanoTime()
        budget = minOf(1600.0, budget + (now - refreshedAt) / 1_000_000_000.0 * 800.0)
        refreshedAt = now
        if (budget < 1.0) continue
        budget -= 1.0
        val opened = LanShell.openBytes(context, version, packet.data.copyOf(packet.length))
        if (opened["ok"] != true) continue
        accept(JSONObject(opened["envelope"] as? String ?: continue), packet.address.hostAddress)
      } catch (_: java.net.SocketTimeoutException) {
        synchronized(partial) { expire() }
      } catch (_: Exception) { /* Foreign/malformed datagrams never break receive. */ }
    }
  }

  private fun accept(frame: JSONObject, senderAddress: String?) = synchronized(partial) {
    expire()
    if (frame.optInt("v") != 1 || frame.optString("t") != "plaza") return@synchronized
    val plaza = frame.optString("p")
    val key = frame.optString("k")
    val advert = frame.optBoolean("a")
    // Public adverts are anonymous. Ignore our own multicast loopback when
    // projecting nearby plazas, without adding a device identity to the wire.
    if (advert && senderAddress != null && senderAddress == LanWifiNetwork.wifiIpv4(context)) return@synchronized
    if (!ID.matches(plaza) || !ID.matches(key) || completed.containsKey(key)) return@synchronized
    if (!advert && !subscriptions.contains(plaza)) return@synchronized
    val total = frame.optInt("z")
    val count = frame.optInt("n")
    val index = frame.optInt("i", -1)
    if (total !in 5..(if (advert) 2052 else MAX_BUNDLE) || count != (total + CHUNK - 1) / CHUNK || index !in 0 until count) return@synchronized
    val data = Base64.decode(frame.getString("d"), Base64.NO_WRAP)
    if (data.size != minOf(CHUNK, total - index * CHUNK)) return@synchronized
    var item = partial[key]
    if (item == null) {
      // Bounded disk, handles and reassembly state even on an untrusted public LAN.
      if (partial.size >= 16 || partial.values.sumOf { it.total.toLong() } + total > 2L * MAX_BUNDLE) return@synchronized
      item = Assembly(File(staging, "$key.part"), total, count, plaza, advert)
      partial[key] = item
    }
    if (item.total != total || item.count != count || item.plaza != plaza || item.advert != advert || item.bits[index]) return@synchronized
    RandomAccessFile(item.file, "rw").use { output -> output.seek(index.toLong() * CHUNK); output.write(data) }
    item.bits.set(index)
    if (item.bits.cardinality() != count) return@synchronized
    partial.remove(key)
    completed[key] = System.currentTimeMillis()
    var invalidPacket = false
    try {
      RandomAccessFile(item.file, "r").use { input ->
        val length = input.readInt()
        require(length in 1..minOf(32 * 1024, total - 4))
        val header = ByteArray(length)
        input.readFully(header)
        val json = String(header, Charsets.UTF_8)
        val body = JSONObject(json)
        require(body.getString("plazaId") == plaza && (body.optString("type") == "advert") == advert)
        if (!NativePlazaPacketValidator.isValid(json)) {
          invalidPacket = true
          Log.w("LLCHAT_DIAG", "[plaza] rejected invalid packet")
          return@use
        }
        var uri: String? = null
        val descriptor = body.optJSONObject("file")
        if (descriptor != null) {
          require(!advert && total - 4 - length == descriptor.getLong("size").toInt())
          require(directory.usableSpace > total + 32L * 1024 * 1024)
          require((directory.listFiles()?.sumOf { it.length() } ?: 0L) + total <= 256L * 1024 * 1024)
          val output = File(directory, UUID.randomUUID().toString() + ".bin")
          try {
            output.outputStream().use { stream ->
              val bytes = ByteArray(32 * 1024)
              while (input.filePointer < total) {
                val n = input.read(bytes, 0, minOf(bytes.size.toLong(), total - input.filePointer).toInt())
                check(n > 0)
                stream.write(bytes, 0, n)
              }
            }
            require(hash(output) == descriptor.getString("hash")) { "Plaza file hash mismatch" }
            uri = Uri.fromFile(output).toString()
          } catch (e: Exception) { output.delete(); throw e }
        } else require(total == length + 4)
        onPacket(json, uri)
        if (!advert) Log.i("LLCHAT_DIAG", "[plaza] received-complete bytes=$total file=${uri != null}")
      }
    } catch (_: Exception) {
      if (!item.advert && !invalidPacket) onFailure(plaza)
    } finally { item.file.delete() }
  }

  fun removeFiles(uris: List<String>) {
    for (uri in uris) {
      val file = File(Uri.parse(uri).path ?: continue)
      val canonical = file.canonicalFile
      val migrated = File(context.filesDir, "migrated-media").canonicalFile
      if (canonical.parentFile == directory.canonicalFile ||
        (canonical.parentFile == migrated && Regex("[a-f0-9]{16,32}-[a-f0-9]{64}-.+").matches(canonical.name))) canonical.delete()
    }
  }

  fun pruneFiles(retained: List<String>) {
    val keep = retained.mapNotNull { Uri.parse(it).path }.toSet()
    val before = System.currentTimeMillis() - 60 * 60 * 1000
    directory.listFiles()?.filter { it.name.endsWith(".bin") && it.lastModified() < before && !keep.contains(it.absolutePath) }
      ?.forEach { it.delete() }
  }

  fun resetCohort() = synchronized(partial) {
    cohortRevision += 1
    partial.values.forEach { it.file.delete() }
    partial.clear()
    completed.clear()
  }

  private fun expire() {
    val now = System.currentTimeMillis()
    val expired = partial.filterValues { now - it.created > TTL }.keys.toList()
    for (key in expired) {
      val item = partial.remove(key) ?: continue
      item.file.delete()
      if (!item.advert) onFailure(item.plaza)
    }
    completed.entries.removeAll { now - it.value > TTL }
    while (completed.size > 2048) completed.remove(completed.keys.first())
  }

  private fun hash(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input -> val buf = ByteArray(32 * 1024); while (true) {
      val n = input.read(buf); if (n < 0) break; digest.update(buf, 0, n)
    } }
    return hex(digest.digest())
  }
  private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
}
