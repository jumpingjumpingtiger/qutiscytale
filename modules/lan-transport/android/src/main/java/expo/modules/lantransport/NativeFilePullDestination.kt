package expo.modules.lantransport

import java.io.File

/** Resolves app-private file-pull destinations without involving Expo FileSystem. */
internal object NativeFilePullDestination {
  fun resolve(filesDirectory: File, fileId: String, suggestedName: String?): File {
    require(fileId.matches(Regex("[A-Za-z0-9_-]{1,128}"))) { "Invalid file ID" }
    val safeName = suggestedName
      ?.replace(Regex("[^A-Za-z0-9._-]+"), "_")
      ?.take(80)
      ?.ifBlank { "file.bin" }
      ?: "file.bin"
    val directory = File(filesDirectory, "LanLocalChat/downloads")
    if (!directory.exists() && !directory.mkdirs()) {
      throw IllegalStateException("Could not create app-private download directory")
    }
    val canonicalDirectory = directory.canonicalFile
    val target = File(canonicalDirectory, "lan-$fileId-$safeName").canonicalFile
    require(target.parentFile == canonicalDirectory) { "Invalid file destination" }
    return target
  }
}
