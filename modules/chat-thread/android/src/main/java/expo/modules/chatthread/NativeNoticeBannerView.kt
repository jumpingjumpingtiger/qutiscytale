package expo.modules.chatthread

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.os.Handler
import android.os.Looper
import android.widget.LinearLayout
import android.widget.TextView
import android.util.Log
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import org.json.JSONArray
import org.json.JSONObject

internal fun nativeNoticeRequiresGroupMembership(kind: String): Boolean =
  kind == "group_joined" || kind == "group_join_incoming"

/** Native presentation for the already-filtered activity request queue. */
class NativeNoticeBannerView(context: Context, owner: AppContext) : ExpoView(context, owner) {
  override val shouldUseAndroidLayout = true
  private val onAction by EventDispatcher()
  internal var onActionSink: ((Map<String, Any>) -> Unit)? = null
  private fun dispatchOnAction(event: Map<String, Any>) {
    onActionSink?.invoke(event) ?: onAction(event)
  }
  private val onDismissed by EventDispatcher()
  internal var onDismissedSink: ((Map<String, Any>) -> Unit)? = null
  internal var onReadySink: (() -> Unit)? = null
  private fun dispatchOnDismissed(event: Map<String, Any>) {
    onDismissedSink?.invoke(event) ?: onDismissed(event)
  }
  private val onContentSize by EventDispatcher()
  private val mainHandler = Handler(Looper.getMainLooper())
  private val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(8), dp(12), 0) }
  private var lastModel: String? = null
  private var modelState: JSONObject? = null
  private var modelGeneration = 0
  private var renderedProjection: String? = null
  private var lastHeight = -1
  private var friendActionPending = false
  private var friendDecisionDialog: Dialog? = null
  private val dialogColors get() = NativeDialogs.colors(modelState?.optJSONObject("palette") ?: JSONObject())
  init { visibility = android.view.View.GONE; addView(column, ViewGroup.LayoutParams(-1, -2)) }
  fun setModel(raw: String?) {
    if (lastModel == raw) return
    lastModel = raw
    modelState = JSONObject(raw ?: "{}")
    reloadNotices()
  }

  private fun reloadNotices() {
    val model = modelState ?: return
    val raw = lastModel
    val token = ++modelGeneration
    val tab = model.optString("tab").takeIf { it == "contacts" || it == "groups" }
    NativeChatSessionStore.execute {
      val notices = runCatching { JSONArray(NativeActivityNoticeRepository.open(context.applicationContext, tab)) }
        .getOrDefault(JSONArray())
      val names = if (model.optBoolean("collapseGroupJoinRequests", false)) {
        val counts = linkedMapOf<String, Int>()
        for (index in 0 until notices.length()) {
          val notice = notices.optJSONObject(index) ?: continue
          if (notice.optString("kind") != "group_join_incoming") continue
          val groupId = notice.optString("groupId").ifBlank { notice.optString("group_id") }.trim()
          if (groupId.matches(Regex("[a-f0-9]{32}"))) counts[groupId] = (counts[groupId] ?: 0) + 1
        }
        runCatching { NativeActivityNoticeRepository.groupNames(context.applicationContext, counts.filterValues { it > 1 }.keys.toList()) }
          .getOrDefault(JSONObject())
      } else JSONObject()
      mainHandler.post { if (token == modelGeneration && lastModel == raw) renderModel(model, notices, names) }
    }
  }

  private fun renderModel(model: JSONObject, noticesSnapshot: JSONArray, groupNames: JSONObject) {
    val palette = model.optJSONObject("palette") ?: JSONObject()
    fun color(key: String, fallback: String) = runCatching { Color.parseColor(palette.optString(key, fallback)) }.getOrDefault(Color.parseColor(fallback))
    val notices = NativeActivityNoticeProjection.visibleNotices(
      noticesSnapshot,
      groupNames,
      model.optBoolean("collapseGroupJoinRequests", false),
    )
    val projection = palette.toString() + "|" + notices.toString()
    if (projection == renderedProjection) { onReadySink?.invoke(); return }
    renderedProjection = projection
    visibility = if (notices.length() == 0) GONE else VISIBLE
    column.removeAllViews()
    for (index in 0 until minOf(3, notices.length())) {
      val notice = notices.getJSONObject(index); val id = notice.getString("id")
      val row = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12), dp(8), dp(8), dp(8)); minimumHeight = dp(64)
        isFocusable = true; contentDescription = "${notice.optString("title")}. ${notice.optString("body")}"
        setOnClickListener {
          val kind = notice.optString("kind")
          if (kind == "friend_incoming") {
            val peerId = notice.optString("peer_identity_id").trim().lowercase()
            if (!peerId.matches(Regex("[a-f0-9]{32}"))) {
              showActionError("This friend request is no longer available.")
              return@setOnClickListener
            }
            showFriendRequestDecision(id, notice.optString("title", "Friend request"), peerId)
            return@setOnClickListener
          }
          val groupId = notice.optString("groupId").ifBlank { notice.optString("group_id") }.trim().takeIf { it.isNotBlank() && it != "null" }
          if (nativeNoticeRequiresGroupMembership(kind) && groupId != null) {
            NativeChatSessionStore.execute {
              val membership = runCatching {
                NativeActivityNoticeRepository.activeOwnerGroupMembership(context.applicationContext, groupId)
                  ?.takeIf { it.ownerId.isNotBlank() }
                  ?: error("Active identity is unavailable")
              }
              mainHandler.post {
                membership.fold(
                  onSuccess = { state ->
                    if (state.isMember) {
                      dispatchOnAction(mapOf("action" to "open", "id" to id, "kind" to kind,
                        "groupId" to groupId, "peerIdentityId" to notice.optString("peer_identity_id"),
                        "tab" to notice.optString("tab"), "title" to notice.optString("title"), "body" to notice.optString("body")))
                    } else {
                      val aggregateGroup = groupId.takeIf { id.startsWith("agg-join:") }
                      NativeChatMutations.dismissActivityNoticeAndGetSnapshot(
                        context.applicationContext, id, aggregateGroup, state.ownerId,
                      ) { snapshot, error ->
                        if (error != null || snapshot == null) {
                          Log.w(TAG, "Native group-notice membership check cleanup failed for $id", error)
                          dispatchOnAction(mapOf("action" to "error", "id" to id, "message" to (error?.message ?: "Could not refresh group notice")))
                        } else {
                          dispatchOnDismissed(mapOf("id" to id, "snapshot" to snapshot))
                          showMessageDialog("Group unavailable", "You are no longer a member of this group.")
                        }
                      }
                    }
                  },
                  onFailure = { error ->
                    Log.w(TAG, "Native group-notice membership check failed for $id", error)
                    showMessageDialog("Could not open notice", error.message ?: "Please try again.")
                  },
                )
              }
            }
          } else {
            dispatchOnAction(mapOf("action" to "open", "id" to id, "kind" to kind,
              "groupId" to (groupId ?: notice.optString("group_id")),
              "peerIdentityId" to notice.optString("peer_identity_id"),
              "tab" to notice.optString("tab"), "title" to notice.optString("title"), "body" to notice.optString("body")))
          }
        }
        background = actionSurface(color("backgroundElement", "#F0F4F8"), color("tint", "#2481CC"), dp(12))
      }
      val labels = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
      labels.addView(TextView(context).apply { text = notice.optString("title"); textSize = 14f; setTextColor(color("text", "#182334")); setTypeface(null, 1) })
      labels.addView(TextView(context).apply {
        text = notice.optString("body"); textSize = NativeUiStyle.SUPPORT
        setTextColor(NativeUiStyle.textOn(color("textSecondary", "#68788E"), color("backgroundElement", "#F0F4F8")))
      })
      row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
      row.addView(TextView(context).apply {
        text = "×"; textSize = 21f; gravity = Gravity.CENTER; contentDescription = "Dismiss ${notice.optString("title")}"; isFocusable = true
        setTextColor(color("textSecondary", "#68788E")); setOnClickListener {
          val groupId = notice.optString("groupId").ifBlank { notice.optString("group_id") }
            .takeIf { id.startsWith("agg-join:") && it.isNotBlank() && it != "null" }
          NativeChatMutations.dismissActivityNoticeAndGetSnapshot(context.applicationContext, id, groupId) { snapshot, error ->
            if (error == null && snapshot != null) dispatchOnDismissed(mapOf("id" to id, "snapshot" to snapshot))
            else {
              Log.w(TAG, "Native notice dismiss failed for $id", error)
              showMessageDialog("Could not dismiss notice", error?.message ?: "Please try again.")
            }
          }
        }
      }, LinearLayout.LayoutParams(dp(48), dp(48)))
      column.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
    }
    requestLayout()
    onReadySink?.invoke()
  }
  override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
    super.onLayout(changed, l, t, r, b)
    column.measure(MeasureSpec.makeMeasureSpec(r-l, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
    column.layout(0, 0, r-l, column.measuredHeight)
    if (lastHeight != column.measuredHeight) { lastHeight = column.measuredHeight; if (onActionSink == null) onContentSize(mapOf("height" to lastHeight / resources.displayMetrics.density)) }
  }
  private fun showFriendRequestDecision(noticeId: String, title: String, peerId: String) {
    if (friendActionPending || friendDecisionDialog?.isShowing == true) return
    val colors = dialogColors
    friendDecisionDialog = NativeDialogs.decision(context, colors, title.ifBlank { "Friend request" },
      "Accept this friend request?", listOf(
        "Cancel" to { },
        "Reject" to { commitFriendDecision(noticeId, peerId, "reject") },
        "Accept" to { commitFriendDecision(noticeId, peerId, "accept") },
      )).also { dialog ->
        dialog.setOnDismissListener { friendDecisionDialog = null }
        dialog.show()
      }
  }

  private fun commitFriendDecision(noticeId: String, peerId: String, decision: String) {
    if (friendActionPending) return
    friendActionPending = true
    dispatchNativeProfileFriendDecision(context.applicationContext, peerId, decision) { committed, error ->
      if (!committed) {
        friendActionPending = false
        mainHandler.post {
          showActionError(error?.message ?: "This friend request is no longer available.")
        }
        return@dispatchNativeProfileFriendDecision
      }
      NativeChatSessionStore.execute {
        val snapshot = runCatching { NativeActivityNoticeRepository.badgeSnapshot(context.applicationContext) }
          .getOrNull()
        mainHandler.post {
          friendActionPending = false
          if (snapshot != null) dispatchOnDismissed(mapOf("id" to noticeId, "snapshot" to snapshot))
        }
      }
    }
  }

  private fun showActionError(message: String) {
    showMessageDialog("Could not update friend request", message)
  }

  private fun showMessageDialog(title: String, message: String) {
    NativeDialogs.builder(context, dialogColors)
      .setTitle(title)
      .setMessage(message)
      .setPositiveButton("OK", null)
      .showThemed(dialogColors)
  }

  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    NativeChatChanges.subscribe(this, context) { reloadNotices() }
    reloadNotices()
  }
  override fun onDetachedFromWindow() {
    modelGeneration++
    NativeChatChanges.unsubscribe(this)
    super.onDetachedFromWindow()
  }
  private companion object { const val TAG = "NativeNoticeBanner" }
}
