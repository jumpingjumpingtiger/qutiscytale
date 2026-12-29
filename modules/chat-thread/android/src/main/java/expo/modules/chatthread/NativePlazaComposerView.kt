package expo.modules.chatthread

import android.content.Context
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.Window
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import org.json.JSONObject

/** Native multiline plaza composer. Draft ownership stays in EditText between model updates. */
class NativePlazaComposerView(context: Context, private val owner: AppContext) : ExpoView(context, owner) {
  override val shouldUseAndroidLayout = true
  private val onAction by EventDispatcher()
  private val onDraftChanged by EventDispatcher()
  private val onContentSize by EventDispatcher()
  var actionSink: ((Map<String, Any>) -> Unit)? = null
  var draftSink: ((Map<String, Any>) -> Unit)? = null
  private var lastHeight = 0
  private var expandedDialog: android.app.AlertDialog? = null
  internal var openAttachments: (() -> Unit)? = null
  private var palette = JSONObject()
  private var styledPalette = ""
  private var sendStyle: Pair<Int, Boolean>? = null
  private var modelRaw: String? = null
  private var busy = false
  private var blocked = false
  private var hasAttachments = false
  private var clearDraftToken = 0
  private var lastCommand = 0
  private val shell = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
  private val reply = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; visibility = GONE }
  private val replyText = TextView(context)
  private val attachment = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL; visibility = GONE }
  private val attachmentText = TextView(context).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
  private val expand = TextView(context).apply { text = "↗"; textSize = 19f; gravity = Gravity.CENTER; minWidth = dp(30); minHeight = dp(40); visibility = GONE }
  private val input = EditText(context).apply {
    minHeight = dp(40)
    setPadding(dp(6), dp(9), dp(6), dp(9)); gravity = Gravity.TOP
    textSize = 16f; includeFontPadding = false; background = null
    filters = arrayOf(android.text.InputFilter.LengthFilter(4000))
    inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
    setSingleLine(false)
    setHorizontallyScrolling(false)
    minLines = 1
    maxLines = 5
    imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
    setOnEditorActionListener { _, action, _ -> if (action == EditorInfo.IME_ACTION_SEND && text.isNotBlank()) { send(); true } else false }
  }
  private val attach = ImageView(context).apply {
    scaleType = ImageView.ScaleType.CENTER
    contentDescription = "Add attachment"
    isFocusable = true
    minimumWidth = dp(40); minimumHeight = dp(40)
  }
  private val sendButton = TextView(context).apply { text = "Send"; textSize = 14f; gravity = Gravity.CENTER; setPadding(dp(12), 0, dp(12), 0); minWidth = dp(52); minHeight = dp(36) }
  private var measuredLineCount = 1

  init {
    setPadding(dp(8), dp(4), dp(8), dp(4))
    setBackgroundColor(Color.TRANSPARENT)
    val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM; setPadding(dp(8), dp(2), dp(4), dp(2)) }
    row.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
    row.addView(expand)
    row.addView(attach)
    row.addView(sendButton)
    shell.addView(reply)
    attachment.addView(attachmentText, LinearLayout.LayoutParams(0, -2, 1f))
    attachment.addView(TextView(context).apply {
      text = "×"; textSize = 20f; gravity = Gravity.CENTER; minWidth = dp(40); minHeight = dp(40)
      contentDescription = "Remove attachments"
      setOnClickListener { dispatchAction(mapOf("action" to "clear-attachments")) }
    })
    shell.addView(attachment)
    shell.addView(row)
    addView(shell, LinearLayout.LayoutParams(-1, -2))
    attach.setOnClickListener {
      if (enabledForInput()) {
        openAttachments?.invoke()
      }
    }
    expand.setOnClickListener { showExpandedEditor() }
    sendButton.setOnClickListener { send() }
    reply.setOnClickListener { dispatchAction(mapOf("action" to "clear-reply")) }
    input.addTextChangedListener(object : TextWatcher {
      override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
      override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
        updateSendState()
        input.post { updateInputLines() }
        val event = mapOf("text" to (s?.toString() ?: ""))
        val sink = draftSink
        if (sink != null) sink(event) else onDraftChanged(event)
      }
      override fun afterTextChanged(s: Editable?) = Unit
    })
    input.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
      updateInputLines()
    }
    updateSendState()
  }

  private fun updateInputLines() {
    val lines = input.lineCount.coerceIn(1, 5)
    val visibility = if (lines > 2) VISIBLE else GONE
    if (expand.visibility != visibility) expand.visibility = visibility
    if (measuredLineCount != lines) {
      measuredLineCount = lines
      shell.requestLayout()
      requestLayout()
      (parent as? android.view.View)?.requestLayout()
    }
  }

  fun setModel(raw: String?) {
    val nextRaw = raw ?: "{}"
    if (nextRaw == modelRaw) return
    modelRaw = nextRaw
    val model = JSONObject(nextRaw)
    palette = model.optJSONObject("palette") ?: JSONObject()
    busy = model.optBoolean("busy")
    blocked = model.optBoolean("blocked")
    hasAttachments = model.optBoolean("hasAttachments")
    val nextClear = model.optInt("clearDraftToken")
    if (nextClear != clearDraftToken) { clearDraftToken = nextClear; input.setText("") }
    attachment.visibility = if (hasAttachments) VISIBLE else GONE
    attachment.setPadding(dp(12), 0, dp(8), 0)
    attachment.background = rounded(color("backgroundSelected", "#DCE5EF"), 10)
    attachmentText.text = model.optString("attachmentLabel")
    attachmentText.setTextColor(color("text", "#182334"))
    input.hint = model.optString("placeholder", "Write a public post…")
    input.isEnabled = !blocked
    val quote = model.optJSONObject("reply")
    if (quote == null) reply.visibility = GONE else {
      reply.visibility = VISIBLE
      reply.setPadding(dp(10), dp(6), dp(6), dp(6))
      reply.background = rounded(color("backgroundSelected", "#DCE5EF"), 10)
      replyText.text = "${quote.optString("nickname")}  ${quote.optString("preview", "Attachment")}" 
      replyText.setTextColor(color("textSecondary", "#68788E")); replyText.maxLines = 2
      reply.removeAllViews(); reply.addView(replyText, LinearLayout.LayoutParams(0, -2, 1f))
      reply.addView(TextView(context).apply { text = "×"; textSize = 20f; gravity = Gravity.CENTER; minWidth = dp(28); setTextColor(color("textSecondary", "#68788E")) })
    }
    if (styledPalette != palette.toString()) {
      styledPalette = palette.toString()
      shell.background = rounded(color("backgroundElement", "#F0F4F8"), 22)
      input.setTextColor(color("text", "#182334")); input.setHintTextColor(color("textSecondary", "#68788E"))
      attach.setImageDrawable(ProfileActionIconDrawable("plus", color("tint", "#187A58"), dp(24)))
      sendStyle = null
    }
    updateSendState()
  }

  fun setNativeBusy(value: Boolean) {
    busy = value
    updateSendState()
  }

  internal fun draftText(): String = input.text?.toString().orEmpty()
  internal fun replaceDraft(text: String) {
    input.clearFocus()
    input.setText(text)
    input.setSelection(input.length())
  }

  fun setDraftCommand(raw: String?) {
    val command = JSONObject(raw ?: "{}")
    val sequence = command.optInt("sequence", 0)
    if (sequence <= lastCommand) return
    lastCommand = sequence
    val text = command.optString("text", "")
    if (input.text.toString() != text) {
      input.setText(text)
      input.setSelection(input.text.length)
    }
    if (command.optBoolean("focus")) input.requestFocus()
    updateSendState()
  }

  private fun enabledForInput() = !busy && !blocked
  fun focusReply() {
    if (!enabledForInput()) return
    input.requestFocus()
    input.post {
      (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
        ?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
    }
  }
  private fun send() {
    val text = input.text?.toString()?.trim().orEmpty()
    if ((text.isEmpty() && !hasAttachments) || !enabledForInput()) return
    if (hasAttachments) dispatchAction(mapOf("action" to "send-attachments", "text" to text))
    else {
      input.setText("")
      dispatchAction(mapOf("action" to "send", "text" to text))
    }
  }
  private fun dispatchAction(event: Map<String, Any>) {
    val sink = actionSink
    if (sink != null) sink(event) else onAction(event)
  }
  internal fun dismissKeyboardForAttachments() {
    val token = input.windowToken
    input.clearFocus()
    context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(token, 0)
  }

  private fun showExpandedEditor() {
    if (expandedDialog != null || blocked) return
    val host = owner.currentActivity ?: return
    val editor = EditText(host).apply {
      inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
      filters = arrayOf(android.text.InputFilter.LengthFilter(4000))
      setText(input.text); setSelection(text.length); minLines = 6; maxLines = 14
      gravity = Gravity.TOP; textSize = 16f; setPadding(dp(14), dp(12), dp(14), dp(12))
      setTextColor(color("text", "#182334")); setHintTextColor(color("textSecondary", "#68788E"))
      background = rounded(color("background", "#DDE7F1"), 14)
    }
    val colors = ThreadColors(background = color("background", "#DDE7F1"), composerField = color("backgroundElement", "#F0F4F8"), text = color("text", "#182334"), tint = color("tint", "#187A58"), textOnAccent = color("textOnAccent", "#FFFFFF"))
    val dialog = NativeDialogs.builder(host, colors).setTitle("Write a public post")
      .setView(editor)
      .setPositiveButton("Done", null).setNegativeButton("Cancel", null).create()
    expandedDialog = dialog
    dialog.setOnDismissListener { expandedDialog = null }
    dialog.setOnShowListener {
      dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        input.setText(editor.text)
        input.setSelection(input.text.length)
        dialog.dismiss()
        input.requestFocus()
      }
      NativeDialogs.style(dialog, colors)
      editor.requestFocus()
      dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
    }
    dialog.show()
  }
  override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
    super.onLayout(changed, l, t, r, b)
    val contentWidth = (r - l - paddingLeft - paddingRight).coerceAtLeast(0)
    shell.measure(MeasureSpec.makeMeasureSpec(contentWidth, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
    shell.layout(paddingLeft, paddingTop, paddingLeft + contentWidth, paddingTop + shell.measuredHeight)
    val height = shell.measuredHeight + paddingTop + paddingBottom
    if (height != lastHeight) {
      lastHeight = height
      // The native page measures this child directly. Expo events require a
      // ReactContext and cannot be dispatched from its Activity-owned view.
      if (actionSink == null) onContentSize(mapOf("height" to height / resources.displayMetrics.density))
    }
  }
  override fun onDetachedFromWindow() {
    expandedDialog?.dismiss(); expandedDialog = null
    input.clearFocus()
    super.onDetachedFromWindow()
  }
  private fun updateSendState() {
    val enabled = (input.text?.isNotBlank() == true || hasAttachments) && enabledForInput()
    sendButton.isEnabled = enabled
    val fill = if (enabled) color("tint", "#187A58") else color("backgroundSelected", "#DCE5EF")
    val style = fill to enabled
    if (sendStyle != style) {
      sendStyle = style
      sendButton.setTextColor(if (enabled) NativeUiStyle.onFill(fill) else NativeUiStyle.textOn(color("textSecondary", "#68788E"), fill))
      sendButton.background = actionSurface(fill, NativeUiStyle.onFill(fill), dp(14))
    }
    val inputEnabled = enabledForInput()
    attach.alpha = if (inputEnabled) 1f else .4f
    sendButton.alpha = if (enabled) 1f else .9f
  }
  private fun rounded(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }
  private fun color(key: String, fallback: String) = runCatching { Color.parseColor(palette.optString(key, fallback)) }.getOrDefault(Color.parseColor(fallback))
  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
