package expo.modules.chatthread

import android.content.Context
import android.graphics.Color
import android.graphics.RectF
import android.view.ViewGroup
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import org.json.JSONObject

/** Standalone route host for the native Chat Brief/profile page. */
internal class NativeProfileRouteView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  override val shouldUseAndroidLayout = true
  private val onAction by EventDispatcher()
  internal var onActionSink: ((Map<String, Any>) -> Unit)? = null
  private fun dispatchOnAction(event: Map<String, Any>) {
    onActionSink?.invoke(event) ?: onAction(event)
  }
  private val onProfileAction by EventDispatcher()
  internal var onProfileActionSink: ((Map<String, Any>) -> Unit)? = null
  internal var onReadySink: (() -> Unit)? = null
  private fun dispatchOnProfileAction(event: Map<String, Any>) {
    onProfileActionSink?.invoke(event) ?: onProfileAction(event)
  }
  private var rawModel: String? = null
  private var generation = 0
  private var page: NativeProfilePage? = null

  fun setModel(raw: String?) {
    if (raw == rawModel) return
    rawModel = raw
    generation++
    disposePage()
    if (isAttachedToWindow) loadPage()
  }

  override fun onAttachedToWindow() { super.onAttachedToWindow(); loadPage() }
  override fun onDetachedFromWindow() { generation++; disposePage(); super.onDetachedFromWindow() }

  private fun loadPage() {
    if (page != null || rawModel.isNullOrBlank()) return
    val token = generation
    val request = runCatching { JSONObject(rawModel!!) }.getOrNull() ?: return
    val group = request.optBoolean("group")
    val groupId = request.optString("groupId").trim()
    val identityId = request.optString("identityId").trim()
    if ((group && groupId.isBlank()) || (!group && identityId.isBlank())) return
    NativeChatSessionStore.execute {
      val result = runCatching {
        val selfId = NativeAppRepository.activeIdentityId(context).orEmpty()
        check(selfId.isNotBlank()) { "No active identity" }
        val config = JSONObject()
          .put("selfIdentityId", selfId)
          .put("selfNickname", request.optString("selfNickname"))
          .put("selfAvatarId", request.optInt("selfAvatarId", 1))
          .put("groupMode", group)
          .put("groupId", if (group) groupId else JSONObject.NULL)
          .put("conversationId", if (group) "group:$groupId" else "")
        request.optString("title").takeIf { it.isNotBlank() }?.let { config.put("title", it) }
        NativeProfileRepository.profile(context, config, if (group) null else identityId)
      }
      post {
        if (!isAttachedToWindow || token != generation || page != null) return@post
        val profile = result.getOrNull()
        if (profile == null) {
          onReadySink?.invoke()
          dispatchOnAction(mapOf("action" to "failed", "message" to "Could not load profile"))
          return@post
        }
        val palette = request.optJSONObject("palette") ?: JSONObject()
        fun color(key: String, fallback: String) = runCatching {
          Color.parseColor(palette.optString(key, fallback))
        }.getOrDefault(Color.parseColor(fallback))
        val colors = ThreadColors(
          background = color("background", "#EEF3F8"),
          composerBackground = color("backgroundElement", "#F5F8FB"),
          composerField = color("backgroundElement", "#F5F8FB"),
          tint = color("tint", "#187A58"),
          tintMuted = color("tintMuted", "#DCEEFF"),
          danger = color("danger", "#C2413B"),
          dangerSurface = color("dangerSurface", "#FCE8E6"),
          backgroundSelected = color("backgroundSelected", "#E8EEF5"),
          textOnAccent = color("textOnAccent", "#FFFFFF"),
          text = color("text", "#182334"),
          textSecondary = color("textSecondary", "#68788E"),
          border = color("border", "#D5DFE9"),
        )
        val density = resources.displayMetrics.density
        val originJson = request.optJSONObject("origin")
        val origin = originJson?.let {
          val x = it.optDouble("x", Double.NaN).toFloat()
          val y = it.optDouble("y", Double.NaN).toFloat()
          val width = it.optDouble("width", Double.NaN).toFloat()
          val height = it.optDouble("height", Double.NaN).toFloat()
          if (x.isFinite() && y.isFinite() && width > 0f && height > 0f) RectF(x * density, y * density, (x + width) * density, (y + height) * density) else null
        }
        val created = NativeProfilePage(
          context,
          profile,
          colors,
          origin = origin,
          back = { dispatchOnAction(mapOf("action" to "back")) },
          message = { target -> dispatchOnAction(mapOf(
            "action" to "message", "targetId" to target.optString("id"),
            "conversationId" to target.optString("conversationId"), "group" to target.optBoolean("group"),
            "title" to target.optString("name"),
          )) },
          openPeer = { row -> dispatchOnAction(mapOf(
            "action" to "openPeer", "identityId" to row.optString("id"),
            "memberGrantPublicKey" to row.optString("grantPublicKey"),
            "groupId" to profile.optString("id"),
          )) },
          openMedia = { media -> dispatchOnAction(mapOf(
            "action" to "openMedia", "messageId" to media.optString("id"),
            "uri" to media.optString("uri"), "mime" to media.optString("mime"),
          )) },
          locate = { id -> dispatchOnAction(mapOf("action" to "locate", "messageId" to id,
            "targetId" to profile.optString("id"), "group" to profile.optBoolean("group"),
            "conversationId" to profile.optString("conversationId"), "title" to profile.optString("name"))) },
          blockedChanged = { blocked -> dispatchOnAction(mapOf("action" to "blocked", "blocked" to blocked)) },
          emitCommand = { action, payload ->
            val requestId = payload["requestId"] as? String
            if (action == "block" || action == "unblock") {
              if (requestId != null) {
                NativeChatMutations.setBlocked(
                  context,
                  profile.optString("selfId"),
                  if (profile.optBoolean("group")) "group" else "peer",
                  profile.optString("id"),
                  action == "block",
                ) { error ->
                  NativeProfileRequests.resolve(requestId, if (error == null) "" else null, error?.let { it.message ?: "Could not update block state" })
                }
              }
            } else if (action == "acceptFriend" || action == "rejectFriend") {
              if (requestId != null) dispatchNativeProfileFriendDecision(
                context,
                profile.optString("id"),
                if (action == "acceptFriend") "accept" else "reject",
              ) { changed, error ->
                post {
                  NativeProfileRequests.resolve(
                    requestId,
                    if (changed) "" else null,
                    error?.message ?: if (!changed) "Friend request is no longer available" else null,
                  )
                }
              }
            } else if (action == "addFriend") {
              if (requestId != null) dispatchNativeProfileFriendRequest(
                context,
                profile.optString("selfId"),
                profile.optString("id"),
                profile.optString("publicKey"),
                profile.optString("encPublicKey"),
                profile.optString("shareNickname", profile.optString("name")),
              ) { changed, error ->
                post {
                  NativeProfileRequests.resolve(
                    requestId,
                    if (changed) "" else null,
                    error?.message ?: if (!changed) "Could not send friend request" else null,
                  )
                }
              }
            } else if (action == "joinGroup") {
              if (requestId != null) NativeChatMutations.requestGroupJoinFromDiscovery(context, profile.optString("id")) { changed, error ->
                post {
                  NativeProfileRequests.resolve(
                    requestId,
                    if (changed) "" else null,
                    error?.message ?: if (!changed) "Group join request could not be queued" else null,
                  )
                }
              }
            } else if (action == "deleteContact") {
              if (requestId != null) NativeChatMutations.deleteContactAndQueueFriendDelete(
                context,
                profile.optString("id"),
                profile.optString("selfId").trim(),
              ) { owner, error ->
                post {
                  NativeProfileRequests.resolve(
                    requestId,
                    if (owner != null) "" else null,
                    error?.message ?: if (owner == null) "Contact is no longer available" else null,
                  )
                }
              }
            } else if (action == "leave") {
              if (requestId != null) NativeProfileRequests.withActiveOwner(context, requestId, profile.optString("selfId")) { owner ->
                val request = JSONObject()
                  .put("ownerIdentityId", owner)
                  .put("groupId", profile.optString("id"))
                  .put("now", System.currentTimeMillis())
                  .toString()
                NativeChatMutations.leaveGroupLocally(context, request, compactResult = true) { _, error ->
                  post {
                    if (error == null) dispatchOnAction(mapOf("action" to "groupLeft", "groupId" to profile.optString("id")))
                    NativeProfileRequests.resolve(requestId, if (error == null) "" else null, error?.message)
                  }
                }
              }
            } else if (action == "rename") {
              if (requestId != null) dispatchOwnGroupMemberNickname(
                context,
                profile.optString("id"),
                payload["nickname"] as? String ?: "",
              ) { error ->
                post { NativeProfileRequests.resolve(requestId, if (error == null) "" else null, error?.message) }
              }
            } else {
              val safe = payload.filterValues { it != null }.mapValues { it.value!! }
              dispatchOnProfileAction(safe + ("action" to action))
            }
          },
          buildShareText = { targetProfile -> NativeProfileSharePayload.build(context, targetProfile) },
          onShare = { content -> dispatchOnAction(mapOf(
            "action" to "share",
            "title" to profile.optString("name"),
            "content" to content,
          )) },
        )
        page = created
        addView(created, ViewGroup.LayoutParams(-1, -1))
        onReadySink?.invoke()
        created.onShown()
        created.post { if (page === created && token == generation) created.onEntering() }
      }
    }
  }

  private fun disposePage() {
    page?.let { old -> old.onRemoved(); removeView(old) }
    page = null
  }

  fun disposeForDestroy() { generation++; disposePage() }
}
