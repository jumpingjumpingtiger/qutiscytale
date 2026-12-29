package expo.modules.chatthread

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.location.LocationManager
import android.net.Uri
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import expo.modules.interfaces.permissions.PermissionsStatus
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import expo.modules.lantransport.NativeLanTransportDispatch
import org.json.JSONArray
import org.json.JSONObject

class NativeSettingsListView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  override val shouldUseAndroidLayout = true
  private val onAction by EventDispatcher()
  internal var onActionSink: ((Map<String, Any>) -> Unit)? = null
  internal var onReadySink: (() -> Unit)? = null
  private fun dispatchOnAction(event: Map<String, Any>) {
    onActionSink?.invoke(event) ?: onAction(event)
  }
  private val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(12), dp(12), dp(28)) }
  private val scroll = ScrollView(context).apply { addView(column) }
  private var structure = ""
  private val rowUpdates = mutableListOf<(JSONObject) -> Unit>()
  private var lastModel: String? = null
  private val dialogColors get() = NativeDialogs.colors(runCatching { JSONObject(lastModel ?: "{}") }.getOrDefault(JSONObject()).optJSONObject("palette") ?: JSONObject())
  private var generation = 0
  private var accountDirectory: NativeAccountDirectoryView? = null
  private var bssidBusy = false
  private var requestFineLocation: (((Boolean, Boolean) -> Unit) -> Unit)? = null
  init {
    appContext.permissions?.let { manager ->
      requestFineLocation = { complete ->
        manager.askForPermissions({ response ->
          val result = response[Manifest.permission.ACCESS_FINE_LOCATION]
          complete(result?.status == PermissionsStatus.GRANTED, result?.canAskAgain == true)
        }, Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
      }
    }
    addView(scroll, ViewGroup.LayoutParams(-1, -1))
  }
  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    refreshBssidPreference()
    val raw = lastModel
    if (raw != null && accountDirectory != null) {
      lastModel = null
      setModel(raw)
    }
  }
  override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
    super.onWindowFocusChanged(hasWindowFocus)
    if (hasWindowFocus) refreshBssidPreference()
  }
  fun setModel(raw: String?) {
    if (raw == lastModel) return
    val previousY = scroll.scrollY; val token = ++generation
    val model = JSONObject(raw ?: "{}")
    lastModel = raw
    if (model.optBoolean("identityAccountMode") && model.optBoolean("nativeIdentityDirectory")) {
      val directory = accountDirectory ?: NativeAccountDirectoryView(context) { dispatchOnAction(it) }.also {
        column.removeAllViews()
        column.addView(it, LinearLayout.LayoutParams(-1, -2))
        accountDirectory = it
        scroll.isFillViewport = false
        column.gravity = Gravity.TOP
      }
      val palette = model.optJSONObject("palette") ?: JSONObject()
      val base = runCatching { Color.parseColor(palette.optString("background", "#DDE7F1")) }.getOrDefault(Color.LTGRAY)
      setBackgroundColor(base)
      NativeChatSessionStore.execute {
        val result = runCatching { JSONArray(NativeAppRepository.identities(context)) }
        post {
          if (token != generation || lastModel != raw || !isAttachedToWindow) return@post
          result.onSuccess {
            directory.update(it, model.optString("activeIdentityId"), model.optBoolean("identityActionsDisabled"), palette)
          }.onFailure {
            android.util.Log.w("NativeAccounts", "Could not load accounts", it)
          }
          onReadySink?.invoke()
        }
      }
      return
    }
    accountDirectory = null
    val centerContent = model.optBoolean("centerContent")
    scroll.isFillViewport = centerContent
    column.gravity = if (centerContent) Gravity.CENTER_VERTICAL else Gravity.TOP
    // Preserve focus and scroll when only switch values, busy flags or subtitles change.
    val shape = JSONObject(model.toString())
    val groups = shape.optJSONArray("sections") ?: JSONArray()
    val values = mutableListOf<JSONObject>()
    for (i in 0 until groups.length()) {
      val items = groups.getJSONObject(i).optJSONArray("items") ?: continue
      for (j in 0 until items.length()) {
        val item = items.getJSONObject(j)
        values.add(JSONObject(item.toString()))
        item.remove("disabled")
        item.remove("subtitle")
        if (item.has("checked")) item.put("checked", false)
      }
    }
    val key = shape.toString()
    if (!model.optBoolean("nativeIdentityDirectory") && structure == key && values.size == rowUpdates.size) {
      values.forEachIndexed { index, item -> rowUpdates[index](item) }
      return
    }
    structure = key
    rowUpdates.clear()
    scroll.post { if (token == generation) scroll.scrollTo(0, previousY) }
    val palette = model.optJSONObject("palette") ?: JSONObject()
    fun color(key: String, fallback: String) = runCatching { Color.parseColor(palette.optString(key, fallback)) }.getOrDefault(Color.parseColor(fallback))
    val text = color("text", "#182334"); val secondary = color("textSecondary", "#68788E"); val tint = color("tint", "#187A58")
    val surface = color("backgroundElement", "#F0F4F8")
    val baseSurface = color("background", "#DDE7F1")
    setBackgroundColor(baseSurface); column.removeAllViews()
    val onboarding = model.optBoolean("onboardingCards")
    if (onboarding) {
      column.addView(NativeOnboardingCards(context, palette) { id ->
        if (!model.optBoolean("identityActionsDisabled")) dispatchOnAction(mapOf("id" to id))
      }, LinearLayout.LayoutParams(-1, -2))
    }
    val introTitle = model.optString("introTitle").trim()
    if (introTitle.isNotEmpty()) {
      column.addView(TextView(context).apply {
        this.text = introTitle
        textSize = 24f
        setTypeface(null, android.graphics.Typeface.BOLD)
        setTextColor(text)
        setPadding(dp(4), 0, dp(4), dp(4))
      }, LinearLayout.LayoutParams(-1, -2))
      val introSubtitle = model.optString("introSubtitle").trim()
      if (introSubtitle.isNotEmpty()) column.addView(TextView(context).apply {
        this.text = introSubtitle
        textSize = 15f
        setTextColor(NativeUiStyle.textOn(secondary, baseSurface))
        setPadding(dp(4), 0, dp(4), dp(12))
      }, LinearLayout.LayoutParams(-1, -2))
    }
    val sections = model.optJSONArray("sections") ?: JSONArray()
    for (i in 0 until sections.length()) {
      val section = sections.getJSONObject(i)
      val title = section.optString("title")
      if (title.isNotBlank()) column.addView(TextView(context).apply { this.text = title; textSize = 13f; setTextColor(NativeUiStyle.textOn(secondary, baseSurface)); setPadding(dp(4), dp(16), 0, dp(8)) })
      val group = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; background = GradientDrawable().apply { setColor(color("backgroundElement", "#F0F4F8")); cornerRadius = dp(14).toFloat() } }
      val items = section.optJSONArray("items") ?: continue
      for (j in 0 until items.length()) {
        val item = items.getJSONObject(j); val id = item.getString("id"); val label = item.getString("label")
        val row = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(12), dp(14), dp(12)); minimumHeight = dp(64) }
        val icon = when (item.optString("icon")) {
          "account" -> "members"
          "deletion" -> "delete"
          "opensource" -> "files"
          "" -> if (id == "install") "device" else "settings"
          else -> item.optString("icon")
        }
        row.addView(ImageView(context).apply {
          if (item.has("avatar")) setImageBitmap(AvatarBitmapCache.get(resources, item.optInt("avatar", 1)))
          else setImageDrawable(ProfileActionIconDrawable(icon, tint, dp(22)))
          importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(12) })
        val detail = TextView(context).apply { textSize = 13f; setTextColor(NativeUiStyle.textOn(secondary, surface)) }
        row.addView(LinearLayout(context).apply {
          orientation = LinearLayout.VERTICAL
          addView(TextView(context).apply { this.text = label; textSize = 16f; setTextColor(NativeUiStyle.textOn(text, surface)); setTypeface(null, 1) })
          addView(detail, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) })
        }, LinearLayout.LayoutParams(0, -2, 1f))
        var current = item.optBoolean("checked")
        var applying = false
        val toggle = if (item.has("checked")) Switch(context).apply {
          contentDescription = label
          val checked = intArrayOf(android.R.attr.state_checked)
          val default = intArrayOf()
          thumbTintList = ColorStateList(arrayOf(checked, default), intArrayOf(NativeUiStyle.onFill(tint), secondary))
          trackTintList = ColorStateList(arrayOf(checked, default), intArrayOf(tint, color("background", "#DDE7F1")))
          setOnCheckedChangeListener { _, checked ->
            if (!applying) {
              applying = true
              isChecked = current
              applying = false
              if (id == "location") handleBssidToggle(checked, current)
              else dispatchOnAction(mapOf("id" to id, "checked" to checked))
            }
          }
        } else null
        if (toggle != null) row.addView(toggle, LinearLayout.LayoutParams(-2, -2))
        else row.addView(TextView(context).apply { this.text = "›"; textSize = 24f; setTextColor(secondary) }, LinearLayout.LayoutParams(dp(24), -2))
        row.background = actionSurface(Color.TRANSPARENT, tint, dp(12))
        row.isFocusable = true
        row.setOnClickListener { if (toggle != null) toggle.performClick() else dispatchOnAction(mapOf("id" to id)) }
        val update: (JSONObject) -> Unit = { value ->
          val enabled = !value.optBoolean("disabled")
          val subtitle = value.optString("subtitle")
          if (detail.text != subtitle) detail.text = subtitle
          detail.visibility = if (subtitle.isBlank()) GONE else VISIBLE
          applying = true
          current = value.optBoolean("checked")
          toggle?.isChecked = current
          toggle?.isEnabled = enabled
          applying = false
          row.isEnabled = enabled
          row.alpha = if (enabled) 1f else .5f
        }
        rowUpdates.add(update)
        update(item)
        group.addView(row, LinearLayout.LayoutParams(-1, -2))
      }
      column.addView(group, LinearLayout.LayoutParams(-1, -2))
      val hint = section.optString("hint")
      if (hint.isNotBlank()) column.addView(TextView(context).apply { this.text = hint; textSize = 13f; setTextColor(secondary); setPadding(dp(4), dp(8), dp(4), dp(8)) })
    }
    val footer = model.optString("footer").trim()
    if (footer.isNotEmpty()) column.addView(TextView(context).apply {
      this.text = footer
      textSize = 12f
      gravity = Gravity.CENTER
      setTextColor(NativeUiStyle.textOn(secondary, baseSurface))
      setPadding(dp(8), dp(16), dp(8), dp(4))
    }, LinearLayout.LayoutParams(-1, -2))
    val projectLabel = model.optString("projectLabel").trim()
    if (projectLabel.isNotEmpty()) column.addView(LinearLayout(context).apply {
      gravity = Gravity.CENTER
      setPadding(dp(12), dp(10), dp(12), dp(10))
      background = actionSurface(Color.TRANSPARENT, tint, dp(12))
      isFocusable = true
      addView(ImageView(context).apply {
        setImageDrawable(ProfileActionIconDrawable("repository", tint, dp(20)))
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
      }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(8) })
      addView(TextView(context).apply {
        this.text = projectLabel
        textSize = 14f
        setTextColor(NativeUiStyle.textOn(tint, baseSurface))
      })
      setOnClickListener { dispatchOnAction(mapOf("id" to "project-page")) }
    }, LinearLayout.LayoutParams(-1, -2))
    if (model.optBoolean("nativeIdentityDirectory")) {
      val actionsDisabled = model.optBoolean("identityActionsDisabled")
      val accountMode = model.optBoolean("identityAccountMode")
      val activeIdentityId = model.optString("activeIdentityId")
      NativeChatSessionStore.execute {
        val result = runCatching { JSONArray(NativeAppRepository.identities(context)) }
        post {
          if (token != generation || lastModel != raw || !isAttachedToWindow) return@post
          result.onSuccess { identities ->
            if (identities.length() == 0 && !onboarding) {
              column.addView(TextView(context).apply {
                this.text = NativeUiStrings.get("noAccount", "No accounts on this device")
                setTextColor(secondary); setPadding(dp(4), dp(16), dp(4), dp(8))
              })
            } else if (identities.length() > 0) appendIdentityDirectory(identities, text, secondary, tint,
              color("backgroundElement", "#F0F4F8"), actionsDisabled, accountMode, activeIdentityId)
          }.onFailure {
            column.addView(TextView(context).apply {
              this.text = "Could not load accounts. Tap to retry."
              setTextColor(secondary); setPadding(dp(4), dp(16), dp(4), dp(8))
              setOnClickListener { lastModel = null; setModel(raw) }
            })
          }
          if (accountMode) {
            column.addView(identityActionRow("Add account", text, secondary, tint, actionsDisabled, false) {
              dispatchOnAction(mapOf("id" to "add"))
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
          }
          onReadySink?.invoke()
        }
      }
    } else onReadySink?.invoke()
  }

  private fun appendIdentityDirectory(
    identities: org.json.JSONArray,
    textColor: Int,
    secondaryColor: Int,
    tintColor: Int,
    cardColor: Int,
    actionsDisabled: Boolean,
    accountMode: Boolean,
    activeIdentityId: String,
  ) {
    if (identities.length() == 0) return
    column.addView(TextView(context).apply {
      text = "Existing identities"; textSize = 13f; setTextColor(secondaryColor); setPadding(dp(4), dp(16), 0, dp(8))
    })
    fun newGroup() = LinearLayout(context).apply {
      orientation = LinearLayout.VERTICAL
      background = GradientDrawable().apply { setColor(cardColor); cornerRadius = dp(14).toFloat() }
    }
    val directoryGroup = newGroup()
    for (index in 0 until identities.length()) {
      val identity = identities.optJSONObject(index) ?: continue
      val identityId = identity.optString("identity_id").trim()
      if (identityId.isBlank()) continue
      val nickname = identity.optString("nickname").ifBlank { identityId.take(8) }
      val avatarId = identity.optInt("avatar_id", 1)
      val active = identityId == activeIdentityId
      val group = if (accountMode) newGroup() else directoryGroup
      if (accountMode) column.addView(TextView(context).apply {
        text = if (active) "Selected account" else "On this device"
        textSize = 13f; setTextColor(secondaryColor); setPadding(dp(4), dp(16), 0, dp(8))
      })
      val row = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
        minimumHeight = dp(64)
      }
      row.addView(ImageView(context).apply {
        setImageBitmap(AvatarBitmapCache.get(resources, avatarId))
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
      }, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(12) })
      row.addView(LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(TextView(context).apply { text = nickname; textSize = 16f; setTextColor(textColor); setTypeface(null, 1) })
        addView(TextView(context).apply { text = identityId; textSize = 13f; setTextColor(secondaryColor) }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) })
      }, LinearLayout.LayoutParams(0, -2, 1f))
      row.addView(TextView(context).apply { text = "›"; textSize = 24f; setTextColor(secondaryColor) }, LinearLayout.LayoutParams(dp(24), -2))
      row.isEnabled = !actionsDisabled
      row.isFocusable = true
      row.alpha = if (actionsDisabled) .5f else 1f
      row.isEnabled = !actionsDisabled && !(accountMode && active)
      row.isFocusable = row.isEnabled
      row.alpha = if (row.isEnabled) 1f else .5f
      row.setOnClickListener {
        dispatchOnAction(mapOf("id" to "switch:$identityId", "identityId" to identityId, "nickname" to nickname, "avatarId" to avatarId))
      }
      group.addView(row, LinearLayout.LayoutParams(-1, -2))

      val actions = if (accountMode) LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL } else group
      if (accountMode) {
        val edit = identityActionRow("Edit", textColor, secondaryColor, tintColor, actionsDisabled, false) {
          dispatchOnAction(mapOf("id" to "edit:$identityId", "identityId" to identityId, "nickname" to nickname, "avatarId" to avatarId))
        }
        actions.addView(edit, LinearLayout.LayoutParams(0, -2, 1f))
      }

      val deleteLabel = if (accountMode) "Delete" else "Delete $nickname"
      val delete = identityActionRow(deleteLabel, textColor, secondaryColor, tintColor, actionsDisabled, identities.length() <= 1 || (accountMode && active)) {
        dispatchOnAction(mapOf("id" to "delete:$identityId", "identityId" to identityId, "nickname" to nickname, "avatarId" to avatarId))
      }
      if (accountMode) {
        actions.addView(delete, LinearLayout.LayoutParams(0, -2, 1f))
        group.addView(actions, LinearLayout.LayoutParams(-1, -2))
      } else group.addView(delete, LinearLayout.LayoutParams(-1, -2))
      if (accountMode) column.addView(group, LinearLayout.LayoutParams(-1, -2))
    }
    if (!accountMode) column.addView(directoryGroup, LinearLayout.LayoutParams(-1, -2))
  }

  private fun identityActionRow(
    label: String,
    textColor: Int,
    secondaryColor: Int,
    tintColor: Int,
    actionsDisabled: Boolean,
    additionallyDisabled: Boolean,
    action: () -> Unit,
  ) = LinearLayout(context).apply {
    gravity = Gravity.CENTER_VERTICAL
    setPadding(dp(14), dp(12), dp(14), dp(12))
    minimumHeight = dp(56)
    addView(ImageView(context).apply {
      val icon = when { label.startsWith("Edit") -> "edit"; label.startsWith("Delete") -> "delete"; else -> "plus" }
      setImageDrawable(ProfileActionIconDrawable(icon, tintColor, dp(20)))
      importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(12) })
    addView(TextView(context).apply { text = label; textSize = 15f; setTextColor(textColor) }, LinearLayout.LayoutParams(0, -2, 1f))
    addView(TextView(context).apply { text = "›"; textSize = 24f; setTextColor(secondaryColor) }, LinearLayout.LayoutParams(dp(24), -2))
    isEnabled = !actionsDisabled && !additionallyDisabled
    isFocusable = isEnabled
    alpha = if (isEnabled) 1f else .5f
    setOnClickListener { action() }
  }
  private fun handleBssidToggle(enabled: Boolean, current: Boolean) {
    if (bssidBusy || enabled == current) return
    if (!enabled) {
      NativeDialogs.builder(context, dialogColors)
        .setTitle("Turn off BSSID?")
        .setMessage("You will stay in the gateway-only cohort and may not see peers who keep BSSID on.")
        .setNegativeButton("Cancel") { _, _ -> emitBssidState(current) }
        .setPositiveButton("Turn off") { _, _ -> saveBssidPreference(false, current) }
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
      .setNegativeButton("Not now") { _, _ -> emitBssidState(current) }
      .setPositiveButton("Enable") { _, _ -> requestBssidLocation(current) }
      .showThemed(dialogColors)
  }

  private fun requestBssidLocation(current: Boolean) {
    if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
      saveBssidPreference(true, current)
      return
    }
    bssidBusy = true
    val requester = requestFineLocation
    if (requester == null) {
      bssidBusy = false
      emitBssidState(current)
      return
    }
    requester { granted, canAskAgain -> post {
      if (granted) saveBssidPreference(true, current)
      else {
        bssidBusy = false
        emitBssidState(false)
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
              }
            }
            .showThemed(dialogColors)
        }
      }
    } }
  }

  private fun saveBssidPreference(enabled: Boolean, previous: Boolean) {
    bssidBusy = true
    NativeChatSessionStore.execute {
      val saved = NativeLanTransportDispatch.setFindMoreWithBssid(enabled)
      val servicesEnabled = runCatching {
        val location = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        LocationManagerCompat.isLocationEnabled(location)
      }.getOrDefault(false)
      post {
        bssidBusy = false
        if (!saved) {
          emitBssidState(previous)
          NativeDialogs.builder(context, dialogColors).setMessage("Native discovery preferences are unavailable.").setPositiveButton("OK", null).showThemed(dialogColors)
        } else {
          emitBssidState(enabled)
          if (enabled && !servicesEnabled) {
            NativeDialogs.builder(context, dialogColors)
              .setTitle("Turn on Location")
              .setMessage("Device Location services must be on for Android to expose Wi-Fi SSID/BSSID.")
              .setPositiveButton("OK", null)
              .showThemed(dialogColors)
          }
        }
      }
    }
  }

  private fun refreshBssidPreference() {
    NativeChatSessionStore.execute {
      val enabled = NativeLanTransportDispatch.findMoreWithBssidEnabled()
      post { if (isAttachedToWindow && !bssidBusy) emitBssidState(enabled) }
    }
  }

  private fun emitBssidState(enabled: Boolean) = dispatchOnAction(mapOf("id" to "location-state", "checked" to enabled))
  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
