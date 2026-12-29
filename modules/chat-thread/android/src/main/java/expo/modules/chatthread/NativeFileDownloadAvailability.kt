package expo.modules.chatthread

internal object NativeFileDownloadAvailability {
  fun shouldShowDownload(mine: Boolean, status: String, endpointPinned: Boolean, senderOnline: Boolean): Boolean =
    !mine && status != "completed" && (endpointPinned || senderOnline)
}
