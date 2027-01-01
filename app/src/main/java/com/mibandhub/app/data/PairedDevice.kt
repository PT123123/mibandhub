package com.mibandhub.app.data

/**
 * 一台已配对的手环。
 *
 * 用户可以同时配对多台（比如手环 5 + 手环 8 Pro），同一时刻只有一台是「当前设备」
 * （[BandPrefs.activeMac]）：自动连接、通知转发、心率测量都走它；数据按 [id]
 * 打标，界面再按设备筛选或合并展示。
 */
data class PairedDevice(
    /** 规范化后的 MAC（大写冒号分隔），也是数据归属的 deviceId。 */
    val mac: String,
    val name: String,
    val authKey: String,
    val kind: DeviceKind,
) {
    val id: String get() = mac
}

/** 数据归属里不属于任何手环的「外部来源」标识。 */
object DataSources {
    /** 升级前老版本单设备时代的数据，没有设备归属。 */
    const val LEGACY = ""

    /** 健康连接导入的睡眠。 */
    const val HEALTH_CONNECT = "health-connect"
}

/**
 * 把数据里的 deviceId 翻成给人看的名字。
 *
 * 空 = 升级前的老数据 / CSV 导入（「历史数据」）；[DataSources.HEALTH_CONNECT] = 健康连接；
 * 找不到对应配对设备（已删除）时退回「已删除设备」。
 */
fun deviceLabelFor(devices: List<PairedDevice>, deviceId: String?): String {
    if (deviceId.isNullOrBlank()) return "历史数据"
    if (deviceId == DataSources.HEALTH_CONNECT) return "健康连接"
    return devices.firstOrNull { it.mac == deviceId }?.name ?: "已删除设备"
}
