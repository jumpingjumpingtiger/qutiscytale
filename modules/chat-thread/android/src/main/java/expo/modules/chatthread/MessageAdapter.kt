package expo.modules.chatthread

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.content.res.Resources
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.animation.ValueAnimator
import android.text.SpannableString
import android.text.Spanned
import android.text.util.Linkify
import android.text.style.URLSpan
import android.content.Intent
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.ReplacementSpan
import android.util.TypedValue
import android.util.LruCache
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import org.telegram.ui.Components.MessageBackgroundDrawable
import org.telegram.ui.Components.StaticLayoutEx
import org.telegram.ui.ActionBar.TelegramBubblePath
import org.telegram.ui.recyclerview.ChatListItemAnimator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.DiffUtil
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.util.concurrent.Executors

/** Short per-open trace window; enough to capture first layout/transition without chat-log spam. */
internal object ChatRenderTrace {
  @Volatile private var startedAt = 0L
  private val binds = java.util.concurrent.atomic.AtomicInteger()
  private val mediaHits = java.util.concurrent.atomic.AtomicInteger()
  private val mediaPreviews = java.util.concurrent.atomic.AtomicInteger()
  private val mediaMisses = java.util.concurrent.atomic.AtomicInteger()
  private val main = Handler(Looper.getMainLooper())
  private var report: Runnable? = null

  fun start(reason: String = "open") {
    // Detailed per-cell logging itself can disturb frame timing. Enable it
    // explicitly with the ChatRenderTrace DEBUG log tag when measuring.
    if (!android.util.Log.isLoggable("ChatRenderTrace", android.util.Log.DEBUG)) {
      startedAt = 0L
      return
    }
    report?.let(main::removeCallbacks)
    binds.set(0); mediaHits.set(0); mediaPreviews.set(0); mediaMisses.set(0)
    startedAt = SystemClock.uptimeMillis()
    android.util.Log.i("ChatRenderTrace", "$reason-start")
    report = Runnable {
      android.util.Log.i("ChatRenderTrace", "$reason-summary binds=${binds.get()} mediaHits=${mediaHits.get()} mediaPreviews=${mediaPreviews.get()} mediaMisses=${mediaMisses.get()}")
      startedAt = 0L
    }.also { main.postDelayed(it, 5_000L) }
  }

  fun bound() { if (startedAt > 0) binds.incrementAndGet() }
  fun mediaBound(hit: Boolean, preview: Boolean) {
    if (startedAt == 0L) return
    if (hit) mediaHits.incrementAndGet() else if (preview) mediaPreviews.incrementAndGet() else mediaMisses.incrementAndGet()
  }

  fun log(message: String) {
    if (startedAt == 0L) return
    val elapsed = SystemClock.uptimeMillis() - startedAt
    if (elapsed in 0..5_000) {
      android.util.Log.i("ChatRenderTrace", "t=${elapsed}ms $message")
    }
  }

  inline fun detail(message: () -> String) {
    if (startedAt > 0 && SystemClock.uptimeMillis() - startedAt in 0..5_000) log(message())
  }

  fun durationUs(startedAtNanos: Long): Long =
    (SystemClock.elapsedRealtimeNanos() - startedAtNanos).coerceAtLeast(0L) / 1_000L
}

/** Keeps the native group receipt footer's geometry stable as its count changes. */
private class StableReceiptCountSpan(private val value: String) : ReplacementSpan() {
  private fun slotWidth(paint: Paint): Int =
    kotlin.math.ceil((('0'..'9').maxOf { paint.measureText(it.toString()) } * 2 +
      paint.measureText("+")).toDouble()).toInt()

  override fun getSize(
    paint: Paint,
    text: CharSequence,
    start: Int,
    end: Int,
    fm: Paint.FontMetricsInt?,
  ): Int {
    fm?.let {
      val metrics = paint.fontMetricsInt
      it.top = metrics.top
      it.ascent = metrics.ascent
      it.descent = metrics.descent
      it.bottom = metrics.bottom
      it.leading = metrics.leading
    }
    return maxOf(slotWidth(paint), kotlin.math.ceil(paint.measureText(value).toDouble()).toInt())
  }

  override fun draw(
    canvas: Canvas,
    text: CharSequence,
    start: Int,
    end: Int,
    x: Float,
    top: Int,
    y: Int,
    bottom: Int,
    paint: Paint,
  ) {
    val width = getSize(paint, text, start, end, null)
    canvas.drawText(value, x + width - paint.measureText(value), y.toFloat(), paint)
  }
}

/** Reserves the widest delivery label so Delivering → Delivered never shifts its footer. */
private class StableDeliveryStateSpan(private val value: String) : ReplacementSpan() {
  private fun slotWidth(paint: Paint): Int =
    listOf("Delivering", "Delivered", "Sent", "Failed")
      .maxOf { kotlin.math.ceil(paint.measureText(it).toDouble()).toInt() }

  override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
    fm?.let {
      val metrics = paint.fontMetricsInt
      it.top = metrics.top
      it.ascent = metrics.ascent
      it.descent = metrics.descent
      it.bottom = metrics.bottom
      it.leading = metrics.leading
    }
    return maxOf(slotWidth(paint), kotlin.math.ceil(paint.measureText(value).toDouble()).toInt())
  }

  override fun draw(canvas: Canvas, text: CharSequence, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) {
    val width = getSize(paint, text, start, end, null)
    canvas.drawText(value, x + width - paint.measureText(value), y.toFloat(), paint)
  }
}

private fun stableMetaText(value: String): CharSequence {
  val result = SpannableString(value)
  value.forEachIndexed { index, char ->
    ChatMessageMetadata.iconSpan(char)?.let {
      result.setSpan(it, index, index + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
  }
  val people = value.lastIndexOf(ChatMessageMetadata.PEOPLE_MARKER)
  if (people >= 0) {
    var start = people + 1
      while (start < value.length && (value[start].isWhitespace() || value[start] == '\u2009')) start++
    var end = start
    while (end < value.length && value[end].isDigit()) end++
    if (end > start) {
      if (end < value.length && value[end] == '+') end++
      result.setSpan(StableReceiptCountSpan(value.substring(start, end)), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
  }
  val prefix = "Received "
  val prefixStart = value.lastIndexOf(prefix)
  if (prefixStart >= 0) {
    val start = prefixStart + prefix.length
    var end = start
    while (end < value.length && value[end].isDigit()) end++
    if (end > start) {
      result.setSpan(StableReceiptCountSpan(value.substring(start, end)), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
  }

  Regex("(?<![A-Za-z])(Delivering|Delivered|Sent|Failed)(?![A-Za-z])").findAll(value).forEach { match ->
    result.setSpan(StableDeliveryStateSpan(match.value), match.range.first, match.range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
  }
  return result
}

internal fun messageMeta(message: ChatThreadMessage): String {
  return ChatMessageMetadata.label(message)
}

private val queuedBubbleGray = android.graphics.Color.rgb(153, 153, 153)
private val queuedBubbleInk = android.graphics.Color.rgb(23, 23, 23)

private fun outgoingBubbleColor(colors: ThreadColors, queued: Boolean): Int = when {
  queued -> queuedBubbleGray
  else -> colors.bubbleMine
}

private fun outgoingTextColor(colors: ThreadColors, queued: Boolean) =
  if (queued) queuedBubbleInk else colors.bubbleMineText

private fun ChatThreadMessage.isQueued() = mine && status?.contains("queued", ignoreCase = true) == true

/** Shared Telegram layout policy for message bodies, quotes and media captions. */
private fun chatStaticLayout(value: CharSequence, paint: TextPaint, width: Int, spacing: Float): StaticLayout {
  val safeWidth = width.coerceAtLeast(1)
  return StaticLayoutEx.createStaticLayout(value, paint, safeWidth,
    android.text.Layout.Alignment.ALIGN_NORMAL, 1f, spacing, false, null, safeWidth, Int.MAX_VALUE)
    ?: StaticLayout.Builder.obtain(value, 0, value.length, paint, safeWidth)
      .setIncludePad(false).setLineSpacing(spacing, 1f).build()
}

private fun linkedChatText(value: String): CharSequence =
  if (value.contains('.') || value.contains('@')) {
    SpannableString(value).also { Linkify.addLinks(it, Linkify.WEB_URLS or Linkify.EMAIL_ADDRESSES) }
  } else value

private fun firstLocalLink(value: CharSequence): LocalLinkPreview? {
  val spans = value as? Spanned ?: return null
  return spans.getSpans(0, spans.length, URLSpan::class.java)
    .sortedBy { spans.getSpanStart(it) }
    .firstNotNullOfOrNull { LocalLinkPreview.fromUrl(it.url) }
}

private fun layoutUrlAt(layout: StaticLayout, x: Float, y: Float): String? {
  val text = layout.text as? Spanned ?: return null
  if (y < 0 || y >= layout.height || text.isEmpty()) return null
  val line = layout.getLineForVertical(y.toInt())
  if (x < layout.getLineLeft(line) || x > layout.getLineRight(line)) return null
  val offset = layout.getOffsetForHorizontal(line, x).coerceIn(0, text.length - 1)
  return text.getSpans(offset, offset + 1, URLSpan::class.java).firstOrNull()?.url
}

private fun openChatUrl(context: Context, url: String) {
  val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return
  val action = when (uri.scheme?.lowercase()) {
    "http", "https" -> Intent.ACTION_VIEW
    "mailto" -> Intent.ACTION_SENDTO
    else -> return
  }
  runCatching { context.startActivity(Intent(action, uri)) }
}

private fun drawChangedLayout(canvas: Canvas, change: MessageCellChange, next: StaticLayout) {
  val old = change.text
  if (old == null || old === next || old.text.toString() == next.text.toString()) {
    next.draw(canvas)
    return
  }
  val previousAlpha = old.paint.alpha
  old.paint.alpha = (previousAlpha * (1f - change.fraction)).toInt()
  old.draw(canvas)
  old.paint.alpha = previousAlpha
  val targetAlpha = next.paint.alpha
  next.paint.alpha = (targetAlpha * change.fraction).toInt()
  next.draw(canvas)
  next.paint.alpha = targetAlpha
}

/** Cache footer shaping per cell. Queued indicators can redraw every frame. */
internal class StableMetaRenderer {
  private var value = ""
  private var size = -1f
  private var scale = -1f
  private var typeface: android.graphics.Typeface? = null
  private var flags = 0
  private var text: Spanned = SpannableString("")
  private var spans = emptyList<ReplacementSpan>()
  private var measuredWidth = 0

  private fun prepare(next: String, paint: TextPaint) {
    if (value == next && size == paint.textSize && scale == paint.textScaleX &&
      typeface == paint.typeface && flags == paint.flags) return
    value = next
    size = paint.textSize
    scale = paint.textScaleX
    typeface = paint.typeface
    flags = paint.flags
    text = stableMetaText(next) as Spanned
    spans = text.getSpans(0, text.length, ReplacementSpan::class.java).sortedBy { text.getSpanStart(it) }
    var width = 0f
    var cursor = 0
    for (span in spans) {
      val start = text.getSpanStart(span)
      val end = text.getSpanEnd(span)
      if (start < cursor || end <= start) continue
      width += paint.measureText(next, cursor, start) + span.getSize(paint, text, start, end, null)
      cursor = end
    }
    width += paint.measureText(next, cursor, next.length)
    measuredWidth = kotlin.math.ceil(width.toDouble()).toInt().coerceAtLeast(1)
  }

  fun width(value: String, paint: TextPaint): Int {
    prepare(value, paint)
    return measuredWidth
  }

  fun draw(canvas: Canvas, value: String, paint: TextPaint, x: Float, baseline: Float) {
    prepare(value, paint)
    var drawX = x
    var cursor = 0
    for (span in spans) {
      val start = text.getSpanStart(span)
      val end = text.getSpanEnd(span)
      if (start < cursor || end <= start) continue
      if (start > cursor) {
        canvas.drawText(value, cursor, start, drawX, baseline, paint)
        drawX += paint.measureText(value, cursor, start)
      }
      val spanWidth = span.getSize(paint, text, start, end, null)
      span.draw(canvas, text, start, end, drawX, 0, baseline.toInt(), 0, paint)
      drawX += spanWidth
      cursor = end
    }
    if (cursor < value.length) canvas.drawText(value, cursor, value.length, drawX, baseline, paint)
  }
}

internal data class AvatarTap(val identityId: String, val messageId: String, val avatarId: Int, val rect: RectF)

private fun avatarTap(view: View, rect: RectF, message: ChatThreadMessage): AvatarTap {
  val location = IntArray(2)
  view.getLocationOnScreen(location)
  return AvatarTap(message.senderIdentityId.orEmpty(), message.id, message.avatarId,
    RectF(rect.left + location[0], rect.top + location[1], rect.right + location[0], rect.bottom + location[1]))
}

internal class MessageAdapter(
  private val colors: ThreadColors,
  private val onLongPress: (
    id: String,
    action: String,
    x: Float,
    y: Float,
    width: Float,
    height: Float,
  ) -> Unit,
  private val onImagePress: (
    id: String,
    uri: String,
    x: Float,
    y: Float,
    width: Float,
    height: Float,
  ) -> Unit = { _, _, _, _, _, _ -> },
  private val onFilePress: (id: String, uri: String, mime: String?, fileName: String?, isVideo: Boolean) -> Unit =
    { _, _, _, _, _ -> },
  private val onAvatarPress: (AvatarTap) -> Unit = { _ -> },
  private val onQuotePress: (targetId: String) -> Unit = { _ -> },
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
  private val items = ArrayList<ChatThreadMessage>()
  private val diffMain = Handler(Looper.getMainLooper())
  @Volatile private var diffGeneration = 0L
  // Hold media swaps for the whole adapter during page navigation, including
  // holders created/rebound after the transition starts. Freezing only the
  // currently attached cells leaves newly bound image rows free to invalidate
  // the moving chat surface mid-frame.
  private val updates = ChatTransitionUpdates<NativeChatChanges.FileProgress>()
  val visualTransitionInProgress get() = updates.frozen
  var groupMode: Boolean = false
  private var highlightedId: String? = null
  private var highlightUntil = 0L

  fun setVisualTransitionInProgress(inProgress: Boolean, pending: List<ChatThreadMessage>? = null) {
    if (inProgress) updates.freeze()
    else {
      if (pending != null && updates.frozen) diffGeneration++
      updates.thaw(pending != null, { progress ->
        pending?.forEach { updateProgress(it, progress, preserveNewer = true) }
        updateFileProgress(progress)
      }, ::refreshColors)
    }
  }

  fun discardSessionUpdates() {
    finishAlbumLayout()
    diffGeneration++
    updates.reset()
  }

  override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
    super.onViewAttachedToWindow(holder)
    // RecyclerView may reattach a cached cell without another bind.
    (holder as? CanvasMediaHolder)?.setVisualTransitionInProgress(visualTransitionInProgress)
    (holder as? AlbumHolder)?.row?.setTransitioning(visualTransitionInProgress)
  }

  fun visibleMediaReady(recycler: RecyclerView): Boolean {
    for (index in 0 until recycler.childCount) {
      val child = recycler.getChildAt(index)
      if (child.bottom <= recycler.paddingTop || child.top >= recycler.height - recycler.paddingBottom) continue
      if (child is CanvasMediaMessageCell && !child.hasOpeningFrame()) return false
      if (child is VerticalAlbumView && !child.hasOpeningFrames(
          recycler.paddingTop - child.top, recycler.height - recycler.paddingBottom - child.top)) return false
    }
    return true
  }

  fun highlightMessage(id: String, recycler: RecyclerView) {
    highlightedId = id
    highlightUntil = SystemClock.uptimeMillis() + 1000L
    fun refreshVisible() {
      for (i in 0 until recycler.childCount) {
        val holder = recycler.getChildViewHolder(recycler.getChildAt(i))
        val position = holder.bindingAdapterPosition
        items.getOrNull(position)?.let { applyHighlight(holder.itemView, it) }
      }
    }
    refreshVisible()
    recycler.post { refreshVisible() }
    recycler.postDelayed({ refreshVisible() }, 1050L)
  }

  private fun applyHighlight(view: View, message: ChatThreadMessage) {
    if (view is VerticalAlbumView) {
      message.albumMembers?.forEach { member -> view.tile(member.id)?.let { applyHighlight(it, member) } }
      return
    }
    val active = SystemClock.uptimeMillis() < highlightUntil &&
      (message.id == highlightedId || message.sourceMessageId == highlightedId)
    val highlight = view.background as? MessageBackgroundDrawable
    if (active) {
      val drawable = highlight ?: MessageBackgroundDrawable(view).also {
        view.background = it
        it.setBounds(0, 0, view.width, view.height)
      }
      drawable.setColor(ColorUtils.withAlpha(colors.text, .09f))
      drawable.setSelected(true, ChatMotion.animationsEnabled())
      view.invalidate()
    } else if (highlight != null) {
      highlight.setSelected(false, false)
      view.background = null
    }
  }

  init {
    // RecyclerView can now keep the same holder / measured geometry when a
    // pending row becomes sent or a page is prepended. This is the foundation
    // for a Telegram-style cell renderer: identity belongs to the message, not
    // to its current adapter position.
    setHasStableIds(true)
  }

  /** Lookup the currently-bound message by id (menu preview / save action). */
  fun messageForId(id: String): ChatThreadMessage? {
    val row = items.firstOrNull { it.containsMessageId(id) } ?: return null
    return row.albumMembers?.firstOrNull { it.containsMessageId(id) } ?: row
  }

  /** Composer reply-strip preview text (file name / body) for a message id. */
  fun previewForId(id: String): String? {
    val m = messageForId(id) ?: return null
    val raw =
      when {
        !m.imageUri.isNullOrBlank() || m.mediaKind == "image" -> "Photo"
        m.kind == "file" -> m.fileName ?: "File"
        else -> m.text
      }.replace(Regex("\\s+"), " ").trim()
    val body = if (raw.length > 80) raw.take(80).trimEnd() + "…" else raw
    // Own messages: preview only (no nickname). Others: "{nickname}: {preview}".
    if (m.mine) return body.ifEmpty { "Message" }
    val label = (m.sender ?: m.avatarLabel ?: "Peer").trim().ifEmpty { "Peer" }
    return if (body.isEmpty()) label else "$label: $body"
  }

  fun submit(
    nextRaw: List<ChatThreadMessage>,
    allowAsyncDiff: Boolean,
    whenViewportStable: (() -> Unit) -> Unit,
    onCommitted: () -> Unit,
  ) {
    val generation = ++diffGeneration
    // Stable-id adapters require unique ids. A transient optimistic/persisted
    // reconciliation race must never be allowed to corrupt RecyclerView's
    // attached/scrap bookkeeping; keep the newest occurrence at the boundary.
    val next = MessageAdapterUpdatePolicy.uniqueNewest(nextRaw) { it.id }
    if (next.size != nextRaw.size) {
      android.util.Log.w("MessageAdapter", "duplicate message ids=${nextRaw.size - next.size}; keeping newest")
    }
    val oldIds = items.map { it.id }
    val newIds = next.map { it.id }
    ChatRenderTrace.log(
      "submit old=${oldIds.size} new=${newIds.size} " +
        "first=${newIds.firstOrNull()?.take(8)} last=${newIds.lastOrNull()?.take(8)}",
    )
    // Session replacement must commit before the host positions its opening
    // anchor. No diff is necessary when either side is empty.
    if (oldIds.isEmpty() || newIds.isEmpty()) {
      val oldCount = items.size
      items.clear()
      items.addAll(next)
      if (oldCount > 0) notifyItemRangeRemoved(0, oldCount)
      if (next.isNotEmpty()) notifyItemRangeInserted(0, next.size)
      onCommitted()
      return
    }

    // Fast path for the common same-order prop push (status, media URI, or
    // metadata update). Avoid DiffUtil's whole-list comparison on every push.
    if (oldIds == newIds) {
      val changed = next.indices.filter { !sameBubble(items[it], next[it]) }
      items.clear()
      items.addAll(next)
      for (position in changed) {
        val old = oldIds[position]
        ChatRenderTrace.log("rebind id=${old.take(8)} kind=${next[position].kind}")
        notifyItemChanged(position)
      }
      onCommitted()
      return
    }

    // Sending and history paging are the common structural updates. Avoid a
    // synchronous DiffUtil pass over the entire conversation when the old
    // sequence is an unchanged prefix or suffix. Neighbor grouping and ACK
    // changes still receive their own notifications.
    val insertion = MessageAdapterUpdatePolicy.insertion(oldIds, newIds)
    if (insertion != MessageAdapterUpdatePolicy.Insertion.NONE) {
      val count = next.size - items.size
      val offset = if (insertion == MessageAdapterUpdatePolicy.Insertion.PREPEND) count else 0
      val changed = items.indices.filter { !sameBubble(items[it], next[it + offset]) }
      items.clear()
      items.addAll(next)
      notifyItemRangeInserted(MessageAdapterUpdatePolicy.insertionStart(insertion, oldIds.size), count)
      var start = 0
      while (start < changed.size) {
        var end = start + 1
        while (end < changed.size && changed[end] == changed[end - 1] + 1) end++
        notifyItemRangeChanged(changed[start] + offset, end - start)
        start = end
      }
      onCommitted()
      return
    }

    val oldItems = items.toList()
    // Reorders/removals can be expensive. Keep the displayed list unchanged
    // until the diff is ready, and discard it if a newer submission arrives.
    val calculateAndApply = {
      DiffUtil.calculateDiff(object : DiffUtil.Callback() {
        override fun getOldListSize(): Int = oldItems.size
        override fun getNewListSize(): Int = next.size
        override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
          oldItems[oldItemPosition].id == next[newItemPosition].id
        override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
          sameBubble(oldItems[oldItemPosition], next[newItemPosition])
      }, false)
    }
    val applyDiff: (DiffUtil.DiffResult) -> Unit = { diff ->
      if (generation == diffGeneration) {
        items.clear()
        items.addAll(next)
        diff.dispatchUpdatesTo(this)
        onCommitted()
        ChatRenderTrace.log("adapter-diff old=${oldIds.size} new=${newIds.size}")
      }
    }
    if (!allowAsyncDiff) {
      applyDiff(calculateAndApply())
      return
    }
    diffExecutor.execute {
      if (generation != diffGeneration) return@execute
      val diff = calculateAndApply()
      diffMain.post {
        if (generation == diffGeneration) updates.submitDiff { whenViewportStable { applyDiff(diff) } }
      }
    }
  }

  private companion object {
    val diffExecutor = Executors.newSingleThreadExecutor { task -> Thread(task, "ChatMessageDiff") }
  }

  fun refreshColors() {
    if (updates.deferColors()) return
    // Theme changes affect row paint, but are not a data-set replacement.
    // Range updates preserve RecyclerView's current anchor and holders.
    if (itemCount > 0) notifyItemRangeChanged(0, itemCount, COLOR_REFRESH_PAYLOAD)
  }

  private fun updateProgress(
    message: ChatThreadMessage,
    updates: Map<String, NativeChatChanges.FileProgress>,
    preserveNewer: Boolean = false
  ): Boolean {
    val progress = updates[message.mediaFileId ?: return false] ?: return false
    if (message.fileProgress == null || progress.total <= 0L) return false
    val percent = ((progress.bytes.coerceIn(0L, progress.total) * 100.0) / progress.total).toInt()
    val value = percent / 100.0
    if (message.fileProgress == value || (preserveNewer && (message.fileProgress ?: 0.0) > value)) return false
    message.fileProgress = value
    val label = if (message.fileSubtitle?.startsWith("Preparing") == true) "Preparing" else "Downloading"
    message.fileSubtitle = "$label · $percent%"
    return true
  }

  /** Progress updates do not change message identity, geometry or media pixels. */
  fun updateFileProgress(updates: Map<String, NativeChatChanges.FileProgress>) {
    if (this.updates.deferProgress(updates)) return
    items.forEachIndexed { position, row ->
      var changed = updateProgress(row, updates)
      row.albumMembers?.forEach { if (updateProgress(it, updates)) changed = true }
      if (changed) notifyItemChanged(position, PROGRESS_PAYLOAD)
    }
  }

  override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
    if (payloads.isNotEmpty() && payloads.all { it == PROGRESS_PAYLOAD }) {
      val row = items[position]
      val view = holder.itemView
      if (view is CanvasMediaMessageCell && view.refreshProgress(row)) return
      if (view is VerticalAlbumView && row.albumMembers?.all { view.tile(it.id)?.refreshProgress(it) == true } == true) return
    }
    onBindViewHolder(holder, position)
  }

  private val tileOrigins = mutableMapOf<String, RectF>()
  private var albumAnimator: ChatListItemAnimator? = null

  fun finishAlbumLayout() {
    tileOrigins.clear()
    albumAnimator = null
  }

  fun captureVisibleChanges(list: RecyclerView, animator: ChatListItemAnimator) {
    finishAlbumLayout()
    albumAnimator = animator
    for (index in 0 until list.childCount) {
      val view = list.getChildAt(index)
      when (view) {
        is VerticalAlbumView -> view.collectTiles(tileOrigins)
        is CanvasMediaMessageCell -> view.displayedMessage()?.takeIf { it.mediaAlbum != null }?.let {
          tileOrigins[it.id] = view.mediaBounds().apply { offset(view.x, view.y) }
        }
      }
      val position = list.getChildAdapterPosition(view)
      val next = items.getOrNull(position) ?: continue
      val previous = when (view) {
        is CanvasTextMessageCell -> view.displayedMessage()
        is CanvasMediaMessageCell -> view.displayedMessage()
        else -> null
      } ?: continue
      // Receipt/status changes repaint the fixed footer without animating the
      // entire bubble or moving surrounding rows.
      if (previous.id == next.id && previous.kind == next.kind && !sameBubble(previous, next, ignoreStatus = true)) {
        animator.captureChange(view)
      }
    }
  }

  fun reshapesTail(next: ChatThreadMessage?) = TelegramMessageBatchMotion.reshapesTail(items.lastOrNull(), next)

  fun liveTailIds(next: List<ChatThreadMessage>): Set<String> =
    MessageAdapterUpdatePolicy.liveTailIds(
      items.map { it.id }, next, id = { it.id },
      animate = { TelegramMessageBatchMotion.includes(it.kind) },
      eligible = { true },
    )

  /** Adapter position of a message id (unread separator / anchor) or -1. */
  fun indexOfId(id: String): Int = items.indexOfFirst { it.containsMessageId(id) }
  fun indexOfMessageId(id: String): Int = items.indexOfFirst { it.containsMessageId(id) }

  /** `id` can be a retained optimistic UI key; quotes use persisted message ids. */
  fun indexOfSourceMessageId(id: String): Int =
    org.telegram.ui.ChatPosition.index(items, id)

  override fun getItemCount(): Int = items.size

  override fun getItemId(position: Int): Long = stableId(items[position].id)

  override fun getItemViewType(position: Int): Int {
    return when (items[position].kind) {
      "system", "unread" -> 1
      "placeholder" -> 2
      "text" -> 3
      "album" -> 5
      else -> 4
    }
  }

  override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
    return when (viewType) {
      1 -> SystemHolder(SystemRowView(parent.context))
      2 -> PlaceholderHolder(PlaceholderRowView(parent.context))
      3 -> CanvasTextHolder(CanvasTextMessageCell(parent.context))
      4 -> CanvasMediaHolder(CanvasMediaMessageCell(parent.context))
      5 -> AlbumHolder(VerticalAlbumView(parent.context))
      else -> BubbleHolder(BubbleRowView(parent.context))
    }
  }

  override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
    (holder.itemView as? ChatListItemAnimator.Cell)?.changeProgress(1f)
    holder.itemView.translationY = 0f
    super.onViewRecycled(holder)
  }

  override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
    ChatRenderTrace.bound()
    val bindStartedAt = SystemClock.elapsedRealtimeNanos()
    val message = items[position]
    ChatRenderTrace.log(
      "bind pos=$position id=${message.id.take(8)} type=${message.kind} " +
        "status=${message.status?.take(40)} holder=${holder.javaClass.simpleName}",
    )
    holder.itemView.tag = message.mine
    applyHighlight(holder.itemView, message)
    (holder as? CanvasMediaHolder)?.setVisualTransitionInProgress(visualTransitionInProgress)
    (holder as? AlbumHolder)?.row?.setTransitioning(visualTransitionInProgress)
    when (holder) {
      is BubbleHolder ->
        holder.bind(
          message,
          colors,
          onLongPress,
          onImagePress,
          onFilePress,
          onAvatarPress,
          onQuotePress,
          groupMode,
        )
      is CanvasTextHolder ->
        holder.bind(
          message,
          colors,
          groupMode,
          onLongPress,
          onAvatarPress,
          onQuotePress,
        )
      is CanvasMediaHolder ->
        holder.bind(
          message,
          colors,
          groupMode,
          onLongPress,
          onImagePress,
          onFilePress,
          onAvatarPress,
          onQuotePress,
        )
      is AlbumHolder -> {
        val animateTiles = holder.row.hasDifferentTiles(message)
        holder.row.bind(message, colors, groupMode, onLongPress, onImagePress, onFilePress, onAvatarPress, onQuotePress)
        if (animateTiles) albumAnimator?.let { holder.row.stageTiles(tileOrigins, it) }
        applyHighlight(holder.row, message)
      }
      is SystemHolder -> holder.bind(message, colors)
      is PlaceholderHolder -> holder.bind(message, colors)
    }
    ChatRenderTrace.log(
      "bind-finished pos=$position id=${message.id.take(8)} holder=${holder.javaClass.simpleName} " +
        "durationUs=${ChatRenderTrace.durationUs(bindStartedAt)}",
    )
  }

  class BubbleHolder(private val row: BubbleRowView) : RecyclerView.ViewHolder(row) {
    fun bind(
      message: ChatThreadMessage,
      colors: ThreadColors,
      onLongPress: (
        id: String,
        action: String,
        x: Float,
        y: Float,
        width: Float,
        height: Float,
      ) -> Unit,
      onImagePress: (String, String, Float, Float, Float, Float) -> Unit,
      onFilePress: (id: String, uri: String, mime: String?, fileName: String?, isVideo: Boolean) -> Unit,
      onAvatarPress: (AvatarTap) -> Unit,
      onQuotePress: (targetId: String) -> Unit,
      groupMode: Boolean,
    ) {
      row.bind(message, colors, groupMode, onImagePress, onFilePress, onAvatarPress, onQuotePress)
      row.isLongClickable = true
      row.isHapticFeedbackEnabled = false
      row.setOnLongClickListener {
        val target = row.bubbleAnchor()
        val loc = IntArray(2)
        target.getLocationOnScreen(loc)
        val x = loc[0].toFloat()
        val y = loc[1].toFloat()
        val w = target.width.toFloat().coerceAtLeast(1f)
        val h = target.height.toFloat().coerceAtLeast(1f)
        // Native ChatThreadView shows PopupWindow action card; concrete actions
        // (reply/copy/…) are forwarded to JS after the user taps an icon.
        onLongPress(message.id, "open", x, y, w, h)
        true
      }
    }
  }

  class CanvasTextHolder(private val row: CanvasTextMessageCell) : RecyclerView.ViewHolder(row) {
    fun bind(
      message: ChatThreadMessage,
      colors: ThreadColors,
      groupMode: Boolean,
      onLongPress: (String, String, Float, Float, Float, Float) -> Unit,
      onAvatarPress: (AvatarTap) -> Unit,
      onQuotePress: (String) -> Unit,
    ) {
      row.bind(message, colors, groupMode, onAvatarPress, onQuotePress)
      row.isLongClickable = true
      row.isHapticFeedbackEnabled = false
      row.setOnLongClickListener {
        val loc = IntArray(2)
        row.getLocationOnScreen(loc)
        val bubble = row.bubbleBounds()
        onLongPress(
          message.id,
          "open",
          loc[0] + bubble.left,
          loc[1] + bubble.top,
          bubble.width().toFloat().coerceAtLeast(1f),
          bubble.height().toFloat().coerceAtLeast(1f),
        )
        true
      }
    }
  }

  class CanvasMediaHolder(private val row: CanvasMediaMessageCell) : RecyclerView.ViewHolder(row) {
    fun setVisualTransitionInProgress(inProgress: Boolean) = row.setVisualTransitionInProgress(inProgress)

    fun bind(
      message: ChatThreadMessage,
      colors: ThreadColors,
      groupMode: Boolean,
      onLongPress: (String, String, Float, Float, Float, Float) -> Unit,
      onImagePress: (String, String, Float, Float, Float, Float) -> Unit,
      onFilePress: (String, String, String?, String?, Boolean) -> Unit,
      onAvatarPress: (AvatarTap) -> Unit,
      onQuotePress: (String) -> Unit,
    ) {
      row.bind(message, colors, groupMode, onImagePress, onFilePress, onAvatarPress, onQuotePress)
      row.isLongClickable = true
      row.isHapticFeedbackEnabled = false
      row.setOnLongClickListener {
        val loc = IntArray(2)
        row.getLocationOnScreen(loc)
        val bubble = row.bubbleBounds()
        onLongPress(message.id, "open", loc[0] + bubble.left, loc[1] + bubble.top,
          bubble.width().coerceAtLeast(1f), bubble.height().coerceAtLeast(1f))
        true
      }
    }
  }

  class AlbumHolder(val row: VerticalAlbumView) : RecyclerView.ViewHolder(row)

  class SystemHolder(private val row: SystemRowView) : RecyclerView.ViewHolder(row) {
    fun bind(message: ChatThreadMessage, colors: ThreadColors) {
      row.bind(message, colors)
    }
  }

  class PlaceholderHolder(private val row: PlaceholderRowView) : RecyclerView.ViewHolder(row) {
    fun bind(message: ChatThreadMessage, colors: ThreadColors) {
      row.bind(message, colors)
    }
  }
}

/** 64-bit FNV-1a avoids String.hashCode collisions in a long-running thread. */
internal fun stableId(value: String): Long {
  var hash = -0x340d631b8c46753bL
  for (ch in value) {
    hash = hash xor ch.code.toLong()
    hash *= 0x100000001b3L
  }
  return hash
}

/** Keep dense chat typography usable while still honoring moderate accessibility scaling. */
internal fun chatTextPx(resources: Resources, valueSp: Float): Float =
  valueSp * resources.displayMetrics.density * resources.configuration.fontScale.coerceAtMost(1.10f)

private fun sameBubble(a: ChatThreadMessage, b: ChatThreadMessage, ignoreStatus: Boolean = false): Boolean {
  val aMembers = a.albumMembers
  val bMembers = b.albumMembers
  if (aMembers != null || bMembers != null) {
    if (aMembers == null || bMembers == null || a.verticalAlbum != b.verticalAlbum ||
      aMembers.size != bMembers.size || aMembers.indices.any { !sameBubble(aMembers[it], bMembers[it], ignoreStatus) }) return false
  }
  return a.id == b.id &&
    a.sourceMessageId == b.sourceMessageId &&
    a.text == b.text &&
    a.mine == b.mine &&
    a.kind == b.kind &&
    a.sender == b.sender &&
    a.senderIdentityId == b.senderIdentityId &&
    a.time == b.time &&
    (ignoreStatus || a.status == b.status) &&
    a.quoteSender == b.quoteSender &&
    a.quotePreview == b.quotePreview &&
    a.quoteTime == b.quoteTime &&
    a.quoteMessageId == b.quoteMessageId &&
    a.senderHeaderVisible == b.senderHeaderVisible &&
    a.messageMetaVisible == b.messageMetaVisible &&
    a.continuesPreviousSenderRun == b.continuesPreviousSenderRun &&
    a.continuesNextSenderRun == b.continuesNextSenderRun &&
    a.fileName == b.fileName &&
    a.fileGlyph == b.fileGlyph &&
    a.showAvatar == b.showAvatar &&
    a.avatarLabel == b.avatarLabel &&
    a.avatarId == b.avatarId &&
    a.imageUri == b.imageUri &&
    a.mediaFileId == b.mediaFileId &&
    a.mediaWidth == b.mediaWidth && a.mediaHeight == b.mediaHeight &&
    a.fileUri == b.fileUri &&
    a.fileMime == b.fileMime &&
    a.mediaKind == b.mediaKind &&
    a.mediaAlbum == b.mediaAlbum &&
    a.videoPosterUri == b.videoPosterUri &&
    a.fileSubtitle == b.fileSubtitle &&
    a.fileProgress == b.fileProgress
}

private const val PROGRESS_PAYLOAD = "thread-progress"
private const val COLOR_REFRESH_PAYLOAD = "thread-colors"
internal class SystemRowView(context: Context) : FrameLayout(context) {
  private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG)
  private var unread = false
  private val label = TextView(context).apply {
    setTextSize(TypedValue.COMPLEX_UNIT_PX, chatTextPx(resources, 12f))
    gravity = Gravity.CENTER
  }

  init {
    setWillNotDraw(false)
    layoutParams = RecyclerView.LayoutParams(
      ViewGroup.LayoutParams.MATCH_PARENT,
      ViewGroup.LayoutParams.WRAP_CONTENT,
    )
    setPadding(dp(16), dp(8), dp(16), dp(8))
    addView(
      label,
      LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
      ),
    )
  }

  fun bind(message: ChatThreadMessage, colors: ThreadColors) {
    label.text = message.text.ifBlank {
      if (message.kind == "unread") "Unread messages" else ""
    }
    unread = message.kind == "unread"
    label.setTextColor(if (unread) colors.tint else colors.textSecondary)
    linePaint.color = Color.argb(110, Color.red(colors.tint), Color.green(colors.tint), Color.blue(colors.tint))
    linePaint.strokeWidth = resources.displayMetrics.density
    invalidate()
  }

  override fun onDraw(canvas: Canvas) {
    super.onDraw(canvas)
    if (!unread || width == 0) return
    val center = width / 2f
    val gap = label.paint.measureText(label.text.toString()) / 2f + dp(10)
    val edge = dp(16).toFloat()
    val y = height / 2f
    if (center - gap > edge) canvas.drawLine(edge, y, center - gap, y, linePaint)
    if (center + gap < width - edge) canvas.drawLine(center + gap, y, width - edge, y, linePaint)
  }

  private fun dp(value: Int): Int =
    TypedValue.applyDimension(
      TypedValue.COMPLEX_UNIT_DIP,
      value.toFloat(),
      resources.displayMetrics,
    ).toInt()

}

/** Draws the opening placeholders without inserting synthetic messages into the list. */
internal class ChatLoadingBubblesView(context: Context) : View(context) {
  private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
  private var palette = ThreadColors()
  private var group = false

  fun bind(colors: ThreadColors, groupMode: Boolean) {
    palette = colors
    group = groupMode
    invalidate()
  }

  override fun onDraw(canvas: Canvas) {
    super.onDraw(canvas)
    val density = resources.displayMetrics.density
    fun d(value: Int) = value * density
    val widths = intArrayOf(154, 205, 112, 176, 132, 194, 145, 110)
    val heights = intArrayOf(40, 52, 38, 42, 50, 38, 44, 38)
    var bottom = height.toFloat() - d(10)
    var index = 0
    while (bottom > d(18) && index < 24) {
      val mine = index % 3 == 1
      val h = d(heights[index % heights.size])
      val top = bottom - h
      if (top < 0) break
      val inset = if (group && !mine) d(52) else d(12)
      val w = minOf(d(widths[index % widths.size]), (width - inset - d(12)).coerceAtLeast(0f))
      val left = if (mine) width - d(12) - w else inset
      paint.color = ColorUtils.withAlpha(if (mine) palette.bubbleMine else palette.bubbleTheirs, .38f)
      canvas.drawRoundRect(left, top, left + w, bottom, d(16), d(16), paint)
      if (group && !mine) {
        canvas.drawCircle(d(27), bottom - d(15), d(15), paint)
      }
      bottom = top - d(7)
      index++
    }
  }
}

/** Legacy row placeholders. */
internal class PlaceholderRowView(context: Context) : FrameLayout(context) {
  private val bubble = View(context)

  init {
    layoutParams = RecyclerView.LayoutParams(
      ViewGroup.LayoutParams.MATCH_PARENT,
      ViewGroup.LayoutParams.WRAP_CONTENT,
    )
    setPadding(dp(12), dp(6), dp(12), dp(6))
    addView(
      bubble,
      LayoutParams(dp(160), dp(42)).apply {
        gravity = Gravity.START
      },
    )
  }

  fun bind(message: ChatThreadMessage, colors: ThreadColors) {
    val mine = message.mine
    val lp = bubble.layoutParams as LayoutParams
    lp.gravity = if (mine) Gravity.END else Gravity.START
    lp.width = if (mine) dp(120) else dp(168)
    lp.height = if (mine) dp(36) else dp(48)
    bubble.layoutParams = lp
    val stub =
      ColorUtils.withAlpha(if (mine) colors.bubbleMine else colors.bubbleTheirs, 0.28f)
    bubble.background =
      GradientDrawable().apply {
        cornerRadius = dp(16).toFloat()
        setColor(stub)
      }
    alpha = 0.55f
  }

  private fun dp(value: Int): Int =
    TypedValue.applyDimension(
      TypedValue.COMPLEX_UNIT_DIP,
      value.toFloat(),
      resources.displayMetrics,
    ).toInt()

}

/**
 * The high-frequency path: a complete text message is measured and painted by
 * one View. Keeping the bubble, quote, metadata and avatar out of a nested
 * LinearLayout tree prevents a send or IME layout from remeasuring every child
 * in the visible RecyclerView viewport.
 */
internal class CanvasTextMessageCell(context: Context) : org.telegram.ui.Cells.ChatMessageCell(context) {
  override val palette get() = threadColors
  override val contentLayout get() = bodyLayout
  override val hasSender get() = showSender
  override val sendingOverlay get() = handoffOwner != null

  private var handoffOwner: Any? = null
  private var lastDrawnId: String? = null
  private var lastDrawnAt = 0L
  private val handoffPath = Path()
  private val handoffBubblePath = TelegramBubblePath(resources.displayMetrics.density)
  private val bubblePaint = Paint(Paint.ANTI_ALIAS_FLAG)
  private val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
  private val senderPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
  private val quoteTitlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
  private val quotePaint = TextPaint(Paint.ANTI_ALIAS_FLAG)

  private val quoteRect = RectF()
  private val linkRect = RectF()
  private val linkPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
  private var linkPreview: LocalLinkPreview? = null
  private var linkTitle = ""
  private var linkDetail = ""
  private var bodyLayout: StaticLayout? = null
  private var timeLineHeight = 0
  private var timeSlot = 0
  private val reservedTimeRenderer = StableMetaRenderer()
  private var baseContentWidth = 0
  private var baseHeight = 0
  private var emojiCount = 0
  private val selection = InlineMessageSelection(this)
  private var quoteLayout: StaticLayout? = null
  private var threadColors = ThreadColors()
  private var showSender = false
  private var bubbleWidth = 0
  private var bubbleHeight = 0
  private var senderHeight = 0
  private var quoteHeight = 0
  private var onAvatarPress: (AvatarTap) -> Unit = {}
  private var onQuotePress: (String) -> Unit = {}
  private var touchX = 0f
  private var touchY = 0f
  private var measureTraceId: String? = null
  private var measureTraceCount = 0
  private var drawTraceId: String? = null
  private var drawTraceCount = 0

  private var maxBubbleWidth =
    (resources.displayMetrics.widthPixels * 0.72f).toInt().coerceAtLeast(dp(120))

  init {
    setWillNotDraw(false)
    layoutParams = RecyclerView.LayoutParams(
      ViewGroup.LayoutParams.MATCH_PARENT,
      ViewGroup.LayoutParams.WRAP_CONTENT,
    )
    isClickable = true
  }

  fun bind(
    next: ChatThreadMessage,
    colors: ThreadColors,
    nextGroupMode: Boolean,
    avatarCallback: (AvatarTap) -> Unit,
    quoteCallback: (String) -> Unit,
  ) {
    val bindStartedAt = SystemClock.elapsedRealtimeNanos()
    val previous = message
    if (previous?.id != next.id || previous?.text != next.text) { selection.finish(); stopEmoji() }
    if (previous?.id != next.id) {
      handoffOwner = null
    }
    val priorMessageId = previous?.id
    val priorText = message?.text
    val priorStatus = message?.status
    message = next
    val previousMeta = metaLabel
    metaLabel = messageMeta(next)
    val oldSlot = timeSlot
    metaPaint.textSize = sp(11f)
    val geometryMeta = ChatMessageMetadata.reserved(next, nextGroupMode)
    timeSlot = if (geometryMeta.isEmpty()) 0 else reservedTimeRenderer.width(geometryMeta, metaPaint)
    if (metaLabel.isNotEmpty()) timeSlot = maxOf(timeSlot, metaRenderer.width(metaLabel, metaPaint))
    if (priorMessageId == next.id && (priorText != next.text || priorStatus != next.status)) {
      ChatRenderTrace.log(
        "text-bind-update id=${next.id.take(8)} textChanged=${priorText != next.text} " +
          "status=${priorStatus?.take(32)}->${next.status?.take(32)}",
      )
    }
    if (previous != null && previous.id == next.id && previous.text == next.text &&
      previous.mine == next.mine && previous.showAvatar == next.showAvatar &&
      previous.senderHeaderVisible == next.senderHeaderVisible &&
      previous.messageMetaVisible == next.messageMetaVisible &&
      previous.continuesPreviousSenderRun == next.continuesPreviousSenderRun &&
      previous.continuesNextSenderRun == next.continuesNextSenderRun &&
      previous.quoteSender == next.quoteSender && previous.quotePreview == next.quotePreview &&
      groupMode == nextGroupMode && threadColors == colors &&
      oldSlot == timeSlot && previousMeta.isEmpty() == metaLabel.isEmpty() && bodyLayout != null &&
      bodyPaint.textSize == sp(EmojiOnlyText.textSize(emojiCount))) {
      onAvatarPress = avatarCallback
      onQuotePress = quoteCallback
      invalidate()
      return
    }
    threadColors = colors.copy()
    groupMode = nextGroupMode
    onAvatarPress = avatarCallback
    onQuotePress = quoteCallback
    showSender = groupMode && !next.mine && next.senderHeaderVisible

    emojiCount = if (next.quoteSender.isNullOrBlank() && next.quotePreview.isNullOrBlank())
      EmojiOnlyText.count(next.text) else 0
    // Same cell, same measurements. Sender boundaries affect geometry only.
    val reuseText = bodyLayout != null && previous?.id == next.id &&
      previous.text == next.text && previous.quoteSender == next.quoteSender &&
      previous.quotePreview == next.quotePreview &&
      bodyPaint.textSize == sp(EmojiOnlyText.textSize(emojiCount)) &&
      quotePaint.textSize == sp(13f) && quoteTitlePaint.textSize == sp(12f)
    bodyPaint.textSize = sp(EmojiOnlyText.textSize(emojiCount))
    bodyPaint.color = if (next.mine) outgoingTextColor(colors, next.isQueued()) else colors.bubbleTheirsText
    bodyPaint.linkColor = if (next.mine) outgoingTextColor(colors, next.isQueued()) else colors.tint
    senderPaint.textSize = sp(12f)
    senderPaint.color = colors.sender
    senderPaint.isFakeBoldText = true
    quoteTitlePaint.textSize = sp(12f)
    quoteTitlePaint.color = if (next.mine) outgoingTextColor(colors, next.isQueued()) else colors.sender
    quoteTitlePaint.isFakeBoldText = true
    quotePaint.textSize = sp(13f)
    quotePaint.color = if (next.mine) outgoingTextColor(colors, next.isQueued()) else colors.text
    metaPaint.textSize = sp(11f)
    metaPaint.color = colors.textSecondary
    if (!reuseText) rebuildLayouts()
    measureBubble()
    requestLayout()
    invalidate()
    ChatRenderTrace.log("text-bind-finished id=${next.id.take(8)} durationUs=${ChatRenderTrace.durationUs(bindStartedAt)}")
  }

  private fun measureBubble() {
    val current = message ?: return
    metaPaint.color = threadColors.textSecondary
    insideTime = timeSlot > 0
    bubbleWidth = (maxOf(baseContentWidth, if (insideTime) timeSlot else 0) + bubblePadH * 2)
      .coerceAtMost(maxBubbleWidth)
    timeLineHeight = if (insideTime)
      maxOf(dp(20), metaPaint.fontMetricsInt.run { descent - ascent } + dp(4)) else 0
    bubbleHeight = baseHeight + timeLineHeight
    if (insideTime) metaPaint.color = messageMetadataColor(
      if (current.mine) threadColors.bubbleMine else threadColors.bubbleTheirs, bodyPaint.color)
    senderHeight = if (showSender) kotlin.math.ceil((senderPaint.fontMetrics.bottom - senderPaint.fontMetrics.top).toDouble()).toInt() + dp(4) else 0
  }

  fun bubbleBounds(): RectF = RectF(bubbleRect)

  override fun measureContent(width: Int) {
    val measureStartedAt = SystemClock.elapsedRealtimeNanos()
    val cap = minOf((width * .72f).toInt().coerceAtLeast(dp(120)), availableBodyWidth(width))
    if (cap != maxBubbleWidth) {
      maxBubbleWidth = cap
      rebuildLayouts()
      measureBubble()
    }
    rebuildGeometry(width)
    bodyLayout?.let { selection.measure(it.width, it.height) }
    val current = message
    if (current != null) {
      if (measureTraceId != current.id) {
        measureTraceId = current.id
        measureTraceCount = 0
      }
      if (measureTraceCount < 2) {
        measureTraceCount += 1
        ChatRenderTrace.log(
          "text-measure id=${current.id.take(8)} n=$measureTraceCount durationUs=${ChatRenderTrace.durationUs(measureStartedAt)}",
        )
      }
    }
  }

  override fun drawContent(canvas: Canvas, current: ChatThreadMessage, box: RectF, changing: Boolean) {
    val drawStartedAt = SystemClock.elapsedRealtimeNanos()
    if (handoffOwner == null) {
      lastDrawnId = current.id
      lastDrawnAt = SystemClock.uptimeMillis()
    }
    var tracedDraw = 0
    if (drawTraceId != current.id) {
      drawTraceId = current.id
      drawTraceCount = 0
    }
    if (drawTraceCount < 2) {
      drawTraceCount++
      tracedDraw = drawTraceCount
      ChatRenderTrace.log(
        "text-draw id=${current.id.take(8)} n=$drawTraceCount size=${width}x${height} " +
          "alpha=${alpha} tx=${translationX} status=${current.status?.take(32)}",
      )
    }
    if (handoffOwner == null && emojiCount == 0) {
      val bubbleSave = canvas.save()
      val restColor = if (current.mine) outgoingBubbleColor(threadColors, current.isQueued()) else threadColors.bubbleTheirs
      bubblePaint.color = if (changing && current.mine) androidx.core.graphics.ColorUtils.blendARGB(
        outgoingBubbleColor(threadColors, change.queued), restColor, change.fraction) else restColor
      canvas.drawPath(drawnPath, bubblePaint)
      canvas.restoreToCount(bubbleSave)
    }

    if (handoffOwner == null) {
      val contentSave = canvas.save()
      var y = bubbleRect.top + bubblePadV
      canvas.translate(box.left - bubbleRect.left, box.top - bubbleRect.top)
      drawSender(canvas, current, bubbleRect, if (changing && !change.sender) change.fraction else 1f)
      drawMessageExtras(canvas, current)
      if (quoteHeight > 0) y += quoteHeight + dp(6)
      bodyLayout?.takeIf { !selection.active }?.let { layout ->
        canvas.save()
        canvas.translate(bubbleRect.left + bubblePadH, y)
        if (emojiCount > 0 && emojiProgress < 1f) {
          val wave = kotlin.math.sin(emojiProgress * Math.PI).toFloat()
          val x = layout.width / 2f
          val pivot = layout.height * .7f
          canvas.scale(1f + .10f * wave, 1f + .10f * wave, x, pivot)
          canvas.rotate(8f * wave * kotlin.math.cos(emojiProgress * Math.PI * 3).toFloat(), x, pivot)
        }
        drawChangedLayout(canvas, change, layout)
        canvas.restore()
      }
      canvas.restoreToCount(contentSave)
    }

    if (tracedDraw > 0) {
      ChatRenderTrace.log(
        "text-draw-finished id=${current.id.take(8)} n=$tracedDraw durationUs=${ChatRenderTrace.durationUs(drawStartedAt)}",
      )
    }
  }

  private fun drawSender(canvas: Canvas, current: ChatThreadMessage, box: RectF, opacity: Float) {
    if (showSender && opacity > 0f) {
      val saved = senderPaint.alpha
      senderPaint.alpha = (saved * opacity).toInt()
      val name = (current.sender ?: current.avatarLabel ?: "Peer").trim().ifEmpty { "Peer" }
      val label = android.text.TextUtils.ellipsize(name, senderPaint, box.width(), android.text.TextUtils.TruncateAt.END).toString()
      val x = if (current.mine) box.right - senderPaint.measureText(label) else box.left
      canvas.drawText(label, x, vertical - senderPaint.ascent(), senderPaint)
      senderPaint.alpha = saved
    }
  }

  override fun onTouchEvent(event: MotionEvent): Boolean {
    if (event.actionMasked == MotionEvent.ACTION_DOWN) { touchX = event.x; touchY = event.y }
    return super.onTouchEvent(event)
  }

  override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
    val x = (bubbleRect.left + bubblePadH).toInt()
    val y = (bubbleRect.top + bubblePadV + if (quoteHeight > 0) quoteHeight + dp(6) else 0).toInt()
    selection.layout(x, y)
  }

  internal fun startTextSelection(id: String): Boolean {
    val current = message ?: return false
    if (current.id != id || bodyLayout == null || handoffOwner != null) return false
    return selection.start(current.text, bodyPaint, dp(2).toFloat())
  }

  override fun performClick(): Boolean {
    super.performClick()
    val current = message ?: return true
    if (quoteRect.contains(touchX, touchY)) current.quoteMessageId?.takeIf { it.isNotBlank() }?.let(onQuotePress)
    else if (avatarRect.contains(touchX, touchY)) current.senderIdentityId?.takeIf { it.isNotBlank() }?.let { onAvatarPress(avatarTap(this, avatarRect, current)) }
    else if (linkRect.contains(touchX, touchY)) linkPreview?.let { openChatUrl(context, it.url) }
    else if (emojiCount > 0 && bubbleRect.contains(touchX, touchY)) playEmoji()
    else linkAt(touchX, touchY)?.let { openChatUrl(context, it) }
    return true
  }

  private fun drawMessageExtras(canvas: Canvas, current: ChatThreadMessage) {
    if (quoteHeight > 0) {
      bubblePaint.color = ColorUtils.withAlpha(if (current.mine) threadColors.bubbleMineText else threadColors.tint, 0.11f)
      canvas.drawRoundRect(quoteRect, dp(8).toFloat(), dp(8).toFloat(), bubblePaint)
      val quoteName = (current.quoteSender ?: "Reply").trim().ifEmpty { "Reply" }
      val title = android.text.TextUtils.ellipsize(
        quoteName, quoteTitlePaint, (quoteRect.width() - dp(16)).coerceAtLeast(dp(24).toFloat()),
        android.text.TextUtils.TruncateAt.END,
      ).toString()
      canvas.drawText(title, quoteRect.left + dp(8), quoteRect.top + dp(7) - quoteTitlePaint.ascent(), quoteTitlePaint)
      quoteLayout?.let { layout ->
        canvas.save()
        canvas.translate(quoteRect.left + dp(8).toFloat(), quoteRect.top + dp(23).toFloat())
        layout.draw(canvas)
        canvas.restore()
      }
    }
    if (linkPreview != null && !linkRect.isEmpty) {
      val linkSave = canvas.save()
      val accent = if (current.mine) threadColors.bubbleMineText else threadColors.tint
      bubblePaint.color = ColorUtils.withAlpha(accent, .10f)
      canvas.drawRoundRect(linkRect, dp(7).toFloat(), dp(7).toFloat(), bubblePaint)
      bubblePaint.color = accent
      canvas.drawRoundRect(linkRect.left, linkRect.top, linkRect.left + dp(3), linkRect.bottom,
        dp(2).toFloat(), dp(2).toFloat(), bubblePaint)
      linkPaint.color = accent
      linkPaint.isFakeBoldText = true
      linkPaint.textSize = sp(13f)
      canvas.drawText(linkTitle, linkRect.left + dp(10), linkRect.top + dp(19).toFloat(), linkPaint)
      linkPaint.isFakeBoldText = false
      linkPaint.textSize = sp(12f)
      linkPaint.color = if (current.mine) threadColors.bubbleMineText else threadColors.textSecondary
      canvas.drawText(linkDetail, linkRect.left + dp(10), linkRect.top + dp(37).toFloat(), linkPaint)
      canvas.restoreToCount(linkSave)
    }
  }

  private var emojiAnimator: ValueAnimator? = null
  private var emojiProgress = 1f

  private fun stopEmoji() {
    emojiAnimator?.cancel()
    emojiAnimator = null
    emojiProgress = 1f
  }

  private fun playEmoji() {
    stopEmoji()
    if (!ChatMotion.animationsEnabled() || !isAttachedToWindow) return
    emojiAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
      duration = 520L
      addUpdateListener { emojiProgress = it.animatedValue as Float; invalidate() }
      start()
    }
  }

  private fun linkAt(x: Float, y: Float): String? {
    val layout = bodyLayout ?: return null
    val localX = x - bubbleRect.left - bubblePadH
    val localY = y - bubbleRect.top - bubblePadV - if (quoteHeight > 0) quoteHeight + dp(6) else 0
    return layoutUrlAt(layout, localX, localY)
  }

  internal fun hasDrawnMessageSince(id: String, since: Long): Boolean =
    (lastDrawnId == id || (message?.id == lastDrawnId && message?.sourceMessageId == id)) && lastDrawnAt >= since

  internal fun beginTextHandoff(id: String, owner: Any, text: String): Boolean {
    val current = message ?: return false
    if ((current.id != id && current.sourceMessageId != id) || current.text != text ||
      !current.mine || emojiCount != 0 || selection.active || bodyLayout == null ||
      bubbleRect.isEmpty || handoffOwner != null || !isAttachedToWindow) return false
    val layout = bodyLayout ?: return false
    if (layout.lineCount > 10) return false
    handoffOwner = owner
    invalidate()
    return true
  }

  internal fun textHandoffOwnedBy(owner: Any) = handoffOwner === owner

  internal fun textHandoffBounds(out: RectF): Boolean {
    if (bubbleRect.isEmpty) return false
    out.set(bubbleRect)
    return true
  }

  internal fun endTextHandoff(owner: Any) {
    if (handoffOwner !== owner) return
    handoffOwner = null
    invalidate()
  }

  /** Draw the source and destination layouts using the current bubble bounds. */
  internal fun drawTextHandoff(
    canvas: Canvas, flight: RectF, target: RectF,
    origin: TelegramTextMessageHandoff.Origin, vertical: Float, horizontal: Float, alpha: Float,
  ) {
    val layout = bodyLayout ?: return
    if (flight.isEmpty) return
    handoffBubblePath.build(handoffPath, flight, true, false,
      message?.continuesPreviousSenderRun == true, message?.continuesNextSenderRun == true)
    val oldBubbleColor = bubblePaint.color
    bubblePaint.color = outgoingBubbleColor(threadColors, message?.isQueued() == true)
    bubblePaint.alpha = (255 * alpha).toInt()
    canvas.drawPath(handoffPath, bubblePaint)
    bubblePaint.color = oldBubbleColor
    val targetX = target.left + bubblePadH
    val targetY = target.top + bubblePadV + (if (quoteHeight > 0) quoteHeight + dp(6) else 0)
    val x = origin.textX + (targetX - origin.textX) * horizontal
    val y = origin.textY + (targetY - origin.textY) * vertical
    val sourceLayout = origin.layout
    val sameBreaks = sourceLayout.lineCount == layout.lineCount &&
      (0 until layout.lineCount).all { sourceLayout.getLineEnd(it) == layout.getLineEnd(it) &&
        kotlin.math.abs(sourceLayout.getLineLeft(it) - layout.getLineLeft(it)) < 1f }
    val sourceSize = sourceLayout.paint.textSize.coerceAtLeast(1f)
    val scale = (sourceSize / bodyPaint.textSize) * (1f - horizontal) + horizontal
    val save = canvas.save()
    canvas.clipPath(handoffPath)
    if ((quoteHeight > 0 || linkPreview != null) && alpha > 0f) {
      val layer = canvas.saveLayerAlpha(flight, (255f * alpha).toInt())
      canvas.translate(flight.left - bubbleRect.left, flight.top - bubbleRect.top)
      message?.let { drawMessageExtras(canvas, it) }
      canvas.restoreToCount(layer)
    }
    canvas.translate(x, y)
    if (sameBreaks) {
      val color = bodyPaint.color
      bodyPaint.color = androidx.core.graphics.ColorUtils.blendARGB(sourceLayout.paint.color, color, alpha)
      canvas.save()
      canvas.scale(scale, scale)
      layout.draw(canvas)
      canvas.restore()
      bodyPaint.color = color
    } else {
      val sourceAlpha = sourceLayout.paint.alpha
      sourceLayout.paint.alpha = (sourceAlpha * (1f - alpha)).toInt()
      canvas.save()
      val sourceScale = scale * bodyPaint.textSize / sourceSize
      canvas.scale(sourceScale, sourceScale)
      sourceLayout.draw(canvas)
      canvas.restore()
      sourceLayout.paint.alpha = sourceAlpha
      val targetAlpha = bodyPaint.alpha
      bodyPaint.alpha = (targetAlpha * alpha).toInt()
      canvas.save()
      canvas.scale(scale, scale)
      layout.draw(canvas)
      canvas.restore()
      bodyPaint.alpha = targetAlpha
    }
    canvas.restoreToCount(save)
    message?.let { current ->
      drawSender(canvas, current, flight, alpha)
      drawFooter(canvas, current, flight, metaLabel,
        insideTime, metaRenderer, alpha)
    }
  }

  override fun onDetachedFromWindow() {
    selection.finish()
    stopEmoji()
    handoffOwner = null
    super.onDetachedFromWindow()
  }

  private fun rebuildLayouts() {
    val current = message ?: return
    val quotePreview = current.quotePreview?.trim().orEmpty()
    val quoteTitle = current.quoteSender?.trim().orEmpty()
    val hasQuote = quotePreview.isNotEmpty() || quoteTitle.isNotEmpty()
    val contentMax = (maxBubbleWidth - bubblePadH * 2).coerceAtLeast(dp(48))
    val textNatural = naturalWidth(current.text.ifEmpty { " " }, bodyPaint, contentMax)
    val body = current.text.ifEmpty { " " }
    val linked = linkedChatText(body)
    linkPreview = firstLocalLink(linked)
    val quoteNatural = if (hasQuote) maxOf(
      naturalWidth(quotePreview.ifEmpty { " " }, quotePaint, contentMax - dp(16)),
      naturalWidth(quoteTitle.ifEmpty { "Reply" }, quoteTitlePaint, contentMax - dp(16)),
    ) + dp(16) else 0
    val previewWidth = if (linkPreview != null) minOf(dp(200), contentMax) else 0
    bubbleWidth = (maxOf(dp(64), textNatural, quoteNatural, previewWidth, timeSlot) + bubblePadH * 2).coerceAtMost(maxBubbleWidth)
    val contentWidth = (bubbleWidth - bubblePadH * 2).coerceAtLeast(dp(32))
    baseContentWidth = contentWidth
    bodyLayout = chatStaticLayout(linked, bodyPaint, contentWidth, dp(2).toFloat())
    linkPreview?.let { preview ->
      val available = (contentWidth - dp(20)).coerceAtLeast(1).toFloat()
      linkPaint.textSize = sp(13f)
      linkPaint.isFakeBoldText = true
      linkTitle = android.text.TextUtils.ellipsize(preview.host, linkPaint, available, android.text.TextUtils.TruncateAt.END).toString()
      linkPaint.textSize = sp(12f)
      linkPaint.isFakeBoldText = false
      linkDetail = android.text.TextUtils.ellipsize(preview.detail, linkPaint, available, android.text.TextUtils.TruncateAt.END).toString()
    }
    quoteLayout = if (hasQuote) layoutFor(quotePreview.ifEmpty { " " }, quotePaint, (contentWidth - dp(16)).coerceAtLeast(dp(24))) else null
    quoteHeight = if (hasQuote) (quoteLayout?.height ?: 0) + dp(30) else 0
    // Keep body height outside the conditional. Otherwise Kotlin puts it in
    // only the `else` branch and quoted bubbles end before their body text.
    baseHeight = bubblePadV * 2 + quoteHeight +
      (if (hasQuote) dp(6) else 0) + (bodyLayout?.height ?: 0) +
      (if (linkPreview != null) dp(6) + dp(46) else 0)
  }

  private fun rebuildGeometry(width: Int) {
    placeBody(width, bubbleWidth, bubbleHeight, senderHeight)
    if (quoteHeight > 0) {
      val top = bubbleRect.top + bubblePadV
      quoteRect.set(bubbleRect.left + bubblePadH, top, bubbleRect.right - bubblePadH, top + quoteHeight)
    } else {
      quoteRect.setEmpty()
    }
    if (linkPreview != null) {
      val top = bubbleRect.bottom - timeLineHeight - bubblePadV - dp(46)
      linkRect.set(bubbleRect.left + bubblePadH, top, bubbleRect.right - bubblePadH, top + dp(46))
    } else linkRect.setEmpty()
  }

  private fun layoutFor(value: String, paint: TextPaint, width: Int): StaticLayout =
    chatStaticLayout(value, paint, width, dp(2).toFloat())

  private fun naturalWidth(value: String, paint: TextPaint, max: Int): Int {
    var widest = 0f
    value.split('\n').forEach { line ->
      var cursor = 0
      while (cursor < line.length) {
        val count = paint.breakText(line, cursor, line.length, true, max.toFloat(), null)
        if (count <= 0) break
        widest = maxOf(widest, paint.measureText(line, cursor, cursor + count))
        cursor += count
      }
    }
    return widest.toInt().coerceAtLeast(dp(24))
  }

  private fun dp(value: Int): Int =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

  private fun sp(value: Float): Float =
    chatTextPx(resources, value)
}

/**
 * Single-pass media cell. Bitmap decoding happens off the main thread and its
 * result only invalidates the currently-bound row, so a large photo cannot make
 * unrelated RecyclerView rows flash or remeasure.
 */
internal class CanvasMediaMessageCell(context: Context) : org.telegram.ui.Cells.ChatMessageCell(context) {
  override val palette get() = colors
  override val contentLayout get() = caption
  override val hasSender get() = showNick
  override val imageBounds get() = mediaRect
  override val mediaFooterOverlay get() = message?.mediaKind == "image" || message?.mediaKind == "video"
  override val albumTile get() = compositeHeight > 0
  override val tileCorners get() = compositeCorners

  /** A missing remote URI cannot be resolved by waiting for a local decode. */
  fun hasOpeningFrame(): Boolean = imageReceiver.hasFrame ||
    bitmapKey.isNullOrBlank() || (message?.mediaKind != "image" && message?.mediaKind != "video")
  fun previewBitmap(): Bitmap? = bitmap?.takeUnless { it.isRecycled }
  private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
  private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
  private val queuedFilter = android.graphics.ColorMatrixColorFilter(
    android.graphics.ColorMatrix().apply { setSaturation(0f) },
  )
  private val text = TextPaint(Paint.ANTI_ALIAS_FLAG)
  private val captionPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
  private val title = TextPaint(Paint.ANTI_ALIAS_FLAG)
  private val mediaRect = RectF()
  private val quoteRect = RectF()
  private val playPath = Path()
  private val fittedRect = RectF()
  private var colors = ThreadColors()
  private val imageReceiver = org.telegram.messenger.ImageReceiver<Bitmap>()
  private val bitmap: Bitmap? get() = imageReceiver.frame
  private val imageRegion = org.telegram.messenger.ImageReceiverRegion()
  private var compositeHeight = 0
  private var compositeCorners = 0

  /** Geometry is supplied by the album row before measuring this tile. */
  internal fun setCompositeGeometry(height: Int, corners: Int) {
    val nextHeight = height.coerceAtLeast(1)
    if (compositeHeight != nextHeight || compositeCorners != corners) {
      compositeHeight = nextHeight
      compositeCorners = corners
      forceLayout()
      invalidate()
    }
  }

  internal fun refreshProgress(next: ChatThreadMessage): Boolean {
    val bound = message ?: return false
    if (bound.id != next.id || bound.mediaFileId != next.mediaFileId) return false
    bound.fileProgress = next.fileProgress
    bound.fileSubtitle = next.fileSubtitle
    invalidate()
    return true
  }

  internal fun boundMessageId(): String? = message?.id
  private var bitmapKey: String? = null
  private var bitmapIdentityKey: String? = null
  private var cancelDecode: (() -> Unit)? = null
  private fun stopDecode() {
    cancelDecode?.invoke()
    cancelDecode = null
    bitmapDecodeRequested = imageReceiver.finalReady
  }
  private var bitmapDecodeRequested = false
  private var caption: StaticLayout? = null
  private val selection = InlineMessageSelection(this)
  private var captionValue = ""
  private var captionWidth = 0
  private var captionSize = 0f
  private var bubbleWidth = 0
  private var bubbleHeight = 0
  private var showNick = false
  private var showAvatar = false
  private var onImage: (String, String, Float, Float, Float, Float) -> Unit =
    { _, _, _, _, _, _ -> }
  private var onFile: (String, String, String?, String?, Boolean) -> Unit = { _, _, _, _, _ -> }
  private var onAvatar: (AvatarTap) -> Unit = {}
  private var onQuote: (String) -> Unit = {}
  private var touchX = 0f
  private var touchY = 0f
  private var measureTraceId: String? = null
  private var measureTraceCount = 0
  private var drawTraceId: String? = null
  private var drawTraceCount = 0
  private val maxMedia = (resources.displayMetrics.widthPixels * .62f).toInt().coerceAtLeast(dp(160))
  private val maxVideoWidth = (resources.displayMetrics.widthPixels * .74f).toInt().coerceAtLeast(dp(180))
  private val maxVideoHeight = (resources.displayMetrics.heightPixels * .48f).toInt().coerceAtLeast(dp(300))

  init {
    setWillNotDraw(false)
    layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    isClickable = true
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    startVisibleBitmapDecode()
  }

  fun bind(
    next: ChatThreadMessage, nextColors: ThreadColors, groupMode: Boolean,
    imageCallback: (String, String, Float, Float, Float, Float) -> Unit,
    fileCallback: (String, String, String?, String?, Boolean) -> Unit,
    avatarCallback: (AvatarTap) -> Unit, quoteCallback: (String) -> Unit,
  ) {
    val bindStartedAt = SystemClock.elapsedRealtimeNanos()
    val previous = message
    if (previous?.id != next.id || previous?.text != next.text) selection.finish()
    val previousMeta = metaLabel
    val previousShowNick = showNick
    val previousShowAvatar = showAvatar
    showNick = compositeHeight == 0 && groupMode && !next.mine && next.senderHeaderVisible
    showAvatar = compositeHeight == 0 && !next.mine && next.showAvatar
    metaLabel = if (compositeHeight > 0) "" else messageMeta(next)
    val previousGroupMode = this.groupMode
    message = next
    this.groupMode = groupMode
    colors = nextColors.copy()
    onImage = imageCallback
    onFile = fileCallback
    onAvatar = avatarCallback
    onQuote = quoteCallback
    text.textSize = sp(15f)
    text.color = if (next.mine) outgoingTextColor(colors, next.isQueued()) else colors.bubbleTheirsText
    captionPaint.textSize = sp(15f)
    captionPaint.color = if (next.mine) outgoingTextColor(colors, next.isQueued()) else colors.bubbleTheirsText
    captionPaint.linkColor = if (next.mine) outgoingTextColor(colors, next.isQueued()) else colors.tint
    title.textSize = sp(14f)
    title.isFakeBoldText = true
    title.color = colors.text
    metaPaint.textSize = sp(11f)
    metaPaint.color = colors.textSecondary
    val video = next.mediaKind == "video"
    // Keep the video file as the stable identity and treat its poster as a
    // lower-resolution layer. Switching the key from poster -> file during
    // hydration used to make a single video look like two different images.
    val source = (if (video) {
      next.fileUri?.takeIf { it.isNotBlank() } ?: next.videoPosterUri
    } else {
      next.imageUri ?: next.fileUri
    }).orEmpty().removePrefix("file://")
    val mediaIdentity = next.mediaFileId?.takeIf { it.isNotBlank() }?.let { "file:$it" }
      ?: "uri:${MediaBitmapCache.cacheKey(source)}"
    // A URI alias for the same attachment keeps its request alive. A new
    // binding invalidates old callbacks even if this cell later returns to it.
    val sameAttachment = previous?.id == next.id && previous.mediaKind == next.mediaKind &&
      (previous.mediaFileId.isNullOrBlank() || next.mediaFileId.isNullOrBlank() || previous.mediaFileId == next.mediaFileId)
    val prevBmp = bitmap?.takeIf { sameAttachment && !it.isRecycled }
    if (!sameAttachment) imageReceiver.clear()
    if (source.isNotEmpty()) imageReceiver.bind(next.id, mediaIdentity)

    if (source.isNotEmpty() && (!sameAttachment || source != bitmapKey || mediaIdentity != bitmapIdentityKey)) {
      val sameMessageMedia = bitmapIdentityKey == mediaIdentity && previous?.id == next.id &&
        previous.mediaKind == next.mediaKind
      val decodeAlreadyRunning = sameMessageMedia && bitmapDecodeRequested
      bitmapKey = source
      if (!sameMessageMedia) {
        stopDecode()
        bitmapIdentityKey = mediaIdentity
        bitmapDecodeRequested = false
      }
      val cached = MediaBitmapCache.get(source)
      val cachedVideoPoster = if (video) {
        next.videoPosterUri?.let { MediaBitmapCache.get(it) ?: MediaBitmapCache.getPreview(it) }
      } else null
      val stableImagePreview = MediaBitmapCache.getPreview(source)
        ?: next.mediaFileId?.let { MediaBitmapCache.getPreview("chat-thumb:$it") }
      stableImagePreview?.let { MediaBitmapCache.putPreview(source, it) }
      val keepRenderedVideoFrame = next.mediaKind == "video" &&
        previous?.id == next.id && previous.mediaKind == "video" && prevBmp != null
      val retainSameMessagePixels = sameMessageMedia && prevBmp != null
      val initialFrame = if (keepRenderedVideoFrame || retainSameMessagePixels) {
        // Keep the currently painted layer until the new video-frame request
        // reports its final pixels. A content:// → local file:// URI update for
        // the same immutable attachment also keeps its current pixels instead
        // of decoding and swapping the same photo a second time.
        prevBmp
      } else {
        cached ?: cachedVideoPoster ?: stableImagePreview
          ?: prevBmp?.takeIf { previous?.id == next.id && previous.mediaKind == next.mediaKind }
      }
      // Resolve a memory hit even when the URI changed under an existing
      // thumbnail. The receiver defers replacement during navigation.
      if (cached != null && !imageReceiver.finalReady) {
        imageReceiver.setImageBitmapByKey(mediaIdentity, imageReceiver.guid, cached, true, memCache = true)
      } else if (!imageReceiver.hasFrame) {
        imageReceiver.seed(initialFrame)
      }
      val hit = cached != null
      ChatRenderTrace.mediaBound(hit, stableImagePreview != null || cachedVideoPoster != null)
      ChatRenderTrace.detail {
        "mediaBind id=${next.id.take(8)} kind=${next.mediaKind} cache=${if (hit) "hit" else if (stableImagePreview != null) "disk-thumb" else "miss"} " +
          "retained=${keepRenderedVideoFrame} " +
          "scheme=${when {
            source.startsWith("content://") -> "content"
            source.startsWith("/") -> "file"
            else -> "other"
          }} w=${next.mediaWidth} h=${next.mediaHeight}"
      }
      if (imageReceiver.finalReady) {
        bitmapDecodeRequested = true
        imageReceiver.availableFrame?.let { MediaBitmapCache.put(source, it) }
      } else if (decodeAlreadyRunning) {
        ChatRenderTrace.detail { "mediaBind id=${next.id.take(8)} uri-alias-kept-pending" }
      }
      else if (isAttachedToWindow) startVisibleBitmapDecode()
    } else if (source.isEmpty()) {
      val retainDecodedPixels = prevBmp != null
      if (retainDecodedPixels) {
        // URI hydration can briefly publish null for an existing row. Keep the
        // already-painted image until its replacement URI arrives; clearing it
        // here produced a blank/white flash during entry and progress updates.
        ChatRenderTrace.detail { "mediaBind id=${next.id.take(8)} empty-uri retained-bitmap" }
      } else {
        stopDecode()
        bitmapIdentityKey = null
        bitmapKey = null
        imageReceiver.clear()
        bitmapDecodeRequested = false
      }
    }
    // A file URI may become available during the push. When the message already
    // supplied its image dimensions, replacing pixels must not resize the row.
    val mediaPixelsOnly = previous != null &&
      previous.id == next.id &&
      previous.mediaKind == next.mediaKind && (video || next.mediaKind == "image") &&
      previous.mediaWidth == next.mediaWidth && previous.mediaHeight == next.mediaHeight &&
      previous.text == next.text &&
      previous.quoteSender == next.quoteSender && previous.quotePreview == next.quotePreview &&
      previous.senderHeaderVisible == next.senderHeaderVisible &&
      previous.messageMetaVisible == next.messageMetaVisible &&
      previous.continuesPreviousSenderRun == next.continuesPreviousSenderRun &&
      previous.continuesNextSenderRun == next.continuesNextSenderRun &&
      previousShowNick == showNick && previousShowAvatar == showAvatar &&
      previousGroupMode == groupMode && previous.mine == next.mine &&
      previousMeta.isBlank() == metaLabel.isBlank()
    val statusOnly = previous != null && sameBubble(previous, next, ignoreStatus = true)
    if (mediaPixelsOnly || statusOnly) {
      invalidate()
    } else {
      requestLayout()
      invalidate()
    }
    ChatRenderTrace.log(
      "media-bind-finished id=${next.id.take(8)} kind=${next.mediaKind} " +
        "durationUs=${ChatRenderTrace.durationUs(bindStartedAt)}",
    )
  }

  fun bubbleBounds(): RectF = RectF(bubbleRect)
  fun mediaBounds(): RectF = RectF(mediaRect)

  /** Actual FIT_CENTER pixel bounds, used by the shared media viewer transition. */
  fun mediaContentBounds(): RectF {
    val current = message ?: return RectF(mediaRect)
    if (compositeHeight > 0) return RectF(mediaRect)
    val source = bitmap
    val sourceWidth = source?.width?.takeIf { it > 0 }?.toFloat()
      ?: current.mediaWidth.takeIf { it > 0 }?.toFloat()
      ?: return RectF(mediaRect)
    val sourceHeight = source?.height?.takeIf { it > 0 }?.toFloat()
      ?: current.mediaHeight.takeIf { it > 0 }?.toFloat()
      ?: return RectF(mediaRect)
    if (mediaRect.isEmpty || sourceWidth <= 0f || sourceHeight <= 0f) return RectF(mediaRect)
    val scale = minOf(mediaRect.width() / sourceWidth, mediaRect.height() / sourceHeight)
    val fittedWidth = sourceWidth * scale
    val fittedHeight = sourceHeight * scale
    return RectF(
      mediaRect.centerX() - fittedWidth / 2f,
      mediaRect.centerY() - fittedHeight / 2f,
      mediaRect.centerX() + fittedWidth / 2f,
      mediaRect.centerY() + fittedHeight / 2f,
    )
  }

  override fun measureContent(width: Int) {
    val measureStartedAt = SystemClock.elapsedRealtimeNanos()
    val current = message ?: return
    insideTime = metaLabel.isNotEmpty() && !albumTile && mediaFooterOverlay
    // The descriptor defines row type and geometry; the local URI only supplies pixels.
    val video = current.mediaKind == "video"
    val size = org.telegram.ui.Cells.ChatMediaLayout.measure(
      current.mediaKind, current.mediaWidth, current.mediaHeight,
      if (compositeHeight > 0) width else minOf(if (video) maxVideoWidth else maxMedia, availableBodyWidth(width)),
      if (video) maxVideoHeight else dp(300), compositeHeight, resources.displayMetrics.density,
    )
    val cardWidth = size.width
    val mediaHeight = size.height
    bubbleWidth = cardWidth
    val captionText = current.text.trim()
    val availableCaptionWidth = (cardWidth - dp(20)).coerceAtLeast(1)
    if (captionText != captionValue || availableCaptionWidth != captionWidth || captionSize != captionPaint.textSize) {
      captionValue = captionText
      captionWidth = availableCaptionWidth
      captionSize = captionPaint.textSize
      caption = if (captionText.isEmpty()) null
        else chatStaticLayout(linkedChatText(captionText), captionPaint, availableCaptionWidth, dp(2).toFloat())
    }
    val quoteH = if (!current.quotePreview.isNullOrBlank() || !current.quoteSender.isNullOrBlank()) dp(50) else 0
    title.textSize = sp(12f)
    val nickH = if (showNick)
      kotlin.math.ceil((title.fontMetrics.bottom - title.fontMetrics.top).toDouble()).toInt() + dp(4) else 0
    val captionH = caption?.height?.plus(dp(12)) ?: 0
    bubbleHeight = nickH + quoteH + mediaHeight + captionH
    placeBody(width, bubbleWidth, bubbleHeight)
    mediaRect.set(bubbleRect.left, bubbleRect.top + nickH + quoteH, bubbleRect.right, bubbleRect.top + nickH + quoteH + mediaHeight)
    if (quoteH > 0) quoteRect.set(bubbleRect.left, bubbleRect.top + nickH, bubbleRect.right, bubbleRect.top + nickH + quoteH) else quoteRect.setEmpty()
    caption?.let { selection.measure(it.width, it.height) }
    if (measureTraceId != current.id) {
      measureTraceId = current.id
      measureTraceCount = 0
    }
    if (measureTraceCount < 2) {
      measureTraceCount += 1
      ChatRenderTrace.log(
        "media-measure id=${current.id.take(8)} kind=${current.mediaKind} n=$measureTraceCount " +
          "durationUs=${ChatRenderTrace.durationUs(measureStartedAt)}",
      )
    }
  }

  override fun drawContent(canvas: Canvas, current: ChatThreadMessage, box: RectF, changing: Boolean) {
    val drawStartedAt = SystemClock.elapsedRealtimeNanos()
    if (drawTraceId != current.id) {
      drawTraceId = current.id
      drawTraceCount = 0
    }
    val traceDrawCount = if (drawTraceCount < 2) ++drawTraceCount else 0
    val bubbleRect = box
    val mediaRect = drawnImageBounds()
    val mediaClipPath = drawnPath
    if (showNick) {
      title.textSize = sp(12f); title.color = colors.sender
      val name = android.text.TextUtils.ellipsize(current.sender ?: current.avatarLabel ?: "Peer", title, bubbleRect.width(), android.text.TextUtils.TruncateAt.END).toString()
      val x = if (current.mine) bubbleRect.right - title.measureText(name) else bubbleRect.left
      canvas.drawText(name, x, bubbleRect.top - title.fontMetrics.top, title)
    }
    if (!quoteRect.isEmpty) {
      paint.color = ColorUtils.withAlpha(if (current.mine) colors.bubbleMine else colors.bubbleTheirs, .88f)
      canvas.drawRoundRect(quoteRect, dp(12).toFloat(), dp(12).toFloat(), paint)
      title.textSize = sp(12f); title.color = if (current.mine) colors.bubbleMineText else colors.sender
      canvas.drawText((current.quoteSender ?: "Reply"), quoteRect.left + dp(10), quoteRect.top + dp(17), title)
      text.textSize = sp(12f); text.color = if (current.mine) colors.bubbleMineText else colors.textSecondary
      canvas.drawText((current.quotePreview ?: "").replace('\n', ' ').take(56), quoteRect.left + dp(10), quoteRect.top + dp(36), text)
    }
    // Keep the same opaque backing through placeholder, preview and final
    // frames. Letterboxed or transparent pixels must not expose the light
    // wallpaper when the first bitmap arrives.
    if (current.mediaKind == "image" || current.mediaKind == "video") {
      paint.style = Paint.Style.FILL
      val matte = androidx.core.graphics.ColorUtils.blendARGB(colors.background, colors.border, if (current.isQueued()) .8f else .55f)
      paint.color = matte or 0xFF000000.toInt()
      canvas.drawPath(mediaClipPath, paint)
    } else {
      // File messages use the same opaque, directional surface as text.
      // A nearly transparent fill disappears against the chat wallpaper.
      paint.style = Paint.Style.FILL
      paint.color = if (current.mine) outgoingBubbleColor(colors, current.isQueued()) else colors.bubbleTheirs
      canvas.drawPath(mediaClipPath, paint)
    }
    val image = bitmap
    if (image != null && !image.isRecycled) {
      bitmapPaint.colorFilter = if (current.isQueued()) queuedFilter else null
      val opacity = imageReceiver.drawAlpha(drawingTime, ChatMotion.animationsEnabled())
      imageReceiver.underlay?.let {
        drawMediaBitmap(canvas, it, 255, mediaRect, mediaClipPath)
        postInvalidateOnAnimation()
      }
      drawMediaBitmap(canvas, image, opacity, mediaRect, mediaClipPath)
      bitmapPaint.colorFilter = null
    } else imageReceiver.detach()
    if (current.mediaKind != "image" && current.mediaKind != "video") drawFileCard(canvas, current, mediaRect)
    val progress = current.fileProgress
    if (progress != null && progress < 1.0 && (current.mediaKind == "image" || current.mediaKind == "video")) {
      val radius = minOf(dp(19).toFloat(), mediaRect.width() / 3, mediaRect.height() / 3)
      val cx = mediaRect.centerX()
      val cy = mediaRect.centerY()
      paint.color = 0x88000000.toInt()
      canvas.drawCircle(cx, cy, radius, paint)
      paint.color = 0xFFFFFFFF.toInt()
      paint.style = Paint.Style.STROKE
      paint.strokeWidth = dp(2).toFloat()
      val r = radius * .72f
      canvas.drawArc(cx-r, cy-r, cx+r, cy+r, -90f, maxOf(5f, progress.toFloat() * 360f), false, paint)
      paint.style = Paint.Style.FILL
    } else if (current.mediaKind == "video") drawPlay(canvas, mediaRect)
    caption?.takeIf { !selection.active }?.let { layout ->
      canvas.save(); canvas.translate(bubbleRect.left + dp(10), mediaRect.bottom + dp(7)); drawChangedLayout(canvas, change, layout); canvas.restore()
    }
    if (traceDrawCount > 0) {
      ChatRenderTrace.log(
        "media-draw-finished id=${current.id.take(8)} kind=${current.mediaKind} n=$traceDrawCount " +
          "durationUs=${ChatRenderTrace.durationUs(drawStartedAt)} bitmap=${bitmap != null}",
      )
    }
  }

  override fun onTouchEvent(event: MotionEvent): Boolean {
    if (event.actionMasked == MotionEvent.ACTION_DOWN) { touchX = event.x; touchY = event.y }
    return super.onTouchEvent(event)
  }

  override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
    selection.layout((bubbleRect.left + dp(10)).toInt(), (mediaRect.bottom + dp(7)).toInt())
  }

  internal fun startCaptionSelection(id: String): Boolean {
    val current = message ?: return false
    if (current.id != id || caption == null) return false
    return selection.start(current.text.trim(), captionPaint, dp(2).toFloat())
  }

  override fun onDetachedFromWindow() {
    stopDecode()
    imageReceiver.detach()
    selection.finish()
    super.onDetachedFromWindow()
  }

  override fun performClick(): Boolean {
    super.performClick()
    val current = message ?: return true
    val captionUrl = caption?.let { layout ->
      layoutUrlAt(layout, touchX - bubbleRect.left - dp(10), touchY - mediaRect.bottom - dp(7))
    }
    when {
      quoteRect.contains(touchX, touchY) -> current.quoteMessageId?.takeIf { it.isNotBlank() }?.let(onQuote)
      avatarRect.contains(touchX, touchY) -> current.senderIdentityId?.takeIf { it.isNotBlank() }?.let { onAvatar(avatarTap(this, avatarRect, current)) }
      captionUrl != null -> openChatUrl(context, captionUrl)
      mediaRect.contains(touchX, touchY) && !current.imageUri.isNullOrBlank() -> {
        val content = mediaContentBounds()
        val location = IntArray(2)
        getLocationOnScreen(location)
        onImage(
          current.id,
          current.imageUri!!,
          location[0] + content.left,
          location[1] + content.top,
          content.width().coerceAtLeast(1f),
          content.height().coerceAtLeast(1f),
        )
      }
      mediaRect.contains(touchX, touchY) -> current.fileUri?.takeIf { it.isNotBlank() }?.let { onFile(current.id, it, current.fileMime, current.fileName, current.mediaKind == "video") }
    }
    return true
  }
  fun setVisualTransitionInProgress(inProgress: Boolean) {
    if (imageReceiver.setTransitioning(inProgress)) {
      ChatRenderTrace.detail { "media-transition-settled id=${message?.id?.take(8)}" }
      invalidate()
    }
  }

  /** Preserve the measured cell bounds and use the current frame's true aspect ratio. */
  private fun drawMediaBitmap(canvas: Canvas, source: Bitmap, alpha: Int, mediaRect: RectF, mediaClipPath: Path) {
    if (source.isRecycled || !imageRegion.set(source.width, source.height, mediaRect, compositeHeight == 0, fittedRect)) return
    bitmapPaint.alpha = alpha.coerceIn(0, 255)
    canvas.save()
    canvas.clipPath(mediaClipPath)
    canvas.drawBitmap(source, null, fittedRect, bitmapPaint)
    canvas.restore()
    bitmapPaint.alpha = 255
  }

  private fun drawFileCard(canvas: Canvas, current: ChatThreadMessage, mediaRect: RectF) {
    val foreground = if (current.mine) outgoingTextColor(colors, current.isQueued()) else colors.bubbleTheirsText
    val secondary = androidx.core.graphics.ColorUtils.blendARGB(foreground, if (current.mine) outgoingBubbleColor(colors, current.isQueued()) else colors.bubbleTheirs, .30f)
    title.textSize = sp(14f); title.color = foreground
    val name = android.text.TextUtils.ellipsize(current.fileName ?: "File", title,
      (mediaRect.width() - dp(78)).coerceAtLeast(1f), android.text.TextUtils.TruncateAt.MIDDLE).toString()
    canvas.drawText(name, mediaRect.left + dp(16), mediaRect.top + dp(30), title)
    text.textSize = sp(12f); text.color = secondary
    val subtitle = android.text.TextUtils.ellipsize(current.fileSubtitle ?: current.fileMime ?: "Attachment", text,
      (mediaRect.width() - dp(78)).coerceAtLeast(1f), android.text.TextUtils.TruncateAt.END).toString()
    canvas.drawText(subtitle, mediaRect.left + dp(16), mediaRect.top + dp(51), text)
    current.fileProgress?.let { progress ->
      val left = mediaRect.left + dp(16)
      val right = mediaRect.right - dp(16)
      val top = mediaRect.top + dp(64)
      val bottom = top + dp(3)
      paint.color = ColorUtils.withAlpha(colors.textSecondary, .25f)
      canvas.drawRoundRect(left, top, right, bottom, dp(2).toFloat(), dp(2).toFloat(), paint)
      paint.color = if (current.isQueued()) colors.textSecondary else colors.tint
      canvas.drawRoundRect(left, top, left + (right - left) * progress.coerceIn(0.0, 1.0).toFloat(), bottom, dp(2).toFloat(), dp(2).toFloat(), paint)
    }
    val icon = RectF(mediaRect.right - dp(46), mediaRect.top + dp(16), mediaRect.right - dp(8), mediaRect.top + dp(58))
    val accent = if (current.isQueued()) colors.textSecondary
      else if (current.mine) colors.bubbleMineText else colors.tint
    paint.color = ColorUtils.withAlpha(accent, .15f)
    canvas.drawRoundRect(icon, dp(6).toFloat(), dp(6).toFloat(), paint)
    text.color = accent
    text.textSize = sp(10f)
    val extension = current.fileName?.substringAfterLast('.', "")?.take(4)?.uppercase()?.ifBlank { "FILE" } ?: "FILE"
    canvas.drawText(extension, icon.centerX() - text.measureText(extension) / 2, icon.centerY() - (text.ascent() + text.descent()) / 2, text)
  }
  private fun drawPlay(canvas: Canvas, mediaRect: RectF) {
    paint.color = ColorUtils.withAlpha(0xFF000000.toInt(), .42f)
    canvas.drawCircle(mediaRect.centerX(), mediaRect.centerY(), dp(22).toFloat(), paint)
    paint.color = 0xFFFFFFFF.toInt(); val x = mediaRect.centerX(); val y = mediaRect.centerY()
    playPath.reset()
    playPath.moveTo(x - dp(5), y - dp(9)); playPath.lineTo(x - dp(5), y + dp(9)); playPath.lineTo(x + dp(10), y); playPath.close()
    canvas.drawPath(playPath, paint)
  }
  private fun decodeAsync(path: String, video: Boolean, id: String) {
    val started = SystemClock.uptimeMillis()
    val current = message
    val requestedIdentity = bitmapIdentityKey
    val requestGuid = imageReceiver.guid
    val callback: (Bitmap?, Boolean) -> Unit = { result, isFinal ->
      ChatRenderTrace.detail {
        "mediaDecode id=${id.take(8)} stage=${if (isFinal) "final" else "preview"} ms=${SystemClock.uptimeMillis() - started} ok=${result != null} " +
          "bitmap=${result?.width ?: 0}x${result?.height ?: 0} " +
          "scheme=${if (path.startsWith("content://")) "content" else "file"}"
      }
      // A temporary content URI may be replaced by the copied local file URI
      // for the same attachment during hydration. Keep the original decode
      // valid across that alias change, but reject results for recycled cells.
      if (message?.id == id && imageReceiver.accepts(requestedIdentity, requestGuid) &&
        bitmapIdentityKey == requestedIdentity) {
        if (isFinal && result == null && !imageReceiver.finalReady) {
          bitmapDecodeRequested = false
          // A failed temporary URI must not suppress a request for the copy.
          if (bitmapKey != path && isAttachedToWindow) startVisibleBitmapDecode()
        }
        if (result != null) {
          if (isFinal) {
            bitmapKey?.let { MediaBitmapCache.put(it, result) }
          } else {
            bitmapKey?.let { MediaBitmapCache.putPreview(it, result) }
          }
        }
        if (result != null && imageReceiver.setImageBitmapByKey(requestedIdentity, requestGuid, result, isFinal)) {
          invalidate()
        }
      }
    }
    cancelDecode = MediaBitmapLoader.requestVisible(
      context, path, video, current?.fileUri, current?.videoPosterUri, current?.mediaFileId, callback,
    )
  }

  /** Start only after RecyclerView attaches this row; offscreen history stays cold. */
  private fun startVisibleBitmapDecode() {
    if (bitmapDecodeRequested) return
    val current = message ?: return
    val key = bitmapKey ?: return
    bitmapDecodeRequested = true
    decodeAsync(key, current.mediaKind == "video", current.id)
  }
  private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
  private fun sp(v: Float) = chatTextPx(resources, v)
}

internal class BubbleRowView(context: Context) : LinearLayout(context) {
  private val maxBubbleWidth =
    (resources.displayMetrics.widthPixels * 0.72f).toInt().coerceAtLeast(dp(120))
  /** Inline image capped at ~50% screen width (Telegram-ish). */
  private val maxImageWidth =
    (resources.displayMetrics.widthPixels * 0.5f).toInt().coerceAtLeast(dp(120))
  private val maxImageHeight = (resources.displayMetrics.heightPixels * 0.4f).toInt()

  private val avatarSize = dp(36)
  private val startAvatar = makeAvatar()
  private val endAvatar = makeAvatar()

  private val bubble = object : LinearLayout(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
      val capped = MeasureSpec.makeMeasureSpec(maxBubbleWidth, MeasureSpec.AT_MOST)
      super.onMeasure(capped, heightMeasureSpec)
    }
  }.apply {
    orientation = LinearLayout.VERTICAL
    val padH = dp(12)
    val padV = dp(8)
    setPadding(padH, padV, padH, padV)
  }

  /** Peer nickname painted ABOVE the bubble (Telegram layout), outside it. */
  private val nickname = TextView(context).apply {
    setTextSize(TypedValue.COMPLEX_UNIT_PX, chatTextPx(resources, 12f))
    paint.isFakeBoldText = true
    maxLines = 1
  }

  /** Vertical column: nickname (optional) stacked above the bubble. */
  private val column = LinearLayout(context).apply {
    orientation = LinearLayout.VERTICAL
  }

  private val quote = LinearLayout(context).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(dp(8), dp(6), dp(8), dp(6))
  }
  private val quoteSender = TextView(context).apply {
    setTextSize(TypedValue.COMPLEX_UNIT_PX, chatTextPx(resources, 11f))
    paint.isFakeBoldText = true
  }
  private val quotePreview = TextView(context).apply {
    setTextSize(TypedValue.COMPLEX_UNIT_PX, chatTextPx(resources, 12f))
    maxLines = 2
  }
  private val quoteTime = TextView(context).apply {
    setTextSize(TypedValue.COMPLEX_UNIT_PX, chatTextPx(resources, 10f))
    visibility = View.GONE
  }

  /** Inline image with rounded corners; tap opens the full-screen viewer. */
  private val imageView = ImageView(context).apply {
    adjustViewBounds = true
    scaleType = ImageView.ScaleType.FIT_CENTER
    maxWidth = maxImageWidth
    maxHeight = maxImageHeight
    clipToOutline = true
    outlineProvider = object : ViewOutlineProvider() {
      override fun getOutline(view: View, outline: Outline) {
        outline.setRoundRect(0, 0, view.width, view.height, dp(6).toFloat())
      }
    }
    visibility = View.GONE
    isClickable = true
    isFocusable = true
  }
  private var boundImageUri: String? = null
  private var boundImageMessageId: String? = null
  private var boundFileThumbUri: String? = null

  private val fileRow = LinearLayout(context).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
  }
  private val fileThumb = ImageView(context).apply {
    scaleType = ImageView.ScaleType.CENTER_CROP
    visibility = View.GONE
    clipToOutline = true
    outlineProvider = object : ViewOutlineProvider() {
      override fun getOutline(view: View, outline: Outline) {
        outline.setRoundRect(0, 0, view.width, view.height, dp(8).toFloat())
      }
    }
  }
  private val fileTextCol = LinearLayout(context).apply {
    orientation = LinearLayout.VERTICAL
  }
  private val fileGlyph = TextView(context).apply {
    setTextSize(TypedValue.COMPLEX_UNIT_PX, chatTextPx(resources, 22f))
    gravity = Gravity.CENTER
  }
  private val fileName = TextView(context).apply {
    setTextSize(TypedValue.COMPLEX_UNIT_PX, chatTextPx(resources, 14f))
    paint.isFakeBoldText = true
    maxLines = 2
  }
  private val fileSubtitle = TextView(context).apply {
    setTextSize(TypedValue.COMPLEX_UNIT_PX, chatTextPx(resources, 12f))
    maxLines = 1
    visibility = View.GONE
  }

  private val body = TextView(context).apply {
    setTextSize(TypedValue.COMPLEX_UNIT_PX, chatTextPx(resources, 15f))
    setLineSpacing(dp(2).toFloat(), 1f)
  }
  /** Bottom information bar deliberately sits outside the colored bubble. */
  private val meta = LinearLayout(context).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
  }
  private val metaText = TextView(context).apply {
    setTextSize(TypedValue.COMPLEX_UNIT_PX, chatTextPx(resources, 12f))
  }

  init {
    orientation = HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    // Clip the column slide-in so it never paints past the row edge (edge overflow).
    clipChildren = true
    clipToPadding = true
    val h = dp(12)
    val v = dp(4)
    setPadding(h, v, h, v)
    layoutParams = RecyclerView.LayoutParams(
      ViewGroup.LayoutParams.MATCH_PARENT,
      ViewGroup.LayoutParams.WRAP_CONTENT,
    )

    quote.addView(quoteSender)
    quote.addView(quotePreview)
    quote.addView(quoteTime)

    fileTextCol.addView(fileName, lpMatch())
    fileTextCol.addView(fileSubtitle, lpMatch(top = dp(2)))
    fileRow.addView(
      fileThumb,
      LayoutParams(dp(56), dp(56)).apply { marginEnd = dp(10) },
    )
    fileRow.addView(
      fileGlyph,
      LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
      ).apply { marginEnd = dp(8) },
    )
    fileRow.addView(
      fileTextCol,
      LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
    )

    // The bubble naturally adopts whichever is wider: quote or new message.
    // MATCH_PARENT here forces every reply bubble to the max width instead.
    bubble.addView(quote, lpWrap(bottom = dp(6)))
    bubble.addView(
      imageView,
      LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
      ).apply { bottomMargin = dp(4) },
    )
    bubble.addView(fileRow, lpMatch(bottom = dp(4)))
    bubble.addView(body, lpWrap())
    meta.addView(metaText, LinearLayout.LayoutParams(
      ViewGroup.LayoutParams.WRAP_CONTENT,
      ViewGroup.LayoutParams.WRAP_CONTENT,
    ))

    column.addView(nickname, lpWrap(bottom = dp(2)))
    column.addView(
      bubble,
      LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
      ),
    )
    column.addView(meta, lpWrap(top = dp(4)))

    val startLp = LayoutParams(avatarSize, avatarSize).apply {
      gravity = Gravity.CENTER_VERTICAL
      marginEnd = dp(8)
    }
    val endLp = LayoutParams(avatarSize, avatarSize).apply {
      gravity = Gravity.CENTER_VERTICAL
      marginStart = dp(8)
    }
    addView(startAvatar, startLp)
    addView(
      column,
      LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
      ),
    )
    addView(endAvatar, endLp)
  }

  private fun makeAvatar(): ImageView =
    ImageView(context).apply {
      scaleType = ImageView.ScaleType.CENTER_CROP
      clipToOutline = true
      outlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
          outline.setOval(0, 0, view.width, view.height)
        }
      }
      visibility = View.GONE
    }

  private fun bindAvatar(view: ImageView, message: ChatThreadMessage) {
    view.setImageBitmap(AvatarBitmapCache.get(view.resources, message.avatarId))
    view.visibility = View.VISIBLE
  }

  fun bind(
    message: ChatThreadMessage,
    colors: ThreadColors,
    groupMode: Boolean = false,
    onImagePress: (String, String, Float, Float, Float, Float) -> Unit =
      { _, _, _, _, _, _ -> },
    onFilePress: (id: String, uri: String, mime: String?, fileName: String?, isVideo: Boolean) -> Unit =
      { _, _, _, _, _ -> },
    onAvatarPress: (AvatarTap) -> Unit = { _ -> },
    onQuotePress: (targetId: String) -> Unit = { _ -> },
  ) {
    val mine = message.mine
    gravity = if (mine) Gravity.END or Gravity.CENTER_VERTICAL else Gravity.START or Gravity.CENTER_VERTICAL
    column.gravity = if (mine) Gravity.END else Gravity.START

    val showAvatar = !mine && message.showAvatar
    val avatarView = if (mine) endAvatar else startAvatar
    if (showAvatar) {
      if (mine) {
        startAvatar.visibility = View.GONE
        bindAvatar(endAvatar, message)
      } else {
        endAvatar.visibility = View.GONE
        bindAvatar(startAvatar, message)
      }
      val identityId = message.senderIdentityId?.trim().orEmpty()
      if (identityId.isNotEmpty()) {
        avatarView.isClickable = true
        avatarView.setOnClickListener { onAvatarPress(avatarTap(avatarView, RectF(0f, 0f, avatarView.width.toFloat(), avatarView.height.toFloat()), message)) }
      } else {
        avatarView.isClickable = false
        avatarView.setOnClickListener(null)
      }
    } else {
      startAvatar.visibility = if (mine) View.GONE else View.INVISIBLE
      endAvatar.visibility = if (mine) View.INVISIBLE else View.GONE
    }

    // Image / non-image file rows drop the chat-bubble chrome (Chats parity):
    // transparent background + zero padding so the image / file card floats and
    // the meta line renders below it, outside any colored bubble.
    val imageUri = message.imageUri?.trim().orEmpty()
    val hasImage = imageUri.isNotEmpty()
    val isFileCard = message.kind == "file" && !hasImage
    val bareBubble = hasImage || isFileCard
    val bubbleColor = if (mine) colors.bubbleMine else colors.bubbleTheirs
    if (bareBubble) {
      bubble.background = null
      bubble.setPadding(0, 0, 0, 0)
    } else {
      bubble.background =
        GradientDrawable().apply {
          cornerRadius = dp(16).toFloat()
          setColor(bubbleColor)
        }
      bubble.setPadding(dp(12), dp(8), dp(12), dp(8))
    }

    val label = message.sender?.trim().orEmpty()
    val showNick = groupMode && !mine && message.senderHeaderVisible
    if (showNick) {
      nickname.visibility = View.VISIBLE
      nickname.text =
        label.ifEmpty {
          message.avatarLabel?.trim().orEmpty().ifEmpty { "Peer" }
        }
      nickname.setTextColor(colors.sender)
    } else {
      nickname.visibility = View.GONE
    }

    val qSender = message.quoteSender?.trim().orEmpty()
    val qPreview = message.quotePreview?.trim().orEmpty()
    if (qSender.isNotEmpty() || qPreview.isNotEmpty()) {
      quote.visibility = View.VISIBLE
      val quoteBg =
        ColorUtils.withAlpha(
          if (mine) 0xFFFFFFFF.toInt() else colors.border,
          if (mine) 0.18f else 0.35f,
        )
      quote.background =
        GradientDrawable().apply {
          cornerRadius = dp(8).toFloat()
          setColor(quoteBg)
        }
      quoteSender.text = qSender.ifEmpty { "Reply" }
      quoteSender.setTextColor(
        if (mine) ColorUtils.withAlpha(colors.bubbleMineText, 0.9f) else colors.sender,
      )
      quotePreview.text = qPreview
      quotePreview.setTextColor(
        if (mine) ColorUtils.withAlpha(colors.bubbleMineText, 0.75f) else colors.textSecondary,
      )
      val qTime = message.quoteTime?.trim().orEmpty()
      quoteTime.visibility = if (qTime.isEmpty()) View.GONE else View.VISIBLE
      quoteTime.text = qTime
      quoteTime.setTextColor(
        if (mine) ColorUtils.withAlpha(colors.bubbleMineText, 0.65f) else colors.textSecondary,
      )
      val quoteId = message.quoteMessageId?.trim().orEmpty()
      quote.isClickable = quoteId.isNotEmpty()
      quote.setOnClickListener(if (quoteId.isNotEmpty()) View.OnClickListener { onQuotePress(quoteId) } else null)
    } else {
      quote.visibility = View.GONE
      quote.isClickable = false
      quote.setOnClickListener(null)
    }

    if (hasImage) {
      // Inline image bubble — glyph card is redundant, hide it.
      fileRow.visibility = View.GONE
      imageView.visibility = View.VISIBLE
      if (boundImageUri != imageUri || boundImageMessageId != message.id) {
        boundImageUri = imageUri
        boundImageMessageId = message.id
        val path = imageUri.removePrefix("file://")
        val cached = MediaBitmapCache.get(path)
        imageView.setImageBitmap(cached)
        if (cached == null) {
          LegacyMediaDecoder.executor.execute {
            val decoded = MediaBitmapCache.load(context, path)
            post {
              if (boundImageUri == imageUri && boundImageMessageId == message.id && decoded != null) {
                imageView.setImageBitmap(decoded)
              }
            }
          }
        }
      }
      imageView.setOnClickListener {
        val location = IntArray(2)
        imageView.getLocationOnScreen(location)
        onImagePress(
          message.id,
          imageUri,
          location[0].toFloat(),
          location[1].toFloat(),
          imageView.width.toFloat().coerceAtLeast(1f),
          imageView.height.toFloat().coerceAtLeast(1f),
        )
      }
      // Long-press must reach the row menu (Reply/Copy), not stop on the image.
      imageView.isLongClickable = true
      imageView.isHapticFeedbackEnabled = false
      imageView.setOnLongClickListener {
        (this as View).performLongClick()
        true
      }
    } else {
      imageView.visibility = View.GONE
      imageView.setImageDrawable(null)
      imageView.setOnClickListener(null)
      imageView.setOnLongClickListener(null)
      boundImageUri = null
      boundImageMessageId = null
    }

    if (isFileCard) {
      fileRow.visibility = View.VISIBLE
      fileRow.background =
        GradientDrawable().apply {
          cornerRadius = dp(16).toFloat()
          setColor(if (mine) outgoingBubbleColor(colors, message.isQueued()) else colors.bubbleTheirs)
        }
      fileRow.setPadding(dp(12), dp(10), dp(12), dp(10))
      fileName.text = message.fileName ?: "File"
      val fileForeground = if (mine && !message.isQueued()) colors.bubbleMineText else colors.bubbleTheirsText
      fileName.setTextColor(fileForeground)
      val sub = message.fileSubtitle?.trim().orEmpty()
      if (sub.isNotEmpty()) {
        fileSubtitle.visibility = View.VISIBLE
        fileSubtitle.text = sub
        fileSubtitle.setTextColor(if (mine && !message.isQueued())
          androidx.core.graphics.ColorUtils.blendARGB(colors.bubbleMineText, colors.bubbleMine, .30f) else colors.textSecondary)
      } else {
        fileSubtitle.visibility = View.GONE
      }

      val fileUri = message.fileUri?.trim().orEmpty()
      // JS creates a cached poster off the RecyclerView bind path. Some device
      // codecs cannot be read by MediaMetadataRetriever, so retain it only as a
      // best-effort fallback for older messages without a poster. Decoding is
      // always off the UI thread so frame extraction cannot block row paint.
      val posterUri = message.videoPosterUri?.trim().orEmpty()
      val thumbSource = if (posterUri.isNotEmpty()) posterUri else fileUri
      if (message.mediaKind == "video" && thumbSource.isNotEmpty()) {
        if (boundFileThumbUri != thumbSource) {
          boundFileThumbUri = thumbSource
          fileThumb.visibility = View.GONE
          fileThumb.setImageDrawable(null)
          fileGlyph.visibility = View.VISIBLE
          fileGlyph.text = message.fileGlyph ?: mediaGlyph(message)
          fileGlyph.setTextColor(fileForeground)
          LegacyMediaDecoder.executor.execute {
            val decoded = if (posterUri.isNotEmpty()) {
              decodeSampledImage(posterUri.removePrefix("file://"))
            } else {
              decodeVideoFrame(fileUri)
            }
            post {
              if (boundFileThumbUri == thumbSource && decoded != null) {
                fileThumb.setImageBitmap(decoded)
                fileThumb.visibility = View.VISIBLE
                fileGlyph.visibility = View.GONE
              }
            }
          }
        }
      } else {
        boundFileThumbUri = null
        fileThumb.visibility = View.GONE
        fileThumb.setImageDrawable(null)
      }
      if (message.mediaKind == "video" && boundFileThumbUri == thumbSource && fileThumb.drawable != null) {
        fileThumb.visibility = View.VISIBLE
        fileGlyph.visibility = View.GONE
      } else {
        fileGlyph.visibility = View.VISIBLE
        fileGlyph.text = message.fileGlyph ?: mediaGlyph(message)
        fileGlyph.setTextColor(fileForeground)
      }

      fileRow.isClickable = fileUri.isNotEmpty()
      if (fileUri.isNotEmpty()) {
        fileRow.setOnClickListener {
          onFilePress(
            message.id,
            fileUri,
            message.fileMime,
            message.fileName,
            message.mediaKind == "video",
          )
        }
      } else {
        fileRow.setOnClickListener(null)
      }
      fileRow.isLongClickable = true
      fileRow.isHapticFeedbackEnabled = false
      fileRow.setOnLongClickListener {
        (this as View).performLongClick()
        true
      }
    } else if (!hasImage) {
      fileRow.visibility = View.GONE
      fileRow.background = null
      fileRow.setOnClickListener(null)
      fileRow.setOnLongClickListener(null)
      fileThumb.setImageDrawable(null)
    }

    body.text = message.text
    body.setTextColor(if (mine) colors.bubbleMineText else colors.bubbleTheirsText)
    body.visibility = if (message.text.isBlank()) View.GONE else View.VISIBLE

    val metaText = messageMeta(message)
    if (metaText.isEmpty()) {
      meta.visibility = View.GONE
    } else {
      meta.visibility = View.VISIBLE
      this.metaText.text = stableMetaText(metaText.removePrefix("↻ "))
      // The bar is outside the bubble, therefore always use the surface's
      // secondary color (including media cards with no bubble background).
      this.metaText.setTextColor(colors.textSecondary)
    }
  }

  fun bubbleAnchor(): View = bubble

  /** Decode with inSampleSize so large photos don't OOM / jank the bind. */
  private fun decodeSampledImage(path: String): android.graphics.Bitmap? {
    return try {
      val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
      BitmapFactory.decodeFile(path, bounds)
      if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
      var sample = 1
      val target = maxImageWidth.coerceAtLeast(1)
      while (bounds.outWidth / (sample * 2) >= target) {
        sample *= 2
      }
      BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
    } catch (_: Throwable) {
      null
    }
  }

  /** Representative video frame for inline file cards (best-effort). */
  private fun decodeVideoFrame(uriString: String): android.graphics.Bitmap? {
    if (uriString.isBlank()) return null
    val retriever = MediaMetadataRetriever()
    return try {
      if (uriString.startsWith("content://")) {
        retriever.setDataSource(context, android.net.Uri.parse(uriString))
      } else {
        retriever.setDataSource(uriString.removePrefix("file://"))
      }
      val frame = retriever.getFrameAtTime(500_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
      if (frame == null) return null
      val tw = dp(56)
      val scale = tw.toFloat() / frame.width.coerceAtLeast(1)
      if (scale >= 0.95f) {
        frame
      } else {
        android.graphics.Bitmap.createScaledBitmap(
          frame,
          tw,
          (frame.height * scale).toInt().coerceAtLeast(1),
          true,
        ).also {
          if (it !== frame) frame.recycle()
        }
      }
    } catch (_: Throwable) {
      null
    } finally {
      try {
        retriever.release()
      } catch (_: Throwable) {
      }
    }
  }

  private fun mediaGlyph(message: ChatThreadMessage): String =
    when (message.mediaKind) {
      "image" -> "🖼"
      "video" -> "🎬"
      "audio" -> "🎵"
      else -> "📎"
    }

  private fun lpWrap(top: Int = 0, bottom: Int = 0) =
    LinearLayout.LayoutParams(
      ViewGroup.LayoutParams.WRAP_CONTENT,
      ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply {
      topMargin = top
      bottomMargin = bottom
    }

  private fun lpMatch(top: Int = 0, bottom: Int = 0) =
    LinearLayout.LayoutParams(
      ViewGroup.LayoutParams.MATCH_PARENT,
      ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply {
      topMargin = top
      bottomMargin = bottom
    }

  private fun dp(value: Int): Int =
    TypedValue.applyDimension(
      TypedValue.COMPLEX_UNIT_DIP,
      value.toFloat(),
      resources.displayMetrics,
    ).toInt()
}

internal object ColorUtils {
  fun withAlpha(color: Int, alpha: Float): Int {
    val a = (alpha.coerceIn(0f, 1f) * 255).toInt()
    return (color and 0x00FFFFFF) or (a shl 24)
  }
}

private object LegacyMediaDecoder {
  val executor = java.util.concurrent.Executors.newFixedThreadPool(2)
}

/** Small process-wide cache: resource avatars are immutable and shared by all rows. */
internal object AvatarBitmapCache {
  private val masks = HashMap<Int, Bitmap>()
  private val rendered = HashMap<Int, Bitmap>()
  private var surface = Color.rgb(191, 217, 247)
  private var ink = Color.rgb(23, 57, 88)

  /** The bundled images contain alpha coverage only. Keep one rendered copy per avatar and theme. */
  @Synchronized
  fun setPalette(palette: org.json.JSONObject) {
    fun color(key: String, fallback: Int): Int =
      runCatching { Color.parseColor(palette.optString(key)) }.getOrDefault(fallback)
    if (!palette.has("background") || !palette.has("backgroundSelected")) return
    val background = color("background", surface)
    val nextSurface = color("backgroundSelected", surface)
    val luminance = (Color.red(background) * 299 + Color.green(background) * 587 + Color.blue(background) * 114) / 1000
    val nextInk = if (luminance < 110) color("tint", ink) else color("text", ink)
    if (surface != nextSurface || ink != nextInk) {
      surface = nextSurface
      ink = nextInk
      rendered.clear()
    }
  }

  @Synchronized
  fun get(resources: Resources, avatarId: Int?): Bitmap? {
    val resId = when (avatarId) {
      2 -> R.drawable.avatar_2
      3 -> R.drawable.avatar_3
      else -> R.drawable.avatar_1
    }
    rendered[resId]?.let { return it }
    val mask = masks[resId] ?: runCatching { BitmapFactory.decodeResource(resources, resId) }
      .getOrNull()?.also { masks[resId] = it } ?: return null
    val result = Bitmap.createBitmap(mask.width, mask.height, Bitmap.Config.ARGB_8888)
    val canvas = android.graphics.Canvas(result)
    canvas.drawColor(surface)
    val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG)
    paint.colorFilter = android.graphics.PorterDuffColorFilter(ink, android.graphics.PorterDuff.Mode.SRC_IN)
    canvas.drawBitmap(mask, 0f, 0f, paint)
    rendered[resId] = result
    return result
  }
}

/** Bounded cache shared by media cells; avoids decoding again while scrolling back. */
internal object MediaBitmapCache {
  private const val MAX_BYTES = 24 * 1024 * 1024
  private const val PREVIEW_MAX_BYTES = 12 * 1024 * 1024
  private val cache = object : LruCache<String, Bitmap>(MAX_BYTES) {
    override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
  }
  private val previewCache = object : LruCache<String, Bitmap>(PREVIEW_MAX_BYTES) {
    override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
  }

  fun cacheKey(uri: String): String = uri.trim().removePrefix("file://")

  @Synchronized fun get(key: String): Bitmap? = cache.get(cacheKey(key))
  @Synchronized fun put(key: String, value: Bitmap) { cache.put(cacheKey(key), value) }
  @Synchronized fun getPreview(key: String): Bitmap? = previewCache.get(cacheKey(key))
  @Synchronized fun putPreview(key: String, value: Bitmap) { previewCache.put(cacheKey(key), value) }

  fun persistentPreviewFile(context: Context, fileId: String): File? {
    val safeId = fileId.trim().replace(Regex("[^A-Za-z0-9_-]"), "").take(96)
    if (safeId.isBlank()) return null
    return File(File(context.cacheDir, "chat-media-thumbnails"), "$safeId.png")
  }

  /**
   * Telegram's cells keep a local thumbnail attached to the message while the
   * display bitmap is decoded. Cache that tiny first-paint image on disk so a
   * cold Android process does not show an empty gray tile before decoding.
   */
  fun getPersistentPreview(context: Context, fileId: String): Bitmap? {
    val key = "chat-thumb:$fileId"
    getPreview(key)?.let { return it }
    val file = persistentPreviewFile(context, fileId) ?: return null
    if (!file.isFile) return null
    val bitmap = runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull() ?: return null
    putPreview(key, bitmap)
    return bitmap
  }

  /** Generate a bounded local thumb during Chats' background warm pass. */
  fun preparePersistentPreview(context: Context, fileId: String, uri: String): Bitmap? {
    getPersistentPreview(context, fileId)?.let { return it }
    val source = loadPreview(context, uri) ?: return null
    return persistPreview(context, fileId, source)
  }

  fun preparePersistentVideoPreview(context: Context, fileId: String, uri: String): Bitmap? {
    getPersistentPreview(context, fileId)?.let { return it }
    val source = getPreview(uri) ?: MediaBitmapLoader.decodeVideoFrame(context, uri) ?: return null
    return persistPreview(context, fileId, source)
  }

  private fun persistPreview(context: Context, fileId: String, source: Bitmap): Bitmap? {
    val maxSide = 512
    val scale = minOf(1f, maxSide / source.width.toFloat(), maxSide / source.height.toFloat())
    val thumb = if (scale >= 1f) source else Bitmap.createScaledBitmap(
      source,
      (source.width * scale).toInt().coerceAtLeast(1),
      (source.height * scale).toInt().coerceAtLeast(1),
      true,
    )
    val file = persistentPreviewFile(context, fileId) ?: return thumb
    return try {
      file.parentFile?.mkdirs()
      val temp = File.createTempFile(file.name, ".tmp", file.parentFile)
      // PNG keeps transparent image edges intact. JPEG turned transparent
      // pixels black, which looked like a brief dark/white flash on decode.
      val saved = temp.outputStream().use { thumb.compress(Bitmap.CompressFormat.PNG, 0, it) }
      if (saved && temp.length() > 0) {
        // Same-directory rename publishes complete pixels atomically. Separate
        // temp files prevent concurrent prewarm/session decoders corrupting one
        // another's thumbnail before publication.
        if (!temp.renameTo(file)) temp.delete()
      } else {
        temp.delete()
      }
      putPreview("chat-thumb:$fileId", thumb)
      thumb
    } catch (_: Exception) {
      thumb
    }
  }

  /** Decode a smaller first-paint bitmap before the display-quality image. */
  fun loadPreview(context: Context, uri: String): Bitmap? {
    val path = cacheKey(uri)
    getPreview(path)?.let { return it }
    val decoded = try {
      fun decode(options: BitmapFactory.Options): Bitmap? =
        if (path.startsWith("content://")) {
          context.contentResolver.openInputStream(Uri.parse(path))?.use {
            BitmapFactory.decodeStream(it, null, options)
          }
        } else BitmapFactory.decodeFile(path, options)
      val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
      decode(bounds)
      if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
      val target = (context.resources.displayMetrics.widthPixels * .48f).toInt().coerceAtLeast(240)
      var sample = 1
      while (maxOf(bounds.outWidth, bounds.outHeight) / sample > target * 2) sample *= 2
      decode(BitmapFactory.Options().apply { inSampleSize = sample })
    } catch (_: Exception) {
      null
    } ?: return null
    val orientation = try {
      if (path.startsWith("content://")) {
        context.contentResolver.openInputStream(Uri.parse(path))?.use { ExifInterface(it) }
      } else ExifInterface(path)
    } catch (_: Exception) { null }
    val rotation = orientation?.rotationDegrees ?: 0
    val flipped = orientation?.isFlipped == true
    val oriented = if (rotation == 0 && !flipped) decoded else try {
      val matrix = Matrix().apply {
        if (rotation != 0) postRotate(rotation.toFloat())
        if (flipped) postScale(-1f, 1f)
      }
      Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        .also { if (it !== decoded && !decoded.isRecycled) decoded.recycle() }
    } catch (_: Exception) { decoded }
    putPreview(path, oriented)
    return oriented
  }

  /** Decode once before navigation or on bind, using the same cache key. */
  fun load(context: Context, uri: String): Bitmap? {
    val path = cacheKey(uri)
    get(path)?.let { return it }
    val decoded = try {
      fun decode(options: BitmapFactory.Options): Bitmap? =
        if (path.startsWith("content://")) {
          context.contentResolver.openInputStream(android.net.Uri.parse(path))?.use {
            BitmapFactory.decodeStream(it, null, options)
          }
        } else BitmapFactory.decodeFile(path, options)
      val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
      decode(bounds)
      val target = (context.resources.displayMetrics.widthPixels * .62f).toInt().coerceAtLeast(1)
      var sample = 1
      while (maxOf(bounds.outWidth, bounds.outHeight) / sample > target * 2) sample *= 2
      decode(BitmapFactory.Options().apply { inSampleSize = sample })
    } catch (_: Exception) {
      null
    }
    val oriented = decoded?.let { bitmap ->
      val orientation = try {
        if (path.startsWith("content://")) {
          context.contentResolver.openInputStream(android.net.Uri.parse(path))?.use { ExifInterface(it) }
        } else {
          ExifInterface(path)
        }
      } catch (_: Exception) {
        null
      }
      val rotation = orientation?.rotationDegrees ?: 0
      val flipped = orientation?.isFlipped == true
      if (rotation == 0 && !flipped) bitmap else try {
        val matrix = Matrix().apply {
          if (rotation != 0) postRotate(rotation.toFloat())
          if (flipped) postScale(-1f, 1f)
        }
        Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
          .also { if (it !== bitmap && !bitmap.isRecycled) bitmap.recycle() }
      } catch (_: Exception) {
        bitmap
      }
    }
    oriented?.let { put(path, it) }
    return oriented
  }
}

/** Shared, deduplicated native media decode queue for chat message cells. */
internal object MediaBitmapLoader {
  private val mainHandler = Handler(Looper.getMainLooper())
  private val decodes = MediaDecodeQueue<Bitmap>(
    Executors.newFixedThreadPool(2), { task -> mainHandler.post { task() } },
  )

  // A disk thumbnail must not queue behind two slow video frame extractions.
  private val thumbs = MediaDecodeQueue<Bitmap>(
    Executors.newSingleThreadExecutor(), { task -> mainHandler.post { task() } }, 1,
  )

  fun requestVisible(
    context: Context,
    path: String,
    video: Boolean,
    videoUri: String?,
    posterUri: String?,
    fileId: String?,
    callback: (Bitmap?, Boolean) -> Unit,
  ): () -> Unit {
    val app = context.applicationContext
    val thumbId = fileId?.takeIf { it.isNotBlank() }
    var cancelThumb: (() -> Unit)? = null
    var cancelFull: (() -> Unit)? = null
    fun videoFrame() = requestVideoFrame(app, videoUri?.takeIf { it.isNotBlank() }, posterUri, path, callback, urgent = true)
    if (thumbId != null && MediaBitmapCache.get(path) == null &&
        MediaBitmapCache.getPreview(path) == null && MediaBitmapCache.getPreview("chat-thumb:$thumbId") == null) {
      cancelThumb = thumbs.request(thumbId, true, { thumb, _ ->
        if (thumb == null && video) {
          cancelFull = videoFrame()
        } else if (thumb != null && MediaBitmapCache.get(path) == null) {
          MediaBitmapCache.putPreview(path, thumb)
          if (video) MediaBitmapCache.put(path, thumb)
          callback(thumb, video)
        } else if (video) {
          cancelFull = videoFrame()
        }
      }) { MediaBitmapCache.getPersistentPreview(app, thumbId) }
    }
    if (!video) cancelFull = requestImage(app, path, false, callback, urgent = true)
    else if (cancelThumb == null) cancelFull = videoFrame()
    return { cancelThumb?.invoke(); cancelFull?.invoke() }
  }

  // Bind memory hits in the same frame. Disk and decoder work stays on the pool.
  private fun deliverCached(bitmap: Bitmap, finalFrame: Boolean, callback: (Bitmap?, Boolean) -> Unit) {
    if (Looper.myLooper() == Looper.getMainLooper()) callback(bitmap, finalFrame)
    else mainHandler.post { callback(bitmap, finalFrame) }
  }

  /**
   * Video cells use the poster as a stable first layer and the extracted video
   * frame as the final layer. This mirrors Telegram's ImageReceiver contract:
   * a thumbnail remains visible while the main media becomes ready.
   */
  fun requestVideoFrame(
    context: Context,
    videoUri: String?,
    posterUri: String?,
    cacheUri: String,
    callback: (Bitmap?, Boolean) -> Unit,
    urgent: Boolean = false,
  ): () -> Unit {
    val cacheKey = MediaBitmapCache.cacheKey(cacheUri)
    val posterPath = posterUri?.takeIf { it.isNotBlank() }
    MediaBitmapCache.get(cacheKey)?.let { cached ->
      deliverCached(cached, true, callback)
      return {}
    }
    val cachedPoster = MediaBitmapCache.getPreview(cacheKey) ?: posterPath?.let {
      MediaBitmapCache.get(it) ?: MediaBitmapCache.getPreview(it)
    }
    cachedPoster?.let { preview ->
      MediaBitmapCache.put(cacheKey, preview)
      deliverCached(preview, true, callback)
      return {}
    }

    val requestKey = "video:$cacheKey"
    val appContext = context.applicationContext
    return decodes.request(requestKey, urgent, callback) {
      MediaBitmapCache.get(cacheKey) ?: run {
        val poster = posterPath?.let {
          MediaBitmapCache.loadPreview(appContext, it) ?: MediaBitmapCache.load(appContext, it)
        }
        (poster ?: videoUri?.takeIf { it.isNotBlank() }?.let { decodeVideoFrame(appContext, it) })
          ?.also { MediaBitmapCache.put(cacheKey, it) }
      }
    }
  }

  fun request(context: Context, uri: String, video: Boolean, callback: (Bitmap?, Boolean) -> Unit) =
    requestImage(context, uri, video, callback, urgent = false)

  private fun requestImage(context: Context, uri: String, video: Boolean,
    callback: (Bitmap?, Boolean) -> Unit, urgent: Boolean): () -> Unit {
    val cacheKey = MediaBitmapCache.cacheKey(uri)
    val requestKey = (if (video) "video:" else "image:") + cacheKey
    MediaBitmapCache.get(cacheKey)?.let { cached ->
      deliverCached(cached, true, callback)
      return {}
    }
    val cachedPreview = MediaBitmapCache.getPreview(cacheKey)
    cachedPreview?.let { preview ->
      deliverCached(preview, false, callback)
    }

    val appContext = context.applicationContext
    return decodes.request(requestKey, urgent, callback) { publish ->
      MediaBitmapCache.get(cacheKey) ?: run {
        if (!video && cachedPreview == null) MediaBitmapCache.loadPreview(appContext, uri)?.let(publish)
        (if (video) decodeVideoFrame(appContext, uri) else MediaBitmapCache.load(appContext, uri))
          ?.also { MediaBitmapCache.put(cacheKey, it) }
      }
    }
  }

  fun decodeVideoFrame(context: Context, uri: String): Bitmap? {
    val retriever = MediaMetadataRetriever()
    return try {
      if (uri.startsWith("content://")) {
        retriever.setDataSource(context, Uri.parse(uri))
      } else {
        retriever.setDataSource(MediaBitmapCache.cacheKey(uri))
      }
      val targetWidth = (context.resources.displayMetrics.widthPixels * .62f).toInt().coerceAtLeast(1)
      val targetHeight = (context.resources.displayMetrics.heightPixels * .42f).toInt().coerceAtLeast(1)
      val frame = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
        retriever.getScaledFrameAtTime(
          500_000,
          MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
          targetWidth,
          targetHeight,
        )
      } else {
        retriever.getFrameAtTime(500_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
      } ?: return null
      // Older Android releases lack scaled frame extraction. Bound retained
      // pixels before caching so a 4K video poster cannot occupy the LRU alone.
      val scale = minOf(1f, targetWidth / frame.width.toFloat(), targetHeight / frame.height.toFloat())
      if (scale >= 1f) frame else Bitmap.createScaledBitmap(
        frame,
        (frame.width * scale).toInt().coerceAtLeast(1),
        (frame.height * scale).toInt().coerceAtLeast(1),
        true,
      ).also { if (it !== frame && !frame.isRecycled) frame.recycle() }
    } catch (_: Throwable) {
      null
    } finally {
      runCatching { retriever.release() }
    }
  }
}
