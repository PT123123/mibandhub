package com.mibandhub.app.proto.xiaomi

import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

/**
 * 小米快应用包（.rpk，Vela JS 应用）的解析。
 *
 * rpk 本体是 zip 容器（manifest.json + 编译后的 js + 签名 META-INF/CERT），
 * 安装前只需要从 manifest.json 拿包名 / 应用名 / 版本号 —— PREPARE_INSTALL_APP
 * 命令要填这三个字段；包体字节原样上传，手环侧自己验签。
 */
class XiaomiQuickAppFile private constructor(
    val packageName: String,
    val appName: String,
    val versionCode: Long,
    val versionName: String,
    val bytes: ByteArray,
) {
    val sizeBytes: Int get() = bytes.size

    companion object {
        private const val MAX_SIZE = 64 * 1024 * 1024

        fun parse(bytes: ByteArray): Result<XiaomiQuickAppFile> = runCatching {
            if (bytes.isEmpty()) error("文件是空的")
            if (bytes.size > MAX_SIZE) error("文件太大（${bytes.size / 1024 / 1024} MB，上限 64 MB）")
            // zip 本地文件头 `PK\x03\x04`
            val isZip = bytes.size >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte() &&
                bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte()
            if (!isZip) error("不是 rpk 快应用包（文件头不是 zip）")

            var manifest: org.json.JSONObject? = null
            ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                var entry = zip.nextEntry
                while (entry != null && manifest == null) {
                    if (entry.name == "manifest.json") {
                        manifest = org.json.JSONObject(zip.readBytes().decodeToString())
                    }
                    entry = zip.nextEntry
                }
            }
            val m = manifest ?: error("rpk 里没有 manifest.json —— 这不是小米快应用包")
            val pkg = m.optString("package").takeIf { it.isNotBlank() }
                ?: error("manifest.json 里没有 package 字段")
            XiaomiQuickAppFile(
                packageName = pkg,
                appName = m.optString("name").takeIf { it.isNotBlank() } ?: pkg,
                versionCode = m.optLong("versionCode", 1L),
                versionName = m.optString("versionName", ""),
                bytes = bytes,
            )
        }
    }
}
