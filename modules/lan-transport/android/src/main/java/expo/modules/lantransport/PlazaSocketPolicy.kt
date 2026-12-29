package expo.modules.lantransport

/** A multicast socket belongs to one Wi-Fi network lifetime. */
internal object PlazaSocketPolicy {
  fun canReuse(open: Boolean, boundNetwork: Long?, currentNetwork: Long?): Boolean =
    open && boundNetwork != null && currentNetwork != null && boundNetwork == currentNetwork
}
