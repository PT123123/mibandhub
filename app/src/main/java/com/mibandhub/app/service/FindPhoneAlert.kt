package com.mibandhub.app.service

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.mibandhub.app.MainActivity
import com.mibandhub.app.R
import com.mibandhub.app.ShouhuanApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * 手环「查找手机」的响铃器。
 *
 * 手环进入查找页时上报设备事件 0x08，[BandService] 收到后调 [start]：
 * 循环播放闹钟铃声 + 持续振动 + 一条带「已找到」按钮的常驻通知。
 * 手环退出查找页（0x0f）、点通知按钮、或在 App 内点「停止响铃」时调 [stop]。
 *
 * 几个有意为之的选择：
 *   - **走闹钟流（USAGE_ALARM / STREAM_ALARM）**：静音模式下手机会静音铃声流，
 *     但闹钟流通常仍然出声；找手机本来就该「不管手机是什么模式都能被听见」。
 *     开响前把闹钟音量抬到最大，停的时候恢复原值 —— 不永久改用户的音量设置。
 *   - **铃声循环 + 持续振动**：手环那边是持续查找状态，响一声就停等于没找到。
 *     风险是响不停，所以留一个 [MAX_RING_MS] 兜底，避免事件丢失后一直响。
 *   - **持有 PARTIAL_WAKE_LOCK**：屏幕熄灭后 CPU 睡下去，MediaPlayer 可能被挂起；
 *     找一个几分钟的手机，值得为这几分钟亮着 CPU。
 */
class FindPhoneAlert(private val context: Context) {

    companion object {
        private const val TAG = "FindPhoneAlert"

        /** 通知 ID：和常驻状态通知（1）、权限提醒分开。 */
        private const val NOTIFICATION_ID = 3

        /** 兜底响铃时长。手环正常会发 0x0f 结束事件，这里只防事件丢失/断连。 */
        private const val MAX_RING_MS = 3 * 60_000L

        /** 振动节奏：振 800ms、停 400ms，循环。 */
        private val VIBRATION_TIMINGS = longArrayOf(0, 800, 400)

        private const val WAKE_LOCK_TAG = "shouhuan:find-phone"

        private val _active = MutableStateFlow(false)

        /**
         * 是否正在响铃。App 内的「停止响铃」弹窗订阅它 ——
         * 进程级状态，Activity 在响铃中途才打开也能立刻看到。
         */
        val active: StateFlow<Boolean> = _active

        /**
         * UI 侧请求停止响铃：转给 BandService 的 [BandService.ACTION_STOP_FIND_PHONE]，
         * 和通知栏按钮走同一条路径。Activity 在前台，startService 不受后台限制。
         */
        fun requestStop(context: Context) {
            runCatching {
                context.startService(
                    Intent(context, BandService::class.java)
                        .setAction(BandService.ACTION_STOP_FIND_PHONE),
                )
            }.onFailure { Log.w(TAG, "请求停止查找手机失败", it) }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val audio = context.getSystemService(AudioManager::class.java)

    private var player: MediaPlayer? = null
    private var vibrator: Vibrator? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var timeoutJob: Job? = null

    /** 响铃前保存的闹钟音量；-1 = 没改过，不用恢复。 */
    private var savedAlarmVolume = -1

    @Volatile
    var ringing = false
        private set

    /** 开始响铃。重复调用幂等 —— 手环连发两条 0x08 也不会变双重奏。 */
    fun start() {
        if (ringing) return
        ringing = true
        _active.value = true
        Log.d(TAG, "手环触发查找手机，开始响铃")

        acquireWakeLock()
        boostAlarmVolume()
        startVibration()
        startSound()
        showNotification()

        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(MAX_RING_MS)
            Log.d(TAG, "查找手机响铃达到 ${MAX_RING_MS / 1000} 秒上限，自动停止")
            stop()
        }
    }

    /** 停止响铃、振动，撤掉通知，恢复系统音量。重复调用安全。 */
    fun stop() {
        if (!ringing) return
        ringing = false
        _active.value = false
        Log.d(TAG, "停止查找手机响铃")

        timeoutJob?.cancel()
        timeoutJob = null
        stopSound()
        stopVibration()
        restoreAlarmVolume()
        releaseWakeLock()
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
    }

    // ------------------------------------------------------------------
    // 声音
    // ------------------------------------------------------------------

    private fun startSound() {
        if (player != null) return
        val uri = ringtoneUri() ?: run {
            Log.w(TAG, "系统没有可用的闹钟/铃声，只振动")
            return
        }
        val mp = MediaPlayer()
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            mp.setDataSource(context, uri)
            mp.isLooping = true
            mp.prepare()
            mp.start()
            player = mp
            Log.d(TAG, "铃声开始：$uri")
        } catch (e: Exception) {
            // 铃声文件损坏 / 被 OEM 删掉时不能把整个服务带崩，振动还在
            Log.w(TAG, "播放铃声失败，改为只振动", e)
            runCatching { mp.release() }
        }
    }

    private fun stopSound() {
        val mp = player ?: return
        player = null
        runCatching {
            if (mp.isPlaying) mp.stop()
            mp.release()
        }.onFailure { Log.w(TAG, "释放铃声播放器失败", it) }
    }

    /**
     * 优先闹钟铃声，退铃声，再退通知音 —— 沿用系统设置里用户自己挑的声音，
     * 不额外打包音频资源。
     */
    private fun ringtoneUri(): Uri? =
        RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)

    private fun boostAlarmVolume() {
        val mgr = audio ?: return
        runCatching {
            savedAlarmVolume = mgr.getStreamVolume(AudioManager.STREAM_ALARM)
            val max = mgr.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            if (savedAlarmVolume < max) {
                mgr.setStreamVolume(AudioManager.STREAM_ALARM, max, 0)
            }
        }.onFailure { Log.w(TAG, "调节闹钟音量失败（不影响播放）", it) }
    }

    private fun restoreAlarmVolume() {
        val mgr = audio ?: return
        val volume = savedAlarmVolume
        savedAlarmVolume = -1
        if (volume < 0) return
        runCatching { mgr.setStreamVolume(AudioManager.STREAM_ALARM, volume, 0) }
            .onFailure { Log.w(TAG, "恢复闹钟音量失败", it) }
    }

    // ------------------------------------------------------------------
    // 振动
    // ------------------------------------------------------------------

    private fun startVibration() {
        val v = vibrator() ?: run {
            Log.w(TAG, "本机没有振动器，跳过振动")
            return
        }
        vibrator = v
        runCatching {
            v.vibrate(VibrationEffect.createWaveform(VIBRATION_TIMINGS, 0))
        }.onFailure { Log.w(TAG, "启动振动失败", it) }
    }

    private fun stopVibration() {
        val v = vibrator ?: return
        vibrator = null
        runCatching { v.cancel() }.onFailure { Log.w(TAG, "停止振动失败", it) }
    }

    private fun vibrator(): Vibrator? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Vibrator::class.java)
        }

    // ------------------------------------------------------------------
    // 通知 / 唤醒锁
    // ------------------------------------------------------------------

    /**
     * 常驻通知只负责两件事：告诉用户为什么在响、给一个不用碰手环的停止入口。
     * 通知渠道在 [ShouhuanApp] 里建（HIGH 优先级但静音，响声由本类自己播）。
     */
    private fun showNotification() {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val openApp = PendingIntent.getActivity(
            context,
            3,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopAlert = PendingIntent.getService(
            context,
            4,
            Intent(context, BandService::class.java).setAction(BandService.ACTION_STOP_FIND_PHONE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, ShouhuanApp.CHANNEL_FIND_PHONE)
            .setSmallIcon(R.drawable.ic_stat_band)
            .setContentTitle("手环正在找手机")
            .setContentText("手机正在响铃和振动。找到后点下面的按钮，或在手环上退出查找。")
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText("手机正在响铃和振动。找到后点下面的按钮，或在手环上退出查找。"),
            )
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setContentIntent(openApp)
            .addAction(0, "已找到，停止响铃", stopAlert)
            .build()
        runCatching { nm.notify(NOTIFICATION_ID, notification) }
            .onFailure { Log.w(TAG, "查找手机通知发送失败（不影响响铃）", it) }
    }

    private fun acquireWakeLock() {
        if (wakeLock != null) return
        val pm = context.getSystemService(PowerManager::class.java) ?: return
        runCatching {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                acquire(MAX_RING_MS + 30_000L)
            }
        }.onFailure { Log.w(TAG, "获取唤醒锁失败", it) }
    }

    private fun releaseWakeLock() {
        val lock = wakeLock ?: return
        wakeLock = null
        runCatching { if (lock.isHeld) lock.release() }
            .onFailure { Log.w(TAG, "释放唤醒锁失败", it) }
    }
}
