package expo.modules.chatthread

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

/** Message timestamps are rendered in the viewer's current device time zone. */
internal object MessageDateLabel {
  private data class Key(val minute: Long, val today: Long, val zone: String, val offset: Int, val locale: String, val yesterday: String)
  private val cache = object : LinkedHashMap<Key, String>(128, .75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, String>?): Boolean = size > 2048
  }

  @Synchronized
  fun clear() = cache.clear()

  fun format(timestamp: Long, now: Long = System.currentTimeMillis()): String {
    val locale = Locale.forLanguageTag(NativeUiStrings.get("languageTag", Locale.getDefault().toLanguageTag()))
    return formatAt(timestamp, now, TimeZone.getDefault(), locale, NativeUiStrings.get("yesterday", "Yesterday"))
  }

  @Synchronized
  internal fun formatAt(timestamp: Long, now: Long, zone: TimeZone, locale: Locale, yesterdayLabel: String): String {
    if (timestamp <= 0L) return ""
    val today = Calendar.getInstance(zone, locale).apply {
      timeInMillis = now
      set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }
    val offset = zone.getOffset(timestamp)
    val key = Key(Math.floorDiv(timestamp, 60_000L), today.timeInMillis, zone.id, offset, locale.toLanguageTag(), yesterdayLabel)
    cache[key]?.let { return it }
    val yesterday = (today.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }.timeInMillis
    val weekStart = (today.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -6) }.timeInMillis
    fun date(pattern: String) = SimpleDateFormat(pattern, locale).apply { timeZone = zone }.format(Date(timestamp))
    val day = when {
      timestamp >= today.timeInMillis -> if (timestamp < (today.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, 1) }.timeInMillis) "" else date("yyyy-MM-dd")
      timestamp >= yesterday -> yesterdayLabel
      timestamp >= weekStart -> date("EEEE")
      else -> date("yyyy-MM-dd")
    }
    val minutes = abs(offset / 60_000)
    val zoneLabel = String.format(Locale.ROOT, "UTC%s%02d:%02d", if (offset < 0) "-" else "+", minutes / 60, minutes % 60)
    return listOf(day, date("HH:mm"), zoneLabel).filter { it.isNotEmpty() }.joinToString(" · ").also { cache[key] = it }
  }
}
