package expo.modules.chatthread

import android.content.Context
import android.graphics.Color
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import java.text.DateFormat
import java.util.Date
import org.json.JSONObject

private const val PAYLOAD_STATUS = "status"
private const val PAYLOAD_LIKES = "likes"
private const val PAYLOAD_EXPANDED = "body"
private const val PAYLOAD_REPLIES = "replies"

/** Native Plaza feed recycling, projection, visible-room observation and SQLite pagination. */
class NativePlazaFeedView(context: Context, private val owner: AppContext) : ExpoView(context, owner) {
  override val shouldUseAndroidLayout = true
  private val onAction by EventDispatcher()
  private val onScrollPosition by EventDispatcher()
  private val onReady by EventDispatcher()
  var actionSink: ((Map<String, Any>) -> Unit)? = null
  var scrollSink: ((Map<String, Any>) -> Unit)? = null
  var readySink: (() -> Unit)? = null
  private var rows = emptyList<JSONObject>()
  private var roots = emptyList<String>()
  private var palette = JSONObject()
  private val expandedText = mutableSetOf<String>()
  private var photoWindow: NativeAttachmentPhoto? = null
  private var menu: android.app.AlertDialog? = null
  private val manager = LinearLayoutManager(context)
  private val rowAdapter = Rows()
  private val feedAnimator = androidx.recyclerview.widget.DefaultItemAnimator().apply {
    supportsChangeAnimations = false
    addDuration = 160L
    moveDuration = 200L
  }
  private val list = RecyclerView(context).apply {
    layoutManager = manager; adapter = rowAdapter
    itemAnimator = feedAnimator
    clipToPadding = false; setPadding(0, dp(12), 0, dp(12))
  }
  private var endRequestedSize = -1
  private var lastScrollAt = 0L
  private var scrollCommand = JSONObject()
  private var lastScrollSequence: String? = null
  private var roomOwnerId = ""
  private var roomId = ""
  private var lastReadKey = ""
  private var targetMessageId = ""
  private var detailRoot = ""
  private var detailSortTop = true
  private val detailExpansion = PlazaThreadExpansion()

  fun setDetailRoot(id: String) {
    if (detailRoot == id) return
    // Detail rows arrive as a snapshot. RecyclerView's add animation otherwise
    // fades each new row in after layout, making the thread appear progressively.
    list.itemAnimator?.endAnimations()
    list.itemAnimator = null
    detailRoot = id
    detailSortTop = true
    detailExpansion.reset()
    renderModel(model, false)
    if (id.isBlank()) list.post { if (detailRoot.isBlank()) list.itemAnimator = feedAnimator }
    list.post { manager.scrollToPositionWithOffset(0, 0) }
    if (roomOwnerId.isNotBlank() && roomId.isNotBlank()) reloadRoomFromNativeStore()
  }
  fun toggleDetailBranch(id: String) {
    if (detailRoot.isBlank() || id.isBlank() || id == detailRoot) return
    val parents = rows.associate { it.optString("id") to it.optJSONObject("quote")?.optString("messageId").orEmpty() }
    detailExpansion.toggle(id, parents)
    renderModel(model, false)
    if (roomOwnerId.isNotBlank() && roomId.isNotBlank()) reloadRoomFromNativeStore()
  }
  private var model = JSONObject()
  private var modelRaw = ""
  private var expandedKey = "[]"
  private val empty = TextView(context).apply {
    gravity = Gravity.CENTER
    textSize = NativeUiStyle.BODY
    accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    setPadding(dp(28), dp(20), dp(28), dp(20))
  }
  private var olderRows = emptyList<JSONObject>()
  private var olderCursor: Pair<Long, String>? = null
  private var roomLoadedFor = ""
  private var reloadQueued = false
  private val knownPostIds = mutableSetOf<String>()
  private var postBaselineReady = false
  private var unseenPostCount = 0
  private var lastFeedDiagnostic = ""
  private val reloadRoomTask = Runnable { reloadQueued = false; reloadRoomFromNativeStore() }
  init {
    val frame = android.widget.FrameLayout(context); frame.addView(list, android.widget.FrameLayout.LayoutParams(-1, -1)); frame.addView(empty, android.widget.FrameLayout.LayoutParams(-1, -1)); addView(frame, ViewGroup.LayoutParams(-1, -1))
    list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
      override fun onScrolled(view: RecyclerView, dx: Int, dy: Int) {
        val now = android.os.SystemClock.uptimeMillis()
        val offset = view.computeVerticalScrollOffset() / resources.displayMetrics.density
        if (now - lastScrollAt >= 80 || !view.canScrollVertically(-1)) {
          lastScrollAt = now
          val event = mapOf("offset" to offset)
          val sink = scrollSink
          if (sink != null) sink(event) else onScrollPosition(event)
        }
        if (offset <= 40f && unseenPostCount > 0) {
          unseenPostCount = 0
          dispatchAction(mapOf("action" to "new-post-count", "count" to 0))
        }
        if (rows.isNotEmpty() && manager.findLastVisibleItemPosition() >= rows.size - 4 && endRequestedSize != rows.size) {
          endRequestedSize = rows.size
          if (roomOwnerId.isNotBlank() && roomId.isNotBlank()) loadOlderFromNative()
          else dispatchAction(mapOf("action" to "older", "id" to ""))
        }
      }
    })
  }
  fun setModel(raw: String?) {
    val nextRaw = raw ?: "{}"
    if (nextRaw == modelRaw) return
    modelRaw = nextRaw
    val previousExpanded = expandedKey
    val nextModel = JSONObject(nextRaw)
    if (!nextModel.has("messages") && model.has("messages")) nextModel.put("messages", model.optJSONArray("messages"))
    if (!nextModel.has("likes") && model.has("likes")) nextModel.put("likes", model.optJSONObject("likes"))
    model = nextModel
    expandedKey = model.optJSONArray("expandedIds")?.toString() ?: "[]"
    val nextPalette = model.optJSONObject("palette") ?: JSONObject(); val paletteChanged = nextPalette.toString() != palette.toString(); palette = nextPalette
    renderModel(model, paletteChanged)
    if (isAttachedToWindow && previousExpanded != expandedKey && roomOwnerId.isNotBlank() && roomId.isNotBlank()) reloadRoomFromNativeStore()
  }
  fun setRoom(ownerId: String?, plazaId: String?, targetId: String? = null) {
    val nextOwner = ownerId?.trim().orEmpty()
    val nextRoom = plazaId?.trim().orEmpty()
    val nextTarget = targetId?.trim().orEmpty()
    val roomChanged = nextOwner != roomOwnerId || nextRoom != roomId
    val targetChanged = nextTarget != targetMessageId
    if (!roomChanged && !targetChanged) return
    if (roomChanged) {
      NativePlazaReadingState.clearIfCurrent(roomOwnerId, roomId)
      roomOwnerId = nextOwner
      roomId = nextRoom
      roomLoadedFor = ""
      expandedKey = "[]"
      knownPostIds.clear()
      postBaselineReady = false
      unseenPostCount = 0
      dispatchAction(mapOf("action" to "new-post-count", "count" to 0))
      if (model.has("messages")) {
        model.put("messages", org.json.JSONArray())
        model.put("likes", JSONObject())
        model.put("expandedIds", org.json.JSONArray())
        renderModel(model, false)
      }
    }
    targetMessageId = nextTarget
    olderRows = emptyList()
    olderCursor = null
    endRequestedSize = -1
    if (targetChanged && !roomChanged) {
      postBaselineReady = false
      unseenPostCount = 0
      dispatchAction(mapOf("action" to "new-post-count", "count" to 0))
    }
    updateNativeReadingTarget()
    if (isAttachedToWindow) reloadRoomFromNativeStore()
  }
  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    updateNativeReadingTarget()
    // The native host can attach the view before setRoom supplies the IDs.
    // Subscribe on attachment regardless of prop ordering.
    NativeChatChanges.subscribe(this, context) {
      if (roomOwnerId.isNotBlank() && roomId.isNotBlank() && !reloadQueued) {
        reloadQueued = true
        postDelayed(reloadRoomTask, 100L)
      }
    }
    reloadRoomFromNativeStore()
  }
  override fun onDetachedFromWindow() {
    NativePlazaReadingState.clearIfCurrent(roomOwnerId, roomId)
    removeCallbacks(reloadRoomTask)
    reloadQueued = false
    NativeChatChanges.unsubscribe(this)
    photoWindow?.close(immediately = true); photoWindow = null; menu?.dismiss(); menu = null
    super.onDetachedFromWindow()
  }
  override fun onWindowVisibilityChanged(visibility: Int) {
    super.onWindowVisibilityChanged(visibility)
    updateNativeReadingTarget()
  }
  override fun onVisibilityChanged(changedView: android.view.View, visibility: Int) {
    super.onVisibilityChanged(changedView, visibility)
    // The Activity stages pages as INVISIBLE and later reveals their parent.
    // Window visibility does not change when that happens.
    if (isAttachedToWindow) post { if (isAttachedToWindow) updateNativeReadingTarget() }
  }
  private fun updateNativeReadingTarget() {
    if (!isAttachedToWindow || !isShown || roomOwnerId.isBlank() || roomId.isBlank()) {
      NativePlazaReadingState.clearIfCurrent(roomOwnerId, roomId)
      lastReadKey = ""
      return
    }
    NativePlazaReadingState.set(roomOwnerId, roomId)
    val readKey = "$roomOwnerId|$roomId"
    if (lastReadKey == readKey) return
    lastReadKey = readKey
    val request = JSONObject().put("ownerId", roomOwnerId).put("plazaId", roomId).toString()
    NativeChatMutations.mutatePlaza(context, "read", request) { _, error ->
      if (error != null) {
        if (lastReadKey == readKey) lastReadKey = ""
        android.util.Log.w("NativePlazaFeed", "Could not clear visible Plaza unread state", error)
      } else {
        val badgeSnapshot = runCatching {
          NativeActivityNoticeRepository.snapshot(NativeChatSessionStore.readDatabase(context), includeNotices = false)
        }.getOrNull()
        val action = mutableMapOf<String, Any>("action" to "read-committed")
        if (badgeSnapshot != null) action["activitySnapshot"] = badgeSnapshot
        dispatchAction(action)
      }
    }
  }
  private fun reloadRoomFromNativeStore() {
    if (!isAttachedToWindow || roomOwnerId.isBlank() || roomId.isBlank()) return
    val expectedOwner = roomOwnerId
    val expectedRoom = roomId
    val expectedTarget = targetMessageId
    val expectedDetail = detailRoot
    val expectedSortTop = detailSortTop
    val expanded = model.optJSONArray("expandedIds") ?: org.json.JSONArray()
    val openBranches = detailExpansion.snapshot()
    val expandedIds = if (expectedDetail.isNotBlank()) listOf(expectedDetail)
      else (0 until expanded.length()).map { expanded.optString(it) }.filter(String::isNotBlank).distinct()
    NativeChatSessionStore.execute {
      val snapshot = runCatching {
        val result = if (expectedTarget.isNotBlank()) {
          val around = NativePlazaRepository.around(context, expectedOwner, expectedRoom, expectedTarget)
          if (around == "null") JSONObject(NativePlazaRepository.roomSnapshot(context, expectedOwner, expectedRoom)).put("targetMissing", true)
          else JSONObject().put("messages", org.json.JSONArray(around)).put("likes", JSONObject(NativePlazaRepository.likeStats(context, expectedOwner, expectedRoom)))
        } else JSONObject(NativePlazaRepository.roomSnapshot(context, expectedOwner, expectedRoom))
        val messages = result.optJSONArray("messages") ?: org.json.JSONArray()
        val oldestTail = (0 until messages.length()).mapNotNull { index ->
          messages.optJSONObject(index)?.let { stored ->
              val packet = runCatching { JSONObject(stored.optString("envelope")) }.getOrNull() ?: return@let null
            packet.optString("messageId").takeIf(String::isNotBlank)?.let { packetId -> stored.optLong("received_at") to packetId }
          }
        }.minWithOrNull(compareBy<Pair<Long, String>> { it.first }.thenBy { it.second })
        val byId = LinkedHashMap<String, JSONObject>()
        for (index in 0 until messages.length()) {
          val stored = messages.optJSONObject(index) ?: continue
          val packet = runCatching { JSONObject(stored.optString("envelope")) }.getOrNull() ?: continue
          val id = packet.optString("messageId").takeIf { it.isNotBlank() } ?: continue
          byId[id] = stored
        }
        if (expectedDetail.isNotBlank() && !byId.containsKey(expectedDetail)) {
          val root = org.json.JSONArray(NativePlazaRepository.byIds(context, expectedOwner, expectedRoom,
            org.json.JSONArray().put(expectedDetail))).optJSONObject(0)
          if (root != null) byId[expectedDetail] = JSONObject()
            .put("envelope", root.optJSONObject("packet")?.toString() ?: "{}")
            .put("local_uri", root.opt("uri") ?: JSONObject.NULL)
            .put("mine", if (root.optBoolean("mine")) 1 else 0)
            .put("status", root.optString("status"))
            .put("received_at", root.optLong("receivedAt"))
            .put("reply_count", root.optInt("replyCount"))
        }
        val pendingParents = java.util.ArrayDeque<String>()
        expandedIds.forEach(pendingParents::addLast)
        val visitedParents = mutableSetOf<String>()
        var loadedReplies = 0
        while (pendingParents.isNotEmpty() && loadedReplies < 500) {
          val parent = pendingParents.removeFirst()
          if (!visitedParents.add(parent)) continue
          val replies = org.json.JSONArray(NativePlazaRepository.feedReplies(context, expectedOwner, expectedRoom, parent,
            500 - loadedReplies, if (expectedDetail.isNotBlank() && parent == expectedDetail) expectedSortTop else null))
          for (index in 0 until replies.length()) {
            val row = replies.optJSONObject(index) ?: continue
            val id = row.optString("id")
            if (id.isBlank()) continue
            loadedReplies++
            if (row.optInt("replyCount") > 0 && (expectedDetail.isBlank() || id in openBranches)) pendingParents.addLast(id)
            byId[id] = JSONObject()
              .put("envelope", row.optJSONObject("packet")?.toString() ?: "{}")
              .put("local_uri", row.opt("uri") ?: JSONObject.NULL)
              .put("mine", if (row.optBoolean("mine")) 1 else 0)
              .put("status", row.optString("status"))
              .put("received_at", row.optLong("receivedAt"))
              .put("reply_count", row.optInt("replyCount"))
          }
        }
        val augmented = org.json.JSONArray()
        byId.values.forEach(augmented::put)
        result.put("messages", augmented)
        result.put("olderCursorTime", oldestTail?.first ?: JSONObject.NULL)
        result.put("olderCursorId", oldestTail?.second ?: JSONObject.NULL)
      }.getOrNull()
      post {
        if (!isAttachedToWindow || expectedOwner != roomOwnerId || expectedRoom != roomId ||
          expectedTarget != targetMessageId || expectedDetail != detailRoot ||
          (expectedDetail.isNotBlank() && expectedSortTop != detailSortTop) || snapshot == null) return@post
        val messages = snapshot.optJSONArray("messages") ?: org.json.JSONArray()
        val normalized = org.json.JSONArray()
        for (index in 0 until messages.length()) {
          val stored = messages.optJSONObject(index) ?: continue
          val packet = runCatching { JSONObject(stored.optString("envelope")) }.getOrNull() ?: continue
          val id = packet.optString("messageId")
          if (id.isBlank()) continue
          normalized.put(JSONObject()
            .put("id", id).put("packet", packet)
            .put("uri", stored.opt("local_uri") ?: JSONObject.NULL)
            .put("mine", stored.optInt("mine") != 0)
            .put("status", stored.optString("status"))
            .put("receivedAt", stored.optLong("received_at"))
            .put("replyCount", stored.optInt("reply_count")))
        }
        val merged = LinkedHashMap<String, JSONObject>()
        olderRows.forEach { merged[it.optString("id")] = it }
        for (index in 0 until normalized.length()) normalized.optJSONObject(index)?.let { merged[it.optString("id")] = it }
        val currentRows = merged.values.toList()
        val currentIds = currentRows.mapNotNull { it.optString("id").takeIf(String::isNotBlank) }
        val incomingPostIds = currentRows.mapNotNull { row ->
          val id = row.optString("id")
          val packet = row.optJSONObject("packet") ?: return@mapNotNull null
          id.takeIf { it.isNotBlank() && !row.optBoolean("mine") && packet.optJSONObject("quote") == null }
        }
        if (!postBaselineReady) {
          knownPostIds.addAll(currentIds)
          postBaselineReady = true
        } else {
          val freshCount = incomingPostIds.count { it !in knownPostIds }
          val byId = currentRows.associateBy { it.optString("id") }
          val rootsToExpand = mutableSetOf<String>()
          for (row in currentRows) {
            val id = row.optString("id")
            if (id in knownPostIds || row.optBoolean("mine")) continue
            var parent = row.optJSONObject("packet")?.optJSONObject("quote")?.optString("messageId").orEmpty()
            if (parent.isBlank()) continue
            val seen = mutableSetOf(id)
            while (parent.isNotBlank() && seen.add(parent)) {
              val parentRow = byId[parent] ?: break
              val next = parentRow.optJSONObject("packet")?.optJSONObject("quote")?.optString("messageId").orEmpty()
              if (next.isBlank()) { rootsToExpand.add(parent); break }
              parent = next
            }
          }
          knownPostIds.addAll(currentIds)
          if (rootsToExpand.isNotEmpty()) post {
            rootsToExpand.forEach { dispatchAction(mapOf("action" to "expand-received-reply", "id" to it)) }
          }
          if (freshCount > 0) {
            if (list.computeVerticalScrollOffset() / resources.displayMetrics.density <= 72f) {
              unseenPostCount = 0
              // renderModel pins the new first row after the diff is applied.
            } else {
              unseenPostCount += freshCount
              dispatchAction(mapOf("action" to "new-post-count", "count" to unseenPostCount))
            }
          }
        }
        model.put("messages", org.json.JSONArray(merged.values))
        model.put("likes", snapshot.optJSONObject("likes") ?: JSONObject())
        olderCursor = if (snapshot.isNull("olderCursorTime") || snapshot.isNull("olderCursorId")) null
          else snapshot.optLong("olderCursorTime") to snapshot.optString("olderCursorId")
        roomLoadedFor = "$expectedOwner|$expectedRoom"
        renderModel(model, false)
        if (snapshot.optBoolean("targetMissing") && expectedTarget.isNotBlank()) {
          dispatchAction(mapOf("action" to "target-missing", "id" to expectedTarget))
        } else if (expectedTarget.isNotBlank()) {
          val targetRoot = rootMessageFor(expectedTarget)
          val position = roots.indexOf(targetRoot)
          if (position >= 0) list.post { manager.scrollToPositionWithOffset(position, (list.height * .25f).toInt()) }
        }
      }
    }
  }
  private fun rootMessageFor(messageId: String): String {
    val byId = rows.associateBy { it.optString("id") }
    var currentId = messageId
    val seen = mutableSetOf(currentId)
    while (true) {
      val current = byId[currentId] ?: return currentId
      val parentId = current.optJSONObject("packet")?.optJSONObject("quote")?.optString("messageId")?.takeIf(String::isNotBlank) ?: return currentId
      if (!seen.add(parentId) || byId[parentId] == null) return currentId
      currentId = parentId
    }
  }
  private fun detailRootRow(row: JSONObject): JSONObject {
    var current = row
    val seen = mutableSetOf(current.optString("id"))
    while (current.optBoolean("reply")) {
      val parent = current.optJSONObject("quote")?.optString("messageId").orEmpty()
      if (parent.isBlank() || !seen.add(parent)) break
      current = rows.firstOrNull { it.optString("id") == parent } ?: break
    }
    return current
  }
  private fun loadOlderFromNative() {
    val cursor = olderCursor ?: return
    val beforeTime = cursor.first
    val beforeId = cursor.second
    val messages = model.optJSONArray("messages") ?: return
    val expectedOwner = roomOwnerId
    val expectedRoom = roomId
    NativeChatSessionStore.execute {
      val older = runCatching { org.json.JSONArray(NativePlazaRepository.feedRowsBefore(context, expectedOwner, expectedRoom, beforeTime, beforeId)) }.getOrNull()
      post {
        if (!isAttachedToWindow || expectedOwner != roomOwnerId || expectedRoom != roomId || older == null || older.length() == 0) return@post
        val merged = LinkedHashMap<String, JSONObject>()
        for (index in 0 until older.length()) older.optJSONObject(index)?.let { row ->
          merged[row.optString("id")] = row
          knownPostIds.add(row.optString("id"))
        }
        val oldestLoaded = (0 until older.length()).mapNotNull { older.optJSONObject(it) }
          .minWithOrNull(compareBy<JSONObject> { it.optLong("receivedAt") }.thenBy { it.optString("id") })
        if (oldestLoaded != null) olderCursor = oldestLoaded.optLong("receivedAt") to oldestLoaded.optString("id")
        olderRows.forEach { merged[it.optString("id")] = it }
        olderRows = merged.values.toList()
        val all = LinkedHashMap<String, JSONObject>()
        olderRows.forEach { all[it.optString("id")] = it }
        for (index in 0 until messages.length()) messages.optJSONObject(index)?.let { all[it.optString("id")] = it }
        model.put("messages", org.json.JSONArray(all.values))
        endRequestedSize = -1
        renderModel(model, false)
      }
    }
  }
  private fun renderModel(model: JSONObject, paletteChanged: Boolean) {
    val next = ArrayList<JSONObject>()
    val nextRoots = ArrayList<String>()
    if (model.has("messages")) {
      projectMessages(model, next, nextRoots)
    } else {
      val values = model.optJSONArray("posts") ?: org.json.JSONArray()
      for (i in 0 until values.length()) {
        val post = values.getJSONObject(i); nextRoots.add(post.getString("id")); next.add(post)
        if (post.optBoolean("expanded")) {
          val replies = post.optJSONArray("replies") ?: continue
          for (j in 0 until replies.length()) next.add(replies.getJSONObject(j))
        }
      }
    }
    val first = manager.findFirstVisibleItemPosition(); val anchor = rows.getOrNull(first)?.optString("id"); val top = manager.findViewByPosition(first)?.top ?: 0
    val wasAtTop = first <= 0 && top >= list.paddingTop - dp(4)
    val newHead = rows.isNotEmpty() && next.firstOrNull()?.optString("id") != rows.firstOrNull()?.optString("id") &&
      next.firstOrNull()?.optString("id")?.let { id -> rows.none { it.optString("id") == id } } == true
    val old = rows
    val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
      override fun getOldListSize() = old.size
      override fun getNewListSize() = next.size
      override fun areItemsTheSame(a: Int, b: Int) = old[a].getString("id") == next[b].getString("id")
      override fun areContentsTheSame(a: Int, b: Int) = !paletteChanged && old[a].toString() == next[b].toString()
      override fun getChangePayload(a: Int, b: Int): Any? {
        if (paletteChanged) return null
        val before = old[a]; val after = next[b]
        val changed = mutableSetOf<String>()
        val keys = before.keys().asSequence().toSet() + after.keys().asSequence().toSet()
        for (key in keys) {
          if (before.opt(key)?.toString() == after.opt(key)?.toString()) continue
          when (key) {
            "status" -> changed.add(PAYLOAD_STATUS)
            "likeCount", "liked", "likeEnabled" -> changed.add(PAYLOAD_LIKES)
            "replyCount", "hasReplies" -> changed.add(PAYLOAD_REPLIES)
            else -> return null
          }
        }
        return changed.takeIf { it.isNotEmpty() }
      }
    })
    rows = next; roots = nextRoots; diff.dispatchUpdatesTo(rowAdapter)
    val diagnostic = "stored=${model.optJSONArray("messages")?.length() ?: 0} roots=${roots.size} rows=${rows.size}"
    if (diagnostic != lastFeedDiagnostic) {
      lastFeedDiagnostic = diagnostic
      android.util.Log.i("PlazaFeed", diagnostic)
    }
    if (wasAtTop && newHead) manager.scrollToPositionWithOffset(0, 0)
    else if (anchor != null && !wasAtTop && oldIdsChanged(old, next)) {
      val position = rows.indexOfFirst { it.optString("id") == anchor }
      if (position >= 0) manager.scrollToPositionWithOffset(position, top - list.paddingTop)
    }
    empty.text = model.optString("empty")
    empty.setTextColor(NativeUiStyle.textOn(color("textSecondary", "#68788E"), color("background", "#DDE7F1")))
    empty.visibility = if (rows.isEmpty()) VISIBLE else GONE
    list.setBackgroundColor(color("background", "#DDE7F1"))
    list.post {
      applyScroll()
      list.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
        override fun onPreDraw(): Boolean {
          if (list.viewTreeObserver.isAlive) list.viewTreeObserver.removeOnPreDrawListener(this)
          if (isAttachedToWindow && (roomOwnerId.isBlank() || roomLoadedFor == "$roomOwnerId|$roomId")) {
            val sink = readySink
            if (sink != null) sink() else onReady(mapOf("ready" to true))
          }
          return true
        }
      })
      list.invalidate()
    }
  }
  private fun oldIdsChanged(old: List<JSONObject>, next: List<JSONObject>): Boolean =
    old.size != next.size || old.indices.any { old[it].optString("id") != next[it].optString("id") }
  /** Android owns Plaza post/reply grouping and display-row projection over the native SQLite read snapshot. */
  private fun projectMessages(model: JSONObject, output: MutableList<JSONObject>, roots: MutableList<String>) {
    val messages = model.optJSONArray("messages") ?: org.json.JSONArray()
    val expanded = model.optJSONArray("expandedIds") ?: org.json.JSONArray()
    val expandedIds = (0 until expanded.length()).map { expanded.optString(it) }.toSet()
    val collapsed = model.optJSONArray("collapsedBranches") ?: org.json.JSONArray()
    val collapsedIds = (0 until collapsed.length()).map { collapsed.optString(it) }.toSet()
    val likes = model.optJSONObject("likes") ?: JSONObject()
    val counts = likes.optJSONObject("counts") ?: JSONObject()
    val mine = likes.optJSONArray("mine") ?: org.json.JSONArray()
    val liked = (0 until mine.length()).map { mine.optString(it) }.toSet()
    val byId = LinkedHashMap<String, JSONObject>()
    for (index in 0 until messages.length()) {
      val row = messages.optJSONObject(index) ?: continue
      val id = row.optString("id")
      if (id.isNotBlank()) byId[id] = row
    }
    // A detail can be rooted at any reply. Show only its direct children;
    // tapping a child opens a new detail rather than expanding it in place.
    if (detailRoot.isNotBlank()) {
      val root = byId[detailRoot] ?: return
      fun withStats(raw: JSONObject, reply: Boolean): JSONObject {
        val id = raw.optString("id")
        return displayRow(raw, reply).put("detail", !reply)
          .put("depth", if (reply) 1 else 0)
          .put("replyCount", raw.optInt("replyCount"))
          .put("likeCount", counts.optInt(id)).put("liked", id in liked)
          .put("likeEnabled", model.optBoolean("likeEnabled"))
      }
      roots.add(detailRoot)
      output.add(withStats(root, false))
      val children = byId.values.filter {
        it.optJSONObject("packet")?.optJSONObject("quote")?.optString("messageId") == detailRoot
      }
      val childCounts = byId.values.mapNotNull { it.optJSONObject("packet")?.optJSONObject("quote")?.optString("messageId") }
        .groupingBy { it }.eachCount()
      fun rank(row: JSONObject): PlazaCommentRank {
        val id = row.optString("id")
        return PlazaCommentRank(id, publicationTime(row), counts.optInt(id),
          maxOf(row.optInt("replyCount"), childCounts[id] ?: 0))
      }
      val order = PlazaCommentRanking.order(detailSortTop)
      children.map { it to rank(it) }.sortedWith { a, b -> order.compare(a.second, b.second) }
        .forEach { output.add(withStats(it.first, true)) }
      return
    }
    fun parent(row: JSONObject): String? {
      val packet = row.optJSONObject("packet") ?: return null
      val quote = packet.optJSONObject("quote") ?: return packet.optString("messageId").takeIf { it.isNotBlank() }
      var current = row
      val seen = mutableSetOf(current.optString("id"))
      while (true) {
        val currentPacket = current.optJSONObject("packet") ?: return null
        val currentQuote = currentPacket.optJSONObject("quote") ?: return currentPacket.optString("messageId").takeIf { it.isNotBlank() }
        val parentId = currentQuote.optString("messageId")
        if (!seen.add(parentId)) return null
        current = byId[parentId] ?: return currentPacket.optString("messageId").takeIf { it.isNotBlank() }
      }
    }
    val groups = LinkedHashMap<String, MutableList<JSONObject>>()
    val orphans = ArrayList<JSONObject>()
    for (row in byId.values) {
      val rootId = parent(row)
      if (rootId == null) orphans.add(row) else groups.getOrPut(rootId) { ArrayList() }.add(row)
    }
    val posts = ArrayList<Pair<JSONObject, List<JSONObject>>>()
    for ((rootId, group) in groups) {
      val root = byId[rootId]
      if (root == null) { orphans.addAll(group); continue }
      posts.add(root to group.filter { it.optString("id") != rootId }.sortedWith(compareBy<JSONObject> { it.optLong("receivedAt") }.thenBy { it.optString("id") }))
    }
    orphans.forEach { posts.add(it to emptyList()) }
    posts.sortWith(compareByDescending<Pair<JSONObject, List<JSONObject>>> { it.first.optLong("receivedAt") }.thenByDescending { it.first.optString("id") })
    for ((rawPost, replies) in posts) {
      val id = rawPost.optString("id")
      if (detailRoot.isNotBlank() && id != detailRoot) continue
      val post = displayRow(rawPost, reply = false)
      val showReplies = detailRoot == id || id in expandedIds
      post.put("expanded", showReplies)
      post.put("detail", detailRoot == id)
      post.put("replyCount", rawPost.optInt("replyCount"))
      post.put("likeCount", counts.optInt(id))
      post.put("liked", id in liked)
      post.put("likeEnabled", model.optBoolean("likeEnabled"))
      val visibleReplies = org.json.JSONArray()
      if (showReplies) {
        val children = replies.groupBy { it.optJSONObject("packet")?.optJSONObject("quote")?.optString("messageId").orEmpty() }
        val pending = java.util.ArrayDeque<Pair<JSONObject, Int>>()
        children[id].orEmpty().asReversed().forEach { pending.addLast(it to 1) }
        val visited = mutableSetOf(id)
        while (pending.isNotEmpty()) {
          val (item, depth) = pending.removeLast()
          val replyId = item.optString("id")
          if (!visited.add(replyId)) continue
          val hasChildren = children[replyId].orEmpty().isNotEmpty() || item.optInt("replyCount") > 0
          val branchOpen = if (detailRoot.isNotBlank()) detailExpansion.contains(replyId) else replyId !in collapsedIds
          visibleReplies.put(displayRow(item, reply = true).put("depth", depth)
          .put("hasReplies", hasChildren).put("collapsed", !branchOpen)
          .put("replyCount", item.optInt("replyCount")).put("likeCount", counts.optInt(replyId))
          .put("liked", replyId in liked).put("likeEnabled", model.optBoolean("likeEnabled")))
          if (branchOpen) children[replyId].orEmpty().asReversed().forEach { pending.addLast(it to depth + 1) }
        }
      }
      post.put("hasReplies", replies.isNotEmpty() || rawPost.optInt("replyCount") > 0)
      roots.add(id)
      output.add(post)
      if (showReplies) for (index in 0 until visibleReplies.length()) output.add(visibleReplies.getJSONObject(index))
    }
  }

  private fun displayRow(raw: JSONObject, reply: Boolean): JSONObject {
    val packet = raw.optJSONObject("packet") ?: JSONObject()
    val file = packet.optJSONObject("file")
    val quote = packet.optJSONObject("quote")
    val preview = quote?.optString("preview").orEmpty()
    val status = when {
      !raw.optBoolean("mine") || raw.optString("status") == "received" -> ""
      raw.optString("status") == "failed" -> "Not sent"
      raw.optString("status") == "sending" -> "Sending"
      else -> ""
    }
    val row = JSONObject()
      .put("id", raw.optString("id"))
      .put("nickname", packet.optString("nickname"))
      .put("time", MessageDateLabel.format(publicationTime(raw)))
      .put("text", packet.optString("text"))
      .put("uri", raw.optString("uri"))
      .put("reply", reply)
      .put("mine", raw.optBoolean("mine"))
      .put("status", status)
    if (file != null) row.put("file", file)
    if (quote != null) row.put("quote", JSONObject().put("messageId", quote.optString("messageId")).put("nickname", quote.optString("nickname")).put("preview", preview))
    return row
  }
  /** Keep the selected reply visible directly above the composer as the IME opens. */
  fun revealReplyTarget(id: String) {
    val position = rows.indexOfFirst { it.optString("id") == id }
    if (position < 0 || list.height <= 0) return
    val child = manager.findViewByPosition(position)
    val height = child?.height ?: dp(120)
    val offset = (list.height - list.paddingTop - list.paddingBottom - height - dp(8)).coerceAtLeast(0)
    manager.scrollToPositionWithOffset(position, offset)
  }

  fun setScrollCommand(raw: String?) {
    val next = JSONObject(raw ?: "{}")
    val sequence = next.optString("sequence").takeIf { it.isNotBlank() } ?: return
    if (sequence == lastScrollSequence) return
    lastScrollSequence = sequence
    scrollCommand = next
    list.post { applyScroll() }
  }
  private fun applyScroll() {
    if (!scrollCommand.has("sequence")) return
    if (scrollCommand.optString("kind") == "offset") { unseenPostCount = 0; dispatchAction(mapOf("action" to "new-post-count", "count" to 0)); if (scrollCommand.optBoolean("animated")) list.smoothScrollToPosition(0) else manager.scrollToPositionWithOffset(0, 0) }
    else { val id = roots.getOrNull(scrollCommand.optInt("index")) ?: return; val position = rows.indexOfFirst { it.optString("id") == id }; if (position < 0) return; manager.scrollToPositionWithOffset(position, (list.height * scrollCommand.optDouble("viewPosition", .25)).toInt()) }
    scrollCommand = JSONObject()
  }
  private fun color(key: String, fallback: String) = runCatching { Color.parseColor(palette.optString(key, fallback)) }.getOrDefault(Color.parseColor(fallback))
  private fun actionInk(liked: Boolean = false): Int = NativeUiStyle.textOn(
    if (liked) color("danger", "#C2413B") else color("textSecondary", "#68788E"),
    color("backgroundElement", "#F0F4F8")
  )
  private fun action(action: String, row: JSONObject, target: String? = null) {
    val event = linkedMapOf<String, Any>("action" to action, "id" to row.optString("id"))
    if (target != null) event["target"] = target
    event["text"] = row.optString("text")
    event["uri"] = row.optString("uri")
    event["nickname"] = row.optString("nickname")
    row.optJSONObject("file")?.let { file ->
      event["fileName"] = file.optString("name")
      event["fileMime"] = file.optString("mime")
      event["fileSize"] = file.optLong("size")
      if (file.optDouble("width") > 0) event["fileWidth"] = file.optDouble("width")
      if (file.optDouble("height") > 0) event["fileHeight"] = file.optDouble("height")
    }
    row.optJSONObject("quote")?.let { quote ->
      event["quoteMessageId"] = quote.optString("messageId")
      event["quoteNickname"] = quote.optString("nickname")
      event["quotePreview"] = quote.optString("preview")
    }
    dispatchAction(event)
  }
  private fun dispatchAction(event: Map<String, Any>) {
    val sink = actionSink
    if (sink != null) sink(event) else onAction(event)
  }
  private inner class Rows : RecyclerView.Adapter<Holder>() {
    override fun getItemCount() = rows.size
    override fun onCreateViewHolder(parent: ViewGroup, type: Int) = Holder()
    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(rows[position])
    override fun onBindViewHolder(holder: Holder, position: Int, payloads: MutableList<Any>) {
      val changed = payloads.filterIsInstance<Set<*>>().flatMap { it.filterIsInstance<String>() }.toSet()
      if (changed.isEmpty()) holder.bind(rows[position]) else holder.bindPayload(rows[position], changed)
    }
    override fun onViewRecycled(holder: Holder) { holder.clear() }
  }
  private inner class ThreadCard : LinearLayout(context) {
    var connectorColor: Int? = null
    var connectorX = 0
    var connectorStart = 0
    private val connectorPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    override fun dispatchDraw(canvas: android.graphics.Canvas) {
      connectorColor?.let { ink ->
        connectorPaint.color = ink
        connectorPaint.strokeWidth = dp(1).toFloat()
        val x = connectorX.toFloat()
        canvas.drawLine(x, connectorStart.toFloat(), x, height.toFloat(), connectorPaint)
      }
      super.dispatchDraw(canvas)
    }
  }
  private inner class Holder : RecyclerView.ViewHolder(ThreadCard()) {
    private val card = itemView as ThreadCard
    private var generation = 0
    private var boundRow: JSONObject? = null
    private var header: TextView? = null
    private var headerMeta: TextView? = null
    private var bodyText: TextView? = null
    private var expandButton: TextView? = null
    private var likeButton: TextView? = null
    private var replyButton: TextView? = null
    private fun currentRow() = boundRow ?: JSONObject()
    init { card.orientation = LinearLayout.VERTICAL }
    fun bind(row: JSONObject) {
      boundRow = row
      val token = ++generation; val id = row.getString("id"); val reply = row.optBoolean("reply"); val text = color("text", "#182334"); val tint = color("tint", "#187A58")
      val detail = detailRoot.isNotBlank()
      val detailHeader = detail && !reply
      header = null; headerMeta = null; bodyText = null; expandButton = null; likeButton = null; replyButton = null
      card.removeAllViews()
      val indent = if (detail && reply) dp(10) * (row.optInt("depth", 1) - 1).coerceIn(0, 2) else 0
      card.setPadding(dp(16) + indent, dp(12), dp(16), dp(4))
      card.connectorX = dp(34) + indent
      card.connectorStart = dp(30)
      card.connectorColor = if (detail && reply && row.optBoolean("hasReplies")) color("border", "#C8D5DE") else null
      card.layoutParams = RecyclerView.LayoutParams(-1, -2).apply {
        setMargins(if (detail) 0 else dp(12 + if (reply) 12 * row.optInt("depth", 1).coerceIn(1, 3) else 0),
          if (detail) 0 else dp(4), if (detail) 0 else dp(12), if (detail) 0 else dp(4))
      }
      card.background = GradientDrawable().apply {
        cornerRadius = if (detail) 0f else dp(16).toFloat()
        setColor(color("backgroundElement", "#F0F4F8"))
      }
      fun label(value: CharSequence, size: Float, foreground: Int) = TextView(context).apply { this.text = value; textSize = size; setTextColor(foreground) }
      fun button(value: String, icon: String? = null, foreground: Int = tint, verticalIcon: Boolean = false, callback: () -> Unit) = label(value, NativeUiStyle.META, foreground).apply {
        gravity = Gravity.CENTER; minHeight = dp(48); setPadding(dp(5), 0, dp(5), 0)
        compoundDrawablePadding = if (verticalIcon) 0 else dp(3)
        if (icon != null) {
          val drawable = ProfileActionIconDrawable(icon, foreground, dp(15))
          if (verticalIcon) setCompoundDrawables(null, drawable, null, null)
          else setCompoundDrawables(drawable, null, null, null)
        }
        background = actionSurface(Color.TRANSPARENT, foreground, dp(24))
        isFocusable = true; contentDescription = value; setOnClickListener { callback() }
      }
      val avatar = android.widget.FrameLayout(context).apply {
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color("tintMuted", "#DCEEFF")) }
        addView(ImageView(context).apply {
          setImageDrawable(ProfileActionIconDrawable("profile", tint, dp(22)))
          scaleType = ImageView.ScaleType.CENTER
          importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, android.widget.FrameLayout.LayoutParams(-1, -1))
      }
      val commentColumn = detail && reply
      // Use the nickname's scaled text size for both post and reply avatars.
      val nicknamePx = android.util.TypedValue.applyDimension(
        android.util.TypedValue.COMPLEX_UNIT_SP, if (detail) NativeUiStyle.BODY else NativeUiStyle.SUPPORT, resources.displayMetrics
      )
      val avatarSize = (nicknamePx * 3f).toInt().coerceIn(dp(32), dp(48))
      (avatar.getChildAt(0) as? ImageView)?.setImageDrawable(
        ProfileActionIconDrawable("profile", tint, (avatarSize * .62f).toInt())
      )
      val commentAvatarSlot = if (commentColumn) android.widget.FrameLayout(context) else null
      val content: LinearLayout = if (commentColumn) {
        val line = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.TOP }
        commentAvatarSlot!!.addView(avatar, android.widget.FrameLayout.LayoutParams(avatarSize, avatarSize, Gravity.TOP))
        line.addView(commentAvatarSlot, LinearLayout.LayoutParams(avatarSize, avatarSize).apply { marginEnd = dp(10) })
        LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }.also {
          line.addView(it, LinearLayout.LayoutParams(0, -2, 1f))
          card.addView(line, LinearLayout.LayoutParams(-1, -2))
        }
      } else card
      val heading = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
      }
      if (!commentColumn) heading.addView(avatar, LinearLayout.LayoutParams(avatarSize, avatarSize).apply { marginEnd = dp(10) })
      header = label(row.optString("nickname").ifBlank { "Anonymous" }, if (detail) NativeUiStyle.BODY else NativeUiStyle.SUPPORT, color("text", "#182334")).apply {
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
      }.also {
        if (detail) {
          it.maxWidth = (resources.displayMetrics.widthPixels * .52f).toInt()
          heading.addView(it, LinearLayout.LayoutParams(-2, -2))
        } else heading.addView(it, LinearLayout.LayoutParams(0, -2, 1f))
      }
      headerMeta = label(feedMeta(row), NativeUiStyle.META, color("textSecondary", "#68788E")).apply {
        maxLines = 1
      }.also {
        if (!detailHeader) heading.addView(it, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
      }
      if (commentColumn) {
        card.connectorX = dp(16) + indent + avatarSize / 2
        card.connectorStart = dp(12) + avatarSize + dp(2)
      }
      content.addView(heading)
      val body = row.optString("text")
      if (body.isNotBlank()) {
        bodyText = label(body, if (detailHeader) 20f else if (!detail && reply) 14f else NativeUiStyle.BODY, text).apply {
          setTextIsSelectable(detail && !reply)
          if (reply) setOnClickListener { action("open-detail", currentRow()) }
          setPadding(0, dp(6), 0, dp(6))
          applyExpandedBody(this, row)
        }.also(content::addView)
        if (isLongBody(body)) {
          expandButton = button(expandLabel(row), if (expandedText.contains(id)) "eyeoff" else "forward") {
            toggleExpanded(id)
          }.also(content::addView)
        }
      }
      val file = row.optJSONObject("file"); val uri = row.optString("uri").takeIf { it.isNotBlank() && it != "null" }
      if (file != null) {
        val video = file.optString("mime").startsWith("video/")
        val imageFile = file.optString("mime").startsWith("image/")
        if ((detail || !reply) && (imageFile || video) && uri != null) {
          val image = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setBackgroundColor(color("backgroundSelected", "#CFDCE9")); contentDescription = "Open ${file.optString("name")}" }
          val leading = 0
          val width = (list.width - dp(32) - indent - leading - if (commentColumn) avatarSize + dp(10) else 0).coerceAtLeast(dp(120))
          val ratio = if (file.optDouble("width", 0.0) > 0 && file.optDouble("height", 0.0) > 0) file.optDouble("width") / file.optDouble("height") else 1.0
          val media = android.widget.FrameLayout(context)
          media.addView(image, android.widget.FrameLayout.LayoutParams(-1, -1))
          if (video) media.addView(label("▶", 22f, Color.WHITE).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x99000000.toInt()) }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
          }, android.widget.FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER))
          content.addView(media, LinearLayout.LayoutParams(-1, (width / ratio).toInt().coerceIn(dp(80), minOf(dp(360), (resources.displayMetrics.heightPixels * .42).toInt()))).apply { marginStart = leading })
          val loaded: (android.graphics.Bitmap?, Boolean) -> Unit = { bitmap, _ -> if (token == generation && bitmap != null) image.setImageBitmap(bitmap) }
          if (video) MediaBitmapLoader.requestVideoFrame(context, uri, null, uri, loaded)
          else MediaBitmapLoader.request(context, uri, false, loaded)
          media.setOnClickListener {
            val opened = currentRow()
            if (video) action("file", opened)
            else if (photoWindow == null) { val host = owner.currentActivity ?: return@setOnClickListener; val xy = IntArray(2); image.getLocationOnScreen(xy); val rect = RectF(xy[0].toFloat(), xy[1].toFloat(), (xy[0] + image.width).toFloat(), (xy[1] + image.height).toFloat()); photoWindow = NativeAttachmentPhoto(host, uri, file.optString("name"), rect, { next -> action(if (next == "forward-one") "forward" else next, opened) }, { photoWindow = null }).also { it.show() } }
          }
        } else content.addView(button("${file.optString("name")} · ${file.optString("mime")}", "files") { action("file", currentRow()) })
      }
      if (detailHeader) headerMeta?.let {
        content.addView(it, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(6) })
      }
      run {
        val buttons = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL or if (detail) Gravity.START else 0 }
        listOf("reply" to "comment", "like" to "heart", "forward" to "forward", "share" to "share", "copy" to "copy").forEach { (key, icon) ->
          val isLiked = key == "like" && row.optBoolean("liked")
          val foreground = actionInk(isLiked)
          val count = when (key) {
            "reply" -> row.optInt("replyCount")
            "like" -> row.optInt("likeCount")
            else -> 0
          }
          val title = when (key) { "reply" -> "Reply"; "like" -> if (isLiked) "Liked" else "Like"; "share" -> "Share"; "forward" -> "Forward"; else -> "Copy" }
          val actionButton = ActionIconButton(context).apply {
            alignActionStart = detail
            if (detail) {
              actionIconSize = if (detailHeader) dp(22) else dp(18)
              textSize = if (detailHeader) 16f else 14f
            }
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setAction(icon, foreground, if (count > 0) count.toString() else "")
            background = actionSurface(Color.TRANSPARENT, foreground, dp(24))
            isEnabled = key != "like" || row.optBoolean("likeEnabled"); alpha = if (isEnabled) 1f else .45f
            contentDescription = if (count > 0) "$title, $count" else title
            isFocusable = true
            if (key == "like") tag = Triple(isLiked, count, row.optBoolean("likeEnabled"))
            setOnClickListener {
              if (key == "reply" && !detail) action("open-detail", detailRootRow(currentRow()))
              else if (key != "like" || currentRow().optBoolean("likeEnabled")) action(key, currentRow())
            }
          }
          val actionWidth = maxOf(dp(48), dp(28) + actionButton.paint.measureText(if (count > 0) count.toString() else "").toInt())
          buttons.addView(actionButton, if (detail) LinearLayout.LayoutParams(actionWidth, dp(48))
            else LinearLayout.LayoutParams(0, dp(48), 1f))
          if (key == "like") likeButton = actionButton
          if (key == "reply") replyButton = actionButton
        }
        content.addView(buttons)
      }
      if (detailHeader) {
        content.addView(View(context).apply {
          setBackgroundColor(color("border", "#C8D5DE"))
          importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(4) })
        val sortBar = LinearLayout(context).apply {
          gravity = Gravity.CENTER_VERTICAL
          setPadding(0, dp(4), 0, dp(4))
        }
        val sortIcon = ImageView(context).apply {
          setImageDrawable(ProfileActionIconDrawable("sort", actionInk(), dp(18)))
          scaleType = ImageView.ScaleType.CENTER
          importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        sortBar.addView(sortIcon, LinearLayout.LayoutParams(dp(22), dp(40)).apply { marginEnd = dp(4) })
        listOf(true to "Top", false to "Recent").forEach { (top, title) ->
          val selected = detailSortTop == top
          val option = label(title, NativeUiStyle.SUPPORT, if (selected) tint else actionInk()).apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), 0, dp(12), 0)
            background = actionSurface(if (selected) color("tintMuted", "#DCEEFF") else Color.TRANSPARENT, tint, dp(20))
            isSelected = selected
            isFocusable = true
            setOnClickListener {
              if (detailSortTop != top) {
                detailSortTop = top
                renderModel(model, false)
                val index = rows.indexOfFirst { it.optString("id") == detailRoot }
                if (index >= 0) rowAdapter.notifyItemChanged(index)
                reloadRoomFromNativeStore()
              }
            }
          }
          sortBar.addView(option, LinearLayout.LayoutParams(-2, dp(40)).apply { marginEnd = dp(4) })
        }
        content.addView(sortBar)
      }
      if (detail) card.addView(View(context).apply {
        setBackgroundColor(color("border", "#C8D5DE"))
      }, LinearLayout.LayoutParams(-1, dp(1)))
      card.setOnClickListener {
        if (reply) action("open-detail", currentRow())
        else if (!detail) action("open-detail", currentRow())
      }
      card.setOnLongClickListener { showMenu(currentRow()); true }
    }
    fun bindPayload(row: JSONObject, changed: Set<String>) {
      boundRow = row
      if (PAYLOAD_STATUS in changed) headerMeta?.text = feedMeta(row)
      if (PAYLOAD_LIKES in changed) updateLikeButton()
      if (PAYLOAD_REPLIES in changed) {
        val count = row.optInt("replyCount")
        (replyButton as? ActionIconButton)?.setAction("comment", actionInk(), if (count > 0) count.toString() else "")
        replyButton?.contentDescription = if (count > 0) "Reply, $count" else "Reply"
        if (detailRoot.isNotBlank() && row.optBoolean("reply")) {
          card.connectorColor = if (row.optBoolean("hasReplies")) color("border", "#C8D5DE") else null
          card.invalidate()
        }
      }
      if (PAYLOAD_EXPANDED in changed) updateExpandedViews()
    }
    private fun updateLikeButton() {
      val row = currentRow(); val button = likeButton ?: return
      val liked = row.optBoolean("liked")
      val count = row.optInt("likeCount")
      val state = Triple(liked, count, row.optBoolean("likeEnabled"))
      if (button.tag == state) return
      button.tag = state
      val foreground = actionInk(liked)
      val title = if (liked) "Liked" else "Like"
      (button as? ActionIconButton)?.setAction("heart", foreground, if (count > 0) count.toString() else "")
      button.setTextColor(foreground); button.isEnabled = row.optBoolean("likeEnabled"); button.alpha = if (button.isEnabled) 1f else .45f
      button.background = actionSurface(Color.TRANSPARENT, foreground, dp(24))
      button.contentDescription = if (count > 0) "$title, $count" else title
    }
    private fun updateExpandedViews() {
      val row = currentRow(); bodyText?.let { applyExpandedBody(it, row) }
      expandButton?.let { button ->
        button.text = expandLabel(row)
        val icon = if (expandedText.contains(row.optString("id"))) "eyeoff" else "forward"
        button.setCompoundDrawables(ProfileActionIconDrawable(icon, button.currentTextColor, dp(15)), null, null, null)
        button.contentDescription = button.text
      }
    }
    fun clear() { generation++; boundRow = null; header = null; headerMeta = null; bodyText = null; expandButton = null; likeButton = null; replyButton = null; card.removeAllViews() }
  }
  private fun isLongBody(body: String) = body.length > 700 || body.count { it == '\n' } > 18
  private inner class ActionIconButton(context: Context) : TextView(context) {
    var alignActionStart = false
    var actionIconSize = dp(20)
    private var actionIcon: ProfileActionIconDrawable? = null
    private var countText = ""

    init { textSize = 14f }

    fun setAction(icon: String, color: Int, count: String) {
      actionIcon = ProfileActionIconDrawable(icon, color, actionIconSize).apply {
        setBounds(0, 0, actionIconSize, actionIconSize)
      }
      countText = count
      setTextColor(color)
      paint.color = color
      invalidate()
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
      val icon = actionIcon ?: return
      val gap = if (countText.isEmpty()) 0f else dp(4).toFloat()
      val countWidth = paint.measureText(countText)
      val x = if (alignActionStart) 0f else (width - icon.bounds.width() - gap - countWidth) / 2f
      val save = canvas.save()
      canvas.translate(x, (height - icon.bounds.height()) / 2f)
      icon.draw(canvas)
      canvas.restoreToCount(save)
      if (countText.isNotEmpty()) {
        val metrics = paint.fontMetrics
        val baseline = height / 2f - (metrics.ascent + metrics.descent) / 2f
        canvas.drawText(countText, x + icon.bounds.width() + gap, baseline, paint)
      }
    }
  }
  private fun feedMeta(row: JSONObject): String =
    listOf(row.optString("time"), row.optString("status")).filter { it.isNotBlank() }.joinToString(" · ")
  private fun publicationTime(row: JSONObject): Long =
    row.optJSONObject("packet")?.optLong("timestamp")?.takeIf { it > 0 } ?: row.optLong("receivedAt")
  private fun expandLabel(row: JSONObject) = if (expandedText.contains(row.optString("id"))) "Collapse post" else "Show full post"
  private fun applyExpandedBody(view: TextView, row: JSONObject) {
    val body = row.optString("text")
    if (!expandedText.contains(row.optString("id")) && isLongBody(body)) { view.maxLines = 19; view.ellipsize = android.text.TextUtils.TruncateAt.END }
    else { view.maxLines = Int.MAX_VALUE; view.ellipsize = null }
  }
  private fun toggleExpanded(id: String) {
    if (!expandedText.add(id)) expandedText.remove(id)
    val index = rows.indexOfFirst { it.optString("id") == id }
    if (index >= 0) rowAdapter.notifyItemChanged(index, setOf(PAYLOAD_EXPANDED))
  }
  private fun showMenu(row: JSONObject) {
    if (menu != null) return
    val host = owner.currentActivity ?: return
    val colors = ThreadColors(background = color("background", "#DDE7F1"), composerField = color("backgroundElement", "#F0F4F8"), text = color("text", "#182334"), tint = color("tint", "#187A58"))
    menu = NativeDialogs.builder(host, colors).setTitle(row.optString("nickname")).setItems(arrayOf("Reply", "Copy", "Forward", "Share")) { dialog, position ->
      dialog.dismiss()
      if (position == 0 && detailRoot.isBlank()) action("open-detail", row)
      else action(listOf("reply", "copy", "forward", "share")[position], row)
    }.create().also { dialog -> dialog.setOnDismissListener { menu = null }; dialog.show(); NativeDialogs.style(dialog, colors) }
  }
  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
