package expo.modules.chatthread

import android.content.Context
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import org.json.JSONObject

/** Transfer UI survives status/progress updates without recreating the QR or controls. */
class NativeMigrationView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  override val shouldUseAndroidLayout = true
  private val onAction by EventDispatcher()
  internal var onActionSink: ((Map<String, Any>) -> Unit)? = null
  private fun dispatchOnAction(event: Map<String, Any>) {
    onActionSink?.invoke(event) ?: onAction(event)
  }
  private val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(20), dp(20), dp(20), dp(28)) }
  private val title = TextView(context).apply { textSize = 24f; gravity = Gravity.CENTER; setTypeface(null, 1) }
  private val status = TextView(context).apply { textSize = 14f; gravity = Gravity.CENTER; setPadding(0, dp(14), 0, dp(14)) }
  private val spinner = ProgressBar(context)
  private val progress = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000 }
  private val detail = TextView(context).apply { textSize = 13f; gravity = Gravity.CENTER; setPadding(0, dp(12), 0, dp(12)) }
  private val qr = NativeQrCodeView(context, appContext)
  private val footer = TextView(context).apply { textSize = 12f; gravity = Gravity.CENTER; setPadding(0, dp(10), 0, dp(10)) }
  private val actions = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
  private var actionModel = ""
  private var nativeGroupQrId = ""
  private var nativeGroupQrPayload = ""
  private var nativeGroupQrTitle = ""
  private var nativeGroupQrError = ""
  private var nativeFileQrId = ""
  private var nativeFileQrPayload = ""
  private var nativeFileQrTitle = ""
  private var nativeFileQrError = ""
  private var nativeIdentityQrId = ""
  private var nativeIdentityQrPayload = ""
  private var nativeIdentityQrTitle = ""
  private var nativeIdentityQrAvatar = 1
  private var nativeIdentityQrError = ""
  private var nativeMigrationOfferKey = ""
  private var nativeMigrationOfferPayload = ""
  private var nativeMigrationOfferError = ""
  private var migrationSessionId = ""
  private var errorModel = false
  private var progressObserver: (() -> Unit)? = null
  init {
    addView(ScrollView(context).apply { isFillViewport = true; addView(column) }, ViewGroup.LayoutParams(-1, -1))
    column.addView(title, LinearLayout.LayoutParams(-1, -2)); column.addView(status, LinearLayout.LayoutParams(-1, -2))
    column.addView(spinner, LinearLayout.LayoutParams(dp(40), dp(40))); column.addView(progress, LinearLayout.LayoutParams(-1, dp(8)))
    column.addView(qr, LinearLayout.LayoutParams(dp(264), dp(264))); column.addView(footer, LinearLayout.LayoutParams(-1, -2)); column.addView(detail, LinearLayout.LayoutParams(-1, -2)); column.addView(actions, LinearLayout.LayoutParams(-1, -2))
    observeMigrationProgress()
  }
  override fun onAttachedToWindow() { super.onAttachedToWindow(); observeMigrationProgress() }
  override fun onDetachedFromWindow() { progressObserver?.invoke(); progressObserver = null; super.onDetachedFromWindow() }

  private fun observeMigrationProgress() {
    if (progressObserver != null) return
    progressObserver = NativeMigrationUiProgress.observe { snapshot ->
      post { if (!errorModel && snapshot != null && snapshot.sessionId == migrationSessionId) renderNativeProgress(snapshot) }
    }
  }

  private fun renderNativeProgress(snapshot: NativeMigrationUiProgress.Snapshot) {
    status.text = snapshot.label
    spinner.visibility = GONE
    progress.visibility = VISIBLE
    progress.setProgress((snapshot.fraction * 1000f).toInt().coerceIn(0, 1000), true)
    footer.text = snapshot.footer
    footer.visibility = VISIBLE
  }

  fun setModel(raw: String?) {
    val model = JSONObject(raw ?: "{}"); val palette = model.optJSONObject("palette") ?: JSONObject()
    migrationSessionId = model.optString("migrationSessionId").trim().lowercase()
    errorModel = model.optBoolean("error")
    fun color(key: String, fallback: String) = runCatching { Color.parseColor(palette.optString(key, fallback)) }.getOrDefault(Color.parseColor(fallback))
    val foreground = color("text", "#182334"); val secondary = color("textSecondary", "#68788E"); val tint = color("tint", "#187A58")
    val requestedGroupQrId = model.optString("nativeGroupId").trim()
    val isNativeGroupQr = requestedGroupQrId.isNotEmpty()
    val requestedFileQrId = model.optString("nativeFileTicketQrId").trim()
    val isNativeFileQr = requestedFileQrId.isNotEmpty()
    val requestedIdentityQrId = model.optString("nativeIdentityQrId").trim().lowercase()
    val isNativeIdentityQr = model.optBoolean("nativeIdentityQr")
    val identityQrRequestKey = requestedIdentityQrId.ifBlank { "active" }
    val requestedMigrationOfferId = model.optString("nativeMigrationOfferSessionId").trim().lowercase()
    val requestedMigrationOfferExpiry = model.optLong("nativeMigrationOfferTokenExp", 0L)
    val isNativeMigrationOfferQr = requestedMigrationOfferId.isNotEmpty()
    val requestedMigrationOfferKey = "$requestedMigrationOfferId:$requestedMigrationOfferExpiry"
    if (requestedMigrationOfferKey != nativeMigrationOfferKey) {
      nativeMigrationOfferKey = requestedMigrationOfferKey
      nativeMigrationOfferPayload = ""
      nativeMigrationOfferError = ""
      if (isNativeMigrationOfferQr) {
        NativeChatSessionStore.execute {
          val result = runCatching { NativeMigrationImportSession.offerQrPayload(requestedMigrationOfferId) }
          post {
            if (nativeMigrationOfferKey != requestedMigrationOfferKey) return@post
            result.onSuccess { payload ->
              nativeMigrationOfferPayload = payload
              qr.setValue(payload)
              qr.visibility = VISIBLE
              status.text = "Scan this QR from the new device to begin encrypted migration."
              spinner.visibility = GONE
            }.onFailure { error ->
              nativeMigrationOfferError = error.message ?: "Could not prepare migration QR"
              status.text = nativeMigrationOfferError
              status.setTextColor(color("danger", "#BB3333"))
              spinner.visibility = GONE
            }
          }
        }
      }
    }
    if (requestedGroupQrId != nativeGroupQrId) {
      nativeGroupQrId = requestedGroupQrId
      nativeGroupQrPayload = ""
      nativeGroupQrTitle = ""
      nativeGroupQrError = ""
      if (isNativeGroupQr) {
        NativeChatSessionStore.execute {
          val result = runCatching {
            NativeGroupDiscoverQrPayload.build(context.applicationContext, requestedGroupQrId)
          }
          post {
            if (nativeGroupQrId != requestedGroupQrId) return@post
            result.onSuccess { payload ->
              nativeGroupQrPayload = payload.toString()
              nativeGroupQrTitle = payload.optString("groupName", "Group invite")
              qr.setValue(nativeGroupQrPayload)
              qr.visibility = VISIBLE
              title.text = nativeGroupQrTitle
              status.text = "Same LAN peers can Scan this QR to request joining. A member must Approve — scanning alone does not grant membership. LAN-bound groups also require the same Wi-Fi BSSID."
              spinner.visibility = GONE
            }.onFailure { error ->
              nativeGroupQrError = error.message ?: "Could not prepare QR"
              status.text = nativeGroupQrError
              status.setTextColor(color("danger", "#BB3333"))
              spinner.visibility = GONE
            }
          }
        }
      }
    }
    if (requestedFileQrId != nativeFileQrId) {
      nativeFileQrId = requestedFileQrId
      nativeFileQrPayload = ""
      nativeFileQrTitle = ""
      nativeFileQrError = ""
      if (isNativeFileQr) {
        NativeChatMutations.refreshLocalFileTicket(context.applicationContext, requestedFileQrId) { _, refreshError ->
          if (nativeFileQrId != requestedFileQrId) return@refreshLocalFileTicket
          if (refreshError != null) {
            nativeFileQrError = refreshError.message ?: "Could not prepare QR"
            status.text = nativeFileQrError
            status.setTextColor(color("danger", "#BB3333"))
            spinner.visibility = GONE
          } else NativeChatSessionStore.execute {
            val result = runCatching { NativeFileTicketQrPayload.build(context.applicationContext, requestedFileQrId) }
            post {
              if (nativeFileQrId != requestedFileQrId) return@post
              result.onSuccess { payload ->
                nativeFileQrPayload = payload.toString()
                nativeFileQrTitle = payload.optString("fileName", "File ticket")
                qr.setValue(nativeFileQrPayload)
                qr.visibility = VISIBLE
                title.text = nativeFileQrTitle
                status.text = "Same LAN peers can scan this QR to download the file while you stay online."
                spinner.visibility = GONE
              }.onFailure { error ->
                nativeFileQrError = error.message ?: "Could not prepare QR"
                status.text = nativeFileQrError
                status.setTextColor(color("danger", "#BB3333"))
                spinner.visibility = GONE
              }
            }
          }
        }
      }
    }
    if (identityQrRequestKey != nativeIdentityQrId) {
      nativeIdentityQrId = identityQrRequestKey
      nativeIdentityQrPayload = ""
      nativeIdentityQrTitle = ""
      nativeIdentityQrError = ""
      if (isNativeIdentityQr) {
        qr.setValue("")
        qr.visibility = GONE
        spinner.visibility = VISIBLE
        NativeChatSessionStore.execute {
        val result = runCatching { NativeIdentityQrPayload.build(context.applicationContext, requestedIdentityQrId) }
        post {
          if (nativeIdentityQrId != identityQrRequestKey) return@post
          result.onSuccess { value ->
            nativeIdentityQrPayload = value.getJSONObject("payload").toString()
            nativeIdentityQrTitle = value.optString("title")
            nativeIdentityQrAvatar = value.optInt("avatarId", 1)
            title.text = nativeIdentityQrTitle
            qr.setAvatar(nativeIdentityQrAvatar)
            qr.setValue(nativeIdentityQrPayload)
            qr.visibility = VISIBLE
            status.text = "Scan to add this identity."
            spinner.visibility = GONE
          }.onFailure { error ->
            nativeIdentityQrError = error.message ?: "Identity is unavailable"
            status.text = nativeIdentityQrError
            status.setTextColor(color("danger", "#BB3333"))
            spinner.visibility = GONE
          }
        }
      }
      }
    }
    setBackgroundColor(color("background", "#DDE7F1"))
    title.text = when {
      isNativeGroupQr && nativeGroupQrTitle.isNotBlank() -> nativeGroupQrTitle
      isNativeFileQr && nativeFileQrTitle.isNotBlank() -> nativeFileQrTitle
      isNativeIdentityQr && nativeIdentityQrTitle.isNotBlank() -> nativeIdentityQrTitle
      else -> model.optString("title")
    }
    title.setTextColor(foreground)
    status.text = when {
      isNativeGroupQr && nativeGroupQrPayload.isBlank() && nativeGroupQrError.isBlank() -> "Preparing invite QR…"
      isNativeGroupQr && nativeGroupQrError.isNotBlank() -> nativeGroupQrError
      isNativeGroupQr && nativeGroupQrPayload.isNotBlank() -> "Same LAN peers can Scan this QR to request joining. A member must Approve — scanning alone does not grant membership. LAN-bound groups also require the same Wi-Fi BSSID."
      isNativeFileQr && nativeFileQrError.isNotBlank() -> nativeFileQrError
      isNativeFileQr && nativeFileQrPayload.isNotBlank() -> "Same LAN peers can scan this QR to download the file while you stay online."
      isNativeMigrationOfferQr && nativeMigrationOfferError.isNotBlank() -> nativeMigrationOfferError
      isNativeMigrationOfferQr && nativeMigrationOfferPayload.isBlank() -> "Preparing encrypted migration QR…"
      isNativeMigrationOfferQr -> "Scan this QR from the new device to begin encrypted migration."
      isNativeIdentityQr && nativeIdentityQrError.isNotBlank() -> nativeIdentityQrError
      isNativeIdentityQr && nativeIdentityQrPayload.isBlank() -> "Preparing identity QR…"
      isNativeIdentityQr -> "Scan to add this identity."
      else -> model.optString("status")
    }
    status.setTextColor(if (model.optBoolean("error") || nativeGroupQrError.isNotBlank() || nativeFileQrError.isNotBlank() || nativeMigrationOfferError.isNotBlank() || nativeIdentityQrError.isNotBlank()) color("danger", "#BB3333") else secondary)
    spinner.visibility = if (isNativeGroupQr || isNativeFileQr || isNativeMigrationOfferQr || isNativeIdentityQr) {
      val loading = when {
        isNativeGroupQr -> nativeGroupQrPayload.isBlank() && nativeGroupQrError.isBlank()
        isNativeFileQr -> nativeFileQrPayload.isBlank() && nativeFileQrError.isBlank()
        isNativeMigrationOfferQr -> nativeMigrationOfferPayload.isBlank() && nativeMigrationOfferError.isBlank()
        else -> nativeIdentityQrPayload.isBlank() && nativeIdentityQrError.isBlank()
      }
      if (loading) VISIBLE else GONE
    } else if (model.optBoolean("busy")) VISIBLE else GONE
    progress.visibility = if (model.has("progress")) VISIBLE else GONE
    progress.progressTintList = android.content.res.ColorStateList.valueOf(tint)
    if (model.has("progress")) progress.setProgress((model.optDouble("progress", 0.0).coerceIn(0.0, 1.0) * 1000).toInt(), true)
    val payload = when {
      isNativeGroupQr -> nativeGroupQrPayload
      isNativeFileQr -> nativeFileQrPayload
      isNativeMigrationOfferQr -> nativeMigrationOfferPayload
      isNativeIdentityQr -> nativeIdentityQrPayload
      else -> model.optString("qr")
    }
    qr.visibility = if (payload.isBlank()) GONE else VISIBLE
    if (!isNativeGroupQr && !isNativeFileQr && !isNativeMigrationOfferQr && !isNativeIdentityQr) { qr.setAvatar(model.optInt("avatar", 0)); qr.setValue(payload) }
    detail.text = model.optString("detail"); detail.setTextColor(secondary); detail.visibility = if (detail.text.isBlank()) GONE else VISIBLE
    footer.text = model.optString("footer"); footer.setTextColor(secondary); footer.visibility = if (footer.text.isBlank()) GONE else VISIBLE
    val values = model.optJSONArray("actions") ?: org.json.JSONArray()
    val nextActions = "$values:$tint:$foreground:${palette.optString("backgroundElement")}" // no QR/token material retained here
    if (nextActions != actionModel) {
      actionModel = nextActions; actions.removeAllViews()
      val compactPair = values.length() == 2 &&
        resources.configuration.screenWidthDp >= 360 && resources.configuration.fontScale <= 1.15f &&
        (0 until values.length()).all { values.getJSONObject(it).optString("label").length <= 18 }
      val pairRow = if (compactPair) LinearLayout(context).also {
        actions.addView(it, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
      } else null
      for (i in 0 until values.length()) {
        val item = values.getJSONObject(i); val id = item.getString("id")
        val actionIcon = when (id) {
          "confirm", "done", "approve" -> "check"
          "cancel", "cancel-transfer", "close" -> "close"
          "retry", "start", "restart" -> "refresh"
          "scan", "import" -> "scan"
          "copyNativeFileQr", "copyNativeQr" -> "copy"
          "export", "share" -> "share"
          else -> "forward"
        }
        val actionView = LinearLayout(context).apply {
          orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
          isEnabled = !item.optBoolean("disabled"); isFocusable = true; alpha = if (isEnabled) 1f else .5f
          val fill = color("backgroundElement", "#F0F4F8")
          val ink = NativeUiStyle.textOn(tint, fill)
          addView(ImageView(context).apply { setImageDrawable(ProfileActionIconDrawable(actionIcon, ink, dp(20))) }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(8) })
          addView(TextView(context).apply { text = item.getString("label"); textSize = 16f; gravity = Gravity.CENTER_VERTICAL; setTextColor(ink) })
          background = actionSurface(fill, ink, dp(12))
          setOnClickListener {
          if (id == "confirm" && migrationSessionId.isNotBlank()) {
            NativeMigrationUiProgress.update(migrationSessionId, "Waiting for approval…", 0L, 0L)
          }
          if (id == "copyNativeQr" && nativeGroupQrPayload.isNotBlank()) {
            (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
              .setPrimaryClip(ClipData.newPlainText("Group invite", nativeGroupQrPayload))
            dispatchOnAction(mapOf("id" to id))
          } else if (id == "copyNativeFileQr" && nativeFileQrPayload.isNotBlank()) {
            (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
              .setPrimaryClip(ClipData.newPlainText("File ticket", nativeFileQrPayload))
            dispatchOnAction(mapOf("id" to id))
          } else dispatchOnAction(mapOf("id" to id))
          }
        }
        if (pairRow != null) {
          pairRow.addView(actionView, LinearLayout.LayoutParams(0, dp(48), 1f).apply {
            if (i == 0) marginEnd = dp(4) else marginStart = dp(4)
          })
        } else actions.addView(actionView, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(8) })
      }
    }
    if (!errorModel) NativeMigrationUiProgress.current(migrationSessionId)?.let(::renderNativeProgress)
  }
  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
