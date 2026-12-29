package expo.modules.chatthread

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.util.WeakHashMap
import org.telegram.ui.ActionBar.ActionBarLayout
import org.telegram.ui.ActionBar.ActionBarStack

/** Activity-owned presentation layer. Pages remain attached while covered. */
object NativeActivityPageHost {
  private class Entry(val view: View, val rootKey: String?, val handlesBack: () -> Boolean, val back: () -> Unit) {
    val root get() = rootKey != null
    var onPresented: (() -> Unit)? = null
    var onSuspended: (() -> Unit)? = null
    var progress: ((Float) -> Unit)? = null
    var cancelled: (() -> Unit)? = null
    val target: Any get() = (view as? ActionBarLayout)?.backTarget ?: view
    var previousSoftInput = 0
    var previousLightStatus = false
    var previousStatusColor = 0
    var previousNavigationColor = 0
    var previousNavigationContrast = true
    var previousLightNavigation = false
    var visible = false
    var lightBars = false
    var underlay: Entry? = null
    var activateTab: (() -> Unit)? = null
    var retireRoot: (() -> Unit)? = null
  }

  private class Host(activity: Activity) {
    val attached = ArrayList<Entry>()
    val stack = ActionBarStack<Entry> { it.cancelled?.invoke() }
    private val owner get() = stack.backOwner?.takeIf { it.visible || !stack.contains(it) }
    private val lifecycle = (activity as? ComponentActivity)?.lifecycle
    private val observer = LifecycleEventObserver { source, event ->
      if (event == Lifecycle.Event.ON_DESTROY) {
        val hostActivity = source as? Activity
        if (hostActivity != null && hosts[hostActivity] === this) {
          hosts.remove(hostActivity)
          tabHistory.remove(hostActivity)
        }
        dispose()
      }
    }
    private val callback = object : OnBackPressedCallback(false) {
      override fun handleOnBackStarted(backEvent: BackEventCompat) {
        owner?.let { stack.begin(it.target) }
      }
      override fun handleOnBackProgressed(backEvent: BackEventCompat) {
        val page = owner ?: return
        if (page.visible && stack.accepts(page.target)) page.progress?.invoke(backEvent.progress)
      }
      override fun handleOnBackCancelled() {
        val page = owner
        if (stack.end(page?.target ?: this)) page?.cancelled?.invoke()
      }
      override fun handleOnBackPressed() { dispatchBack() }
    }

    init {
      lifecycle?.addObserver(observer)
      if (activity is ComponentActivity) activity.onBackPressedDispatcher.addCallback(activity, callback)
    }

    fun dispatchBack(): Boolean {
      val page = owner
      if (!stack.end(page?.target ?: this)) return true
      if (page == null || !page.handlesBack()) return false
      page.back()
      return true
    }

    fun updateBack() {
      callback.isEnabled = owner?.handlesBack?.invoke() == true
    }

    fun dispose() {
      lifecycle?.removeObserver(observer)
      callback.remove()
    }
  }

  private val hosts = WeakHashMap<Activity, Host>()
  private val tabHistory = WeakHashMap<Activity, NativeTabHistory>()

  fun hasPreviousTab(activity: Activity): Boolean = tabHistory[activity]?.canGoBack == true

  fun previousTab(activity: Activity): String? {
    val previous = tabHistory[activity]?.back()
    hosts[activity]?.updateBack()
    return previous
  }

  fun tabActive(activity: Activity, key: String, focused: Boolean): Boolean =
    tabHistory[activity]?.allows(key, focused) ?: focused

  fun acknowledgeTab(activity: Activity, key: String) {
    tabHistory[activity]?.acknowledge(key)
  }

  /** A warm target can paint immediately. The route event still mirrors
   * selection and supplies the React model on a first visit. */
  fun requestTab(activity: Activity, key: String) {
    val history = tabHistory.getOrPut(activity) { NativeTabHistory() }
    history.request(key)
    hosts[activity]?.attached?.lastOrNull { it.rootKey == key }?.activateTab?.invoke()
  }

  private fun selectTab(activity: Activity, key: String) {
    tabHistory.getOrPut(activity) { NativeTabHistory() }.select(key)
  }

  /** Also called before ReactActivity forwards legacy back events to JavaScript. */
  fun handleBack(activity: Activity): Boolean = hosts[activity]?.dispatchBack() == true

  fun attach(activity: Activity, view: View, lightBars: Boolean, rootKey: String? = null, staged: Boolean = false, handlesBack: () -> Boolean = { true }, retireRoot: (() -> Unit)? = null, activateTab: (() -> Unit)? = null, backProgress: ((Float) -> Unit)? = null, backCancelled: (() -> Unit)? = null, onSuspended: (() -> Unit)? = null, onPresented: (() -> Unit)? = null, back: () -> Unit) {
    check(view.parent == null)
    val root = activity.findViewById<ViewGroup>(android.R.id.content)
      ?: error("Activity content is unavailable")
    val host = hosts.getOrPut(activity) { Host(activity) }
    val entry = Entry(view, rootKey, handlesBack, back)
    entry.onPresented = onPresented
    entry.onSuspended = onSuspended
    entry.retireRoot = retireRoot
    entry.activateTab = activateTab
    entry.progress = backProgress
    entry.cancelled = backCancelled
    host.attached.add(entry)
    if (staged && !entry.root) host.stack.stage(entry)
    view.visibility = View.INVISIBLE
    root.addView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    host.updateBack()
    if (!staged) show(activity, view, lightBars)
  }

  fun show(activity: Activity, view: View, lightBars: Boolean) {
    val host = hosts[activity] ?: return
    val list = host.attached
    val entry = list.firstOrNull { it.view === view } ?: return
    // Data refreshes of a covered page cannot promote it over a detail.
    if (host.stack.contains(entry) && host.stack.front !== entry) return
    if (entry.visible) return
    entry.lightBars = lightBars
    host.stack.present(entry, root = entry.root)
    if (!entry.root && host.stack.front !== entry) return
    entry.rootKey?.let { selectTab(activity, it) }
    if (entry.root) list.filter { it.root && it !== entry }.forEach {
      host.stack.remove(it)
      suspend(activity, it)
      it.retireRoot?.invoke()
    }
    if (host.stack.front !== entry) return
    list.filter { it.visible }.forEach { suspend(activity, it) }
    if (host.stack.front !== entry) return
    val window = activity.window
    val bars = WindowInsetsControllerCompat(window, window.decorView)
    entry.previousSoftInput = window.attributes.softInputMode
    entry.previousLightStatus = bars.isAppearanceLightStatusBars
    @Suppress("DEPRECATION")
    run {
      entry.previousStatusColor = window.statusBarColor
      entry.previousNavigationColor = window.navigationBarColor
    }
    if (android.os.Build.VERSION.SDK_INT >= 29) {
      entry.previousNavigationContrast = window.isNavigationBarContrastEnforced
    }
    entry.previousLightNavigation = bars.isAppearanceLightNavigationBars
    window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
    // Transparent bars can expose the window's black background on devices
    // where the activity content is laid out below the status bar.
    (view.background as? android.graphics.drawable.ColorDrawable)?.let { background ->
      @Suppress("DEPRECATION")
      run {
        window.statusBarColor = background.color
        window.navigationBarColor = background.color
      }
      if (android.os.Build.VERSION.SDK_INT >= 29) {
        window.isNavigationBarContrastEnforced = false
      }
    }
    bars.isAppearanceLightStatusBars = lightBars
    bars.isAppearanceLightNavigationBars = lightBars
    entry.visible = true
    (view as? ActionBarLayout)?.foregroundPage = true
    host.updateBack()
    view.visibility = View.VISIBLE
    view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    view.bringToFront()
    entry.onPresented?.invoke()
  }

  fun cover(activity: Activity, view: View) {
    val host = hosts[activity] ?: return
    val entry = host.attached.firstOrNull { it.view === view } ?: return
    host.stack.remove(entry)
    suspend(activity, entry)
    host.updateBack()
  }

  /** Refresh the visible page's system bars when its palette changes in place. */
  fun updateSystemBars(activity: Activity, view: View, color: Int, lightBars: Boolean) {
    val entry = hosts[activity]?.attached?.firstOrNull { it.view === view && it.visible } ?: return
    entry.lightBars = lightBars
    val window = activity.window
    @Suppress("DEPRECATION")
    run {
      window.statusBarColor = color
      window.navigationBarColor = color
    }
    if (android.os.Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
    WindowInsetsControllerCompat(window, window.decorView).apply {
      isAppearanceLightStatusBars = lightBars
      isAppearanceLightNavigationBars = lightBars
    }
  }

  /** Keep the previous page painted during the outgoing page's short exit. */
  fun revealUnderlay(activity: Activity, view: View) {
    val host = hosts[activity] ?: return
    val entry = host.stack.front?.takeIf { it.view === view && it.visible } ?: return
    val previous = host.stack.previous(entry) ?: return
    entry.underlay = previous
    previous.view.visibility = View.VISIBLE
    previous.view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    view.bringToFront()
  }

  fun hideUnderlay(activity: Activity, view: View) {
    val entry = hosts[activity]?.attached?.firstOrNull { it.view === view } ?: return
    entry.underlay?.let { if (!it.visible) it.view.visibility = View.INVISIBLE }
    entry.underlay = null
  }

  private fun suspend(activity: Activity, entry: Entry) {
    if (!entry.visible) return
    entry.underlay?.let { if (!it.visible) it.view.visibility = View.INVISIBLE }
    entry.underlay = null
    entry.visible = false
    (entry.view as? ActionBarLayout)?.foregroundPage = false
    entry.view.visibility = View.INVISIBLE
    entry.view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    val window = activity.window
    window.setSoftInputMode(entry.previousSoftInput)
    @Suppress("DEPRECATION")
    run {
      window.statusBarColor = entry.previousStatusColor
      window.navigationBarColor = entry.previousNavigationColor
    }
    if (android.os.Build.VERSION.SDK_INT >= 29) {
      window.isNavigationBarContrastEnforced = entry.previousNavigationContrast
    }
    WindowInsetsControllerCompat(window, window.decorView).apply {
      isAppearanceLightStatusBars = entry.previousLightStatus
      isAppearanceLightNavigationBars = entry.previousLightNavigation
    }
    entry.onSuspended?.invoke()
  }

  fun detach(activity: Activity, view: View) {
    val host = hosts[activity] ?: return
    val entry = host.attached.firstOrNull { it.view === view } ?: return
    val wasVisible = entry.visible
    host.attached.remove(entry)
    host.stack.remove(entry)
    host.attached.forEach { if (it.underlay === entry) it.underlay = null }
    suspend(activity, entry)
    (view.parent as? ViewGroup)?.removeView(view)
    if (host.attached.isEmpty()) {
      host.dispose()
      hosts.remove(activity)
    } else {
      if (wasVisible) host.stack.front?.let { show(activity, it.view, it.lightBars) }
      host.updateBack()
    }
  }
}
