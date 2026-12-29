package expo.modules.lantransport

import java.io.File
import java.util.concurrent.ConcurrentHashMap

data class AnnouncedFile(
  val fileId: String,
  val fileTicket: String,
  val localPath: String,
  val fileName: String,
  val fileSize: Long,
  val fileHash: String,
  val expiredAt: Long,
  /** Hex AES-256 key for chunk AEAD; null = cleartext (legacy / migration). */
  val contentKeyHex: String? = null,
)

class LanFileStore {
  private val byTicket = ConcurrentHashMap<String, AnnouncedFile>()
  private val byFileId = ConcurrentHashMap<String, AnnouncedFile>()

  fun put(file: AnnouncedFile) {
    byFileId[file.fileId]?.let { old ->
      if (old.fileTicket != file.fileTicket) byTicket.remove(old.fileTicket)
    }
    byTicket[file.fileTicket] = file
    byFileId[file.fileId] = file
  }

  fun get(ticket: String): AnnouncedFile? = resolve(byTicket[ticket], ticket, byTicket)

  fun getByFileId(fileId: String): AnnouncedFile? = resolve(byFileId[fileId], fileId, byFileId)

  fun remove(fileId: String) {
    byFileId.remove(fileId)?.let { byTicket.remove(it.fileTicket) }
  }

  private fun resolve(
    file: AnnouncedFile?,
    key: String,
    map: ConcurrentHashMap<String, AnnouncedFile>,
  ): AnnouncedFile? {
    if (file == null) return null
    if (file.expiredAt > 0 && file.expiredAt < System.currentTimeMillis()) {
      byTicket.remove(file.fileTicket)
      byFileId.remove(file.fileId)
      return null
    }
    val path = File(file.localPath)
    if (!path.exists() || !path.canRead() || path.length() != file.fileSize) {
      byTicket.remove(file.fileTicket)
      byFileId.remove(file.fileId)
      return null
    }
    return file
  }

  fun clear() {
    byTicket.clear()
    byFileId.clear()
  }
}
