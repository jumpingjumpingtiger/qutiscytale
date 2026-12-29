package expo.modules.chatthread

import android.Manifest
import android.content.Intent
import android.content.Context
import android.content.pm.PackageManager
import android.app.AlertDialog
import android.graphics.Color
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.location.LocationManager
import android.net.Uri
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import expo.modules.interfaces.permissions.PermissionsStatus
import org.json.JSONObject
import expo.modules.lantransport.NativeDiscoverySnapshot
import expo.modules.lantransport.NativeChannelAvailability
import expo.modules.lantransport.NativePlazaDirectory
import expo.modules.lantransport.NativeLanTransportDispatch

/** Thin Fabric adapter; the directory surface also works in the native root shell. */
class NativeDirectoryView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  override val shouldUseAndroidLayout = true
  private val onRowAction by EventDispatcher()
  private val onControlAction by EventDispatcher()
  internal var onRowActionSink: ((Map<String, Any>) -> Unit)? = null
  internal var onControlActionSink: ((Map<String, Any>) -> Unit)? = null
  private val surface = NativeDirectorySurface(context).apply {
    eventSink = { onRowActionSink?.invoke(it) ?: onRowAction(it) }
    controlSink = { onControlActionSink?.invoke(it) ?: onControlAction(it) }
  }
  init {
    appContext.permissions?.let { manager ->
      surface.requestFineLocation = { complete ->
        manager.askForPermissions({ response ->
          val result = response[Manifest.permission.ACCESS_FINE_LOCATION]
          complete(result?.status == PermissionsStatus.GRANTED, result?.canAskAgain == true)
        }, Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
      }
    }
  }
  init { addView(surface, ViewGroup.LayoutParams(-1, -1)) }
  fun setMode(value: String?) = surface.setMode(value)
  internal var onDataReady: (() -> Unit)?
    get() = surface.onDataReady
    set(value) { surface.onDataReady = value }
  fun setContext(value: String?) = surface.setSessionContext(value)
  fun setPalette(value: String?) = surface.setPalette(value)
  fun refreshLabels() = surface.refreshLabels()
}

internal class NativeDirectorySurface(context: Context) : LinearLayout(context) {
  var onDataReady: (() -> Unit)? = null
  private var hasSnapshot = false
  private var wifiDisplayReady = false
  private var bssidReady = false
  private var labelsVersion = -1
  var eventSink: (Map<String, Any>) -> Unit = {}
  var controlSink: (Map<String, Any>) -> Unit = {}
  var requestFineLocation: (((Boolean, Boolean) -> Unit) -> Unit)? = null
  private val discoveryControls = NativeDiscoveryControls(context).apply { visibility = GONE; command = { handleDiscoveryControl(it) } }
  private var plazaToggleBusy = false
  private var plazaRequestId = 0
  private var pendingPlazaOwner = ""
  private var pendingPlazaValue: Boolean? = null
  private var discoveryToggleBusy = false
  private var bssidToggleBusy = false
  private var bssidReadGeneration = 0
  private var bssidReadPending = false
  private data class Record(val id: String, val kind: String, val title: String, val type: String,
    val presence: String, val avatar: Int = 1, val search: String = "$title $id $type", val groupType: String = "",
    val local: Boolean = false, val presenceSource: DialogPresence? = null,
    val hasOtherOnline: Boolean = !local) { val key get() = "$kind:$id" }
  private var mode = "contacts"
  private var config = JSONObject()
  private var configRaw = ""
  private var all = emptyList<Record>()
  private var rows = emptyList<Record>()
  private var generation = 0
  private data class DirectoryKey(val mode: String, val config: String, val revision: Long, val source: Long)
  private var snapshotRevision = 0L
  private var loadedKey: DirectoryKey? = null
  private var loadingKey: DirectoryKey? = null
  private var observing = false
  private var everShown = false
  private val refreshSnapshot = Runnable {
    if (observing) reload(force = false)
  }
  private fun invalidateSnapshot() {
    snapshotRevision++
    loadedKey = null
    if (observing) {
      removeCallbacks(refreshSnapshot)
      postOnAnimation(refreshSnapshot)
    }
  }
  private var query = ""
  private var discoverFilter = "all"
  private var othersOnly = true
  private val discoveryListener: () -> Unit = { post { if (mode != "groups") invalidateSnapshot() }; Unit }
  private val plazaDirectoryListener: () -> Unit = { post { if (mode == "discover") invalidateSnapshot() }; Unit }
  private val wifiDisplayRefresh = object : Runnable {
    override fun run() {
      if (!isAttachedToWindow) return
      if (isShown && hasWindowFocus()) {
        if (mode == "discover") refreshWifiDisplay()
        refreshPresence()
      }
      postDelayed(this, 2_000L)
    }
  }
  private fun refreshPresence() {
    val previous = all
    if (mode == "discover") {
      val self = config.optString("selfIdentityId")
      NativeChatSessionStore.executeDirectory {
        val now = System.currentTimeMillis()
        val plazas = org.json.JSONArray(NativePlazaDirectory.snapshot())
        val remotePlazas = (0 until plazas.length()).map { plazas.getJSONObject(it).optString("plazaId") }.toSet()
        val next = previous.map { row ->
          val other = when {
            row.kind == "plaza" -> NativeLanTransportDispatch.isPlazaOnline(self) && row.id in remotePlazas
            row.kind == "group" && row.local && self.isNotBlank() ->
              NativeChatSessionStore.groupPresenceSummary(context, row.id, self).second > 1
            else -> row.hasOtherOnline
          }
          val online = row.presenceSource?.online(now, context.applicationContext) ?: (row.presence == "Online")
          val presence = if (row.presenceSource == null) row.presence else if (online) "Online" else "Offline"
          if (other == row.hasOtherOnline && presence == row.presence) row else row.copy(hasOtherOnline = other, presence = presence)
        }
        post {
          if (all === previous && next != previous) { all = next; buildDiscoverFilters(); filter() }
        }
      }
      return
    }
    if (previous.none { it.presenceSource != null }) return
    val now = System.currentTimeMillis()
    NativeChatSessionStore.executeDirectory {
      val next = previous.map { row ->
        val online = row.presenceSource?.online(now, context.applicationContext) ?: return@map row
        val label = if (online) "Online" else "Offline"
        if (row.presence == label) row else row.copy(presence = label)
      }
      post {
        if (all === previous && next != previous) { all = next; filter() }
      }
    }
  }
  private var backgroundColorValue = Color.parseColor("#DDE7EF")
  private var recordColor = Color.parseColor("#F5F8FA")
  private var textColor = Color.parseColor("#17212B")
  private var secondaryColor = Color.parseColor("#667784")
  private var tintColor = Color.parseColor("#3390EC")
  private var tintMutedColor = Color.parseColor("#DCEEFF")
  private var accentText = Color.WHITE
  private var paletteRaw = ""
  private val dialogColors get() = NativeDialogs.colors(runCatching { JSONObject(paletteRaw) }.getOrDefault(JSONObject()))
  private var refreshFilterStyle = true
  private val pageHeader = LinearLayout(context).apply {
    RootTabHeaderStyle.header(this)
  }
  private val pageTitle = TextView(context).apply {
    text = "Contacts"
    RootTabHeaderStyle.title(this)
  }
  private var discoveryActionStyle: String? = null
  private val discoveryAction = android.widget.ImageButton(context).apply {
    visibility = GONE
    scaleType = android.widget.ImageView.ScaleType.CENTER
    isFocusable = true
    setOnClickListener { showDiscoveryMenu() }
  }
  private val scanAction = android.widget.ImageButton(context).apply {
    scaleType = android.widget.ImageView.ScaleType.CENTER
    setImageDrawable(ProfileActionIconDrawable("scan", tintColor, dp(24)))
    isFocusable = true
    contentDescription = "Scan QR code"
    setOnClickListener { controlSink(mapOf("action" to "scan")) }
  }
  private val addGroupGlyph = android.widget.ImageView(context).apply {
    scaleType = android.widget.ImageView.ScaleType.CENTER
    setImageDrawable(ProfileActionIconDrawable("plus", NativeUiStyle.onFill(tintColor), dp(26)))
    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
  }
  private val addGroupLabel = TextView(context).apply {
    text = "New group"; textSize = NativeUiStyle.SUPPORT; gravity = Gravity.CENTER
    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
  }
  private val addGroupAction = LinearLayout(context).apply {
    orientation = VERTICAL; gravity = Gravity.CENTER
    setPadding(dp(12), dp(4), dp(12), dp(4))
    addView(addGroupGlyph, LayoutParams(dp(48), dp(48)))
    addView(addGroupLabel, LayoutParams(-2, -2).apply { topMargin = dp(3) })
    isFocusable = true
    contentDescription = "Create group"
    setOnClickListener { controlSink(mapOf("action" to "create-group")) }
  }
  private val input = EditText(context)
  private val searchToolbar = NativeSearchToolbar(context, input).apply {
    onClosed = { pageHeader.visibility = VISIBLE }
  }
  private val searchAction = android.widget.ImageButton(context).apply {
    scaleType = android.widget.ImageView.ScaleType.CENTER
    contentDescription = "Search"
    setOnClickListener {
      pageHeader.visibility = GONE
      searchToolbar.open()
    }
  }
  private val filterBar = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
  private val filterScroll = android.widget.HorizontalScrollView(context).apply {
    isHorizontalScrollBarEnabled = false; visibility = GONE; addView(filterBar)
  }
  private val scopeBar = LinearLayout(context).apply {
    orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; visibility = GONE
  }
  private val scopeButtons = listOf(true, false).map { only ->
    TextView(context).apply {
      gravity = Gravity.CENTER; textSize = NativeUiStyle.SUPPORT
      setPadding(dp(12), 0, dp(12), 0); isFocusable = true
      setOnClickListener {
        if (othersOnly != only) { othersOnly = only; bindScope(); buildDiscoverFilters(); filter() }
      }
      scopeBar.addView(this, LayoutParams(-2, dp(36)).apply { marginEnd = dp(6) })
    }
  }
  private val filterSummary = TextView(context).apply {
    textSize = 11f; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), 0, dp(16), 0)
    visibility = GONE
  }
  private val empty = TextView(context)
  private val rowAdapter = RowAdapter()
  private val headerContent = LinearLayout(context).apply {
    orientation = VERTICAL
    layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
  }
  private val headerAdapter = object : RecyclerView.Adapter<HeaderHolder>() {
    init { setHasStableIds(false) }
    override fun getItemCount() = 1
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): HeaderHolder {
      headerContent.layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
      return HeaderHolder(headerContent)
    }
    override fun onBindViewHolder(holder: HeaderHolder, position: Int) {}
  }
  private val list = RecyclerView(context).apply {
    layoutManager = LinearLayoutManager(context)
    adapter = ConcatAdapter(ConcatAdapter.Config.Builder().setStableIdMode(ConcatAdapter.Config.StableIdMode.NO_STABLE_IDS).build(), headerAdapter, rowAdapter)
    itemAnimator = null
    setPadding(0, dp(6), 0, dp(12)); clipToPadding = false
  }
  init {
    orientation = VERTICAL
    list.addItemDecoration(NativeListDivider(dp(70), firstItem = 1) {
      androidx.core.graphics.ColorUtils.blendARGB(backgroundColorValue, secondaryColor, .25f)
    })
    clipChildren = false; clipToPadding = false
    pageHeader.addView(pageTitle, LayoutParams(0, dp(RootTabHeaderStyle.HEIGHT), 1f))
    pageHeader.addView(discoveryAction, LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(4) })
    pageHeader.addView(scanAction, LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(8) })
    pageHeader.addView(searchAction, LayoutParams(dp(48), dp(48)))
    addView(pageHeader, LayoutParams(-1, dp(RootTabHeaderStyle.HEIGHT)))
    addView(searchToolbar, LayoutParams(-1, dp(56)))
    headerContent.addView(discoveryControls, LayoutParams(-1, -2))
    input.apply {
      setSingleLine(); textSize = 16f; hint = "Search contacts"; setPadding(dp(16), 0, dp(16), 0)
      inputType = android.text.InputType.TYPE_CLASS_TEXT; imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
      addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun afterTextChanged(s: Editable?) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
          query = s?.toString()?.trim()?.lowercase().orEmpty(); filter()
        }
      })
    }
    headerContent.addView(filterScroll, LayoutParams(-1, dp(50)).apply { setMargins(dp(12), 0, dp(12), dp(4)) })
    headerContent.addView(scopeBar, LayoutParams(-1, dp(40)).apply { setMargins(dp(16), 0, dp(12), dp(4)) })
    headerContent.addView(filterSummary, LayoutParams(-1, dp(24)).apply { setMargins(dp(12), 0, dp(12), dp(2)) })
    empty.textSize = NativeUiStyle.BODY; empty.gravity = Gravity.CENTER
    empty.accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE
    empty.setPadding(dp(24), dp(24), dp(24), dp(24)); empty.visibility = GONE
    headerContent.addView(empty, LayoutParams(-1, -2)); addView(list, LayoutParams(-1, 0, 1f))
    addView(addGroupAction, LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL })
    addGroupAction.visibility = GONE
  }
  fun setMode(value: String?) {
    val next = when (value) { "groups" -> "groups"; "discover" -> "discover"; else -> "contacts" }
    val changed = next != mode
    if (changed) { hasSnapshot = false; empty.visibility = GONE }
    mode = next
    if (mode != "discover") discoveryControls.dismissMenu()
    pageTitle.text = when (mode) { "groups" -> "Groups"; "discover" -> "Discover"; else -> "Contacts" }
    scanAction.visibility = if (mode == "contacts" || mode == "groups") VISIBLE else GONE
    discoveryAction.visibility = if (mode == "discover") VISIBLE else GONE
    addGroupAction.visibility = if (mode == "groups") VISIBLE else GONE
    searchAction.visibility = if (mode == "discover") GONE else VISIBLE
    if (changed) searchToolbar.close()
    if (!changed) return
    input.hint = "Search $mode"; input.setText("")
    discoveryControls.visibility = if (mode == "discover") VISIBLE else GONE
    filterScroll.visibility = if (mode == "discover") VISIBLE else GONE
    scopeBar.visibility = if (mode == "discover") VISIBLE else GONE
    filterSummary.visibility = if (mode == "discover" && hasSnapshot) VISIBLE else GONE
    if (mode == "discover") { bindDiscovery(); bindScope(); buildDiscoverFilters(); refreshWifiDisplay(); refreshBssidPreference() }
    headerAdapter.notifyItemChanged(0)
    reload()
  }
  fun refreshLabels() {
    if (labelsVersion == NativeUiStrings.version) return
    labelsVersion = NativeUiStrings.version
    val title = when (mode) { "groups" -> "Groups"; "discover" -> "Discover"; else -> "Contacts" }
    pageTitle.text = NativeUiStrings.get(mode, title)
    scanAction.contentDescription = NativeUiStrings.get("scan", "Scan") + " QR code"
    addGroupLabel.text = NativeUiStrings.get("newGroup", "New group")
    addGroupAction.contentDescription = NativeUiStrings.get("newGroup", "New group")
    input.hint = NativeUiStrings.get(if (mode == "groups") "searchGroups" else "searchContacts", "Search $mode")
    if (mode == "discover") { buildDiscoverFilters(); updateDiscoveryAction() }
    if (hasSnapshot) filter()
    if (rows.isNotEmpty()) rowAdapter.notifyItemRangeChanged(0, rows.size)
  }
  private fun bindScope() {
    scopeButtons.forEachIndexed { index, button ->
      val selected = othersOnly == (index == 0)
      val label = if (index == 0) NativeUiStrings.get("discoveryOthers", "Others only")
        else NativeUiStrings.get("discoveryEveryone", "Everyone")
      if (button.text != label) button.text = label
      val foreground = NativeUiStyle.textOn(if (selected) tintColor else secondaryColor,
        if (selected) tintMutedColor else backgroundColorValue)
      if (button.isSelected != selected || refreshFilterStyle || button.background == null) {
        button.isSelected = selected
        button.setTextColor(foreground)
        button.setTypeface(null, if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        button.background = actionSurface(if (selected) tintMutedColor else Color.TRANSPARENT, tintColor, dp(18))
      }
    }
  }
  private fun matchesDiscoverScope(row: Record) = !othersOnly || row.hasOtherOnline

  private fun buildDiscoverFilters() {
    bindScope()
    val options = listOf("all" to "All", "person" to "People", "bound" to "Bound", "unbound" to "Open", "market" to "Plaza")
    options.forEachIndexed { index, (key, label) ->
      val count = all.count { matchesDiscoverScope(it) && matchesDiscoverFilter(it, key) }
      val selected = key == discoverFilter
      val icon = when (key) { "all" -> "all"; "person" -> "members"; "bound" -> "groupBound"; "unbound" -> "groupOpen"; else -> "groupPlaza" }
      val existing = filterBar.getChildAt(index) as? TextView
      val button = if (existing?.tag == key) existing else TextView(context).apply {
        tag = key
        gravity = Gravity.CENTER
        textSize = NativeUiStyle.SUPPORT
        compoundDrawablePadding = dp(6)
        setPadding(dp(12), 0, dp(12), 0)
        isFocusable = true
        setOnClickListener { if (discoverFilter != key) { discoverFilter = key; buildDiscoverFilters(); filter() } }
      }
      if (button.parent == null) filterBar.addView(button, index, LayoutParams(-2, dp(48)).apply { setMargins(dp(2), 0, dp(2), 0) })
      val selectedChanged = button.isSelected != selected
      val targetText = NativeUiStrings.get(if (key == "person") "people" else if (key == "market") "plaza" else key, label)
      if (button.text != targetText) button.text = targetText
      button.contentDescription = "$label, $count found"
      if (selectedChanged || existing == null || refreshFilterStyle) {
        val foreground = NativeUiStyle.textOn(if (selected) tintColor else secondaryColor, if (selected) tintMutedColor else backgroundColorValue)
        button.isSelected = selected
        button.setTextColor(foreground)
        button.setTypeface(null, if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        button.setCompoundDrawables(ProfileActionIconDrawable(icon, foreground, dp(18)), null, null, null)
        button.background = actionSurface(if (selected) tintMutedColor else android.graphics.Color.TRANSPARENT, tintColor, dp(12))
      }
    }
    while (filterBar.childCount > options.size) filterBar.removeViewAt(filterBar.childCount - 1)
    refreshFilterStyle = false
  }
  fun setSessionContext(value: String?) {
    if (value == configRaw || value.isNullOrBlank()) return
    val next = JSONObject(value)
    if (next.optString("selfIdentityId") == config.optString("selfIdentityId")) {
      for (key in listOf("wifiName", "bssidShort", "bssidOn", "bssidBusy", "plazaBusy", "plazaError")) {
        if (!next.has(key) && config.has(key)) next.put(key, config.get(key))
      }
    }
    // The native preference is authoritative after the first read. The
    // retained RN tab can still send an older snapshot when it becomes active.
    if (bssidReady || bssidToggleBusy) {
      next.put("bssidOn", config.optBoolean("bssidOn"))
      next.put("bssidBusy", bssidToggleBusy)
    }
    if (next.optString("selfIdentityId") != config.optString("selfIdentityId")) {
      hasSnapshot = false
      empty.visibility = GONE
      plazaRequestId++
      plazaToggleBusy = false
      pendingPlazaValue = null
      pendingPlazaOwner = ""
      discoveryControls.setPlazaBusy(false)
      generation++
      val count = rows.size
      all = emptyList()
      rows = emptyList()
      if (count > 0) rowAdapter.notifyItemRangeRemoved(0, count)
      input.setText("")
    }
    configRaw = value; config = next; bindDiscovery(); reload()
  }
  fun setPalette(value: String?) {
    if (value.isNullOrBlank() || value == paletteRaw) return
    paletteRaw = value
    refreshFilterStyle = true
    val palette = JSONObject(value)
    fun color(name: String, fallback: Int) = runCatching { Color.parseColor(palette.getString(name)) }.getOrDefault(fallback)
    backgroundColorValue = color("background", backgroundColorValue); recordColor = color("backgroundRecord", recordColor)
    tintMutedColor = color("tintMuted", tintMutedColor); textColor = color("text", textColor)
    secondaryColor = color("textSecondary", secondaryColor); tintColor = color("tint", tintColor); accentText = color("textOnAccent", accentText)
    setBackgroundColor(backgroundColorValue); pageTitle.setTextColor(textColor)
    val scanInk = NativeUiStyle.textOn(tintColor, tintMutedColor)
    scanAction.setImageDrawable(ProfileActionIconDrawable("scan", scanInk, dp(24)))
    scanAction.background = actionSurface(tintMutedColor, scanInk, dp(24))
    addGroupGlyph.setImageDrawable(ProfileActionIconDrawable("plus", NativeUiStyle.onFill(tintColor), dp(26)))
    addGroupGlyph.background = actionSurface(tintColor, NativeUiStyle.onFill(tintColor), dp(24))
    addGroupLabel.setTextColor(NativeUiStyle.textOn(secondaryColor, backgroundColorValue))
    searchToolbar.palette(textColor, secondaryColor, color("backgroundElement", recordColor))
    searchAction.setImageDrawable(ProfileActionIconDrawable("search", textColor, dp(24)))
    searchAction.background = actionSurface(Color.TRANSPARENT, tintColor, dp(24))
    searchAction.contentDescription = NativeUiStrings.get("search", "Search")
    empty.setTextColor(NativeUiStyle.textOn(secondaryColor, backgroundColorValue))
    rowAdapter.notifyItemRangeChanged(0, rows.size)
    if (mode == "discover") buildDiscoverFilters()
    bindDiscovery()
  }
  override fun onAttachedToWindow() { super.onAttachedToWindow(); NativeDiscoverySnapshot.subscribe(discoveryListener); NativePlazaDirectory.subscribe(plazaDirectoryListener); subscribe(); refreshBssidPreference(); removeCallbacks(wifiDisplayRefresh); post(wifiDisplayRefresh) }
  override fun onDetachedFromWindow() { discoveryControls.dismissMenu(); generation++; observing = false; loadingKey = null; removeCallbacks(refreshSnapshot); removeCallbacks(wifiDisplayRefresh); NativeDiscoverySnapshot.unsubscribe(discoveryListener); NativePlazaDirectory.unsubscribe(plazaDirectoryListener); NativeChatChanges.unsubscribe(this); super.onDetachedFromWindow() }
  override fun onWindowVisibilityChanged(visibility: Int) {
    super.onWindowVisibilityChanged(visibility)
    if (isAttachedToWindow) { subscribe(); if (visibility == VISIBLE && mode == "discover") refreshWifiDisplay() }
  }
  override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
    super.onWindowFocusChanged(hasWindowFocus)
    if (isAttachedToWindow) {
      subscribe()
      if (hasWindowFocus) { refreshBssidPreference(); if (mode == "discover") refreshWifiDisplay() }
    }
  }
  override fun onVisibilityAggregated(isVisible: Boolean) {
    super.onVisibilityAggregated(isVisible)
    if (isAttachedToWindow) {
      subscribe()
      if (isVisible && mode == "discover") refreshBssidPreference()
    }
  }
  private fun subscribe() {
    if (isAttachedToWindow && isShown) everShown = true
    val active = isAttachedToWindow && (isShown || !everShown) && windowVisibility == VISIBLE && hasWindowFocus()
    if (active == observing) return
    observing = active
    if (active) {
      NativeChatChanges.subscribe(this, context) { invalidateSnapshot() }
      reload(force = false)
    } else { removeCallbacks(refreshSnapshot); NativeChatChanges.unsubscribe(this) }
  }
  private fun refreshWifiDisplay() {
    if (!isAttachedToWindow || mode != "discover") return
    NativeChatSessionStore.execute {
      val display = NativeLanTransportDispatch.discoveryWifiDisplay()
      post {
        if (!isAttachedToWindow || mode != "discover") return@post
        config.put("wifiName", display["wifiName"].orEmpty())
          .put("bssidShort", display["bssidShort"].orEmpty())
        wifiDisplayReady = true
        bindDiscovery()
        notifyDataReady()
      }
    }
  }
  private fun handleDiscoveryControl(event: Map<String, Any>) {
    if (event["action"] == "bssid") {
      handleBssidToggle(event["enabled"] as? Boolean == true)
      return
    }
    if (event["action"] == "scan") {
      if (discoveryToggleBusy) return
      discoveryToggleBusy = true
      val targetRunning = !NativeLanTransportDispatch.isDiscoveryRunning()
      bindDiscovery()
      val accepted = NativeLanTransportDispatch.setDiscoveryRunning(targetRunning) { error ->
        post {
          discoveryToggleBusy = false
          bindDiscovery()
          if (error != null) config.put("note", error.message ?: "Could not change discovery state")
          else {
            config.put("note", "")
            if (targetRunning) maybePromptAutoDiscovery()
          }
          reload()
        }
      }
      if (!accepted) {
        discoveryToggleBusy = false
        bindDiscovery()
        config.put("note", "Native discovery service is unavailable")
        bindDiscovery()
      }
      return
    }
    if (event["action"] != "plaza") { controlSink(event); return }
    if (plazaToggleBusy) return
    plazaToggleBusy = true
    config.put("plazaError", "")
    config.put("plazaBusy", true)
    discoveryControls.setPlazaBusy(true)
    val owner = config.optString("selfIdentityId")
    val requestedState = event["enabled"] as? Boolean == true
    val requestId = ++plazaRequestId
    pendingPlazaOwner = owner
    pendingPlazaValue = requestedState
    config.put("plazaOn", requestedState)
    bindDiscovery()
    NativeLanTransportDispatch.setPlazaEnabled(event["enabled"] as? Boolean == true) { state, error ->
      post {
        if (requestId != plazaRequestId) return@post
        plazaToggleBusy = false
        pendingPlazaValue = null
        pendingPlazaOwner = ""
        config.put("plazaBusy", false)
        discoveryControls.setPlazaBusy(false)
        if (error != null || state == null) {
          config.put("plazaError", "Could not update Plaza. Please try again.")
        } else if (state.ownerIdentityId == owner) {
          config.put("plazaOn", state.enabled).put("plazaError", "")
        }
        bindDiscovery()
        reload()
      }
    }.also { accepted ->
      if (!accepted) post {
        if (requestId != plazaRequestId) return@post
        plazaToggleBusy = false
        pendingPlazaValue = null
        pendingPlazaOwner = ""
        config.put("plazaBusy", false)
        discoveryControls.setPlazaBusy(false)
        config.put("plazaError", "Plaza service unavailable. Please try again.")
        bindDiscovery()
      }
    }
  }

  private fun handleBssidToggle(enabled: Boolean) {
    if (bssidToggleBusy || mode != "discover") return
    val current = config.optBoolean("bssidOn")
    if (enabled == current) return
    if (!enabled) {
      NativeDialogs.builder(context, dialogColors)
        .setTitle("Turn off BSSID?")
        .setMessage("You will stay in the gateway-only cohort and may not see peers who keep BSSID on.")
        .setNegativeButton("Cancel") { _, _ -> reload() }
        .setPositiveButton("Turn off") { _, _ -> saveBssidPreference(false) }
        .showThemed(dialogColors)
      return
    }
    NativeDialogs.builder(context, dialogColors)
      .setTitle("Find more with BSSID")
      .setMessage(
        "This uses your Wi-Fi name (SSID) and access-point address (BSSID) so peers on the same AP can find each other more precisely.\n\n" +
          "Android only exposes SSID/BSSID when Location (precise) is allowed and Location is on. LanLocalChat does not use GPS tracking.\n\n" +
          "If you leave this off (or deny location), you stay in the gateway-only cohort and will not discover peers who turned Find more with BSSID on."
      )
      .setNegativeButton("Not now") { _, _ -> reload() }
      .setPositiveButton("Enable") { _, _ -> requestBssidLocation() }
      .showThemed(dialogColors)
  }

  private fun maybePromptAutoDiscovery() {
    if (mode != "discover" || !isAttachedToWindow) return
    NativeChatSessionStore.execute {
      val enabled = NativeLanTransportDispatch.autoDiscoveryEnabled()
      post {
        if (enabled || mode != "discover" || !isAttachedToWindow) return@post
        NativeDialogs.builder(context, dialogColors)
          .setTitle("Auto discovery")
          .setMessage("Start discovery automatically when you next open the app?")
          .setNegativeButton("Not now", null)
          .setPositiveButton("Enable") { _, _ ->
            NativeChatSessionStore.execute {
              val saved = NativeLanTransportDispatch.setAutoDiscoveryEnabled(true)
              post {
                if (!saved) {
                  config.put("note", "Could not save the auto-discovery preference")
                  bindDiscovery()
                }
              }
            }
          }
          .showThemed(dialogColors)
      }
    }
  }

  private fun requestBssidLocation() {
    val fine = Manifest.permission.ACCESS_FINE_LOCATION
    if (ContextCompat.checkSelfPermission(context, fine) == PackageManager.PERMISSION_GRANTED) {
      saveBssidPreference(true)
      return
    }
    bssidToggleBusy = true
    bssidReadGeneration++
    bssidReadPending = false
    config.put("bssidBusy", true)
    bindDiscovery()
    val requester = requestFineLocation
    if (requester == null) {
      finishBssidRequest(false, false)
      return
    }
    requester { granted, canAskAgain -> post { finishBssidRequest(granted, canAskAgain) } }
  }

  private fun finishBssidRequest(granted: Boolean, canAskAgain: Boolean) {
    if (!granted) {
      bssidToggleBusy = false
      config.put("bssidBusy", false).put("bssidOn", false)
        .put("note", "Location denied — staying in gateway-only discovery.")
      bindDiscovery()
      if (!canAskAgain) {
        NativeDialogs.builder(context, dialogColors)
          .setTitle("Precise location needed")
          .setMessage("Open system Settings → LanLocalChat → Location → Allow while using the app (precise). Then return and turn on Find more with BSSID again.")
          .setNegativeButton("Cancel", null)
          .setPositiveButton("Open Settings") { _, _ ->
            runCatching {
              context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
              })
            }.onFailure { config.put("note", "Could not open system Settings") }
          }
          .showThemed(dialogColors)
      }
      return
    }
    saveBssidPreference(true)
  }

  private fun saveBssidPreference(enabled: Boolean) {
    bssidToggleBusy = true
    bssidReadGeneration++
    bssidReadPending = false
    config.put("bssidBusy", true)
    bindDiscovery()
    NativeChatSessionStore.execute {
      val saved = NativeLanTransportDispatch.setFindMoreWithBssid(enabled)
      val servicesEnabled = runCatching {
        val location = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        LocationManagerCompat.isLocationEnabled(location)
      }.getOrDefault(false)
      post {
        bssidToggleBusy = false
        config.put("bssidBusy", false)
        if (!saved) {
          config.put("note", "Native discovery preferences are unavailable")
        } else {
          config.put("bssidOn", enabled)
          config.put("note", if (!enabled) "" else if (servicesEnabled) {
            "Find more with BSSID on — SSID/BSSID included when readable."
          } else {
            "Find more with BSSID on, but Location services are off — SSID/BSSID may stay empty."
          })
        }
        bindDiscovery()
      }
    }
  }

  private fun refreshBssidPreference() {
    if (!isAttachedToWindow || mode != "discover" || bssidToggleBusy || bssidReadPending) return
    bssidReadPending = true
    val generation = ++bssidReadGeneration
    NativeChatSessionStore.execute {
      val enabled = NativeLanTransportDispatch.findMoreWithBssidEnabled()
      post {
        if (generation != bssidReadGeneration) return@post
        bssidReadPending = false
        if (!isAttachedToWindow || mode != "discover" || bssidToggleBusy) return@post
        config.put("bssidOn", enabled)
        bssidReady = true
        bindDiscovery()
        notifyDataReady()
      }
    }
  }

  private fun bindDiscovery() {
    if (mode == "contacts") return
    val running = NativeLanTransportDispatch.isDiscoveryRunning()
    val owner = config.optString("selfIdentityId")
    val plaza = NativeLanTransportDispatch.getPlazaSessionProjection()
    config.put("scanning", running).put("discoveryOn", running).put("scanBusy", discoveryToggleBusy)
      .put("plazaOn", plaza?.let { it.ownerIdentityId == owner && it.enabled } == true)
      .put("plazaOnline", NativeLanTransportDispatch.isPlazaOnline(owner))
    if (plazaToggleBusy && owner == pendingPlazaOwner) pendingPlazaValue?.let { config.put("plazaOn", it) }
    if (mode == "discover") {
      discoveryControls.bind(config, textColor, secondaryColor, tintColor)
      updateDiscoveryAction()
    }
  }

  private fun showDiscoveryMenu() {
    bindDiscovery()
    discoveryControls.showMenu(discoveryAction, recordColor)
  }

  private fun updateDiscoveryAction() {
    val style = "$textColor:$tintColor:${NativeUiStrings.version}"
    if (style == discoveryActionStyle) return
    discoveryActionStyle = style
    val label = NativeUiStrings.get("discover", "Discovery") + " · Settings"
    discoveryAction.contentDescription = label
    if (android.os.Build.VERSION.SDK_INT >= 26) discoveryAction.tooltipText = label
    discoveryAction.setImageDrawable(ProfileActionIconDrawable("more", textColor, dp(24)))
    discoveryAction.background = actionSurface(Color.TRANSPARENT, tintColor, dp(24))
  }

  private fun notifyDataReady() {
    if (hasSnapshot && (mode != "discover" || (wifiDisplayReady && bssidReady))) onDataReady?.invoke()
  }

  private fun reload(force: Boolean = true) {
    if (force) { snapshotRevision++; loadedKey = null }
    if (!observing) return
    val key = DirectoryKey(mode, config.toString(), NativeChatChanges.revision, snapshotRevision)
    if (!force && (loadedKey == key || loadingKey == key)) return
    loadingKey = key
    bindDiscovery()
    val token = ++generation; val settings = JSONObject(config.toString()); val section = mode
    NativeChatSessionStore.execute {
      val result = runCatching {
        val db = NativeChatSessionStore.readDatabase(context)
        val output = ArrayList<Record>(); val self = settings.optString("selfIdentityId")
        if (self.isBlank()) return@runCatching output
        if (section == "discover") {
          val snapshot = JSONObject(NativeDiscoverySnapshot.snapshot(self))
          val plazaOnline = settings.optBoolean("plazaOnline")
          val plazaAdverts = org.json.JSONArray(NativePlazaDirectory.snapshot())
          val remotePlazas = (0 until plazaAdverts.length()).map { plazaAdverts.getJSONObject(it).optString("plazaId") }.toSet()
          val joinedPlazas = mutableSetOf<String>()
          db.rawQuery("SELECT plaza_id, name FROM plaza_subscriptions WHERE owner_id = ? AND joined = 1 ORDER BY updated_at DESC", arrayOf(self)).use {
            while (it.moveToNext()) {
              val id = it.getString(0)
              joinedPlazas.add(id)
              val name = it.getString(1)
              output.add(Record(id, "plaza", formatPlazaTitle(name), "Public plaza", if (plazaOnline) "Online" else "Offline", search = "$name $id", local = true, hasOtherOnline = plazaOnline && id in remotePlazas,
                presenceSource = DialogPresence("", "", null, null, true, self)))
            }
          }
          for (i in 0 until plazaAdverts.length()) {
            val plaza = plazaAdverts.getJSONObject(i)
            val id = plaza.optString("plazaId")
            if (id.isNotBlank() && !joinedPlazas.contains(id)) {
              val name = plaza.optString("name", id)
              output.add(Record(id, "plaza", formatPlazaTitle(name), "Public plaza", if (plazaOnline) "Online" else "Offline", search = "$name $id",
                presenceSource = DialogPresence("", "", null, null, true, self)))
            }
          }
          if (!snapshot.optBoolean("running")) return@runCatching output.toList()
          db.rawQuery("SELECT nickname, avatar_id FROM identities WHERE identity_id = ?", arrayOf(self)).use {
            if (it.moveToFirst()) output.add(Record(self, "peer", it.getString(0), "Your profile", "You", it.getInt(1), local = true))
          }
          val contactStatuses = mutableMapOf<String, String>()
          db.rawQuery("SELECT identity_id, status FROM contacts", null).use { while (it.moveToNext()) contactStatuses[it.getString(0)] = it.getString(1) }
          val peers = snapshot.getJSONArray("peers")
          for (i in 0 until peers.length()) {
            val peer = peers.getJSONObject(i); val id = peer.getString("identityId")
            if (id == self) continue
            val status = contactStatuses[id] ?: "new"
            output.add(Record(id, "peer", peer.optString("nickname", id), if (status == "accepted") "Contact" else "Nearby · $status", "Online"))
          }
          val own = mutableSetOf<String>()
          val groups = snapshot.getJSONArray("groups")
          db.rawQuery("SELECT g.group_id, g.group_name, g.group_type FROM groups g JOIN group_members mine ON mine.group_id = g.group_id WHERE mine.identity_id = ?", arrayOf(self)).use {
            while (it.moveToNext()) { val id = it.getString(0); own.add(id); val type = it.getString(2)
              val source = DialogPresence("", "", type, null)
              output.add(Record(id, "group", it.getString(1), if (type == "lan_bound") "Bound LAN group" else "Open LAN group",
                if (source.online(System.currentTimeMillis(), context)) "Online" else "Offline", groupType = type, local = true, presenceSource = source,
                hasOtherOnline = NativeChatSessionStore.groupPresenceSummary(context, id, self).second > 1)) }
          }
          for (i in 0 until groups.length()) {
            val group = groups.getJSONObject(i); val id = group.getString("groupId"); if (own.contains(id)) continue
            val type = group.optString("groupType")
            output.add(Record(id, "group", group.optString("groupName", id), if (type == "lan_bound") "Bound LAN group" else "Open LAN group", "Online", groupType = type))
          }
          return@runCatching output.toList()
        }
        val discoveryOn = settings.optBoolean("discoveryOn")
        if (section == "groups") {
          val plazaOnline = settings.optBoolean("plazaOnline")
          db.rawQuery("SELECT plaza_id, name FROM plaza_subscriptions WHERE owner_id = ? AND joined = 1 ORDER BY updated_at DESC", arrayOf(self)).use {
            while (it.moveToNext()) {
              val id = it.getString(0); val name = it.getString(1)
              output.add(Record(id, "plaza", formatPlazaTitle(name), "Public plaza", if (plazaOnline) "Online" else "Offline", search = "$name $id",
                presenceSource = DialogPresence("", "", null, null, true, self)))
            }
          }
          db.rawQuery("SELECT g.group_id, g.group_name, g.group_type, g.bound_lan_hint FROM groups g JOIN group_members mine ON mine.group_id = g.group_id WHERE mine.identity_id = ? ORDER BY g.joined_at DESC", arrayOf(self)).use {
            while (it.moveToNext()) {
              val id = it.getString(0); val title = it.getString(1); val type = it.getString(2)
              val online = NativeChannelAvailability.groupOnline(context, type, it.getString(3))
              output.add(Record(id, "group", title, if (type == "lan_bound") boundLabel(it.getString(3)) else "Open LAN group", if (online) "Online" else "Offline", search = "$title $id $type",
                presenceSource = DialogPresence("", "", type, it.getString(3))))
            }
          }
        } else {
          db.rawQuery("SELECT nickname, avatar_id FROM identities WHERE identity_id = ? LIMIT 1", arrayOf(self)).use {
            if (it.moveToFirst()) output.add(Record(self, "peer", it.getString(0).orEmpty(), "Saved messages",
              if (expo.modules.lantransport.LanWifiNetwork.isLanWifiAvailable(context)) "Online" else "Offline", it.getInt(1), local = true,
              presenceSource = DialogPresence(self, "", null, null, self = true)))
          }
          db.rawQuery("SELECT identity_id, nickname, remark, status, updated_at, public_key FROM contacts ORDER BY updated_at DESC", null).use {
          while (it.moveToNext()) {
            val id = it.getString(0); val nickname = it.getString(1).orEmpty(); val remark = it.getString(2).orEmpty(); val status = it.getString(3)
            if (id == self) continue
            val effective = if (status == "incoming" && System.currentTimeMillis() - it.getLong(4) > 600_000L) "discovered" else status
            val now = System.currentTimeMillis()
            val publicKey = it.getString(5).orEmpty()
            val live = expo.modules.lantransport.LanWifiNetwork.isLanWifiAvailable(context) && (NativeDiscoverySnapshot.isPeerRecentlyLive(id, now, 5_000L, 8_000L) ||
              (publicKey.isNotBlank() && NativeDiscoverySnapshot.isPublicKeyRecentlyLive(publicKey, now, 5_000L, 8_000L)))
            output.add(Record(id, "peer", remark.ifBlank { nickname }, if (effective == "accepted") "Contact" else "Friend · $effective",
              if (live) "Online" else "Offline", if (id == self) settings.optInt("selfAvatarId", 1) else 1, "$nickname $remark $id $status",
              presenceSource = DialogPresence(id, publicKey, null, null)))
          }
          }
        }
        output.toList()
      }
      post {
        if (token != generation || !isAttachedToWindow) return@post
        loadingKey = null
        result.onSuccess {
          if (settings.optString("selfIdentityId").isBlank()) return@onSuccess
          loadedKey = key
          hasSnapshot = true
          all = it
          if (mode == "discover") buildDiscoverFilters()
          filter()
          notifyDataReady()
        }.onFailure {
          hasSnapshot = true
          empty.text = "Could not load $mode"
          empty.visibility = VISIBLE
          notifyDataReady()
        }
      }
    }
  }
  private fun matchesDiscoverFilter(row: Record, key: String) = when (key) {
    "person" -> row.kind == "peer"
    "bound" -> row.kind == "group" && row.groupType == "lan_bound"
    "unbound" -> row.kind == "group" && row.groupType != "lan_bound"
    "market" -> row.kind == "plaza"
    else -> true
  }
  private fun formatPlazaTitle(name: String): String = "#${name.trim().replace(Regex("^#+\\s*"), "").ifBlank { "Plaza" }}"
  private fun filter() {
    val next = all.filter { row ->
      val matchesQuery = query.isBlank() || row.search.lowercase().contains(query)
      val matchesFilter = mode != "discover" ||
        (matchesDiscoverScope(row) && matchesDiscoverFilter(row, discoverFilter))
      matchesQuery && matchesFilter
    }
    if (mode == "discover") discoveryControls.setRadarTargets(next.map {
      NativeDiscoveryControls.RadarTarget(it.id, it.kind, it.title)
    })
    val previous = rows
    if (previous != next) {
      val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
      override fun getOldListSize() = previous.size
      override fun getNewListSize() = next.size
      override fun areItemsTheSame(a: Int, b: Int) = previous[a].key == next[b].key
      override fun areContentsTheSame(a: Int, b: Int) = previous[a] == next[b]
      override fun getChangePayload(a: Int, b: Int): Any? =
        if (previous[a].copy(presence = next[b].presence) == next[b]) PRESENCE_CHANGED else null
    })
      rows = next; diff.dispatchUpdatesTo(rowAdapter)
    }
    if (mode == "discover") {
      filterSummary.visibility = if (hasSnapshot) VISIBLE else GONE
      filterSummary.setTextColor(secondaryColor)
      val label = when (discoverFilter) { "person" -> "People"; "bound" -> "Bound"; "unbound" -> "Open"; "market" -> "Plaza"; else -> "All" }
      val summary = "${next.size} found · $label"
      if (filterSummary.text != summary) filterSummary.text = summary
    }
    // Discovery already has its scan control and result count. An empty hint
    // between the first snapshot and incoming advertisements causes a layout jump.
    empty.visibility = if (hasSnapshot && next.isEmpty() && mode != "discover") VISIBLE else GONE
    if (next.isNotEmpty()) return
    val emptyLabel = if (query.isNotBlank()) "No matches" else if (mode == "groups") "No groups yet · Create one with +" else if (mode == "discover") if (config.optBoolean("scanning")) "Nothing discovered yet · Stay on the same Wi-Fi" else "Discovery is off · Tap the radar icon to start" else "No contacts · Discover a peer or scan their QR"
    val translated = NativeUiStrings.get(when {
      query.isNotBlank() -> "noMatches"
      mode == "groups" -> "noGroups"
      mode == "discover" && config.optBoolean("scanning") -> "discoveryEmpty"
      mode == "discover" -> "discoveryOff"
      else -> "noContacts"
    }, emptyLabel)
    if (empty.text != translated) empty.text = translated
  }
  private inner class RowAdapter : RecyclerView.Adapter<Holder>() {
    init { setHasStableIds(false) }
    override fun getItemCount() = rows.size
    override fun onCreateViewHolder(parent: ViewGroup, type: Int) = Holder()
    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(rows[position])
    override fun onBindViewHolder(holder: Holder, position: Int, payloads: MutableList<Any>) {
      if (payloads.isNotEmpty() && payloads.all { it === PRESENCE_CHANGED }) holder.bindPresence(rows[position])
      else holder.bind(rows[position])
    }
  }
  private class HeaderHolder(view: View) : RecyclerView.ViewHolder(view)
  private inner class Holder : RecyclerView.ViewHolder(object : LinearLayout(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
      val slot = getChildAt(0) as? android.widget.FrameLayout
      // Measure text first so recycled rows can also shrink after a long title.
      slot?.layoutParams?.let { it.height = 0 }
      super.onMeasure(widthMeasureSpec, heightMeasureSpec)
      if (slot == null) return
      // Match Chats: leave breathing room between adjacent circular avatars.
      val clearance = (8 * resources.displayMetrics.density + .5f).toInt()
      val diameter = (measuredHeight - paddingTop - paddingBottom - clearance).coerceAtLeast(0)
      val gutter = (20 * resources.displayMetrics.density + .5f).toInt()
      slot.layoutParams.width = diameter + gutter
      slot.layoutParams.height = diameter
      for (index in 0 until slot.childCount) {
        slot.getChildAt(index).layoutParams.apply { width = diameter; height = diameter }
      }
      super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
  }) {
    private val root = itemView as LinearLayout
    private val avatar = ImageView(context)
    private val initials = TextView(context)
    private val title = TextView(context)
    private val meta = TextView(context)
    private val chevron = TextView(context)
    private val entityBadge = NativeEntityBadge(resources.displayMetrics.density)
    init {
      root.orientation = HORIZONTAL; root.gravity = Gravity.CENTER_VERTICAL
      root.setPadding(dp(16), 0, dp(12), 0); root.minimumHeight = dp(64)
      root.layoutParams = RecyclerView.LayoutParams(-1, -2)
      val image = NativeConversationHeaderViews.avatarSlot(context, entityBadge, avatar, initials)
      avatar.scaleType = ImageView.ScaleType.CENTER_CROP; avatar.clipToOutline = true
      avatar.outlineProvider = object : android.view.ViewOutlineProvider() { override fun getOutline(view: View, outline: android.graphics.Outline) { outline.setOval(0, 0, view.width, view.height) } }
      initials.gravity = Gravity.CENTER; initials.textSize = 15f
      root.addView(image, LayoutParams(NativeConversationHeaderViews.slotWidth(context), -1).apply { marginEnd = dp(4) })
      title.textSize = 16f; title.maxLines = 2; title.ellipsize = android.text.TextUtils.TruncateAt.END; title.setTypeface(null, 1)
      meta.textSize = 12f; meta.maxLines = 1; meta.ellipsize = android.text.TextUtils.TruncateAt.END
      root.addView(LinearLayout(context).apply {
        orientation = VERTICAL; setPadding(0, dp(4), 0, dp(4))
        addView(title); addView(meta, LayoutParams(-1, -2).apply { topMargin = dp(3) })
      }, LayoutParams(0, -2, 1f))
      chevron.text = "›"; chevron.textSize = 26f; chevron.gravity = Gravity.CENTER
      root.addView(chevron, LayoutParams(dp(24), dp(36)))
    }
    fun bind(row: Record) {
      root.background = actionSurface(Color.TRANSPARENT, tintColor, 0)
      title.text = row.title; title.setTextColor(textColor); meta.text = NativeUiStrings.display(row.type); meta.setTextColor(NativeUiStyle.textOn(secondaryColor, backgroundColorValue)); chevron.setTextColor(secondaryColor)
      entityBadge.update(if (row.kind == "peer") "p2p" else row.kind, row.presence == "Online", backgroundColorValue)
      avatar.visibility = if (row.kind == "peer") VISIBLE else GONE; initials.visibility = if (row.kind == "peer") GONE else VISIBLE
      if (row.kind == "peer") avatar.setImageBitmap(AvatarBitmapCache.get(resources, row.avatar))
      else { initials.text = row.title.take(2); initials.setTextColor(NativeUiStyle.onFill(tintColor)); initials.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(tintColor) } }
      root.contentDescription = "${row.title}, ${row.type}, ${row.presence}"
      root.setOnClickListener {
        if (row.kind == "plaza") NativePlazaOpenTiming.begin()
        (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)?.hideSoftInputFromWindow(input.windowToken, 0)
        input.clearFocus()
        if (mode == "contacts" && row.local && row.kind == "peer" && row.id == config.optString("selfIdentityId")) {
          NativeChatEntry.open("p2p:${row.id}:${row.id}", row.title, 0)
          return@setOnClickListener
        }
        val isSelf = mode == "discover" && row.kind == "peer" && row.id == config.optString("selfIdentityId")
        val position = IntArray(2)
        val image = (avatar.parent as? View) ?: avatar
        image.getLocationOnScreen(position)
        val density = resources.displayMetrics.density
        val origin = JSONObject().put("x", position[0] / density).put("y", position[1] / density)
          .put("width", image.width / density).put("height", image.height / density).put("avatarId", row.avatar)
        val details = JSONObject().put("title", row.title).put("origin", origin)
        val native = !isSelf && row.kind != "plaza" && NativeChatEntry.openProfile(row.kind, row.id, mode, details) != null
        eventSink(mapOf("id" to row.id, "kind" to row.kind, "title" to row.title, "nativeOpened" to native))
      }
    }
    fun bindPresence(row: Record) {
      meta.text = NativeUiStrings.display(row.type)
      entityBadge.update(if (row.kind == "peer") "p2p" else row.kind, row.presence == "Online", backgroundColorValue)
      root.contentDescription = "${row.title}, ${row.type}, ${row.presence}"
    }
  }
  private companion object { val PRESENCE_CHANGED = Any() }
  private fun boundLabel(hint: String?): String {
    if (hint.isNullOrBlank()) return "LAN"
    val parts = hint.split('|'); val bssid = parts.firstOrNull { it.startsWith("bssid:") }?.removePrefix("bssid:")
    val raw = bssid?.replace(":", "")?.takeLast(8) ?: parts.firstOrNull { it.startsWith("subnet:") }?.removePrefix("subnet:") ?: parts.firstOrNull { it.startsWith("ip:") }?.removePrefix("ip:") ?: hint
    return "LAN " + if (raw.length > 18) raw.take(17) + "…" else raw
  }
  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
