package com.mibandhub.app.proto

import com.mibandhub.app.data.SleepNightRecord
import java.time.ZonedDateTime

/**
 * 「尽量多拉」的起点：手环只留最近 ~15-30 天的分钟样本，起点给到十年前，
 * 手环有多少给多少（起始应答会告诉总数）。
 *
 * 注意同步**从不 ack**（见 [HuamiBandSession.syncActivity]），手环不会因此删数据 ——
 * 同一窗口每次都会原样重推，导入侧按醒来日期/样本时间戳幂等去重。
 * 所以起点给得越远，每次重复传的就越多：自动拉取只用近 7 天窗口
 * （[com.mibandhub.app.service.BandService] 的 AUTO_SYNC_DAYS），十年全量留给设备页的手动同步。
 */
const val FULL_HISTORY_DAYS = 3650

/**
 * 同步进行到哪了：received/expected 是样本字节数。
 *
 * 华米实现按真实样本字节记账；小米 Vela 是按文件逐个拉取的，进度按
 * 已处理文件字节 / 全部文件字节近似。
 */
data class ActivitySyncProgress(val receivedBytes: Int, val expectedBytes: Int)

/**
 * 一次活动数据同步的结果 —— 两套协议都归约成这一种形状，
 * 上层（[com.mibandhub.app.service.ActivityDataImport]）不关心数据来自哪个型号。
 */
data class ActivitySyncResult(
    val sampleMinutes: Int,
    val since: ZonedDateTime,
    val nights: List<SleepNightRecord>,
    /** 原始分钟样本（含心率）—— 睡眠夜之外的二次加工（控件心率曲线）从这里来。 */
    val samples: List<MinuteSample>,
)
