/* Local PhotoViewer playback lifecycle for Media3. GPL v2, see third_party/telegram-ui/NOTICE.md. */
package org.telegram.ui.Components

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer

internal class VideoPoster {
  private var entered = false
  private var rendered = false
  private var started = false
  private var released = false

  fun enter(): Boolean { entered = true; return reveal() }
  fun frame(): Boolean { rendered = true; return reveal() }
  fun play(): Boolean { started = true; return reveal() }
  fun close() { released = true }

  private fun reveal(): Boolean {
    if (released || !entered || !rendered || !started) return false
    released = true
    return true
  }
}

internal class PhotoViewerVideo(context: Context) : Player.Listener {
  val player = ExoPlayer.Builder(context).build()
  private val main = Handler(Looper.getMainLooper())
  private val poster = VideoPoster()
  private var reveal: (() -> Unit)? = null
  private var update: (() -> Unit)? = null
  private var playing: ((Boolean) -> Unit)? = null
  private val tick = object : Runnable {
    override fun run() {
      if (update == null || !player.isPlaying) return
      update?.invoke()
      main.postDelayed(this, 250L)
    }
  }

  fun prepare(uri: String, resumeAt: Long, refresh: () -> Unit, controls: (Boolean) -> Unit, uncover: () -> Unit) {
    reveal = uncover
    update = refresh
    playing = controls
    player.addListener(this)
    player.setMediaItem(MediaItem.fromUri(uri), resumeAt.coerceAtLeast(0L))
    player.prepare()
  }

  fun enter() { if (poster.enter()) reveal?.invoke() }

  fun toggle() {
    when {
      player.playerError != null -> { player.prepare(); player.play() }
      player.playbackState == Player.STATE_ENDED -> { player.seekTo(0); player.play() }
      player.playWhenReady -> player.pause()
      else -> player.play()
    }
  }

  override fun onRenderedFirstFrame() { if (poster.frame()) reveal?.invoke() }

  override fun onIsPlayingChanged(isPlaying: Boolean) {
    main.removeCallbacks(tick)
    if (isPlaying && update != null) {
      if (poster.play()) reveal?.invoke()
      main.postDelayed(tick, 250L)
    }
    update?.invoke()
    playing?.invoke(isPlaying)
  }

  override fun onPlaybackStateChanged(playbackState: Int) { update?.invoke() }

  override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
    android.util.Log.w("PhotoViewerVideo", "Playback failed: ${error.errorCodeName}")
    playing?.invoke(false)
    update?.invoke()
  }

  fun detach() {
    poster.close()
    player.removeListener(this)
    main.removeCallbacks(tick)
    reveal = null
    playing = null
    update = null
  }
}
