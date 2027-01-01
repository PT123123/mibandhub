package com.mibandhub.app.proto.xiaomi

import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import com.mibandhub.app.service.BandNotificationListener

/**
 * 小米手环 8 Pro 的媒体控制桥：
 *
 *   - 手机侧：读系统当前活跃的媒体会话（通知使用权已授予时 MediaSessionManager 可用），
 *     把 播放状态 / 曲名 / 歌手 / 进度 / 音量 推给手环（Command type=18 subtype=1）；
 *   - 手环侧：手环媒体控制页按下的 播放/暂停/上一首/下一首/音量 键（subtype=2）
 *     在这里转成对 MediaController / AudioManager 的操作。
 *
 * 所有 MediaSessionManager 回调都在主线程 Handler 上跑；[sendCommand] 由会话层注入。
 */
class XiaomiMediaBridge(
    context: Context,
    private val sendCommand: (ByteArray) -> Boolean,
    private val log: (String) -> Unit,
    private val onState: (XiaomiMediaState?) -> Unit,
) {
    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val listenerComponent = ComponentName(appContext, BandNotificationListener::class.java)
    private val sessionManager =
        appContext.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private var started = false
    private var activeController: MediaController? = null

    private val controllerCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            sendCurrent()
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            sendCurrent()
        }

        override fun onSessionDestroyed() {
            detachController()
            refresh()
        }
    }

    private val sessionsListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            updateControllers(controllers)
        }

    fun start() {
        if (started) return
        val manager = sessionManager ?: run {
            log("媒体控制不可用：系统没有 MediaSessionManager")
            return
        }
        try {
            manager.addOnActiveSessionsChangedListener(sessionsListener, listenerComponent, handler)
            started = true
            refresh()
            log("媒体控制已开启")
        } catch (e: SecurityException) {
            log("媒体控制开启失败：缺少通知使用权（${e.message}）")
        } catch (e: Exception) {
            log("媒体控制开启失败：${e.message}")
        }
    }

    fun stop() {
        if (!started) return
        started = false
        runCatching {
            sessionManager?.removeOnActiveSessionsChangedListener(sessionsListener)
        }
        handler.post {
            detachController()
            onState(null)
        }
    }

    /** 重新取一遍活跃会话（手环来问当前播放状态时调用）。 */
    fun refresh() {
        if (!started) return
        handler.post {
            val controllers = try {
                sessionManager?.getActiveSessions(listenerComponent)
            } catch (e: SecurityException) {
                log("读取媒体会话失败：缺少通知使用权")
                null
            } catch (e: Exception) {
                null
            }
            updateControllers(controllers)
        }
    }

    /** 把当前状态立即推给手环（不重新查会话列表）。 */
    fun sendCurrent() {
        handler.post { doSendCurrent() }
    }

    /** 手环媒体控制页按下的按键：0 播放 / 1 暂停 / 3 上一首 / 4 下一首 / 5 音量。 */
    fun handleBandKey(key: Int, volume: Int) {
        handler.post {
            val controller = activeController ?: refreshThenSend()
            if (controller != null) {
                when (key) {
                    0 -> controller.transportControls.play()
                    1 -> controller.transportControls.pause()
                    3 -> controller.transportControls.skipToPrevious()
                    4 -> controller.transportControls.skipToNext()
                    5 -> adjustVolume(volume)
                    else -> log("未识别的媒体按键 $key")
                }
            } else if (key == 5) {
                adjustVolume(volume)
            }
            doSendCurrent()
        }
    }

    // ---- 手机端界面用的几个动作（媒体控制页上的按钮） ----

    fun togglePlayPause() {
        handler.post {
            val controller = activeController ?: return@post
            val state = controller.playbackState?.state
            if (state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING) {
                controller.transportControls.pause()
            } else {
                controller.transportControls.play()
            }
        }
    }

    fun previous() {
        handler.post { activeController?.transportControls?.skipToPrevious() }
    }

    fun next() {
        handler.post { activeController?.transportControls?.skipToNext() }
    }

    // ---- 内部 ----

    private fun refreshThenSend(): MediaController? {
        val controllers = try {
            sessionManager?.getActiveSessions(listenerComponent)
        } catch (e: Exception) {
            null
        }
        updateControllers(controllers)
        return activeController
    }

    private fun updateControllers(controllers: List<MediaController>?) {
        if (!started) return
        val list = controllers.orEmpty()
        // 优先选正在播放的那个会话；都不在播放就选第一个。
        val chosen = list.firstOrNull {
            val state = it.playbackState?.state
            state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING
        } ?: list.firstOrNull()

        val current = activeController
        if (chosen != null && current != null && chosen.sessionToken == current.sessionToken) {
            doSendCurrent()
            return
        }
        detachController()
        activeController = chosen
        chosen?.registerCallback(controllerCallback, handler)
        doSendCurrent()
    }

    private fun detachController() {
        val current = activeController ?: return
        runCatching { current.unregisterCallback(controllerCallback) }
        activeController = null
    }

    private fun doSendCurrent() {
        val controller = activeController
        val volume = volumePercent()
        if (controller == null) {
            sendCommand(XiaomiCommands.musicInfo(0, volume, "", "", 0, 0))
            onState(null)
            return
        }
        val state = controller.playbackState
        val metadata = controller.metadata
        val playing = state?.state == PlaybackState.STATE_PLAYING ||
            state?.state == PlaybackState.STATE_BUFFERING
        val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
        val artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?.takeIf { it.isNotBlank() }
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST).orEmpty()
        val durationSec = ((metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L) / 1000L).toInt()
        val positionSec = ((state?.position ?: 0L).coerceAtLeast(0L) / 1000L).toInt()
        val model = XiaomiMediaState(
            title = title,
            artist = artist,
            playing = playing,
            positionSec = positionSec,
            durationSec = durationSec,
            volume = volume,
        )
        onState(model)
        sendCommand(
            XiaomiCommands.musicInfo(
                state = if (playing) 1 else 2,
                volume = volume,
                track = title,
                artist = artist,
                positionSec = positionSec,
                durationSec = durationSec,
            ),
        )
    }

    private fun adjustVolume(requestedVolume: Int) {
        val manager = audioManager ?: return
        val direction = if (requestedVolume > volumePercent()) {
            AudioManager.ADJUST_RAISE
        } else {
            AudioManager.ADJUST_LOWER
        }
        runCatching {
            manager.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
        }
    }

    private fun volumePercent(): Int {
        val manager = audioManager ?: return 0
        val max = manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max <= 0) return 0
        return (manager.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / max).coerceIn(0, 100)
    }
}
