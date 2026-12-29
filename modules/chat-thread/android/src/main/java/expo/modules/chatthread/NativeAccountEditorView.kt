package expo.modules.chatthread

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.ColorDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.Window
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import org.json.JSONObject

/** Form ownership and keyboard handling stay native while identity persistence runs asynchronously. */
class NativeAccountEditorView(context: Context, private val owner: AppContext) : ExpoView(context, owner) {
  private val onAction by EventDispatcher()
  private var dialog: Dialog? = null
  private var saveButton: TextView? = null
  private var cancelButton: TextView? = null
  private var key = ""
  private var busy = false
  private var selectedAvatar = 1
  private var nickname: EditText? = null
  private val avatars = mutableListOf<ImageView>()
  private var tint = Color.parseColor("#187A58")
  private var model = JSONObject()
  fun setModel(raw: String?) {
    val next = JSONObject(raw ?: "{}")
    model = next; busy = next.optBoolean("busy")
    if (!next.optBoolean("visible")) { close(); return }
    val nextKey = next.optString("key", "add")
    if (key != nextKey || dialog == null) { close(); key = nextKey; create(next) }
    updateEnabled()
  }
  private fun create(value: JSONObject) {
    val host = owner.currentActivity ?: return
    if (host.isFinishing || host.isDestroyed) return
    val palette = value.optJSONObject("palette") ?: JSONObject()
    fun color(name: String, fallback: String) = runCatching { Color.parseColor(palette.optString(name, fallback)) }.getOrDefault(Color.parseColor(fallback))
    val foreground = color("text", "#182334"); tint = color("tint", "#187A58")
    selectedAvatar = value.optInt("avatar", 1).coerceIn(1, 3)
    val body = LinearLayout(host).apply {
      orientation = LinearLayout.VERTICAL
      isFocusableInTouchMode = true
      setPadding(dp(20), dp(12), dp(20), dp(20))
      val radius = dp(24).toFloat()
      background = GradientDrawable().apply {
        setColor(color("backgroundElement", "#F0F4F8"))
        cornerRadii = floatArrayOf(radius, radius, radius, radius, 0f, 0f, 0f, 0f)
      }
    }
    body.addView(android.view.View(host).apply {
      background = GradientDrawable().apply {
        setColor(color("textSecondary", "#68788E")); cornerRadius = dp(3).toFloat()
      }
    }, LinearLayout.LayoutParams(dp(36), dp(4)).apply {
      gravity = Gravity.CENTER_HORIZONTAL
      bottomMargin = dp(16)
    })
    body.addView(TextView(host).apply { text = value.optString("title", "Account"); textSize = 20f; setTypeface(null, 1); setTextColor(foreground) })
    val strip = LinearLayout(host).apply { gravity = Gravity.CENTER; setPadding(0, dp(16), 0, dp(16)) }
    avatars.clear()
    listOf("Golden hamster", "Pudding", "Cat").forEachIndexed { index, label ->
      val id = index + 1
      val image = ImageView(host).apply { setImageBitmap(AvatarBitmapCache.get(resources, id)); setPadding(dp(4), dp(4), dp(4), dp(4)); contentDescription = label; isFocusable = true; setOnClickListener { if (!busy) { selectedAvatar = id; renderAvatars() } } }
      avatars.add(image); strip.addView(image, LinearLayout.LayoutParams(dp(70), dp(70)).apply { setMargins(dp(4), 0, dp(4), 0) })
    }
    body.addView(strip); renderAvatars()
    nickname = EditText(host).apply {
      setSingleLine(); hint = "Nickname"; setText(value.optString("nickname")); setSelection(text.length); setTextColor(foreground); setHintTextColor(color("textSecondary", "#68788E"))
      imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
      setOnEditorActionListener { _, _, _ -> submit(); true }
      addTextChangedListener(object : TextWatcher { override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {} ; override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { updateEnabled() }; override fun afterTextChanged(s: Editable?) {} })
    }
    val avatarOnly = value.optBoolean("avatarOnly")
    if (!avatarOnly) body.addView(nickname, LinearLayout.LayoutParams(-1, dp(52)))
    val actions = LinearLayout(host).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setPadding(0, dp(16), 0, 0)
    }
    cancelButton = TextView(host).apply {
      text = "Cancel"; textSize = 16f; gravity = Gravity.CENTER; setTextColor(foreground)
      setOnClickListener { if (!busy) onAction(mapOf("action" to "cancel")) }
    }
    saveButton = TextView(host).apply {
      text = "Save"; textSize = 16f; gravity = Gravity.CENTER; setTextColor(NativeUiStyle.onFill(tint))
      background = actionSurface(tint, NativeUiStyle.onFill(tint), dp(24))
      setOnClickListener { submit() }
    }
    actions.addView(cancelButton, LinearLayout.LayoutParams(0, dp(48), 1f))
    actions.addView(saveButton, LinearLayout.LayoutParams(0, dp(48), 1f))
    body.addView(actions)
    val created = Dialog(host)
    created.requestWindowFeature(Window.FEATURE_NO_TITLE)
    created.setContentView(ScrollView(host).apply {
      isFillViewport = false
      overScrollMode = android.view.View.OVER_SCROLL_NEVER
      addView(body)
    })
    dialog = created
    created.setOnCancelListener { if (!busy) onAction(mapOf("action" to "cancel")) }
    created.window?.apply {
      setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
      setGravity(Gravity.BOTTOM)
      setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
      setWindowAnimations(android.R.style.Animation_InputMethod)
      addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
      attributes = attributes.apply { dimAmount = .35f }
    }
    created.show()
    created.window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
    body.requestFocus()
    updateEnabled()
  }
  private fun submit() {
    val name = nickname?.text?.toString().orEmpty()
    if (busy || name.trim().isEmpty()) return
    busy = true; updateEnabled(); onAction(mapOf("action" to "save", "nickname" to name, "avatar" to selectedAvatar))
  }
  private fun updateEnabled() {
    nickname?.isEnabled = !busy
    avatars.forEach { it.isEnabled = !busy }
    dialog?.setCancelable(!busy); dialog?.setCanceledOnTouchOutside(!busy)
    saveButton?.apply {
      isEnabled = !busy && !nickname?.text?.toString()?.trim().isNullOrEmpty()
      alpha = if (isEnabled || busy) 1f else .5f
      text = if (busy) "Saving…" else "Save"
    }
    cancelButton?.isEnabled = !busy
  }
  private fun renderAvatars() { avatars.forEachIndexed { index, image -> image.isSelected = selectedAvatar == index + 1; image.background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(Color.TRANSPARENT); if (image.isSelected) setStroke(dp(2), tint) } } }
  private fun close() { dialog?.setOnCancelListener(null); dialog?.dismiss(); dialog = null; saveButton = null; cancelButton = null; nickname = null; key = ""; avatars.clear() }
  override fun onAttachedToWindow() { super.onAttachedToWindow(); if (model.optBoolean("visible")) setModel(model.toString()) }
  override fun onDetachedFromWindow() { close(); super.onDetachedFromWindow() }
  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
