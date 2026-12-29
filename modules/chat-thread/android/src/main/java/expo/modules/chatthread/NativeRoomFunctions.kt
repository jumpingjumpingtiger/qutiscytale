package expo.modules.chatthread

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import expo.modules.kotlin.Promise
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.ModuleDefinitionBuilder
import expo.modules.lantransport.NativeRoomPresentation
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal fun ModuleDefinitionBuilder.registerNativeRoomFunctions(contextForCall: () -> android.content.Context) {
  AsyncFunction("exportCurrentRoomQrImage") { promise: Promise ->
    val context = runCatching(contextForCall).getOrElse { promise.reject("E_ROOM_QR", it.message, it); return@AsyncFunction }
    NativeRoomPresentation.read { raw ->
      try {
        val record = raw?.let(::JSONObject) ?: error("Room passphrase is not active")
        check(record.optBoolean("enabled") && record.optLong("expiresAt") > System.currentTimeMillis()) { "Room passphrase is not active" }
        val payload = JSONObject().put("v", 1).put("kind", "room_passphrase")
          .put("mode", record.optString("mode")).put("secret", record.optString("secret"))
          .put("expiresAt", record.optLong("expiresAt")).toString()
        NativeChatExecutors.media.execute {
          runCatching {
            val directory = File(context.cacheDir, "room-passphrase").apply { mkdirs() }
            val destination = File(directory, "room-qr-${UUID.randomUUID()}.png")
            val bitmap = NativeQrEncoder.bitmap(payload)
            try { destination.outputStream().use { output -> check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) } }
            finally { bitmap.recycle() }
            Uri.fromFile(destination).toString()
          }.fold({ promise.resolve(it) }, { promise.reject("E_ROOM_QR", it.message, it) })
        }
      } catch (error: Exception) { promise.reject("E_ROOM_QR", error.message, error) }
    }
  }.runOnQueue(Queues.DEFAULT)

  AsyncFunction("copyRoomPassphrase") { promise: Promise ->
    val context = runCatching(contextForCall).getOrElse { promise.reject("E_ROOM_COPY", it.message, it); return@AsyncFunction }
    NativeRoomPresentation.read { raw ->
      try {
        val record = raw?.let(::JSONObject) ?: error("Room passphrase is not active")
        check(record.optBoolean("enabled") && record.optLong("expiresAt") > System.currentTimeMillis() && record.optString("origin") == "local") { "Room passphrase cannot be revealed" }
        val value = record.optString("secret")
        Handler(Looper.getMainLooper()).post {
          runCatching {
            val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Room passphrase", value))
          }.fold({ promise.resolve(null) }, { promise.reject("E_ROOM_COPY", it.message, it) })
        }
      } catch (error: Exception) { promise.reject("E_ROOM_COPY", error.message, error) }
    }
  }.runOnQueue(Queues.DEFAULT)
}
