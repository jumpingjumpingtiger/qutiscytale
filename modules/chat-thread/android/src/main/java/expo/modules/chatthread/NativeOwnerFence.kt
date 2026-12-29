package expo.modules.chatthread

/** Pins a native mutation to the identity that initiated the UI action. */
internal object NativeOwnerFence {
  fun requireExpectedOwner(expectedOwnerId: String?, actualOwnerId: String) {
    require(expectedOwnerId.isNullOrBlank() || expectedOwnerId.trim() == actualOwnerId.trim()) {
      "Active identity changed before sharing"
    }
  }
}
