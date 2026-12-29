package expo.modules.chatthread

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import expo.modules.lantransport.NativeDiscoverySnapshot
import java.util.UUID

/** Native roster and join requests. Protocol work is asynchronous and never gates pop. */
internal class NativeGroupMembersPage(
  context: Context,
  private val groupId: String,
  private val selfId: String,
  private val colors: ThreadColors,
  private val back: () -> Unit,
  private val openPeer: (String, String) -> Unit,
  private val approvedAll: () -> Unit,
) : LinearLayout(context), NativeChatPageLayout.Page {
  override val key = "members-${UUID.randomUUID()}"
  override val view: View get() = this
  private data class Row(val id: String, val name: String, val request: Boolean, val accepted: Boolean,
    val online: Boolean, val publicKey: String, val encPublicKey: String, val grantPublicKey: String = "") { val key get() = "${if (request) "request" else "member"}:$id" }
  private var rows = emptyList<Row>()
  private val busy = HashSet<String>()
  private var generation = 0
  private var disposed = false
  private var lastLoad = 0L
  private val handler = Handler(Looper.getMainLooper())
  private val scheduledLoad = Runnable { load() }
  private val discoveryListener: () -> Unit = {
    handler.removeCallbacks(scheduledLoad)
    handler.postDelayed(scheduledLoad, 250L)
    Unit
  }
  private val status = label("Loading members…", 13f)
  private val listAdapter = MemberAdapter()
  private val recycler = RecyclerView(context).apply {
    layoutManager = LinearLayoutManager(context); adapter = listAdapter; itemAnimator = null
  }
  init {
    orientation = VERTICAL; setBackgroundColor(colors.background)
    addView(LinearLayout(context).apply {
      gravity = Gravity.CENTER_VERTICAL
      addView(android.widget.ImageView(context).apply {
        scaleType = android.widget.ImageView.ScaleType.CENTER
        setImageDrawable(ProfileActionIconDrawable("back", colors.text, dp(24)))
        background = actionSurface(android.graphics.Color.TRANSPARENT, colors.text, dp(24))
        contentDescription = "Back"; isFocusable = true
        setOnClickListener { back() }
      }, LayoutParams(dp(48), dp(48)).apply { marginStart = dp(4); marginEnd = dp(8) })
      addView(label("Members", 18f).apply { setTypeface(null, android.graphics.Typeface.BOLD) },
        LayoutParams(0, dp(52), 1f))
    })
    status.setPadding(dp(16), dp(4), dp(16), dp(8)); addView(status)
    addView(recycler, LayoutParams(-1, 0, 1f))
    load()
  }
  override fun onShown() {
    NativeDiscoverySnapshot.subscribe(discoveryListener)
    NativeChatChanges.subscribe(this, context) {
      handler.removeCallbacks(scheduledLoad)
      handler.postDelayed(scheduledLoad, (1000L - (SystemClock.elapsedRealtime() - lastLoad)).coerceAtLeast(0L))
    }
    load()
  }
  override fun onCovered() { NativeDiscoverySnapshot.unsubscribe(discoveryListener); NativeChatChanges.unsubscribe(this); handler.removeCallbacks(scheduledLoad) }
  override fun onRemoved() {
    disposed = true; generation++; onCovered(); NativeProfileRequests.cancel(key)
  }
  private fun load() {
    if (disposed) return
    lastLoad = SystemClock.elapsedRealtime()
    val token = ++generation; val previous = rows
    NativeChatSessionStore.execute {
      val result = runCatching {
        val db = NativeChatSessionStore.readDatabase(context)
        if (!NativeIdentityScope.isGroupMember(db, selfId, groupId)) throw NativeChatAccessException("Group is not available to this identity")
        val next = ArrayList<Row>()
        db.rawQuery("SELECT requester_identity_id, nickname, public_key, enc_public_key FROM group_join_requests WHERE group_id = ? ORDER BY created_at", arrayOf(groupId)).use { cursor ->
          while (cursor.moveToNext()) {
            val id = cursor.getString(0); val publicKey = cursor.getString(2).orEmpty()
            next.add(Row(id, cursor.getString(1), true, false, isPeerOnline(id, publicKey), publicKey, cursor.getString(3).orEmpty()))
          }
        }
        val members = ArrayList<Row>()
        db.rawQuery("SELECT m.identity_id, m.nickname, m.public_key, m.enc_public_key, c.status, m.grant_public_key FROM group_members m LEFT JOIN contacts c ON c.identity_id = m.identity_id WHERE m.group_id = ?", arrayOf(groupId)).use { cursor ->
          while (cursor.moveToNext()) {
            val id = cursor.getString(0); val publicKey = cursor.getString(2).orEmpty()
            members.add(Row(id, cursor.getString(1), false, cursor.getString(4) == "accepted",
              id == selfId || isPeerOnline(id, publicKey), publicKey, cursor.getString(3).orEmpty(), cursor.getString(5).orEmpty()))
          }
        }
        next.addAll(members.sortedWith(compareByDescending<Row> { it.online }.thenByDescending { it.id == selfId }.thenBy { it.name.lowercase() }))
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
          override fun getOldListSize() = previous.size
          override fun getNewListSize() = next.size
          override fun areItemsTheSame(a: Int, b: Int) = previous[a].key == next[b].key
          override fun areContentsTheSame(a: Int, b: Int) = previous[a] == next[b]
        })
        next.toList() to diff
      }
      post {
        if (disposed || token != generation) return@post
        result.onSuccess { (next, diff) ->
          rows = next; diff.dispatchUpdatesTo(listAdapter)
          status.text = "${next.count { !it.request }} members · ${next.count { it.request }} join requests"
        }.onFailure { status.text = "Could not load members" }
      }
    }
  }
  private fun isPeerOnline(identityId: String, publicKey: String): Boolean {
    val now = System.currentTimeMillis()
    return NativeDiscoverySnapshot.isPeerRecentlyLive(identityId, now, 5_000L, 8_000L) ||
      (publicKey.isNotBlank() && NativeDiscoverySnapshot.isPublicKeyRecentlyLive(publicKey, now, 5_000L, 8_000L))
  }
  private fun command(row: Row, action: String) {
    if (!busy.add(row.key)) return
    listAdapter.notifyItemRangeChanged(0, rows.size)
    val request = NativeProfileRequests.register(key) { _, error ->
      busy.remove(row.key)
      if (!disposed) {
        if (error != null) Toast.makeText(context, error, Toast.LENGTH_LONG).show()
        load()
        if (action == "approveJoin" && error == null) NativeChatSessionStore.execute {
          val remaining = runCatching { NativeChatSessionStore.readDatabase(context).rawQuery(
            "SELECT COUNT(*) FROM group_join_requests WHERE group_id = ?", arrayOf(groupId)).use {
            if (it.moveToFirst()) it.getInt(0) else 1
          } }.getOrDefault(1)
          post { if (!disposed && remaining == 0) approvedAll() }
        }
      }
    }
    val finish: (Boolean, Throwable?) -> Unit = { changed, error ->
      val message = error?.message ?: if (!changed) "The requested group or contact action is no longer available" else null
      post { NativeProfileRequests.resolve(request, if (changed) "" else null, message) }
    }
    when (action) {
      "approveJoin", "denyJoin" -> NativeChatMutations.resolveGroupJoinRequest(
        context,
        groupId,
        row.id,
        if (action == "approveJoin") "approved" else "denied",
      ) { error -> finish(error == null, error) }
      "addMemberContact" -> dispatchNativeProfileFriendRequest(
        context,
        selfId,
        row.id,
        row.publicKey,
        row.encPublicKey,
        row.name,
      ) { changed, error -> finish(changed, error) }
      else -> finish(false, IllegalArgumentException("Unsupported group member action"))
    }
  }
  private inner class MemberAdapter : RecyclerView.Adapter<Holder>() {
    override fun getItemCount() = rows.size
    override fun onCreateViewHolder(parent: ViewGroup, type: Int) = Holder()
    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(rows[position])
  }
  private inner class Holder : RecyclerView.ViewHolder(LinearLayout(context)) {
    private val root = itemView as LinearLayout
    private val title = label("", 15f)
    private val avatar = TextView(context).apply {
      gravity = Gravity.CENTER; textSize = 16f
      setTextColor(NativeUiStyle.textOn(colors.tint, colors.tintMuted))
      background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(this@NativeGroupMembersPage.colors.tintMuted) }
    }
    private val dot = View(context)
    private val detail = label("", NativeUiStyle.SUPPORT)
    private val primary = button("", true, "invite") {}
    private val secondary = button("Deny", false, "close") {}
    init {
      root.orientation = VERTICAL; root.setPadding(dp(16), dp(12), dp(16), dp(12))
      root.layoutParams = RecyclerView.LayoutParams(-1, -2)
      root.minimumHeight = dp(64)
      root.addView(LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(android.widget.FrameLayout(context).apply {
          addView(avatar, android.widget.FrameLayout.LayoutParams(-1, -1))
          addView(dot, android.widget.FrameLayout.LayoutParams(dp(12), dp(12), Gravity.BOTTOM or Gravity.END))
        }, LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(12) })
        addView(LinearLayout(context).apply { orientation = VERTICAL; addView(title); addView(detail) }, LayoutParams(0, -2, 1f))
      })
      root.addView(LinearLayout(context).apply {
        addView(primary, LayoutParams(0, dp(48), 1f))
        addView(secondary, LayoutParams(0, dp(48), 1f).apply { marginStart = dp(8) })
        tag = "actions"
      }, LayoutParams(-1, -2).apply { topMargin = dp(8) })
    }
    fun bind(row: Row) {
      avatar.text = row.name.trim().take(2).uppercase().ifBlank { "?" }
      title.text = row.name
      detail.text = if (row.request) "Wants to join" else if (row.id == selfId) "You" else ""
      detail.visibility = if (detail.text.isBlank()) View.GONE else View.VISIBLE
      detail.setTextColor(colors.textSecondary)
      dot.visibility = if (row.request) View.GONE else View.VISIBLE
      dot.background = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(if (row.online) android.graphics.Color.parseColor("#2EAD68") else android.graphics.Color.parseColor("#8A99A6"))
        setStroke(dp(2), this@NativeGroupMembersPage.colors.background)
      }
      avatar.contentDescription = row.name + if (row.request) "" else if (row.online) ", Online" else ", Offline"
      root.setBackgroundColor(colors.background)
      val add = !row.request && !row.accepted && row.id != selfId
      primary.visibility = if (row.request || add) View.VISIBLE else View.GONE
      secondary.visibility = if (row.request) View.VISIBLE else View.GONE
      (root.getChildAt(1) as LinearLayout).visibility = if (row.request || add) View.VISIBLE else View.GONE
      primary.text = if (row.request) "Approve" else "Add"
      val ink = NativeUiStyle.onFill(colors.tint)
      primary.setTextColor(ink)
      primary.setCompoundDrawables(ProfileActionIconDrawable(if (row.request) "check" else "invite", ink, dp(18)), null, null, null)
      primary.isEnabled = row.key !in busy; secondary.isEnabled = row.key !in busy
      primary.alpha = if (primary.isEnabled) 1f else .45f; secondary.alpha = if (secondary.isEnabled) 1f else .45f
      primary.setOnClickListener { command(row, if (row.request) "approveJoin" else "addMemberContact") }
      secondary.setOnClickListener { command(row, "denyJoin") }
      root.setOnClickListener { if (!row.request) openPeer(row.id, row.grantPublicKey) }
    }
  }
  private fun label(text: String, size: Float) = TextView(context).apply { this.text = text; textSize = size; setTextColor(colors.text); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
  private fun button(text: String, filled: Boolean, icon: String, action: () -> Unit) = label(text, 13f).apply {
    val fill = if (filled) colors.tint else colors.composerField
    val ink = if (filled) NativeUiStyle.onFill(fill) else NativeUiStyle.textOn(colors.tint, fill)
    gravity = Gravity.CENTER; setPadding(dp(8), 0, dp(8), 0); compoundDrawablePadding = dp(6); setTextColor(ink)
    setCompoundDrawables(ProfileActionIconDrawable(icon, ink, dp(18)), null, null, null)
    background = actionSurface(fill, ink, dp(12))
    setOnClickListener { action() }
  }
  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
