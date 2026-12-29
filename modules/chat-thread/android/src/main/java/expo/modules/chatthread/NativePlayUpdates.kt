package expo.modules.chatthread

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.appupdate.AppUpdateOptions
import com.google.android.play.core.install.InstallStateUpdatedListener
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.InstallStatus
import com.google.android.play.core.install.model.UpdateAvailability
import expo.modules.kotlin.Promise
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal object PlayUpdatePolicy {
  fun skipDaily(lastDay: String?, today: String, pending: Boolean) = lastDay == today && !pending

  fun state(availability: Int, status: Int, flexibleAllowed: Boolean): String = when {
    availability == UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS && status == InstallStatus.DOWNLOADED -> "downloaded"
    availability == UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS &&
      status in setOf(InstallStatus.DOWNLOADING, InstallStatus.PENDING, InstallStatus.INSTALLING) -> "downloading"
    availability == UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS &&
      status in setOf(InstallStatus.FAILED, InstallStatus.CANCELED) -> "failed"
    availability == UpdateAvailability.UPDATE_AVAILABLE && flexibleAllowed -> "available"
    availability == UpdateAvailability.UPDATE_NOT_AVAILABLE -> "current"
    else -> "unavailable"
  }
}

/** Play owns downloading and installation. Preferences throttle automatic checks. */
internal object NativePlayUpdates {
  private const val PREFS = "play_updates"
  private const val LAST_CHECK = "last_check_day"
  private const val PENDING = "pending"
  private var manager: AppUpdateManager? = null
  private var listener: InstallStateUpdatedListener? = null
  @Volatile private var observedStatus = InstallStatus.UNKNOWN

  private fun manager(context: Context): AppUpdateManager =
    manager ?: AppUpdateManagerFactory.create(context.applicationContext).also { manager = it }

  fun openStore(activity: Activity?): Boolean {
    if (activity == null || activity.isFinishing || activity.isDestroyed) return false
    return runCatching {
      activity.startActivity(Intent(Intent.ACTION_VIEW,
        Uri.parse("market://details?id=${activity.packageName}")).setPackage("com.android.vending"))
      true
    }.getOrDefault(false)
  }

  private fun observe(manager: AppUpdateManager) {
    if (listener != null) return
    val next = InstallStateUpdatedListener { state -> observedStatus = state.installStatus() }
    manager.registerListener(next)
    listener = next
  }

  fun check(context: Context, daily: Boolean, promise: Promise) {
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    if (daily) {
      val today = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date())
      if (PlayUpdatePolicy.skipDaily(prefs.getString(LAST_CHECK, null), today, prefs.getBoolean(PENDING, false))) {
        promise.resolve(mapOf("state" to "skipped")); return
      }
      prefs.edit().putString(LAST_CHECK, today).apply()
    }
    val client = manager(context)
    client.appUpdateInfo.addOnSuccessListener { info ->
      val inProgress = info.updateAvailability() == UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS
      val status = if (inProgress) {
        info.installStatus().takeUnless { it == InstallStatus.UNKNOWN } ?: observedStatus
      } else InstallStatus.UNKNOWN
      val availability = info.updateAvailability()
      val state = PlayUpdatePolicy.state(availability, status,
        availability == UpdateAvailability.UPDATE_AVAILABLE && info.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE))
      if (state == "current" || state == "failed") {
        observedStatus = InstallStatus.UNKNOWN
        prefs.edit().remove(PENDING).apply()
      }
      promise.resolve(mapOf("state" to state, "versionCode" to info.availableVersionCode()))
    }.addOnFailureListener {
      promise.resolve(mapOf("state" to "unavailable"))
    }
  }

  @Suppress("DEPRECATION")
  fun start(activity: Activity?, promise: Promise) {
    if (activity == null || activity.isFinishing || activity.isDestroyed) { promise.resolve(false); return }
    val client = manager(activity)
    client.appUpdateInfo.addOnSuccessListener { info ->
      if (info.updateAvailability() != UpdateAvailability.UPDATE_AVAILABLE ||
        !info.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE) || activity.isFinishing || activity.isDestroyed) {
        promise.resolve(false); return@addOnSuccessListener
      }
      observedStatus = InstallStatus.UNKNOWN
      observe(client)
      val started = runCatching {
        client.startUpdateFlowForResult(info, activity, AppUpdateOptions.newBuilder(AppUpdateType.FLEXIBLE).build(), 7412)
      }.getOrDefault(false)
      if (started) activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(PENDING, true).apply()
      promise.resolve(started)
    }.addOnFailureListener { promise.resolve(false) }
  }

  fun complete(context: Context, promise: Promise) {
    manager(context).completeUpdate().addOnSuccessListener {
      observedStatus = InstallStatus.UNKNOWN
      context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(PENDING).apply()
      promise.resolve(true)
    }.addOnFailureListener { promise.resolve(false) }
  }

  fun onActivityResult(context: Context, requestCode: Int, resultCode: Int) {
    if (requestCode != 7412 || resultCode == Activity.RESULT_OK) return
    observedStatus = InstallStatus.UNKNOWN
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(PENDING).apply()
  }
}
