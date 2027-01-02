package com.mibandhub.app.data

/**
 * 支持的手环型号 —— 决定走哪套连接协议、能用哪些功能。
 *
 * 小米手环 5 走华米 FEE0/FEE1（BLE GATT）；小米手环 8 Pro 走小米 Vela
 * （蓝牙串口 SPP + protobuf，见 proto/xiaomi）。两套协议在会话层
 * （[com.mibandhub.app.proto.BandSession]）后面分派，界面不用关心细节。
 */
enum class DeviceKind(
    /** 界面上显示的型号名。 */
    val label: String,
    /** 没填名字时的默认名。 */
    val defaultName: String,
    /** 这个型号是否支持本应用的表盘下发（华米 .bin 容器）。 */
    val supportsWatchFace: Boolean,
    /** 是否走华米 BLE 协议（手环 5 那套设置 / 表盘 / 睡眠借槽）。 */
    val isHuami: Boolean,
) {
    MI_BAND_5("小米手环 5", "小米手环 5", supportsWatchFace = true, isHuami = true),
    MI_BAND_8_PRO("小米手环 8 Pro", "小米手环 8 Pro", supportsWatchFace = false, isHuami = false);

    companion object {
        /** 老版本没存过型号，一律按手环 5 算（那时候只支持它）。 */
        fun fromKey(raw: String?): DeviceKind =
            entries.firstOrNull { it.name == raw } ?: MI_BAND_5
    }
}
