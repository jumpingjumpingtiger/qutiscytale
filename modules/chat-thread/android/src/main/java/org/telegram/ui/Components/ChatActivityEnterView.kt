/*
 * Adapted from Telegram Android ChatActivityEnterView.sendMessageInternal,
 * startMessageTransition and the multiline editor. GPL v2, see
 * third_party/telegram-ui/NOTICE.md. Local messages commit asynchronously.
 */
package org.telegram.ui.Components

import android.content.Context
import android.text.InputType
import android.text.Layout
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout

/** The editor belongs to this composer. The host supplies action buttons and IME insets. */
internal class ChatActivityEnterView(context: Context) : LinearLayout(context) {
  companion object {
    const val MAX_INLINE_LINES = 5
  }
  var beforeTouch: () -> Unit = {}
  var beforeBack: (Boolean) -> Boolean = { false }
  var onSend: () -> Unit = {}
  private fun dp(n: Int) = (resources.displayMetrics.density * n).toInt()
  private val state = ComposerSendState()
  private var pendingLayout: Layout? = null
  private val transition = ChatActivityEnterTransition(object : ChatActivityEnterTransition.Scheduler {
    override fun post(action: Runnable, delay: Long) { postDelayed(action, delay) }
    override fun cancel(action: Runnable) { removeCallbacks(action) }
  })
  private val releasePending = Runnable { releaseVisualSend(); transition.startMessageTransition() }

  val editor: EditText = object : EditText(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
      super.onMeasure(widthMeasureSpec, heightMeasureSpec)
      if ((layout?.lineCount ?: 0) > MAX_INLINE_LINES) {
        // Leave half a preceding line visible above the five-line viewport
        // when the cursor is at the end of a long draft.
        val cap = compoundPaddingTop + compoundPaddingBottom +
          lineHeight * MAX_INLINE_LINES + lineHeight / 2
        if (measuredHeight > cap) setMeasuredDimension(measuredWidth, cap)
      }
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
      val layout = pendingLayout
      if (layout == null || !text.isNullOrEmpty()) {
        super.onDraw(canvas)
        return
      }
      val save = canvas.save()
      canvas.translate((compoundPaddingLeft - scrollX).toFloat(), (totalPaddingTop - scrollY).toFloat())
      layout.draw(canvas)
      canvas.restoreToCount(save)
    }

    override fun onTextChanged(text: CharSequence?, start: Int, lengthBefore: Int, lengthAfter: Int) {
      super.onTextChanged(text, start, lengthBefore, lengthAfter)
      if (!text.isNullOrEmpty()) releaseVisualSend()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
      if (event.actionMasked == MotionEvent.ACTION_DOWN) beforeTouch()
      return super.onTouchEvent(event)
    }

    override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean {
      if (keyCode == KeyEvent.KEYCODE_BACK && beforeBack(event.action == KeyEvent.ACTION_UP)) return true
      return super.onKeyPreIme(keyCode, event)
    }
  }.apply {
    layoutParams = LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
    setPadding(dp(10), dp(8), dp(10), dp(8))
    setSingleLine(false)
    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
      InputType.TYPE_TEXT_FLAG_MULTI_LINE
    setHorizontallyScrolling(false)
    minLines = 1
    maxLines = MAX_INLINE_LINES + 1
    minHeight = dp(40)
    gravity = Gravity.TOP or Gravity.START
    imeOptions = EditorInfo.IME_ACTION_NONE or EditorInfo.IME_FLAG_NO_ENTER_ACTION
    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
    includeFontPadding = false
    isFocusable = true
    isFocusableInTouchMode = true
    isClickable = true
    isLongClickable = true
    background = null
    setOnEditorActionListener { _, action, _ ->
      if (action != EditorInfo.IME_ACTION_SEND) false else { onSend(); true }
    }
  }

  fun sendMessageInternal(text: String, reply: String?, preview: String?, hasReply: Boolean, visual: Layout? = null): ComposerSendState.Draft {
    transition.startMessageTransition()
    releaseVisualSend()
    val draft = state.begin(text, reply, preview)
    pendingLayout = visual
    if (visual != null) { removeCallbacks(releasePending); postDelayed(releasePending, 1500) }
    if (height > 0 && (editor.lineCount > 1 || hasReply)) {
      val minimum = minimumHeight
      minimumHeight = maxOf(minimum, height)
      transition.prepare({ minimumHeight = minimum }, if (visual != null) 1500L else 200L)
    }
    // Keep the Editable and input connection alive while the keyboard is open.
    editor.beginBatchEdit()
    try {
      editor.text?.clear()
    } finally {
      editor.endBatchEdit()
    }
    editor.invalidate()
    return draft
  }

  fun releaseVisualSend(layout: Layout? = null) {
    if (layout != null && pendingLayout !== layout) return
    if (pendingLayout == null) return
    pendingLayout = null
    removeCallbacks(releasePending)
    editor.invalidate()
  }

  fun committed(draft: ComposerSendState.Draft, id: String, alreadyBound: Boolean) {
    if (state.commit(draft, id) && alreadyBound) rowsBound { it == id }
  }

  fun rowsBound(contains: (String) -> Boolean) {
    if (state.bound(contains)) transition.startMessageTransition()
  }

  fun restore(draft: ComposerSendState.Draft, hasReply: Boolean): Boolean {
    if (!state.fail(draft)) return false
    releaseVisualSend()
    transition.startMessageTransition()
    if (!editor.text.isNullOrEmpty() || hasReply) return false
    editor.setText(draft.text)
    editor.setSelection(editor.length())
    return true
  }

  fun resetSend() {
    state.reset()
    releaseVisualSend()
    transition.startMessageTransition()
  }

  override fun onDetachedFromWindow() {
    resetSend()
    super.onDetachedFromWindow()
  }
}

/** A completion may arrive after another send or after its row was bound. */
internal class ComposerSendState {
  class Draft(val text: String, val reply: String?, val preview: String?)
  private var active: Draft? = null
  private var target: String? = null

  fun begin(text: String, reply: String?, preview: String?): Draft {
    target = null
    return Draft(text, reply, preview).also { active = it }
  }

  fun commit(draft: Draft, id: String): Boolean {
    if (active !== draft) return false
    active = null
    target = id
    return true
  }

  fun bound(contains: (String) -> Boolean): Boolean {
    val id = target ?: return false
    if (!contains(id)) return false
    target = null
    return true
  }

  fun fail(draft: Draft): Boolean {
    if (active !== draft) return false
    reset()
    return true
  }

  fun reset() {
    active = null
    target = null
  }
}
