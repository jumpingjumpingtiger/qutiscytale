/* Local gallery source for ChatAttachAlert. GPL v2, see third_party/telegram-ui/NOTICE.md. */
package org.telegram.ui.Components

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import java.util.concurrent.Executor

internal data class GalleryAsset(
  val uri: Uri,
  val name: String,
  val mime: String,
  val size: Long,
  val isVideo: Boolean,
  val isAudio: Boolean,
  val isFile: Boolean,
  val album: String? = null,
  val width: Int = 0,
  val height: Int = 0,
)

internal class ChatAttachAlertGallery(context: Context, private val executor: Executor) {
  private val context = context.applicationContext
  private val main = Handler(Looper.getMainLooper())
  private var active: CancellationSignal? = null
  var pendingMode: String? = null
    private set

  fun cancel() {
    val previous = active
    active = null
    pendingMode = null
    previous?.cancel()
  }

  fun load(mode: String, preview: Boolean, publish: (List<GalleryAsset>) -> Unit) {
    cancel()
    val signal = CancellationSignal()
    active = signal
    pendingMode = mode
    executor.execute {
      if (signal.isCanceled) return@execute
      fun deliver(rows: List<GalleryAsset>, done: Boolean) {
        main.post {
          if (active !== signal) return@post
          if (done) {
            active = null
            pendingMode = null
          }
          publish(rows)
        }
      }
      val result = queryRecentMedia(mode, signal) { if (preview) deliver(it, false) }
      if (!signal.isCanceled) deliver(result, true)
    }
  }

  private fun queryRecentMedia(mode: String, signal: CancellationSignal, preview: (List<GalleryAsset>) -> Unit): List<GalleryAsset> {
    if (mode == "file") return emptyList() // Documents are selected via the system picker.
    val isVideo = mode == "video"
    val isAudio = mode == "audio"
    val collection = when {
      isVideo -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
      isAudio -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
      else -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    }
    val projection = mutableListOf(
      MediaStore.MediaColumns._ID,
      MediaStore.MediaColumns.DISPLAY_NAME,
      MediaStore.MediaColumns.MIME_TYPE,
      MediaStore.MediaColumns.SIZE,
    )
    if (!isAudio) projection.add(MediaStore.Images.ImageColumns.BUCKET_DISPLAY_NAME)
    if (!isAudio) {
      projection.add(MediaStore.MediaColumns.WIDTH)
      projection.add(MediaStore.MediaColumns.HEIGHT)
    }
    val result = ArrayList<GalleryAsset>()
    try {
      val cursor = context.contentResolver.query(
        collection,
        projection.toTypedArray(),
        null,
        null,
        "${MediaStore.MediaColumns.DATE_ADDED} DESC", signal,
      ) ?: return result
      cursor.use {
        val idIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
        val nameIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
        val mimeIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
        val sizeIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
        val albumIndex = cursor.getColumnIndex(MediaStore.Images.ImageColumns.BUCKET_DISPLAY_NAME)
        val widthIndex = cursor.getColumnIndex(MediaStore.MediaColumns.WIDTH)
        val heightIndex = cursor.getColumnIndex(MediaStore.MediaColumns.HEIGHT)
        while (cursor.moveToNext()) {
          signal.throwIfCanceled()
          if (result.size == 60) preview(result.toList())
          val id = cursor.getLong(idIndex)
          result.add(
            GalleryAsset(
              uri = ContentUris.withAppendedId(collection, id),
              name = cursor.getString(nameIndex) ?: when {
                isVideo -> "video-$id.mp4"
                isAudio -> "audio-$id"
                else -> "image-$id.jpg"
              },
              mime = cursor.getString(mimeIndex) ?: when {
                isVideo -> "video/mp4"
                isAudio -> "audio/*"
                else -> "image/jpeg"
              },
              size = cursor.getLong(sizeIndex).coerceAtLeast(0L),
              isVideo = isVideo,
              isAudio = isAudio,
              isFile = false,
              album = if (albumIndex >= 0) cursor.getString(albumIndex) else null,
              width = if (widthIndex >= 0) cursor.getInt(widthIndex).coerceAtLeast(0) else 0,
              height = if (heightIndex >= 0) cursor.getInt(heightIndex).coerceAtLeast(0) else 0,
            ),
          )
        }
      }
    } catch (_: android.os.OperationCanceledException) {
      return emptyList()
    } catch (error: Exception) {
      Log.w("ChatAttachGallery", "media query failed mode=$mode", error)
      return emptyList()
    }
    return result
  }

}
