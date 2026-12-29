package expo.modules.chatthread

import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/** Publishes complete files only. Existing destinations survive empty or interrupted reads. */
internal object NativeAttachmentCopyIO {
  data class Prepared(val bytes: Long, val hash: String)
  fun copy(input: InputStream, target: File, progress: (Long) -> Unit = {}): Prepared {
    input.use { source ->
      val temporary = File.createTempFile(".chat-copy-", ".pending", target.parentFile)
      try {
        val digest = MessageDigest.getInstance("SHA-256")
        var copied = 0L
        temporary.outputStream().use { destination ->
          val buffer = ByteArray(64 * 1024)
          while (true) {
            val count = source.read(buffer)
            if (count < 0) break
            if (count == 0) continue
            destination.write(buffer, 0, count); digest.update(buffer, 0, count); copied += count
            progress(copied)
          }
          destination.fd.sync()
        }
        check(copied > 0) { "Selected media is empty" }
        check(temporary.renameTo(target)) { "Could not publish prepared chat file" }
        return Prepared(copied, digest.digest().joinToString("") { "%02x".format(it) })
      } finally { temporary.delete() }
    }
  }
}
