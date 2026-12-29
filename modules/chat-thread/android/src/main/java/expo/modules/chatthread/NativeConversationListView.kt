package expo.modules.chatthread

import android.app.Activity

import android.content.Context
import expo.modules.chatthread.DialogRow as Row
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Paint
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.text.Editable
import android.text.TextWatcher
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import org.telegram.ui.DialogsListController
import androidx.recyclerview.widget.RecyclerView
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.views.ExpoView
import expo.modules.kotlin.viewevent.EventDispatcher
import org.json.JSONArray
import org.json.JSONObject
import expo.modules.lantransport.NativeDiscoverySnapshot
import expo.modules.lantransport.NativeLanTransportDispatch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Native search/list hierarchy and SQLite-backed rows; JS publishes reachability and plaza state. */
class NativeConversationListView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  override val shouldUseAndroidLayout = true
  private val onRowAction by EventDispatcher()
  internal var onRowActionSink: ((Map<String, Any>) -> Unit)? = null
  private fun dispatchOnRowAction(event: Map<String, Any>) {
    onRowActionSink?.invoke(event) ?: onRowAction(event)
  }
  private val rows get() = dialogs.rows
  private var sourceRows = emptyList<Row>()
  private var databaseRows = emptyList<Row>()
  private var hasSnapshot = false
  private var labelsVersion = -1
  internal var onDataReady: (() -> Unit)? = null
  private var sessionContext: String? = null
  private var lastHeaderState = ""
  private var headerLabelsVersion = -1
  private val refreshHeaderState = object : Runnable {
    override fun run() {
      if (!isAttachedToWindow) return
      if (isShown && windowVisibility == View.VISIBLE) updateAppHeader()
      postDelayed(this, 2_000L)
    }
  }
  private var metadataGeneration = 0
  private data class SnapshotKey(val config: String, val revision: Long, val discovery: Long)
  private var discoveryRevision = 0L
  private var loadedKey: SnapshotKey? = null
  private var loadingKey: SnapshotKey? = null
  private val dirtyConversations = linkedSetOf<String>()
  private var fullRefreshRequired = true
  private var warmConfig: String? = null
  private var warmTargets = emptyList<NativeChatPrewarmer.Target>()
  private var observing = false
  private var lastDirectoryQueryAt = 0L
  private var refreshDueAt = Long.MAX_VALUE
  private val refreshSnapshot = Runnable {
    refreshDueAt = Long.MAX_VALUE
    if (observing) reloadMetadata()
  }
  private fun scheduleSnapshot(immediate: Boolean = false) {
    if (!observing) return
    val now = SystemClock.uptimeMillis()
    // Polling observes every database table, including frequent transfer writes.
    // Bound full directory reads while allowing known conversation changes through.
    val due = if (immediate || lastDirectoryQueryAt == 0L) now
      else maxOf(now, lastDirectoryQueryAt + DIRECTORY_REFRESH_INTERVAL_MS)
    if (refreshDueAt <= due) return
    removeCallbacks(refreshSnapshot)
    refreshDueAt = due
    postDelayed(refreshSnapshot, (due - now).coerceAtLeast(0L))
  }

  private fun cancelSnapshotRefresh() {
    removeCallbacks(refreshSnapshot)
    refreshDueAt = Long.MAX_VALUE
  }

  internal companion object {
    private val attachedLists = java.util.WeakHashMap<NativeConversationListView, Boolean>()
    fun setDialogsListFrozen(activity: Activity, owner: Any, frozen: Boolean) {
      val root = activity.window.decorView
      attachedLists.keys.toList().filter { it.rootView === root }.forEach {
        it.dialogs.setFrozen(owner, frozen)
      }
    }
    const val DIRECTORY_REFRESH_INTERVAL_MS = 750L
    const val MAX_INCREMENTAL_ROWS = 8
  }
  private val searchField = EditText(context)
  private val searchStatus = TextView(context)
  private val searchHandler = Handler(Looper.getMainLooper())
  private var searchGeneration = 0
  private var searchTerm = ""
  private var pendingSearch: Runnable? = null
  private var pageBackgroundColor = Color.parseColor("#EEF3F8")
  private var surfaceColor = Color.parseColor("#EEF3F8")
  private var textColor = Color.parseColor("#182334")
  private var mutedColor = Color.parseColor("#68788E")
  private var tintColor = Color.parseColor("#187A58")
  private var paletteColors = JSONObject()
  private var lastPalette: String? = null
  private val appHeader = LinearLayout(context)
  private val appTitle = TextView(context)
  private val appStatus = TextView(context)
  private val searchToolbar = NativeSearchToolbar(context, searchField).apply {
    onClosed = { appHeader.visibility = View.VISIBLE }
  }
  private val searchAction = android.widget.ImageButton(context).apply {
    scaleType = android.widget.ImageView.ScaleType.CENTER
    contentDescription = "Search chats"
    setOnClickListener {
      appHeader.visibility = View.GONE
      searchToolbar.open()
    }
  }
  private val listAdapter = RowsAdapter()
  private val discoveryListener: () -> Unit = {
    post {
      discoveryRevision++
      scheduleSnapshot()
    }
    Unit
  }
  private val dialogs = DialogsListController<Row>(context, listAdapter)
  private val recycler = dialogs.list
  private val swipeActions = NativeChatListSwipeActions(
    enabled = { searchTerm.isBlank() },
    keyAt = { holder -> rows.getOrNull(holder.bindingAdapterPosition)?.takeIf { it.kind != "plaza" }?.id },
    onDelete = { holder -> rows.getOrNull(holder.bindingAdapterPosition)?.let { emit(it, "delete") } },
  )

  init {
    recycler.addItemDecoration(NativeListDivider(dp(72)) { paletteColor("border", mutedColor) })
    val layout = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    RootTabHeaderStyle.header(appHeader)
    appTitle.apply { text = "Chats"; RootTabHeaderStyle.title(this) }
    appHeader.addView(appTitle, LinearLayout.LayoutParams(0, dp(RootTabHeaderStyle.HEIGHT), 1f))
    appStatus.apply {
      textSize = 11f
      setPadding(dp(9), dp(5), dp(9), dp(5))
      background = android.graphics.drawable.GradientDrawable().apply {
        cornerRadius = dp(12).toFloat()
      }
    }
    appHeader.addView(appStatus, LinearLayout.LayoutParams(-2, -2))
    appHeader.addView(searchAction, LinearLayout.LayoutParams(dp(48), dp(48)))
    layout.addView(appHeader, LinearLayout.LayoutParams(-1, dp(RootTabHeaderStyle.HEIGHT)))
    searchField.apply {
      hint = "Search chat history"; textSize = 16f; setSingleLine()
      setPadding(dp(16), 0, dp(16), 0)
      inputType = android.text.InputType.TYPE_CLASS_TEXT
      imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
      addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { searchTerm = s?.toString()?.trim().orEmpty(); scheduleSearch() }
        override fun afterTextChanged(s: Editable?) {}
      })
    }
    layout.addView(searchToolbar, LinearLayout.LayoutParams(-1, dp(56)))
    searchStatus.textSize = NativeUiStyle.SUPPORT
    searchStatus.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    searchStatus.setPadding(dp(16), dp(8), dp(16), dp(8)); searchStatus.visibility = View.GONE
    layout.addView(searchStatus, LinearLayout.LayoutParams(-1, -2))
    layout.addView(recycler, LinearLayout.LayoutParams(-1, 0, 1f))
    addView(layout, ViewGroup.LayoutParams(-1, -1))
    swipeActions.attach(recycler)
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    removeCallbacks(refreshHeaderState)
    post(refreshHeaderState)
    attachedLists[this] = true
    if (hasSnapshot && searchTerm.isBlank()) applyRows(sourceRows)
    NativeDiscoverySnapshot.subscribe(discoveryListener)
    updateChangeSubscription()
  }
  override fun onDetachedFromWindow() {
    removeCallbacks(refreshHeaderState)
    dialogs.reset()
    attachedLists.remove(this)
    observing = false
    loadingKey = null
    cancelSnapshotRefresh()
    NativeDiscoverySnapshot.unsubscribe(discoveryListener)
    NativeChatChanges.unsubscribe(this)
    NativeChatPrewarmer.stop(this)
    pendingSearch?.let(searchHandler::removeCallbacks); searchGeneration++; metadataGeneration++
    super.onDetachedFromWindow()
  }
  override fun onWindowVisibilityChanged(visibility: Int) {
    super.onWindowVisibilityChanged(visibility)
    if (isAttachedToWindow) updateChangeSubscription()
  }
  override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
    super.onWindowFocusChanged(hasWindowFocus)
    if (!hasWindowFocus) {
      searchGeneration++
      pendingSearch?.let(searchHandler::removeCallbacks)
    }
    if (isAttachedToWindow) updateChangeSubscription()
  }
  override fun onVisibilityAggregated(isVisible: Boolean) {
    super.onVisibilityAggregated(isVisible)
    if (isAttachedToWindow) updateChangeSubscription()
  }
  private fun updateChangeSubscription() {
    // Keep the retained Chats snapshot current while a chat covers it. The
    // underlay can then be revealed with the latest preview and ordering
    // already applied, without starting a database read on back navigation.
    val active = isAttachedToWindow && windowVisibility == View.VISIBLE && hasWindowFocus()
    if (active == observing) return
    observing = active
    if (active) {
      NativeChatChanges.subscribeWithMessage(this, context) { conversationId, _ ->
        if (conversationId == null || conversationId.startsWith("plaza:")) {
          fullRefreshRequired = true
        } else {
          dirtyConversations.add(conversationId)
          if (dirtyConversations.size > MAX_INCREMENTAL_ROWS) fullRefreshRequired = true
        }
        scheduleSnapshot(immediate = conversationId != null)
      }
      reloadMetadata()
      if (searchTerm.isNotBlank()) scheduleSearch()
    } else {
      dialogs.stopAnimations()
      cancelSnapshotRefresh()
      NativeChatChanges.unsubscribe(this)
      NativeChatPrewarmer.stop(this)
    }
  }
  private fun parseRows(array: JSONArray, account: String, presence: Map<String, DialogPresence>): List<Row> = (0 until array.length()).mapNotNull { index ->
      val item = array.optJSONObject(index) ?: return@mapNotNull null
      val id = item.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
      Row(id, item.optString("kind", "p2p"), item.text("groupId"), item.optString("title"),
        item.optString("preview"), item.optString("time"), item.optInt("unread"),
        item.optBoolean("online"), item.optInt("avatarId", 1), item.optBoolean("addFriend"),
        item.optString("selfNickname", "You"), item.optBoolean("queryPreview", true),
        item.text("previewUri"), item.optBoolean("video"), item.optBoolean("previewVisual") || item.text("previewUri") != null,
        item.text("previewMessageId"), sortAt = item.optLong("sortAt", 0L), presence = presence[id], account = account)
    }

  private fun rebuildRows(prepared: PreparedRows? = null) {
    sourceRows = if (sessionContext != null) databaseRows else emptyList()
    if (searchTerm.isNotBlank()) scheduleSearch() else {
      applyRows(sourceRows, prepared)
      searchStatus.visibility = if (hasSnapshot && sourceRows.isEmpty()) View.VISIBLE else View.GONE
      searchStatus.text = NativeUiStrings.get("noChats", "No chats yet · Start a chat from Contacts or Groups")
    }
  }

  fun setSessionContext(value: String?) {
    if (sessionContext == value) return
    val oldOwner = sessionContext?.let { JSONObject(it).optString("selfIdentityId") }
    val newOwner = value?.let { JSONObject(it).optString("selfIdentityId") }
    metadataGeneration++
    loadingKey = null
    dirtyConversations.clear()
    fullRefreshRequired = true
    sessionContext = value
    updateAppHeader()
    if (oldOwner != newOwner) {
      dialogs.reset()
      hasSnapshot = false
      loadedKey = null
      warmConfig = null
      warmTargets = emptyList()
      databaseRows = emptyList(); searchField.setText(""); rebuildRows()
    }
    reloadMetadata()
  }

  private fun resumePrewarmingIfCurrent() {
    val config = sessionContext ?: return
    val currentKey = SnapshotKey(config, NativeChatChanges.revision, discoveryRevision)
    if (observing && warmConfig == config && loadedKey == currentKey) {
      NativeChatPrewarmer.start(this, context, JSONObject(config), warmTargets)
    }
  }

  private fun warmTargetsFrom(data: JSONArray): List<NativeChatPrewarmer.Target> =
    (0 until data.length()).mapNotNull { data.getJSONObject(it).let {
      if (it.optString("kind") == "plaza") return@mapNotNull null
      NativeChatPrewarmer.Target(it.getString("id"), it.text("groupId"), it.optString("warmRevision"))
    } }

  private fun reloadMetadata() {
    if (!isAttachedToWindow || !observing) return
    val config = sessionContext ?: return
    val key = SnapshotKey(config, NativeChatChanges.revision, discoveryRevision)
    if (key == loadedKey && !fullRefreshRequired && dirtyConversations.isEmpty()) {
      resumePrewarmingIfCurrent()
      return
    }
    // Keep one directory read in flight. Changes arriving during it remain
    // pending and are applied against the resulting snapshot on the next pass.
    if (loadingKey != null) return
    val previous = loadedKey
    val presenceOnly = !fullRefreshRequired && dirtyConversations.isEmpty() &&
      previous?.config == config && previous.revision == key.revision && previous.discovery != key.discovery
    val patchIds = if (!fullRefreshRequired && previous?.config == config &&
      previous.discovery == key.discovery && dirtyConversations.isNotEmpty()
    ) dirtyConversations.toList() else null
    dirtyConversations.clear()
    fullRefreshRequired = false
    loadingKey = key
    lastDirectoryQueryAt = SystemClock.uptimeMillis()
    val token = ++metadataGeneration
    val oldRows = rows
    val base = databaseRows
    val oldTargets = warmTargets
    val prepareDiff = searchTerm.isBlank()
    val app = context.applicationContext
    NativeChatSessionStore.executeDirectory {
      val result = runCatching {
        val settings = JSONObject(config)
        val account = settings.optString("selfIdentityId")
        val next: List<Row>
        val targets: List<NativeChatPrewarmer.Target>
        val presence = mutableMapOf<String, DialogPresence>()
        if (presenceOnly) {
          val now = System.currentTimeMillis()
          next = base.map { row ->
            val online = row.presence?.online(now, app) ?: row.online
            if (row.online == online) row else row.copy(online = online)
          }
          targets = oldTargets
        } else if (patchIds == null) {
          val data = NativeConversationRepository.rows(app, settings, presence = presence)
          next = parseRows(data, account, presence)
          targets = warmTargetsFrom(data)
        } else {
          val targetsById = oldTargets.associateBy { it.conversation }.toMutableMap()
          val replacements = patchIds.associateWith { id ->
            val data = NativeConversationRepository.rows(app, settings, id, presence)
            targetsById.remove(id)
            warmTargetsFrom(data).forEach { targetsById[it.conversation] = it }
            parseRows(data, account, presence).firstOrNull()
          }
          next = DialogRowUpdate.merge(base, replacements)
          targets = next.mapNotNull { targetsById[it.id] }
        }
        if (!presenceOnly) {
          // Cache local avatar resources on the directory worker before the first bind.
          next.asSequence().filter { it.kind == "p2p" }.map { it.avatar }.distinct()
            .forEach { AvatarBitmapCache.get(app.resources, it) }
        }
        val prepared = if (prepareDiff) PreparedRows(oldRows, next, calculateDiff(oldRows, next)) else null
        Triple(next, targets, prepared)
      }
      post {
        if (token != metadataGeneration || !isAttachedToWindow) return@post
        loadingKey = null
        if (result.isSuccess) {
          loadedKey = key
          hasSnapshot = true
          val (next, targets, prepared) = result.getOrThrow()
          databaseRows = next
          warmTargets = targets
          warmConfig = config
          if (presenceOnly && searchTerm.isNotBlank()) {
            sourceRows = next
            val byId = next.associateBy { it.id }
            applyRows(rows.map { hit ->
              val online = byId[hit.conversationId]?.online ?: hit.online
              if (online == hit.online) hit else hit.copy(online = online)
            })
          } else rebuildRows(prepared)
          if (!presenceOnly) onDataReady?.invoke()
          updateChangeSubscription()
          resumePrewarmingIfCurrent()
        } else {
          fullRefreshRequired = true
          if (sourceRows.isEmpty()) { searchStatus.visibility = View.VISIBLE; searchStatus.text = "Chat list unavailable" }
          onDataReady?.invoke()
        }
        val currentKey = sessionContext?.let { SnapshotKey(it, NativeChatChanges.revision, discoveryRevision) }
        if (observing && (currentKey != key || dirtyConversations.isNotEmpty() ||
            (result.isSuccess && fullRefreshRequired))) scheduleSnapshot()
      }
    }
  }

  private data class PreparedRows(val base: List<Row>, val next: List<Row>, val diff: DiffUtil.DiffResult?)

  private fun calculateDiff(old: List<Row>, next: List<Row>): DiffUtil.DiffResult? {
    if (old == next) return null
    return DiffUtil.calculateDiff(object : DiffUtil.Callback() {
      override fun getOldListSize() = old.size
      override fun getNewListSize() = next.size
      override fun areItemsTheSame(a: Int, b: Int) = old[a].id == next[b].id
      override fun areContentsTheSame(a: Int, b: Int) = old[a] == next[b]
      override fun getChangePayload(a: Int, b: Int): Any = DialogRowUpdate.mask(old[a], next[b])
    })
  }

  private fun applyRows(next: List<Row>, prepared: PreparedRows? = null) {
    dialogs.submit { publishRows(next, prepared) }
  }

  private fun publishRows(next: List<Row>, prepared: PreparedRows?) {
    // A search may have replaced the adapter snapshot while SQLite was reading.
    val diff = if (prepared != null && prepared.base === rows && prepared.next === next)
      prepared.diff else calculateDiff(rows, next)
    val animate = diff != null && rows.isNotEmpty() && searchTerm.isBlank() &&
      observing && isShown && recycler.isLaidOut && recycler.scrollState == RecyclerView.SCROLL_STATE_IDLE &&
      !recycler.hasPendingAdapterUpdates() && ChatMotion.animationsEnabled() &&
      rows.none { it.targetMessageId != null } && rows.first().account == next.firstOrNull()?.account
    dialogs.replace(next, diff, animate, Row::id, DialogRowUpdate::animatePreview)
  }

  private fun scheduleSearch() {
    pendingSearch?.let(searchHandler::removeCallbacks)
    val token = ++searchGeneration
    val term = searchTerm
    if (term.isBlank()) {
      searchStatus.visibility = if (hasSnapshot && sourceRows.isEmpty()) View.VISIBLE else View.GONE
      searchStatus.text = NativeUiStrings.get("noChats", "No chats yet · Start a chat from Contacts or Groups")
      applyRows(sourceRows); return
    }
    searchStatus.visibility = View.VISIBLE; searchStatus.text = NativeUiStrings.get("searching", "Searching on this device…")
    val metadata = sourceRows
    val task = Runnable {
      NativeChatSessionStore.execute {
        val hits = runCatching { NativeConversationSearch.search(context,
          metadata.filter { it.kind != "plaza" }.map { NativeConversationSearch.Scope(it.conversationId, it.groupId) }, term) }
        post {
          if (token != searchGeneration || !isAttachedToWindow) return@post
          // Discovery may have changed while the search ran. Use the current
          // presence snapshot without rerunning the text query.
          val byConversation = sourceRows.associateBy { it.conversationId }
          val plazas = sourceRows.filter { it.kind == "plaza" && (it.title.contains(term, true) || it.preview.contains(term, true)) }
          val found = hits.getOrDefault(emptyList()).mapNotNull { hit ->
            val parent = byConversation[hit.conversation] ?: return@mapNotNull null
            val at = hit.text.indexOf(term, ignoreCase = true).coerceAtLeast(0)
            val start = (at - 35).coerceAtLeast(0)
            val preview = (if (start > 0) "…" else "") + hit.text.drop(start).take(160)
            parent.copy(id = "hit:${hit.id}", preview = preview, queryPreview = false, previewUri = null,
              previewVisual = false, previewMessageId = hit.id,
              time = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(hit.createdAt)), unread = 0,
              addFriend = false, targetMessageId = hit.id)
          }
          applyRows(plazas + found)
          searchStatus.text = if (hits.isFailure) "Could not search. Edit the keyword to retry."
            else "${found.size}${if (found.size == 100) "+" else ""} messages · On this device"
        }
      }
    }
    pendingSearch = task
    searchHandler.postDelayed(task, 180L)
  }

  fun setPalette(value: String?) {
    if (value.isNullOrBlank() || value == lastPalette) return
    val palette = JSONObject(value)
    lastPalette = value
    paletteColors = palette
    fun color(name: String, fallback: Int) = runCatching { Color.parseColor(palette.optString(name)) }.getOrDefault(fallback)
    pageBackgroundColor = color("background", pageBackgroundColor)
    surfaceColor = color("backgroundElement", surfaceColor)
    textColor = color("text", textColor)
    mutedColor = color("textSecondary", mutedColor)
    tintColor = color("tint", tintColor)
    setBackgroundColor(pageBackgroundColor)
    searchToolbar.palette(textColor, mutedColor, color("backgroundRecord", surfaceColor))
    searchAction.setImageDrawable(ProfileActionIconDrawable("search", textColor, dp(24)))
    searchAction.background = actionSurface(Color.TRANSPARENT, tintColor, dp(24))
    searchAction.contentDescription = NativeUiStrings.get("searchChats", "Search chats")
    searchStatus.setTextColor(NativeUiStyle.textOn(mutedColor, pageBackgroundColor))
    appTitle.setTextColor(textColor)
    updateAppHeader()
    listAdapter.notifyItemRangeChanged(0, rows.size)
  }

  private fun updateAppHeader() {
    val state = NativeLanTransportDispatch.localServiceState()
    val ready = state == "ready"
    appTitle.setTextColor(textColor)
    val title = NativeUiStrings.get("chats", "Chats")
    if (appTitle.text != title) appTitle.text = title
    if (lastHeaderState != state || headerLabelsVersion != NativeUiStrings.version) {
      lastHeaderState = state
      headerLabelsVersion = NativeUiStrings.version
      appStatus.text = when (state) {
        "ready" -> NativeUiStrings.get("lanReady", "LAN ready")
        "wifi" -> NativeUiStrings.get("ui.lanWifiMissing", "Wi-Fi disconnected")
        "foreground" -> NativeUiStrings.get("foregroundFirst", "Foreground first")
        "idle" -> NativeUiStrings.get("ui.lanIdle", "LAN service not started")
        else -> NativeUiStrings.get("ui.lanStarting", "Connecting LAN…")
      }
    }
    appStatus.setTextColor(if (ready) tintColor else mutedColor)
    (appStatus.background as? android.graphics.drawable.GradientDrawable)?.setColor(
      androidx.core.graphics.ColorUtils.setAlphaComponent(if (ready) tintColor else mutedColor, 28))
  }

  fun refreshLabels() {
    if (labelsVersion == NativeUiStrings.version) return
    labelsVersion = NativeUiStrings.version
    searchField.hint = NativeUiStrings.get("searchChats", "Search chat history")
    updateAppHeader()
    if (searchTerm.isBlank()) searchStatus.text = NativeUiStrings.get("noChats", "No chats yet · Start a chat from Contacts or Groups")
    else scheduleSearch()
    if (rows.isNotEmpty()) listAdapter.notifyItemRangeChanged(0, rows.size)
  }

  private fun emit(row: Row, action: String) {
    if (action == "delete") {
      confirmDelete(row)
      return
    }
    if (action == "addFriend") {
      addFriend(row)
      return
    }
    if (action == "open") {
      (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
        ?.hideSoftInputFromWindow(searchField.windowToken, 0)
      searchField.clearFocus()
    }
    val nativeSessionId = if (action == "open" && row.kind != "plaza") NativeChatEntry.open(row.conversationId, row.title, row.unread, row.targetMessageId) else null
    val payload = mutableMapOf<String, Any>("id" to row.conversationId, "action" to action, "kind" to row.kind, "title" to row.title)
    row.groupId?.let { payload["groupId"] = it }
    if (nativeSessionId != null) payload["nativeSessionId"] = nativeSessionId
    row.targetMessageId?.let { payload["targetMessageId"] = it }
    dispatchOnRowAction(payload)
  }

  private fun dialogColors() = ThreadColors(
    background = surfaceColor,
    composerBackground = surfaceColor,
    composerField = paletteColor("backgroundElement", surfaceColor),
    text = textColor,
    textSecondary = mutedColor,
    tint = tintColor,
    border = paletteColor("border", mutedColor),
  )

  private fun paletteColor(name: String, fallback: Int): Int =
    runCatching { Color.parseColor(paletteColors.optString(name)) }.getOrDefault(fallback)

  private fun confirmDelete(row: Row) {
    if (searchTerm.isNotBlank()) return
    val conversationId = row.conversationId
    val owner = runCatching { JSONObject(sessionContext ?: "{}").optString("selfIdentityId").trim() }.getOrDefault("")
    if (owner.isBlank()) {
      showDeleteError("The active identity is unavailable. Reopen Chats and try again.")
      return
    }
    val groupId = if (row.kind == "group") row.groupId?.takeIf(String::isNotBlank) ?: row.id else null
    val title = row.title.trim().ifBlank { if (groupId != null) "Group" else "Chat" }
    val colors = dialogColors()
    val dialog = NativeDialogs.builder(context, colors)
      .setTitle("Delete chat?")
      .setMessage("This removes “$title” and all chat messages stored on this device. Messages on other phones are not affected.")
      .setNegativeButton("Cancel", null)
      .setPositiveButton("Delete", null)
      .create()
    dialog.setOnShowListener {
      NativeDialogs.style(dialog, colors, destructive = true)
      dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        dialog.dismiss()
        NativeChatMutations.deleteConversation(context, conversationId, groupId, owner) { error ->
          if (error == null) post { emit(row, "deleted") }
          else post { showDeleteError(error.message ?: "Could not delete chat") }
        }
      }
    }
    dialog.show()
  }

  private fun addFriend(row: Row) {
    val peerIdentityId = row.id.trim()
    if (peerIdentityId.isBlank()) {
      showActionError("Could not add contact", "The peer identity is unavailable.")
      return
    }
    dispatchNativeLocalPeerFriendRequest(context, peerIdentityId) { requested, error ->
      post {
        when {
          error != null -> showActionError("Could not add contact", error.message ?: "Unknown error")
          requested -> emit(row, "friendRequested")
          else -> showActionError("Could not add contact", "The request could not be created.")
        }
      }
    }
  }

  private fun showActionError(title: String, message: String) {
    val colors = dialogColors()
    val dialog = NativeDialogs.builder(context, colors)
      .setTitle(title)
      .setMessage(message)
      .setPositiveButton("OK", null)
      .create()
    dialog.setOnShowListener { NativeDialogs.style(dialog, colors) }
    dialog.show()
  }

  private fun showDeleteError(message: String) {
    val colors = dialogColors()
    val dialog = NativeDialogs.builder(context, colors)
      .setTitle("Could not delete chat")
      .setMessage(message)
      .setPositiveButton("OK", null)
      .create()
    dialog.setOnShowListener { NativeDialogs.style(dialog, colors) }
    dialog.show()
  }

  private inner class RowsAdapter : RecyclerView.Adapter<Holder>() {
    init { setHasStableIds(true) }
    override fun getItemCount() = rows.size
    override fun getItemId(position: Int): Long {
      var hash = -3750763034362895579L
      rows[position].id.forEach { hash = (hash xor it.code.toLong()) * 1099511628211L }
      return hash
    }
    override fun onCreateViewHolder(parent: ViewGroup, type: Int) = Holder()
    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(rows[position])
    override fun onBindViewHolder(holder: Holder, position: Int, payloads: MutableList<Any>) {
      if (payloads.isEmpty() || payloads.any { it !is Int }) holder.bind(rows[position])
      else holder.bind(rows[position], payloads.fold(0) { mask, next -> mask or (next as Int) })
    }
    override fun onViewAttachedToWindow(holder: Holder) {
      (holder.itemView as SwipeDialogRow).freezePreview(dialogs.frozen)
    }
    override fun onViewRecycled(holder: Holder) { holder.cancelPreview() }
  }

  private inner class Holder : RecyclerView.ViewHolder(SwipeDialogRow(context)) {
    private val cell = (itemView as SwipeDialogRow).content
    private var bound: Row? = null
    private var cancelRequest: (() -> Unit)? = null

    init {
      cell.setOnClickListener { bound?.let { emit(it, "open") } }
      cell.setOnLongClickListener { if (searchTerm.isBlank()) bound?.let { emit(it, "delete") }; true }
      cell.addFriend.setOnClickListener { bound?.let { emit(it, "addFriend") } }
    }

    fun bind(row: Row, changes: Int = DialogRowUpdate.ALL) {
      val mask = if (bound?.id == row.id && bound?.account == row.account) changes else DialogRowUpdate.ALL
      swipeActions.onBind(itemView, row.id)
      bound = row
      cell.freezePreview(dialogs.frozen)
      cell.bind(row, mask, textColor, mutedColor, tintColor, surfaceColor)
      if (mask and DialogRowUpdate.MEDIA != 0) bindPreview(row)
    }

    fun cancelPreview() {
      cancelRequest?.invoke()
      cancelRequest = null
      cell.resetPreview()
      cell.thumbnail.clear()
      bound = null
    }

    private fun bindPreview(row: Row, retry: Int = 0) {
      val thumbnail = cell.thumbnail
      val request = thumbnail.bind(row)
      if (request == null && row.previewVisual && row.previewUri != null) return
      cancelRequest?.invoke()
      cancelRequest = null
      if (request == null) return
      val uri = row.previewUri ?: return
      val callback: (Bitmap?, Boolean) -> Unit = { bitmap, final ->
        if (thumbnail.receive(request, bitmap, final)) cell.invalidate()
        else if (final && bitmap == null && retry < 2 && thumbnail.canRetry(request)) {
          cell.postDelayed({
            if (thumbnail.canRetry(request) && cell.isShown)
              bound?.let { bindPreview(it, retry + 1) }
          }, if (retry == 0) 250L else 1000L)
        }
      }
      cancelRequest = if (row.video) MediaBitmapLoader.requestVideoFrame(context, uri, null, uri, callback)
      else MediaBitmapLoader.request(context, uri, false, callback)
    }
  }

  private fun JSONObject.text(key: String): String? = if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() }
  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
