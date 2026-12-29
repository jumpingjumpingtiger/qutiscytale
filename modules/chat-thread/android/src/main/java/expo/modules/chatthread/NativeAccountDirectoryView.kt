package expo.modules.chatthread

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject

/** Keeps selection local so choosing an account does not rebuild the page. */
internal class NativeAccountDirectoryView(
  context: Context,
  private val action: (Map<String, Any>) -> Unit,
) : LinearLayout(context) {
  private data class Account(val id: String, val name: String, val avatar: Int)
  private var accounts = emptyList<Account>()
  private var active = ""
  private var selected = ""
  private var busy = false
  private var textTone = Color.BLACK
  private var secondary = Color.GRAY
  private var tint = Color.BLUE
  private var surface = Color.WHITE
  private var muted = Color.LTGRAY
  private var paletteKey = ""
  private var detailKey = ""
  private val tiles = mutableMapOf<String, LinearLayout>()
  private val detail = LinearLayout(context).apply { orientation = VERTICAL }
  private val grid = LinearLayout(context).apply { orientation = VERTICAL }
  private val add = TextView(context)

  init {
    orientation = VERTICAL
    addView(detail, LayoutParams(-1, -2))
    addView(grid, LayoutParams(-1, -2).apply { topMargin = dp(16) })
    addView(add, LayoutParams(-1, dp(48)).apply { topMargin = dp(12) })
    add.setOnClickListener { if (!busy) action(mapOf("id" to "add")) }
  }

  fun update(raw: JSONArray, activeId: String, disabled: Boolean, palette: JSONObject) {
    val next = (0 until raw.length()).mapNotNull { index ->
      val item = raw.optJSONObject(index) ?: return@mapNotNull null
      val id = item.optString("identity_id").trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
      Account(id, item.optString("nickname").ifBlank { id.take(8) }, item.optInt("avatar_id", 1))
    }
    fun color(key: String, fallback: String) =
      runCatching { Color.parseColor(palette.optString(key, fallback)) }.getOrDefault(Color.parseColor(fallback))
    val rebuild = next != accounts || paletteKey != palette.toString()
    accounts = next
    active = activeId
    busy = disabled
    paletteKey = palette.toString()
    textTone = color("text", "#182334")
    secondary = color("textSecondary", "#68788E")
    tint = color("tint", "#187A58")
    surface = color("backgroundElement", "#F0F4F8")
    muted = color("tintMuted", "#DCEEFF")
    if (accounts.none { it.id == selected }) selected = active.takeIf { id -> accounts.any { it.id == id } }
      ?: accounts.firstOrNull()?.id.orEmpty()
    if (rebuild) buildGrid()
    updateSelection()
    renderDetail()
    add.apply {
      text = NativeUiStrings.display("Add account")
      textSize = 15f; gravity = Gravity.CENTER
      setTextColor(NativeUiStyle.textOn(tint, muted))
      background = rounded(muted)
      isEnabled = !busy; alpha = if (busy) .5f else 1f
    }
  }

  private fun buildGrid() {
    grid.removeAllViews(); tiles.clear()
    grid.addView(TextView(context).apply {
      text = NativeUiStrings.display("Accounts")
      textSize = 14f; setTextColor(secondary)
      setPadding(dp(4), 0, 0, dp(8))
    })
    accounts.chunked(3).forEach { batch ->
      val row = LinearLayout(context)
      repeat(3) { index ->
        val account = batch.getOrNull(index)
        val cell = LinearLayout(context).apply {
          orientation = VERTICAL; gravity = Gravity.CENTER
          setPadding(dp(4), dp(8), dp(4), dp(8))
          minimumHeight = dp(108)
        }
        if (account != null) {
          cell.addView(ImageView(context).apply {
            setImageBitmap(AvatarBitmapCache.get(resources, account.avatar))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
          }, LayoutParams(dp(44), dp(44)))
          cell.addView(TextView(context).apply {
            text = account.name; textSize = 14f; gravity = Gravity.CENTER
            maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(textTone)
              typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
          }, LayoutParams(-1, -2).apply { topMargin = dp(4) })
          cell.addView(TextView(context).apply {
            textSize = 11f; gravity = Gravity.CENTER
          }, LayoutParams(-1, dp(16)))
          cell.isFocusable = true
          cell.setOnClickListener {
            if (!busy && selected != account.id) {
              val previous = selected
              selected = account.id
              updateSelection(setOf(previous, selected))
              renderDetail()
            }
          }
          tiles[account.id] = cell
        } else cell.visibility = View.INVISIBLE
        row.addView(cell, LayoutParams(0, -2, 1f).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) })
      }
      grid.addView(row, LayoutParams(-1, -2))
    }
  }

  private fun updateSelection(changed: Set<String>? = null) {
    tiles.forEach { (id, tile) ->
      if (changed != null && id !in changed) return@forEach
      val chosen = id == selected
      tile.isSelected = chosen
      tile.isEnabled = !busy
      tile.background = rounded(if (chosen) tint else surface)
      tile.contentDescription = accounts.firstOrNull { it.id == id }?.name +
        if (id == active) ", active account" else ""
      (tile.getChildAt(1) as? TextView)?.apply {
        setTextColor(if (chosen) NativeUiStyle.onFill(tint) else textTone)
      }
      (tile.getChildAt(2) as? TextView)?.apply {
        text = if (id == active) NativeUiStrings.display("Active account") else ""
        setTextColor(if (chosen) NativeUiStyle.onFill(tint) else secondary)
      }
    }
  }

  private fun renderDetail() {
    val key = "$selected|$active|$busy|$paletteKey|${accounts.firstOrNull { it.id == selected }}"
    if (detailKey == key) return
    detailKey = key
    detail.removeAllViews()
    val account = accounts.firstOrNull { it.id == selected } ?: return
    detail.background = rounded(surface)
    detail.setPadding(dp(16), dp(16), dp(16), dp(12))
    val profile = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    profile.addView(ImageView(context).apply {
      scaleType = ImageView.ScaleType.CENTER_CROP
      clipToOutline = true
      outlineProvider = object : android.view.ViewOutlineProvider() {
        override fun getOutline(view: View, outline: android.graphics.Outline) { outline.setOval(0, 0, view.width, view.height) }
      }
      setImageBitmap(AvatarBitmapCache.get(resources, account.avatar))
    }, LayoutParams(dp(56), dp(56)).apply { marginEnd = dp(12) })
    val info = LinearLayout(context).apply { orientation = VERTICAL }
    info.addView(TextView(context).apply {
      text = account.name; textSize = 20f; setTextColor(textTone)
      typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    })
    info.addView(TextView(context).apply {
      text = NativeUiStrings.display(if (account.id == active) "Active account" else "On this device")
      textSize = 13f; setTextColor(secondary)
    })
    profile.addView(info, LayoutParams(0, -2, 1f))
    detail.addView(profile, LayoutParams(-1, -2))
    detail.addView(TextView(context).apply {
      text = account.id; textSize = 13f; setTextColor(secondary)
      setTextIsSelectable(true)
    }, LayoutParams(-1, -2).apply { topMargin = dp(10) })
    val buttons = LinearLayout(context)
    fun button(label: String, id: String, primary: Boolean = false, enabled: Boolean = true) {
      buttons.addView(TextView(context).apply {
        text = NativeUiStrings.display(label); textSize = 14f; gravity = Gravity.CENTER
        setTextColor(if (primary) NativeUiStyle.onFill(tint) else NativeUiStyle.textOn(tint, surface))
        background = rounded(if (primary) tint else muted)
        isEnabled = !busy && enabled; alpha = if (isEnabled) 1f else .45f
        isFocusable = isEnabled
        setOnClickListener {
          if (!busy) action(mapOf("id" to "$id:${account.id}", "identityId" to account.id,
            "nickname" to account.name, "avatarId" to account.avatar))
        }
      }, LayoutParams(0, dp(44), 1f).apply { if (buttons.childCount > 0) marginStart = dp(4) })
    }
    button("Edit", "edit")
    button("Delete", "delete", enabled = account.id != active && accounts.size > 1)
    if (account.id != active) button("Switch", "switch", primary = true)
    detail.addView(buttons, LayoutParams(-1, -2).apply { topMargin = dp(12) })
  }

  private fun rounded(color: Int) = GradientDrawable().apply {
    setColor(color); cornerRadius = dp(14).toFloat()
  }
  private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()
}
